#pragma once

#include <QList>
#include <QString>
#include <QStringList>

namespace hajimi {

struct KindleClipping {
    QString bookTitle;
    QString author;
    QString locationLabel;
    QString addedAt;
    QString content;
    QString contentHash;

    bool isValid() const { return !content.trimmed().isEmpty(); }
};

/**
 * Pure C++17 parser for Amazon Kindle's `My Clippings.txt` (Kindle Paperwhite 6 export).
 *
 * Format per entry:
 *   书名 (作者)                      <- title line
 *   - 您在第 123 页（位置 #1234）的标注 | 添加于 2024年1月1日星期一 下午5:00:00
 *                                    <- blank separator line
 *   摘录正文
 *   ==========                       <- entry delimiter (10 or more '=')
 *
 * Duplicates are removed by SHA-256 of the normalized excerpt body, and bookmarks / empty
 * notes are filtered out.
 */
class KindleClippingsParser {
public:
    static QList<KindleClipping> parseText(const QString &rawText);
    static QList<KindleClipping> parseFile(const QString &filePath, QString *errorMessage = nullptr);

    /** Returns candidate drive letters that currently hold `documents\\My Clippings.txt`. */
    static QStringList findMountedClippingsFiles();

    static QString contentHash(const QString &content);
    static void deduplicate(QList<KindleClipping> &clippings);
};

}  // namespace hajimi
