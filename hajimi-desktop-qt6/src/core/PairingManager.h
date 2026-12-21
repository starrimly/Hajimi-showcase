#pragma once

#include <QDateTime>
#include <QObject>
#include <QString>
#include <QStringList>

namespace hajimi {

struct PairingBundle {
    QString oneTimePairToken;
    QString sixDigitCode;
    qint64 expiresAtEpochSec = 0;
    QString qrUri;
    QStringList hosts;
};

/**
 * Manages short-lived, single-use pairing tokens (5-min TTL) and 6-digit PINs,
 * produces Protocol v2 QR URIs (with LAN IP list, port, one-time token & SHA-256 cert fingerprint),
 * and issues 256-bit shared keys upon successful verification.
 */
class PairingManager : public QObject {
    Q_OBJECT

public:
    explicit PairingManager(QObject *parent = nullptr);

    PairingBundle rotatePairingBundle(const QString &deviceName, quint16 port, const QString &certFingerprintHex);
    const PairingBundle &currentBundle() const { return m_current; }

    int secondsRemaining() const;
    bool isExpired() const;

    bool consumeOneTimeToken(const QString &candidate);
    bool verifyAndRotateSixDigitCode(const QString &candidate,
                                     const QString &deviceName,
                                     quint16 port,
                                     const QString &certFingerprintHex);

    static QString generateRandomHex(int byteCount);
    static QStringList collectBestLanHosts();

signals:
    void bundleUpdated(const hajimi::PairingBundle &bundle);

private:
    static QString buildV2PairUri(const QString &deviceName,
                                  quint16 port,
                                  const QString &oneTimeToken,
                                  const QString &certFingerprintHex,
                                  const QStringList &hosts);

    PairingBundle m_current;
    bool m_oneTimeConsumed = false;
    static constexpr qint64 kDefaultTtlSec = 300;
};

}  // namespace hajimi
