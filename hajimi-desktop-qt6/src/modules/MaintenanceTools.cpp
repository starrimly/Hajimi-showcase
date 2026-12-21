#include "modules/MaintenanceTools.h"

#include "core/MaintenanceBridge.h"
#include "ui/Md3Widgets.h"

#include <QCheckBox>
#include <QComboBox>
#include <QDesktopServices>
#include <QDialog>
#include <QDir>
#include <QFileDialog>
#include <QFileInfo>
#include <QHeaderView>
#include <QHideEvent>
#include <QHostAddress>
#include <QJsonArray>
#include <QJsonObject>
#include <QLabel>
#include <QLineEdit>
#include <QLocale>
#include <QMessageBox>
#include <QPixmap>
#include <QPlainTextEdit>
#include <QPointer>
#include <QPushButton>
#include <QRegularExpressionValidator>
#include <QScrollArea>
#include <QSignalBlocker>
#include <QTableWidget>
#include <QUrl>
#include <QVBoxLayout>

namespace {
namespace ui = hajimi::Md3;
using Object = QJsonObject;
using Array = QJsonArray;
using Value = QJsonValue;

const QString missing = QStringLiteral("—");

QString text(const Value &v) {
    if (v.isString()) return v.toString();
    if (v.isDouble()) return QString::number(v.toDouble(), 'g', 14);
    if (v.isBool()) return v.toBool() ? "1" : "0";
    return missing;
}

QString countOf(const Value &v) {
    return v.isDouble() ? QLocale(QLocale::Chinese).toString(v.toInteger()) : missing;
}

QString sizeOf(const Value &v) {
    if (!v.isDouble() || v.toDouble() < 0) return missing;
    double n = v.toDouble();
    const QStringList units{"B", "KiB", "MiB", "GiB", "TiB"};
    int i = 0;
    while (n >= 1024.0 && i < units.size() - 1) { n /= 1024.0; ++i; }
    return QString::number(n, 'f', i == 0 ? 0 : (i >= 3 ? 2 : 1)) + " " + units.at(i);
}

QString displayField(const QString &key, const Value &v) {
    const auto raw = text(v);
    if (raw == missing) return raw;
    if (key == "screen_off_timeout") {
        const double seconds = raw.toDouble() / 1000.0;
        if (seconds < 0) return raw;
        return seconds < 60 ? QString::number(seconds) + " 秒" : QString::number(seconds / 60) + " 分钟";
    }
    if (key == "peak_refresh_rate") return QString::number(raw.toDouble()) + " Hz";
    if (key.endsWith("_scale")) return QString::number(raw.toDouble()) + "×";
    return raw == "1" ? QStringLiteral("开启") : raw == "0" ? QStringLiteral("关闭") : raw;
}

QLabel *note(const QString &s = {}) {
    auto *w = ui::label(s, "muted");
    w->setTextFormat(Qt::PlainText);
    auto policy = w->sizePolicy();
    policy.setHorizontalPolicy(QSizePolicy::Ignored);
    policy.setHeightForWidth(true);
    w->setSizePolicy(policy);
    return w;
}

QHBoxLayout *row(QVBoxLayout *box) {
    auto *line = new QHBoxLayout;
    line->setSpacing(8);
    box->addLayout(line);
    return line;
}

QTableWidget *table(QVBoxLayout *box, const QString &description, int height = 260) {
    auto *view = new QTableWidget;
    view->setAccessibleName(description);
    view->setShowGrid(false);
    view->setSelectionMode(QAbstractItemView::SingleSelection);
    view->setSelectionBehavior(QAbstractItemView::SelectRows);
    view->setEditTriggers(QAbstractItemView::NoEditTriggers);
    view->setWordWrap(false);
    view->setTextElideMode(Qt::ElideMiddle);
    view->verticalHeader()->hide();
    view->verticalHeader()->setDefaultSectionSize(37);
    view->horizontalHeader()->setHighlightSections(false);
    view->horizontalHeader()->setDefaultAlignment(Qt::AlignLeft | Qt::AlignVCenter);
    view->horizontalHeader()->setMinimumSectionSize(76);
    view->setFixedHeight(height);
    box->addWidget(view);
    return view;
}

void populate(QTableWidget *view, const QStringList &titles, const QList<QStringList> &rows,
              int flexible = 1) {
    view->setUpdatesEnabled(false);
    view->clearContents();
    view->setColumnCount(titles.size());
    view->setHorizontalHeaderLabels(titles);
    view->setRowCount(rows.size());
    for (int i = 0; i < rows.size(); ++i) {
        for (int j = 0; j < titles.size(); ++j) {
            const auto value = rows[i].value(j, missing);
            auto *cell = new QTableWidgetItem(value);
            cell->setToolTip(value.toHtmlEscaped());
            view->setItem(i, j, cell);
        }
    }
    for (int j = 0; j < titles.size(); ++j) {
        view->horizontalHeader()->setSectionResizeMode(j, j < flexible
            ? QHeaderView::Stretch : QHeaderView::ResizeToContents);
    }
    view->setVisible(!rows.isEmpty());
    view->setUpdatesEnabled(true);
}

bool confirm(QWidget *parent, const QString &title, const QString &summary, const QString &action,
             const QStringList &changes = {}) {
    QDialog dialog(parent);
    dialog.setWindowTitle(title);
    dialog.setMinimumWidth(430);
    auto *body = new QVBoxLayout(&dialog);
    body->setContentsMargins(20, 20, 20, 20);
    body->setSpacing(14);
    body->addWidget(ui::section(title));
    auto *explain = note(summary);
    explain->setMinimumWidth(370);
    body->addWidget(explain);
    if (!changes.isEmpty()) {
        auto *detail = new QPlainTextEdit;
        detail->setReadOnly(true);
        detail->setPlainText(changes.join('\n'));
        detail->setFixedHeight(qBound(70, 40 + 26 * int(changes.size()), 254));
        body->addWidget(detail);
    }
    auto *footer = row(body);
    footer->addStretch();
    auto *cancel = ui::button("取消");
    auto *ok = ui::filledButton(action);
    ok->setAutoDefault(false);
    cancel->setDefault(true);
    footer->addWidget(cancel);
    footer->addWidget(ok);
    QObject::connect(cancel, &QPushButton::clicked, &dialog, &QDialog::reject);
    QObject::connect(ok, &QPushButton::clicked, &dialog, &QDialog::accept);
    return dialog.exec() == QDialog::Accepted;
}

// Build each page once. Polling must not reset the user's input or selection.
class Sheet : public QScrollArea {
protected:
    QPointer<MaintenanceBridge> bridge;
    Object state;
    QVBoxLayout *layout;
    bool ready = false;
    bool idle = false;
    explicit Sheet(MaintenanceBridge *service, QWidget *parent)
        : QScrollArea(parent), bridge(service) {
        setWidgetResizable(true);
        setFrameShape(QFrame::NoFrame);
        setHorizontalScrollBarPolicy(Qt::ScrollBarAlwaysOff);
        auto *inner = new QWidget;
        layout = new QVBoxLayout(inner);
        layout->setContentsMargins(0, 4, 0, 16);
        layout->setSpacing(12);
        setWidget(inner);
    }

