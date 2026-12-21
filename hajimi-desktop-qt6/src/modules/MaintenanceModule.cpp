#include "modules/MaintenanceModule.h"

#include "core/MaintenanceBridge.h"
#include "modules/MaintenanceTools.h"
#include "ui/MainWindow.h"
#include "ui/Md3Widgets.h"
#include "ui/PaperTheme.h"

#include <QAbstractItemView>
#include <QComboBox>
#include <QDateTime>
#include <QDesktopServices>
#include <QDialog>
#include <QDir>
#include <QFrame>
#include <QGridLayout>
#include <QHeaderView>
#include <QHideEvent>
#include <QJsonArray>
#include <QLabel>
#include <QLineEdit>
#include <QMessageBox>
#include <QMouseEvent>
#include <QPainter>
#include <QPainterPath>
#include <QProgressBar>
#include <QPushButton>
#include <QScrollArea>
#include <QScrollBar>
#include <QShowEvent>
#include <QTableWidget>
#include <QTabWidget>
#include <QTimer>
#include <QUrl>
#include <QVBoxLayout>
#include <QVariant>
#include <utility>

#include <algorithm>
#include <cmath>

namespace hajimi {
namespace {

const QString dash = QStringLiteral("—");

QString text(const QJsonValue &value, const QString &fallback = dash) {
    const auto raw = value.toString().trimmed();
    return raw.isEmpty() ? fallback : raw;
}

QString num(QJsonValue value, const QString &unit = {}, int places = 1) {
    if (!value.isDouble()) return dash;
    auto s = QString::number(value.toDouble(), 'f', places);
    if (s.contains('.')) {
        while (s.endsWith('0')) s.chop(1);
        if (s.endsWith('.')) s.chop(1);
    }
    return s + unit;
}

QString dateLabel(const QJsonValue &value, bool full = true) {
    const auto t = QDateTime::fromString(value.toString(), Qt::ISODate);
    return t.isValid() ? t.toLocalTime().toString(full ? "MM-dd HH:mm:ss" : "HH:mm:ss") : dash;
}

QString flag(const QJsonValue &value, const QString &yes = "是", const QString &no = "否") {
    return value.isBool() ? (value.toBool() ? yes : no) : dash;
}

QStringList strings(const QJsonValue &value) {
    QStringList out;
    for (const auto &v : value.toArray())
        if (v.isString() && !v.toString().isEmpty()) out << v.toString();
    return out;
}

Md3Palette colors(const QWidget *widget) {
    auto *host = qobject_cast<const MainWindow *>(widget->window());
    return PaperTheme::paletteFor(host ? host->currentThemeMode() : ThemeMode::System);
}

QLabel *label(const QString &value = {}, const QString &role = "muted") {
    auto *l = Md3::label(value, role);
    l->setTextFormat(Qt::PlainText);
    return l;
}

QVBoxLayout *box(QWidget *parent, int margin = 16, int gap = 9) {
    auto *layout = new QVBoxLayout(parent);
    layout->setContentsMargins(margin, margin, margin, margin);
    layout->setSpacing(gap);
    return layout;
}

QHBoxLayout *line(QVBoxLayout *parent, int gap = 10) {
    auto *row = new QHBoxLayout;
    row->setSpacing(gap);
    parent->addLayout(row);
    return row;
}

QVBoxLayout *card(const QString &heading = {}, QWidget *action = nullptr) {
    auto *layout = box(Md3::card());
    if (!heading.isEmpty()) {
        auto *row = line(layout);
        row->addWidget(label(heading, "section"), 1);
        if (action) row->addWidget(action);
    }
    return layout;
}

QLabel *field(QVBoxLayout *parent, const QString &name) {
    auto *row = line(parent);
    row->addWidget(label(name));
    auto *value = label(dash, "body");
    value->setWordWrap(true);
    value->setAlignment(Qt::AlignRight | Qt::AlignVCenter);
    value->setTextInteractionFlags(Qt::TextSelectableByMouse);
    row->addWidget(value, 1);
    return value;
}

QTableWidget *table(const QStringList &headers, int h) {
    auto *t = new QTableWidget(0, headers.size());
    t->setHorizontalHeaderLabels(headers);
    t->setMinimumHeight(h);
    t->setEditTriggers(QAbstractItemView::NoEditTriggers);
    t->setSelectionMode(QAbstractItemView::SingleSelection);
    t->setSelectionBehavior(QAbstractItemView::SelectRows);
    t->setHorizontalScrollMode(QAbstractItemView::ScrollPerPixel);
    t->setVerticalScrollMode(QAbstractItemView::ScrollPerPixel);
    t->setShowGrid(false);
    t->setWordWrap(false);
    t->verticalHeader()->hide();
    t->verticalHeader()->setDefaultSectionSize(36);
    t->horizontalHeader()->setDefaultSectionSize(96);
    t->horizontalHeader()->setMinimumSectionSize(70);
    t->horizontalHeader()->setHighlightSections(false);
    t->horizontalHeader()->setSectionResizeMode(0, QHeaderView::Stretch);
    return t;
}

void cell(QTableWidget *table, int row, int col, const QString &value, const QString &info = {}) {
    auto *item = new QTableWidgetItem(value);
    item->setToolTip((info.isEmpty() ? value : info).toHtmlEscaped());
    item->setTextAlignment((col ? Qt::AlignRight : Qt::AlignLeft) | Qt::AlignVCenter);
    table->setItem(row, col, item);
}

// Plot only real samples. The time axis uses sample timestamps, so an interruption
// in collection never appears as a burst of closely spaced measurements.
class Trend final : public QWidget {
public:
    Trend(QString key, QString unit, int color)
        : m_key(std::move(key)), m_unit(std::move(unit)), m_color(color) {
        setMouseTracking(true);
        setMinimumHeight(148);
        setSizePolicy(QSizePolicy::Expanding, QSizePolicy::Expanding);
    }

