#include "core/QuotaService.h"

#include "core/QuotaBurnMonitor.h"

#include <QDateTime>
#include <QJsonArray>
#include <QJsonDocument>
#include <QNetworkReply>
#include <QUrl>

#include <cmath>
#include <memory>

namespace hajimi {

namespace {

QString formatMoney(double value, const QString &currency) {
    const QString cur = currency.trimmed().toUpper();
    if (cur == QStringLiteral("USD") || cur.isEmpty()) {
        return QStringLiteral("$%1").arg(value, 0, 'f', 2);
    }
    if (cur == QStringLiteral("CNY") || cur == QStringLiteral("RMB")) {
        return QStringLiteral("¥%1").arg(value, 0, 'f', 2);
    }
    return QStringLiteral("%1 %2").arg(value, 0, 'f', 2).arg(cur);
}

QString formatCompact(qint64 n) {
    if (n >= 1000000LL) return QStringLiteral("%1M").arg(n / 1000000.0, 0, 'f', 1);
    if (n >= 1000LL) return QStringLiteral("%1K").arg(n / 1000.0, 0, 'f', 1);
    return QString::number(n);
}

QString jsonStringAny(const QJsonObject &obj, const QStringList &keys) {
    for (const QString &key : keys) {
        const QJsonValue v = obj.value(key);
        if (v.isString() && !v.toString().trimmed().isEmpty()) {
            return v.toString().trimmed();
        }
        if (v.isDouble()) {
            return QString::number(v.toDouble(), 'f', 0);
        }
    }
    return QString();
}

bool jsonNumberAny(const QJsonObject &obj, const QStringList &keys, double *out) {
    for (const QString &key : keys) {
        const QJsonValue v = obj.value(key);
        if (v.isDouble()) {
            *out = v.toDouble();
            return true;
        }
        if (v.isString()) {
            bool ok = false;
            const double parsed = v.toString().toDouble(&ok);
            if (ok) {
                *out = parsed;
                return true;
            }
        }
    }
    return false;
}

QJsonObject firstObject(const QJsonObject &root, const QStringList &keys) {
    for (const QString &key : keys) {
        const QJsonObject candidate = root.value(key).toObject();
        if (!candidate.isEmpty()) {
            return candidate;
        }
    }
    return {};
}

/** Converts ISO-8601 strings or epoch numbers into epoch milliseconds. */
qint64 extractTimestampMs(const QJsonObject &obj, const QStringList &keys) {
    for (const QString &key : keys) {
        const QJsonValue v = obj.value(key);
        if (v.isString()) {
            const QString raw = v.toString().trimmed();
            if (raw.isEmpty()) {
                continue;
            }
            const QDateTime dt = QDateTime::fromString(raw, Qt::ISODate);
            if (dt.isValid()) {
                return dt.toMSecsSinceEpoch();
            }
            bool ok = false;
            const qint64 epoch = raw.toLongLong(&ok);
            if (ok && epoch > 0) {
                return epoch < 10000000000LL ? epoch * 1000 : epoch;
            }
        } else if (v.isDouble()) {
            const qint64 epoch = static_cast<qint64>(v.toDouble());
            if (epoch > 0) {
                return epoch < 10000000000LL ? epoch * 1000 : epoch;
            }
        }
    }
    return 0;
}

QString jsonStringDeep(const QJsonObject &obj, const QStringList &keys) {
    for (const QString &key : keys) {
        const QJsonValue v = obj.value(key);
        if (v.isString() && !v.toString().trimmed().isEmpty()) {
            return v.toString().trimmed();
        }
        if (v.isObject()) {
            const QString nested = jsonStringDeep(v.toObject(), {QStringLiteral("name"), QStringLiteral("tier"),
                                                                QStringLiteral("id")});
            if (!nested.isEmpty()) return nested;
        }
    }
    return QString();
}

/** Parses {limit, used, remaining, percent, resets_at} in any of the shapes the API has used. */
bool parseWindowObject(const QJsonObject &obj, const QString &label, qint64 nowMs, QuotaWindow *out) {
    double percent = 0.0;
    bool hasPercent = jsonNumberAny(obj,
                                    {QStringLiteral("percent"), QStringLiteral("used_percent"),
                                     QStringLiteral("usedPercent"), QStringLiteral("percentage"),
                                     QStringLiteral("usage_percent"), QStringLiteral("utilization")},
                                    &percent);
    double limit = 0.0;
    double used = 0.0;
    double remaining = 0.0;
    const bool hasLimit = jsonNumberAny(obj, {QStringLiteral("limit"), QStringLiteral("max"), QStringLiteral("quota"),
                                              QStringLiteral("total"), QStringLiteral("cap")}, &limit);
    const bool hasUsed = jsonNumberAny(obj, {QStringLiteral("used"), QStringLiteral("consumed"),
                                             QStringLiteral("spent"), QStringLiteral("current")}, &used);
    const bool hasRemaining = jsonNumberAny(obj, {QStringLiteral("remaining"), QStringLiteral("available")},
                                            &remaining);

    if (!hasPercent) {
        if (hasLimit && limit > 0.0 && hasUsed) {
            percent = (used / limit) * 100.0;
        } else if (hasLimit && limit > 0.0 && hasRemaining) {
            percent = ((limit - remaining) / limit) * 100.0;
        } else {
            return false;
        }
    } else if (percent > 0.0 && percent <= 1.0 && obj.contains(QStringLiteral("utilization"))) {
        percent *= 100.0;
    }

    out->label = label;
    out->percent = qBound(0, static_cast<int>(std::round(percent)), 100);
    const qint64 resetMs = extractTimestampMs(obj, {QStringLiteral("resets_at"), QStringLiteral("resetsAt"),
                                                    QStringLiteral("reset_at"), QStringLiteral("resetAt"),
                                                    QStringLiteral("next_reset_at"), QStringLiteral("nextResetAt")});
    if (resetMs > 0) {
        out->resetText = QuotaService::formatCountdown(resetMs, nowMs);
    }
    return true;
}

bool extractFlexibleWindow(const QJsonObject &container, const QStringList &keys, const QString &label, qint64 nowMs,
                           QuotaWindow *out) {
    for (const QString &key : keys) {
        const QJsonObject obj = container.value(key).toObject();
        if (!obj.isEmpty() && parseWindowObject(obj, label, nowMs, out)) {
            return true;
        }
    }
    return false;
}

QString normalizeTierLabel(const QString &raw) {
    if (raw.isEmpty()) {
        return QString();
    }
    if (raw.contains(QStringLiteral("goat"), Qt::CaseInsensitive)) {
        return QStringLiteral("GOAT");
    }
    return raw.left(24);
}

/** Picks the active GOAT subscription out of the several shapes `/billing/subscriptions` may return. */
QJsonObject selectSubscription(const QJsonObject &root) {
    QList<QJsonObject> candidates;
    const QJsonArray direct = root.value(QStringLiteral("subscriptions")).toArray();
    const QJsonArray dataArr = root.value(QStringLiteral("data")).toArray();
    const QJsonArray items = root.value(QStringLiteral("items")).toArray();
    for (const QJsonArray *arr : {&direct, &dataArr, &items}) {
        for (const QJsonValue &v : *arr) {
            if (v.isObject()) candidates.append(v.toObject());
        }
    }
    if (!candidates.isEmpty()) {
        for (const QJsonObject &obj : candidates) {
            const QString status = obj.value(QStringLiteral("status")).toString().toLower();
            const QString tier = jsonStringDeep(obj, {QStringLiteral("plan_name"), QStringLiteral("tier"),
                                                      QStringLiteral("plan")});
            if (tier.contains(QStringLiteral("goat"), Qt::CaseInsensitive)
                && (status.isEmpty() || status == QStringLiteral("active") || status == QStringLiteral("trialing"))) {
                return obj;
            }
        }
        for (const QJsonObject &obj : candidates) {
            const QString status = obj.value(QStringLiteral("status")).toString().toLower();
            if (status == QStringLiteral("active") || status == QStringLiteral("trialing")) {
                return obj;
            }
        }
        return candidates.first();
    }
    const QJsonObject single = root.value(QStringLiteral("subscription")).toObject();
    if (!single.isEmpty()) {
        return single;
    }
    const QJsonObject dataObj = root.value(QStringLiteral("data")).toObject();
    if (!dataObj.isEmpty()) {
        return dataObj;
    }
    return root;
}

}  // namespace

QString QuotaService::formatCountdown(qint64 resetEpochMs, qint64 nowMs) {
    if (resetEpochMs <= 0) {
        return QString();
    }
    const qint64 deltaSec = (resetEpochMs - nowMs) / 1000;
    if (deltaSec <= 0) {
        return QStringLiteral("即将重置");
    }
    const qint64 days = deltaSec / 86400;
    const qint64 hours = (deltaSec % 86400) / 3600;
    const qint64 minutes = (deltaSec % 3600) / 60;
    if (days > 0) {
        if (hours == 0) {
            return QStringLiteral("%1 天后重置").arg(days);
        }
        return QStringLiteral("%1 天 %2 小时后重置").arg(days).arg(hours);
    }
    if (hours > 0) {
        return QStringLiteral("%1 小时 %2 分后重置").arg(hours).arg(minutes);
    }
    return QStringLiteral("%1 分钟后重置").arg(qMax<qint64>(1, minutes));
}

QuotaService::QuotaService(QObject *parent) : QObject(parent), m_nam(new QNetworkAccessManager(this)) {}

// Ignore late replies after a paired device replaces an account or changes its credentials.
static bool stillCurrent(const QList<QuotaPlatformConfig> &platforms, const QuotaPlatformConfig &cfg) {
    for (const auto &candidate : platforms) {
        if (candidate.id == cfg.id)
            return candidate.platform == cfg.platform && candidate.apiKey == cfg.apiKey &&
                   candidate.baseUrl == cfg.baseUrl && candidate.enabled == cfg.enabled &&
                   candidate.displayName == cfg.displayName;
    }
    return false;
}

void QuotaService::setPlatforms(const QList<QuotaPlatformConfig> &platforms) {
    const auto previous = m_platforms;
    m_platforms = platforms;
    QHash<QString, QuotaSnapshot> next;
    for (const QuotaPlatformConfig &cfg : platforms) {
        QuotaSnapshot snap = stillCurrent(previous, cfg) ? m_snapshots.value(cfg.id) : QuotaSnapshot{};
        if (snap.platformId.isEmpty()) {
            snap.platformId = cfg.id;
            snap.statusText = cfg.apiKey.trimmed().isEmpty() ? QStringLiteral("未配置 API Key")
                                                            : QStringLiteral("等待刷新");
        }
        snap.displayName = cfg.displayName;
        snap.configured = !cfg.apiKey.trimmed().isEmpty();
        next.insert(cfg.id, snap);
    }
    m_snapshots = next;
}

QList<QuotaSnapshot> QuotaService::snapshots() const {
    QList<QuotaSnapshot> list;
    for (const QuotaPlatformConfig &cfg : m_platforms) {
        if (m_snapshots.contains(cfg.id)) {
            list.append(m_snapshots.value(cfg.id));
        }
    }
    return list;
}

QNetworkRequest QuotaService::buildRequest(const QuotaPlatformConfig &cfg, const QString &path) const {
    QString base = cfg.baseUrl.trimmed();
    while (base.endsWith(QLatin1Char('/'))) {
        base.chop(1);
    }
    QNetworkRequest request(QUrl(base + path));
    request.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::ManualRedirectPolicy);
    request.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
    request.setRawHeader("Accept", "application/json");
    if (!cfg.apiKey.trimmed().isEmpty()) {
        request.setRawHeader("Authorization", QByteArray("Bearer ") + cfg.apiKey.trimmed().toUtf8());
    }
    if (base.contains(QStringLiteral("commandcode.ai"), Qt::CaseInsensitive)) {
        // Hard requirement from Command Code: every request must identify as the CLI client.
        request.setRawHeader("User-Agent", "cli");
    } else {
        request.setRawHeader("User-Agent", "HajimiDesktop/1.0");
    }
    return request;
}

