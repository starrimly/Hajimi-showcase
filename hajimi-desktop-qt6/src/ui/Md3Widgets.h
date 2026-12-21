#pragma once

#include "ui/PaperTheme.h"

#include <QColor>
#include <QFrame>
#include <QIcon>
#include <QString>
#include <QWidget>

class QLabel;
class QProgressBar;
class QPushButton;
class QVBoxLayout;

namespace hajimi {

/** Small factory helpers that keep every module visually consistent with MD3. */
namespace Md3 {

QFrame *card(QWidget *parent = nullptr);
QFrame *inset(QWidget *parent = nullptr);
QFrame *tonal(QWidget *parent = nullptr);
QFrame *divider(QWidget *parent = nullptr);

QLabel *label(const QString &text, const QString &role = QStringLiteral("muted"), QWidget *parent = nullptr);
QLabel *title(const QString &text, QWidget *parent = nullptr);
QLabel *section(const QString &text, QWidget *parent = nullptr);
QLabel *mono(const QString &text, QWidget *parent = nullptr);
QLabel *metric(const QString &text, QWidget *parent = nullptr);
QLabel *badge(const QString &text, const QString &tone = QStringLiteral("accent"), QWidget *parent = nullptr);

QPushButton *button(const QString &text, QWidget *parent = nullptr);
QPushButton *filledButton(const QString &text, QWidget *parent = nullptr);
QPushButton *tonalButton(const QString &text, QWidget *parent = nullptr);
QPushButton *dangerButton(const QString &text, QWidget *parent = nullptr);
QPushButton *textButton(const QString &text, QWidget *parent = nullptr);
QPushButton *chip(const QString &text, QWidget *parent = nullptr);

/** Rounded capsule progress bar; `tone` is one of accent | online | warn | danger. */
QProgressBar *progressBar(const QString &tone = QStringLiteral("accent"), QWidget *parent = nullptr);

/** Applies a badge role + repolishes so dynamic text changes keep MD3 styling. */
void setBadgeTone(QLabel *label, const QString &tone, const QString &text);

/** Builds a self-drawn 18px linear monochrome icon (no emoji, no platform font dependency). */
QIcon lineIcon(const QString &name, const QColor &color, int size = 18);
QIcon lineIcon(const QString &name, const Md3Palette &palette, bool active);

}  // namespace Md3

}  // namespace hajimi
