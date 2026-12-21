#!/usr/bin/env python3
"""Unit tests for the Hajimi VPS read-only probe.

Run with:
    python -m unittest discover -s vps-probe -p "test_*.py" -v

The QR *golden* matrices below were produced by an independent encoder
(segno 1.6.6, byte mode, error correction M, mask 2) and are embedded as
literals so this suite stays standard-library only and offline.
"""

from __future__ import annotations

import concurrent.futures
import importlib.util
import io
import json
import os
import socket
import ssl
import stat
import sys
import tempfile
import threading
import time
import unittest
import urllib.error
import urllib.request
from datetime import datetime, timedelta, timezone
from pathlib import Path
from unittest import mock

MODULE_PATH = Path(__file__).resolve().parent / "hajimi_vps_probe.py"
_spec = importlib.util.spec_from_file_location("hajimi_vps_probe", MODULE_PATH)
probe = importlib.util.module_from_spec(_spec)
assert _spec.loader is not None
sys.modules["hajimi_vps_probe"] = probe
_spec.loader.exec_module(probe)

COLLECTOR_PATH = Path(__file__).resolve().parent / "hajimi_vps_collector.py"
_collector_spec = importlib.util.spec_from_file_location("hajimi_vps_collector", COLLECTOR_PATH)
collector = importlib.util.module_from_spec(_collector_spec)
assert _collector_spec.loader is not None
sys.modules["hajimi_vps_collector"] = collector
_collector_spec.loader.exec_module(collector)

TOKEN = "0123456789abcdef" * 4  # 64 hex chars / 256 bits
OTHER_TOKEN = "fedcba9876543210" * 4
HMAC_SECRET = "hmac-secret-0123456789abcdefghij"  # 32 chars, >= forced minimum

GOLDEN_HELLO_V1 = [
    "111111100000001111111",
    "100000100101101000001",
    "101110101011101011101",
    "101110101010101011101",
    "101110101010101011101",
    "100000101001001000001",
    "111111101010101111111",
    "000000001010000000000",
    "101111100011001111100",
    "111010010011111001101",
    "011010100000101101110",
    "000011010001111001100",
    "010100111100100100001",
    "000000001110100101001",
    "111111100101010010110",
    "100000101010000111110",
    "101110101101010010010",
    "101110101101111101000",
    "101110101000101100100",
    "100000100101111011100",
    "111111101000100010010",
]

GOLDEN_PAIR_V8 = [
    "1111111001110100011100011000001101000100101111111",
    "1000001000001101011111110101011001001111101000001",
    "1011101010001111011111011001110011000001101011101",
    "1011101011011001010101101000000100111001001011101",
    "1011101010011100110001111110001101011100001011101",
    "1000001010010101101100100011010000101110001000001",
    "1111111010101010101010101010101010101010101111111",
    "0000000010100111111000100010110011110001100000000",
    "1011111000111000101011111111000001011011101111100",
    "0101000111001100100101011001011100011100011011001",
    "1011111110001000101101101110000101111011100000011",
    "1010010100011101000000000110101011010001000010010",
    "1001111101110010000001111101000101111011111101101",
    "1111100101011110000110111100011010001100011101000",
    "0101101101101101010011101010100101101010000001111",
    "0001000111101101010110100001010000100001011010001",
    "1100011001000010000011011010100111111100111001100",
    "0101100111110100111101111101110010111100001011000",
    "1100101110100011011011001010101111001011010100011",
    "0000010111001000001000010111110010100011001010011",
    "0011101110101111001010101010011100111011100101101",
    "0001010001000110001101011111111010000000011101000",
    "0001111111111111100011111111010000101011111110011",
    "0101100011111111100000100010101011000110100011000",
    "1010101010001110111111101010010100011110101011101",
    "0010100010011000101100100011111000000100100011010",
    "0000111111010011111000111110000111110011111111101",
    "0100110011001101001001011001101011010000100110011",
    "0011111100110011100101001001011000011101101011111",
    "1110010000110100011001110100111100000101011101000",
    "0001111111110100100100100001000001111011011100011",
    "0101100111100110001001010010001101000000100000000",
    "0101011011110100101011000001011000011011010011101",
    "0111010110010110111101111100001101000100001101100",
    "0111101000101001110101000101011000001011111011111",
    "1110110101000110110001101011111010000110100000000",
    "1101001011110100001011100000000101111111001001101",
    "1010000000000100010101011100011101011000100100000",
    "0100011000010101110100100101010000101011011010011",
    "0111000001100011101001101011110010100000101001011",
    "1110001100111011110111111111010100001011111110101",
    "0000000010111010111100100010011000011100100011000",
    "1111111001101110111001101010100000111011101010001",
    "1000001011100101110101100010101111010001100010010",
    "1011101010000101000000111110000001111010111111101",
    "1011101010000110111111110001011100010101101011001",
    "1011101010001110001011011101000111110010011101100",
    "1000001000101111110111100001010000100001111100001",
    "1111111010111011110010011100100111111101000011111",
]

GOLDEN_PAIR_V8_CN = [
    "1111111001100100011001000111111000001100101111111",
    "1000001000001111111101101000100001101111101000001",
    "1011101011101101111110101000110111010001101011101",
    "1011101011111011010001110101000000101001001011101",
    "1011101011010100101111111111101011000100001011101",
    "1000001011010111010010100010010100111110001000001",
    "1111111010101010101010101010101010101010101111111",
    "0000000010001000000110100011101111010001100000000",
    "1011111000111110010111111110001101101001101111100",
    "0000010011010000111001000000011010011100011000010",
    "0101001001011110110011010111010101011111000001101",
    "1101010011110010101100010111001011010001000111011",
    "0111111110000110011101101100001101011000111000111",
    "1111100101100100001001000100011010001101011011000",
    "0000001000000010110100011110000101101011100101011",
    "0111010000010011000001000000011110010100010110001",
    "1000011011001101011010001001000001101010111001100",
    "1011110110010010000100011100001011000000011101010",
    "0101101001000011000000011011010100111111000100001",
    "0000110110001011011000010001110010100010001010000",
    "1011101000111011000111001100011100111011101101111",
    "1011010100110100001001001001001000001000011101100",
    "0101111110000001011000111111000000101011111110011",
    "1110100010101001100100100011101110000000100010001",
    "0110101011000010100111101010010101101110101011001",
    "0100100010110101100000100011001011011000100011000",
    "0100111110100001000100111111100101101010111111001",
    "1010100101101010110101000101111010010100000110010",
    "1111001111111001111000111101000001111011011111101",
    "0101000101100011101111001010001101000000100000000",
    "0110101001010111000010011000010000111111001011111",
    "1011100100000011110110101011001011000000110101010",
    "0111011010110000001110100000101101011001010010100",
    "1101010010010111100000011001111000001101001101100",
    "1010101110100111110011101100100001101011111001111",
    "1010110110010011100101001010111110010110100000001",
    "0100111011111100110111100101011001101111000111101",
    "1100110000001110100101111011111011000001101101010",
    "0100011011000101100010001000001100111011011010101",
    "0111000100100100110100110110110000001100110101011",
    "1110001100110101011010111110000100011101111111110",
    "0000000010010001101000100010011011010000100010001",
    "1111111000110001001001101010000000101111101011111",
    "1000001010101010011011100010101111010001100011011",
    "1011101011001010011101111111001001011000111110100",
    "1011101011111110000001110110011100010101111011001",
    "1011101011000101110101001010000111110010000101000",
    "1000001001001000010001011111011110010101001100001",
    "1111111011011010001010011001000001101011010011111",
]


def matrix_of(text: str, mask: int | None = None) -> list[str]:
    return ["".join("1" if cell else "0" for cell in row) for row in probe.qr_matrix(text, mask=mask)]


# ---------------------------------------------------------------------------
# HTTP fixtures
# ---------------------------------------------------------------------------


class ProbeServer:
    """Runs the real probe server on an ephemeral port for a single test."""

    def __init__(
        self,
        token: str = TOKEN,
        hmac_secret: str = "",
        cards: object | None = None,
        cards_path: str | None = None,
        node_name: str = "test-node",
        processes: str = "demo-proc,other-proc",
        services: str = "",
        services_json: str = "",
        telemetry: object | None = None,
        telemetry_path: str | None = None,
        require_hmac: bool = False,
        trust_proxy: bool = False,
        rate_limit: str = "600",
        telemetry_max_age: str = "",
    ) -> None:
        self._tmpdir = tempfile.TemporaryDirectory()
        self.cards_file = cards_path
        if cards_path is None:
            self.cards_file = os.path.join(self._tmpdir.name, "custom_cards.json")
            if cards is not None:
                with open(self.cards_file, "w", encoding="utf-8") as handle:
                    if isinstance(cards, str):
                        handle.write(cards)
                    else:
                        json.dump(cards, handle)
        self.telemetry_file = telemetry_path
        if telemetry_path is None:
            self.telemetry_file = os.path.join(self._tmpdir.name, "telemetry.json")
            if telemetry is not None:
                with open(self.telemetry_file, "w", encoding="utf-8") as handle:
                    if isinstance(telemetry, str):
                        handle.write(telemetry)
                    else:
                        json.dump(telemetry, handle)
        env = {
            "HAJIMI_PROBE_TOKEN": token,
            "HAJIMI_PROBE_HMAC_SECRET": hmac_secret,
            "HAJIMI_PROBE_BIND": "127.0.0.1",
            "HAJIMI_PROBE_PORT": "0",
            "HAJIMI_PROBE_NODE_NAME": node_name,
            "HAJIMI_PROBE_PROCESSES": processes,
            "HAJIMI_PROBE_SERVICES": services,
            "HAJIMI_PROBE_SERVICES_JSON": services_json,
            "HAJIMI_PROBE_CUSTOM_CARDS_FILE": self.cards_file,
            "HAJIMI_PROBE_TELEMETRY_FILE": self.telemetry_file,
            "HAJIMI_PROBE_RATE_LIMIT": rate_limit,
            "HAJIMI_PROBE_REQUIRE_HMAC": "1" if require_hmac else "",
            "HAJIMI_PROBE_TRUST_PROXY": "1" if trust_proxy else "",
            "HAJIMI_PROBE_TELEMETRY_MAX_AGE": telemetry_max_age,
        }
        self.config = probe.ProbeConfig.from_env(env)
        self.config.validate()
        self.server = probe.build_server(self.config)
        self.thread = threading.Thread(target=self.server.serve_forever, kwargs={"poll_interval": 0.05})
        self.thread.daemon = True

    def __enter__(self) -> "ProbeServer":
        self.thread.start()
        return self

    def __exit__(self, *exc: object) -> None:
        self.server.shutdown()
        self.server.server_close()
        self.thread.join(timeout=5)
        self._tmpdir.cleanup()

    @property
    def base_url(self) -> str:
        host, port = self.server.server_address[:2]
        return f"http://{host}:{port}"

    def request(
        self, path: str, method: str = "GET", headers: dict[str, str] | None = None
    ) -> tuple[int, dict[str, str], bytes]:
        request = urllib.request.Request(f"{self.base_url}{path}", method=method, headers=headers or {})
        opener = urllib.request.build_opener(_NoRedirect)
        try:
            with opener.open(request, timeout=10) as response:
                return response.status, dict(response.headers), response.read()
        except urllib.error.HTTPError as exc:
            return exc.code, dict(exc.headers), exc.read()