void QuotaService::refreshAll() {
    for (const QuotaPlatformConfig &cfg : m_platforms) {
        refreshPlatform(cfg.id);
    }
}

void QuotaService::completeOne() {
    if (--m_platformsInFlight <= 0) {
        m_platformsInFlight = 0;
        emit refreshFinished();
    }
}

void QuotaService::publish(const QuotaSnapshot &snapshot) {
    m_snapshots.insert(snapshot.platformId, snapshot);
    emit snapshotUpdated(snapshot);

    if (m_burnMonitor && snapshot.ok && (snapshot.balanceUsd >= 0.0 || snapshot.spentUsd >= 0.0)) {
        const QuotaBurnConfig burnConfig = m_burnConfig;
        const QuotaBurnEvaluation eval = m_burnMonitor->recordAndEvaluate(
            snapshot.platformId, snapshot.displayName,
            snapshot.balanceUsd, snapshot.spentUsd, QDateTime::currentMSecsSinceEpoch(), burnConfig);
        if (eval.hasAlert) {
            emit quotaAlertTriggered(eval.severity, eval.title, eval.detail, eval.dedupKey);
        }
        emit quotaBurnPulseChanged(eval.hasAlert && eval.severity != AlertSeverity::Critical,
                                   eval.hasAlert && eval.severity == AlertSeverity::Critical);
    }

    // 只有「已配置但确实失败」才升级为告警，未配置密钥属于用户待办而非异常。
    if (snapshot.configured && !snapshot.ok && !snapshot.errorMessage.isEmpty()) {
        const QString platform = snapshot.displayName.isEmpty() ? snapshot.platformId : snapshot.displayName;
        const bool authFailure = snapshot.statusText.contains(QStringLiteral("密钥无效"))
                                 || snapshot.errorMessage.contains(QStringLiteral("401"))
                                 || snapshot.errorMessage.contains(QStringLiteral("403"));
        emit quotaAlertTriggered(
            AlertSeverity::Error,
            authFailure ? QStringLiteral("%1 额度接口鉴权失败").arg(platform)
                        : QStringLiteral("%1 额度接口异常").arg(platform),
            QStringLiteral("%1（%2）").arg(snapshot.statusText.isEmpty() ? QStringLiteral("请求失败")
                                                                        : snapshot.statusText,
                                          snapshot.errorMessage),
            QStringLiteral("quota:%1:%2").arg(snapshot.platformId,
                                              authFailure ? QStringLiteral("auth") : QStringLiteral("error")));
    }
}

