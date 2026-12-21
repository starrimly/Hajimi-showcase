#include "ui/PaperTheme.h"

#include <QFontDatabase>
#include <QSettings>
#include <cmath>

#ifdef Q_OS_WIN
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <dwmapi.h>
#ifndef DWMWA_USE_IMMERSIVE_DARK_MODE
#define DWMWA_USE_IMMERSIVE_DARK_MODE 20
#endif
#ifndef DWMWA_CAPTION_COLOR
#define DWMWA_CAPTION_COLOR 35
#endif
#endif

namespace hajimi {

namespace {

QColor hex(quint32 rgb) {
    return QColor(static_cast<int>((rgb >> 16) & 0xFF), static_cast<int>((rgb >> 8) & 0xFF),
                  static_cast<int>(rgb & 0xFF));
}

QString rgba(const QColor &c, int alpha) {
    return QStringLiteral("rgba(%1, %2, %3, %4)").arg(c.red()).arg(c.green()).arg(c.blue()).arg(alpha);
}

#ifdef Q_OS_WIN
// 读取 Windows 系统强调色（DWM colorization，0xAARRGGBB）。
QColor systemColorizationColor() {
    DWORD argb = 0;
    BOOL opaque = FALSE;
    if (FAILED(DwmGetColorizationColor(&argb, &opaque))) {
        return QColor();
    }
    return QColor(static_cast<int>((argb >> 16) & 0xFF), static_cast<int>((argb >> 8) & 0xFF),
                  static_cast<int>(argb & 0xFF));
}
#endif

constexpr float kFallbackHue = 0.58f;  // 近灰（无效色相）时回退的默认蓝。

// 将系统强调色收敛为淡雅可读的主题色：限制饱和度与亮度区间，深色模式整体提亮。
// 浅色模式亮度上限收紧，避免亮黄/浅绿等高亮度色调与白色按钮文字失去对比。
QColor tameAccent(QColor c, bool dark) {
    if (!c.isValid()) return QColor();
    // 近灰色调的 hue 无意义（hslHueF 返回 -1），直接回退默认色板。
    if (c.hslSaturationF() < 0.05f) {
        return QColor();
    }
    float h = c.hslHueF();
    if (h < 0.0f) {
        h = kFallbackHue;
    }
    const float s = qBound(0.32f, static_cast<float>(c.hslSaturationF()), 0.58f);
    float l = dark ? qBound(0.62f, static_cast<float>(c.lightnessF()), 0.76f)
                         : qBound(0.30f, static_cast<float>(c.lightnessF()), 0.46f);
    // Keep filled buttons legible even for yellow and lime Windows accents.
    const auto linear = [](double v) { return v <= .04045 ? v / 12.92 : std::pow((v + .055) / 1.055, 2.4); };
    for (; l > 0.0f && l < 1.0f; l += dark ? .01f : -.01f) {
        const auto color = QColor::fromHslF(h, s, l);
        const double luminance = .2126 * linear(color.redF()) + .7152 * linear(color.greenF()) + .0722 * linear(color.blueF());
        if (dark ? luminance >= .26 : luminance <= .18) return color;
    }
    return QColor();
}

QColor shiftLightness(const QColor &c, float delta) {
    float h = c.hslHueF();
    if (h < 0.0f) {
        h = kFallbackHue;
    }
    const float s = static_cast<float>(c.hslSaturationF());
    const float l = qBound(0.0f, static_cast<float>(c.lightnessF()) + delta, 1.0f);
    return QColor::fromHslF(h, s, l);
}

// 由强调色派生极浅/极深的容器底色，用于选中 pill 等淡色背景。
QColor washContainer(const QColor &accent, bool dark) {
    float h = accent.hslHueF();
    if (h < 0.0f) {
        h = kFallbackHue;
    }
    return QColor::fromHslF(h, 0.38f, dark ? 0.24f : 0.92f);
}

}  // namespace

bool PaperTheme::isSystemDarkMode() {
#ifdef Q_OS_WIN
    QSettings reg(QStringLiteral("HKEY_CURRENT_USER\\Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize"),
                  QSettings::NativeFormat);
    return reg.value(QStringLiteral("AppsUseLightTheme"), 1).toInt() == 0;
#else
    return false;
#endif
}

bool PaperTheme::resolveDark(ThemeMode mode) {
    switch (mode) {
        case ThemeMode::DawnLight: return false;
        case ThemeMode::DuskDark: return true;
        case ThemeMode::System:
        default: return isSystemDarkMode();
    }
}

QString PaperTheme::monoFontFamily() {
    static const QString family = []() {
        const QStringList candidates = {QStringLiteral("Cascadia Mono"), QStringLiteral("Consolas"),
                                        QStringLiteral("Cascadia Code"), QStringLiteral("JetBrains Mono"),
                                        QStringLiteral("Courier New")};
        const QStringList available = QFontDatabase::families();
        for (const QString &candidate : candidates) {
            if (available.contains(candidate, Qt::CaseInsensitive)) {
                return candidate;
            }
        }
        return QStringLiteral("Consolas");
    }();
    return family;
}

QString PaperTheme::uiFontFamily() {
    static const QString family = []() {
        const QStringList candidates = {QStringLiteral("Microsoft YaHei UI"), QStringLiteral("Segoe UI Variable Text"),
                                        QStringLiteral("Segoe UI"), QStringLiteral("Microsoft YaHei")};
        const QStringList available = QFontDatabase::families();
        for (const QString &candidate : candidates) {
            if (available.contains(candidate, Qt::CaseInsensitive)) {
                return candidate;
            }
        }
        return QStringLiteral("Microsoft YaHei UI");
    }();
    return family;
}

Md3Palette PaperTheme::paletteFor(ThemeMode mode) {
    const bool dark = resolveDark(mode);
    Md3Palette p;
    p.isDark = dark;

    if (!dark) {
        p.canvas             = hex(0xF8FAFD);
        p.surface            = hex(0xFFFFFF);
        p.surfaceContainer   = hex(0xF3F6FC);
        p.surfaceVariant     = hex(0xEFF3FA);
        p.outline            = hex(0xE3E8F0);
        p.outlineSoft        = hex(0xEDF0F6);

        p.onSurface          = hex(0x1B1D22);
        p.onSurfaceVariant   = hex(0x5A6272);
        p.onSurfaceDisabled  = hex(0x9AA2B1);

        p.primary            = hex(0x1A73E8);
        p.primaryHover       = hex(0x1557B0);
        p.onPrimary          = hex(0xFFFFFF);
        p.primaryContainer   = hex(0xE8F0FE);
        p.onPrimaryContainer = hex(0x041E49);

        p.selectedPill       = hex(0xD3E3FD);
        p.onSelectedPill     = hex(0x041E49);

        p.online             = hex(0x188038);
        p.onlineContainer    = hex(0xE6F4EA);
        p.offline            = hex(0xD93025);
        p.offlineContainer   = hex(0xFCE8E6);
        p.warning            = hex(0xB06000);
        p.warningContainer   = hex(0xFEF7E0);

        p.trackColor         = hex(0xE8EDF6);
    } else {
        p.canvas             = hex(0x111318);
        p.surface            = hex(0x1B1F27);
        p.surfaceContainer   = hex(0x171B22);
        p.surfaceVariant     = hex(0x232833);
        p.outline            = hex(0x3A4150);
        p.outlineSoft        = hex(0x313947);

        p.onSurface          = hex(0xE9EDF4);
        p.onSurfaceVariant   = hex(0xAEB8C9);
        p.onSurfaceDisabled  = hex(0x818B9C);

        p.primary            = hex(0x8AB4F8);
        p.primaryHover       = hex(0xAECBFA);
        p.onPrimary          = hex(0x041E49);
        p.primaryContainer   = hex(0x1B2A44);
        p.onPrimaryContainer = hex(0xC9DCFB);

        p.selectedPill       = hex(0x004A77);
        p.onSelectedPill     = hex(0xD6E4FF);

        p.online             = hex(0x81C995);
        p.onlineContainer    = hex(0x1B3325);
        p.offline            = hex(0xF28B82);
        p.offlineContainer   = hex(0x3A1D1B);
        p.warning            = hex(0xFDD663);
        p.warningContainer   = hex(0x3A2E12);

        p.trackColor         = hex(0x2A303B);
    }

    // ThemeMode::System：跟随 Windows 系统强调色动态取色（手动浅/深模式保留静态色板）。
    // 读取失败或非 Windows 平台时静默回退到默认色板。
    if (mode == ThemeMode::System) {
#ifdef Q_OS_WIN
        const QColor accent = tameAccent(systemColorizationColor(), dark);
        if (accent.isValid()) {
            p.primary            = accent;
            p.primaryHover       = shiftLightness(accent, dark ? 0.06f : -0.07f);
            p.onPrimary          = dark ? hex(0x0B1220) : hex(0xFFFFFF);
            p.primaryContainer   = washContainer(accent, dark);
            p.onPrimaryContainer = shiftLightness(accent, dark ? 0.22f : -0.28f);
            p.selectedPill       = p.primaryContainer;
            p.onSelectedPill     = p.onPrimaryContainer;
        }
#endif
    }
    return p;
}

QString PaperTheme::buildStyleSheet(const Md3Palette &p) {
    const QString uiFont = uiFontFamily();
    const QString monoFont = monoFontFamily();
    return QStringLiteral(R"(
        /* ---------- Base surfaces ---------- */
        QMainWindow, QDialog, QWidget#RootCentral {
            background-color: %1;
            color: %6;
            font-family: "%2";
            font-size: 13px;
        }
        QWidget#NavRail, QWidget#Sidebar {
            background-color: %3;
            border-right: 1px solid %5;
        }
        QScrollArea, QScrollArea > QWidget > QWidget {
            background: transparent;
            border: none;
        }
        QWidget#ModuleCanvas {
            background-color: %1;
        }

        /* ---------- MD3 cards ---------- */
        QFrame[md3Card="true"], QFrame[paperCard="true"] {
            background-color: %4;
            border: 1px solid %5;
            border-radius: 18px;
        }
        QFrame[md3Inset="true"], QFrame[paperSubtle="true"] {
            background-color: %11;
            border: 1px solid %5;
            border-radius: 10px;
        }
        QFrame[md3Tonal="true"] {
            background-color: %15;
            border: 1px solid %12;
            border-radius: 18px;
        }
        QFrame[md3Divider="true"] {
            background-color: %5;
            border: none;
            max-height: 1px;
            min-height: 1px;
        }

        /* ---------- Typography ---------- */
        QLabel {
            color: %6;
            background: transparent;
        }
        QLabel[role="display"] {
            font-size: 26px;
            font-weight: 600;
            color: %6;
        }
        QLabel[role="title"] {
            font-size: 19px;
            font-weight: 600;
            color: %6;
        }
        QLabel[role="section"] {
            font-size: 14px;
            font-weight: 600;
            color: %6;
        }
        QLabel[role="muted"] {
            font-size: 12px;
            color: %7;
        }
        QLabel[role="caption"] {
            font-size: 12px;
            color: %7;
        }
        QLabel[role="mono"] {
            font-family: "%9";
            color: %6;
        }
        QLabel[role="monoMuted"] {
            font-family: "%9";
            font-size: 12px;
            color: %7;
        }
        QLabel[role="metric"] {
            font-family: "%9";
            font-size: 20px;
            font-weight: 600;
            color: %6;
        }
        QLabel[role="pin"] {
            font-family: "%9";
            font-size: 24px;
            font-weight: 700;
            letter-spacing: 5px;
            color: %10;
        }
        QLabel[role="badge"] {
            font-family: "%2";
            font-size: 12px;
            font-weight: 500;
            color: %10;
            background-color: %12;
            border: none;
            border-radius: 11px;
            padding: 4px 11px;
        }
        QLabel[role="badgeOnline"] {
            font-family: "%2";
            font-size: 12px;
            font-weight: 500;
            color: %16;
            background-color: %17;
            border: none;
            border-radius: 11px;
            padding: 4px 11px;
        }
        QLabel[role="badgeOffline"] {
            font-family: "%2";
            font-size: 12px;
            font-weight: 500;
            color: %18;
            background-color: %19;
            border: none;
            border-radius: 11px;
            padding: 4px 11px;
        }
        QLabel[role="badgeWarn"] {
            font-family: "%2";
            font-size: 12px;
            font-weight: 500;
            color: %20;
            background-color: %21;
            border: none;
            border-radius: 11px;
            padding: 4px 11px;
        }

        /* ---------- Navigation rail ---------- */
        QLabel[role="navGroup"] {
            font-size: 11px;
            font-weight: 700;
            letter-spacing: 1.5px;
            color: %7;
        }
        QPushButton[navItem="true"] {
            text-align: left;
            padding: 10px 15px;
            border-radius: 19px;
            border: none;
            background-color: transparent;
            color: %6;
            font-size: 13px;
            font-weight: 500;
        }
        QPushButton[navItem="true"]:hover {
            background-color: %11;
            color: %6;
        }
        QPushButton[navItem="true"][active="true"] {
            background-color: %14;
            color: %22;
            font-weight: 600;
        }

        /* ---------- Buttons ---------- */
        QPushButton {
            background-color: %4;
            color: %6;
            border: 1px solid %5;
            border-radius: 17px;
            padding: 7px 15px;
            font-weight: 500;
            min-height: 20px;
        }
        QPushButton:hover {
            background-color: %11;
        }
        QPushButton:pressed {
            background-color: %12;
        }
        QPushButton:disabled {
            color: %8;
            border-color: %24;
        }
        QPushButton[accent="true"], QPushButton[md3Filled="true"] {
            background-color: %10;
            color: %23;
            border: 1px solid %10;
        }
        QPushButton[accent="true"]:hover, QPushButton[md3Filled="true"]:hover {
            background-color: %13;
            border-color: %13;
        }
        QPushButton[tonal="true"] {
            background-color: %12;
            color: %15;
            border: 1px solid %12;
        }
        QPushButton[tonal="true"]:hover {
            background-color: %14;
        }
        QPushButton[danger="true"] {
            background-color: %19;
            color: %18;
            border: 1px solid %19;
        }
        QPushButton[danger="true"]:hover {
            background-color: %18;
            color: %23;
        }
        QPushButton[md3Text="true"] {
            background: transparent;
            border: none;
            color: %10;
            padding: 6px 10px;
        }
        QPushButton[md3Text="true"]:hover {
            background-color: %11;
        }
        QPushButton[chip="true"] {
            border-radius: 8px;
            padding: 4px 12px;
            font-size: 12px;
            background-color: %4;
            border: 1px solid %5;
        }
        QPushButton[chip="true"]:checked {
            background-color: %14;
            color: %22;
            border-color: %13;
        }

        /* ---------- Inputs ---------- */
        QLineEdit, QPlainTextEdit, QTextEdit {
            background-color: %4;
            color: %6;
            border: 1px solid %5;
            border-radius: 8px;
            padding: 7px 12px;
            selection-background-color: %14;
            selection-color: %22;
        }
        QLineEdit:focus, QPlainTextEdit:focus, QTextEdit:focus {
            border: 1px solid %10;
            background-color: %4;
        }
        QLineEdit:disabled, QPlainTextEdit:disabled {
            color: %8;
            background-color: %11;
        }
        QComboBox {
            background-color: %4;
            color: %6;
            border: 1px solid %5;
            border-radius: 8px;
            padding: 6px 12px;
            min-height: 20px;
        }
        QComboBox:hover {
            border-color: %10;
        }
        QComboBox QAbstractItemView {
            background-color: %4;
            color: %6;
            border: 1px solid %5;
            border-radius: 10px;
            selection-background-color: %14;
            selection-color: %22;
            outline: none;
            padding: 4px;
        }
        QCheckBox, QRadioButton {
            color: %6;
            spacing: 8px;
        }
        QCheckBox::indicator, QRadioButton::indicator {
            width: 17px;
            height: 17px;
            border: 1.5px solid %7;
            background-color: %4;
        }
        QCheckBox::indicator {
            border-radius: 4px;
        }
        QRadioButton::indicator {
            border-radius: 9px;
        }
        QCheckBox::indicator:hover, QRadioButton::indicator:hover {
            border-color: %10;
        }
        QCheckBox::indicator:checked {
            background-color: %10;
            border-color: %10;
            image: url(:/assets/icons/check_white.svg);
        }
        QCheckBox::indicator:checked:disabled {
            background-color: %8;
            border-color: %8;
        }
        QRadioButton::indicator:checked {
            background-color: %10;
            border: 4px solid %4;
            outline: 1.5px solid %10;
        }

        /* ---------- Progress (capsule bars) ---------- */
        QProgressBar {
            background-color: %25;
            border: none;
            border-radius: 5px;
            height: 10px;
            min-height: 10px;
            max-height: 10px;
            text-align: center;
            color: transparent;
        }
        QProgressBar::chunk {
            background-color: %10;
            border-radius: 5px;
        }
        QProgressBar[tone="online"]::chunk {
            background-color: %16;
        }
        QProgressBar[tone="warn"]::chunk {
            background-color: %20;
        }
        QProgressBar[tone="danger"]::chunk {
            background-color: %18;
        }

        /* ---------- Scrollbars ---------- */
        QScrollBar:vertical {
            background: transparent;
            width: 9px;
            margin: 4px 2px;
        }
        QScrollBar::handle:vertical {
            background: %8;
            border-radius: 4px;
            min-height: 28px;
        }
        QScrollBar::handle:vertical:hover {
            background: %7;
        }
        QScrollBar::add-line:vertical, QScrollBar::sub-line:vertical,
        QScrollBar::add-page:vertical, QScrollBar::sub-page:vertical {
            height: 0px;
            background: transparent;
        }
        QScrollBar:horizontal {
            background: transparent;
            height: 9px;
            margin: 2px 4px;
        }
        QScrollBar::handle:horizontal {
            background: %8;
            border-radius: 4px;
            min-width: 28px;
        }
        QScrollBar::add-line:horizontal, QScrollBar::sub-line:horizontal {
            width: 0px;
        }

        /* ---------- Menus & dialogs ---------- */
        QMenu {
            background-color: %4;
            color: %6;
            border: 1px solid %5;
            border-radius: 12px;
            padding: 6px;
        }
        QMenu::item {
            padding: 7px 22px 7px 14px;
            border-radius: 8px;
        }
        QMenu::item:selected {
            background-color: %14;
            color: %22;
        }
        QMenu::separator {
            height: 1px;
            background: %5;
            margin: 5px 8px;
        }
        QToolTip {
            background-color: %4;
            color: %6;
            border: 1px solid %5;
            border-radius: 8px;
            padding: 5px 9px;
        }
        QMessageBox {
            background-color: %1;
        }
        QListWidget, QTableWidget, QTreeWidget {
            background-color: %4;
            color: %6;
            border: 1px solid %5;
            border-radius: 18px;
            outline: none;
            alternate-background-color: %11;
        }
        QListWidget::item {
            padding: 7px 10px;
            border-radius: 8px;
        }
        QListWidget::item:hover {
            background-color: %11;
        }
        QListWidget::item:selected {
            background-color: %14;
            color: %22;
        }
        QTableWidget::item, QTreeWidget::item {
            padding: 5px 8px;
            border-bottom: 1px solid %24;
        }
        QSplitter::handle {
            background: transparent;
        }
        QTabWidget::pane {
            border: 1px solid %5;
            border-radius: 12px;
            top: -1px;
        }
        QTabBar::tab {
            background: transparent;
            color: %7;
            padding: 7px 16px;
            border-radius: 12px;
            margin-right: 4px;
        }
        QTabBar::tab:selected {
            background-color: %14;
            color: %22;
            font-weight: 600;
        }
    )")
        .arg(p.canvas.name())                 // %1
        .arg(uiFont)                          // %2
        .arg(p.surfaceContainer.name())       // %3
        .arg(p.surface.name())                // %4
        .arg(p.outline.name())                // %5
        .arg(p.onSurface.name())              // %6
        .arg(p.onSurfaceVariant.name())       // %7
        .arg(p.onSurfaceDisabled.name())      // %8
        .arg(monoFont)                        // %9
        .arg(p.primary.name())                // %10
        .arg(p.surfaceVariant.name())         // %11
        .arg(p.primaryContainer.name())       // %12
        .arg(p.primaryHover.name())           // %13
        .arg(p.selectedPill.name())           // %14
        .arg(p.onPrimaryContainer.name())     // %15
        .arg(p.online.name())                 // %16
        .arg(p.onlineContainer.name())        // %17
        .arg(p.offline.name())                // %18
        .arg(p.offlineContainer.name())       // %19
        .arg(p.warning.name())                // %20
        .arg(p.warningContainer.name())       // %21
        .arg(p.onSelectedPill.name())         // %22
        .arg(p.onPrimary.name())              // %23
        .arg(p.outlineSoft.name())            // %24
        .arg(p.trackColor.name());            // %25
}

void PaperTheme::applyNativeTitleBar(QWidget *window, bool dark) {
#ifdef Q_OS_WIN
    if (!window) return;
    HWND hwnd = reinterpret_cast<HWND>(window->winId());
    if (!hwnd) return;
    BOOL useDark = dark ? TRUE : FALSE;
    DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, &useDark, sizeof(useDark));
    // Match the Win11 caption bar to the MD3 canvas so the window reads as one surface.
    const Md3Palette palette = paletteFor(dark ? ThemeMode::DuskDark : ThemeMode::DawnLight);
    const COLORREF caption = RGB(palette.canvas.red(), palette.canvas.green(), palette.canvas.blue());
    DwmSetWindowAttribute(hwnd, DWMWA_CAPTION_COLOR, &caption, sizeof(caption));
#else
    Q_UNUSED(window);
    Q_UNUSED(dark);
#endif
}

}  // namespace hajimi