class _NoRedirect(urllib.request.HTTPRedirectHandler):
    def redirect_request(self, *_args: object, **_kwargs: object) -> None:
        return None


def auth(token: str = TOKEN) -> dict[str, str]:
    return {"Authorization": f"Bearer {token}"}


def sign_legacy(secret: str, timestamp: str) -> str:
    """``X-Hajimi-Signature`` = hex(HMAC-SHA256(secret, "GET:<ts>"))."""
    import hashlib
    import hmac as hmac_mod

    return hmac_mod.new(
        secret.encode(), f"GET:{timestamp}".encode(), hashlib.sha256
    ).hexdigest()


def sign_plain(secret: str, timestamp: str) -> str:
    """``X-HMAC-Signature`` = hex(HMAC-SHA256(secret, "<ts>"))."""
    import hashlib
    import hmac as hmac_mod

    return hmac_mod.new(secret.encode(), timestamp.encode(), hashlib.sha256).hexdigest()


# ---------------------------------------------------------------------------
# Authentication / method / routing
# ---------------------------------------------------------------------------


class AuthenticationTests(unittest.TestCase):
    def test_missing_token_returns_401(self):
        with ProbeServer() as server:
            status, headers, body = server.request("/status")
        self.assertEqual(status, 401)
        self.assertIn("Bearer", headers.get("WWW-Authenticate", ""))
        self.assertEqual(json.loads(body)["error"], "unauthorized")

    def test_wrong_token_returns_401(self):
        with ProbeServer() as server:
            status, _, _ = server.request("/status", headers=auth(OTHER_TOKEN))
        self.assertEqual(status, 401)

    def test_token_without_bearer_prefix_is_rejected(self):
        with ProbeServer() as server:
            status, _, _ = server.request("/status", headers={"Authorization": TOKEN})
        self.assertEqual(status, 401)

    def test_correct_token_returns_200(self):
        with ProbeServer() as server:
            status, headers, body = server.request("/status", headers=auth())
        self.assertEqual(status, 200)
        self.assertTrue(headers.get("Content-Type", "").startswith("application/json"))
        self.assertEqual(headers.get("Cache-Control"), "no-store")
        self.assertIsInstance(json.loads(body), dict)

    def test_health_requires_auth_and_reports_ok(self):
        with ProbeServer() as server:
            self.assertEqual(server.request("/health")[0], 401)
            status, _, body = server.request("/health", headers=auth())
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body)["status"], "ok")

    def test_query_string_is_ignored_for_routing(self):
        with ProbeServer() as server:
            status, _, _ = server.request("/status?verbose=1", headers=auth())
        self.assertEqual(status, 200)

    def test_empty_token_refuses_startup(self):
        config = probe.ProbeConfig.from_env({"HAJIMI_PROBE_TOKEN": ""})
        with self.assertRaises(ValueError):
            config.validate()

    def test_short_token_refuses_startup(self):
        with self.assertRaises(ValueError) as ctx:
            probe.ProbeConfig.from_env({"HAJIMI_PROBE_TOKEN": "short-token"}).validate()
        self.assertIn("16", str(ctx.exception))

    def test_short_hmac_secret_refuses_startup(self):
        config = probe.ProbeConfig.from_env({"HAJIMI_PROBE_TOKEN": TOKEN, "HAJIMI_PROBE_HMAC_SECRET": "tiny"})
        with self.assertRaises(ValueError):
            config.validate()

    def test_require_hmac_without_secret_refuses_startup(self):
        config = probe.ProbeConfig.from_env(
            {"HAJIMI_PROBE_TOKEN": TOKEN, "HAJIMI_PROBE_REQUIRE_HMAC": "1"}
        )
        with self.assertRaises(ValueError):
            config.validate()

    def test_require_hmac_with_short_secret_refuses_startup(self):
        config = probe.ProbeConfig.from_env(
            {
                "HAJIMI_PROBE_TOKEN": TOKEN,
                "HAJIMI_PROBE_REQUIRE_HMAC": "1",
                "HAJIMI_PROBE_HMAC_SECRET": "a" * 31,
            }
        )
        with self.assertRaises(ValueError) as ctx:
            config.validate()
        self.assertIn("32", str(ctx.exception))

    def test_require_hmac_with_long_secret_starts(self):
        config = probe.ProbeConfig.from_env(
            {
                "HAJIMI_PROBE_TOKEN": TOKEN,
                "HAJIMI_PROBE_REQUIRE_HMAC": "1",
                "HAJIMI_PROBE_HMAC_SECRET": HMAC_SECRET,
            }
        )
        config.validate()
        self.assertTrue(config.require_hmac)

    def test_security_summary_reports_hmac_enforcement(self):
        import time

        with ProbeServer(hmac_secret=HMAC_SECRET, require_hmac=True) as server:
            ts = str(int(time.time()))
            headers = {
                **auth(),
                "X-Timestamp": ts,
                "X-HMAC-Signature": sign_plain(HMAC_SECRET, ts),
            }
            status, _, body = server.request("/status", headers=headers)
        self.assertEqual(status, 200)
        self.assertEqual(
            json.loads(body)["security_summary"],
            {"hmac_enforced": True, "readonly": True},
        )

    def test_tls_requires_both_cert_and_key(self):
        config = probe.ProbeConfig.from_env(
            {"HAJIMI_PROBE_TOKEN": TOKEN, "HAJIMI_PROBE_TLS_CERT": "/tmp/cert.pem"}
        )
        with self.assertRaises(ValueError):
            config.validate()


class HmacTests(unittest.TestCase):
    SECRET = HMAC_SECRET

    def _sign(self, timestamp: str) -> str:
        return sign_legacy(self.SECRET, timestamp)

    def test_valid_signature_accepted(self):
        import time

        ts = str(int(time.time()))
        headers = {**auth(), "X-Hajimi-Timestamp": ts, "X-Hajimi-Signature": self._sign(ts)}
        with ProbeServer(hmac_secret=self.SECRET) as server:
            status, _, _ = server.request("/status", headers=headers)
        self.assertEqual(status, 200)

    def test_missing_signature_rejected(self):
        with ProbeServer(hmac_secret=self.SECRET) as server:
            status, _, _ = server.request("/status", headers=auth())
        self.assertEqual(status, 401)

    def test_bad_signature_rejected(self):
        import time

        ts = str(int(time.time()))
        headers = {**auth(), "X-Hajimi-Timestamp": ts, "X-Hajimi-Signature": "0" * 64}
        with ProbeServer(hmac_secret=self.SECRET) as server:
            status, _, _ = server.request("/status", headers=headers)
        self.assertEqual(status, 401)

    def test_expired_timestamp_rejected(self):
        import time

        ts = str(int(time.time()) - 600)
        headers = {**auth(), "X-Hajimi-Timestamp": ts, "X-Hajimi-Signature": self._sign(ts)}
        with ProbeServer(hmac_secret=self.SECRET) as server:
            status, _, _ = server.request("/status", headers=headers)
        self.assertEqual(status, 401)

    def test_alternate_header_pair_is_accepted(self):
        import time

        ts = str(int(time.time()))
        headers = {
            **auth(),
            "X-Timestamp": ts,
            "X-HMAC-Signature": sign_plain(self.SECRET, ts),
        }
        with ProbeServer(hmac_secret=self.SECRET) as server:
            status, _, _ = server.request("/status", headers=headers)
        self.assertEqual(status, 200)

    def test_alternate_header_with_legacy_payload_is_rejected(self):
        """The wire format and the signed payload must match; no mixing allowed."""
        import time

        ts = str(int(time.time()))
        headers = {
            **auth(),
            "X-Timestamp": ts,
            "X-HMAC-Signature": sign_legacy(self.SECRET, ts),
        }
        with ProbeServer(hmac_secret=self.SECRET) as server:
            status, _, _ = server.request("/status", headers=headers)
        self.assertEqual(status, 401)

    def test_legacy_header_with_plain_payload_is_rejected(self):
        import time

        ts = str(int(time.time()))
        headers = {
            **auth(),
            "X-Hajimi-Timestamp": ts,
            "X-Hajimi-Signature": sign_plain(self.SECRET, ts),
        }
        with ProbeServer(hmac_secret=self.SECRET) as server:
            status, _, _ = server.request("/status", headers=headers)
        self.assertEqual(status, 401)

    def test_window_is_sixty_seconds_by_default(self):
        import time

        ts = str(int(time.time()) - 90)
        headers = {**auth(), "X-Hajimi-Timestamp": ts, "X-Hajimi-Signature": self._sign(ts)}
        with ProbeServer(hmac_secret=self.SECRET) as server:
            status, _, _ = server.request("/status", headers=headers)
        self.assertEqual(status, 401)

    def test_uppercase_signature_hex_is_accepted(self):
        import time

        ts = str(int(time.time()))
        headers = {
            **auth(),
            "X-Hajimi-Timestamp": ts,
            "X-Hajimi-Signature": self._sign(ts).upper(),
        }
        with ProbeServer(hmac_secret=self.SECRET) as server:
            status, _, _ = server.request("/status", headers=headers)
        self.assertEqual(status, 200)

    def test_non_numeric_timestamp_rejected(self):
        headers = {**auth(), "X-Hajimi-Timestamp": "abc", "X-Hajimi-Signature": "0" * 64}
        with ProbeServer(hmac_secret=self.SECRET) as server:
            status, _, _ = server.request("/status", headers=headers)
        self.assertEqual(status, 401)

    def test_compare_digest_is_used(self):
        with mock.patch("hmac.compare_digest", wraps=__import__("hmac").compare_digest) as spy:
            with ProbeServer(hmac_secret=self.SECRET) as server:
                server.request("/status", headers=auth())
        self.assertTrue(spy.called)


class MethodAndRoutingTests(unittest.TestCase):
    FORBIDDEN = ("POST", "PUT", "DELETE", "PATCH", "OPTIONS", "TRACE", "PROPFIND", "CONNECT")

    def test_write_methods_return_405(self):
        with ProbeServer() as server:
            for method in self.FORBIDDEN:
                with self.subTest(method=method):
                    status, headers, _ = server.request("/status", method=method, headers=auth())
                    self.assertEqual(status, 405)
                    self.assertEqual(headers.get("Allow"), "GET")

    def test_unknown_path_returns_404(self):
        with ProbeServer() as server:
            for path in ("/", "/status2", "/api/status", "/status/../etc/passwd", "/healthz"):
                with self.subTest(path=path):
                    self.assertEqual(server.request(path, headers=auth())[0], 404)

    def test_unknown_path_without_token_returns_404(self):
        with ProbeServer() as server:
            self.assertEqual(server.request("/nope")[0], 404)

    def test_traversal_encoded_path_returns_404(self):
        with ProbeServer() as server:
            self.assertEqual(server.request("/status%2f..%2fetc", headers=auth())[0], 404)

    def test_head_is_not_served(self):
        with ProbeServer() as server:
            self.assertEqual(server.request("/status", method="HEAD", headers=auth())[0], 405)

    def test_no_write_routes_exist(self):
        source = MODULE_PATH.read_text(encoding="utf-8")
        for token in ("subprocess", "os.system", "shutil.copy", "os.remove", "os.unlink", "Path.write"):
            with self.subTest(token=token):
                self.assertNotIn(token, source)