QuotaSnapshot QuotaService::failureSnapshot(const QuotaPlatformConfig &cfg, const QString &message,
                                            int httpStatus) const {
    QuotaSnapshot snap = m_snapshots.value(cfg.id);
    snap.platformId = cfg.id;
    snap.displayName = cfg.displayName;
    snap.ok = false;
    snap.configured = !cfg.apiKey.trimmed().isEmpty();
    snap.errorMessage = message;
    snap.updatedAtMs = QDateTime::currentMSecsSinceEpoch();
    if (httpStatus == 401 || httpStatus == 403) {
        snap.statusText = QStringLiteral("密钥无效或无权限");
    } else if (httpStatus == 404) {
        snap.statusText = QStringLiteral("接口路径不存在");
    } else if (httpStatus > 0) {
        snap.statusText = QStringLiteral("接口返回 HTTP %1").arg(httpStatus);
    } else {
        snap.statusText = QStringLiteral("网络请求失败");
    }
    return snap;
}

void QuotaService::refreshPlatform(const QString &platformId) {
    const QuotaPlatformConfig *target = nullptr;
    for (const QuotaPlatformConfig &cfg : m_platforms) {
        if (cfg.id == platformId) {
            target = &cfg;
            break;
        }
    }
    if (!target) {
        return;
    }
    QuotaSnapshot snap = m_snapshots.value(platformId);
    snap.platformId = target->id;
    snap.displayName = target->displayName;
    snap.configured = !target->apiKey.trimmed().isEmpty();

    if (!target->enabled) {
        snap.statusText = QStringLiteral("已停用");
        publish(snap);
        return;
    }
    if (target->apiKey.trimmed().isEmpty()) {
        snap.ok = false;
        snap.statusText = QStringLiteral("未配置 API Key");
        snap.errorMessage = QStringLiteral("在卡片设置中填入 API Key 后即可刷新");
        publish(snap);
        return;
    }

    emit refreshStarted(platformId);
    ++m_platformsInFlight;
    if (target->id == QStringLiteral("commandcode") || target->platform == "COMMAND_CODE_GOAT") {
        fetchCommandCode(*target);
    } else if (target->id == QStringLiteral("deepseek") || target->platform == "DEEPSEEK_OFFICIAL") {
        fetchDeepSeek(*target);
    } else {
        fetchGeneric(*target);
    }
}

