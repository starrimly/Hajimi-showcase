#include "ui/AlertPopupWindow.h"

#include "ui/Md3Widgets.h"

#include <QApplication>
#include <QDateTime>
#include <QFrame>
#include <QGraphicsDropShadowEffect>
#include <QGuiApplication>
#include <QHBoxLayout>
#include <QLabel>
#include <QMouseEvent>
#include <QPainter>
#include <QPainterPath>
#include <QPushButton>
#include <QScreen>
#include <QVBoxLayout>

namespace hajimi {

namespace {

constexpr int kCardWidth = 424;
constexpr int kScreenMargin = 22;
constexpr int kAccentWidth = 6;

QColor severityColor(AlertSeverity severity) {
    return severity == AlertSeverity::Error ? QColor(0xE8, 0x4A, 0x3F) : QColor(0xE0, 0x9B, 0x1E);
}

QString formatTimestamp(qint64 epochMs) {
    return QDateTime::fromMSecsSinceEpoch(epochMs).toString(QStringLiteral("MM-dd HH:mm:ss"));
}

}  // namespace

AlertPopupWindow::AlertPopupWindow(AlertManager *manager, QWidget *parent)
    : QWidget(parent), m_manager(manager) {
    m_palette = PaperTheme::paletteFor(ThemeMode::DawnLight);
    setWindowFlags(Qt::WindowStaysOnTopHint | Qt::FramelessWindowHint | Qt::Tool
                   | Qt::WindowDoesNotAcceptFocus);
    setAttribute(Qt::WA_TranslucentBackground, true);
    setAttribute(Qt::WA_ShowWithoutActivating, true);
    setFixedWidth(kCardWidth + 24);
    setCursor(Qt::ArrowCursor);

    buildUi();

    if (m_manager) {
        connect(m_manager, &AlertManager::alertActivated, this, [this](const AlertRecord &record) {
            present(record.id);
        });
        connect(m_manager, &AlertManager::recordsChanged, this, [this]() {
            if (!m_currentId.isEmpty()) {
                refreshFromManager();
            }
        });
    }
}

void AlertPopupWindow::buildUi() {
    auto *outer = new QVBoxLayout(this);
    outer->setContentsMargins(12, 12, 12, 16);
    outer->setSpacing(0);

    auto *card = new QFrame(this);
    card->setObjectName(QStringLiteral("AlertPopupCard"));
    auto *shadow = new QGraphicsDropShadowEffect(card);
    shadow->setBlurRadius(34);
    shadow->setColor(QColor(0, 0, 0, 90));
    shadow->setOffset(0, 8);
    card->setGraphicsEffect(shadow);

    auto *cardLayout = new QHBoxLayout(card);
    cardLayout->setContentsMargins(0, 0, 0, 0);
    cardLayout->setSpacing(0);

    m_accent = new QWidget(card);
    m_accent->setFixedWidth(kAccentWidth);
    m_accent->setStyleSheet(QStringLiteral("background-color: #E84A3F;"));
    cardLayout->addWidget(m_accent);

    auto *content = new QWidget(card);
    auto *layout = new QVBoxLayout(content);
    layout->setContentsMargins(16, 13, 14, 13);
    layout->setSpacing(7);

    auto *head = new QHBoxLayout();
    head->setSpacing(8);
    m_badge = Md3::badge(QStringLiteral("警报"), QStringLiteral("offline"), content);
    m_counter = Md3::label(QStringLiteral("1 / 1"), QStringLiteral("caption"), content);
    m_closeBtn = Md3::textButton(QStringLiteral("关闭"), content);
    m_closeBtn->setFixedWidth(52);
    connect(m_closeBtn, &QPushButton::clicked, this, &AlertPopupWindow::dismissCurrent);

    head->addWidget(m_badge);
    head->addWidget(m_counter);
    head->addStretch(1);
    head->addWidget(m_closeBtn);
    layout->addLayout(head);

    m_title = new QLabel(content);
    m_title->setWordWrap(true);
    m_title->setTextFormat(Qt::PlainText);
    m_title->setStyleSheet(QStringLiteral("QLabel { font-size: 15px; font-weight: 700; color: #1B1D22; }"));
    layout->addWidget(m_title);

    m_message = new QLabel(content);
    m_message->setWordWrap(true);
    m_message->setTextFormat(Qt::PlainText);
    m_message->setTextInteractionFlags(Qt::TextSelectableByMouse);
    m_message->setStyleSheet(QStringLiteral("QLabel { font-size: 12px; color: #3C4453; }"));
    layout->addWidget(m_message);

    m_meta = Md3::label(QString(), QStringLiteral("caption"), content);
    layout->addWidget(m_meta);

    auto *actions = new QHBoxLayout();
    actions->setSpacing(8);
    m_historyBtn = Md3::tonalButton(QStringLiteral("查看本地记录"), content);
    connect(m_historyBtn, &QPushButton::clicked, this, [this]() {
        emit showHistoryRequested();
    });
    m_ackBtn = Md3::filledButton(QStringLiteral("已知晓"), content);
    connect(m_ackBtn, &QPushButton::clicked, this, [this]() {
        const QString id = m_currentId;
        if (m_manager && !id.isEmpty()) {
            m_manager->acknowledge(id);
        }
        emit acknowledged(id);
        dismissCurrent();
    });
    actions->addWidget(m_historyBtn);
    actions->addStretch(1);
    actions->addWidget(m_ackBtn);
    layout->addLayout(actions);

    cardLayout->addWidget(content, 1);
    outer->addWidget(card);

    // 自绘圆角 + MD3 边框：仅对卡片本身生效，避免影响内部控件。
    card->setStyleSheet(QStringLiteral(
        "QFrame#AlertPopupCard { background-color: #FFFFFF; border: 1px solid #E3E8F0;"
        " border-radius: 16px; }"));
}

void AlertPopupWindow::present(const QString &alertId) {
    if (!m_manager) {
        return;
    }
    QString target = alertId;
    if (target.isEmpty()) {
        const QList<AlertRecord> active = m_manager->activeRecords();
        if (!active.isEmpty()) {
            target = active.first().id;
        } else {
            const QList<AlertRecord> all = m_manager->records();
            if (!all.isEmpty()) {
                target = all.first().id;
            }
        }
    }
    if (target.isEmpty()) {
        return;
    }
    m_currentId = target;
    refreshFromManager();
    if (m_currentId.isEmpty()) {
        return;
    }
    repositionToCorner();
    show();
    raise();
}

void AlertPopupWindow::refreshFromManager() {
    if (!m_manager || m_currentId.isEmpty()) {
        return;
    }
    const QList<AlertRecord> records = m_manager->records();
    const AlertRecord *target = nullptr;
    for (const AlertRecord &rec : records) {
        if (rec.id == m_currentId) {
            target = &rec;
            break;
        }
    }
    if (!target) {
        // 记录被清空或删除：自动切换到下一条活跃告警，没有则隐藏。
        m_currentId.clear();
        const QList<AlertRecord> active = m_manager->activeRecords();
        if (active.isEmpty()) {
            hide();
            return;
        }
        m_currentId = active.first().id;
        refreshFromManager();
        return;
    }
    if (!target->active) {
        const QList<AlertRecord> active = m_manager->activeRecords();
        if (active.isEmpty()) {
            hide();
            m_currentId.clear();
            return;
        }
        m_currentId = active.first().id;
        refreshFromManager();
        return;
    }
    if (shouldDisplay && !shouldDisplay(*target)) {
        m_currentId.clear();
        hide();
        return;
    }
    applyRecord(*target);
}

void AlertPopupWindow::applyRecord(const AlertRecord &record) {
    const QColor color = severityColor(record.severity);
    const bool isError = record.severity == AlertSeverity::Error || record.severity == AlertSeverity::Critical;

    if (m_accent) {
        m_accent->setStyleSheet(QStringLiteral("background-color: %1;").arg(color.name()));
    }
    if (m_badge) {
        m_badge->setText(record.severityLabel());
        m_badge->setStyleSheet(
            QStringLiteral("QLabel { background-color: %1; color: %2; border: 1px solid %2;"
                           " border-radius: 9px; padding: 3px 10px; font-weight: 700; }")
                .arg(isError ? QStringLiteral("#FCE8E6") : QStringLiteral("#FEF7E0"), color.name()));
    }
    const int activeCount = m_manager ? m_manager->activeCount() : 1;
    const int activeIndex = [&]() {
        if (!m_manager) return 1;
        const QList<AlertRecord> active = m_manager->activeRecords();
        for (int i = 0; i < active.size(); ++i) {
            if (active.at(i).id == record.id) {
                return i + 1;
            }
        }
        return 1;
    }();
    if (m_counter) {
        m_counter->setText(QStringLiteral("%1 / %2").arg(activeIndex).arg(qMax(1, activeCount)));
        m_counter->setStyleSheet(
            QStringLiteral("QLabel { color: %1; font-weight: 600; }").arg(color.name()));
    }
    if (m_title) {
        m_title->setText(shieldEnabled && shieldEnabled() ? record.sourceLabel() + "提醒" : record.title);
    }
    if (m_message) {
        m_message->setText(shieldEnabled && shieldEnabled() ? QStringLiteral("隐私护盾已隐藏内容") : record.message);
    }
    if (m_meta) {
        m_meta->setText(QStringLiteral("%1  |  来源 %2  |  未读 %3 条")
                            .arg(formatTimestamp(record.timestampMs), record.sourceLabel())
                            .arg(m_manager ? m_manager->unreadCount() : 1));
    }
}

void AlertPopupWindow::dismissCurrent() {
    // 「关闭」只收起当前悬浮卡片，不替用户已知晓；记录仍保持 active，可在告警中心继续处理。
    hide();
}

void AlertPopupWindow::repositionToCorner() {
    QScreen *screen = QGuiApplication::primaryScreen();
    if (!screen) {
        return;
    }
    const QRect available = screen->availableGeometry();
    adjustSize();
    const QSize hint = sizeHint();
    const int width = qMax(kCardWidth, hint.width());
    const int height = qMax(120, hint.height());
    resize(width, height);
    move(available.right() - width - kScreenMargin,
         available.bottom() - height - kScreenMargin);
}

void AlertPopupWindow::showEvent(QShowEvent *event) {
    QWidget::showEvent(event);
    repositionToCorner();
}

void AlertPopupWindow::paintEvent(QPaintEvent *event) {
    Q_UNUSED(event);
    QPainter painter(this);
    painter.setRenderHint(QPainter::Antialiasing, true);
    // 卡片本体由 QFrame 样式表绘制；这里只补一层极淡的底部投影过渡带。
    QPainterPath path;
    path.addRoundedRect(rect().adjusted(12, 12, -12, -16), 16, 16);
    painter.fillPath(path, QColor(255, 255, 255, 0));
}

void AlertPopupWindow::mousePressEvent(QMouseEvent *event) {
    if (event->button() == Qt::LeftButton) {
        m_dragging = true;
        m_dragOffset = event->globalPosition().toPoint() - frameGeometry().topLeft();
        event->accept();
    }
}

void AlertPopupWindow::mouseMoveEvent(QMouseEvent *event) {
    if (m_dragging && (event->buttons() & Qt::LeftButton)) {
        move(event->globalPosition().toPoint() - m_dragOffset);
        event->accept();
    }
}

void AlertPopupWindow::mouseReleaseEvent(QMouseEvent *event) {
    m_dragging = false;
    event->accept();
}

}  // namespace hajimi
