#pragma once

#include <QDialog>
#include <QString>

class QLabel;

namespace hajimi {

class QrCodeWidget;

/**
 * MD3 modal that shows a scannable QR code with copy / save actions.
 * Used for pairing, VPS one-tap links and `hajimilink://sync?...` config transfer.
 */
class QrDialog : public QDialog {
    Q_OBJECT

public:
    QrDialog(const QString &windowTitle, const QString &heading, const QString &description,
             const QString &payload, QWidget *parent = nullptr);

    void setPayload(const QString &payload);
    QString payload() const { return m_payload; }

    static void showPayload(QWidget *parent, const QString &windowTitle, const QString &heading,
                            const QString &description, const QString &payload);

private:
    QrCodeWidget *m_qr = nullptr;
    QLabel *m_uriLabel = nullptr;
    QString m_payload;
};

}  // namespace hajimi
