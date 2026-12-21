"""Synthetic regression tests. These tests never call ADB."""
import csv
import io
import json
from pathlib import Path
import unittest
from unittest import mock

import diagnostics as d


FAST = """cpu  10 0 20 60 10 0 0 0 0 0
MemTotal: 8388608 kB
MemAvailable: 2097152 kB
/dev/block/data 104857600 78643200 26214400 75% /data/user/0
  USB powered: true
  Max charging voltage: 5000000
  Max charging current: 500000
  level: 67
  health: 2
  status: 2
  temperature: 305
voltage_now=4147
soh=94
cycle_count=123
Thermal Status: 0
 Temperature{mValue=41.2, mType=0, mName=CPU, mStatus=0}
Current temperatures from HAL:
 Temperature{mValue=38.45, mType=0, mName=CPU, mStatus=0}
 Temperature{mValue=31.3, mType=3, mName=SKIN, mStatus=0}
cpu  20 0 25 92 13 0 0 0 0 0
"""

PKGS = "package:a.b uid:10301\npackage:b.c uid:10455\n"
USAGE = """  In-memory daily stats
  timeRange="2026/12/19 08:00–14:30"
  In-memory monthly stats
  timeRange="2026/11/20 08:00 – 2026/12/19 14:30"
      package=a.b totalTimeUsed="1:30:30" lastTimeUsed="2026-12-19 14:00:00" totalTimeVisible="01:30:30" appLaunchCount=9 errorCount=0
  In-memory yearly stats
      package=a.b totalTimeUsed="1:31:00" lastTimeUsed="2026-12-19 14:10:00" totalTimeVisible="01:30:30" appLaunchCount=10 errorCount=0
  In-memory daily stats
  In-memory monthly stats
  timeRange="2026/11/20 08:00 – 2026/12/19 14:30"
      package=a.b totalTimeUsed="2:30:00" lastTimeUsed="2026-12-19 14:05:00" totalTimeVisible="02:30:00" appLaunchCount=19 errorCount=0
"""

POWER = """  Start clock time: 2026-12-19-18-05-05
  Time on battery: 1h 5m 12s 30ms (20.0%) realtime, 10m 21s (24.4%) uptime
  Time on battery screen off: 55m 12s 30ms (82.0%) realtime
  Screen on: 10m 0s (18.0%)
      (on battery, screen off/doze)
      cpu: 97.2 apps: 97.1 duration: 55m 12s 30ms
  UID u0a301: 51.5 fg: 25 bg: 9.85 (10m 23s) cached: 16.65
      (on battery, screen off/doze) cpu=8.87 cpu:bg=1.35 audio=0
      (not on battery, screen off/doze) cpu=44.0
  UID u0a455: 9.1 fg: 2.0 (15m)
      (on battery, screen off/doze) audio=1.02
  u0a301:
    TOTAL wake: 15ms full, 10s 20ms blamed partial, 1m 30s actual partial, 1m 6s actual background partial realtime
    Mobile network: 1.50MB received, 512.00KB sent (packets 79 received, 21 sent)
  u0a455:
    Wi-Fi network: 1024B received, 1024B sent (packets 1 received, 1 sent)
  u999a301:
    Mobile network: 9.00GB received, 3.45GB sent (packets 102 received, 50 sent)
"""
PACKAGES = """Packages
  Package [a.b] (1)
      android.permission.RECEIVE_BOOT_COMPLETED
    User 0
        android.permission.CAMERA
        android.permission.ACCESS_BACKGROUND_LOCATION
    User 999
        android.permission.READ_SMS
  Package [b.c] (2)
    User 0
    User 998
        android.permission.CAMERA
Hidden system packages
  Package [b.c] (3)
    User 0
        android.permission.READ_CONTACTS
"""

SPECIAL = """==SYSTEM_ALERT_WINDOW allow
a.b
==REQUEST_INSTALL_PACKAGES allow
==MANAGE_EXTERNAL_STORAGE allow
==GET_USAGE_STATS allow
==RUN_ANY_IN_BACKGROUND ignore
b.c
==RUN_ANY_IN_BACKGROUND deny
==UIDS
  Uid u0a301:
      MANAGE_EXTERNAL_STORAGE: mode=allow
  Uid u999a301:
      MANAGE_EXTERNAL_STORAGE: mode=deny
  Uid u0a455:
      GET_USAGE_STATS: mode=ignore
==IDLE
user,b.c,10455
"""

DISK = """Package Names: ["a.b","android"]
App Sizes: [1073741824,1]
App Data Sizes: [2147483648,2]
Cache Sizes: [536870912,0]
"""

NET = """==WIFI
Wifi is disabled
==MOBILE
1
==DNS
opportunistic
==PROXY
configured
==LINKS
 lo
 tun0
==ACTIVE
Active default network: 100
NetworkAgentInfo{network{100}
Transports: CELLULAR
"""

ART = """  [a.b]
      arm64: [status=speed-profile] [reason=bg-dexopt] [primary-abi]
      arm64: [status=verify] [reason=vdex] [primary-abi]
  [b.c]
      arm64: [status=verify] [reason=install] [primary-abi]
"""

FRAME = """** Graphics info for pid 100 [a.b] **
Total frames rendered: 850
Janky frames: 45 (5.29%)
Total frames rendered: 444
Janky frames: 29 (6.53%)
** Graphics info for pid 400 [a.b:service] **
Total frames rendered: 150
Janky frames: 5 (3.33%)
"""

