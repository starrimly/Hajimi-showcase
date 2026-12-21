#pragma once

#include <QSslCertificate>
#include <QSslConfiguration>
#include <QSslKey>
#include <QString>

namespace hajimi {

/**
 * Generates and persists a local ECDSA P-256 self-signed X.509 v3 TLS certificate using
 * native Windows CNG (bcrypt.lib) with zero external openssl.exe runtime dependency.
 * Provides a stable SHA-256 leaf certificate fingerprint for Android certificate pinning.
 */
class CertificateManager {
public:
    explicit CertificateManager(const QString &storageDir);

    bool ensureLoadedOrGenerate(const QString &commonName = QStringLiteral("HajimiDesktop"));

    bool isValid() const { return !m_certificate.isNull() && !m_privateKey.isNull() && m_sha256Fingerprint.size() == 64; }
    const QSslCertificate &certificate() const { return m_certificate; }
    const QSslKey &privateKey() const { return m_privateKey; }
    QString sha256Fingerprint() const { return m_sha256Fingerprint; }
    QString lastError() const { return m_lastError; }

    QSslConfiguration buildServerSslConfig() const;

private:
    bool loadExisting(const QString &certPath, const QString &keyPath);
    bool generateAndPersist(const QString &certPath, const QString &keyPath, const QString &commonName);

    QString m_tlsDir;
    QSslCertificate m_certificate;
    QSslKey m_privateKey;
    QString m_sha256Fingerprint;
    QString m_lastError;
};

}  // namespace hajimi