    QVBoxLayout *card(const QString &title, QWidget *extra = nullptr) {
        auto *panel = ui::card();
        auto *body = new QVBoxLayout(panel);
        body->setContentsMargins(16, 16, 16, 16);
        body->setSpacing(10);
        auto *head = row(body);
        head->addWidget(ui::section(title), 1);
        if (extra) head->addWidget(extra);
        layout->addWidget(panel);
        return body;
    }

    virtual void refresh() = 0;

    void initialize() {
        layout->addStretch(1);
        auto update = [this](const Object &next) {
            state = next;
            auto task = state.value("busy");
            idle = bridge && !task.toBool() && task.toString().isEmpty();
            ready = idle && state.value("online").toBool();
            refresh();
        };
        if (bridge)
            connect(bridge, &MaintenanceBridge::stateChanged, this, update);
        update(bridge ? bridge->state() : Object{});
    }

    void run(const QString &action, const Object &params = {}) {
        if (!bridge || !idle || (!ready && action != "pair" && action != "connect")) {
            QMessageBox::information(this, "操作未执行", "请等待任务结束，并检查设备连接。");
            return;
        }
        bridge->request(action, params);
    }
};

class MediaPage final : public Sheet {
    Object media;
    QLabel *metrics[4]{};
    QLabel *scanTime, *detail, *warnings, *total, *space;
    QComboBox *category, *days;
    QLineEdit *filter;
    QTableWidget *records;
    QCheckBox *fix;
    QPushButton *scan, *backup, *folder;
    bool populated = false;

    QString mediaFolder() const {
        const auto home = state.value("directory").toString();
        return QDir::isAbsolutePath(home) ? QDir(home).absoluteFilePath("media") : QString{};
    }

