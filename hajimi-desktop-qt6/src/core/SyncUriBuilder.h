#pragma once

#include <QByteArray>
#include <QJsonObject>
#include <QString>

namespace hajimi {

/**
 * Builds and parses the `hajimilink://` deep links shared with the Android client:
 * - `hajimilink://sync?v=1&m=<module>&p=<base64urlJson>` for Rumi / Quota / Nodes config import.
 * - `hajimilink://vps?v=1&n=<name>&u=<url>&t=<token>[&h=<hmacSecret>][&fp=<certFingerprint>]`
 *   for one-tap VPS read-only probe pairing (URL + Bearer Token + HMAC Secret in a single scan).
 */
class SyncUriBuilder {
public:
    static QString base64UrlEncode(const QByteArray &data);
    static QByteArray base64UrlDecode(const QString &text, bool *ok = nullptr);

    static QString buildSyncUri(const QString &moduleId, const QJsonObject &payload);
    static bool parseSyncUri(const QString &uri, QString *moduleId, QJsonObject *payload);

    static QString buildVpsPairUri(const QString &nodeName,
                                   const QString &url,
                                   const QString &token,
                                   const QString &hmacSecret = QString(),
                                   const QString &certFingerprint = QString());
    static bool parseVpsPairUri(const QString &uri,
                                QString *nodeName,
                                QString *url,
                                QString *token,
                                QString *hmacSecret = nullptr,
                                QString *certFingerprint = nullptr);
};

}  // namespace hajimi