    void load(const QJsonArray &series) {
        m_samples.clear();
        for (const auto &entry : series) {
            const auto row = entry.toObject();
            const auto when = QDateTime::fromString(row.value("time").toString(), Qt::ISODate);
            const auto v = row.value(m_key);
            if (when.isValid() && v.isDouble()) m_samples.append(Sample{when.toMSecsSinceEpoch(), v.toDouble()});
        }
        if (m_samples.size() > 100) m_samples.remove(0, m_samples.size() - 100);
        std::stable_sort(m_samples.begin(), m_samples.end(), [](const Sample &a, const Sample &b) {
            return a.ms < b.ms;
        });
        update();
    }

protected:
    void mouseMoveEvent(QMouseEvent *event) override {
        m_cursor = event->position().x();
        update();
    }
    void leaveEvent(QEvent *) override { m_cursor = -1; update(); }

    void paintEvent(QPaintEvent *) override {
        const auto p = colors(this);
        const QColor ink = m_color == 1 ? p.warning : m_color == 2 ? p.online : p.primary;
        QPainter g(this);
        g.setRenderHint(QPainter::Antialiasing);
        auto font = g.font();
        font.setPixelSize(12);
        g.setFont(font);
        g.setPen(p.onSurfaceVariant);
        if (m_samples.isEmpty()) {
            g.drawText(rect(), Qt::AlignCenter, "连接手机后开始采样");
            return;
        }
        double lo = m_samples.first().v, hi = lo;
        for (const auto &s : m_samples) { lo = qMin(lo, s.v); hi = qMax(hi, s.v); }
        const double spread = qMax(hi - lo, 1.);
        const qint64 first = m_samples.first().ms;
        const qint64 range = qMax<qint64>(1, m_samples.last().ms - first);
        const QRectF area(5, 27, width() - 10, height() - 54);
        g.setPen(QPen(p.outline, 1, Qt::DashLine));
        for (int i = 0; i < 4; ++i) {
            const double y = area.y() + i * area.height() / 3;
            g.drawLine(QPointF(area.left(), y), QPointF(area.right(), y));
        }
        QVector<QPointF> points;
        int nearest = m_samples.size() - 1;
        for (const auto &s : m_samples) {
            double x = area.left() + (s.ms - first) * area.width() / range;
            double y = area.center().y() - (s.v - (hi + lo) / 2.) / spread * area.height() * .84;
            points << QPointF(x, y);
        }
        if (m_cursor >= 0) {
            for (int i = 0; i < points.size(); ++i)
                if (std::abs(points[i].x() - m_cursor) < std::abs(points[nearest].x() - m_cursor)) nearest = i;
        }
        QPainterPath stroke;
        stroke.moveTo(points.first());
        for (int i = 1; i < points.size(); ++i) {
            if (m_samples[i].ms - m_samples[i - 1].ms > 180000)
                stroke.moveTo(points[i]);
            else
                stroke.lineTo(points[i]);
        }
        g.setPen(QPen(ink, 2.3, Qt::SolidLine, Qt::RoundCap, Qt::RoundJoin));
        g.drawPath(stroke);
        if (m_cursor >= 0) {
            g.setPen(QPen(p.onSurfaceDisabled, 1, Qt::DotLine));
            g.drawLine(QPointF(points[nearest].x(), area.top()), QPointF(points[nearest].x(), area.bottom()));
        }
        g.setBrush(ink);
        g.setPen(Qt::NoPen);
        g.drawEllipse(points[nearest], 4, 4);
        auto stamp = [](const Sample &s) { return QDateTime::fromMSecsSinceEpoch(s.ms).toString("HH:mm:ss"); };
        g.setPen(p.onSurfaceVariant);
        g.drawText(QRect(0, 0, width(), 20), Qt::AlignLeft, num(lo, m_unit) + " – " + num(hi, m_unit));
        g.drawText(QRect(0, height() - 19, width(), 19), Qt::AlignLeft, stamp(m_samples.first()));
        g.drawText(QRect(0, height() - 19, width(), 19), Qt::AlignRight, stamp(m_samples.last()));
        g.drawText(QRect(0, height() - 19, width(), 19), Qt::AlignHCenter, QString::number(points.size()) + " 次");
        g.setPen(ink);
        g.drawText(QRect(0, 0, width(), 20), Qt::AlignRight,
                   (m_cursor >= 0 ? stamp(m_samples[nearest]) + "  " : QString()) + num(m_samples[nearest].v, m_unit));
    }
private:
    struct Sample { qint64 ms; double v; };
    QString m_key;
    QString m_unit;
    int m_color;
    double m_cursor = -1;
    QList<Sample> m_samples;
};

struct Measure {
    QLabel *value;
    QLabel *caption;
    QProgressBar *bar;

