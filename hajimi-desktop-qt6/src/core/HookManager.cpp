#include "core/HookManager.h"

#include "core/AlertManager.h"

#include "core/SecureSecretStore.h"
#include <QDateTime>
#include <QFile>
#include <QSaveFile>
#include <QDir>
#include <QJsonDocument>
#include <QCryptographicHash>
#include <QJsonArray>
#include <QRandomGenerator>
#include <QRegularExpression>
#include <QSet>
#include <QUuid>

#include <limits>
#include <algorithm>
#include <cmath>
#include <cstring>

#ifdef Q_OS_WIN
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#endif

namespace hajimi {

namespace {

const QString kRedacted = QStringLiteral("[REDACTED]");

QString truncateChars(const QString &text, int maxChars) {
    if (text.size() <= maxChars) {
        return text;
    }
    return text.left(maxChars);
}

QString truncateUtf8(const QString &text, int maxBytes) {
    const QByteArray utf8 = text.toUtf8();
    if (utf8.size() <= maxBytes) {
        return text;
    }
    int cut = qMax(0, maxBytes);
    while (cut > 0 && (static_cast<unsigned char>(utf8.at(cut)) & 0xC0) == 0x80) {
        --cut;
    }
    return QString::fromUtf8(utf8.constData(), cut);
}

qint64 jsonIntAny(const QJsonObject &obj, const QStringList &keys, qint64 fallback = 0) {
    for (const QString &key : keys) {
        const QJsonValue value = obj.value(key);
        if (value.isDouble()) {
            return value.toInteger(fallback);
        }
        if (value.isString()) {
            bool ok = false;
            const qint64 parsed = value.toString().toLongLong(&ok);
            if (ok) {
                return parsed;
            }
        }
    }
    return fallback;
}

void readTaskFields(HookEventRecord &rec, const QJsonObject &obj) {
    auto label = [&](const QString &key) {
        return HookManager::redactSensitiveText(obj.value(key).toString()).simplified().left(100);
    };
    auto tokens = [&](const QString &key) {
        return qBound<qint64>(0, obj.value(key).toInteger(), 1000000000000LL);
    };
    rec.taskId = label("task_id");
    rec.sessionId = label("session_id");
    rec.model = label("model");
    rec.inputTokens = tokens("input_tokens");
    rec.outputTokens = tokens("output_tokens");
    rec.cacheReadTokens = tokens("cache_read_tokens");
    rec.costUsd = qBound(0., obj.value("cost_usd").toDouble(), 1000000.);
}

}  // namespace

QString hookEventStateToWireName(HookEventState state) {
    switch (state) {
        case HookEventState::Completed: return QStringLiteral("completed");
        case HookEventState::WaitingInput: return QStringLiteral("waiting_input");
        case HookEventState::Failed: return QStringLiteral("failed");
        case HookEventState::Running:
        default: return QStringLiteral("running");
    }
}

HookEventState hookEventStateFromWireName(const QString &name, bool *ok) {
    const QString wire = name.trimmed().toLower();
    if (ok) {
        *ok = true;
    }
    if (wire == QStringLiteral("running")) return HookEventState::Running;
    if (wire == QStringLiteral("completed")) return HookEventState::Completed;
    if (wire == QStringLiteral("waiting_input")) return HookEventState::WaitingInput;
    if (wire == QStringLiteral("failed")) return HookEventState::Failed;
    if (ok) {
        *ok = false;
    }
    return HookEventState::Running;
}

QString HookEventRecord::displaySummary() const {
    if (!summary.startsWith("X3M1|")) return summary;
    static const QRegularExpression card(
        R"(^X3M1\|(DSH|Codex)\|([0-9a-f]{16})\|([0-9a-f]{4})\|(approval|question|done|error|interrupted)\|(shell|edit|mcp|other)\|[0-9]{1,12}$)");
    const auto m = card.match(summary);
    if (!m.hasMatch() || m.captured(1) != source || "x3mini-" + m.captured(2) != eventId
        || taskId != eventId || sessionId != m.captured(3)) return summary;
    const auto kind = m.captured(4);
    if (kind == "approval" && state == HookEventState::WaitingInput) {
        const auto tool = m.captured(5);
        const QString label = tool == "shell" ? "运行命令" : tool == "edit" ? "编辑文件"
                            : tool == "mcp" ? "调用工具" : "工具操作";
        return QStringLiteral("%1 · 请在 %2 核对").arg(label, source);
    }
    if (kind == "question" && state == HookEventState::WaitingInput)
        return QStringLiteral("请在 %1 回答问题").arg(source);
    if (kind == "done" && state == HookEventState::Completed)
        return QStringLiteral("回合结束 · 请在 %1 查看结果").arg(source);
    if (state == HookEventState::Failed) {
        if (kind == "error") return QStringLiteral("任务出错 · 请在 %1 查看详情").arg(source);
        if (kind == "interrupted") return QStringLiteral("任务中断 · 请在 %1 查看详情").arg(source);
    }
    return summary;
}

QJsonObject HookEventRecord::toJson() const {
    QJsonObject obj;
    obj.insert(QStringLiteral("event_id"), eventId);
    obj.insert(QStringLiteral("source"), source);
    obj.insert("task_id", taskId);
    obj.insert("session_id", sessionId);
    obj.insert("model", model);
    obj.insert("input_tokens", inputTokens);
    obj.insert("output_tokens", outputTokens);
    obj.insert("cache_read_tokens", cacheReadTokens);
    obj.insert("cost_usd", costUsd);
    obj.insert(QStringLiteral("state"), hookEventStateToWireName(state));
    obj.insert(QStringLiteral("title"), title);
    obj.insert(QStringLiteral("summary"), summary);
    QJsonArray tails;
    for (const QString &line : tailLines) {
        tails.append(line);
    }
    obj.insert(QStringLiteral("tail_lines"), tails);
    obj.insert(QStringLiteral("pid"), static_cast<double>(pid));
    obj.insert(QStringLiteral("duration_sec"), durationSec);
    obj.insert(QStringLiteral("allow_stop"), allowStop);
    obj.insert("allow_pause", allowPause);
    obj.insert("paused", paused);
    obj.insert(QStringLiteral("ts"), static_cast<double>(tsMs));
    obj.insert(QStringLiteral("acknowledged"), acknowledged);
    return obj;
}

HookEventRecord HookEventRecord::fromJson(const QJsonObject &obj) {
    HookEventRecord rec;
    rec.eventId = obj.value(QStringLiteral("event_id")).toString().trimmed().left(80);
    readTaskFields(rec, obj);
    rec.source = obj.value(QStringLiteral("source")).toString().trimmed().left(64);
    bool stateOk = false;
    rec.state = hookEventStateFromWireName(obj.value(QStringLiteral("state")).toString(), &stateOk);
    if (!stateOk) {
        rec.state = HookEventState::Running;
    }
    rec.title = obj.value(QStringLiteral("title")).toString().left(HookManager::kMaxTitleChars);
    rec.summary = obj.value(QStringLiteral("summary")).toString().left(HookManager::kMaxSummaryChars);
    for (const QJsonValue &value : obj.value(QStringLiteral("tail_lines")).toArray()) {
        if (rec.tailLines.size() >= HookManager::kMaxTailLines) {
            break;
        }
        rec.tailLines.append(value.toString());
    }
    rec.pid = jsonIntAny(obj, {QStringLiteral("pid")}, 0);
    rec.durationSec = static_cast<int>(jsonIntAny(obj, {QStringLiteral("duration_sec"), QStringLiteral("durationSec")}, 0));
    rec.allowPause = obj.value("allow_pause").toBool();
    rec.paused = rec.allowPause && obj.value("paused").toBool();
    rec.allowStop = obj.value(QStringLiteral("allow_stop")).toBool(false);
    rec.tsMs = jsonIntAny(obj, {QStringLiteral("ts"), QStringLiteral("ts_ms")}, 0);
    rec.acknowledged = obj.value(QStringLiteral("acknowledged")).toBool(false);
    return rec;
}

HookManager::HookManager(QObject *parent) : QObject(parent) {
    qRegisterMetaType<HookEventRecord>("hajimi::HookEventRecord");
}

QString HookManager::redactSensitiveText(const QString &text) {
    static const QRegularExpression kDpapi(QStringLiteral(R"(dpapi:v1:\S+)"));
    static const QRegularExpression kSk(QStringLiteral(R"(sk-[A-Za-z0-9_-]{12,})"));
    static const QRegularExpression kBearer(QStringLiteral(R"(Bearer\s+\S+)"),
                                             QRegularExpression::CaseInsensitiveOption);
    static const QRegularExpression kKeyValue(
        QStringLiteral(R"((?i)(token|api[_-]?key|secret|password)\s*[:=]\s*\S+)"));

    QString result = text;
    result.replace(kDpapi, kRedacted);
    result.replace(kSk, kRedacted);
    result.replace(kBearer, kRedacted);
    result.replace(kKeyValue, kRedacted);
    return result;
}

HookEventRecord HookManager::sanitizeAndParseEvent(const QJsonObject &raw, QString *errorOut) {
    if (errorOut) {
        errorOut->clear();
    }
    HookEventRecord rec;

    readTaskFields(rec, raw);
    const QString stateWire = raw.value(QStringLiteral("state")).toString().trimmed();
    bool stateOk = false;
    rec.state = hookEventStateFromWireName(stateWire, &stateOk);
    if (!stateOk) {
        if (errorOut) {
            *errorOut = QStringLiteral("state 仅允许 running / completed / waiting_input / failed");
        }
        return rec;
    }

    rec.title = redactSensitiveText(raw.value(QStringLiteral("title")).toString()).trimmed();
    if (rec.title.isEmpty()) {
        if (errorOut) {
            *errorOut = QStringLiteral("title 不能为空");
        }
        return rec;
    }
    rec.title = truncateChars(rec.title, kMaxTitleChars);
    rec.summary = truncateChars(redactSensitiveText(raw.value(QStringLiteral("summary")).toString()).trimmed(),
                                kMaxSummaryChars);

    rec.source = truncateChars(
        redactSensitiveText(raw.value(QStringLiteral("source")).toString()).trimmed(), 64);
    if (rec.source.isEmpty()) {
        rec.source = QStringLiteral("local");
    }

    QStringList rawTails;
    const QJsonValue tailValue = raw.value(QStringLiteral("tail_lines"));
    if (tailValue.isArray()) {
        for (const QJsonValue &value : tailValue.toArray()) {
            if (value.isString()) {
                rawTails.append(value.toString());
            }
        }
    } else if (tailValue.isString()) {
        rawTails = tailValue.toString().split(QLatin1Char('\n'));
    }

    int usedBytes = 0;
    for (const QString &rawLine : rawTails) {
        if (rec.tailLines.size() >= kMaxTailLines || usedBytes >= kMaxTailBytes) {
            break;
        }
        QString line = redactSensitiveText(rawLine);
        line.remove(QLatin1Char('\r'));
        int remaining = kMaxTailBytes - usedBytes;
        if (!rec.tailLines.isEmpty()) {
            remaining -= 1;  // newline separator
        }
        if (remaining <= 0) {
            break;
        }
        const QByteArray encoded = line.toUtf8();
        if (encoded.size() > remaining) {
            line = truncateUtf8(line, remaining);
        }
        rec.tailLines.append(line);
        usedBytes += line.toUtf8().size() + (rec.tailLines.size() > 1 ? 1 : 0);
    }

    rec.eventId = truncateChars(raw.value(QStringLiteral("event_id")).toString().trimmed(), 80);
    if (rec.eventId.isEmpty()) {
        rec.eventId = truncateChars(raw.value(QStringLiteral("id")).toString().trimmed(), 80);
    }
    if (rec.eventId.isEmpty()) {
        rec.eventId = QUuid::createUuid().toString(QUuid::WithoutBraces);
    }

    static const QRegularExpression validId("^[A-Za-z0-9._:-]{1,80}$");
    if (!validId.match(rec.eventId).hasMatch() || redactSensitiveText(rec.eventId) != rec.eventId)
        rec.eventId = QUuid::createUuid().toString(QUuid::WithoutBraces);

    rec.pid = qMax<qint64>(0, jsonIntAny(raw, {QStringLiteral("pid")}, 0));
    rec.durationSec = static_cast<int>(qBound<qint64>(
        qint64(0), jsonIntAny(raw, {QStringLiteral("duration_sec"), QStringLiteral("durationSec")}, 0), qint64(7 * 24 * 3600)));
    // Cooperative control only. Never suspend an OS process or trust an incoming paused bit.
    rec.allowPause = raw.value("allow_pause").toBool() && !rec.taskId.isEmpty()
                     && rec.state == HookEventState::Running;
    rec.allowStop = raw.value(QStringLiteral("allow_stop")).toBool(false)
                    || raw.value(QStringLiteral("allowStop")).toBool(false);
    rec.tsMs = jsonIntAny(raw, {QStringLiteral("ts"), QStringLiteral("ts_ms")}, 0);
    if (rec.tsMs <= 0) {
        rec.tsMs = QDateTime::currentMSecsSinceEpoch();
    }
    rec.acknowledged = raw.value(QStringLiteral("acknowledged")).toBool(false);
    return rec;
}

void HookManager::setRateLimit(int maxRequests, int windowMs) {
    m_rateLimitMax = qMax(1, maxRequests);
    m_rateWindowMs = qMax(1000, windowMs);
}

bool HookManager::consumeRateSlot(qint64 nowMs, int *retryAfterSec) {
    if (retryAfterSec) {
        *retryAfterSec = 0;
    }
    const qint64 cutoff = nowMs - m_rateWindowMs;
    while (!m_rateTimestamps.isEmpty() && m_rateTimestamps.first() <= cutoff) {
        m_rateTimestamps.removeFirst();
    }
    if (m_rateTimestamps.size() >= m_rateLimitMax) {
        if (retryAfterSec && !m_rateTimestamps.isEmpty()) {
            const qint64 waitMs = m_rateTimestamps.first() + m_rateWindowMs - nowMs;
            *retryAfterSec = qMax(1, static_cast<int>((waitMs + 999) / 1000));
        }
        return false;
    }
    m_rateTimestamps.append(nowMs);
    return true;
}

bool HookManager::recordEvent(const QJsonObject &raw, QString *errorOut, int *retryAfterSec) {
    const qint64 nowMs = QDateTime::currentMSecsSinceEpoch();
    if (!consumeRateSlot(nowMs, retryAfterSec)) {
        if (errorOut) {
            *errorOut = QStringLiteral("事件提交过于频繁，请稍后重试");
        }
        return false;
    }
    if (retryAfterSec) {
        *retryAfterSec = 0;
    }

    QString parseError;
    HookEventRecord record = sanitizeAndParseEvent(raw, &parseError);
    if (record.title.isEmpty()) {
        if (errorOut) {
            *errorOut = parseError.isEmpty() ? QStringLiteral("无效的 hook 事件") : parseError;
        }
        return false;
    }

    // Each task update carries a cumulative snapshot. Close stale actions, including stop permission.
    if (!record.taskId.isEmpty()) {
        const auto previous = m_events;
        for (const auto &prior : previous) {
            if (prior.taskId == record.taskId && prior.source == record.source && !prior.acknowledged) {
                if (record.allowPause && prior.paused) record.paused = true;
                ackRecords(prior.eventId, false);
            }
        }
    }
    for (qsizetype i = m_events.size(); i > 0; --i)
        if (m_events.at(i - 1).eventId == record.eventId) m_events.removeAt(i - 1);
    appendEvent(record);
    updateUsage(record);
    raiseAlertForEvent(record);
    emit hookEventRecorded(record);
    recomputePulseAndNotify();
    if (errorOut) {
        errorOut->clear();
    }
    return true;
}

void HookManager::openUsageLedger(const QString &dir) {
    if (!SecureSecretStore::isOsBacked()) return;
    const QString path = QDir(dir).filePath("task-usage.enc");
    QFile file(path);
    if (file.exists()) {
        if (file.size() > 4 * 1024 * 1024 || !file.open(QIODevice::ReadOnly)) return;
        const auto blob = QString::fromUtf8(file.readAll());
        if (!SecureSecretStore::isEncrypted(blob)) return;
        const auto data = QJsonDocument::fromJson(SecureSecretStore::decryptString(blob).toUtf8());
        if (!data.isObject()) return;
        m_usageLedger = data.object();
    }
    m_ledgerPath = path;
}

void HookManager::updateUsage(const HookEventRecord &r) {
    const auto id = r.source + QChar(0) + (r.taskId.isEmpty() ? r.eventId : r.taskId);
    const QString key = QString::fromLatin1(QCryptographicHash::hash(id.toUtf8(), QCryptographicHash::Sha256).toHex());
    const qint64 today = QDate::currentDate().toJulianDay();
    // No titles, prompts, session names, process IDs or tail lines are persisted.
    m_usageLedger.insert(key, QJsonObject{{"d", today}, {"i", r.inputTokens}, {"o", r.outputTokens},
        {"c", r.cacheReadTokens}, {"usd", r.costUsd}, {"t", QDateTime::currentMSecsSinceEpoch()}});
    QString oldest;
    qint64 oldestTime = std::numeric_limits<qint64>::max();
    for (const auto &k : m_usageLedger.keys()) {
        const auto row = m_usageLedger.value(k).toObject();
        if (row.value("d").toInteger() < today - 6) {
            m_usageLedger.remove(k);
        } else if (row.value("t").toInteger() < oldestTime) {
            oldestTime = row.value("t").toInteger();
            oldest = k;
        }
    }
    if (m_usageLedger.size() > 2048) m_usageLedger.remove(oldest);
    if (m_ledgerPath.isEmpty()) return;
    const auto encrypted = SecureSecretStore::encryptString(
        QString::fromUtf8(QJsonDocument(m_usageLedger).toJson(QJsonDocument::Compact)));
    if (!SecureSecretStore::isEncrypted(encrypted)) return;
    QSaveFile file(m_ledgerPath);
    const auto bytes = encrypted.toUtf8();
    if (file.open(QIODevice::WriteOnly) && file.write(bytes) == bytes.size()) file.commit();
}

QJsonObject HookManager::usageTotals(int days) const {
    const qint64 today = QDate::currentDate().toJulianDay();
    qint64 input = 0, output = 0, cached = 0;
    int count = 0;
    double cost = 0;
    for (const auto &value : m_usageLedger) {
        const auto row = value.toObject();
        const auto age = today - row.value("d").toInteger();
        if (age < 0 || age >= qBound(1, days, 7)) continue;
        ++count;
        input += row.value("i").toInteger();
        output += row.value("o").toInteger();
        cached += row.value("c").toInteger();
        cost += row.value("usd").toDouble();
    }
    return {{"count",count},{"input_tokens",input},{"output_tokens",output},
            {"cache_read_tokens",cached},{"cost_usd",cost}};
}

void HookManager::appendEvent(const HookEventRecord &record) {
    m_events.prepend(record);
    while (m_events.size() > kMaxRecentEvents) {
        m_events.removeLast();
    }
}

QJsonObject HookManager::eventsPayload() const {
    QJsonArray arr;
    for (const HookEventRecord &record : m_events) {
        arr.append(record.toJson());
    }
    QJsonObject payload;
    payload.insert(QStringLiteral("count"), m_events.size());
    payload.insert("today", usageTotals(1));
    payload.insert("week", usageTotals(7));
    payload.insert(QStringLiteral("events"), arr);
    bool active = false;
    bool ready = false;
    bool critical = false;
    computePulseFlags(active, ready, critical);
    payload.insert(QStringLiteral("has_active"), active);
    payload.insert(QStringLiteral("has_ready"), ready);
    payload.insert(QStringLiteral("has_critical"), critical);
    return payload;
}

void HookManager::computePulseFlags(bool &hasActive, bool &hasReady, bool &hasCritical) const {
    hasActive = false;
    hasReady = false;
    hasCritical = false;
    for (const HookEventRecord &record : m_events) {
        if (record.acknowledged) {
            continue;
        }
        switch (record.state) {
            case HookEventState::Running: hasActive = true; break;
            case HookEventState::Completed:
            case HookEventState::WaitingInput: hasReady = true; break;
            case HookEventState::Failed: hasCritical = true; break;
        }
    }
}

void HookManager::recomputePulseAndNotify() {
    bool active = false;
    bool ready = false;
    bool critical = false;
    computePulseFlags(active, ready, critical);
    if (active == m_lastActive && ready == m_lastReady && critical == m_lastCritical) {
        return;
    }
    m_lastActive = active;
    m_lastReady = ready;
    m_lastCritical = critical;
    emit pulseFlagsChanged(active, ready, critical);
}

void HookManager::raiseAlertForEvent(const HookEventRecord &record) {
    if (!m_alertManager) {
        return;
    }
    const QString label = record.title;
    const QString detail = record.summary.isEmpty()
                               ? QStringLiteral("来源：%1，状态：%2")
                                     .arg(record.source, hookEventStateToWireName(record.state))
                               : record.displaySummary();
    switch (record.state) {
        case HookEventState::Failed:
            m_alertManager->raise(AlertSeverity::Critical, AlertSource::Hook,
                                  QStringLiteral("本地钩子失败：%1").arg(label), detail,
                                  QStringLiteral("hook:%1:failed").arg(record.eventId));
            break;
        case HookEventState::WaitingInput:
            m_alertManager->raise(AlertSeverity::Warning, AlertSource::Hook,
                                  QStringLiteral("本地钩子等待输入：%1").arg(label), detail,
                                  QStringLiteral("hook:%1:waiting").arg(record.eventId));
            break;
        case HookEventState::Completed:
            m_alertManager->raise(AlertSeverity::Info, AlertSource::Hook,
                                  QStringLiteral("本地钩子完成：%1").arg(label), detail,
                                  QStringLiteral("hook:%1:completed").arg(record.eventId));
            break;
        case HookEventState::Running:
            break;
    }
}

void HookManager::ackRecords(const QString &eventId, bool all) {
    for (HookEventRecord &record : m_events) {
        if (record.acknowledged) {
            continue;
        }
        if (all || record.eventId == eventId) {
            record.acknowledged = true;
            record.paused = false;
            emit eventAcknowledged(record.eventId);
            if (m_alertManager) {
                const auto alerts = m_alertManager->activeRecords();
                for (const auto &a : alerts) {
                    if (a.source == AlertSource::Hook && a.dedupKey.section(':',0,-2) == "hook:" + record.eventId)
                        m_alertManager->acknowledge(a.id);
                }
            }
        }
    }
    recomputePulseAndNotify();
}

bool HookManager::executeAction(const QString &action, const QJsonObject &payload, QString *messageOut) {
    const QString act = action.trimmed();
    auto finish = [&](bool success, const QString &message) {
        if (messageOut) {
            *messageOut = message;
        }
        emit hookActionExecuted(act, success, message);
        return success;
    };

    if (act == "pause_task" || act == "resume_task") {
        const auto id = payload.value("event_id").toString();
        if (id.isEmpty() || id.size() > 80) return finish(false, "请指定任务事件");
        for (auto &record : m_events) {
            if (record.eventId != id || record.acknowledged || !record.allowPause ||
                record.state != HookEventState::Running) continue;
            const bool paused = act == "pause_task";
            if (paused != record.paused) {
                record.paused = paused;
                const auto snapshot = record;
                emit hookEventRecorded(snapshot);
            }
            return finish(true, paused ? "已请求暂停，等待脚本检查" : "已解除暂停请求");
        }
        return finish(false, "任务已结束或未启用协作暂停");
    }

    if (act == QStringLiteral("ack_event")) {
        const QString eventId = payload.value(QStringLiteral("event_id")).toString().trimmed();
        const bool all = payload.value(QStringLiteral("all")).toBool(false) || eventId.isEmpty();
        bool found = all;
        if (!all) {
            for (const HookEventRecord &record : m_events) {
                if (record.eventId == eventId) {
                    found = true;
                    break;
                }
            }
        }
        if (!found) {
            return finish(false, QStringLiteral("未找到待确认事件"));
        }
        ackRecords(eventId, all);
        bool active = false;
        bool ready = false;
        bool critical = false;
        computePulseFlags(active, ready, critical);
        if (!active && !ready && !critical) {
            return finish(true, QStringLiteral("事件已确认，脉搏已复位为 CALM"));
        }
        return finish(true, QStringLiteral("事件已确认"));
    }

    if (act == QStringLiteral("privacy_shield")) {
        const bool enabled = payload.contains(QStringLiteral("enabled"))
                                 ? payload.value(QStringLiteral("enabled")).toBool(true)
                                 : true;
        emit privacyShieldRequested(enabled);
        return finish(true, QStringLiteral("已请求开启隐私护盾"));
    }

    if (act == QStringLiteral("lock_screen")) {
        const bool ok = m_lockScreenCallback ? m_lockScreenCallback() : defaultLockScreen();
        emit lockScreenRequested();
        return finish(ok, ok ? QStringLiteral("已锁定屏幕") : QStringLiteral("锁定屏幕失败"));
    }

    if (act == QStringLiteral("terminate_pid")) {
        const QJsonValue confirmedValue = payload.value(QStringLiteral("confirmed"));
        const bool confirmed = confirmedValue.isBool() && confirmedValue.toBool();
        const qint64 pid = static_cast<qint64>(payload.value(QStringLiteral("pid")).toDouble(0));
        if (!confirmed || pid <= 0) {
            return finish(false, QStringLiteral("终止进程必须显式 confirmed=true 且 pid 有效"));
        }
        HookEventRecord target;
        bool found = false;
        for (const HookEventRecord &record : m_events) {
            if (record.pid == pid && record.allowStop && !record.acknowledged
                && record.state == HookEventState::Running) {
                target = record;
                found = true;
                break;
            }
        }
        if (!found) {
            return finish(false, QStringLiteral("目标 PID 未在本机显式 allow_stop 活跃事件中注册"));
        }
        const bool ok = m_terminateProcessCallback ? m_terminateProcessCallback(pid)
                                                    : defaultTerminateProcess(pid);
        return finish(ok, ok ? QStringLiteral("已受控结束进程 %1").arg(pid)
                             : QStringLiteral("结束进程 %1 失败").arg(pid));
    }

    return finish(false, QStringLiteral("动作不在白名单内，已拒绝"));
}

bool HookManager::defaultLockScreen() const {
#ifdef Q_OS_WIN
    return LockWorkStation() != FALSE;
#else
    return false;
#endif
}

bool HookManager::defaultTerminateProcess(qint64 pid) const {
#ifdef Q_OS_WIN
    if (pid <= 0 || pid > 0xFFFFFFFFLL) {
        return false;
    }
    HANDLE handle = OpenProcess(PROCESS_TERMINATE | PROCESS_QUERY_LIMITED_INFORMATION, FALSE,
                                static_cast<DWORD>(pid));
    if (!handle) {
        return false;
    }
    const BOOL terminated = TerminateProcess(handle, 1);
    CloseHandle(handle);
    return terminated != FALSE;
#else
    Q_UNUSED(pid);
    return false;
#endif
}

}  // namespace hajimi
