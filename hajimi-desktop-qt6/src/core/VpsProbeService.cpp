#include "core/VpsProbeService.h"

#include <QCryptographicHash>
#include <QDateTime>
#include <QElapsedTimer>
#include <QJsonArray>
#include <QJsonDocument>
#include <QMessageAuthenticationCode>
#include <QNetworkReply>
#include <QUrl>

#include <cmath>
namespace hajimi {

namespace {

double jsonDouble(const QJsonObject &obj, const QStringList &keys, double fallback = 0.0) {
    for (const QString &key : keys) {
        const QJsonValue v = obj.value(key);
        if (v.isDouble()) return v.toDouble();
        if (v.isString()) {
            bool ok = false;
            const double parsed = v.toString().toDouble(&ok);
            if (ok) return parsed;
        }
    }
    return fallback;
}

QString jsonString(const QJsonObject &obj, const QStringList &keys) {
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

QString formatUptime(double uptimeSeconds) {
    if (uptimeSeconds <= 0) {
        const double days = 0;
        Q_UNUSED(days);
        return QString();
    }
    const qint64 total = static_cast<qint64>(uptimeSeconds);
    const qint64 days = total / 86400;
    const qint64 hours = (total % 86400) / 3600;
    if (days > 0) {
        return QStringLiteral("%1 天 %2 小时").arg(days).arg(hours);
    }
    const qint64 minutes = (total % 3600) / 60;
    return QStringLiteral("%1 小时 %2 分").arg(hours).arg(minutes);
}

/** Normalizes a 0..1 ratio into a 0..100 percentage, leaving already-scaled values untouched. */
double toPercent(double value) {
    if (value > 0.0 && value <= 1.0) {
        return value * 100.0;
    }
    return qBound(0.0, value, 100.0);
}

}  // namespace

double VpsProbeService::normalizePercent(double raw) {
    return toPercent(raw);
}

VpsProbeService::VpsProbeService(QObject *parent) : QObject(parent), m_nam(new QNetworkAccessManager(this)) {
    m_autoTimer = new QTimer(this);
    m_autoTimer->setTimerType(Qt::VeryCoarseTimer);
    connect(m_autoTimer, &QTimer::timeout, this, [this]() {
        if (!m_nodes.isEmpty()) {
            probeAll();
        }
    });
}

void VpsProbeService::setAutoRefreshSeconds(int seconds) {
    const int bounded = (seconds == 0 || seconds == 15 || seconds == 30 || seconds == 60) ? seconds : 30;
    m_autoRefreshSeconds = bounded;
    if (!m_autoTimer) {
        return;
    }
    if (bounded > 0) {
        m_autoTimer->start(bounded * 1000);
        if (!m_initialRefreshScheduled) {
            m_initialRefreshScheduled = true;
            // 启动后 1.5 秒静默首轮刷新，避免与窗口构建/动画抢主线程。
            QTimer::singleShot(1500, this, [this]() {
                if (!m_nodes.isEmpty() && m_autoRefreshSeconds > 0) {
                    probeAll();
                }
            });
        }
    } else {
        m_autoTimer->stop();
    }
}

void VpsProbeService::setAutoRefreshEnabled(bool enabled) {
    setAutoRefreshSeconds(enabled ? (m_autoRefreshSeconds > 0 ? m_autoRefreshSeconds : 30) : 0);
}

void VpsProbeService::requestProbeIfStale(int staleMs) {
    if (m_nodes.isEmpty()) {
        return;
    }
    const qint64 nowMs = QDateTime::currentMSecsSinceEpoch();
    const qint64 reference = qMax(m_lastProbeStartedMs, m_lastProbeFinishedMs);
    if (reference <= 0 || (nowMs - reference) >= staleMs) {
        probeAll();
    }
}

void VpsProbeService::beginProbeRound() {
    m_lastProbeStartedMs = QDateTime::currentMSecsSinceEpoch();
}

void VpsProbeService::endProbeRoundIfIdle() {
    if (m_probesInFlight > 0) {
        return;
    }
    m_lastProbeFinishedMs = QDateTime::currentMSecsSinceEpoch();
    emit probeRoundFinished();
}

void VpsProbeService::setNodes(const QList<VpsNodeConfig> &nodes) {
    m_nodes = nodes;
    QHash<QString, VpsNodeSnapshot> next;
    for (const VpsNodeConfig &node : nodes) {
        VpsNodeSnapshot snap = m_snapshots.value(node.id);
        if (snap.nodeId.isEmpty()) {
            snap.nodeId = node.id;
            snap.statusText();
        }
        snap.name = node.name;
        snap.baseUrl = node.baseUrl;
        next.insert(node.id, snap);
    }
    m_snapshots = next;
}

void VpsProbeService::publish(const VpsNodeSnapshot &snapshot) {
    m_snapshots.insert(snapshot.nodeId, snapshot);
    emit snapshotUpdated(snapshot);
}

QNetworkRequest VpsProbeService::buildRequest(const VpsNodeConfig &node) const {
    QString base = node.baseUrl.trimmed();
    while (base.endsWith(QLatin1Char('/'))) {
        base.chop(1);
    }
    QNetworkRequest request(QUrl(base + QStringLiteral("/status")));
    request.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::ManualRedirectPolicy);
    request.setRawHeader("Accept", "application/json");
    request.setRawHeader("User-Agent", "HajimiDesktop/1.0 (read-only probe)");
    request.setTransferTimeout(8000);
    request = applyAuthHeaders(node, request, QDateTime::currentSecsSinceEpoch());
    // Operator-configured SPKI-style pin is verified in the sslErrors handler below.
    return request;
}

QByteArray VpsProbeService::computeHmacSignature(const QString &secret, qint64 unixTsSec) {
    const QByteArray message = QByteArrayLiteral("GET:") + QByteArray::number(unixTsSec);
    return QMessageAuthenticationCode::hash(message, secret.toUtf8(), QCryptographicHash::Sha256).toHex().toLower();
}

QNetworkRequest VpsProbeService::applyAuthHeaders(const VpsNodeConfig &node, QNetworkRequest request,
                                                  qint64 unixTsSec) {
    const QString token = node.bearerToken.trimmed();
    if (!token.isEmpty()) {
        request.setRawHeader("Authorization", QByteArray("Bearer ") + token.toUtf8());
    }
    const QString secret = node.hmacSecret.trimmed();
    if (!secret.isEmpty()) {
        const QByteArray ts = QByteArray::number(unixTsSec);
        request.setRawHeader("X-Hajimi-Timestamp", ts);
        request.setRawHeader("X-Hajimi-Signature", computeHmacSignature(secret, unixTsSec));
    }
    return request;
}

void VpsProbeService::probeAll() {
    bool any = false;
    for (const VpsNodeConfig &node : m_nodes) {
        if (node.enabled) {
            any = true;
            probeNode(node.id);
        }
    }
    if (!any) {
        // 无启用节点也要推进时间戳，避免页面每次切入都重复空刷新。
        beginProbeRound();
        endProbeRoundIfIdle();
    }
}

void VpsProbeService::probeNode(const QString &nodeId) {
    const VpsNodeConfig *target = nullptr;
    for (const VpsNodeConfig &node : m_nodes) {
        if (node.id == nodeId) {
            target = &node;
            break;
        }
    }
    if (!target) {
        return;
    }
    const VpsNodeConfig node = *target;
    const VpsNodeSnapshot previous = m_snapshots.value(node.id);

    beginProbeRound();
    ++m_probesInFlight;

    QNetworkRequest request = buildRequest(node);
    auto *timer = new QElapsedTimer();
    timer->start();
    QNetworkReply *reply = m_nam->get(request);

    connect(reply, &QNetworkReply::sslErrors, reply, [reply, node](const QList<QSslError> &errors) {
        const QSslCertificate peer = reply->sslConfiguration().peerCertificate();
        const QString actual = QString::fromLatin1(peer.digest(QCryptographicHash::Sha256).toHex()).toLower();
        const QString expected = node.certFingerprintSha256.trimmed().toLower();
        if (!expected.isEmpty() && actual == expected) {
            reply->ignoreSslErrors();
            return;
        }
        Q_UNUSED(errors);
        // With no configured pin we still require a valid chain; Qt reports it as an error either way.
    });

    connect(reply, &QNetworkReply::finished, this, [this, reply, node, timer, previous]() {
        const int latencyMs = static_cast<int>(timer->elapsed());
        delete timer;
        reply->deleteLater();
        if (m_probesInFlight > 0) {
            --m_probesInFlight;
        }

        const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        const QByteArray body = reply->readAll();
        if (reply->error() != QNetworkReply::NoError && status == 0) {
            VpsNodeSnapshot snap;
            snap.nodeId = node.id;
            snap.name = node.name;
            snap.baseUrl = node.baseUrl;
            snap.ok = false;
            snap.httpStatus = 0;
            snap.latencyMs = latencyMs;
            snap.errorMessage = reply->errorString();
            snap.probedAtMs = QDateTime::currentMSecsSinceEpoch();
            publish(snap);
            evaluateAlerts(previous, snap);
            endProbeRoundIfIdle();
            return;
        }

        const QJsonObject root = QJsonDocument::fromJson(body).object();
        VpsNodeSnapshot snap = parseStatusPayload(node, root, latencyMs, status);
        publish(snap);
        evaluateAlerts(previous, snap);
        endProbeRoundIfIdle();
    });
}

void VpsProbeService::evaluateAlerts(const VpsNodeSnapshot &previous, const VpsNodeSnapshot &current) {
    const QString nodeLabel = current.name.isEmpty() ? QStringLiteral("VPS 节点") : current.name;
    const QString baseKey = QStringLiteral("vps:%1").arg(current.nodeId);

    if (!current.ok) {
        if (current.authFailed()) {
            emit vpsAlertTriggered(
                AlertSeverity::Error, QStringLiteral("%1 探针鉴权失败").arg(nodeLabel),
                QStringLiteral("只读令牌被拒绝（HTTP %1）。请在节点设置中更新 Bearer Token 后重试。")
                    .arg(current.httpStatus),
                baseKey + QStringLiteral(":auth"));
        } else {
            emit vpsAlertTriggered(
                AlertSeverity::Error, QStringLiteral("%1 探针离线").arg(nodeLabel),
                QStringLiteral("本次探测失败：%1。将按自动刷新间隔持续重试。")
                    .arg(current.errorMessage.isEmpty() ? QStringLiteral("无法连接") : current.errorMessage),
                baseKey + QStringLiteral(":offline"));
        }
        return;
    }

    // 从在线变为在线但出现已停止的服务：仅对“本轮新掉线”的服务告警，避免恢复后重复。
    QHash<QString, bool> previousOnline;
    for (const VpsServiceEntry &svc : previous.services) {
        previousOnline.insert(svc.name, svc.online);
    }
    for (const VpsServiceEntry &svc : current.services) {
        if (svc.online) {
            continue;
        }
        const auto it = previousOnline.constFind(svc.name);
        const bool wasOnline = it != previousOnline.constEnd() && it.value();
        if (previous.ok && wasOnline) {
            emit vpsAlertTriggered(
                AlertSeverity::Error, QStringLiteral("%1 服务掉线").arg(nodeLabel),
                QStringLiteral("已监测服务「%1」从在线变为离线（当前状态 %2）。")
                    .arg(svc.name, svc.status.isEmpty() ? QStringLiteral("已停止") : svc.status),
                baseKey + QStringLiteral(":svc:") + svc.name);
        }
    }

    for (const VpsCardEntry &card : current.cards) {
        if (!card.hasStatus) {
            continue;
        }
        const QString status = card.status.trimmed().toLower();
        if (status != QStringLiteral("error") && status != QStringLiteral("warn")) {
            continue;
        }
        const AlertSeverity severity =
            status == QStringLiteral("error") ? AlertSeverity::Error : AlertSeverity::Warning;
        const QString label = card.displayText().isEmpty() ? QStringLiteral("自定义卡片") : card.displayText();
        emit vpsAlertTriggered(
            severity, QStringLiteral("%1 监测项异常").arg(nodeLabel),
            QStringLiteral("探针自定义卡片「%1」状态为 %2。").arg(label, status),
            baseKey + QStringLiteral(":card:") + card.title + QLatin1Char('|') + card.value);
    }
}

VpsNodeSnapshot VpsProbeService::parseStatusPayload(const VpsNodeConfig &node, const QJsonObject &body,
                                                     int latencyMs, int httpStatus) {
    VpsNodeSnapshot snap;
    snap.nodeId = node.id;
    snap.name = node.name;
    snap.baseUrl = node.baseUrl;
    snap.latencyMs = latencyMs;
    snap.httpStatus = httpStatus;
    snap.probedAtMs = QDateTime::currentMSecsSinceEpoch();
    snap.raw = body;

    const bool httpOk = httpStatus >= 200 && httpStatus < 300;
    snap.ok = httpOk && !body.isEmpty();
    if (!snap.ok) {
        if (httpStatus == 401 || httpStatus == 403) {
            snap.errorMessage = QStringLiteral("只读令牌无效（HTTP %1）").arg(httpStatus);
        } else if (httpStatus == 0) {
            snap.errorMessage = QStringLiteral("无法连接");
        } else {
            snap.errorMessage = QStringLiteral("HTTP %1").arg(httpStatus);
        }
        return snap;
    }

    snap.hostname = jsonString(body, {QStringLiteral("hostname"), QStringLiteral("host"), QStringLiteral("name")});
    const QString nodeName = jsonString(body, {QStringLiteral("node_name")});
    if (snap.hostname.isEmpty()) {
        snap.hostname = nodeName;
    }

    double uptimeSec = jsonDouble(body, {QStringLiteral("uptime_sec"), QStringLiteral("uptime_seconds"),
                                         QStringLiteral("uptime")});
    if (uptimeSec > 0) {
        snap.uptimeDays = uptimeSec / 86400.0;
    }
    // Some probes report uptime directly in days.
    if (snap.uptimeDays <= 0) {
        const double uptimeDays = jsonDouble(body, {QStringLiteral("uptime_days")});
        if (uptimeDays > 0) {
            snap.uptimeDays = uptimeDays;
        }
    }

    // v3 prefers a flat root object; v2/legacy may nest everything under `metrics` or `system`.
    const QJsonObject metrics = body.value(QStringLiteral("metrics")).toObject();
    const QJsonObject legacySystem = body.value(QStringLiteral("system")).toObject();
    QJsonObject source = body;
    if (body.contains(QStringLiteral("cpu_pct")) || body.contains(QStringLiteral("cpu_percent"))
        || body.contains(QStringLiteral("mem_pct"))) {
        source = body;
    } else if (!metrics.isEmpty()) {
        source = metrics;
    } else if (!legacySystem.isEmpty()) {
        source = legacySystem;
    }

    snap.cpuPercent = toPercent(jsonDouble(source, {QStringLiteral("cpu_pct"), QStringLiteral("cpu_percent"),
                                                    QStringLiteral("cpu"), QStringLiteral("cpu_usage")}));
    snap.memoryPercent = toPercent(jsonDouble(source, {QStringLiteral("mem_pct"), QStringLiteral("memory_percent"),
                                                       QStringLiteral("mem_percent"),
                                                       QStringLiteral("memory_usage")}));
    snap.diskPercent = toPercent(jsonDouble(source, {QStringLiteral("disk_pct"), QStringLiteral("disk_percent"),
                                                     QStringLiteral("disk_usage"),
                                                     QStringLiteral("storage_percent")}));

    const double memUsed = jsonDouble(source, {QStringLiteral("memory_used_mb"), QStringLiteral("mem_used_mb")});
    const double memTotal = jsonDouble(source, {QStringLiteral("memory_total_mb"), QStringLiteral("mem_total_mb")});
    if (memUsed > 0 && memTotal > 0) {
        snap.memoryDetail = QStringLiteral("%1 / %2 MB").arg(memUsed, 0, 'f', 0).arg(memTotal, 0, 'f', 0);
        if (snap.memoryPercent <= 0) {
            snap.memoryPercent = qBound(0.0, (memUsed / memTotal) * 100.0, 100.0);
        }
    }
    const double diskUsed = jsonDouble(source, {QStringLiteral("disk_used_gb"), QStringLiteral("disk_used")});
    const double diskTotal = jsonDouble(source, {QStringLiteral("disk_total_gb"), QStringLiteral("disk_total")});
    if (diskUsed > 0 && diskTotal > 0) {
        snap.diskDetail = QStringLiteral("%1 / %2 GB").arg(diskUsed, 0, 'f', 1).arg(diskTotal, 0, 'f', 1);
        if (snap.diskPercent <= 0) {
            snap.diskPercent = qBound(0.0, (diskUsed / diskTotal) * 100.0, 100.0);
        }
    }

    // v2/v3 `services[]`; older payloads nest the same array under `system{}` and may omit `name`
    // in favour of `label` (vps-probe uses id/label/process/alive).
    QJsonArray services = body.value(QStringLiteral("services")).toArray();
    if (services.isEmpty() && !legacySystem.isEmpty()) {
        services = legacySystem.value(QStringLiteral("services")).toArray();
    }
    for (const QJsonValue &v : services) {
        if (v.isString()) {
            VpsServiceEntry entry;
            entry.name = v.toString();
            entry.online = true;
            entry.status = QStringLiteral("运行中");
            snap.services.append(entry);
            continue;
        }
        const QJsonObject obj = v.toObject();
        VpsServiceEntry entry;
        entry.name = jsonString(obj, {QStringLiteral("name"), QStringLiteral("label"),
                                      QStringLiteral("service"), QStringLiteral("nickname"),
                                      QStringLiteral("id")});
        if (entry.name.isEmpty()) {
            continue;
        }
        const QString rawStatus = jsonString(obj, {QStringLiteral("status"), QStringLiteral("state")});
        const QJsonValue aliveValue = obj.value(QStringLiteral("alive"));
        if (aliveValue.isBool()) {
            entry.online = aliveValue.toBool();
            entry.status = entry.online ? (rawStatus.isEmpty() ? QStringLiteral("运行中") : rawStatus)
                                        : QStringLiteral("已停止");
        } else {
            entry.status = rawStatus.isEmpty() ? QStringLiteral("运行中") : rawStatus;
            entry.online = rawStatus.isEmpty()
                           || rawStatus.compare(QStringLiteral("running"), Qt::CaseInsensitive) == 0
                           || rawStatus.compare(QStringLiteral("active"), Qt::CaseInsensitive) == 0
                           || rawStatus.compare(QStringLiteral("online"), Qt::CaseInsensitive) == 0
                           || rawStatus.compare(QStringLiteral("运行中"), Qt::CaseInsensitive) == 0;
        }
        const double svcUptime = jsonDouble(obj, {QStringLiteral("uptime_sec"), QStringLiteral("uptime_seconds")});
        if (svcUptime > 0) {
            entry.uptimeText = formatUptime(svcUptime);
        } else {
            entry.uptimeText = jsonString(obj, {QStringLiteral("uptime_text"), QStringLiteral("uptime")});
        }
        snap.services.append(entry);
    }

    QJsonArray cards = body.value(QStringLiteral("custom_cards")).toArray();
    if (cards.isEmpty() && !legacySystem.isEmpty()) {
        cards = legacySystem.value(QStringLiteral("custom_cards")).toArray();
    }
    for (const QJsonValue &v : cards) {
        if (v.isString()) {
            VpsCardEntry card;
            card.title = v.toString();
            snap.cards.append(card);
            snap.customCards.append(card.title);
        } else {
            const QJsonObject obj = v.toObject();
            // v3 cards are {title, value, status}: render "标题 值" so one badge stays readable.
            VpsCardEntry card;
            card.title = jsonString(obj, {QStringLiteral("title"), QStringLiteral("label")});
            card.value = jsonString(obj, {QStringLiteral("value")});
            const QString rawStatus = jsonString(obj, {QStringLiteral("status")});
            if (!rawStatus.isEmpty()) {
                card.status = rawStatus;
                card.hasStatus = true;
            }
            if (card.title.isEmpty() && card.value.isEmpty()) {
                card.title = jsonString(obj, {QStringLiteral("name")});
            }
            if (!card.displayText().isEmpty()) {
                snap.cards.append(card);
                snap.customCards.append(card.displayText());
            }
        }
    }

    return snap;
}

void VpsProbeService::probe3ds(const QString &host, quint16 port, int timeoutMs) {
    const QString cleaned = host.trimmed();
    if (cleaned.isEmpty() || port == 0) {
        emit probe3dsFinished(false, -1, QStringLiteral("未配置 3DS 局域网地址"));
        return;
    }

    auto *socket = new QTcpSocket(this);
    auto *timer = new QElapsedTimer();
    timer->start();
    auto *timeout = new QTimer(socket);
    timeout->setSingleShot(true);

    auto cleanup = [socket, timer]() {
        delete timer;
        socket->deleteLater();
    };

    connect(timeout, &QTimer::timeout, this, [this, socket, cleanup]() {
        if (socket->state() != QAbstractSocket::ConnectedState) {
            socket->abort();
            emit probe3dsFinished(false, -1, QStringLiteral("连接超时，请确认 3DS 与电脑在同一 Wi-Fi"));
            cleanup();
        }
    });
    connect(socket, &QTcpSocket::connected, this, [this, socket, timer, timeout, cleanup]() {
        const int elapsed = static_cast<int>(timer->elapsed());
        timeout->stop();
        socket->abort();
        emit probe3dsFinished(true, elapsed, QStringLiteral("3DS FTPD 端口可达"));
        cleanup();
    });
    connect(socket, &QTcpSocket::errorOccurred, this,
            [this, socket, timeout, cleanup](QAbstractSocket::SocketError) {
                timeout->stop();
                emit probe3dsFinished(false, -1, socket->errorString());
                cleanup();
            });

    timeout->start(timeoutMs);
    socket->connectToHost(cleaned, port);
}

}  // namespace hajimi
