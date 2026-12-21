#include "core/AppConfig.h"

#include "core/SecureSecretStore.h"

#include <QCoreApplication>
#include <QDir>
#include <QFile>
#include <QHostInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QRandomGenerator>
#include <QSet>
#include <QRegularExpression>
#include <QUrl>
#include <QSaveFile>
#include <QSettings>
#include <QStandardPaths>
#include <QUuid>

namespace hajimi {

namespace {

/** 生成 256-bit（64 位小写 hex）本地 Hook 令牌。 */
QString generateHookToken() {
    QByteArray bytes;
    bytes.reserve(32);
    for (int i = 0; i < 8; ++i) {
        const quint32 word = QRandomGenerator::system()->generate();
        for (int shift = 24; shift >= 0; shift -= 8) {
            bytes.append(static_cast<char>((word >> shift) & 0xFF));
        }
    }
    return QString::fromLatin1(bytes.toHex());
}

bool constantTimeEquals(const QByteArray &a, const QByteArray &b) {
    if (a.size() != b.size() || a.isEmpty()) {
        return false;
    }
    unsigned char diff = 0;
    for (int i = 0; i < a.size(); ++i) {
        diff |= static_cast<unsigned char>(a.at(i)) ^ static_cast<unsigned char>(b.at(i));
    }
    return diff == 0;
}

/** 读取时解密：旧明文（无 dpapi:v1: 前缀）原样返回，供 load() 触发一次迁移回写。 */
QString secretFromJson(const QJsonObject &obj, const QString &key) {
    return SecureSecretStore::decryptString(obj.value(key).toString().trimmed());
}

/** 写入时加密：空串保持空串，避免 config.json 出现无意义的密文块。 */
QString secretToJson(const QString &plain) {
    return SecureSecretStore::encryptString(plain);
}

// Fail closed if a profile was copied from a different Windows account. In particular,
// do not regenerate the hook token and overwrite other credentials during migration.
bool profileReadable(const QJsonObject &root) {
    auto valid = [](const QJsonObject &obj, const QString &key) {
        const auto value = obj.value(key).toString().trimmed();
        return !SecureSecretStore::isEncrypted(value) || SecureSecretStore::canDecrypt(value);
    };
    if (!valid(root, "hook_token") || !valid(root.value("rumi").toObject(), "notion_token")) return false;
    for (const auto &item : root.value("paired_clients").toArray())
        if (!valid(item.toObject(), "shared_key")) return false;
    for (const auto &item : root.value("quota_platforms").toArray())
        if (!valid(item.toObject(), "api_key")) return false;
    for (const auto &item : root.value("vps_nodes").toArray())
        if (!valid(item.toObject(), "bearer_token") || !valid(item.toObject(), "hmac_secret")) return false;
    return true;
}

QString themeToString(ThemeMode mode) {
    switch (mode) {
        case ThemeMode::DawnLight: return QStringLiteral("dawn");
        case ThemeMode::DuskDark: return QStringLiteral("dusk");
        case ThemeMode::System:
        default: return QStringLiteral("system");
    }
}

ThemeMode themeFromString(const QString &str) {
    const QString lower = str.trimmed().toLower();
    if (lower == QStringLiteral("dawn") || lower == QStringLiteral("light")) {
        return ThemeMode::DawnLight;
    }
    if (lower == QStringLiteral("dusk") || lower == QStringLiteral("dark")) {
        return ThemeMode::DuskDark;
    }
    return ThemeMode::System;
}

QJsonObject quotaPlatformToJson(const QuotaPlatformConfig &p) {
    QJsonObject obj;
    obj.insert(QStringLiteral("id"), p.id);
    obj.insert(QStringLiteral("name"), p.displayName);
    obj.insert("platform", p.platform);
    obj.insert(QStringLiteral("base_url"), p.baseUrl);
    obj.insert(QStringLiteral("api_key"), secretToJson(p.apiKey));
    obj.insert(QStringLiteral("enabled"), p.enabled);
    return obj;
}

QuotaPlatformConfig quotaPlatformFromJson(const QJsonObject &obj) {
    QuotaPlatformConfig p;
    p.id = obj.value(QStringLiteral("id")).toString().trimmed();
    p.displayName = obj.value(QStringLiteral("name")).toString().trimmed();
    p.baseUrl = obj.value(QStringLiteral("base_url")).toString().trimmed();
    p.platform = obj.value("platform").toString();
    p.apiKey = secretFromJson(obj, QStringLiteral("api_key"));
    p.enabled = obj.value(QStringLiteral("enabled")).toBool(true);
    return p;
}

QJsonObject vpsNodeToJson(const VpsNodeConfig &n) {
    QJsonObject obj;
    obj.insert(QStringLiteral("id"), n.id);
    obj.insert(QStringLiteral("name"), n.name);
    obj.insert(QStringLiteral("base_url"), n.baseUrl);
    obj.insert(QStringLiteral("bearer_token"), secretToJson(n.bearerToken));
    obj.insert(QStringLiteral("hmac_secret"), secretToJson(n.hmacSecret));
    obj.insert(QStringLiteral("cert_fp"), n.certFingerprintSha256);
    obj.insert(QStringLiteral("enabled"), n.enabled);
    return obj;
}

VpsNodeConfig vpsNodeFromJson(const QJsonObject &obj) {
    VpsNodeConfig n;
    n.id = obj.value(QStringLiteral("id")).toString().trimmed();
    n.name = obj.value(QStringLiteral("name")).toString().trimmed();
    n.baseUrl = obj.value(QStringLiteral("base_url")).toString().trimmed();
    n.bearerToken = secretFromJson(obj, QStringLiteral("bearer_token"));
    n.hmacSecret = secretFromJson(obj, QStringLiteral("hmac_secret"));
    n.certFingerprintSha256 = obj.value(QStringLiteral("cert_fp")).toString().trimmed().toLower();
    n.enabled = obj.value(QStringLiteral("enabled")).toBool(true);
    if (n.id.isEmpty()) {
        n.id = QUuid::createUuid().toString(QUuid::WithoutBraces);
    }
    return n;
}

QString normalizedBaseUrl(const QString &raw) {
    QString url = raw.trimmed();
    while (url.endsWith(QLatin1Char('/'))) {
        url.chop(1);
    }
    return url;
}

/** 自动刷新仅支持 15 / 30 / 60 / 0（手动），其他数值回落到 30 秒。 */
int normalizedVpsRefreshSeconds(int seconds) {
    switch (seconds) {
        case 0:
        case 15:
        case 30:
        case 60:
            return seconds;
        default:
            return 30;
    }
}

}  // namespace

AppConfig::AppConfig(const QString &overrideDir, QObject *parent)
    : QObject(parent) {
    if (!overrideDir.isEmpty()) {
        m_configDir = overrideDir;
    } else {
        m_configDir = QStandardPaths::writableLocation(QStandardPaths::AppLocalDataLocation);
        if (m_configDir.isEmpty()) {
            m_configDir = QDir::homePath() + QStringLiteral("/.hajimi-desktop");
        }
    }
    QDir().mkpath(m_configDir);

    m_data.deviceName = QHostInfo::localHostName().trimmed();
    if (m_data.deviceName.isEmpty()) {
        m_data.deviceName = QStringLiteral("Hajimi-PC");
    }
    m_data.quotaPlatforms = defaultQuotaPlatforms();
    load();
}

QList<QuotaPlatformConfig> AppConfig::defaultQuotaPlatforms() {
    QList<QuotaPlatformConfig> list;
    QuotaPlatformConfig goat;
    goat.id = QStringLiteral("commandcode");
    goat.displayName = QStringLiteral("Command Code GOAT");
    goat.baseUrl = QStringLiteral("https://api.commandcode.ai");
    list.append(goat);

    QuotaPlatformConfig deepseek;
    deepseek.id = QStringLiteral("deepseek");
    deepseek.displayName = QStringLiteral("DeepSeek");
    deepseek.baseUrl = QStringLiteral("https://api.deepseek.com");
    list.append(deepseek);

    QuotaPlatformConfig opencode;
    opencode.id = QStringLiteral("opencode");
    opencode.displayName = QStringLiteral("OpenCode Go");
    opencode.baseUrl = QStringLiteral("https://api.opencode.ai");
    list.append(opencode);
    return list;
}

QString AppConfig::configFilePath() const {
    return QDir(m_configDir).filePath(QStringLiteral("config.json"));
}

bool AppConfig::load() {
    QFile file(configFilePath());
    if (!file.exists()) {
        m_data.hookToken = generateHookToken();
        return save();
    }
    if (!file.open(QIODevice::ReadOnly)) {
        return false;
    }

    const QJsonDocument doc = QJsonDocument::fromJson(file.readAll());
    file.close();  // release the handle so the migration rewrite below can replace it on Windows
    if (!doc.isObject()) {
        return false;
    }
    const QJsonObject root = doc.object();
    if (!profileReadable(root)) return false;

    const QString name = root.value(QStringLiteral("device_name")).toString().trimmed();
    if (!name.isEmpty()) {
        m_data.deviceName = name;
    }
    const int p = root.value(QStringLiteral("port")).toInt(8765);
    if (p >= 1024 && p <= 65535) {
        m_data.port = static_cast<quint16>(p);
    }
    m_data.allowPortFallback = root.value("allow_port_fallback").toBool(true);
    m_data.quietHours = root.value("quiet_hours").toBool(false);
    m_data.quietStart = qBound(0, root.value("quiet_start").toInt(22), 23);
    m_data.quietEnd = qBound(0, root.value("quiet_end").toInt(8), 23);
    m_data.muteWhileActive = root.value("mute_while_active").toBool(false);
    m_data.phoneLowPercent = qBound(0, root.value("phone_low_percent").toInt(20), 100);
    m_data.heartbeatIntervalMs = qBound(1000, root.value(QStringLiteral("heartbeat_interval_ms")).toInt(2000), 10000);
    m_data.themeMode = themeFromString(root.value(QStringLiteral("theme_mode")).toString());
    m_data.startMinimized = root.value(QStringLiteral("start_minimized")).toBool(false);
    m_data.privacyShieldEnabled = root.value(QStringLiteral("privacy_shield_enabled")).toBool(true);
    m_data.showLegacyKindleModule =
        root.value(QStringLiteral("show_legacy_kindle_module")).toBool(false);
    m_data.hookToken = secretFromJson(root, QStringLiteral("hook_token")).trimmed();

    m_data.watchedProcesses.clear();
    const QJsonArray procArr = root.value(QStringLiteral("watched_processes")).toArray();
    for (const QJsonValue &val : procArr) {
        const QString proc = val.toString().trimmed();
        if (!proc.isEmpty() && !m_data.watchedProcesses.contains(proc, Qt::CaseInsensitive)) {
            m_data.watchedProcesses.append(proc);
        }
    }

    m_data.pairedClients.clear();
    const QJsonArray clientArr = root.value(QStringLiteral("paired_clients")).toArray();
    for (const QJsonValue &val : clientArr) {
        const QJsonObject obj = val.toObject();
        PairedClientRecord rec;
        rec.id = obj.value(QStringLiteral("id")).toString();
        rec.clientName = obj.value(QStringLiteral("client_name")).toString();
        rec.sharedKey = secretFromJson(obj, QStringLiteral("shared_key"));
        rec.pairedAtEpochSec = obj.value(QStringLiteral("paired_at")).toInteger(0);
        if (!rec.sharedKey.isEmpty()) {
            if (rec.id.isEmpty()) {
                rec.id = QUuid::createUuid().toString(QUuid::WithoutBraces);
            }
            m_data.pairedClients.append(rec);
        }
    }

    // Clipboard module settings
    const QString clipMode = root.value(QStringLiteral("clipboard_mode")).toString().trimmed().toLower();
    m_data.clipboardMode = (clipMode == QStringLiteral("manual")) ? ClipboardSyncMode::ManualPushOnly
                                                                 : ClipboardSyncMode::AutoBidirectional;
    m_data.clipboardPrivacyMask = root.value(QStringLiteral("clipboard_privacy_mask")).toBool(true);

    // Rumi / Notion
    const QJsonObject rumi = root.value(QStringLiteral("rumi")).toObject();
    if (!rumi.isEmpty()) {
        m_data.rumi.notionToken = secretFromJson(rumi, QStringLiteral("notion_token"));
        m_data.rumi.todoDatabaseId = rumi.value(QStringLiteral("todo_db")).toString().trimmed();
        m_data.rumi.ideaDatabaseId = rumi.value(QStringLiteral("idea_db")).toString().trimmed();
        m_data.rumi.checkinDatabaseId = rumi.value(QStringLiteral("checkin_db")).toString().trimmed();
    }

    // Kindle
    const QJsonObject kindle = root.value(QStringLiteral("kindle")).toObject();
    if (!kindle.isEmpty()) {
        m_data.kindle.kindleEmail = kindle.value(QStringLiteral("email")).toString().trimmed();
        m_data.kindle.lastClippingsPath = kindle.value(QStringLiteral("last_path")).toString().trimmed();
        m_data.kindle.sendToKindleDir = kindle.value(QStringLiteral("send_dir")).toString().trimmed();
    }

    // Quota platforms
    const QJsonArray quotaArr = root.value(QStringLiteral("quota_platforms")).toArray();
    if (!quotaArr.isEmpty()) {
        QList<QuotaPlatformConfig> loaded;
        for (const QJsonValue &val : quotaArr) {
            QuotaPlatformConfig p = quotaPlatformFromJson(val.toObject());
            if (!p.id.isEmpty()) {
                loaded.append(p);
            }
        }
        if (!loaded.isEmpty()) {
            m_data.quotaPlatforms = loaded;
        }
    }
    m_data.quotaAutoRefreshMinutes = qBound(0, root.value(QStringLiteral("quota_auto_refresh_min")).toInt(15), 240);
    const QJsonObject burn = root.value(QStringLiteral("quota_burn")).toObject();
    m_data.quotaBurn.burnWindowMinutes =
        qBound(1, burn.value(QStringLiteral("burn_window_minutes")).toInt(15), 1440);
    m_data.quotaBurn.burnThresholdUsd =
        qMax(0.01, burn.value(QStringLiteral("burn_threshold_usd")).toDouble(5.0));
    m_data.quotaBurn.minBalanceUsd =
        qMax(0.0, burn.value(QStringLiteral("min_balance_usd")).toDouble(2.0));

    // VPS / 3DS nodes
    m_data.vpsNodes.clear();
    const QJsonArray vpsArr = root.value(QStringLiteral("vps_nodes")).toArray();
    for (const QJsonValue &val : vpsArr) {
        VpsNodeConfig n = vpsNodeFromJson(val.toObject());
        if (!n.baseUrl.isEmpty()) {
            m_data.vpsNodes.append(n);
        }
    }
    m_data.n3dsHost = root.value(QStringLiteral("n3ds_host")).toString().trimmed();
    const int n3dsPort = root.value(QStringLiteral("n3ds_port")).toInt(5000);
    if (n3dsPort > 0 && n3dsPort <= 65535) {
        m_data.n3dsPort = static_cast<quint16>(n3dsPort);
    }
    m_data.vpsAutoRefreshSeconds =
        normalizedVpsRefreshSeconds(root.value(QStringLiteral("vps_auto_refresh_sec")).toInt(30));

    // 旧版明文 config.json 自动迁移：内存中已是明文，立即安全回写为 DPAPI 密文，
    // 确保磁盘上不再残留任何明文密钥；hook_token 首次缺失时也在此生成并落盘。
    bool needRewrite = configFileHasPlaintextSecrets();
    if (m_data.hookToken.isEmpty()) {
        m_data.hookToken = generateHookToken();
        needRewrite = true;
    }
    if (needRewrite) {
        save();
    }
    return true;
}

bool AppConfig::save() const {
    if (m_data.hookToken.isEmpty()) return false;
    QDir().mkpath(m_configDir);
    QJsonObject root;
    root.insert(QStringLiteral("device_name"), m_data.deviceName);
    root.insert(QStringLiteral("port"), static_cast<int>(m_data.port));
    root.insert("allow_port_fallback", m_data.allowPortFallback);
    root.insert("quiet_hours", m_data.quietHours);
    root.insert("quiet_start", m_data.quietStart);
    root.insert("quiet_end", m_data.quietEnd);
    root.insert("mute_while_active", m_data.muteWhileActive);
    root.insert("phone_low_percent", m_data.phoneLowPercent);
    root.insert(QStringLiteral("heartbeat_interval_ms"), m_data.heartbeatIntervalMs);
    root.insert(QStringLiteral("theme_mode"), themeToString(m_data.themeMode));
    root.insert(QStringLiteral("start_minimized"), m_data.startMinimized);
    root.insert(QStringLiteral("privacy_shield_enabled"), m_data.privacyShieldEnabled);
    root.insert(QStringLiteral("show_legacy_kindle_module"), m_data.showLegacyKindleModule);
    root.insert(QStringLiteral("hook_token"), secretToJson(m_data.hookToken));

    QJsonArray procArr;
    for (const QString &proc : m_data.watchedProcesses) {
        procArr.append(proc);
    }
    root.insert(QStringLiteral("watched_processes"), procArr);

    QJsonArray clientArr;
    for (const PairedClientRecord &rec : m_data.pairedClients) {
        QJsonObject obj;
        obj.insert(QStringLiteral("id"), rec.id);
        obj.insert(QStringLiteral("client_name"), rec.clientName);
        obj.insert(QStringLiteral("shared_key"), secretToJson(rec.sharedKey));
        obj.insert(QStringLiteral("paired_at"), rec.pairedAtEpochSec);
        clientArr.append(obj);
    }
    root.insert(QStringLiteral("paired_clients"), clientArr);

    root.insert(QStringLiteral("clipboard_mode"),
                m_data.clipboardMode == ClipboardSyncMode::ManualPushOnly ? QStringLiteral("manual")
                                                                          : QStringLiteral("auto"));
    root.insert(QStringLiteral("clipboard_privacy_mask"), m_data.clipboardPrivacyMask);

    QJsonObject rumi;
    rumi.insert(QStringLiteral("notion_token"), secretToJson(m_data.rumi.notionToken));
    rumi.insert(QStringLiteral("todo_db"), m_data.rumi.todoDatabaseId);
    rumi.insert(QStringLiteral("idea_db"), m_data.rumi.ideaDatabaseId);
    rumi.insert(QStringLiteral("checkin_db"), m_data.rumi.checkinDatabaseId);
    root.insert(QStringLiteral("rumi"), rumi);

    QJsonObject kindle;
    kindle.insert(QStringLiteral("email"), m_data.kindle.kindleEmail);
    kindle.insert(QStringLiteral("last_path"), m_data.kindle.lastClippingsPath);
    kindle.insert(QStringLiteral("send_dir"), m_data.kindle.sendToKindleDir);
    root.insert(QStringLiteral("kindle"), kindle);

    QJsonArray quotaArr;
    for (const QuotaPlatformConfig &p : m_data.quotaPlatforms) {
        quotaArr.append(quotaPlatformToJson(p));
    }
    root.insert(QStringLiteral("quota_platforms"), quotaArr);
    root.insert(QStringLiteral("quota_auto_refresh_min"), m_data.quotaAutoRefreshMinutes);
    QJsonObject burn;
    burn.insert(QStringLiteral("burn_window_minutes"), m_data.quotaBurn.burnWindowMinutes);
    burn.insert(QStringLiteral("burn_threshold_usd"), m_data.quotaBurn.burnThresholdUsd);
    burn.insert(QStringLiteral("min_balance_usd"), m_data.quotaBurn.minBalanceUsd);
    root.insert(QStringLiteral("quota_burn"), burn);

    QJsonArray vpsArr;
    for (const VpsNodeConfig &n : m_data.vpsNodes) {
        vpsArr.append(vpsNodeToJson(n));
    }
    root.insert(QStringLiteral("vps_nodes"), vpsArr);
    root.insert(QStringLiteral("n3ds_host"), m_data.n3dsHost);
    root.insert(QStringLiteral("n3ds_port"), static_cast<int>(m_data.n3dsPort));
    root.insert(QStringLiteral("vps_auto_refresh_sec"), normalizedVpsRefreshSeconds(m_data.vpsAutoRefreshSeconds));

    // A failed DPAPI call may return its input. Verify the actual values prior to the atomic write.
    auto sealed = [](const QJsonValue &value, const QString &plain) {
        const auto encoded = value.toString();
        return plain.isEmpty() ? encoded.isEmpty() :
            SecureSecretStore::isEncrypted(encoded) && SecureSecretStore::decryptString(encoded) == plain;
    };
    if (!sealed(root.value("hook_token"), m_data.hookToken) ||
        !sealed(rumi.value("notion_token"), m_data.rumi.notionToken)) return false;
    for (int i = 0; i < clientArr.size(); ++i)
        if (!sealed(clientArr.at(i).toObject().value("shared_key"), m_data.pairedClients.at(i).sharedKey)) return false;
    for (int i = 0; i < quotaArr.size(); ++i)
        if (!sealed(quotaArr.at(i).toObject().value("api_key"), m_data.quotaPlatforms.at(i).apiKey)) return false;
    const auto savedNodes = root.value("vps_nodes").toArray();
    if (savedNodes.size() != m_data.vpsNodes.size()) return false;
    for (int i = 0; i < savedNodes.size(); ++i) {
        const auto node = savedNodes.at(i).toObject();
        if (!sealed(node.value("bearer_token"), m_data.vpsNodes.at(i).bearerToken) ||
            !sealed(node.value("hmac_secret"), m_data.vpsNodes.at(i).hmacSecret)) return false;
    }

    QSaveFile file(configFilePath());
    if (!file.open(QIODevice::WriteOnly)) {
        return false;
    }
    const auto bytes = QJsonDocument(root).toJson(QJsonDocument::Indented);
    if (file.write(bytes) != bytes.size()) return false;
    return file.commit();
}

bool AppConfig::configFileHasPlaintextSecrets() const {
    QFile file(configFilePath());
    if (!file.open(QIODevice::ReadOnly)) {
        return false;
    }
    const QJsonDocument doc = QJsonDocument::fromJson(file.readAll());
    file.close();
    if (!doc.isObject()) {
        return false;
    }
    const QJsonObject root = doc.object();

    auto plain = [](const QJsonValue &value) {
        if (!value.isString()) {
            return false;
        }
        const QString text = value.toString();
        return !text.isEmpty() && !SecureSecretStore::isEncrypted(text);
    };

    for (const QJsonValue &v : root.value(QStringLiteral("paired_clients")).toArray()) {
        if (plain(v.toObject().value(QStringLiteral("shared_key")))) return true;
    }
    if (plain(root.value(QStringLiteral("rumi")).toObject().value(QStringLiteral("notion_token")))) return true;
    for (const QJsonValue &v : root.value(QStringLiteral("quota_platforms")).toArray()) {
        if (plain(v.toObject().value(QStringLiteral("api_key")))) return true;
    }
    for (const QJsonValue &v : root.value(QStringLiteral("vps_nodes")).toArray()) {
        const QJsonObject node = v.toObject();
        if (plain(node.value(QStringLiteral("bearer_token"))) || plain(node.value(QStringLiteral("hmac_secret")))) {
            return true;
        }
    }
    if (plain(root.value(QStringLiteral("hook_token")))) return true;
    return false;
}

void AppConfig::setDeviceName(const QString &name) {    const QString cleaned = name.trimmed();
    if (cleaned.isEmpty() || cleaned == m_data.deviceName) {
        return;
    }
    m_data.deviceName = cleaned;
    save();
    emit configChanged();
}

void AppConfig::setPort(quint16 port) {
    if (port < 1024 || port == m_data.port) {
        return;
    }
    m_data.port = port;
    save();
    emit configChanged();
}

void AppConfig::setThemeMode(ThemeMode mode) {
    if (mode == m_data.themeMode) {
        return;
    }
    m_data.themeMode = mode;
    save();
    emit themeModeChanged(mode);
    emit configChanged();
}

void AppConfig::setWatchedProcesses(const QStringList &processes) {
    QStringList cleaned;
    for (const QString &raw : processes) {
        const QString item = raw.trimmed();
        if (!item.isEmpty() && !cleaned.contains(item, Qt::CaseInsensitive)) {
            cleaned.append(item);
        }
    }
    if (cleaned == m_data.watchedProcesses) {
        return;
    }
    m_data.watchedProcesses = cleaned;
    save();
    emit watchedProcessesChanged(cleaned);
    emit configChanged();
}

void AppConfig::setClipboardMode(ClipboardSyncMode mode) {
    if (mode == m_data.clipboardMode) {
        return;
    }
    m_data.clipboardMode = mode;
    save();
    emit clipboardSettingsChanged();
    emit configChanged();
}

void AppConfig::setClipboardPrivacyMask(bool enabled) {
    if (enabled == m_data.clipboardPrivacyMask) {
        return;
    }
    m_data.clipboardPrivacyMask = enabled;
    save();
    emit clipboardSettingsChanged();
    emit configChanged();
}

void AppConfig::setPrivacyShieldEnabled(bool enabled) {
    if (enabled == m_data.privacyShieldEnabled) {
        return;
    }
    m_data.privacyShieldEnabled = enabled;
    save();
    emit privacyShieldChanged(enabled);
    emit configChanged();
}

void AppConfig::setShowLegacyKindleModule(bool enabled) {
    if (enabled == m_data.showLegacyKindleModule) {
        return;
    }
    m_data.showLegacyKindleModule = enabled;
    save();
    emit configChanged();
}

void AppConfig::setVpsAutoRefreshSeconds(int seconds) {
    const int bounded = normalizedVpsRefreshSeconds(seconds);
    if (bounded == m_data.vpsAutoRefreshSeconds) {
        return;
    }
    m_data.vpsAutoRefreshSeconds = bounded;
    save();
    emit vpsAutoRefreshChanged(bounded);
    emit configChanged();
}

void AppConfig::setRumiConfig(const RumiNotionConfig &cfg) {
    m_data.rumi.notionToken = cfg.notionToken.trimmed();
    m_data.rumi.todoDatabaseId = cfg.todoDatabaseId.trimmed();
    m_data.rumi.ideaDatabaseId = cfg.ideaDatabaseId.trimmed();
    m_data.rumi.checkinDatabaseId = cfg.checkinDatabaseId.trimmed();
    save();
    emit configChanged();
}

void AppConfig::setKindleConfig(const KindleConfig &cfg) {
    m_data.kindle.kindleEmail = cfg.kindleEmail.trimmed();
    m_data.kindle.lastClippingsPath = cfg.lastClippingsPath.trimmed();
    m_data.kindle.sendToKindleDir = cfg.sendToKindleDir.trimmed();
    save();
    emit configChanged();
}

namespace {

QString defaultPlatform(const QString &id) {
    if (id == "deepseek") return "DEEPSEEK_OFFICIAL";
    if (id == "commandcode") return "COMMAND_CODE_GOAT";
    if (id == "opencode") return "OPENCODE_GO";
    return "CUSTOM_MANUAL";
}

bool syncString(const QJsonObject &row, const QString &key, int limit, bool optional = false) {
    auto field = row.value(key);
    if (!field.isString()) return false;
    const auto value = field.toString();
    if ((!optional && value.isEmpty()) || value.size() > limit || value != value.trimmed()) return false;
    for (QChar c : value)
        if (c.category() == QChar::Other_Control || c.category() == QChar::Other_Format) return false;
    return true;
}

bool validSyncRow(const QJsonObject &row) {
    static const QRegularExpression idPattern("^[A-Za-z0-9_.:-]{1,128}$");
    if (!syncString(row, "id", 128) || !idPattern.match(row["id"].toString()).hasMatch() ||
        !syncString(row, "name", 128) || !syncString(row, "url", 2048) ||
        !row["enabled"].isBool() || row["name"].toString().contains('<')) return false;
    const auto text = row["url"].toString();
    const QUrl url(text, QUrl::StrictMode);
    return text.startsWith("https://") && !text.contains('\\') && url.isValid() &&
        !url.host().isEmpty() && !url.authority().contains('@') && url.port() != 0 &&
        !url.hasQuery() && !url.hasFragment() && url.adjusted(QUrl::NormalizePathSegments) == url;
}

} // namespace

QJsonObject AppConfig::syncProfiles() const {
    QJsonArray quotas, nodes;
    for (const auto &p : m_data.quotaPlatforms) {
        quotas.append(QJsonObject{
            {"id", p.id}, {"platform", p.platform.isEmpty() ? defaultPlatform(p.id) : p.platform},
            {"name", p.displayName}, {"url", normalizedBaseUrl(p.baseUrl)},
            {"key", p.apiKey}, {"enabled", p.enabled}});
    }
    for (const auto &n : m_data.vpsNodes) {
        nodes.append(QJsonObject{
            {"id", n.id}, {"name", n.name}, {"url", normalizedBaseUrl(n.baseUrl) + "/status"},
            {"token", n.bearerToken}, {"hmac", n.hmacSecret}, {"pin", n.certFingerprintSha256},
            {"enabled", n.enabled}});
    }
    return {{"quotas", quotas}, {"nodes", nodes}};
}

bool AppConfig::applySyncProfiles(const QJsonObject &data) {
    if (!SecureSecretStore::isOsBacked() || !data["quotas"].isArray() || !data["nodes"].isArray())
        return false;
    const auto quotas = data["quotas"].toArray();
    const auto nodes = data["nodes"].toArray();
    if (quotas.size() > 64 || nodes.size() > 64) return false;

    const auto before = syncProfiles();
    QSet<QString> quotaIds, nodeIds;
    QList<QuotaPlatformConfig> platforms;
    QList<VpsNodeConfig> probes;
    static const QSet<QString> allowed{"DEEPSEEK_OFFICIAL", "COMMAND_CODE_GOAT", "OPENCODE_GO",
                                       "OPENCODE_ZEN", "CUSTOM_MANUAL"};
    // Never repurpose a saved secret for a different endpoint, even under a new ID.
    auto boundTo = [&](const QString &secret, const QString &url) {
        if (secret.isEmpty()) return true;
        for (const auto &p : m_data.quotaPlatforms)
            if (p.apiKey == secret && normalizedBaseUrl(p.baseUrl) != url) return false;
        for (const auto &n : m_data.vpsNodes)
            if ((n.bearerToken == secret || n.hmacSecret == secret) &&
                normalizedBaseUrl(n.baseUrl) + "/status" != url) return false;
        return true;
    };
    for (const auto &value : quotas) {
        const auto row = value.toObject();
        if (!validSyncRow(row) || !syncString(row, "key", 4096, true)) return false;
        QuotaPlatformConfig p;
        p.id = row["id"].toString();
        p.displayName = row["name"].toString();
        p.baseUrl = normalizedBaseUrl(row["url"].toString());
        p.apiKey = row["key"].toString();
        p.enabled = row["enabled"].toBool();
        p.platform = row["platform"].toString();
        const auto expected = defaultPlatform(p.id);
        if (!allowed.contains(p.platform) || (expected != "CUSTOM_MANUAL" && p.platform != expected) ||
            quotaIds.contains(p.id) || !boundTo(p.apiKey, p.baseUrl)) return false;
        for (const auto &old : m_data.quotaPlatforms) {
            if (old.id != p.id) continue;
            if ((!old.apiKey.isEmpty() && p.apiKey.isEmpty()) ||
                (old.platform.isEmpty() ? expected : old.platform) != p.platform) return false;
        }
        quotaIds.insert(p.id);
        platforms.append(p);
    }
    static const QRegularExpression pin("^[a-f0-9]{64}$");
    for (const auto &value : nodes) {
        const auto row = value.toObject();
        if (!validSyncRow(row) || !syncString(row, "token", 4096, true) ||
            !syncString(row, "hmac", 4096, true) || !syncString(row, "pin", 64, true)) return false;
        const auto url = row["url"].toString();
        if (!url.endsWith("/status")) return false;
        VpsNodeConfig n;
        n.id = row["id"].toString();
        n.name = row["name"].toString();
        n.baseUrl = url.chopped(7);
        n.bearerToken = row["token"].toString();
        n.hmacSecret = row["hmac"].toString();
        n.certFingerprintSha256 = row["pin"].toString();
        n.enabled = row["enabled"].toBool();
        if (nodeIds.contains(n.id) || n.baseUrl.endsWith('/') ||
            (!n.certFingerprintSha256.isEmpty() && !pin.match(n.certFingerprintSha256).hasMatch()) ||
            !boundTo(n.bearerToken, url) || !boundTo(n.hmacSecret, url)) return false;
        for (const auto &old : m_data.vpsNodes) {
            if (old.id != n.id) continue;
            if ((!old.bearerToken.isEmpty() && n.bearerToken.isEmpty()) ||
                (!old.hmacSecret.isEmpty() && n.hmacSecret.isEmpty()) ||
                (!old.certFingerprintSha256.isEmpty() && old.certFingerprintSha256 != n.certFingerprintSha256))
                return false;
        }
        nodeIds.insert(n.id);
        probes.append(n);
    }
    for (const auto &p : m_data.quotaPlatforms) if (!quotaIds.contains(p.id)) return false;
    for (const auto &n : m_data.vpsNodes) if (!nodeIds.contains(n.id)) return false;

    const bool quotasChanged = before["quotas"].toArray() != quotas;
    const bool nodesChanged = before["nodes"].toArray() != nodes;
    if (!quotasChanged && !nodesChanged) return true;
    const auto original = m_data;
    m_data.quotaPlatforms = platforms;
    m_data.vpsNodes = probes;
    if (!save()) {
        m_data = original;
        return false;
    }
    if (quotasChanged) emit quotaPlatformsChanged();
    if (nodesChanged) emit syncedNodesChanged();
    emit configChanged();
    return true;
}

void AppConfig::setQuotaPlatforms(const QList<QuotaPlatformConfig> &platforms) {
    QList<QuotaPlatformConfig> normalized;
    for (const QuotaPlatformConfig &p : platforms) {
        QuotaPlatformConfig item = p;
        item.id = item.id.trimmed();
        item.displayName = item.displayName.trimmed();
        item.baseUrl = normalizedBaseUrl(item.baseUrl);
        item.apiKey = item.apiKey.trimmed();
        if (item.id.isEmpty() || item.displayName.isEmpty()) {
            continue;
        }
        normalized.append(item);
    }
    m_data.quotaPlatforms = normalized;
    save();
    emit quotaPlatformsChanged();
    emit configChanged();
}

void AppConfig::setQuotaAutoRefreshMinutes(int minutes) {
    const int bounded = qBound(0, minutes, 240);
    if (bounded == m_data.quotaAutoRefreshMinutes) {
        return;
    }
    m_data.quotaAutoRefreshMinutes = bounded;
    save();
    emit configChanged();
}

void AppConfig::setQuotaBurnConfig(const QuotaBurnConfig &config) {
    QuotaBurnConfig normalized;
    normalized.burnWindowMinutes = qBound(1, config.burnWindowMinutes, 1440);
    normalized.burnThresholdUsd = qMax(0.01, config.burnThresholdUsd);
    normalized.minBalanceUsd = qMax(0.0, config.minBalanceUsd);
    if (normalized.burnWindowMinutes == m_data.quotaBurn.burnWindowMinutes
        && qFuzzyCompare(normalized.burnThresholdUsd, m_data.quotaBurn.burnThresholdUsd)
        && qFuzzyCompare(normalized.minBalanceUsd, m_data.quotaBurn.minBalanceUsd)) {
        return;
    }
    m_data.quotaBurn = normalized;
    save();
    emit configChanged();
}

void AppConfig::setVpsNodes(const QList<VpsNodeConfig> &nodes) {
    QList<VpsNodeConfig> normalized;
    for (const VpsNodeConfig &n : nodes) {
        VpsNodeConfig item = n;
        item.id = item.id.trimmed();
        item.name = item.name.trimmed();
        item.baseUrl = normalizedBaseUrl(item.baseUrl);
        item.bearerToken = item.bearerToken.trimmed();
        item.hmacSecret = item.hmacSecret.trimmed();
        item.certFingerprintSha256 = item.certFingerprintSha256.trimmed().toLower();
        if (item.baseUrl.isEmpty() || item.name.isEmpty()) {
            continue;
        }
        if (item.id.isEmpty()) {
            item.id = QUuid::createUuid().toString(QUuid::WithoutBraces);
        }
        normalized.append(item);
    }
    m_data.vpsNodes = normalized;
    save();
    emit configChanged();
}

void AppConfig::setN3dsEndpoint(const QString &host, quint16 port) {
    const QString cleaned = host.trimmed();
    if (cleaned == m_data.n3dsHost && port == m_data.n3dsPort) {
        return;
    }
    m_data.n3dsHost = cleaned;
    if (port > 0) {
        m_data.n3dsPort = port;
    }
    save();
    emit configChanged();
}

PairedClientRecord AppConfig::addPairedClient(const QString &clientName, const QString &sharedKey) {
    PairedClientRecord rec;
    rec.id = QUuid::createUuid().toString(QUuid::WithoutBraces);
    rec.clientName = clientName.trimmed().isEmpty() ? QStringLiteral("Hajimi Android") : clientName.trimmed();
    rec.sharedKey = sharedKey.trimmed();
    rec.pairedAtEpochSec = QDateTime::currentSecsSinceEpoch();

    // Keep up to 16 authorized mobile devices
    m_data.pairedClients.append(rec);
    while (m_data.pairedClients.size() > 16) {
        m_data.pairedClients.removeFirst();
    }
    save();
    emit pairedClientsChanged();
    emit configChanged();
    return rec;
}

bool AppConfig::revokeAllPairedClients() {
    if (m_data.pairedClients.isEmpty()) {
        return false;
    }
    m_data.pairedClients.clear();
    save();
    emit pairedClientsChanged();
    emit configChanged();
    return true;
}

bool AppConfig::hasValidSharedKey(const QString &candidateKey) const {
    const QByteArray candidate = candidateKey.trimmed().toUtf8();
    if (candidate.isEmpty()) {
        return false;
    }
    bool matched = false;
    for (const PairedClientRecord &rec : m_data.pairedClients) {
        if (constantTimeEquals(candidate, rec.sharedKey.toUtf8())) {
            matched = true;
        }
    }
    return matched;
}

bool AppConfig::hasValidHookToken(const QString &candidate) const {
    return constantTimeEquals(candidate.trimmed().toUtf8(), m_data.hookToken.trimmed().toUtf8());
}

bool AppConfig::hasValidHookAuthToken(const QString &candidate) const {
    return hasValidSharedKey(candidate) || hasValidHookToken(candidate);
}

bool AppConfig::isAutoStartEnabled() {
#ifdef Q_OS_WIN
    QSettings reg(QStringLiteral("HKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"),
                  QSettings::NativeFormat);
    return reg.contains(QStringLiteral("HajimiDesktop"));
#else
    return false;
#endif
}

bool AppConfig::setAutoStartEnabled(bool enabled) {
#ifdef Q_OS_WIN
    QSettings reg(QStringLiteral("HKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"),
                  QSettings::NativeFormat);
    if (enabled) {
        const QString exePath = QDir::toNativeSeparators(QCoreApplication::applicationFilePath());
        reg.setValue(QStringLiteral("HajimiDesktop"), QStringLiteral("\"%1\" --minimized").arg(exePath));
    } else {
        reg.remove(QStringLiteral("HajimiDesktop"));
    }
    reg.sync();
    return reg.status() == QSettings::NoError;
#else
    Q_UNUSED(enabled);
    return false;
#endif
}

}  // namespace hajimi
