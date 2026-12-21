#include "core/LanAddressResolver.h"

#include <QHostAddress>
#include <QNetworkInterface>
#include <QSet>

#include <algorithm>

namespace hajimi {

namespace {

const QStringList kVirtualAdapterMarkers = {
    QStringLiteral("wsl"),
    QStringLiteral("hyper-v"),
    QStringLiteral("vethernet"),
    QStringLiteral("virtualbox"),
    QStringLiteral("vbox"),
    QStringLiteral("vmware"),
    QStringLiteral("docker"),
    QStringLiteral("loopback"),
    QStringLiteral("npcap"),
    QStringLiteral("tailscale"),
    QStringLiteral("hamachi"),
    QStringLiteral("zerotier"),
    QStringLiteral("tap-"),
    QStringLiteral("tun"),
    QStringLiteral("wireguard"),
    QStringLiteral("openvpn"),
    QStringLiteral("vpn"),
    QStringLiteral("npf_"),
};

bool parseIPv4(const QString &ip, quint32 *out) {
    QHostAddress addr;
    if (!addr.setAddress(ip.trimmed())) {
        return false;
    }
    if (addr.protocol() != QAbstractSocket::IPv4Protocol) {
        return false;
    }
    if (out) {
        *out = addr.toIPv4Address();
    }
    return true;
}

}  // namespace

bool LanAddressResolver::isVirtualInterfaceName(const QString &name) {
    const QString lower = name.toLower();
    if (lower.trimmed().isEmpty()) {
        return false;
    }
    for (const QString &marker : kVirtualAdapterMarkers) {
        if (lower.contains(marker)) {
            return true;
        }
    }
    return false;
}

bool LanAddressResolver::isPrivateLanIPv4(const QString &ip) {
    quint32 raw = 0;
    if (!parseIPv4(ip, &raw)) {
        return false;
    }
    const quint32 a = (raw >> 24) & 0xFF;
    const quint32 b = (raw >> 16) & 0xFF;
    if (a == 192 && b == 168) return true;
    if (a == 10) return true;
    if (a == 172 && b >= 16 && b <= 31) return true;
    return false;
}

bool LanAddressResolver::isUsablePrivateLanIPv4(const QString &ip) {
    quint32 raw = 0;
    if (!parseIPv4(ip, &raw)) {
        return false;
    }
    const quint32 a = (raw >> 24) & 0xFF;
    const quint32 b = (raw >> 16) & 0xFF;
    if (a == 0 || a == 127 || a >= 224) return false;               // invalid, loopback, multicast/reserved
    if (a == 169 && b == 254) return false;                          // APIPA
    if (a == 255 && b == 255 && ((raw >> 8) & 0xFF) == 255) return false;
    return isPrivateLanIPv4(ip);
}

int LanAddressResolver::physicalRank(const QString &ip) {
    quint32 raw = 0;
    if (!parseIPv4(ip, &raw)) {
        return 99;
    }
    const quint32 a = (raw >> 24) & 0xFF;
    const quint32 b = (raw >> 16) & 0xFF;
    if (a == 192 && b == 168) return 0;
    if (a == 10) return 1;
    if (a == 172 && b >= 16 && b <= 31) return 2;
    return 50;
}

QStringList LanAddressResolver::resolve(const QList<InterfaceEntry> &entries) {
    struct Candidate {
        QString ip;
        int rank = 99;
        int order = 0;
    };

    QList<Candidate> physical;
    QList<Candidate> fallback;
    QSet<QString> seen;
    int order = 0;

    for (const InterfaceEntry &entry : entries) {
        if (!entry.isUp || !entry.isRunning || entry.isLoopback) {
            continue;
        }
        const bool isVirtual = entry.isVirtual
                               || isVirtualInterfaceName(entry.name)
                               || isVirtualInterfaceName(entry.description);
        for (const QString &rawIp : entry.ipv4Addresses) {
            const QString ip = rawIp.trimmed();
            if (ip.isEmpty() || seen.contains(ip)) {
                continue;
            }
            if (!isUsablePrivateLanIPv4(ip)) {
                continue;
            }
            seen.insert(ip);
            Candidate c;
            c.ip = ip;
            c.rank = physicalRank(ip);
            c.order = order++;
            if (isVirtual) {
                fallback.append(c);
            } else {
                physical.append(c);
            }
        }
    }

    auto sortByRank = [](QList<Candidate> &list) {
        std::stable_sort(list.begin(), list.end(), [](const Candidate &lhs, const Candidate &rhs) {
            if (lhs.rank != rhs.rank) return lhs.rank < rhs.rank;
            return lhs.order < rhs.order;
        });
    };
    sortByRank(physical);
    sortByRank(fallback);

    QStringList ordered;
    for (const Candidate &c : physical) {
        if (!ordered.contains(c.ip)) {
            ordered.append(c.ip);
        }
    }
    if (ordered.isEmpty()) {
        // Degrade gracefully: no physical NIC found, so surface virtual adapters instead of nothing.
        for (const Candidate &c : fallback) {
            if (!ordered.contains(c.ip)) {
                ordered.append(c.ip);
            }
        }
    }
    while (ordered.size() > 3) {
        ordered.removeLast();
    }
    if (!ordered.contains(QStringLiteral("127.0.0.1"))) {
        ordered.append(QStringLiteral("127.0.0.1"));
    }
    return ordered;
}

QStringList LanAddressResolver::collectBestLanHosts() {
    QList<InterfaceEntry> entries;
    const auto interfaces = QNetworkInterface::allInterfaces();
    for (const QNetworkInterface &iface : interfaces) {
        InterfaceEntry entry;
        entry.name = iface.name();
        entry.description = iface.humanReadableName();
        const auto flags = iface.flags();
        const bool isVirtual = iface.type() == QNetworkInterface::Virtual
                               || isVirtualInterfaceName(entry.name)
                               || isVirtualInterfaceName(entry.description);
        entry.isUp = flags.testFlag(QNetworkInterface::IsUp);
        entry.isRunning = flags.testFlag(QNetworkInterface::IsRunning);
        entry.isLoopback = flags.testFlag(QNetworkInterface::IsLoopBack)
                           || entry.name.compare(QStringLiteral("lo"), Qt::CaseInsensitive) == 0;
        entry.isVirtual = isVirtual;
        for (const QNetworkAddressEntry &addr : iface.addressEntries()) {
            if (addr.ip().protocol() == QAbstractSocket::IPv4Protocol) {
                entry.ipv4Addresses.append(addr.ip().toString());
            }
        }
        entries.append(entry);
    }
    return resolve(entries);
}

QString LanAddressResolver::primaryLanHost(const QStringList &hosts) {
    for (const QString &ip : hosts) {
        if (ip != QStringLiteral("127.0.0.1") && isPrivateLanIPv4(ip)) {
            return ip;
        }
    }
    return hosts.isEmpty() ? QStringLiteral("127.0.0.1") : hosts.first();
}

}  // namespace hajimi
