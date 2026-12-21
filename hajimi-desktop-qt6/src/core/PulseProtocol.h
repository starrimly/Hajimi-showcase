#pragma once

#include <QJsonObject>
#include <QString>

namespace hajimi {

/** 红心五态脉搏：与 Android 端保持完全一致的判定优先级。 */
enum class PulseState { Calm, Active, Ready, Warning, Critical };

inline QString pulseStateToWireName(PulseState state) {
    switch (state) {
        case PulseState::Active: return QStringLiteral("active");
        case PulseState::Ready: return QStringLiteral("ready");
        case PulseState::Warning: return QStringLiteral("warning");
        case PulseState::Critical: return QStringLiteral("critical");
        case PulseState::Calm:
        default: return QStringLiteral("calm");
    }
}

inline PulseState pulseStateFromWireName(const QString &name) {
    const QString wire = name.trimmed().toLower();
    if (wire == QStringLiteral("active")) return PulseState::Active;
    if (wire == QStringLiteral("ready")) return PulseState::Ready;
    if (wire == QStringLiteral("warning")) return PulseState::Warning;
    if (wire == QStringLiteral("critical")) return PulseState::Critical;
    return PulseState::Calm;
}

/**
 * 五态判定：Critical > Warning > Ready > Active > Calm。
 * 阈值与 Android 端对齐：CPU 90% / 内存 90% 进入 Warning，CPU 50% / 内存 70% 进入 Active。
 */
inline PulseState evaluatePulseState(bool allHealthy,
                                     double cpuPercent,
                                     double memoryPercent,
                                     bool hasActiveWork = false,
                                     bool hasReadyWork = false,
                                     bool hasWarning = false,
                                     bool hasCriticalAlert = false) {
    if (!allHealthy || hasCriticalAlert) {
        return PulseState::Critical;
    }
    if (hasWarning || cpuPercent >= 90.0 || memoryPercent >= 90.0) {
        return PulseState::Warning;
    }
    if (hasReadyWork) {
        return PulseState::Ready;
    }
    if (hasActiveWork || cpuPercent >= 50.0 || memoryPercent >= 70.0) {
        return PulseState::Active;
    }
    return PulseState::Calm;
}

/**
 * 协议 v3 标准信封（同时兼容解析 v2 `type == "module_event"`）。
 * realm 取值：core / watch / majula / legacy。
 */
struct ProtocolV3Envelope {
    int v = 3;
    QString realm;
    QString action;
    QJsonObject payload;
    qint64 ts = 0;
    bool valid = false;

    QJsonObject toJson() const {
        QJsonObject obj;
        obj.insert(QStringLiteral("v"), v);
        obj.insert(QStringLiteral("realm"), realm);
        obj.insert(QStringLiteral("action"), action);
        obj.insert(QStringLiteral("payload"), payload);
        obj.insert(QStringLiteral("ts"), ts);
        return obj;
    }

    static bool isKnownRealm(const QString &realm) {
        return realm == QStringLiteral("core") || realm == QStringLiteral("watch")
               || realm == QStringLiteral("majula") || realm == QStringLiteral("legacy");
    }

    static QString realmForV2Module(const QString &module) {
        const QString m = module.trimmed().toLower();
        if (m == QStringLiteral("rumi")) return QStringLiteral("majula");
        if (m == QStringLiteral("clipboard") || m == QStringLiteral("core")) return QStringLiteral("core");
        if (m == QStringLiteral("nodes") || m == QStringLiteral("quota")
            || m == QStringLiteral("watch") || m == QStringLiteral("kindle")) {
            return QStringLiteral("watch");
        }
        return QString();
    }

    static ProtocolV3Envelope fromJson(const QJsonObject &obj) {
        ProtocolV3Envelope env;
        const QJsonValue versionVal = obj.value(QStringLiteral("v"));
        if (versionVal.isDouble() && versionVal.toInt() == 3) {
            env.v = 3;
            env.realm = obj.value(QStringLiteral("realm")).toString().trimmed().toLower();
            env.action = obj.value(QStringLiteral("action")).toString().trimmed();
            const QJsonValue payloadVal = obj.value(QStringLiteral("payload"));
            if (!payloadVal.isUndefined() && !payloadVal.isObject()) {
                return env;
            }
            env.payload = payloadVal.toObject();
            env.ts = obj.value(QStringLiteral("ts")).toInteger(0);
            env.valid = isKnownRealm(env.realm) && !env.action.isEmpty();
            return env;
        }

        if (obj.value(QStringLiteral("type")).toString() == QStringLiteral("module_event")) {
            env.v = 3;
            env.realm = realmForV2Module(obj.value(QStringLiteral("module")).toString());
            env.action = obj.value(QStringLiteral("action")).toString().trimmed();
            const QJsonValue payloadVal = obj.value(QStringLiteral("payload"));
            if (!payloadVal.isUndefined() && !payloadVal.isObject()) {
                return env;
            }
            env.payload = payloadVal.toObject();
            if (obj.value(QStringLiteral("ts")).isDouble()) {
                env.ts = obj.value(QStringLiteral("ts")).toInteger(0);
            } else if (obj.value(QStringLiteral("timestamp")).isDouble()) {
                env.ts = static_cast<qint64>(obj.value(QStringLiteral("timestamp")).toDouble() * 1000.0);
            }
            env.valid = isKnownRealm(env.realm) && !env.action.isEmpty();
            return env;
        }

        return env;
    }
};

}  // namespace hajimi
