#include "modules/RumiSyncModule.h"

#include "core/MajulaStore.h"
#include "ui/Md3Widgets.h"
#include "ui/QrDialog.h"

#include <QAbstractNativeEventFilter>
#include <QApplication>
#include <QCheckBox>
#include <QClipboard>
#include <QComboBox>
#include <QDate>
#include <QDateTime>
#include <QDir>
#include <QEvent>
#include <QFile>
#include <QFileDialog>
#include <QSaveFile>
#include <QFrame>
#include <QGuiApplication>
#include <QHBoxLayout>
#include <QKeyEvent>
#include <QJsonArray>
#include <QLabel>
#include <QLineEdit>
#include <QMessageBox>
#include <QPushButton>
#include <QScreen>
#include <QScrollArea>
#include <QSpinBox>
#include <QTextEdit>
#include <QVBoxLayout>

#include <functional>

#ifdef Q_OS_WIN
#include <windows.h>
#endif

namespace hajimi {

namespace {

constexpr const char *kCheckboxCandidates[] = {"Done", "完成", "Completed", "已完成", "是否完成", "Status"};

constexpr int kQuickCaptureHotkeyId = 0x524A;  // “如蜜速记”专用热键标识

/** 快速速记输入框：Ctrl+Enter 保存、Esc 取消，其余行为与 QTextEdit 一致。 */
class QuickCaptureEdit : public QTextEdit {
public:
    using QTextEdit::QTextEdit;
    std::function<void()> saveRequested;
    std::function<void()> cancelRequested;

protected:
    void keyPressEvent(QKeyEvent *event) override {
        if ((event->key() == Qt::Key_Return || event->key() == Qt::Key_Enter)
            && (event->modifiers() & Qt::ControlModifier)) {
            if (saveRequested) saveRequested();
            return;
        }
        if (event->key() == Qt::Key_Escape) {
            if (cancelRequested) cancelRequested();
            return;
        }
        QTextEdit::keyPressEvent(event);
    }
};

}  // namespace

/** Windows 全局热键过滤器：转发 Ctrl+Alt+J（RegisterHotKey, MOD_NOREPEAT）到模块。 */
class RumiHotkeyFilter : public QAbstractNativeEventFilter {
public:
    explicit RumiHotkeyFilter(std::function<void()> onTriggered)
        : m_onTriggered(std::move(onTriggered)) {}

