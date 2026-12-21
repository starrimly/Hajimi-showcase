#pragma once

#include "core/AppConfig.h"
#include "core/LinkServer.h"
#include "modules/IModule.h"

#include <QJsonObject>
#include <QList>
#include <QString>

class QLabel;
class QLineEdit;
class QPushButton;
class QTimer;
class QVBoxLayout;

namespace hajimi {

struct ClipboardEntry {
    QString id;
    QString text;
    QString source;  // "pc" or "phone"
    qint64 tsMs = 0;
    bool favorite = false;
};

/**
 * "安全剪贴板": bidirectional clipboard bridge over the authenticated WSS `module_event` bus.
 *
 * Wire protocol:
 *   {"type":"module_event","module":"clipboard","action":"push",
 *    "payload":{"id":"<uuid>","text":"<utf8>","source":"pc","ts":<epochMs>}}
 *
 * Loop protection: the id of every entry we push (and of every entry we adopt from the phone) is
 * remembered in a bounded ring, and the clipboard echo caused by our own `setText` is suppressed by
 * comparing against the last text we wrote.
 */
class ClipboardModule : public QObject, public IModule {
    Q_OBJECT

public:
    ClipboardModule(AppConfig *config, LinkServer *server, QObject *parent = nullptr);

    QString id() const override { return QStringLiteral("clipboard"); }
    QString title() const override { return QStringLiteral("安全剪贴板"); }
    QString subtitle() const override { return QStringLiteral("双向剪贴板与历史"); }
    bool isImplemented() const override { return true; }
    QString navGroup() const override { return QStringLiteral("watch"); }

    QWidget *createPanel(QWidget *parent) override;
    void onClientCountChanged(int connectedClients) override;
    void onModuleEvent(const QString &action, const QJsonObject &payload) override;
    void collapseSensitiveDisplays() override;

    void pushCurrentClipboard();
    void clearHistory();
    /** 「立即锁定遮蔽」：重新开启隐私遮蔽并重建历史列表。 */
    void lockPrivacyMaskNow();
    QList<ClipboardEntry> history() const { return m_history; }

private:
    bool loadFavorites();
    bool saveFavorites(const QList<ClipboardEntry> &next);
    bool commitFavorites(const QList<ClipboardEntry> &next);
    void appendEntry(const ClipboardEntry &entry, bool fromRemote);
    void rebuildHistoryUi();
    void syncModeControls();
    void updatePrivacyStateLabel();
    void syncSearchAvailability();
    bool isExpired(const ClipboardEntry &entry) const;
    void sweepExpired();
    void applyHistoryBounds();
    QList<ClipboardEntry> visibleEntries() const;
    QString textForId(const QString &id) const;
    void removeEntryById(const QString &id);
    void toggleFavoriteById(const QString &id);
    bool shouldAcceptId(const QString &id);
    void rememberId(const QString &id);

    AppConfig *m_config;
    LinkServer *m_server;

    QWidget *m_panel = nullptr;
    QLabel *m_connectionBadge = nullptr;
    QPushButton *m_autoBtn = nullptr;
    QPushButton *m_manualBtn = nullptr;
    QPushButton *m_maskToggle = nullptr;
    QPushButton *m_pushBtn = nullptr;
    QVBoxLayout *m_historyLayout = nullptr;
    QLabel *m_historyCountLabel = nullptr;
    QLabel *m_privacyStateLabel = nullptr;
    QPushButton *m_lockNowBtn = nullptr;
    QLineEdit *m_searchEdit = nullptr;
    QTimer *m_expiryTimer = nullptr;
    int m_expiryMinutes = 30;  // 非收藏自动过期分钟数（0 = 不自动过期）

    QList<ClipboardEntry> m_history;
    QString m_favoritesPath;
    QByteArray m_favoritesDigest;
    bool m_favoritesReady = false;
    QStringList m_seenIds;
    QByteArray m_suppressedDigest;
};

}  // namespace hajimi
