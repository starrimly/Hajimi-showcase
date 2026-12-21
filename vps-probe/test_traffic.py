#!/usr/bin/env python3
"""Unit tests for the v3 probe anonymous network byte counters (no network)."""

import importlib.util
import json
import sys
import unittest
from pathlib import Path

HERE = Path(__file__).resolve().parent
_spec = importlib.util.spec_from_file_location("hajimi_vps_probe", HERE / "hajimi_vps_probe.py")
probe = importlib.util.module_from_spec(_spec)
sys.modules["hajimi_vps_probe"] = probe
_spec.loader.exec_module(probe)

SAMPLE_NET_DEV = """\
Inter-|   Receive                                                |  Transmit
 face |bytes    packets errs drop fifo frame compressed multicast|bytes    packets errs drop fifo colls carrier compressed
    lo: 999999    800    0    0    0     0          0         0  999999     700    0    0    0     0       0          0
  eth0: 1000       10    0    0    0     0          0         0    200       8    0    0    0     0       0          0
  eth1: 3000       30    0    0    0     0          0         0   4000      28    0    0    0     0       0          0
"""


class ParseNetDevTests(unittest.TestCase):
    def test_sums_interfaces_excluding_loopback(self):
        sent, recv = probe.parse_net_dev(SAMPLE_NET_DEV)
        self.assertEqual(sent, 200 + 4000)
        self.assertEqual(recv, 1000 + 3000)

    def test_malformed_lines_are_skipped(self):
        self.assertEqual(
            probe.parse_net_dev("junk without colon\nweird: not numbers\neth0: 1 2 3\n"),
            (0, 0),
        )

    def test_loopback_named_device_is_excluded_even_with_traffic(self):
        text = "  lo: 500000 5 0 0 0 0 0 0 500000 5 0 0 0 0 0 0\n"
        self.assertEqual(probe.parse_net_dev(text), (0, 0))

    def test_empty_text_is_zero(self):
        self.assertEqual(probe.parse_net_dev(""), (0, 0))


class ReadNetBytesTests(unittest.TestCase):
    def test_missing_file_degrades_to_zero(self):
        self.assertEqual(probe.read_net_bytes("/nonexistent/hajimi-net-dev"), (0, 0))


class StatusNetFieldTests(unittest.TestCase):
    def _status(self) -> dict:
        config = probe.ProbeConfig(token="t" * 32, node_name="unit")
        return probe.collect_status(config, probe.CpuSampler(), process_scan=False)

    def test_net_field_present_and_non_negative(self):
        net = self._status()["net"]
        self.assertIsInstance(net["bytes_sent"], int)
        self.assertIsInstance(net["bytes_recv"], int)
        self.assertGreaterEqual(net["bytes_sent"], 0)
        self.assertGreaterEqual(net["bytes_recv"], 0)

    def test_protocol_version_stays_v3_and_old_fields_remain(self):
        payload = self._status()
        self.assertEqual(payload["protocol_version"], 3)
        for key in ("cpu_pct", "mem_pct", "disk_pct", "processes", "services", "custom_cards"):
            self.assertIn(key, payload)

    def test_net_field_is_json_serialisable(self):
        json.dumps(self._status()["net"])


if __name__ == "__main__":
    unittest.main()