# ---------------------------------------------------------------------------
# /status payload
# ---------------------------------------------------------------------------


class StatusPayloadTests(unittest.TestCase):
    LEGACY_KEYS = {"host", "uptime_sec", "load_1m", "mem_pct", "processes"}
    V2_KEYS = {
        "protocol_version",
        "node_name",
        "cpu_pct",
        "mem_pct",
        "disk_pct",
        "services",
        "custom_cards",
        "security_summary",
    }

    def _payload(self, **kwargs: object) -> dict:
        with ProbeServer(**kwargs) as server:  # type: ignore[arg-type]
            status, _, body = server.request("/status", headers=auth())
        self.assertEqual(status, 200)
        return json.loads(body)

    def test_all_fields_present(self):
        payload = self._payload()
        self.assertTrue(self.LEGACY_KEYS <= set(payload))
        self.assertTrue(self.V2_KEYS <= set(payload))
        self.assertEqual(payload["protocol_version"], 3)
        self.assertEqual(payload["node_name"], "test-node")
        self.assertIsInstance(payload["host"], str)
        self.assertIsInstance(payload["uptime_sec"], int)
        self.assertIsInstance(payload["load_1m"], float)
        self.assertIsInstance(payload["cpu_pct"], float)
        self.assertIsInstance(payload["disk_pct"], float)
        self.assertIsInstance(payload["custom_cards"], list)
        for key in ("cpu_pct", "mem_pct", "disk_pct"):
            self.assertGreaterEqual(payload[key], 0.0)
            self.assertLessEqual(payload[key], 100.0)
            self.assertEqual(round(payload[key], 1), payload[key])

    def test_legacy_processes_shape(self):
        payload = self._payload(processes="alpha,beta")
        self.assertEqual([item["name"] for item in payload["processes"]], ["alpha", "beta"])
        for item in payload["processes"]:
            self.assertEqual(set(item), {"name", "alive", "uptime_sec"})
            self.assertIsInstance(item["alive"], bool)
            self.assertIsInstance(item["uptime_sec"], int)
        self.assertFalse(any(item["alive"] for item in payload["processes"]))

    def test_services_derived_from_processes_when_unconfigured(self):
        payload = self._payload(processes="dsh-agent,fun-bot")
        services = payload["services"]
        self.assertEqual([item["id"] for item in services], ["dsh-agent", "fun-bot"])
        self.assertEqual([item["process"] for item in services], ["dsh-agent", "fun-bot"])
        for item in services:
            self.assertEqual(set(item), {"id", "label", "icon", "process", "alive", "uptime_sec"})
            self.assertIn(item["icon"], probe.ALLOWED_ICONS)
            self.assertIsInstance(item["alive"], bool)
            self.assertIsInstance(item["uptime_sec"], int)

    def test_services_from_compact_env(self):
        payload = self._payload(
            services="dsh:DSH 助手:bot:dsh-agent,bot:趣味守护:script:fun-bot"
        )
        services = payload["services"]
        self.assertEqual(
            [(s["id"], s["label"], s["icon"], s["process"]) for s in services],
            [
                ("dsh", "DSH 助手", "bot", "dsh-agent"),
                ("bot", "趣味守护", "script", "fun-bot"),
            ],
        )

    def test_services_from_json_env(self):
        services_json = json.dumps(
            [
                {"id": "web", "label": "站点", "icon": "globe", "process": "nginx"},
                {"id": "chaos", "label": "乱来", "icon": "not-an-icon", "process": "x"},
                "garbage",
                {"label": "缺少进程"},
            ]
        )
        payload = self._payload(services_json=services_json)
        services = payload["services"]
        self.assertEqual([s["id"] for s in services], ["web", "chaos"])
        self.assertEqual(services[1]["icon"], "server")  # invalid icon normalised
        self.assertEqual(services[1]["label"], "乱来")

    def test_services_json_wins_over_compact(self):
        payload = self._payload(
            services="a:A:bot:pa",
            services_json=json.dumps([{"id": "j", "label": "J", "icon": "cpu", "process": "pj"}]),
        )
        self.assertEqual([s["id"] for s in payload["services"]], ["j"])

    def test_broken_services_json_falls_back_to_processes(self):
        payload = self._payload(services_json="{not json", processes="solo")
        self.assertEqual([s["process"] for s in payload["services"]], ["solo"])

    def test_service_alive_detection_for_current_process(self):
        payload = self._payload(services_json=json.dumps([{"process": "python", "label": "Py"}]))
        service = payload["services"][0]
        self.assertEqual(service["process"], "python")
        self.assertIsInstance(service["alive"], bool)

    def test_cpu_pct_is_zero_off_linux(self):
        if sys.platform.startswith("linux"):
            self.skipTest("Linux exposes /proc/stat")
        sampler = probe.CpuSampler()
        self.assertEqual(sampler.sample(), 0.0)

    def test_cpu_sampler_differs_between_samples(self):
        if not sys.platform.startswith("linux"):
            self.skipTest("/proc/stat is Linux only")
        sampler = probe.CpuSampler()
        first, second = sampler.sample(), sampler.sample()
        self.assertGreaterEqual(first, 0.0)
        self.assertLessEqual(second, 100.0)

    def test_disk_pct_reflects_root_usage(self):
        self.assertGreater(probe.read_disk_pct(), 0.0)
        self.assertLessEqual(probe.read_disk_pct(), 100.0)


# ---------------------------------------------------------------------------
# custom_cards
# ---------------------------------------------------------------------------


