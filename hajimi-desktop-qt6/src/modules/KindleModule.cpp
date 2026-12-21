#include "modules/KindleModule.h"

#include "ui/Md3Widgets.h"

#include <QApplication>
#include <QCheckBox>
#include <QDateTime>
#include <QDesktopServices>
#include <QDir>
#include <QFile>
#include <QFileDialog>
#include <QFrame>
#include <QHBoxLayout>
#include <QLabel>
#include <QLineEdit>
#include <QMessageBox>
#include <QPlainTextEdit>
#include <QProgressBar>
#include <QPushButton>
#include <QScrollArea>
#include <QSet>
#include <QStandardPaths>
#include <QStringConverter>
#include <QTextStream>
#include <QUrl>
#include <QUrlQuery>
#include <QVBoxLayout>

namespace hajimi {

KindleModule::KindleModule(AppConfig *config, NotionClient *notion, QObject *parent)
    : QObject(parent), m_config(config), m_notion(notion) {}

QWidget *KindleModule::createPanel(QWidget *parent) {
    auto *scroll = new QScrollArea(parent);
    scroll->setWidgetResizable(true);
    scroll->setHorizontalScrollBarPolicy(Qt::ScrollBarAlwaysOff);

    auto *container = new QWidget(scroll);
    auto *root = new QVBoxLayout(container);
    root->setContentsMargins(26, 22, 26, 26);
    root->setSpacing(16);

    auto *headerCol = new QVBoxLayout();
    headerCol->setSpacing(3);
    headerCol->addWidget(Md3::title(QStringLiteral("KPW6 摘录回流"), container));
    headerCol->addWidget(Md3::label(QStringLiteral("自动扫描挂载盘符  |  内容哈希去重  |  一键写入 Notion 灵感库"),
                                    QStringLiteral("muted"), container));
    root->addLayout(headerCol);

    // Source card
    auto *sourceCard = Md3::card(container);
    auto *sourceLayout = new QVBoxLayout(sourceCard);
    sourceLayout->setContentsMargins(22, 18, 22, 18);
    sourceLayout->setSpacing(10);
    sourceLayout->addWidget(Md3::section(QStringLiteral("Clippings 来源"), sourceCard));
    m_sourceLabel = Md3::label(QStringLiteral("尚未选择 My Clippings.txt"), QStringLiteral("monoMuted"), sourceCard);
    m_sourceLabel->setWordWrap(true);
    sourceLayout->addWidget(m_sourceLabel);

    auto *sourceBtnRow = new QHBoxLayout();
    sourceBtnRow->setSpacing(9);
    auto *scanBtn = Md3::filledButton(QStringLiteral("扫描挂载盘符"), sourceCard);
    connect(scanBtn, &QPushButton::clicked, this, &KindleModule::refreshDetectedDrives);
    auto *pickBtn = Md3::tonalButton(QStringLiteral("选择本地文件"), sourceCard);
    connect(pickBtn, &QPushButton::clicked, this, [this]() {
        const QString path = QFileDialog::getOpenFileName(
            m_panel, QStringLiteral("选择 My Clippings.txt"), QString(),
            QStringLiteral("Kindle 摘录文件 (My Clippings.txt);;文本文件 (*.txt);;所有文件 (*)"));
        if (!path.isEmpty()) {
            loadFromPath(path);
        }
    });
    sourceBtnRow->addWidget(scanBtn);
    sourceBtnRow->addWidget(pickBtn);
    sourceBtnRow->addStretch();
    sourceLayout->addLayout(sourceBtnRow);
    root->addWidget(sourceCard);

    // Clippings list card
    auto *listCard = Md3::card(container);
    auto *listOuter = new QVBoxLayout(listCard);
    listOuter->setContentsMargins(22, 18, 22, 18);
    listOuter->setSpacing(10);

    auto *listHead = new QHBoxLayout();
    auto *listTitleCol = new QVBoxLayout();
    listTitleCol->setSpacing(2);
    listTitleCol->addWidget(Md3::section(QStringLiteral("解析出的书摘"), listCard));
    m_progressLabel = Md3::label(QStringLiteral("尚未解析"), QStringLiteral("caption"), listCard);
    listTitleCol->addWidget(m_progressLabel);
    listHead->addLayout(listTitleCol, 1);
    auto *selectAllBtn = Md3::textButton(QStringLiteral("全选"), listCard);
    connect(selectAllBtn, &QPushButton::clicked, this, [this]() {
        for (KindleSelectableClipping &item : m_items) {
            item.selected = true;
        }
        rebuildClippingList();
    });
    auto *selectNoneBtn = Md3::textButton(QStringLiteral("取消全选"), listCard);
    connect(selectNoneBtn, &QPushButton::clicked, this, [this]() {
        for (KindleSelectableClipping &item : m_items) {
            item.selected = false;
        }
        rebuildClippingList();
    });
    listHead->addWidget(selectAllBtn, 0, Qt::AlignTop);
    listHead->addWidget(selectNoneBtn, 0, Qt::AlignTop);
    listOuter->addLayout(listHead);

    m_filterEdit = new QLineEdit(listCard);
    m_filterEdit->setPlaceholderText(QStringLiteral("按书名过滤，例如：沉思录"));
    connect(m_filterEdit, &QLineEdit::textChanged, this, [this]() { rebuildClippingList(); });
    listOuter->addWidget(m_filterEdit);

    m_clippingLayout = new QVBoxLayout();
    m_clippingLayout->setSpacing(7);
    listOuter->addLayout(m_clippingLayout);

    m_writeProgress = Md3::progressBar(QStringLiteral("accent"), listCard);
    m_writeProgress->setVisible(false);
    listOuter->addWidget(m_writeProgress);

    auto *writeRow = new QHBoxLayout();
    auto *writeBtn = Md3::filledButton(QStringLiteral("写入 Notion 灵感库"), listCard);
    connect(writeBtn, &QPushButton::clicked, this, &KindleModule::writeSelectedToNotion);
    writeRow->addWidget(writeBtn);
    writeRow->addStretch();
    listOuter->addLayout(writeRow);
    root->addWidget(listCard);

    // Send to Kindle card
    auto *sendCard = Md3::card(container);
    auto *sendLayout = new QVBoxLayout(sendCard);
    sendLayout->setContentsMargins(22, 18, 22, 18);
    sendLayout->setSpacing(10);
    sendLayout->addWidget(Md3::section(QStringLiteral("推送文本到 Kindle"), sendCard));
    sendLayout->addWidget(Md3::label(
        QStringLiteral("填写标题与正文后保存为规范 .txt，可通过系统默认邮件客户端发送到 Kindle 邮箱。"),
        QStringLiteral("muted"), sendCard));

    m_titleEdit = new QLineEdit(sendCard);
    m_titleEdit->setPlaceholderText(QStringLiteral("文档标题"));
    m_bodyEdit = new QPlainTextEdit(sendCard);
    m_bodyEdit->setPlaceholderText(QStringLiteral("正文内容"));
    m_bodyEdit->setFixedHeight(92);
    m_kindleEmailEdit = new QLineEdit(sendCard);
    m_kindleEmailEdit->setPlaceholderText(QStringLiteral("Kindle 接收邮箱，例如 name@kindle.com"));
    m_kindleEmailEdit->setText(m_config->data().kindle.kindleEmail);
    sendLayout->addWidget(m_titleEdit);
    sendLayout->addWidget(m_bodyEdit);
    sendLayout->addWidget(m_kindleEmailEdit);

    auto *sendRow = new QHBoxLayout();
    auto *saveBtn = Md3::tonalButton(QStringLiteral("保存为 .txt"), sendCard);
    connect(saveBtn, &QPushButton::clicked, this, [this]() {
        const QString title = m_titleEdit->text().trimmed();
        if (title.isEmpty()) {
            QMessageBox::information(m_panel, QStringLiteral("缺少标题"),
                                     QStringLiteral("请先填写文档标题，用于生成文件名与邮件主题。"));
            return;
        }
        QString dir = m_config->data().kindle.sendToKindleDir;
        if (dir.isEmpty()) {
            dir = QStandardPaths::writableLocation(QStandardPaths::DocumentsLocation);
        }
        QDir().mkpath(dir);
        QString safe = title;
        for (const QChar &ch : QStringLiteral("\\/:*?\"<>|")) {
            safe.remove(ch);
        }
        const QString path = QDir(dir).filePath(safe + QStringLiteral(".txt"));
        QFile file(path);
        if (!file.open(QIODevice::WriteOnly | QIODevice::Text)) {
            QMessageBox::warning(m_panel, QStringLiteral("保存失败"), file.errorString());
            return;
        }
        QTextStream out(&file);
        out.setEncoding(QStringConverter::Utf8);
        out << title << "\n\n" << m_bodyEdit->toPlainText();
        file.close();

        KindleConfig cfg = m_config->data().kindle;
        cfg.sendToKindleDir = dir;
        m_config->setKindleConfig(cfg);
        QMessageBox::information(m_panel, QStringLiteral("已保存"),
                                 QStringLiteral("文件已保存到：\n%1").arg(QDir::toNativeSeparators(path)));
    });
    auto *mailBtn = Md3::filledButton(QStringLiteral("用邮件客户端发送"), sendCard);
    connect(mailBtn, &QPushButton::clicked, this, &KindleModule::sendToKindle);
    sendRow->addWidget(saveBtn);
    sendRow->addWidget(mailBtn);
    sendRow->addStretch();
    sendLayout->addLayout(sendRow);
    root->addWidget(sendCard);
    root->addStretch();

    scroll->setWidget(container);
    m_panel = scroll;

    connect(m_notion, &NotionClient::pageCreated, this,
            [this](bool ok, const QString &, const QString &error) {
                if (ok) {
                    ++m_writtenCount;
                } else {
                    ++m_failedCount;
                    Q_UNUSED(error);
                }
                --m_pendingWrites;
                updateProgress();
            });

    m_kindleEmailEdit->setText(m_config->data().kindle.kindleEmail);
    if (!m_config->data().kindle.lastClippingsPath.isEmpty()
        && QFile::exists(m_config->data().kindle.lastClippingsPath)) {
        loadFromPath(m_config->data().kindle.lastClippingsPath);
    } else {
        rebuildClippingList();
    }
    return scroll;
}

void KindleModule::refreshDetectedDrives() {
    const QStringList found = KindleClippingsParser::findMountedClippingsFiles();
    if (found.isEmpty()) {
        m_sourceLabel->setText(QStringLiteral("未在 D: 到 Z: 盘符检测到 documents\\My Clippings.txt，请用 USB 连接 Kindle 或手动选择文件。"));
        return;
    }
    loadFromPath(found.first());
    if (found.size() > 1) {
        m_sourceLabel->setText(QStringLiteral("共发现 %1 个 Clippings 文件，已载入 %2")
                                   .arg(found.size())
                                   .arg(QDir::toNativeSeparators(found.first())));
    }
}

void KindleModule::loadFromPath(const QString &path) {
    QString error;
    const QList<KindleClipping> parsed = KindleClippingsParser::parseFile(path, &error);
    if (!error.isEmpty()) {
        m_sourceLabel->setText(QStringLiteral("读取失败：%1").arg(error));
        return;
    }

    QSet<QString> existing;
    for (const KindleSelectableClipping &item : m_items) {
        existing.insert(item.clipping.contentHash);
    }

    int added = 0;
    for (const KindleClipping &clipping : parsed) {
        if (existing.contains(clipping.contentHash)) {
            continue;
        }
        existing.insert(clipping.contentHash);
        KindleSelectableClipping item;
        item.clipping = clipping;
        item.selected = true;
        m_items.append(item);
        ++added;
    }

    KindleConfig cfg = m_config->data().kindle;
    cfg.lastClippingsPath = path;
    m_config->setKindleConfig(cfg);

    m_sourceLabel->setText(QStringLiteral("%1\n新增 %2 条，累计 %3 条（已按内容哈希去重）")
                               .arg(QDir::toNativeSeparators(path))
                               .arg(added)
                               .arg(m_items.size()));
    rebuildClippingList();
}

QList<KindleClipping> KindleModule::parsedClippings() const {
    QList<KindleClipping> out;
    for (const KindleSelectableClipping &item : m_items) {
        out.append(item.clipping);
    }
    return out;
}

void KindleModule::rebuildClippingList() {
    if (!m_clippingLayout) return;
    while (QLayoutItem *item = m_clippingLayout->takeAt(0)) {
        if (QWidget *w = item->widget()) w->deleteLater();
        delete item;
    }

    const QString filter = m_filterEdit ? m_filterEdit->text().trimmed() : QString();
    int visible = 0;
    int selected = 0;
    for (int i = 0; i < m_items.size(); ++i) {
        if (m_items.at(i).selected) ++selected;
        const KindleClipping &c = m_items.at(i).clipping;
        if (!filter.isEmpty() && !c.bookTitle.contains(filter, Qt::CaseInsensitive)
            && !c.author.contains(filter, Qt::CaseInsensitive)) {
            continue;
        }
        ++visible;

        auto *rowFrame = Md3::inset();
        auto *row = new QHBoxLayout(rowFrame);
        row->setContentsMargins(13, 8, 11, 8);
        row->setSpacing(10);

        auto *check = new QCheckBox(rowFrame);
        check->setChecked(m_items.at(i).selected);
        const int index = i;
        connect(check, &QCheckBox::toggled, this, [this, index](bool checked) {
            if (index >= 0 && index < m_items.size()) {
                m_items[index].selected = checked;
                m_writeProgress->setVisible(false);
                int count = 0;
                for (const KindleSelectableClipping &item : m_items) {
                    if (item.selected) ++count;
                }
                m_progressLabel->setText(QStringLiteral("已解析 %1 条，已勾选 %2 条").arg(m_items.size()).arg(count));
            }
        });
        row->addWidget(check);

        auto *textCol = new QVBoxLayout();
        textCol->setSpacing(3);
        auto *bookLbl = new QLabel(
            c.author.isEmpty() ? c.bookTitle : QStringLiteral("%1  |  %2").arg(c.bookTitle, c.author), rowFrame);
        bookLbl->setProperty("role", "section");
        QString preview = c.content.simplified();
        if (preview.size() > 150) preview = preview.left(150) + QStringLiteral("…");
        auto *previewLbl = new QLabel(preview, rowFrame);
        previewLbl->setProperty("role", "muted");
        previewLbl->setWordWrap(true);
        textCol->addWidget(bookLbl);
        textCol->addWidget(previewLbl);
        if (!c.locationLabel.isEmpty() || !c.addedAt.isEmpty()) {
            auto *metaLbl = new QLabel(
                QStringList{c.locationLabel, c.addedAt}.join(QStringLiteral("  |  ")), rowFrame);
            metaLbl->setProperty("role", "caption");
            textCol->addWidget(metaLbl);
        }
        row->addLayout(textCol, 1);
        m_clippingLayout->addWidget(rowFrame);
    }

    if (visible == 0) {
        m_clippingLayout->addWidget(Md3::label(
            m_items.isEmpty()
                ? QStringLiteral("尚未载入书摘。请连接 Kindle 后点击「扫描挂载盘符」，或手动选择 My Clippings.txt。")
                : QStringLiteral("当前过滤条件下没有匹配的书摘。"),
            QStringLiteral("muted")));
    }

    if (m_progressLabel) {
        m_progressLabel->setText(QStringLiteral("已解析 %1 条，已勾选 %2 条  |  当前显示 %3 条")
                                     .arg(m_items.size())
                                     .arg(selected)
                                     .arg(visible));
    }
}

void KindleModule::writeSelectedToNotion() {
    const auto &rumi = m_config->data().rumi;
    if (rumi.notionToken.trimmed().isEmpty() || rumi.ideaDatabaseId.trimmed().isEmpty()) {
        QMessageBox::warning(m_panel, QStringLiteral("未配置 Notion"),
                             QStringLiteral("请先在「如蜜桌面同步」页面配置 Notion Token 与灵感库数据库 ID。"));
        return;
    }
    QList<int> targets;
    for (int i = 0; i < m_items.size(); ++i) {
        if (m_items.at(i).selected) {
            targets.append(i);
        }
    }
    if (targets.isEmpty()) {
        QMessageBox::information(m_panel, QStringLiteral("没有勾选书摘"),
                                 QStringLiteral("请至少勾选一条书摘后再写入 Notion。"));
        return;
    }

    m_notion->setCredentials(rumi.notionToken, rumi.ideaDatabaseId);
    m_writtenCount = 0;
    m_failedCount = 0;
    m_pendingWrites = targets.size();
    m_writeProgress->setVisible(true);
    m_writeProgress->setRange(0, targets.size());
    m_writeProgress->setValue(0);
    m_progressLabel->setText(QStringLiteral("正在写入 %1 条书摘...").arg(targets.size()));

    for (int index : targets) {
        KindleSelectableClipping &item = m_items[index];
        const KindleClipping &c = item.clipping;
        QString body = c.content;
        QStringList meta;
        if (!c.locationLabel.isEmpty()) meta.append(c.locationLabel);
        if (!c.addedAt.isEmpty()) meta.append(c.addedAt);
        if (!meta.isEmpty()) {
            body += QStringLiteral("\n\n") + meta.join(QStringLiteral("  |  "));
        }
        const QString title = QStringLiteral("%1  <<%2").arg(
            c.bookTitle, QDateTime::currentDateTime().toString(QStringLiteral("yyyy-MM-dd")));
        m_notion->createKindlePage(title, {QStringLiteral("Kindle")}, body);
        item.parseStatus = QStringLiteral("written");
    }
}

void KindleModule::updateProgress() {
    if (!m_writeProgress) return;
    const int total = m_writtenCount + m_failedCount;
    m_writeProgress->setValue(total);
    if (m_pendingWrites > 0) {
        m_progressLabel->setText(QStringLiteral("写入中  |  成功 %1  |  失败 %2  |  剩余 %3")
                                     .arg(m_writtenCount)
                                     .arg(m_failedCount)
                                     .arg(m_pendingWrites));
        return;
    }
    m_progressLabel->setText(QStringLiteral("写入完成  |  成功 %1 条  |  失败 %2 条")
                                 .arg(m_writtenCount)
                                 .arg(m_failedCount));
    m_writeProgress->setVisible(false);
}

void KindleModule::sendToKindle() {
    QString email = m_kindleEmailEdit->text().trimmed();
    if (email.isEmpty()) {
        QMessageBox::warning(m_panel, QStringLiteral("缺少 Kindle 邮箱"),
                             QStringLiteral("请在下方填写 Kindle 接收邮箱，例如 name@kindle.com。"));
        return;
    }
    KindleConfig cfg = m_config->data().kindle;
    cfg.kindleEmail = email;
    m_config->setKindleConfig(cfg);

    const QString title = m_titleEdit->text().trimmed();
    const QString subject = title.isEmpty() ? QStringLiteral("Hajimi Desktop 文本推送") : title;
    QUrl mailto(QStringLiteral("mailto:") + email);
    QUrlQuery query;
    query.addQueryItem(QStringLiteral("subject"), subject);
    query.addQueryItem(QStringLiteral("body"), m_bodyEdit->toPlainText());
    mailto.setQuery(query);
    QDesktopServices::openUrl(mailto);
}

}  // namespace hajimi
