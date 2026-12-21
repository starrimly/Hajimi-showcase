#include "core/AppConfig.h"
#include "core/AlertManager.h"
#include "core/CertificateManager.h"
#include "core/HookManager.h"
#include "core/LanDiscoveryService.h"
#include "core/LinkServer.h"
#include "core/MajulaStore.h"
#include "core/NotionClient.h"
#include "core/PairingManager.h"
#include "core/PrivacyMask.h"
#include "core/QuotaBurnMonitor.h"
#include "core/QuotaService.h"
#include "core/SystemMonitor.h"
#include "core/VpsProbeService.h"
#include "modules/ClipboardModule.h"
#include "modules/KindleModule.h"
#include "modules/LinkOverviewModule.h"
#include "modules/MaintenanceModule.h"
#include "modules/ModuleRegistry.h"
#include "modules/ThermalModule.h"
#include "modules/NodesModule.h"
#include "modules/QuotaBoardModule.h"
#include "modules/RumiSyncModule.h"
#include "ui/AlertHistoryDialog.h"
#include "ui/AlertPopupWindow.h"
#include "ui/MainWindow.h"
#include "ui/DesktopControls.h"
#include "ui/RemoteEvents.h"
#include "ui/PaperTheme.h"
#include "ui/TrayController.h"

#include <QApplication>
#include <QDir>
#include <QElapsedTimer>
#include <QEventLoop>
#include <QIcon>
#include <QLocalServer>
#include <QLocalSocket>
#include <QMessageBox>
#include <QPixmap>
#include <QSslSocket>
#include <QStyleFactory>
#include <QTabWidget>
#include <QTemporaryDir>
#include <QWindow>
#include <memory>

#ifdef Q_OS_WIN
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#endif

