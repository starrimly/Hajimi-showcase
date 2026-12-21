#include "ui/RemoteEvents.h"
#include "core/AppConfig.h"
#include "core/HookManager.h"
#include "core/AlertManager.h"
#include "core/RelayEnvelope.h"
#include "core/SecureSecretStore.h"

#include <QComboBox>
#include <QDateTime>
#include <QDialog>
#include <QDialogButtonBox>
#include <QDir>
#include <QFile>
#include <QFormLayout>
#include <QJsonDocument>
#include <QLabel>
#include <QLineEdit>
#include <QNetworkReply>
#include <QPushButton>
#include <QRegularExpression>
#include <QSaveFile>
#include <QUuid>

namespace hajimi {
namespace {
QString path(AppConfig *config) {
    return QDir(config->configDir()).filePath(QStringLiteral("notifications.dpapi"));
}
bool validCredential(const QString &text) {
    static const QRegularExpression allowed("^[A-Za-z0-9_~.+/=-]{8,512}$");
    return allowed.match(text).hasMatch();
}
}

RemoteEvents::RemoteEvents(AppConfig *config, HookManager *hooks, AlertManager *alerts, QWidget *owner)
    : QObject(owner), m_config(config), m_owner(owner) {
    QFile f(path(config));
    if (f.open(QIODevice::ReadOnly) && f.size() <= 16384 && SecureSecretStore::isOsBacked()) {
        const QString raw = QString::fromUtf8(f.readAll());
        if (SecureSecretStore::isEncrypted(raw)) {
            const auto json = QJsonDocument::fromJson(SecureSecretStore::decryptString(raw).toUtf8()).object();
            m_endpoint = relay::endpoint(json.value("endpoint").toString());
            m_credential = json.value("token").toString();
            m_pair = json.value("pair").toString();
        }
    }
    status(m_endpoint.isValid() ? QStringLiteral("已启用，等待新事件") : QStringLiteral("尚未启用"));
    connect(hooks, &HookManager::hookEventRecorded, this, [this](const HookEventRecord &r) {
        if (r.state == HookEventState::Running || r.acknowledged) return;
        send({{"kind","task"}, {"time",r.tsMs}, {"event",r.eventId}, {"state",hookEventStateToWireName(r.state)},
              {"title",r.title.left(100)}, {"detail",r.displaySummary().left(200)}, {"duration",r.durationSec}});
    });
    connect(alerts, &AlertManager::alertActivated, this, [this](const AlertRecord &r) {
        if (r.source == AlertSource::Hook || r.severity == AlertSeverity::Info) return;
        send({{"kind","alert"}, {"time",r.timestampMs}, {"dedup_key",r.dedupKey.left(128)},
              {"source",alertSourceToString(r.source)}, {"title", r.title.left(100)},
              {"detail",r.message.left(200)}, {"urgent",r.severity != AlertSeverity::Warning}});
    });
}

void RemoteEvents::status(const QString &message) {
    m_status = message;
    if (m_feedback) m_feedback->setText(m_status);
}

void RemoteEvents::send(const QJsonObject &record) {
    if (!m_endpoint.isValid() || !validCredential(m_credential) || m_pair.isEmpty()) return;
    if (m_pending >= 6) { status(QStringLiteral("发送繁忙，请在本机查看记录")); return; }
    QByteArray secret;
    for (const auto &item : m_config->data().pairedClients)
        if (item.id == m_pair) secret = item.sharedKey.toUtf8();
    if (secret.size() < 32) { status(QStringLiteral("配对已失效，请重新选择接收手机")); return; }
    auto event = record;
    event["id"] = QUuid::createUuid().toString(QUuid::WithoutBraces);
    if (event.value("time").toInteger() <= 0) event["time"] = QDateTime::currentMSecsSinceEpoch();
    const auto data = relay::seal(QJsonDocument(event).toJson(QJsonDocument::Compact), secret,
                                  m_endpoint.path().mid(1).toUtf8());
    if (data.isEmpty()) { status(QStringLiteral("未能加密，已取消发送")); return; }
    QNetworkRequest request(m_endpoint);
    request.setAttribute(QNetworkRequest::RedirectPolicyAttribute, QNetworkRequest::ManualRedirectPolicy);
    request.setAttribute(QNetworkRequest::CookieSaveControlAttribute, QNetworkRequest::Manual);
    request.setTransferTimeout(10000);
    request.setRawHeader("Authorization", "Bearer " + m_credential.toUtf8());
    request.setHeader(QNetworkRequest::ContentTypeHeader, "text/plain; charset=utf-8");
    auto *reply = m_client.post(request, data);
    reply->setReadBufferSize(8192);
    connect(reply, &QNetworkReply::readyRead, reply, [reply] { if (reply->bytesAvailable() > 6144) reply->abort(); });
    ++m_pending;
    const int epoch = m_epoch;
    status(QStringLiteral("正在投递…"));
    connect(reply, &QNetworkReply::finished, this, [this, reply, epoch] {
        --m_pending;
        reply->deleteLater();
        if (epoch != m_epoch) return;
        const auto code = reply->attribute(QNetworkRequest::HttpStatusCodeAttribute).toInt();
        const auto json = QJsonDocument::fromJson(reply->readAll()).object();
        if (reply->error() == QNetworkReply::NoError && code == 200 && json.value("event") == "message")
            status(QStringLiteral("已送至 ntfy · ") + QTime::currentTime().toString("HH:mm"));
        else if (code == 401 || code == 403) status(QStringLiteral("发送被拒绝，请检查主题写入权限"));
        else status(QStringLiteral("投递失败，请检查服务和网络"));
    });
}

void RemoteEvents::open() {
    QDialog dialog(m_owner);
    dialog.setWindowTitle(QStringLiteral("异地提醒"));
    dialog.setMinimumWidth(420);
    QFormLayout form(&dialog);
    auto *hint = new QLabel(QStringLiteral("在手机与电脑上填入同一 HTTPS 主题地址，两端分别使用只读和只写令牌。仅发送加密的任务和告警摘要。请先保存，再发送测试。"));
    hint->setWordWrap(true);
    form.addRow(hint);
    QComboBox phones;
    for (const auto &p : m_config->data().pairedClients) phones.addItem(p.clientName, p.id);
    if (!m_pair.isEmpty()) phones.setCurrentIndex(phones.findData(m_pair));
    QLineEdit address(m_endpoint.toString()), token;
    address.setMaxLength(512);
    token.setMaxLength(512);
    token.setEchoMode(QLineEdit::Password);
    token.setPlaceholderText(m_credential.isEmpty() ? QStringLiteral("发送专用令牌") : QStringLiteral("地址不变时可留空沿用"));
    form.addRow(QStringLiteral("接收手机"), &phones);
    form.addRow(QStringLiteral("主题地址"), &address);
    form.addRow(QStringLiteral("只写令牌"), &token);
    m_feedback = new QLabel(m_status);
    form.addRow(m_feedback);
    QDialogButtonBox actions;
    auto *save = actions.addButton(QStringLiteral("保存并启用"), QDialogButtonBox::ActionRole);
    auto *test = actions.addButton(QStringLiteral("测试已保存配置"), QDialogButtonBox::ActionRole);
    auto *off = actions.addButton(QStringLiteral("停用并清除"), QDialogButtonBox::ActionRole);
    auto *close = actions.addButton(QStringLiteral("关闭"), QDialogButtonBox::RejectRole);
    form.addRow(&actions);
    connect(close, &QPushButton::clicked, &dialog, &QDialog::accept);
    connect(save, &QPushButton::clicked, &dialog, [&] {
        const auto url = relay::endpoint(address.text());
        const auto cred = token.text().isEmpty() && url == m_endpoint ? m_credential : token.text().trimmed();
        const auto peer = phones.currentData().toString();
        if (!url.isValid() || !validCredential(cred) || peer.isEmpty()) {
            status(QStringLiteral("请检查配对手机、HTTPS 主题和令牌")); return;
        }
        QJsonObject settings{{"endpoint",url.toString()},{"pair",peer},{"token",cred}};
        const auto data = SecureSecretStore::encryptString(QString::fromUtf8(QJsonDocument(settings).toJson(QJsonDocument::Compact)));
        QSaveFile file(path(m_config));
        if (!SecureSecretStore::isOsBacked() || !SecureSecretStore::isEncrypted(data) ||
            !file.open(QIODevice::WriteOnly) || file.write(data.toUtf8()) != data.toUtf8().size() || !file.commit()) {
            status(QStringLiteral("无法安全保存")); return;
        }
        ++m_epoch;
        for (auto *reply : m_client.findChildren<QNetworkReply*>()) if (reply->isRunning()) reply->abort();
        m_endpoint = url; m_pair = peer; m_credential = cred;
        token.clear();
        status(QStringLiteral("已保存，请在手机启用接收后测试"));
    });
    connect(test, &QPushButton::clicked, &dialog, [&] {
        if (!m_endpoint.isValid()) { status(QStringLiteral("请先保存设置")); return; }
        send({{"kind","test"},{"title",QStringLiteral("异地提醒已连通")},{"detail",QStringLiteral("电脑发送了加密测试消息")}});
    });
    connect(off, &QPushButton::clicked, &dialog, [&] {
        if (QFile::exists(path(m_config)) && !QFile::remove(path(m_config))) {
            status(QStringLiteral("未能清除本机配置")); return;
        }
        ++m_epoch;
        for (auto *reply : m_client.findChildren<QNetworkReply*>()) if (reply->isRunning()) reply->abort();
        token.clear(); address.clear(); m_pair.clear(); m_endpoint.clear(); m_credential.clear();
        status(QStringLiteral("已停用"));
    });
    dialog.exec();
}
} // namespace hajimi
