#include "ui/MainWindow.h"

#include "ui/AlertHistoryDialog.h"
#include "ui/Md3Widgets.h"
#include "ui/PaperTheme.h"

#include <QApplication>
#include <QCloseEvent>
#include <QCoreApplication>
#include <QEvent>
#include <QDir>
#include <QSettings>
#include <QShortcut>
#include <QFrame>
#include <QHBoxLayout>
#include <QPixmap>
#include <QStyle>
#include <QVBoxLayout>

#include <functional>

namespace hajimi {

namespace {

QString iconNameForModule(const QString &moduleId) {
    if (moduleId == QStringLiteral("maintenance")) return QStringLiteral("maintenance");
    if (moduleId == QStringLiteral("clipboard")) return QStringLiteral("clipboard");
    if (moduleId == QStringLiteral("rumi")) return QStringLiteral("rumi");
    if (moduleId == QStringLiteral("kindle")) return QStringLiteral("kindle");
    if (moduleId == QStringLiteral("quota")) return QStringLiteral("quota");
    if (moduleId == QStringLiteral("thermal")) return QStringLiteral("thermal");
    if (moduleId == QStringLiteral("nodes")) return QStringLiteral("nodes");
    return QStringLiteral("link");
}

// 导航图标的功能色：盾/连接蓝、如蜜绿、额度紫、节点青、剪贴板杏，日夜各一套淡雅色。
QColor navIconColor(const QString &name, bool dark, bool active) {
    QColor functional;
    if (name == QStringLiteral("shield") || name == QStringLiteral("shieldOff") ||
        name == QStringLiteral("link") || name == QStringLiteral("eye")) {
        functional = dark ? QColor(0x9B, 0xBC, 0xE4) : QColor(0x3B, 0x6E, 0xA5);
    } else if (name == QStringLiteral("rumi") || name == QStringLiteral("kindle")) {
        functional = dark ? QColor(0x96, 0xC4, 0xA6) : QColor(0x4E, 0x8A, 0x63);
    } else if (name == QStringLiteral("thermal")) {
        functional = dark ? QColor(0xED, 0xB0, 0xA0) : QColor(0xAA, 0x5F, 0x4C);
    } else if (name == QStringLiteral("quota")) {
        functional = dark ? QColor(0xB4, 0xA3, 0xD6) : QColor(0x7A, 0x6A, 0x9E);
    } else if (name == QStringLiteral("nodes") || name == QStringLiteral("maintenance")) {
        functional = dark ? QColor(0x8F, 0xC7, 0xC7) : QColor(0x3D, 0x8A, 0x8A);
    } else if (name == QStringLiteral("clipboard") || name == QStringLiteral("bell")) {
        functional = dark ? QColor(0xD9, 0xAE, 0x79) : QColor(0xB0, 0x7A, 0x3C);
    } else {
        functional = dark ? QColor(0xAE, 0xB8, 0xC9) : QColor(0x5A, 0x62, 0x72);
    }
    if (active) {
        return functional;
    }
    // 未选中：向中性灰轻微褪色，保持层级但降低抢眼度。
    const QColor neutral = dark ? QColor(0x81, 0x8B, 0x9C) : QColor(0x9A, 0xA2, 0xB1);
    const qreal t = 0.15;
    return QColor(static_cast<int>(functional.red() * (1.0 - t) + neutral.red() * t),
                  static_cast<int>(functional.green() * (1.0 - t) + neutral.green() * t),
                  static_cast<int>(functional.blue() * (1.0 - t) + neutral.blue() * t));
}

// 监听系统配色变化（Qt 6.x ApplicationPaletteChange），动态强调色模式下刷新样式。
// 以「强调色确实变化」为门槛 + 重入保护，避免 setStyleSheet 引发的样式递归。
class SystemAccentWatcher : public QObject {
public:
    SystemAccentWatcher(MainWindow *window, std::function<ThemeMode()> modeGetter)
        : QObject(window), m_window(window), m_modeGetter(std::move(modeGetter)) {}