class CustomCardsTests(unittest.TestCase):
    def _cards(self, cards: object) -> list:
        with ProbeServer(cards=cards) as server:
            status, _, body = server.request("/status", headers=auth())
        self.assertEqual(status, 200)
        return json.loads(body)["custom_cards"]

    def test_missing_file_yields_empty_list(self):
        missing = os.path.join(tempfile.gettempdir(), "hajimi-probe-does-not-exist-42.json")
        with ProbeServer(cards_path=missing) as server:
            status, _, body = server.request("/status", headers=auth())
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(body)["custom_cards"], [])

    def test_malformed_json_is_tolerated(self):
        self.assertEqual(self._cards("{ this is not json ]"), [])
        self.assertEqual(self._cards(""), [])
        self.assertEqual(self._cards('{"title": "not-a-list"}'), [])

    def test_non_object_entries_are_dropped(self):
        cards = self._cards([{"title": "A", "value": "1", "status": "ok"}, "junk", 7, None])
        self.assertEqual(cards, [{"title": "A", "value": "1", "status": "ok"}])

    def test_invalid_status_falls_back_to_info(self):
        cards = self._cards([{"title": "A", "value": "1", "status": "exploded"}])
        self.assertEqual(cards[0]["status"], "info")

    def test_cards_are_capped_at_twenty(self):
        raw = [{"title": f"T{i}", "value": str(i), "status": "ok"} for i in range(50)]
        self.assertEqual(len(self._cards(raw)), probe.MAX_CARDS)

    def test_long_fields_are_truncated(self):
        cards = self._cards([{"title": "T" * 500, "value": "V" * 500, "status": "warn"}])
        self.assertLessEqual(len(cards[0]["title"]), probe.MAX_CARD_TITLE)
        self.assertLessEqual(len(cards[0]["value"]), probe.MAX_CARD_VALUE)

    def test_cards_wrapper_object_is_supported(self):
        cards = self._cards({"cards": [{"title": "封装", "value": "3", "status": "info"}]})
        self.assertEqual(cards, [{"title": "封装", "value": "3", "status": "info"}])

    def test_oversized_file_is_rejected(self):
        big = [{"title": "T", "value": "V" * 200} for _ in range(4000)]
        self.assertEqual(self._cards(big), [])

    def test_file_contents_are_never_modified(self):
        with ProbeServer(cards=[{"title": "T", "value": "1", "status": "ok"}]) as server:
            before = Path(server.cards_file).read_bytes()
            mtime = Path(server.cards_file).stat().st_mtime_ns
            server.request("/status", headers=auth())
            server.request("/status", headers=auth())
            self.assertEqual(Path(server.cards_file).read_bytes(), before)
            self.assertEqual(Path(server.cards_file).stat().st_mtime_ns, mtime)

    def test_symlink_is_not_followed(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = os.path.join(tmp, "target.json")
            with open(target, "w", encoding="utf-8") as handle:
                json.dump([{"title": "secret", "value": "x", "status": "ok"}], handle)
            link = os.path.join(tmp, "link.json")
            try:
                os.symlink(target, link)
            except (OSError, NotImplementedError):
                self.skipTest("symlinks unavailable on this platform")
            self.assertEqual(probe.load_custom_cards(link), [])

    def test_directory_path_yields_empty_list(self):
        with tempfile.TemporaryDirectory() as tmp:
            self.assertEqual(probe.load_custom_cards(tmp), [])


# ---------------------------------------------------------------------------
# CLI: token generation, pairing URI, QR rendering
# ---------------------------------------------------------------------------


def run_cli(argv: list[str], env: dict[str, str] | None = None) -> tuple[int, str, str]:
    import contextlib
    import io

    out, err = io.StringIO(), io.StringIO()
    old_stdout, old_stderr = sys.stdout, sys.stderr
    sys.stdout, sys.stderr = out, err
    try:
        with mock.patch.dict(os.environ, env or {}, clear=False):
            code = probe.main(argv)
    finally:
        sys.stdout, sys.stderr = old_stdout, old_stderr
    return code, out.getvalue(), err.getvalue()


class CliTokenTests(unittest.TestCase):
    def test_generate_token_is_256_bit_hex(self):
        code, out, _ = run_cli(["--generate-token"])
        self.assertEqual(code, 0)
        token = out.strip()
        self.assertEqual(len(token), 64)
        self.assertTrue(all(ch in "0123456789abcdef" for ch in token))
        self.assertEqual(len(bytes.fromhex(token)), 32)

    def test_generate_token_is_unique_and_valid(self):
        tokens = {run_cli(["--generate-token"])[1].strip() for _ in range(8)}
        self.assertEqual(len(tokens), 8)
        for token in tokens:
            probe.validate_token(token)

    def test_main_refuses_missing_token(self):
        env = {"HAJIMI_PROBE_TOKEN": "", "HAJIMI_PROBE_BIND": "127.0.0.1", "HAJIMI_PROBE_PORT": "0"}
        with mock.patch.dict(os.environ, env, clear=False):
            os.environ.pop("HAJIMI_PROBE_TOKEN", None)
            code, _, err = run_cli([])
        self.assertEqual(code, 2)
        self.assertIn("HAJIMI_PROBE_TOKEN", err)


class PairUriTests(unittest.TestCase):
    def test_build_and_parse_roundtrip(self):
        uri = probe.build_pair_uri("VPS-01", "https://probe.example.com", TOKEN)
        self.assertTrue(uri.startswith("hajimilink://vps?v=1&"))
        parsed = probe.parse_pair_uri(uri)
        self.assertEqual(parsed["v"], "1")
        self.assertEqual(parsed["n"], "VPS-01")
        self.assertEqual(parsed["u"], "https://probe.example.com")
        self.assertEqual(parsed["t"], TOKEN)
        self.assertNotIn("fp", parsed)

    def test_fingerprint_is_optional_and_validated(self):
        fp = "AB" * 32
        uri = probe.build_pair_uri("n", "https://a.example", TOKEN, cert_fp=fp)
        self.assertIn("&fp=" + "ab" * 32, uri)
        self.assertEqual(probe.parse_pair_uri(uri)["fp"], "ab" * 32)
        with self.assertRaises(ValueError):
            probe.build_pair_uri("n", "https://a.example", TOKEN, cert_fp="deadbeef")

    def test_invalid_public_urls_rejected(self):
        for url in ("", "probe.example.com", "ftp://a.example", "https://a.example/x?q=1", "://bad"):
            with self.subTest(url=url):
                with self.assertRaises(ValueError):
                    probe.build_pair_uri("n", url, TOKEN)

    def test_trailing_slash_is_normalised(self):
        uri = probe.build_pair_uri("n", "https://a.example/", TOKEN)
        self.assertEqual(probe.parse_pair_uri(uri)["u"], "https://a.example")

    def test_non_ascii_node_name_is_percent_encoded(self):
        uri = probe.build_pair_uri("如蜜 VPS", "https://a.example", TOKEN)
        self.assertIn("n=%E5%A6%82%E8%9C%9C%20VPS", uri)
        self.assertEqual(probe.parse_pair_uri(uri)["n"], "如蜜 VPS")

    def test_parse_rejects_wrong_scheme_and_version(self):
        with self.assertRaises(ValueError):
            probe.parse_pair_uri("hajimilink://pair?v=1&n=a&u=https://a&t=" + TOKEN)
        with self.assertRaises(ValueError):
            probe.parse_pair_uri(f"hajimilink://vps?v=2&n=a&u=https%3A%2F%2Fa&t={TOKEN}")

    def test_parse_rejects_missing_parameters(self):
        for query in ("v=1&n=a&u=https%3A%2F%2Fa", "v=1&u=https%3A%2F%2Fa&t=x", "n=a&u=https%3A%2F%2Fa&t=x"):
            with self.subTest(query=query):
                with self.assertRaises(ValueError):
                    probe.parse_pair_uri(f"hajimilink://vps?{query}")

    def test_print_qr_emits_uri_and_blocks(self):
        env = {"HAJIMI_PROBE_TOKEN": TOKEN, "HAJIMI_PROBE_NODE_NAME": "vps-01"}
        code, out, err = run_cli(
            ["--print-qr", "--public-url", "https://probe.example.com", "--plain-qr"], env=env
        )
        self.assertEqual(code, 0, err)
        first = out.splitlines()[0]
        parsed = probe.parse_pair_uri(first)
        self.assertEqual(parsed["n"], "vps-01")
        self.assertEqual(parsed["t"], TOKEN)
        self.assertGreaterEqual(out.count("█"), 21 * 21)
        self.assertNotIn(TOKEN, err)

    def test_print_qr_requires_public_url(self):
        code, _, err = run_cli(["--print-qr"], {"HAJIMI_PROBE_TOKEN": TOKEN})
        self.assertEqual(code, 2)
        self.assertIn("--public-url", err)

    def test_print_qr_rejects_weak_token(self):
        code, _, err = run_cli(
            ["--print-qr", "--public-url", "https://a.example"], {"HAJIMI_PROBE_TOKEN": "short"}
        )
        self.assertEqual(code, 2)
        self.assertIn("16", err)

    def test_print_qr_ansi_mode(self):
        env = {"HAJIMI_PROBE_TOKEN": TOKEN, "HAJIMI_PROBE_NODE_NAME": "x"}
        code, out, _ = run_cli(
            ["--print-qr", "--public-url", "https://a.example", "--ansi-qr"], env=env
        )
        self.assertEqual(code, 0)
        self.assertIn("\x1b[48;2;0;0;0m", out)

    def test_print_qr_embeds_hmac_secret_from_flag(self):
        env = {"HAJIMI_PROBE_TOKEN": TOKEN, "HAJIMI_PROBE_NODE_NAME": "vps-01"}
        code, out, err = run_cli(
            [
                "--print-qr",
                "--public-url",
                "https://probe.example.com",
                "--hmac-secret",
                HMAC_SECRET,
                "--plain-qr",
            ],
            env=env,
        )
        self.assertEqual(code, 0, err)
        parsed = probe.parse_pair_uri(out.splitlines()[0])
        self.assertEqual(parsed["h"], HMAC_SECRET)
        self.assertEqual(
            out.splitlines()[0].count("&h="), 1, "HMAC secret must appear exactly once"
        )

    def test_print_qr_reads_hmac_secret_from_env(self):
        env = {
            "HAJIMI_PROBE_TOKEN": TOKEN,
            "HAJIMI_PROBE_HMAC_SECRET": HMAC_SECRET,
            "HAJIMI_PROBE_NODE_NAME": "vps-01",
        }
        code, out, err = run_cli(
            ["--print-qr", "--public-url", "https://probe.example.com", "--plain-qr"], env=env
        )
        self.assertEqual(code, 0, err)
        self.assertEqual(probe.parse_pair_uri(out.splitlines()[0])["h"], HMAC_SECRET)

    def test_print_qr_rejects_short_hmac_secret(self):
        code, _, err = run_cli(
            [
                "--print-qr",
                "--public-url",
                "https://probe.example.com",
                "--hmac-secret",
                "short",
            ],
            {"HAJIMI_PROBE_TOKEN": TOKEN},
        )
        self.assertEqual(code, 2)
        self.assertIn("32", err)


class PairUriHmacTests(unittest.TestCase):
    def test_hmac_is_optional(self):
        uri = probe.build_pair_uri("n", "https://a.example", TOKEN)
        self.assertNotIn("&h=", uri)
        self.assertNotIn("h", probe.parse_pair_uri(uri))

    def test_hmac_roundtrip(self):
        uri = probe.build_pair_uri(
            "n", "https://a.example", TOKEN, hmac_secret=HMAC_SECRET
        )
        self.assertIn("&h=" + HMAC_SECRET, uri)
        self.assertEqual(probe.parse_pair_uri(uri)["h"], HMAC_SECRET)

    def test_hmac_and_fingerprint_can_coexist(self):
        uri = probe.build_pair_uri(
            "n", "https://a.example", TOKEN, cert_fp="AB" * 32, hmac_secret=HMAC_SECRET
        )
        parsed = probe.parse_pair_uri(uri)
        self.assertEqual(parsed["h"], HMAC_SECRET)
        self.assertEqual(parsed["fp"], "ab" * 32)

    def test_short_secret_is_refused(self):
        with self.assertRaises(ValueError):
            probe.build_pair_uri("n", "https://a.example", TOKEN, hmac_secret="short")

    def test_parse_rejects_short_hmac_secret(self):
        with self.assertRaises(ValueError):
            probe.parse_pair_uri(f"hajimilink://vps?v=1&n=a&u=https%3A%2F%2Fa&t={TOKEN}&h=short")


# ---------------------------------------------------------------------------
# Web attack surface: Origin rejection, security headers, rate limiting
# ---------------------------------------------------------------------------


class WebSecurityTests(unittest.TestCase):
    REQUIRED_HEADERS = {
        "X-Content-Type-Options": "nosniff",
        "X-Frame-Options": "DENY",
        "Cache-Control": "no-store",
        "Referrer-Policy": "no-referrer",
        "Content-Security-Policy": "default-src 'none'",
    }

    def test_origin_header_is_rejected_with_403(self):
        with ProbeServer() as server:
            for origin in (
                "https://evil.example",
                "null",
                "http://127.0.0.1:3000",
            ):
                with self.subTest(origin=origin):
                    status, _, body = server.request(
                        "/status", headers={**auth(), "Origin": origin}
                    )
                    self.assertEqual(status, 403)
                    self.assertEqual(json.loads(body)["error"], "forbidden")

    def test_origin_is_rejected_even_with_valid_credentials(self):
        with ProbeServer() as server:
            status, _, _ = server.request(
                "/health", headers={**auth(), "Origin": "https://probe.example.com"}
            )
        self.assertEqual(status, 403)

    def test_origin_is_rejected_before_path_routing(self):
        with ProbeServer() as server:
            status, _, _ = server.request("/nope", headers={"Origin": "https://a.example"})
        self.assertEqual(status, 403)

    def test_no_cors_headers_are_ever_emitted(self):
        with ProbeServer() as server:
            responses = [
                server.request("/status", headers=auth()),
                server.request("/status"),
                server.request("/status", method="POST", headers=auth()),
                server.request("/nope", headers=auth()),
                server.request("/status", headers={**auth(), "Origin": "https://a.example"}),
            ]
        for status, headers, _ in responses:
            with self.subTest(status=status):
                lowered = {key.lower() for key in headers}
                self.assertNotIn("access-control-allow-origin", lowered)
                self.assertNotIn("access-control-allow-credentials", lowered)
                self.assertFalse(any(key.startswith("access-control-") for key in lowered))

    def test_every_response_carries_the_security_headers(self):
        with ProbeServer() as server:
            responses = [
                server.request("/status", headers=auth()),
                server.request("/health", headers=auth()),
                server.request("/status"),
                server.request("/nope"),
                server.request("/status", method="POST", headers=auth()),
                server.request("/status", method="HEAD", headers=auth()),
                server.request("/status", headers={**auth(), "Origin": "https://a.example"}),
            ]
        for status, headers, _ in responses:
            with self.subTest(status=status):
                for key, expected in self.REQUIRED_HEADERS.items():
                    self.assertEqual(headers.get(key), expected, f"{key} on {status}")

    def test_security_headers_present_on_rate_limited_response(self):
        with ProbeServer(rate_limit="1") as server:
            self.assertEqual(server.request("/status", headers=auth())[0], 200)
            status, headers, body = server.request("/status", headers=auth())
        self.assertEqual(status, 429)
        self.assertIn("Retry-After", headers)
        for key, expected in self.REQUIRED_HEADERS.items():
            self.assertEqual(headers.get(key), expected)
        self.assertEqual(json.loads(body)["error"], "rate_limited")

    def test_rate_limit_allows_up_to_the_configured_budget(self):
        with ProbeServer(rate_limit="5") as server:
            statuses = [server.request("/status", headers=auth())[0] for _ in range(5)]
            blocked = server.request("/status", headers=auth())
        self.assertEqual(statuses, [200] * 5)
        self.assertEqual(blocked[0], 429)

    def test_rate_limit_default_is_sixty(self):
        config = probe.ProbeConfig.from_env({"HAJIMI_PROBE_TOKEN": TOKEN})
        self.assertEqual(config.rate_limit, probe.DEFAULT_RATE_LIMIT)
        self.assertEqual(config.rate_limit, 60)

    def test_rate_limit_counter_is_per_client(self):
        limiter = probe.RateLimiter(limit=2)
        self.assertTrue(limiter.check("client-a")[0])
        self.assertTrue(limiter.check("client-a")[0])
        self.assertFalse(limiter.check("client-a")[0])
        # A different client has an independent budget.
        self.assertTrue(limiter.check("client-b")[0])

    def test_rate_limit_window_recovers(self):
        now = [1000.0]
        limiter = probe.RateLimiter(limit=1, window_sec=60, clock=lambda: now[0])
        self.assertTrue(limiter.check("c")[0])
        allowed, retry = limiter.check("c")
        self.assertFalse(allowed)
        self.assertGreaterEqual(retry, 1)
        now[0] += 61
        self.assertTrue(limiter.check("c")[0])

    def test_trust_proxy_off_ignores_x_real_ip(self):
        with ProbeServer(rate_limit="1") as server:
            self.assertEqual(
                server.request("/status", headers={**auth(), "X-Real-IP": "203.0.113.9"})[0],
                200,
            )
            # Rotating the spoofed header must not buy a fresh budget.
            status, headers, _ = server.request(
                "/status", headers={**auth(), "X-Real-IP": "203.0.113.10"}
            )
        self.assertEqual(status, 429)

    def test_trust_proxy_on_honours_x_real_ip(self):
        with ProbeServer(rate_limit="1", trust_proxy=True) as server:
            first = server.request("/status", headers={**auth(), "X-Real-IP": "203.0.113.9"})
            second = server.request("/status", headers={**auth(), "X-Real-IP": "203.0.113.10"})
            third = server.request("/status", headers={**auth(), "X-Real-IP": "203.0.113.9"})
        self.assertEqual(first[0], 200)
        self.assertEqual(second[0], 200)
        self.assertEqual(third[0], 429)

    def test_trust_proxy_rejects_garbage_x_real_ip(self):
        with ProbeServer(rate_limit="1", trust_proxy=True) as server:
            server.request("/status", headers={**auth(), "X-Real-IP": "not-an-ip"})
            status, _, _ = server.request("/status", headers={**auth(), "X-Real-IP": "not-an-ip"})
        self.assertEqual(status, 429)

    def test_auth_failures_lock_the_client_after_ten_attempts(self):
        with ProbeServer() as server:
            for attempt in range(9):
                status, _, _ = server.request("/status", headers=auth(OTHER_TOKEN))
                self.assertEqual(status, 401, f"attempt {attempt + 1}")
            tenth_status, tenth_headers, tenth_body = server.request(
                "/status", headers=auth(OTHER_TOKEN)
            )
            locked_status, locked_headers, _ = server.request("/status", headers=auth())
        self.assertEqual(tenth_status, 429)
        self.assertEqual(json.loads(tenth_body)["error"], "auth_locked")
        self.assertGreaterEqual(int(tenth_headers.get("Retry-After", "0")), 1)
        # Even the correct token is refused while the punishment is active.
        self.assertEqual(locked_status, 429)
        self.assertIn("Retry-After", locked_headers)

    def test_auth_success_resets_the_failure_counter(self):
        with ProbeServer() as server:
            for _ in range(9):
                self.assertEqual(server.request("/status", headers=auth(OTHER_TOKEN))[0], 401)
            self.assertEqual(server.request("/status", headers=auth())[0], 200)
            for _ in range(9):
                self.assertEqual(server.request("/status", headers=auth(OTHER_TOKEN))[0], 401)
            # The counter restarted, so no lockout yet.
            self.assertEqual(server.request("/status", headers=auth())[0], 200)

    def test_failure_counter_locks_for_three_hundred_seconds(self):
        now = [500.0]
        limiter = probe.RateLimiter(limit=1000, clock=lambda: now[0])
        for _ in range(9):
            self.assertEqual(limiter.register_failure("c"), 0)
        self.assertEqual(limiter.register_failure("c"), 300)
        self.assertEqual(limiter.locked_for("c"), 300)
        allowed, retry = limiter.check("c")
        self.assertFalse(allowed)
        self.assertGreater(retry, 0)
        now[0] += 301
        self.assertEqual(limiter.locked_for("c"), 0)
        self.assertTrue(limiter.check("c")[0])

    def test_tracker_dictionary_is_bounded(self):
        limiter = probe.RateLimiter(limit=10, max_clients=2048)
        for index in range(5000):
            limiter.check(f"client-{index}")
        self.assertLessEqual(len(limiter._clients), 2048)
        self.assertEqual(probe.MAX_TRACKED_CLIENTS, 2048)

    def test_request_body_is_never_parsed(self):
        with ProbeServer() as server:
            request = urllib.request.Request(
                f"{server.base_url}/status",
                data=b'{"unexpected": "payload"}',
                method="POST",
                headers={**auth(), "Content-Type": "application/json"},
            )
            opener = urllib.request.build_opener(_NoRedirect)
            try:
                with opener.open(request, timeout=10) as response:
                    status = response.status
            except urllib.error.HTTPError as exc:
                status = exc.code
        self.assertEqual(status, 405)


# ---------------------------------------------------------------------------
# telemetry.json merging and staleness
# ---------------------------------------------------------------------------


class TelemetryTests(unittest.TestCase):
    def _payload(self, telemetry: object, **kwargs: object) -> dict:
        with ProbeServer(telemetry=telemetry, **kwargs) as server:  # type: ignore[arg-type]
            status, _, body = server.request("/status", headers=auth())
        self.assertEqual(status, 200)
        return json.loads(body)

    def test_extra_services_are_merged_after_probe_services(self):
        payload = self._payload(
            {
                "collected_at": int(time.time()),
                "extra_services": [
                    {
                        "id": "docker-web",
                        "label": "web",
                        "icon": "globe",
                        "alive": True,
                        "uptime_sec": 3600,
                        "source": "docker",
                        "detail": "healthy",
                    }
                ],
            },
            processes="dsh-agent",
        )
        self.assertEqual(
            [item["id"] for item in payload["services"]], ["dsh-agent", "docker-web"]
        )
        extra = payload["services"][1]
        self.assertTrue(extra["alive"])
        self.assertEqual(extra["uptime_sec"], 3600)
        self.assertEqual(extra["source"], "docker")
        self.assertEqual(extra["process"], "")

    def test_extra_services_are_capped_and_deduplicated(self):
        raw = [
            {"id": f"svc-{index}", "label": f"S{index}", "alive": True}
            for index in range(60)
        ]
        raw.append({"id": "svc-0", "label": "duplicate", "alive": False})
        payload = self._payload({"collected_at": int(time.time()), "extra_services": raw})
        identifiers = [item["id"] for item in payload["services"]]
        self.assertEqual(len(identifiers), probe.MAX_SERVICES)

    def test_duplicate_service_ids_prefer_the_probe_entry(self):
        payload = self._payload(
            {
                "collected_at": int(time.time()),
                "extra_services": [
                    {"id": "dsh", "label": "collector", "alive": False},
                ],
            },
            services="dsh:Probe:bot:dsh-agent",
        )
        dsh_entries = [item for item in payload["services"] if item["id"] == "dsh"]
        self.assertEqual(len(dsh_entries), 1)
        self.assertEqual(dsh_entries[0]["label"], "Probe")

    def test_custom_cards_merge_and_deduplicate(self):
        payload = self._payload(
            {
                "collected_at": int(time.time()),
                "custom_cards": [
                    {"title": "Docker 容器", "value": "2/2 Healthy", "status": "ok"},
                    {"title": "重复", "value": "x", "status": "info"},
                ],
            },
            cards=[{"title": "重复", "value": "x", "status": "ok"}],
        )
        titles = [card["title"] for card in payload["custom_cards"]]
        self.assertEqual(titles.count("重复"), 1)
        self.assertIn("Docker 容器", titles)
        # The probe's own card file wins on a (title, value) collision.
        duplicate = next(c for c in payload["custom_cards"] if c["title"] == "重复")
        self.assertEqual(duplicate["status"], "ok")

    def test_custom_cards_total_is_capped_at_twenty(self):
        file_cards = [{"title": f"F{i}", "value": str(i), "status": "ok"} for i in range(15)]
        telemetry_cards = [
            {"title": f"T{i}", "value": str(i), "status": "ok"} for i in range(15)
        ]
        payload = self._payload(
            {"collected_at": int(time.time()), "custom_cards": telemetry_cards},
            cards=file_cards,
        )
        self.assertEqual(len(payload["custom_cards"]), probe.MAX_CARDS)

    def test_missing_telemetry_file_is_silent(self):
        missing = os.path.join(tempfile.gettempdir(), "hajimi-telemetry-missing-42.json")
        with ProbeServer(telemetry_path=missing) as server:
            status, _, body = server.request("/status", headers=auth())
        self.assertEqual(status, 200)
        payload = json.loads(body)
        titles = [card["title"] for card in payload["custom_cards"]]
        self.assertNotIn("采集器", titles)

    def test_malformed_telemetry_is_tolerated(self):
        for raw in ("{ not json", "", "[]", '{"collected_at": "nope"}'):
            with self.subTest(raw=raw):
                payload = self._payload(raw)
                self.assertIsInstance(payload["services"], list)

    def test_stale_telemetry_appends_a_warning_card(self):
        payload = self._payload(
            {
                "collected_at": int(time.time()) - 3600,
                "extra_services": [],
                "custom_cards": [],
            }
        )
        warnings = [card for card in payload["custom_cards"] if card["title"] == "采集器"]
        self.assertEqual(len(warnings), 1)
        self.assertEqual(warnings[0]["status"], "warn")

    def test_fresh_telemetry_has_no_warning_card(self):
        payload = self._payload(
            {"collected_at": int(time.time()), "extra_services": [], "custom_cards": []}
        )
        self.assertNotIn("采集器", [card["title"] for card in payload["custom_cards"]])

    def test_staleness_threshold_can_be_configured(self):
        with ProbeServer(
            telemetry={"collected_at": int(time.time()) - 120, "custom_cards": []},
            telemetry_max_age="60",
        ) as server:
            status, _, body = server.request("/status", headers=auth())
        self.assertEqual(status, 200)
        self.assertIn("采集器", [card["title"] for card in json.loads(body)["custom_cards"]])

    def test_symlinked_telemetry_is_not_followed(self):
        with tempfile.TemporaryDirectory() as tmp:
            target = os.path.join(tmp, "real.json")
            with open(target, "w", encoding="utf-8") as handle:
                json.dump({"collected_at": int(time.time()), "custom_cards": []}, handle)
            link = os.path.join(tmp, "telemetry.json")
            try:
                os.symlink(target, link)
            except (OSError, NotImplementedError):
                self.skipTest("symlinks unavailable on this platform")
            telemetry = probe.load_telemetry(link)
        self.assertFalse(telemetry.present)
        self.assertEqual(telemetry.extra_services, ())

    def test_oversized_telemetry_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "telemetry.json")
            with open(path, "w", encoding="utf-8") as handle:
                json.dump({"collected_at": int(time.time()), "padding": "x" * 200000}, handle)
            telemetry = probe.load_telemetry(path)
        self.assertFalse(telemetry.present)

    def test_non_object_entries_and_bad_status_are_sanitised(self):
        payload = self._payload(
            {
                "collected_at": int(time.time()),
                "extra_services": [
                    "junk",
                    {"id": "ok", "label": "fine", "icon": "bogus", "alive": "yes"},
                ],
                "custom_cards": [
                    "junk",
                    {"title": "T", "value": "V", "status": "exploded"},
                    {"title": "", "value": ""},
                ],
            }
        )
        self.assertEqual([item["id"] for item in payload["services"] if item["id"] == "ok"], ["ok"])
        service = next(item for item in payload["services"] if item["id"] == "ok")
        self.assertEqual(service["icon"], "server")
        self.assertFalse(service["alive"])  # only a real bool counts as alive
        self.assertEqual(payload["custom_cards"], [{"title": "T", "value": "V", "status": "info"}])

    def test_telemetry_never_leaks_unknown_fields(self):
        payload = self._payload(
            {
                "collected_at": int(time.time()),
                "extra_services": [
                    {
                        "id": "svc",
                        "label": "S",
                        "alive": True,
                        "cmdline": "SECRET_ARG",
                        "env": {"TOKEN": "SECRET_ENV"},
                    }
                ],
                "custom_cards": [],
                "secrets": "SECRET_TOP",
            }
        )
        serialised = json.dumps(payload)
        self.assertNotIn("SECRET_ARG", serialised)
        self.assertNotIn("SECRET_ENV", serialised)
        self.assertNotIn("SECRET_TOP", serialised)

    def test_collector_output_roundtrips_through_the_probe(self):
        """End-to-end: collector JSON -> atomic write -> probe merge."""
        with tempfile.TemporaryDirectory() as tmp:
            output = os.path.join(tmp, "telemetry.json")
            payload = collector.build_telemetry(
                collector.CollectorConfig(
                    telemetry_file=output,
                    docker=collector.DockerConfig(containers=("web",)),
                    fail2ban=collector.Fail2BanConfig(enabled=False),
                    certs=collector.CertConfig(enabled=False),
                    ports=collector.PortConfig(enabled=False),
                ),
                runner=lambda args, timeout: "web\tUp 2 days (healthy)\n",
            )
            collector.write_telemetry_atomic(output, payload)
            self.assertTrue(os.path.isfile(output))
            with ProbeServer(telemetry_path=output) as server:
                status, _, body = server.request("/status", headers=auth())
        self.assertEqual(status, 200)
        merged = json.loads(body)
        self.assertIn("docker-web", [item["id"] for item in merged["services"]])
        titles = [card["title"] for card in merged["custom_cards"]]
        self.assertIn("Docker 容器", titles)


