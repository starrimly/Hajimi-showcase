#include "core/PairingManager.h"

#include "core/LanAddressResolver.h"

#include <QRandomGenerator>
#include <QUrl>
#include <QUrlQuery>

namespace hajimi {

namespace {

bool constantTimeEqualStr(const QString &a, const QString &b) {
    const QByteArray ba = a.trimmed().toUtf8();
    const QByteArray bb = b.trimmed().toUtf8();
    if (ba.size() != bb.size() || ba.isEmpty()) {
        return false;
    }
    unsigned char diff = 0;
    for (int i = 0; i < ba.size(); ++i) {
        diff |= static_cast<unsigned char>(ba.at(i)) ^ static_cast<unsigned char>(bb.at(i));
    }
    return diff == 0;
}

}  // namespace

PairingManager::PairingManager(QObject *parent) : QObject(parent) {}

QString PairingManager::generateRandomHex(int byteCount) {
    QByteArray raw(byteCount, '\0');
    auto *rng = QRandomGenerator::system();
    for (int i = 0; i < byteCount; i += 4) {
        const quint32 v = rng->generate();
        for (int b = 0; b < 4 && (i + b) < byteCount; ++b) {
            raw[i + b] = static_cast<char>((v >> (b * 8)) & 0xFF);
        }
    }
    return QString::fromLatin1(raw.toHex()).toLower();
}

QStringList PairingManager::collectBestLanHosts() {
    return LanAddressResolver::collectBestLanHosts();
}

QString PairingManager::buildV2PairUri(const QString &deviceName,
                                       quint16 port,
                                       const QString &oneTimeToken,
                                       const QString &certFingerprintHex,
                                       const QStringList &hosts) {
    QUrl url;
    url.setScheme(QStringLiteral("hajimilink"));
    url.setHost(QStringLiteral("pair"));

    QUrlQuery query;
    query.addQueryItem(QStringLiteral("v"), QStringLiteral("2"));
    query.addQueryItem(QStringLiteral("n"), deviceName);
    query.addQueryItem(QStringLiteral("p"), QString::number(port));
    query.addQueryItem(QStringLiteral("h"), hosts.join(QLatin1Char(',')));
    query.addQueryItem(QStringLiteral("pt"), oneTimeToken);
    query.addQueryItem(QStringLiteral("fp"), certFingerprintHex.trimmed().toLower());
    query.addQueryItem(QStringLiteral("tls"), QStringLiteral("1"));
    url.setQuery(query);
    return url.toString(QUrl::FullyEncoded);
}

PairingBundle PairingManager::rotatePairingBundle(const QString &deviceName,
                                                  quint16 port,
                                                  const QString &certFingerprintHex) {
    m_oneTimeConsumed = false;
    m_current.oneTimePairToken = generateRandomHex(16);
    const quint32 pin = QRandomGenerator::system()->bounded(1000000U);
    m_current.sixDigitCode = QStringLiteral("%1").arg(pin, 6, 10, QLatin1Char('0'));
    m_current.expiresAtEpochSec = QDateTime::currentSecsSinceEpoch() + kDefaultTtlSec;
    m_current.hosts = collectBestLanHosts();
    m_current.qrUri = buildV2PairUri(deviceName, port, m_current.oneTimePairToken, certFingerprintHex, m_current.hosts);
    emit bundleUpdated(m_current);
    return m_current;
}

int PairingManager::secondsRemaining() const {
    const qint64 rem = m_current.expiresAtEpochSec - QDateTime::currentSecsSinceEpoch();
    return rem > 0 ? static_cast<int>(rem) : 0;
}

bool PairingManager::isExpired() const {
    return m_oneTimeConsumed || secondsRemaining() <= 0 || m_current.oneTimePairToken.isEmpty();
}

bool PairingManager::consumeOneTimeToken(const QString &candidate) {
    if (isExpired()) {
        return false;
    }
    if (!constantTimeEqualStr(candidate, m_current.oneTimePairToken)) {
        return false;
    }
    m_oneTimeConsumed = true;
    return true;
}

bool PairingManager::verifyAndRotateSixDigitCode(const QString &candidate,
                                                 const QString &deviceName,
                                                 quint16 port,
                                                 const QString &certFingerprintHex) {
    QString digits;
    for (const QChar &ch : candidate) {
        if (ch.isDigit()) digits.append(ch);
    }
    if (digits.size() != 6 || m_current.sixDigitCode.isEmpty() || secondsRemaining() <= 0) {
        return false;
    }
    if (!constantTimeEqualStr(digits, m_current.sixDigitCode)) {
        return false;
    }
    rotatePairingBundle(deviceName, port, certFingerprintHex);
    return true;
}

}  // namespace hajimi
