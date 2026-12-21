#pragma once

#include "core/AppConfig.h"
#include "core/SyncUriBuilder.h"
#include "core/VpsProbeService.h"
#include "modules/IModule.h"

#include <QHash>
#include <QList>
#include <QString>

class QComboBox;
class QLabel;
class QLineEdit;
class QProgressBar;
class QPushButton;
class QVBoxLayout;
class QHBoxLayout;
class QTimer;

namespace hajimi {

/** 一条已监测服务的稳定行引用（名称 + 状态标签），刷新时只原地改文字。 */
struct VpsServiceRowLabels {
    QWidget *frame = nullptr;
    QLabel *name = nullptr;
    QLabel *status = nullptr;
};

/** 稳定的节点子控件引用：自动刷新时只原地 setText / setValue，绝不重建控件树。 */
struct VpsCardWidgets {
    QWidget *card = nullptr;
    QLabel *badge = nullptr;
    QLabel *status = nullptr;
    QLabel *uptime = nullptr;
    QLabel *urlLabel = nullptr;
    QLabel *cpuValue = nullptr;
    QLabel *memValue = nullptr;
    QLabel *diskValue = nullptr;
    QProgressBar *cpuBar = nullptr;
    QProgressBar *memBar = nullptr;
    QProgressBar *diskBar = nullptr;
    QWidget *detailBox = nullptr;
    QVBoxLayout *servicesLayout = nullptr;
    QWidget *customRow = nullptr;
    QHBoxLayout *customLayout = nullptr;
    QList<VpsServiceRowLabels> serviceRows;
    QList<QLabel *> customChips;
};

/**
 * "VPS 与 3DS 节点": read-only VPS probe cards (never SSH credentials, HTTPS + Bearer token only),
 * one-tap `hajimilink://vps?v=1&p=...` pairing QR per node, plus a New 3DS LL TCP liveness probe and a
 * `hajimilink://sync?v=1&m=nodes&p=...` config QR.
 *
 * 自动低耗监测：顶栏下拉框可选 15 / 30 / 60 秒或仅手动，并展示上次同步时间戳；
 * 每一轮静默刷新只就地更新延迟、CPU/内存/磁盘进度条、状态点与 custom_cards 标签。
 */
class NodesModule : public QObject, public IModule {
    Q_OBJECT

public:
    NodesModule(AppConfig *config, VpsProbeService *probe, QObject *parent = nullptr);

    QString id() const override { return QStringLiteral("nodes"); }
    QString title() const override { return QStringLiteral("设备节点"); }
    QString subtitle() const override { return QStringLiteral("只读探针与局域网节点"); }
    bool isImplemented() const override { return true; }
    QString navGroup() const override { return QStringLiteral("watch"); }

    QWidget *createPanel(QWidget *parent) override;
    void onModuleActivated() override;
    void collapseSensitiveDisplays() override;

    void probeAll();
    QString buildSyncUri() const;

    /** 供测试核验：自动刷新间隔与节点卡片数量。 */
    int autoRefreshIntervalSeconds() const;
    int nodeCardCount() const { return m_cards.size(); }

private:
    void buildNodeCards(QWidget *parent);
    void applySnapshot(const VpsNodeSnapshot &snapshot);
    void updateAutoRefreshUi();
    void updateLastSyncLabel();
    void updatePrivacyDependentTexts();
    void editNode(const VpsNodeConfig &node, bool isNew);
    void removeNode(const QString &nodeId);

    AppConfig *m_config;
    VpsProbeService *m_probe;

    QWidget *m_panel = nullptr;
    QVBoxLayout *m_nodesLayout = nullptr;
    QHash<QString, VpsCardWidgets> m_cards;

    QComboBox *m_autoCombo = nullptr;
    QLabel *m_lastSyncLabel = nullptr;
    QTimer *m_syncTickTimer = nullptr;

    QLineEdit *m_n3dsHostEdit = nullptr;
    QLineEdit *m_n3dsPortEdit = nullptr;
    QLabel *m_n3dsBadge = nullptr;
    QLabel *m_n3dsStatus = nullptr;
};

}  // namespace hajimi
