#pragma once

#include <QColor>
#include <QImage>
#include <QString>
#include <vector>

namespace hajimi {

/**
 * Pure C++17 ISO/IEC 18004 QR Code encoder (Byte mode, Versions 1..25, ECC Level M).
 * Zero external dependencies; encodes up to ~995 UTF-8 bytes, which comfortably covers the
 * pairing URI as well as large `hajimilink://sync?...` configuration payloads.
 */
class QrCodeMatrix {
public:
    static QrCodeMatrix encodeText(const QString &text);

    bool isValid() const { return m_size > 0 && static_cast<int>(m_modules.size()) == m_size * m_size; }
    int size() const { return m_size; }
    int version() const { return m_version; }
    bool module(int x, int y) const {
        if (x < 0 || y < 0 || x >= m_size || y >= m_size) return false;
        return m_modules[static_cast<size_t>(y * m_size + x)] != 0;
    }

    QImage toImage(int scale = 6, int quietModules = 3,
                   const QColor &darkColor = QColor(0x2C, 0x2C, 0x2A),
                   const QColor &lightColor = QColor(0xFF, 0xFF, 0xFF)) const;

private:
    int m_version = 0;
    int m_size = 0;
    std::vector<unsigned char> m_modules;
};

}  // namespace hajimi
