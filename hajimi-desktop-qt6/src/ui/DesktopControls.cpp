#include "ui/DesktopControls.h"

#include "core/AlertManager.h"
#include "core/HookManager.h"
#include "core/LinkServer.h"
#include "modules/RumiSyncModule.h"
#include "ui/AlertPopupWindow.h"
#include "ui/MainWindow.h"
#include "ui/Md3Widgets.h"
#include "ui/TrayController.h"

#include <QApplication>
#include <QCheckBox>
#include <QDateTime>
#include <QDialog>
#include <QDialogButtonBox>
#include <QDir>
#include <QFileDialog>
#include <QFormLayout>
#include <QJsonDocument>
#include <QMessageBox>
#include <QSaveFile>
#include <QScreen>
#include <QSpinBox>
#include <QTimer>
#include <QVBoxLayout>

#ifdef Q_OS_WIN
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#endif

namespace hajimi {
namespace {
constexpr int panelHotkey = 0x48A1;
constexpr auto powerKey = "device:phone_low";
}

DesktopControls::DesktopControls(MainWindow &w, TrayController &tr, AppConfig &cfg,
                                 LinkServer &srv, AlertManager &am, HookManager &hm,
                                 RumiSyncModule &notes, AlertPopupWindow &popup)
    : window(w),tray(tr),config(cfg),server(srv),alerts(am),hooks(hm),
      mini(nullptr, Qt::Tool | Qt::WindowStaysOnTopHint) {
    window.restoreLayout();
    QObject::connect(&server, &LinkServer::wristNoteChanged, &notes, &RumiSyncModule::refreshLocalTimeline);
    window.showServerState(server.isRunning());
    // This contains only the local PID and port. Hooks must still verify the TLS fingerprint.
    if (server.isRunning()) {
        QSaveFile file(QDir(config.configDir()).filePath("runtime.json"));
        const auto data = QJsonDocument(QJsonObject{{"pid", QCoreApplication::applicationPid()},
                                                   {"port",server.listeningPort()}}).toJson();
        if (file.open(QIODevice::WriteOnly) && file.write(data) == data.size()) file.commit();
    }
    mini.setWindowTitle("Hajimi · 哨塔");
    mini.setWindowIcon(window.windowIcon());
    mini.setFixedWidth(348);
    auto *layout = new QVBoxLayout(&mini);
    layout->setSpacing(9);
    layout->setContentsMargins(16,14,16,16);
    summary = Md3::section({}, &mini);
    power = Md3::label({}, "muted", &mini);
    tasks = Md3::label({}, "muted", &mini);
    layout->addWidget(summary);
    layout->addWidget(power);
    layout->addWidget(tasks);
    auto *buttons = new QHBoxLayout();
    auto *open = Md3::filledButton("打开", &mini);
    auto *note = Md3::tonalButton("速记", &mini);
    auto *events = Md3::textButton("提醒", &mini);
    buttons->addWidget(open);
    buttons->addWidget(note);
    buttons->addWidget(events);
    layout->addLayout(buttons);
    connect(note,&QPushButton::clicked,this,[this,&notes] { mini.hide(); notes.quickNote(&window); });
    connect(events,&QPushButton::clicked,this,[this] { mini.hide(); window.openAlertHistory(); });
    connect(open,&QPushButton::clicked,this,[this] { mini.hide(); emit tray.showMainWindowRequested(); });
    connect(&tray,&TrayController::noteRequested,this,[this,&notes] { notes.quickNote(&window); });
    connect(&tray,&TrayController::miniRequested,this,&DesktopControls::togglePanel);
    connect(&tray,&TrayController::showMainWindowRequested,&mini,&QWidget::hide);
    connect(&tray,&TrayController::preferencesRequested,this,&DesktopControls::preferences);
    connect(&window,&MainWindow::preferencesRequested,this,&DesktopControls::preferences);
    connect(&server,&LinkServer::clientCountChanged,this,[this](int n) {
        if (!n) { phone = -1; senderLimit = 100; alreadyWarned = false; alerts.resolve(powerKey); }
        updatePanel();
    });
    connect(&server,&LinkServer::telemetryUpdated,this,&DesktopControls::updatePanel);
    connect(&alerts,&AlertManager::recordsChanged,this,&DesktopControls::updateCat);
    connect(&hooks,&HookManager::pulseFlagsChanged,this,&DesktopControls::updateCat);
    connect(&server,&LinkServer::v3EnvelopeReceived,this,
            [this](const QString &realm,const QString &action,const QJsonObject &payload,qint64 ts) {
        if (realm != "watch") return;
        if (action == "power") readPhonePower(payload);
        if (action == "alert_ack")
            alerts.acknowledgeRemote(payload.value("dedup_key").toString(),payload.value("ts").toInteger(ts));
    });
    connect(&alerts,&AlertManager::readLocally,this,[this](const QString &key,qint64 ts) {
        if (key.startsWith("hook:")) {
            for (const auto &rec : hooks.recentEvents()) {
                if (rec.acknowledged || key.section(':',0,-2) != "hook:" + rec.eventId) continue;
                hooks.executeAction("ack_event", QJsonObject{{"event_id",rec.eventId}}, nullptr);
                break;
            }
        } else if (!key.startsWith("security:")) {
            server.broadcastV3Envelope("watch","alert_ack",QJsonObject{{"dedup_key",key},{"ts",ts}});
        }
    });

    popup.shouldDisplay = [&cfg,&srv](const AlertRecord &record) {
        if (record.source == AlertSource::Security || record.severity == AlertSeverity::Critical) return true;
        const auto &data = cfg.data();
        if (data.quietHours && AlertManager::inQuietHours(QTime::currentTime().hour(),data.quietStart,data.quietEnd))
            return false;
        return !(data.muteWhileActive && srv.latestSnapshot().userActive);
    };
    popup.shieldEnabled = [&cfg] { return cfg.data().privacyShieldEnabled; };
    connect(&config,&AppConfig::privacyShieldChanged,&popup,&AlertPopupWindow::refreshFromManager);
    updateCat();
#ifdef Q_OS_WIN
    qApp->installNativeEventFilter(this);
    registered = RegisterHotKey(nullptr,panelHotkey,MOD_CONTROL|MOD_ALT|MOD_NOREPEAT,'H');
#endif
}

DesktopControls::~DesktopControls() {
#ifdef Q_OS_WIN
    qApp->removeNativeEventFilter(this);
    if (registered) UnregisterHotKey(nullptr,panelHotkey);
#endif
    QFile marker(QDir(config.configDir()).filePath("runtime.json"));
    if (marker.open(QIODevice::ReadOnly) && QJsonDocument::fromJson(marker.read(1024)).object()
            .value("pid").toInteger() == QCoreApplication::applicationPid()) marker.remove();
}

void DesktopControls::goingOffline(const QString &reason) {
    if (offlineReason == reason) return;
    offlineReason = reason;
    server.broadcastV3Envelope("watch","going_offline",QJsonObject{{"reason",reason}});
}

bool DesktopControls::nativeEventFilter(const QByteArray &,void *message,qintptr *) {
#ifdef Q_OS_WIN
    const MSG *msg = static_cast<MSG *>(message);
    if (msg->message == WM_HOTKEY && msg->wParam == panelHotkey && registered) {
        togglePanel();
        return true;
    }
    if (msg->message == WM_POWERBROADCAST) {
        if (msg->wParam == PBT_APMSUSPEND) goingOffline("sleep");
        if (msg->wParam == PBT_APMRESUMEAUTOMATIC && offlineReason == "sleep") {
            offlineReason.clear();
            server.broadcastStatusNow();
        }
    }
    if (msg->message == WM_ENDSESSION && msg->wParam) goingOffline("shutdown");
#else
    Q_UNUSED(message);
#endif
    return false;
}

void DesktopControls::readPhonePower(const QJsonObject &payload) {
    const int next = payload.value("percent").toInt(-1);
    if (next < 0 || next > 100 || !payload.value("charging").isBool()) return;
    phone = next;
    charging = payload.value("charging").toBool();
    senderLimit = qBound(0, payload.value("threshold").toInt(100), 100);
    const int limit = qMin(senderLimit, config.data().phoneLowPercent);
    if (!limit || phone > limit || charging) {
        alreadyWarned = false;
        alerts.resolve(powerKey);
    } else if (!alreadyWarned) {
        alreadyWarned = true;
        alerts.raiseWarning(AlertSource::System,"手机电量较低",
                            QStringLiteral("剩余 %1%，请及时充电。").arg(phone),powerKey);
    }
    updatePanel();
}

void DesktopControls::updateCat() {
    bool busy,ready,critical;
    hooks.computePulseFlags(busy,ready,critical);
    tray.updateActivity(busy, critical || ready || alerts.activeCount() > 0 || !server.isRunning());
    updatePanel();
}

void DesktopControls::updatePanel() {
    if (!mini.isVisible()) return;
    const auto &snap = server.latestSnapshot();
    summary->setText(!server.isRunning() ? "本地服务未启动" :
        server.connectedClientCount() ? QStringLiteral("手机在线 · TLS") : QStringLiteral("等待手机连接"));
    const auto phoneInfo = phone < 0 ? QStringLiteral("手机电量未知")
        : QStringLiteral("手机 %1% %2").arg(phone).arg(charging ? "充电中" : "");
    power->setText(QStringLiteral("%1   ·   CPU %2%   ·   内存 %3%")
        .arg(phoneInfo).arg(qRound(snap.cpuPercent)).arg(qRound(snap.memoryPercent)));
    int running = 0, pending = 0;
    for (const auto &item : hooks.recentEvents()) {
        if (!item.acknowledged) item.state == HookEventState::Running ? ++running : ++pending;
    }
    tasks->setText(QStringLiteral("运行 %1 项    待处理 %2 项    未读 %3 条")
        .arg(running).arg(pending).arg(alerts.unreadCount()));
}

void DesktopControls::togglePanel() {
    if (mini.isVisible()) { mini.hide(); return; }
    const auto screen = QGuiApplication::screenAt(QCursor::pos());
    if (!screen) return;
    auto area = screen->availableGeometry();
    mini.show();
    updatePanel();
    mini.adjustSize();
    mini.move(area.right() - mini.width() - 18,area.bottom() - mini.height() - 54);
    mini.raise();
}

void DesktopControls::preferences() {
    QDialog dialog(&window);
    dialog.setWindowTitle("连接与提醒");
    dialog.setMinimumWidth(462);
    auto *layout = new QVBoxLayout(&dialog);
    layout->setContentsMargins(24,20,24,20);
    layout->setSpacing(13);
    layout->addWidget(Md3::section("本地服务", &dialog));
    auto *profile = Md3::label(QDir::toNativeSeparators(config.configDir()),"muted",&dialog);
    profile->setTextFormat(Qt::PlainText);
    profile->setWordWrap(true);
    profile->setTextInteractionFlags(Qt::TextSelectableByMouse);
    layout->addWidget(profile);
    auto *form = new QFormLayout;
    auto spin = [&](const QString &label,int lo,int hi,int value) {
        auto *field = new QSpinBox(&dialog);
        field->setRange(lo,hi);
        field->setValue(value);
        form->addRow(label,field);
        return field;
    };
    const auto &data = config.data();
    auto *port = spin("下次启动的端口",1024,65535,data.port);
    auto *automatic = new QCheckBox("端口冲突时自动改用空闲端口",&dialog);
    automatic->setChecked(data.allowPortFallback);
    form->addRow(automatic);
    auto *import = Md3::textButton("从另一份配置导入偏好", &dialog);
    form->addRow(import);
    auto *quiet = new QCheckBox("定时静音（安全和危急提醒除外）",&dialog);
    quiet->setChecked(data.quietHours);
    form->addRow(quiet);
    auto *start = spin("静音开始",0,23,data.quietStart);
    auto *end = spin("结束",0,23,data.quietEnd);
    start->setSuffix(":00");
    end->setSuffix(":00");
    auto *active = new QCheckBox("正在使用电脑时仅记入提醒中心",&dialog);
    active->setChecked(data.muteWhileActive);
    form->addRow(active);
    auto *low = spin("手机低电量提醒",0,100,data.phoneLowPercent);
    low->setSuffix("%");
    low->setSpecialValueText("关闭");
    layout->addLayout(form);
    auto *hint = Md3::label(registered ? "Ctrl+Alt+H 迷你面板    Ctrl+Alt+J 如蜜速记" :
                            "迷你面板热键不可用，请从托盘打开。","caption",&dialog);
    hint->setWordWrap(true);
    layout->addWidget(hint);
    connect(import,&QPushButton::clicked,&dialog,[&]{
        auto path = QFileDialog::getOpenFileName(&dialog,"选择旧配置",QDir::homePath()+"/AppData","Hajimi (config.json)");
        if (path.isEmpty()) return;
        QFile file(path);
        if (file.size() > 1024 * 1024 || !file.open(QIODevice::ReadOnly)) {
            hint->setText("无法读取文件，原配置已保留。");
            return;
        }
        const auto prefs = QJsonDocument::fromJson(file.readAll()).object();
        const int p = prefs.value("port").toInt();
        if (p < 1024 || p > 65535) {
            hint->setText("缺少有效端口，请选择 Hajimi 配置。");
            return;
        }
        port->setValue(p);
        automatic->setChecked(prefs.value("allow_port_fallback").toBool(true));
        quiet->setChecked(prefs.value("quiet_hours").toBool(false));
        start->setValue(prefs.value("quiet_start").toInt(22));
        end->setValue(prefs.value("quiet_end").toInt(8));
        active->setChecked(prefs.value("mute_while_active").toBool(false));
        low->setValue(prefs.value("phone_low_percent").toInt(20));
        hint->setText("已预览连接和提醒偏好。保存后生效，配对、密钥和私人记录保持原样。");
    });
    auto *buttons = new QDialogButtonBox(&dialog);
    auto *ok = buttons->addButton("保存",QDialogButtonBox::AcceptRole);
    buttons->addButton("取消",QDialogButtonBox::RejectRole);
    connect(buttons,&QDialogButtonBox::rejected,&dialog,&QDialog::reject);
    connect(ok,&QPushButton::clicked,&dialog,[&] {
        if (quiet->isChecked() && start->value()==end->value()) {
            hint->setText("请选择不同的开始时间和结束时间。");
            return;
        }
        auto &prefs = config.mutableData();
        const auto original = prefs;
        prefs.port = static_cast<quint16>(port->value());
        prefs.allowPortFallback = automatic->isChecked();
        prefs.quietHours = quiet->isChecked();
        prefs.quietStart = start->value();
        prefs.quietEnd = end->value();
        prefs.muteWhileActive = active->isChecked();
        prefs.phoneLowPercent = low->value();
        if (!config.save()) {
            prefs = original;
            hint->setText("保存失败，请检查目录写入权限。");
            return;
        }
        if (phone>=0) readPhonePower({{"percent",phone},{"charging",charging},{"threshold",senderLimit}});
        dialog.accept();
    });
    layout->addWidget(buttons);
    dialog.exec();
}
} // namespace hajimi