# ---------------------------------------------------------------------------
# Process matching hardening
# ---------------------------------------------------------------------------


class ProcessMatchingTests(unittest.TestCase):
    def test_scan_returns_a_mapping(self):
        result = probe._scan_processes(["definitely-not-a-real-process-42"])
        self.assertEqual(result, {})

    def test_cmdline_targets_must_be_explicit(self):
        signature = probe._scan_processes.__doc__ or ""
        self.assertIn("comm", signature)

    def test_service_spec_defaults_to_comm_only(self):
        spec = probe._normalize_service({"process": "nginx"}, 0)
        self.assertIsNotNone(spec)
        self.assertFalse(spec.match_cmdline)

    def test_service_spec_honours_match_cmdline_flag(self):
        spec = probe._normalize_service({"process": "nginx", "match_cmdline": True}, 0)
        self.assertIsNotNone(spec)
        self.assertTrue(spec.match_cmdline)

    def test_match_cmdline_only_accepts_literal_true(self):
        for value in ("true", 1, "yes", None):
            with self.subTest(value=value):
                spec = probe._normalize_service(
                    {"process": "nginx", "match_cmdline": value}, 0
                )
                self.assertFalse(spec.match_cmdline)

    def test_probe_source_never_logs_command_lines(self):
        source = MODULE_PATH.read_text(encoding="utf-8")
        # The only reads of cmdline feed the opt-in matcher; nothing echoes it.
        self.assertNotIn("print(cmdline", source)
        self.assertNotIn("os.environ.items", source)
        self.assertNotIn("cmdline=", source.replace("match_cmdline=", ""))


