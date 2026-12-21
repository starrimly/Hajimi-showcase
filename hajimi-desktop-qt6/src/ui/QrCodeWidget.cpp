#include "ui/QrCodeWidget.h"

#include <QPainter>
#include <QPainterPath>

namespace hajimi {

QrCodeWidget::QrCodeWidget(QWidget *parent) : QWidget(parent) {
    setMinimumSize(216, 216);
    setMaximumSize(260, 260);
    setSizePolicy(QSizePolicy::Fixed, QSizePolicy::Fixed);
}

void QrCodeWidget::setPayloadText(const QString &text) {
    m_matrix = QrCodeMatrix::encodeText(text);
    update();
}

void QrCodeWidget::setColors(const QColor &darkModuleColor, const QColor &paperBackground) {
    m_darkColor = darkModuleColor;
    m_lightColor = paperBackground;
    update();
}

void QrCodeWidget::paintEvent(QPaintEvent *) {
    QPainter p(this);
    p.setRenderHint(QPainter::Antialiasing, true);

    const QRectF cardRect = QRectF(rect()).adjusted(1.0, 1.0, -1.0, -1.0);
    QPainterPath cardPath;
    cardPath.addRoundedRect(cardRect, 14.0, 14.0);
    p.fillPath(cardPath, m_lightColor);
    p.setPen(QPen(QColor(0xE4, 0xE0, 0xD8), 1.0));
    p.drawPath(cardPath);

    if (!m_matrix.isValid()) {
        p.setPen(QColor(0x6B, 0x69, 0x63));
        p.drawText(rect(), Qt::AlignCenter, QStringLiteral("生成配对二维码中..."));
        return;
    }

    p.setRenderHint(QPainter::Antialiasing, false);
    const int n = m_matrix.size();
    const int quiet = 3;
    const int total = n + quiet * 2;
    const int avail = qMin(width(), height()) - 18;
    const int cell = qMax(2, avail / total);
    const int drawSide = cell * n;
    const int ox = (width() - drawSide) / 2;
    const int oy = (height() - drawSide) / 2;

    p.setBrush(m_darkColor);
    p.setPen(Qt::NoPen);
    for (int y = 0; y < n; ++y) {
        for (int x = 0; x < n; ++x) {
            if (m_matrix.module(x, y)) {
                p.drawRect(ox + x * cell, oy + y * cell, cell, cell);
            }
        }
    }
}

}  // namespace hajimi
