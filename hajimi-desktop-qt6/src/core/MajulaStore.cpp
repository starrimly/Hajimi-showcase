#include "core/MajulaStore.h"

#include "core/SecureSecretStore.h"

#include <QDateTime>
#include <QDir>
#include <QFile>
#include <QHash>
#include <QJsonArray>
#include <QJsonDocument>
#include <QSaveFile>
#include <QSet>
#include <QUuid>
#include <algorithm>

namespace hajimi {

namespace {

constexpr int kMaxScore = 5;
constexpr int kVaultVersion = 1;

int clampScore(int value) {
    return qBound(0, value, kMaxScore);
}

QString formatStamp(qint64 ms) {
    if (ms <= 0) {
        return QStringLiteral("未记录");
    }
    return QDateTime::fromMSecsSinceEpoch(ms).toString(QStringLiteral("yyyy-MM-dd HH:mm"));
}

/** 确定性收敛：长度更大者胜，其次比较字典序更大者。 */
bool preferIncomingEqualStamp(const MajulaEntry &local, const MajulaEntry &incoming) {
    const bool localTomb = local.deletedAtMs > 0;
    const bool incomingTomb = incoming.deletedAtMs > 0;
    if (localTomb != incomingTomb) {
        return incomingTomb;
    }
    if (incomingTomb && localTomb && incoming.deletedAtMs != local.deletedAtMs) {
        return incoming.deletedAtMs > local.deletedAtMs;
    }

    const int localLen = local.title.size() + local.content.size();
    const int incomingLen = incoming.title.size() + incoming.content.size();
    if (localLen != incomingLen) {
        return incomingLen > localLen;
    }
    if (local.title != incoming.title) {
        return incoming.title > local.title;
    }
    if (local.content != incoming.content) {
        return incoming.content > local.content;
    }
    if (local.wellnessNote != incoming.wellnessNote) {
        return incoming.wellnessNote > local.wellnessNote;
    }
    if (local.tag != incoming.tag) {
        return incoming.tag > local.tag;
    }
    return false;
}

}  // namespace

QJsonObject MajulaEntry::toJson() const {
    QJsonObject obj;
    obj.insert(QStringLiteral("uuid"), uuid);
    obj.insert(QStringLiteral("title"), title);
    obj.insert(QStringLiteral("content"), content);
    obj.insert(QStringLiteral("tag"), MajulaStore::normalizedTag(tag));
    obj.insert(QStringLiteral("mood_score"), clampScore(moodScore));
    obj.insert(QStringLiteral("energy_score"), clampScore(energyScore));
    obj.insert(QStringLiteral("wellness_note"), wellnessNote);
    obj.insert(QStringLiteral("created_at_ms"), createdAtMs);
    obj.insert(QStringLiteral("updated_at_ms"), updatedAtMs);
    obj.insert(QStringLiteral("deleted_at_ms"), deletedAtMs);
    return obj;
}

MajulaEntry MajulaEntry::fromJson(const QJsonObject &obj) {
    MajulaEntry entry;
    entry.uuid = obj.value(QStringLiteral("uuid")).toString().trimmed();
    entry.title = obj.value(QStringLiteral("title")).toString();
    entry.content = obj.value(QStringLiteral("content")).toString();
    entry.tag = obj.value(QStringLiteral("tag")).toString();
    entry.moodScore = obj.value(QStringLiteral("mood_score")).toInt();
    entry.energyScore = obj.value(QStringLiteral("energy_score")).toInt();
    entry.wellnessNote = obj.value(QStringLiteral("wellness_note")).toString();
    entry.createdAtMs = obj.value(QStringLiteral("created_at_ms")).toVariant().toLongLong();
    entry.updatedAtMs = obj.value(QStringLiteral("updated_at_ms")).toVariant().toLongLong();
    entry.deletedAtMs = obj.value(QStringLiteral("deleted_at_ms")).toVariant().toLongLong();
    return MajulaStore::normalized(entry);
}

MajulaStore::MajulaStore(const QString &configDir) : m_configDir(configDir) {
    load();
}

QString MajulaStore::vaultFilePath() const {
    return QDir(m_configDir).filePath(QStringLiteral("majula_vault.enc"));
}

QString MajulaStore::normalizedTag(const QString &tag) {
    const QString trimmed = tag.trimmed();
    return trimmed.isEmpty() ? QStringLiteral("想法") : trimmed;
}

MajulaEntry MajulaStore::normalized(MajulaEntry entry) {
    entry.uuid = entry.uuid.trimmed();
    entry.tag = normalizedTag(entry.tag);
    entry.moodScore = clampScore(entry.moodScore);
    entry.energyScore = clampScore(entry.energyScore);
    if (entry.createdAtMs < 0) entry.createdAtMs = 0;
    if (entry.updatedAtMs < 0) entry.updatedAtMs = 0;
    if (entry.deletedAtMs < 0) entry.deletedAtMs = 0;
    return entry;
}

bool MajulaStore::samePayload(const MajulaEntry &a, const MajulaEntry &b) {
    return a.toJson() == b.toJson();
}

bool MajulaStore::load() {
    m_entries.clear();
    m_loaded = false;
    m_lastError.clear();

    QFile file(vaultFilePath());
    if (!file.exists()) {
        m_loaded = true;
        return true;
    }
    if (!file.open(QIODevice::ReadOnly)) {
        m_lastError = QStringLiteral("无法读取如蜜加密仓库：%1").arg(file.errorString());
        return false;
    }
    const QString stored = QString::fromUtf8(file.readAll());
    file.close();
    if (stored.trimmed().isEmpty()) {
        m_lastError = QStringLiteral("本地速记文件为空，已暂停写入");
        return false;
    }

    QString plain;
    if (SecureSecretStore::isEncrypted(stored)) {
        plain = SecureSecretStore::decryptString(stored);
        if (plain.isEmpty()) {
            m_lastError = QStringLiteral("如蜜加密仓库无法用当前 Windows 账户解密");
            return false;
        }
    } else {
        // 兼容从未写入过密文的异常情况；下次保存会立即覆盖为 DPAPI 密文。
        plain = stored;
    }

    const QJsonDocument doc = QJsonDocument::fromJson(plain.toUtf8());
    if (!doc.isObject() || !doc.object().value(QStringLiteral("entries")).isArray()
        || doc.object().value(QStringLiteral("version")).toInt(kVaultVersion) != kVaultVersion) {
        m_lastError = QStringLiteral("如蜜加密仓库 JSON 损坏");
        return false;
    }
    const QJsonArray array = doc.object().value(QStringLiteral("entries")).toArray();
    QSet<QString> seen;
    QList<MajulaEntry> loaded;
    for (const QJsonValue &value : array) {
        MajulaEntry entry = MajulaEntry::fromJson(value.toObject());
        if (entry.uuid.isEmpty() || seen.contains(entry.uuid)) {
            m_lastError = QStringLiteral("速记标识缺失或重复，已暂停写入");
            return false;
        }
        seen.insert(entry.uuid);
        loaded.append(entry);
    }
    m_entries = loaded;
    m_loaded = true;
    return true;
}

bool MajulaStore::persistLocked() {
    if (!m_loaded) return false;
    if (!QDir().mkpath(m_configDir)) {
        // mkpath 在目录已存在时返回 true；只有真实失败才落到这里。
        if (!QDir(m_configDir).exists()) {
            m_lastError = QStringLiteral("无法创建配置目录：%1").arg(m_configDir);
            return false;
        }
    }

    QJsonArray array;
    for (const MajulaEntry &entry : m_entries) {
        array.append(entry.toJson());
    }
    QJsonObject root;
    root.insert(QStringLiteral("version"), kVaultVersion);
    root.insert(QStringLiteral("entries"), array);
    const QString plain =
        QString::fromUtf8(QJsonDocument(root).toJson(QJsonDocument::Compact));

    const QString cipher = SecureSecretStore::encryptString(plain);
    if (!SecureSecretStore::isEncrypted(cipher)) {
        // 绝不退化为明文落盘。
        m_lastError = QStringLiteral("DPAPI 加密失败，已拒绝写入明文如蜜仓库");
        return false;
    }

    QSaveFile file(vaultFilePath());
    if (!file.open(QIODevice::WriteOnly | QIODevice::Truncate)) {
        m_lastError = QStringLiteral("无法打开如蜜加密仓库：%1").arg(file.errorString());
        return false;
    }
    const QByteArray data = cipher.toUtf8();
    if (file.write(data) != data.size() || !file.commit()) {
        m_lastError = QStringLiteral("如蜜加密仓库原子写入失败");
        return false;
    }
    m_lastError.clear();
    return true;
}

bool MajulaStore::save() {
    return persistLocked();
}

MajulaEntry *MajulaStore::findMutable(const QString &uuid) {
    for (MajulaEntry &entry : m_entries) {
        if (entry.uuid == uuid) {
            return &entry;
        }
    }
    return nullptr;
}

MajulaEntry MajulaStore::upsertEntry(MajulaEntry entry) {
    if (!m_loaded) return {};
    const auto before = m_entries;
    entry = normalized(entry);
    const qint64 nowMs = QDateTime::currentMSecsSinceEpoch();
    if (entry.uuid.isEmpty()) {
        entry.uuid = QUuid::createUuid().toString(QUuid::WithoutBraces);
    }
    if (MajulaEntry *existing = findMutable(entry.uuid)) {
        if (entry.createdAtMs <= 0) {
            entry.createdAtMs = existing->createdAtMs;
        }
        if (entry.updatedAtMs <= existing->updatedAtMs) {
            // 同一毫秒内的二次编辑也必须保持可同步的单调时间戳。
            entry.updatedAtMs = qMax(nowMs, existing->updatedAtMs + 1);
        }
        *existing = entry;
    } else {
        if (entry.createdAtMs <= 0) entry.createdAtMs = nowMs;
        if (entry.updatedAtMs <= 0) {
            entry.updatedAtMs = nowMs;
        }
        m_entries.append(entry);
    }
    if (!persistLocked()) {
        m_entries = before;
        return {};
    }
    return entry;
}

bool MajulaStore::softDeleteEntry(const QString &uuid, qint64 nowMs) {
    if (!m_loaded) return false;
    MajulaEntry *existing = findMutable(uuid.trimmed());
    if (!existing) {
        m_lastError = QStringLiteral("未找到要删除的如蜜条目");
        return false;
    }
    const qint64 effective = qMax(nowMs > 0 ? nowMs : QDateTime::currentMSecsSinceEpoch(),
                                  existing->updatedAtMs + 1);
    const auto before = *existing;
    existing->deletedAtMs = effective;
    existing->updatedAtMs = effective;
    if (persistLocked()) return true;
    *existing = before;
    return false;
}

QList<MajulaEntry> MajulaStore::allEntries() const {
    return m_entries;
}

QList<MajulaEntry> MajulaStore::activeEntries(const QString &searchQuery,
                                              const QString &tagFilter) const {
    const QString query = searchQuery.trimmed().toLower();
    const QString tag = tagFilter.trimmed();

    QList<MajulaEntry> out;
    for (const MajulaEntry &entry : m_entries) {
        if (entry.isDeleted()) continue;
        if (!tag.isEmpty() && tag != QStringLiteral("全部") && entry.tag != tag) continue;
        if (!query.isEmpty()) {
            const QString haystack = (entry.title + QLatin1Char('\n') + entry.content
                                      + QLatin1Char('\n') + entry.tag + QLatin1Char('\n')
                                      + entry.wellnessNote)
                                         .toLower();
            if (!haystack.contains(query)) continue;
        }
        out.append(entry);
    }
    std::sort(out.begin(), out.end(), [](const MajulaEntry &a, const MajulaEntry &b) {
        if (a.updatedAtMs != b.updatedAtMs) return a.updatedAtMs > b.updatedAtMs;
        return a.uuid < b.uuid;
    });
    return out;
}

QList<MajulaEntry> MajulaStore::deltaSince(qint64 sinceMs) const {
    QList<MajulaEntry> out;
    for (const MajulaEntry &entry : m_entries) {
        if (entry.updatedAtMs > sinceMs) {
            out.append(entry);
        }
    }
    std::sort(out.begin(), out.end(), [](const MajulaEntry &a, const MajulaEntry &b) {
        if (a.updatedAtMs != b.updatedAtMs) return a.updatedAtMs < b.updatedAtMs;
        return a.uuid < b.uuid;
    });
    return out;
}

// A wrist receipt covers exactly one immutable marker, never the entire notebook.
QJsonObject MajulaStore::acceptWrist(const QJsonObject &request, qint64 nowMs) {
    const auto data = request.value("wrist").toObject();
    const auto id = data.value("id").toString();
    const auto kind = data.value("kind").toString();
    const auto millis = data.value("millis").toInteger(-1);
    const auto deleted = data.value("deleted").toInteger(-1);
    const QUuid uuid(id);
    if (request.value("wrist_v").toInt() != 1 || !request.value("entries").isArray()
        || !request.value("entries").toArray().isEmpty() || uuid.isNull()
        || uuid.toString(QUuid::WithoutBraces) != id || millis <= 0 || millis > nowMs + 300000
        || deleted < 0 || (deleted && (deleted <= millis || deleted > nowMs + 300000))) return {};
    MajulaEntry original;
    if (kind == "Idea") original.title = QStringLiteral("有灵感");
    else if (kind == "Blocked") original.title = QStringLiteral("卡住了");
    else if (kind == "Done") original.title = QStringLiteral("完成了");
    else return {};
    original.uuid = id;
    original.content = original.title;
    original.tag = QStringLiteral("如蜜一刻");
    original.createdAtMs = original.updatedAtMs = millis;
    MajulaEntry next = original;
    next.deletedAtMs = deleted;
    next.updatedAtMs = qMax(millis, deleted);
    QJsonObject receipt{{"ok", true}, {"wrist_v", 1}, {"id", id}, {"kind", kind},
                        {"millis", millis}, {"deleted", deleted}, {"result", "pc"}};
    if (!m_loaded) return {{"ok", false}};
    if (auto old = findMutable(id)) {
        if (samePayload(*old, next)) return receipt;
        // Never erase a desktop edit or resurrect a tombstone during a retry.
        if (!deleted || !samePayload(*old, original)) {
            receipt["result"] = "conflict";
            return receipt;
        }
    }
    const auto outcome = syncWithClient({next}, nowMs, nowMs);
    if (outcome.serverTs <= 0 || outcome.mergedCount != 1) return {{"ok", false}};
    receipt["changed"] = true;
    return receipt;
}

MajulaSyncResult MajulaStore::syncWithClient(const QList<MajulaEntry> &incoming, qint64 sinceMs,
                                             qint64 nowMs) {
    if (!m_loaded) return {};
    QHash<QString, MajulaEntry> local;
    for (const MajulaEntry &entry : m_entries) {
        local.insert(entry.uuid, entry);
    }

    QSet<QString> changed;
    for (const MajulaEntry &raw : incoming) {
        MajulaEntry candidate = normalized(raw);
        if (candidate.uuid.isEmpty()) continue;
        if (candidate.updatedAtMs <= 0) {
            candidate.updatedAtMs = nowMs;
        }
        if (candidate.createdAtMs <= 0) {
            candidate.createdAtMs = candidate.updatedAtMs;
        }

        const auto it = local.constFind(candidate.uuid);
        if (it == local.constEnd()) {
            local.insert(candidate.uuid, candidate);
            changed.insert(candidate.uuid);
            continue;
        }
        const MajulaEntry existing = it.value();
        bool takeIncoming = false;
        if (candidate.updatedAtMs > existing.updatedAtMs) {
            takeIncoming = true;
        } else if (candidate.updatedAtMs == existing.updatedAtMs) {
            takeIncoming = preferIncomingEqualStamp(existing, candidate);
        }
        if (takeIncoming) {
            if (!samePayload(existing, candidate)) {
                changed.insert(candidate.uuid);
            }
            local.insert(candidate.uuid, candidate);
        }
    }

    const auto before = m_entries;
    m_entries = local.values();
    std::sort(m_entries.begin(), m_entries.end(), [](const MajulaEntry &a, const MajulaEntry &b) {
        if (a.updatedAtMs != b.updatedAtMs) return a.updatedAtMs < b.updatedAtMs;
        return a.uuid < b.uuid;
    });

    if (!changed.isEmpty() && !persistLocked()) {
        m_entries = before;
        return {};
    }

    MajulaSyncResult result;
    result.serverTs = nowMs > 0 ? nowMs : QDateTime::currentMSecsSinceEpoch();
    result.mergedCount = changed.size();

    for (const MajulaEntry &entry : m_entries) {
        if (entry.updatedAtMs > sinceMs) {
            result.deltaEntries.append(entry);
        }
    }
    std::sort(result.deltaEntries.begin(), result.deltaEntries.end(),
              [](const MajulaEntry &a, const MajulaEntry &b) {
                  if (a.updatedAtMs != b.updatedAtMs) return a.updatedAtMs < b.updatedAtMs;
                  return a.uuid < b.uuid;
              });
    return result;
}

QString MajulaStore::exportMarkdown(bool includeDeleted) const {
    QList<MajulaEntry> entries;
    for (const MajulaEntry &entry : m_entries) {
        if (!includeDeleted && entry.isDeleted()) continue;
        entries.append(entry);
    }
    std::sort(entries.begin(), entries.end(), [](const MajulaEntry &a, const MajulaEntry &b) {
        if (a.updatedAtMs != b.updatedAtMs) return a.updatedAtMs > b.updatedAtMs;
        return a.uuid < b.uuid;
    });

    QStringList lines;
    lines.append(QStringLiteral("# 如蜜 Majula"));
    lines.append(QString());
    lines.append(QStringLiteral("从本地加密仓库导出的想法与健康速记，共 %1 条。").arg(entries.size()));
    lines.append(QString());

    for (const MajulaEntry &entry : entries) {
        lines.append(QStringLiteral("---"));
        lines.append(QString());
        const QString title = entry.title.trimmed().isEmpty() ? QStringLiteral("未命名速记")
                                                              : entry.title.trimmed();
        lines.append(QStringLiteral("## %1").arg(title));
        lines.append(QString());
        lines.append(QStringLiteral("- 标签：%1").arg(normalizedTag(entry.tag)));
        lines.append(QStringLiteral("- 心情：%1 / 5").arg(clampScore(entry.moodScore)));
        lines.append(QStringLiteral("- 精力：%1 / 5").arg(clampScore(entry.energyScore)));
        lines.append(QStringLiteral("- 创建时间：%1").arg(formatStamp(entry.createdAtMs)));
        lines.append(QStringLiteral("- 更新时间：%1").arg(formatStamp(entry.updatedAtMs)));
        if (entry.isDeleted()) {
            lines.append(QStringLiteral("- 状态：已软删除（墓碑）"));
        }
        lines.append(QString());
        lines.append(entry.content.trimmed().isEmpty() ? QStringLiteral("（正文为空）")
                                                       : entry.content.trimmed());
        if (!entry.wellnessNote.trimmed().isEmpty()) {
            lines.append(QString());
            lines.append(QStringLiteral("### 睡眠与服药感受"));
            lines.append(QString());
            lines.append(entry.wellnessNote.trimmed());
        }
        lines.append(QString());
    }
    return lines.join(QLatin1Char('\n'));
}

}  // namespace hajimi
