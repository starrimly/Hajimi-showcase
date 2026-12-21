#include "core/QuotaBurnMonitor.h"

#include <QDateTime>
#include <QDir>
#include <QFile>
#include <QJsonArray>
#include <QJsonDocument>
#include <QSaveFile>

#include <algorithm>
#include <cmath>

namespace hajimi {

namespace {

bool validMoney(double value) {
    return std::isfinite(value) && value >= 0.0;
}

QString money(double value) {
    return QStringLiteral("$%1").arg(value, 0, 'f', 2);
}

}  // namespace

QJsonObject QuotaSample::toJson() const {
    QJsonObject obj;
    obj.insert(QStringLiteral("platform_id"), platformId);
    obj.insert(QStringLiteral("ts_ms"), static_cast<double>(tsMs));
    obj.insert(QStringLiteral("balance_usd"), balanceUsd);
    obj.insert(QStringLiteral("spent_usd"), spentUsd);
    return obj;
}

QuotaSample QuotaSample::fromJson(const QJsonObject &obj) {
    QuotaSample sample;
    sample.platformId = obj.value(QStringLiteral("platform_id")).toString().trimmed().left(80);
    sample.tsMs = static_cast<qint64>(obj.value(QStringLiteral("ts_ms")).toDouble(0));
    sample.balanceUsd = obj.value(QStringLiteral("balance_usd")).toDouble(0);
    sample.spentUsd = obj.value(QStringLiteral("spent_usd")).toDouble(0);
    return sample;
}

QuotaBurnMonitor::QuotaBurnMonitor(const QString &configDir, QObject *parent)
    : QObject(parent), m_configDir(configDir) {
    if (!m_configDir.isEmpty()) {
        QDir().mkpath(m_configDir);
        load();
    }
}

void QuotaBurnMonitor::setConfigDir(const QString &configDir) {
    m_configDir = configDir;
    m_samples.clear();
    if (!m_configDir.isEmpty()) {
        QDir().mkpath(m_configDir);
        load();
    }
}

QString QuotaBurnMonitor::samplesFilePath() const {
    return QDir(m_configDir).filePath(QStringLiteral("quota_samples.json"));
}

bool QuotaBurnMonitor::load() {
    m_samples.clear();
    if (m_configDir.isEmpty()) {
        return false;
    }
    QFile file(samplesFilePath());
    if (!file.exists()) {
        return true;
    }
    if (!file.open(QIODevice::ReadOnly)) {
        return false;
    }
    const QJsonDocument doc = QJsonDocument::fromJson(file.readAll());
    file.close();
    if (!doc.isObject()) {
        return false;
    }
    for (const QJsonValue &value : doc.object().value(QStringLiteral("samples")).toArray()) {
        if (!value.isObject()) {
            continue;
        }
        const QuotaSample sample = QuotaSample::fromJson(value.toObject());
        if (!sample.platformId.isEmpty() && sample.tsMs > 0) {
            m_samples.append(sample);
        }
    }
    std::sort(m_samples.begin(), m_samples.end(), [](const QuotaSample &a, const QuotaSample &b) {
        return a.tsMs < b.tsMs;
    });
    trim();
    return true;
}

bool QuotaBurnMonitor::save() const {
    if (m_configDir.isEmpty()) {
        return false;
    }
    QDir().mkpath(m_configDir);
    QJsonArray arr;
    for (const QuotaSample &sample : m_samples) {
        arr.append(sample.toJson());
    }
    QJsonObject root;
    root.insert(QStringLiteral("version"), 1);
    root.insert(QStringLiteral("samples"), arr);

    QSaveFile file(samplesFilePath());
    if (!file.open(QIODevice::WriteOnly)) {
        return false;
    }
    file.write(QJsonDocument(root).toJson(QJsonDocument::Compact));
    return file.commit();
}

void QuotaBurnMonitor::clear() {
    m_samples.clear();
    if (!m_configDir.isEmpty()) {
        save();
    }
}

void QuotaBurnMonitor::trim() {
    if (m_samples.size() > 2000) {
        m_samples = m_samples.mid(m_samples.size() - 2000);
    }
}

QList<QuotaSample> QuotaBurnMonitor::samplesFor(const QString &platformId) const {
    QList<QuotaSample> list;
    for (const QuotaSample &sample : m_samples) {
        if (sample.platformId == platformId) {
            list.append(sample);
        }
    }
    return list;
}

QuotaBurnEvaluation QuotaBurnMonitor::recordAndEvaluate(const QString &platformId, const QString &displayName,
                                                        double balanceUsd, double spentUsd, qint64 nowMs,
                                                        const QuotaBurnConfig &config) {
    QuotaBurnEvaluation eval;
    eval.currentBalanceUsd = validMoney(balanceUsd) ? balanceUsd : -1.0;

    const int windowMinutes = qBound(1, config.burnWindowMinutes, 1440);
    const double threshold = qMax(0.01, config.burnThresholdUsd);
    const double minBalance = qMax(0.0, config.minBalanceUsd);
    const qint64 windowMs = static_cast<qint64>(windowMinutes) * 60 * 1000;
    const qint64 cutoff = nowMs - windowMs;

    // 评估本次采样之前的窗口历史，避免把本次同时当作基线与终点。
    QList<QuotaSample> history = samplesFor(platformId);
    std::sort(history.begin(), history.end(), [](const QuotaSample &a, const QuotaSample &b) {
        return a.tsMs < b.tsMs;
    });

    const QuotaSample *first = nullptr;
    const QuotaSample *latest = nullptr;
    for (const QuotaSample &sample : history) {
        if (sample.tsMs > nowMs) {
            continue;
        }
        if (sample.tsMs >= cutoff) {
            if (!first) {
                first = &sample;
            }
            latest = &sample;
        }
    }

    if (first) {
        const bool hasSpent = validMoney(first->spentUsd) && validMoney(spentUsd);
        if (hasSpent) {
            eval.windowDeltaUsd = qMax(0.0, spentUsd - first->spentUsd);
        } else if (validMoney(first->balanceUsd) && validMoney(balanceUsd)) {
            eval.windowDeltaUsd = qMax(0.0, first->balanceUsd - balanceUsd);
        }

        const qint64 elapsedMs = nowMs - first->tsMs;
        const qint64 rateBasisMs = elapsedMs > 0 ? elapsedMs : windowMs;
        eval.burnRatePerHourUsd = eval.windowDeltaUsd * 3600000.0 / static_cast<double>(rateBasisMs);
    }

    if (latest) {
        const bool hasSpent = validMoney(latest->spentUsd) && validMoney(spentUsd);
        if (hasSpent) {
            eval.singleJumpUsd = qMax(0.0, spentUsd - latest->spentUsd);
        } else if (validMoney(latest->balanceUsd) && validMoney(balanceUsd)) {
            eval.singleJumpUsd = qMax(0.0, latest->balanceUsd - balanceUsd);
        }
    }

    eval.lowBalance = eval.currentBalanceUsd >= 0.0 && eval.currentBalanceUsd < minBalance;
    eval.windowExceeded = eval.windowDeltaUsd > threshold;
    eval.jumpExceeded = eval.singleJumpUsd > threshold * 0.8;
    eval.evaluated = true;

    if (eval.lowBalance || eval.jumpExceeded) {
        eval.severity = AlertSeverity::Critical;
        eval.hasAlert = true;
    } else if (eval.windowExceeded) {
        eval.severity = AlertSeverity::Warning;
        eval.hasAlert = true;
    }

    if (eval.hasAlert) {
        const QString label = displayName.trimmed().isEmpty() ? platformId : displayName.trimmed();
        eval.title = QStringLiteral("%1 额度异常烧钱熔断").arg(label);
        QStringList parts;
        parts.append(QStringLiteral("%1 分钟内消耗 %2").arg(windowMinutes).arg(money(eval.windowDeltaUsd)));
        parts.append(QStringLiteral("折算小时速率 %1/h").arg(money(eval.burnRatePerHourUsd)));
        if (eval.singleJumpUsd > 0.0) {
            parts.append(QStringLiteral("单次跳变 %1").arg(money(eval.singleJumpUsd)));
        }
        if (eval.currentBalanceUsd >= 0.0) {
            parts.append(QStringLiteral("当前余额 %1").arg(money(eval.currentBalanceUsd)));
        }
        if (eval.lowBalance) {
            parts.append(QStringLiteral("已跌破最低余额红线 %1").arg(money(minBalance)));
        }
        eval.detail = parts.join(QStringLiteral("；"));
        eval.dedupKey = QStringLiteral("quota:burn:%1:%2").arg(
            platformId, eval.severity == AlertSeverity::Critical ? QStringLiteral("critical")
                                                                 : QStringLiteral("warning"));
    }

    QuotaSample current;
    current.platformId = platformId.left(80);
    current.tsMs = nowMs;
    current.balanceUsd = validMoney(balanceUsd) ? balanceUsd : 0.0;
    current.spentUsd = validMoney(spentUsd) ? spentUsd : 0.0;
    m_samples.append(current);
    trim();
    save();

    if (eval.hasAlert) {
        emit burnAlertTriggered(eval.severity, eval.title, eval.detail, eval.dedupKey);
    }
    return eval;
}

}  // namespace hajimi
