#pragma once

#include "core/AppConfig.h"
#include "core/AlertManager.h"

#include <QHash>
#include <QJsonObject>
#include <QNetworkAccessManager>
#include <QNetworkRequest>
#include <QObject>
#include <QString>

namespace hajimi {

class QuotaBurnMonitor;

struct QuotaWindow {
    QString label;
    int percent = 0;
    QString resetText;
};

struct QuotaSnapshot {
    QString platformId;
    QString displayName;
    bool ok = false;
    bool configured = false;
    bool available = true;
    QString statusText;
    QString errorMessage;
    QString tierText;
    QString balanceText;
    QString spentText;
    /** 已解析的美元数字，供异常烧钱速率熔断哨兵使用；未知为 -1。 */
    double balanceUsd = -1.0;
    double spentUsd = -1.0;
    QString resetText;
    int primaryPercent = 0;
    QString primaryLabel;
    QList<QuotaWindow> windows;
    QJsonObject raw;
    qint64 updatedAtMs = 0;

    QString monogram() const {
        if (platformId == QStringLiteral("commandcode")) return QStringLiteral("GOAT");
        if (platformId == QStringLiteral("deepseek")) return QStringLiteral("DS");
        if (platformId == QStringLiteral("opencode")) return QStringLiteral("OC");
        return displayName.isEmpty() ? QStringLiteral("AI") : displayName.left(2).toUpper();
    }
};

/**
 * Queries real AI provider quota APIs.
 *
 * Command Code GOAT mandates `User-Agent: cli` on every single request, so that header is attached
 * unconditionally for any endpoint served by `api.commandcode.ai`.
 */
class QuotaService : public QObject {
    Q_OBJECT

public:
    explicit QuotaService(QObject *parent = nullptr);

    void setPlatforms(const QList<QuotaPlatformConfig> &platforms);
    const QList<QuotaPlatformConfig> &platforms() const { return m_platforms; }
    void setBurnMonitor(QuotaBurnMonitor *monitor) { m_burnMonitor = monitor; }
    QuotaBurnMonitor *burnMonitor() const { return m_burnMonitor; }
    void setBurnConfig(const QuotaBurnConfig &config) { m_burnConfig = config; }

    void refreshAll();
    void refreshPlatform(const QString &platformId);
    QList<QuotaSnapshot> snapshots() const;

    /** Pure parsing helpers, exposed so unit tests can validate them without network access. */
    static QuotaSnapshot parseCommandCode(const QuotaPlatformConfig &cfg, const QJsonObject &credits,
                                          const QJsonObject &usage, const QJsonObject &subscriptions,
                                          qint64 nowMs);
    static QuotaSnapshot parseDeepSeek(const QuotaPlatformConfig &cfg, const QJsonObject &body, qint64 nowMs);
    static QuotaSnapshot parseGeneric(const QuotaPlatformConfig &cfg, const QJsonObject &body, qint64 nowMs);
    static QString formatCountdown(qint64 resetEpochMs, qint64 nowMs);

signals:
    void snapshotUpdated(const hajimi::QuotaSnapshot &snapshot);
    void refreshStarted(const QString &platformId);
    void refreshFinished();
    /** AI 额度接口鉴权失败或异常错误，供 AlertManager 落盘与悬浮告警。 */
    void quotaAlertTriggered(hajimi::AlertSeverity severity, const QString &title, const QString &detail,
                             const QString &dedupKey);
    /** 额度烧钱预警联动：warning / critical 供 LinkServer 五态脉搏使用。 */
    void quotaBurnPulseChanged(bool warning, bool critical);

private:
    void fetchCommandCode(const QuotaPlatformConfig &cfg);
    void fetchDeepSeek(const QuotaPlatformConfig &cfg);
    void fetchGeneric(const QuotaPlatformConfig &cfg);
    QNetworkRequest buildRequest(const QuotaPlatformConfig &cfg, const QString &path) const;
    void publish(const QuotaSnapshot &snapshot);
    QuotaSnapshot failureSnapshot(const QuotaPlatformConfig &cfg, const QString &message, int httpStatus) const;
    void completeOne();

    QNetworkAccessManager *m_nam;
    QList<QuotaPlatformConfig> m_platforms;
    QHash<QString, QuotaSnapshot> m_snapshots;
    QuotaBurnMonitor *m_burnMonitor = nullptr;
    QuotaBurnConfig m_burnConfig;
    int m_platformsInFlight = 0;
};

}  // namespace hajimi
