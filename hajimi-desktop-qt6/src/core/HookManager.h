#pragma once

#include <QJsonObject>
#include <QList>
#include <QObject>
#include <QString>
#include <QStringList>

#include <functional>

namespace hajimi {

class AlertManager;

/** 受保护本地事件钩子的四态。 */
enum class HookEventState {
    Running = 0,
    Completed,
    WaitingInput,
    Failed,
};

QString hookEventStateToWireName(HookEventState state);
/** 解析线上状态；非法值返回 false 且 out 置为 Running。 */
HookEventState hookEventStateFromWireName(const QString &name, bool *ok = nullptr);

struct HookEventRecord {
    QString eventId;
    QString source;
    QString taskId;
    QString sessionId;
    QString model;
    qint64 inputTokens = 0;
    qint64 outputTokens = 0;
    qint64 cacheReadTokens = 0;
    double costUsd = 0;
    HookEventState state = HookEventState::Running;
    QString title;
    QString summary;
    QStringList tailLines;
    qint64 pid = 0;
    int durationSec = 0;
    bool allowStop = false;
    bool allowPause = false;
    bool paused = false;
    qint64 tsMs = 0;
    bool acknowledged = false;

    QString displaySummary() const;
    QJsonObject toJson() const;
    static HookEventRecord fromJson(const QJsonObject &obj);
};

/**
 * 本地事件钩子白名单管理器。
 *
 * - 事件严格清洗、限长、脱敏后只保留最近 50 条；
 * - 60 秒滑动窗口最多 60 次提交，超限拒绝并给出 retry_after；
 * - 动作执行只允许 ack_event / privacy_shield / lock_screen / terminate_pid / pause_task / resume_task，
 *   绝不提供任意 shell 或命令拼接入口。
 */
class HookManager : public QObject {
    Q_OBJECT

public:
    explicit HookManager(QObject *parent = nullptr);

    static constexpr int kMaxRecentEvents = 50;
    static constexpr int kDefaultRateLimit = 60;
    static constexpr int kDefaultRateWindowMs = 60 * 1000;
    static constexpr int kMaxTailLines = 20;
    static constexpr int kMaxTailBytes = 2048;
    static constexpr int kMaxTitleChars = 160;
    static constexpr int kMaxSummaryChars = 600;

    /** 纯函数：清洗、限长、截断与脱敏；非法 state / 空 title 返回空记录并写 errorOut。 */
    static HookEventRecord sanitizeAndParseEvent(const QJsonObject &raw, QString *errorOut);
    /** 对所有敏感凭据形态统一替换为 [REDACTED]。 */
    static QString redactSensitiveText(const QString &text);

    void setAlertManager(AlertManager *manager) { m_alertManager = manager; }
    AlertManager *alertManager() const { return m_alertManager; }

    /** 提交一条事件；限流或校验失败返回 false。retryAfterSec > 0 表示应返回 429。 */
    bool recordEvent(const QJsonObject &raw, QString *errorOut, int *retryAfterSec = nullptr);
    void openUsageLedger(const QString &dir);
    QJsonObject usageTotals(int days) const;
    QList<HookEventRecord> recentEvents() const { return m_events; }
    QJsonObject eventsPayload() const;

    void computePulseFlags(bool &hasActive, bool &hasReady, bool &hasCritical) const;

    /** 严格白名单动作执行；任何未知动作、未注册 PID 或未确认终止一律返回 false。 */
    bool executeAction(const QString &action, const QJsonObject &payload, QString *messageOut);

    void setLockScreenCallback(std::function<bool()> callback) { m_lockScreenCallback = std::move(callback); }
    void setTerminateProcessCallback(std::function<bool(qint64)> callback) {
        m_terminateProcessCallback = std::move(callback);
    }

    /** 仅用于测试：默认 60 次 / 60 秒。 */
    void setRateLimit(int maxRequests, int windowMs);
    int rateLimitMax() const { return m_rateLimitMax; }
    int rateLimitWindowMs() const { return m_rateWindowMs; }

signals:
    void eventAcknowledged(const QString &eventId);
    void hookEventRecorded(const hajimi::HookEventRecord &record);
    void pulseFlagsChanged(bool hasActive, bool hasReady, bool hasCritical);
    void privacyShieldRequested(bool enabled);
    void lockScreenRequested();
    void hookActionExecuted(const QString &action, bool success, const QString &message);

private:
    bool consumeRateSlot(qint64 nowMs, int *retryAfterSec);
    void appendEvent(const HookEventRecord &record);
    void recomputePulseAndNotify();
    void raiseAlertForEvent(const HookEventRecord &record);
    bool defaultLockScreen() const;
    bool defaultTerminateProcess(qint64 pid) const;
    void ackRecords(const QString &eventId, bool all);

    void updateUsage(const HookEventRecord &record);
    QJsonObject m_usageLedger;
    QString m_ledgerPath;
    QList<HookEventRecord> m_events;
    QList<qint64> m_rateTimestamps;
    AlertManager *m_alertManager = nullptr;
    int m_rateLimitMax = kDefaultRateLimit;
    int m_rateWindowMs = kDefaultRateWindowMs;
    bool m_lastActive = false;
    bool m_lastReady = false;
    bool m_lastCritical = false;
    std::function<bool()> m_lockScreenCallback;
    std::function<bool(qint64)> m_terminateProcessCallback;
};

}  // namespace hajimi

Q_DECLARE_METATYPE(hajimi::HookEventRecord)
