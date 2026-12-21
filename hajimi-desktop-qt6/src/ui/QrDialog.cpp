#include "ui/QrDialog.h"

#include "ui/Md3Widgets.h"
#include "ui/PaperTheme.h"
#include "ui/QrCodeWidget.h"

#include <QApplication>
#include <QClipboard>
#include <QHBoxLayout>
#include <QLabel>
#include <QPushButton>
#include <QVBoxLayout>

namespace hajimi {

QrDialog::QrDialog(const QString &windowTitle, const QString &heading, const QString &description,
                   const QString &payload, QWidget *parent)
    : QDialog(parent), m_payload(payload) {
    setWindowTitle(windowTitle);
    setModal(true);
    setWindowIcon(QIcon(QStringLiteral(":/assets/icons/hajimi_256.png")));
    setMinimumWidth(520);

    auto *layout = new QVBoxLayout(this);
    layout->setContentsMargins(26, 22, 26, 20);
    layout->setSpacing(14);

    auto *head = Md3::title(heading, this);
    head->setWordWrap(true);
    layout->addWidget(head);

    if (!description.isEmpty()) {
        auto *desc = Md3::label(description, QStringLiteral("muted"), this);
        desc->setWordWrap(true);
        layout->addWidget(desc);
    }

    auto *qrRow = new QHBoxLayout();
    qrRow->setSpacing(18);
    m_qr = new QrCodeWidget(this);
    qrRow->addWidget(m_qr, 0, Qt::AlignTop);

    auto *uriCol = new QVBoxLayout();
    uriCol->setSpacing(6);
    auto *uriCaption = Md3::label(QStringLiteral("链接内容"), QStringLiteral("caption"), this);
    m_uriLabel = new QLabel(this);
    m_uriLabel->setProperty("role", "monoMuted");
    m_uriLabel->setWordWrap(true);
    m_uriLabel->setTextInteractionFlags(Qt::TextSelectableByMouse);
    m_uriLabel->setMinimumWidth(220);
    uriCol->addWidget(uriCaption);
    uriCol->addWidget(m_uriLabel, 1);
    qrRow->addLayout(uriCol, 1);
    layout->addLayout(qrRow);

    auto *actions = new QHBoxLayout();
    actions->setSpacing(10);
    auto *copyBtn = Md3::tonalButton(QStringLiteral("复制链接"), this);
    connect(copyBtn, &QPushButton::clicked, this, [this]() {
        if (QApplication::clipboard()) {
            QApplication::clipboard()->setText(m_payload);
        }
    });
    auto *closeBtn = Md3::filledButton(QStringLiteral("完成"), this);
    connect(closeBtn, &QPushButton::clicked, this, &QDialog::accept);
    actions->addWidget(copyBtn);
    actions->addStretch();
    actions->addWidget(closeBtn);
    layout->addLayout(actions);

    setPayload(payload);
    const Md3Palette palette = PaperTheme::paletteFor(ThemeMode::System);
    m_qr->setColors(palette.onSurface, palette.surface);
}

void QrDialog::setPayload(const QString &payload) {
    m_payload = payload;
    if (m_qr) {
        m_qr->setPayloadText(payload);
    }
    if (m_uriLabel) {
        m_uriLabel->setText(payload);
    }
}

void QrDialog::showPayload(QWidget *parent, const QString &windowTitle, const QString &heading,
                           const QString &description, const QString &payload) {
    QrDialog dialog(windowTitle, heading, description, payload, parent);
    dialog.exec();
}

}  // namespace hajimi
