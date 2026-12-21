#pragma once

#include "core/AppConfig.h"

#include <QAction>
#include <QMenu>
#include <QObject>
#include <QSystemTrayIcon>

namespace hajimi {

/**
 * Windows system tray integration using the unified gray-white kitten icon
 * with a live subtle status dot and rich context menu.
 */
class TrayController : public QObject {
    Q_OBJECT

public:
    explicit TrayController(QObject *parent = nullptr);

    ~TrayController() override;
    void show();
    void updateActivity(bool busy, bool warning);
    void updateConnectionStatus(int connectedClients, quint16 port, bool serverRunning);
    void updateThemeSelection(ThemeMode mode);
    void showMinimizedHintOnce();

signals:
    void showMainWindowRequested();
    void miniRequested();
    void noteRequested();
    void preferencesRequested();
    void remoteEventsRequested();
    void showPairingQrRequested();
    void reconnectBroadcastRequested();
    void themeModeRequested(hajimi::ThemeMode mode);
    void quitRequested();

private:
    QIcon buildStatusTrayIcon(bool hasActiveClient) const;

    QSystemTrayIcon *m_tray = nullptr;
    QMenu *m_menu = nullptr;
    QAction *m_statusAction = nullptr;
    QAction *m_autoStartAction = nullptr;
    QAction *m_themeSystemAction = nullptr;
    QAction *m_themeDawnAction = nullptr;
    QAction *m_themeDuskAction = nullptr;
    bool m_hintShown = false;
    bool m_online = false;
    bool m_busy = false;
    bool m_warning = false;
};

}  // namespace hajimi