void QuotaService::fetchCommandCode(const QuotaPlatformConfig &cfg) {
    struct Endpoint {
        QString key;
        QString path;
    };
    static const QList<Endpoint> kEndpoints = {
        {QStringLiteral("credits"), QStringLiteral("/alpha/billing/credits")},
        {QStringLiteral("usage"), QStringLiteral("/alpha/usage/summary")},
        {QStringLiteral("subscriptions"), QStringLiteral("/alpha/billing/subscriptions")},
    };

    struct SharedState {
        QHash<QString, QJsonObject> results;
        QStringList errors;
        int pending = 0;
        int worstStatus = 0;
    };
    auto state = std::make_shared<SharedState>();
    state->pending = kEndpoints.size();

    auto *group = new QObject(this);

    for (const Endpoint &ep : kEndpoints) {
        QNetworkReply *reply = m_nam->get(buildRequest(cfg, ep.path));
        connect(reply, &QNetworkReply::finished, group,
                [this, reply, cfg, ep, state, group]() {
                    reply->deleteLater();
                    const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
                    state->worstStatus = qMax(state->worstStatus, status);
                    if (reply->error() == QNetworkReply::NoError && status >= 200 && status < 300) {
                        const QJsonDocument doc = QJsonDocument::fromJson(reply->readAll());
                        if (doc.isObject()) {
                            state->results.insert(ep.key, doc.object());
                        } else if (doc.isArray()) {
                            state->results.insert(ep.key, QJsonObject{{QStringLiteral("data"), doc.array()}});
                        } else {
                            state->errors.append(QStringLiteral("%1：返回内容不是 JSON").arg(ep.key));
                        }
                    } else {
                        const QJsonObject errObj = QJsonDocument::fromJson(reply->readAll()).object();
                        QString message = errObj.value(QStringLiteral("message")).toString();
                        if (message.isEmpty()) {
                            message = errObj.value(QStringLiteral("error")).toString();
                        }
                        if (message.isEmpty()) {
                            message = reply->errorString();
                        }
                        state->errors.append(QStringLiteral("%1：%2").arg(ep.key, message.left(120)));
                    }

                    if (--state->pending > 0) {
                        return;
                    }
                    group->deleteLater();
                    if (!stillCurrent(m_platforms, cfg)) { completeOne(); return; }

                    if (state->results.isEmpty()) {
                        publish(failureSnapshot(cfg, state->errors.join(QStringLiteral("；")),
                                                state->worstStatus));
                        completeOne();
                        return;
                    }

                    const qint64 nowMs = QDateTime::currentMSecsSinceEpoch();
                    QuotaSnapshot parsed = parseCommandCode(
                        cfg,
                        state->results.value(QStringLiteral("credits")),
                        state->results.value(QStringLiteral("usage")),
                        state->results.value(QStringLiteral("subscriptions")),
                        nowMs);
                    parsed.ok = true;
                    parsed.configured = true;
                    parsed.displayName = cfg.displayName;
                    if (!state->errors.isEmpty()) {
                        parsed.errorMessage = state->errors.join(QStringLiteral("；"));
                    }
                    publish(parsed);
                    completeOne();
                });
    }
}