    void set(const QJsonValue &v, const QString &unit, const QString &note, const QJsonValue &progress = {}) {
        value->setText(num(v, unit, unit == " V" ? 3 : 1));
        caption->setText(note);
        if (bar) {
            bar->setVisible(progress.isDouble());
            bar->setValue(qBound(0, qRound(progress.toDouble()), 100));
        }
    }
};

struct RankLine {
    QLabel *name;
    QLabel *value;
    QProgressBar *bar;
};

class Ranking {
public:
    QWidget *build(const QString &title, const QString &key, const QString &unit, QWidget *action = nullptr) {
        m_key = key;
        m_unit = unit;
        auto *c = card(title, action);
        m_empty = label("暂无统计记录");
        m_empty->setAlignment(Qt::AlignCenter);
        m_empty->setMinimumHeight(105);
        c->addWidget(m_empty);
        for (int i = 0; i < 5; ++i) {
            auto *row = line(c);
            auto *title = label({}, "body");
            title->setSizePolicy(QSizePolicy::Ignored, QSizePolicy::Preferred);
            auto *v = label({}, "monoMuted");
            row->addWidget(title, 1);
            row->addWidget(v);
            auto *bar = Md3::progressBar();
            bar->setFixedHeight(5);
            c->addWidget(bar);
            m_rows.append({title, v, bar});
        }
        c->addStretch();
        return c->parentWidget();
    }

    void load(const QJsonArray &apps) {
        QVector<QJsonObject> sorted;
        for (const auto &app : apps) {
            const auto obj = app.toObject();
            if (obj.value(m_key).toDouble() > 0) sorted.append(obj);
        }
        std::stable_sort(sorted.begin(), sorted.end(), [this](const QJsonObject &a, const QJsonObject &b) {
            return a.value(m_key).toDouble() > b.value(m_key).toDouble();
        });
        m_empty->setVisible(sorted.isEmpty());
        for (int i = 0; i < m_rows.size(); ++i) {
            auto row = m_rows[i];
            const bool on = i < sorted.size();
            row.name->setVisible(on);
            row.bar->setVisible(on);
            row.value->setVisible(on);
            if (!on) continue;
            const auto obj = sorted[i];
            const auto name = text(obj.value("name"));
            row.name->setText(row.name->fontMetrics().elidedText(name, Qt::ElideRight, 175));
            row.name->setToolTip(text(obj.value("pkg")));
            row.value->setText(num(obj.value(m_key), m_unit, 2));
            row.bar->setValue(qMax(1, qRound(100 * obj.value(m_key).toDouble() / sorted.first().value(m_key).toDouble())));
        }
    }

private:
    QString m_key, m_unit;
    QList<RankLine> m_rows;
    QLabel *m_empty = nullptr;
};

const QStringList appKeys{"offCpu", "bg", "wake", "size", "cache", "launches", "minutes", "mobile", "wifi"};
const QStringList appMetrics{"熄屏 CPU", "后台耗电", "唤醒锁", "总占用", "缓存", "启动次数", "前台时长", "蜂窝流量", "Wi-Fi 流量"};
const QStringList appUnits{"mAh", "mAh", "分钟", "GiB", "GiB", "次", "分钟", "MiB", "MiB"};

class MaintenancePanel final : public QWidget {
public:
    MaintenancePanel(QWidget *parent, bool live)
        : QWidget(parent), m_live(live), m_bridge(new MaintenanceBridge(this)) {
        auto *layout = box(this, 20, 10);
        layout->setContentsMargins(22, 17, 22, 14);
        auto *head = line(layout);
        head->addWidget(label("手机维护", "display"));
        m_badge = Md3::badge("等待连接", "offline");
        head->addWidget(m_badge);
        head->addStretch();
        m_stamp = label({}, "caption");
        m_stamp->setAlignment(Qt::AlignRight | Qt::AlignVCenter);
        head->addWidget(m_stamp);
        m_check = Md3::filledButton("重新体检");
        m_check->setObjectName("MaintenanceAudit");
        head->addWidget(m_check);
        connect(m_check, &QPushButton::clicked, this, [this]() { m_bridge->request("check"); });
        auto *status = line(layout);
        m_message = label();
        m_message->setSizePolicy(QSizePolicy::Ignored, QSizePolicy::Preferred);
        m_message->setMaximumHeight(56);
        status->addWidget(m_message, 1);
        m_busy = Md3::progressBar();
        m_busy->setRange(0, 0);
        m_busy->setFixedWidth(90);
        status->addWidget(m_busy);
        m_tabs = new QTabWidget(this);
        m_tabs->setObjectName("MaintenanceTabs");
        m_tabs->setDocumentMode(true);
        m_tabs->setStyleSheet("QTabWidget#MaintenanceTabs::pane {border: none; margin-top: 8px;}");
        layout->addWidget(m_tabs, 1);
        makeHome();
        makePerformance();
        makeApps();
        for (const auto &p : {QString("media"), QString("settings"), QString("link")}) {
            auto *page = MaintenanceTools::create(p, m_bridge, m_tabs);
            m_tabs->addTab(page, p == "media" ? "相册与存储" : p == "settings" ? "优化与恢复" : "设备互联");
        }
        connect(m_bridge, &MaintenanceBridge::stateChanged, this, [this](const QJsonObject &s) { render(s); });
        connect(m_bridge, &MaintenanceBridge::problem, this, [this](const QString &why) {
            m_problem = why;
            showMessage();
            m_alertTimer.start(12000);
        });
        m_alertTimer.setSingleShot(true);
        connect(&m_alertTimer, &QTimer::timeout, this, [this]() { m_problem.clear(); showMessage(); });
        render(m_bridge->state());
    }

protected:
    void showEvent(QShowEvent *event) override {
        QWidget::showEvent(event);
        if (m_live) {
            m_bridge->start();
            m_bridge->setActive(true);
        }
    }

