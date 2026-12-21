#pragma once

#include "core/AlertManager.h"
#include "core/AppConfig.h"
#include "modules/ModuleRegistry.h"
#include "ui/PaperTheme.h"

#include <QComboBox>
#include <QLabel>
#include <QList>
#include <QMainWindow>
#include <QPushButton>
#include <QStackedWidget>

namespace hajimi {

class MainWindow : public QMainWindow {
    Q_OBJECT

public:
    MainWindow(AppConfig *config, ModuleRegistry *registry, AlertManager *alertManager = nullptr,
               QWidget *parent = nullptr);

    void selectModuleById(const QString &id);
    void applyTheme(ThemeMode mode);
    ThemeMode currentThemeMode() const;
    void setAllowDirectQuit(bool allow) { m_allowDirectQuit = allow; }

    /** 供告警弹窗「查看本地记录」直接打开本地告警中心。 */
    void openAlertHistory();
    void showServerState(bool running);
    void saveLayout();
    void restoreLayout();
    /** 切换页面 / 最小化到托盘时收起所有模块的临时明文显示态。 */
    void collapseSensitiveViews();

signals:
    void minimizedToTray();
    void preferencesRequested();

protected:
    void closeEvent(QCloseEvent *event) override;
    void changeEvent(QEvent *event) override;

private:
    void buildUi();
    void setRailCompact(bool compact);
    void rebuildNavIcons(const Md3Palette &palette);
    void updateThemeLabels();
    void updatePrivacyShieldUi();
    void updateAlertBadge();

    AppConfig *m_config;
    ModuleRegistry *m_registry;
    AlertManager *m_alertManager = nullptr;

    QWidget *m_rail = nullptr;
    QList<QWidget *> m_expandedOnly;
    QPushButton *m_fold = nullptr;
    QPushButton *m_preferences = nullptr;
    bool m_compact = false;
    QStackedWidget *m_stack = nullptr;
    QComboBox *m_themeCombo = nullptr;
    QLabel *m_serverStatusDot = nullptr;
    QLabel *m_serverStatusText = nullptr;
    QPushButton *m_privacyShieldBtn = nullptr;
    QPushButton *m_alertHistoryBtn = nullptr;
    QLabel *m_alertBadge = nullptr;
    QList<QPushButton *> m_navButtons;
    QStringList m_moduleIds;
    QStringList m_navModuleIds;
    QStringList m_moduleIconNames;
    QString m_currentModuleId;
    bool m_allowDirectQuit = false;
};

}  // namespace hajimi