    void listFiles() {
        const int i = category->currentIndex();
        const auto key = QStringList{"albums","duplicates","large","issues"}.value(i);
        const auto items = media.value(key).toArray();
        const auto query = filter->text().trimmed();
        const QList<QStringList> headers{
            {"相册", "数量", "占用"}, {"文件", "相册", "份数", "多余占用"},
            {"文件", "相册", "占用"}, {"文件", "相册", "核对原因"}
        };
        QList<QStringList> rows;
        for (const auto &entry : items) {
            const auto obj = entry.toObject();
            const auto name = text(obj.value("name"));
            const auto album = text(obj.value("album"));
            if (!query.isEmpty() && !(album + "/" + name).contains(query, Qt::CaseInsensitive)) continue;
            const auto bytes = obj.value("bytes");
            if (i == 0) rows.append(QStringList{name, countOf(obj.value("count")), sizeOf(bytes)});
            if (i == 1) {
                auto copies = obj.value("copies");
                rows.append(QStringList{name, album, countOf(copies),
                    sizeOf(bytes.toDouble() * qMax(0, copies.toInt() - 1))});
            }
            if (i == 2) rows.append(QStringList{name, album, sizeOf(bytes)});
            if (i == 3) rows.append(QStringList{name, album, text(obj.value("reason"))});
        }
        populate(records, headers.at(i), rows, i == 0 ? 1 : i == 3 ? 3 : 2);
        records->scrollToTop();
        const QStringList notes{
            "统计可见媒体文件。", "同体积且 SHA-256 一致，每组保留一份计算。最多显示 50 组。",
            "按体积降序，最多显示 25 项。", "修改时间可以与拍摄时间不同。最多显示 25 项。"
        };
        total->setText(media.isEmpty() ? QStringLiteral("还没有扫描结果。")
            : QString("显示 %1 / %2 项　%3").arg(rows.size()).arg(items.size()).arg(notes.at(i)));
    }

    void refresh() override {
        scan->setEnabled(ready);
        backup->setEnabled(ready);
        folder->setEnabled(!mediaFolder().isEmpty() && QFileInfo(mediaFolder()).isDir());
        auto next = state.value("media").toObject();
        if (populated && next == media) return;
        media = next;
        populated = true;
        const QStringList keys{"count","photos","duplicate_files","time_issues"};
        for (int i = 0; i < 4; ++i)
            metrics[i]->setText(countOf(media.value(keys.at(i))));
        scanTime->setText(media.isEmpty() ? "连接后可只读扫描手机的公开媒体。" :
            QString("上次扫描 %1　·　媒体 %2　·　照片 %3　·　视频 %4 个　·　音频 %5 个")
            .arg(text(media.value("scanned_at")), sizeOf(media.value("bytes")),
                 sizeOf(media.value("photo_bytes")), countOf(media.value("videos")), countOf(media.value("audio"))));
        detail->setText(QString("回收站 %1　·　%2 组重复文件，多余副本占 %3　·　同名 %4 组\n"
                "同体积文件 SHA-256 校验 %5 / %6　·　范围内安装包 %7 个，共 %8")
            .arg(sizeOf(media.value("trash_bytes")), countOf(media.value("duplicate_groups")),
                 sizeOf(media.value("duplicate_bytes")), countOf(media.value("conflicts")),
                 countOf(media.value("hashed")), countOf(media.value("hash_candidates")),
                 countOf(media.value("apk_count")), sizeOf(media.value("apk_bytes"))));
        QStringList messages;
        for (const auto &v : media.value("warnings").toArray()) messages.append(v.toString());
        warnings->setText(messages.join('\n'));
        warnings->setVisible(!messages.isEmpty());
        space->setText("扫描时电脑可用空间 " + sizeOf(media.value("pc_free_bytes")) +
                       "。备份前会再次核对空间。");
        days->setItemText(0, "近 7 天 · " + sizeOf(media.value("recent7_bytes")));
        days->setItemText(1, "近 30 天 · " + sizeOf(media.value("recent30_bytes")));
        days->setItemText(3, "全部照片 · " + sizeOf(media.value("photo_bytes")));
        listFiles();
    }

public:
    MediaPage(MaintenanceBridge *service, QWidget *parent) : Sheet(service,parent) {
        scan = ui::filledButton("扫描媒体");
        auto *info = card("手机媒体", scan);
        info->addWidget(scanTime = note());
        auto *summary = row(info);
        const QStringList captions{"公开媒体","照片","多余副本","时间疑点"};
        for (int i = 0; i < 4; ++i) {
            auto *tile = ui::inset();
            auto *stack = new QVBoxLayout(tile);
            stack->setContentsMargins(12,10,12,10);
            stack->setSpacing(4);
            stack->addWidget(ui::label(captions.at(i),"caption"));
            stack->addWidget(metrics[i] = ui::metric(missing));
            summary->addWidget(tile,1);
        }
        info->addWidget(detail = note());
        info->addWidget(note("仅扫描 DCIM、Pictures、Movies 与 Music，跳过隐藏目录。"
                             "扫描不会上传或移动文件。清空回收站前请在手机上核对「最近删除」。"));
        info->addWidget(warnings = note());
        connect(scan, &QPushButton::clicked, this, [this] { run("media"); });

        auto *files = card("文件明细");
        auto *tools = row(files);
        category = new QComboBox;
        category->addItems({"相册占用","重复文件","大文件","时间疑点"});
        category->setAccessibleName("媒体分类");
        tools->addWidget(category);
        filter = new QLineEdit;
        filter->setPlaceholderText("在本组结果中搜索文件名或相册");
        filter->setClearButtonEnabled(true);
        tools->addWidget(filter,1);
        records = table(files,"媒体明细",272);
        files->addWidget(total = note());
        connect(category, &QComboBox::currentIndexChanged, this, [this] { listFiles(); });
        connect(filter, &QLineEdit::textChanged, this, [this] { listFiles(); });

        auto *copy = card("照片增量备份",folder = ui::textButton("打开媒体目录"));
        connect(folder,&QPushButton::clicked,this,[this] {
            const auto path = mediaFolder();
            if (path.isEmpty() || !QFileInfo(path).isDir() ||
                !QDesktopServices::openUrl(QUrl::fromLocalFile(path)))
                QMessageBox::information(this,"无法打开目录","请先完成媒体扫描或备份。");
        });
        copy->addWidget(note("仅在确认后从手机复制照片到本机，按年、月和相册归档。"
                             "选取范围依据文件修改时间，跳过视频和已备份的未变化文件。"));
        copy->addWidget(space = note());
        auto *opts = row(copy);
        days = new QComboBox;
        days->setAccessibleName("备份日期范围");
        for (int day : {7,30,90,0}) days->addItem(QString("近 %1 天").arg(day),day);
        days->setCurrentIndex(1);
        opts->addWidget(days,1);
        opts->addWidget(backup = ui::tonalButton("备份照片…"));
        copy->addWidget(fix = new QCheckBox("依据明确的文件名时间调整电脑副本的修改时间"));
        connect(backup,&QPushButton::clicked,this,[this] {
            const auto range = days->currentData().toInt();
            const bool correct = fix->isChecked();
            const auto msg = days->currentText() + "\n照片将写入本机 Hajimi 维护目录下的 media/backup，保持手机原件不变。\n"
                + (correct ? "按文件名调整可识别副本的修改时间。" : "保留照片原有的修改时间。");
            const auto target = QDir::toNativeSeparators(mediaFolder() + "/backup");
            if (confirm(this,"备份照片",msg,"开始备份",{target}))
                run("backup",{{"days",range},{"fix",correct}});
        });
        initialize();
    }
};

class SettingsPage final : public Sheet {
    Object config, values, names;
    Array history;
    QStringList fields;
    QComboBox *group, *snapshots;
    QTableWidget *switches, *comparison;
    QPushButton *snapshot, *toggle, *restore, *quiet;
    QLabel *summary, *hint, *recordHint;
    QList<QPair<QString, QPushButton *>> presets;
    bool populated = false;

