#pragma once

#include <QJsonObject>
#include <QList>
#include <QString>
#include <QStringList>

namespace hajimi {

struct WatchedProcessSnapshot {
    QString name;
    bool alive = false;
    int pidCount = 0;
};

struct SystemTelemetrySnapshot {
    QString hostName;
    double timestampSec = 0.0;
    double cpuPercent = 0.0;
    double memoryPercent = 0.0;
    double diskPercent = 0.0;         // system drive (C:\) usage
    int runningProcessCount = 0;      // total running .exe count
    qint64 uptimeSec = 0;
    QList<WatchedProcessSnapshot> watchedProcesses;
    int batteryPercent = -1;
    bool batteryCharging = false;
    bool userActive = false;
    bool allHealthy = true;
    QString reason;

    QJsonObject toStatusJson() const;
    QString healthSignature() const;
};

/**
 * Ultra-lightweight native Win32 system telemetry collector (GetSystemTimes, GlobalMemoryStatusEx,
 * CreateToolhelp32Snapshot). Runs in < 0.5 ms per sample with zero external subprocesses.
 */
class SystemMonitor {
public:
    SystemMonitor();

    virtual ~SystemMonitor() = default;
    virtual SystemTelemetrySnapshot collect(const QString &hostName, const QStringList &watchedProcesses);

    /**
     * Enumerates every running `.exe` process name on this Windows host via a single
     * `CreateToolhelp32Snapshot` pass, de-duplicated case-insensitively and sorted with common
     * developer tools first, then alphabetically. Returns an empty list on non-Windows hosts.
     */
    static QStringList enumerateRunningProcesses();

    /** System drive (C:\) used-percentage, 0..100. */
    static double sampleSystemDiskPercent();

private:
    double sampleCpuPercent();
    double sampleMemoryPercent() const;
    qint64 sampleUptimeSec() const;
    QList<WatchedProcessSnapshot> sampleWatchedProcesses(const QStringList &watched) const;
    QList<WatchedProcessSnapshot> sampleWatchedProcesses(const QStringList &watched,
                                                         const QStringList &runningProcesses) const;

    quint64 m_prevIdle = 0;
    quint64 m_prevKernel = 0;
    quint64 m_prevUser = 0;
    bool m_hasCpuBaseline = false;
};

}  // namespace hajimi
