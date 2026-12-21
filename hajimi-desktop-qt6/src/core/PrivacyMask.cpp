#include "core/PrivacyMask.h"

#include <QHostAddress>
#include <QRegularExpression>
#include <QUrl>
#include <QUrlQuery>

#include <functional>

namespace hajimi {

namespace {

const QString kMaskDots = QStringLiteral("•••");
const QString kEllipsis = QStringLiteral("…");

bool looksLikeIpv4(const QString &value) {
    QHostAddress addr;
    if (!addr.setAddress(value)) {
        return false;
    }
    return addr.protocol() == QAbstractSocket::IPv4Protocol;
}

QString tailLabel(const QString &host) {
    const int dot = host.lastIndexOf(QLatin1Char('.'));
    if (dot <= 0 || dot >= host.size() - 1) {
        return QString();
    }
    return host.mid(dot + 1);
}

}  // namespace

QString maskIpAddress(const QString &ip) {
    const QString trimmed = ip.trimmed();
    if (trimmed.isEmpty()) {
        return QString();
    }
    if (looksLikeIpv4(trimmed)) {
        const QStringList parts = trimmed.split(QLatin1Char('.'));
        if (parts.size() == 4) {
            // 10.•••.•••.121：保留首尾段，中间两段完全遮蔽。
            return QStringLiteral("%1.%2.%2.%3").arg(parts.at(0), kMaskDots, parts.at(3));
        }
    }
    if (trimmed.contains(QLatin1Char(':'))) {
        // IPv6 / host:port：只保留首 4 个字符。
        return trimmed.left(4) + kMaskDots + kMaskDots;
    }
    if (trimmed.size() <= 3) {
        return kMaskDots;
    }
    return trimmed.left(1) + kMaskDots + kMaskDots + trimmed.right(1);
}

QString maskUrl(const QString &url) {
    const QString trimmed = url.trimmed();
    if (trimmed.isEmpty()) {
        return QString();
    }
    QUrl parsed(trimmed, QUrl::TolerantMode);
    if (parsed.host().isEmpty()) {
        // 不是标准 URL：按普通字符串遮蔽，避免原样泄露路径。
        return trimmed.left(6) + kEllipsis + kMaskDots;
    }

    const QString host = parsed.host();
    QString maskedHost;
    if (looksLikeIpv4(host)) {
        maskedHost = maskIpAddress(host);
    } else {
        const QString suffix = tailLabel(host);
        maskedHost = host.left(1) + QStringLiteral("***");
        if (!suffix.isEmpty()) {
            maskedHost += QLatin1Char('.') + suffix;
        }
    }

    QString result = parsed.scheme().isEmpty() ? QString() : parsed.scheme() + QStringLiteral("://");
    result += maskedHost;
    if (parsed.port() > 0) {
        result += QLatin1Char(':') + QString::number(parsed.port());
    }
    const QString path = parsed.path();
    if (!path.isEmpty() && path != QStringLiteral("/")) {
        result += QStringLiteral("/") + kMaskDots;
    }
    if (parsed.hasQuery() || parsed.hasFragment()) {
        result += QStringLiteral("?") + kMaskDots;
    }
    return result;
}

QString maskFingerprint(const QString &fingerprint, int edgeChars) {
    const QString cleaned = fingerprint.trimmed();
    if (cleaned.isEmpty()) {
        return QString();
    }
    const int edge = qBound(1, edgeChars, qMax(1, cleaned.size() / 3));
    if (cleaned.size() <= edge * 2 + 2) {
        return kMaskDots;
    }
    return cleaned.left(edge) + kEllipsis + cleaned.right(edge);
}

QString maskSecret(const QString &secret, int visiblePrefix) {
    const QString trimmed = secret.trimmed();
    if (trimmed.isEmpty()) {
        return QString();
    }
    const int prefix = qBound(0, visiblePrefix, qMin(8, qMax(0, trimmed.size() - 1)));
    const QString head = prefix > 0 ? trimmed.left(prefix) : QString();
    return head + QStringLiteral("••••••••");
}

QString maskMoney(const QString &money) {
    return money.trimmed().isEmpty() ? QString() : QStringLiteral("••••");
}

QString scrubSensitiveText(const QString &text) {
    if (text.isEmpty()) {
        return text;
    }
    QString result = text;

    // 1. 完整 URL（探针地址、带 token 的查询串）统一脱敏。
    //    手动逐段拼接而非 replace 反引用，避免替换串里的 \1 在不同 Qt 版本下行为不一致。
    auto rewriteMatches = [](const QString &input, const QRegularExpression &re,
                             const std::function<QString(const QRegularExpressionMatch &)> &formatter) {
        QString out;
        int last = 0;
        auto it = re.globalMatch(input);
        while (it.hasNext()) {
            const QRegularExpressionMatch m = it.next();
            out += input.mid(last, m.capturedStart() - last);
            out += formatter(m);
            last = m.capturedEnd();
        }
        out += input.mid(last);
        return out;
    };

    static const QRegularExpression urlRe(QStringLiteral("(https?://[^\\s\"'，。；）)]+)"));
    result = rewriteMatches(result, urlRe, [](const QRegularExpressionMatch &m) {
        return maskUrl(m.captured(1));
    });

    // 2. Authorization / X-Auth-Token / Bearer 令牌。
    //    第一个分支把可选的 "Bearer " 一起吞进前缀，避免只剩值没被遮蔽；
    //    第二个分支兜底裸写的 "Bearer <token>"。
    static const QRegularExpression bearerRe(QStringLiteral(
        "(?i)((?:x-auth-token|authorization)\\s*[:=]\\s*(?:bearer\\s+)?|bearer\\s+)[^\\s,;\"'，。；）]+"));
    result = rewriteMatches(result, bearerRe, [](const QRegularExpressionMatch &m) {
        return m.captured(1) + QStringLiteral("••••••••");
    });

    // 3. key=value 形式的密钥字段。
    static const QRegularExpression kvRe(QStringLiteral(
        "(?i)((?:token|secret|api[_-]?key|apikey|password|passwd|hmac|pin)\\s*[:=]\\s*)[^\\s,;\"'，。；）]+"));
    result = rewriteMatches(result, kvRe, [](const QRegularExpressionMatch &m) {
        return m.captured(1) + QStringLiteral("••••••••");
    });

    // 4. 独立的 32/64 位十六进制串（共享密钥、一次性配对令牌、证书指纹）。
    static const QRegularExpression hexRe(QStringLiteral("\\b[0-9a-fA-F]{32,}\\b"));
    result = rewriteMatches(result, hexRe, [](const QRegularExpressionMatch &) {
        return QStringLiteral("••••••••");
    });
    return result;
}

}  // namespace hajimi
