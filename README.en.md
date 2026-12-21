<h1 align="center">Hajimi // Personal Assistant</h1>
<p align="center"><em>Capture notes and check on a running PC from Android.</em></p>
<p align="center">
<img alt="platform Android + Windows" src="https://img.shields.io/badge/platform-Android%20%2B%20Windows-40566b?style=flat-square">
<img alt="stack Compose + Qt 6" src="https://img.shields.io/badge/stack-Compose%20%2B%20Qt%206-52665e?style=flat-square">
<img alt="license GPLv3" src="https://img.shields.io/badge/license-GPLv3-665c50?style=flat-square">
</p>
<p align="center"><a href="README.md">简体中文</a> &nbsp; / &nbsp; English</p>
<p align="center"><a href="#features">Features</a> &nbsp; · &nbsp; <a href="#demo">Demo</a> &nbsp; · &nbsp; <a href="#build">Build</a> &nbsp; · &nbsp; <a href="#license">License</a></p>

<p align="center">
<a href="assets/view-4.png"><img src="assets/view-4.png" width="92%" alt="Hajimi 4"></a>
</p>

<a id="features"></a>

I wanted to step away from my computer, check on a running task from my phone and jot down what to do next. Back at my desk, I often need a line of text I just copied on Android. Hajimi is the **personal assistant I built for Android and Windows** to handle those small jobs.

On the phone, Watchtower (哨塔) shows devices and alerts, Rumi (如蜜) holds my daily notes and tasks, and Hub (中枢) brings settings and AI usage together. The Windows app stays in the system tray.

## Keep track of the day

Add today’s tasks in Rumi. A long list can be reduced to one unfinished item at a time. Keep tasks local or connect Notion in settings.

For a short entry like “Finished the API this morning,” choose an energy level and add a line. Save a thought before bed and look back over the charts later. The Windows notes view lets you organize local entries and export Markdown.

## Is the PC still busy?

Connect both devices to the same trusted local network. Reveal the pairing code in Device Link on Windows, then scan it or enter six digits on Android. The phone pins the computer’s certificate fingerprint. Basic pairing needs no server.

- **Watch a process.** Follow a batch converter while you are away. A process exit tells you when to check the result. The converter’s own log tells you whether it succeeded.
- **Copy between devices.** Choose manual or automatic clipboard sync, set a visibility interval and clear history as needed. Turn on the privacy shield before sharing your screen.
- **Review alerts.** A recovered connection still has a history. Filter unread items, warnings and errors or search message text.

<p align="center">
<a href="assets/home.png"><img src="assets/home.png" width="48%" alt="Android Watchtower"></a>
<a href="assets/link.png"><img src="assets/link.png" width="48%" alt="Android pairing and process monitoring"></a>
</p>

## Optional services

Hub shows balances, usage and reset dates where the AI provider exposes them. Connect a public Uptime Kuma status page to Watchtower, or use the optional read-only VPS probe for host metrics. Stale readings and offline services have separate states.

[Device link](assets/view-1.png) · [Clipboard](assets/view-2.png) · [PC controls](assets/view-3.png) · [Dusk theme](assets/view-4.png)

<a id="demo"></a>

<details>
<summary>Demo · GIF</summary>

![Hajimi · Demo](assets/tour.gif)

*Windows is on the left and Android on the right. The screens were captured separately with the devices unpaired.*

</details>

<a id="build"></a>

## Build

[hajimi-android](hajimi-android) · [hajimi-desktop-qt6](hajimi-desktop-qt6) · [vps-probe](vps-probe)

Build either client independently from an ASCII-only path. Android uses JDK 17 and SDK 35. Windows uses Qt 6.6.2, MinGW, CMake, Ninja and OpenSSL 3. The last command tests the optional Python probe. Pairing works without it. Supply separate maintenance tools and wallpaper if needed.

~~~powershell
.\hajimi-android\gradlew.bat -p hajimi-android testDebugUnitTest assembleDebug
.\hajimi-desktop-qt6\scripts\build_and_package.ps1 -SkipDeploy
python -m unittest discover -s vps-probe -p "test_*.py"
~~~

<a id="license"></a>

## License

Project source is licensed under [GNU GPL v3.0](LICENSE) (GPL-3.0-only). Provide corresponding source when distributing modified builds, as required by the license. Third-party components retain their own licenses.

[Security](SECURITY.md)
