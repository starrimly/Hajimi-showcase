#include "core/KindleClippingsParser.h"

#include <QCryptographicHash>
#include <QDir>
#include <QFile>
#include <QFileInfo>
#include <QRegularExpression>
#include <QSet>
#include <QTextStream>

namespace hajimi {

namespace {

QString normalizeWhitespace(const QString &text) {
    QString normalized = text;
    normalized.remove(QChar(0xFEFF));   // BOM
    normalized.remove(QChar(0x0000));
    normalized.replace(QChar(0x00A0), QLatin1Char(' '));
    normalized.replace(QStringLiteral("\r\n"), QStringLiteral("\n"));
    normalized.replace(QLatin1Char('\r'), QLatin1Char('\n'));
    return normalized;
}

/** Splits "书名 (作者)" into the title and author halves. */
void splitTitleAndAuthor(const QString &line, QString *title, QString *author) {
    QString working = line.trimmed();
    // Kindle uses ASCII parentheses for the author on most locales, full-width on zh-CN.
    const int fullWidth = working.lastIndexOf(QChar(0xFF08));
    const int ascii = working.lastIndexOf(QLatin1Char('('));
    int openPos = qMax(fullWidth, ascii);
    int closePos = working.lastIndexOf(QChar(0xFF09));
    closePos = qMax(closePos, working.lastIndexOf(QLatin1Char(')')));
    if (openPos > 0 && closePos > openPos) {
        *author = working.mid(openPos + 1, closePos - openPos - 1).trimmed();
        *title = working.left(openPos).trimmed();
    } else {
        *title = working;
        author->clear();
    }
    title->remove(QStringLiteral("\uFEFF"));
}

QString extractLocation(const QString &metaLine) {
    // Matches "位置 #1234", "location 1234-1235", "第 12 页" and fullwidth variants.
    const QRegularExpression locationRe(
        QStringLiteral("(位置|location|Location)\\s*#?\\s*([0-9]+(?:\\s*[-~–]\\s*[0-9]+)?)"),
        QRegularExpression::CaseInsensitiveOption);
    auto match = locationRe.match(metaLine);
    if (match.hasMatch()) {
        return QStringLiteral("位置 %1").arg(match.captured(2).remove(QLatin1Char(' ')));
    }
    const QRegularExpression pageRe(QStringLiteral("(第\\s*[0-9]+\\s*页|page\\s*[0-9]+)"),
                                    QRegularExpression::CaseInsensitiveOption);
    match = pageRe.match(metaLine);
    if (match.hasMatch()) {
        return match.captured(1).trimmed();
    }
    return QString();
}

QString extractAddedAt(const QString &metaLine) {
    const QRegularExpression addedRe(QStringLiteral("(添加于|Added on)\\s*(.+)"),
                                     QRegularExpression::CaseInsensitiveOption);
    const auto match = addedRe.match(metaLine);
    if (match.hasMatch()) {
        return match.captured(2).trimmed();
    }
    return QString();
}

bool isBookmarkOrEmpty(const QString &metaLine, const QString &body) {
    if (metaLine.contains(QStringLiteral("书签"), Qt::CaseInsensitive)
        || metaLine.contains(QStringLiteral("bookmark"), Qt::CaseInsensitive)) {
        return true;
    }
    // Kindle marks deleted/hidden annotations with "已删除" in the metadata line.
    if (metaLine.contains(QStringLiteral("已删除"), Qt::CaseInsensitive)) {
        return true;
    }
    return body.trimmed().isEmpty();
}

bool isDelimiterLine(const QString &line) {
    const QString trimmed = line.trimmed();
    if (trimmed.size() < 5) {
        return false;
    }
    for (const QChar &ch : trimmed) {
        if (ch != QLatin1Char('=')) {
            return false;
        }
    }
    return true;
}

/** Kindle metadata lines always contain both a location/page marker and an "added at" marker. */
bool looksLikeKindleMetadata(const QString &line) {
    const QString lower = line.toLower();
    const bool hasLocation = lower.contains(QStringLiteral("位置")) || lower.contains(QStringLiteral("location"))
                             || lower.contains(QStringLiteral("第")) || lower.contains(QStringLiteral("page"));
    const bool hasTimestamp = lower.contains(QStringLiteral("添加于")) || lower.contains(QStringLiteral("added on"))
                              || lower.contains(QStringLiteral("added"));
    return hasLocation && hasTimestamp;
}

/** Removes BOM, NUL and other zero-width fillers that Kindle firmware occasionally prepends. */
QString stripInvisiblePrefix(const QString &text) {
    QString out = text;
    auto isInvisible = [](QChar ch) {
        return ch == QChar(0xFEFF) || ch == QChar(0x0000) || ch == QChar(0x200B) || ch == QChar(0x200E)
               || ch == QChar(0x200F) || ch == QChar(0x2060);
    };
    while (!out.isEmpty() && isInvisible(out.at(0))) {
        out.remove(0, 1);
    }
    return out;
}

}  // namespace

QString KindleClippingsParser::contentHash(const QString &content) {
    QString normalized;
    normalized.reserve(content.size());
    bool lastWasSpace = false;
    for (const QChar &ch : content.trimmed()) {
        if (ch.isSpace()) {
            if (!lastWasSpace) {
                normalized.append(QLatin1Char(' '));
                lastWasSpace = true;
            }
        } else {
            normalized.append(ch);
            lastWasSpace = false;
        }
    }
    return QString::fromLatin1(
        QCryptographicHash::hash(normalized.toUtf8(), QCryptographicHash::Sha256).toHex());
}

QList<KindleClipping> KindleClippingsParser::parseText(const QString &rawText) {
    QList<KindleClipping> result;
    QString normalized = normalizeWhitespace(rawText);
    if (normalized.startsWith(QChar(0xFEFF))) {
        normalized.remove(0, 1);
    }
    const QStringList lines = normalized.split(QLatin1Char('\n'));

    QStringList block;
    auto flushBlock = [&]() {
        // Trim leading/trailing blank lines
        while (!block.isEmpty() && block.first().trimmed().isEmpty()) block.removeFirst();
        while (!block.isEmpty() && block.last().trimmed().isEmpty()) block.removeLast();
        if (block.size() < 2) {
            block.clear();
            return;
        }

        const QString titleLine = stripInvisiblePrefix(block.first().trimmed());
        int metaIdx = -1;
        for (int i = 1; i < block.size(); ++i) {
            if (!block.at(i).trimmed().isEmpty()) {
                metaIdx = i;
                break;
            }
        }
        if (metaIdx < 0) {
            block.clear();
            return;
        }
        const QString metaLine = block.at(metaIdx).trimmed();
        if (!looksLikeKindleMetadata(metaLine)) {
            block.clear();
            return;
        }

        QStringList bodyLines;
        for (int i = metaIdx + 1; i < block.size(); ++i) {
            bodyLines.append(block.at(i));
        }
        const QString body = bodyLines.join(QLatin1Char('\n')).trimmed();
        if (isBookmarkOrEmpty(metaLine, body)) {
            block.clear();
            return;
        }

        KindleClipping clipping;
        splitTitleAndAuthor(titleLine, &clipping.bookTitle, &clipping.author);
        clipping.locationLabel = extractLocation(metaLine);
        clipping.addedAt = extractAddedAt(metaLine);
        clipping.content = body;
        clipping.contentHash = contentHash(body);
        if (clipping.isValid() && !clipping.bookTitle.isEmpty()) {
            result.append(clipping);
        }
        block.clear();
    };

    for (const QString &line : lines) {
        if (isDelimiterLine(line)) {
            flushBlock();
            continue;
        }
        block.append(line);
    }
    flushBlock();

    deduplicate(result);
    return result;
}

QList<KindleClipping> KindleClippingsParser::parseFile(const QString &filePath, QString *errorMessage) {
    QFile file(filePath);
    if (!file.exists()) {
        if (errorMessage) *errorMessage = QStringLiteral("文件不存在：%1").arg(filePath);
        return {};
    }
    if (!file.open(QIODevice::ReadOnly)) {
        if (errorMessage) *errorMessage = QStringLiteral("无法读取文件：%1").arg(file.errorString());
        return {};
    }
    const QByteArray raw = file.readAll();
    file.close();

    // Kindle writes UTF-8 with BOM in recent firmware, but older devices use UTF-16LE.
    QString text;
    if (raw.size() >= 2 && static_cast<unsigned char>(raw.at(0)) == 0xFF
        && static_cast<unsigned char>(raw.at(1)) == 0xFE) {
        text = QString::fromUtf16(reinterpret_cast<const char16_t *>(raw.constData() + 2),
                                  (raw.size() - 2) / 2);
    } else {
        text = QString::fromUtf8(raw);
    }
    if (errorMessage) errorMessage->clear();
    return parseText(text);
}

QStringList KindleClippingsParser::findMountedClippingsFiles() {
    QStringList found;
#ifdef Q_OS_WIN
    for (char letter = 'D'; letter <= 'Z'; ++letter) {
        const QString root = QStringLiteral("%1:\\").arg(QChar(letter));
        if (!QDir(root).exists()) {
            continue;
        }
        const QString path = QDir(root).filePath(QStringLiteral("documents/My Clippings.txt"));
        if (QFileInfo::exists(path)) {
            found.append(QDir::toNativeSeparators(path));
        }
    }
#endif
    return found;
}

void KindleClippingsParser::deduplicate(QList<KindleClipping> &clippings) {
    QSet<QString> seen;
    QList<KindleClipping> unique;
    unique.reserve(clippings.size());
    for (const KindleClipping &c : clippings) {
        if (c.contentHash.isEmpty()) {
            continue;
        }
        if (seen.contains(c.contentHash)) {
            continue;
        }
        seen.insert(c.contentHash);
        unique.append(c);
    }
    clippings = unique;
}

}  // namespace hajimi
