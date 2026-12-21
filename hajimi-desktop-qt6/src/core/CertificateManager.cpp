#include "core/CertificateManager.h"

#include <QCryptographicHash>
#include <QDateTime>
#include <QDir>
#include <QFile>
#include <QRandomGenerator>
#include <QSaveFile>
#include <QSslSocket>
#include <QTimeZone>

#ifdef Q_OS_WIN
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <bcrypt.h>
#endif

namespace hajimi {

namespace {

// Minimal, standards-compliant ASN.1 DER primitives
QByteArray derLength(int len) {
    QByteArray out;
    if (len < 0x80) {
        out.append(static_cast<char>(len));
    } else if (len < 0x100) {
        out.append(static_cast<char>(0x81));
        out.append(static_cast<char>(len));
    } else if (len < 0x10000) {
        out.append(static_cast<char>(0x82));
        out.append(static_cast<char>((len >> 8) & 0xFF));
        out.append(static_cast<char>(len & 0xFF));
    } else {
        out.append(static_cast<char>(0x83));
        out.append(static_cast<char>((len >> 16) & 0xFF));
        out.append(static_cast<char>((len >> 8) & 0xFF));
        out.append(static_cast<char>(len & 0xFF));
    }
    return out;
}

QByteArray derTag(unsigned char tag, const QByteArray &content) {
    QByteArray out;
    out.reserve(1 + 4 + content.size());
    out.append(static_cast<char>(tag));
    out.append(derLength(content.size()));
    out.append(content);
    return out;
}

QByteArray derSequence(const QByteArray &content) { return derTag(0x30, content); }
QByteArray derSet(const QByteArray &content) { return derTag(0x31, content); }
QByteArray derOctetString(const QByteArray &content) { return derTag(0x04, content); }
QByteArray derUtf8String(const QString &str) { return derTag(0x0C, str.toUtf8()); }
QByteArray derBoolean(bool value) { return derTag(0x01, QByteArray(1, value ? static_cast<char>(0xFF) : static_cast<char>(0x00))); }
QByteArray derBitString(const QByteArray &bytes, unsigned char unusedBits = 0) {
    QByteArray payload;
    payload.reserve(1 + bytes.size());
    payload.append(static_cast<char>(unusedBits));
    payload.append(bytes);
    return derTag(0x03, payload);
}
QByteArray derExplicitTag(int tagNumber, const QByteArray &content) {
    return derTag(static_cast<unsigned char>(0xA0 | (tagNumber & 0x1F)), content);
}

QByteArray derUnsignedInteger(const QByteArray &bigEndianBytes) {
    int start = 0;
    while (start < bigEndianBytes.size() - 1 && bigEndianBytes.at(start) == 0) {
        ++start;
    }
    QByteArray trimmed = bigEndianBytes.mid(start);
    if (trimmed.isEmpty()) {
        trimmed.append('\0');
    }
    if (static_cast<unsigned char>(trimmed.at(0)) & 0x80) {
        trimmed.prepend('\0');
    }
    return derTag(0x02, trimmed);
}

QByteArray derSmallInt(unsigned char value) {
    return derTag(0x02, QByteArray(1, static_cast<char>(value)));
}

QByteArray derUtcTime(const QDateTime &dtUtc) {
    const QByteArray formatted = dtUtc.toUTC().toString(QStringLiteral("yyMMddHHmmss")).toLatin1() + "Z";
    return derTag(0x17, formatted);
}

QByteArray toPem(const QByteArray &der, const char *label) {
    const QByteArray b64 = der.toBase64();
    QByteArray pem;
    pem.append("-----BEGIN ");
    pem.append(label);
    pem.append("-----\n");
    for (int i = 0; i < b64.size(); i += 64) {
        pem.append(b64.mid(i, 64));
        pem.append('\n');
    }
    pem.append("-----END ");
    pem.append(label);
    pem.append("-----\n");
    return pem;
}

// Pre-encoded standard OIDs (including 0x06 tag + length)
QByteArray oidEcdsaWithSha256() {
    static const unsigned char k[] = {0x06, 0x08, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x04, 0x03, 0x02};
    return QByteArray(reinterpret_cast<const char *>(k), sizeof(k));
}
QByteArray oidEcPublicKey() {
    static const unsigned char k[] = {0x06, 0x07, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x02, 0x01};
    return QByteArray(reinterpret_cast<const char *>(k), sizeof(k));
}
QByteArray oidPrime256v1() {
    static const unsigned char k[] = {0x06, 0x08, 0x2A, 0x86, 0x48, 0xCE, 0x3D, 0x03, 0x01, 0x07};
    return QByteArray(reinterpret_cast<const char *>(k), sizeof(k));
}
QByteArray oidCommonName() {
    static const unsigned char k[] = {0x06, 0x03, 0x55, 0x04, 0x03};
    return QByteArray(reinterpret_cast<const char *>(k), sizeof(k));
}
QByteArray oidBasicConstraints() {
    static const unsigned char k[] = {0x06, 0x03, 0x55, 0x1D, 0x13};
    return QByteArray(reinterpret_cast<const char *>(k), sizeof(k));
}
QByteArray oidKeyUsage() {
    static const unsigned char k[] = {0x06, 0x03, 0x55, 0x1D, 0x0F};
    return QByteArray(reinterpret_cast<const char *>(k), sizeof(k));
}
QByteArray oidExtKeyUsage() {
    static const unsigned char k[] = {0x06, 0x03, 0x55, 0x1D, 0x25};
    return QByteArray(reinterpret_cast<const char *>(k), sizeof(k));
}
QByteArray oidServerAuth() {
    static const unsigned char k[] = {0x06, 0x08, 0x2B, 0x06, 0x01, 0x05, 0x05, 0x07, 0x03, 0x01};
    return QByteArray(reinterpret_cast<const char *>(k), sizeof(k));
}
QByteArray oidSubjectAltName() {
    static const unsigned char k[] = {0x06, 0x03, 0x55, 0x1D, 0x11};
    return QByteArray(reinterpret_cast<const char *>(k), sizeof(k));
}

}  // namespace

CertificateManager::CertificateManager(const QString &storageDir)
    : m_tlsDir(QDir(storageDir).filePath(QStringLiteral("tls"))) {}

bool CertificateManager::ensureLoadedOrGenerate(const QString &commonName) {
    QDir().mkpath(m_tlsDir);
    const QString certPath = QDir(m_tlsDir).filePath(QStringLiteral("hajimi_cert.pem"));
    const QString keyPath = QDir(m_tlsDir).filePath(QStringLiteral("hajimi_key.pem"));

    if (loadExisting(certPath, keyPath)) {
        return true;
    }
    return generateAndPersist(certPath, keyPath, commonName);
}

bool CertificateManager::loadExisting(const QString &certPath, const QString &keyPath) {
    QFile certFile(certPath);
    QFile keyFile(keyPath);
    if (!certFile.exists() || !keyFile.exists()) {
        return false;
    }
    if (!certFile.open(QIODevice::ReadOnly) || !keyFile.open(QIODevice::ReadOnly)) {
        return false;
    }
    const QByteArray certPem = certFile.readAll();
    const QByteArray keyPem = keyFile.readAll();

    QSslCertificate cert(certPem, QSsl::Pem);
    QSslKey key(keyPem, QSsl::Ec, QSsl::Pem, QSsl::PrivateKey);
    if (cert.isNull() || key.isNull()) {
        return false;
    }
    // Check not expired
    const QDateTime now = QDateTime::currentDateTimeUtc();
    if (cert.expiryDate() < now.addDays(7)) {
        return false;
    }

    m_certificate = cert;
    m_privateKey = key;
    m_sha256Fingerprint = QString::fromLatin1(cert.digest(QCryptographicHash::Sha256).toHex()).toLower();
    m_lastError.clear();
    return m_sha256Fingerprint.size() == 64;
}

bool CertificateManager::generateAndPersist(const QString &certPath, const QString &keyPath, const QString &commonName) {
#ifdef Q_OS_WIN
    BCRYPT_ALG_HANDLE hAlg = nullptr;
    BCRYPT_KEY_HANDLE hKey = nullptr;

    auto cleanup = [&]() {
        if (hKey) BCryptDestroyKey(hKey);
        if (hAlg) BCryptCloseAlgorithmProvider(hAlg, 0);
    };

    NTSTATUS st = BCryptOpenAlgorithmProvider(&hAlg, BCRYPT_ECDSA_P256_ALGORITHM, nullptr, 0);
    if (!BCRYPT_SUCCESS(st)) {
        m_lastError = QStringLiteral("CNG BCryptOpenAlgorithmProvider failed");
        cleanup();
        return false;
    }

    st = BCryptGenerateKeyPair(hAlg, &hKey, 256, 0);
    if (!BCRYPT_SUCCESS(st)) {
        m_lastError = QStringLiteral("CNG BCryptGenerateKeyPair failed");
        cleanup();
        return false;
    }

    st = BCryptFinalizeKeyPair(hKey, 0);
    if (!BCRYPT_SUCCESS(st)) {
        m_lastError = QStringLiteral("CNG BCryptFinalizeKeyPair failed");
        cleanup();
        return false;
    }

    ULONG blobSize = 0;
    st = BCryptExportKey(hKey, nullptr, BCRYPT_ECCPRIVATE_BLOB, nullptr, 0, &blobSize, 0);
    if (!BCRYPT_SUCCESS(st) || blobSize < sizeof(BCRYPT_ECCKEY_BLOB) + 96) {
        m_lastError = QStringLiteral("CNG BCryptExportKey size query failed");
        cleanup();
        return false;
    }

    QByteArray blob(static_cast<int>(blobSize), '\0');
    st = BCryptExportKey(hKey, nullptr, BCRYPT_ECCPRIVATE_BLOB,
                         reinterpret_cast<PUCHAR>(blob.data()), blobSize, &blobSize, 0);
    if (!BCRYPT_SUCCESS(st)) {
        m_lastError = QStringLiteral("CNG BCryptExportKey failed");
        cleanup();
        return false;
    }

    const auto *hdr = reinterpret_cast<const BCRYPT_ECCKEY_BLOB *>(blob.constData());
    const int coordLen = static_cast<int>(hdr->cbKey);  // 32 bytes for P-256
    if (coordLen != 32 || blob.size() < static_cast<int>(sizeof(BCRYPT_ECCKEY_BLOB)) + 96) {
        m_lastError = QStringLiteral("Unexpected ECDSA P-256 key blob length");
        cleanup();
        return false;
    }

    const char *raw = blob.constData() + sizeof(BCRYPT_ECCKEY_BLOB);
    const QByteArray pubX(raw, 32);
    const QByteArray pubY(raw + 32, 32);
    const QByteArray privD(raw + 64, 32);

    QByteArray uncompressedPub;
    uncompressedPub.reserve(65);
    uncompressedPub.append(static_cast<char>(0x04));
    uncompressedPub.append(pubX);
    uncompressedPub.append(pubY);

    // 1. Encode PKCS#8 EC PrivateKeyInfo PEM (RFC 5958 + RFC 5915)
    const QByteArray ecPrivInner = derSequence(
        derSmallInt(1) +
        derOctetString(privD) +
        derExplicitTag(1, derBitString(uncompressedPub)));
    const QByteArray algEcP256 = derSequence(oidEcPublicKey() + oidPrime256v1());
    const QByteArray pkcs8Der = derSequence(
        derSmallInt(0) +
        algEcP256 +
        derOctetString(ecPrivInner));
    const QByteArray keyPem = toPem(pkcs8Der, "PRIVATE KEY");

    // 2. Build X.509 v3 TBSCertificate
    QByteArray serial(16, '\0');
    QRandomGenerator::system()->generate(
        reinterpret_cast<quint32 *>(serial.data()),
        reinterpret_cast<quint32 *>(serial.data() + 16));
    serial[0] = static_cast<char>((static_cast<unsigned char>(serial[0]) & 0x7F) | 0x01);  // positive non-zero

    const QByteArray sigAlg = derSequence(oidEcdsaWithSha256());
    const QString cn = commonName.trimmed().isEmpty() ? QStringLiteral("HajimiDesktop") : commonName.trimmed();
    const QByteArray nameDer = derSequence(derSet(derSequence(oidCommonName() + derUtf8String(cn))));

    const QDateTime nowUtc = QDateTime::currentDateTimeUtc();
    const QByteArray validityDer = derSequence(
        derUtcTime(nowUtc.addDays(-1)) +
        derUtcTime(nowUtc.addYears(10)));

    const QByteArray spkiDer = derSequence(algEcP256 + derBitString(uncompressedPub));

    // Extensions: BasicConstraints(CA=false), KeyUsage(digitalSignature), ExtKeyUsage(serverAuth), SAN(localhost, 127.0.0.1)
    const QByteArray extBasic = derSequence(oidBasicConstraints() + derBoolean(true) + derOctetString(derSequence(QByteArray())));
    const QByteArray extKeyUsage = derSequence(oidKeyUsage() + derBoolean(true) + derOctetString(derBitString(QByteArray(1, static_cast<char>(0x80)), 7)));
    const QByteArray extEku = derSequence(oidExtKeyUsage() + derOctetString(derSequence(oidServerAuth())));
    const QByteArray sanDnsLocalhost = derTag(0x82, QByteArrayLiteral("localhost"));
    const char loopbackBytes[4] = {127, 0, 0, 1};
    const QByteArray sanIpLoopback = derTag(0x87, QByteArray(loopbackBytes, 4));
    const QByteArray extSan = derSequence(oidSubjectAltName() + derOctetString(derSequence(sanDnsLocalhost + sanIpLoopback)));
    const QByteArray extensionsDer = derExplicitTag(3, derSequence(extBasic + extKeyUsage + extEku + extSan));

    const QByteArray tbsCert = derSequence(
        derExplicitTag(0, derSmallInt(2)) +  // v3
        derUnsignedInteger(serial) +
        sigAlg +
        nameDer +
        validityDer +
        nameDer +
        spkiDer +
        extensionsDer);

    // 3. Sign SHA-256(TBSCertificate) with Windows CNG
    const QByteArray digest = QCryptographicHash::hash(tbsCert, QCryptographicHash::Sha256);
    UCHAR rawSig[64] = {};
    ULONG sigLen = 0;
    st = BCryptSignHash(hKey, nullptr,
                        const_cast<PUCHAR>(reinterpret_cast<const unsigned char *>(digest.constData())),
                        static_cast<ULONG>(digest.size()),
                        rawSig, sizeof(rawSig), &sigLen, 0);
    cleanup();

    if (!BCRYPT_SUCCESS(st) || sigLen != 64) {
        m_lastError = QStringLiteral("CNG BCryptSignHash failed");
        return false;
    }

    const QByteArray sigR(reinterpret_cast<const char *>(rawSig), 32);
    const QByteArray sigS(reinterpret_cast<const char *>(rawSig + 32), 32);
    const QByteArray derEcdsaSig = derSequence(derUnsignedInteger(sigR) + derUnsignedInteger(sigS));

    const QByteArray fullCertDer = derSequence(tbsCert + sigAlg + derBitString(derEcdsaSig));
    const QByteArray certPem = toPem(fullCertDer, "CERTIFICATE");

    // 4. Verify Qt loads BOTH cert & private key cleanly before persisting
    QSslCertificate loadedCert(certPem, QSsl::Pem);
    QSslKey loadedKey(keyPem, QSsl::Ec, QSsl::Pem, QSsl::PrivateKey);
    if (loadedCert.isNull() || loadedKey.isNull()) {
        m_lastError = QStringLiteral("Qt failed to parse generated ECDSA certificate or PKCS#8 private key");
        return false;
    }

    {
        QSaveFile cf(certPath);
        if (!cf.open(QIODevice::WriteOnly)) {
            m_lastError = QStringLiteral("Cannot open cert file for writing");
            return false;
        }
        cf.write(certPem);
        if (!cf.commit()) {
            m_lastError = QStringLiteral("Cannot commit cert file");
            return false;
        }
    }
    {
        QSaveFile kf(keyPath);
        if (!kf.open(QIODevice::WriteOnly)) {
            m_lastError = QStringLiteral("Cannot open key file for writing");
            return false;
        }
        kf.write(keyPem);
        kf.setPermissions(QFileDevice::ReadOwner | QFileDevice::WriteOwner);
        if (!kf.commit()) {
            m_lastError = QStringLiteral("Cannot commit key file");
            return false;
        }
    }

    m_certificate = loadedCert;
    m_privateKey = loadedKey;
    m_sha256Fingerprint = QString::fromLatin1(loadedCert.digest(QCryptographicHash::Sha256).toHex()).toLower();
    m_lastError.clear();
    return m_sha256Fingerprint.size() == 64;
#else
    Q_UNUSED(certPath);
    Q_UNUSED(keyPath);
    Q_UNUSED(commonName);
    m_lastError = QStringLiteral("Native CNG certificate generator is Windows-only");
    return false;
#endif
}

QSslConfiguration CertificateManager::buildServerSslConfig() const {
    QSslConfiguration cfg = QSslConfiguration::defaultConfiguration();
    cfg.setProtocol(QSsl::TlsV1_2OrLater);
    cfg.setLocalCertificate(m_certificate);
    cfg.setPrivateKey(m_privateKey);
    cfg.setPeerVerifyMode(QSslSocket::VerifyNone);
    return cfg;
}

}  // namespace hajimi
