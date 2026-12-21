#include "ui/StatusPageCard.h"
#include <QDir>
#include "modules/LinkOverviewModule.h"
#include <QMessageBox>
#include <QCheckBox>

#include "core/LanAddressResolver.h"
#include "core/PrivacyMask.h"
#include "core/SystemMonitor.h"
#include "ui/Md3Widgets.h"
#include "ui/QrCodeWidget.h"

#include <QApplication>
#include <QCheckBox>
#include <QClipboard>
#include <QDateTime>
#include <QDialog>
#include <QHBoxLayout>
#include <QHeaderView>
#include <QLineEdit>
#include <QListWidget>
#include <QMessageBox>
#include <QPushButton>
#include <QScrollArea>
#include <QStyle>
#include <QTableWidget>
#include <QVBoxLayout>

namespace hajimi {

namespace {

constexpr int kRevealSeconds = 60;
constexpr int kIpRevealSeconds = 8;

QLabel *metricCaption(const QString &text, QWidget *parent) {
    auto *lbl = new QLabel(text, parent);
    lbl->setProperty("role", "caption");
    return lbl;
}

void applyCapsuleTone(QProgressBar *bar, double percent) {
    if (!bar) {
        return;
    }
    bar->setProperty("tone", percent >= 90 ? QStringLiteral("danger")
                             : percent >= 75 ? QStringLiteral("warn")
                                             : QStringLiteral("accent"));
    bar->style()->unpolish(bar);
    bar->style()->polish(bar);
}

void clearLayout(QLayout *layout) {
    while (QLayoutItem *item = layout->takeAt(0)) {
        if (QWidget *w = item->widget()) {
            w->deleteLater();
        }
        delete item;
    }
}

}  // namespace

LinkOverviewModule::LinkOverviewModule(AppConfig *config,
                                       CertificateManager *certManager,
                                       PairingManager *pairingManager,
                                       LanDiscoveryService *discovery,
                                       LinkServer *server,
                                       QObject *parent)
    : QObject(parent),
      m_config(config),
      m_certManager(certManager),
      m_pairingManager(pairingManager),
      m_discovery(discovery),
      m_server(server) {}

void LinkOverviewModule::setAlertManager(AlertManager *manager) {
    if (m_alertManager == manager) {
        return;
    }
    if (m_alertManager) {
        disconnect(m_alertManager, nullptr, this, nullptr);
    }
    m_alertManager = manager;
    if (m_alertManager) {
        connect(m_alertManager, &AlertManager::recordsChanged, this, &LinkOverviewModule::updateAlertSummary);
    }
    updateAlertSummary();
}

void LinkOverviewModule::setHookManager(HookManager *manager) {
    if (m_hookManager == manager) {
        return;
    }
    if (m_hookManager) {
        disconnect(m_hookManager, nullptr, this, nullptr);
    }
    m_hookManager = manager;
    if (m_hookManager) {
        connect(m_hookManager, &HookManager::hookEventRecorded, this, [this](const HookEventRecord &) {
            rebuildHookEventListUi();
            updateHookStatusBadge();
        });
        connect(m_hookManager, &HookManager::pulseFlagsChanged, this,
                [this](bool, bool, bool) { updateHookStatusBadge(); });
        connect(m_hookManager, &HookManager::hookActionExecuted, this,
                [this](const QString &action, bool success, const QString &message) {
                    if (action == QLatin1String("ack_event")) {
                        rebuildHookEventListUi();
                        updateHookStatusBadge();
                        showHookHint(success ? message : QStringLiteral("全部确认失败：%1").arg(message));
                    }
                });
    }
    rebuildHookEventListUi();
    updateHookStatusBadge();
}

QWidget *LinkOverviewModule::createPanel(QWidget *parent) {
    auto *scroll = new QScrollArea(parent);
    scroll->setWidgetResizable(true);
    scroll->setHorizontalScrollBarPolicy(Qt::ScrollBarAlwaysOff);

    auto *container = new QWidget(scroll);
    auto *rootLayout = new QVBoxLayout(container);
    rootLayout->setContentsMargins(26, 22, 26, 26);
    rootLayout->setSpacing(16);

    // ---------- Header ----------
    auto *headerRow = new QHBoxLayout();
    auto *headerCol = new QVBoxLayout();
    headerCol->setSpacing(3);
    headerCol->addWidget(Md3::title(QStringLiteral("设备互联"), container));
    headerRow->addLayout(headerCol, 1);
    m_connectionBadge = Md3::badge(QStringLiteral("未连接"), QStringLiteral("accent"), container);
    headerRow->addWidget(m_connectionBadge, 0, Qt::AlignTop);
    rootLayout->addLayout(headerRow);

    // ---------- 1. Hero card ----------
    auto *heroCard = Md3::card(container);
    auto *heroLayout = new QVBoxLayout(heroCard);
    heroLayout->setContentsMargins(22, 18, 22, 18);
    heroLayout->setSpacing(14);

    auto *heroTop = new QHBoxLayout();
    heroTop->setSpacing(12);
    auto *heroTextCol = new QVBoxLayout();
    heroTextCol->setSpacing(5);
    m_statusHeadline = Md3::section(QStringLiteral("等待手机配对"), heroCard);
    m_statusDetail = Md3::label(QString(), QStringLiteral("muted"), heroCard);
    heroTextCol->addWidget(m_statusHeadline);
    heroTextCol->addWidget(m_statusDetail);

    auto *countRow = new QHBoxLayout();
    countRow->setSpacing(8);
    m_lanBadge = Md3::badge(QStringLiteral("LAN --"), QStringLiteral("warn"), heroCard);
    m_lanEyeBtn = Md3::textButton(QStringLiteral("显示"), heroCard);
    m_lanEyeBtn->setToolTip(QStringLiteral("临时显示真实局域网 IP（数秒后自动重新遮蔽）"));
    m_securityBadge = Md3::badge(QStringLiteral("加密连接"), QStringLiteral("online"), heroCard);
    countRow->addWidget(m_lanBadge);
    countRow->addWidget(m_lanEyeBtn);
    countRow->addWidget(m_securityBadge);
    countRow->addStretch(1);
    heroTextCol->addLayout(countRow);
    heroTop->addLayout(heroTextCol, 1);

    auto *rebroadcastBtn = Md3::tonalButton(QStringLiteral("让手机发现电脑"), heroCard);
    connect(rebroadcastBtn, &QPushButton::clicked, this, &LinkOverviewModule::triggerLanRebroadcast);
    heroTop->addWidget(rebroadcastBtn, 0, Qt::AlignTop);
    heroLayout->addLayout(heroTop);

    auto *metricsRow = new QHBoxLayout();
    metricsRow->setSpacing(20);
    auto buildBarCol = [&](const QString &titleText, QLabel *&valLabel, QProgressBar *&bar) {
        auto *col = new QVBoxLayout();
        col->setSpacing(6);
        auto *hdr = new QHBoxLayout();
        auto *lbl = new QLabel(titleText, heroCard);
        lbl->setProperty("role", "caption");
        valLabel = Md3::mono(QStringLiteral("0.0%"), heroCard);
        hdr->addWidget(lbl);
        hdr->addStretch();
        hdr->addWidget(valLabel);
        bar = Md3::progressBar(QStringLiteral("accent"), heroCard);
        col->addLayout(hdr);
        col->addWidget(bar);
        metricsRow->addLayout(col, 1);
    };
    buildBarCol(QStringLiteral("CPU 占用"), m_cpuValueLabel, m_cpuBar);
    buildBarCol(QStringLiteral("内存占用"), m_memValueLabel, m_memBar);
    buildBarCol(QStringLiteral("系统盘"), m_diskValueLabel, m_diskBar);

    auto *uptimeCol = new QVBoxLayout();
    uptimeCol->setSpacing(6);
    uptimeCol->addWidget(metricCaption(QStringLiteral("系统运行时间"), heroCard));
    m_uptimeLabel = Md3::mono(QStringLiteral("--"), heroCard);
    uptimeCol->addWidget(m_uptimeLabel);
    uptimeCol->addStretch(1);
    metricsRow->addLayout(uptimeCol, 0);
    heroLayout->addLayout(metricsRow);
    rootLayout->addWidget(heroCard);

    m_services = new StatusPageCard(QDir(m_config->configDir()).filePath(QStringLiteral("status-page.txt")), container);
    rootLayout->addWidget(m_services);

    // ---------- 1.5 无人值守任务流（Hook 实时监控卡片） ----------
    auto *hookCard = Md3::card(container);
    auto *hookLayout = new QVBoxLayout(hookCard);
    hookLayout->setContentsMargins(22, 18, 22, 18);
    hookLayout->setSpacing(11);

    auto *hookHead = new QHBoxLayout();
    hookHead->setSpacing(10);
    auto *hookTitleCol = new QHBoxLayout();
    hookTitleCol->setSpacing(5);
    hookTitleCol->addWidget(Md3::section(QStringLiteral("电脑任务"), hookCard));
    m_hookStatsBadge = Md3::badge(QStringLiteral("0 项运行中  ·  0 项待处理"), QStringLiteral("online"), hookCard);
    hookTitleCol->addWidget(m_hookStatsBadge);
    hookTitleCol->addStretch();
    hookHead->addLayout(hookTitleCol, 1);

    auto *resetBtn = Md3::textButton(QStringLiteral("全部确认"), hookCard);
    resetBtn->setToolTip(QStringLiteral("确认所有运行中和待处理的任务"));
    connect(resetBtn, &QPushButton::clicked, this, &LinkOverviewModule::resetHookPulse);
    auto *copyCmdBtn = Md3::textButton(QStringLiteral("复制接入命令"), hookCard);
    copyCmdBtn->setToolTip(QStringLiteral("复制脱敏的 hajimi-hook.ps1 示例命令（不含任何 Token）"));
    connect(copyCmdBtn, &QPushButton::clicked, this, &LinkOverviewModule::copyHookCommand);
    auto *testHookBtn = Md3::textButton(QStringLiteral("测试事件"), hookCard);
    testHookBtn->setToolTip(QStringLiteral("通过 HookManager 注入一条本地 completed 示例事件"));
    connect(testHookBtn, &QPushButton::clicked, this, &LinkOverviewModule::sendLocalTestHookEvent);
    hookHead->addWidget(resetBtn);
    hookHead->addWidget(copyCmdBtn);
    hookHead->addWidget(testHookBtn);
    hookLayout->addLayout(hookHead);
    auto *usageRow = new QHBoxLayout;
    m_usageSummary = Md3::label({}, "muted", hookCard);
    m_usageSummary->setWordWrap(true);
    m_usageSummary->setToolTip("按每个任务最后一次上报的本地日期归属，保留近七天最多 2048 项。费用为上报估值。");
    usageRow->addWidget(m_usageSummary, 1);
    auto *range = Md3::textButton("近七天", hookCard);
    range->setCheckable(true);
    connect(range, &QPushButton::toggled, this, [this, range](bool week) {
        m_usageDays = week ? 7 : 1;
        range->setText(week ? "看今天" : "近七天");
        rebuildHookEventListUi();
    });
    usageRow->addWidget(range);
    hookLayout->addLayout(usageRow);
    connect(m_config, &AppConfig::privacyShieldChanged, this, [this] { rebuildHookEventListUi(); });

    m_hookHintLabel = Md3::label(QString(), QStringLiteral("caption"), hookCard);
    m_hookHintLabel->setWordWrap(true);
    m_hookHintLabel->hide();
    hookLayout->addWidget(m_hookHintLabel);

    m_hookListLayout = new QVBoxLayout();
    m_hookListLayout->setSpacing(6);
    hookLayout->addLayout(m_hookListLayout);
    rootLayout->addWidget(hookCard);

    // ---------- 2. Pairing (folded by default) + watched processes ----------
    auto *midRow = new QHBoxLayout();
    midRow->setSpacing(16);

    auto *pairCard = Md3::card(container);
    auto *pairLayout = new QVBoxLayout(pairCard);
    pairLayout->setContentsMargins(22, 20, 22, 20);
    pairLayout->setSpacing(11);
    pairLayout->addWidget(Md3::section(QStringLiteral("配对手机"), pairCard));

    // --- Hidden (default) state ---
    m_pairingHiddenBox = new QWidget(pairCard);
    auto *hiddenLayout = new QVBoxLayout(m_pairingHiddenBox);
    hiddenLayout->setContentsMargins(0, 0, 0, 0);
    hiddenLayout->setSpacing(11);

    auto *shieldFrame = Md3::inset(m_pairingHiddenBox);
    auto *shieldRow = new QHBoxLayout(shieldFrame);
    shieldRow->setContentsMargins(16, 14, 16, 14);
    shieldRow->setSpacing(14);
    auto *shieldIcon = new QLabel(shieldFrame);
    shieldIcon->setPixmap(Md3::lineIcon(QStringLiteral("shield"), QColor(0x1A, 0x73, 0xE8), 34).pixmap(34, 34));
    shieldIcon->setFixedSize(38, 38);
    auto *shieldTextCol = new QVBoxLayout();
    shieldTextCol->setSpacing(3);
    auto *shieldTitle = Md3::label(QStringLiteral("配对码已隐藏"), QStringLiteral("section"), shieldFrame);
    auto *shieldBody = Md3::label(
        QStringLiteral("显示后 60 秒自动收起，请勿分享截图。"),
        QStringLiteral("muted"), shieldFrame);
    shieldTextCol->addWidget(shieldTitle);
    shieldTextCol->addWidget(shieldBody);
    shieldRow->addWidget(shieldIcon, 0, Qt::AlignTop);
    shieldRow->addLayout(shieldTextCol, 1);
    hiddenLayout->addWidget(shieldFrame);

    m_fpSummaryLabel = Md3::label(QString(), QStringLiteral("caption"), m_pairingHiddenBox);
    m_fpSummaryLabel->setWordWrap(true);
    hiddenLayout->addWidget(m_fpSummaryLabel);

    auto *hiddenBtnRow = new QHBoxLayout();
    hiddenBtnRow->setSpacing(9);
    m_showPairingBtn = Md3::filledButton(QStringLiteral("显示二维码"), m_pairingHiddenBox);
    connect(m_showPairingBtn, &QPushButton::clicked, this, &LinkOverviewModule::revealPairingCredentials);
    auto *refreshBtn = Md3::tonalButton(QStringLiteral("刷新凭证"), m_pairingHiddenBox);
    connect(refreshBtn, &QPushButton::clicked, this, [this]() {
        refreshPairingQr();
        if (m_pairingRevealed) {
            startRevealCountdown();
        }
    });
    hiddenBtnRow->addWidget(m_showPairingBtn);
    hiddenBtnRow->addWidget(refreshBtn);
    hiddenBtnRow->addStretch();
    hiddenLayout->addLayout(hiddenBtnRow);
    pairLayout->addWidget(m_pairingHiddenBox);

    // --- Revealed state (QR + PIN + copy URI + countdown) ---
    m_pairingRevealBox = new QWidget(pairCard);
    auto *revealLayout = new QVBoxLayout(m_pairingRevealBox);
    revealLayout->setContentsMargins(0, 0, 0, 0);
    revealLayout->setSpacing(10);

    auto *qrRow = new QHBoxLayout();
    qrRow->setSpacing(16);
    m_qrWidget = new QrCodeWidget(m_pairingRevealBox);
    qrRow->addWidget(m_qrWidget, 0, Qt::AlignTop);

    auto *pinCol = new QVBoxLayout();
    pinCol->setSpacing(7);
    pinCol->addWidget(Md3::label(QStringLiteral("备选 6 位配对码"), QStringLiteral("caption"), m_pairingRevealBox));
    m_pinLabel = new QLabel(QStringLiteral("------"), m_pairingRevealBox);
    m_pinLabel->setProperty("role", "pin");
    m_revealCountdownLabel = Md3::label(QStringLiteral("60 秒后自动重新遮蔽"), QStringLiteral("muted"),
                                        m_pairingRevealBox);
    m_ttlLabel = Md3::label(QStringLiteral("一次性令牌计算中"), QStringLiteral("muted"), m_pairingRevealBox);
    m_hostsLabel = Md3::label(QString(), QStringLiteral("monoMuted"), m_pairingRevealBox);
    m_hostsLabel->setWordWrap(true);
    pinCol->addWidget(m_pinLabel);
    pinCol->addWidget(m_revealCountdownLabel);
    pinCol->addWidget(m_ttlLabel);
    pinCol->addSpacing(2);
    pinCol->addWidget(m_hostsLabel);
    pinCol->addStretch();
    qrRow->addLayout(pinCol, 1);
    revealLayout->addLayout(qrRow);

    auto *revealBtnRow = new QHBoxLayout();
    revealBtnRow->setSpacing(9);
    m_copyUriBtn = Md3::tonalButton(QStringLiteral("复制配对 URI"), m_pairingRevealBox);
    connect(m_copyUriBtn, &QPushButton::clicked, this, [this]() {
        if (QApplication::clipboard()) {
            QApplication::clipboard()->setText(m_pairingManager->currentBundle().qrUri);
        }
    });
    m_hidePairingBtn = Md3::filledButton(QStringLiteral("立即隐藏"), m_pairingRevealBox);
    connect(m_hidePairingBtn, &QPushButton::clicked, this, [this]() { hidePairingCredentialsImmediately(); });
    revealBtnRow->addWidget(m_copyUriBtn);
    revealBtnRow->addWidget(m_hidePairingBtn);
    revealBtnRow->addStretch();
    revealLayout->addLayout(revealBtnRow);
    pairLayout->addWidget(m_pairingRevealBox);
    pairLayout->addStretch();
    midRow->addWidget(pairCard, 5);

    // --- Watched processes ---
    auto *procCard = Md3::card(container);
    auto *procLayout = new QVBoxLayout(procCard);
    procLayout->setContentsMargins(22, 20, 22, 20);
    procLayout->setSpacing(11);
    procLayout->addWidget(Md3::section(QStringLiteral("进程监控"), procCard));
    procLayout->addWidget(Md3::label(QStringLiteral("选中的进程退出时，手机会收到提醒。"),
                                      QStringLiteral("muted"), procCard));

    m_procInput = new QLineEdit(procCard);
    m_procInput->setPlaceholderText(QStringLiteral("手动输入进程名，例如 Code.exe"));
    auto *addProcBtn = Md3::tonalButton(QStringLiteral("添加"), procCard);
    auto addProcAction = [this]() {
        const QString name = m_procInput->text().trimmed();
        if (name.isEmpty()) return;
        QStringList next = m_config->data().watchedProcesses;
        if (!next.contains(name, Qt::CaseInsensitive)) {
            next.append(name);
            m_config->setWatchedProcesses(next);
        }
        m_procInput->clear();
    };
    connect(addProcBtn, &QPushButton::clicked, this, addProcAction);
    connect(m_procInput, &QLineEdit::returnPressed, this, addProcAction);

    auto *inputRow = new QHBoxLayout();
    inputRow->setSpacing(8);
    inputRow->addWidget(m_procInput, 1);
    inputRow->addWidget(addProcBtn);
    procLayout->addLayout(inputRow);

    auto *pickBtn = Md3::filledButton(QStringLiteral("从运行中进程选择"), procCard);
    connect(pickBtn, &QPushButton::clicked, this, &LinkOverviewModule::openProcessPicker);
    procLayout->addWidget(pickBtn);

    m_procListLayout = new QVBoxLayout();
    m_procListLayout->setSpacing(6);
    procLayout->addLayout(m_procListLayout);
    procLayout->addStretch();
    midRow->addWidget(procCard, 4);

    rootLayout->addLayout(midRow);

    // ---------- 3. Bottom dual summary ----------
    auto *bottomRow = new QHBoxLayout();
    bottomRow->setSpacing(16);

    auto *secCard = Md3::card(container);
    auto *secLayout = new QVBoxLayout(secCard);
    secLayout->setContentsMargins(22, 18, 22, 18);
    secLayout->setSpacing(10);
    auto *secTop = new QHBoxLayout();
    auto *secCol = new QVBoxLayout();
    secCol->setSpacing(3);
    secCol->addWidget(Md3::section(QStringLiteral("已配对设备"), secCard));
    m_pairedSummaryLabel = Md3::label(QString(), QStringLiteral("muted"), secCard);
    secCol->addWidget(m_pairedSummaryLabel);
    secTop->addLayout(secCol, 1);

    auto *revokeBtn = Md3::dangerButton(QStringLiteral("撤销全部密钥"), secCard);
    connect(revokeBtn, &QPushButton::clicked, this, [this]() {
        if (m_config->data().pairedClients.isEmpty()) return;
        const auto reply = QMessageBox::question(
            m_panel,
            QStringLiteral("撤销全部配对密钥"),
            QStringLiteral("确认撤销所有已授权手机的共享密钥并断开当前连接？撤销后需重新扫码配对。"),
            QMessageBox::Yes | QMessageBox::No,
            QMessageBox::No);
        if (reply == QMessageBox::Yes) {
            m_config->revokeAllPairedClients();
            m_server->disconnectAllClients(4401);
            refreshPairingQr();
            rebuildPairedClientsUi();
        }
    });
    secTop->addWidget(revokeBtn, 0, Qt::AlignTop);
    secLayout->addLayout(secTop);

    m_clientListLayout = new QVBoxLayout();
    m_clientListLayout->setSpacing(6);
    secLayout->addLayout(m_clientListLayout);
    bottomRow->addWidget(secCard, 1);

    auto *alertCard = Md3::card(container);
    auto *alertLayout = new QVBoxLayout(alertCard);
    alertLayout->setContentsMargins(22, 18, 22, 18);
    alertLayout->setSpacing(9);
    auto *alertHead = new QHBoxLayout();
    alertHead->addWidget(Md3::section(QStringLiteral("最近告警"), alertCard), 1);
    m_alertCountBadge = Md3::badge(QStringLiteral("0 条"), QStringLiteral("online"), alertCard);
    alertHead->addWidget(m_alertCountBadge, 0, Qt::AlignTop);
    alertLayout->addLayout(alertHead);
    m_alertSummaryLabel = Md3::label(QStringLiteral("暂未记录到异常。"), QStringLiteral("muted"), alertCard);
    m_alertSummaryLabel->setWordWrap(true);
    alertLayout->addWidget(m_alertSummaryLabel);
    auto *alertBtn = Md3::tonalButton(QStringLiteral("查看记录"), alertCard);
    connect(alertBtn, &QPushButton::clicked, this, [this]() { emit alertCenterRequested(); });
    alertLayout->addWidget(alertBtn, 0, Qt::AlignLeft);
    alertLayout->addStretch();
    bottomRow->addWidget(alertCard, 1);

    rootLayout->addLayout(bottomRow);
    rootLayout->addStretch();
    scroll->setWidget(container);
    m_panel = scroll;

    connect(m_pairingManager, &PairingManager::bundleUpdated, this, &LinkOverviewModule::updateBundleUi);
    connect(m_server, &LinkServer::telemetryUpdated, this, &LinkOverviewModule::updateTelemetryUi);
    connect(m_config, &AppConfig::pairedClientsChanged, this, &LinkOverviewModule::rebuildPairedClientsUi);
    connect(m_config, &AppConfig::privacyShieldChanged, this, [this](bool) { updatePrivacyDependentTexts(); });

    m_ttlTimer = new QTimer(this);
    m_ttlTimer->setInterval(1000);
    connect(m_ttlTimer, &QTimer::timeout, this, &LinkOverviewModule::updateTtlCountdown);
    m_ttlTimer->start();

    m_revealTimer = new QTimer(this);
    m_revealTimer->setInterval(1000);
    connect(m_revealTimer, &QTimer::timeout, this, [this]() {
        if (--m_revealSecondsLeft <= 0) {
            hidePairingCredentialsImmediately();
            return;
        }
        if (m_revealCountdownLabel) {
            m_revealCountdownLabel->setText(QStringLiteral("%1 秒后自动重新遮蔽").arg(m_revealSecondsLeft));
        }
    });

    m_ipRevealTimer = new QTimer(this);
    m_ipRevealTimer->setSingleShot(true);
    m_hookHintTimer = new QTimer(this);
    m_hookHintTimer->setSingleShot(true);
    m_hookHintTimer->setInterval(4000);
    connect(m_hookHintTimer, &QTimer::timeout, this, [this]() {
        if (m_hookHintLabel) {
            m_hookHintLabel->hide();
        }
    });

    m_ipRevealTimer->setInterval(kIpRevealSeconds * 1000);
    connect(m_ipRevealTimer, &QTimer::timeout, this, [this]() {
        m_lanIpTemporarilyShown = false;
        if (m_lanEyeBtn) m_lanEyeBtn->setText(QStringLiteral("显示"));
        updateBundleUi(m_pairingManager->currentBundle());
    });
    connect(m_lanEyeBtn, &QPushButton::clicked, this, [this]() {
        m_lanIpTemporarilyShown = !m_lanIpTemporarilyShown;
        m_lanEyeBtn->setText(m_lanIpTemporarilyShown ? QStringLiteral("隐藏") : QStringLiteral("显示"));
        updateBundleUi(m_pairingManager->currentBundle());
        if (m_lanIpTemporarilyShown) {
            m_ipRevealTimer->start();
        } else {
            m_ipRevealTimer->stop();
        }
    });

    hidePairingCredentialsImmediately();
    updateBundleUi(m_pairingManager->currentBundle());
    updateTelemetryUi(m_server->latestSnapshot());
    onClientCountChanged(m_server->connectedClientCount());
    rebuildPairedClientsUi();
    updateAlertSummary();
    updatePrivacyDependentTexts();
    rebuildHookEventListUi();
    updateHookStatusBadge();
    return scroll;
}

void LinkOverviewModule::onClientCountChanged(int connectedClients) {
    if (!m_statusHeadline || !m_statusDetail) return;
    if (!m_server->isRunning()) {
        m_statusHeadline->setText(QStringLiteral("本地服务启动失败"));
        m_statusDetail->setText(m_server->lastError());
        Md3::setBadgeTone(m_connectionBadge, QStringLiteral("offline"), QStringLiteral("服务异常"));
        return;
    }
    m_securityBadge->setVisible(connectedClients > 0);
    if (connectedClients > 0) {
        m_statusHeadline->setText(QStringLiteral("已连接 %1 台手机").arg(connectedClients));
        Md3::setBadgeTone(m_connectionBadge, QStringLiteral("online"),
                          QStringLiteral("在线 %1 台").arg(connectedClients));
    } else {
        m_statusHeadline->setText(QStringLiteral("等待手机连接"));
        Md3::setBadgeTone(m_connectionBadge, QStringLiteral("accent"), QStringLiteral("未连接"));
    }
    const quint16 port = m_server->listeningPort();
    const quint16 preferred = m_server->preferredPort();
    const auto suffix = (preferred && port != preferred)
        ? QStringLiteral(" · %1 被占用，已切换至 %2").arg(preferred).arg(port)
        : QStringLiteral(" · 端口 %1").arg(port);
    m_statusDetail->setText(m_config->data().deviceName + suffix);
}

void LinkOverviewModule::refreshPairingQr() {
    m_pairingManager->rotatePairingBundle(
        m_config->data().deviceName,
        m_server->isRunning() ? m_server->listeningPort() : m_config->data().port,
        m_certManager->sha256Fingerprint());
}

void LinkOverviewModule::triggerLanRebroadcast() {
    m_discovery->broadcastAnnounceNow();
    m_server->broadcastStatusNow();
}

void LinkOverviewModule::revealPairingCredentials() {
    if (!m_pairingRevealBox) {
        return;
    }
    m_pairingRevealed = true;
    m_pairingHiddenBox->setVisible(false);
    m_pairingRevealBox->setVisible(true);
    updateBundleUi(m_pairingManager->currentBundle());
    startRevealCountdown();
}

void LinkOverviewModule::startRevealCountdown() {
    m_revealSecondsLeft = kRevealSeconds;
    if (m_revealCountdownLabel) {
        m_revealCountdownLabel->setText(QStringLiteral("%1 秒后自动重新遮蔽").arg(m_revealSecondsLeft));
    }
    if (m_revealTimer) {
        m_revealTimer->start();
    }
}

void LinkOverviewModule::hidePairingCredentialsImmediately() {
    m_pairingRevealed = false;
    if (m_revealTimer) {
        m_revealTimer->stop();
    }
    if (m_pairingHiddenBox) {
        m_pairingHiddenBox->setVisible(true);
    }
    if (m_pairingRevealBox) {
        m_pairingRevealBox->setVisible(false);
    }
    if (m_qrWidget) {
        m_qrWidget->setPayloadText(QString());
    }
    if (m_pinLabel) {
        m_pinLabel->setText(QStringLiteral("------"));
    }
}

void LinkOverviewModule::collapseSensitiveDisplays() {
    if (m_services) m_services->collapse();
    hidePairingCredentialsImmediately();
    m_lanIpTemporarilyShown = false;
    if (m_ipRevealTimer) {
        m_ipRevealTimer->stop();
    }
    if (m_lanEyeBtn) {
        m_lanEyeBtn->setText(QStringLiteral("显示"));
    }
    if (m_lanBadge && !m_lastRealIp.isEmpty()) {
        const bool shield = m_config->data().privacyShieldEnabled;
        Md3::setBadgeTone(m_lanBadge, QStringLiteral("online"),
                          shield ? QStringLiteral("LAN %1").arg(maskIpAddress(m_lastRealIp))
                                 : QStringLiteral("LAN %1").arg(m_lastRealIp));
    }
}

void LinkOverviewModule::updateBundleUi(const PairingBundle &bundle) {
    if (!m_lanBadge) {
        return;
    }
    const QString primary = LanAddressResolver::primaryLanHost(bundle.hosts);
    m_lastRealIp = primary;

    if (m_qrWidget && m_pairingRevealed) {
        m_qrWidget->setPayloadText(bundle.qrUri);
    }
    if (m_pinLabel) {
        if (m_pairingRevealed) {
            const QString pin = bundle.sixDigitCode;
            m_pinLabel->setText(pin.size() == 6 ? (pin.left(3) + QLatin1Char(' ') + pin.mid(3)) : pin);
        } else {
            m_pinLabel->setText(QStringLiteral("------"));
        }
    }
    if (m_hostsLabel) {
        const bool shield = m_config->data().privacyShieldEnabled && !m_lanIpTemporarilyShown;
        QStringList shownHosts;
        for (const QString &host : bundle.hosts) {
            shownHosts.append(shield ? maskIpAddress(host) : host);
        }
        m_hostsLabel->setText(QStringLiteral("首选地址 %1\n全部候选 %2\n端口 %3")
                                  .arg(shield ? maskIpAddress(primary) : primary,
                                       shownHosts.join(QStringLiteral("  ")))
                                  .arg(m_server->listeningPort()));
    }

    const bool realLan = primary != QStringLiteral("127.0.0.1");
    const bool shield = m_config->data().privacyShieldEnabled && !m_lanIpTemporarilyShown;
    const QString shownIp = shield ? maskIpAddress(primary) : primary;
    Md3::setBadgeTone(m_lanBadge, realLan ? QStringLiteral("online") : QStringLiteral("warn"),
                      realLan ? QStringLiteral("LAN %1").arg(shownIp) : QStringLiteral("仅本机回环"));
    if (m_lanEyeBtn) {
        m_lanEyeBtn->setVisible(m_config->data().privacyShieldEnabled && realLan);
    }

    const QString fp = m_certManager->sha256Fingerprint();
    if (m_fpSummaryLabel) {
        const bool fpShield = m_config->data().privacyShieldEnabled;
        m_fpSummaryLabel->setText(
            QStringLiteral("证书指纹  %1")
                .arg(fpShield ? maskFingerprint(fp, 6) : fp.left(12) + QStringLiteral("…") + fp.right(6)));
    }
    updateTtlCountdown();
}

void LinkOverviewModule::updatePrivacyDependentTexts() {
    updateBundleUi(m_pairingManager->currentBundle());
    updateTelemetryUi(m_server->latestSnapshot());
    rebuildPairedClientsUi();
    updateAlertSummary();
    rebuildHookEventListUi();
    updateHookStatusBadge();
}

void LinkOverviewModule::updateTtlCountdown() {
    if (!m_ttlLabel) return;
    if (!m_pairingRevealed) {
        return;
    }
    const int rem = m_pairingManager->secondsRemaining();
    if (rem <= 0 || m_pairingManager->isExpired()) {
        refreshPairingQr();
        return;
    }
    m_ttlLabel->setText(QStringLiteral("一次性令牌剩余 %1:%2")
                            .arg(rem / 60, 2, 10, QLatin1Char('0'))
                            .arg(rem % 60, 2, 10, QLatin1Char('0')));
}

void LinkOverviewModule::updateTelemetryUi(const SystemTelemetrySnapshot &snap) {
    if (!m_cpuValueLabel || !m_memValueLabel) return;
    m_cpuValueLabel->setText(QStringLiteral("%1%").arg(snap.cpuPercent, 0, 'f', 1));
    m_memValueLabel->setText(QStringLiteral("%1%").arg(snap.memoryPercent, 0, 'f', 1));
    if (m_diskValueLabel) {
        m_diskValueLabel->setText(QStringLiteral("%1%").arg(snap.diskPercent, 0, 'f', 1));
    }
    m_cpuBar->setValue(qBound(0, static_cast<int>(snap.cpuPercent + 0.5), 100));
    m_memBar->setValue(qBound(0, static_cast<int>(snap.memoryPercent + 0.5), 100));
    if (m_diskBar) {
        m_diskBar->setValue(qBound(0, static_cast<int>(snap.diskPercent + 0.5), 100));
    }
    applyCapsuleTone(m_cpuBar, snap.cpuPercent);
    applyCapsuleTone(m_memBar, snap.memoryPercent);
    applyCapsuleTone(m_diskBar, snap.diskPercent);

    if (m_uptimeLabel) {
        const qint64 days = snap.uptimeSec / 86400;
        const qint64 hours = (snap.uptimeSec % 86400) / 3600;
        const qint64 minutes = (snap.uptimeSec % 3600) / 60;
        m_uptimeLabel->setText(days > 0 ? QStringLiteral("%1天 %2时").arg(days).arg(hours)
                                        : QStringLiteral("%1时 %2分").arg(hours).arg(minutes));
    }
    rebuildProcessListUi(snap);
}

void LinkOverviewModule::rebuildProcessListUi(const SystemTelemetrySnapshot &snap) {
    if (!m_procListLayout) return;
    clearLayout(m_procListLayout);
    if (snap.watchedProcesses.isEmpty()) {
        m_procListLayout->addWidget(
            Md3::label(QStringLiteral("还没有选择进程"), QStringLiteral("muted")));
        return;
    }
    for (const WatchedProcessSnapshot &proc : snap.watchedProcesses) {
        auto *rowFrame = Md3::inset();
        auto *row = new QHBoxLayout(rowFrame);
        row->setContentsMargins(12, 6, 8, 6);
        row->setSpacing(8);

        auto *nameLbl = new QLabel(proc.name, rowFrame);
        nameLbl->setProperty("role", "mono");
        auto *stateLbl = Md3::badge(proc.alive ? QStringLiteral("运行中 %1").arg(proc.pidCount)
                                               : QStringLiteral("已退出"),
                                    proc.alive ? QStringLiteral("online") : QStringLiteral("offline"), rowFrame);
        auto *removeBtn = Md3::textButton(QStringLiteral("移除"), rowFrame);
        const QString targetName = proc.name;
        connect(removeBtn, &QPushButton::clicked, this, [this, targetName]() {
            QStringList next;
            for (const QString &p : m_config->data().watchedProcesses) {
                if (p.compare(targetName, Qt::CaseInsensitive) != 0) {
                    next.append(p);
                }
            }
            m_config->setWatchedProcesses(next);
        });
        row->addWidget(nameLbl, 1);
        row->addWidget(stateLbl);
        row->addWidget(removeBtn);
        m_procListLayout->addWidget(rowFrame);
    }
}

void LinkOverviewModule::rebuildPairedClientsUi() {
    if (!m_pairedSummaryLabel || !m_clientListLayout) return;
    clearLayout(m_clientListLayout);

    const auto &clients = m_config->data().pairedClients;
    if (clients.isEmpty()) {
        m_pairedSummaryLabel->setText(
            QStringLiteral("还没有配对手机"));
        return;
    }
    m_pairedSummaryLabel->setText(QStringLiteral("已配对 %1 台设备").arg(clients.size()));
    const bool shield = m_config->data().privacyShieldEnabled;
    for (const PairedClientRecord &rec : clients) {
        auto *rowFrame = Md3::inset();
        auto *row = new QHBoxLayout(rowFrame);
        row->setContentsMargins(12, 6, 10, 6);
        row->setSpacing(10);

        auto *nameLbl = new QLabel(rec.clientName, rowFrame);
        nameLbl->setProperty("role", "section");
        auto *timeLbl = new QLabel(
            QDateTime::fromSecsSinceEpoch(rec.pairedAtEpochSec).toString(QStringLiteral("yyyy-MM-dd hh:mm")),
            rowFrame);
        timeLbl->setProperty("role", "caption");
        auto *keyLbl = new QLabel(
            shield ? QStringLiteral("密钥 %1").arg(maskSecret(rec.sharedKey, 4))
                   : QStringLiteral("密钥 %1...").arg(rec.sharedKey.left(8)),
            rowFrame);
        keyLbl->setProperty("role", "monoMuted");

        row->addWidget(nameLbl);
        row->addWidget(keyLbl);
        row->addStretch();
        auto *share = new QCheckBox(QStringLiteral("同步配置"), rowFrame);
        share->setToolTip(QStringLiteral("允许此设备读写 API 订阅、设备节点和对应密钥。在手机哨塔设置中发起同步。"));
        share->setChecked(m_server && m_server->profileSyncAllowed(rec.id));
        share->setEnabled(m_server != nullptr);
        connect(share, &QCheckBox::clicked, this, [this, share, peer=rec.id](bool checked) {
            if (checked && QMessageBox::question(share, "允许这台手机同步配置？",
                    "这台手机将能读取和更新 API 订阅、节点地址、访问令牌和签名密钥。请仅授权自己的设备。",
                    QMessageBox::Yes | QMessageBox::No, QMessageBox::No) != QMessageBox::Yes) {
                share->setChecked(false);
                return;
            }
            if (!m_server->allowProfileSync(peer, checked)) {
                share->setChecked(!checked);
                QMessageBox::warning(share, "同步配置", "无法保存设备授权。");
            }
        });
        row->addWidget(share);
        timeLbl->setVisible(false);
        nameLbl->setToolTip(timeLbl->text());
        m_clientListLayout->addWidget(rowFrame);
    }
}

void LinkOverviewModule::updateAlertSummary() {
    if (!m_alertSummaryLabel || !m_alertCountBadge) {
        return;
    }
    if (!m_alertManager) {
        m_alertSummaryLabel->setText(QStringLiteral("告警中心尚未接入。"));
        Md3::setBadgeTone(m_alertCountBadge, QStringLiteral("online"), QStringLiteral("0 条"));
        return;
    }
    const QList<AlertRecord> records = m_alertManager->records();
    const int active = m_alertManager->activeCount();
    const int unread = m_alertManager->unreadCount();
    if (records.isEmpty()) {
        m_alertSummaryLabel->setText(QStringLiteral("暂无告警"));
        Md3::setBadgeTone(m_alertCountBadge, QStringLiteral("online"), QStringLiteral("0 条"));
        return;
    }
    const AlertRecord latest = records.first();
    QString head = QStringLiteral("最近告警：%1 | %2 | %3")
                       .arg(latest.severityLabel(), latest.title,
                            QDateTime::fromMSecsSinceEpoch(latest.timestampMs)
                                .toString(QStringLiteral("MM-dd HH:mm:ss")));
    if (active > 0) {
        head += QStringLiteral("\n当前仍有 %1 条告警待确认（未读 %2 条），点击下方按钮可查看全部本地记录。")
                    .arg(active)
                    .arg(unread);
    } else {
        head += QStringLiteral("\n当前无未确认告警，点击下方按钮可查看历史记录。");
    }
    m_alertSummaryLabel->setText(head);
    Md3::setBadgeTone(m_alertCountBadge, active > 0 ? QStringLiteral("offline") : QStringLiteral("online"),
                      active > 0 ? QStringLiteral("活跃 %1").arg(active) : QStringLiteral("共 %1 条").arg(records.size()));
}

void LinkOverviewModule::openProcessPicker() {
    QDialog dialog(m_panel);
    dialog.setWindowTitle(QStringLiteral("从运行中进程选择"));
    dialog.setMinimumSize(520, 620);

    auto *layout = new QVBoxLayout(&dialog);
    layout->setContentsMargins(22, 20, 22, 18);
    layout->setSpacing(11);

    layout->addWidget(Md3::title(QStringLiteral("勾选需要监控的进程"), &dialog));
    layout->addWidget(Md3::label(
        QStringLiteral("列表来自 Windows 当前运行中的 .exe 进程，已自动去重并按常见开发工具优先排序。"),
        QStringLiteral("muted"), &dialog));

    auto *filter = new QLineEdit(&dialog);
    filter->setPlaceholderText(QStringLiteral("输入关键字实时过滤，例如 code"));
    layout->addWidget(filter);

    auto *list = new QListWidget(&dialog);
    list->setAlternatingRowColors(false);
    const QStringList allProcs = SystemMonitor::enumerateRunningProcesses();
    const QStringList watched = m_config->data().watchedProcesses;
    for (const QString &proc : allProcs) {
        auto *item = new QListWidgetItem(proc, list);
        item->setFlags(item->flags() | Qt::ItemIsUserCheckable);
        const bool checked = watched.contains(proc, Qt::CaseInsensitive);
        item->setCheckState(checked ? Qt::Checked : Qt::Unchecked);
    }
    layout->addWidget(list, 1);

    auto *summary = Md3::label(QString(), QStringLiteral("caption"), &dialog);
    auto updateSummary = [list, summary]() {
        int checked = 0;
        for (int i = 0; i < list->count(); ++i) {
            if (list->item(i)->checkState() == Qt::Checked) ++checked;
        }
        summary->setText(QStringLiteral("已勾选 %1 个进程   |   共 %2 个运行中的可执行文件")
                             .arg(checked)
                             .arg(list->count()));
    };
    updateSummary();
    connect(list, &QListWidget::itemChanged, &dialog, [updateSummary](QListWidgetItem *) { updateSummary(); });

    connect(filter, &QLineEdit::textChanged, &dialog, [list](const QString &text) {
        const QString needle = text.trimmed();
        for (int i = 0; i < list->count(); ++i) {
            QListWidgetItem *item = list->item(i);
            item->setHidden(!needle.isEmpty() && !item->text().contains(needle, Qt::CaseInsensitive));
        }
    });

    auto *btnRow = new QHBoxLayout();
    btnRow->setSpacing(9);
    auto *checkAllBtn = Md3::textButton(QStringLiteral("全选可见项"), &dialog);
    connect(checkAllBtn, &QPushButton::clicked, &dialog, [list, filter]() {
        const QString needle = filter->text().trimmed();
        for (int i = 0; i < list->count(); ++i) {
            QListWidgetItem *item = list->item(i);
            if (needle.isEmpty() || item->text().contains(needle, Qt::CaseInsensitive)) {
                item->setCheckState(Qt::Checked);
            }
        }
    });
    auto *clearAllBtn = Md3::textButton(QStringLiteral("清空勾选"), &dialog);
    connect(clearAllBtn, &QPushButton::clicked, &dialog, [list]() {
        for (int i = 0; i < list->count(); ++i) {
            list->item(i)->setCheckState(Qt::Unchecked);
        }
    });
    btnRow->addWidget(checkAllBtn);
    btnRow->addWidget(clearAllBtn);
    btnRow->addStretch();
    auto *cancelBtn = Md3::tonalButton(QStringLiteral("取消"), &dialog);
    connect(cancelBtn, &QPushButton::clicked, &dialog, &QDialog::reject);
    auto *okBtn = Md3::filledButton(QStringLiteral("确定同步"), &dialog);
    connect(okBtn, &QPushButton::clicked, &dialog, &QDialog::accept);
    btnRow->addWidget(cancelBtn);
    btnRow->addWidget(okBtn);
    layout->addWidget(summary);
    layout->addLayout(btnRow);

    if (dialog.exec() != QDialog::Accepted) {
        return;
    }

    QStringList selected;
    for (int i = 0; i < list->count(); ++i) {
        QListWidgetItem *item = list->item(i);
        if (item->checkState() == Qt::Checked) {
            selected.append(item->text());
        }
    }
    m_config->setWatchedProcesses(selected);
}

void LinkOverviewModule::rebuildHookEventListUi() {
    if (!m_hookListLayout) {
        return;
    }
    clearLayout(m_hookListLayout);
    if (!m_hookManager) {
        return;
    }

    const bool shield = m_config->data().privacyShieldEnabled;
    if (m_usageSummary) {
        const auto stats = m_hookManager->usageTotals(m_usageDays);
        const auto input = stats.value("input_tokens").toInteger();
        const auto cached = stats.value("cache_read_tokens").toInteger();
        const auto output = stats.value("output_tokens").toInteger();
        const auto usd = stats.value("cost_usd").toDouble();
        const auto window = m_usageDays == 1 ? QStringLiteral("今天") : QStringLiteral("近七天");
        const auto hit = (input + cached) ? QString::number(100. * cached / (input + cached),'f',1) + "%" : QStringLiteral("—");
        m_usageSummary->setText(QStringLiteral("%1 · %2 个任务    输入 %3    输出 %4    缓存 %5（%6）    %7")
            .arg(window).arg(stats.value("count").toInt()).arg(input).arg(output).arg(cached).arg(hit)
            .arg(shield ? QStringLiteral("费用已隐藏") : "$" + QString::number(usd,'f',4)));
    }
    QList<HookEventRecord> events;
    QSet<QString> tasks;
    for (const auto &rec : m_hookManager->recentEvents()) {
        const QString key = rec.source + QChar(0) + rec.taskId;
        if (!rec.taskId.isEmpty() && tasks.contains(key)) continue;
        tasks.insert(key);
        events.append(rec);
    }
    if (events.isEmpty()) {
        m_hookListLayout->addWidget(Md3::label(
            QStringLiteral("暂无任务。将接入命令添加到脚本后，可在手机上查看进度。"), "muted"));
        return;
    }

    const int shown = m_showAllTasks ? int(events.size()) : qMin(6, int(events.size()));
    for (int i = 0; i < shown; ++i) {
        const HookEventRecord &rec = events.at(i);
        auto *rowFrame = Md3::inset();
        auto *col = new QVBoxLayout(rowFrame);
        col->setContentsMargins(12, 8, 12, 8);
        col->setSpacing(4);

        auto *topRow = new QHBoxLayout();
        topRow->setSpacing(8);
        auto *srcLbl = new QLabel(rec.source.isEmpty() ? QStringLiteral("未知来源") : rec.source, rowFrame);
        srcLbl->setProperty("role", "mono");
        srcLbl->setTextFormat(Qt::PlainText);
        srcLbl->setMaximumWidth(156);
        QLabel *stateBadge = nullptr;
        QString badgeText;
        QString badgeTone;
        switch (rec.state) {
            case HookEventState::Running:
                badgeText = rec.paused ? QStringLiteral("已请求暂停") : QStringLiteral("运行中");
                badgeTone = QStringLiteral("accent");
                break;
            case HookEventState::Completed:
                badgeText = QStringLiteral("已完成");
                badgeTone = QStringLiteral("online");
                break;
            case HookEventState::WaitingInput:
                badgeText = QStringLiteral("待输入");
                badgeTone = QStringLiteral("warn");
                break;
            case HookEventState::Failed:
                badgeText = QStringLiteral("失败");
                badgeTone = QStringLiteral("offline");
                break;
        }
        if (rec.acknowledged) {
            badgeText += QStringLiteral("（已确认）");
        }
        stateBadge = Md3::badge(badgeText, badgeTone, rowFrame);
        auto *titleLbl = new QLabel(shield ? QStringLiteral("任务名称已隐藏") : rec.title, rowFrame);
        titleLbl->setTextFormat(Qt::PlainText);
        titleLbl->setProperty("role", "section");
        titleLbl->setWordWrap(true);
        auto *durLbl = new QLabel(rec.durationSec > 0 ? QStringLiteral("耗时 %1 秒").arg(rec.durationSec)
                                                      : QStringLiteral("耗时 --"),
                                   rowFrame);
        durLbl->setProperty("role", "caption");
        topRow->addWidget(srcLbl, 0, Qt::AlignTop);
        topRow->addWidget(stateBadge, 0, Qt::AlignTop);
        topRow->addWidget(titleLbl, 1);
        topRow->addWidget(durLbl, 0, Qt::AlignTop);
        if (!rec.acknowledged) {
            if (rec.allowPause && rec.state == HookEventState::Running) {
                auto *pause = Md3::textButton(rec.paused ? "继续" : "暂停", rowFrame);
                pause->setToolTip("脚本到达下一处检查点时生效");
                connect(pause,&QPushButton::clicked,this,[this,id=rec.eventId,paused=rec.paused] {
                    m_hookManager->executeAction(paused ? "resume_task" : "pause_task", {{"event_id",id}}, nullptr);
                });
                topRow->addWidget(pause);
            }
            auto *ack = Md3::textButton("确认",rowFrame);
            connect(ack, &QPushButton::clicked, this, [this, id=rec.eventId] {
                m_hookManager->executeAction("ack_event", QJsonObject{{"event_id",id}},nullptr);
            });
            topRow->addWidget(ack);
        }
        col->addLayout(topRow);

        if (!rec.model.isEmpty() || !rec.sessionId.isEmpty() || rec.inputTokens || rec.outputTokens || rec.cacheReadTokens || rec.costUsd) {
            const auto model = rec.model.isEmpty() ? QStringLiteral("未上报模型") : rec.model;
            const auto session = shield || rec.sessionId.isEmpty() ? QString() : " · " + rec.sessionId;
            const auto cost = shield ? QString() : " · $" + QString::number(rec.costUsd,'f',4);
            auto *usage = Md3::label(QStringLiteral("%1%2 · %3 tokens%4")
                .arg(model,session).arg(rec.inputTokens + rec.outputTokens + rec.cacheReadTokens).arg(cost), "caption", rowFrame);
            usage->setTextFormat(Qt::PlainText);
            usage->setWordWrap(true);
            col->addWidget(usage);
        }
        if (!rec.summary.isEmpty()) {
            const QString summaryText =
                shield ? QStringLiteral("已隐藏摘要。关闭隐私护盾可查看。") : rec.displaySummary();
            auto *summaryLbl = Md3::label(summaryText, QStringLiteral("muted"), rowFrame);
            summaryLbl->setTextFormat(Qt::PlainText);
            summaryLbl->setWordWrap(true);
            col->addWidget(summaryLbl);
        }
        if (!rec.tailLines.isEmpty()) {
            const QString tailText = shield
                                         ? QStringLiteral("日志尾部已折叠（隐私护盾开启）。")
                                         : rec.tailLines.mid(0, 2).join(QLatin1Char('\n'));
            auto *tailLbl = new QLabel(tailText, rowFrame);
            tailLbl->setTextFormat(Qt::PlainText);
            tailLbl->setProperty("role", "monoMuted");
            tailLbl->setWordWrap(true);
            col->addWidget(tailLbl);
        }
        m_hookListLayout->addWidget(rowFrame);
    }
    if (events.size() > 6) {
        auto *more = Md3::textButton(m_showAllTasks ? "收起" : "查看其余任务");
        connect(more,&QPushButton::clicked,this,[this] {
            m_showAllTasks = !m_showAllTasks;
            rebuildHookEventListUi();
        });
        m_hookListLayout->addWidget(more);
    }
}

void LinkOverviewModule::updateHookStatusBadge() {
    if (!m_hookStatsBadge || !m_hookManager) {
        return;
    }
    int running = 0;
    int pending = 0;
    bool hasFailed = false;
    for (const HookEventRecord &rec : m_hookManager->recentEvents()) {
        if (rec.acknowledged) {
            continue;
        }
        switch (rec.state) {
            case HookEventState::Running:
                ++running;
                break;
            case HookEventState::Completed:
            case HookEventState::WaitingInput:
                ++pending;
                break;
            case HookEventState::Failed:
                ++pending;
                hasFailed = true;
                break;
        }
    }
    const QString tone = hasFailed   ? QStringLiteral("offline")
                         : running > 0 ? QStringLiteral("accent")
                         : pending > 0  ? QStringLiteral("warn")
                                        : QStringLiteral("online");
    Md3::setBadgeTone(m_hookStatsBadge, tone,
                      QStringLiteral("%1 项运行中  ·  %2 项待处理").arg(running).arg(pending));
}

void LinkOverviewModule::showHookHint(const QString &text) {
    if (!m_hookHintLabel) {
        return;
    }
    m_hookHintLabel->setText(text);
    m_hookHintLabel->show();
    if (m_hookHintTimer) {
        m_hookHintTimer->start();
    }
}

void LinkOverviewModule::resetHookPulse() {
    if (!m_hookManager) {
        showHookHint(QStringLiteral("Hook 管理器尚未接入，无法全部确认。"));
        return;
    }
    QString message;
    m_hookManager->executeAction(QStringLiteral("ack_event"), QJsonObject{{QStringLiteral("all"), true}},
                                 &message);
    rebuildHookEventListUi();
    updateHookStatusBadge();
}

void LinkOverviewModule::copyHookCommand() {
    // 安全脱敏示例：Token 永不出现在命令行，由脚本从 DPAPI 保护的 config.json 自动解密。
    const QString command = QStringLiteral(
        "powershell -ExecutionPolicy Bypass -File scripts\\hajimi-hook.ps1 "
        "-Source \"ai-agent\" -State completed -Title \"任务完成\" -Summary \"示例摘要\" -DurationSec 120");
    if (QApplication::clipboard()) {
        QApplication::clipboard()->setText(command);
        showHookHint(QStringLiteral("已复制脱敏示例命令（不含任何 Token）；脚本会自动从本机 DPAPI 配置解密接入凭据。"));
    } else {
        showHookHint(QStringLiteral("剪贴板不可用，复制失败。"));
    }
}

void LinkOverviewModule::sendLocalTestHookEvent() {
    if (!m_hookManager) {
        showHookHint(QStringLiteral("Hook 管理器尚未接入，无法发送测试事件。"));
        return;
    }
    QJsonObject raw;
    raw.insert(QStringLiteral("source"), QStringLiteral("pc-panel"));
    raw.insert(QStringLiteral("state"), QStringLiteral("completed"));
    raw.insert(QStringLiteral("title"), QStringLiteral("本地测试事件：无人值守链路自检"));
    raw.insert(QStringLiteral("summary"),
              QStringLiteral("由中枢总览页「测试事件」按钮经 HookManager 直接注入的样例，用于验证实时任务流与手机端推送。"));
    raw.insert(QStringLiteral("duration_sec"), 3);
    raw.insert(QStringLiteral("allow_stop"), false);
    QString error;
    int retryAfterSec = 0;
    if (m_hookManager->recordEvent(raw, &error, &retryAfterSec)) {
        showHookHint(QStringLiteral("已注入本地测试事件，实时任务流与手机端推送已触发。"));
    } else if (retryAfterSec > 0) {
        showHookHint(QStringLiteral("提交过于频繁，请 %1 秒后重试。").arg(retryAfterSec));
    } else {
        showHookHint(QStringLiteral("测试事件被拒绝：%1").arg(error));
    }
    rebuildHookEventListUi();
    updateHookStatusBadge();
}

}  // namespace hajimi
