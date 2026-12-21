#pragma once

#include "core/AppConfig.h"
#include "core/QuotaService.h"
#include "modules/IModule.h"

#include <QHash>
#include <QList>
#include <QString>

class QLabel;
class QLineEdit;
class QProgressBar;
class QPushButton;
class QTimer;
class QVBoxLayout;

namespace hajimi {

struct QuotaCardWidgets {
    QLabel *badge = nullptr;
    QLabel *balance = nullptr;
    QLabel *tier = nullptr;
    QLabel *status = nullptr;
    QLabel *spent = nullptr;
    QLabel *reset = nullptr;
    QLabel *primaryCaption = nullptr;
    QLabel *urlLabel = nullptr;
    QLabel *keyHint = nullptr;
    QWidget *windowsBox = nullptr;
    QVBoxLayout *windowsLayout = nullptr;
    QPushButton *refreshBtn = nullptr;
    QPushButton *editBtn = nullptr;
    QPushButton *revealBtn = nullptr;
    QProgressBar *primaryBar = nullptr;
};

/**
 * "AI 额度看板": real quota queries for Command Code GOAT (mandatory `User-Agent: cli`),
 * DeepSeek balance and configurable custom platforms, with capsule progress bars and
 * a `hajimilink://sync?v=1&m=quota&p=...` config export QR.
 */
class QuotaBoardModule : public QObject, public IModule {
    Q_OBJECT

public:
    QuotaBoardModule(AppConfig *config, QuotaService *service, QObject *parent = nullptr);

    QString id() const override { return QStringLiteral("quota"); }
    QString title() const override { return QStringLiteral("AI 额度看板"); }
    QString subtitle() const override { return QStringLiteral("多平台额度与重置倒计时"); }
    bool isImplemented() const override { return true; }
    QString navGroup() const override { return QStringLiteral("watch"); }

    QWidget *createPanel(QWidget *parent) override;
    void collapseSensitiveDisplays() override;

    void refreshAll();
    QString buildSyncUri() const;

    /** 供测试使用：当前是否处于「余额 / 消耗数字遮蔽」状态。 */
    bool isBalanceMasked() const;

private:
    void buildPlatformCards(QWidget *parent, QVBoxLayout *root);
    void editPlatform(const QString &platformId);
    void applySnapshot(const QuotaSnapshot &snapshot);
    void restartAutoTimer();
    void applyPrivacyRendering(const QuotaSnapshot &snapshot);
    void updateMaskToggleLabel();

    AppConfig *m_config;
    QuotaService *m_service;

    QWidget *m_panel = nullptr;
    QVBoxLayout *m_cardsLayout = nullptr;
    QHash<QString, QuotaCardWidgets> m_cards;
    QHash<QString, QuotaSnapshot> m_lastSnapshots;
    QHash<QString, bool> m_balanceRevealed;
    QTimer *m_autoTimer = nullptr;
    QLabel *m_lastRefreshLabel = nullptr;
    QPushButton *m_maskToggle = nullptr;
    QTimer *m_revealTimer = nullptr;
    bool m_globalReveal = false;
};

}  // namespace hajimi