    void hideEvent(QHideEvent *event) override {
        if (m_live) m_bridge->setActive(false);
        QWidget::hideEvent(event);
    }

private:
    QVBoxLayout *page(const QString &title) {
        auto *scroll = new QScrollArea;
        scroll->setFrameShape(QFrame::NoFrame);
        scroll->setWidgetResizable(true);
        auto *content = new QWidget;
        auto *layout = box(content, 0, 12);
        layout->setContentsMargins(0, 4, 4, 16);
        scroll->setWidget(content);
        m_tabs->addTab(scroll, title);
        return layout;
    }

    QPushButton *jump(const QString &title, int index) {
        auto *b = Md3::textButton(title);
        connect(b, &QPushButton::clicked, this, [this, index]() { m_tabs->setCurrentIndex(index); });
        return b;
    }

    QPushButton *action(const QString &title, const QString &name, const QString &warning, QJsonObject args = {}) {
        auto *b = Md3::tonalButton(title);
        m_actions << b;
        connect(b, &QPushButton::clicked, this, [this, title, name, warning, args] {
            if (QMessageBox::question(this, title, warning, QMessageBox::Ok | QMessageBox::Cancel,
                                      QMessageBox::Cancel) == QMessageBox::Ok && available()) {
                m_bridge->request(name, args);
            }
        });
        return b;
    }

    QPushButton *baseline() {
        return action("记录基准", "baseline", "将当前采样保存为对比基准，覆盖上一次记录。");
    }

    void metrics(QVBoxLayout *layout, const QStringList &names, bool progress) {
        auto *row = line(layout, 12);
        for (int i = 0; i < names.size(); ++i) {
            auto *c = card();
            c->setContentsMargins(13, 13, 13, 13);
            c->addWidget(label(names[i], "caption"));
            Measure m{label(dash, "metric"), label({}, "caption"), nullptr};
            c->addWidget(m.value);
            if (progress && i != 1) {
                m.bar = Md3::progressBar(i == 0 ? "online" : "accent");
                c->addWidget(m.bar);
            }
            c->addWidget(m.caption);
            c->addStretch();
            m_metrics << m;
            row->addWidget(c->parentWidget(), 1);
        }
    }

    QWidget *plot(const QString &heading, const QString &key, const QString &unit, int color) {
        auto *c = card(heading);
        auto *chart = new Trend(key, unit, color);
        chart->setAccessibleName(heading);
        c->addWidget(chart);
        m_graphs << chart;
        return c->parentWidget();
    }

    void makeHome() {
        auto *content = page("设备总览");
        auto *summary = line(content, 12);
        auto *device = box(Md3::tonal());
        device->addWidget(label("OPPO Find X8s", "title"));
        m_build = label();
        device->addWidget(m_build);
        auto *commands = line(device);
        commands->addWidget(action("电脑投屏", "mirror", "手机画面将显示在电脑上，可用键盘和鼠标操作。请留意周围环境。"));
        commands->addWidget(jump("设备互联", 5));
        commands->addStretch();
        summary->addWidget(device->parentWidget(), 1);
        auto *overview = card("体检摘要", jump("应用清单", 2));
        m_appCount = field(overview, "第三方应用");
        m_closed = field(overview, "推荐与上报字段");
        m_trash = field(overview, "媒体回收站");
        summary->addWidget(overview->parentWidget(), 1);
        metrics(content, {"当前电量", "电池温度", "CPU 使用率", "剩余空间"}, true);
        auto *graphs = line(content, 12);
        auto *left = new QVBoxLayout;
        left->setSpacing(12);
        left->addWidget(plot("电池温度趋势", "temp", " ℃", 1), 1);
        auto *shortcuts = card("常用操作");
        auto *actions = line(shortcuts, 6);
        actions->addWidget(action("备份设置", "settings", "保存当前维护范围内的设置和组件状态。", {{"mode", "snapshot"}}));
        actions->addWidget(baseline());
        actions->addWidget(jump("媒体扫描", 3));
        left->addWidget(shortcuts->parentWidget());
        graphs->addLayout(left, 1);
        auto *top = m_top.build("熄屏 CPU 耗电", "offCpu", " mAh", jump("查看全部", 2));
        m_offTime = label();
        static_cast<QVBoxLayout *>(top->layout())->insertWidget(1, m_offTime);
        graphs->addWidget(top, 1);
        auto *more = line(content);
        more->addStretch();
        more->addWidget(jump("优化与恢复", 4));
        more->addWidget(jump("文件传输", 5));
        content->addStretch();
    }