namespace {

constexpr const char *kSingleInstanceKey = "HajimiDesktopSingleInstanceV1";
constexpr int kCaptureWidth = 1180;
constexpr int kCaptureHeight = 800;

/** 强制把主窗口拉回前台：还原 + 激活 + Windows 原生 SW_RESTORE / SetForegroundWindow。 */
void bringToFront(QWidget *window) {
    if (!window) {
        return;
    }
    if (window->isMinimized()) {
        window->showNormal();
    }
    window->show();
    window->setWindowState((window->windowState() & ~Qt::WindowMinimized) | Qt::WindowActive);
    window->raise();
    window->activateWindow();

#ifdef Q_OS_WIN
    HWND hwnd = reinterpret_cast<HWND>(window->winId());
    if (hwnd) {
        ShowWindow(hwnd, SW_RESTORE);
        SetForegroundWindow(hwnd);
        // A second launch is a different foreground process; this nudge makes the raise stick.
        SetWindowPos(hwnd, HWND_TOP, 0, 0, 0, 0, SWP_NOMOVE | SWP_NOSIZE | SWP_SHOWWINDOW);
    }
#endif
}

bool hasFlag(const QStringList &args, const QString &flag) {
    return args.contains(flag);
}

QString captureUiDir(const QStringList &args) {
    const int idx = args.indexOf(QStringLiteral("--capture-ui"));
    if (idx < 0 || idx + 1 >= args.size()) {
        return QString();
    }
    const QString dir = args.at(idx + 1).trimmed();
    return dir.startsWith(QLatin1Char('-')) ? QString() : dir;
}

/**
 * 无头 UI 质检模式：跳过单实例守卫与端口占用检查，仅做绘制并导出 5 张 PNG。
 * 这样正在运行的主实例和真实配置都不会被干扰。
 */
int runUiCapture(const QString &outputDir) {
    QDir().mkpath(outputDir);
    if (!QDir(outputDir).exists()) {
        return 3;
    }

    // 使用独立的临时配置目录：截图结果可复现，且绝不读写用户真实的 config.json。
    const QString sandboxDir = QDir(outputDir).filePath(QStringLiteral(".capture-config"));
    QDir(sandboxDir).removeRecursively();
    QDir().mkpath(sandboxDir);

    hajimi::AppConfig config(sandboxDir);
    config.mutableData().themeMode = hasFlag(QCoreApplication::arguments(), QStringLiteral("--dark"))
        ? hajimi::ThemeMode::DuskDark : hajimi::ThemeMode::DawnLight;
    // 端口 0 让内核挑选空闲端口：UI 状态真实，又不会与正在运行的主实例抢占 8765。
    config.mutableData().port = 0;
    // 截图模式下隐私护盾保持默认开启，用于核验脱敏效果。
    config.mutableData().privacyShieldEnabled = true;

    hajimi::MajulaStore majulaStore(config.configDir());

    hajimi::AlertManager alertManager(config.configDir());

    hajimi::CertificateManager certManager(config.configDir());
    certManager.ensureLoadedOrGenerate(config.data().deviceName);

    hajimi::SystemMonitor monitor;
    hajimi::PairingManager pairingManager;
    hajimi::LinkServer linkServer(&config, &certManager, &pairingManager, &monitor);
    linkServer.setMajulaStore(&majulaStore);
    if (linkServer.start()) {
        // Populate a real first sample so the telemetry capsules are not rendered as zeroes.
        linkServer.broadcastStatusNow();
        pairingManager.rotatePairingBundle(config.data().deviceName, linkServer.listeningPort(),
                                           certManager.sha256Fingerprint());
    }
    hajimi::LanDiscoveryService discovery;

    hajimi::NotionClient notionClient;
    hajimi::QuotaService quotaService;
    hajimi::VpsProbeService vpsProbe;

    hajimi::ModuleRegistry registry;
    auto linkModule = std::make_unique<hajimi::LinkOverviewModule>(
        &config, &certManager, &pairingManager, &discovery, &linkServer);
    linkModule->setAlertManager(&alertManager);
    registry.registerModule(std::move(linkModule));
    registry.registerModule(std::make_unique<hajimi::MaintenanceModule>(false));
    registry.registerModule(std::make_unique<hajimi::ClipboardModule>(&config, &linkServer));
    registry.registerModule(std::make_unique<hajimi::ThermalModule>(false));
    auto rumiModule = std::make_unique<hajimi::RumiSyncModule>(&config, &notionClient);
    rumiModule->setMajulaStore(&majulaStore);
    registry.registerModule(std::move(rumiModule));
    registry.registerModule(std::make_unique<hajimi::KindleModule>(&config, &notionClient));
    registry.registerModule(std::make_unique<hajimi::QuotaBoardModule>(&config, &quotaService));
    registry.registerModule(std::make_unique<hajimi::NodesModule>(&config, &vpsProbe));

    hajimi::MainWindow window(&config, &registry, &alertManager);
    window.resize(kCaptureWidth, kCaptureHeight);
    window.show();
    qApp->processEvents();

    // Let one full heartbeat tick elapse so CPU/memory/disk show real deltas rather than the
    // meaningless near-zero-interval first sample.
    QElapsedTimer settle;
    settle.start();
    while (settle.elapsed() < 1400) {
        qApp->processEvents(QEventLoop::AllEvents, 50);
    }
    qApp->processEvents();

    struct ScreenSpec {
        const char *id;
        const char *fileName;
    };
    static const ScreenSpec kScreens[] = {
        {"link_overview", "pc_01_link.png"}, {"clipboard", "pc_02_clipboard.png"},
        {"rumi", "pc_03_rumi.png"},          {"quota", "pc_04_quota.png"},
        {"nodes", "pc_05_nodes.png"}, {"thermal", "pc_06_thermal.png"},
    };

    int failures = 0;
    for (const ScreenSpec &spec : kScreens) {
        window.selectModuleById(QString::fromLatin1(spec.id));
        // Two event passes: one lays out the new panel, one repaints it before grabbing.
        qApp->processEvents();
        qApp->processEvents();

        const QPixmap shot = window.grab();
        if (shot.isNull() || shot.width() < 900 || shot.height() < 600) {
            ++failures;
            continue;
        }
        const QString path = QDir(outputDir).filePath(QString::fromLatin1(spec.fileName));
        if (!shot.save(path, "PNG")) {
            ++failures;
        }
    }

    // ---------- Teardown ----------
    // 先停服务（LinkServer 内部会停掉 1s 周期的 monitor/sweep timer 并关闭 TLS server），
    // 再隐藏窗口并冲刷一轮事件循环，让 deleteLater 的 socket/server 对象全部落地析构，
    // 避免残留的 pending socket/timer 让进程在 main 返回后卡住不退出。
    window.hide();
    linkServer.stop();
    discovery.stop();
    // 冲刷 deleteLater 队列与挂起的 socket 关闭事件（限定 300ms，永不长时间阻塞）。
    qApp->processEvents(QEventLoop::AllEvents, 300);

    QDir(sandboxDir).removeRecursively();
    return failures == 0 ? 0 : 4;
}

// Offline smoke render for phone maintenance. Unlike the link screenshots, this
// path needs no certificate, server, account, ADB process or access to real data.
int captureMaintenance(const QString &outputDir) {
    QTemporaryDir isolated;
    if (!isolated.isValid() || !QDir().mkpath(outputDir)) return 3;
    hajimi::AppConfig config(isolated.path());
    config.mutableData().themeMode = hasFlag(QCoreApplication::arguments(), "--dark")
        ? hajimi::ThemeMode::DuskDark : hajimi::ThemeMode::DawnLight;
    hajimi::ModuleRegistry registry;
    registry.registerModule(std::make_unique<hajimi::MaintenanceModule>(false));
    hajimi::MainWindow window(&config, &registry, nullptr);
    window.resize(kCaptureWidth, kCaptureHeight);
    window.show();
    auto *tabs = window.findChild<QTabWidget *>("MaintenanceTabs");
    if (!tabs || tabs->count() != 6) return 4;
    for (int i = 0; i < tabs->count(); ++i) {
        tabs->setCurrentIndex(i);
        qApp->processEvents();
        qApp->processEvents();
        const QString name = QStringLiteral("maintenance_%1.png").arg(i + 1);
        if (!window.grab().save(QDir(outputDir).filePath(name), "PNG")) return 4;
    }
    return 0;
}

}  // namespace

