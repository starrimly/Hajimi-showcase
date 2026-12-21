#pragma once

#include <QDateTime>
#include <QJsonObject>
#include <QList>
#include <QObject>
#include <QString>

namespace hajimi {

enum class AlertSeverity {
    Warning = 0,
    Error = 1,
    Critical = 2,
    Info = 3,
};

enum class AlertSource {
    PcProcess = 0,
    Vps,
    Security,
    Quota,
    System,
    Hook,
};

QString alertSeverityToString(AlertSeverity severity);
AlertSeverity alertSeverityFromString(const QString &value);
QString alertSeverityLabel(AlertSeverity severity);
QString alertSourceToString(AlertSource source);
AlertSource alertSourceFromString(const QString &value);
QString alertSourceLabel(AlertSource source);

struct AlertRecord {
    QString id;
    qint64 timestampMs = 0;
    AlertSeverity severity = AlertSeverity::Warning;
    AlertSource source = AlertSource::System;
    QString title;
    QString message;
    QString dedupKey;
    bool acknowledged = false;
    bool active = true;

    /** 「错误」或「警告」徽标文案。 */
    QString severityLabel() const { return alertSeverityLabel(severity); }
    QString sourceLabel() const { return alertSourceLabel(source); }
    QJsonObject toJson() const;
    static AlertRecord fromJson(const QJsonObject &obj);
};

/**
 * 本地告警与安全事件持久化管理器。
 *
 * - 落盘路径 `<configDir>/alerts.json`，最多保留最近 200 条；
 * - 通过 QSaveFile 原子写入，任何密钥 / Token / 完整探针 URL 都会先经 scrubSensitiveText 清洗；
 * - 相同 dedupKey 且仍未关闭（active）的告警只更新时间戳与详情，不会重复刷屏；
 * - 只有用户手动点击「已知晓 / 关闭」才会置 active=false 并 acknowledged=true。
 */
class AlertManager : public QObject {
    Q_OBJECT

public:
    explicit AlertManager(const QString &configDir, QObject *parent = nullptr);

    static constexpr int kMaxRecords = 200;

    QString configDir() const { return m_configDir; }
    QString storageFilePath() const;

    bool load();
    bool save() const;

    /** 新增或合并一条告警；返回写入后的记录。合并时不会重复 emit alertActivated。 */
    AlertRecord raise(AlertSeverity severity, AlertSource source, const QString &title, const QString &message,
                      const QString &dedupKey = QString());
    AlertRecord raiseError(AlertSource source, const QString &title, const QString &message,
                           const QString &dedupKey = QString());
    AlertRecord raiseWarning(AlertSource source, const QString &title, const QString &message,
                             const QString &dedupKey = QString());

    /** 手动关闭/已知晓：active=false 且 acknowledged=true 并立即落盘。 */
    bool acknowledge(const QString &id);
    bool acknowledgeRemote(const QString &key, qint64 timestamp);
    void resolve(const QString &key);
    static bool inQuietHours(int hour, int start, int end);
    bool acknowledgeAll();
    bool clearAll();
    bool remove(const QString &id);

    QList<AlertRecord> records() const { return m_records; }
    QList<AlertRecord> activeRecords() const;
    int unreadCount() const;
    int activeCount() const;
    int errorCount() const;

    void setMaxRecords(int maxRecords) { m_maxRecords = qMax(1, maxRecords); }

signals:
    /** 全新告警（非 dedup 合并）产生时发射。 */
    void alertActivated(const hajimi::AlertRecord &record);
    /** 记录集合或已读状态发生变化（用于刷新导航徽标与历史对话框）。 */
    void recordsChanged();
    void readLocally(const QString &key, qint64 timestamp);

private:
    void trim();
    int indexOfId(const QString &id) const;

    QString m_configDir;
    QList<AlertRecord> m_records;
    int m_maxRecords = kMaxRecords;
};

}  // namespace hajimi