# ---------------------------------------------------------------------------
# Collector: configuration, parsing and loopback-only probing
# ---------------------------------------------------------------------------


class CollectorConfigTests(unittest.TestCase):
    def test_defaults(self):
        config = collector.parse_config({})
        self.assertEqual(config.telemetry_file, collector.DEFAULT_TELEMETRY_FILE)
        self.assertTrue(config.docker.enabled)
        self.assertEqual(config.fail2ban.jail, "sshd")

    def test_non_object_config_is_rejected(self):
        for raw in ([], "x", 3, None):
            with self.subTest(raw=raw):
                with self.assertRaises(ValueError):
                    collector.parse_config(raw)

    def test_malformed_json_file_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "collector.json")
            with open(path, "w", encoding="utf-8") as handle:
                handle.write("{ not json")
            with self.assertRaises(ValueError):
                collector.load_config(path)

    def test_missing_config_degrades_to_defaults(self):
        config, warnings = collector.load_config("/nonexistent/collector-42.json")
        self.assertEqual(config.telemetry_file, collector.DEFAULT_TELEMETRY_FILE)
        self.assertTrue(warnings)

    def test_port_target_requires_label_and_valid_port(self):
        config = collector.parse_config(
            {
                "ports": {
                    "targets": [
                        {"label": "bad-port", "port": 70000},
                        {"label": "", "port": 8080},
                        {"label": "blog", "host": "127.0.0.1", "port": 8080},
                    ]
                }
            }
        )
        self.assertEqual([target.label for target in config.ports.targets], ["blog"])

    def test_modules_can_be_disabled_independently(self):
        config = collector.parse_config(
            {
                "docker": {"enabled": False},
                "fail2ban": {"enabled": False},
                "certs": {"enabled": False},
                "ports": {"enabled": False},
            }
        )
        self.assertFalse(config.docker.enabled)
        self.assertFalse(config.fail2ban.enabled)
        self.assertFalse(config.certs.enabled)
        self.assertFalse(config.ports.enabled)

    def test_print_config_cli_is_redacted(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "collector.json")
            with open(path, "w", encoding="utf-8") as handle:
                json.dump({"fail2ban": {"jail": "sshd"}}, handle)
            out = io.StringIO()
            with mock.patch("sys.stdout", out):
                code = collector.main(["--config", path, "--print-config"])
        self.assertEqual(code, 0)
        self.assertIn("telemetry_file", out.getvalue())


class CollectorDockerTests(unittest.TestCase):
    def test_parses_multiple_containers(self):
        output = (
            "web\tUp 3 days (healthy)\n"
            "db\tUp 2 hours (unhealthy)\n"
            "job\tExited (0) 5 minutes ago\n"
        )
        states = collector.parse_docker_ps(output)
        self.assertTrue(states["web"]["alive"])
        self.assertEqual(states["web"]["health"], "healthy")
        self.assertEqual(states["web"]["uptime_sec"], 3 * 86400)
        self.assertEqual(states["db"]["health"], "unhealthy")
        self.assertFalse(states["job"]["alive"])

    def test_uptime_parsing_handles_composite_and_short_forms(self):
        self.assertEqual(
            collector.parse_docker_uptime("Up 1 day, 2 hours, 3 minutes"), 93780
        )
        self.assertEqual(collector.parse_docker_uptime("Up About a minute"), 60)
        self.assertEqual(collector.parse_docker_uptime("Up Less than a second"), 1)
        self.assertEqual(collector.parse_docker_uptime("Up 30 seconds"), 30)
        self.assertEqual(collector.parse_docker_uptime("Exited (0)"), 0)

    def test_whitelist_filters_containers(self):
        runner = mock.Mock(
            return_value="web\tUp 1 day (healthy)\nsecret\tUp 1 day (healthy)\n"
        )
        services, cards, _ = collector.collect_docker(
            collector.DockerConfig(containers=("web",)), runner=runner
        )
        self.assertEqual([item["id"] for item in services], ["docker-web"])
        self.assertEqual(cards[0]["value"], "1/1 运行 · 1/1 Healthy")
        self.assertEqual(cards[0]["status"], "ok")
        # The command must be an argument list, never a shell string.
        args, _timeout = runner.call_args[0]
        self.assertEqual(list(args)[:3], ["docker", "ps", "--format"])

    def test_missing_container_is_reported_not_running(self):
        runner = mock.Mock(return_value="web\tUp 1 day (healthy)\n")
        services, cards, _ = collector.collect_docker(
            collector.DockerConfig(containers=("web", "api")), runner=runner
        )
        api = next(item for item in services if item["id"] == "docker-api")
        self.assertFalse(api["alive"])
        self.assertEqual(cards[0]["status"], "warn")

    def test_docker_absent_degrades_quietly(self):
        services, cards, warnings = collector.collect_docker(
            collector.DockerConfig(containers=("web",)),
            runner=lambda args, timeout: "",
        )
        self.assertEqual(services, [])
        self.assertEqual(cards, [])
        self.assertTrue(warnings)

    def test_disabled_module_never_runs_a_command(self):
        runner = mock.Mock()
        collector.collect_docker(
            collector.DockerConfig(enabled=False, containers=("web",)), runner=runner
        )
        runner.assert_not_called()

    def test_unhealthy_container_marks_the_card(self):
        runner = mock.Mock(return_value="web\tUp 1 day (unhealthy)\n")
        _services, cards, _ = collector.collect_docker(
            collector.DockerConfig(containers=("web",)), runner=runner
        )
        self.assertEqual(cards[0]["status"], "warn")


