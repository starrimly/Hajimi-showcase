#include "ui/StatusPageCard.h"

#include "core/StatusPage.h"
#include "ui/Md3Widgets.h"

#include <QFile>
#include <QGridLayout>
#include <QInputDialog>
#include <QLineEdit>
#include <QMessageBox>
#include <QSaveFile>
#include <QLabel>
#include <QPushButton>
#include <QTimer>
#include <algorithm>

namespace hajimi {
namespace {
QString label(ServiceState state) {
    switch (state) {
        case ServiceState::Up: return QStringLiteral("在线");
        case ServiceState::Down: return QStringLiteral("离线");
        case ServiceState::Stale: return QStringLiteral("已过期");
        case ServiceState::Maintenance: return QStringLiteral("维护中");
        case ServiceState::Pending: return QStringLiteral("重试中");
        default: return QStringLiteral("待确认");
    }
}
}  // namespace

StatusPageCard::StatusPageCard(const QString &path, QWidget *parent)
    : QFrame(parent), m_path(path), m_timer(new QTimer(this)) {
    setProperty("md3Card", true);
    auto *root = new QVBoxLayout(this);
    root->setContentsMargins(22, 12, 22, 12);
    auto *row = new QHBoxLayout();
    row->setSpacing(12);
    row->addWidget(Md3::section(QStringLiteral("服务器"), this));
    m_summary = Md3::badge(QStringLiteral("正在检查"), "accent", this);
    row->addWidget(m_summary);
    m_checked = Md3::label({}, "caption", this);
    row->addWidget(m_checked, 1);
    m_toggle = Md3::textButton(QStringLiteral("查看服务"), this);
    m_toggle->setEnabled(false);
    m_toggle->setCheckable(true);
    m_refresh = Md3::tonalButton(QStringLiteral("刷新"), this);
    m_edit = Md3::textButton({}, this);
    connect(m_edit, &QPushButton::clicked, this, &StatusPageCard::editAddress);
    row->addWidget(m_edit);
    row->addWidget(m_toggle);
    row->addWidget(m_refresh);
    root->addLayout(row);
    m_details = new QWidget(this);
    m_grid = new QGridLayout(m_details);
    m_grid->setContentsMargins(0, 8, 0, 6);
    m_grid->setHorizontalSpacing(16);
    m_grid->setVerticalSpacing(10);
    m_grid->setColumnStretch(0, 1);
    m_grid->setColumnStretch(2, 1);
    root->addWidget(m_details);
    m_details->hide();
    connect(m_toggle, &QPushButton::toggled, this, [this](bool open) {
        m_details->setVisible(open);
        m_toggle->setText(open ? QStringLiteral("收起服务") : QStringLiteral("查看服务"));
    });
    connect(m_refresh, &QPushButton::clicked, this, &StatusPageCard::refresh);
    connect(m_timer, &QTimer::timeout, this, &StatusPageCard::refresh);
    QFile file(path);
    const auto address = file.open(QIODevice::ReadOnly) && file.size() <= 512
                             ? QString::fromUtf8(file.read(512)).trimmed() : QString();
    setAddress(address);
}

void StatusPageCard::setAddress(const QString &address) {
    collapse();
    if (m_page) m_page->disconnect(this);
    delete m_page;
    m_page = nullptr;
    m_time = {};
    m_checked->clear();
    const bool configured = !address.isEmpty();
    m_refresh->setVisible(configured);
    m_toggle->setVisible(configured);
    m_toggle->setEnabled(false);
    m_edit->setText(configured ? QStringLiteral("更换状态页") : QStringLiteral("连接状态页"));
    Md3::setBadgeTone(m_summary, "accent", configured ? QStringLiteral("正在检查") : QStringLiteral("未连接"));
    if (configured) {
        m_page = new StatusPage(address, this);
        connect(m_page, &StatusPage::finished, this, &StatusPageCard::render);
        if (isVisible()) refresh();
    }
}

void StatusPageCard::editAddress() {
    QInputDialog dialog(this);
    dialog.setWindowTitle(QStringLiteral("服务器状态页"));
    dialog.setLabelText(QStringLiteral("填写 Uptime Kuma 公开状态页的 HTTPS 地址，路径为 /status/页面名。\n无需账号或密钥。留空保存可停止读取。"));
    dialog.setOkButtonText(QStringLiteral("保存"));
    dialog.setCancelButtonText(QStringLiteral("取消"));
    if (dialog.exec() != QDialog::Accepted) return;
    const QString address = dialog.textValue().trimmed();
    if (address.isEmpty()) {
        if (!m_page || QMessageBox::question(this, QStringLiteral("移除状态页"),
            QStringLiteral("停止读取并移除本机保存的地址？")) != QMessageBox::Yes) return;
    } else if (!StatusPage::endpoints(address).first.isValid()) {
        QMessageBox::warning(this, QStringLiteral("无法保存"), QStringLiteral("请检查状态页地址。"));
        return;
    }
    QSaveFile file(m_path);
    const auto bytes = address.toUtf8();
    if (!file.open(QIODevice::WriteOnly) || file.write(bytes) != bytes.size() || !file.commit()) {
        QMessageBox::warning(this, QStringLiteral("无法保存"), QStringLiteral("请检查本机配置目录的写入权限。"));
        return;
    }
    setAddress(address);
}

void StatusPageCard::collapse() { m_toggle->setChecked(false); }

void StatusPageCard::showEvent(QShowEvent *event) {
    QFrame::showEvent(event);
    refresh();
    m_timer->start(60000);
}

void StatusPageCard::hideEvent(QHideEvent *event) {
    m_timer->stop();
    collapse();
    QFrame::hideEvent(event);
}

void StatusPageCard::refresh() {
    if (!m_page || m_page->busy()) return;
    m_refresh->setEnabled(false);
    m_page->refresh();
}

void StatusPageCard::render(bool success) {
    m_refresh->setEnabled(true);
    if (!success) {
        Md3::setBadgeTone(m_summary, "warn", QStringLiteral("暂时无法更新"));
        if (m_time.isValid()) m_checked->setText(QStringLiteral("上次结果  %1").arg(m_time.toString("HH:mm")));
        return;
    }
    m_time = QTime::currentTime();
    m_checked->setText(QStringLiteral("%1 更新").arg(m_time.toString("HH:mm")));
    const auto &services = m_page->services();
    const auto up = std::count_if(services.begin(), services.end(), [](const auto &s) {
        return s.state == ServiceState::Up;
    });
    Md3::setBadgeTone(m_summary, up == services.size() ? "online" : "warn",
                      QStringLiteral("%1 / %2 在线").arg(up).arg(services.size()));
    m_toggle->setEnabled(true);
    while (m_grid->count()) {
        auto *item = m_grid->takeAt(0);
        delete item->widget();
        delete item;
    }
    for (int i = 0; i < services.size(); ++i) {
        const auto &service = services[i];
        const int column = (i % 2) * 2;
        auto *name = Md3::label({}, "muted", m_details);
        name->setTextFormat(Qt::PlainText);
        name->setText(service.name);
        name->setMinimumWidth(0);
        name->setSizePolicy(QSizePolicy::Ignored, QSizePolicy::Preferred);
        m_grid->addWidget(name, i / 2, column);
        const auto ping = service.pingMs < 0 ? QString() : QStringLiteral("%1 ms   ").arg(service.pingMs);
        auto *value = Md3::label(ping + label(service.state), "caption", m_details);
        value->setWordWrap(false);
        m_grid->addWidget(value, i / 2, column + 1, Qt::AlignRight);
    }
}

}  // namespace hajimi