void QuotaService::fetchDeepSeek(const QuotaPlatformConfig &cfg) {
    QNetworkReply *reply = m_nam->get(buildRequest(cfg, QStringLiteral("/user/balance")));
    connect(reply, &QNetworkReply::finished, this, [this, reply, cfg]() {
        reply->deleteLater();
        if (!stillCurrent(m_platforms, cfg)) { completeOne(); return; }
        const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        const QByteArray body = reply->readAll();
        if (reply->error() != QNetworkReply::NoError || status < 200 || status >= 300) {
            const QJsonObject errObj = QJsonDocument::fromJson(body).object();
            QString message = errObj.value(QStringLiteral("error")).toObject()
                                  .value(QStringLiteral("message")).toString();
            if (message.isEmpty()) {
                message = reply->errorString();
            }
            publish(failureSnapshot(cfg, message, status));
            completeOne();
            return;
        }
        const QJsonObject root = QJsonDocument::fromJson(body).object();
        QuotaSnapshot snap = parseDeepSeek(cfg, root, QDateTime::currentMSecsSinceEpoch());
        snap.displayName = cfg.displayName;
        snap.configured = true;
        publish(snap);
        completeOne();
    });
}

void QuotaService::fetchGeneric(const QuotaPlatformConfig &cfg) {
    QNetworkReply *reply = m_nam->get(buildRequest(cfg, QStringLiteral("/user/balance")));
    connect(reply, &QNetworkReply::finished, this, [this, reply, cfg]() {
        reply->deleteLater();
        if (!stillCurrent(m_platforms, cfg)) { completeOne(); return; }
        const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        const QByteArray body = reply->readAll();
        if (reply->error() != QNetworkReply::NoError || status < 200 || status >= 300) {
            const QJsonObject errObj = QJsonDocument::fromJson(body).object();
            QString message = errObj.value(QStringLiteral("message")).toString();
            if (message.isEmpty()) {
                message = errObj.value(QStringLiteral("error")).toString();
            }
            if (message.isEmpty()) {
                message = reply->errorString();
            }
            publish(failureSnapshot(cfg, message, status));
            completeOne();
            return;
        }
        const QJsonObject root = QJsonDocument::fromJson(body).object();
        QuotaSnapshot snap = parseGeneric(cfg, root, QDateTime::currentMSecsSinceEpoch());
        snap.displayName = cfg.displayName;
        snap.configured = true;
        publish(snap);
        completeOne();
    });
}

