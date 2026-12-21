#pragma once

#include "modules/IModule.h"

#include <QList>
#include <QObject>
#include <memory>

namespace hajimi {

class ModuleRegistry : public QObject {
    Q_OBJECT

public:
    explicit ModuleRegistry(QObject *parent = nullptr);

    void registerModule(std::unique_ptr<IModule> module);
    const QList<IModule *> &modules() const { return m_rawList; }
    IModule *findById(const QString &id) const;

    void notifyClientCountChanged(int connectedClients);
    void dispatchModuleEvent(const QString &moduleId, const QString &action, const QJsonObject &payload);
    /** 通知目标模块已切入前台（VPS 页面会做超过 10 秒的静默补刷）。 */
    void notifyModuleActivated(const QString &moduleId);
    /** 收起全部模块的临时明文显示态（切页 / 最小化 / 切换隐私护盾）。 */
    void collapseSensitiveDisplays();

private:
    std::vector<std::unique_ptr<IModule>> m_owned;
    QList<IModule *> m_rawList;
};

}  // namespace hajimi
