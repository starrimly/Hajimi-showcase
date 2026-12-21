#include "core/AlertManager.h"

#include "core/PrivacyMask.h"

#include <QDir>
#include <QFile>
#include <QJsonArray>
#include <QJsonDocument>
#include <QSaveFile>
#include <QUuid>

#include <algorithm>

namespace hajimi {

namespace {

QString boundedText(const QString &text, int maxLen) {
    QString cleaned = scrubSensitiveText(text);
    cleaned.replace(QLatin1Char('\r'), QLatin1Char(' '));
    cleaned.replace(QLatin1Char('\n'), QLatin1Char(' '));
    cleaned = cleaned.simplified();
    if (cleaned.size() > maxLen) {
        cleaned = cleaned.left(maxLen) + QStringLiteral("…");
    }
    return cleaned;
}

}  // namespace

QString alertSeverityToString(AlertSeverity severity) {
    switch (severity) {
        case AlertSeverity::Error: return QStringLiteral("error");
        case AlertSeverity::Critical: return QStringLiteral("critical");
        case AlertSeverity::Info: return QStringLiteral("info");
        case AlertSeverity::Warning:
        default: return QStringLiteral("warning");
    }
}

AlertSeverity alertSeverityFromString(const QString &value) {
    const QString lower = value.trimmed().toLower();
    if (lower == QStringLiteral("error")) return AlertSeverity::Error;
    if (lower == QStringLiteral("critical")) return AlertSeverity::Critical;
    if (lower == QStringLiteral("info")) return AlertSeverity::Info;
    return AlertSeverity::Warning;
}

QString alertSeverityLabel(AlertSeverity severity) {
    switch (severity) {
        case AlertSeverity::Error: return QStringLiteral("错误");
        case AlertSeverity::Critical: return QStringLiteral("危急");
        case AlertSeverity::Info: return QStringLiteral("信息");
        case AlertSeverity::Warning:
        default: return QStringLiteral("警告");
    }
}

QString alertSourceToString(AlertSource source) {
    switch (source) {
        case AlertSource::PcProcess: return QStringLiteral("pc_process");
        case AlertSource::Vps: return QStringLiteral("vps");
        case AlertSource::Security: return QStringLiteral("security");
        case AlertSource::Quota: return QStringLiteral("quota");
        case AlertSource::Hook: return QStringLiteral("hook");
        case AlertSource::System:
        default: return QStringLiteral("system");
    }
}

AlertSource alertSourceFromString(const QString &value) {
    const QString lower = value.trimmed().toLower();
    if (lower == QStringLiteral("pc_process")) return AlertSource::PcProcess;
    if (lower == QStringLiteral("vps")) return AlertSource::Vps;
    if (lower == QStringLiteral("security")) return AlertSource::Security;
    if (lower == QStringLiteral("quota")) return AlertSource::Quota;
    if (lower == QStringLiteral("hook")) return AlertSource::Hook;
    return AlertSource::System;
}

QString alertSourceLabel(AlertSource source) {
    switch (source) {
        case AlertSource::PcProcess: return QStringLiteral("电脑进程");
        case AlertSource::Vps: return QStringLiteral("VPS 节点");
        case AlertSource::Security: return QStringLiteral("安全拦截");
        case AlertSource::Quota: return QStringLiteral("AI 额度");
        case AlertSource::Hook: return QStringLiteral("本地钩子");
        case AlertSource::System:
        default: return QStringLiteral("系统");
    }
}

QJsonObject AlertRecord::toJson() const {
    QJsonObject obj;
    obj.insert(QStringLiteral("id"), id);
    obj.insert(QStringLiteral("timestamp_ms"), static_cast<double>(timestampMs));
    obj.insert(QStringLiteral("severity"), alertSeverityToString(severity));
    obj.insert(QStringLiteral("source"), alertSourceToString(source));
    obj.insert(QStringLiteral("title"), title);
    obj.insert(QStringLiteral("message"), message);
    obj.insert(QStringLiteral("dedup_key"), dedupKey);
    obj.insert(QStringLiteral("acknowledged"), acknowledged);
    obj.insert(QStringLiteral("active"), active);
    return obj;
}

AlertRecord AlertRecord::fromJson(const QJsonObject &obj) {
    AlertRecord rec;
    rec.id = obj.value(QStringLiteral("id")).toString().trimmed();
    rec.timestampMs = static_cast<qint64>(obj.value(QStringLiteral("timestamp_ms")).toDouble());
    rec.severity = alertSeverityFromString(obj.value(QStringLiteral("severity")).toString());
    rec.source = alertSourceFromString(obj.value(QStringLiteral("source")).toString());
    rec.title = scrubSensitiveText(obj.value(QStringLiteral("title")).toString()).left(120);
    rec.message = scrubSensitiveText(obj.value(QStringLiteral("message")).toString()).left(600);
    rec.dedupKey = obj.value(QStringLiteral("dedup_key")).toString().left(160);
    rec.acknowledged = obj.value(QStringLiteral("acknowledged")).toBool(false);
    rec.active = obj.value(QStringLiteral("active")).toBool(true);
    if (rec.id.isEmpty()) {
        rec.id = QUuid::createUuid().toString(QUuid::WithoutBraces);
    }
    if (rec.timestampMs <= 0) {
        rec.timestampMs = QDateTime::currentMSecsSinceEpoch();
    }
    return rec;
}

AlertManager::AlertManager(const QString &configDir, QObject *parent)
    : QObject(parent), m_configDir(configDir) {
    if (!m_configDir.isEmpty()) {
        QDir().mkpath(m_configDir);
    }
    load();
}

QString AlertManager::storageFilePath() const {
    return QDir(m_configDir).filePath(QStringLiteral("alerts.json"));
}

bool AlertManager::load() {
    m_records.clear();
    QFile file(storageFilePath());
    if (!file.exists()) {
        return true;
    }
    if (!file.open(QIODevice::ReadOnly)) {
        return false;
    }
    const QByteArray raw = file.readAll();
    file.close();

    const QJsonDocument doc = QJsonDocument::fromJson(raw);
    if (!doc.isObject()) {
        return false;
    }
    const QJsonArray arr = doc.object().value(QStringLiteral("alerts")).toArray();
    for (const QJsonValue &value : arr) {
        if (!value.isObject()) {
            continue;
        }
        AlertRecord rec = AlertRecord::fromJson(value.toObject());
        m_records.append(rec);
    }
    // 最新的排在最前，保证 UI 与持久化顺序一致。
    std::sort(m_records.begin(), m_records.end(), [](const AlertRecord &a, const AlertRecord &b) {
        return a.timestampMs > b.timestampMs;
    });
    trim();
    return true;
}

bool AlertManager::save() const {
    if (m_configDir.isEmpty()) {
        return false;
    }
    QDir().mkpath(m_configDir);
    QJsonArray arr;
    for (const AlertRecord &rec : m_records) {
        arr.append(rec.toJson());
    }
    QJsonObject root;
    root.insert(QStringLiteral("version"), 1);
    root.insert(QStringLiteral("alerts"), arr);

    QSaveFile file(storageFilePath());
    if (!file.open(QIODevice::WriteOnly)) {
        return false;
    }
    file.write(QJsonDocument(root).toJson(QJsonDocument::Indented));
    return file.commit();
}

void AlertManager::trim() {
    if (m_records.size() <= m_maxRecords) {
        return;
    }
    // QList 已按时间倒序，保留前 m_maxRecords 条（最新的）。
    m_records = m_records.mid(0, m_maxRecords);
}

int AlertManager::indexOfId(const QString &id) const {
    for (int i = 0; i < m_records.size(); ++i) {
        if (m_records.at(i).id == id) {
            return i;
        }
    }
    return -1;
}

AlertRecord AlertManager::raise(AlertSeverity severity, AlertSource source, const QString &title,
                                const QString &message, const QString &dedupKey) {
    const qint64 nowMs = QDateTime::currentMSecsSinceEpoch();
    const QString cleanedTitle = boundedText(title, 120);
    const QString cleanedMessage = boundedText(message, 600);

    // 同类未关闭告警：合并时间戳与详情，不重复弹出。
    if (!dedupKey.isEmpty()) {
        for (int i = 0; i < m_records.size(); ++i) {
            AlertRecord &existing = m_records[i];
            if (existing.dedupKey != dedupKey) {
                continue;
            }
            const bool reactivated = !existing.active;
            if (reactivated) {
                // 已手动关闭的同类告警再次触发时，视为一次全新事件（保留在同一条记录上）。
                existing.active = true;
                existing.acknowledged = false;
            }
            existing.timestampMs = nowMs;
            existing.severity = severity;
            existing.source = source;
            existing.title = cleanedTitle;
            existing.message = cleanedMessage;
            if (i != 0) {
                m_records.move(i, 0);
            }
            save();
            const auto record = m_records.first();
            if (reactivated) emit alertActivated(record);
            emit recordsChanged();
            return record;
        }
    }

    AlertRecord rec;
    rec.id = QUuid::createUuid().toString(QUuid::WithoutBraces);
    rec.timestampMs = nowMs;
    rec.severity = severity;
    rec.source = source;
    rec.title = cleanedTitle;
    rec.message = cleanedMessage;
    rec.dedupKey = dedupKey.left(160);
    rec.acknowledged = false;
    rec.active = true;

    m_records.prepend(rec);
    trim();
    save();
    emit alertActivated(rec);
    emit recordsChanged();
    return rec;
}

AlertRecord AlertManager::raiseError(AlertSource source, const QString &title, const QString &message,
                                     const QString &dedupKey) {
    return raise(AlertSeverity::Error, source, title, message, dedupKey);
}

AlertRecord AlertManager::raiseWarning(AlertSource source, const QString &title, const QString &message,
                                       const QString &dedupKey) {
    return raise(AlertSeverity::Warning, source, title, message, dedupKey);
}

bool AlertManager::acknowledge(const QString &id) {
    const int index = indexOfId(id);
    if (index < 0) {
        return false;
    }
    AlertRecord &rec = m_records[index];
    if (!rec.active && rec.acknowledged) {
        return true;
    }
    rec.active = false;
    rec.acknowledged = true;
    const auto key = rec.dedupKey;
    save();
    if (!key.isEmpty()) emit readLocally(key, QDateTime::currentMSecsSinceEpoch());
    emit recordsChanged();
    return true;
}

bool AlertManager::acknowledgeAll() {
    bool changed = false;
    QStringList read;
    for (AlertRecord &rec : m_records) {
        if (rec.active || !rec.acknowledged) {
            rec.active = false;
            rec.acknowledged = true;
            changed = true;
            if (!rec.dedupKey.isEmpty()) read.append(rec.dedupKey);
        }
    }
    if (!changed) {
        return true;
    }
    save();
    const auto now = QDateTime::currentMSecsSinceEpoch();
    for (const auto &key : read) emit readLocally(key, now);
    emit recordsChanged();
    return true;
}

bool AlertManager::inQuietHours(int hour, int start, int end) {
    if (start == end) return false;
    return start < end ? hour >= start && hour < end : hour >= start || hour < end;
}

bool AlertManager::acknowledgeRemote(const QString &key, qint64 timestamp) {
    const auto now = QDateTime::currentMSecsSinceEpoch();
    if (key.isEmpty() || timestamp > now + 60000 || timestamp < now - 300000) return false;
    for (auto &record : m_records) {
        if (!record.active || record.dedupKey != key || record.timestampMs > timestamp) continue;
        if (record.source == AlertSource::Security || record.source == AlertSource::Hook) return false;
        record.acknowledged = true;
        record.active = false;
        save();
        emit recordsChanged();
        return true;
    }
    return false;
}

void AlertManager::resolve(const QString &key) {
    if (key.isEmpty()) return;
    for (const auto &record : activeRecords()) {
        if (record.dedupKey == key) acknowledge(record.id);
    }
}

bool AlertManager::clearAll() {
    if (m_records.isEmpty()) {
        return true;
    }
    m_records.clear();
    save();
    emit recordsChanged();
    return true;
}

bool AlertManager::remove(const QString &id) {
    const int index = indexOfId(id);
    if (index < 0) {
        return false;
    }
    m_records.removeAt(index);
    save();
    emit recordsChanged();
    return true;
}

QList<AlertRecord> AlertManager::activeRecords() const {
    QList<AlertRecord> list;
    for (const AlertRecord &rec : m_records) {
        if (rec.active) {
            list.append(rec);
        }
    }
    return list;
}

int AlertManager::unreadCount() const {
    int count = 0;
    for (const AlertRecord &rec : m_records) {
        if (!rec.acknowledged) {
            ++count;
        }
    }
    return count;
}

int AlertManager::activeCount() const {
    int count = 0;
    for (const AlertRecord &rec : m_records) {
        if (rec.active) {
            ++count;
        }
    }
    return count;
}

int AlertManager::errorCount() const {
    int count = 0;
    for (const AlertRecord &rec : m_records) {
        if (rec.severity == AlertSeverity::Error && !rec.acknowledged) {
            ++count;
        }
    }
    return count;
}

}  // namespace hajimi
