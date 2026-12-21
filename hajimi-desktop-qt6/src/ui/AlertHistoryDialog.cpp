#include "ui/AlertHistoryDialog.h"

#include "ui/Md3Widgets.h"
#include "ui/PaperTheme.h"

#include <QComboBox>
#include <QDateTime>
#include <QFrame>
#include <QGuiApplication>
#include <QHBoxLayout>
#include <QLabel>
#include <QMessageBox>
#include <QPushButton>
#include <QScrollArea>
#include <QScreen>
#include <QVBoxLayout>

namespace hajimi {

namespace {

QString statusTextFor(const AlertRecord &record) {
    if (record.active) {
        return QStringLiteral("活跃");
    }
    return record.acknowledged ? QStringLiteral("已读") : QStringLiteral("已关闭");
}

QString toneFor(const AlertRecord &record) {
    if (record.severity == AlertSeverity::Error) {
        return QStringLiteral("offline");
    }
    return QStringLiteral("warn");
}

}  // namespace

AlertHistoryDialog::AlertHistoryDialog(AlertManager *manager, QWidget *parent)
    : QDialog(parent), m_manager(manager) {
    setWindowTitle(QStringLiteral("本地告警与安全记录中心"));
    setMinimumSize(860, 620);
    resize(920, 680);

    auto *root = new QVBoxLayout(this);
    root->setContentsMargins(24, 20, 24, 18);
    root->setSpacing(12);

    auto *head = new QHBoxLayout();
    auto *headCol = new QVBoxLayout();
    headCol->setSpacing(3);
    headCol->addWidget(Md3::title(QStringLiteral("本地告警与安全记录中心"), this));
    headCol->addWidget(Md3::label(
        QStringLiteral("记录保存在本机 alerts.json，最多保留最近 200 条；"
                       "已自动清洗 Token、完整探针 URL 与配对凭据。"),
        QStringLiteral("muted"), this));
    head->addLayout(headCol, 1);

    m_summary = Md3::badge(QStringLiteral("暂无记录"), QStringLiteral("accent"), this);
    head->addWidget(m_summary, 0, Qt::AlignTop);
    root->addLayout(head);

    auto *toolRow = new QHBoxLayout();
    toolRow->setSpacing(9);
    m_filterCombo = new QComboBox(this);
    m_filterCombo->addItem(QStringLiteral("全部记录"));
    m_filterCombo->addItem(QStringLiteral("仅错误"));
    m_filterCombo->addItem(QStringLiteral("仅警告"));
    connect(m_filterCombo, QOverload<int>::of(&QComboBox::currentIndexChanged), this, [this](int idx) {
        m_filter = idx == 1 ? Filter::Error : idx == 2 ? Filter::Warning : Filter::All;
        rebuildList();
    });
    toolRow->addWidget(m_filterCombo);

    auto *ackAllBtn = Md3::tonalButton(QStringLiteral("全部标为已读"), this);
    connect(ackAllBtn, &QPushButton::clicked, this, [this]() {
        if (m_manager) {
            m_manager->acknowledgeAll();
        }
        refresh();
        emit acknowledgedAll();
    });
    auto *clearBtn = Md3::dangerButton(QStringLiteral("清空历史"), this);
    connect(clearBtn, &QPushButton::clicked, this, [this]() {
        if (!m_manager) {
            return;
        }
        if (QMessageBox::question(this, QStringLiteral("清空告警历史"),
                                  QStringLiteral("确认删除全部本地告警与安全记录？此操作不可撤销。"),
                                  QMessageBox::Yes | QMessageBox::No, QMessageBox::No)
            != QMessageBox::Yes) {
            return;
        }
        m_manager->clearAll();
        refresh();
    });
    auto *testBtn = Md3::filledButton(QStringLiteral("发送测试警报"), this);
    connect(testBtn, &QPushButton::clicked, this, [this]() {
        if (m_manager) {
            m_manager->raiseError(
                AlertSource::System, QStringLiteral("测试警报：常驻悬浮窗工作正常"),
                QStringLiteral("这是一条手动触发的测试告警，用于验证常驻悬浮弹窗、未读计数与手动取消流程。"),
                QStringLiteral("test:manual-popup"));
        }
        refresh();
        emit testAlertRequested();
    });
    toolRow->addStretch(1);
    toolRow->addWidget(ackAllBtn);
    toolRow->addWidget(clearBtn);
    toolRow->addWidget(testBtn);
    root->addLayout(toolRow);

    auto *scroll = new QScrollArea(this);
    scroll->setWidgetResizable(true);
    scroll->setHorizontalScrollBarPolicy(Qt::ScrollBarAlwaysOff);
    m_listHost = new QWidget(scroll);
    m_listLayout = new QVBoxLayout(m_listHost);
    m_listLayout->setContentsMargins(0, 0, 0, 0);
    m_listLayout->setSpacing(8);
    m_listLayout->addStretch(1);
    scroll->setWidget(m_listHost);
    root->addWidget(scroll, 1);

    auto *footer = new QHBoxLayout();
    auto *closeBtn = Md3::tonalButton(QStringLiteral("关闭"), this);
    connect(closeBtn, &QPushButton::clicked, this, &QDialog::accept);
    footer->addStretch(1);
    footer->addWidget(closeBtn);
    root->addLayout(footer);

    if (m_manager) {
        connect(m_manager, &AlertManager::recordsChanged, this, [this]() { refresh(); });
    }

    const Md3Palette palette = PaperTheme::paletteFor(ThemeMode::DawnLight);
    PaperTheme::applyNativeTitleBar(this, palette.isDark);
    refresh();
}

void AlertHistoryDialog::refresh() {
    updateSummary();
    rebuildList();
}

void AlertHistoryDialog::updateSummary() {
    if (!m_summary || !m_manager) {
        return;
    }
    const int active = m_manager->activeCount();
    const int unread = m_manager->unreadCount();
    if (active > 0) {
        Md3::setBadgeTone(m_summary, QStringLiteral("offline"),
                          QStringLiteral("活跃 %1  |  未读 %2").arg(active).arg(unread));
    } else if (unread > 0) {
        Md3::setBadgeTone(m_summary, QStringLiteral("warn"),
                          QStringLiteral("未读 %1").arg(unread));
    } else {
        Md3::setBadgeTone(m_summary, QStringLiteral("online"),
                          QStringLiteral("共 %1 条  |  全部已读").arg(m_manager->records().size()));
    }
}

void AlertHistoryDialog::rebuildList() {
    if (!m_listLayout) {
        return;
    }
    while (QLayoutItem *item = m_listLayout->takeAt(0)) {
        if (QWidget *w = item->widget()) {
            // 先隐藏再 deleteLater：避免重建瞬间旧行仍然可见（也保证筛选后旧内容不会残留在屏上）。
            w->hide();
            w->deleteLater();
        }
        delete item;
    }

    QList<AlertRecord> visible;
    if (m_manager) {
        for (const AlertRecord &record : m_manager->records()) {
            if (m_filter == Filter::Error && record.severity != AlertSeverity::Error) {
                continue;
            }
            if (m_filter == Filter::Warning && record.severity != AlertSeverity::Warning) {
                continue;
            }
            visible.append(record);
        }
    }

    if (visible.isEmpty()) {
        auto *empty = Md3::card(m_listHost);
        auto *emptyLayout = new QVBoxLayout(empty);
        emptyLayout->setContentsMargins(22, 26, 22, 26);
        emptyLayout->setSpacing(6);
        emptyLayout->addWidget(Md3::section(QStringLiteral("当前筛选下没有告警记录"), empty));
        emptyLayout->addWidget(Md3::label(
            QStringLiteral("真实的进程退出、VPS 离线、鉴权失败与安全拦截都会自动出现在这里；"
                           "也可以点击右上角「发送测试警报」验证悬浮弹窗。"),
            QStringLiteral("muted"), empty));
        m_listLayout->addWidget(empty);
        m_listLayout->addStretch(1);
        return;
    }

    for (const AlertRecord &record : visible) {
        auto *card = Md3::card(m_listHost);
        auto *layout = new QVBoxLayout(card);
        layout->setContentsMargins(16, 12, 16, 12);
        layout->setSpacing(6);

        auto *head = new QHBoxLayout();
        head->setSpacing(8);
        auto *severityBadge = Md3::badge(record.severityLabel(), toneFor(record), card);
        auto *sourceBadge = Md3::badge(record.sourceLabel(), QStringLiteral("accent"), card);
        auto *statusBadge = Md3::badge(statusTextFor(record),
                                       record.active ? QStringLiteral("warn") : QStringLiteral("online"), card);
        auto *timeLbl = Md3::label(QDateTime::fromMSecsSinceEpoch(record.timestampMs)
                                       .toString(QStringLiteral("yyyy-MM-dd HH:mm:ss")),
                                   QStringLiteral("caption"), card);
        auto *closeOneBtn = Md3::textButton(record.active ? QStringLiteral("已知晓") : QStringLiteral("删除"), card);
        const QString recordId = record.id;
        if (record.active) {
            connect(closeOneBtn, &QPushButton::clicked, this, [this, recordId]() {
                if (m_manager) {
                    m_manager->acknowledge(recordId);
                }
                refresh();
            });
        } else {
            connect(closeOneBtn, &QPushButton::clicked, this, [this, recordId]() {
                if (m_manager) {
                    m_manager->remove(recordId);
                }
                refresh();
            });
        }

        head->addWidget(severityBadge);
        head->addWidget(sourceBadge);
        head->addWidget(statusBadge);
        head->addWidget(timeLbl);
        head->addStretch(1);
        head->addWidget(closeOneBtn);
        layout->addLayout(head);

        auto *titleLbl = new QLabel(record.title, card);
        titleLbl->setProperty("role", "section");
        titleLbl->setWordWrap(true);
        layout->addWidget(titleLbl);

        auto *messageLbl = new QLabel(record.message, card);
        messageLbl->setProperty("role", "muted");
        messageLbl->setWordWrap(true);
        messageLbl->setTextInteractionFlags(Qt::TextSelectableByMouse);
        layout->addWidget(messageLbl);

        m_listLayout->addWidget(card);
    }
    m_listLayout->addStretch(1);
}

}  // namespace hajimi
