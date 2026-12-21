#pragma once

#include <QString>

class MaintenanceBridge;
class QWidget;

class MaintenanceTools {
public:
    static QWidget *create(const QString &page, MaintenanceBridge *bridge, QWidget *parent);
};