    QString label(const QString &key) const { return names.value(key).toString(key); }
    Object selectedBackup() const {
        const auto i = snapshots->currentIndex();
        return i>=0 && i<history.size() ? history.at(i).toObject() : Object{};
    }

    void adjust(const QString &mode, Object args = {}) {
        const auto before = values;
        const auto profiles = config.value("profiles").toObject();
        auto target = profiles.value(mode).toObject();
        auto title = config.value("labels").toObject().value(mode).toString("调整设置");
        QString info = "操作前会保存原值。设置由 ColorOS 执行，完成后将回读核对。";
        QString verb = "确认调整";
        if (mode == "snapshot") {
            title = "备份当前设置";
            info = "在电脑保存本机可读取的受管字段和组件状态，不含照片、聊天记录和应用数据。";
            verb = "保存备份";
        } else if (mode == "toggle") {
            const QString key = args.value("key").toString();
            title = "调整" + label(key);
            target.insert(key, args.value("value"));
            if (config.value("packs").toObject().contains(key))
                info.prepend("改变组件状态可能影响对应的系统入口。\n");
        } else if (mode == "restore") {
            const auto entry = selectedBackup();
            const auto plan = entry.value("plan").toObject();
            const auto saved = entry.value("before").toObject();
            const auto keys = plan.isEmpty() ? saved.keys() : plan.keys();
            for (const auto &key : keys)
                if (saved.contains(key)) target.insert(key,saved.value(key));
            title = "恢复" + entry.value("kind").toString();
            verb = "确认恢复";
            info = QString("将恢复 %1 的%2，覆盖选定项目当前的值。\n")
                .arg(entry.value("time").toString().replace('T',' '), plan.isEmpty() ? "完整设置备份" : "变更前设置") + info;
        } else if (mode == "speed") {
            info.prepend("高性能模式可能增加耗电和机身温度。\n");
        }

        QStringList changes, unavailable;
        for (auto it = target.constBegin(); it != target.constEnd(); ++it) {
            const auto &key = it.key();
            if (!before.contains(key)) {
                unavailable.append(label(key));
            } else if (before.value(key) != it.value()) {
                changes.append(QString("%1　%2 → %3").arg(label(key),
                    displayField(key,before.value(key)), displayField(key,it.value())));
            }
        }
        if (!unavailable.isEmpty()) {
            const auto msg = "本机未读取到 " + unavailable.join("、") + "。";
            if (mode != "quiet") {
                QMessageBox::information(this,title,msg+"请重新体检后再试。");
                return;
            }
            info += "\n" + msg + "此次跳过。";
        }
        if (mode != "snapshot" && changes.isEmpty()) {
            QMessageBox::information(this,title,"当前记录中没有需要变更的项目。");
            return;
        }
        if (!confirm(this,title,info,verb,changes)) return;
        if (values != before) {
            QMessageBox::information(this,title,"确认期间设备状态有变化，请重新核对。");
            return;
        }
        args.insert("mode",mode);
        run("settings",args);
    }

