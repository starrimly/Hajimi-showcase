#include "ui/Md3Widgets.h"

#include "ui/NavIcons.h"

#include <QHBoxLayout>
#include <QLabel>
#include <QProgressBar>
#include <QPushButton>
#include <QStyle>
#include <QVBoxLayout>

namespace hajimi {
namespace Md3 {

QFrame *card(QWidget *parent) {
    auto *frame = new QFrame(parent);
    frame->setProperty("md3Card", true);
    frame->setFrameShape(QFrame::NoFrame);
    return frame;
}

QFrame *inset(QWidget *parent) {
    auto *frame = new QFrame(parent);
    frame->setProperty("md3Inset", true);
    frame->setFrameShape(QFrame::NoFrame);
    return frame;
}

QFrame *tonal(QWidget *parent) {
    auto *frame = new QFrame(parent);
    frame->setProperty("md3Tonal", true);
    frame->setFrameShape(QFrame::NoFrame);
    return frame;
}

QFrame *divider(QWidget *parent) {
    auto *line = new QFrame(parent);
    line->setProperty("md3Divider", true);
    line->setFrameShape(QFrame::HLine);
    line->setFixedHeight(1);
    return line;
}

QLabel *label(const QString &text, const QString &role, QWidget *parent) {
    auto *lbl = new QLabel(text, parent);
    lbl->setProperty("role", role);
    if (role == QStringLiteral("muted") || role == QStringLiteral("caption")) {
        lbl->setWordWrap(true);
    }
    return lbl;
}

QLabel *title(const QString &text, QWidget *parent) { return label(text, QStringLiteral("title"), parent); }
QLabel *section(const QString &text, QWidget *parent) { return label(text, QStringLiteral("section"), parent); }
QLabel *mono(const QString &text, QWidget *parent) { return label(text, QStringLiteral("mono"), parent); }
QLabel *metric(const QString &text, QWidget *parent) { return label(text, QStringLiteral("metric"), parent); }

QLabel *badge(const QString &text, const QString &tone, QWidget *parent) {
    auto *lbl = new QLabel(text, parent);
    lbl->setProperty("role", tone == QStringLiteral("online") ? QStringLiteral("badgeOnline")
                       : tone == QStringLiteral("offline")   ? QStringLiteral("badgeOffline")
                       : tone == QStringLiteral("warn")      ? QStringLiteral("badgeWarn")
                                                             : QStringLiteral("badge"));
    lbl->setSizePolicy(QSizePolicy::Maximum, QSizePolicy::Fixed);
    lbl->setAlignment(Qt::AlignCenter);
    return lbl;
}

void setBadgeTone(QLabel *lbl, const QString &tone, const QString &text) {
    if (!lbl) return;
    lbl->setText(text);
    lbl->setProperty("role", tone == QStringLiteral("online") ? QStringLiteral("badgeOnline")
                       : tone == QStringLiteral("offline")   ? QStringLiteral("badgeOffline")
                       : tone == QStringLiteral("warn")      ? QStringLiteral("badgeWarn")
                                                             : QStringLiteral("badge"));
    lbl->style()->unpolish(lbl);
    lbl->style()->polish(lbl);
}

QPushButton *button(const QString &text, QWidget *parent) { return new QPushButton(text, parent); }

QPushButton *filledButton(const QString &text, QWidget *parent) {
    auto *btn = new QPushButton(text, parent);
    btn->setProperty("accent", true);
    btn->setCursor(Qt::PointingHandCursor);
    return btn;
}

QPushButton *tonalButton(const QString &text, QWidget *parent) {
    auto *btn = new QPushButton(text, parent);
    btn->setProperty("tonal", true);
    btn->setCursor(Qt::PointingHandCursor);
    return btn;
}

QPushButton *dangerButton(const QString &text, QWidget *parent) {
    auto *btn = new QPushButton(text, parent);
    btn->setProperty("danger", true);
    btn->setCursor(Qt::PointingHandCursor);
    return btn;
}

QPushButton *textButton(const QString &text, QWidget *parent) {
    auto *btn = new QPushButton(text, parent);
    // NOTE: the property must NOT be called "text": that collides with QAbstractButton::text and
    // would overwrite the visible label with the literal string "true".
    btn->setProperty("md3Text", true);
    btn->setCursor(Qt::PointingHandCursor);
    return btn;
}

QPushButton *chip(const QString &text, QWidget *parent) {
    auto *btn = new QPushButton(text, parent);
    btn->setProperty("chip", true);
    btn->setCheckable(true);
    btn->setCursor(Qt::PointingHandCursor);
    return btn;
}

QProgressBar *progressBar(const QString &tone, QWidget *parent) {
    auto *bar = new QProgressBar(parent);
    bar->setRange(0, 100);
    bar->setValue(0);
    bar->setTextVisible(false);
    bar->setProperty("tone", tone);
    return bar;
}

QIcon lineIcon(const QString &name, const QColor &color, int size) { return NavIcons::make(name, color, size); }

QIcon lineIcon(const QString &name, const Md3Palette &palette, bool active) {
    return NavIcons::make(name, active ? palette.onSelectedPill : palette.onSurfaceVariant, 18);
}

}  // namespace Md3
}  // namespace hajimi
