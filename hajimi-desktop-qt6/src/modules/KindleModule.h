#pragma once

#include "core/AppConfig.h"
#include "core/KindleClippingsParser.h"
#include "core/NotionClient.h"
#include "modules/IModule.h"

#include <QList>
#include <QString>

class QLabel;
class QLineEdit;
class QPlainTextEdit;
class QProgressBar;
class QPushButton;
class QVBoxLayout;

namespace hajimi {

struct KindleSelectableClipping {
    KindleClipping clipping;
    bool selected = true;
    QString parseStatus;  // pending | written | failed | skipped
};

/**
 * "KPW6 摘录回流": scans mounted Kindle volumes for `documents\\My Clippings.txt`, parses and
 * de-duplicates highlights, then batch-writes them into the Notion idea/knowledge database with a
 * `Kindle` tag. Also provides a Send-to-Kindle compose area.
 */
class KindleModule : public QObject, public IModule {
    Q_OBJECT

public:
    KindleModule(AppConfig *config, NotionClient *notion, QObject *parent = nullptr);

    QString id() const override { return QStringLiteral("kindle"); }
    QString title() const override { return QStringLiteral("KPW6 摘录回流"); }
    QString subtitle() const override { return QStringLiteral("Clippings 解析与 Notion 回流"); }
    bool isImplemented() const override { return true; }
    QString navGroup() const override { return QStringLiteral("legacy"); }

    QWidget *createPanel(QWidget *parent) override;

    void loadFromPath(const QString &path);
    void refreshDetectedDrives();
    QList<KindleClipping> parsedClippings() const;

private:
    void rebuildClippingList();
    void writeSelectedToNotion();
    void updateProgress();
    void sendToKindle();

    AppConfig *m_config;
    NotionClient *m_notion;

    QWidget *m_panel = nullptr;
    QLabel *m_sourceLabel = nullptr;
    QLabel *m_progressLabel = nullptr;
    QLineEdit *m_filterEdit = nullptr;
    QVBoxLayout *m_clippingLayout = nullptr;
    QProgressBar *m_writeProgress = nullptr;
    QList<KindleSelectableClipping> m_items;

    QLineEdit *m_titleEdit = nullptr;
    QPlainTextEdit *m_bodyEdit = nullptr;
    QLineEdit *m_kindleEmailEdit = nullptr;

    int m_writtenCount = 0;
    int m_failedCount = 0;
    int m_pendingWrites = 0;
};

}  // namespace hajimi