    void enableToggle() {
        const auto key = fields.value(switches->currentRow());
        const auto value = values.value(key).toString();
        const bool available = !key.isEmpty() && (value == "0" || value == "1");
        const bool pack = group->currentIndex()==1;
        toggle->setVisible(group->currentIndex() != 2);
        toggle->setEnabled(ready && available);
        toggle->setText(!available ? "选择可用项目" :
            (pack ? (value=="1" ? "停用所选组件…" : "启用所选组件…")
                  : (value=="1" ? "关闭所选项目…" : "开启所选项目…")));
    }

    void listFields() {
        const QString previous = fields.value(switches->currentRow());
        fields.clear();
        QStringList targets;
        for (const auto &key : config.value("targets").toArray()) targets.append(key.toString());
        const auto packs = config.value("packs").toObject();
        const int category = group->currentIndex();
        if (category == 0) {
            fields = targets;
            hint->setText("选择一行可单独调整。个别推荐字段可能会被系统或应用重新写入。");
        } else if (category == 1) {
            fields = packs.keys();
            hint->setText("仅能调整下列受管组件，停用可能导致对应入口暂时不可用。");
        } else {
            for (const auto &key : names.keys())
                if (!targets.contains(key) && !packs.contains(key)) fields.append(key);
            hint->setText("这里显示读取到的实际状态。缺失的字段以横线标记。");
        }
        quiet->setVisible(category==0);
        QList<QStringList> rows;
        for (const auto &key : fields)
            rows.append(QStringList{label(key),key,displayField(key,values.value(key))});
        {
            const QSignalBlocker block(switches);
            populate(switches, {"项目",category == 1 ? "组件包名" : "系统字段","当前值"}, rows, 2);
            const int selected = fields.indexOf(previous);
            if (!fields.isEmpty()) switches->selectRow(selected<0 ? 0 : selected);
        }
        enableToggle();
    }

    void compare() {
        const auto entry = selectedBackup();
        if (entry.isEmpty()) {
            recordHint->setText("还没有备份。可先保存当前设置，之后按记录核对与恢复。");
            comparison->hide();
            restore->setEnabled(false);
            return;
        }
        const auto plan = entry.value("plan").toObject();
        const auto before = entry.value("before").toObject();
        const auto after = entry.value("after").toObject();
        const bool manual = entry.value("kind").toString() == "手动备份";
        const auto keys = plan.isEmpty() ? before.keys() : plan.keys();
        QList<QStringList> rows;
        for (const auto &key : keys) {
            rows.append(QStringList{label(key),displayField(key,before.value(key)),
                        displayField(key,after.value(key)),displayField(key,values.value(key))});
        }
        populate(comparison,{"项目","原值","回读值","当前值"},rows);
        const bool compatible = !ready || state.value("build").toString().isEmpty()
            || entry.value("build") == state.value("build");
        QString explain = manual ? "手动备份可恢复当时受管范围内的设置与组件。" :
            plan.isEmpty() ? "本次未变更任何字段，无需恢复。" :
            "仅恢复本次计划修改的字段。回读值显示操作后的实测结果。";
        if (!compatible) explain += "系统版本已变更，无法恢复。";
        recordHint->setText(explain);
        restore->setEnabled(ready && compatible && !before.isEmpty() && (!plan.isEmpty() || manual));
    }

