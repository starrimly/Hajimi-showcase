#pragma once

#include <QObject>
#include <QJsonObject>
#include <QProcess>

// The local agent is never exposed on the pairing socket or the HTTP network.
class MaintenanceBridge final : public QObject {
    Q_OBJECT
public:
    explicit MaintenanceBridge(QObject *parent = nullptr);
    ~MaintenanceBridge() override;
    void start();
    void setActive(bool active);
    void request(const QString &name, const QJsonObject &params = {});
    QJsonObject state() const { return m_state; }
signals:
    void stateChanged(const QJsonObject &state);
    void problem(const QString &text);
private:
    void send(const QString &name,const QJsonObject &params);
    void receive();
    void failed(const QString &reason);
    QProcess m_process;
    QJsonObject m_state;
    QByteArray m_pending;
    bool m_active = false;
    bool m_closing = false;
};
