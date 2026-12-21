#include "core/NotionClient.h"

#include <QJsonArray>
#include <QJsonDocument>
#include <QNetworkReply>
#include <QNetworkRequest>
#include <QUrl>

namespace hajimi {

namespace {

constexpr const char *kNotionVersion = "2022-06-28";
constexpr const char *kNotionBase = "https://api.notion.com";

QJsonObject makeRichText(const QString &text) {
    QJsonObject rich;
    rich.insert(QStringLiteral("type"), QStringLiteral("text"));
    rich.insert(QStringLiteral("text"), QJsonObject{{QStringLiteral("content"), text}});
    return rich;
}

QJsonArray makeChunkedRichText(const QString &text) {
    QJsonArray arr;
    const QString source = text;
    if (source.isEmpty()) {
        return arr;
    }
    // Notion caps each rich_text item at 2000 characters.
    constexpr int kChunk = 1800;
    for (int i = 0; i < source.size(); i += kChunk) {
        arr.append(makeRichText(source.mid(i, kChunk)));
    }
    return arr;
}

QJsonObject makeTitleProperty(const QString &text) {
    return QJsonObject{{QStringLiteral("title"), QJsonArray{makeRichText(text)}}};
}

QJsonObject makeRichTextProperty(const QString &text) {
    return QJsonObject{{QStringLiteral("rich_text"), makeChunkedRichText(text)}};
}

QJsonObject makeMultiSelectProperty(const QStringList &tags) {
    QJsonArray options;
    for (const QString &tag : tags) {
        const QString trimmed = tag.trimmed();
        if (!trimmed.isEmpty()) {
            options.append(QJsonObject{{QStringLiteral("name"), trimmed}});
        }
    }
    return QJsonObject{{QStringLiteral("multi_select"), options}};
}

/** Falls back to `select` when the target property is not a multi_select. */
QJsonObject makeTagProperty(const QStringList &tags, const QString &propertyType) {
    if (propertyType == QStringLiteral("select")) {
        QString first;
        for (const QString &tag : tags) {
            if (!tag.trimmed().isEmpty()) {
                first = tag.trimmed();
                break;
            }
        }
        if (first.isEmpty()) {
            return QJsonObject{{QStringLiteral("select"), QJsonValue::Null}};
        }
        return QJsonObject{{QStringLiteral("select"), QJsonObject{{QStringLiteral("name"), first}}}};
    }
    return makeMultiSelectProperty(tags);
}

}  // namespace

NotionClient::NotionClient(QObject *parent) : QObject(parent), m_nam(new QNetworkAccessManager(this)) {}

void NotionClient::setCredentials(const QString &token, const QString &ideasDatabaseId) {
    const QString nextToken = token.trimmed();
    const QString nextDb = ideasDatabaseId.trimmed();
    if (nextToken != m_token) {
        m_schemas.clear();
    }
    m_token = nextToken;
    m_ideaDbId = nextDb;
}

QNetworkRequest NotionClient::buildRequest(const QString &path) const {
    QNetworkRequest request(QUrl(QString::fromLatin1(kNotionBase) + path));
    request.setHeader(QNetworkRequest::ContentTypeHeader, QStringLiteral("application/json"));
    request.setRawHeader("Authorization", QByteArray("Bearer ") + m_token.toUtf8());
    request.setRawHeader("Notion-Version", QByteArray(kNotionVersion));
    request.setRawHeader("Accept", "application/json");
    return request;
}

QString NotionClient::notionErrorMessage(const QByteArray &body) {
    const QJsonDocument doc = QJsonDocument::fromJson(body);
    if (doc.isObject()) {
        const QString message = doc.object().value(QStringLiteral("message")).toString();
        const QString code = doc.object().value(QStringLiteral("code")).toString();
        if (!message.isEmpty()) {
            return code.isEmpty() ? message : QStringLiteral("%1 (%2)").arg(message, code);
        }
    }
    if (body.isEmpty()) {
        return QStringLiteral("Notion 返回空响应");
    }
    return QString::fromUtf8(body.left(240));
}

QString NotionClient::extractPlainText(const QJsonObject &properties, const QString &propertyName) {
    const QJsonObject prop = properties.value(propertyName).toObject();
    const QString type = prop.value(QStringLiteral("type")).toString();
    QJsonArray arr;
    if (type == QStringLiteral("title")) {
        arr = prop.value(QStringLiteral("title")).toArray();
    } else if (type == QStringLiteral("rich_text")) {
        arr = prop.value(QStringLiteral("rich_text")).toArray();
    }
    QString text;
    for (const QJsonValue &v : arr) {
        text += v.toObject().value(QStringLiteral("plain_text")).toString();
    }
    return text.trimmed();
}

bool NotionClient::extractCheckbox(const QJsonObject &properties, const QString &propertyName) {
    return properties.value(propertyName).toObject().value(QStringLiteral("checkbox")).toBool(false);
}

QString NotionClient::extractDateStart(const QJsonObject &properties, const QString &propertyName) {
    const QJsonObject prop = properties.value(propertyName).toObject();
    return prop.value(QStringLiteral("date")).toObject().value(QStringLiteral("start")).toString();
}

QString NotionClient::findPropertyByType(const QJsonObject &properties, const QString &type) {
    for (auto it = properties.begin(); it != properties.end(); ++it) {
        if (it.value().toObject().value(QStringLiteral("type")).toString() == type) {
            return it.key();
        }
    }
    return QString();
}

NotionDatabaseSchema NotionClient::parseSchema(const QJsonObject &properties) {
    NotionDatabaseSchema schema;
    schema.valid = true;
    schema.titleProperty = findPropertyByType(properties, QStringLiteral("title"));
    if (schema.titleProperty.isEmpty()) {
        schema.valid = false;
        return schema;
    }
    const QStringList tagCandidates = {QStringLiteral("Tags"), QStringLiteral("标签"), QStringLiteral("Tag"),
                                       QStringLiteral("Category"), QStringLiteral("分类")};
    for (const QString &name : tagCandidates) {
        const QJsonObject prop = properties.value(name).toObject();
        const QString type = prop.value(QStringLiteral("type")).toString();
        if (type == QStringLiteral("multi_select") || type == QStringLiteral("select")) {
            schema.tagsProperty = name;
            schema.tagsPropertyType = type;
            break;
        }
    }
    if (schema.tagsProperty.isEmpty()) {
        schema.tagsProperty = findPropertyByType(properties, QStringLiteral("multi_select"));
        schema.tagsPropertyType = QStringLiteral("multi_select");
    }
    const QStringList bodyCandidates = {QStringLiteral("Notes"), QStringLiteral("备注"), QStringLiteral("Content"),
                                        QStringLiteral("内容"), QStringLiteral("Description"), QStringLiteral("摘要")};
    for (const QString &name : bodyCandidates) {
        if (properties.value(name).toObject().value(QStringLiteral("type")).toString()
            == QStringLiteral("rich_text")) {
            schema.richTextProperty = name;
            break;
        }
    }
    if (schema.richTextProperty.isEmpty()) {
        schema.richTextProperty = findPropertyByType(properties, QStringLiteral("rich_text"));
    }
    schema.checkboxProperty = findPropertyByType(properties, QStringLiteral("checkbox"));
    schema.dateProperty = findPropertyByType(properties, QStringLiteral("date"));
    schema.numberProperty = findPropertyByType(properties, QStringLiteral("number"));
    schema.statusProperty = findPropertyByType(properties, QStringLiteral("status"));
    if (schema.statusProperty.isEmpty()) {
        schema.statusProperty = findPropertyByType(properties, QStringLiteral("select"));
    }
    return schema;
}

const NotionDatabaseSchema &NotionClient::schemaFor(const QString &databaseId) const {
    static const NotionDatabaseSchema kEmpty;
    auto it = m_schemas.constFind(databaseId);
    return it == m_schemas.constEnd() ? kEmpty : it.value();
}

void NotionClient::invalidateSchema(const QString &databaseId) {
    m_schemas.remove(databaseId);
}

void NotionClient::ensureSchemaThen(const QString &databaseId, std::function<void()> action) {
    if (m_schemas.contains(databaseId) && m_schemas.value(databaseId).valid) {
        action();
        return;
    }
    m_pendingSchemaWaits[databaseId].actions.append(std::move(action));
    if (m_schemaInFlight.value(databaseId, false)) {
        return;
    }
    m_schemaInFlight.insert(databaseId, true);
    fetchDatabaseSchema(databaseId);
}

void NotionClient::fetchDatabaseSchema(const QString &databaseId) {
    const QString dbId = databaseId.trimmed();
    if (m_token.isEmpty() || dbId.isEmpty()) {
        m_lastError = m_token.isEmpty() ? QStringLiteral("未配置 Notion Integration Token")
                                        : QStringLiteral("未配置 Notion 数据库 ID");
        NotionDatabaseSchema empty;
        emit schemaFetched(false, dbId, empty, m_lastError);
        return;
    }
    QNetworkReply *reply = m_nam->get(
        buildRequest(QStringLiteral("/v1/databases/%1").arg(QUrl::toPercentEncoding(dbId))));
    reply->setProperty("notion_kind", QStringLiteral("schema"));
    reply->setProperty("notion_db", dbId);
    connect(reply, &QNetworkReply::finished, this, [this, reply]() { finishReply(reply); });
}

void NotionClient::queryDatabase(const QString &databaseId, const QJsonObject &filter, int pageSize) {
    const QString dbId = databaseId.trimmed();
    if (m_token.isEmpty() || dbId.isEmpty()) {
        m_lastError = m_token.isEmpty() ? QStringLiteral("未配置 Notion Integration Token")
                                        : QStringLiteral("未配置 Notion 数据库 ID");
        NotionQueryResult result;
        result.errorMessage = m_lastError;
        emit queryFinished(dbId, result);
        return;
    }

    QJsonObject payload;
    payload.insert(QStringLiteral("page_size"), qBound(1, pageSize, 100));
    if (!filter.isEmpty()) {
        payload.insert(QStringLiteral("filter"), filter);
    }
    auto *reply = m_nam->post(buildRequest(QStringLiteral("/v1/databases/%1/query")
                                               .arg(QUrl::toPercentEncoding(dbId))),
                              QJsonDocument(payload).toJson(QJsonDocument::Compact));
    reply->setProperty("notion_kind", QStringLiteral("query"));
    reply->setProperty("notion_db", dbId);
    connect(reply, &QNetworkReply::finished, this, [this, reply]() { finishReply(reply); });
}

void NotionClient::createPageInDatabase(const QString &databaseId, const QString &title,
                                        const QStringList &tags, const QString &bodyText) {
    const QString dbId = databaseId.trimmed();
    if (m_token.isEmpty() || dbId.isEmpty()) {
        m_lastError = m_token.isEmpty() ? QStringLiteral("未配置 Notion Integration Token")
                                        : QStringLiteral("未配置目标 Notion 数据库 ID");
        emit pageCreated(false, QString(), m_lastError);
        return;
    }
    ensureSchemaThen(dbId, [this, dbId, title, tags, bodyText]() {
        performCreate(dbId, title, tags, bodyText);
    });
}

void NotionClient::performCreate(const QString &databaseId, const QString &title,
                                 const QStringList &tags, const QString &bodyText) {
    const NotionDatabaseSchema schema = m_schemas.value(databaseId);
    if (!schema.valid) {
        m_lastError = QStringLiteral("无法读取 Notion 数据库结构，请检查数据库 ID 与 Integration 权限");
        emit pageCreated(false, QString(), m_lastError);
        return;
    }

    QJsonObject properties;
    properties.insert(schema.titleProperty, makeTitleProperty(title));
    if (!schema.tagsProperty.isEmpty() && !tags.isEmpty()) {
        properties.insert(schema.tagsProperty,
                          makeTagProperty(tags, schema.tagsPropertyType));
    }
    if (!schema.richTextProperty.isEmpty() && !bodyText.trimmed().isEmpty()) {
        properties.insert(schema.richTextProperty, makeRichTextProperty(bodyText));
    }

    QJsonObject page;
    page.insert(QStringLiteral("parent"), QJsonObject{{QStringLiteral("database_id"), databaseId}});
    page.insert(QStringLiteral("properties"), properties);

    auto *reply = m_nam->post(buildRequest(QStringLiteral("/v1/pages")),
                              QJsonDocument(page).toJson(QJsonDocument::Compact));
    reply->setProperty("notion_kind", QStringLiteral("create_page"));
    reply->setProperty("notion_db", databaseId);
    connect(reply, &QNetworkReply::finished, this, [this, reply]() { finishReply(reply); });
}

void NotionClient::createIdeaPage(const QString &title, const QStringList &tags, const QString &bodyText) {
    createPageInDatabase(m_ideaDbId, title, tags, bodyText);
}

void NotionClient::createKindlePage(const QString &title, const QStringList &tags, const QString &bodyText) {
    QStringList merged = tags;
    if (!merged.contains(QStringLiteral("Kindle"), Qt::CaseInsensitive)) {
        merged.append(QStringLiteral("Kindle"));
    }
    createPageInDatabase(m_ideaDbId, title, merged, bodyText);
}

void NotionClient::updatePageCheckbox(const QString &pageId, const QString &propertyName, bool checked) {
    if (m_token.isEmpty() || pageId.isEmpty()) {
        m_lastError = QStringLiteral("缺少 Notion Token 或页面 ID");
        emit pageUpdated(false, pageId, m_lastError);
        return;
    }
    QJsonObject prop;
    prop.insert(QStringLiteral("checkbox"), checked);
    QJsonObject body;
    body.insert(QStringLiteral("properties"), QJsonObject{{propertyName, prop}});

    auto *reply = m_nam->sendCustomRequest(
        buildRequest(QStringLiteral("/v1/pages/%1").arg(QUrl::toPercentEncoding(pageId))),
        QByteArrayLiteral("PATCH"), QJsonDocument(body).toJson(QJsonDocument::Compact));
    reply->setProperty("notion_kind", QStringLiteral("update_page"));
    reply->setProperty("notion_page", pageId);
    connect(reply, &QNetworkReply::finished, this, [this, reply]() { finishReply(reply); });
}

void NotionClient::finishReply(QNetworkReply *reply) {
    if (!reply) {
        return;
    }
    reply->deleteLater();
    const QString kind = reply->property("notion_kind").toString();
    const QString dbId = reply->property("notion_db").toString();
    const QString pageId = reply->property("notion_page").toString();
    const int status = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
    const QByteArray body = reply->readAll();
    const QNetworkReply::NetworkError netError = reply->error();
    const QString netErrorString = reply->errorString();
    const bool transportOk = netError == QNetworkReply::NoError;
    const bool httpOk = status >= 200 && status < 300;
    const QJsonDocument doc = QJsonDocument::fromJson(body);
    const QJsonObject root = doc.object();

    if (kind == QStringLiteral("schema")) {
        NotionDatabaseSchema schema;
        QString error;
        if (transportOk && httpOk && doc.isObject()) {
            schema = parseSchema(root.value(QStringLiteral("properties")).toObject());
            if (schema.valid) {
                m_schemas.insert(dbId, schema);
            } else {
                error = QStringLiteral("Notion 数据库缺少 title 属性");
            }
        } else {
            error = transportOk ? notionErrorMessage(body)
                                : QStringLiteral("网络请求失败：%1").arg(netErrorString);
        }
        if (!error.isEmpty()) {
            m_lastError = error;
            emit requestFailed(QStringLiteral("schema"), error);
        }
        m_schemaInFlight.remove(dbId);
        emit schemaFetched(schema.valid, dbId, schema, error);
        const DeferredWrite waiting = m_pendingSchemaWaits.take(dbId);
        if (schema.valid) {
            for (const auto &action : waiting.actions) {
                action();
            }
        }
        return;
    }

    if (kind == QStringLiteral("query")) {
        NotionQueryResult result;
        result.httpStatus = status;
        result.ok = transportOk && httpOk && doc.isObject();
        if (!result.ok) {
            result.errorMessage = transportOk ? notionErrorMessage(body)
                                              : QStringLiteral("网络请求失败：%1").arg(netErrorString);
            m_lastError = result.errorMessage;
            emit requestFailed(QStringLiteral("query"), result.errorMessage);
        } else {
            for (const QJsonValue &v : root.value(QStringLiteral("results")).toArray()) {
                result.pages.append(v.toObject());
            }
            result.nextCursor = root.value(QStringLiteral("next_cursor")).toString();
            result.hasMore = root.value(QStringLiteral("has_more")).toBool(false);
        }
        emit queryFinished(dbId, result);
        return;
    }

    if (kind == QStringLiteral("create_page")) {
        const bool ok = transportOk && httpOk && !root.value(QStringLiteral("id")).toString().isEmpty();
        const QString error = ok ? QString()
                                 : (transportOk ? notionErrorMessage(body)
                                                : QStringLiteral("网络请求失败：%1").arg(netErrorString));
        if (!ok) {
            m_lastError = error;
            emit requestFailed(QStringLiteral("create_page"), error);
        }
        emit pageCreated(ok, root.value(QStringLiteral("id")).toString(), error);
        return;
    }

    if (kind == QStringLiteral("update_page")) {
        const bool ok = transportOk && httpOk;
        const QString error = ok ? QString()
                                 : (transportOk ? notionErrorMessage(body)
                                                : QStringLiteral("网络请求失败：%1").arg(netErrorString));
        if (!ok) {
            m_lastError = error;
            emit requestFailed(QStringLiteral("update_page"), error);
        }
        emit pageUpdated(ok, pageId, error);
        return;
    }
}

}  // namespace hajimi
