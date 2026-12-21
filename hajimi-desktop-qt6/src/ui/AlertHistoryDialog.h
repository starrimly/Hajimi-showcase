#pragma once

#include "core/AlertManager.h"

#include <QDialog>

class QComboBox;
class QLabel;
class QPushButton;
class QVBoxLayout;

namespace hajimi {

/**
 * 「本地告警与安全记录中心」对话框：按全部 / 错误 / 警告筛选，展示时间、来源、状态与详情，
 * 支持一键全部标为已读、清空历史，并提供「发送测试警报」用于直观检验常驻悬浮弹窗。
 */
class AlertHistoryDialog : public QDialog {
    Q_OBJECT

public:
    explicit AlertHistoryDialog(AlertManager *manager, QWidget *parent = nullptr);

    void refresh();

signals:
    void testAlertRequested();
    void acknowledgedAll();

private:
    enum class Filter { All = 0, Error = 1, Warning = 2 };

    void rebuildList();
    void updateSummary();

    AlertManager *m_manager;
    QComboBox *m_filterCombo = nullptr;
    QVBoxLayout *m_listLayout = nullptr;
    QLabel *m_summary = nullptr;
    QWidget *m_listHost = nullptr;
    Filter m_filter = Filter::All;
};

}  // namespace hajimi