int main(int argc, char *argv[]) {
    QApplication app(argc, argv);
    if (QStyle *fusion = QStyleFactory::create(QStringLiteral("Fusion"))) {
        app.setStyle(fusion);
    }
    app.setOrganizationName(QStringLiteral("Hajimi"));
    app.setApplicationName(QStringLiteral("HajimiDesktop"));
    app.setApplicationVersion(QStringLiteral("1.0.0"));
    app.setQuitOnLastWindowClosed(false);
    app.setWindowIcon(QIcon(QStringLiteral(":/assets/icons/hajimi_256.png")));

    const QStringList args = app.arguments();

    // ---------- Automated MD3 screenshot diagnostics (must bypass single-instance & port bind) ----------
    const QString captureDir = captureUiDir(args);
    if (!captureDir.isEmpty()) {
        const int captureCode = hasFlag(args, "--capture-maintenance")
            ? captureMaintenance(captureDir) : runUiCapture(captureDir);
#ifdef Q_OS_WIN
        // 无头截图模式下 PNG 均已显式 save() 落盘；ExitProcess 保证 main 返回后进程
        // 立即退出，不受任何残留原生句柄（TLS 会话 / 窗口句柄 / 排队中的对象析构）拖住。
        ::ExitProcess(static_cast<UINT>(captureCode));
#endif
        return captureCode;
    }

    // Single-instance guard: wake the existing tray window if launched a second time
    {
        QLocalSocket probe;
        probe.connectToServer(QString::fromLatin1(kSingleInstanceKey));
        if (probe.waitForConnected(250)) {
            probe.write("SHOW");
            probe.waitForBytesWritten(250);
            probe.flush();
            probe.disconnectFromServer();
            return 0;
        }
    }

    QLocalServer instanceServer;
    QLocalServer::removeServer(QString::fromLatin1(kSingleInstanceKey));
    instanceServer.listen(QString::fromLatin1(kSingleInstanceKey));

    if (!QSslSocket::supportsSsl()) {
        QMessageBox::critical(
            nullptr,
            QStringLiteral("Hajimi Desktop"),
            QStringLiteral("未检测到 OpenSSL 3 运行库（libssl-3-x64.dll / libcrypto-3-x64.dll），无法启用 TLS 加密长连。"));
        return 1;
    }

    hajimi::AppConfig config;
    if (config.data().hookToken.isEmpty()) {
        QMessageBox::critical(nullptr, "Hajimi Desktop",
            "无法读取配置或解密凭据。已保留原文件，请检查当前 Windows 账户和配置目录。");
        return 1;
    }
    hajimi::MajulaStore majulaStore(config.configDir());
    hajimi::CertificateManager certManager(config.configDir());
    if (!certManager.ensureLoadedOrGenerate(config.data().deviceName)) {
        QMessageBox::critical(
            nullptr,
            QStringLiteral("Hajimi Desktop"),
            QStringLiteral("初始化本地 TLS 证书失败：%1").arg(certManager.lastError()));
        return 1;
    }

    hajimi::SystemMonitor monitor;
    hajimi::PairingManager pairingManager;
    hajimi::LinkServer linkServer(&config, &certManager, &pairingManager, &monitor);
    linkServer.setMajulaStore(&majulaStore);
    linkServer.start();

    const quint16 activePort = linkServer.isRunning() ? linkServer.listeningPort() : config.data().port;
    pairingManager.rotatePairingBundle(config.data().deviceName, activePort, certManager.sha256Fingerprint());

    hajimi::LanDiscoveryService discovery;
    if (linkServer.isRunning()) discovery.start(config.data().deviceName, activePort, certManager.sha256Fingerprint());

    // ---------- Shared feature services ----------
    hajimi::NotionClient notionClient;
    notionClient.setCredentials(config.data().rumi.notionToken, config.data().rumi.ideaDatabaseId);

    hajimi::QuotaService quotaService;
    quotaService.setPlatforms(config.data().quotaPlatforms);

    hajimi::VpsProbeService vpsProbe;
    vpsProbe.setNodes(config.data().vpsNodes);
    vpsProbe.setAutoRefreshSeconds(config.data().vpsAutoRefreshSeconds);

    // ---------- 本地告警持久化管理器：所有真实异常源统一落盘 ----------
    hajimi::AlertManager alertManager(config.configDir());

    // ---------- 受保护本地事件钩子 + 额度烧钱熔断哨兵 ----------
    hajimi::HookManager hookManager;
    hookManager.setAlertManager(&alertManager);
    hookManager.openUsageLedger(config.configDir());
    linkServer.setHookManager(&hookManager);

    hajimi::QuotaBurnMonitor burnMonitor(config.configDir());
    quotaService.setBurnMonitor(&burnMonitor);
    quotaService.setBurnConfig(config.data().quotaBurn);

    // ---------- Register feature modules ----------
    hajimi::ModuleRegistry registry;

    auto linkModule = std::make_unique<hajimi::LinkOverviewModule>(
        &config, &certManager, &pairingManager, &discovery, &linkServer);
    auto *linkModulePtr = linkModule.get();
    linkModulePtr->setAlertManager(&alertManager);
    linkModulePtr->setHookManager(&hookManager);
    registry.registerModule(std::move(linkModule));
    registry.registerModule(std::make_unique<hajimi::MaintenanceModule>());

    registry.registerModule(std::make_unique<hajimi::ThermalModule>());
    auto clipboardModule = std::make_unique<hajimi::ClipboardModule>(&config, &linkServer);
    registry.registerModule(std::move(clipboardModule));

    auto rumiSyncModule = std::make_unique<hajimi::RumiSyncModule>(&config, &notionClient);
    rumiSyncModule->setMajulaStore(&majulaStore);
    auto *noteModule = rumiSyncModule.get();
    registry.registerModule(std::move(rumiSyncModule));
    registry.registerModule(std::make_unique<hajimi::KindleModule>(&config, &notionClient));
    registry.registerModule(std::make_unique<hajimi::QuotaBoardModule>(&config, &quotaService));
    registry.registerModule(std::make_unique<hajimi::NodesModule>(&config, &vpsProbe));

    hajimi::MainWindow mainWindow(&config, &registry, &alertManager);
    hajimi::AlertPopupWindow alertPopup(&alertManager);
    hajimi::TrayController tray;
    tray.updateThemeSelection(config.data().themeMode);
    tray.updateConnectionStatus(linkServer.connectedClientCount(), activePort, linkServer.isRunning());
    tray.show();
    hajimi::DesktopControls controls(mainWindow, tray, config, linkServer, alertManager, hookManager, *noteModule, alertPopup);
    hajimi::RemoteEvents remoteEvents(&config, &hookManager, &alertManager, &mainWindow);
    QObject::connect(&tray, &hajimi::TrayController::remoteEventsRequested, &remoteEvents, &hajimi::RemoteEvents::open);
    QObject::connect(&app,&QCoreApplication::aboutToQuit,&controls,[&] {mainWindow.saveLayout();});

    auto wakeMainWindow = [&]() { bringToFront(&mainWindow); };
    auto showAlertCenter = [&]() {
        alertPopup.hide();
        wakeMainWindow();
        mainWindow.openAlertHistory();
    };

    // ---------- LinkServer -> AlertManager ----------
    QObject::connect(&linkServer, &hajimi::LinkServer::securityAlertTriggered, &alertManager,
                     [&alertManager](const QString &title, const QString &detail) {
                         alertManager.raiseError(hajimi::AlertSource::Security, title, detail,
                                                 QStringLiteral("security:") + title);
                     });
    QObject::connect(&linkServer, &hajimi::LinkServer::monitoredProcessHealthChanged, &alertManager,
                     [&alertManager](bool allHealthy, const QString &detail) {
                         if (allHealthy) {
                             alertManager.resolve(QStringLiteral("pc_process:exit"));
                             return;
                         }
                         const QString reason = detail.trimmed().isEmpty()
                                                    ? QStringLiteral("受监控进程已退出")
                                                    : detail;
                         alertManager.raiseError(hajimi::AlertSource::PcProcess,
                                                 QStringLiteral("受监控进程已退出"), reason,
                                                 QStringLiteral("pc_process:exit"));
                     });

    // ---------- VpsProbeService -> AlertManager ----------
    QObject::connect(&vpsProbe, &hajimi::VpsProbeService::vpsAlertTriggered, &alertManager,
                     [&alertManager](hajimi::AlertSeverity severity, const QString &title,
                                     const QString &detail, const QString &dedupKey) {
                         alertManager.raise(severity, hajimi::AlertSource::Vps, title, detail, dedupKey);
                     });

    // ---------- QuotaService -> AlertManager ----------
    QObject::connect(&quotaService, &hajimi::QuotaService::quotaAlertTriggered, &alertManager,
                     [&alertManager](hajimi::AlertSeverity severity, const QString &title,
                                     const QString &detail, const QString &dedupKey) {
                         alertManager.raise(severity, hajimi::AlertSource::Quota, title, detail, dedupKey);
                     });
    QObject::connect(&burnMonitor, &hajimi::QuotaBurnMonitor::burnAlertTriggered, &alertManager,
                     [&alertManager](hajimi::AlertSeverity severity, const QString &title,
                                     const QString &detail, const QString &dedupKey) {
                         alertManager.raise(severity, hajimi::AlertSource::Quota, title, detail, dedupKey);
                     });
    QObject::connect(&quotaService, &hajimi::QuotaService::quotaBurnPulseChanged, &linkServer,
                     [&linkServer](bool warning, bool critical) {
                         linkServer.setExternalQuotaBurnState(warning, critical);
                     });

    // ---------- Hook 隐私护盾 -> 主窗口 ----------
    QObject::connect(&hookManager, &hajimi::HookManager::privacyShieldRequested, &app,
                     [&config, &mainWindow, &wakeMainWindow](bool enabled) {
                         config.setPrivacyShieldEnabled(enabled);
                         if (enabled) {
                             mainWindow.collapseSensitiveViews();
                         }
                         wakeMainWindow();
                     });

    QObject::connect(&alertPopup, &hajimi::AlertPopupWindow::showHistoryRequested, &app, showAlertCenter);
    QObject::connect(linkModulePtr, &hajimi::LinkOverviewModule::alertCenterRequested, &app, showAlertCenter);
    QObject::connect(&mainWindow, &hajimi::MainWindow::minimizedToTray, &alertPopup, [&alertPopup]() {
        // 最小化到托盘时收起卡片，但记录仍保持活跃，恢复窗口后会重新弹出。
        alertPopup.hide();
    });

    QObject::connect(&instanceServer, &QLocalServer::newConnection, &app, [&]() {
        while (QLocalSocket *s = instanceServer.nextPendingConnection()) {
            s->close();
            s->deleteLater();
        }
        wakeMainWindow();
    });

    QObject::connect(&linkServer, &hajimi::LinkServer::clientCountChanged, &app, [&](int count) {
        registry.notifyClientCountChanged(count);
        tray.updateConnectionStatus(count, activePort, linkServer.isRunning());
    });
    QObject::connect(&linkServer, &hajimi::LinkServer::moduleEventReceived, &app,
                     [&](const QString &mod, const QString &act, const QJsonObject &pl) {
                         registry.dispatchModuleEvent(mod, act, pl);
                     });

    QObject::connect(&mainWindow, &hajimi::MainWindow::minimizedToTray, &tray,
                     &hajimi::TrayController::showMinimizedHintOnce);
    QObject::connect(&tray, &hajimi::TrayController::showMainWindowRequested, &app, wakeMainWindow);
    QObject::connect(&tray, &hajimi::TrayController::showPairingQrRequested, &app, [&]() {
        mainWindow.selectModuleById(QStringLiteral("link_overview"));
        linkModulePtr->refreshPairingQr();
        linkModulePtr->revealPairingCredentials();
        wakeMainWindow();
    });
    QObject::connect(&tray, &hajimi::TrayController::reconnectBroadcastRequested, &app, [&]() {
        linkModulePtr->triggerLanRebroadcast();
    });
    QObject::connect(&tray, &hajimi::TrayController::themeModeRequested, &app, [&](hajimi::ThemeMode mode) {
        config.setThemeMode(mode);
        tray.updateThemeSelection(mode);
    });
    QObject::connect(&config, &hajimi::AppConfig::themeModeChanged, &tray,
                     &hajimi::TrayController::updateThemeSelection);
    QObject::connect(&tray, &hajimi::TrayController::quitRequested, &app, [&]() {
        controls.goingOffline("exit");
        discovery.stop();
        linkServer.stop();
        mainWindow.setAllowDirectQuit(true);
        mainWindow.close();
        app.quit();
    });

    // 仅显式 `--minimized`（开机自启注册表写入的参数）才静默进托盘；
    // 用户手动双击运行时无论配置里的「开机静默」如何，都必须显示主窗口。
    const bool launchedByAutostart = hasFlag(args, QStringLiteral("--minimized"));
    if (launchedByAutostart) {
        tray.showMinimizedHintOnce();
    } else {
        wakeMainWindow();
    }

    // 启动时若仍有未确认告警（例如上次进程退出未处理），立即常驻悬浮提醒。
    const int pendingAlerts = alertManager.activeCount();
    if (pendingAlerts > 0) {
        alertPopup.present(alertManager.activeRecords().first().id);
    }

    const int exitCode = app.exec();
    alertPopup.hide();
    return exitCode;
}