    void makePerformance() {
        auto *content = page("电量与性能");
        metrics(content, {"充电循环", "CPU 温度", "电池电压", "内存使用率"}, false);
        auto *first = line(content, 12);
        first->addWidget(plot("电量与充电", "battery", "%", 2), 1);
        first->addWidget(plot("电池温度", "temp", " ℃", 1), 1);
        auto *second = line(content, 12);
        second->addWidget(plot("处理器负载", "cpu", "%", 0), 1);
        second->addWidget(plot("内存使用率", "mem", "%", 2), 1);
        auto *more = line(content, 12);
        auto *base = card("实测对比", baseline());
        m_baseTime = label();
        base->addWidget(m_baseTime);
        for (const auto &name : {"电池温度", "电量", "处理器", "可用内存", "剩余存储"})
            m_baseRows << field(base, name);
        base->addStretch();
        more->addWidget(base->parentWidget(), 1);
        auto *net = card("网络与电池");
        for (const auto &name : {"活动网络", "Wi-Fi / 蜂窝开关", "VPN / 系统代理", "私人 DNS", "厂商 SOH 原始值"})
            m_netRows << field(net, name);
        net->addWidget(label("SOH 仅供参考。曲线取最近 100 次有效采样。供电上限与实际充电功率可能不同。", "caption"));
        more->addWidget(net->parentWidget(), 1);
        auto *frameCard = card("界面帧统计与编译");
        m_art = label();
        frameCard->addWidget(m_art);
        m_frames = table({"进程所属应用", "渲染帧", "卡顿帧", "占比"}, 260);
        m_frames->setAccessibleName("界面帧统计");
        frameCard->addWidget(m_frames);
        frameCard->addWidget(label("数据来自各进程的累计渲染统计，覆盖时长不同。编译状态只针对主程序。", "caption"));
        content->addWidget(frameCard->parentWidget());
        content->addStretch();
    }

    void makeApps() {
        auto *content = page("应用体检");
        m_reports = Md3::textButton("打开报告目录");
        m_reports->setToolTip("查看本机保存的 CSV 和 Markdown 体检记录");
        connect(m_reports, &QPushButton::clicked, this, [this] {
            const auto root = m_state.value("directory").toString();
            if (!QDir::isAbsolutePath(root)) return;
            const auto folder = QDir(root).absoluteFilePath("audit");
            if (!QDir(folder).exists() || !QDesktopServices::openUrl(QUrl::fromLocalFile(folder)))
                QMessageBox::information(this, "体检报告", "尚未生成报告，或系统无法打开文件夹。");
        });
        auto *panel = card("应用清单", m_reports);
        m_window = label();
        panel->addWidget(m_window);
        auto *filters = line(panel, 8);
        m_search = new QLineEdit;
        m_search->setObjectName("MaintenanceSearch");
        m_search->setClearButtonEnabled(true);
        m_search->setPlaceholderText("搜索应用、包名或权限");
        m_search->setAccessibleName("搜索应用");
        m_sort = new QComboBox;
        m_sort->setAccessibleName("降序排列");
        for (const auto &key : appMetrics) m_sort->addItem(key + " ↓");
        m_filter = new QComboBox;
        m_filter->setAccessibleName("应用筛选");
        m_filter->addItems({"全部应用", "重点权限", "接收开机广播", "低频大应用", "免休眠", "后台受限"});
        filters->addWidget(m_search, 1);
        filters->addWidget(m_sort);
        filters->addWidget(m_filter);
        m_details = Md3::tonalButton("应用详情");
        filters->addWidget(m_details);
        m_matches = label();
        panel->addWidget(m_matches);
        QStringList headings{"应用"};
        for (int i = 0; i < appKeys.size(); ++i) headings << appMetrics[i] + "\n" + appUnits[i];
        m_table = table(headings, 345);
        m_table->setObjectName("MaintenanceApplications");
        m_table->setAccessibleName("应用使用与耗电量");
        m_table->horizontalHeader()->setSectionResizeMode(0, QHeaderView::Interactive);
        m_table->setColumnWidth(0, 188);
        m_table->setColumnWidth(1, 104);
        m_table->horizontalHeader()->setMinimumHeight(44);
        m_table->horizontalHeader()->setSectionsClickable(true);
        connect(m_table->horizontalHeader(), &QHeaderView::sectionClicked, this, [this](int col) {
            if (col > 0) m_sort->setCurrentIndex(col - 1);
        });
        m_table->setCursor(Qt::PointingHandCursor);
        panel->addWidget(m_table);
        panel->addWidget(label("双击应用查看权限与通知。点击指标表头按该项降序排列。横线表示该统计期缺少记录。后台和熄屏 CPU 耗电口径不同，不能相加。"
                               "开机广播权限只说明具备相应能力。低频大应用指占用至少 1 GiB 且前台时间不足 10 分钟。", "caption"));
        content->addWidget(panel->parentWidget());
        auto *rankings = line(content, 12);
        rankings->addWidget(m_bg.build("应用后台耗电", "bg", " mAh"), 1);
        rankings->addWidget(m_wake.build("后台局部唤醒锁", "wake", " 分钟"), 1);
        content->addStretch();
        connect(m_search, &QLineEdit::textChanged, this, [this] { filterApps(); });
        connect(m_sort, &QComboBox::currentIndexChanged, this, [this] { filterApps(); });
        connect(m_filter, &QComboBox::currentIndexChanged, this, [this] { filterApps(); });
        connect(m_details, &QPushButton::clicked, this, [this] { showDetails(m_table->currentRow()); });
        connect(m_table, &QTableWidget::cellActivated, this, [this](int row, int) { showDetails(row); });
        connect(m_table, &QTableWidget::currentCellChanged, this, [this](int row) { m_details->setEnabled(row >= 0); });
    }

