#include "core/LanDiscoveryService.h"

#include "core/PairingManager.h"

#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QNetworkDatagram>
#include <QNetworkInterface>

namespace hajimi {

namespace {

void appendU16BE(QByteArray &out, quint16 v) {
    out.append(static_cast<char>((v >> 8) & 0xFF));
    out.append(static_cast<char>(v & 0xFF));
}

void appendU32BE(QByteArray &out, quint32 v) {
    out.append(static_cast<char>((v >> 24) & 0xFF));
    out.append(static_cast<char>((v >> 16) & 0xFF));
    out.append(static_cast<char>((v >> 8) & 0xFF));
    out.append(static_cast<char>(v & 0xFF));
}

QByteArray encodeDnsName(const QStringList &labels) {
    QByteArray out;
    for (const QString &label : labels) {
        const QByteArray bytes = label.toUtf8().left(63);
        out.append(static_cast<char>(bytes.size()));
        out.append(bytes);
    }
    out.append('\0');
    return out;
}

void appendDnsRecord(QByteArray &out, const QByteArray &name, quint16 type, quint16 cls, quint32 ttl, const QByteArray &rdata) {
    out.append(name);
    appendU16BE(out, type);
    appendU16BE(out, cls);
    appendU32BE(out, ttl);
    appendU16BE(out, static_cast<quint16>(rdata.size()));
    out.append(rdata);
}

QString sanitizeDnsLabel(const QString &raw) {
    QString out;
    for (const QChar &ch : raw) {
        if (ch.isLetterOrNumber() || ch == QLatin1Char('-')) {
            out.append(ch);
        } else if (ch == QLatin1Char(' ') || ch == QLatin1Char('_')) {
            out.append(QLatin1Char('-'));
        }
    }
    return out.isEmpty() ? QStringLiteral("HajimiPC") : out.left(40);
}

}  // namespace

LanDiscoveryService::LanDiscoveryService(QObject *parent) : QObject(parent) {}

LanDiscoveryService::~LanDiscoveryService() {
    stop();
}

bool LanDiscoveryService::start(const QString &hostName, quint16 tlsPort, const QString &certFingerprintHex,
                                bool loopbackOnly) {
    stop();
    m_hostName = hostName;
    m_tlsPort = tlsPort;
    m_certFingerprintHex = certFingerprintHex.trimmed().toLower();

    // 1. Bind UDP 48765 discovery responder
    m_udpSocket = new QUdpSocket(this);
    // An isolated responder can coexist with a running tray and never announces test metadata on LAN.
    if (loopbackOnly) {
        if (!m_udpSocket->bind(QHostAddress::LocalHost, 0)) return false;
        connect(m_udpSocket, &QUdpSocket::readyRead, this, &LanDiscoveryService::onUdpReadyRead);
        return true;
    }
    const bool udpOk = m_udpSocket->bind(
        QHostAddress::AnyIPv4,
        kUdpDiscoveryPort,
        QUdpSocket::ShareAddress | QUdpSocket::ReuseAddressHint);
    if (udpOk) {
        connect(m_udpSocket, &QUdpSocket::readyRead, this, &LanDiscoveryService::onUdpReadyRead);
    }

    // 2. Bind lightweight mDNS 224.0.0.251:5353 responder (best-effort; never blocks startup if port busy)
    m_mdnsSocket = new QUdpSocket(this);
    if (m_mdnsSocket->bind(QHostAddress::AnyIPv4, kMdnsPort, QUdpSocket::ShareAddress | QUdpSocket::ReuseAddressHint)) {
        const QHostAddress mdnsGroup(QStringLiteral("224.0.0.251"));
        const auto ifaces = QNetworkInterface::allInterfaces();
        for (const QNetworkInterface &iface : ifaces) {
            if (iface.flags().testFlag(QNetworkInterface::IsUp)
                && iface.flags().testFlag(QNetworkInterface::IsRunning)
                && iface.flags().testFlag(QNetworkInterface::CanMulticast)
                && !iface.flags().testFlag(QNetworkInterface::IsLoopBack)) {
                m_mdnsSocket->joinMulticastGroup(mdnsGroup, iface);
            }
        }
        connect(m_mdnsSocket, &QUdpSocket::readyRead, this, &LanDiscoveryService::onMdnsReadyRead);
    }

    broadcastAnnounceNow();
    return udpOk;
}

void LanDiscoveryService::updateMetadata(const QString &hostName, quint16 tlsPort, const QString &certFingerprintHex) {
    m_hostName = hostName;
    m_tlsPort = tlsPort;
    m_certFingerprintHex = certFingerprintHex.trimmed().toLower();
    broadcastAnnounceNow();
}

void LanDiscoveryService::stop() {
    if (m_udpSocket) {
        m_udpSocket->close();
        m_udpSocket->deleteLater();
        m_udpSocket = nullptr;
    }
    if (m_mdnsSocket) {
        m_mdnsSocket->close();
        m_mdnsSocket->deleteLater();
        m_mdnsSocket = nullptr;
    }
}

QByteArray LanDiscoveryService::buildUdpAnnounceJson() const {
    QJsonObject obj;
    obj.insert(QStringLiteral("type"), QStringLiteral("hajimi_announce"));
    obj.insert(QStringLiteral("v"), 2);
    obj.insert(QStringLiteral("host_name"), m_hostName);
    obj.insert(QStringLiteral("port"), static_cast<int>(m_tlsPort));
    obj.insert(QStringLiteral("tls"), true);
    obj.insert(QStringLiteral("cert_fingerprint"), m_certFingerprintHex);

    QJsonArray hostsArr;
    for (const QString &ip : PairingManager::collectBestLanHosts()) {
        hostsArr.append(ip);
    }
    obj.insert(QStringLiteral("hosts"), hostsArr);
    return QJsonDocument(obj).toJson(QJsonDocument::Compact);
}

void LanDiscoveryService::broadcastAnnounceNow() {
    if (m_udpSocket && m_udpSocket->localAddress().isLoopback()) return;
    if (m_udpSocket) {
        const QByteArray payload = buildUdpAnnounceJson();
        m_udpSocket->writeDatagram(payload, QHostAddress::Broadcast, kUdpDiscoveryPort);
    }
    if (m_mdnsSocket && m_mdnsSocket->state() == QAbstractSocket::BoundState) {
        const QByteArray mdnsPkt = buildMdnsResponsePacket(0);
        if (!mdnsPkt.isEmpty()) {
            m_mdnsSocket->writeDatagram(mdnsPkt, QHostAddress(QStringLiteral("224.0.0.251")), kMdnsPort);
        }
    }
}

void LanDiscoveryService::onUdpReadyRead() {
    if (!m_udpSocket) return;
    while (m_udpSocket->hasPendingDatagrams()) {
        const QNetworkDatagram dg = m_udpSocket->receiveDatagram();
        if (!dg.isValid()) continue;
        const QJsonDocument doc = QJsonDocument::fromJson(dg.data());
        if (!doc.isObject()) continue;
        const QJsonObject req = doc.object();
        if (req.value(QStringLiteral("type")).toString() != QStringLiteral("hajimi_discover")) {
            continue;
        }
        const QString targetFp = req.value(QStringLiteral("cert_fingerprint")).toString().trimmed().toLower();
        if (!targetFp.isEmpty() && targetFp != m_certFingerprintHex) {
            continue;
        }
        const QByteArray reply = buildUdpAnnounceJson();
        m_udpSocket->writeDatagram(reply, dg.senderAddress(), static_cast<quint16>(dg.senderPort()));
    }
}

QByteArray LanDiscoveryService::buildMdnsResponsePacket(quint16 transactionId) const {
    const QStringList hosts = PairingManager::collectBestLanHosts();
    QHostAddress primaryIp;
    for (const QString &h : hosts) {
        if (h != QStringLiteral("127.0.0.1")) {
            primaryIp = QHostAddress(h);
            break;
        }
    }
    if (primaryIp.isNull()) {
        return {};
    }

    const QString safeHost = sanitizeDnsLabel(m_hostName);
    const QByteArray serviceTypeName = encodeDnsName({QStringLiteral("_hajimilink"), QStringLiteral("_tcp"), QStringLiteral("local")});
    const QByteArray instanceName = encodeDnsName({safeHost, QStringLiteral("_hajimilink"), QStringLiteral("_tcp"), QStringLiteral("local")});
    const QByteArray hostLocalName = encodeDnsName({safeHost, QStringLiteral("local")});

    QByteArray pkt;
    // DNS Header: ID, Flags=0x8400 (Response + Authoritative), QD=0, AN=4, NS=0, AR=0
    appendU16BE(pkt, transactionId);
    appendU16BE(pkt, 0x8400);
    appendU16BE(pkt, 0);
    appendU16BE(pkt, 4);
    appendU16BE(pkt, 0);
    appendU16BE(pkt, 0);

    // 1. PTR: _hajimilink._tcp.local -> <host>._hajimilink._tcp.local
    appendDnsRecord(pkt, serviceTypeName, 12, 1, 120, instanceName);

    // 2. SRV: <host>._hajimilink._tcp.local -> port + <host>.local
    QByteArray srvData;
    appendU16BE(srvData, 0);  // priority
    appendU16BE(srvData, 0);  // weight
    appendU16BE(srvData, m_tlsPort);
    srvData.append(hostLocalName);
    appendDnsRecord(pkt, instanceName, 33, 0x8001, 120, srvData);

    // 3. TXT: v=2, tls=1, fp=<sha256>, host_name=<hostName>
    QByteArray txtData;
    const QStringList entries = {
        QStringLiteral("v=2"),
        QStringLiteral("tls=1"),
        QStringLiteral("fp=%1").arg(m_certFingerprintHex),
        QStringLiteral("host_name=%1").arg(m_hostName),
    };
    for (const QString &kv : entries) {
        const QByteArray b = kv.toUtf8().left(250);
        txtData.append(static_cast<char>(b.size()));
        txtData.append(b);
    }
    appendDnsRecord(pkt, instanceName, 16, 0x8001, 120, txtData);

    // 4. A: <host>.local -> IPv4
    QByteArray aData;
    appendU32BE(aData, primaryIp.toIPv4Address());
    appendDnsRecord(pkt, hostLocalName, 1, 0x8001, 120, aData);

    return pkt;
}

void LanDiscoveryService::onMdnsReadyRead() {
    if (!m_mdnsSocket) return;
    while (m_mdnsSocket->hasPendingDatagrams()) {
        const QNetworkDatagram dg = m_mdnsSocket->receiveDatagram();
        const QByteArray data = dg.data();
        if (data.size() < 12) continue;
        // Ignore responses (QR bit set)
        if (static_cast<unsigned char>(data.at(2)) & 0x80) continue;
        // Quick case-insensitive check for "_hajimilink" query label
        if (!data.toLower().contains("_hajimilink")) continue;

        const QByteArray resp = buildMdnsResponsePacket(0);
        if (!resp.isEmpty()) {
            m_mdnsSocket->writeDatagram(resp, QHostAddress(QStringLiteral("224.0.0.251")), kMdnsPort);
        }
    }
}

}  // namespace hajimi
