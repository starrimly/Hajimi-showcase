#pragma once

#include "core/QrCodeGenerator.h"

#include <QColor>
#include <QWidget>

namespace hajimi {

/**
 * Crisp pixel-aligned QR Code renderer widget with generous quiet zone and paper frame.
 */
class QrCodeWidget : public QWidget {
    Q_OBJECT

public:
    explicit QrCodeWidget(QWidget *parent = nullptr);

    void setPayloadText(const QString &text);
    void setColors(const QColor &darkModuleColor, const QColor &paperBackground);
    QSize sizeHint() const override { return QSize(236, 236); }

protected:
    void paintEvent(QPaintEvent *event) override;

private:
    QrCodeMatrix m_matrix;
    QColor m_darkColor = QColor(0x2C, 0x2C, 0x2A);
    QColor m_lightColor = QColor(0xFF, 0xFF, 0xFF);
};

}  // namespace hajimi