    void filterApps() {
        const QString selected = m_visible.value(m_table->currentRow()).value("pkg").toString();
        const auto all = m_report.value("apps").toArray();
        const auto query = m_search->text().trimmed();
        m_visible.clear();
        const QStringList special{"悬浮窗", "安装未知应用", "管理全部文件", "后台定位", "使用情况访问"};
        for (const auto &entry : all) {
            const auto app = entry.toObject();
            const auto permissions = strings(app.value("permissions"));
            const QString search = app.value("name").toString() + " " + app.value("pkg").toString()
                                   + " " + permissions.join(" ");
            if (!search.contains(query, Qt::CaseInsensitive)) continue;
            switch (m_filter->currentIndex()) {
            case 1:
                if (std::none_of(special.begin(), special.end(), [&](const auto &p) { return permissions.contains(p); }))
                    continue;
                break;
            case 2: if (!app.value("boot").toBool()) continue; break;
            case 3:
                if (app.value("size").toDouble() < 1 || !app.value("minutes").isDouble()
                    || app.value("minutes").toDouble() >= 10) continue;
                break;
            case 4: if (!app.value("whitelisted").toBool()) continue; break;
            case 5: if (!app.value("restricted").toBool()) continue; break;
            }
            m_visible << app;
        }
        const auto key = appKeys.value(m_sort->currentIndex());
        // Keep the selected metric beside the app name, including on narrow windows.
        auto *header = m_table->horizontalHeader();
        for (int i = 1; i < header->count(); ++i) {
            const int previous = header->visualIndex(i);
            if (previous != i) header->moveSection(previous, i);
        }
        const int sortColumn = 1 + m_sort->currentIndex();
        if (sortColumn > 1) header->moveSection(sortColumn, 1);
        header->setSortIndicator(sortColumn, Qt::DescendingOrder);
        header->setSortIndicatorShown(true);
        std::stable_sort(m_visible.begin(), m_visible.end(), [&key](const auto &a, const auto &b) {
            return a.value(key).toDouble(-1) > b.value(key).toDouble(-1);
        });
        m_matches->setText(all.isEmpty() ? "连接手机并完成体检后，可在此浏览第三方应用。"
            : QString("显示 %1 / %2 个应用").arg(m_visible.size()).arg(all.size()));
        m_table->setUpdatesEnabled(false);
        m_table->clearContents();
        m_table->setRowCount(m_visible.size());
        int row = 0;
        for (int i = 0; i < m_visible.size(); ++i) {
            const auto app = m_visible[i];
            if (selected == app.value("pkg").toString()) row = i;
            cell(m_table, i, 0, text(app.value("name")), text(app.value("pkg")) + "\n" + app.value("note").toString());
            for (int j = 0; j < appKeys.size(); ++j)
                cell(m_table, i, j + 1, num(app.value(appKeys[j]), {}, 2));
        }
        if (!m_visible.isEmpty()) {
            m_table->setCurrentCell(row, 0);
            m_table->scrollToItem(m_table->item(row, 0));
        }
        m_table->setUpdatesEnabled(true);
        m_details->setEnabled(!m_visible.isEmpty());
    }

