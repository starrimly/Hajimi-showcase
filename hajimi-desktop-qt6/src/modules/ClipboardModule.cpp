#include "modules/ClipboardModule.h"

#include "core/SecureSecretStore.h"

#include "ui/Md3Widgets.h"

#include <QApplication>
#include <QClipboard>
#include <QCryptographicHash>
#include <QDateTime>
#include <QFile>
#include <QFileInfo>
#include <QJsonArray>
#include <QJsonDocument>
#include <QSaveFile>
#include <QSet>
#include <algorithm>
#include <QFrame>
#include <QGuiApplication>
#include <QHBoxLayout>
#include <QLabel>
#include <QLineEdit>
#include <QButtonGroup>
#include <QDir>
#include <QSettings>
#include <QMessageBox>
#include <QPair>
#include <QPushButton>
#include <QScrollArea>
#include <QTimer>
#include <QVBoxLayout>
#include <QUuid>

namespace hajimi {

namespace {

constexpr int kHistoryLimit = 100;
constexpr int kFavoriteLimit = 20;
constexpr int kSeenIdLimit = 200;
// 20 entries of 32 KiB, allowing for JSON escaping and DPAPI base64 expansion.
constexpr qint64 kMaxFavoritesFile = 6 * 1024 * 1024;
bool readFavoritesFile(const QString &path, QByteArray &bytes) {
    QFileInfo info(path);
    if (info.isSymLink()) return false;
    if (!info.exists()) return true;
    QFile file(path);
    if (!info.isFile() || info.size() <= 0 || info.size() > kMaxFavoritesFile ||
        !file.open(QIODevice::ReadOnly)) return false;
    bytes = file.read(kMaxFavoritesFile + 1);
    return file.error() == QFileDevice::NoError && bytes.size() == info.size();
}

QByteArray fileDigest(const QByteArray &bytes) {
    return bytes.isEmpty() ? QByteArray() : QCryptographicHash::hash(bytes, QCryptographicHash::Sha256);
}

qsizetype favoriteCount(const QList<ClipboardEntry> &entries) {
    return std::count_if(entries.cbegin(), entries.cend(), [](const auto &item) { return item.favorite; });
}

constexpr int kExpirySweepMs = 10 * 1000;

QString truncatePreview(const QString &text, int maxLen = 160) {
    QString single = text;
    single.replace(QLatin1Char('\r'), QLatin1Char(' '));
    single.replace(QLatin1Char('\n'), QLatin1Char(' '));
    single = single.simplified();
    if (single.size() > maxLen) {
        single = single.left(maxLen) + QStringLiteral("…");
    }
    return single;
}

QString formatTimestamp(qint64 epochMs) {
    return QDateTime::fromMSecsSinceEpoch(epochMs).toString(QStringLiteral("HH:mm:ss"));
}

}  // namespace

ClipboardModule::ClipboardModule(AppConfig *config, LinkServer *server, QObject *parent)
    : QObject(parent), m_config(config), m_server(server) {
    m_favoritesPath = QDir(m_config->configDir()).filePath("clipboard-favorites.enc");
    m_favoritesReady = loadFavorites();
    // Even a crash while revealing a previous session must not expose saved favorites at launch.
    if (!m_history.isEmpty()) m_config->setClipboardPrivacyMask(true);
    connect(m_config, &AppConfig::clipboardSettingsChanged, this, &ClipboardModule::syncModeControls);
    // 非收藏条目到期后即使界面打开也要隐藏：低频轮询统一清理。
    m_expiryTimer = new QTimer(this);
    m_expiryTimer->setInterval(kExpirySweepMs);
    connect(m_expiryTimer, &QTimer::timeout, this, &ClipboardModule::sweepExpired);
}

bool ClipboardModule::loadFavorites() {
    if (!SecureSecretStore::isOsBacked()) return false;
    QByteArray bytes;
    if (!readFavoritesFile(m_favoritesPath, bytes)) return false;
    if (bytes.isEmpty()) return true;
    const auto cipher = QString::fromLatin1(bytes);
    if (!SecureSecretStore::isEncrypted(cipher)) return false;
    const auto doc = QJsonDocument::fromJson(SecureSecretStore::decryptString(cipher).toUtf8());
    const auto root = doc.object();
    const auto items = root.value("favorites");
    if (root.value("format").toString() != "hajimi-clipboard-v1" || !items.isArray() ||
        items.toArray().size() > kFavoriteLimit) return false;

    QList<ClipboardEntry> loaded;
    QSet<QString> ids;
    for (const auto &value : items.toArray()) {
        const auto obj = value.toObject();
        ClipboardEntry item{obj.value("id").toString(), obj.value("text").toString(),
                            obj.value("source").toString(), obj.value("ts").toInteger(), true};
        if (item.id.isEmpty() || item.id.size() > 120 || ids.contains(item.id) ||
            item.tsMs <= 0 || item.text.trimmed().isEmpty() || item.text.toUtf8().size() > 32768 ||
            (item.source != "pc" && item.source != "phone")) return false;
        ids.insert(item.id);
        loaded.append(item);
    }
    m_history = loaded;
    m_favoritesDigest = fileDigest(bytes);
    return true;
}

bool ClipboardModule::saveFavorites(const QList<ClipboardEntry> &next) {
    if (!m_favoritesReady || !SecureSecretStore::isOsBacked()) return false;
    QByteArray previous;
    if (!readFavoritesFile(m_favoritesPath, previous) || fileDigest(previous) != m_favoritesDigest)
        return false;
    QJsonArray items;
    for (const auto &item : next) {
        if (!item.favorite) continue;
        items.append(QJsonObject{{"id",item.id},{"source",item.source},{"text",item.text},{"ts",item.tsMs}});
    }
    if (items.size() > kFavoriteLimit) return false;
    const QJsonObject root{{"format","hajimi-clipboard-v1"},{"favorites",items}};
    const auto json = QString::fromUtf8(QJsonDocument(root).toJson(QJsonDocument::Compact));
    const auto cipher = SecureSecretStore::encryptString(json);
    // Never write the plaintext fallback returned on a DPAPI failure.
    if (!SecureSecretStore::isEncrypted(cipher) || SecureSecretStore::decryptString(cipher) != json)
        return false;
    const auto bytes = cipher.toLatin1();
    if (bytes.size() > kMaxFavoritesFile) return false;
    QSaveFile file(m_favoritesPath);
    file.setDirectWriteFallback(false);
    if (!file.open(QIODevice::WriteOnly) || file.write(bytes) != bytes.size() || !file.commit())
        return false;
    m_favoritesDigest = fileDigest(bytes);
    return true;
}

bool ClipboardModule::commitFavorites(const QList<ClipboardEntry> &next) {
    if (!saveFavorites(next)) {
        QMessageBox::warning(m_panel, "收藏未更改",
            "无法安全保存收藏，已保留原记录。请检查配置目录的写入权限，或重新打开应用后再试。");
        return false;
    }
    m_history = next;
    return true;
}

QWidget *ClipboardModule::createPanel(QWidget *parent) {
    auto *scroll = new QScrollArea(parent);
    scroll->setWidgetResizable(true);
    scroll->setHorizontalScrollBarPolicy(Qt::ScrollBarAlwaysOff);

    auto *container = new QWidget(scroll);
    auto *root = new QVBoxLayout(container);
    root->setContentsMargins(26, 22, 26, 26);
    root->setSpacing(16);

    // Header
    auto *headerRow = new QHBoxLayout();
    auto *headerCol = new QVBoxLayout();
    headerCol->setSpacing(3);
    headerCol->addWidget(Md3::title(QStringLiteral("安全剪贴板"), container));
    headerCol->addWidget(Md3::label(QStringLiteral("普通历史退出时清除。手动收藏的内容在本机加密保存，最多 20 条。"),
                                    QStringLiteral("muted"), container));
    headerRow->addLayout(headerCol, 1);
    m_connectionBadge = Md3::badge(QStringLiteral("未连接手机"), QStringLiteral("warn"), container);
    headerRow->addWidget(m_connectionBadge, 0, Qt::AlignTop);
    root->addLayout(headerRow);

    if (!m_favoritesReady) {
        auto *warning = Md3::label("暂时无法读取本机收藏，已保留原文件。请检查 Windows 账户和配置目录后重启应用。",
                                   "muted", container);
        warning->setWordWrap(true);
        root->addWidget(warning);
    }
    // Mode card
    auto *modeCard = Md3::card(container);
    auto *modeLayout = new QVBoxLayout(modeCard);
    modeLayout->setContentsMargins(22, 18, 22, 18);
    modeLayout->setSpacing(12);
    modeLayout->addWidget(Md3::section(QStringLiteral("同步模式"), modeCard));
    modeLayout->addWidget(Md3::label(
        QStringLiteral("自动模式会发送电脑上新复制的文本。手动模式下，点击推送才会发送。"),
        QStringLiteral("muted"), modeCard));

    auto *modeRow = new QHBoxLayout();
    modeRow->setSpacing(9);
    auto *syncModes = new QButtonGroup(modeCard);
    m_autoBtn = Md3::chip(QStringLiteral("自动双向同步"), modeCard);
    m_manualBtn = Md3::chip(QStringLiteral("仅手动推送"), modeCard);
    syncModes->addButton(m_autoBtn);
    syncModes->addButton(m_manualBtn);
    connect(m_autoBtn, &QPushButton::clicked, this, [this]() {
        m_config->setClipboardMode(ClipboardSyncMode::AutoBidirectional);
    });
    connect(m_manualBtn, &QPushButton::clicked, this, [this]() {
        m_config->setClipboardMode(ClipboardSyncMode::ManualPushOnly);
    });
    modeRow->addWidget(m_autoBtn);
    modeRow->addWidget(m_manualBtn);
    modeRow->addStretch();

    m_maskToggle = Md3::chip(QStringLiteral("隐私遮蔽"), modeCard);
    m_maskToggle->setChecked(m_config->data().clipboardPrivacyMask);
    connect(m_maskToggle, &QPushButton::toggled, this, [this](bool checked) {
        m_config->setClipboardPrivacyMask(checked);
        updatePrivacyStateLabel();
        rebuildHistoryUi();
    });
    m_lockNowBtn = Md3::tonalButton(QStringLiteral("立即锁定遮蔽"), modeCard);
    connect(m_lockNowBtn, &QPushButton::clicked, this, &ClipboardModule::lockPrivacyMaskNow);
    modeRow->addWidget(m_maskToggle);
    modeRow->addWidget(m_lockNowBtn);
    modeLayout->addLayout(modeRow);

    m_privacyStateLabel = Md3::label(QString(), QStringLiteral("caption"), modeCard);
    m_privacyStateLabel->setWordWrap(true);
    modeLayout->addWidget(m_privacyStateLabel);

    auto *actionRow = new QHBoxLayout();
    actionRow->setSpacing(9);
    m_pushBtn = Md3::filledButton(QStringLiteral("推送当前剪贴板到手机"), modeCard);
    connect(m_pushBtn, &QPushButton::clicked, this, &ClipboardModule::pushCurrentClipboard);
    auto *clearRecent = Md3::tonalButton("清除未收藏", modeCard);
    connect(clearRecent, &QPushButton::clicked, this, [this] {
        m_history.removeIf([](const ClipboardEntry &item) { return !item.favorite; });
        m_suppressedDigest.clear();
        m_expiryTimer->stop();
        rebuildHistoryUi();
    });
    auto *clearBtn = Md3::dangerButton("全部清空", modeCard);
    clearBtn->setEnabled(m_favoritesReady);
    connect(clearBtn, &QPushButton::clicked, this, [this] {
        if (favoriteCount(m_history) && QMessageBox::question(m_panel, "清空本机记录",
                "这会删除本机的全部剪贴板历史和加密收藏，无法撤销。确定清空吗？",
                QMessageBox::Yes | QMessageBox::No, QMessageBox::No) != QMessageBox::Yes) return;
        clearHistory();
    });
    actionRow->addWidget(m_pushBtn);
    actionRow->addWidget(clearRecent);
    actionRow->addWidget(clearBtn);
    actionRow->addStretch();
    modeLayout->addLayout(actionRow);

    // Expiry chips: 非收藏自动过期（0 = 不自动过期）
    auto *expiryRow = new QHBoxLayout();
    expiryRow->setSpacing(9);
    expiryRow->addWidget(Md3::label(QStringLiteral("非收藏自动过期："), QStringLiteral("caption"), modeCard));
    const QList<QPair<QString, int>> expiryOptions = {
        {QStringLiteral("不自动过期"), 0},
        {QStringLiteral("5 分钟"), 5},
        {QStringLiteral("30 分钟"), 30},
        {QStringLiteral("60 分钟"), 60},
    };
    const QString prefsFile = QDir(m_config->configDir()).filePath("window.ini");
    const int savedExpiry = QSettings(prefsFile,QSettings::IniFormat).value("clipExpiry",30).toInt();
    if (savedExpiry == 0 || savedExpiry == 5 || savedExpiry == 30 || savedExpiry == 60)
        m_expiryMinutes = savedExpiry;
    auto *expiryGroup = new QButtonGroup(modeCard);
    for (const auto &opt : expiryOptions) {
        auto *chip = Md3::chip(opt.first, modeCard);
        chip->setCheckable(true);
        chip->setChecked(m_expiryMinutes == opt.second);
        const int minutes = opt.second;
        expiryGroup->addButton(chip,minutes);
        connect(chip,&QPushButton::clicked,this,[this,minutes,prefsFile] {
            m_expiryMinutes = minutes;
            QSettings(prefsFile,QSettings::IniFormat).setValue("clipExpiry",minutes);
            sweepExpired();
        });
        expiryRow->addWidget(chip);
    }
    expiryRow->addStretch();
    modeLayout->addLayout(expiryRow);

    root->addWidget(modeCard);

    // History card
    auto *historyCard = Md3::card(container);
    auto *historyLayout = new QVBoxLayout(historyCard);
    historyLayout->setContentsMargins(22, 18, 22, 18);
    historyLayout->setSpacing(10);

    auto *historyHead = new QHBoxLayout();
    historyHead->addWidget(Md3::section(QStringLiteral("剪贴板历史（上限 100 条）"), historyCard), 1);
    m_historyCountLabel = Md3::label(QStringLiteral("共 0 条"), QStringLiteral("caption"), historyCard);
    historyHead->addWidget(m_historyCountLabel, 0, Qt::AlignTop);
    historyLayout->addLayout(historyHead);

    // 搜索框：遮蔽时禁用，避免通过搜索命中/未命中推测明文。
    m_searchEdit = new QLineEdit(historyCard);
    m_searchEdit->setPlaceholderText(QStringLiteral("搜索历史内容…"));
    m_searchEdit->setClearButtonEnabled(true);
    connect(m_searchEdit, &QLineEdit::textChanged, this, [this]() { rebuildHistoryUi(); });
    historyLayout->addWidget(m_searchEdit);

    m_historyLayout = new QVBoxLayout();
    m_historyLayout->setSpacing(7);
    historyLayout->addLayout(m_historyLayout);
    root->addWidget(historyCard);
    root->addStretch();

    scroll->setWidget(container);
    m_panel = scroll;

    syncModeControls();
    rebuildHistoryUi();

    connect(m_config, &AppConfig::privacyShieldChanged, this, [this](bool enabled) {
        if (enabled) { lockPrivacyMaskNow(); return; }
        updatePrivacyStateLabel();
        rebuildHistoryUi();
    });

    if (auto *clipboard = QApplication::clipboard()) {
        connect(clipboard, &QClipboard::dataChanged, this, [this]() {
            if (m_config->data().clipboardMode != ClipboardSyncMode::AutoBidirectional) {
                return;
            }
            auto *clipboard = QApplication::clipboard();
            if (!clipboard) return;
            const QString text = clipboard->text();
            const auto suppressed = m_suppressedDigest;
            m_suppressedDigest.clear();
            if (text.trimmed().isEmpty() || text.toUtf8().size() > 32768) return;
            if (!suppressed.isEmpty() &&
                suppressed == QCryptographicHash::hash(text.toUtf8(), QCryptographicHash::Sha256)) return;
            const QString id = QUuid::createUuid().toString(QUuid::WithoutBraces);
            rememberId(id);
            ClipboardEntry entry;
            entry.id = id;
            entry.text = text;
            entry.source = QStringLiteral("pc");
            entry.tsMs = QDateTime::currentMSecsSinceEpoch();
            appendEntry(entry, false);

            QJsonObject payload;
            payload.insert(QStringLiteral("id"), id);
            payload.insert(QStringLiteral("text"), text);
            payload.insert(QStringLiteral("source"), QStringLiteral("pc"));
            payload.insert(QStringLiteral("ts"), static_cast<double>(entry.tsMs));
            m_server->broadcastModuleEvent(QStringLiteral("clipboard"), QStringLiteral("push"), payload);
        });
    }

    return scroll;
}

void ClipboardModule::onClientCountChanged(int connectedClients) {
    if (!m_connectionBadge) return;
    if (connectedClients > 0) {
        Md3::setBadgeTone(m_connectionBadge, QStringLiteral("online"),
                          QStringLiteral("已连接 %1 台").arg(connectedClients));
    } else {
        Md3::setBadgeTone(m_connectionBadge, QStringLiteral("warn"), QStringLiteral("未连接手机"));
    }
    if (m_pushBtn) {
        m_pushBtn->setEnabled(connectedClients > 0);
    }
}

void ClipboardModule::onModuleEvent(const QString &action, const QJsonObject &payload) {
    if (action != QStringLiteral("push")) {
        return;
    }
    const QString id = payload.value(QStringLiteral("id")).toString();
    QString text = payload.value(QStringLiteral("text")).toString();
    if (text.trimmed().isEmpty() || text.toUtf8().size() > 32768 || id.size() > 120) {
        return;
    }
    if (!id.isEmpty() && !shouldAcceptId(id)) {
        return;  // duplicate / loopback
    }

    const auto source = QStringLiteral("phone");
    // Local receipt time bounds expiry even when peer clocks differ.
    const qint64 ts = QDateTime::currentMSecsSinceEpoch();
    ClipboardEntry entry;
    entry.id = id.isEmpty() ? QUuid::createUuid().toString(QUuid::WithoutBraces) : id;
    entry.text = text;
    entry.source = source;
    entry.tsMs = ts;
    rememberId(entry.id);
    appendEntry(entry, true);

    // Reflect the phone's clipboard locally without triggering an echo back.
    if (auto *clipboard = QApplication::clipboard()) {
        m_suppressedDigest = QCryptographicHash::hash(text.toUtf8(), QCryptographicHash::Sha256);
        clipboard->setText(text);
    }
}

void ClipboardModule::pushCurrentClipboard() {
    auto *clipboard = QApplication::clipboard();
    if (!clipboard) {
        return;
    }
    const QString text = clipboard->text();
    if (text.trimmed().isEmpty()) {
        QMessageBox::information(m_panel, QStringLiteral("剪贴板为空"),
                                 QStringLiteral("当前 Windows 剪贴板不包含可同步的文本内容。"));
        return;
    }
    if (text.toUtf8().size() > 32768) {
        QMessageBox::information(m_panel, "文本太长", "单次最多同步 32 KB。");
        return;
    }
    if (m_server->connectedClientCount() <= 0) {
        QMessageBox::warning(m_panel, QStringLiteral("未连接手机"),
                             QStringLiteral("请先在「设备互联」页面完成扫码配对，再推送剪贴板内容。"));
        return;
    }

    const QString id = QUuid::createUuid().toString(QUuid::WithoutBraces);
    rememberId(id);

    ClipboardEntry entry;
    entry.id = id;
    entry.text = text;
    entry.source = QStringLiteral("pc");
    entry.tsMs = QDateTime::currentMSecsSinceEpoch();
    appendEntry(entry, false);

    QJsonObject payload;
    payload.insert(QStringLiteral("id"), id);
    payload.insert(QStringLiteral("text"), text);
    payload.insert(QStringLiteral("source"), QStringLiteral("pc"));
    payload.insert(QStringLiteral("ts"), static_cast<double>(entry.tsMs));
    m_server->broadcastModuleEvent(QStringLiteral("clipboard"), QStringLiteral("push"), payload);
}

void ClipboardModule::clearHistory() {
    if (favoriteCount(m_history) && !commitFavorites({})) return;
    m_history.clear();
    m_suppressedDigest.clear();
    m_expiryTimer->stop();
    if (m_searchEdit) {
        m_searchEdit->clear();
    }
    rebuildHistoryUi();
}

bool ClipboardModule::shouldAcceptId(const QString &id) {
    if (m_seenIds.contains(id)) return false;
    return std::none_of(m_history.cbegin(), m_history.cend(),
                        [&](const auto &item) { return item.id == id; });
}

void ClipboardModule::rememberId(const QString &id) {
    if (id.isEmpty() || m_seenIds.contains(id)) {
        return;
    }
    m_seenIds.append(id);
    while (m_seenIds.size() > kSeenIdLimit) {
        m_seenIds.removeFirst();
    }
}

void ClipboardModule::appendEntry(const ClipboardEntry &entry, bool fromRemote) {
    Q_UNUSED(fromRemote);
    ClipboardEntry next = entry;
    for (qsizetype i = m_history.size(); i > 0; --i) {
        const auto &old = m_history.at(i - 1);
        if (old.source != entry.source || old.text != entry.text) continue;
        // Receiving the same text again must not change a saved favorite or write to disk.
        if (old.favorite) next = old;
        m_history.removeAt(i - 1);
    }
    m_history.prepend(next);
    applyHistoryBounds();
    sweepExpired();
    rebuildHistoryUi();
}

void ClipboardModule::applyHistoryBounds() {
    while (m_history.size() > kHistoryLimit) {
        int dropIndex = -1;
        for (int i = m_history.size() - 1; i >= 0; --i) {
            if (!m_history[i].favorite) {
                dropIndex = i;
                break;
            }
        }
        if (dropIndex < 0) {
            dropIndex = m_history.size() - 1;  // 全部是收藏时也必须收敛
        }
        m_history.removeAt(dropIndex);
    }
}

bool ClipboardModule::isExpired(const ClipboardEntry &entry) const {
    if (entry.favorite || m_expiryMinutes <= 0) {
        return false;
    }
    return QDateTime::currentMSecsSinceEpoch() - entry.tsMs >= qint64(m_expiryMinutes) * 60000;
}

void ClipboardModule::sweepExpired() {
    bool removed = false;
    for (int i = m_history.size() - 1; i >= 0; --i) {
        if (isExpired(m_history[i])) {
            m_history.removeAt(i);
            removed = true;
        }
    }
    if (m_history.isEmpty() || m_expiryMinutes == 0) m_expiryTimer->stop();
    else if (!m_expiryTimer->isActive()) m_expiryTimer->start();
    if (removed) {
        rebuildHistoryUi();
    }
}

QList<ClipboardEntry> ClipboardModule::visibleEntries() const {
    QList<ClipboardEntry> visible;
    const QString filter = m_searchEdit ? m_searchEdit->text().trimmed() : QString();
    const bool masked = m_config->data().clipboardPrivacyMask;
    for (const ClipboardEntry &entry : m_history) {
        if (isExpired(entry)) {
            continue;
        }
        // 遮蔽时绝不依据明文做匹配，防止通过命中结果推测内容。
        if (!filter.isEmpty() && !masked) {
            if (!entry.text.contains(filter, Qt::CaseInsensitive)) {
                continue;
            }
        }
        visible.append(entry);
    }
    return visible;
}

QString ClipboardModule::textForId(const QString &id) const {
    for (const ClipboardEntry &item : m_history) {
        if (item.id == id && !isExpired(item)) {
            return item.text;
        }
    }
    return QString();
}

void ClipboardModule::removeEntryById(const QString &id) {
    for (qsizetype i = 0; i < m_history.size(); ++i) {
        if (m_history.at(i).id != id) continue;
        auto next = m_history;
        next.removeAt(i);
        if (m_history.at(i).favorite) {
            if (!commitFavorites(next)) return;
        } else {
            m_history = next;
        }
        rebuildHistoryUi();
        return;
    }
}

void ClipboardModule::toggleFavoriteById(const QString &id) {
    auto next = m_history;
    for (auto &item : next) {
        if (item.id != id || isExpired(item)) continue;
        if (!item.favorite && favoriteCount(next) >= kFavoriteLimit) {
            QMessageBox::information(m_panel, "收藏已满", "最多收藏 20 条。请先取消一条收藏。");
            return;
        }
        item.favorite = !item.favorite;
        if (!commitFavorites(next)) return;
        sweepExpired();
        rebuildHistoryUi();
        return;
    }
}

void ClipboardModule::lockPrivacyMaskNow() {
    m_config->setClipboardPrivacyMask(true);
    if (m_maskToggle) {
        m_maskToggle->setChecked(true);
    }
    updatePrivacyStateLabel();
    rebuildHistoryUi();
}

void ClipboardModule::collapseSensitiveDisplays() {
    // 切页 / 最小化到托盘：立即回到遮蔽态，绝不留明文历史在屏上。
    if (!m_config->data().clipboardPrivacyMask) {
        m_config->setClipboardPrivacyMask(true);
    }
    if (m_maskToggle) {
        m_maskToggle->blockSignals(true);
        m_maskToggle->setChecked(true);
        m_maskToggle->blockSignals(false);
    }
    updatePrivacyStateLabel();
    rebuildHistoryUi();
}

void ClipboardModule::updatePrivacyStateLabel() {
    if (!m_privacyStateLabel) {
        return;
    }
    const bool masked = m_config->data().clipboardPrivacyMask;
    const bool globalShield = m_config->data().privacyShieldEnabled;
    if (masked) {
        m_privacyStateLabel->setText(
            globalShield ? QStringLiteral("隐私遮蔽已开启（默认）：历史内容全部显示为 ••••••••，切换页面或最小化时自动重新锁定。")
                         : QStringLiteral("隐私遮蔽已开启：历史内容全部显示为 ••••••••。"));
    } else {
        m_privacyStateLabel->setText(
            QStringLiteral("隐私遮蔽已关闭：当前明文可见，离开本页或最小化到托盘会立即重新开启遮蔽。"));
    }
    if (m_lockNowBtn) {
        m_lockNowBtn->setEnabled(!masked);
    }
    syncSearchAvailability();
}

void ClipboardModule::syncSearchAvailability() {
    if (!m_searchEdit) {
        return;
    }
    const bool masked = m_config->data().clipboardPrivacyMask;
    if (masked) {
        m_searchEdit->blockSignals(true);
        m_searchEdit->clear();
        m_searchEdit->blockSignals(false);
    }
    m_searchEdit->setEnabled(!masked);
    m_searchEdit->setPlaceholderText(masked
                                         ? QStringLiteral("隐私遮蔽开启时不支持搜索")
                                         : QStringLiteral("搜索历史内容…"));
}

void ClipboardModule::syncModeControls() {
    if (!m_autoBtn || !m_manualBtn) return;
    const bool autoMode = m_config->data().clipboardMode == ClipboardSyncMode::AutoBidirectional;
    m_autoBtn->setChecked(autoMode);
    m_manualBtn->setChecked(!autoMode);
    if (m_maskToggle) {
        m_maskToggle->setChecked(m_config->data().clipboardPrivacyMask);
    }
    updatePrivacyStateLabel();
}

void ClipboardModule::rebuildHistoryUi() {
    if (!m_historyLayout) return;
    while (QLayoutItem *item = m_historyLayout->takeAt(0)) {
        if (QWidget *w = item->widget()) {
            w->hide();
            w->deleteLater();
        }
        delete item;
    }
    const QList<ClipboardEntry> visible = visibleEntries();
    if (m_historyCountLabel) {
        int favoriteCount = 0;
        for (const ClipboardEntry &item : m_history) {
            if (item.favorite) ++favoriteCount;
        }
        m_historyCountLabel->setText(QStringLiteral("显示 %1 / 共 %2 条（收藏 %3）")
                                          .arg(visible.size())
                                          .arg(m_history.size())
                                          .arg(favoriteCount));
    }
    if (visible.isEmpty()) {
        auto *emptyFrame = Md3::inset();
        auto *emptyCol = new QVBoxLayout(emptyFrame);
        emptyCol->setContentsMargins(16, 14, 16, 14);
        emptyCol->setSpacing(6);
        emptyCol->addWidget(Md3::label(m_searchEdit && !m_searchEdit->text().trimmed().isEmpty() ? QStringLiteral("未找到匹配内容") : QStringLiteral("还没有同步记录"), QStringLiteral("section"),
                                       emptyFrame));
        emptyCol->addWidget(Md3::label(
            QStringLiteral("通过手机或电脑同步的文本会出现在这里。"),
            QStringLiteral("muted"), emptyFrame));
        m_historyLayout->addWidget(emptyFrame);
        return;
    }

    const bool masked = m_config->data().clipboardPrivacyMask;
    for (const ClipboardEntry &entry : visible) {
        auto *rowFrame = Md3::inset();
        auto *row = new QHBoxLayout(rowFrame);
        row->setContentsMargins(13, 9, 11, 9);
        row->setSpacing(10);

        const bool fromPc = entry.source.compare(QStringLiteral("pc"), Qt::CaseInsensitive) == 0;
        auto *sourceBadge = Md3::badge(fromPc ? QStringLiteral("PC") : QStringLiteral("手机"),
                                       fromPc ? QStringLiteral("accent") : QStringLiteral("online"), rowFrame);
        auto *textLbl = new QLabel(masked ? QStringLiteral("••••••••") : truncatePreview(entry.text), rowFrame);
        textLbl->setProperty("role", "mono");
        textLbl->setTextFormat(Qt::PlainText);
        textLbl->setSizePolicy(QSizePolicy::Ignored, QSizePolicy::Preferred);
        textLbl->setTextInteractionFlags(Qt::TextSelectableByMouse);
        textLbl->setWordWrap(false);
        auto *timeLbl = new QLabel(formatTimestamp(entry.tsMs), rowFrame);
        timeLbl->setProperty("role", "caption");

        // 回调只捕获轻量 id，点击时按 id 查找：条目删除后回调自然失效，也不复制明文副本。
        const QString id = entry.id;
        auto *favBtn = Md3::textButton(entry.favorite ? QStringLiteral("已收藏") : QStringLiteral("收藏"), rowFrame);
        favBtn->setEnabled(m_favoritesReady);
        favBtn->setToolTip(entry.favorite ? "取消收藏，按原接收时间自动过期" : "在本机加密保存，退出后仍可查看");
        connect(favBtn, &QPushButton::clicked, this, [this, id]() { toggleFavoriteById(id); });

        auto *copyBtn = Md3::textButton(QStringLiteral("复制"), rowFrame);
        connect(copyBtn, &QPushButton::clicked, this, [this, id]() {
            const QString text = textForId(id);
            if (text.isEmpty()) return;
            if (auto *clipboard = QApplication::clipboard()) {
                m_suppressedDigest = QCryptographicHash::hash(text.toUtf8(), QCryptographicHash::Sha256);
                clipboard->setText(text);
            }
        });
        auto *delBtn = Md3::textButton(QStringLiteral("删除"), rowFrame);
        connect(delBtn, &QPushButton::clicked, this, [this, id]() { removeEntryById(id); });

        row->addWidget(sourceBadge);
        row->addWidget(textLbl, 1);
        row->addWidget(timeLbl);
        row->addWidget(favBtn);
        row->addWidget(copyBtn);
        row->addWidget(delBtn);
        m_historyLayout->addWidget(rowFrame);
    }
}

}  // namespace hajimi