QuotaSnapshot QuotaService::parseCommandCode(const QuotaPlatformConfig &cfg, const QJsonObject &credits,
                                             const QJsonObject &usage, const QJsonObject &subscriptions,
                                             qint64 nowMs) {
    QuotaSnapshot snap;
    snap.platformId = cfg.id;
    snap.displayName = cfg.displayName;
    snap.ok = true;
    snap.configured = true;
    snap.available = true;
    snap.updatedAtMs = nowMs;

    // ---- Credits: remaining balance, 5-hour and weekly windows ----
    QJsonObject root = credits;
    QJsonObject data = firstObject(root, {QStringLiteral("data"), QStringLiteral("billing")});
    if (data.isEmpty()) {
        data = root;
    }
    QJsonObject creditsObj = data.value(QStringLiteral("credits")).toObject();
    if (creditsObj.isEmpty()) {
        creditsObj = data;
    }

    double remaining = 0.0;
    bool hasRemaining = jsonNumberAny(creditsObj,
                                      {QStringLiteral("available"), QStringLiteral("remaining"),
                                       QStringLiteral("remaining_credits"), QStringLiteral("available_credits"),
                                       QStringLiteral("balance"), QStringLiteral("total_balance")},
                                      &remaining);
    if (!hasRemaining) {
        hasRemaining = jsonNumberAny(data,
                                     {QStringLiteral("available"), QStringLiteral("remaining"),
                                      QStringLiteral("remaining_credits"), QStringLiteral("available_credits"),
                                      QStringLiteral("balance"), QStringLiteral("credits")},
                                     &remaining);
    }
    double cents = 0.0;
    if (!hasRemaining && jsonNumberAny(creditsObj, {QStringLiteral("available_cents"),
                                                    QStringLiteral("remaining_cents"),
                                                    QStringLiteral("balance_cents")}, &cents)) {
        remaining = cents / 100.0;
        hasRemaining = true;
    }
    QString currency = jsonStringAny(creditsObj, {QStringLiteral("currency")});
    if (currency.isEmpty()) currency = jsonStringAny(data, {QStringLiteral("currency")});
    if (currency.isEmpty()) currency = jsonStringAny(root, {QStringLiteral("currency")});
    if (currency.isEmpty()) currency = QStringLiteral("USD");

    if (hasRemaining) {
        snap.balanceText = QStringLiteral("剩余 %1").arg(formatMoney(remaining, currency));
        if (currency.compare(QStringLiteral("USD"), Qt::CaseInsensitive) == 0
            || currency.trimmed().isEmpty()) {
            snap.balanceUsd = remaining;
        }
    }

    QJsonObject limitsObj = firstObject(data, {QStringLiteral("limits"), QStringLiteral("windows"),
                                               QStringLiteral("rate_limits"), QStringLiteral("rateLimits")});
    if (limitsObj.isEmpty()) {
        limitsObj = data;
    }

    QuotaWindow window;
    if (extractFlexibleWindow(limitsObj,
                              {QStringLiteral("five_hour"), QStringLiteral("fiveHour"),
                               QStringLiteral("rolling_5h"), QStringLiteral("rolling5h"),
                               QStringLiteral("rolling"), QStringLiteral("5h"),
                               QStringLiteral("window_5h"), QStringLiteral("short_window")},
                              QStringLiteral("5 小时滚动窗口"), nowMs, &window)) {
        snap.windows.append(window);
    }
    if (extractFlexibleWindow(limitsObj,
                              {QStringLiteral("weekly"), QStringLiteral("week"), QStringLiteral("7d"),
                               QStringLiteral("rolling_7d"), QStringLiteral("rolling7d"),
                               QStringLiteral("weekly_limit"), QStringLiteral("weeklyLimit")},
                              QStringLiteral("每周限额"), nowMs, &window)) {
        snap.windows.append(window);
    }
    if (extractFlexibleWindow(limitsObj,
                              {QStringLiteral("monthly"), QStringLiteral("month"), QStringLiteral("30d"),
                               QStringLiteral("billing_cycle")},
                              QStringLiteral("本月周期"), nowMs, &window)) {
        snap.windows.append(window);
    }

    if (snap.windows.isEmpty()) {
        QJsonArray arr = data.value(QStringLiteral("windows")).toArray();
        if (arr.isEmpty()) arr = data.value(QStringLiteral("limits")).toArray();
        if (arr.isEmpty()) arr = data.value(QStringLiteral("rate_limits")).toArray();
        for (const QJsonValue &v : arr) {
            const QJsonObject obj = v.toObject();
            QString rawName = jsonStringAny(obj, {QStringLiteral("label"), QStringLiteral("name"),
                                                  QStringLiteral("window"), QStringLiteral("type")});
            QString label = QStringLiteral("窗口");
            if (rawName.contains(QStringLiteral("5")) || rawName.contains(QStringLiteral("five"), Qt::CaseInsensitive)
                || rawName.contains(QStringLiteral("rolling"), Qt::CaseInsensitive)) {
                label = QStringLiteral("5 小时滚动窗口");
            } else if (rawName.contains(QStringLiteral("week"), Qt::CaseInsensitive)
                       || rawName.contains(QStringLiteral("7d"), Qt::CaseInsensitive)) {
                label = QStringLiteral("每周限额");
            } else if (rawName.contains(QStringLiteral("month"), Qt::CaseInsensitive)
                       || rawName.contains(QStringLiteral("30d"), Qt::CaseInsensitive)) {
                label = QStringLiteral("本月周期");
            } else if (!rawName.isEmpty()) {
                label = rawName.left(12);
            }
            QuotaWindow parsed;
            if (parseWindowObject(obj, label, nowMs, &parsed)) {
                snap.windows.append(parsed);
            }
        }
    }

    const QJsonValue explicitAvailable = creditsObj.value(QStringLiteral("is_available"));
    if (explicitAvailable.isBool()) {
        snap.available = explicitAvailable.toBool();
    }
    for (const QuotaWindow &w : snap.windows) {
        if (w.percent >= 100) {
            snap.available = false;
        }
    }

    if (!snap.windows.isEmpty()) {
        snap.primaryLabel = snap.windows.first().label;
        snap.primaryPercent = snap.windows.first().percent;
    }

    // ---- Usage summary: period spend / tokens / requests ----
    QJsonObject usageData = firstObject(usage, {QStringLiteral("data"), QStringLiteral("summary"),
                                                QStringLiteral("usage")});
    if (usageData.isEmpty()) {
        usageData = usage;
    }
    double cost = 0.0;
    QStringList spentParts;
    if (jsonNumberAny(usageData, {QStringLiteral("total_cost"), QStringLiteral("cost_usd"),
                                  QStringLiteral("spent"), QStringLiteral("total_spent"),
                                  QStringLiteral("credits_used"), QStringLiteral("used_credits"),
                                  QStringLiteral("cost")}, &cost)) {
        spentParts.append(QStringLiteral("当期已用 %1").arg(formatMoney(cost, currency)));
        if (currency.compare(QStringLiteral("USD"), Qt::CaseInsensitive) == 0
            || currency.trimmed().isEmpty()) {
            snap.spentUsd = cost;
        }
    }
    double tokens = 0.0;
    if (jsonNumberAny(usageData, {QStringLiteral("total_tokens"), QStringLiteral("tokens")}, &tokens)
        && tokens > 0) {
        spentParts.append(QStringLiteral("%1 tokens").arg(formatCompact(static_cast<qint64>(tokens))));
    }
    double requests = 0.0;
    if (jsonNumberAny(usageData, {QStringLiteral("total_requests"), QStringLiteral("requests"),
                                  QStringLiteral("request_count")}, &requests) && requests > 0) {
        spentParts.append(QStringLiteral("%1 次请求").arg(static_cast<qint64>(requests)));
    }
    snap.spentText = spentParts.join(QStringLiteral("  |  "));

    // ---- Subscriptions: tier and reset countdown ----
    const QJsonObject sub = selectSubscription(subscriptions);
    const QString rawTier = jsonStringDeep(sub, {QStringLiteral("plan_name"), QStringLiteral("planName"),
                                                 QStringLiteral("tier"), QStringLiteral("subscription_tier"),
                                                 QStringLiteral("product_name"), QStringLiteral("name"),
                                                 QStringLiteral("plan"), QStringLiteral("product")});
    snap.tierText = normalizeTierLabel(rawTier);
    if (snap.tierText.isEmpty()) {
        snap.tierText = QStringLiteral("Command Code");
    }
    const qint64 resetMs = extractTimestampMs(sub,
                                              {QStringLiteral("current_period_end"), QStringLiteral("currentPeriodEnd"),
                                               QStringLiteral("renews_at"), QStringLiteral("renewsAt"),
                                               QStringLiteral("resets_at"), QStringLiteral("resetsAt"),
                                               QStringLiteral("next_reset_at"), QStringLiteral("nextResetAt"),
                                               QStringLiteral("billing_cycle_end"), QStringLiteral("period_end")});
    if (resetMs > 0) {
        snap.resetText = formatCountdown(resetMs, nowMs);
    } else if (!snap.windows.isEmpty() && !snap.windows.first().resetText.isEmpty()) {
        snap.resetText = snap.windows.first().resetText;
    }

    if (!snap.available) {
        snap.statusText = QStringLiteral("%1 额度已触达限额").arg(snap.tierText.isEmpty()
                                                                   ? QStringLiteral("当前")
                                                                   : snap.tierText);
    } else if (!snap.errorMessage.isEmpty()) {
        snap.statusText = QStringLiteral("部分接口同步成功，其余已跳过");
    } else {
        snap.statusText = QStringLiteral("%1 实时同步正常")
                              .arg(snap.tierText.isEmpty() ? QStringLiteral("Command Code") : snap.tierText);
    }
    return snap;
}

