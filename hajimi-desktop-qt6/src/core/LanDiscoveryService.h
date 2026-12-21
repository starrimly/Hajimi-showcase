#pragma once

#include <QHostAddress>
#include <QObject>
#include <QString>
#include <QStringList>
#include <QUdpSocket>

namespace hajimi {

/**
 * Dual LAN discovery responder for Hajimi Desktop:
 * 1. UDP broadcast/unicast beacon on port 48765 (instant discovery & DHCP IP-change reconnect).
 * 2. Lightweight mDNS/DNS-SD responder on 224.0.0.251:5353 for `_hajimilink._tcp.local.`
 *    (interoperates natively with Android NsdManager).
 *
 * Security: NEVER transmits any pairing tokens or shared keys over UDP/mDNS — only public host
 * name, TLS port, LAN IPv4 addresses, and public SHA-256 certificate fingerprint.
 */
class LanDiscoveryService : public QObject {
    Q_OBJECT

public:
    static constexpr quint16 kUdpDiscoveryPort = 48765;
    static constexpr quint16 kMdnsPort = 5353;

    explicit LanDiscoveryService(QObject *parent = nullptr);
    ~LanDiscoveryService() override;

    bool start(const QString &hostName, quint16 tlsPort, const QString &certFingerprintHex,
               bool loopbackOnly = false);
    quint16 discoveryPort() const { return m_udpSocket ? m_udpSocket->localPort() : 0; }
    void updateMetadata(const QString &hostName, quint16 tlsPort, const QString &certFingerprintHex);
    void stop();
    void broadcastAnnounceNow();

private slots:
    void onUdpReadyRead();
    void onMdnsReadyRead();

private:
    QByteArray buildUdpAnnounceJson() const;
    QByteArray buildMdnsResponsePacket(quint16 transactionId) const;

    QUdpSocket *m_udpSocket = nullptr;
    QUdpSocket *m_mdnsSocket = nullptr;
    QString m_hostName;
    quint16 m_tlsPort = 8765;
    QString m_certFingerprintHex;
};

}  // namespace hajimi
