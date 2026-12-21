#pragma once

#include "core/AppConfig.h"
#include "core/CertificateManager.h"
#include "core/PairingManager.h"
#include "core/PulseProtocol.h"
#include "core/SystemMonitor.h"

#include <QElapsedTimer>
#include <QHash>
#include <QJsonObject>
#include <QObject>
#include <QSet>
#include <QSslServer>
#include <QSslSocket>
#include <QStringList>
#include <QTimer>

namespace hajimi {

class HookManager;
class MajulaStore;

/**
 * Unified single-port TLS server (default TCP 8765) serving BOTH:
 * - HTTPS REST endpoints (/api/health, /api/pair/exchange, /api/pair, /api/status,
 *   /api/config/processes, /api/processes/running)
 * - Authenticated RFC 6455 WSS WebSocket (/ws/heartbeat) with real-time telemetry & process push
 *
 * All protected endpoints require a valid 256-bit `shared_key` issued during QR/PIN pairing.
 *
 * Hardening applied to every request:
 * - Host header allow-list (defeats DNS rebinding of `127.0.0.1:8765`)
 * - Any non-empty browser Origin header is rejected (native Android/Qt clients never send one)
 * - Security response headers on every response, never an Access-Control-Allow-Origin
 * - Per-peer-IP PIN failure counter with 5-failure rotation and 60 s cooldown (HTTP 429)
 * - Constant-time comparison of every token / pair token / 6-digit PIN
 * - 10 s timeout for connections that never finish sending request headers
 */
class LinkServer : public QObject {
    Q_OBJECT

public:
    bool profileSyncAllowed(const QString &peer) const;
    bool allowProfileSync(const QString &peer, bool enabled);
    explicit LinkServer(AppConfig *config,
                        CertificateManager *certManager,
                        PairingManager *pairingManager,
                        SystemMonitor *monitor,
                        QObject *parent = nullptr);
    /** 兼容旧构造的可选 HookManager 重载。 */
    explicit LinkServer(AppConfig *config,
                        CertificateManager *certManager,
                        PairingManager *pairingManager,
                        SystemMonitor *monitor,
                        HookManager *hookManager,
                        QObject *parent = nullptr);
    ~LinkServer() override;

    bool start();
    void stop();
    bool isRunning() const { return m_sslServer && m_sslServer->isListening(); }
    quint16 listeningPort() const { return m_sslServer ? m_sslServer->serverPort() : 0; }
    quint16 preferredPort() const { return m_preferredPort; }
    int connectedClientCount() const;
    const SystemTelemetrySnapshot &latestSnapshot() const { return m_latestSnapshot; }
    QString lastError() const { return m_lastError; }

    void disconnectAllClients(quint16 wsCloseCode = 4401);
    void broadcastStatusNow();
    void broadcastModuleEvent(const QString &moduleId, const QString &action, const QJsonObject &payload);
    /** 协议 v3 标准信封广播。 */
    void broadcastV3Envelope(const QString &realm, const QString &action, const QJsonObject &payload);
    /** 告警 / Stage 2 Hook 外部态势：任一标志变化立即推送一次五态脉搏。 */
    void setExternalPulseFlags(bool hasActiveWork, bool hasReadyWork, bool hasWarning, bool hasCriticalAlert);
    /** 额度异常烧钱预警独立叠加，避免覆盖 Hook 脉搏标志。 */
    void setExternalQuotaBurnState(bool warning, bool critical);
    void setHookManager(HookManager *manager);
    /** 返回当前注入的本地事件钩子管理器（可能为空）。 */
    HookManager *hookManager() const { return m_hookManager; }
    /** 注入可选的如蜜加密仓库；为空时 /api/majula/sync 返回 503。 */
    void setMajulaStore(MajulaStore *store) { m_majulaStore = store; }

    /** 常量时间逐字节比对（Token / 配对令牌 / 6 位 PIN 统一走这里，防时序侧信道）。 */
    static bool constantTimeEquals(const QByteArray &a, const QByteArray &b);

    /** Host 头白名单校验：去端口后仅允许回环、本机主机名与合法 IP 字面量。 */
    static bool isAllowedHostHeader(const QString &hostHeader, const QString &deviceName);

    /** 请求是否携带浏览器 Origin（含 WebSocket 升级）；任何非空 Origin 都必须拒绝。 */
    static bool hasBrowserOrigin(const QHash<QString, QString> &headers);

