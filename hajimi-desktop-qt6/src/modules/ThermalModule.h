#pragma once
#include "modules/IModule.h"

namespace hajimi {
class ThermalModule final : public IModule {
public:
    explicit ThermalModule(bool live = true) : m_live(live) {}
    QString id() const override { return QStringLiteral("thermal"); }
    QString title() const override { return QStringLiteral("本机管理"); }
    QString subtitle() const override { return QStringLiteral("电源与散热"); }
    bool isImplemented() const override { return true; }
    QWidget *createPanel(QWidget *parent) override;

private:
    bool m_live;
};
} // namespace hajimi
