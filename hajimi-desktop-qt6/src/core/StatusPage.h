#pragma once

#include <QNetworkAccessManager>
#include <QUrl>

namespace hajimi {

enum class ServiceState { Down, Pending, Stale, Unknown, Maintenance, Up };
struct ServiceReading {
    QString name;
    ServiceState state;
    int pingMs;
};

/** Public Uptime Kuma data only. Never share the private probe's credentials or client. */
class StatusPage : public QObject {
    Q_OBJECT
public:
    explicit StatusPage(const QString &address, QObject *parent = nullptr);
    static QPair<QUrl, QUrl> endpoints(const QString &address);
    static QList<ServiceReading> parse(const QByteArray &info, const QByteArray &beats, qint64 now);
    void refresh();
    bool busy() const { return m_busy; }
    const QList<ServiceReading> &services() const { return m_services; }

signals:
    void finished(bool success);

private:
    void fetch(bool heartbeat);
    void complete(bool success);

    QNetworkAccessManager m_network;
    QPair<QUrl, QUrl> m_urls;
    QByteArray m_info;
    QList<ServiceReading> m_services;
    bool m_busy = false;
};

}  // namespace hajimi