    void refresh() override {
        const auto nextConfig = state.value("config").toObject();
        const auto nextValues = state.value("vals").toObject();
        const auto nextHistory = state.value("history").toArray();
        const bool changed = !populated || values != nextValues || config != nextConfig;
        const bool historyChanged = !populated || history != nextHistory;
        if (changed) {
            config = nextConfig;
            values = nextValues;
            names = config.value("keys").toObject();
            const auto value = [this](const QString &key) { return displayField(key,values.value(key)); };
            summary->setText(QString("刷新率上限 %1　·　自动息屏 %2　·　高性能模式 %3")
                .arg(value("peak_refresh_rate"),value("screen_off_timeout"),value("high_performance_mode_on")));
            listFields();
        }
        if (historyChanged) {
            const auto previous = snapshots->currentData().toString();
            const bool newest = snapshots->currentIndex()<=0;
            history = nextHistory;
            QSignalBlocker block(snapshots);
            snapshots->clear();
            for (const auto &record : history) {
                const auto h = record.toObject();
                snapshots->addItem(QString("%1　%2　·　%3").arg(
                    h.value("time").toString().replace('T',' '),
                    h.value("kind").toString(),h.value("status").toString()),h.value("id").toString());
            }
            const int selected = snapshots->findData(previous);
            if (!newest && selected>=0) snapshots->setCurrentIndex(selected);
            snapshots->setVisible(!history.isEmpty());
        }
        populated = true;
        snapshot->setEnabled(ready);
        for (const auto &preset : presets) {
            auto plan = config.value("profiles").toObject().value(preset.first).toObject();
            preset.second->setEnabled(ready && !plan.isEmpty());
        }
        enableToggle();
        const bool allow = ready && !history.isEmpty();
        if (changed || historyChanged || lastAllow != allow || build != state.value("build").toString()) {
            compare();
            lastAllow = allow;
            build = state.value("build").toString();
        }
    }

    bool lastAllow = false;
    QString build;

    QPushButton *preset(const QString &mode,const QString &caption) {
        auto *b = ui::tonalButton(caption);
        presets.append(qMakePair(mode,b));
        connect(b,&QPushButton::clicked,this,[this,mode] {adjust(mode);});
        return b;
    }

public:
    SettingsPage(MaintenanceBridge *service, QWidget *parent) : Sheet(service,parent) {
        snapshot = ui::filledButton("备份当前设置…");
        auto *top = card("运行方案", snapshot);
        top->addWidget(summary = note());
        auto *schemes = row(top);
        schemes->addWidget(preset("save","续航 · 60 Hz"));
        schemes->addWidget(preset("balance","均衡 · 120 Hz"));
        schemes->addWidget(preset("speed","性能 · 120 Hz"));
        auto *animation = row(top);
        animation->addWidget(ui::label("三项动画倍率","caption"),1);
        animation->addWidget(preset("motion50","0.5×"));
        animation->addWidget(preset("motion75","0.75×"));
        animation->addWidget(preset("motion100","1×"));
        top->addWidget(note("每次变更都先备份并显示待调整的值。实际效果取决于 ColorOS。方案不会调整消息和配件权限。"));
        connect(snapshot,&QPushButton::clicked,this,[this] { adjust("snapshot"); });

        auto *control = card("系统项目");
        auto *tabs = row(control);
        group = new QComboBox;
        group->setAccessibleName("系统项目分类");
        group->addItems({"推荐与上报","系统组件","隐私与体验"});
        tabs->addWidget(group,1);
        tabs->addWidget(quiet = preset("quiet","一键减少推荐与上报…"));
        control->addWidget(hint = note());
        switches = table(control,"系统项目",270);
        toggle = ui::tonalButton("调整所选项目…");
        control->addWidget(toggle,0,Qt::AlignRight);
        connect(group,&QComboBox::currentIndexChanged,this,[this] { listFields(); });
        connect(switches,&QTableWidget::itemSelectionChanged,this,[this] {enableToggle();});
        connect(switches,&QTableWidget::currentCellChanged,this,[this] {enableToggle();});
        connect(toggle,&QPushButton::clicked,this,[this] {
            const auto key=fields.value(switches->currentRow());
            if (key.isEmpty() || group->currentIndex()==2) return;
            const auto desired = values.value(key).toString() == "1" ? "0" : "1";
            adjust("toggle",{{"key",key},{"value",QString::fromLatin1(desired)}});
        });

        restore=ui::tonalButton("恢复此记录…");
        auto *logs = card("备份与变更记录",restore);
        snapshots = new QComboBox;
        snapshots->setSizeAdjustPolicy(QComboBox::AdjustToMinimumContentsLengthWithIcon);
        snapshots->setMinimumContentsLength(16);
        snapshots->setAccessibleName("选择设置备份");
        logs->addWidget(snapshots);
        logs->addWidget(recordHint = note());
        comparison = table(logs,"变更记录",221);
        connect(snapshots,&QComboBox::currentIndexChanged,this,[this] { compare(); });
        connect(restore,&QPushButton::clicked,this,[this] {
            adjust("restore",{{"id",selectedBackup().value("id")}});
        });
        initialize();
    }
};

class LinkPage final : public Sheet {
    QLineEdit *address, *endpoint, *pin = nullptr;
    QPushButton *pair, *wireless, *mirror, *send, *wall;
    QLabel *watchNote, *budsNote, *mateNote, *usbNote, *preview;
    QList<QPair<QString,QPushButton *>> launches;
    QString lastWallpaper;

