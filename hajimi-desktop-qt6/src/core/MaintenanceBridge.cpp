#include "MaintenanceBridge.h"
#include <QCoreApplication>
#include <QDir>
#include <QFileInfo>
#include <QJsonDocument>
#include <QStandardPaths>
#include <QSet>

namespace {
QString resourcePath() {
    QDir dir(QCoreApplication::applicationDirPath());
    if (dir.exists("maintenance/worker.py")) return dir.absoluteFilePath("maintenance");
    // Running directly out of a sibling CMake build folder.
    if (dir.exists("../maintenance/worker.py") && dir.exists("../CMakeLists.txt"))
        return QDir(dir.absoluteFilePath("../maintenance")).canonicalPath();
    return {};
}
}
MaintenanceBridge::MaintenanceBridge(QObject *parent) : QObject(parent) {
    connect(&m_process,&QProcess::readyReadStandardOutput,this,&MaintenanceBridge::receive);
    connect(&m_process,&QProcess::readyReadStandardError,this,[this]{m_process.readAllStandardError();});
    connect(&m_process,&QProcess::started,this,[this]{
        send("active",{{"enabled",m_active}});
    });
    connect(&m_process,&QProcess::errorOccurred,this,[this](QProcess::ProcessError error){
        if (error == QProcess::FailedToStart)
            failed(QStringLiteral("未能启动内置维护引擎，请检查安装文件。"));
    });
    connect(&m_process,&QProcess::finished,this,[this](int,QProcess::ExitStatus){
        if (!m_closing) failed(QStringLiteral("手机维护进程已退出，请重新进入该页面。"));
    });
}
MaintenanceBridge::~MaintenanceBridge() {
    m_closing=true;
    if (m_process.state()!=QProcess::NotRunning) {
        m_process.closeWriteChannel();
        // No remote commands are scheduled after EOF. The child finalizes snapshots first.
        if (!m_process.waitForFinished(2400)) {
            m_process.kill();
            m_process.waitForFinished(800);
        }
    }
}
void MaintenanceBridge::failed(const QString &reason) {
    m_state["online"]=false;
    m_state["busy"]="";
    m_state["fail"]=reason;
    emit stateChanged(m_state);
    emit problem(reason);
}
void MaintenanceBridge::start() {
    if (m_closing || m_process.state()!=QProcess::NotRunning) return;
    const QString path=resourcePath();
    if (path.isEmpty()) {
        failed(QStringLiteral("缺少 maintenance 模块文件。"));
        return;
    }
    const QDir dir(path);
    QString program=dir.filePath("runtime/python.exe");
    if (!QFileInfo::exists(program)) program=QStandardPaths::findExecutable("python");
    if (program.isEmpty()) {
        failed(QStringLiteral("未找到维护引擎所需的 Python 运行时。"));
        return;
    }
    QProcessEnvironment env=QProcessEnvironment::systemEnvironment();
    const auto keys=env.keys();
    for (const QString &key:keys) {
        if (key.startsWith("HAJIMI_",Qt::CaseInsensitive) || key.contains("TOKEN",Qt::CaseInsensitive)
            || key.endsWith("_KEY",Qt::CaseInsensitive) || key.contains("PASSWORD",Qt::CaseInsensitive))
            env.remove(key);
    }
    m_pending.clear();
    m_process.setProcessEnvironment(env);
    m_process.setWorkingDirectory(path);
    m_process.setProgram(program);
    m_process.setArguments({"-B","-u","-E","-s","-X","utf8",dir.absoluteFilePath("worker.py")});
    m_process.start();
}
void MaintenanceBridge::setActive(bool active) {
    m_active=active;
    if (active) start();
    if (m_process.state()==QProcess::Running) send("active",{{"enabled",active}});
}
void MaintenanceBridge::request(const QString &name,const QJsonObject &params) {
    static const QSet<QString> allowed={"check","settings","baseline","media","backup","send","wall",
       "mirror","open","notice","appinfo","art","pair","connect"};
    if (!allowed.contains(name)) { emit problem(QStringLiteral("不支持的本机操作。"));return; }
    if (m_process.state()!=QProcess::Running) {
        start();
        emit problem(QStringLiteral("维护引擎启动中，等设备状态刷新后再试。"));
        return;
    }
    send(name,params);
}
void MaintenanceBridge::send(const QString &name,const QJsonObject &params) {
    QJsonObject payload=params;
    payload["name"]=name;
    const auto data=QJsonDocument(payload).toJson(QJsonDocument::Compact)+'\n';
    if (data.size() > 32768 || m_process.write(data)!=data.size())
        emit problem(QStringLiteral("无法提交操作，请检查维护进程。"));
}
void MaintenanceBridge::receive() {
    m_pending+=m_process.readAllStandardOutput();
    constexpr qsizetype maxBytes=8*1024*1024;
    qsizetype pos;
    while ((pos=m_pending.indexOf('\n'))!=-1) {
        auto msg=QJsonDocument::fromJson(m_pending.left(pos)).object();
        m_pending.remove(0,pos+1);
        if (msg.contains("problem")) {
            emit problem(msg.value("problem").toString());
        } else if (msg.contains("online")&&msg.value("config").isObject()) {
            m_state=msg;
            emit stateChanged(m_state);
        }
    }
    if (m_pending.size()>maxBytes) {
        m_pending.clear();
        failed(QStringLiteral("维护数据超出本地窗口的大小限制。"));
        m_process.kill();
    }
}