    void showDetails(int index) {
        if (index < 0 || index >= m_visible.size()) return;
        const auto app = m_visible[index];
        const auto pkg = app.value("pkg").toString();
        const auto name = text(app.value("name"), pkg);
        QDialog dlg(this);
        dlg.setWindowTitle("应用详情");
        dlg.resize(570, 550);
        auto *layout = box(&dlg, 20, 12);
        layout->addWidget(label(name, "title"));
        auto *id = label(pkg, "monoMuted");
        id->setTextInteractionFlags(Qt::TextSelectableByMouse);
        layout->addWidget(id);
        const auto permissions = strings(app.value("permissions"));
        auto *info = card("授权与运行状态");
        info->addWidget(label(permissions.isEmpty()
            ? (app.value("permissionsAvailable").toBool() ? "未检出所列权限" : "权限记录缺失")
            : permissions.join("、")));
        field(info, "最后前台")->setText(text(app.value("last")));
        field(info, "开机广播 / 免休眠 / 后台受限")->setText(
            flag(app.value("boot")) + " / " + flag(app.value("whitelisted")) + " / " + flag(app.value("restricted")));
        field(info, "主程序编译")->setText(text(app.value("art")));
        field(info, "总占用 / 其中缓存")->setText(num(app.value("size"), " GiB", 2) + " / " + num(app.value("cache"), " GiB", 2));
        field(info, "蜂窝 / Wi-Fi")->setText(num(app.value("mobile"), " MiB", 3) + " / " + num(app.value("wifi"), " MiB", 3));
        field(info, "熄屏 CPU / 后台")->setText(num(app.value("offCpu"), " mAh", 2) + " / " + num(app.value("bg"), " mAh", 2));
        if (!app.value("note").toString().isEmpty()) info->addWidget(label(app.value("note").toString()));
        layout->addWidget(info->parentWidget());
        layout->addWidget(label("在手机通知设置中可分别管理营销与重要提醒。打开设置不会自动调整任何权限。"));
        layout->addStretch();
        auto *actions = line(layout);
        const auto command = [&](QString title, QString op) {
            auto *btn = Md3::tonalButton(title);
            actions->addWidget(btn);
            btn->setEnabled(available());
            connect(m_bridge, &MaintenanceBridge::stateChanged, btn, [this, btn]() { btn->setEnabled(available()); });
            connect(btn, &QPushButton::clicked, &dlg, [this, &dlg, op, name, pkg] {
                if (op == "art" && QMessageBox::question(&dlg, "按配置编译",
                        "仅为「" + name + "」调用已有编译配置，可能增加负载并持续数分钟。"
                        "需在充电中，电量至少 30%，温控正常且电池低于 37 ℃。继续吗？",
                        QMessageBox::Ok | QMessageBox::Cancel, QMessageBox::Cancel) != QMessageBox::Ok) return;
                if (available()) {
                    dlg.accept();
                    m_bridge->request(op, {{"pkg", pkg}});
                }
            });
        };
        command("通知设置", "notice");
        command("应用与权限", "appinfo");
        command("按配置编译…", "art");
        actions->addStretch();
        auto *close = Md3::button("关闭");
        actions->addWidget(close);
        close->setDefault(true);
        connect(close, &QPushButton::clicked, &dlg, &QDialog::reject);
        dlg.exec();
    }

    bool busy() const {
        return !m_state.value("busy").toString().isEmpty() || m_state.value("busy").toBool();
    }

    bool available() const { return m_live && m_state.value("online").toBool() && !busy(); }

    void showMessage() {
        const auto problem = m_problem.isEmpty() ? m_state.value("fail").toString() : m_problem;
        QString msg = problem;
        if (msg.isEmpty()) {
            if (busy()) msg = text(m_state.value("note"), "正在读取设备信息…");
            else if (!m_state.value("online").toBool()) {
                msg = "连接已授权的手机后会自动体检。离线时显示本机保存的上次记录。";
            } else {
                msg = text(m_state.value("note"), "自动体检已开启");
                const auto warnings = strings(m_report.value("errors")) + strings(m_state.value("v").toObject().value("errors"));
                for (const auto &warning : warnings)
                    if (!msg.contains(warning)) msg += " · " + warning;
            }
        }
        m_message->setText(problem.isEmpty() ? msg : "操作提示　" + msg);
        m_message->setToolTip(msg.toHtmlEscaped());
    }

