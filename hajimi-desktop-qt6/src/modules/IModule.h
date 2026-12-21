#pragma once

#include <QJsonObject>
#include <QString>
#include <QWidget>

namespace hajimi {

/**
 * Pluggable desktop feature module contract (`modules/`).
 * Phase 1 implements `LinkOverviewModule`; future modules (Clipboard Sync, Rumi Tasks/Notes,
 * KPW6 My Clippings.txt -> Notion, Desktop AI Quota, VPS/3DS Nodes) plug straight into
 * `ModuleRegistry` and communicate over the shared TLS WebSocket `module_event` bus.
 */
class IModule {
public:
    virtual ~IModule() = default;

    virtual QString id() const = 0;
    virtual QString title() const = 0;
    virtual QString subtitle() const = 0;
    virtual bool isImplemented() const = 0;
    /** 左侧导航分组：watch（中枢与哨塔）/ majula（如蜜大本营）/ legacy（冻结与拓展）。 */
    virtual QString navGroup() const { return QStringLiteral("watch"); }

    virtual QWidget *createPanel(QWidget *parent) = 0;
    virtual void onClientCountChanged(int /*connectedClients*/) {}
    virtual void onModuleEvent(const QString &/*action*/, const QJsonObject &/*payload*/) {}
    /** 切换到本模块页面时回调（VPS 页面据此做“超过 10 秒则静默补刷”）。 */
    virtual void onModuleActivated() {}
    /** 切页 / 最小化到托盘 / 切换隐私护盾时收起一切临时明文显示态。 */
    virtual void collapseSensitiveDisplays() {}
};

}  // namespace hajimi
