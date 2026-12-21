#include "modules/ThermalModule.h"
#include "ui/Md3Widgets.h"

#include <QCheckBox>
#include <QHBoxLayout>
#include <QJsonDocument>
#include <QLabel>
#include <QMessageBox>
#include <QProcess>
#include <QProcessEnvironment>
#include <QPushButton>
#include <QScrollArea>
#include <QShowEvent>
#include <QTime>
#include <QTimer>
#include <QVBoxLayout>

namespace hajimi {
namespace {
// Fixed local bridge. Never take a path or command from a paired device or an editable field.
// Hold the reviewed script open against replacement until the readback finishes.
constexpr char bridge[] = R"PS(
$ErrorActionPreference = 'Stop'
$env:PSModulePath = $PSHOME + '\Modules'
[Console]::OutputEncoding = New-Object System.Text.UTF8Encoding($false)
$root = $env:HAJIMI_THERMAL_ROOT
if (!$root) { exit 10 }
$file = Join-Path $root 'thermal-core.ps1'
if (!(Test-Path -LiteralPath $file -PathType Leaf)) { exit 10 }
$guard = [IO.File]::Open($file, 'Open', 'Read', 'Read')
try {
    if ((Get-FileHash -Algorithm SHA256 -InputStream $guard).Hash -ne '55EDCB4649BC9FF4EAB6D7C6CB86DB049C7C5AEDA7835B49B010618C7D3D6FEB') { exit 11 }
    $env:PATH = $env:SystemRoot + '\System32;' + $env:SystemRoot + ';' + $env:ProgramFiles + '\NVIDIA Corporation\NVSMI'
    . $file -Library
    $ErrorActionPreference = 'Stop'
    $choice = $env:HAJIMI_THERMAL_ACTION
    if ($choice -notin @('status','quiet','balanced','performance','original')) { exit 12 }
    $scheme = Get-ActiveSchemeGuid
    if (!$scheme) { exit 13 }
    if ($choice -ne 'status') { $applied = Apply-Profile $choice }
    $values = @{}
    foreach ($key in $script:G.Keys) {
        $values[$key] = Read-Setting $key
    }
    if ((Get-ActiveSchemeGuid) -ne $scheme) { exit 13 }
    function Match-Mode($line) {
        foreach ($name in $script:Profiles.Keys) {
            $ok = $true
            foreach ($key in $script:G.Keys) {
                if ($null -eq $values[$key] -or $values[$key].$line -ne $script:Profiles[$name][$key]) { $ok = $false; break }
            }
            if ($ok) { return $name }
        }
        return 'custom'
    }
    $ac = Match-Mode 'AC'
    $dc = Match-Mode 'DC'
    $gpu = Get-GpuStats
    [pscustomobject]@{
        ac = $ac
        dc = $dc
        scheme = Get-ActiveSchemeName
        watts = Get-PackageWatts
        load = Get-CpuLoadPct
        gpuTemp = $gpu.Temp
        gpuPower = $gpu.Watt
        verified = ($choice -eq 'status' -or ($applied.Ok -and $ac -eq $choice -and $dc -eq $choice))
    } | ConvertTo-Json -Compress
} finally { $guard.Dispose() }
)PS";

struct Profile {
    const char *key;
    const char *label;
    const char *detail;
};

constexpr Profile profiles[] = {
    {"quiet", "静音", "关闭睿频，优先降低功耗和风扇噪音。"},
    {"balanced", "均衡", "开启高效睿频，兼顾日常响应速度与散热。"},
    {"performance", "性能", "全速睿频，适合编译和渲染，发热和噪音会增加。"},
    {"original", "恢复原状", "恢复工具预设的原始参数，处理器上限 99%，开启睿频。"}
};

QString modeTitle(const QString &key) {
    if (key == "original") return QStringLiteral("原始设置");
    for (const auto &item : profiles)
        if (key == item.key) return QString::fromUtf8(item.label);
    return QStringLiteral("自定义或未识别");
}

class ThermalPanel final : public QScrollArea {
public:
    ThermalPanel(bool live, QWidget *parent) : QScrollArea(parent), m_live(live) {
        setFrameShape(QFrame::NoFrame);
        setWidgetResizable(true);
        auto *body = new QWidget;
        auto *column = new QVBoxLayout(body);
        column->setSpacing(16);
        auto *status = Md3::card(body);
        auto *summary = new QVBoxLayout(status);
        summary->setContentsMargins(20, 16, 20, 16);
        summary->setSpacing(12);
        auto *heading = new QHBoxLayout;
        heading->addWidget(Md3::section("电源与散热", status));
        heading->addStretch();
        m_monitor = new QCheckBox("实时监控", status);
        m_monitor->setToolTip("仅在本页可见时每 10 秒采样一次");
        heading->addWidget(m_monitor);
        m_refresh = Md3::tonalButton("刷新", status);
        heading->addWidget(m_refresh);
        summary->addLayout(heading);
        m_scheme = Md3::label("等待采样", "muted", status);
        m_scheme->setTextFormat(Qt::PlainText);
        summary->addWidget(m_scheme);
        auto *badges = new QHBoxLayout;
        m_ac = Md3::badge("插电  —", "accent", status);
        m_dc = Md3::badge("电池  —", "accent", status);
        badges->addWidget(m_ac);
        badges->addWidget(m_dc);
        badges->addStretch();
        summary->addLayout(badges);
        auto *stats = new QHBoxLayout;
        for (const auto &name : {"CPU 封装功耗", "CPU 占用", "独显温度", "独显功耗"}) {
            auto *box = new QVBoxLayout;
            box->addWidget(Md3::label(name, "muted", status));
            auto *value = Md3::metric("—", status);
            box->addWidget(value);
            stats->addLayout(box, 1);
            m_values.append(value);
        }
        summary->addLayout(stats);
        m_note = Md3::label(live ? "正在准备读取电源方案…" : "预览模式", "muted", status);
        m_note->setWordWrap(true);
        summary->addWidget(m_note);
        column->addWidget(status);

        auto *controls = Md3::card(body);
        auto *list = new QVBoxLayout(controls);
        list->setContentsMargins(20, 16, 20, 16);
        list->setSpacing(10);
        list->addWidget(Md3::section("温控档位", controls));
        list->addWidget(Md3::label("同时调整插电与电池设置，重启后仍生效。", "muted", controls));
        for (const auto &item : profiles) {
            auto *row = new QHBoxLayout;
            auto *button = Md3::tonalButton(item.label, controls);
            button->setMinimumWidth(118);
            m_buttons.append(button);
            row->addWidget(button);
            auto *detail = Md3::label(item.detail, "muted", controls);
            detail->setWordWrap(true);
            row->addWidget(detail, 1);
            list->addLayout(row);
            connect(button, &QPushButton::clicked, this, [this, item] {
                m_poll.stop();
                const auto result = QMessageBox::question(this, "更改本机电源设置",
                    QString("确认应用「%1」？\n%2\n将同时更改当前电源方案的插电和电池设置。")
                        .arg(QString::fromUtf8(item.label), QString::fromUtf8(item.detail)), QMessageBox::Yes | QMessageBox::Cancel, QMessageBox::Cancel);
                if (result == QMessageBox::Yes) run(item.key);
                if (m_monitor->isChecked()) m_poll.start();
            });
        }
        column->addWidget(controls);
        column->addStretch();
        setWidget(body);
        m_poll.setInterval(10000);
        m_timeout.setSingleShot(true);
        connect(&m_timeout, &QTimer::timeout, this, [this] {
            m_timedOut = true;
            m_process.kill();
        });
        connect(m_refresh, &QPushButton::clicked, this, [this] { run("status"); });
        connect(m_monitor, &QCheckBox::toggled, this, [this](bool on) {
            if (on) { m_poll.start(); run("status"); } else m_poll.stop();
        });
        connect(&m_poll, &QTimer::timeout, this, [this] {
            if (isVisible() && !window()->isMinimized()) run("status");
        });
        connect(&m_process, &QProcess::errorOccurred, this, [this](QProcess::ProcessError err) {
            if (err == QProcess::FailedToStart) finish(-1);
        });
        connect(&m_process, &QProcess::finished, this, [this](int code, QProcess::ExitStatus status) {
            finish(status == QProcess::NormalExit ? code : -1);
        });
        m_monitor->setEnabled(live);
        setReady(false);
    }

protected:
    void showEvent(QShowEvent *event) override {
        QScrollArea::showEvent(event);
        if (m_live) run("status");
    }

private:
    void setReady(bool canApply) {
        m_refresh->setEnabled(m_live && !m_busy);
        for (auto *button : m_buttons) button->setEnabled(m_live && canApply && !m_busy);
    }