    void render(const QJsonObject &state) {
        m_state = state;
        const auto v = state.value("v").toObject();
        const auto report = state.value("apps").toObject();
        const bool online = state.value("online").toBool();
        const bool changed = !m_initialized || report != m_report;
        m_report = report;
        m_initialized = true;
        const auto badge = online ? state.value("link").toString() + " 已连接" : "离线";
        if (m_badge->text() != badge) Md3::setBadgeTone(m_badge, online ? "online" : "offline", badge);
        m_stamp->setText("采样 " + dateLabel(v.value("time")) + "\n体检 " + dateLabel(report.value("time")));
        m_check->setEnabled(m_live && !busy());
        m_busy->setVisible(busy());
        for (auto *button : m_actions) button->setEnabled(available());
        showMessage();
        m_build->setText(text(state.value("build"), "等待 USB 或无线调试连接"));
        const auto apps = report.value("apps").toArray();
        m_reports->setEnabled(!apps.isEmpty() && QDir::isAbsolutePath(state.value("directory").toString()));
        m_appCount->setText(apps.isEmpty() ? dash : QString::number(apps.size()) + " 个");
        const auto targets = state.value("config").toObject().value("targets").toArray();
        const auto vals = state.value("vals").toObject();
        int known = 0, closed = 0;
        for (const auto &key : targets) {
            const auto field = vals.value(key.toString());
            if (field.isString() || field.isDouble()) {
                ++known;
                if (field.toVariant().toString() == "0") ++closed;
            }
        }
        m_closed->setText(known ? QString("%1 / %2 已关闭").arg(closed).arg(known) : dash);
        const auto trash = state.value("media").toObject().value("trash_bytes");
        m_trash->setText(!trash.isDouble() ? dash : (trash.toDouble() >= 1073741824.
            ? num(trash.toDouble() / 1073741824., " GiB", 2) : num(trash.toDouble() / 1048576., " MiB", 1)));
        const auto source = v.value("chargeSource").toString();
        const auto charging = !source.isEmpty()
            ? source + flag(v.value("charging"), " 充电", " 已接电") + " · 上限 " + num(v.value("power"), " W")
            : (v.value("charging").isBool() ? QString("电池供电") : QString("等待采样"));
        m_metrics[0].set(v.value("battery"), "%", charging, v.value("battery"));
        m_metrics[1].set(v.value("temp"), " ℃", "机身 " + num(v.value("skinTemp"), " ℃") + " · 温控 " + num(v.value("thermal")));
        m_metrics[2].set(v.value("cpu"), "%", "内存可用 " + num(v.value("memAvailable"), " GiB", 2), v.value("cpu"));
        m_metrics[3].set(v.value("storageFree"), " GiB", "总计 " + num(v.value("storageTotal"), " GiB")
                         + " · 已用 " + num(v.value("storage"), "%"), v.value("storage"));
        m_metrics[4].set(v.value("cycles"), " 次", "电池状态 " + text(v.value("health")));
        m_metrics[5].set(v.value("cpuTemp"), " ℃", "温控等级 " + num(v.value("thermal")));
        m_metrics[6].set(v.value("voltage"), " V", "供电上限 " + num(v.value("power"), " W"));
        m_metrics[7].set(v.value("mem"), "%", "可用 " + num(v.value("memAvailable"), " GiB", 2));
        m_offTime->setText("电池供电 · 熄屏 " + num(report.value("screenOffMinutes"), " 分钟") + " · 系统估算");
        for (auto *graph : m_graphs) graph->load(state.value("series").toArray());

        const auto saved = state.value("baseline").toObject();
        const auto base = saved.value("v").toObject();
        m_baseTime->setText(base.isEmpty() ? "先记录基准，再在相近负载下复测。"
            : "基准 " + dateLabel(saved.value("time")) + "  →  当前");
        const QStringList keys{"temp", "battery", "cpu", "memAvailable", "storageFree"};
        const QStringList units{" ℃", "%", "%", " GiB", " GiB"};
        for (int i = 0; i < keys.size(); ++i)
            m_baseRows[i]->setText(num(base.value(keys[i]), units[i], 2) + "  →  " + num(v.value(keys[i]), units[i], 2));

        m_netRows[4]->setText(num(v.value("soh")));
        if (!changed) return;
        const auto network = report.value("network").toObject();
        auto active = text(network.value("active"));
        if (active == "CELLULAR") active = "蜂窝";
        else if (active == "WIFI") active = "Wi-Fi";
        auto dns = text(network.value("privateDns"));
        if (dns == "off") dns = "关闭";
        else if (dns == "opportunistic") dns = "自动";
        else if (dns == "hostname") dns = "指定服务商";
        m_netRows[0]->setText(active);
        m_netRows[1]->setText(flag(network.value("wifi"), "开", "关") + " / " + flag(network.value("mobile"), "开", "关"));
        m_netRows[2]->setText(flag(network.value("vpn"), "检测到", "未检测到") + " / " + flag(network.value("proxy"), "已配置", "未配置"));
        m_netRows[3]->setText(dns);
        m_top.load(apps);
        m_bg.load(apps);
        m_wake.load(apps);
        m_art->setText("编译状态　" + text(report.value("art").toObject().value("status"), "等待采集"));
        auto frames = report.value("frames").toArray();
        m_frames->setRowCount(frames.size());
        for (int i = 0; i < frames.size(); ++i) {
            const auto frame = frames.at(i).toObject();
            cell(m_frames, i, 0, text(frame.value("name"), text(frame.value("pkg"))), text(frame.value("pkg")));
            cell(m_frames, i, 1, num(frame.value("total")));
            cell(m_frames, i, 2, num(frame.value("janky")));
            cell(m_frames, i, 3, num(frame.value("percent"), "%", 2));
        }
        m_window->setText("前台统计　" + text(report.value("usageWindow")) + "\n电量统计　" + text(report.value("batteryWindow")));
        filterApps();
    }

    const bool m_live;
    MaintenanceBridge *m_bridge;
    QJsonObject m_state, m_report;
    bool m_initialized = false;
    QString m_problem;
    QTimer m_alertTimer;
    QTabWidget *m_tabs = nullptr;
    QLabel *m_badge = nullptr, *m_stamp = nullptr, *m_message = nullptr;
    QLabel *m_build = nullptr, *m_appCount = nullptr, *m_closed = nullptr, *m_trash = nullptr;
    QLabel *m_offTime = nullptr, *m_art = nullptr, *m_baseTime = nullptr;
    QLabel *m_window = nullptr, *m_matches = nullptr;
    QPushButton *m_check = nullptr, *m_details = nullptr, *m_reports = nullptr;
    QProgressBar *m_busy = nullptr;
    QComboBox *m_sort = nullptr, *m_filter = nullptr;
    QTableWidget *m_frames = nullptr, *m_table = nullptr;
    QLineEdit *m_search = nullptr;
    QList<QPushButton *> m_actions;
    QList<Measure> m_metrics;
    QList<Trend *> m_graphs;
    QList<QLabel *> m_netRows, m_baseRows;
    QList<QJsonObject> m_visible;
    Ranking m_top, m_bg, m_wake;
};

} // namespace

QWidget *MaintenanceModule::createPanel(QWidget *parent) {
    return new MaintenancePanel(parent, m_live);
}

} // namespace hajimi
