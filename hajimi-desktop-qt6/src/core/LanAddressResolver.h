#pragma once

#include <QString>
#include <QStringList>

namespace hajimi {

/**
 * Pure, dependency-injected LAN IPv4 candidate resolver.
 *
 * Guarantees:
 * - Drops loopback (`127.*`), APIPA (`169.254.*`), multicast/broadcast and invalid addresses.
 * - Drops addresses belonging to virtual adapters (WSL, Hyper-V, vEthernet, VirtualBox, VMware,
 *   Docker, Loopback, Npcap, Tailscale) unless no physical NIC survives (graceful fallback).
 * - Orders physical private LANs first (`192.168.*`, then `10.*`, then non-virtual `172.16-31.*`).
 * - Always appends `127.0.0.1` last for USB `adb reverse` compatibility.
 */
class LanAddressResolver {
public:
    struct InterfaceEntry {
        QString name;
        QString description;
        bool isUp = true;
        bool isRunning = true;
        bool isLoopback = false;
        bool isVirtual = false;
        QStringList ipv4Addresses;
    };

    static bool isVirtualInterfaceName(const QString &name);
    static bool isUsablePrivateLanIPv4(const QString &ip);
    static bool isPrivateLanIPv4(const QString &ip);
    static int physicalRank(const QString &ip);
    static QStringList resolve(const QList<InterfaceEntry> &entries);
    static QStringList collectBestLanHosts();
    static QString primaryLanHost(const QStringList &hosts);
};

}  // namespace hajimi
