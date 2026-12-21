#pragma once

#include <QJsonObject>
#include <QList>
#include <QString>

namespace hajimi {

/**
 * 如蜜 Majula 的一条本地想法 / 健康速记。
 *
 * 磁盘上绝不会出现明文：整个仓库经 SecureSecretStore（Windows DPAPI）加密后，
 * 以原子方式写入 `<configDir>/majula_vault.enc`。
 */
struct MajulaEntry {
    QString uuid;
    QString title;
    QString content;
    QString tag;
    int moodScore = 0;
    int energyScore = 0;
    QString wellnessNote;
    qint64 createdAtMs = 0;
    qint64 updatedAtMs = 0;
    qint64 deletedAtMs = 0;

    bool isDeleted() const { return deletedAtMs > 0; }
    QJsonObject toJson() const;
    static MajulaEntry fromJson(const QJsonObject &obj);
};

/** 一次双向增量同步的结果。 */
struct MajulaSyncResult {
    qint64 serverTs = 0;
    int mergedCount = 0;
    QList<MajulaEntry> deltaEntries;
};

/**
 * 如蜜本地加密仓库：增删改查、Markdown 导出与纯函数式双向增量合并。
 *
 * 合并规则（与 Android 端 majula 协议保持一致）：
 * - 仅单端存在 -> 保留；
 * - 同 uuid 比较 updatedAtMs，较大者胜出，乱序旧包永不回滚；
 * - 时间戳相等时软删除墓碑优先；两个墓碑取较大 deletedAtMs；
 * - 其余情况按（标题+正文）长度较大者、再按字典序确定性收敛。
 */
class MajulaStore {
public:
    explicit MajulaStore(const QString &configDir);

    QString configDir() const { return m_configDir; }
    QString vaultFilePath() const;
    QString lastError() const { return m_lastError; }

    /** 从加密仓库重新加载；文件不存在时视为空仓库。 */
    bool load();
    /** 将全部条目整体加密后经 QSaveFile 原子落盘。 */
    bool save();
    bool isLoaded() const { return m_loaded; }

    MajulaEntry upsertEntry(MajulaEntry entry);
    bool softDeleteEntry(const QString &uuid, qint64 nowMs);

    QList<MajulaEntry> allEntries() const;
    QList<MajulaEntry> activeEntries(const QString &searchQuery = QString(),
                                     const QString &tagFilter = QString()) const;
    /** 所有 updatedAtMs > sinceMs 的条目（含软删除墓碑），按更新时间升序。 */
    QList<MajulaEntry> deltaSince(qint64 sinceMs) const;

    MajulaSyncResult syncWithClient(const QList<MajulaEntry> &incoming, qint64 sinceMs, qint64 nowMs);
    QJsonObject acceptWrist(const QJsonObject &request, qint64 nowMs);

    /** 温暖整洁的 Markdown；默认排除软删除墓碑，且绝不使用中间点。 */
    QString exportMarkdown(bool includeDeleted = false) const;

    static QString normalizedTag(const QString &tag);
    static MajulaEntry normalized(MajulaEntry entry);
    static bool samePayload(const MajulaEntry &a, const MajulaEntry &b);

private:
    bool persistLocked();
    MajulaEntry *findMutable(const QString &uuid);

    QString m_configDir;
    QString m_lastError;
    QList<MajulaEntry> m_entries;
    bool m_loaded = false;
};

}  // namespace hajimi
