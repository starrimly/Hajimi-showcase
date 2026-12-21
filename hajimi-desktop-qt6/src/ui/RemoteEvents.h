#pragma once

#include <QNetworkAccessManager>
#include <QJsonObject>
#include <QPointer>
#include <QUrl>

class QLabel;
class QWidget;
namespace hajimi {
class AppConfig;
class HookManager;
class AlertManager;

class RemoteEvents final : public QObject {
public:
    RemoteEvents(AppConfig *config, HookManager *hooks, AlertManager *alerts, QWidget *owner);
    void open();
private:
    void send(const QJsonObject &record);
    void status(const QString &message);
    AppConfig *m_config;
    QWidget *m_owner;
    QNetworkAccessManager m_client;
    QUrl m_endpoint;
    QString m_credential;
    QString m_pair;
    QString m_status;
    QPointer<QLabel> m_feedback;
    int m_pending = 0;
    int m_epoch = 0;
};
} // namespace hajimi
