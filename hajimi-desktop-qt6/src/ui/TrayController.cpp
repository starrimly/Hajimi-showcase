#include "ui/TrayController.h"

#include <QActionGroup>
#include <QPainter>
#include <QPixmap>

namespace hajimi {

TrayController::TrayController(QObject *parent) : QObject(parent) {
    m_tray = new QSystemTrayIcon(this);
    m_tray->setIcon(buildStatusTrayIcon(false));
    m_tray->setToolTip(QStringLiteral("Hajimi Desktop"));

    m_menu = new QMenu();
    m_statusAction = m_menu->addAction(QStringLiteral("状态：等待手机连接"));
    m_statusAction->setEnabled(false);
    m_menu->addSeparator();

    QAction *openAct = m_menu->addAction(QStringLiteral("显示主界面"));
    connect(openAct, &QAction::triggered, this, &TrayController::showMainWindowRequested);

    m_menu->addAction(QStringLiteral("迷你面板    Ctrl+Alt+H"), this, &TrayController::miniRequested);
    m_menu->addAction(QStringLiteral("如蜜速记    Ctrl+Alt+J"), this, &TrayController::noteRequested);
    m_menu->addAction(QStringLiteral("连接与提醒"), this, &TrayController::preferencesRequested);

    m_menu->addAction(QStringLiteral("异地提醒…"), this, &TrayController::remoteEventsRequested);

    QAction *qrAct = m_menu->addAction(QStringLiteral("显示配对二维码"));
    connect(qrAct, &QAction::triggered, this, &TrayController::showPairingQrRequested);

    QAction *reconnAct = m_menu->addAction(QStringLiteral("手动重连 / 重新广播"));
    connect(reconnAct, &QAction::triggered, this, &TrayController::reconnectBroadcastRequested);

    m_menu->addSeparator();

    m_autoStartAction = m_menu->addAction(QStringLiteral("开机自动启动"));
    m_autoStartAction->setCheckable(true);
    m_autoStartAction->setChecked(AppConfig::isAutoStartEnabled());
    connect(m_autoStartAction, &QAction::toggled, this, [this](bool checked) {
        if (!AppConfig::setAutoStartEnabled(checked)) {
            m_autoStartAction->setChecked(AppConfig::isAutoStartEnabled());
        }
    });

    QMenu *themeMenu = m_menu->addMenu(QStringLiteral("界面主题（晨昏纸感）"));
    auto *themeGroup = new QActionGroup(themeMenu);
    m_themeSystemAction = themeMenu->addAction(QStringLiteral("跟随系统"));
    m_themeDawnAction = themeMenu->addAction(QStringLiteral("晨纸浅色"));
    m_themeDuskAction = themeMenu->addAction(QStringLiteral("暮墨深色"));
    for (QAction *a : {m_themeSystemAction, m_themeDawnAction, m_themeDuskAction}) {
        a->setCheckable(true);
        themeGroup->addAction(a);
    }
    connect(m_themeSystemAction, &QAction::triggered, this, [this]() { emit themeModeRequested(ThemeMode::System); });
    connect(m_themeDawnAction, &QAction::triggered, this, [this]() { emit themeModeRequested(ThemeMode::DawnLight); });
    connect(m_themeDuskAction, &QAction::triggered, this, [this]() { emit themeModeRequested(ThemeMode::DuskDark); });

    m_menu->addSeparator();
    QAction *quitAct = m_menu->addAction(QStringLiteral("退出 Hajimi Desktop"));
    connect(quitAct, &QAction::triggered, this, &TrayController::quitRequested);

    m_tray->setContextMenu(m_menu);
    connect(m_tray, &QSystemTrayIcon::activated, this, [this](QSystemTrayIcon::ActivationReason reason) {
        if (reason == QSystemTrayIcon::Trigger) {
            emit miniRequested();
        } else if (reason == QSystemTrayIcon::DoubleClick) {
            emit showMainWindowRequested();
        }
    });
}

TrayController::~TrayController() {
    m_tray->setContextMenu(nullptr);
    delete m_menu;
}

void TrayController::updateActivity(bool busy, bool warning) {
    if (m_busy == busy && m_warning == warning) return;
    m_busy = busy;
    m_warning = warning;
    m_tray->setIcon(buildStatusTrayIcon(m_online));
}

void TrayController::show() {
    if (m_tray) m_tray->show();
}

void TrayController::updateConnectionStatus(int connectedClients, quint16 port, bool serverRunning) {
    if (!m_tray || !m_statusAction) return;
    const bool online = serverRunning && connectedClients > 0;
    m_online = online;
    m_tray->setIcon(buildStatusTrayIcon(online));

    QString statusText;
    if (!serverRunning) {
        statusText = QStringLiteral("状态：本地服务未启动");
    } else if (connectedClients > 0) {
        statusText = QStringLiteral("状态：已加密连接 %1 台手机 (TLS :%2)").arg(connectedClients).arg(port);
    } else {
        statusText = QStringLiteral("状态：待机监听中 (TLS :%1)").arg(port);
    }
    m_statusAction->setText(statusText);
    m_tray->setToolTip(QStringLiteral("Hajimi Desktop | %1").arg(statusText));
}

void TrayController::updateThemeSelection(ThemeMode mode) {
    if (!m_themeSystemAction) return;
    m_themeSystemAction->setChecked(mode == ThemeMode::System);
    m_themeDawnAction->setChecked(mode == ThemeMode::DawnLight);
    m_themeDuskAction->setChecked(mode == ThemeMode::DuskDark);
}

void TrayController::showMinimizedHintOnce() {
    if (m_hintShown || !m_tray) return;
    m_hintShown = true;
    m_tray->showMessage(
        QStringLiteral("Hajimi Desktop 已转入托盘"),
        QStringLiteral("Hajimi 哨塔中枢正在后台运行，右键托盘小猫图标可随时打开或退出。"),
        QSystemTrayIcon::Information,
        2500);
}

QIcon TrayController::buildStatusTrayIcon(bool hasActiveClient) const {
    QPixmap base(QStringLiteral(":/assets/icons/hajimi_tray_64.png"));
    if (base.isNull()) {
        return QIcon();
    }

    QPixmap badged = base.copy();
    QPainter p(&badged);
    p.setRenderHint(QPainter::Antialiasing, true);
    if (!hasActiveClient || m_warning || m_busy) {
        // Match the tilted head in the 62-unit tray viewport. Sleep, squint, or look alert.
        p.save();
        p.translate(32,32);
        p.rotate(-12);
        p.setPen(Qt::NoPen);
        for (double x : {-11.8, 11.8}) {
            p.setBrush(QColor(128,128,128));
            p.drawEllipse(QPointF(x,-5.2), 4.1,4.7);
            p.setPen(QPen(QColor("#FFF9EC"), 2.7, Qt::SolidLine, Qt::RoundCap));
            if (m_warning) {
                p.drawEllipse(QPointF(x,-5.2), 2.2, 2.2);
            } else if (m_busy) {
                p.drawLine(QPointF(x-2.4,-6.4), QPointF(x,-4));
                p.drawLine(QPointF(x,-4), QPointF(x+2.4,-6.4));
            } else {
                p.drawLine(QPointF(x-2.4,-4.8), QPointF(x+2.4,-4.8));
            }
            p.setPen(Qt::NoPen);
        }
        p.restore();
    }
    if (!hasActiveClient && !m_warning && !m_busy) {
        p.end();
        return QIcon(badged);
    }
    const int d = 18;
    const QRect dotRect(2, badged.height() - d - 2, d, d);  // Leave the raised paw visible.
    p.setBrush(m_warning ? QColor("#C84E4E") : m_busy ? QColor("#7367BC") : QColor("#56986D"));
    p.setPen(QPen(QColor(0xFF, 0xFF, 0xFF), 2.5));
    p.drawEllipse(dotRect);
    p.end();
    return QIcon(badged);
}

}  // namespace hajimi
