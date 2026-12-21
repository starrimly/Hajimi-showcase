<h1 align="center">Hajimi // Personal Assistant</h1>
<p align="center"><em>在手机上记事、查看电脑状态，回到桌前接着处理。</em></p>
<p align="center">
<img alt="platform Android + Windows" src="https://img.shields.io/badge/platform-Android%20%2B%20Windows-40566b?style=flat-square">
<img alt="stack Compose + Qt 6" src="https://img.shields.io/badge/stack-Compose%20%2B%20Qt%206-52665e?style=flat-square">
<img alt="license GPLv3" src="https://img.shields.io/badge/license-GPLv3-665c50?style=flat-square">
</p>
<p align="center">简体中文 &nbsp; / &nbsp; <a href="README.en.md">English</a></p>
<p align="center"><a href="#features">功能</a> &nbsp; · &nbsp; <a href="#demo">演示</a> &nbsp; · &nbsp; <a href="#build">构建与测试</a> &nbsp; · &nbsp; <a href="#license">许可</a></p>

<p align="center">
<a href="assets/view-4.png"><img src="assets/view-4.png" width="92%" alt="Hajimi 4"></a>
</p>

<a id="features"></a>

我想在离开电脑后，掏出手机就能知道手头的任务有没有跑完，顺手记下接下来要做的事。回到电脑前，还能把手机上刚复制的一段文字拿过来用。Hajimi 就是为这些琐事做的 **Android 和 Windows 双端个人助手**。

手机上有三个常用入口。「哨塔」看设备和提醒，「如蜜」记自己的事，「中枢」管设置和 AI 额度。电脑端平时留在系统托盘里。

## 把手头的事记下来

在「如蜜」添加今天的待办。如果清单很长，可以先看一件没做完的事，做完再换下一件。待办可以留在本地，也可以在设置里接入 Notion。

有时只想记下“上午写完了接口”。选一下此刻的精力，补一句话就能存下来。睡前还可以留个想法，之后从图表回看这段时间的变化。电脑上的「如蜜大本营」能整理本地笔记，按需导出 Markdown。

## 电脑还在忙吗？

第一次使用时，让手机和电脑连上同一可信局域网。在 Windows 的「设备互联」里显示配对码，手机端扫码或输入六位码。配对后手机会记住电脑的证书指纹。日常用这两端就够了，不需要另租服务器。

- **关注进程。** 例如电脑正在转换一批书，可以把对应进程加入关注列表。进程退出时查看提醒，具体转换结果仍以原程序的任务记录为准。
- **跨端复制。** 在安全剪贴板里选择手动或自动同步，设置内容可见时长，按需查看和清空历史。投屏前可以打开隐私护盾。
- **回看提醒。** 电脑断开又恢复后，历史还在。按未读、警告或错误筛选，也能直接搜索消息内容。

<p align="center">
<a href="assets/home.png"><img src="assets/home.png" width="48%" alt="Android 哨塔"></a>
<a href="assets/link.png"><img src="assets/link.png" width="48%" alt="Android 配对和进程关注"></a>
</p>

## 需要时再接入其他服务

「中枢」可以按服务商查看 AI 余额、用量和重置时间，具体能看到什么取决于对方接口。已有 Uptime Kuma 公开状态页的话，把它接入「哨塔」就能查看服务状态。需要更多主机指标时，还有可选的只读 VPS 探针。上次数据过期和服务离线会分开标记。

[设备互联](assets/view-1.png) · [安全剪贴板](assets/view-2.png) · [本机管理](assets/view-3.png) · [暮色主题](assets/view-4.png)

<a id="demo"></a>

<details>
<summary>演示 · GIF</summary>

![Hajimi · 演示](assets/tour.gif)

*左边是 Windows 桌面端，右边是 Android 页面。两端分别采集，画面中没有建立配对。*

</details>

<a id="build"></a>

## 构建与测试

[hajimi-android](hajimi-android) · [hajimi-desktop-qt6](hajimi-desktop-qt6) · [vps-probe](vps-probe)

两端可独立编译。Android 端需要 JDK 17 和 Android SDK 35。Windows 端使用 Qt 6.6.2、MinGW、CMake、Ninja 和 OpenSSL 3。建议放在纯英文路径下。第三条命令只测试可选的 Python 探针。基础配对无需部署探针。设备维护工具和壁纸需另备。

~~~powershell
.\hajimi-android\gradlew.bat -p hajimi-android testDebugUnitTest assembleDebug
.\hajimi-desktop-qt6\scripts\build_and_package.ps1 -SkipDeploy
python -m unittest discover -s vps-probe -p "test_*.py"
~~~

<a id="license"></a>

## 许可

项目源码按 [GNU GPL v3.0](LICENSE)（GPL-3.0-only）发布。分发修改版时，请按许可提供对应源码。第三方组件保留各自的许可。

[安全与隐私](SECURITY.md)