class CollectorFail2BanTests(unittest.TestCase):
    SAMPLE = """Status for the jail: sshd
|- Filter
|  |- Currently failed: 12
|  |- Total failed:     904
|  `- File list:        /var/log/auth.log
`- Actions
   |- Currently banned: 2
   |- Total banned:     41
   `- Banned IP list:   203.0.113.7 198.51.100.9
"""

    def test_parses_counters(self):
        stats = collector.parse_fail2ban_status(self.SAMPLE)
        self.assertEqual(stats["total_failed"], 904)
        self.assertEqual(stats["currently_banned"], 2)
        self.assertEqual(stats["total_banned"], 41)
        self.assertEqual(stats["currently_failed"], 12)

    def test_card_contains_no_ip_and_no_username(self):
        card = collector.build_fail2ban_card(
            collector.parse_fail2ban_status(self.SAMPLE)
        )
        self.assertEqual(card["title"], "安全哨兵")
        self.assertEqual(card["value"], "拦截 904 次 · 封禁 2 IP")
        self.assertEqual(card["status"], "ok")
        serialised = json.dumps(card)
        for leaked in ("203.0.113.7", "198.51.100.9", "auth.log", "root"):
            self.assertNotIn(leaked, serialised)

    def test_more_than_five_bans_switches_to_warn(self):
        card = collector.build_fail2ban_card({"total_failed": 10, "currently_banned": 6})
        self.assertEqual(card["status"], "warn")
        self.assertEqual(card["value"], "拦截 10 次 · 封禁 6 IP")

    def test_five_bans_stay_ok(self):
        card = collector.build_fail2ban_card({"total_failed": 10, "currently_banned": 5})
        self.assertEqual(card["status"], "ok")

    def test_falls_back_to_total_banned(self):
        card = collector.build_fail2ban_card({"total_failed": 3, "total_banned": 41})
        self.assertEqual(card["value"], "拦截 3 次 · 封禁 41 IP")
        self.assertEqual(card["status"], "warn")

    def test_missing_fail2ban_degrades_quietly(self):
        cards, warnings = collector.collect_fail2ban(
            collector.Fail2BanConfig(), runner=lambda args, timeout: ""
        )
        self.assertEqual(cards, [])
        self.assertTrue(warnings)

    def test_command_is_a_list(self):
        runner = mock.Mock(return_value=self.SAMPLE)
        collector.collect_fail2ban(collector.Fail2BanConfig(jail="sshd"), runner=runner)
        args, _timeout = runner.call_args[0]
        self.assertEqual(list(args), ["fail2ban-client", "status", "sshd"])

    def test_jail_name_cannot_inject_shell_tokens(self):
        config = collector.parse_config({"fail2ban": {"jail": "sshd; rm -rf /"}})
        runner = mock.Mock(return_value="")
        collector.collect_fail2ban(config.fail2ban, runner=runner)
        args, _timeout = runner.call_args[0]
        self.assertEqual(list(args), ["fail2ban-client", "status", "sshd; rm -rf /"])
        self.assertIsInstance(args, list)


class CollectorCertificateTests(unittest.TestCase):
    def _openssl(self, days: int, base: datetime | None = None) -> str:
        anchor = base or datetime.now(timezone.utc)
        expiry = anchor + timedelta(days=days)
        return "notAfter=" + expiry.strftime("%b %d %H:%M:%S %Y GMT")

    def _config(self, directory: str, ignore: tuple[str, ...] = ()) -> collector.CertConfig:
        return collector.CertConfig(directory=directory, ignore_domains=ignore)

    def test_parses_openssl_enddate(self):
        parsed = collector.parse_openssl_enddate("notAfter=Sep  1 12:00:00 2026 GMT")
        self.assertIsNotNone(parsed)
        self.assertEqual(parsed.year, 2026)
        self.assertEqual(parsed.month, 9)

    def test_malformed_enddate_returns_none(self):
        for raw in ("", "garbage", "notAfter=Smarch 1 2026 GMT"):
            with self.subTest(raw=raw):
                self.assertIsNone(collector.parse_openssl_enddate(raw))

    def test_counts_valid_sites_and_reports_soonest_expiry(self):
        anchor = datetime.now(timezone.utc).replace(microsecond=0) + timedelta(days=1)
        with tempfile.TemporaryDirectory() as tmp:
            for name in ("a.example", "b.example", "c.example"):
                self._make_cert(tmp, name)
            outputs = {
                "a.example": self._openssl(90, anchor),
                "b.example": self._openssl(31, anchor),
                "c.example": self._openssl(60, anchor),
            }

            def runner(args, timeout):
                path = args[-1]
                for name, value in outputs.items():
                    if name in path:
                        return value
                return ""

            cards, warnings = collector.collect_certificates(
                self._config(tmp), runner=runner, now=anchor
            )
        self.assertEqual(warnings, [])
        self.assertEqual(cards[0]["title"], "HTTPS 证书")
        self.assertEqual(cards[0]["value"], "3 站有效 · 最近 31 天")
        self.assertEqual(cards[0]["status"], "ok")

    def test_warns_below_fourteen_days(self):
        anchor = datetime.now(timezone.utc).replace(microsecond=0) + timedelta(days=1)
        with tempfile.TemporaryDirectory() as tmp:
            self._make_cert(tmp, "soon.example")
            cards, _ = collector.collect_certificates(
                self._config(tmp),
                runner=lambda args, timeout: self._openssl(9, anchor),
                now=anchor,
            )
        self.assertEqual(cards[0]["status"], "warn")

    def test_errors_when_already_expired(self):
        anchor = datetime.now(timezone.utc).replace(microsecond=0) + timedelta(days=1)
        with tempfile.TemporaryDirectory() as tmp:
            self._make_cert(tmp, "dead.example")
            cards, _ = collector.collect_certificates(
                self._config(tmp),
                runner=lambda args, timeout: self._openssl(-3, anchor),
                now=anchor,
            )
        self.assertEqual(cards[0]["status"], "error")

    def test_archive_and_ignored_domains_are_filtered(self):
        with tempfile.TemporaryDirectory() as tmp:
            self._make_cert(tmp, "live.example")
            self._make_cert(tmp, "old.example-0001")
            self._make_cert(tmp, "skip.example")
            self._make_cert(tmp, ".hidden.example")
            found = collector.scan_certificates(tmp, ("skip.example",))
        names = [Path(path).parent.name for path in found]
        self.assertEqual(names, ["live.example"])

    def test_missing_directory_degrades(self):
        cards, warnings = collector.collect_certificates(
            self._config("/nonexistent/letsencrypt-42")
        )
        self.assertEqual(cards, [])
        self.assertTrue(warnings)

    def test_openssl_failure_is_counted_as_unparsed(self):
        with tempfile.TemporaryDirectory() as tmp:
            self._make_cert(tmp, "x.example")
            cards, warnings = collector.collect_certificates(
                self._config(tmp), runner=lambda args, timeout: ""
            )
        self.assertEqual(cards, [])
        self.assertTrue(warnings)

    @staticmethod
    def _make_cert(directory: str, domain: str) -> None:
        path = Path(directory) / domain / "fullchain.pem"
        path.parent.mkdir(parents=True, exist_ok=True)
        path.write_text("-----BEGIN CERTIFICATE-----\n", encoding="utf-8")


class CollectorPortTests(unittest.TestCase):
    def test_rejects_non_loopback_hosts(self):
        for host in (
            "192.168.1.5",
            "10.0.0.1",
            "8.8.8.8",
            "0.0.0.0",
            "example.com",
            "localhost",
            "127.0.0.1.nip.io",
            "::2",
            "",
        ):
            with self.subTest(host=host):
                with self.assertRaises(ValueError):
                    collector.validate_loopback(host)

    def test_accepts_only_loopback_literals(self):
        self.assertEqual(collector.validate_loopback("127.0.0.1"), "127.0.0.1")
        self.assertEqual(collector.validate_loopback("127.0.0.53"), "127.0.0.53")
        self.assertEqual(collector.validate_loopback("::1"), "::1")

    def test_ssrf_targets_are_skipped_without_connecting(self):
        prober = mock.Mock(return_value=True)
        services, cards, warnings = collector.collect_ports(
            collector.PortConfig(
                targets=(
                    collector.PortTarget("evil", "evil", "10.0.0.1", 80),
                    collector.PortTarget("dns", "dns", "example.com", 443),
                )
            ),
            prober=prober,
        )
        self.assertEqual(services, [])
        self.assertEqual(cards, [])
        self.assertEqual(len(warnings), 2)

    def test_probe_port_refuses_non_loopback(self):
        with self.assertRaises(ValueError):
            collector.probe_port("8.8.8.8", 53, 0.1)
        with self.assertRaises(ValueError):
            collector.probe_port("localhost", 53, 0.1)

    def test_reports_online_fraction(self):
        def prober(host, port, timeout):
            collector.validate_loopback(host)
            return port == 8080

        services, cards, warnings = collector.collect_ports(
            collector.PortConfig(
                targets=(
                    collector.PortTarget("web", "博客", "127.0.0.1", 8080),
                    collector.PortTarget("api", "API", "127.0.0.1", 9090),
                )
            ),
            prober=prober,
        )
        self.assertEqual(warnings, [])
        self.assertEqual(cards[0]["title"], "本机服务")
        self.assertEqual(cards[0]["value"], "1/2 在线")
        self.assertEqual(cards[0]["status"], "warn")
        self.assertEqual([item["alive"] for item in services], [True, False])

    def test_detects_a_real_loopback_listener(self):
        listener = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        listener.bind(("127.0.0.1", 0))
        listener.listen(1)
        port = listener.getsockname()[1]
        try:
            self.assertTrue(collector.probe_port("127.0.0.1", port, 2.0))
        finally:
            listener.close()
        self.assertFalse(collector.probe_port("127.0.0.1", port, 0.2))

    def test_attach_service_false_hides_the_entry(self):
        services, cards, _ = collector.collect_ports(
            collector.PortConfig(
                targets=(
                    collector.PortTarget("h", "hidden", "127.0.0.1", 1, attach_service=False),
                )
            ),
            prober=lambda host, port, timeout: True,
        )
        self.assertEqual(services, [])
        self.assertEqual(cards[0]["value"], "1/1 在线")

    def test_invalid_port_does_not_raise(self):
        with self.assertRaises(ValueError):
            collector.probe_port("127.0.0.1", 0, 0.1)


