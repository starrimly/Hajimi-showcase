#pragma once

#include "core/AlertManager.h"
#include "core/AppConfig.h"
#include "core/CertificateManager.h"
#include "core/HookManager.h"
#include "core/LanDiscoveryService.h"
#include "core/LinkServer.h"
#include "core/PairingManager.h"
#include "modules/IModule.h"

#include <QLabel>
#include <QLineEdit>
#include <QProgressBar>
#include <QPushButton>
#include <QTimer>
#include <QVBoxLayout>

namespace hajimi {

class QrCodeWidget;
class StatusPageCard;

/**
 * "设备互联" module: a light-weight privacy-first overview —
 * hero card with live telemetry capsules, a folded secure pairing card (QR + PIN hidden by
 * default with a 60 s auto-hide countdown), a watched-process manager, authorized devices and a
 * recent alert summary that jumps to the local alert center.
 */
class LinkOverviewModule : public QObject, public IModule {
    Q_OBJECT

public:
    LinkOverviewModule(AppConfig *config,
                       CertificateManager *certManager,
                       PairingManager *pairingManager,
                       LanDiscoveryService *discovery,
                       LinkServer *server,
                       QObject *parent = nullptr);

    QString id() const override { return QStringLiteral("link_overview"); }
    QString title() const override { return QStringLiteral("设备互联"); }
    QString subtitle() const override { return QStringLiteral("扫码加密配对与实时连接保活"); }
    bool isImplemented() const override { return true; }
    QString navGroup() const override { return QStringLiteral("watch"); }

    QWidget *createPanel(QWidget *parent) override;
    void onClientCountChanged(int connectedClients) override;
    void collapseSensitiveDisplays() override;

    void setAlertManager(AlertManager *manager);
    /** 注入受保护本地事件钩子管理器，用于无人值守任务流卡片。 */
    void setHookManager(HookManager *manager);
    void refreshPairingQr();
    void triggerLanRebroadcast();

    /** 仅供测试与托盘入口调用：展开 / 收起配对凭据。 */
    void revealPairingCredentials();
    void hidePairingCredentialsImmediately();
    bool isPairingRevealed() const { return m_pairingRevealed; }

signals:
    void alertCenterRequested();

private:
    void updateBundleUi(const PairingBundle &bundle);
    void updateTelemetryUi(const SystemTelemetrySnapshot &snap);
    void rebuildProcessListUi(const SystemTelemetrySnapshot &snap);
    void rebuildPairedClientsUi();
    void updateTtlCountdown();
    void updatePrivacyDependentTexts();
    void updateAlertSummary();
    void openProcessPicker();
    void startRevealCountdown();
    void rebuildHookEventListUi();
    void updateHookStatusBadge();
    void showHookHint(const QString &text);
    void resetHookPulse();
    void copyHookCommand();
    void sendLocalTestHookEvent();

    AppConfig *m_config;
    CertificateManager *m_certManager;
    PairingManager *m_pairingManager;
    LanDiscoveryService *m_discovery;
    LinkServer *m_server;
    AlertManager *m_alertManager = nullptr;
    HookManager *m_hookManager = nullptr;

    QWidget *m_panel = nullptr;
    QLabel *m_statusHeadline = nullptr;
    QLabel *m_statusDetail = nullptr;
    QLabel *m_connectionBadge = nullptr;
    QLabel *m_lanBadge = nullptr;
    QPushButton *m_lanEyeBtn = nullptr;
    StatusPageCard *m_services = nullptr;
    QLabel *m_securityBadge = nullptr;
    QLabel *m_cpuValueLabel = nullptr;
    QLabel *m_memValueLabel = nullptr;
    QLabel *m_diskValueLabel = nullptr;
    QLabel *m_uptimeLabel = nullptr;
    QProgressBar *m_cpuBar = nullptr;
    QProgressBar *m_memBar = nullptr;
    QProgressBar *m_diskBar = nullptr;

    QWidget *m_pairingHiddenBox = nullptr;
    QWidget *m_pairingRevealBox = nullptr;
    QPushButton *m_showPairingBtn = nullptr;
    QPushButton *m_hidePairingBtn = nullptr;
    QPushButton *m_copyUriBtn = nullptr;
    QLabel *m_fpSummaryLabel = nullptr;
    QLabel *m_revealCountdownLabel = nullptr;
    QrCodeWidget *m_qrWidget = nullptr;
    QLabel *m_pinLabel = nullptr;
    QLabel *m_ttlLabel = nullptr;
    QLabel *m_hostsLabel = nullptr;

    QLineEdit *m_procInput = nullptr;
    QVBoxLayout *m_procListLayout = nullptr;
    QVBoxLayout *m_clientListLayout = nullptr;
    QLabel *m_pairedSummaryLabel = nullptr;
    QLabel *m_alertSummaryLabel = nullptr;
    QLabel *m_alertCountBadge = nullptr;
    int m_usageDays = 1;
    bool m_showAllTasks = false;
    QLabel *m_usageSummary = nullptr;
    QLabel *m_hookStatsBadge = nullptr;
    QLabel *m_hookHintLabel = nullptr;
    QVBoxLayout *m_hookListLayout = nullptr;
    QTimer *m_hookHintTimer = nullptr;
    QTimer *m_ttlTimer = nullptr;
    QTimer *m_revealTimer = nullptr;
    QTimer *m_ipRevealTimer = nullptr;

    bool m_pairingRevealed = false;
    bool m_lanIpTemporarilyShown = false;
    int m_revealSecondsLeft = 0;
    QString m_lastRealIp;
};

}  // namespace hajimi
