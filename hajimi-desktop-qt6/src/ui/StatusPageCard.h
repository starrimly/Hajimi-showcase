#pragma once

#include <QFrame>
#include <QTime>

class QLabel;
class QPushButton;
class QGridLayout;

namespace hajimi {

class StatusPage;
class StatusPageCard : public QFrame {
public:
    explicit StatusPageCard(const QString &path, QWidget *parent);
    void collapse();

protected:
    void showEvent(QShowEvent *event) override;
    void hideEvent(QHideEvent *event) override;

private:
    void refresh();
    void render(bool success);
    void editAddress();
    void setAddress(const QString &address);
    QString m_path;
    StatusPage *m_page = nullptr;
    QPushButton *m_edit;
    QTimer *m_timer;
    QLabel *m_summary;
    QLabel *m_checked;
    QPushButton *m_refresh;
    QPushButton *m_toggle;
    QWidget *m_details;
    QGridLayout *m_grid;
    QTime m_time;
};

}  // namespace hajimi
