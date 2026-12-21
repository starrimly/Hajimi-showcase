#pragma once

#include "core/AppConfig.h"

#include <QColor>
#include <QString>
#include <QWidget>

namespace hajimi {

/**
 * Material Design 3 tonal palette for Hajimi Desktop.
 *
 * Light:  canvas #F8FAFD, card #FFFFFF + 1px #E3E8F0, nav rail #F3F6FC,
 *         selected pill #D3E3FD with #041E49 text, primary #1A73E8 (hover #1557B0).
 * Dark:   canvas #111318, card #1B1F27, selected pill #004A77.
 */
struct Md3Palette {
    bool isDark = false;

    QColor canvas;          // window background
    QColor surface;         // card surface
    QColor surfaceContainer; // nav rail / nested surface
    QColor surfaceVariant;  // subtle inset blocks
    QColor outline;         // 1px hairline border
    QColor outlineSoft;     // extra-faint divider

    QColor onSurface;       // primary text
    QColor onSurfaceVariant; // secondary text
    QColor onSurfaceDisabled;

    QColor primary;
    QColor primaryHover;
    QColor onPrimary;
    QColor primaryContainer; // soft container fill
    QColor onPrimaryContainer;

    QColor selectedPill;     // nav selection background
    QColor onSelectedPill;   // nav selection foreground

    QColor online;
    QColor onlineContainer;
    QColor offline;
    QColor offlineContainer;
    QColor warning;
    QColor warningContainer;

    QColor trackColor;
};

class PaperTheme {
public:
    static bool isSystemDarkMode();
    static bool resolveDark(ThemeMode mode);
    static Md3Palette paletteFor(ThemeMode mode);
    static QString buildStyleSheet(const Md3Palette &p);
    static void applyNativeTitleBar(QWidget *window, bool dark);
    static QString monoFontFamily();
    static QString uiFontFamily();
};

/** Backwards-compatible alias so older call sites keep compiling. */
using PaperPalette = Md3Palette;

}  // namespace hajimi