    QLabel *actionRow(QVBoxLayout *body, const QString &title, const QString &button,
                      const QString &app) {
        auto *line = row(body);
        auto *left = new QVBoxLayout;
        left->setSpacing(4);
        left->addWidget(ui::section(title));
        auto *desc = note();
        left->addWidget(desc);
        line->addLayout(left,1);
        auto *launch = ui::tonalButton(button);
        line->addWidget(launch);
        launches.append(qMakePair(app, launch));
        connect(launch,&QPushButton::clicked,this,[this,app] {run("open",{{"app",app}});});
        return desc;
    }

    void refresh() override {
        const auto nearDevices = state.value("near").toObject();
        const auto apps = nearDevices.value("apps").toArray();
        const auto usb = nearDevices.value("usb");
        usbNote->setText(QString("%1　·　%2")
            .arg(apps.contains("hajimi") ? "手机端已安装" : "未发现手机端",
                 usb.isString() || usb.isDouble() ? "USB 转发 8765 → " + text(usb) : QStringLiteral("未检测到 USB 转发")));
        mateNote->setText(apps.contains("mate")
            ? "在手机设置桌面小组件、定时场景、设备提醒和智能助手。"
            : "需要包含随行功能的 Hajimi 手机端。");
        watchNote->setText((nearDevices.value("watch").toBool()
            ? QStringLiteral("有蓝牙记录") : QStringLiteral("暂未发现蓝牙记录")) + "，请在运动健康中确认连接。");
        budsNote->setText((nearDevices.value("buds").toBool()
            ? QStringLiteral("有蓝牙记录") : QStringLiteral("暂未发现蓝牙记录")) + "，可在 Hajimi 随行中配置耳机连接场景。");
        for (const auto &entry : launches) {
            const bool hasApp = apps.contains(entry.first);
            entry.second->setEnabled(ready && hasApp);
            entry.second->setToolTip(hasApp ? QString{} : QStringLiteral("未检测到对应的手机应用入口。"));
        }
        pair->setEnabled(idle);
        wireless->setEnabled(idle);
        send->setEnabled(ready);
        const bool canMirror = state.value("tools").toObject().value("scrcpy").toBool(true);
        mirror->setEnabled(ready && canMirror);
        mirror->setToolTip(canMirror ? QString{} : QStringLiteral("电脑缺少投屏组件。"));
        const auto src = state.value("wallpaper").toString();
        if (src != lastWallpaper) {
            lastWallpaper = src;
            const QPixmap image(src);
            if (image.isNull()) {
                preview->setText("暂无预览");
            } else {
                const auto scale = preview->devicePixelRatioF();
                auto resized = image.scaled(QSize(84,172)*scale,Qt::KeepAspectRatio,Qt::SmoothTransformation);
                resized.setDevicePixelRatio(scale);
                preview->setPixmap(resized);
            }
        }
        wall->setEnabled(ready && !src.isEmpty() && QFileInfo(src).isFile());
    }

    void wirelessRequest(bool pairing) {
        auto *input = pairing ? address : endpoint;
        const auto value = input->text().trimmed();
        static const QRegularExpression format(
            R"(^([0-9]{1,3}(?:\.[0-9]{1,3}){3}):([0-9]{1,5})$)");
        const auto match = format.match(value);
        const auto host = QHostAddress(match.captured(1));
        const int port = match.captured(2).toInt();
        const bool local = host.isInSubnet(QHostAddress("10.0.0.0"),8)
            || host.isInSubnet(QHostAddress("172.16.0.0"),12)
            || host.isInSubnet(QHostAddress("192.168.0.0"),16);
        if (!match.hasMatch() || !local || port<1024 || port>65535) {
            QMessageBox::information(this,"检查地址","请填写手机显示的局域网 IPv4 地址和端口，例如 192.168.1.8:35001。");
            input->setFocus();
            return;
        }
        Object request{{"address",host.toString()+":"+QString::number(port)}};
        if (pairing) {
            if (!pin->hasAcceptableInput()) {
                QMessageBox::information(this,"检查配对码","请填写手机显示的六位配对码。");
                pin->setFocus();
                return;
            }
            request.insert("pin",pin->text());
            pin->clear();
        }
        run(pairing ? "pair" : "connect",request);
    }

    void hideEvent(QHideEvent *event) override {
        if (pin) pin->clear();
        Sheet::hideEvent(event);
    }

