#pragma once

#include <QAbstractNativeEventFilter>
#include <QObject>
#include <QWidget>

class QLabel;
namespace hajimi {
class LinkServer;
class AppConfig;
class AlertManager;
class HookManager;
class MainWindow;
class TrayController;
class RumiSyncModule;
class AlertPopupWindow;

class DesktopControls final : public QObject, public QAbstractNativeEventFilter {
public:
    DesktopControls(MainWindow &window, TrayController &tray, AppConfig &config,
                    LinkServer &server, AlertManager &alerts, HookManager &hooks,
                    RumiSyncModule &notes, AlertPopupWindow &popup);
    ~DesktopControls() override;
    bool nativeEventFilter(const QByteArray &type, void *message, qintptr *result) override;
    void goingOffline(const QString &reason);

private:
    void preferences();
    void togglePanel();
    void updatePanel();
    void updateCat();
    void readPhonePower(const QJsonObject &payload);
    MainWindow &window;
    TrayController &tray;
    AppConfig &config;
    LinkServer &server;
    AlertManager &alerts;
    HookManager &hooks;
    QWidget mini;
    QLabel *summary = nullptr;
    QLabel *power = nullptr;
    QLabel *tasks = nullptr;
    int phone = -1;
    int senderLimit = 100;
    bool charging = false;
    bool alreadyWarned = false;
    bool registered = false;
    QString offlineReason;
};
} // namespace hajimi
