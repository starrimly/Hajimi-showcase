#include "core/SystemMonitor.h"

#include <QDateTime>
#include <QDir>
#include <QFile>
#include <QHash>
#include <QJsonArray>
#include <QSet>
#include <algorithm>
#include <cmath>

#ifdef Q_OS_WIN
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <tlhelp32.h>
#endif

namespace hajimi {

QJsonObject SystemTelemetrySnapshot::toStatusJson() const {
    QJsonObject obj;
    obj.insert(QStringLiteral("type"), QStringLiteral("status"));
    obj.insert(QStringLiteral("protocol_version"), 2);
    obj.insert(QStringLiteral("host_name"), hostName);
    obj.insert(QStringLiteral("timestamp"), timestampSec);
    obj.insert(QStringLiteral("cpu_percent"), std::round(cpuPercent * 10.0) / 10.0);
    obj.insert(QStringLiteral("memory_percent"), std::round(memoryPercent * 10.0) / 10.0);
    obj.insert(QStringLiteral("disk_percent"), std::round(diskPercent * 10.0) / 10.0);
    obj.insert(QStringLiteral("running_process_count"), runningProcessCount);
    obj.insert(QStringLiteral("uptime_sec"), uptimeSec);

    if (batteryPercent >= 0 && batteryPercent <= 100) {
        obj.insert("battery_percent", batteryPercent);
        obj.insert("battery_charging", batteryCharging);
    }
    obj.insert("user_active", userActive);
    QJsonArray procs;
    for (const WatchedProcessSnapshot &p : watchedProcesses) {
        QJsonObject po;
        po.insert(QStringLiteral("name"), p.name);
        po.insert(QStringLiteral("alive"), p.alive);
        po.insert(QStringLiteral("pid_count"), p.pidCount);
        procs.append(po);
    }
    obj.insert(QStringLiteral("watched_processes"), procs);
    obj.insert(QStringLiteral("all_healthy"), allHealthy);
    obj.insert(QStringLiteral("reason"), reason);

    QJsonArray caps;
    caps.append(QStringLiteral("heartbeat"));
    caps.append(QStringLiteral("process_watch"));
    caps.append(QStringLiteral("module_bus"));
    obj.insert(QStringLiteral("capabilities"), caps);
    return obj;
}

QString SystemTelemetrySnapshot::healthSignature() const {
    QString sig = allHealthy ? QStringLiteral("1|") : QStringLiteral("0|");
    for (const WatchedProcessSnapshot &p : watchedProcesses) {
        sig += p.name + QLatin1Char(':') + (p.alive ? QLatin1Char('1') : QLatin1Char('0'))
               + QLatin1Char(':') + QString::number(p.pidCount) + QLatin1Char(';');
    }
    return sig;
}

SystemMonitor::SystemMonitor() {
    sampleCpuPercent();  // Prime baseline
}

SystemTelemetrySnapshot SystemMonitor::collect(const QString &hostName, const QStringList &watchedProcesses) {
    SystemTelemetrySnapshot snap;
    snap.hostName = hostName;
    snap.timestampSec = static_cast<double>(QDateTime::currentMSecsSinceEpoch()) / 1000.0;
    snap.cpuPercent = sampleCpuPercent();
    snap.memoryPercent = sampleMemoryPercent();
    snap.diskPercent = sampleSystemDiskPercent();
    snap.uptimeSec = sampleUptimeSec();
#ifdef Q_OS_WIN
    SYSTEM_POWER_STATUS power{};
    if (GetSystemPowerStatus(&power) && power.BatteryFlag != 255 &&
        !(power.BatteryFlag & 128) && power.BatteryLifePercent <= 100) {
        snap.batteryPercent = power.BatteryLifePercent;
        snap.batteryCharging = power.ACLineStatus == 1 || (power.BatteryFlag & 8);
    }
    LASTINPUTINFO last{sizeof(LASTINPUTINFO), 0};
    snap.userActive = GetLastInputInfo(&last) && DWORD(GetTickCount() - last.dwTime) < 120000;
#endif

    // One process-table pass feeds both the watch list and the running-process total.
    const QStringList running = enumerateRunningProcesses();
    snap.runningProcessCount = running.size();
    snap.watchedProcesses = sampleWatchedProcesses(watchedProcesses, running);

    QStringList deadNames;
    for (const WatchedProcessSnapshot &p : snap.watchedProcesses) {
        if (!p.alive) {
            deadNames.append(p.name);
        }
    }
    snap.allHealthy = deadNames.isEmpty();
    if (snap.watchedProcesses.isEmpty()) {
        snap.reason = QStringLiteral("电脑运行正常（未指定特定监控进程）");
    } else if (snap.allHealthy) {
        snap.reason = QStringLiteral("全部 %1 个受监控进程运行正常").arg(snap.watchedProcesses.size());
    } else {
        snap.reason = QStringLiteral("受监控进程已退出：%1").arg(deadNames.join(QStringLiteral("、")));
    }
    return snap;
}

double SystemMonitor::sampleCpuPercent() {
#ifdef Q_OS_WIN
    FILETIME idleFt{}, kernelFt{}, userFt{};
    if (!GetSystemTimes(&idleFt, &kernelFt, &userFt)) {
        return 0.0;
    }
    auto toU64 = [](const FILETIME &ft) -> quint64 {
        return (static_cast<quint64>(ft.dwHighDateTime) << 32) | static_cast<quint64>(ft.dwLowDateTime);
    };
    const quint64 idle = toU64(idleFt);
    const quint64 kernel = toU64(kernelFt);
    const quint64 user = toU64(userFt);

    if (!m_hasCpuBaseline) {
        m_prevIdle = idle;
        m_prevKernel = kernel;
        m_prevUser = user;
        m_hasCpuBaseline = true;
        return 0.0;
    }

    const quint64 idleDelta = idle - m_prevIdle;
    const quint64 kernelDelta = kernel - m_prevKernel;
    const quint64 userDelta = user - m_prevUser;
    m_prevIdle = idle;
    m_prevKernel = kernel;
    m_prevUser = user;

    const quint64 total = kernelDelta + userDelta;
    if (total == 0) {
        return 0.0;
    }
    const double busy = static_cast<double>(total > idleDelta ? (total - idleDelta) : 0);
    return qBound(0.0, (busy * 100.0) / static_cast<double>(total), 100.0);
#else
    return 0.0;
#endif
}

double SystemMonitor::sampleMemoryPercent() const {
#ifdef Q_OS_WIN
    MEMORYSTATUSEX mem{};
    mem.dwLength = sizeof(mem);
    if (!GlobalMemoryStatusEx(&mem) || mem.ullTotalPhys == 0) {
        return 0.0;
    }
    const double used = static_cast<double>(mem.ullTotalPhys - mem.ullAvailPhys);
    return qBound(0.0, (used * 100.0) / static_cast<double>(mem.ullTotalPhys), 100.0);
#else
    return 0.0;
#endif
}

qint64 SystemMonitor::sampleUptimeSec() const {
#ifdef Q_OS_WIN
    return static_cast<qint64>(GetTickCount64() / 1000ULL);
#else
    return 0;
#endif
}

double SystemMonitor::sampleSystemDiskPercent() {
#ifdef Q_OS_WIN
    wchar_t systemDir[MAX_PATH + 1] = {0};
    const UINT len = GetSystemWindowsDirectoryW(systemDir, MAX_PATH);
    if (len == 0 || len > MAX_PATH) {
        return 0.0;
    }
    // Reduce "C:\Windows" to the "C:\" volume root for GetDiskFreeSpaceExW.
    wchar_t root[4] = {0};
    root[0] = systemDir[0];
    root[1] = L':';
    root[2] = L'\\';
    root[3] = L'\0';

    ULARGE_INTEGER freeBytesAvailable{};
    ULARGE_INTEGER totalBytes{};
    ULARGE_INTEGER totalFreeBytes{};
    if (!GetDiskFreeSpaceExW(root, &freeBytesAvailable, &totalBytes, &totalFreeBytes) || totalBytes.QuadPart == 0) {
        return 0.0;
    }
    const double used = static_cast<double>(totalBytes.QuadPart - totalFreeBytes.QuadPart);
    return qBound(0.0, (used * 100.0) / static_cast<double>(totalBytes.QuadPart), 100.0);
#else
    return 0.0;
#endif
}

QList<WatchedProcessSnapshot> SystemMonitor::sampleWatchedProcesses(const QStringList &watched) const {
    return sampleWatchedProcesses(watched, enumerateRunningProcesses());
}
QList<WatchedProcessSnapshot> SystemMonitor::sampleWatchedProcesses(const QStringList &watched,
                                                                   const QStringList &runningProcesses) const {
    QList<WatchedProcessSnapshot> result;
    if (watched.isEmpty()) {
        return result;
    }
    QHash<QString, int> counts;
    for (const QString &w : watched) {
        counts.insert(w.trimmed().toLower(), 0);
    }

    for (const QString &exeName : runningProcesses) {
        const QString lower = exeName.toLower();
        if (counts.contains(lower)) {
            counts[lower] = counts.value(lower) + 1;
        } else if (lower.endsWith(QStringLiteral(".exe"))) {
            const QString stem = lower.left(lower.size() - 4);
            if (counts.contains(stem)) {
                counts[stem] = counts.value(stem) + 1;
            }
        }
    }

    for (const QString &w : watched) {
        const QString key = w.trimmed().toLower();
        const int count = counts.value(key, 0);
        WatchedProcessSnapshot item;
        item.name = w.trimmed();
        item.pidCount = count;
        item.alive = count > 0;
        result.append(item);
    }
    return result;
}

QStringList SystemMonitor::enumerateRunningProcesses() {
    QStringList names;
#ifdef Q_OS_WIN
    QStringList rawNames;
    HANDLE snap = CreateToolhelp32Snapshot(TH32CS_SNAPPROCESS, 0);
    if (snap != INVALID_HANDLE_VALUE) {
        PROCESSENTRY32W entry{};
        entry.dwSize = sizeof(entry);
        if (Process32FirstW(snap, &entry)) {
            do {
                const QString exeName = QString::fromWCharArray(entry.szExeFile).trimmed();
                if (!exeName.isEmpty()) {
                    rawNames.append(exeName);
                }
            } while (Process32NextW(snap, &entry));
        }
        CloseHandle(snap);
    }

    QSet<QString> seen;
    static const QStringList kDeveloperFirst = {
        QStringLiteral("code.exe"),
        QStringLiteral("qtcreator.exe"),
        QStringLiteral("notepad.exe"),
        QStringLiteral("notepad++.exe"),
        QStringLiteral("cmd.exe"),
        QStringLiteral("windows terminal"),
        QStringLiteral("windowsterminal.exe"),
        QStringLiteral("powershell.exe"),
        QStringLiteral("pwsh.exe"),
        QStringLiteral("python.exe"),
        QStringLiteral("node.exe"),
        QStringLiteral("java.exe"),
        QStringLiteral("wechat.exe"),
        QStringLiteral("qq.exe"),
        QStringLiteral("clash.exe"),
        QStringLiteral("telegram.exe"),
        QStringLiteral("chrome.exe"),
        QStringLiteral("msedge.exe"),
        QStringLiteral("explorer.exe"),
    };

    QStringList devHits;
    QStringList rest;
    for (const QString &raw : rawNames) {
        if (!raw.endsWith(QStringLiteral(".exe"), Qt::CaseInsensitive)) {
            continue;
        }
        const QString key = raw.toLower();
        if (seen.contains(key)) {
            continue;
        }
        seen.insert(key);
        if (kDeveloperFirst.contains(key)) {
            devHits.append(raw);
        } else {
            rest.append(raw);
        }
    }

    auto byName = [](const QString &a, const QString &b) {
        return a.compare(b, Qt::CaseInsensitive) < 0;
    };
    std::sort(devHits.begin(), devHits.end(), [&](const QString &a, const QString &b) {
        const int ia = kDeveloperFirst.indexOf(a.toLower());
        const int ib = kDeveloperFirst.indexOf(b.toLower());
        if (ia != ib) return ia < ib;
        return byName(a, b);
    });
    std::sort(rest.begin(), rest.end(), byName);

    names = devHits + rest;
#else
    // Non-Windows hosts: fall back to the process-name scan of /proc so the API stays meaningful.
    const QStringList entries = QDir(QStringLiteral("/proc")).entryList(QDir::Dirs | QDir::NoDotAndDotDot);
    QSet<QString> seen;
    for (const QString &pid : entries) {
        bool isPid = false;
        pid.toInt(&isPid);
        if (!isPid) continue;
        QFile comm(QStringLiteral("/proc/%1/comm").arg(pid));
        if (!comm.open(QIODevice::ReadOnly)) continue;
        const QString name = QString::fromUtf8(comm.readAll()).trimmed() + QStringLiteral(".exe");
        if (!name.isEmpty() && !seen.contains(name)) {
            seen.insert(name);
            names.append(name);
        }
    }
    std::sort(names.begin(), names.end(), [](const QString &a, const QString &b) {
        return a.compare(b, Qt::CaseInsensitive) < 0;
    });
#endif
    return names;
}

}  // namespace hajimi