    void run(const QString &action) {
        if (!m_live || m_busy) return;
        m_busy = true;
        m_timedOut = false;
        setReady(false);
        m_note->setText(action == "status" ? "正在读取本机状态…" : "正在应用并核对两个供电模式…");
        const QString system = qEnvironmentVariable("SystemRoot") + "/System32";
        m_process.setWorkingDirectory(system);
        auto env = QProcessEnvironment::systemEnvironment();
        env.insert("HAJIMI_THERMAL_ACTION", action);
        m_process.setProcessEnvironment(env);
        m_timeout.start(30000);
        m_process.start(system + "/WindowsPowerShell/v1.0/powershell.exe",
                        {"-NoLogo", "-NoProfile", "-NonInteractive", "-ExecutionPolicy", "Bypass",
                         "-Command", QString::fromLatin1(bridge)});
    }

    void finish(int code) {
        m_timeout.stop();
        m_busy = false;
        const auto data = QJsonDocument::fromJson(m_process.readAllStandardOutput()).object();
        m_process.readAllStandardError();
        if (m_timedOut || code != 0 || !data.value("verified").isBool()) {
            setReady(false);
            m_monitor->setChecked(false);
            m_note->setText(code == 10 ? "未找到本机温控工具。请检查原安装目录后刷新。" :
                            code == 11 ? "温控脚本已变动，暂停执行。请核对脚本版本。" :
                            "未能核对当前设置。请刷新后确认实际档位。");
            return;
        }
        const auto ac = data.value("ac").toString();
        const auto dc = data.value("dc").toString();
        m_ac->setText("插电  " + modeTitle(ac));
        m_dc->setText("电池  " + modeTitle(dc));
        m_scheme->setText(QString("Windows 电源方案 · %1    %2")
                          .arg(data.value("scheme").toString(), QTime::currentTime().toString("HH:mm:ss")));
        const QStringList keys{"watts", "load", "gpuTemp", "gpuPower"};
        const QStringList units{" W", "%", " °C", " W"};
        for (int i = 0; i < keys.size(); ++i) {
            const auto number = data.value(keys[i]);
            m_values[i]->setText(number.isDouble() ? QString::number(number.toDouble(), 'f', i == 0 || i == 3 ? 1 : 0)
                                                     + units[i] : QStringLiteral("—"));
        }
        setReady(true);
        if (!data.value("verified").toBool()) {
            m_monitor->setChecked(false);
            m_note->setText("档位未完全生效，请检查 Windows 或厂商电源设置。");
        } else {
            m_note->setText("档位根据电源方案实测。设备未提供的读数显示为 —。");
        }
    }

    const bool m_live;
    bool m_busy = false, m_timedOut = false;
    QLabel *m_scheme, *m_ac, *m_dc, *m_note;
    QCheckBox *m_monitor;
    QPushButton *m_refresh;
    QList<QPushButton *> m_buttons;
    QList<QLabel *> m_values;
    QProcess m_process;
    QTimer m_timeout, m_poll;
};
} // namespace

QWidget *ThermalModule::createPanel(QWidget *parent) {
    return new ThermalPanel(m_live, parent);
}
} // namespace hajimi
