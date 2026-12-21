#pragma once

#include "core/AlertManager.h"
#include "core/AppConfig.h"

#include <QHash>
#include <QJsonObject>
#include <QList>
#include <QNetworkAccessManager>
#include <QNetworkRequest>
#include <QObject>
#include <QSslError>
#include <QString>
#include <QTcpSocket>
#include <QTimer>

namespace hajimi {

struct VpsServiceEntry {
    QString name;
    QString status;
    QString uptimeText;
    bool online = false;
};

/** v3 `custom_cards`，保留 status 以便把 error / warn 卡片升级为本地告警。 */
struct VpsCardEntry {
    QString title;
    QString value;
    QString status;
    bool hasStatus = false;

    QString displayText() const {
        if (!title.isEmpty() && !value.isEmpty()) {
            return QStringLiteral("%1 %2").arg(title, value);
        }
        return !title.isEmpty() ? title : value;
    }
};

struct VpsNodeSnapshot {
    QString nodeId;
    QString name;
    QString baseUrl;
    bool ok = false;
    int httpStatus = 0;
    int latencyMs = -1;
    QString errorMessage;
    QString hostname;
    double uptimeDays = 0.0;
    double cpuPercent = 0.0;
    double memoryPercent = 0.0;
    double diskPercent = 0.0;
    QString memoryDetail;
    QString diskDetail;
    QList<VpsServiceEntry> services;
    QList<VpsCardEntry> cards;
    QStringList customCards;
    QJsonObject raw;
    qint64 probedAtMs = 0;

    QString statusText() const {
        if (!ok) {
            return errorMessage.isEmpty() ? QStringLiteral("离线") : QStringLiteral("离线：%1").arg(errorMessage);
        }
        return latencyMs >= 0 ? QStringLiteral("在线 %1 ms").arg(latencyMs) : QStringLiteral("在线");
    }

    bool authFailed() const { return httpStatus == 401 || httpStatus == 403; }
};

/**
 * Read-only VPS probe client. Deliberately exposes NO SSH, password or private-key handling:
 * the only supported auth mechanism is a read-only `Authorization: Bearer <token>` over HTTPS.
 *
 * 自动低耗监测：内置 QTimer 按 AppConfig::vpsAutoRefreshSeconds 静默探测全部启用节点，
 * 启动 1.5 秒后先跑一轮；切页时若距上次探测超过 10 秒也会补一次静默刷新。
 */
class VpsProbeService : public QObject {
    Q_OBJECT

public:
    explicit VpsProbeService(QObject *parent = nullptr);

    void setNodes(const QList<VpsNodeConfig> &nodes);
    const QList<VpsNodeConfig> &nodes() const { return m_nodes; }

    void probeAll();
    void probeNode(const QString &nodeId);
    QHash<QString, VpsNodeSnapshot> snapshots() const { return m_snapshots; }

    /** 0 表示关闭自动刷新；其余按秒级周期静默执行 probeAll。 */
    void setAutoRefreshSeconds(int seconds);
    int autoRefreshSeconds() const { return m_autoRefreshSeconds; }
    void setAutoRefreshEnabled(bool enabled);
    bool autoRefreshEnabled() const { return m_autoRefreshSeconds > 0; }

    qint64 lastProbeStartedMs() const { return m_lastProbeStartedMs; }
    qint64 lastProbeFinishedMs() const { return m_lastProbeFinishedMs; }
    /** 页面切入时调用：距上次探测超过 staleMs 则补一次静默刷新。 */
    void requestProbeIfStale(int staleMs = 10000);

    static VpsNodeSnapshot parseStatusPayload(const VpsNodeConfig &node, const QJsonObject &body, int latencyMs,
                                              int httpStatus);
    /** Heuristic percent normalization shared with the UI and unit tests. */
    static double normalizePercent(double raw);

    /** HMAC-SHA256(secret, "GET:<tsUnixSec>") 的小写十六进制，与 vps-probe / Android 端完全一致。 */
    static QByteArray computeHmacSignature(const QString &secret, qint64 unixTsSec);
    /** 已配置 hmacSecret 时返回带 X-Hajimi-Timestamp / X-Hajimi-Signature 的请求。 */
    static QNetworkRequest applyAuthHeaders(const VpsNodeConfig &node, QNetworkRequest request, qint64 unixTsSec);

    /** Non-blocking TCP liveness probe used by the New 3DS LL LAN node (e.g. FTPD on port 5000). */
    void probe3ds(const QString &host, quint16 port, int timeoutMs = 1500);

signals:
    void snapshotUpdated(const hajimi::VpsNodeSnapshot &snapshot);
    void probe3dsFinished(bool online, int latencyMs, const QString &message);
    /** 节点离线、401/403 鉴权失败、服务掉线、custom_cards 异常等统一输出为本地告警。 */
    void vpsAlertTriggered(hajimi::AlertSeverity severity, const QString &title, const QString &detail,
                           const QString &dedupKey);
    /** 一轮静默/手动探测全部完成（用于刷新顶栏时间戳）。 */
    void probeRoundFinished();

private:
    QNetworkRequest buildRequest(const VpsNodeConfig &node) const;
    void publish(const VpsNodeSnapshot &snapshot);
    void evaluateAlerts(const VpsNodeSnapshot &previous, const VpsNodeSnapshot &current);
    void beginProbeRound();
    void endProbeRoundIfIdle();

    QNetworkAccessManager *m_nam;
    QList<VpsNodeConfig> m_nodes;
    QHash<QString, VpsNodeSnapshot> m_snapshots;
    QTimer *m_autoTimer = nullptr;
    int m_autoRefreshSeconds = 30;
    qint64 m_lastProbeStartedMs = 0;
    qint64 m_lastProbeFinishedMs = 0;
    int m_probesInFlight = 0;
    bool m_initialRefreshScheduled = false;
};

}  // namespace hajimi