    void chooseFile() {
        const QString path = QFileDialog::getOpenFileName(this,"选择要发送的文件",{},
            "静态照片、PDF 和文本 (*.jpg *.jpeg *.png *.pdf *.txt *.md)");
        if (path.isEmpty()) return;
        const QFileInfo file(path);
        if (!file.isFile() || file.isSymLink() || file.size()<=0 || file.size()>32LL*1024*1024) {
            QMessageBox::information(this,"文件不可用","请选择不超过 32 MiB 的非空普通文件。");
            return;
        }
        const QString msg = "将文件复制到手机的独立文件夹，保留同名原件。\n"
            + file.fileName() + "　·　" + sizeOf(double(file.size()));
        if (confirm(this,"发送到手机",msg,"确认发送")) run("send",{{"path",file.absoluteFilePath()}});
    }

public:
    LinkPage(MaintenanceBridge *service, QWidget *parent) : Sheet(service,parent) {
        pin = new QLineEdit;
        auto *pc = card("电脑与手机",mirror = ui::filledButton("投屏与操控…"));
        pc->addWidget(note("手机画面将在独立窗口显示。投屏默认关闭声音与剪贴板自动同步。"));
        pc->addWidget(ui::divider());
        usbNote = actionRow(pc,"Hajimi 双端助手","打开手机端","hajimi");
        pc->addWidget(ui::divider());
        mateNote = actionRow(pc,"Hajimi 随行","打开随行","mate");
        connect(mirror,&QPushButton::clicked,this,[this] {
            if (confirm(this,"投屏与操控","电脑将显示手机画面，并允许通过键盘、鼠标操作手机。"
                        "请先确认屏幕上没有不希望他人看到的内容。","打开投屏")) run("mirror");
        });

        auto *lan = card("无线调试");
        lan->addWidget(note("请在可信局域网使用。首次连接时，先在手机「开发者选项 → 无线调试」中选择"
                            "「使用配对码配对」。配对成功后，改填无线调试主页的连接地址和端口。"));
        auto *first = row(lan);
        address = new QLineEdit;
        address->setPlaceholderText("配对 IP:端口");
        address->setAccessibleName("配对地址和端口");
        address->setMaxLength(21);
        pin->setEchoMode(QLineEdit::Password);
        pin->setPlaceholderText("六位配对码");
        pin->setAccessibleName("配对码");
        pin->setMaxLength(6);
        pin->setInputMethodHints(Qt::ImhDigitsOnly | Qt::ImhHiddenText | Qt::ImhSensitiveData);
        pin->setValidator(new QRegularExpressionValidator(QRegularExpression("[0-9]{6}"),pin));
        pin->setMaximumWidth(140);
        first->addWidget(address,1);
        first->addWidget(pin);
        first->addWidget(pair = ui::tonalButton("配对"));
        auto *second = row(lan);
        endpoint = new QLineEdit;
        endpoint->setPlaceholderText("连接 IP:端口");
        endpoint->setAccessibleName("无线连接地址和端口");
        endpoint->setMaxLength(21);
        second->addWidget(endpoint,1);
        second->addWidget(wireless = ui::tonalButton("无线连接"));
        connect(pair,&QPushButton::clicked,this,[this] { wirelessRequest(true); });
        connect(wireless,&QPushButton::clicked,this,[this] { wirelessRequest(false); });
        connect(pin,&QLineEdit::returnPressed,pair,&QPushButton::click);
        connect(endpoint,&QLineEdit::returnPressed,wireless,&QPushButton::click);

        auto *transfer = card("发送到手机",send = ui::tonalButton("选择文件…"));
        transfer->addWidget(note("支持 32 MiB 内的静态 JPG、PNG、普通 PDF 和 UTF-8 文本。"
                                 "存入手机 Pictures 或 Documents 下的 FindX8sInbox 新文件夹。"));
        connect(send,&QPushButton::clicked,this,[this] { chooseFile(); });

        auto *devices = card("手表与耳机");
        watchNote = actionRow(devices,"OPPO Watch X3 Mini","打开运动健康","watch");
        devices->addWidget(ui::divider());
        budsNote = actionRow(devices,"OPPO Enco Free4","耳机设置","buds");

        auto *appearance = card("桌面搭配");
        auto *wallRow = row(appearance);
        preview = new QLabel("暂无预览");
        preview->setFixedSize(90,176);
        preview->setAlignment(Qt::AlignCenter);
        preview->setAccessibleName("静湖极光壁纸预览");
        wallRow->addWidget(preview);
        auto *description = new QVBoxLayout;
        description->setSpacing(10);
        description->addWidget(ui::section("静湖极光"));
        description->addWidget(note("可在上部留白处放置 Hajimi 随行小组件，在下方保留通讯、运动健康和相机入口。"
                                     "发送壁纸只会在手机上新增一张图片。"));
        description->addWidget(wall = ui::tonalButton("发送壁纸…"),0,Qt::AlignLeft);
        wallRow->addLayout(description,1);
        connect(wall,&QPushButton::clicked,this,[this] {
            if (confirm(this,"发送静湖极光","新增一张图片到手机相册，保留当前桌面和锁屏壁纸。","确认发送")) run("wall");
        });
        initialize();
    }
};
}  // namespace

QWidget *MaintenanceTools::create(const QString &page, MaintenanceBridge *bridge, QWidget *parent) {
    if (page == "media") return new MediaPage(bridge,parent);
    if (page == "settings") return new SettingsPage(bridge,parent);
    if (page == "link") return new LinkPage(bridge,parent);
    return nullptr;
}