    bool eventFilter(QObject *watched, QEvent *event) override {
        if (watched == qApp && event->type() == QEvent::ApplicationPaletteChange && !m_applying) {
            m_applying = true;
            const ThemeMode mode = m_modeGetter ? m_modeGetter() : ThemeMode::System;
            if (mode == ThemeMode::System) {
                const Md3Palette next = PaperTheme::paletteFor(mode);
                if (next.primary != m_lastPrimary) {
                    m_lastPrimary = next.primary;
                    m_window->applyTheme(mode);
                }
            }
            m_applying = false;
        }
        return QObject::eventFilter(watched, event);
    }

private:
    MainWindow *m_window;
    std::function<ThemeMode()> m_modeGetter;
    QColor m_lastPrimary;
    bool m_applying = false;
};

}  // namespace

MainWindow::MainWindow(AppConfig *config, ModuleRegistry *registry, AlertManager *alertManager, QWidget *parent)
    : QMainWindow(parent),
      m_config(config),
      m_registry(registry),
      m_alertManager(alertManager) {
    setWindowTitle(QStringLiteral("Hajimi Desktop"));
    setWindowIcon(QIcon(QStringLiteral(":/assets/icons/hajimi_256.png")));
    resize(1180, 800);
    setMinimumSize(920, 655);

    buildUi();
    applyTheme(m_config->data().themeMode);

    connect(m_config, &AppConfig::themeModeChanged, this, &MainWindow::applyTheme);
    connect(m_config, &AppConfig::privacyShieldChanged, this, [this](bool) { updatePrivacyShieldUi(); });
    if (m_alertManager) {
        connect(m_alertManager, &AlertManager::recordsChanged, this, &MainWindow::updateAlertBadge);
    }
    updatePrivacyShieldUi();
    updateAlertBadge();
    qApp->installEventFilter(
        new SystemAccentWatcher(this, [this]() { return m_config->data().themeMode; }));
}

void MainWindow::buildUi() {
    auto *central = new QWidget(this);
    central->setObjectName(QStringLiteral("RootCentral"));
    auto *rootRow = new QHBoxLayout(central);
    rootRow->setContentsMargins(0, 0, 0, 0);
    rootRow->setSpacing(0);

    // ---------- MD3 navigation rail ----------
    auto *rail = new QWidget(central);
    rail->setObjectName(QStringLiteral("NavRail"));
    m_rail = rail;
    rail->setFixedWidth(204);
    auto *railLayout = new QVBoxLayout(rail);
    railLayout->setContentsMargins(14, 20, 14, 18);
    railLayout->setSpacing(4);

    auto *brandRow = new QHBoxLayout();
    brandRow->setSpacing(11);
    auto *iconLbl = new QLabel(rail);
    QPixmap kittenPx(QStringLiteral(":/assets/icons/hajimi_256.png"));
    if (!kittenPx.isNull()) {
        iconLbl->setPixmap(kittenPx.scaled(36, 36, Qt::KeepAspectRatio, Qt::SmoothTransformation));
    }
    iconLbl->setFixedSize(38, 38);

    auto *brandTextCol = new QVBoxLayout();
    brandTextCol->setSpacing(0);
    auto *brandName = new QLabel(QStringLiteral("Hajimi"), rail);
    brandName->setProperty("role", "section");
    brandTextCol->addWidget(brandName);

    brandRow->addWidget(iconLbl);
    brandRow->addLayout(brandTextCol, 1);
    railLayout->addLayout(brandRow);
    m_expandedOnly.append(brandName);
    m_expandedOnly.append(iconLbl);
    m_fold = Md3::textButton("收起",rail);
    m_fold->setFixedSize(56,34);
    m_fold->setShortcut(QKeySequence("Ctrl+B"));
    m_fold->setCheckable(true);
    connect(m_fold, &QPushButton::clicked, this, [this]() {setRailCompact(!m_compact);});
    brandRow->addWidget(m_fold);
    railLayout->addSpacing(8);

    m_stack = new QStackedWidget(central);
    m_stack->setObjectName(QStringLiteral("ModuleCanvas"));

    struct NavGroup {
        QString key;
        QString label;
        QList<IModule *> modules;
    };
    QList<NavGroup> groups{
        {QStringLiteral("watch"), QStringLiteral("哨塔"), {}},
        {QStringLiteral("majula"), QStringLiteral("如蜜"), {}},
        {QStringLiteral("legacy"), QStringLiteral("更多"), {}},
    };

    const auto &modules = m_registry->modules();
    for (IModule *mod : modules) {
        m_moduleIds.append(mod->id());

        QWidget *panel = mod->createPanel(m_stack);
        panel->setObjectName(mod->id());
        m_stack->addWidget(panel);

        int groupIndex = 0;
        for (int g = 0; g < groups.size(); ++g) {
            if (groups.at(g).key == mod->navGroup()) {
                groupIndex = g;
                break;
            }
        }
        groups[groupIndex].modules.append(mod);
    }

    const bool showLegacy = m_config->data().showLegacyKindleModule;
    bool firstNav = true;
    for (const NavGroup &group : groups) {
        if (group.key == QStringLiteral("legacy") && !showLegacy) {
            continue;
        }
        if (group.modules.isEmpty()) {
            continue;
        }
        // 双域分区之间留出呼吸间距，强化「中枢与哨塔 / 如蜜大本营」的边界感。
        railLayout->addSpacing(5);
        auto *groupLabel = new QLabel(group.label, rail);
        groupLabel->setProperty("role", "navGroup");
        groupLabel->setContentsMargins(17, 0, 0, 4);
        railLayout->addWidget(groupLabel);
        m_expandedOnly.append(groupLabel);
        railLayout->addSpacing(2);

        for (IModule *mod : group.modules) {
            auto *navBtn = new QPushButton(mod->title(), rail);
            navBtn->setProperty("navItem", true);
            navBtn->setToolTip(mod->title());
            navBtn->setAccessibleName(mod->title());
            navBtn->setProperty("active", firstNav);
            navBtn->setCursor(Qt::PointingHandCursor);
            navBtn->setIconSize(QSize(20, 20));
            navBtn->setMinimumHeight(42);
            const QString targetId = mod->id();
            connect(navBtn, &QPushButton::clicked, this, [this, targetId]() { selectModuleById(targetId); });
            m_navButtons.append(navBtn);
            m_navModuleIds.append(mod->id());
            m_moduleIconNames.append(iconNameForModule(mod->id()));
            railLayout->addWidget(navBtn);
            firstNav = false;
        }
    }

    railLayout->addStretch();

    // ---------- live service status ----------
    auto *statusBox = Md3::inset(rail);
    m_expandedOnly.append(statusBox);
    auto *statusLayout = new QVBoxLayout(statusBox);
    statusLayout->setContentsMargins(12, 10, 12, 10);
    statusLayout->setSpacing(4);
    auto *statusHead = new QHBoxLayout();
    statusHead->setSpacing(7);
    m_serverStatusDot = new QLabel(QStringLiteral("●"), statusBox);
    m_serverStatusDot->setStyleSheet(QStringLiteral("color: #188038; font-size: 11px;"));
    m_serverStatusText = new QLabel(QStringLiteral("本地服务运行中"), statusBox);
    m_serverStatusText->setProperty("role", "muted");
    statusHead->addWidget(m_serverStatusDot);
    statusHead->addWidget(m_serverStatusText, 1);
    statusLayout->addLayout(statusHead);

    // 告警记录入口：有活跃/未读告警时显示红底数字徽标。
    auto *alertRow = new QHBoxLayout();
    alertRow->setSpacing(6);
    m_alertHistoryBtn = Md3::textButton(QStringLiteral("告警记录"), statusBox);
    m_alertHistoryBtn->setCursor(Qt::PointingHandCursor);
    connect(m_alertHistoryBtn, &QPushButton::clicked, this, &MainWindow::openAlertHistory);
    m_alertBadge = new QLabel(QString(), statusBox);
    m_alertBadge->setAlignment(Qt::AlignCenter);
    m_alertBadge->setFixedHeight(18);
    m_alertBadge->setMinimumWidth(18);
    m_alertBadge->setVisible(false);
    alertRow->addWidget(m_alertHistoryBtn, 1, Qt::AlignLeft);
    alertRow->addWidget(m_alertBadge, 0, Qt::AlignRight);
    statusLayout->addLayout(alertRow);
    railLayout->addWidget(statusBox);
    railLayout->addSpacing(8);

    // ---------- privacy shield toggle ----------
    m_privacyShieldBtn = new QPushButton(rail);
    m_privacyShieldBtn->setCursor(Qt::PointingHandCursor);
    m_privacyShieldBtn->setMinimumHeight(38);
    m_privacyShieldBtn->setIconSize(QSize(20, 20));
    connect(m_privacyShieldBtn, &QPushButton::clicked, this, [this]() {
        m_config->setPrivacyShieldEnabled(!m_config->data().privacyShieldEnabled);
        collapseSensitiveViews();
    });
    railLayout->addWidget(m_privacyShieldBtn);
    railLayout->addSpacing(10);

    // ---------- theme switcher ----------
    auto *themeLbl = new QLabel(QStringLiteral("外观主题"), rail);
    themeLbl->setProperty("role", "caption");
    themeLbl->setContentsMargins(14, 0, 0, 0);
    m_themeCombo = new QComboBox(rail);
    m_themeCombo->addItem(QString(), static_cast<int>(ThemeMode::System));
    m_themeCombo->addItem(QString(), static_cast<int>(ThemeMode::DawnLight));
    m_themeCombo->addItem(QString(), static_cast<int>(ThemeMode::DuskDark));
    connect(m_themeCombo, QOverload<int>::of(&QComboBox::currentIndexChanged), this, [this](int idx) {
        if (idx < 0) return;
        const auto mode = static_cast<ThemeMode>(m_themeCombo->itemData(idx).toInt());
        m_config->setThemeMode(mode);
    });
    m_preferences = Md3::textButton(QStringLiteral("连接与提醒"), rail);
    connect(m_preferences, &QPushButton::clicked, this, &MainWindow::preferencesRequested);
    railLayout->addWidget(m_preferences);
    m_expandedOnly.append(m_themeCombo);
    m_expandedOnly.append(themeLbl);
    railLayout->addWidget(themeLbl);
    railLayout->addSpacing(4);
    railLayout->addWidget(m_themeCombo);

    rootRow->addWidget(rail);
    rootRow->addWidget(m_stack, 1);
    setCentralWidget(central);

    selectModuleById(m_moduleIds.value(0));
}

void MainWindow::selectModuleById(const QString &id) {
    const int idx = m_moduleIds.indexOf(id);
    if (idx < 0) return;
    const bool moduleChanged = !m_currentModuleId.isEmpty() && m_currentModuleId != id;
    if (moduleChanged) {
        // 切页即收起上一页的二维码、配对码、明文余额等临时显示态。
        collapseSensitiveViews();
    }
    m_currentModuleId = id;
    m_stack->setCurrentIndex(idx);
    const int navIdx = m_navModuleIds.indexOf(id);
    for (int i = 0; i < m_navButtons.size(); ++i) {
        m_navButtons[i]->setProperty("active", i == navIdx);
        m_navButtons[i]->style()->unpolish(m_navButtons[i]);
        m_navButtons[i]->style()->polish(m_navButtons[i]);
    }
    rebuildNavIcons(PaperTheme::paletteFor(m_config->data().themeMode));
    if (m_registry) {
        m_registry->notifyModuleActivated(id);
    }
}

void MainWindow::collapseSensitiveViews() {
    if (m_registry) {
        m_registry->collapseSensitiveDisplays();
    }
}

void MainWindow::openAlertHistory() {
    if (!m_alertManager) {
        return;
    }
    AlertHistoryDialog dialog(m_alertManager, this);
    dialog.exec();
    updateAlertBadge();
}

void MainWindow::updatePrivacyShieldUi() {
    if (!m_privacyShieldBtn) {
        return;
    }
    const bool enabled = m_config->data().privacyShieldEnabled;
    m_privacyShieldBtn->setText(enabled ? QStringLiteral("隐私护盾已开启")
                                        : QStringLiteral("隐私护盾已关闭"));
    m_privacyShieldBtn->setToolTip(m_privacyShieldBtn->text());
    m_privacyShieldBtn->setAccessibleName(m_privacyShieldBtn->text());
    if (m_compact) m_privacyShieldBtn->setText({});
    m_privacyShieldBtn->setProperty("shieldOn", enabled);
    m_privacyShieldBtn->setProperty("tonal", !enabled);
    m_privacyShieldBtn->setIcon(Md3::lineIcon(enabled ? QStringLiteral("shield") : QStringLiteral("shieldOff"),
                                              navIconColor(QStringLiteral("shield"),
                                                           PaperTheme::paletteFor(m_config->data().themeMode).isDark,
                                                           enabled),
                                              20));
    m_privacyShieldBtn->style()->unpolish(m_privacyShieldBtn);
    m_privacyShieldBtn->style()->polish(m_privacyShieldBtn);
}

void MainWindow::updateAlertBadge() {
    if (!m_alertBadge) {
        return;
    }
    const int unread = m_alertManager ? m_alertManager->unreadCount() : 0;
    const int active = m_alertManager ? m_alertManager->activeCount() : 0;
    const int shown = qMax(unread, active);
    m_alertBadge->setVisible(shown > 0);
    m_alertBadge->setText(shown > 99 ? QStringLiteral("99+") : QString::number(shown));
    m_alertBadge->setStyleSheet(
        QStringLiteral("QLabel { background-color: #D93025; color: #FFFFFF; border-radius: 9px;"
                       " font-size: 11px; font-weight: 700; padding: 0px 6px; }"));
    if (m_alertHistoryBtn) {
        m_alertHistoryBtn->setText(shown > 0 ? QStringLiteral("告警记录 (%1)").arg(shown)
                                            : QStringLiteral("告警记录"));
    }
}

ThemeMode MainWindow::currentThemeMode() const {
    return m_config ? m_config->data().themeMode : ThemeMode::System;
}

void MainWindow::updateThemeLabels() {
    if (!m_themeCombo) return;
    m_themeCombo->setItemText(0, QStringLiteral("跟随系统"));
    m_themeCombo->setItemText(1, QStringLiteral("晨纸浅色"));
    m_themeCombo->setItemText(2, QStringLiteral("暮墨深色"));
}

void MainWindow::rebuildNavIcons(const Md3Palette &palette) {
    for (int i = 0; i < m_navButtons.size(); ++i) {
        const bool active = m_navButtons.at(i)->property("active").toBool();
        const QString iconName = m_moduleIconNames.value(i);
        m_navButtons.at(i)->setIcon(
            Md3::lineIcon(iconName, navIconColor(iconName, palette.isDark, active), 20));
    }
    if (m_alertHistoryBtn)
        m_alertHistoryBtn->setIcon(Md3::lineIcon("bell", navIconColor("bell", palette.isDark, true), 18));
    if (m_privacyShieldBtn) {
        const bool enabled = m_config->data().privacyShieldEnabled;
        m_privacyShieldBtn->setIcon(Md3::lineIcon(enabled ? QStringLiteral("shield") : QStringLiteral("shieldOff"),
                                                  navIconColor(QStringLiteral("shield"), palette.isDark, enabled),
                                                  20));
    }
}

void MainWindow::applyTheme(ThemeMode mode) {
    const Md3Palette palette = PaperTheme::paletteFor(mode);
    qApp->setStyleSheet(PaperTheme::buildStyleSheet(palette));
    PaperTheme::applyNativeTitleBar(this, palette.isDark);
    rebuildNavIcons(palette);
    updateThemeLabels();
    updatePrivacyShieldUi();

    if (m_themeCombo) {
        const int targetIdx = m_themeCombo->findData(static_cast<int>(mode));
        if (targetIdx >= 0 && targetIdx != m_themeCombo->currentIndex()) {
            m_themeCombo->blockSignals(true);
            m_themeCombo->setCurrentIndex(targetIdx);
            m_themeCombo->blockSignals(false);
        }
    }
}

void MainWindow::showServerState(bool running) {
    m_serverStatusText->setText(running ? QStringLiteral("本地服务运行中") : QStringLiteral("本地服务未启动"));
    m_serverStatusDot->setStyleSheet(running ? "color: #188038;" : "color: #C4484B;");
}

void MainWindow::setRailCompact(bool compact) {
    m_compact = compact;
    m_rail->setFixedWidth(compact ? 94 : 204);
    for (auto *widget : m_expandedOnly) widget->setVisible(!compact);
    const QString mode = compact ? QStringLiteral("展开") : QStringLiteral("收起");
    m_fold->setText(mode);
    m_fold->setToolTip(mode + QStringLiteral("导航栏  Ctrl+B"));
    m_fold->setChecked(compact);
    m_preferences->setText(compact ? QStringLiteral("设置") : QStringLiteral("连接与提醒"));
    for (auto *button : m_navButtons) {
        button->setText(compact ? QString() : button->accessibleName());
        button->setStyleSheet(compact ? "padding: 4px; text-align: center;" : "");
    }
    updatePrivacyShieldUi();
}

void MainWindow::saveLayout() {
    QSettings view(QDir(m_config->configDir()).filePath("window.ini"), QSettings::IniFormat);
    view.setValue("geometry", saveGeometry());
    view.setValue("compact", m_compact);
    view.setValue("module", m_currentModuleId);
}

void MainWindow::restoreLayout() {
    QSettings view(QDir(m_config->configDir()).filePath("window.ini"), QSettings::IniFormat);
    if (view.contains("geometry")) restoreGeometry(view.value("geometry").toByteArray());
    setRailCompact(view.value("compact", false).toBool());
    const auto id = view.value("module").toString();
    if (m_navModuleIds.contains(id)) selectModuleById(id);
}

void MainWindow::changeEvent(QEvent *event) {
    if (event->type() == QEvent::WindowStateChange && isMinimized()) {
        // 最小化到托盘时立即收起所有临时明文显示态。
        collapseSensitiveViews();
    }
    QMainWindow::changeEvent(event);
}

void MainWindow::closeEvent(QCloseEvent *event) {
    if (m_allowDirectQuit) {
        event->accept();
        return;
    }
    event->ignore();
    saveLayout();
    collapseSensitiveViews();
    hide();
    emit minimizedToTray();
}

}  // namespace hajimi
