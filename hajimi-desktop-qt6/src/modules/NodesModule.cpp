#include "modules/NodesModule.h"

#include "core/PrivacyMask.h"
#include "ui/Md3Widgets.h"
#include "ui/QrDialog.h"

#include <QApplication>
#include <QCheckBox>
#include <QClipboard>
#include <QComboBox>
#include <QDateTime>
#include <QDialog>
#include <QFrame>
#include <QHBoxLayout>
#include <QJsonArray>
#include <QLabel>
#include <QLineEdit>
#include <QMessageBox>
#include <QProgressBar>
#include <QPushButton>
#include <QScrollArea>
#include <QStyle>
#include <QTimer>
#include <QUuid>
#include <QVBoxLayout>

namespace hajimi {

namespace {

constexpr int kStaleRefreshMs = 10000;

QString formatSyncTime(qint64 epochMs) {
    if (epochMs <= 0) {
        return QStringLiteral("尚未同步");
    }
    return QStringLiteral("上次同步 %1")
        .arg(QDateTime::fromMSecsSinceEpoch(epochMs).toString(QStringLiteral("HH:mm:ss")));
}

}  // namespace

NodesModule::NodesModule(AppConfig *config, VpsProbeService *probe, QObject *parent)
    : QObject(parent), m_config(config), m_probe(probe) {
    connect(m_probe, &VpsProbeService::snapshotUpdated, this, &NodesModule::applySnapshot);
    connect(m_probe, &VpsProbeService::probe3dsFinished, this,
            [this](bool online, int latencyMs, const QString &message) {
                if (!m_n3dsBadge) return;
                if (online) {
                    Md3::setBadgeTone(m_n3dsBadge, QStringLiteral("online"),
                                      QStringLiteral("在线 %1 ms").arg(latencyMs));
                } else {
                    Md3::setBadgeTone(m_n3dsBadge, QStringLiteral("offline"), QStringLiteral("离线"));
                }
                if (m_n3dsStatus) {
                    m_n3dsStatus->setText(message);
                }
            });
    connect(m_probe, &VpsProbeService::probeRoundFinished, this, &NodesModule::updateLastSyncLabel);
    connect(m_config, &AppConfig::syncedNodesChanged, this, [this]() {
        m_probe->setNodes(m_config->data().vpsNodes);
        if (m_nodesLayout) buildNodeCards(m_nodesLayout->parentWidget());
    });
    connect(m_config, &AppConfig::vpsAutoRefreshChanged, this, [this](int seconds) {
        if (m_probe) {
            m_probe->setAutoRefreshSeconds(seconds);
        }
        updateAutoRefreshUi();
    });
    connect(m_config, &AppConfig::privacyShieldChanged, this, [this](bool) {
        updatePrivacyDependentTexts();
    });

    m_probe->setAutoRefreshSeconds(m_config->data().vpsAutoRefreshSeconds);
}

QWidget *NodesModule::createPanel(QWidget *parent) {
    auto *scroll = new QScrollArea(parent);
    scroll->setWidgetResizable(true);
    scroll->setHorizontalScrollBarPolicy(Qt::ScrollBarAlwaysOff);

    auto *container = new QWidget(scroll);
    auto *root = new QVBoxLayout(container);
    root->setContentsMargins(26, 22, 26, 26);
    root->setSpacing(16);

    auto *headerRow = new QHBoxLayout();
    auto *headerCol = new QVBoxLayout();
    headerCol->setSpacing(3);
    headerCol->addWidget(Md3::title(QStringLiteral("设备节点"), container));
    headerCol->addWidget(Md3::label(
        QStringLiteral("通过探针查看主机资源，服务在线情况见「设备互联」。"),
        QStringLiteral("muted"), container));
    headerRow->addLayout(headerCol, 1);

    auto *addBtn = Md3::filledButton(QStringLiteral("添加 VPS 节点"), container);
    connect(addBtn, &QPushButton::clicked, this, [this]() {
        VpsNodeConfig node;
        node.id = QUuid::createUuid().toString(QUuid::WithoutBraces);
        editNode(node, true);
    });
    headerRow->addWidget(addBtn, 0, Qt::AlignTop);
    root->addLayout(headerRow);

    // ---------- Auto refresh toolbar ----------
    auto *toolCard = Md3::card(container);
    auto *toolLayout = new QHBoxLayout(toolCard);
    toolLayout->setContentsMargins(18, 12, 18, 12);
    toolLayout->setSpacing(10);

    auto *autoLabel = Md3::label(QStringLiteral("自动刷新"), QStringLiteral("caption"), toolCard);
    m_autoCombo = new QComboBox(toolCard);
    m_autoCombo->addItem(QStringLiteral("每 15 秒"), 15);
    m_autoCombo->addItem(QStringLiteral("每 30 秒"), 30);
    m_autoCombo->addItem(QStringLiteral("每 60 秒"), 60);
    m_autoCombo->addItem(QStringLiteral("仅手动"), 0);
    m_autoCombo->setMinimumWidth(128);
    connect(m_autoCombo, QOverload<int>::of(&QComboBox::currentIndexChanged), this, [this](int idx) {
        if (idx < 0) {
            return;
        }
        const int seconds = m_autoCombo->itemData(idx).toInt();
        m_config->setVpsAutoRefreshSeconds(seconds);
        m_probe->setAutoRefreshSeconds(seconds);
        updateAutoRefreshUi();
    });
    m_lastSyncLabel = Md3::label(formatSyncTime(m_probe->lastProbeFinishedMs()), QStringLiteral("caption"),
                                 toolCard);
    m_syncTickTimer = new QTimer(this);
    m_syncTickTimer->setInterval(1000);
    connect(m_syncTickTimer, &QTimer::timeout, this, [this]() {
        if (m_lastSyncLabel) {
            m_lastSyncLabel->setText(formatSyncTime(m_probe->lastProbeFinishedMs()));
        }
    });
    m_syncTickTimer->start();

    auto *probeBtn = Md3::tonalButton(QStringLiteral("立即探测"), toolCard);
    connect(probeBtn, &QPushButton::clicked, this, &NodesModule::probeAll);

    toolLayout->addWidget(autoLabel);
    toolLayout->addWidget(m_autoCombo);
    toolLayout->addWidget(m_lastSyncLabel);
    toolLayout->addStretch(1);
    toolLayout->addWidget(probeBtn);
    root->addWidget(toolCard);



    m_nodesLayout = new QVBoxLayout();
    m_nodesLayout->setSpacing(16);
    root->addLayout(m_nodesLayout);

    // 3DS card
    auto *n3dsCard = Md3::card(container);
    auto *n3dsLayout = new QVBoxLayout(n3dsCard);
    n3dsLayout->setContentsMargins(22, 18, 22, 18);
    n3dsLayout->setSpacing(10);

    auto *n3dsHead = new QHBoxLayout();
    auto *n3dsTitleCol = new QVBoxLayout();
    n3dsTitleCol->setSpacing(2);
    n3dsTitleCol->addWidget(Md3::section(QStringLiteral("New 3DS LL 局域网节点"), n3dsCard));
    m_n3dsStatus = Md3::label(QStringLiteral("填写 IP 与端口后点击探活"), QStringLiteral("caption"), n3dsCard);
    n3dsTitleCol->addWidget(m_n3dsStatus);
    n3dsHead->addLayout(n3dsTitleCol, 1);
    m_n3dsBadge = Md3::badge(QStringLiteral("未探测"), QStringLiteral("warn"), n3dsCard);
    n3dsHead->addWidget(m_n3dsBadge, 0, Qt::AlignTop);
    n3dsLayout->addLayout(n3dsHead);

    auto *n3dsRow = new QHBoxLayout();
    n3dsRow->setSpacing(8);
    m_n3dsHostEdit = new QLineEdit(n3dsCard);
    m_n3dsHostEdit->setPlaceholderText(QStringLiteral("3DS 局域网 IP，例如 192.168.1.50"));
    m_n3dsHostEdit->setText(m_config->data().n3dsHost);
    m_n3dsPortEdit = new QLineEdit(n3dsCard);
    m_n3dsPortEdit->setPlaceholderText(QStringLiteral("端口"));
    m_n3dsPortEdit->setFixedWidth(96);
    m_n3dsPortEdit->setText(QString::number(m_config->data().n3dsPort));
    auto *saveN3dsBtn = Md3::tonalButton(QStringLiteral("保存"), n3dsCard);
    connect(saveN3dsBtn, &QPushButton::clicked, this, [this]() {
        bool ok = false;
        const int port = m_n3dsPortEdit->text().trimmed().toInt(&ok);
        m_config->setN3dsEndpoint(m_n3dsHostEdit->text(), ok && port > 0 && port <= 65535
                                                             ? static_cast<quint16>(port)
                                                             : m_config->data().n3dsPort);
    });
    auto *probeN3dsBtn = Md3::filledButton(QStringLiteral("探活"), n3dsCard);
    connect(probeN3dsBtn, &QPushButton::clicked, this, [this]() {
        bool ok = false;
        const int port = m_n3dsPortEdit->text().trimmed().toInt(&ok);
        m_config->setN3dsEndpoint(m_n3dsHostEdit->text(), ok && port > 0 && port <= 65535
                                                             ? static_cast<quint16>(port)
                                                             : m_config->data().n3dsPort);
        m_n3dsStatus->setText(QStringLiteral("正在探测 TCP 端口..."));
        m_probe->probe3ds(m_config->data().n3dsHost, m_config->data().n3dsPort);
    });
    auto *syncQrBtn = Md3::tonalButton(QStringLiteral("同步配置二维码"), n3dsCard);
    connect(syncQrBtn, &QPushButton::clicked, this, [this]() {
        QrDialog::showPayload(m_panel, QStringLiteral("节点配置同步"),
                              QStringLiteral("扫码导入节点配置"),
                              QStringLiteral("手机端扫描后导入 VPS 只读节点与 3DS 局域网地址。"),
                              buildSyncUri());
    });
    n3dsRow->addWidget(m_n3dsHostEdit, 3);
    n3dsRow->addWidget(m_n3dsPortEdit, 0);
    n3dsRow->addWidget(saveN3dsBtn);
    n3dsRow->addWidget(probeN3dsBtn);
    n3dsRow->addWidget(syncQrBtn);
    n3dsLayout->addLayout(n3dsRow);
    root->addWidget(n3dsCard);
    root->addStretch();

    scroll->setWidget(container);
    m_panel = scroll;

    m_probe->setNodes(m_config->data().vpsNodes);
    buildNodeCards(container);
    updateAutoRefreshUi();
    return scroll;
}

void NodesModule::onModuleActivated() {
    // 切入页面时若距上次探测超过 10 秒，补一次静默刷新。
    m_probe->requestProbeIfStale(kStaleRefreshMs);
    updateLastSyncLabel();
}

void NodesModule::collapseSensitiveDisplays() {
    updatePrivacyDependentTexts();
}

void NodesModule::buildNodeCards(QWidget *parent) {
    while (QLayoutItem *item = m_nodesLayout->takeAt(0)) {
        if (QWidget *w = item->widget()) w->deleteLater();
        delete item;
    }
    m_cards.clear();

    const auto nodes = m_config->data().vpsNodes;
    if (nodes.isEmpty()) {
        auto *empty = Md3::card(parent);
        auto *emptyLayout = new QVBoxLayout(empty);
        emptyLayout->setContentsMargins(22, 26, 22, 26);
        emptyLayout->setSpacing(8);
        emptyLayout->addWidget(Md3::section(QStringLiteral("尚未接管任何 VPS 节点"), empty));
        emptyLayout->addWidget(Md3::label(
            QStringLiteral("点击右上角「添加 VPS 节点」，填入只读探针 URL 与 Bearer Token，负载与服务状态即可实时呈现。"),
            QStringLiteral("muted"), empty));
        m_nodesLayout->addWidget(empty);
        return;
    }

    const auto snapshots = m_probe->snapshots();
    for (const VpsNodeConfig &node : nodes) {
        auto *card = Md3::card(parent);
        auto *layout = new QVBoxLayout(card);
        layout->setContentsMargins(22, 18, 22, 18);
        layout->setSpacing(11);

        VpsCardWidgets widgets;
        widgets.card = card;
        auto *head = new QHBoxLayout();
        auto *titleCol = new QVBoxLayout();
        titleCol->setSpacing(2);
        auto *nameLbl = Md3::section(node.name, card);
        titleCol->addWidget(nameLbl);
        widgets.urlLabel = Md3::label(QString(), QStringLiteral("caption"), card);
        widgets.urlLabel->setWordWrap(true);
        widgets.urlLabel->setProperty("realUrl", node.baseUrl);
        titleCol->addWidget(widgets.urlLabel);
        widgets.badge = Md3::badge(QStringLiteral("未探测"), QStringLiteral("warn"), card);
        head->addLayout(titleCol, 1);
        head->addWidget(widgets.badge, 0, Qt::AlignTop);

        auto *refreshBtn = Md3::textButton(QStringLiteral("刷新"), card);
        const QString nodeId = node.id;
        connect(refreshBtn, &QPushButton::clicked, this, [this, nodeId]() {
            m_probe->probeNode(nodeId);
        });
        auto *qrBtn = Md3::textButton(QStringLiteral("手机扫码"), card);
        connect(qrBtn, &QPushButton::clicked, this, [this, node]() {
            const bool hasHmac = !node.hmacSecret.trimmed().isEmpty();
            const QString hint = hasHmac
                                     ? QStringLiteral("手机端 3 秒扫描即可一次性导入探针 URL、只读 Token、HMAC 密钥与证书指纹。")
                                     : QStringLiteral("手机端 3 秒扫描即可一次性导入探针 URL 与只读 Token。");
            QrDialog::showPayload(m_panel, QStringLiteral("VPS 手机配对码"),
                                  QStringLiteral("扫码导入 %1").arg(node.name), hint,
                                  SyncUriBuilder::buildVpsPairUri(node.name, node.baseUrl, node.bearerToken,
                                                                  node.hmacSecret, node.certFingerprintSha256));
        });
        auto *editBtn = Md3::textButton(QStringLiteral("编辑"), card);
        connect(editBtn, &QPushButton::clicked, this, [this, node]() { editNode(node, false); });
        auto *delBtn = Md3::textButton(QStringLiteral("删除"), card);
        connect(delBtn, &QPushButton::clicked, this, [this, nodeId]() { removeNode(nodeId); });
        head->addWidget(refreshBtn, 0, Qt::AlignTop);
        head->addWidget(qrBtn, 0, Qt::AlignTop);
        head->addWidget(editBtn, 0, Qt::AlignTop);
        head->addWidget(delBtn, 0, Qt::AlignTop);
        layout->addLayout(head);

        widgets.status = Md3::label(QStringLiteral("等待探测"), QStringLiteral("muted"), card);
        layout->addWidget(widgets.status);

        auto *metricsRow = new QHBoxLayout();
        metricsRow->setSpacing(16);
        auto buildMetric = [&](const QString &caption, QLabel *&val, QProgressBar *&bar) {
            auto *col = new QVBoxLayout();
            col->setSpacing(5);
            auto *hdr = new QHBoxLayout();
            auto *cap = new QLabel(caption, card);
            cap->setProperty("role", "caption");
            val = new QLabel(QStringLiteral("--"), card);
            val->setProperty("role", "monoMuted");
            hdr->addWidget(cap);
            hdr->addStretch();
            hdr->addWidget(val);
            col->addLayout(hdr);
            bar = Md3::progressBar(QStringLiteral("accent"), card);
            col->addWidget(bar);
            metricsRow->addLayout(col, 1);
        };
        buildMetric(QStringLiteral("CPU"), widgets.cpuValue, widgets.cpuBar);
        buildMetric(QStringLiteral("内存"), widgets.memValue, widgets.memBar);
        buildMetric(QStringLiteral("磁盘"), widgets.diskValue, widgets.diskBar);
        layout->addLayout(metricsRow);

        widgets.uptime = Md3::label(QStringLiteral("Uptime --"), QStringLiteral("caption"), card);
        layout->addWidget(widgets.uptime);

        widgets.detailBox = new QWidget(card);
        auto *detailLayout = new QVBoxLayout(widgets.detailBox);
        detailLayout->setContentsMargins(0, 0, 0, 0);
        detailLayout->setSpacing(6);
        widgets.servicesLayout = new QVBoxLayout();
        widgets.servicesLayout->setSpacing(5);
        detailLayout->addLayout(widgets.servicesLayout);

        widgets.customRow = new QWidget(widgets.detailBox);
        widgets.customLayout = new QHBoxLayout(widgets.customRow);
        widgets.customLayout->setContentsMargins(0, 0, 0, 0);
        widgets.customLayout->setSpacing(6);
        detailLayout->addWidget(widgets.customRow);
        layout->addWidget(widgets.detailBox);

        m_cards.insert(node.id, widgets);
        m_nodesLayout->addWidget(card);

        updatePrivacyDependentTexts();
        if (snapshots.contains(node.id)) {
            applySnapshot(snapshots.value(node.id));
        }
    }
}

void NodesModule::applySnapshot(const VpsNodeSnapshot &snapshot) {
    auto it = m_cards.find(snapshot.nodeId);
    if (it == m_cards.end()) {
        return;
    }
    VpsCardWidgets &widgets = it.value();

    if (snapshot.ok) {
        Md3::setBadgeTone(widgets.badge, QStringLiteral("online"),
                          snapshot.latencyMs >= 0 ? QStringLiteral("在线 %1 ms").arg(snapshot.latencyMs)
                                                  : QStringLiteral("在线"));
        widgets.status->setText(snapshot.hostname.isEmpty()
                                    ? QStringLiteral("只读探针响应正常")
                                    : QStringLiteral("主机 %1  |  探针响应正常").arg(snapshot.hostname));
    } else {
        Md3::setBadgeTone(widgets.badge, QStringLiteral("offline"), QStringLiteral("离线"));
        widgets.status->setText(snapshot.statusText());
    }

    // ---- 零闪烁就地更新：只调用 setText / setValue，不重建任何控件树。 ----
    widgets.cpuValue->setText(QStringLiteral("%1%").arg(snapshot.cpuPercent, 0, 'f', 1));
    widgets.memValue->setText(snapshot.memoryDetail.isEmpty()
                                  ? QStringLiteral("%1%").arg(snapshot.memoryPercent, 0, 'f', 1)
                                  : QStringLiteral("%1%  %2").arg(snapshot.memoryPercent, 0, 'f', 1)
                                        .arg(snapshot.memoryDetail));
    widgets.diskValue->setText(snapshot.diskDetail.isEmpty()
                                   ? QStringLiteral("%1%").arg(snapshot.diskPercent, 0, 'f', 1)
                                   : QStringLiteral("%1%  %2").arg(snapshot.diskPercent, 0, 'f', 1)
                                         .arg(snapshot.diskDetail));
    widgets.uptime->setText(snapshot.uptimeDays > 0
                                ? QStringLiteral("Uptime %1 天").arg(snapshot.uptimeDays, 0, 'f', 1)
                                : QStringLiteral("Uptime --"));

    auto applyBar = [](QProgressBar *bar, double percent) {
        if (!bar) return;
        bar->setValue(qBound(0, static_cast<int>(percent + 0.5), 100));
        bar->setProperty("tone", percent >= 90 ? QStringLiteral("danger")
                                 : percent >= 75 ? QStringLiteral("warn")
                                                 : QStringLiteral("online"));
        bar->style()->unpolish(bar);
        bar->style()->polish(bar);
    };
    applyBar(widgets.cpuBar, snapshot.cpuPercent);
    applyBar(widgets.memBar, snapshot.memoryPercent);
    applyBar(widgets.diskBar, snapshot.diskPercent);

    // ---- 服务行：复用稳定 label，数量变化时才增删。 ----
    const int wanted = snapshot.services.size();
    while (widgets.serviceRows.size() > wanted) {
        VpsServiceRowLabels row = widgets.serviceRows.takeLast();
        if (row.frame) {
            row.frame->setVisible(false);
            row.frame->deleteLater();
        }
    }
    while (widgets.serviceRows.size() < wanted) {
        VpsServiceRowLabels row;
        row.frame = Md3::inset(widgets.detailBox);
        auto *layout = new QHBoxLayout(row.frame);
        layout->setContentsMargins(11, 5, 9, 5);
        layout->setSpacing(8);
        row.name = new QLabel(row.frame);
        row.name->setProperty("role", "monoMuted");
        row.status = new QLabel(row.frame);
        layout->addWidget(row.name, 1);
        layout->addWidget(row.status);
        widgets.servicesLayout->addWidget(row.frame);
        widgets.serviceRows.append(row);
    }
    for (int i = 0; i < wanted; ++i) {
        const VpsServiceEntry &svc = snapshot.services.at(i);
        VpsServiceRowLabels &row = widgets.serviceRows[i];
        row.frame->setVisible(true);
        row.name->setText(svc.uptimeText.isEmpty() ? svc.name
                                                   : QStringLiteral("%1  |  %2").arg(svc.name, svc.uptimeText));
        row.status->setText(svc.status.isEmpty() ? (svc.online ? QStringLiteral("运行中")
                                                               : QStringLiteral("已停止"))
                                                 : svc.status);
        row.status->setProperty("role", svc.online ? QStringLiteral("badgeOnline")
                                                   : QStringLiteral("badgeOffline"));
        row.status->style()->unpolish(row.status);
        row.status->style()->polish(row.status);
    }
    if (widgets.detailBox) {
        widgets.detailBox->setVisible(wanted > 0 || !snapshot.customCards.isEmpty());
    }

    // ---- custom_cards：复用标签，内容变化时才改文字。 ----
    const QStringList chips = snapshot.customCards;
    while (widgets.customChips.size() > chips.size()) {
        QLabel *chip = widgets.customChips.takeLast();
        if (chip) {
            chip->deleteLater();
        }
    }
    while (widgets.customChips.size() < chips.size()) {
        auto *chip = Md3::badge(QString(), QStringLiteral("accent"), widgets.customRow);
        widgets.customLayout->addWidget(chip);
        widgets.customChips.append(chip);
    }
    for (int i = 0; i < chips.size(); ++i) {
        widgets.customChips.at(i)->setText(chips.at(i));
    }
    if (widgets.customRow) {
        widgets.customRow->setVisible(!chips.isEmpty());
    }
}

void NodesModule::updateAutoRefreshUi() {
    if (!m_autoCombo) {
        return;
    }
    const int seconds = m_config->data().vpsAutoRefreshSeconds;
    const int index = m_autoCombo->findData(seconds);
    if (index >= 0 && index != m_autoCombo->currentIndex()) {
        m_autoCombo->blockSignals(true);
        m_autoCombo->setCurrentIndex(index);
        m_autoCombo->blockSignals(false);
    }
    updateLastSyncLabel();
}

void NodesModule::updateLastSyncLabel() {
    if (!m_lastSyncLabel) {
        return;
    }
    m_lastSyncLabel->setText(formatSyncTime(m_probe->lastProbeFinishedMs()));
}

void NodesModule::updatePrivacyDependentTexts() {
    const bool shield = m_config->data().privacyShieldEnabled;
    for (auto it = m_cards.begin(); it != m_cards.end(); ++it) {
        VpsCardWidgets &widgets = it.value();
        if (!widgets.urlLabel) {
            continue;
        }
        const QString realUrl = widgets.urlLabel->property("realUrl").toString();
        if (realUrl.isEmpty()) {
            continue;
        }
        widgets.urlLabel->setText(shield ? maskUrl(realUrl) : realUrl);
    }
}

int NodesModule::autoRefreshIntervalSeconds() const {
    return m_probe ? m_probe->autoRefreshSeconds() : 0;
}

void NodesModule::probeAll() {
    m_probe->probeAll();
    if (!m_config->data().n3dsHost.trimmed().isEmpty()) {
        m_probe->probe3ds(m_config->data().n3dsHost, m_config->data().n3dsPort);
    }
}

void NodesModule::editNode(const VpsNodeConfig &node, bool isNew) {
    bool changedWhileEditing = false;
    QDialog dialog(m_panel);
    connect(m_config, &AppConfig::syncedNodesChanged, &dialog, [&changedWhileEditing] { changedWhileEditing = true; });
    dialog.setWindowTitle(isNew ? QStringLiteral("添加 VPS 节点") : QStringLiteral("编辑 VPS 节点"));
    dialog.setMinimumWidth(520);

    auto *layout = new QVBoxLayout(&dialog);
    layout->setContentsMargins(24, 20, 24, 18);
    layout->setSpacing(10);
    layout->addWidget(Md3::title(isNew ? QStringLiteral("添加只读探针节点")
                                       : QStringLiteral("编辑 %1").arg(node.name), &dialog));
    layout->addWidget(Md3::label(
        QStringLiteral("仅接受 HTTPS 或 Tailscale 内网 URL 与只读 Bearer Token。出于安全考虑，本页面不提供 SSH 密码或私钥输入。"),
        QStringLiteral("muted"), &dialog));

    auto addField = [&](const QString &caption, const QString &placeholder, bool password,
                        const QString &value) -> QLineEdit * {
        layout->addWidget(Md3::label(caption, QStringLiteral("caption"), &dialog));
        auto *row = new QHBoxLayout();
        row->setSpacing(8);
        auto *edit = new QLineEdit(&dialog);
        edit->setPlaceholderText(placeholder);
        edit->setText(value);
        if (password) {
            edit->setEchoMode(QLineEdit::Password);
        }
        row->addWidget(edit, 1);
        if (password) {
            auto *revealBtn = Md3::textButton(QStringLiteral("显示"), &dialog);
            connect(revealBtn, &QPushButton::clicked, &dialog, [edit, revealBtn]() {
                const bool hidden = edit->echoMode() == QLineEdit::Password;
                edit->setEchoMode(hidden ? QLineEdit::Normal : QLineEdit::Password);
                revealBtn->setText(hidden ? QStringLiteral("隐藏") : QStringLiteral("显示"));
            });
            row->addWidget(revealBtn);
        }
        layout->addLayout(row);
        return edit;
    };

    auto *nameEdit = addField(QStringLiteral("节点名称"), QStringLiteral("例如：主 VPS"), false, node.name);
    auto *urlEdit = addField(QStringLiteral("只读探针 URL"),
                             QStringLiteral("https://probe.example.com 或 http://100.x.y.z:9000"), false,
                             node.baseUrl);
    auto *tokenEdit = addField(QStringLiteral("只读 Bearer Token"), QStringLiteral("只读令牌"), true,
                               node.bearerToken);
    auto *hmacEdit = addField(QStringLiteral("HMAC 签名密钥（可选）"),
                              QStringLiteral("与 vps-probe 的 HAJIMI_PROBE_HMAC_SECRET 保持一致"), true,
                              node.hmacSecret);
    layout->addWidget(Md3::label(
        QStringLiteral("填写 HMAC 密钥后，每次探针请求都会自动附带 X-Hajimi-Timestamp 与 "
                       "X-Hajimi-Signature（HMAC-SHA256(secret, \"GET:<ts>\")），密钥经 DPAPI 加密后落盘。"
                       "Token 与 HMAC 密钥默认保持密码掩码，仅在点击「显示」后临时明文。"),
        QStringLiteral("caption"), &dialog));
    auto *fpEdit = addField(QStringLiteral("证书 SHA-256 指纹（可选）"),
                            QStringLiteral("留空则使用系统信任链校验"), false, node.certFingerprintSha256);

    auto *enabledCheck = new QCheckBox(QStringLiteral("启用该节点"), &dialog);
    enabledCheck->setChecked(node.enabled);
    layout->addWidget(enabledCheck);

    auto *btnRow = new QHBoxLayout();
    auto *cancelBtn = Md3::tonalButton(QStringLiteral("取消"), &dialog);
    connect(cancelBtn, &QPushButton::clicked, &dialog, &QDialog::reject);
    auto *saveBtn = Md3::filledButton(QStringLiteral("保存"), &dialog);
    connect(saveBtn, &QPushButton::clicked, &dialog, &QDialog::accept);
    btnRow->addStretch();
    btnRow->addWidget(cancelBtn);
    btnRow->addWidget(saveBtn);
    layout->addLayout(btnRow);

    if (dialog.exec() != QDialog::Accepted) {
        return;
    }
    if (changedWhileEditing) {
        QMessageBox::information(m_panel, QStringLiteral("配置已更新"),
            QStringLiteral("编辑期间配置发生了变化，请重新打开设置后确认。"));
        return;
    }
    VpsNodeConfig updated = node;
    updated.name = nameEdit->text().trimmed();
    updated.baseUrl = urlEdit->text().trimmed();
    updated.bearerToken = tokenEdit->text().trimmed();
    updated.hmacSecret = hmacEdit->text().trimmed();
    updated.certFingerprintSha256 = fpEdit->text().trimmed().toLower();
    updated.enabled = enabledCheck->isChecked();
    if (updated.name.isEmpty() || updated.baseUrl.isEmpty()) {
        QMessageBox::warning(m_panel, QStringLiteral("信息不完整"),
                             QStringLiteral("节点名称与只读探针 URL 均为必填项。"));
        return;
    }

    QList<VpsNodeConfig> nodes = m_config->data().vpsNodes;
    bool replaced = false;
    for (VpsNodeConfig &item : nodes) {
        if (item.id == updated.id) {
            item = updated;
            replaced = true;
            break;
        }
    }
    if (!replaced) {
        if (updated.id.isEmpty()) {
            updated.id = QUuid::createUuid().toString(QUuid::WithoutBraces);
        }
        nodes.append(updated);
    }
    m_config->setVpsNodes(nodes);
    m_probe->setNodes(m_config->data().vpsNodes);
    buildNodeCards(m_panel);
    m_probe->probeNode(updated.id);
}

void NodesModule::removeNode(const QString &nodeId) {
    if (QMessageBox::question(m_panel, QStringLiteral("删除节点"),
                              QStringLiteral("确认删除该 VPS 只读节点？此操作不可撤销。"),
                              QMessageBox::Yes | QMessageBox::No, QMessageBox::No)
        != QMessageBox::Yes) {
        return;
    }
    QList<VpsNodeConfig> nodes;
    for (const VpsNodeConfig &node : m_config->data().vpsNodes) {
        if (node.id != nodeId) {
            nodes.append(node);
        }
    }
    m_config->setVpsNodes(nodes);
    m_probe->setNodes(m_config->data().vpsNodes);
    buildNodeCards(m_panel);
}

QString NodesModule::buildSyncUri() const {
    QJsonObject payload;
    QJsonArray nodes;
    for (const VpsNodeConfig &node : m_config->data().vpsNodes) {
        QJsonObject item;
        item.insert(QStringLiteral("id"), node.id);
        item.insert(QStringLiteral("name"), node.name);
        item.insert(QStringLiteral("url"), node.baseUrl);
        item.insert(QStringLiteral("token"), node.bearerToken);
        item.insert(QStringLiteral("hmac"), node.hmacSecret);
        item.insert(QStringLiteral("fp"), node.certFingerprintSha256);
        item.insert(QStringLiteral("enabled"), node.enabled);
        nodes.append(item);
    }
    payload.insert(QStringLiteral("vps"), nodes);
    payload.insert(QStringLiteral("n3ds_host"), m_config->data().n3dsHost);
    payload.insert(QStringLiteral("n3ds_port"), static_cast<int>(m_config->data().n3dsPort));
    return SyncUriBuilder::buildSyncUri(QStringLiteral("nodes"), payload);
}

}  // namespace hajimi
