#include "modules/QuotaBoardModule.h"

#include "core/PrivacyMask.h"
#include "core/SyncUriBuilder.h"
#include "ui/Md3Widgets.h"
#include "ui/QrDialog.h"

#include <QApplication>
#include <QCheckBox>
#include <QClipboard>
#include <QComboBox>
#include <QDialog>
#include <QMessageBox>
#include <QDialogButtonBox>
#include <QFrame>
#include <QHBoxLayout>
#include <QJsonArray>
#include <QLabel>
#include <QLineEdit>
#include <QProgressBar>
#include <QPushButton>
#include <QScrollArea>
#include <QStyle>
#include <QTime>
#include <QTimer>
#include <QVBoxLayout>

namespace hajimi {

QuotaBoardModule::QuotaBoardModule(AppConfig *config, QuotaService *service, QObject *parent)
    : QObject(parent), m_config(config), m_service(service) {
    connect(m_service, &QuotaService::snapshotUpdated, this, &QuotaBoardModule::applySnapshot);
    connect(m_service, &QuotaService::refreshFinished, this, [this]() {
        if (m_lastRefreshLabel) {
            m_lastRefreshLabel->setText(
                QStringLiteral("上次刷新 %1").arg(QTime::currentTime().toString(QStringLiteral("HH:mm:ss"))));
        }
    });
    connect(m_config, &AppConfig::quotaPlatformsChanged, this, [this]() {
        m_service->setPlatforms(m_config->data().quotaPlatforms);
        if (m_cardsLayout) buildPlatformCards(m_cardsLayout->parentWidget(), m_cardsLayout);
        restartAutoTimer();
    });
}

QWidget *QuotaBoardModule::createPanel(QWidget *parent) {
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
    headerCol->addWidget(Md3::title(QStringLiteral("AI 额度看板"), container));
    headerCol->addWidget(Md3::label(
        QStringLiteral("Command Code GOAT（强制 User-Agent: cli）  |  DeepSeek  |  自定义平台"),
        QStringLiteral("muted"), container));
    headerRow->addLayout(headerCol, 1);

    m_lastRefreshLabel = Md3::label(QStringLiteral("尚未刷新"), QStringLiteral("caption"), container);
    headerRow->addWidget(m_lastRefreshLabel, 0, Qt::AlignTop);

    m_maskToggle = Md3::chip(QStringLiteral("遮蔽余额与消耗"), container);
    m_maskToggle->setChecked(m_config->data().privacyShieldEnabled);
    connect(m_maskToggle, &QPushButton::toggled, this, [this](bool checked) {
        m_globalReveal = !checked;
        if (m_revealTimer) {
            m_revealTimer->stop();
        }
        updateMaskToggleLabel();
        for (auto it = m_lastSnapshots.constBegin(); it != m_lastSnapshots.constEnd(); ++it) {
            applyPrivacyRendering(it.value());
        }
    });
    headerRow->addWidget(m_maskToggle, 0, Qt::AlignTop);

    auto *refreshBtn = Md3::filledButton(QStringLiteral("一键刷新"), container);
    connect(refreshBtn, &QPushButton::clicked, this, &QuotaBoardModule::refreshAll);
    headerRow->addWidget(refreshBtn, 0, Qt::AlignTop);

    auto *qrBtn = Md3::tonalButton(QStringLiteral("生成配置同步二维码"), container);
    connect(qrBtn, &QPushButton::clicked, this, [this]() {
        QrDialog::showPayload(m_panel, QStringLiteral("额度配置同步"),
                              QStringLiteral("扫码导入各平台 API Key"),
                              QStringLiteral("手机端扫描后即可导入 Base URL 与 API Key，无需在两端重复填写。"),
                              buildSyncUri());
    });
    headerRow->addWidget(qrBtn, 0, Qt::AlignTop);
    root->addLayout(headerRow);

    m_cardsLayout = new QVBoxLayout();
    m_cardsLayout->setSpacing(16);
    root->addLayout(m_cardsLayout);
    root->addStretch();

    scroll->setWidget(container);
    m_panel = scroll;

    m_service->setPlatforms(m_config->data().quotaPlatforms);
    buildPlatformCards(container, m_cardsLayout);

    m_autoTimer = new QTimer(this);
    connect(m_autoTimer, &QTimer::timeout, this, &QuotaBoardModule::refreshAll);
    restartAutoTimer();

    m_revealTimer = new QTimer(this);
    m_revealTimer->setSingleShot(true);
    m_revealTimer->setInterval(15000);
    connect(m_revealTimer, &QTimer::timeout, this, [this]() {
        m_globalReveal = false;
        for (auto it = m_balanceRevealed.begin(); it != m_balanceRevealed.end(); ++it) {
            it.value() = false;
        }
        if (m_maskToggle) {
            m_maskToggle->setChecked(true);
        }
        updateMaskToggleLabel();
        for (auto it = m_lastSnapshots.constBegin(); it != m_lastSnapshots.constEnd(); ++it) {
            applyPrivacyRendering(it.value());
        }
    });

    connect(m_config, &AppConfig::privacyShieldChanged, this, [this](bool enabled) {
        if (m_maskToggle) {
            m_maskToggle->blockSignals(true);
            m_maskToggle->setChecked(enabled);
            m_maskToggle->blockSignals(false);
        }
        if (enabled) {
            m_globalReveal = false;
        }
        updateMaskToggleLabel();
        for (auto it = m_lastSnapshots.constBegin(); it != m_lastSnapshots.constEnd(); ++it) {
            applyPrivacyRendering(it.value());
        }
    });

    updateMaskToggleLabel();
    return scroll;
}

bool QuotaBoardModule::isBalanceMasked() const {
    return m_config->data().privacyShieldEnabled && !m_globalReveal;
}

void QuotaBoardModule::updateMaskToggleLabel() {
    if (!m_maskToggle) {
        return;
    }
    const bool shield = m_config->data().privacyShieldEnabled;
    m_maskToggle->setText(shield ? (m_globalReveal ? QStringLiteral("余额已临时显示")
                                                   : QStringLiteral("余额与消耗已遮蔽"))
                                 : QStringLiteral("隐私护盾已关闭"));
}

void QuotaBoardModule::collapseSensitiveDisplays() {
    m_globalReveal = false;
    for (auto it = m_balanceRevealed.begin(); it != m_balanceRevealed.end(); ++it) {
        it.value() = false;
    }
    if (m_revealTimer) {
        m_revealTimer->stop();
    }
    if (m_maskToggle) {
        m_maskToggle->blockSignals(true);
        m_maskToggle->setChecked(m_config->data().privacyShieldEnabled);
        m_maskToggle->blockSignals(false);
    }
    updateMaskToggleLabel();
    for (auto it = m_lastSnapshots.constBegin(); it != m_lastSnapshots.constEnd(); ++it) {
        applyPrivacyRendering(it.value());
    }
}

void QuotaBoardModule::restartAutoTimer() {
    if (!m_autoTimer) return;
    const int minutes = m_config->data().quotaAutoRefreshMinutes;
    if (minutes <= 0) {
        m_autoTimer->stop();
        return;
    }
    m_autoTimer->start(minutes * 60 * 1000);
}

void QuotaBoardModule::buildPlatformCards(QWidget *parent, QVBoxLayout *root) {
    while (QLayoutItem *item = root->takeAt(0)) {
        if (QWidget *w = item->widget()) w->deleteLater();
        delete item;
    }
    m_cards.clear();

    if (m_service->platforms().isEmpty()) {
        auto *empty = Md3::card(parent);
        auto *emptyLayout = new QVBoxLayout(empty);
        emptyLayout->setContentsMargins(22, 26, 22, 26);
        emptyLayout->setSpacing(8);
        emptyLayout->addWidget(Md3::section(QStringLiteral("尚未接入额度平台"), empty));
        emptyLayout->addWidget(Md3::label(
            QStringLiteral("打开「平台设置」填入 Base URL 与 API Key，或用手机端扫码导入，余额与消耗将自动呈现在这里。"),
            QStringLiteral("muted"), empty));
        root->addWidget(empty);
        return;
    }

    for (const QuotaPlatformConfig &cfg : m_service->platforms()) {
        auto *card = Md3::card(parent);
        auto *layout = new QVBoxLayout(card);
        layout->setContentsMargins(22, 18, 22, 18);
        layout->setSpacing(11);

        QHash<QString, QuotaSnapshot> snapMap;
        for (const QuotaSnapshot &snap : m_service->snapshots()) {
            snapMap.insert(snap.platformId, snap);
        }
        const QuotaSnapshot snap = snapMap.value(cfg.id);

        auto *head = new QHBoxLayout();
        head->setSpacing(11);
        auto *monogram = Md3::badge(snap.monogram(), QStringLiteral("accent"), card);
        monogram->setFixedWidth(48);
        auto *nameCol = new QVBoxLayout();
        nameCol->setSpacing(1);
        nameCol->addWidget(Md3::section(cfg.displayName, card));
        auto *urlLbl = Md3::label(m_config->data().privacyShieldEnabled ? maskUrl(cfg.baseUrl) : cfg.baseUrl,
                                  QStringLiteral("caption"), card);
        nameCol->addWidget(urlLbl);
        QuotaCardWidgets widgets;
        widgets.urlLabel = urlLbl;
        widgets.badge = Md3::badge(QStringLiteral("等待刷新"), QStringLiteral("warn"), card);
        head->addWidget(monogram);
        head->addLayout(nameCol, 1);
        head->addWidget(widgets.badge, 0, Qt::AlignTop);
        layout->addLayout(head);

        // API Key 始终脱敏显示，只暴露前 3 位用于区分平台。
        auto *keyRow = new QHBoxLayout();
        keyRow->setSpacing(8);
        auto *keyHint = Md3::label(
            cfg.apiKey.trimmed().isEmpty()
                ? QStringLiteral("API Key 未配置")
                : QStringLiteral("API Key %1（DPAPI 加密存储）").arg(maskSecret(cfg.apiKey, 3)),
            QStringLiteral("monoMuted"), card);
        widgets.keyHint = keyHint;
        keyRow->addWidget(keyHint, 1);
        layout->addLayout(keyRow);

        auto *metricRow = new QHBoxLayout();
        metricRow->setSpacing(18);
        auto *balanceCol = new QVBoxLayout();
        balanceCol->setSpacing(1);
        balanceCol->addWidget(Md3::label(QStringLiteral("余额 / 当期"), QStringLiteral("caption"), card));
        widgets.balance = Md3::metric(QStringLiteral("--"), card);
        balanceCol->addWidget(widgets.balance);
        metricRow->addLayout(balanceCol, 1);

        auto *tierCol = new QVBoxLayout();
        tierCol->setSpacing(1);
        tierCol->addWidget(Md3::label(QStringLiteral("档位"), QStringLiteral("caption"), card));
        widgets.tier = Md3::mono(QStringLiteral("--"), card);
        tierCol->addWidget(widgets.tier);
        metricRow->addLayout(tierCol, 1);

        auto *resetCol = new QVBoxLayout();
        resetCol->setSpacing(1);
        resetCol->addWidget(Md3::label(QStringLiteral("重置倒计时"), QStringLiteral("caption"), card));
        widgets.reset = Md3::mono(QStringLiteral("--"), card);
        resetCol->addWidget(widgets.reset);
        metricRow->addLayout(resetCol, 1);
        layout->addLayout(metricRow);

        widgets.status = Md3::label(QStringLiteral("尚未刷新"), QStringLiteral("muted"), card);
        layout->addWidget(widgets.status);

        widgets.spent = Md3::label(QString(), QStringLiteral("caption"), card);
        widgets.spent->setVisible(false);
        layout->addWidget(widgets.spent);

        widgets.primaryCaption = Md3::label(QStringLiteral("主额度使用率"), QStringLiteral("caption"), card);
        layout->addWidget(widgets.primaryCaption);
        widgets.primaryBar = Md3::progressBar(QStringLiteral("accent"), card);
        widgets.primaryBar->setObjectName(QStringLiteral("primaryBar"));
        layout->addWidget(widgets.primaryBar);

        widgets.windowsBox = new QWidget(card);
        widgets.windowsLayout = new QVBoxLayout(widgets.windowsBox);
        widgets.windowsLayout->setContentsMargins(0, 0, 0, 0);
        widgets.windowsLayout->setSpacing(8);
        layout->addWidget(widgets.windowsBox);

        auto *btnRow = new QHBoxLayout();
        btnRow->setSpacing(8);
        widgets.refreshBtn = Md3::tonalButton(QStringLiteral("刷新"), card);
        const QString platformId = cfg.id;
        connect(widgets.refreshBtn, &QPushButton::clicked, this, [this, platformId]() {
            m_service->refreshPlatform(platformId);
        });
        widgets.editBtn = Md3::textButton(QStringLiteral("设置"), card);
        connect(widgets.editBtn, &QPushButton::clicked, this, [this, platformId]() {
            editPlatform(platformId);
        });
        auto *autoLbl = Md3::label(
            m_config->data().quotaAutoRefreshMinutes > 0
                ? QStringLiteral("自动刷新 %1 分钟").arg(m_config->data().quotaAutoRefreshMinutes)
                : QStringLiteral("自动刷新已关闭"),
            QStringLiteral("caption"), card);
        btnRow->addWidget(widgets.refreshBtn);
        btnRow->addWidget(widgets.editBtn);
        widgets.revealBtn = Md3::textButton(QStringLiteral("临时查看"), card);
        widgets.revealBtn->setVisible(m_config->data().privacyShieldEnabled);
        connect(widgets.revealBtn, &QPushButton::clicked, this, [this, platformId]() {
            m_balanceRevealed[platformId] = !m_balanceRevealed.value(platformId, false);
            m_globalReveal = m_balanceRevealed.value(platformId, false);
            if (m_maskToggle && m_globalReveal) {
                m_maskToggle->blockSignals(true);
                m_maskToggle->setChecked(false);
                m_maskToggle->blockSignals(false);
            }
            updateMaskToggleLabel();
            if (m_globalReveal && m_revealTimer) {
                m_revealTimer->start();
            }
            applyPrivacyRendering(m_lastSnapshots.value(platformId));
        });
        btnRow->addWidget(widgets.revealBtn);
        btnRow->addStretch();
        btnRow->addWidget(autoLbl);
        layout->addLayout(btnRow);

        m_cards.insert(cfg.id, widgets);
        m_lastSnapshots.insert(cfg.id, snap);
        root->addWidget(card);
        applySnapshot(snap);
    }
}

void QuotaBoardModule::applySnapshot(const QuotaSnapshot &snapshot) {
    m_lastSnapshots.insert(snapshot.platformId, snapshot);
    if (!m_cards.contains(snapshot.platformId)) {
        return;
    }
    const QuotaCardWidgets widgets = m_cards.value(snapshot.platformId);

    if (!snapshot.configured) {
        Md3::setBadgeTone(widgets.badge, QStringLiteral("warn"), QStringLiteral("未配置密钥"));
    } else if (snapshot.ok && snapshot.available) {
        Md3::setBadgeTone(widgets.badge, QStringLiteral("online"), QStringLiteral("同步正常"));
    } else if (snapshot.ok && !snapshot.available) {
        Md3::setBadgeTone(widgets.badge, QStringLiteral("offline"), QStringLiteral("已达限额"));
    } else {
        Md3::setBadgeTone(widgets.badge, QStringLiteral("offline"), QStringLiteral("同步失败"));
    }

    widgets.tier->setText(snapshot.tierText.isEmpty() ? QStringLiteral("--") : snapshot.tierText);
    widgets.reset->setText(snapshot.resetText.isEmpty() ? QStringLiteral("--") : snapshot.resetText);

    QString status = snapshot.statusText;
    if (!snapshot.errorMessage.isEmpty()) {
        status = status.isEmpty() ? snapshot.errorMessage
                                  : status + QStringLiteral("  |  ") + snapshot.errorMessage;
    }
    widgets.status->setText(status);

    if (!snapshot.spentText.isEmpty()) {
        widgets.spent->setVisible(true);
    } else {
        widgets.spent->setVisible(false);
    }

    if (widgets.primaryBar) {
        widgets.primaryBar->setValue(snapshot.ok ? snapshot.primaryPercent : 0);
        widgets.primaryBar->setProperty("tone", snapshot.primaryPercent >= 90 ? QStringLiteral("danger")
                                                : snapshot.primaryPercent >= 70 ? QStringLiteral("warn")
                                                                                : QStringLiteral("online"));
        widgets.primaryBar->style()->unpolish(widgets.primaryBar);
        widgets.primaryBar->style()->polish(widgets.primaryBar);
    }
    widgets.primaryCaption->setText(
        snapshot.primaryLabel.isEmpty()
            ? QStringLiteral("主额度使用率")
            : QStringLiteral("%1  使用率 %2%").arg(snapshot.primaryLabel).arg(snapshot.primaryPercent));

    // Rebuild the per-window capsule list.
    while (QLayoutItem *item = widgets.windowsLayout->takeAt(0)) {
        if (QWidget *w = item->widget()) w->deleteLater();
        delete item;
    }
    for (const QuotaWindow &window : snapshot.windows) {
        auto *rowFrame = Md3::inset(widgets.windowsBox);
        auto *row = new QVBoxLayout(rowFrame);
        row->setContentsMargins(12, 8, 12, 8);
        row->setSpacing(5);
        auto *head = new QHBoxLayout();
        auto *nameLbl = new QLabel(window.label, rowFrame);
        nameLbl->setProperty("role", "caption");
        auto *pctLbl = new QLabel(QStringLiteral("%1%").arg(window.percent), rowFrame);
        pctLbl->setProperty("role", "monoMuted");
        head->addWidget(nameLbl);
        head->addStretch();
        head->addWidget(pctLbl);
        row->addLayout(head);
        auto *bar = Md3::progressBar(window.percent >= 90 ? QStringLiteral("danger")
                                    : window.percent >= 70 ? QStringLiteral("warn")
                                                           : QStringLiteral("online"),
                                    rowFrame);
        bar->setValue(window.percent);
        row->addWidget(bar);
        if (!window.resetText.isEmpty()) {
            auto *resetLbl = new QLabel(window.resetText, rowFrame);
            resetLbl->setProperty("role", "caption");
            row->addWidget(resetLbl);
        }
        widgets.windowsLayout->addWidget(rowFrame);
    }

    applyPrivacyRendering(snapshot);
}

void QuotaBoardModule::applyPrivacyRendering(const QuotaSnapshot &snapshot) {
    if (!m_cards.contains(snapshot.platformId)) {
        return;
    }
    const QuotaCardWidgets widgets = m_cards.value(snapshot.platformId);
    const bool shield = m_config->data().privacyShieldEnabled;
    const bool masked = shield && !m_globalReveal;

    const QString balanceText = snapshot.balanceText.isEmpty() ? QStringLiteral("--") : snapshot.balanceText;
    widgets.balance->setText(masked ? maskMoney(balanceText) : balanceText);
    if (widgets.spent) {
        if (snapshot.spentText.isEmpty()) {
            widgets.spent->setText(QString());
        } else {
            widgets.spent->setText(masked ? QStringLiteral("消耗 ••••") : snapshot.spentText);
        }
    }
    // 窗口使用率圆点条在遮蔽时退化为中性色，避免用百分比形状泄露真实用量。
    if (widgets.primaryBar) {
        if (masked) {
            widgets.primaryBar->setProperty("tone", QStringLiteral("accent"));
            widgets.primaryBar->style()->unpolish(widgets.primaryBar);
            widgets.primaryBar->style()->polish(widgets.primaryBar);
        } else {
            widgets.primaryBar->setProperty("tone", snapshot.primaryPercent >= 90 ? QStringLiteral("danger")
                                                    : snapshot.primaryPercent >= 70 ? QStringLiteral("warn")
                                                                                    : QStringLiteral("online"));
            widgets.primaryBar->style()->unpolish(widgets.primaryBar);
            widgets.primaryBar->style()->polish(widgets.primaryBar);
        }
    }
    if (widgets.revealBtn) {
        widgets.revealBtn->setVisible(shield);
        widgets.revealBtn->setText(m_globalReveal ? QStringLiteral("重新遮蔽") : QStringLiteral("临时查看"));
    }
    if (widgets.primaryCaption) {
        const QString base = snapshot.primaryLabel.isEmpty() ? QStringLiteral("主额度使用率")
                                                            : QStringLiteral("%1  使用率 %2%")
                                                                  .arg(snapshot.primaryLabel)
                                                                  .arg(snapshot.primaryPercent);
        widgets.primaryCaption->setText(masked ? QStringLiteral("主额度使用率已遮蔽") : base);
    }
}

void QuotaBoardModule::editPlatform(const QString &platformId) {
    QList<QuotaPlatformConfig> platforms = m_config->data().quotaPlatforms;
    int index = -1;
    for (int i = 0; i < platforms.size(); ++i) {
        if (platforms.at(i).id == platformId) {
            index = i;
            break;
        }
    }
    if (index < 0) {
        return;
    }

    bool changedWhileEditing = false;
    QDialog dialog(m_panel);
    connect(m_config, &AppConfig::quotaPlatformsChanged, &dialog, [&changedWhileEditing] { changedWhileEditing = true; });
    dialog.setWindowTitle(QStringLiteral("平台设置"));
    dialog.setMinimumWidth(480);
    auto *layout = new QVBoxLayout(&dialog);
    layout->setContentsMargins(24, 20, 24, 18);
    layout->setSpacing(10);
    layout->addWidget(Md3::title(platforms.at(index).displayName, &dialog));
    layout->addWidget(Md3::label(
        QStringLiteral("API Key 仅保存在本机 config.json，不会进入 Git。Command Code 的请求会强制附带 User-Agent: cli。"),
        QStringLiteral("muted"), &dialog));

    auto *baseEdit = new QLineEdit(&dialog);
    baseEdit->setText(platforms.at(index).baseUrl);
    layout->addWidget(Md3::label(QStringLiteral("Base URL"), QStringLiteral("caption"), &dialog));
    layout->addWidget(baseEdit);

    layout->addWidget(Md3::label(QStringLiteral("API Key"), QStringLiteral("caption"), &dialog));
    auto *keyRow = new QHBoxLayout();
    keyRow->setSpacing(8);
    auto *keyEdit = new QLineEdit(&dialog);
    keyEdit->setEchoMode(QLineEdit::Password);
    keyEdit->setText(platforms.at(index).apiKey);
    keyRow->addWidget(keyEdit, 1);
    auto *revealBtn = Md3::textButton(QStringLiteral("显示"), &dialog);
    connect(revealBtn, &QPushButton::clicked, &dialog, [keyEdit, revealBtn]() {
        const bool hidden = keyEdit->echoMode() == QLineEdit::Password;
        keyEdit->setEchoMode(hidden ? QLineEdit::Normal : QLineEdit::Password);
        revealBtn->setText(hidden ? QStringLiteral("隐藏") : QStringLiteral("显示"));
    });
    auto *copyBtn = Md3::textButton(QStringLiteral("复制"), &dialog);
    connect(copyBtn, &QPushButton::clicked, &dialog, [keyEdit]() {
        if (auto *clipboard = QApplication::clipboard()) {
            clipboard->setText(keyEdit->text());
        }
    });
    keyRow->addWidget(revealBtn);
    keyRow->addWidget(copyBtn);
    layout->addLayout(keyRow);

    auto *enabledCheck = new QCheckBox(QStringLiteral("启用该平台"), &dialog);
    enabledCheck->setChecked(platforms.at(index).enabled);
    layout->addWidget(enabledCheck);

    if (platformId == QStringLiteral("commandcode")) {
        auto *note = Md3::label(
            QStringLiteral("GOAT 会并发请求 /alpha/billing/credits、/alpha/usage/summary、/alpha/billing/subscriptions。"),
            QStringLiteral("caption"), &dialog);
        layout->addWidget(note);
    }

    auto *btnRow = new QHBoxLayout();
    auto *cancelBtn = Md3::tonalButton(QStringLiteral("取消"), &dialog);
    connect(cancelBtn, &QPushButton::clicked, &dialog, &QDialog::reject);
    auto *saveBtn = Md3::filledButton(QStringLiteral("保存并刷新"), &dialog);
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
    platforms[index].baseUrl = baseEdit->text().trimmed();
    platforms[index].apiKey = keyEdit->text().trimmed();
    platforms[index].enabled = enabledCheck->isChecked();
    m_config->setQuotaPlatforms(platforms);
    m_service->refreshPlatform(platformId);
}

void QuotaBoardModule::refreshAll() {
    m_service->refreshAll();
}

QString QuotaBoardModule::buildSyncUri() const {
    QJsonObject payload;
    QJsonArray platforms;
    for (const QuotaPlatformConfig &cfg : m_config->data().quotaPlatforms) {
        QJsonObject item;
        item.insert(QStringLiteral("id"), cfg.id);
        item.insert(QStringLiteral("name"), cfg.displayName);
        item.insert(QStringLiteral("base_url"), cfg.baseUrl);
        item.insert(QStringLiteral("api_key"), cfg.apiKey);
        item.insert(QStringLiteral("enabled"), cfg.enabled);
        platforms.append(item);
    }
    payload.insert(QStringLiteral("platforms"), platforms);
    payload.insert(QStringLiteral("auto_refresh_min"), m_config->data().quotaAutoRefreshMinutes);
    return SyncUriBuilder::buildSyncUri(QStringLiteral("quota"), payload);
}

}  // namespace hajimi
