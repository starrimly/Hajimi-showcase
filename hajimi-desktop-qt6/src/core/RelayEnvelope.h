#pragma once
#include <QByteArray>
#include <QUrl>

namespace hajimi::relay {
QUrl endpoint(const QString &text);
QByteArray seal(const QByteArray &plain, const QByteArray &pairingSecret, const QByteArray &topic);
}
