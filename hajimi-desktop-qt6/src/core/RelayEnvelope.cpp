#include "core/RelayEnvelope.h"
#include <QMessageAuthenticationCode>
#include <QRegularExpression>
#ifdef Q_OS_WIN
#include <windows.h>
#include <bcrypt.h>
#endif

namespace hajimi::relay {

QUrl endpoint(const QString &text) {
    const QUrl url(text.trimmed(), QUrl::StrictMode);
    static const QRegularExpression path(QStringLiteral("^/[A-Za-z0-9_-]{1,64}$"));
    if (!url.isValid() || url.scheme() != "https" || url.host().isEmpty() ||
        url.authority().contains('@') || url.port() == 0 || url.hasQuery() || url.hasFragment() ||
        !path.match(url.path(QUrl::FullyEncoded)).hasMatch()) return {};
    return url;
}

// RFC 5869 extract + single expand block. Pairing secrets never leave a device.
QByteArray seal(const QByteArray &plain, const QByteArray &secret, const QByteArray &topic) {
#ifdef Q_OS_WIN
    if (secret.size() < 32 || plain.isEmpty() || plain.size() > 2400 || topic.isEmpty()) return {};
    const auto hmac = [](const QByteArray &key, const QByteArray &data) {
        return QMessageAuthenticationCode::hash(data, key, QCryptographicHash::Sha256);
    };
    const auto aad = QByteArray("hajimi/notify/v1/") + topic;
    QByteArray key = hmac(hmac("hajimi/relay/v1", secret), aad + char(1));
    BCRYPT_ALG_HANDLE alg = nullptr;
    BCRYPT_KEY_HANDLE handle = nullptr;
    QByteArray iv(12, 0), tag(16, 0), cipher(plain.size(), 0);
    auto ptr = [](QByteArray &data){ return reinterpret_cast<PUCHAR>(data.data()); };
    if (BCryptOpenAlgorithmProvider(&alg, BCRYPT_AES_ALGORITHM, nullptr, 0) < 0) return {};
    bool ok = BCryptSetProperty(alg, BCRYPT_CHAINING_MODE, (PUCHAR)BCRYPT_CHAIN_MODE_GCM,
                                 sizeof(BCRYPT_CHAIN_MODE_GCM), 0) >= 0 &&
              BCryptGenerateSymmetricKey(alg, &handle, nullptr, 0, ptr(key), key.size(), 0) >= 0 &&
              BCryptGenRandom(nullptr, ptr(iv), iv.size(), BCRYPT_USE_SYSTEM_PREFERRED_RNG) >= 0;
    SecureZeroMemory(key.data(), key.size());
    if (ok) {
        BCRYPT_AUTHENTICATED_CIPHER_MODE_INFO auth;
        BCRYPT_INIT_AUTH_MODE_INFO(auth);
        auth.pbNonce = ptr(iv); auth.cbNonce = iv.size();
        auth.pbTag = ptr(tag); auth.cbTag = tag.size();
        auth.pbAuthData = (PUCHAR)aad.constData(); auth.cbAuthData = aad.size();
        ULONG n = 0;
        ok = BCryptEncrypt(handle, (PUCHAR)plain.constData(), plain.size(), &auth, nullptr, 0,
                           ptr(cipher), cipher.size(), &n, 0) >= 0 && n == plain.size();
    }
    if (handle) BCryptDestroyKey(handle);
    BCryptCloseAlgorithmProvider(alg, 0);
    if (ok) return "HJM1." + (iv + cipher + tag).toBase64(QByteArray::Base64UrlEncoding | QByteArray::OmitTrailingEquals);
#endif
    return {};
}
} // namespace hajimi::relay