QuotaSnapshot QuotaService::parseDeepSeek(const QuotaPlatformConfig &cfg, const QJsonObject &body, qint64 nowMs) {
    QuotaSnapshot snap;
    snap.platformId = cfg.id;
    snap.displayName = cfg.displayName;
    snap.updatedAtMs = nowMs;
    snap.raw = body;

    const bool isAvailable = body.value(QStringLiteral("is_available")).toBool(false);
    snap.available = isAvailable;
    const QJsonArray infos = body.value(QStringLiteral("balance_infos")).toArray();
    QStringList parts;
    double cnyLeft = 0.0;
    double usdLeft = 0.0;
    for (const QJsonValue &v : infos) {
        const QJsonObject info = v.toObject();
        const QString currency = info.value(QStringLiteral("currency")).toString(QStringLiteral("CNY"));
        bool ok = false;
        const double total = info.value(QStringLiteral("total_balance")).toString().toDouble(&ok);
        if (!ok) {
            continue;
        }
        if (currency.compare(QStringLiteral("USD"), Qt::CaseInsensitive) == 0) {
            usdLeft += total;
        } else {
            cnyLeft += total;
        }
        parts.append(QStringLiteral("%1 %2").arg(currency).arg(total, 0, 'f', 2));
    }
    snap.balanceText = parts.isEmpty() ? QStringLiteral("暂无余额数据") : parts.join(QStringLiteral("  |  "));
    if (usdLeft > 0.0) {
        snap.balanceUsd = usdLeft;
    }
    snap.statusText = isAvailable ? QStringLiteral("账户余额可用") : QStringLiteral("账户余额不足或被冻结");
    snap.ok = true;
    snap.configured = true;

    // DeepSeek has no percentage quota; express relative headroom against a 100-unit reference bar.
    const double totalLeft = cnyLeft + usdLeft;
    snap.primaryLabel = QStringLiteral("可用余额");
    snap.primaryPercent = totalLeft <= 0.0 ? 100 : qBound(0, static_cast<int>(100 - qMin(100.0, totalLeft)), 100);
    QuotaWindow window;
    window.label = QStringLiteral("余额健康度");
    window.percent = snap.primaryPercent;
    snap.windows.append(window);
    snap.tierText = QStringLiteral("DeepSeek API");
    return snap;
}

