#pragma once

#include "core/AppConfig.h"
#include "core/NotionClient.h"
#include "core/SyncUriBuilder.h"
#include "modules/IModule.h"

#include <QJsonObject>
#include <QList>
#include <QString>

class QComboBox;
class QEvent;
class QLabel;
class QLineEdit;
class QPushButton;
class QSpinBox;
class QTextEdit;
class QWidget;
class QVBoxLayout;

namespace hajimi {

class MajulaStore;
class RumiHotkeyFilter;

struct RumiTodoItem {
    QString pageId;
    QString title;
    bool done = false;
    QString checkboxProperty;
};

struct RumiCheckin {
    QString title;
    QString dateText;
    QString moodText;
    QString statusText;
};

/**
 * "如蜜桌面同步": Notion-backed today's todos (with write-back), quick idea capture and a
 * 7-day check-in summary. Configuration is persisted in `AppConfig` and never committed to Git.
 */
class RumiSyncModule : public QObject, public IModule {
    Q_OBJECT

public:
    RumiSyncModule(AppConfig *config, NotionClient *notion, QObject *parent = nullptr);
    ~RumiSyncModule() override;

    /** 注入如蜜本地加密仓库；保持旧构造方式 100% 兼容。 */
    void setMajulaStore(MajulaStore *store) { m_majulaStore = store; }

    QString id() const override { return QStringLiteral("rumi"); }
    QString title() const override { return QStringLiteral("如蜜大本营"); }
    QString subtitle() const override { return QStringLiteral("桌面整理台与本地加密速记"); }
    bool isImplemented() const override { return true; }
    QString navGroup() const override { return QStringLiteral("majula"); }

    QWidget *createPanel(QWidget *parent) override;
    void onClientCountChanged(int connectedClients) override;
    void collapseSensitiveDisplays() override;

    void refreshAll();
    void refreshLocalTimeline() { rebuildTimeline(); }
    void quickNote(QWidget * = nullptr) { showQuickCapture(); }
    QString buildSyncUri() const;

private:
    void buildMajulaDesk(QWidget *parent, QVBoxLayout *root);
    void buildSettingsCard(QWidget *parent, QVBoxLayout *root);
    void refreshTodos();
    void refreshCheckins();
    void rebuildTodoList();
    void rebuildCheckinList();
    void persistSettings();
    void updateConfigState();

    // ---- 如蜜大本营桌面整理台 ----
    void rebuildTimeline();
    void loadEditor(const QString &uuid);
    void saveEditor();
    void deleteEditorEntry();
    void exportMarkdown();
    void setSensitiveRevealed(bool revealed);
    bool isPrivacyMasked() const;
    void applyPrivacyToEditor();
    void clearEditor();

    // ---- 全局热键快速速记（Ctrl+Alt+J 唤起，Ctrl+Enter 保存，Esc 取消）----
    void installQuickCaptureHotkey();
    void updateHotkeyHint();
    void showQuickCapture();
    void saveQuickCapture();
    bool eventFilter(QObject *watched, QEvent *event) override;

    AppConfig *m_config;
    NotionClient *m_notion;
    MajulaStore *m_majulaStore = nullptr;

    QWidget *m_panel = nullptr;
    QLabel *m_configBadge = nullptr;
    QLabel *m_todoStatus = nullptr;
    QLabel *m_checkinStatus = nullptr;
    QLabel *m_timelineStatus = nullptr;
    QVBoxLayout *m_todoLayout = nullptr;
    QVBoxLayout *m_checkinLayout = nullptr;
    QVBoxLayout *m_timelineLayout = nullptr;

    QLineEdit *m_searchEdit = nullptr;
    QComboBox *m_searchTagFilter = nullptr;
    QPushButton *m_revealBtn = nullptr;
    QPushButton *m_quickCaptureBtn = nullptr;
    QLabel *m_hotkeyHint = nullptr;

    QLineEdit *m_editorTitle = nullptr;
    QComboBox *m_editorTag = nullptr;
    QSpinBox *m_moodSpin = nullptr;
    QSpinBox *m_energySpin = nullptr;
    QTextEdit *m_editorContent = nullptr;
    QTextEdit *m_editorWellness = nullptr;
    QPushButton *m_saveEntryBtn = nullptr;
    QPushButton *m_deleteEntryBtn = nullptr;
    QString m_editingUuid;
    bool m_revealSensitive = false;

    QLineEdit *m_tokenEdit = nullptr;
    QLineEdit *m_todoDbEdit = nullptr;
    QLineEdit *m_ideaDbEdit = nullptr;
    QLineEdit *m_checkinDbEdit = nullptr;
    QLineEdit *m_ideaTitleEdit = nullptr;
    QTextEdit *m_ideaBodyEdit = nullptr;
    QWidget *m_form = nullptr;
    QPushButton *m_toggleBtn = nullptr;

    QList<RumiTodoItem> m_todos;
    QList<RumiCheckin> m_checkins;
    bool m_settingsOpen = false;

    QWidget *m_quickCapture = nullptr;
    QTextEdit *m_quickCaptureEdit = nullptr;
    RumiHotkeyFilter *m_hotkeyFilter = nullptr;
    bool m_hotkeyRegistered = false;
};

}  // namespace hajimi
