#pragma once

#include <QDateTime>
#include <QList>
#include <QJsonObject>
#include <QObject>
#include <QString>
#include <QStringList>

namespace hajimi {

enum class ThemeMode {
    System = 0,
    DawnLight = 1,
    DuskDark = 2,
};

enum class ClipboardSyncMode {
    AutoBidirectional = 0,
    ManualPushOnly = 1,
};

struct PairedClientRecord {
    QString id;
    QString clientName;
    QString sharedKey;
    qint64 pairedAtEpochSec = 0;
};

struct RumiNotionConfig {
    QString notionToken;
    QString todoDatabaseId;
    QString ideaDatabaseId;
    QString checkinDatabaseId;
};

struct QuotaPlatformConfig {
    QString id;
    QString displayName;
    QString baseUrl;
    QString apiKey;
    bool enabled = true;
    QString platform;
};

struct VpsNodeConfig {
    QString id;
    QString name;
    QString baseUrl;
    QString bearerToken;
    QString hmacSecret;
    QString certFingerprintSha256;
    bool enabled = true;
};

struct KindleConfig {
    QString kindleEmail;
    QString lastClippingsPath;
    QString sendToKindleDir;
};

/** AI 额度异常烧钱熔断阈值。 */
struct QuotaBurnConfig {
    int burnWindowMinutes = 15;
    double burnThresholdUsd = 5.0;
    double minBalanceUsd = 2.0;
};

struct DesktopConfigData {
    QString deviceName;
    quint16 port = 8765;
    bool allowPortFallback = true;
    bool quietHours = false;
    int quietStart = 22;
    int quietEnd = 8;
    bool muteWhileActive = false;
    int phoneLowPercent = 20;
    int heartbeatIntervalMs = 2000;
    ThemeMode themeMode = ThemeMode::System;
    bool startMinimized = false;
    QStringList watchedProcesses;
    QList<PairedClientRecord> pairedClients;

    // Global privacy shield (mask IP / URL / fingerprint / money across all six modules)
    bool privacyShieldEnabled = true;

    // 冻结的 Kindle（KPW6 摘录回流）模块：默认隐藏于主导航，仅配置开启时渲染。
    bool showLegacyKindleModule = false;

    // Clipboard module
    ClipboardSyncMode clipboardMode = ClipboardSyncMode::AutoBidirectional;
    bool clipboardPrivacyMask = true;

    // Rumi desktop sync (Notion)
    RumiNotionConfig rumi;

    // Kindle clippings -> Notion
    KindleConfig kindle;

    // 本地事件钩子令牌：首次缺失时生成 256-bit 随机 hex，磁盘上只会是 DPAPI 密文。
    QString hookToken;

    // AI quota board
    QList<QuotaPlatformConfig> quotaPlatforms;
    int quotaAutoRefreshMinutes = 15;
    QuotaBurnConfig quotaBurn;

    // VPS & 3DS nodes
    QList<VpsNodeConfig> vpsNodes;
    QString n3dsHost;
    quint16 n3dsPort = 5000;
    /** 自动静默探测间隔（秒）：15 / 30 / 60，0 表示仅手动。 */
    int vpsAutoRefreshSeconds = 30;
};

class AppConfig : public QObject {
    Q_OBJECT

public:
    explicit AppConfig(const QString &overrideDir = QString(), QObject *parent = nullptr);

    QString configDir() const { return m_configDir; }
    QString configFilePath() const;
    DesktopConfigData &mutableData() { return m_data; }
    const DesktopConfigData &data() const { return m_data; }

    bool load();
    QJsonObject syncProfiles() const;
    bool applySyncProfiles(const QJsonObject &data);
    /** 落盘 config.json：所有敏感凭据经 SecureSecretStore(DPAPI) 加密后再写入。 */
    bool save() const;
    /** 磁盘上的 config.json 是否仍含有明文密钥（用于触发一次安全回写迁移）。 */
    bool configFileHasPlaintextSecrets() const;

    void setDeviceName(const QString &name);
    void setPort(quint16 port);
    void setThemeMode(ThemeMode mode);
    void setWatchedProcesses(const QStringList &processes);

    void setClipboardMode(ClipboardSyncMode mode);
    void setClipboardPrivacyMask(bool enabled);
    void setPrivacyShieldEnabled(bool enabled);
    void setShowLegacyKindleModule(bool enabled);
    void setVpsAutoRefreshSeconds(int seconds);
    void setRumiConfig(const RumiNotionConfig &cfg);
    void setKindleConfig(const KindleConfig &cfg);
    void setQuotaPlatforms(const QList<QuotaPlatformConfig> &platforms);
    void setQuotaAutoRefreshMinutes(int minutes);
    void setQuotaBurnConfig(const QuotaBurnConfig &config);
    void setVpsNodes(const QList<VpsNodeConfig> &nodes);
    void setN3dsEndpoint(const QString &host, quint16 port);

    PairedClientRecord addPairedClient(const QString &clientName, const QString &sharedKey);
    bool revokeAllPairedClients();
    bool hasValidSharedKey(const QString &candidateKey) const;
    /** 本地 hook_token 常量时间校验（与任一 shared_key 独立）。 */
    bool hasValidHookToken(const QString &candidate) const;
    /** 受保护 Hook 接口鉴权：任一已配对 shared_key 或本地 hook_token。 */
    bool hasValidHookAuthToken(const QString &candidate) const;

    static QList<QuotaPlatformConfig> defaultQuotaPlatforms();
    static bool isAutoStartEnabled();
    static bool setAutoStartEnabled(bool enabled);

signals:
    void configChanged();
    void watchedProcessesChanged(const QStringList &processes);
    void pairedClientsChanged();
    void themeModeChanged(ThemeMode mode);
    void clipboardSettingsChanged();
    void quotaPlatformsChanged();
    void syncedNodesChanged();
    /** 全局隐私护盾开关变化：所有模块据此重新渲染脱敏文本。 */
    void privacyShieldChanged(bool enabled);
    /** VPS 自动刷新间隔变化。 */
    void vpsAutoRefreshChanged(int seconds);

private:
    QString m_configDir;
    DesktopConfigData m_data;
};

}  // namespace hajimi
