#include "core/LinkServer.h"

#include "core/HookManager.h"
#include "core/MajulaStore.h"
#include "core/PrivacyMask.h"

#include <QCryptographicHash>
#include <QSettings>
#include <QDir>
#include <QDateTime>
#include <QHostAddress>
#include <QHostInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QUrl>
#include <QUrlQuery>
#include <limits>

namespace hajimi {

namespace {

constexpr int kMaxHttpHeaderBytes = 16 * 1024;
constexpr int kMaxHttpBodyBytes = 64 * 1024;
constexpr int kMaxWsPayloadBytes = 256 * 1024;

// Absolute ceiling on tracked peer IPs so a spoofed-source spray cannot grow the guard table.
constexpr int kMaxTrackedPairGuards = 512;

QString extractTokenFromRequest(const QString &rawTarget, const QHash<QString, QString> &headers) {
    const QString fromHeader = headers.value(QStringLiteral("x-auth-token")).trimmed();
    if (!fromHeader.isEmpty()) {
        return fromHeader;
    }
    const QUrl url(QStringLiteral("https://local") + rawTarget);
    return QUrlQuery(url).queryItemValue(QStringLiteral("token")).trimmed();
}

QString stripHostPort(const QString &rawHost) {
    QString host = rawHost.trimmed().toLower();
    if (host.startsWith(QLatin1Char('['))) {
        // [::1]:8765 -> ::1
        const int close = host.indexOf(QLatin1Char(']'));
        if (close > 0) {
            return host.mid(1, close - 1);
        }
        return QString();
    }
    const int firstColon = host.indexOf(QLatin1Char(':'));
    const int lastColon = host.lastIndexOf(QLatin1Char(':'));
    if (firstColon > 0 && firstColon == lastColon) {
        host = host.left(firstColon);
    }
    return host;
}

}  // namespace

bool LinkServer::constantTimeEquals(const QByteArray &a, const QByteArray &b) {
    // An empty candidate never authenticates anything.
    const bool lengthMismatch = (a.size() != b.size());
    const bool eitherEmpty = a.isEmpty() || b.isEmpty();
    const int maxLen = qMax(a.size(), b.size());
    unsigned char diff = static_cast<unsigned char>((lengthMismatch || eitherEmpty) ? 1 : 0);
    for (int i = 0; i < maxLen; ++i) {
        const unsigned char ca = i < a.size() ? static_cast<unsigned char>(a.at(i)) : 0;
        const unsigned char cb = i < b.size() ? static_cast<unsigned char>(b.at(i)) : 0;
        diff |= static_cast<unsigned char>(ca ^ cb);
    }
    return diff == 0;
}

bool LinkServer::isAllowedHostHeader(const QString &hostHeader, const QString &deviceName) {
    const QString host = stripHostPort(hostHeader);
    if (host.isEmpty()) {
        return false;  // HTTP/1.1 requires Host; a missing value is a rebinding smell
    }

    if (host == QStringLiteral("localhost") || host == QStringLiteral("::1")
        || host == QStringLiteral("127.0.0.1")) {
        return true;
    }

    // Any legal IPv4 literal is accepted: a DNS-rebound request carries the attacker's domain
    // name, never a raw address literal, while LAN clients legitimately dial 192.168.x.y:8765.
    QHostAddress addr;
    if (addr.setAddress(host) && addr.protocol() == QAbstractSocket::IPv4Protocol) {
        return true;
    }

    // Local identities: the configured device name, its short (pre-domain) form and the real hostname.
    const QStringList allowed = {deviceName.trimmed().toLower(),
                                 QHostInfo::localHostName().trimmed().toLower()};
    for (const QString &name : allowed) {
        if (name.isEmpty()) {
            continue;
        }
        if (host == name || host == name.section(QLatin1Char('.'), 0, 0)) {
            return true;
        }
    }
    return false;
}

bool LinkServer::hasBrowserOrigin(const QHash<QString, QString> &headers) {
    return !headers.value(QStringLiteral("origin")).trimmed().isEmpty();
}

bool LinkServer::profileSyncAllowed(const QString &peer) const {
    if (peer.isEmpty()) return false;
    QSettings settings(QDir(m_config->configDir()).filePath("sharing.ini"), QSettings::IniFormat);
    return settings.value("profiles/" + peer, false).toBool();
}

bool LinkServer::allowProfileSync(const QString &peer, bool enabled) {
    if (peer.isEmpty()) return false;
    QSettings settings(QDir(m_config->configDir()).filePath("sharing.ini"), QSettings::IniFormat);
    settings.setValue("profiles/" + peer, enabled);
    settings.sync();
    return settings.status() == QSettings::NoError;
}

LinkServer::LinkServer(AppConfig *config,
                       CertificateManager *certManager,
                       PairingManager *pairingManager,
                       SystemMonitor *monitor,
                       QObject *parent)
    : QObject(parent),
      m_config(config),
      m_certManager(certManager),
      m_pairingManager(pairingManager),
      m_monitor(monitor) {
    m_monitorTimer = new QTimer(this);
    m_monitorTimer->setInterval(1000);
    connect(m_monitorTimer, &QTimer::timeout, this, &LinkServer::onMonitorTick);

    m_handshakeSweepTimer = new QTimer(this);
    m_handshakeSweepTimer->setInterval(1000);
    connect(m_handshakeSweepTimer, &QTimer::timeout, this, [this]() {
        constexpr qint64 timeoutMs = kHandshakeTimeoutMs;
        QList<QSslSocket *> stale;
        for (auto it = m_connections.constBegin(); it != m_connections.constEnd(); ++it) {
            if (it->isWebSocket) continue;
            if (it->handshakeTimer.isValid() && it->handshakeTimer.elapsed() >= timeoutMs) {
                stale.append(it.key());
            }
        }
        for (QSslSocket *socket : stale) {
            auto it = m_connections.find(socket);
            if (it == m_connections.end()) continue;
            m_connections.erase(it);
            socket->disconnectFromHost();
            socket->abort();
            socket->deleteLater();
        }
    });

    connect(m_config, &AppConfig::watchedProcessesChanged, this, [this](const QStringList &) {
        broadcastStatusNow();
    });
}

LinkServer::~LinkServer() {
    stop();
}

LinkServer::LinkServer(AppConfig *config,
                       CertificateManager *certManager,
                       PairingManager *pairingManager,
                       SystemMonitor *monitor,
                       HookManager *hookManager,
                       QObject *parent)
    : LinkServer(config, certManager, pairingManager, monitor, parent) {
    setHookManager(hookManager);
}

void LinkServer::setHookManager(HookManager *manager) {
    if (m_hookManager == manager) {
        return;
    }
    if (m_hookManager) {
        QObject::disconnect(m_hookManager, nullptr, this, nullptr);
    }
    m_hookManager = manager;
    if (!m_hookManager) {
        return;
    }
    connect(m_hookManager, &HookManager::hookEventRecorded, this,
            [this](const hajimi::HookEventRecord &record) {
                broadcastV3Envelope(QStringLiteral("watch"), QStringLiteral("hook_event"), record.toJson());
            });
    connect(m_hookManager, &HookManager::eventAcknowledged, this, [this](const QString &id) {
        broadcastV3Envelope("watch", "hook_ack", QJsonObject{{"event_id", id}});
    });
    connect(m_hookManager, &HookManager::pulseFlagsChanged, this,
            [this](bool hasActive, bool hasReady, bool hasCritical) {
                setExternalPulseFlags(hasActive, hasReady, false, hasCritical);
            });
}

bool LinkServer::start() {
    stop();
    if (!m_certManager || !m_certManager->isValid()) {
        m_lastError = QStringLiteral("TLS 证书未初始化");
        return false;
    }

    m_sslServer = new QSslServer(this);
    m_sslServer->setSslConfiguration(m_certManager->buildServerSslConfig());
    connect(m_sslServer, &QSslServer::pendingConnectionAvailable, this, &LinkServer::onPendingConnection);

    const quint16 targetPort = m_config ? m_config->data().port : 8765;
    m_preferredPort = targetPort;
    const bool primaryBound = m_sslServer->listen(QHostAddress::AnyIPv4, targetPort);
    // Only an occupied port qualifies for fallback. Other errors remain visible.
    if (!primaryBound && !(targetPort && m_config && m_config->data().allowPortFallback &&
                           m_sslServer->serverError() == QAbstractSocket::AddressInUseError &&
                           m_sslServer->listen(QHostAddress::AnyIPv4, 0))) {
        m_lastError = QStringLiteral("无法监听端口 %1：%2").arg(targetPort).arg(m_sslServer->errorString());
        m_sslServer->deleteLater();
        m_sslServer = nullptr;
        return false;
    }

    m_lastError.clear();
    if (!primaryBound) {
        // Persist only the port that we actually bound so the next startup is stable.
        m_config->setPort(m_sslServer->serverPort());
    }
    m_latestSnapshot = m_monitor->collect(m_config->data().deviceName, m_config->data().watchedProcesses);
    m_monitorTimer->start(1000);
    m_handshakeSweepTimer->start(1000);
    return true;
}

void LinkServer::stop() {
    if (m_monitorTimer) {
        m_monitorTimer->stop();
    }
    if (m_handshakeSweepTimer) {
        m_handshakeSweepTimer->stop();
    }
    disconnectAllClients(1001);
    m_pairGuards.clear();
    if (m_sslServer) {
        m_sslServer->close();
        m_sslServer->deleteLater();
        m_sslServer = nullptr;
    }
}

int LinkServer::connectedClientCount() const {
    int count = 0;
    for (const ClientConn &c : m_connections) {
        if (c.isWebSocket) ++count;
    }
    return count;
}

void LinkServer::disconnectAllClients(quint16 wsCloseCode) {
    const auto sockets = m_connections.keys();
    for (QSslSocket *sock : sockets) {
        if (m_connections.value(sock).isWebSocket) {
            sendWsClose(sock, wsCloseCode, QByteArrayLiteral("Revoked or stopped"));
        }
        sock->disconnectFromHost();
        sock->deleteLater();
    }
    m_connections.clear();
    if (m_monitorTimer) {
        m_monitorTimer->setInterval(1000);
    }
    emit clientCountChanged(0);
}

void LinkServer::onPendingConnection() {
    while (m_sslServer && m_sslServer->hasPendingConnections()) {
        auto *socket = qobject_cast<QSslSocket *>(m_sslServer->nextPendingConnection());
        if (!socket) continue;

        ClientConn conn;
        conn.socket = socket;
        conn.peerLabel = socket->peerAddress().toString();
        conn.handshakeTimer.start();
        m_connections.insert(socket, conn);

        connect(socket, &QIODevice::readyRead, this, [this, socket]() { handleSocketReadyRead(socket); });
        connect(socket, &QAbstractSocket::disconnected, this, [this, socket]() { handleSocketDisconnected(socket); });
        connect(socket, &QAbstractSocket::errorOccurred, this, [this, socket](QAbstractSocket::SocketError) {
            if (m_connections.contains(socket)) {
                socket->disconnectFromHost();
            }
        });

        if (socket->bytesAvailable() > 0) {
            handleSocketReadyRead(socket);
        }
    }
}

void LinkServer::handleSocketReadyRead(QSslSocket *socket) {
    auto it = m_connections.find(socket);
    if (it == m_connections.end()) return;

    if (it->drainingToClose) {
        socket->readAll();
        return;
    }

    it->readBuf.append(socket->readAll());
    if (!it->isWebSocket) {
        tryProcessHttpOrUpgrade(*it);
    } else {
        processWebSocketFrames(*it);
    }
}

void LinkServer::handleSocketDisconnected(QSslSocket *socket) {
    auto it = m_connections.find(socket);
    if (it == m_connections.end()) return;
    const bool wasWs = it->isWebSocket;
    m_connections.erase(it);
    socket->deleteLater();
    if (wasWs) {
        const int remaining = connectedClientCount();
        if (m_monitorTimer) {
            m_monitorTimer->setInterval(remaining > 0 ? 500 : 1000);
        }
        emit clientCountChanged(remaining);
    }
}

void LinkServer::tryProcessHttpOrUpgrade(ClientConn &conn) {
    const int headerEnd = conn.readBuf.indexOf("\r\n\r\n");
    if (headerEnd < 0) {
        if (conn.readBuf.size() > kMaxHttpHeaderBytes) {
            conn.socket->disconnectFromHost();
        }
        return;
    }

    const QByteArray headerBlock = conn.readBuf.left(headerEnd);
    const QList<QByteArray> lines = headerBlock.split('\n');
    if (lines.isEmpty()) {
        conn.socket->disconnectFromHost();
        return;
    }

    const QList<QByteArray> reqLine = lines.first().trimmed().split(' ');
    if (reqLine.size() < 2) {
        conn.socket->disconnectFromHost();
        return;
    }
    const QString method = QString::fromLatin1(reqLine.at(0)).toUpper();
    const QString target = QString::fromUtf8(reqLine.at(1));

    QHash<QString, QString> headers;
    for (int i = 1; i < lines.size(); ++i) {
        const QByteArray line = lines.at(i).trimmed();
        const int colon = line.indexOf(':');
        if (colon <= 0) continue;
        const QString key = QString::fromLatin1(line.left(colon)).trimmed().toLower();
        const QString val = QString::fromUtf8(line.mid(colon + 1)).trimmed();
        headers.insert(key, val);
    }

    // ---- Anti-DNS-rebinding / anti-browser-probing gate (applies to HTTP *and* WS upgrade) ----
    const QString deviceName = m_config ? m_config->data().deviceName : QString();
    if (!isAllowedHostHeader(headers.value(QStringLiteral("host")), deviceName)) {
        const QString rawHost = headers.value(QStringLiteral("host")).trimmed();
        const QString maskedHost = rawHost.isEmpty() ? QStringLiteral("空 Host") : maskUrl(QStringLiteral("https://") + rawHost);
        const QString key = QStringLiteral("host403:") + maskedHost;
        if (!m_reportedSecurityAlerts.contains(key)) {
            m_reportedSecurityAlerts.insert(key);
            emit securityAlertTriggered(
                QStringLiteral("已拦截 DNS 重绑定访问"),
                QStringLiteral("来源 %1 携带的 Host 头 %2 不在本机白名单内，已返回 403 拒绝访问。")
                    .arg(conn.peerLabel, maskedHost));
        }
        sendHttpJson(conn.socket, 403, "Forbidden",
                     QJsonObject{{QStringLiteral("detail"),
                                  QStringLiteral("Host 头不在本机白名单内，已拒绝跨站与 DNS 重绑定访问")}});
        return;
    }
    if (hasBrowserOrigin(headers)) {
        const QString key = QStringLiteral("origin403:") + conn.peerLabel;
        if (!m_reportedSecurityAlerts.contains(key)) {
            m_reportedSecurityAlerts.insert(key);
            emit securityAlertTriggered(
                QStringLiteral("已拦截浏览器跨站访问"),
                QStringLiteral("来源 %1 的请求携带浏览器 Origin 头，原生配对通道已返回 403 并断开连接。")
                    .arg(conn.peerLabel));
        }
        sendHttpJson(conn.socket, 403, "Forbidden",
                     QJsonObject{{QStringLiteral("detail"),
                                  QStringLiteral("检测到浏览器 Origin 请求头，原生客户端配对通道已拒绝该请求")}});
        return;
    }

    const int bodyStart = headerEnd + 4;
    if (headers.value(QStringLiteral("upgrade")).compare(QStringLiteral("websocket"), Qt::CaseInsensitive) == 0) {
        conn.readBuf.remove(0, bodyStart);
        handleWebSocketUpgrade(conn, target, headers);
        return;
    }

    const QString targetPath = QUrl(QStringLiteral("https://local") + target).path();
    const bool isHookPath = targetPath.startsWith(QStringLiteral("/api/hook/"));
    const bool isMajulaPath = targetPath == QStringLiteral("/api/majula/sync");
    const int contentLength = headers.value(QStringLiteral("content-length")).toInt();
    const int bodyLimit = targetPath == QStringLiteral("/api/profiles/sync") ? 512 * 1024 : isHookPath ? kMaxHookBodyBytes
                                     : (isMajulaPath ? kMaxMajulaBodyBytes : kMaxHttpBodyBytes);
    if (contentLength < 0 || contentLength > bodyLimit) {
        conn.drainingToClose = true;
        conn.readBuf.clear();
        sendHttpJson(conn.socket, 413, "Payload Too Large", QJsonObject{{QStringLiteral("detail"), QStringLiteral("Body too large")}});
        return;
    }
    if (conn.readBuf.size() - bodyStart < contentLength) {
        return;  // Wait for full body
    }

    const QByteArray body = conn.readBuf.mid(bodyStart, contentLength);
    conn.readBuf.remove(0, bodyStart + contentLength);
    handleHttpRequest(conn, method, target, headers, body);
}

void LinkServer::handleHttpRequest(ClientConn &conn,
                                   const QString &method,
                                   const QString &rawTarget,
                                   const QHash<QString, QString> &headers,
                                   const QByteArray &body) {
    const QUrl parsedUrl(QStringLiteral("https://local") + rawTarget);
    const QString path = parsedUrl.path();
    const auto &cfg = m_config->data();

    // 1. Public health endpoint: handshake metadata only, never client/process/key material.
    if (method == QStringLiteral("GET") && path == QStringLiteral("/api/health")) {
        QJsonObject obj;
        obj.insert(QStringLiteral("service"), QStringLiteral("hajimi-desktop-qt6"));
        obj.insert(QStringLiteral("version"), QStringLiteral("0.1.0"));
        obj.insert(QStringLiteral("protocol_version"), 2);
        obj.insert(QStringLiteral("tls"), true);
        obj.insert(QStringLiteral("cert_fingerprint"), m_certManager->sha256Fingerprint());
        obj.insert(QStringLiteral("port"), static_cast<int>(listeningPort()));
        sendHttpJson(conn.socket, 200, "OK", obj);
        return;
    }

    // Pairing endpoints share the per-peer-IP brute-force guard.
    const bool isPairExchange = (method == QStringLiteral("POST") && path == QStringLiteral("/api/pair/exchange"));
    const bool isPairPin = (method == QStringLiteral("POST") && path == QStringLiteral("/api/pair"));
    if (isPairExchange || isPairPin) {
        const QString peerIp = conn.peerLabel;
        int secondsRemaining = 0;
        if (isPairCoolingDown(peerIp, &secondsRemaining)) {
            sendPairCooldownResponse(conn.socket, secondsRemaining);
            return;
        }

        if (isPairExchange) {
            // 2. Protocol v2 one-time QR pair token exchange
            const QJsonObject req = QJsonDocument::fromJson(body).object();
            const QString pairToken = req.value(QStringLiteral("pair_token")).toString().trimmed();
            const QString clientName = req.value(QStringLiteral("client_name")).toString().trimmed();
            if (!m_pairingManager->consumeOneTimeToken(pairToken)) {
                registerPairFailure(peerIp);
                if (isPairCoolingDown(peerIp, &secondsRemaining)) {
                    sendPairCooldownResponse(conn.socket, secondsRemaining);
                    return;
                }
                sendHttpJson(conn.socket, 401, "Unauthorized",
                             QJsonObject{{QStringLiteral("detail"), QStringLiteral("配对令牌无效或已过期")}});
                return;
            }
            clearPairFailures(peerIp);
            const QString sharedKey = PairingManager::generateRandomHex(32);
            const auto rec = m_config->addPairedClient(clientName, sharedKey);
            m_pairingManager->rotatePairingBundle(cfg.deviceName, listeningPort(), m_certManager->sha256Fingerprint());
            emit clientPaired(rec.clientName);
            sendHttpJson(conn.socket, 200, "OK", buildPairSuccessPayload(sharedKey));
            return;
        }

        // 3. Fallback 6-digit PIN pairing
        const QJsonObject req = QJsonDocument::fromJson(body).object();
        const QString code = req.value(QStringLiteral("code")).toString();
        const QString clientName = req.value(QStringLiteral("client_name")).toString().trimmed();
        // PairingManager already compares the PIN in constant time.
        const bool pinOk = m_pairingManager->verifyAndRotateSixDigitCode(
            code, cfg.deviceName, listeningPort(), m_certManager->sha256Fingerprint());
        if (pinOk) {
            clearPairFailures(peerIp);
            const QString sharedKey = PairingManager::generateRandomHex(32);
            const auto rec = m_config->addPairedClient(clientName, sharedKey);
            emit clientPaired(rec.clientName);
            sendHttpJson(conn.socket, 200, "OK", buildPairSuccessPayload(sharedKey));
            return;
        }

        registerPairFailure(peerIp);
        if (isPairCoolingDown(peerIp, &secondsRemaining)) {
            // 5 consecutive failures: PairingManager rotated (invalidating the old PIN) and the
            // peer is now locked out for the full cooldown window.
            sendPairCooldownResponse(conn.socket, secondsRemaining);
            return;
        }
        sendHttpJson(conn.socket, 401, "Unauthorized",
                     QJsonObject{{QStringLiteral("detail"), QStringLiteral("6 位配对码无效或已过期")}});
        return;
    }

    // All remaining endpoints require a valid paired shared_key; hook endpoints additionally
    // accept the locally generated hook_token.
    const bool isHookEndpoint = path == QStringLiteral("/api/hook/event")
                                || path == QStringLiteral("/api/hook/action")
                                || path == QStringLiteral("/api/hook/events");
    const QString token = extractTokenFromRequest(rawTarget, headers);
    const bool tokenOk = isHookEndpoint ? m_config->hasValidHookAuthToken(token)
                                        : m_config->hasValidSharedKey(token);
    if (!tokenOk) {
        sendHttpJson(conn.socket, 401, "Unauthorized",
                     QJsonObject{{QStringLiteral("detail"), QStringLiteral("Invalid or missing shared key")}});
        return;
    }

    if (method == "POST" && path == "/api/profiles/sync") {
        QString peer;
        for (const auto &client : cfg.pairedClients)
            if (client.sharedKey == token) peer = client.id;
        if (!conn.socket->isEncrypted() || headers.value("x-auth-token") != token ||
            !profileSyncAllowed(peer)) {
            sendHttpJson(conn.socket, 403, "Forbidden", {});
            return;
        }
        const auto request = QJsonDocument::fromJson(body).object();
        const auto op = request.value("op").toString();
        if (request.value("version").toInt() != 1 || (op != "read" && op != "apply")) {
            sendHttpJson(conn.socket, 400, "Bad Request", {});
            return;
        }
        const auto data = m_config->syncProfiles();
        const auto version = [](const QJsonObject &obj) {
            const auto bytes = QJsonDocument(obj).toJson(QJsonDocument::Compact);
            return QString::fromLatin1(QCryptographicHash::hash(bytes, QCryptographicHash::Sha256).toHex());
        };
        if (op == "apply") {
            if (request.value("revision").toString() != version(data)) {
                sendHttpJson(conn.socket, 409, "Conflict", {});
                return;
            }
            if (!m_config->applySyncProfiles(request.value("data").toObject())) {
                sendHttpJson(conn.socket, 422, "Unprocessable Entity", {});
                return;
            }
        }
        const auto result = op == "read" ? data : m_config->syncProfiles();
        sendHttpJson(conn.socket, 200, "OK", {{"version",1},{"revision",version(result)},{"data",result}});
        return;
    }

    if (method == QStringLiteral("POST") && path == QStringLiteral("/api/majula/sync")) {
        if (!m_majulaStore) {
            sendHttpJson(conn.socket, 503, "Service Unavailable",
                         QJsonObject{{QStringLiteral("detail"), QStringLiteral("MajulaStore 未初始化")}});
            return;
        }
        const QJsonDocument doc = QJsonDocument::fromJson(body);
        if (!doc.isObject()) {
            sendHttpJson(conn.socket, 400, "Bad Request",
                         QJsonObject{{QStringLiteral("detail"), QStringLiteral("Body 必须是 JSON 对象")}});
            return;
        }
        const QJsonObject req = doc.object();
        if (req.contains("wrist_v") || req.contains("wrist")) {
            auto receipt = m_majulaStore->acceptWrist(req, QDateTime::currentMSecsSinceEpoch());
            if (receipt.take("changed").toBool()) emit wristNoteChanged();
            if (receipt.isEmpty()) {
                sendHttpJson(conn.socket, 400, "Bad Request", QJsonObject{{"ok", false}});
            } else if (!receipt.value("ok").toBool()) {
                sendHttpJson(conn.socket, 503, "Service Unavailable", receipt);
            } else {
                sendHttpJson(conn.socket, 200, "OK", receipt);
            }
            return;
        }
        const qint64 sinceMs = req.value(QStringLiteral("since_ms")).toVariant().toLongLong();
        QList<MajulaEntry> incoming;
        for (const QJsonValue &value : req.value(QStringLiteral("entries")).toArray()) {
            if (value.isObject()) {
                incoming.append(MajulaEntry::fromJson(value.toObject()));
            }
        }
        const MajulaSyncResult sync =
            m_majulaStore->syncWithClient(incoming, sinceMs, QDateTime::currentMSecsSinceEpoch());

        if (sync.serverTs <= 0) {
            sendHttpJson(conn.socket, 503, "Service Unavailable",
                         QJsonObject{{"detail", "如蜜暂时无法写入，稍后重试"}});
            return;
        }
        QJsonArray delta;
        for (const MajulaEntry &entry : sync.deltaEntries) {
            delta.append(entry.toJson());
        }
        QJsonObject resp;
        resp.insert(QStringLiteral("ok"), true);
        resp.insert(QStringLiteral("server_ts"), sync.serverTs);
        resp.insert(QStringLiteral("merged_count"), sync.mergedCount);
        resp.insert(QStringLiteral("entries"), delta);
        sendHttpJson(conn.socket, 200, "OK", resp);

        if (sync.mergedCount > 0) {
            broadcastV3Envelope(QStringLiteral("majula"), QStringLiteral("sync_updated"),
                                QJsonObject{{QStringLiteral("server_ts"), sync.serverTs},
                                            {QStringLiteral("count"), sync.mergedCount}});
        }
        return;
    }

    if (isHookEndpoint) {
        // Only the local hook can register an actionable task. Phones may read and acknowledge.
        if (path == "/api/hook/event" && method == "POST" && !m_config->hasValidHookToken(token)) {
            sendHttpJson(conn.socket, 403, "Forbidden", QJsonObject{{"detail", "Local hook token required"}});
            return;
        }
        if (!m_hookManager) {
            sendHttpJson(conn.socket, 503, "Service Unavailable",
                         QJsonObject{{QStringLiteral("detail"), QStringLiteral("HookManager 未初始化")}});
            return;
        }

        auto currentPulseState = [this]() {
            bool active = false;
            bool ready = false;
            bool critical = false;
            m_hookManager->computePulseFlags(active, ready, critical);
            return evaluatePulseState(m_latestSnapshot.allHealthy, m_latestSnapshot.cpuPercent,
                                      m_latestSnapshot.memoryPercent, active, ready, m_quotaBurnWarning,
                                      critical || m_quotaBurnCritical);
        };

        if (method == QStringLiteral("GET") && path == QStringLiteral("/api/hook/events")) {
            QJsonObject resp = m_hookManager->eventsPayload();
            resp.insert(QStringLiteral("pulse_state"),
                        pulseStateToWireName(currentPulseState()));
            sendHttpJson(conn.socket, 200, "OK", resp);
            return;
        }

        if (method == QStringLiteral("POST") && path == QStringLiteral("/api/hook/event")) {
            const QJsonDocument doc = QJsonDocument::fromJson(body);
            if (!doc.isObject()) {
                sendHttpJson(conn.socket, 400, "Bad Request",
                             QJsonObject{{QStringLiteral("detail"), QStringLiteral("Body 必须是 JSON 对象")}});
                return;
            }
            QString error;
            int retryAfter = 0;
            if (!m_hookManager->recordEvent(doc.object(), &error, &retryAfter)) {
                if (retryAfter > 0) {
                    sendHttpJson(conn.socket, 429, "Too Many Requests",
                                 QJsonObject{{QStringLiteral("detail"), error},
                                             {QStringLiteral("retry_after"), retryAfter}});
                } else {
                    sendHttpJson(conn.socket, 400, "Bad Request",
                                 QJsonObject{{QStringLiteral("detail"), error}});
                }
                return;
            }
            const QList<HookEventRecord> events = m_hookManager->recentEvents();
            QJsonObject resp;
            resp.insert(QStringLiteral("ok"), true);
            if (!events.isEmpty()) {
                resp.insert(QStringLiteral("event"), events.first().toJson());
            }
            resp.insert(QStringLiteral("pulse_state"), pulseStateToWireName(currentPulseState()));
            sendHttpJson(conn.socket, 200, "OK", resp);
            return;
        }

        if (method == QStringLiteral("POST") && path == QStringLiteral("/api/hook/action")) {
            const QJsonDocument doc = QJsonDocument::fromJson(body);
            if (!doc.isObject()) {
                sendHttpJson(conn.socket, 400, "Bad Request",
                             QJsonObject{{QStringLiteral("detail"), QStringLiteral("Body 必须是 JSON 对象")}});
                return;
            }
            const QJsonObject req = doc.object();
            const QString action = req.value(QStringLiteral("action")).toString().trimmed();
            if (action.isEmpty()) {
                sendHttpJson(conn.socket, 400, "Bad Request",
                             QJsonObject{{QStringLiteral("detail"), QStringLiteral("action 不能为空")}});
                return;
            }
            const QJsonObject payload = req.value(QStringLiteral("payload")).toObject();
            QString message;
            const bool ok = m_hookManager->executeAction(action, payload, &message);
            QJsonObject resp;
            resp.insert(QStringLiteral("ok"), ok);
            resp.insert(QStringLiteral("success"), ok);
            resp.insert(QStringLiteral("action"), action);
            resp.insert(QStringLiteral("message"), message);
            resp.insert(QStringLiteral("pulse_state"), pulseStateToWireName(currentPulseState()));
            sendHttpJson(conn.socket, 200, "OK", resp);
            return;
        }

        sendHttpJson(conn.socket, 404, "Not Found",
                     QJsonObject{{QStringLiteral("detail"), QStringLiteral("Not found")}});
        return;
    }

    if (method == QStringLiteral("GET") && path == QStringLiteral("/api/status")) {
        m_latestSnapshot = m_monitor->collect(cfg.deviceName, cfg.watchedProcesses);
        sendHttpJson(conn.socket, 200, "OK", buildStatusPayload());
        return;
    }

    if (method == QStringLiteral("GET") && path == QStringLiteral("/api/processes/running")) {
        QJsonArray procs;
        for (const QString &name : SystemMonitor::enumerateRunningProcesses()) {
            procs.append(name);
        }
        QJsonArray watched;
        for (const QString &name : cfg.watchedProcesses) {
            watched.append(name);
        }
        QJsonObject resp;
        resp.insert(QStringLiteral("processes"), procs);
        resp.insert(QStringLiteral("watched"), watched);
        sendHttpJson(conn.socket, 200, "OK", resp);
        return;
    }

    if (method == QStringLiteral("GET") && path == QStringLiteral("/api/config/processes")) {
        QJsonArray arr;
        for (const QString &p : cfg.watchedProcesses) arr.append(p);
        sendHttpJson(conn.socket, 200, "OK", QJsonObject{{QStringLiteral("processes"), arr}});
        return;
    }

    if (method == QStringLiteral("PUT") && path == QStringLiteral("/api/config/processes")) {
        const QJsonObject req = QJsonDocument::fromJson(body).object();
        QStringList nextProcs;
        for (const QJsonValue &v : req.value(QStringLiteral("processes")).toArray()) {
            const QString s = v.toString().trimmed();
            if (!s.isEmpty()) nextProcs.append(s);
        }
        m_config->setWatchedProcesses(nextProcs);
        m_latestSnapshot = m_monitor->collect(m_config->data().deviceName, m_config->data().watchedProcesses);

        QJsonArray arr;
        for (const QString &p : m_config->data().watchedProcesses) arr.append(p);
        QJsonObject resp;
        resp.insert(QStringLiteral("processes"), arr);
        resp.insert(QStringLiteral("status"), buildStatusPayload());
        sendHttpJson(conn.socket, 200, "OK", resp);
        return;
    }

    sendHttpJson(conn.socket, 404, "Not Found", QJsonObject{{QStringLiteral("detail"), QStringLiteral("Not found")}});
}

void LinkServer::handleWebSocketUpgrade(ClientConn &conn,
                                        const QString &rawTarget,
                                        const QHash<QString, QString> &headers) {
    const QUrl parsedUrl(QStringLiteral("https://local") + rawTarget);
    if (parsedUrl.path() != QStringLiteral("/ws/heartbeat")) {
        sendHttpJson(conn.socket, 404, "Not Found", QJsonObject{{QStringLiteral("detail"), QStringLiteral("Unknown WS path")}});
        return;
    }

    // Origin was already rejected in tryProcessHttpOrUpgrade; re-check defensively.
    if (hasBrowserOrigin(headers)) {
        sendHttpJson(conn.socket, 403, "Forbidden",
                     QJsonObject{{QStringLiteral("detail"), QStringLiteral("WebSocket 升级请求携带 Origin，已拒绝")}});
        return;
    }

    const QString token = extractTokenFromRequest(rawTarget, headers);
    if (!m_config->hasValidSharedKey(token)) {
        sendHttpJson(conn.socket, 401, "Unauthorized", QJsonObject{{QStringLiteral("detail"), QStringLiteral("Unauthorized WebSocket")}});
        return;
    }

    const QString wsKey = headers.value(QStringLiteral("sec-websocket-key")).trimmed();
    if (wsKey.isEmpty()) {
        sendHttpJson(conn.socket, 400, "Bad Request", QJsonObject{{QStringLiteral("detail"), QStringLiteral("Missing Sec-WebSocket-Key")}});
        return;
    }

    const QByteArray acceptSrc = wsKey.toLatin1() + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11";
    const QByteArray acceptVal = QCryptographicHash::hash(acceptSrc, QCryptographicHash::Sha1).toBase64();

    QByteArray handshake;
    handshake.append("HTTP/1.1 101 Switching Protocols\r\n");
    handshake.append("Upgrade: websocket\r\n");
    handshake.append("Connection: Upgrade\r\n");
    handshake.append("X-Content-Type-Options: nosniff\r\n");
    handshake.append("X-Frame-Options: DENY\r\n");
    handshake.append("Cache-Control: no-store\r\n");
    handshake.append("Referrer-Policy: no-referrer\r\n");
    handshake.append("Sec-WebSocket-Accept: ");
    handshake.append(acceptVal);
    handshake.append("\r\n\r\n");
    conn.socket->write(handshake);
    conn.socket->flush();

    conn.isWebSocket = true;
    const int count = connectedClientCount();
    if (m_monitorTimer) {
        // 500ms process health scan while a phone is connected so process exits reach phone in <1s
        m_monitorTimer->setInterval(500);
    }
    emit clientCountChanged(count);

    // Push immediate fresh snapshot upon connection
    m_latestSnapshot = m_monitor->collect(m_config->data().deviceName, m_config->data().watchedProcesses);
    sendWsText(conn.socket, buildStatusPayload());

    if (!conn.readBuf.isEmpty()) {
        processWebSocketFrames(conn);
    }
}

void LinkServer::processWebSocketFrames(ClientConn &conn) {
    while (conn.readBuf.size() >= 2) {
        const auto b0 = static_cast<unsigned char>(conn.readBuf.at(0));
        const auto b1 = static_cast<unsigned char>(conn.readBuf.at(1));
        const unsigned char opcode = b0 & 0x0F;
        const bool masked = (b1 & 0x80) != 0;
        quint64 payloadLen = b1 & 0x7F;
        int pos = 2;

        if (payloadLen == 126) {
            if (conn.readBuf.size() < 4) return;
            payloadLen = (static_cast<quint64>(static_cast<unsigned char>(conn.readBuf.at(2))) << 8)
                         | static_cast<quint64>(static_cast<unsigned char>(conn.readBuf.at(3)));
            pos = 4;
        } else if (payloadLen == 127) {
            if (conn.readBuf.size() < 10) return;
            payloadLen = 0;
            for (int i = 0; i < 8; ++i) {
                payloadLen = (payloadLen << 8) | static_cast<quint64>(static_cast<unsigned char>(conn.readBuf.at(2 + i)));
            }
            pos = 10;
        }

        if (payloadLen > static_cast<quint64>(kMaxWsPayloadBytes)) {
            sendWsClose(conn.socket, 1009, QByteArrayLiteral("Frame too large"));
            conn.socket->disconnectFromHost();
            return;
        }

        const int maskLen = masked ? 4 : 0;
        if (conn.readBuf.size() < pos + maskLen + static_cast<int>(payloadLen)) {
            return;  // Wait for rest of frame
        }

        unsigned char maskKey[4] = {0, 0, 0, 0};
        if (masked) {
            for (int i = 0; i < 4; ++i) {
                maskKey[i] = static_cast<unsigned char>(conn.readBuf.at(pos + i));
            }
            pos += 4;
        }

        QByteArray payload = conn.readBuf.mid(pos, static_cast<int>(payloadLen));
        conn.readBuf.remove(0, pos + static_cast<int>(payloadLen));
        if (masked) {
            for (int i = 0; i < payload.size(); ++i) {
                payload[i] = static_cast<char>(static_cast<unsigned char>(payload[i]) ^ maskKey[i & 3]);
            }
        }

        if (opcode == 0x8) {  // Close
            sendWsClose(conn.socket, 1000);
            conn.socket->disconnectFromHost();
            return;
        } else if (opcode == 0x9) {  // Ping
            sendWsFrame(conn.socket, 0xA, payload);
        } else if (opcode == 0x1) {  // Text
            const QJsonDocument doc = QJsonDocument::fromJson(payload);
            if (!doc.isObject()) continue;
            const QJsonObject msg = doc.object();
            const QString type = msg.value(QStringLiteral("type")).toString();
            if (type == QStringLiteral("ping")) {
                QJsonObject pong;
                pong.insert(QStringLiteral("type"), QStringLiteral("pong"));
                pong.insert(QStringLiteral("timestamp"), static_cast<double>(QDateTime::currentMSecsSinceEpoch()) / 1000.0);
                if (msg.contains(QStringLiteral("client_ts"))) {
                    pong.insert(QStringLiteral("client_ts"), msg.value(QStringLiteral("client_ts")));
                }
                sendWsText(conn.socket, pong);
            } else if (type == QStringLiteral("refresh")) {
                m_latestSnapshot = m_monitor->collect(m_config->data().deviceName, m_config->data().watchedProcesses);
                sendWsText(conn.socket, buildStatusPayload());
            } else if (type == QStringLiteral("module_event")) {
                const QString mod = msg.value(QStringLiteral("module")).toString();
                const QString act = msg.value(QStringLiteral("action")).toString();
                const QJsonObject pl = msg.value(QStringLiteral("payload")).toObject();
                if (!mod.isEmpty()) {
                    emit moduleEventReceived(mod, act, pl);
                }
            }

            // v3 标准信封与 v2 module_event 共用同一个解析入口：v2 既有行为保持不变，
            // 额外发射 v3EnvelopeReceived 供新版 Android 端按 realm 分发。
            const ProtocolV3Envelope env = ProtocolV3Envelope::fromJson(msg);
            if (env.valid) {
                if (env.realm == QStringLiteral("watch") && env.action == QStringLiteral("hook_action")
                    && m_hookManager) {
                    const QString hookAction = env.payload.value(QStringLiteral("action")).toString().trimmed();
                    QString hookMessage;
                    const bool ok = m_hookManager->executeAction(hookAction, env.payload, &hookMessage);
                    ProtocolV3Envelope ack;
                    ack.realm = QStringLiteral("watch");
                    ack.action = QStringLiteral("hook_action_ack");
                    ack.payload = QJsonObject{{QStringLiteral("action"), hookAction},
                                              {QStringLiteral("success"), ok},
                                              {QStringLiteral("message"), hookMessage}};
                    ack.ts = QDateTime::currentMSecsSinceEpoch();
                    ack.valid = true;
                    sendWsText(conn.socket, ack.toJson());
                } else if (env.realm == QStringLiteral("majula")
                           && (env.action == QStringLiteral("sync_push")
                               || env.action == QStringLiteral("sync_pull"))
                           && m_majulaStore) {
                    const qint64 sinceMs =
                        env.payload.value(QStringLiteral("since_ms")).toVariant().toLongLong();
                    QList<MajulaEntry> incoming;
                    for (const QJsonValue &value :
                         env.payload.value(QStringLiteral("entries")).toArray()) {
                        if (value.isObject()) {
                            incoming.append(MajulaEntry::fromJson(value.toObject()));
                        }
                    }
                    const MajulaSyncResult sync = m_majulaStore->syncWithClient(
                        incoming, sinceMs, QDateTime::currentMSecsSinceEpoch());
                    if (sync.serverTs <= 0) {
                        ProtocolV3Envelope failure{3, "majula", "sync_error",
                            QJsonObject{{"detail", "本地存储不可用"}}, QDateTime::currentMSecsSinceEpoch(), true};
                        sendWsText(conn.socket, failure.toJson());
                        continue;
                    }
                    QJsonArray delta;
                    for (const MajulaEntry &entry : sync.deltaEntries) {
                        delta.append(entry.toJson());
                    }
                    ProtocolV3Envelope ack;
                    ack.realm = QStringLiteral("majula");
                    ack.action = QStringLiteral("sync_ack");
                    ack.payload = QJsonObject{{QStringLiteral("server_ts"), sync.serverTs},
                                              {QStringLiteral("merged_count"), sync.mergedCount},
                                              {QStringLiteral("count"), delta.size()},
                                              {QStringLiteral("entries"), delta}};
                    ack.ts = QDateTime::currentMSecsSinceEpoch();
                    ack.valid = true;
                    sendWsText(conn.socket, ack.toJson());

                    if (sync.mergedCount > 0) {
                        broadcastV3Envelope(
                            QStringLiteral("majula"), QStringLiteral("sync_updated"),
                            QJsonObject{{QStringLiteral("server_ts"), sync.serverTs},
                                        {QStringLiteral("count"), sync.mergedCount}});
                    }
                }
                emit v3EnvelopeReceived(env.realm, env.action, env.payload, env.ts);
            }
        }
    }
}

void LinkServer::sendHttpJson(QSslSocket *socket, int statusCode, const QByteArray &reason, const QJsonObject &obj) {
    if (!socket) return;
    const QByteArray payload = QJsonDocument(obj).toJson(QJsonDocument::Compact);
    QByteArray resp;
    resp.append("HTTP/1.1 ");
    resp.append(QByteArray::number(statusCode));
    resp.append(' ');
    resp.append(reason);
    resp.append("\r\nContent-Type: application/json; charset=utf-8\r\n");
    resp.append("Content-Length: ");
    resp.append(QByteArray::number(payload.size()));
    // Never emit Access-Control-Allow-Origin: there is no supported browser origin.
    resp.append("\r\nX-Content-Type-Options: nosniff\r\n");
    resp.append("X-Frame-Options: DENY\r\n");
    resp.append("Cache-Control: no-store\r\n");
    resp.append("Referrer-Policy: no-referrer\r\n");
    resp.append("Connection: close\r\n\r\n");
    resp.append(payload);
    socket->write(resp);
    socket->flush();
    if (statusCode == 413) {
        QTimer::singleShot(150, socket, [socket]() {
            if (socket->state() != QAbstractSocket::UnconnectedState) {
                socket->disconnectFromHost();
            }
        });
    } else {
        socket->disconnectFromHost();
    }
}

bool LinkServer::isPairCoolingDown(const QString &peerIp, int *secondsRemaining) const {
    const auto it = m_pairGuards.constFind(peerIp);
    if (it == m_pairGuards.constEnd()) {
        if (secondsRemaining) *secondsRemaining = 0;
        return false;
    }
    const qint64 nowMs = QDateTime::currentMSecsSinceEpoch();
    if (it->cooldownUntilMs > nowMs) {
        if (secondsRemaining) {
            *secondsRemaining = static_cast<int>((it->cooldownUntilMs - nowMs + 999) / 1000);
        }
        return true;
    }
    if (secondsRemaining) *secondsRemaining = 0;
    return false;
}

int LinkServer::cooldownSecondsRemaining(const QString &peerIp) const {
    int seconds = 0;
    isPairCoolingDown(peerIp, &seconds);
    return seconds;
}

LinkServer::PairGuardState LinkServer::pairGuardState(const QString &peerIp) const {
    return m_pairGuards.value(peerIp);
}

void LinkServer::registerPairFailure(const QString &peerIp) {
    const qint64 nowMs = QDateTime::currentMSecsSinceEpoch();
    PairGuardState state = m_pairGuards.value(peerIp);

    if (state.cooldownUntilMs > 0 && state.cooldownUntilMs <= nowMs) {
        // Cooldown elapsed: start a fresh failure window.
        state = PairGuardState{};
    }
    state.consecutiveFailures += 1;
    if (state.consecutiveFailures >= kMaxPinFailures) {
        state.consecutiveFailures = 0;
        state.cooldownUntilMs = nowMs + kPinCooldownSeconds * 1000LL;
        // Rotating the bundle immediately invalidates the previously displayed 6-digit PIN.
        if (m_pairingManager) {
            m_pairingManager->rotatePairingBundle(m_config->data().deviceName,
                                                  listeningPort() > 0 ? listeningPort() : m_config->data().port,
                                                  m_certManager->sha256Fingerprint());
        }
        emit pairingGuardTriggered(peerIp, kPinCooldownSeconds);
        QString maskedPeer = maskIpAddress(peerIp);
        if (maskedPeer.isEmpty()) {
            maskedPeer = QStringLiteral("未知来源");
        }
        emit securityAlertTriggered(
            QStringLiteral("6 位配对码连续失败已锁定"),
            QStringLiteral("来源 %1 连续 %2 次输入错误的 6 位配对码，已作废当前配对码并进入 %3 秒冷却期（HTTP 429）。")
                .arg(maskedPeer)
                .arg(kMaxPinFailures)
                .arg(kPinCooldownSeconds));
    }

    if (m_pairGuards.size() >= kMaxTrackedPairGuards && !m_pairGuards.contains(peerIp)) {
        // Evict the oldest-expiring entry so memory cannot be exhausted by source spraying.
        QString victim;
        qint64 oldest = std::numeric_limits<qint64>::max();
        for (auto it = m_pairGuards.constBegin(); it != m_pairGuards.constEnd(); ++it) {
            if (it->cooldownUntilMs < oldest) {
                oldest = it->cooldownUntilMs;
                victim = it.key();
            }
        }
        m_pairGuards.remove(victim);
    }
    m_pairGuards.insert(peerIp, state);
}

void LinkServer::clearPairFailures(const QString &peerIp) {
    m_pairGuards.remove(peerIp);
}

void LinkServer::sendPairCooldownResponse(QSslSocket *socket, int secondsRemaining) {
    const int secs = qMax(1, secondsRemaining);
    sendHttpJson(socket, 429, "Too Many Requests",
                 QJsonObject{{QStringLiteral("detail"),
                              QStringLiteral("配对失败次数过多，已作废当前 6 位配对码并进入 %1 秒冷却期，"
                                             "请等待 %2 秒后在电脑端刷新配对二维码再试")
                                  .arg(kPinCooldownSeconds)
                                  .arg(secs)},
                             {QStringLiteral("retry_after"), secs},
                             {QStringLiteral("cooldown_sec"), kPinCooldownSeconds}});
}

QJsonObject LinkServer::buildPairSuccessPayload(const QString &sharedKey) const {
    const auto &cfg = m_config->data();
    QJsonArray hostsArr;
    for (const QString &ip : PairingManager::collectBestLanHosts()) hostsArr.append(ip);

    QJsonObject resp;
    resp.insert(QStringLiteral("token"), sharedKey);
    resp.insert(QStringLiteral("shared_key"), sharedKey);
    resp.insert(QStringLiteral("host_name"), cfg.deviceName);
    resp.insert(QStringLiteral("port"), static_cast<int>(listeningPort()));
    resp.insert(QStringLiteral("tls"), true);
    resp.insert(QStringLiteral("cert_fingerprint"), m_certManager->sha256Fingerprint());
    resp.insert(QStringLiteral("hosts"), hostsArr);
    return resp;
}

void LinkServer::sendWsFrame(QSslSocket *socket, unsigned char opcode, const QByteArray &payload) {
    if (!socket || socket->state() != QAbstractSocket::ConnectedState) return;
    QByteArray frame;
    frame.reserve(payload.size() + 10);
    frame.append(static_cast<char>(0x80 | (opcode & 0x0F)));  // FIN=1
    const quint64 len = static_cast<quint64>(payload.size());
    if (len < 126) {
        frame.append(static_cast<char>(len));
    } else if (len <= 0xFFFF) {
        frame.append(static_cast<char>(126));
        frame.append(static_cast<char>((len >> 8) & 0xFF));
        frame.append(static_cast<char>(len & 0xFF));
    } else {
        frame.append(static_cast<char>(127));
        for (int shift = 56; shift >= 0; shift -= 8) {
            frame.append(static_cast<char>((len >> shift) & 0xFF));
        }
    }
    frame.append(payload);
    socket->write(frame);
    socket->flush();
}

void LinkServer::sendWsText(QSslSocket *socket, const QJsonObject &obj) {
    sendWsFrame(socket, 0x1, QJsonDocument(obj).toJson(QJsonDocument::Compact));
}

void LinkServer::sendWsClose(QSslSocket *socket, quint16 code, const QByteArray &reason) {
    QByteArray payload;
    payload.append(static_cast<char>((code >> 8) & 0xFF));
    payload.append(static_cast<char>(code & 0xFF));
    payload.append(reason.left(120));
    sendWsFrame(socket, 0x8, payload);
}

void LinkServer::onMonitorTick() {
    const auto &cfg = m_config->data();
    m_latestSnapshot = m_monitor->collect(cfg.deviceName, cfg.watchedProcesses);
    emit telemetryUpdated(m_latestSnapshot);

    // 受监控进程从全部存活变为有进程退出时，立即上报一次 Error（不随心跳重复刷屏）。
    const bool allHealthy = m_latestSnapshot.allHealthy;
    if (!m_hasHealthBaseline) {
        m_hasHealthBaseline = true;
        m_lastAllHealthy = allHealthy;
    } else if (m_lastAllHealthy && !allHealthy) {
        m_lastAllHealthy = false;
        emit monitoredProcessHealthChanged(false, m_latestSnapshot.reason);
    } else if (!m_lastAllHealthy && allHealthy) {
        m_lastAllHealthy = true;
        emit monitoredProcessHealthChanged(true, QStringLiteral("全部受监控进程已恢复运行"));
    }

    const int wsCount = connectedClientCount();
    if (wsCount <= 0) return;

    const qint64 nowMs = QDateTime::currentMSecsSinceEpoch();
    const QString sig = m_latestSnapshot.healthSignature();
    if (sig != m_lastBroadcastSig || (nowMs - m_lastBroadcastMs) >= cfg.heartbeatIntervalMs) {
        m_lastBroadcastSig = sig;
        m_lastBroadcastMs = nowMs;
        const QJsonObject payload = buildStatusPayload();
        for (const ClientConn &c : m_connections) {
            if (c.isWebSocket) {
                sendWsText(c.socket, payload);
            }
        }
    }
}

void LinkServer::broadcastStatusNow() {
    const auto &cfg = m_config->data();
    m_latestSnapshot = m_monitor->collect(cfg.deviceName, cfg.watchedProcesses);
    emit telemetryUpdated(m_latestSnapshot);
    m_lastBroadcastSig = m_latestSnapshot.healthSignature();
    m_lastBroadcastMs = QDateTime::currentMSecsSinceEpoch();

    const QJsonObject payload = buildStatusPayload();
    for (const ClientConn &c : m_connections) {
        if (c.isWebSocket) {
            sendWsText(c.socket, payload);
        }
    }
}

QJsonObject LinkServer::buildStatusPayload() const {
    QJsonObject payload = m_latestSnapshot.toStatusJson();
    const PulseState pulse = evaluatePulseState(
        m_latestSnapshot.allHealthy, m_latestSnapshot.cpuPercent, m_latestSnapshot.memoryPercent,
        m_extHasActiveWork, m_extHasReadyWork, m_extHasWarning || m_quotaBurnWarning,
        m_extHasCriticalAlert || m_quotaBurnCritical);
    payload.insert(QStringLiteral("pulse_state"), pulseStateToWireName(pulse));
    payload.insert(QStringLiteral("protocol_version"), 3);
    return payload;
}

void LinkServer::setExternalPulseFlags(bool hasActiveWork, bool hasReadyWork, bool hasWarning,
                                       bool hasCriticalAlert) {
    if (hasActiveWork == m_extHasActiveWork && hasReadyWork == m_extHasReadyWork
        && hasWarning == m_extHasWarning && hasCriticalAlert == m_extHasCriticalAlert) {
        return;
    }
    m_extHasActiveWork = hasActiveWork;
    m_extHasReadyWork = hasReadyWork;
    m_extHasWarning = hasWarning;
    m_extHasCriticalAlert = hasCriticalAlert;
    broadcastStatusNow();
}

void LinkServer::setExternalQuotaBurnState(bool warning, bool critical) {
    if (warning == m_quotaBurnWarning && critical == m_quotaBurnCritical) {
        return;
    }
    m_quotaBurnWarning = warning;
    m_quotaBurnCritical = critical;
    broadcastStatusNow();
}

void LinkServer::broadcastV3Envelope(const QString &realm, const QString &action, const QJsonObject &payload) {    ProtocolV3Envelope env;
    env.realm = realm;
    env.action = action;
    env.payload = payload;
    env.ts = QDateTime::currentMSecsSinceEpoch();
    env.valid = true;
    const QJsonObject obj = env.toJson();
    for (const ClientConn &c : m_connections) {
        if (c.isWebSocket) {
            sendWsText(c.socket, obj);
        }
    }
}

void LinkServer::broadcastModuleEvent(const QString &moduleId, const QString &action, const QJsonObject &payload) {
    QJsonObject envelope;
    envelope.insert(QStringLiteral("type"), QStringLiteral("module_event"));
    envelope.insert(QStringLiteral("module"), moduleId);
    envelope.insert(QStringLiteral("action"), action);
    envelope.insert(QStringLiteral("payload"), payload);
    for (const ClientConn &c : m_connections) {
        if (c.isWebSocket) {
            sendWsText(c.socket, envelope);
        }
    }
}

}  // namespace hajimi
