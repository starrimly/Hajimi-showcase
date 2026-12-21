[简体中文](README.md) · **English**

![Hajimi · Android + Windows   /   Device link](assets/banner.svg)

# Hajimi

Check whether your PC is online from Android and review alerts from the Windows tray. Server monitoring is optional.

![Hajimi · Interface tour](assets/tour.gif)

> Windows and Android views appear side by side. Devices are unpaired. Addresses, ports and certificate fingerprints are masked.

**Full-size screenshots**  [Check desktop status](assets/view-1.png) · [Set clipboard visibility](assets/view-2.png) · [Inspect power controls](assets/view-3.png) · [Return to the dashboard](assets/view-4.png) · [Android · Home](assets/home.png) · [Android · Pairing](assets/link.png)

## Features

| Tool | What you can do |
|---|---|
| **Device link** | Pair by QR or six-digit code. Inspect CPU, memory and disk usage on the desktop and follow selected PC processes from Android. |
| **Clipboard** | Select manual or automatic sync, set a visibility interval and inspect or clear history. Enable the privacy shield before sharing your screen. |
| **Alerts** | Manage PC connectivity separately, filter unread items, errors or warnings and search titles and messages. |
| **Server health** | Read a public Uptime Kuma page or configure a read-only VPS probe. Distinguish stale data from downtime. |
| **Usage board** | Compare provider balances or usage, reset dates and refresh status where supported by each provider. |
| **Daily notes** | Track routines and bedtime notes on Android. Organize local notes and export Markdown on Windows. Cross-device sync requires authorization. |

## First connection

1. Connect both devices to a trusted local network. Open the device link screen on Windows and briefly reveal the pairing QR code.
2. Scan it in the Android app and confirm the computer is yours. The phone pins the computer certificate fingerprint after pairing. Keep the code out of screenshots and messages.
3. Minimize the desktop window and check the connection on the phone. Take the PC offline briefly, then reconnect and review state changes and alert history. Notifications depend on permissions and alert settings.

## Choose what to monitor

- **Two devices.** Basic pairing works without a VPS. The Windows client stays in the tray, and phone alerts are optional.
- **Existing status page.** Select a public Uptime Kuma status page in the phone monitoring view or desktop device link screen. No admin credentials are needed. Stale readings and service outages have separate states.
- **Self-hosted metrics.** An optional read-only Python probe collects server metrics. Provision access separately and hide hosts, addresses and alert contents in demos.

## Requirements

The phone app uses Kotlin and Jetpack Compose on Android 9 or later. The Windows app uses Qt 6. Authorize synchronization only with devices you trust.


### Inside the app

<p align="center">
<a href="assets/view-1.png"><img src="assets/view-1.png" width="48%" alt="Check desktop status"></a>
<a href="assets/view-4.png"><img src="assets/view-4.png" width="48%" alt="Return to the dashboard"></a>
</p>

---

This preview contains documentation only. The walkthrough assumes an existing development build. No download is available here.

[Security and privacy](SECURITY.md)
