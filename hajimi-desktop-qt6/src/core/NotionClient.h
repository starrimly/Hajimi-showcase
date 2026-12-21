#pragma once

#include "core/AppConfig.h"

#include <QHash>
#include <QJsonObject>
#include <QNetworkAccessManager>
#include <QObject>
#include <QString>
#include <QStringList>

#include <functional>

namespace hajimi {

struct NotionQueryResult {
    bool ok = false;
    int httpStatus = 0;
    QString errorMessage;
    QList<QJsonObject> pages;
    QString nextCursor;
    bool hasMore = false;
};

/** Property names discovered from `GET /v1/databases/{id}` so writes match the real schema. */
struct NotionDatabaseSchema {
    bool valid = false;
    QString titleProperty;
    QString checkboxProperty;
    QString richTextProperty;
    QString tagsProperty;
    QString tagsPropertyType;
    QString dateProperty;
    QString numberProperty;
    QString statusProperty;
};

/**
 * Thin asynchronous Notion REST v1 client (`Notion-Version: 2022-06-28`).
 *
 * Every call is non-blocking. Because Notion rejects payloads that reference properties absent
 * from a database schema, write operations transparently fetch and cache the schema first.
 */
class NotionClient : public QObject {
    Q_OBJECT

public:
    explicit NotionClient(QObject *parent = nullptr);

    void setCredentials(const QString &token, const QString &ideasDatabaseId);

    bool isConfigured() const { return !m_token.trimmed().isEmpty(); }
    bool hasIdeaDatabase() const { return !m_ideaDbId.trimmed().isEmpty(); }
    QString lastError() const { return m_lastError; }

    void queryDatabase(const QString &databaseId, const QJsonObject &filter, int pageSize = 20);
    void createPageInDatabase(const QString &databaseId, const QString &title, const QStringList &tags,
                              const QString &bodyText = QString());
    void createIdeaPage(const QString &title, const QStringList &tags = {QStringLiteral("Hajimi")},
                        const QString &bodyText = QString());
    void createKindlePage(const QString &title, const QStringList &tags, const QString &bodyText);
    void updatePageCheckbox(const QString &pageId, const QString &propertyName, bool checked);
    void fetchDatabaseSchema(const QString &databaseId);

    const NotionDatabaseSchema &schemaFor(const QString &databaseId) const;
    void invalidateSchema(const QString &databaseId);

    static QString extractPlainText(const QJsonObject &properties, const QString &propertyName);
    static bool extractCheckbox(const QJsonObject &properties, const QString &propertyName);
    static QString extractDateStart(const QJsonObject &properties, const QString &propertyName);
    /** Finds the first property of the requested `type` inside a page's `properties` object. */
    static QString findPropertyByType(const QJsonObject &properties, const QString &type);

signals:
    void queryFinished(const QString &databaseId, const hajimi::NotionQueryResult &result);
    void pageCreated(bool ok, const QString &pageId, const QString &errorMessage);
    void pageUpdated(bool ok, const QString &pageId, const QString &errorMessage);
    void schemaFetched(bool ok, const QString &databaseId, const hajimi::NotionDatabaseSchema &schema,
                       const QString &errorMessage);
    void requestFailed(const QString &operation, const QString &message);

private:
    void performCreate(const QString &databaseId, const QString &title, const QStringList &tags,
                       const QString &bodyText);
    void ensureSchemaThen(const QString &databaseId, std::function<void()> action);
    QNetworkRequest buildRequest(const QString &path) const;
    void finishReply(QNetworkReply *reply);
    static QString notionErrorMessage(const QByteArray &body);
    static NotionDatabaseSchema parseSchema(const QJsonObject &properties);

    QNetworkAccessManager *m_nam;
    QString m_token;
    QString m_ideaDbId;
    QString m_lastError;
    QHash<QString, NotionDatabaseSchema> m_schemas;

    struct DeferredWrite {
        QList<std::function<void()>> actions;
    };
    QHash<QString, DeferredWrite> m_pendingSchemaWaits;
    QHash<QString, bool> m_schemaInFlight;
};

}  // namespace hajimi