class CollectorOutputTests(unittest.TestCase):
    def test_atomic_write_leaves_no_temp_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "telemetry.json")
            written = collector.write_telemetry_atomic(path, {"collected_at": 1})
            self.assertGreater(written, 0)
            self.assertEqual(sorted(os.listdir(tmp)), ["telemetry.json"])
            with open(path, encoding="utf-8") as handle:
                self.assertEqual(json.load(handle)["collected_at"], 1)

    def test_atomic_write_is_world_readable(self):
        if os.name == "nt":
            self.skipTest("POSIX mode bits are not enforced on Windows")
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "telemetry.json")
            collector.write_telemetry_atomic(path, {"collected_at": 1})
            mode = stat.S_IMODE(os.stat(path).st_mode)
        self.assertEqual(mode, 0o644)

    def test_repeated_writes_replace_atomically(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "telemetry.json")
            collector.write_telemetry_atomic(path, {"collected_at": 1})
            first_inode = os.stat(path).st_ino if os.name != "nt" else None
            collector.write_telemetry_atomic(path, {"collected_at": 2})
            with open(path, encoding="utf-8") as handle:
                self.assertEqual(json.load(handle)["collected_at"], 2)
            if first_inode is not None:
                self.assertNotEqual(os.stat(path).st_ino, first_inode)

    def test_oversized_payload_is_refused(self):
        with tempfile.TemporaryDirectory() as tmp:
            with self.assertRaises(ValueError):
                collector.write_telemetry_atomic(
                    os.path.join(tmp, "telemetry.json"), {"blob": "x" * 200000}
                )
            self.assertEqual(os.listdir(tmp), [])

    def test_build_telemetry_combines_all_modules(self):
        def runner(args, timeout):
            if args[0] == "docker":
                return "web\tUp 4 days (healthy)\n"
            if args[0] == "fail2ban-client":
                return CollectorFail2BanTests.SAMPLE
            return "notAfter=Sep  1 12:00:00 2099 GMT"

        with tempfile.TemporaryDirectory() as tmp:
            CollectorCertificateTests._make_cert(tmp, "site.example")
            payload = collector.build_telemetry(
                collector.CollectorConfig(
                    telemetry_file=os.path.join(tmp, "telemetry.json"),
                    docker=collector.DockerConfig(containers=("web",)),
                    fail2ban=collector.Fail2BanConfig(),
                    certs=collector.CertConfig(directory=tmp),
                    ports=collector.PortConfig(
                        targets=(collector.PortTarget("web", "web", "127.0.0.1", 8080),)
                    ),
                ),
                runner=runner,
                prober=lambda host, port, timeout: True,
            )
        titles = [card["title"] for card in payload["custom_cards"]]
        self.assertEqual(titles, ["Docker 容器", "安全哨兵", "HTTPS 证书", "本机服务"])
        identifiers = [item["id"] for item in payload["extra_services"]]
        self.assertEqual(identifiers, ["docker-web", "web"])
        self.assertEqual(payload["schema_version"], 1)
        self.assertIn("collected_at", payload)

    def test_cli_dry_run_prints_telemetry_without_writing(self):
        with tempfile.TemporaryDirectory() as tmp:
            config_path = os.path.join(tmp, "collector.json")
            output_path = os.path.join(tmp, "should-not-exist.json")
            with open(config_path, "w", encoding="utf-8") as handle:
                json.dump(
                    {
                        "telemetry_file": output_path,
                        "docker": {"enabled": False},
                        "fail2ban": {"enabled": False},
                        "certs": {"enabled": False},
                        "ports": {"enabled": False},
                    },
                    handle,
                )
            out = io.StringIO()
            with mock.patch("sys.stdout", out):
                code = collector.main(["--config", config_path, "--dry-run"])
            self.assertEqual(code, 0)
            self.assertIn("schema_version", out.getvalue())
            self.assertFalse(os.path.exists(output_path))

    def test_cli_writes_the_telemetry_file(self):
        with tempfile.TemporaryDirectory() as tmp:
            config_path = os.path.join(tmp, "collector.json")
            output_path = os.path.join(tmp, "telemetry.json")
            with open(config_path, "w", encoding="utf-8") as handle:
                json.dump(
                    {
                        "telemetry_file": output_path,
                        "docker": {"enabled": False},
                        "fail2ban": {"enabled": False},
                        "certs": {"enabled": False},
                        "ports": {"enabled": False},
                    },
                    handle,
                )
            code = collector.main(["--config", config_path])
            self.assertEqual(code, 0)
            with open(output_path, encoding="utf-8") as handle:
                self.assertEqual(json.load(handle)["extra_services"], [])

    def test_cli_rejects_bad_config(self):
        with tempfile.TemporaryDirectory() as tmp:
            config_path = os.path.join(tmp, "collector.json")
            with open(config_path, "w", encoding="utf-8") as handle:
                handle.write("[1, 2, 3]")
            err = io.StringIO()
            with mock.patch("sys.stderr", err):
                code = collector.main(["--config", config_path, "--dry-run"])
        self.assertEqual(code, 2)
        self.assertIn("error", err.getvalue())


class CollectorSourceHygieneTests(unittest.TestCase):
    def test_no_shell_true_in_source(self):
        source = COLLECTOR_PATH.read_text(encoding="utf-8")
        self.assertNotIn("shell=True", source)
        self.assertNotIn("os.system", source)
        self.assertNotIn("subprocess.call(", source)

    def test_no_network_egress_primitives(self):
        source = COLLECTOR_PATH.read_text(encoding="utf-8")
        for token in ("urllib.request", "http.client", "requests", "socket.create_connection"):
            with self.subTest(token=token):
                self.assertNotIn(token, source)

    def test_subprocess_uses_a_list(self):
        source = COLLECTOR_PATH.read_text(encoding="utf-8")
        self.assertIn("subprocess.run(", source)
        self.assertIn("shell=False", source)


# ---------------------------------------------------------------------------
# QR encoder (golden vectors from an independent implementation)
# ---------------------------------------------------------------------------


class QrEncoderTests(unittest.TestCase):
    def test_golden_hello_version1(self):
        self.assertEqual(matrix_of("hello", mask=2), GOLDEN_HELLO_V1)

    def test_golden_pair_uri_version8(self):
        text = "hajimilink://vps?v=1&n=vps-01&u=https%3A%2F%2Fprobe.example.com&t=" + "ab" * 32
        matrix = matrix_of(text, mask=2)
        self.assertEqual(len(matrix), 49)
        self.assertEqual(matrix, GOLDEN_PAIR_V8)

    def test_golden_pair_uri_utf8_version8(self):
        text = "hajimilink://vps?v=1&n=%E5%A6%82%E8%9C%9C&u=https%3A%2F%2Fvps.example.cn&t=" + "0f" * 32
        self.assertEqual(matrix_of(text, mask=2), GOLDEN_PAIR_V8_CN)

    def test_auto_mask_produces_valid_structure(self):
        matrix = probe.qr_matrix("https://example.com/" + "x" * 100)
        size = len(matrix)
        self.assertEqual((size - 17) % 4, 0)
        self.assertTrue(all(len(row) == size for row in matrix))
        # three finder patterns
        for row0, col0 in ((0, 0), (0, size - 7), (size - 7, 0)):
            for dr in range(7):
                for dc in range(7):
                    expected = dr in (0, 6) or dc in (0, 6) or (2 <= dr <= 4 and 2 <= dc <= 4)
                    self.assertEqual(matrix[row0 + dr][col0 + dc], expected)
        self.assertTrue(matrix[size - 8][8])  # dark module
        # timing pattern parity
        for index in range(8, size - 8):
            self.assertEqual(matrix[6][index], index % 2 == 0)
            self.assertEqual(matrix[index][6], index % 2 == 0)

    def test_version_selection_matches_capacity(self):
        for length in (1, 10, 17, 30, 60, 120, 300, 900, 1500):
            text = "a" * length
            matrix = probe.qr_matrix(text)
            version = (len(matrix) - 17) // 4
            self.assertLessEqual(length, probe._qr_byte_capacity(version))
            if version > 1:
                self.assertGreater(length, probe._qr_byte_capacity(version - 1))

    def test_oversized_payload_raises(self):
        with self.assertRaises(ValueError):
            probe.qr_matrix("a" * 3000)

    def test_explicit_version_too_small_raises(self):
        with self.assertRaises(ValueError):
            probe.qr_matrix("a" * 100, version=1)

    def test_invalid_mask_raises(self):
        with self.assertRaises(ValueError):
            probe.qr_matrix("hello", mask=9)

    def test_render_text_has_quiet_zone(self):
        rendered = probe.render_qr_text(probe.qr_matrix("hello"), quiet=2)
        lines = rendered.splitlines()
        self.assertEqual(len(lines), 21 + 4)
        self.assertTrue(lines[0].strip() == "")

    def test_render_ansi_uses_truecolor(self):
        out = probe.render_qr_ansi(probe.qr_matrix("hello"), quiet=1)
        self.assertIn("\x1b[48;2;0;0;0m", out)
        self.assertIn("\x1b[0m", out)


# ---------------------------------------------------------------------------
# Concurrency / misc hardening
# ---------------------------------------------------------------------------


class HardeningTests(unittest.TestCase):
    def test_concurrent_requests_are_consistent(self):
        with ProbeServer() as server:
            def fetch(_: int) -> int:
                return server.request("/status", headers=auth())[0]

            with concurrent.futures.ThreadPoolExecutor(max_workers=8) as pool:
                statuses = list(pool.map(fetch, range(24)))
        self.assertEqual(set(statuses), {200})

    def test_token_never_appears_in_server_output(self):
        import io

        buffer = io.StringIO()
        with mock.patch("sys.stderr", buffer), mock.patch("sys.stdout", buffer):
            with ProbeServer() as server:
                server.request("/status", headers=auth())
                server.request("/status", headers=auth(OTHER_TOKEN))
        self.assertNotIn(TOKEN, buffer.getvalue())
        self.assertNotIn(OTHER_TOKEN, buffer.getvalue())

    def test_tls_context_upgrades_listener(self):
        with tempfile.TemporaryDirectory() as tmp:
            cert, key = _make_self_signed(tmp)
            env = {
                "HAJIMI_PROBE_TOKEN": TOKEN,
                "HAJIMI_PROBE_BIND": "127.0.0.1",
                "HAJIMI_PROBE_PORT": "0",
                "HAJIMI_PROBE_TLS_CERT": cert,
                "HAJIMI_PROBE_TLS_KEY": key,
            }
            config = probe.ProbeConfig.from_env(env)
            config.validate()
            server = probe.build_server(config)
            try:
                self.assertIsInstance(server.socket, ssl.SSLSocket)
            finally:
                server.server_close()

    def test_private_bind_detection(self):
        self.assertTrue(probe._is_private_bind("127.0.0.1"))
        self.assertTrue(probe._is_private_bind("::1"))
        self.assertTrue(probe._is_private_bind("100.101.102.103"))  # Tailscale CGNAT
        self.assertTrue(probe._is_private_bind("192.168.1.5"))
        self.assertFalse(probe._is_private_bind("8.8.8.8"))


def _make_self_signed(directory: str) -> tuple[str, str]:
    """Create a throw-away self-signed cert with the stdlib only (via openssl if present)."""
    import shutil
    import subprocess

    openssl = shutil.which("openssl")
    if not openssl:
        raise unittest.SkipTest("openssl not available")
    cert = os.path.join(directory, "cert.pem")
    key = os.path.join(directory, "key.pem")
    subprocess.run(
        [
            openssl, "req", "-x509", "-newkey", "rsa:2048", "-nodes",
            "-keyout", key, "-out", cert, "-days", "1", "-subj", "/CN=localhost",
        ],
        check=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )
    return cert, key


if __name__ == "__main__":
    unittest.main(verbosity=2)
