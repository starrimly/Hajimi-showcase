#include "core/StatusPage.h"

#include <QDateTime>
#include <QJsonArray>
#include <QJsonDocument>
#include <QJsonObject>
#include <QNetworkReply>
#include <QRegularExpression>
#include <QSet>
#include <QTimer>
#include <algorithm>

namespace hajimi {
namespace {
constexpr int kMaxBytes = 512 * 1024;

QDateTime timeOf(const QJsonObject &beat) {
    const QString time = beat.value("time").toString();
    if (time.size() < 19) return {};
    const auto zone = time.mid(19);
    const bool hasZone = zone.contains('+') || zone.contains('-') || zone.endsWith('Z');
    return QDateTime::fromString(hasZone ? time : time + 'Z', Qt::ISODateWithMs);
}

ServiceState stateOf(const QJsonObject &beat, const QDateTime &stamp, qint64 now) {
    if (!stamp.isValid() || stamp.toSecsSinceEpoch() > now + 60) return ServiceState::Unknown;
    if (now - stamp.toSecsSinceEpoch() > 300) return ServiceState::Stale;
    switch (beat.value("status").toInt(-1)) {
        case 0: return ServiceState::Down;
        case 1: return ServiceState::Up;
        case 2: return ServiceState::Pending;
        case 3: return ServiceState::Maintenance;
        default: return ServiceState::Unknown;
    }
}
}  // namespace

StatusPage::StatusPage(const QString &address, QObject *parent)
    : QObject(parent), m_urls(endpoints(address)) {}

QPair<QUrl, QUrl> StatusPage::endpoints(const QString &address) {
    static const QRegularExpression pattern(QStringLiteral(
        R"(\Ahttps://([A-Za-z0-9](?:[A-Za-z0-9.-]{0,251}[A-Za-z0-9])?)/status/([A-Za-z0-9_-]{1,80})/?\z)"));
    const auto match = pattern.match(address);
    if (!match.hasMatch() || match.captured(1).contains("..")) return {};
    const auto base = QStringLiteral("https://%1/api/status-page/").arg(match.captured(1));
    return {QUrl(base + match.captured(2)), QUrl(base + "heartbeat/" + match.captured(2))};
}

QList<ServiceReading> StatusPage::parse(const QByteArray &info, const QByteArray &beats, qint64 now) {
    const auto groups = QJsonDocument::fromJson(info).object().value("publicGroupList").toArray();
    const auto history = QJsonDocument::fromJson(beats).object().value("heartbeatList");
    if (!history.isObject()) return {};
    QList<ServiceReading> result;
    QSet<int> seen;
    static const QRegularExpression controls(QStringLiteral("[\\p{Cc}\\x{202a}-\\x{202e}]"));
    for (const auto &group : groups) {
        const auto monitors = group.toObject().value("monitorList");
        if (!monitors.isArray()) return {};
        for (const auto &item : monitors.toArray()) {
            const auto monitor = item.toObject();
            const int id = monitor.value("id").toInt();
            if (id <= 0) return {};
            if (seen.contains(id)) continue;
            if (seen.size() >= 128) return {};
            seen.insert(id);
            QString name = monitor.value("name").toString().remove(controls).trimmed().left(64);
            if (name.isEmpty()) name = QStringLiteral("服务 %1").arg(id);
            const auto list = history.toObject().value(QString::number(id)).toArray();
            QJsonObject beat;
            QDateTime latest;
            for (const auto &candidate : list) {
                const auto stamp = timeOf(candidate.toObject());
                if (stamp.isValid() && (!latest.isValid() || stamp >= latest)) {
                    latest = stamp;
                    beat = candidate.toObject();
                }
            }
            const auto state = stateOf(beat, latest, now);
            const int ping = beat.value("ping").toInt(-1);
            result.append({name, state, state == ServiceState::Up && ping >= 0 && ping <= 600000 ? ping : -1});
        }
    }
    std::stable_sort(result.begin(), result.end(), [](const auto &a, const auto &b) { return a.state < b.state; });
    return result;
}

void StatusPage::refresh() {
    if (m_busy) return;
    m_busy = true;
    if (!m_urls.first.isValid()) return complete(false);
    fetch(false);
}

void StatusPage::fetch(bool heartbeat) {
    QNetworkRequest request(heartbeat ? m_urls.second : m_urls.first);
    request.setRawHeader("Accept", "application/json");
    request.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::ManualRedirectPolicy);
    request.setAttribute(QNetworkRequest::CookieLoadControlAttribute, QNetworkRequest::Manual);
    request.setAttribute(QNetworkRequest::CookieSaveControlAttribute, QNetworkRequest::Manual);
    auto *reply = m_network.get(request);
    reply->setReadBufferSize(kMaxBytes + 1); // Leave data buffered until finished, including one sentinel byte.
    QTimer::singleShot(10000, reply, [reply] { if (reply->isRunning()) reply->abort(); });
    connect(reply, &QNetworkReply::readyRead, reply, [reply] {
        if (reply->bytesAvailable() > kMaxBytes) reply->abort();
    });
    connect(reply, &QNetworkReply::finished, this, [this, reply, heartbeat] {
        reply->deleteLater();
        if (reply->error() != QNetworkReply::NoError ||
            reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt() != 200 ||
            reply->bytesAvailable() > kMaxBytes) return complete(false);
        if (!heartbeat) {
            m_info = reply->readAll();
            return fetch(true);
        }
        const auto services = parse(m_info, reply->readAll(), QDateTime::currentSecsSinceEpoch());
        if (services.isEmpty()) return complete(false);
        m_services = services;
        complete(true);
    });
}

void StatusPage::complete(bool success) {
    m_info.clear();
    m_busy = false;
    emit finished(success);
}

}  // namespace hajimi
