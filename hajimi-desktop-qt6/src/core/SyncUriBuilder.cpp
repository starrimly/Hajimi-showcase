#include "core/SyncUriBuilder.h"

#include <QJsonDocument>
#include <QUrl>
#include <QUrlQuery>

namespace hajimi {

QString SyncUriBuilder::base64UrlEncode(const QByteArray &data) {
    return QString::fromLatin1(data.toBase64(QByteArray::Base64UrlEncoding | QByteArray::OmitTrailingEquals));
}

QByteArray SyncUriBuilder::base64UrlDecode(const QString &text, bool *ok) {
    QByteArray input = text.trimmed().toLatin1();
    // Tolerate standard base64 characters pasted from other tools.
    input.replace('+', '-').replace('/', '_');
    while (input.endsWith('=')) {
        input.chop(1);
    }
    const QByteArray decoded = QByteArray::fromBase64(input, QByteArray::Base64UrlEncoding);
    if (ok) {
        *ok = !decoded.isEmpty() || input.isEmpty();
    }
    return decoded;
}

QString SyncUriBuilder::buildSyncUri(const QString &moduleId, const QJsonObject &payload) {
    const QString packed = base64UrlEncode(QJsonDocument(payload).toJson(QJsonDocument::Compact));
    QUrl url;
    url.setScheme(QStringLiteral("hajimilink"));
    url.setHost(QStringLiteral("sync"));
    QUrlQuery query;
    query.addQueryItem(QStringLiteral("v"), QStringLiteral("1"));
    query.addQueryItem(QStringLiteral("m"), moduleId);
    query.addQueryItem(QStringLiteral("p"), packed);
    url.setQuery(query);
    return url.toString(QUrl::FullyEncoded);
}

bool SyncUriBuilder::parseSyncUri(const QString &uri, QString *moduleId, QJsonObject *payload) {
    const QUrl url(uri);
    if (url.scheme().compare(QStringLiteral("hajimilink"), Qt::CaseInsensitive) != 0) {
        return false;
    }
    if (url.host().compare(QStringLiteral("sync"), Qt::CaseInsensitive) != 0) {
        return false;
    }
    const QUrlQuery query(url);
    const QString raw = query.queryItemValue(QStringLiteral("p"), QUrl::FullyDecoded);
    if (raw.isEmpty()) {
        return false;
    }
    const QByteArray decoded = base64UrlDecode(raw);
    const QJsonDocument doc = QJsonDocument::fromJson(decoded);
    if (!doc.isObject()) {
        return false;
    }
    if (moduleId) {
        *moduleId = query.queryItemValue(QStringLiteral("m"), QUrl::FullyDecoded);
    }
    if (payload) {
        *payload = doc.object();
    }
    return true;
}

QString SyncUriBuilder::buildVpsPairUri(const QString &nodeName,
                                        const QString &url,
                                        const QString &token,
                                        const QString &hmacSecret,
                                        const QString &certFingerprint) {
    QUrl target;
    target.setScheme(QStringLiteral("hajimilink"));
    target.setHost(QStringLiteral("vps"));
    QUrlQuery query;
    query.addQueryItem(QStringLiteral("v"), QStringLiteral("1"));
    query.addQueryItem(QStringLiteral("n"), nodeName);
    query.addQueryItem(QStringLiteral("u"), url);
    query.addQueryItem(QStringLiteral("t"), token);
    const QString hmac = hmacSecret.trimmed();
    if (!hmac.isEmpty()) {
        query.addQueryItem(QStringLiteral("h"), hmac);
    }
    const QString fp = certFingerprint.trimmed().toLower();
    if (!fp.isEmpty()) {
        query.addQueryItem(QStringLiteral("fp"), fp);
    }
    target.setQuery(query);
    return target.toString(QUrl::FullyEncoded);
}

bool SyncUriBuilder::parseVpsPairUri(const QString &uri,
                                     QString *nodeName,
                                     QString *url,
                                     QString *token,
                                     QString *hmacSecret,
                                     QString *certFingerprint) {
    const QUrl parsed(uri);
    if (parsed.scheme().compare(QStringLiteral("hajimilink"), Qt::CaseInsensitive) != 0) {
        return false;
    }
    if (parsed.host().compare(QStringLiteral("vps"), Qt::CaseInsensitive) != 0) {
        return false;
    }
    const QUrlQuery query(parsed);
    if (url) {
        *url = query.queryItemValue(QStringLiteral("u"), QUrl::FullyDecoded);
    }
    if (nodeName) {
        *nodeName = query.queryItemValue(QStringLiteral("n"), QUrl::FullyDecoded);
    }
    if (token) {
        *token = query.queryItemValue(QStringLiteral("t"), QUrl::FullyDecoded);
    }
    if (hmacSecret) {
        *hmacSecret = query.queryItemValue(QStringLiteral("h"), QUrl::FullyDecoded);
    }
    if (certFingerprint) {
        *certFingerprint = query.queryItemValue(QStringLiteral("fp"), QUrl::FullyDecoded).trimmed().toLower();
    }
    return !query.queryItemValue(QStringLiteral("u"), QUrl::FullyDecoded).isEmpty();
}

}  // namespace hajimi
