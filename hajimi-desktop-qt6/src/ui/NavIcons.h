#pragma once

#include <QColor>
#include <QIcon>
#include <QPainterPath>
#include <QPixmap>
#include <QString>

namespace hajimi {

/**
 * Hand-drawn 18px linear vector icons (QPainter paths, 1.75px round strokes).
 * Emoji are deliberately avoided: they render inconsistently and blur at small sizes on Windows.
 */
class NavIcons {
public:
    static QIcon make(const QString &name, const QColor &color, int size = 18);
    static void paint(QPainter *painter, const QString &name, const QColor &color, const QRectF &rect);
    static QStringList names();
};

}  // namespace hajimi
