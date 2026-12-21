#include "modules/ModuleRegistry.h"

#include <QDebug>
#include <QVector>

namespace hajimi {

ModuleRegistry::ModuleRegistry(QObject *parent) : QObject(parent) {}

void ModuleRegistry::registerModule(std::unique_ptr<IModule> module) {
    if (!module) return;
    m_rawList.append(module.get());
    m_owned.push_back(std::move(module));
}

IModule *ModuleRegistry::findById(const QString &id) const {
    for (IModule *m : m_rawList) {
        if (m->id() == id) return m;
    }
    return nullptr;
}

void ModuleRegistry::notifyClientCountChanged(int connectedClients) {
    for (IModule *m : m_rawList) {
        m->onClientCountChanged(connectedClients);
    }
}

void ModuleRegistry::dispatchModuleEvent(const QString &moduleId, const QString &action, const QJsonObject &payload) {
    if (IModule *target = findById(moduleId)) {
        target->onModuleEvent(action, payload);
    }
}

void ModuleRegistry::notifyModuleActivated(const QString &moduleId) {
    if (IModule *target = findById(moduleId)) {
        target->onModuleActivated();
    }
}

void ModuleRegistry::collapseSensitiveDisplays() {
    for (IModule *m : m_rawList) {
        m->collapseSensitiveDisplays();
    }
}

}  // namespace hajimi
