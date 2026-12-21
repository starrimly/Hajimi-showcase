#pragma once

#include "core/AlertManager.h"
#include "core/AppConfig.h"

#include <QJsonObject>
#include <QList>
#include <QObject>
#include <QString>

namespace hajimi {

/** 轻量历史采样：绝不含 API Key 或任何凭据。 */
struct QuotaSample {
    QString platformId;
    qint64 tsMs = 0;
    double balanceUsd = 0.0;
    double spentUsd = 0.0;

    QJsonObject toJson() const;
    static QuotaSample fromJson(const QJsonObject &obj);
};

struct QuotaBurnEvaluation {
    bool evaluated = false;
    double windowDeltaUsd = 0.0;
    double burnRatePerHourUsd = 0.0;
    double singleJumpUsd = 0.0;
    double currentBalanceUsd = -1.0;
    bool lowBalance = false;
    bool windowExceeded = false;
    bool jumpExceeded = false;
    AlertSeverity severity = AlertSeverity::Warning;
    bool hasAlert = false;
    QString title;
    QString detail;
    QString dedupKey;
};

/**
 * AI 额度异常烧钱速率熔断哨兵。
 *
 * 采样仅落盘 platformId / tsMs / balanceUsd / spentUsd 到
 * `<configDir>/quota_samples.json`，与 API Key 完全隔离。
 */
class QuotaBurnMonitor : public QObject {
    Q_OBJECT

public:
    explicit QuotaBurnMonitor(const QString &configDir = QString(), QObject *parent = nullptr);

    QString configDir() const { return m_configDir; }
    void setConfigDir(const QString &configDir);
    QString samplesFilePath() const;

    bool load();
    bool save() const;
    void clear();

    /**
     * 记录本次采样并在滑动窗口内评估：窗口消耗、折算小时速率、单次跳变与低余额。
     * 严重度优先级：低余额 / 单次跳变 Critical > 窗口超阈 Warning。
     */
    QuotaBurnEvaluation recordAndEvaluate(const QString &platformId, const QString &displayName,
                                          double balanceUsd, double spentUsd, qint64 nowMs,
                                          const QuotaBurnConfig &config);

    QList<QuotaSample> samples() const { return m_samples; }
    QList<QuotaSample> samplesFor(const QString &platformId) const;

signals:
    void burnAlertTriggered(hajimi::AlertSeverity severity, const QString &title, const QString &detail,
                            const QString &dedupKey);

private:
    void trim();

    QString m_configDir;
    QList<QuotaSample> m_samples;
};

}  // namespace hajimi