    static constexpr int kMaxPinFailures = 5;
    static constexpr int kPinCooldownSeconds = 60;
    static constexpr int kHandshakeTimeoutMs = 10000;
    static constexpr int kMaxHookBodyBytes = 16 * 1024;
    static constexpr int kMaxMajulaBodyBytes = 262144;

    struct PairGuardState {
        int consecutiveFailures = 0;
        qint64 cooldownUntilMs = 0;
    };
    /** 供 UI / 测试读取当前 PIN 失败与冷却状态。 */
    PairGuardState pairGuardState(const QString &peerIp) const;
    int cooldownSecondsRemaining(const QString &peerIp) const;

signals:
    void wristNoteChanged();
    void clientCountChanged(int count);
    void telemetryUpdated(const hajimi::SystemTelemetrySnapshot &snapshot);
    void clientPaired(const QString &clientName);
    void moduleEventReceived(const QString &moduleId, const QString &action, const QJsonObject &payload);
    void v3EnvelopeReceived(const QString &realm, const QString &action, const QJsonObject &payload, qint64 ts);
    void pairingGuardTriggered(const QString &peerIp, int cooldownSeconds);
    /** 安全拦截事件（PIN 锁定 / Host 重绑定 / Origin 跨站），供 AlertManager 落盘与悬浮告警。 */
    void securityAlertTriggered(const QString &title, const QString &detail);
    /** 受监控进程整体健康状态从正常变为异常（或异常恢复）时发射。 */
    void monitoredProcessHealthChanged(bool allHealthy, const QString &detail);

private slots:
    void onPendingConnection();
    void onMonitorTick();

private:
    struct ClientConn {
        QSslSocket *socket = nullptr;
        bool isWebSocket = false;
        bool drainingToClose = false;
        QByteArray readBuf;
        QString peerLabel;
        QElapsedTimer handshakeTimer;
    };

    void handleSocketReadyRead(QSslSocket *socket);
    void handleSocketDisconnected(QSslSocket *socket);

    void tryProcessHttpOrUpgrade(ClientConn &conn);
    void handleHttpRequest(ClientConn &conn,
                           const QString &method,
                           const QString &rawTarget,
                           const QHash<QString, QString> &headers,
                           const QByteArray &body);
    void handleWebSocketUpgrade(ClientConn &conn,
                                const QString &rawTarget,
                                const QHash<QString, QString> &headers);
    void processWebSocketFrames(ClientConn &conn);

    void sendHttpJson(QSslSocket *socket, int statusCode, const QByteArray &reason, const QJsonObject &obj);
    void sendWsFrame(QSslSocket *socket, unsigned char opcode, const QByteArray &payload);
    void sendWsText(QSslSocket *socket, const QJsonObject &obj);
    void sendWsClose(QSslSocket *socket, quint16 code, const QByteArray &reason = QByteArray());

    bool isPairCoolingDown(const QString &peerIp, int *secondsRemaining = nullptr) const;
    void registerPairFailure(const QString &peerIp);
    void clearPairFailures(const QString &peerIp);
    void sendPairCooldownResponse(QSslSocket *socket, int secondsRemaining);
    QJsonObject buildPairSuccessPayload(const QString &sharedKey) const;
    QJsonObject buildStatusPayload() const;

    AppConfig *m_config;
    CertificateManager *m_certManager;
    PairingManager *m_pairingManager;
    SystemMonitor *m_monitor;
    HookManager *m_hookManager = nullptr;
    MajulaStore *m_majulaStore = nullptr;

    QSslServer *m_sslServer = nullptr;
    QTimer *m_monitorTimer = nullptr;
    QTimer *m_handshakeSweepTimer = nullptr;
    QHash<QSslSocket *, ClientConn> m_connections;
    QHash<QString, PairGuardState> m_pairGuards;

    SystemTelemetrySnapshot m_latestSnapshot;
    QString m_lastBroadcastSig;
    qint64 m_lastBroadcastMs = 0;
    QString m_lastError;
    quint16 m_preferredPort = 0;
    bool m_lastAllHealthy = true;
    bool m_hasHealthBaseline = false;
    bool m_extHasActiveWork = false;
    bool m_extHasReadyWork = false;
    bool m_extHasWarning = false;
    bool m_extHasCriticalAlert = false;
    bool m_quotaBurnWarning = false;
    bool m_quotaBurnCritical = false;
    QSet<QString> m_reportedSecurityAlerts;
};

}  // namespace hajimi