QuotaSnapshot QuotaService::parseGeneric(const QuotaPlatformConfig &cfg, const QJsonObject &body, qint64 nowMs) {
    QuotaSnapshot snap;
    snap.platformId = cfg.id;
    snap.displayName = cfg.displayName;
    snap.ok = true;
    snap.configured = true;
    snap.updatedAtMs = nowMs;
    snap.raw = body;

    QJsonObject data = firstObject(body, {QStringLiteral("data"), QStringLiteral("balance"),
                                          QStringLiteral("usage")});
    if (data.isEmpty()) {
        data = body;
    }

    double remaining = 0.0;
    if (jsonNumberAny(data, {QStringLiteral("remaining"), QStringLiteral("balance"),
                             QStringLiteral("available"), QStringLiteral("credits")}, &remaining)) {
        QString currency = jsonStringAny(data, {QStringLiteral("currency")});
        snap.balanceText = currency.isEmpty()
                               ? QStringLiteral("剩余 %1").arg(remaining, 0, 'f', 2)
                               : QStringLiteral("剩余 %1").arg(formatMoney(remaining, currency));
        if (currency.compare(QStringLiteral("USD"), Qt::CaseInsensitive) == 0 || currency.isEmpty()) {
            snap.balanceUsd = remaining;
        }
    }
    double spent = 0.0;
    if (jsonNumberAny(data, {QStringLiteral("spent"), QStringLiteral("cost_usd"),
                             QStringLiteral("total_spent")}, &spent)) {
        snap.spentUsd = spent;
    }

    QuotaWindow window;
    if (parseWindowObject(data, QStringLiteral("额度窗口"), nowMs, &window)) {
        snap.windows.append(window);
        snap.primaryLabel = window.label;
        snap.primaryPercent = window.percent;
    } else {
        snap.primaryLabel = QStringLiteral("剩余额度");
        snap.primaryPercent = 0;
    }

    snap.tierText = jsonStringAny(data, {QStringLiteral("plan"), QStringLiteral("tier")});
    if (snap.tierText.isEmpty()) {
        snap.tierText = QStringLiteral("自定义平台");
    }
    snap.statusText = QStringLiteral("自定义平台同步正常");
    const qint64 resetMs = extractTimestampMs(data, {QStringLiteral("resets_at"), QStringLiteral("reset_at")});
    if (resetMs > 0) {
        snap.resetText = formatCountdown(resetMs, nowMs);
    }
    return snap;
}

}  // namespace hajimi
