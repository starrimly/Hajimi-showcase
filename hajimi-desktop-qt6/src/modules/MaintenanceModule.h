#pragma once

#include "modules/IModule.h"

namespace hajimi {

// Normal panels start the local bridge only when first shown. The UI capture
// harness constructs this module with live=false, without connecting to a phone.
class MaintenanceModule final : public IModule {
public:
    explicit MaintenanceModule(bool live = true) : m_live(live) {}
    QString id() const override { return QStringLiteral("maintenance"); }
    QString title() const override { return QStringLiteral("手机维护"); }
    QString subtitle() const override { return QStringLiteral("设备状态、应用体检与相册备份"); }
    bool isImplemented() const override { return true; }
    QWidget *createPanel(QWidget *parent) override;

private:
    bool m_live;
};

} // namespace hajimi