    bool nativeEventFilter(const QByteArray &eventType, void *message, qintptr *result) override {
#ifdef Q_OS_WIN
        if (eventType == "windows_dispatcher_MSG" || eventType == "windows_generic_MSG") {
            auto *msg = static_cast<MSG *>(message);
            if (msg->message == WM_HOTKEY
                && msg->wParam == static_cast<WPARAM>(kQuickCaptureHotkeyId)) {
                if (result) *result = 0;
                if (m_onTriggered) m_onTriggered();
                return true;
            }
        }
#else
        Q_UNUSED(eventType);
        Q_UNUSED(message);
        Q_UNUSED(result);
#endif
        return false;
    }

private:
    std::function<void()> m_onTriggered;
};

RumiSyncModule::RumiSyncModule(AppConfig *config, NotionClient *notion, QObject *parent)
    : QObject(parent), m_config(config), m_notion(notion) {
    connect(m_config, &AppConfig::configChanged, this, &RumiSyncModule::updateConfigState);
    connect(m_config, &AppConfig::privacyShieldChanged, this, [this](bool) {
        m_revealSensitive = false;
        applyPrivacyToEditor();
        rebuildTimeline();
    });
    // 构造时即注册全局热键：即使整理台尚未打开，托盘运行期间也可唤起速记。
    installQuickCaptureHotkey();
}

RumiSyncModule::~RumiSyncModule() {
#ifdef Q_OS_WIN
    if (m_hotkeyRegistered) {
        UnregisterHotKey(nullptr, kQuickCaptureHotkeyId);
        m_hotkeyRegistered = false;
    }
#endif
    if (m_hotkeyFilter) {
        if (qApp) qApp->removeNativeEventFilter(m_hotkeyFilter);
        delete m_hotkeyFilter;
        m_hotkeyFilter = nullptr;
    }
    if (m_quickCapture) {
        delete m_quickCapture;
        m_quickCapture = nullptr;
        m_quickCaptureEdit = nullptr;
    }
}

QWidget *RumiSyncModule::createPanel(QWidget *parent) {
    auto *scroll = new QScrollArea(parent);
    scroll->setWidgetResizable(true);
    scroll->setHorizontalScrollBarPolicy(Qt::ScrollBarAlwaysOff);

    auto *container = new QWidget(scroll);
    auto *root = new QVBoxLayout(container);
    root->setContentsMargins(26, 22, 26, 26);
    root->setSpacing(16);

    // Header
    auto *headerRow = new QHBoxLayout();
    auto *headerCol = new QVBoxLayout();
    headerCol->setSpacing(3);
    headerCol->addWidget(Md3::title(QStringLiteral("如蜜大本营"), container));
    headerCol->addWidget(Md3::label(QStringLiteral("桌面整理台  |  本地加密速记  |  可选 Notion 归档"),
                                    QStringLiteral("muted"), container));
    headerRow->addLayout(headerCol, 1);
    m_configBadge = Md3::badge(QStringLiteral("未配置"), QStringLiteral("warn"), container);
    headerRow->addWidget(m_configBadge, 0, Qt::AlignTop);
    auto *syncQrBtn = Md3::tonalButton(QStringLiteral("生成同步二维码"), container);
    connect(syncQrBtn, &QPushButton::clicked, this, [this]() {
        QrDialog::showPayload(m_panel, QStringLiteral("配置同步二维码"),
                              QStringLiteral("扫码导入如蜜配置"),
                              QStringLiteral("手机端扫描后即可导入 Notion Token 与三个数据库 ID，无需重复填写。"),
                              buildSyncUri());
    });
    headerRow->addWidget(syncQrBtn, 0, Qt::AlignTop);
    root->addLayout(headerRow);

    buildMajulaDesk(container, root);
    buildSettingsCard(container, root);

    // Today's todos
    auto *todoCard = Md3::card(container);
    auto *todoOuter = new QVBoxLayout(todoCard);
    todoOuter->setContentsMargins(22, 18, 22, 18);
    todoOuter->setSpacing(10);
    auto *todoHead = new QHBoxLayout();
    auto *todoTitleCol = new QVBoxLayout();
    todoTitleCol->setSpacing(2);
    todoTitleCol->addWidget(Md3::section(QStringLiteral("今日待办"), todoCard));
    m_todoStatus = Md3::label(QStringLiteral("等待刷新"), QStringLiteral("caption"), todoCard);
    todoTitleCol->addWidget(m_todoStatus);
    todoHead->addLayout(todoTitleCol, 1);
    auto *refreshTodoBtn = Md3::textButton(QStringLiteral("刷新"), todoCard);
    connect(refreshTodoBtn, &QPushButton::clicked, this, &RumiSyncModule::refreshTodos);
    todoHead->addWidget(refreshTodoBtn, 0, Qt::AlignTop);
    todoOuter->addLayout(todoHead);

    m_todoLayout = new QVBoxLayout();
    m_todoLayout->setSpacing(6);
    todoOuter->addLayout(m_todoLayout);
    root->addWidget(todoCard);

    // Quick idea capture
    auto *ideaCard = Md3::card(container);
    auto *ideaLayout = new QVBoxLayout(ideaCard);
    ideaLayout->setContentsMargins(22, 18, 22, 18);
    ideaLayout->setSpacing(10);
    ideaLayout->addWidget(Md3::section(QStringLiteral("快捷想法"), ideaCard));
    ideaLayout->addWidget(Md3::label(QStringLiteral("写下此刻的灵感，一键写入 Notion 灵感库。"),
                                      QStringLiteral("muted"), ideaCard));
    m_ideaTitleEdit = new QLineEdit(ideaCard);
    m_ideaTitleEdit->setPlaceholderText(QStringLiteral("想法标题，例如：把晨间阅读固定为 20 分钟"));
    auto *bodyEdit = new QTextEdit(ideaCard);
    bodyEdit->setPlaceholderText(QStringLiteral("补充说明（可选）"));
    bodyEdit->setFixedHeight(84);
    m_ideaBodyEdit = bodyEdit;
    ideaLayout->addWidget(m_ideaTitleEdit);
    ideaLayout->addWidget(bodyEdit);

    auto *ideaBtnRow = new QHBoxLayout();
    auto *saveIdeaBtn = Md3::filledButton(QStringLiteral("写入 Notion 灵感库"), ideaCard);
    connect(saveIdeaBtn, &QPushButton::clicked, this, [this]() {
        const QString title = m_ideaTitleEdit->text().trimmed();
        if (title.isEmpty()) {
            QMessageBox::information(m_panel, QStringLiteral("请输入想法标题"),
                                     QStringLiteral("标题为空时无法写入 Notion 灵感库。"));
            return;
        }
        if (m_config->data().rumi.ideaDatabaseId.trimmed().isEmpty()) {
            QMessageBox::warning(m_panel, QStringLiteral("未配置灵感库"),
                                 QStringLiteral("请先在上方配置区填写 Notion 灵感库数据库 ID 并保存。"));
            return;
        }
        m_notion->createIdeaPage(title, {QStringLiteral("Hajimi")}, m_ideaBodyEdit->toPlainText());
        m_ideaTitleEdit->clear();
        m_ideaBodyEdit->clear();
    });
    ideaBtnRow->addWidget(saveIdeaBtn);
    ideaBtnRow->addStretch();
    ideaLayout->addLayout(ideaBtnRow);
    root->addWidget(ideaCard);

    // Check-in overview
    auto *checkCard = Md3::card(container);
    auto *checkOuter = new QVBoxLayout(checkCard);
    checkOuter->setContentsMargins(22, 18, 22, 18);
    checkOuter->setSpacing(10);
    auto *checkHead = new QHBoxLayout();
    auto *checkTitleCol = new QVBoxLayout();
    checkTitleCol->setSpacing(2);
    checkTitleCol->addWidget(Md3::section(QStringLiteral("本周作息与情绪打卡"), checkCard));
    m_checkinStatus = Md3::label(QStringLiteral("等待刷新"), QStringLiteral("caption"), checkCard);
    checkTitleCol->addWidget(m_checkinStatus);
    checkHead->addLayout(checkTitleCol, 1);
    auto *refreshCheckBtn = Md3::textButton(QStringLiteral("刷新"), checkCard);
    connect(refreshCheckBtn, &QPushButton::clicked, this, &RumiSyncModule::refreshCheckins);
    checkHead->addWidget(refreshCheckBtn, 0, Qt::AlignTop);
    checkOuter->addLayout(checkHead);

    m_checkinLayout = new QVBoxLayout();
    m_checkinLayout->setSpacing(6);
    checkOuter->addLayout(m_checkinLayout);
    root->addWidget(checkCard);
    root->addStretch();

    scroll->setWidget(container);
    m_panel = scroll;

    // Wire Notion responses
    connect(m_notion, &NotionClient::queryFinished, this,
            [this](const QString &dbId, const NotionQueryResult &result) {
                if (dbId == m_config->data().rumi.todoDatabaseId) {
                    if (!result.ok) {
                        m_todoStatus->setText(QStringLiteral("拉取失败：%1").arg(result.errorMessage));
                        return;
                    }
                    m_todos.clear();
                    for (const QJsonObject &page : result.pages) {
                        const QJsonObject props = page.value(QStringLiteral("properties")).toObject();
                        const QString titleProp = NotionClient::findPropertyByType(props, QStringLiteral("title"));
                        RumiTodoItem item;
                        item.pageId = page.value(QStringLiteral("id")).toString();
                        item.title = NotionClient::extractPlainText(props, titleProp);
                        if (item.title.isEmpty()) {
                            item.title = QStringLiteral("未命名待办");
                        }
                        item.checkboxProperty.clear();
                        for (const char *candidate : kCheckboxCandidates) {
                            const QString name = QString::fromUtf8(candidate);
                            const QJsonObject prop = props.value(name).toObject();
                            if (prop.value(QStringLiteral("type")).toString() == QStringLiteral("checkbox")) {
                                item.checkboxProperty = name;
                                item.done = prop.value(QStringLiteral("checkbox")).toBool(false);
                                break;
                            }
                        }
                        if (item.checkboxProperty.isEmpty()) {
                            item.checkboxProperty = NotionClient::findPropertyByType(props, QStringLiteral("checkbox"));
                            if (!item.checkboxProperty.isEmpty()) {
                                item.done = NotionClient::extractCheckbox(props, item.checkboxProperty);
                            }
                        }
                        m_todos.append(item);
                    }
                    m_todoStatus->setText(QStringLiteral("已同步 %1 条待办  |  %2")
                                              .arg(m_todos.size())
                                              .arg(QDateTime::currentDateTime().toString(QStringLiteral("HH:mm:ss"))));
                    rebuildTodoList();
                } else if (dbId == m_config->data().rumi.checkinDatabaseId) {
                    if (!result.ok) {
                        m_checkinStatus->setText(QStringLiteral("拉取失败：%1").arg(result.errorMessage));
                        return;
                    }
                    m_checkins.clear();
                    const QDate cutoff = QDate::currentDate().addDays(-6);
                    for (const QJsonObject &page : result.pages) {
                        const QJsonObject props = page.value(QStringLiteral("properties")).toObject();
                        const QString titleProp = NotionClient::findPropertyByType(props, QStringLiteral("title"));
                        RumiCheckin item;
                        item.title = NotionClient::extractPlainText(props, titleProp);
                        if (item.title.isEmpty()) {
                            item.title = QStringLiteral("今日记录");
                        }
                        const QString dateProp = NotionClient::findPropertyByType(props, QStringLiteral("date"));
                        if (!dateProp.isEmpty()) {
                            const QString iso = NotionClient::extractDateStart(props, dateProp);
                            const QDate date = QDate::fromString(iso.left(10), Qt::ISODate);
                            if (date.isValid() && date < cutoff) {
                                continue;
                            }
                            item.dateText = iso.left(10);
                        }
                        for (auto it = props.begin(); it != props.end(); ++it) {
                            const QString type = it.value().toObject().value(QStringLiteral("type")).toString();
                            if (type == QStringLiteral("select") || type == QStringLiteral("multi_select")
                                || type == QStringLiteral("status")) {
                                QString value;
                                if (type == QStringLiteral("multi_select")) {
                                    QStringList names;
                                    for (const QJsonValue &v :
                                         it.value().toObject().value(QStringLiteral("multi_select")).toArray()) {
                                        names.append(v.toObject().value(QStringLiteral("name")).toString());
                                    }
                                    value = names.join(QStringLiteral(" / "));
                                } else if (type == QStringLiteral("select")) {
                                    value = it.value().toObject().value(QStringLiteral("select")).toObject()
                                                .value(QStringLiteral("name")).toString();
                                } else {
                                    value = it.value().toObject().value(QStringLiteral("status")).toObject()
                                                .value(QStringLiteral("name")).toString();
                                }
                                if (!value.isEmpty()) {
                                    item.moodText = item.moodText.isEmpty()
                                                        ? value
                                                        : item.moodText + QStringLiteral("  ") + value;
                                }
                            }
                        }
                        m_checkins.append(item);
                    }
                    m_checkinStatus->setText(QStringLiteral("最近 7 天共 %1 条记录").arg(m_checkins.size()));
                    rebuildCheckinList();
                }
            });

    connect(m_notion, &NotionClient::pageCreated, this,
            [this](bool ok, const QString &, const QString &error) {
                if (ok) {
                    m_todoStatus->setText(QStringLiteral("已写入 Notion 灵感库"));
                    refreshAll();
                } else {
                    QMessageBox::warning(m_panel, QStringLiteral("写入失败"), error);
                }
            });

    connect(m_notion, &NotionClient::pageUpdated, this,
            [this](bool ok, const QString &, const QString &error) {
                if (!ok) {
                    QMessageBox::warning(m_panel, QStringLiteral("回写失败"),
                                         QStringLiteral("无法更新 Notion 页面：%1").arg(error));
                }
                refreshTodos();
            });

    updateConfigState();
    rebuildTodoList();
    rebuildCheckinList();
    return scroll;
}

void RumiSyncModule::buildMajulaDesk(QWidget *parent, QVBoxLayout *root) {
    auto *card = Md3::card(parent);
    auto *outer = new QVBoxLayout(card);
    outer->setContentsMargins(22, 18, 22, 18);
    outer->setSpacing(12);

    outer->addWidget(Md3::section(QStringLiteral("本地加密想法时间线"), card));
    outer->addWidget(Md3::label(
        QStringLiteral("所有速记经 Windows DPAPI 加密后保存在本机 majula_vault.enc，不会上传云端。"),
        QStringLiteral("muted"), card));

    auto *toolbar = new QHBoxLayout();
    toolbar->setSpacing(8);
    m_searchEdit = new QLineEdit(card);
    m_searchEdit->setPlaceholderText(QStringLiteral("搜索标题、正文、标签或备注"));
    m_searchTagFilter = new QComboBox(card);
    m_searchTagFilter->addItems({QStringLiteral("全部"), QStringLiteral("想法"), QStringLiteral("复盘"),
                                 QStringLiteral("状态"), QStringLiteral("身体")});
    toolbar->addWidget(m_searchEdit, 2);
    toolbar->addWidget(m_searchTagFilter, 1);

    auto *newBtn = Md3::tonalButton(QStringLiteral("新建速记"), card);
    connect(newBtn, &QPushButton::clicked, this, [this]() {
        clearEditor();
        if (m_editorTitle) m_editorTitle->setFocus();
    });
    auto *exportBtn = Md3::textButton(QStringLiteral("导出 Markdown"), card);
    connect(exportBtn, &QPushButton::clicked, this, &RumiSyncModule::exportMarkdown);
    m_revealBtn = Md3::textButton(QStringLiteral("临时显露正文"), card);
    connect(m_revealBtn, &QPushButton::clicked, this,
            [this]() { setSensitiveRevealed(!m_revealSensitive); });
    toolbar->addWidget(newBtn);
    toolbar->addWidget(exportBtn);
    toolbar->addWidget(m_revealBtn);
    outer->addLayout(toolbar);

    // 全局热键快速速记入口：按钮兜底（热键冲突时仍可一键唤起），旁边提示注册状态。
    auto *quickRow = new QHBoxLayout();
    quickRow->setSpacing(8);
    m_quickCaptureBtn = Md3::tonalButton(QStringLiteral("随手记"), card);
    connect(m_quickCaptureBtn, &QPushButton::clicked, this,
            [this]() { showQuickCapture(); });
    quickRow->addWidget(m_quickCaptureBtn);
    m_hotkeyHint = Md3::label(QStringLiteral("正在注册全局热键…"), QStringLiteral("caption"), card);
    quickRow->addWidget(m_hotkeyHint, 1);
    outer->addLayout(quickRow);
    updateHotkeyHint();  // 构造期热键注册结果在此刷新

    m_timelineStatus = Md3::label(QStringLiteral("本地仓库待写入"), QStringLiteral("caption"), card);
    outer->addWidget(m_timelineStatus);
    m_timelineLayout = new QVBoxLayout();
    m_timelineLayout->setSpacing(8);
    outer->addLayout(m_timelineLayout);

    // 大屏编辑器
    auto *editor = Md3::inset();
    auto *editorLayout = new QVBoxLayout(editor);
    editorLayout->setContentsMargins(16, 12, 16, 12);
    editorLayout->setSpacing(8);
    editorLayout->addWidget(Md3::label(QStringLiteral("整理当前速记"), QStringLiteral("section"), editor));

    m_editorTitle = new QLineEdit(editor);
    m_editorTitle->setPlaceholderText(QStringLiteral("给这条想法一个温暖的标题"));
    editorLayout->addWidget(m_editorTitle);

    auto *metaRow = new QHBoxLayout();
    metaRow->setSpacing(8);
    m_editorTag = new QComboBox(editor);
    m_editorTag->addItems({QStringLiteral("想法"), QStringLiteral("复盘"), QStringLiteral("状态"),
                           QStringLiteral("身体")});
    metaRow->addWidget(Md3::label(QStringLiteral("标签"), QStringLiteral("caption"), editor));
    metaRow->addWidget(m_editorTag);
    metaRow->addSpacing(8);
    metaRow->addWidget(Md3::label(QStringLiteral("心情"), QStringLiteral("caption"), editor));
    m_moodSpin = new QSpinBox(editor);
    m_moodSpin->setRange(0, 5);
    m_moodSpin->setValue(3);
    metaRow->addWidget(m_moodSpin);
    metaRow->addWidget(Md3::label(QStringLiteral("精力"), QStringLiteral("caption"), editor));
    m_energySpin = new QSpinBox(editor);
    m_energySpin->setRange(0, 5);
    m_energySpin->setValue(3);
    metaRow->addWidget(m_energySpin);
    metaRow->addStretch();
    editorLayout->addLayout(metaRow);

    m_editorContent = new QTextEdit(editor);
    m_editorContent->setPlaceholderText(QStringLiteral("写下此刻的想法、复盘或身体状态"));
    m_editorContent->setFixedHeight(120);
    editorLayout->addWidget(m_editorContent);
    editorLayout->addWidget(Md3::label(QStringLiteral("睡眠与服药感受备注"), QStringLiteral("caption"),
                                       editor));
    m_editorWellness = new QTextEdit(editor);
    m_editorWellness->setPlaceholderText(QStringLiteral("例如：昨夜睡眠 7 小时，晨间服药后状态平稳"));
    m_editorWellness->setFixedHeight(72);
    editorLayout->addWidget(m_editorWellness);

    auto *editorButtons = new QHBoxLayout();
    m_saveEntryBtn = Md3::filledButton(QStringLiteral("保存到本地加密仓库"), editor);
    connect(m_saveEntryBtn, &QPushButton::clicked, this, &RumiSyncModule::saveEditor);
    m_deleteEntryBtn = Md3::dangerButton(QStringLiteral("软删除这条速记"), editor);
    connect(m_deleteEntryBtn, &QPushButton::clicked, this, &RumiSyncModule::deleteEditorEntry);
    editorButtons->addWidget(m_saveEntryBtn);
    editorButtons->addWidget(m_deleteEntryBtn);
    editorButtons->addStretch();
    editorLayout->addLayout(editorButtons);
    outer->addWidget(editor);

    connect(m_searchEdit, &QLineEdit::textChanged, this, [this](const QString &) { rebuildTimeline(); });
    connect(m_searchTagFilter, &QComboBox::currentTextChanged, this,
            [this](const QString &) { rebuildTimeline(); });

    root->addWidget(card);
    rebuildTimeline();
    applyPrivacyToEditor();
}

bool RumiSyncModule::isPrivacyMasked() const {
    return m_config && m_config->data().privacyShieldEnabled && !m_revealSensitive;
}

void RumiSyncModule::setSensitiveRevealed(bool revealed) {
    m_revealSensitive = revealed;
    applyPrivacyToEditor();
    rebuildTimeline();
}

void RumiSyncModule::applyPrivacyToEditor() {
    if (!m_editorContent || !m_editorWellness) {
        return;
    }
    const bool masked = isPrivacyMasked();
    if (m_editorTitle) {
        m_editorTitle->setReadOnly(masked);
        if (masked) m_editorTitle->clear();
    }
    m_editorContent->setReadOnly(masked);
    m_editorWellness->setReadOnly(masked);
    if (masked) {
        m_editorContent->setPlainText(QStringLiteral("隐私护盾已收起内容"));
        m_editorWellness->setPlainText(QStringLiteral("隐私护盾已收起内容"));
    } else {
        if (m_editingUuid.isEmpty()) {
            if (m_editorContent) m_editorContent->setPlainText(QString());
            if (m_editorWellness) m_editorWellness->setPlainText(QString());
        } else {
            loadEditor(m_editingUuid);
        }
    }
    if (m_revealBtn) {
        m_revealBtn->setText(m_revealSensitive ? QStringLiteral("收起正文")
                                               : QStringLiteral("临时显露正文"));
    }
}

void RumiSyncModule::clearEditor() {
    m_editingUuid.clear();
    if (m_editorTitle) m_editorTitle->clear();
    if (m_editorTag) m_editorTag->setCurrentIndex(0);
    if (m_moodSpin) m_moodSpin->setValue(3);
    if (m_energySpin) m_energySpin->setValue(3);
    if (m_editorContent) {
        m_editorContent->setReadOnly(isPrivacyMasked());
        m_editorContent->setPlainText(isPrivacyMasked() ? QStringLiteral("隐私护盾已收起内容")
                                                        : QString());
    }
    if (m_editorWellness) {
        m_editorWellness->setReadOnly(isPrivacyMasked());
        m_editorWellness->setPlainText(isPrivacyMasked() ? QStringLiteral("隐私护盾已收起内容")
                                                         : QString());
    }
    if (m_timelineStatus) m_timelineStatus->setText(QStringLiteral("正在新建速记，尚未写入仓库"));
}

void RumiSyncModule::loadEditor(const QString &uuid) {
    if (!m_majulaStore || !m_editorTitle) {
        return;
    }
    if (uuid.trimmed().isEmpty()) {
        clearEditor();
        return;
    }
    MajulaEntry found;
    bool exists = false;
    for (const MajulaEntry &entry : m_majulaStore->allEntries()) {
        if (entry.uuid == uuid) {
            found = entry;
            exists = true;
            break;
        }
    }
    if (!exists) {
        clearEditor();
        return;
    }

    m_editingUuid = found.uuid;
    m_editorTitle->setText(isPrivacyMasked() ? QString() : found.title);
    if (m_editorTag) {
        const int idx = m_editorTag->findText(found.tag);
        m_editorTag->setCurrentIndex(idx >= 0 ? idx : 0);
    }
    if (m_moodSpin) m_moodSpin->setValue(found.moodScore);
    if (m_energySpin) m_energySpin->setValue(found.energyScore);

    const bool masked = isPrivacyMasked();
    if (m_editorContent) {
        m_editorContent->setReadOnly(masked);
        m_editorContent->setPlainText(masked ? QStringLiteral("隐私护盾已收起内容") : found.content);
    }
    if (m_editorWellness) {
        m_editorWellness->setReadOnly(masked);
        m_editorWellness->setPlainText(masked ? QStringLiteral("隐私护盾已收起内容")
                                              : found.wellnessNote);
    }
}

void RumiSyncModule::saveEditor() {
    if (!m_majulaStore) {
        QMessageBox::warning(m_panel, QStringLiteral("仓库未就绪"),
                             QStringLiteral("本地加密仓库尚未初始化，暂时无法保存。"));
        return;
    }
    if (isPrivacyMasked()) {
        QMessageBox::information(m_panel, QStringLiteral("隐私护盾已开启"),
                                 QStringLiteral("请先点击「临时显露正文」再编辑或保存正文与备注。"));
        return;
    }
    if (!m_editorTitle || m_editorTitle->text().trimmed().isEmpty()) {
        QMessageBox::information(m_panel, QStringLiteral("缺少标题"),
                                 QStringLiteral("给这条速记写一个标题再保存。"));
        return;
    }

    MajulaEntry entry;
    entry.uuid = m_editingUuid;
    entry.title = m_editorTitle->text().trimmed();
    entry.tag = m_editorTag ? m_editorTag->currentText() : QStringLiteral("想法");
    entry.moodScore = m_moodSpin ? m_moodSpin->value() : 0;
    entry.energyScore = m_energySpin ? m_energySpin->value() : 0;
    entry.content = m_editorContent ? m_editorContent->toPlainText() : QString();
    entry.wellnessNote = m_editorWellness ? m_editorWellness->toPlainText() : QString();
    entry.updatedAtMs = QDateTime::currentMSecsSinceEpoch();
    for (const MajulaEntry &existing : m_majulaStore->allEntries()) {
        if (existing.uuid == m_editingUuid) {
            entry.createdAtMs = existing.createdAtMs;
            break;
        }
    }
    const MajulaEntry saved = m_majulaStore->upsertEntry(entry);
    if (saved.uuid.isEmpty()) {
        QMessageBox::warning(m_panel, QStringLiteral("未保存"), m_majulaStore->lastError());
        return;
    }
    m_editingUuid = saved.uuid;
    if (m_timelineStatus) {
        m_timelineStatus->setText(QStringLiteral("已保存到本地加密仓库  |  %1")
                                      .arg(QDateTime::currentDateTime().toString(
                                          QStringLiteral("HH:mm:ss"))));
    }
    rebuildTimeline();
    loadEditor(saved.uuid);
}

void RumiSyncModule::installQuickCaptureHotkey() {
    if (m_hotkeyFilter) {
        return;  // 幂等：绝不重复安装过滤器或重复注册热键。
    }
    m_hotkeyFilter = new RumiHotkeyFilter([this]() { showQuickCapture(); });
    qApp->installNativeEventFilter(m_hotkeyFilter);
#ifdef Q_OS_WIN
    // MOD_NOREPEAT：按住不放也只触发一次，避免速记窗口反复弹出。
    m_hotkeyRegistered = RegisterHotKey(nullptr, kQuickCaptureHotkeyId,
                                        MOD_CONTROL | MOD_ALT | MOD_NOREPEAT, 'J');
    updateHotkeyHint();
#endif
}

void RumiSyncModule::updateHotkeyHint() {
    if (!m_hotkeyHint) {
        return;
    }
#ifdef Q_OS_WIN
    if (m_hotkeyRegistered) {
        m_hotkeyHint->setText(QStringLiteral("Ctrl+Alt+J  ·  在任何窗口快速记录"));
    } else {
        m_hotkeyHint->setText(QStringLiteral("Ctrl+Alt+J 不可用，可直接点「随手记」"));
    }
#else
    m_hotkeyHint->setText(QStringLiteral("当前平台不支持全局热键，可点左侧按钮唤起速记窗口。"));
#endif
}

void RumiSyncModule::showQuickCapture() {
    if (!m_majulaStore || !m_majulaStore->isLoaded()) {
        QMessageBox::information(m_panel, QStringLiteral("本地仓库未就绪"),
                                 QStringLiteral("本地加密仓库尚未注入或未加载，快速速记暂不可用。"));
        return;
    }
    if (m_quickCapture) {
        // 避免重复窗口：已存在则直接唤起，草稿仍在。
        m_quickCapture->show();
        m_quickCapture->raise();
        m_quickCapture->activateWindow();
        if (m_quickCaptureEdit) m_quickCaptureEdit->setFocus();
        return;
    }

    auto *window = new QWidget(nullptr);
    window->setWindowFlags(Qt::Tool | Qt::WindowStaysOnTopHint);
    window->setWindowTitle(QStringLiteral("如蜜 · 随手记"));
    auto *col = new QVBoxLayout(window);
    col->setContentsMargins(16, 12, 16, 14);
    col->setSpacing(8);
    col->addWidget(Md3::label(
        QStringLiteral("Ctrl+Enter 保存  ·  Esc 放弃  ·  切换窗口时保留草稿"),
        QStringLiteral("caption"), window));
    auto *edit = new QuickCaptureEdit(window);
    edit->setAcceptRichText(false);
    edit->setPlaceholderText(QStringLiteral("记下一个想法…"));
    edit->setFixedHeight(180);
    col->addWidget(edit);
    auto *actions = new QHBoxLayout();
    actions->addWidget(Md3::label(QStringLiteral("仅保存在本机"), QStringLiteral("caption"), window));
    actions->addStretch();
    auto *save = Md3::filledButton(QStringLiteral("保存"), window);
    connect(save, &QPushButton::clicked, this, &RumiSyncModule::saveQuickCapture);
    actions->addWidget(save);
    col->addLayout(actions);

    m_quickCapture = window;
    m_quickCaptureEdit = edit;
    edit->saveRequested = [this]() { saveQuickCapture(); };
    edit->cancelRequested = [this, window]() {
        if (m_quickCaptureEdit) m_quickCaptureEdit->clear();  // Esc 取消本次速记
        window->hide();
    };
    window->installEventFilter(this);
#ifdef Q_OS_WIN
    SetWindowDisplayAffinity(reinterpret_cast<HWND>(window->winId()), 0x00000011);
#endif

    const QRect avail = QGuiApplication::primaryScreen()->availableGeometry();
    window->adjustSize();
    window->move(avail.right() - window->width() - 24,
                 avail.bottom() - window->height() - 24);
    window->show();
    window->activateWindow();
    edit->setFocus();
}

void RumiSyncModule::saveQuickCapture() {
    if (!m_majulaStore || !m_majulaStore->isLoaded()) {
        QMessageBox::warning(m_quickCapture, QStringLiteral("本地仓库未就绪"),
                             QStringLiteral("本地加密仓库尚未注入或未加载，速记未保存、文本保留。"));
        return;
    }
    if (!m_quickCapture || !m_quickCaptureEdit) {
        return;
    }
    const QString rawText = m_quickCaptureEdit->toPlainText();
    if (rawText.trimmed().isEmpty()) {
        m_quickCapture->hide();
        return;
    }

    const QDateTime now = QDateTime::currentDateTime();
    MajulaEntry entry;
    entry.tag = QStringLiteral("想法");
    QString title = rawText.section('\n', 0, 0).trimmed().left(30);
    if (title.isEmpty()) {
        title = QStringLiteral("快速速记 %1").arg(now.toString(QStringLiteral("HH:mm")));
    }
    entry.title = title;
    entry.content = rawText;
    entry.createdAtMs = entry.updatedAtMs = QDateTime::currentMSecsSinceEpoch();

    // 仅写入本机加密仓库；失败（lastError 非空）绝不清空输入框。
    const MajulaEntry saved = m_majulaStore->upsertEntry(entry);
    if (saved.uuid.isEmpty() || !m_majulaStore->lastError().isEmpty()) {
        QMessageBox::warning(m_quickCapture, QStringLiteral("保存失败"),
                             QStringLiteral("写入本地加密仓库失败：%1\n速记文本已保留，请重试。")
                                 .arg(m_majulaStore->lastError()));
        return;
    }

    m_quickCaptureEdit->clear();
    m_quickCapture->hide();
    if (m_timelineStatus) {
        m_timelineStatus->setText(QStringLiteral("快速速记已保存到本地加密仓库  |  %1")
                                      .arg(now.toString(QStringLiteral("HH:mm:ss"))));
    }
    rebuildTimeline();  // 立即刷新时间线，展示逻辑沿用隐私遮罩规则
}

bool RumiSyncModule::eventFilter(QObject *watched, QEvent *event) {
    if (watched == m_quickCapture && event->type() == QEvent::WindowDeactivate
        && !QApplication::activeModalWidget()) {
        // 失焦收起：窗口隐藏但草稿保留，避免内容被截屏或旁人窥视。
        m_quickCapture->hide();
    }
    return QObject::eventFilter(watched, event);
}

void RumiSyncModule::deleteEditorEntry() {
    if (!m_majulaStore || m_editingUuid.trimmed().isEmpty()) {
        return;
    }
    const auto answer = QMessageBox::question(
        m_panel, QStringLiteral("软删除速记"),
        QStringLiteral("这条速记会留下可同步的删除标记，并从时间线与导出中隐藏。继续吗？"));
    if (answer != QMessageBox::Yes) {
        return;
    }
    if (!m_majulaStore->softDeleteEntry(m_editingUuid, QDateTime::currentMSecsSinceEpoch())) {
        QMessageBox::warning(m_panel, QStringLiteral("未删除"), m_majulaStore->lastError());
        return;
    }
    clearEditor();
    rebuildTimeline();
    if (m_timelineStatus) m_timelineStatus->setText(QStringLiteral("已软删除，墓碑会参与双向同步"));
}

void RumiSyncModule::exportMarkdown() {
    if (!m_majulaStore) {
        return;
    }
    if (isPrivacyMasked()) {
        QMessageBox::information(m_panel, QStringLiteral("隐私护盾已开启"),
                                 QStringLiteral("导出会写入明文文件，请先点击「临时显露正文」。"));
        return;
    }
    const QString suggested = QDir(m_config->configDir()).filePath(QStringLiteral("majula_export.md"));
    const QString path = QFileDialog::getSaveFileName(m_panel, QStringLiteral("导出如蜜 Markdown"),
                                                      suggested,
                                                      QStringLiteral("Markdown (*.md)"));
    if (path.isEmpty()) {
        return;
    }
    QSaveFile file(path);
    if (!file.open(QIODevice::WriteOnly | QIODevice::Truncate | QIODevice::Text)) {
        QMessageBox::warning(m_panel, QStringLiteral("导出失败"), file.errorString());
        return;
    }
    const auto bytes = m_majulaStore->exportMarkdown(false).toUtf8();
    if (file.write(bytes) != bytes.size() || !file.commit()) {
        QMessageBox::warning(m_panel, QStringLiteral("导出失败"), file.errorString());
        return;
    }
    if (m_timelineStatus) {
        m_timelineStatus->setText(QStringLiteral("已导出 Markdown：%1").arg(path));
    }
}

void RumiSyncModule::rebuildTimeline() {
    if (!m_timelineLayout || !m_timelineStatus) {
        return;
    }
    while (QLayoutItem *item = m_timelineLayout->takeAt(0)) {
        if (QWidget *w = item->widget()) {
            w->hide();
            w->setParent(nullptr);
            w->deleteLater();
        }
        delete item;
    }
    if (!m_majulaStore) {
        m_timelineStatus->setText(QStringLiteral("本地加密仓库尚未初始化"));
        m_timelineLayout->addWidget(Md3::label(QStringLiteral("等待 MajulaStore 注入后即可使用。"),
                                               QStringLiteral("muted")));
        return;
    }

    const QString query = m_searchEdit ? m_searchEdit->text() : QString();
    const QString tag = m_searchTagFilter ? m_searchTagFilter->currentText() : QString();
    const QList<MajulaEntry> entries = m_majulaStore->activeEntries(query, tag);
    m_timelineStatus->setText(QStringLiteral("共 %1 条活跃速记，全部保存在本机加密仓库")
                                  .arg(entries.size()));
    if (entries.isEmpty()) {
        auto *emptyFrame = Md3::inset();
        auto *emptyCol = new QVBoxLayout(emptyFrame);
        emptyCol->setContentsMargins(16, 14, 16, 14);
        emptyCol->setSpacing(6);
        emptyCol->addWidget(Md3::label(QStringLiteral("这里还很安静"), QStringLiteral("section"),
                                       emptyFrame));
        emptyCol->addWidget(Md3::label(
            QStringLiteral("点击「新建速记」，写下此刻的心情、复盘或身体状态，它们会安稳地保存在本机加密仓库。"),
            QStringLiteral("muted"), emptyFrame));
        m_timelineLayout->addWidget(emptyFrame);
        return;
    }

    const bool masked = isPrivacyMasked();
    for (const MajulaEntry &entry : entries) {
        auto *rowFrame = Md3::inset();
        auto *row = new QVBoxLayout(rowFrame);
        row->setContentsMargins(14, 10, 14, 10);
        row->setSpacing(6);

        auto *head = new QHBoxLayout();
        auto *titleLbl = new QLabel(entry.title.trimmed().isEmpty() ? QStringLiteral("未命名速记")
                                                                     : entry.title,
                                    rowFrame);
        titleLbl->setTextFormat(Qt::PlainText);
        if (masked) titleLbl->setText(QStringLiteral("私密速记"));
        titleLbl->setProperty("role", "section");
        titleLbl->setWordWrap(true);
        head->addWidget(titleLbl, 1);
        if (!masked) {
        head->addWidget(Md3::badge(entry.tag, QStringLiteral("accent"), rowFrame));
        head->addWidget(Md3::badge(QStringLiteral("心情 %1").arg(entry.moodScore),
                                   QStringLiteral("online"), rowFrame));
        head->addWidget(Md3::badge(QStringLiteral("精力 %1").arg(entry.energyScore),
                                   QStringLiteral("warn"), rowFrame));
        }
        auto *editBtn = Md3::textButton(QStringLiteral("整理这条"), rowFrame);
        const QString uuid = entry.uuid;
        connect(editBtn, &QPushButton::clicked, this, [this, uuid]() { loadEditor(uuid); });
        head->addWidget(editBtn);
        row->addLayout(head);

        auto *preview = Md3::label(
            masked ? QStringLiteral("隐私护盾已收起内容")
                   : (entry.content.trimmed().isEmpty() ? QStringLiteral("（正文为空）")
                                                        : entry.content.simplified()),
            QStringLiteral("muted"), rowFrame);
        preview->setTextFormat(Qt::PlainText);
        preview->setWordWrap(true);
        row->addWidget(preview);

        if (!entry.wellnessNote.trimmed().isEmpty() || masked) {
            auto *note = Md3::label(
                masked ? QStringLiteral("备注：隐私护盾已收起内容")
                       : QStringLiteral("备注：%1").arg(entry.wellnessNote.simplified()),
                QStringLiteral("caption"), rowFrame);
            note->setWordWrap(true);
            row->addWidget(note);
        }
        m_timelineLayout->addWidget(rowFrame);
    }
}

void RumiSyncModule::buildSettingsCard(QWidget *parent, QVBoxLayout *root) {
    auto *card = Md3::card(parent);
    auto *layout = new QVBoxLayout(card);
    layout->setContentsMargins(22, 18, 22, 18);
    layout->setSpacing(10);

    auto *head = new QHBoxLayout();
    head->addWidget(Md3::section(QStringLiteral("可选归档：Notion 同步（默认关闭）"), card), 1);
    auto *toggleBtn = Md3::textButton(QStringLiteral("展开设置"), card);
    head->addWidget(toggleBtn);
    layout->addLayout(head);
    layout->addWidget(Md3::label(
        QStringLiteral("本地如蜜大本营不依赖 Notion。仅当你主动展开并保存后，才会把选中的灵感归档到远端；"
                       "Token 与数据库 ID 均以密码掩码显示，实际值经本机 Windows DPAPI 加密保存在用户配置目录。"),
        QStringLiteral("muted"), card));

    auto *form = new QWidget(card);
    auto *formLayout = new QVBoxLayout(form);
    formLayout->setContentsMargins(0, 4, 0, 0);
    formLayout->setSpacing(8);

    auto makeRow = [&](const QString &caption, QLineEdit *&edit, const QString &placeholder, bool password) {
        auto *col = new QVBoxLayout();
        col->setSpacing(4);
        col->addWidget(Md3::label(caption, QStringLiteral("caption"), form));
        auto *row = new QHBoxLayout();
        row->setSpacing(8);
        edit = new QLineEdit(form);
        edit->setPlaceholderText(placeholder);
        if (password) {
            edit->setEchoMode(QLineEdit::Password);
        }
        row->addWidget(edit, 1);
        if (password) {
            auto *revealBtn = Md3::textButton(QStringLiteral("显示"), form);
            connect(revealBtn, &QPushButton::clicked, form, [edit, revealBtn]() {
                const bool hidden = edit->echoMode() == QLineEdit::Password;
                edit->setEchoMode(hidden ? QLineEdit::Normal : QLineEdit::Password);
                revealBtn->setText(hidden ? QStringLiteral("隐藏") : QStringLiteral("显示"));
            });
            auto *copyBtn = Md3::textButton(QStringLiteral("复制"), form);
            connect(copyBtn, &QPushButton::clicked, form, [edit]() {
                if (auto *clipboard = QApplication::clipboard()) {
                    clipboard->setText(edit->text());
                }
            });
            row->addWidget(revealBtn);
            row->addWidget(copyBtn);
        }
        col->addLayout(row);
        formLayout->addLayout(col);
    };

    makeRow(QStringLiteral("Notion Integration Token"), m_tokenEdit, QStringLiteral("secret_ 或 ntn_ 开头"),
            true);
    makeRow(QStringLiteral("今日待办数据库 ID"), m_todoDbEdit, QStringLiteral("32 位十六进制 ID"), true);
    makeRow(QStringLiteral("灵感库数据库 ID"), m_ideaDbEdit, QStringLiteral("32 位十六进制 ID"), true);
    makeRow(QStringLiteral("打卡数据库 ID"), m_checkinDbEdit, QStringLiteral("32 位十六进制 ID"), true);

    auto *btnRow = new QHBoxLayout();
    auto *saveBtn = Md3::filledButton(QStringLiteral("保存并刷新"), form);
    connect(saveBtn, &QPushButton::clicked, form, [this]() {
        RumiNotionConfig cfg;
        cfg.notionToken = m_tokenEdit->text();
        cfg.todoDatabaseId = m_todoDbEdit->text();
        cfg.ideaDatabaseId = m_ideaDbEdit->text();
        cfg.checkinDatabaseId = m_checkinDbEdit->text();
        m_config->setRumiConfig(cfg);
        m_notion->setCredentials(cfg.notionToken, cfg.ideaDatabaseId);
        refreshAll();
    });
    btnRow->addWidget(saveBtn);
    btnRow->addStretch();
    formLayout->addLayout(btnRow);

    const bool hasConfig = !m_config->data().rumi.notionToken.trimmed().isEmpty();
    // Notion 配置卡片默认折叠：任何情况下首次进入都只展示一行摘要。
    form->setVisible(false);
    toggleBtn->setText(QStringLiteral("展开设置"));
    connect(toggleBtn, &QPushButton::clicked, form, [this, form, toggleBtn]() {
        m_settingsOpen = !form->isVisible();
        form->setVisible(m_settingsOpen);
        toggleBtn->setText(m_settingsOpen ? QStringLiteral("收起设置") : QStringLiteral("展开设置"));
        if (!m_settingsOpen) {
            collapseSensitiveDisplays();
        }
    });
    Q_UNUSED(hasConfig);

    layout->addWidget(form);
    root->addWidget(card);

    m_form = form;
    m_toggleBtn = toggleBtn;

    m_tokenEdit->setText(m_config->data().rumi.notionToken);
    m_todoDbEdit->setText(m_config->data().rumi.todoDatabaseId);
    m_ideaDbEdit->setText(m_config->data().rumi.ideaDatabaseId);
    m_checkinDbEdit->setText(m_config->data().rumi.checkinDatabaseId);
}

void RumiSyncModule::collapseSensitiveDisplays() {
    // 切页 / 最小化到托盘：收起 Notion 配置表单，强制密钥回到密码掩码，
    // 并立即恢复如蜜正文与健康备注的隐私护盾遮蔽。
    m_revealSensitive = false;
    if (m_form) {
        m_form->setVisible(false);
    }
    m_settingsOpen = false;
    if (m_toggleBtn) {
        m_toggleBtn->setText(QStringLiteral("展开设置"));
    }
    for (QLineEdit *edit : {m_tokenEdit, m_todoDbEdit, m_ideaDbEdit, m_checkinDbEdit}) {
        if (edit) {
            edit->setEchoMode(QLineEdit::Password);
        }
    }
    applyPrivacyToEditor();
    rebuildTimeline();
}

void RumiSyncModule::updateConfigState() {
    if (!m_configBadge) return;
    const auto &cfg = m_config->data().rumi;
    const bool configured = !cfg.notionToken.trimmed().isEmpty();
    if (!configured) {
        Md3::setBadgeTone(m_configBadge, QStringLiteral("warn"), QStringLiteral("未配置"));
    } else if (cfg.todoDatabaseId.isEmpty() && cfg.ideaDatabaseId.isEmpty()
               && cfg.checkinDatabaseId.isEmpty()) {
        Md3::setBadgeTone(m_configBadge, QStringLiteral("warn"), QStringLiteral("缺少数据库 ID"));
    } else {
        Md3::setBadgeTone(m_configBadge, QStringLiteral("online"), QStringLiteral("已配置"));
    }
    if (m_notion) {
        m_notion->setCredentials(cfg.notionToken, cfg.ideaDatabaseId);
    }
}

void RumiSyncModule::refreshAll() {
    refreshTodos();
    refreshCheckins();
}

void RumiSyncModule::refreshTodos() {
    if (!m_todoStatus) return;
    const QString dbId = m_config->data().rumi.todoDatabaseId.trimmed();
    if (m_config->data().rumi.notionToken.trimmed().isEmpty() || dbId.isEmpty()) {
        m_todoStatus->setText(QStringLiteral("未配置待办数据库"));
        m_todos.clear();
        rebuildTodoList();
        return;
    }
    m_todoStatus->setText(QStringLiteral("正在拉取 Notion 待办..."));
    m_notion->setCredentials(m_config->data().rumi.notionToken, m_config->data().rumi.ideaDatabaseId);
    m_notion->queryDatabase(dbId, QJsonObject(), 30);
}

void RumiSyncModule::refreshCheckins() {
    if (!m_checkinStatus) return;
    const QString dbId = m_config->data().rumi.checkinDatabaseId.trimmed();
    if (m_config->data().rumi.notionToken.trimmed().isEmpty() || dbId.isEmpty()) {
        m_checkinStatus->setText(QStringLiteral("未配置打卡数据库"));
        m_checkins.clear();
        rebuildCheckinList();
        return;
    }
    m_checkinStatus->setText(QStringLiteral("正在拉取本周打卡..."));
    m_notion->setCredentials(m_config->data().rumi.notionToken, m_config->data().rumi.ideaDatabaseId);
    m_notion->queryDatabase(dbId, QJsonObject(), 30);
}

void RumiSyncModule::rebuildTodoList() {
    if (!m_todoLayout) return;
    while (QLayoutItem *item = m_todoLayout->takeAt(0)) {
        if (QWidget *w = item->widget()) w->deleteLater();
        delete item;
    }
    if (m_todos.isEmpty()) {
        m_todoLayout->addWidget(Md3::label(
            QStringLiteral("待办清单空空的，刚刚好。在 Notion 待办库新增条目，或点一下右上角刷新即可同步过来。"),
            QStringLiteral("muted")));
        return;
    }
    for (const RumiTodoItem &todo : m_todos) {
        auto *rowFrame = Md3::inset();
        auto *row = new QHBoxLayout(rowFrame);
        row->setContentsMargins(13, 7, 11, 7);
        row->setSpacing(10);

        auto *check = new QCheckBox(todo.title, rowFrame);
        check->setChecked(todo.done);
        check->setCursor(Qt::PointingHandCursor);
        check->setEnabled(!todo.checkboxProperty.isEmpty() && !todo.pageId.isEmpty());
        const QString pageId = todo.pageId;
        const QString propName = todo.checkboxProperty;
        connect(check, &QCheckBox::toggled, this, [this, pageId, propName](bool checked) {
            if (propName.isEmpty() || pageId.isEmpty()) {
                return;
            }
            m_notion->updatePageCheckbox(pageId, propName, checked);
        });
        row->addWidget(check, 1);

        if (todo.checkboxProperty.isEmpty()) {
            row->addWidget(Md3::badge(QStringLiteral("只读"), QStringLiteral("warn"), rowFrame));
        }
        m_todoLayout->addWidget(rowFrame);
    }
}

void RumiSyncModule::rebuildCheckinList() {
    if (!m_checkinLayout) return;
    while (QLayoutItem *item = m_checkinLayout->takeAt(0)) {
        if (QWidget *w = item->widget()) w->deleteLater();
        delete item;
    }
    if (m_checkins.isEmpty()) {
        m_checkinLayout->addWidget(Md3::label(
            QStringLiteral("还没有打卡记录。若尚未配置打卡数据库，在上方填入数据库 ID 并保存，再轻轻一点刷新即可。"),
            QStringLiteral("muted")));
        return;
    }
    for (const RumiCheckin &item : m_checkins) {
        auto *rowFrame = Md3::inset();
        auto *row = new QHBoxLayout(rowFrame);
        row->setContentsMargins(13, 7, 11, 7);
        row->setSpacing(10);
        auto *dateBadge = Md3::badge(item.dateText.isEmpty() ? QStringLiteral("未知日期") : item.dateText,
                                     QStringLiteral("accent"), rowFrame);
        auto *titleLbl = new QLabel(item.title, rowFrame);
        titleLbl->setProperty("role", "section");
        row->addWidget(dateBadge);
        row->addWidget(titleLbl, 1);
        if (!item.moodText.isEmpty()) {
            row->addWidget(Md3::badge(item.moodText, QStringLiteral("online"), rowFrame));
        }
        m_checkinLayout->addWidget(rowFrame);
    }
}

QString RumiSyncModule::buildSyncUri() const {
    QJsonObject payload;
    payload.insert(QStringLiteral("notion_token"), m_config->data().rumi.notionToken);
    payload.insert(QStringLiteral("todo_db"), m_config->data().rumi.todoDatabaseId);
    payload.insert(QStringLiteral("idea_db"), m_config->data().rumi.ideaDatabaseId);
    payload.insert(QStringLiteral("checkin_db"), m_config->data().rumi.checkinDatabaseId);
    return SyncUriBuilder::buildSyncUri(QStringLiteral("rumi"), payload);
}

void RumiSyncModule::onClientCountChanged(int connectedClients) {
    Q_UNUSED(connectedClients);
}

}  // namespace hajimi