SAMPLES = {
    "pm list packages -3 -U --user 0": PKGS, d._USAGE_CMD: USAGE,
    d._BATTERY_CMD: POWER, d._DISK_CMD: DISK, d._PERMISSION_CMD: PACKAGES,
    d._SPECIAL_CMD: SPECIAL, d._ART_CMD: ART, d._GFX_CMD: FRAME,
    d._NETWORK_CMD: NET, d._VITALS: FAST,
}


def fake(cmd, timeout):
    return SAMPLES[cmd]


class DiagnosticsTest(unittest.TestCase):
    def test_vitals(self):
        snap = d.vitals(fake)
        self.assertEqual(snap["cpu"], 30)
        self.assertEqual(snap["mem"], 75)
        self.assertEqual(snap["power"], 2.5)
        self.assertEqual(snap["storageFree"], 25)
        self.assertEqual(snap["temp"], 30.5)
        self.assertEqual(snap["cpuTemp"], round(38.45, 1))
        self.assertEqual(snap["voltage"], 4.147)
        self.assertEqual(snap["cycles"], 123)
        self.assertTrue(snap["charging"])
        self.assertEqual(snap["errors"], [])

    def test_missing_values_are_not_zero(self):
        snap = d._vitals("No permission")
        for name in ("cpu", "battery", "mem", "temp", "charging", "soh", "power"):
            self.assertIsNone(snap[name])
        self.assertTrue(snap["errors"])
        self.assertIsNone(d._cpu("cpu 2 2 2 4\ncpu 1 1 1 3"))
        self.assertIsNone(d._vitals(FAST.replace("USB powered: true", "USB powered: false"))["power"])

    def test_aggregate_primary_profile(self):
        report = d.audit(fake)
        self.assertEqual(report["errors"], [])
        a, b = report["apps"]
        self.assertEqual((a["minutes"], a["launches"]), (90.5, 9))
        self.assertEqual(a["last"], "2026-12-19 14:00:00")
        self.assertIsNone(b["minutes"])
        self.assertEqual(a["size"], 3)
        self.assertEqual(a["cache"], .5)
        self.assertIsNone(b["size"])
        self.assertEqual(set(a["permissions"]), {"相机", "悬浮窗", "后台定位", "管理全部文件"})
        self.assertNotIn("读取短信", a["permissions"])
        self.assertTrue(a["boot"])
        self.assertFalse(b["boot"])
        self.assertFalse(a["restricted"])
        self.assertTrue(b["restricted"])
        self.assertTrue(b["whitelisted"])
        self.assertEqual(b["permissions"], [])

    def test_power_and_windows(self):
        report = d.audit(fake)
        a, b = report["apps"]
        self.assertEqual(report["totalOffCpu"], 97.2)
        self.assertAlmostEqual(report["screenOffMinutes"], 55.20, places=2)
        self.assertEqual(report["screenOnMinutes"], 10)
        self.assertEqual(a["bg"], 9.85)
        self.assertEqual(a["offCpu"], 8.87)
        self.assertEqual(a["wake"], 1.1)
        self.assertEqual(a["mobile"], 2.0)
        self.assertAlmostEqual(b["wifi"], 0.002)
        self.assertIsNone(b["bg"])
        self.assertIsNone(b["offCpu"])

    def test_jank_network_and_dex(self):
        report = d.audit(fake)
        self.assertEqual(report["frames"][0]["total"], 1000)
        self.assertEqual(report["frames"][0]["percent"], 5)
        self.assertEqual(report["network"], dict(active="CELLULAR", mobile=True, wifi=False,
            vpn=True, privateDns="opportunistic", proxy=True))
        self.assertEqual(report["art"]["total"], 2)
        self.assertEqual(report["art"]["compiled"], 1)

    def test_host_adapter_trims_outer_whitespace(self):
        # The center's device.run() strips surrounding newlines and spaces.
        report = d.audit(lambda cmd, timeout: fake(cmd, timeout).strip())
        self.assertEqual(report["errors"], [])
        self.assertEqual(report["art"]["total"], 2)
        self.assertEqual(report["apps"][0]["launches"], 9)
        self.assertEqual(report["apps"][0]["minutes"], 90.5)

    def test_failures_are_scoped(self):
        def failed(cmd, timeout):
            if cmd in (d._USAGE_CMD, d._NETWORK_CMD):
                raise TimeoutError("do not reveal fake secrets")
            if cmd == d._DISK_CMD:
                return DISK.replace("[1073741824,1]", "[1]")
            return fake(cmd, timeout)
        report = d.audit(failed)
        self.assertGreaterEqual(len(report["errors"]), 3)
        self.assertNotIn("fake secrets", str(report))
        self.assertEqual(report["apps"][0]["offCpu"], 8.87)
        self.assertIsNone(report["apps"][0]["size"])
        with self.assertRaises(RuntimeError):
            d.audit(lambda cmd, timeout: "")

    def test_exports(self):
        report = d.audit(fake)
        report["apps"][0]["name"] = "=danger"
        saved = {}

        def capture(path, writer, encoding="utf-8"):
            fp = io.StringIO()
            writer(fp)
            saved[path.suffix] = fp.getvalue()
        with mock.patch.object(d, "_atomic_write", capture):
            result = d.export_report(report, Path(__file__).parent)
        self.assertSetEqual(set(result), {"csv", "md"})
        rows = list(csv.reader(io.StringIO(saved[".csv"])))
        self.assertEqual(len(rows), 3)
        self.assertTrue(rows[1][0].startswith("'="))
        self.assertEqual(len(json.loads(saved[".json"])["apps"]), 2)
        self.assertIn("熄屏", saved[".md"])


if __name__ == "__main__":
    unittest.main()
