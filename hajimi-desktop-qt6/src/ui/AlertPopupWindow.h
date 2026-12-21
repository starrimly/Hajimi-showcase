#pragma once

#include "core/AlertManager.h"
#include "ui/PaperTheme.h"

#include <QList>
#include <functional>
#include <QWidget>

class QLabel;
class QPushButton;

namespace hajimi {

/**
 * 显眼常驻置顶的 MD3 悬浮告警卡片。
 *
 * - 无边框、圆角自绘、带柔和阴影，固定在主屏右下角工作区上方；
 * - 左侧 6px 珊瑚红（错误）/ 琥珀（警告）强调条；
 * - 常驻不自动消失，只有用户点击「已知晓 / 关闭」才把该条记录置 active=false、acknowledged=true 并落盘；
 * - 支持 1 / N 未读计数切换，可一键跳转到本地告警记录中心。
 */
class AlertPopupWindow : public QWidget {
    Q_OBJECT

public:
    explicit AlertPopupWindow(AlertManager *manager, QWidget *parent = nullptr);
    ~AlertPopupWindow() override = default;

    /** 弹出指定告警（默认取最新未关闭的一条）。 */
    void present(const QString &alertId = QString());
    void dismissCurrent();
    std::function<bool(const AlertRecord &)> shouldDisplay;
    std::function<bool()> shieldEnabled;
    void refreshFromManager();

    QString currentAlertId() const { return m_currentId; }

signals:
    void showHistoryRequested();
    void acknowledged(const QString &alertId);

protected:
    void paintEvent(QPaintEvent *event) override;
    void showEvent(QShowEvent *event) override;
    void mousePressEvent(QMouseEvent *event) override;
    void mouseMoveEvent(QMouseEvent *event) override;
    void mouseReleaseEvent(QMouseEvent *event) override;

private:
    void buildUi();
    void applyRecord(const AlertRecord &record);
    void repositionToCorner();

    AlertManager *m_manager;
    Md3Palette m_palette;

    QString m_currentId;
    bool m_dragging = false;
    QPoint m_dragOffset;

    QWidget *m_accent = nullptr;
    QLabel *m_badge = nullptr;
    QLabel *m_counter = nullptr;
    QLabel *m_title = nullptr;
    QLabel *m_message = nullptr;
    QLabel *m_meta = nullptr;
    QPushButton *m_historyBtn = nullptr;
    QPushButton *m_ackBtn = nullptr;
    QPushButton *m_closeBtn = nullptr;
};

}  // namespace hajimi
