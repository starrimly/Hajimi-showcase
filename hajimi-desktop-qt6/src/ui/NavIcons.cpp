#include "ui/NavIcons.h"

#include <QPainter>
#include <QPainterPath>
#include <QtMath>

namespace hajimi {

namespace {

constexpr qreal kStroke = 1.7;

void setupPen(QPainter *p, const QColor &color) {
    QPen pen(color, kStroke, Qt::SolidLine, Qt::RoundCap, Qt::RoundJoin);
    p->setPen(pen);
    p->setBrush(Qt::NoBrush);
}

/** Maps an icon defined on a 24x24 grid onto the requested square. */
QTransform unitTransform(const QRectF &rect) {
    QTransform t;
    const qreal scale = qMin(rect.width(), rect.height()) / 24.0;
    t.translate(rect.left() + (rect.width() - 24.0 * scale) / 2.0,
                rect.top() + (rect.height() - 24.0 * scale) / 2.0);
    t.scale(scale, scale);
    return t;
}

void drawLink(QPainter *p) {
    // "设备互联": a laptop with a radiating signal arc plus a phone outline.
    p->drawRoundedRect(QRectF(2.5, 5.5, 12.0, 8.5), 1.6, 1.6);
    p->drawLine(QPointF(6.0, 18.0), QPointF(11.0, 18.0));
    p->drawLine(QPointF(8.5, 18.0), QPointF(8.5, 14.0));
    QPainterPath arc;
    arc.moveTo(17.5, 10.5);
    arc.arcTo(QRectF(12.5, 5.5, 10.0, 10.0), 300.0, 120.0);
    p->drawPath(arc);
    p->drawRoundedRect(QRectF(17.0, 13.5, 4.5, 7.0), 1.2, 1.2);
    p->drawLine(QPointF(18.6, 18.6), QPointF(19.9, 18.6));
}

void drawClipboard(QPainter *p) {
    // "安全剪贴板": clipboard board with a padlock badge.
    p->drawRoundedRect(QRectF(4.5, 4.0, 12.0, 17.0), 2.0, 2.0);
    p->drawRoundedRect(QRectF(8.0, 2.0, 5.0, 3.5), 1.2, 1.2);
    p->drawLine(QPointF(7.5, 10.5), QPointF(13.5, 10.5));
    p->drawLine(QPointF(7.5, 14.0), QPointF(12.0, 14.0));
    p->drawRoundedRect(QRectF(15.0, 13.0, 7.0, 6.0), 1.4, 1.4);
    QPainterPath shackle;
    shackle.moveTo(16.7, 13.0);
    shackle.lineTo(16.7, 11.4);
    shackle.arcTo(QRectF(16.7, 9.4, 3.6, 3.6), 180.0, -180.0);
    shackle.lineTo(20.3, 13.0);
    p->drawPath(shackle);
}

void drawRumi(QPainter *p) {
    // "如蜜桌面同步": honey drop with a sync arrow ring.
    QPainterPath drop;
    drop.moveTo(8.5, 3.0);
    drop.cubicTo(8.5, 3.0, 4.0, 8.6, 4.0, 12.0);
    drop.cubicTo(4.0, 14.8, 6.1, 17.0, 8.5, 17.0);
    drop.cubicTo(10.9, 17.0, 13.0, 14.8, 13.0, 12.0);
    drop.cubicTo(13.0, 8.6, 8.5, 3.0, 8.5, 3.0);
    p->drawPath(drop);
    QPainterPath arrow;
    arrow.moveTo(15.5, 9.0);
    arrow.arcTo(QRectF(13.5, 7.0, 8.0, 8.0), 90.0, -200.0);
    p->drawPath(arrow);
    QPainterPath head;
    head.moveTo(18.4, 5.6);
    head.lineTo(19.9, 8.3);
    head.lineTo(17.0, 9.0);
    p->drawPath(head);
}

void drawKindle(QPainter *p) {
    // "KPW6 摘录回流": e-reader with an underline-arrow回流 mark.
    p->drawRoundedRect(QRectF(3.0, 3.0, 11.5, 16.5), 1.8, 1.8);
    p->drawLine(QPointF(5.5, 7.0), QPointF(12.0, 7.0));
    p->drawLine(QPointF(5.5, 10.0), QPointF(10.5, 10.0));
    p->drawLine(QPointF(5.5, 13.0), QPointF(12.0, 13.0));
    QPainterPath arrow;
    arrow.moveTo(15.5, 15.5);
    arrow.lineTo(21.0, 15.5);
    p->drawPath(arrow);
    QPainterPath head;
    head.moveTo(18.6, 12.6);
    head.lineTo(21.3, 15.5);
    head.lineTo(18.6, 18.4);
    p->drawPath(head);
}

void drawQuota(QPainter *p) {
    // "AI 额度看板": three ascending gauge bars with a spark.
    p->drawRoundedRect(QRectF(3.0, 13.0, 4.0, 8.0), 1.0, 1.0);
    p->drawRoundedRect(QRectF(9.5, 8.5, 4.0, 12.5), 1.0, 1.0);
    p->drawRoundedRect(QRectF(16.0, 4.0, 4.0, 17.0), 1.0, 1.0);
    QPainterPath spark;
    spark.moveTo(5.5, 8.0);
    spark.lineTo(7.0, 5.2);
    spark.lineTo(8.5, 8.0);
    p->drawPath(spark);
    p->drawLine(QPointF(7.0, 2.8), QPointF(7.0, 4.6));
}

void drawNodes(QPainter *p) {
    // "VPS 与 3DS 节点": stacked server racks with a status LED.
    p->drawRoundedRect(QRectF(3.0, 4.0, 18.0, 6.8), 1.6, 1.6);
    p->drawRoundedRect(QRectF(3.0, 13.2, 18.0, 6.8), 1.6, 1.6);
    p->drawEllipse(QPointF(7.0, 7.4), 1.0, 1.0);
    p->drawEllipse(QPointF(7.0, 16.6), 1.0, 1.0);
    p->drawLine(QPointF(11.0, 7.4), QPointF(17.5, 7.4));
    p->drawLine(QPointF(11.0, 16.6), QPointF(17.5, 16.6));
}

void drawSettings(QPainter *p) {
    p->drawEllipse(QPointF(12.0, 12.0), 3.0, 3.0);
    for (int i = 0; i < 8; ++i) {
        const qreal angle = (M_PI / 4.0) * i;
        const QPointF from(12.0 + qCos(angle) * 6.2, 12.0 + qSin(angle) * 6.2);
        const QPointF to(12.0 + qCos(angle) * 8.4, 12.0 + qSin(angle) * 8.4);
        p->drawLine(from, to);
    }
}

void drawRefresh(QPainter *p) {
    QPainterPath arc;
    arc.moveTo(19.5, 12.0);
    arc.arcTo(QRectF(4.5, 4.5, 15.0, 15.0), 60.0, 260.0);
    p->drawPath(arc);
    QPainterPath head;
    head.moveTo(16.2, 4.2);
    head.lineTo(19.8, 6.3);
    head.lineTo(17.4, 9.4);
    p->drawPath(head);
}

void drawPlus(QPainter *p) {
    p->drawLine(QPointF(12.0, 5.0), QPointF(12.0, 19.0));
    p->drawLine(QPointF(5.0, 12.0), QPointF(19.0, 12.0));
}

void drawTrash(QPainter *p) {
    p->drawLine(QPointF(4.5, 7.0), QPointF(19.5, 7.0));
    p->drawLine(QPointF(9.5, 4.5), QPointF(14.5, 4.5));
    p->drawRoundedRect(QRectF(6.0, 7.0, 12.0, 13.0), 1.6, 1.6);
    p->drawLine(QPointF(10.2, 10.5), QPointF(10.2, 16.8));
    p->drawLine(QPointF(13.8, 10.5), QPointF(13.8, 16.8));
}

void drawQr(QPainter *p) {
    p->drawRect(QRectF(3.5, 3.5, 6.5, 6.5));
    p->drawRect(QRectF(14.0, 3.5, 6.5, 6.5));
    p->drawRect(QRectF(3.5, 14.0, 6.5, 6.5));
    p->drawRect(QRectF(15.5, 15.5, 2.0, 2.0));
    p->drawRect(QRectF(19.0, 19.0, 1.6, 1.6));
    p->drawRect(QRectF(19.0, 15.5, 1.6, 1.6));
    p->drawRect(QRectF(15.5, 19.0, 1.6, 1.6));
}

void drawCheck(QPainter *p) {
    p->drawLine(QPointF(5.0, 12.5), QPointF(10.0, 17.5));
    p->drawLine(QPointF(10.0, 17.5), QPointF(19.0, 6.5));
}

void drawShield(QPainter *p) {
    // "隐私护盾": rounded shield with an inner check mark.
    QPainterPath shield;
    shield.moveTo(12.0, 2.6);
    shield.lineTo(20.0, 5.6);
    shield.lineTo(20.0, 12.0);
    shield.cubicTo(20.0, 17.0, 16.4, 20.4, 12.0, 21.6);
    shield.cubicTo(7.6, 20.4, 4.0, 17.0, 4.0, 12.0);
    shield.lineTo(4.0, 5.6);
    shield.closeSubpath();
    p->drawPath(shield);
    p->drawLine(QPointF(8.6, 12.0), QPointF(11.2, 14.6));
    p->drawLine(QPointF(11.2, 14.6), QPointF(15.6, 9.4));
}

void drawShieldOff(QPainter *p) {
    // "隐私护盾已关闭": same shield outline with a diagonal slash.
    QPainterPath shield;
    shield.moveTo(12.0, 2.6);
    shield.lineTo(20.0, 5.6);
    shield.lineTo(20.0, 12.0);
    shield.cubicTo(20.0, 17.0, 16.4, 20.4, 12.0, 21.6);
    shield.cubicTo(7.6, 20.4, 4.0, 17.0, 4.0, 12.0);
    shield.lineTo(4.0, 5.6);
    shield.closeSubpath();
    p->drawPath(shield);
    p->drawLine(QPointF(4.6, 19.4), QPointF(19.4, 4.6));
}

void drawEye(QPainter *p) {
    QPainterPath eye;
    eye.moveTo(2.5, 12.0);
    eye.cubicTo(6.5, 5.5, 17.5, 5.5, 21.5, 12.0);
    eye.cubicTo(17.5, 18.5, 6.5, 18.5, 2.5, 12.0);
    p->drawPath(eye);
    p->drawEllipse(QPointF(12.0, 12.0), 2.9, 2.9);
}

void drawBell(QPainter *p) {
    QPainterPath bell;
    bell.moveTo(6.0, 17.0);
    bell.lineTo(6.0, 11.0);
    bell.cubicTo(6.0, 7.4, 8.7, 5.2, 12.0, 5.2);
    bell.cubicTo(15.3, 5.2, 18.0, 7.4, 18.0, 11.0);
    bell.lineTo(18.0, 17.0);
    p->drawPath(bell);
    p->drawLine(QPointF(4.5, 17.0), QPointF(19.5, 17.0));
    p->drawLine(QPointF(10.0, 20.2), QPointF(14.0, 20.2));
}

}  // namespace

void NavIcons::paint(QPainter *painter, const QString &name, const QColor &color, const QRectF &rect) {
    if (!painter) return;
    painter->save();
    painter->setRenderHint(QPainter::Antialiasing, true);
    setupPen(painter, color);
    painter->setTransform(unitTransform(rect), true);
    if (name == QStringLiteral("link")) {
        drawLink(painter);
    } else if (name == QStringLiteral("maintenance")) {
        painter->drawRoundedRect(QRectF(5, 2.5, 14, 19), 2.5, 2.5);
        painter->drawLine(QPointF(10.5, 18.5), QPointF(13.5, 18.5));
        painter->drawPolyline(QPolygonF{QPointF(7.5, 11.5), QPointF(9.4, 11.5),
                              QPointF(11.3, 7), QPointF(13.2, 14.2),
                              QPointF(14.7, 10.8), QPointF(16.5, 10.8)});
    } else if (name == QStringLiteral("clipboard")) {
        drawClipboard(painter);
    } else if (name == QStringLiteral("rumi")) {
        drawRumi(painter);
    } else if (name == QStringLiteral("kindle")) {
        drawKindle(painter);
    } else if (name == QStringLiteral("quota")) {
        drawQuota(painter);
    } else if (name == QStringLiteral("thermal")) {
        QPainterPath tube;
        tube.moveTo(7, 13);
        tube.lineTo(7, 5);
        tube.cubicTo(7, 1.5, 13, 1.5, 13, 5);
        tube.lineTo(13, 13);
        tube.cubicTo(17, 16, 15, 22, 10, 22);
        tube.cubicTo(5, 22, 3, 16, 7, 13);
        painter->drawPath(tube);
        painter->drawLine(QPointF(10, 9), QPointF(10, 17));
        painter->drawLine(QPointF(17, 5), QPointF(20, 5));
        painter->drawLine(QPointF(17, 9), QPointF(19, 9));
    } else if (name == QStringLiteral("nodes")) {
        drawNodes(painter);
    } else if (name == QStringLiteral("settings")) {
        drawSettings(painter);
    } else if (name == QStringLiteral("refresh")) {
        drawRefresh(painter);
    } else if (name == QStringLiteral("plus")) {
        drawPlus(painter);
    } else if (name == QStringLiteral("trash")) {
        drawTrash(painter);
    } else if (name == QStringLiteral("qr")) {
        drawQr(painter);
    } else if (name == QStringLiteral("check")) {
        drawCheck(painter);
    } else if (name == QStringLiteral("shield")) {
        drawShield(painter);
    } else if (name == QStringLiteral("shieldOff")) {
        drawShieldOff(painter);
    } else if (name == QStringLiteral("eye")) {
        drawEye(painter);
    } else if (name == QStringLiteral("bell")) {
        drawBell(painter);
    } else {
        painter->drawEllipse(QPointF(12.0, 12.0), 7.0, 7.0);
    }
    painter->restore();
}

QIcon NavIcons::make(const QString &name, const QColor &color, int size) {
    // Render at 2x and set a device pixel ratio so the icon stays crisp on HiDPI displays.
    const int pixels = qMax(8, size) * 2;
    QPixmap pm(pixels, pixels);
    pm.fill(Qt::transparent);
    {
        QPainter p(&pm);
        p.setRenderHint(QPainter::Antialiasing, true);
        paint(&p, name, color, QRectF(0, 0, pixels, pixels));
    }
    pm.setDevicePixelRatio(2.0);
    return QIcon(pm);
}

QStringList NavIcons::names() {
    return {QStringLiteral("link"),      QStringLiteral("clipboard"), QStringLiteral("rumi"),
            QStringLiteral("kindle"),    QStringLiteral("quota"),     QStringLiteral("nodes"),
            QStringLiteral("thermal"),
            QStringLiteral("settings"),  QStringLiteral("refresh"),   QStringLiteral("plus"),
            QStringLiteral("trash"),     QStringLiteral("qr"),        QStringLiteral("check"),
            QStringLiteral("shield"),    QStringLiteral("shieldOff"), QStringLiteral("eye"),
            QStringLiteral("bell"), QStringLiteral("maintenance")};
}

}  // namespace hajimi
