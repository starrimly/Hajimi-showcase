#!/usr/bin/env python3
"""
Hajimi VPS read-only heartbeat probe (protocol v3, Python 3 standard library only).

Security model
--------------
* Read-only HTTP surface: only ``GET /status`` and ``GET /health`` are served.
  Every other method gets ``405``; unknown paths get ``404``.
* No file writes, no shell execution, no third-party imports.
* Every response carries ``X-Content-Type-Options: nosniff``, ``X-Frame-Options:
  DENY``, ``Cache-Control: no-store``, ``Referrer-Policy: no-referrer`` and
  ``Content-Security-Policy: default-src 'none'``; no CORS header is ever sent.
* Requests carrying an ``Origin`` header are rejected with ``403``.
* A mandatory bearer token (``HAJIMI_PROBE_TOKEN``, >= 16 chars) is compared in
  constant time. An optional HMAC-SHA256 signature (``HAJIMI_PROBE_HMAC_SECRET``)
  is also compared with ``hmac.compare_digest``.
* Token and authorization headers are never logged.
* Per-client rate limiting plus an auth-failure punishment lock live in bounded
  in-memory dictionaries; process matching defaults to exact ``/proc/<pid>/comm``.
* A separate unprivileged collector (``hajimi_vps_collector.py``) writes a
  pre-sanitised telemetry snapshot, so this process needs no Docker socket, no
  log access and no TLS private key read permission.
* Native HTTPS is supported through ``HAJIMI_PROBE_TLS_CERT`` +
  ``HAJIMI_PROBE_TLS_KEY``; otherwise bind to ``127.0.0.1`` (Nginx front) or a
  Tailscale/WireGuard address.

CLI helpers
-----------
    python3 hajimi_vps_probe.py --generate-token
    python3 hajimi_vps_probe.py --print-qr --public-url https://vps.example.com

Environment
-----------
``HAJIMI_PROBE_TOKEN``          required, >= 16 chars, use 256-bit random hex
``HAJIMI_PROBE_HMAC_SECRET``    optional, >= 16 chars (>= 32 when forced)
``HAJIMI_PROBE_REQUIRE_HMAC``   ``1`` forces HMAC with a >= 32 char secret
``HAJIMI_PROBE_TRUST_PROXY``    ``1`` trusts ``X-Real-IP`` (Nginx only)
``HAJIMI_PROBE_RATE_LIMIT``     requests per client per minute, default 60
``HAJIMI_PROBE_HMAC_WINDOW``    timestamp tolerance seconds, default 60
``HAJIMI_PROBE_BIND``           default ``127.0.0.1``
``HAJIMI_PROBE_PORT``           default ``9108``
``HAJIMI_PROBE_NODE_NAME``      default system hostname
``HAJIMI_PROBE_PROCESSES``      comma separated process names
``HAJIMI_PROBE_SERVICES_JSON``  JSON array of service descriptors
``HAJIMI_PROBE_SERVICES``       compact ``id:label:icon:process,...`` form
``HAJIMI_PROBE_CUSTOM_CARDS_FILE`` default ``/var/lib/hajimi-probe/custom_cards.json``
``HAJIMI_PROBE_TELEMETRY_FILE`` default ``/var/lib/hajimi-probe/telemetry.json``
``HAJIMI_PROBE_TELEMETRY_MAX_AGE`` default ``600`` seconds before stale warning
``HAJIMI_PROBE_TLS_CERT``       PEM certificate path (native HTTPS)
``HAJIMI_PROBE_TLS_KEY``        PEM private key path (native HTTPS)
"""

from __future__ import annotations

import argparse
import hashlib
import hmac
import ipaddress
import json
import os
import re
import secrets
import shutil
import socket
import ssl
import stat
import sys
import threading
import time
from collections import deque
from dataclasses import dataclass
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Iterable, Sequence
from urllib.parse import parse_qs, quote, urlsplit

PROTOCOL_VERSION = 3
MAX_CARDS = 20
MAX_SERVICES = 32
MAX_CARD_TITLE = 64
MAX_CARD_VALUE = 96
MAX_CARDS_FILE_BYTES = 64 * 1024
MAX_TELEMETRY_FILE_BYTES = 128 * 1024
MAX_PROCESS_ENTRIES = 32
MIN_SECRET_LENGTH = 16
MIN_HMAC_SECRET_LENGTH = 32
DEFAULT_HMAC_WINDOW_SEC = 60
DEFAULT_RATE_LIMIT = 60
DEFAULT_TELEMETRY_MAX_AGE = 600
MAX_TRACKED_CLIENTS = 2048
RATE_WINDOW_SEC = 60.0
AUTH_FAILURE_THRESHOLD = 10
AUTH_LOCKOUT_SEC = 300.0
ALLOWED_ICONS = ("bot", "server", "script", "globe", "cpu")
ALLOWED_CARD_STATUS = ("ok", "warn", "error", "info")
DEFAULT_PROCESSES = ("dsh-agent", "fun-bot")
DEFAULT_CARDS_FILE = "/var/lib/hajimi-probe/custom_cards.json"
DEFAULT_TELEMETRY_FILE = "/var/lib/hajimi-probe/telemetry.json"

SECURITY_HEADERS = (
    ("X-Content-Type-Options", "nosniff"),
    ("X-Frame-Options", "DENY"),
    ("Referrer-Policy", "no-referrer"),
    ("Content-Security-Policy", "default-src 'none'"),
)

_LOOPBACK_HOSTS = {"127.0.0.1", "::1", "localhost"}


# ---------------------------------------------------------------------------
# Configuration
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class ServiceSpec:
    """A read-only service descriptor rendered by the mobile dashboard."""

    id: str
    label: str
    icon: str
    process: str
    match_cmdline: bool = False


@dataclass(frozen=True)
class ProbeConfig:
    token: str
    hmac_secret: str = ""
    bind_host: str = "127.0.0.1"
    bind_port: int = 9108
    node_name: str = ""
    processes: tuple[str, ...] = DEFAULT_PROCESSES
    services: tuple[ServiceSpec, ...] = ()
    custom_cards_file: str = DEFAULT_CARDS_FILE
    telemetry_file: str = DEFAULT_TELEMETRY_FILE
    telemetry_max_age: int = DEFAULT_TELEMETRY_MAX_AGE
    require_hmac: bool = False
    trust_proxy: bool = False
    rate_limit: int = DEFAULT_RATE_LIMIT
    hmac_window: int = DEFAULT_HMAC_WINDOW_SEC
    tls_cert: str = ""
    tls_key: str = ""

    @classmethod
    def from_env(cls, env: dict[str, str] | None = None) -> "ProbeConfig":
        source = os.environ if env is None else env
        token = source.get("HAJIMI_PROBE_TOKEN", "").strip()
        hmac_secret = source.get("HAJIMI_PROBE_HMAC_SECRET", "").strip()
        bind_host = source.get("HAJIMI_PROBE_BIND", "127.0.0.1").strip() or "127.0.0.1"
        raw_port = source.get("HAJIMI_PROBE_PORT", "9108").strip() or "9108"
        try:
            bind_port = int(raw_port)
        except ValueError as exc:
            raise ValueError(f"HAJIMI_PROBE_PORT is not an integer: {raw_port!r}") from exc
        if not 0 <= bind_port <= 65535:
            raise ValueError("HAJIMI_PROBE_PORT must be between 0 and 65535")
        node_name = source.get("HAJIMI_PROBE_NODE_NAME", "").strip() or socket.gethostname()
        processes = _parse_process_list(source.get("HAJIMI_PROBE_PROCESSES", ""))
        services = parse_services(
            services_json=source.get("HAJIMI_PROBE_SERVICES_JSON", ""),
            services_compact=source.get("HAJIMI_PROBE_SERVICES", ""),
            processes=processes,
        )
        cards_file = (
            source.get("HAJIMI_PROBE_CUSTOM_CARDS_FILE", "").strip() or DEFAULT_CARDS_FILE
        )
        telemetry_file = (
            source.get("HAJIMI_PROBE_TELEMETRY_FILE", "").strip() or DEFAULT_TELEMETRY_FILE
        )
        return cls(
            token=token,
            hmac_secret=hmac_secret,
            bind_host=bind_host,
            bind_port=bind_port,
            node_name=node_name,
            processes=processes,
            services=services,
            custom_cards_file=cards_file,
            telemetry_file=telemetry_file,
            telemetry_max_age=_parse_positive_int(
                source.get("HAJIMI_PROBE_TELEMETRY_MAX_AGE", ""), DEFAULT_TELEMETRY_MAX_AGE
            ),
            require_hmac=_env_flag(source.get("HAJIMI_PROBE_REQUIRE_HMAC", "")),
            trust_proxy=_env_flag(source.get("HAJIMI_PROBE_TRUST_PROXY", "")),
            rate_limit=_parse_positive_int(
                source.get("HAJIMI_PROBE_RATE_LIMIT", ""), DEFAULT_RATE_LIMIT
            ),
            hmac_window=_parse_positive_int(
                source.get("HAJIMI_PROBE_HMAC_WINDOW", ""), DEFAULT_HMAC_WINDOW_SEC
            ),
            tls_cert=source.get("HAJIMI_PROBE_TLS_CERT", "").strip(),
            tls_key=source.get("HAJIMI_PROBE_TLS_KEY", "").strip(),
        )

    def validate(self) -> None:
        validate_token(self.token)
        if self.require_hmac:
            if not self.hmac_secret:
                raise ValueError(
                    "HAJIMI_PROBE_REQUIRE_HMAC=1 requires HAJIMI_PROBE_HMAC_SECRET"
                )
            if len(self.hmac_secret) < MIN_HMAC_SECRET_LENGTH:
                raise ValueError(
                    "HAJIMI_PROBE_REQUIRE_HMAC=1 requires an HMAC secret of at least "
                    f"{MIN_HMAC_SECRET_LENGTH} characters"
                )
        elif self.hmac_secret and len(self.hmac_secret) < MIN_SECRET_LENGTH:
            raise ValueError(
                f"HAJIMI_PROBE_HMAC_SECRET must be at least {MIN_SECRET_LENGTH} characters"
            )
        if bool(self.tls_cert) != bool(self.tls_key):
            raise ValueError(
                "HAJIMI_PROBE_TLS_CERT and HAJIMI_PROBE_TLS_KEY must be provided together"
            )


def _env_flag(raw: str) -> bool:
    return (raw or "").strip().lower() in ("1", "true", "yes", "on")


def _parse_positive_int(raw: str, fallback: int) -> int:
    try:
        value = int((raw or "").strip())
    except (TypeError, ValueError):
        return fallback
    return value if value > 0 else fallback


def validate_token(token: str) -> None:
    """Reject missing or weak bearer tokens (defence against accidental deploys)."""
    if not token:
        raise ValueError("Refusing to start without HAJIMI_PROBE_TOKEN")
    if len(token) < MIN_SECRET_LENGTH:
        raise ValueError(
            f"HAJIMI_PROBE_TOKEN must be at least {MIN_SECRET_LENGTH} characters "
            "(use --generate-token for a 256-bit token)"
        )
    if any(ch.isspace() for ch in token):
        raise ValueError("HAJIMI_PROBE_TOKEN must not contain whitespace")


def _parse_process_list(raw: str) -> tuple[str, ...]:
    names: list[str] = []
    for item in (raw or "").split(","):
        name = item.strip()
        if not name or name in names:
            continue
        names.append(name[:128])
        if len(names) >= MAX_PROCESS_ENTRIES:
            break
    return tuple(names) if names else DEFAULT_PROCESSES


def _slugify(value: str, fallback: str = "service") -> str:
    slug = re.sub(r"[^a-z0-9]+", "-", value.lower()).strip("-")
    return (slug or fallback)[:32]


def _clip(value: object, limit: int) -> str:
    text = value if isinstance(value, str) else str(value)
    return text.strip()[:limit]


def _normalize_service(raw: object, index: int) -> ServiceSpec | None:
    if not isinstance(raw, dict):
        return None
    process = _clip(raw.get("process", ""), 128)
    service_id = _clip(raw.get("id", ""), 32) or _slugify(process, f"service-{index + 1}")
    label = _clip(raw.get("label", ""), 40) or service_id
    icon = _clip(raw.get("icon", ""), 16).lower()
    if icon not in ALLOWED_ICONS:
        icon = "server"
    if not process:
        return None
    # ``match_cmdline`` is strictly opt-in: the default exact ``comm`` match
    # avoids false positives from secrets that happen to appear in argv.
    match_cmdline = raw.get("match_cmdline") is True
    return ServiceSpec(
        id=service_id,
        label=label,
        icon=icon,
        process=process,
        match_cmdline=match_cmdline,
    )


def _parse_services_json(raw: str) -> list[ServiceSpec]:
    if not raw.strip():
        return []
    try:
        decoded = json.loads(raw)
    except (ValueError, TypeError):
        return []
    if not isinstance(decoded, list):
        return []
    services: list[ServiceSpec] = []
    for index, item in enumerate(decoded[:MAX_SERVICES]):
        spec = _normalize_service(item, index)
        if spec is not None:
            services.append(spec)
    return services


def _parse_services_compact(raw: str) -> list[ServiceSpec]:
    """Parse ``id:label:icon:process,id:label:icon:process``.

    The label may itself contain ``:`` because the trailing two fields are split
    from the right.
    """
    services: list[ServiceSpec] = []
    for index, chunk in enumerate(raw.split(",")):
        if len(services) >= MAX_SERVICES:
            break
        entry = chunk.strip()
        if not entry:
            continue
        head, _, process = entry.rpartition(":")
        head, _, icon = head.rpartition(":")
        service_id, _, label = head.partition(":")
        spec = _normalize_service(
            {
                "id": service_id or label or process,
                "label": label or service_id or process,
                "icon": icon,
                "process": process,
            },
            index,
        )
        if spec is not None:
            services.append(spec)
    return services


def parse_services(
    services_json: str = "",
    services_compact: str = "",
    processes: Sequence[str] = DEFAULT_PROCESSES,
) -> tuple[ServiceSpec, ...]:
    """Build service descriptors from env config, falling back to processes."""
    services = _parse_services_json(services_json)
    if not services:
        services = _parse_services_compact(services_compact)
    if not services:
        services = [
            ServiceSpec(id=_slugify(name, f"service-{index + 1}"), label=name, icon="server", process=name)
            for index, name in enumerate(processes[:MAX_SERVICES])
        ]
    return tuple(services[:MAX_SERVICES])


# ---------------------------------------------------------------------------
# Read-only system metrics
# ---------------------------------------------------------------------------


def read_system_uptime_sec() -> int:
    try:
        return max(0, int(float(Path("/proc/uptime").read_text(encoding="utf-8").split()[0])))
    except (OSError, ValueError, IndexError):
        return 0


def read_load_1m() -> float:
    try:
        return round(float(os.getloadavg()[0]), 2)
    except (OSError, AttributeError, ValueError):
        return 0.0


def _read_meminfo() -> dict[str, int]:
    info: dict[str, int] = {}
    text = Path("/proc/meminfo").read_text(encoding="utf-8")
    for line in text.splitlines():
        parts = line.split()
        if len(parts) >= 2 and parts[1].isdigit():
            info[parts[0].rstrip(":")] = int(parts[1])
    return info


def read_mem_pct() -> float:
    """Used memory percentage, one decimal; ``0.0`` where /proc is unavailable."""
    try:
        info = _read_meminfo()
        total = info.get("MemTotal", 0)
        if total <= 0:
            return 0.0
        available = info.get("MemAvailable")
        if available is None:
            available = (
                info.get("MemFree", 0)
                + info.get("Buffers", 0)
                + info.get("Cached", 0)
                + info.get("SReclaimable", 0)
                - info.get("Shmem", 0)
            )
        used = max(0, min(total, total - max(0, available)))
        return round(min(100.0, used * 100.0 / total), 1)
    except (OSError, ValueError, ZeroDivisionError):
        return 0.0


def read_disk_pct(path: str | None = None) -> float:
    """Root filesystem usage percentage, one decimal, cross-platform."""
    target = path or os.path.abspath(os.sep)
    try:
        usage = shutil.disk_usage(target)
        if usage.total <= 0:
            return 0.0
        return round(min(100.0, usage.used * 100.0 / usage.total), 1)
    except (OSError, ValueError, ZeroDivisionError):
        pass
    try:
        st = os.statvfs(target)  # type: ignore[attr-defined]
        blocks = st.f_blocks
        if blocks <= 0:
            return 0.0
        used = (blocks - st.f_bfree) * st.f_frsize
        total = blocks * st.f_frsize
        return round(min(100.0, used * 100.0 / total), 1) if total else 0.0
    except (OSError, AttributeError, ValueError, ZeroDivisionError):
        return 0.0


def parse_net_dev(text: str) -> tuple[int, int]:
    """Parse ``/proc/net/dev`` text into anonymous ``(bytes_sent, bytes_recv)``.

    Loopback is excluded; no interface names are ever exposed. Malformed
    lines are skipped rather than raising.
    """
    sent = 0
    recv = 0
    for line in text.splitlines():
        if ":" not in line:
            continue
        name, _, raw = line.partition(":")
        if name.strip() == "lo":
            continue
        fields = raw.split()
        # /proc/net/dev columns: recv bytes, packets, ..., sent bytes, ...
        if len(fields) < 16 or not (fields[0].isdigit() and fields[8].isdigit()):
            continue
        recv += int(fields[0])
        sent += int(fields[8])
    return sent, recv


def read_net_bytes(net_dev_path: str = "/proc/net/dev") -> tuple[int, int]:
    """Aggregate cumulative ``(bytes_sent, bytes_recv)`` excluding loopback.

    Non-Linux hosts or unreadable files degrade to ``(0, 0)``.
    """
    try:
        text = Path(net_dev_path).read_text(encoding="utf-8", errors="ignore")
    except OSError:
        return 0, 0
    return parse_net_dev(text)


class CpuSampler:
    """Differential CPU usage based on ``/proc/stat`` (0.0 off Linux).

    The first sample after construction falls back to the cumulative average
    since boot instead of reporting a meaningless zero.
    """

    def __init__(self, stat_path: str = "/proc/stat") -> None:
        self._stat_path = Path(stat_path)
        self._lock = threading.Lock()
        self._last_pct = 0.0
        self._prev = self._read()

    def _read(self) -> tuple[int, int] | None:
        try:
            first = self._stat_path.read_text(encoding="utf-8").splitlines()[0]
            if not first.startswith("cpu "):
                return None
            values = [int(part) for part in first.split()[1:] if part.isdigit()]
            if len(values) < 4:
                return None
            total = sum(values)
            idle = values[3] + (values[4] if len(values) > 4 else 0)
            return total, idle
        except (OSError, ValueError, IndexError):
            return None

    def sample(self) -> float:
        current = self._read()
        with self._lock:
            previous = self._prev
            self._prev = current
            if current is None:
                self._last_pct = 0.0
                return 0.0
            if previous is None:
                total, idle = current
                if total <= 0:
                    return 0.0
                pct = (total - idle) * 100.0 / total
            else:
                delta_total = current[0] - previous[0]
                delta_idle = current[1] - previous[1]
                if delta_total <= 0:
                    return self._last_pct
                pct = (delta_total - delta_idle) * 100.0 / delta_total
            self._last_pct = round(min(100.0, max(0.0, pct)), 1)
            return self._last_pct


def _scan_processes(
    targets: Iterable[str],
    cmdline_targets: Iterable[str] = (),
) -> dict[str, int]:
    """Return ``target -> best uptime seconds`` for whitelisted processes.

    Matching defaults to an **exact** comparison against ``/proc/<pid>/comm``
    (case-insensitive, 15-char kernel truncation tolerated). ``/proc/<pid>/cmdline``
    is read only for the names in ``cmdline_targets`` - services that
    explicitly opted in with ``match_cmdline: true`` - and even then only a
    substring match on a whitelisted executable name is performed. The raw
    command line is never returned, logged or stored.
    """
    wanted = tuple(dict.fromkeys(name for name in targets if name))
    cmdline_wanted = tuple(
        dict.fromkeys(name for name in cmdline_targets if name and name in wanted)
    )
    if not wanted:
        return {}
    sys_uptime = read_system_uptime_sec()
    try:
        clk_tck = float(os.sysconf("SC_CLK_TCK"))
    except (AttributeError, OSError, ValueError):
        clk_tck = 100.0
    proc_root = Path("/proc")
    if not proc_root.is_dir():
        return {}

    best: dict[str, int] = {}
    lowered = {name: name.lower() for name in wanted}
    for entry in proc_root.iterdir():
        if not entry.name.isdigit():
            continue
        try:
            comm = (entry / "comm").read_text(encoding="utf-8", errors="ignore").strip().lower()
        except OSError:
            continue
        if not comm:
            continue
        matches = [
            name
            for name in wanted
            if comm == lowered[name]
            # Linux truncates comm to 15 chars; only honour that for names that
            # genuinely overflow, so "python" never matches "python3".
            or (len(lowered[name]) > 15 and comm == lowered[name][:15])
        ]
        pending = [name for name in cmdline_wanted if name not in matches]
        if pending:
            try:
                cmdline = (
                    (entry / "cmdline")
                    .read_text(encoding="utf-8", errors="ignore")
                    .replace("\x00", " ")
                    .lower()
                )
            except OSError:
                cmdline = ""
            if cmdline:
                matches.extend(name for name in pending if lowered[name] in cmdline)
        if not matches:
            continue
        try:
            stat_text = (entry / "stat").read_text(encoding="utf-8", errors="ignore")
            after_comm = stat_text.rsplit(")", 1)[-1].split()
            start_ticks = int(after_comm[19])
            uptime = max(0, int(sys_uptime - start_ticks / clk_tck))
        except (OSError, ValueError, IndexError):
            continue
        for name in matches:
            if uptime > best.get(name, -1):
                best[name] = uptime
    return best


# ---------------------------------------------------------------------------
# Custom cards (read-only, defensive parsing)
# ---------------------------------------------------------------------------


def _read_json_file(path: str, max_bytes: int) -> object | None:
    """Read a regular JSON file without following symlinks; ``None`` on any issue.

    Missing files, unreadable files, directories, symlinks, oversized files and
    malformed JSON all degrade to ``None`` instead of raising.
    """
    flags = os.O_RDONLY
    if hasattr(os, "O_NOFOLLOW"):
        flags |= os.O_NOFOLLOW
    if hasattr(os, "O_CLOEXEC"):
        flags |= os.O_CLOEXEC
    try:
        # O_NOFOLLOW is a no-op on Windows, so reject links explicitly too.
        if os.path.islink(path):
            return None
    except (OSError, ValueError):
        return None
    try:
        fd = os.open(path, flags)
    except (OSError, ValueError):
        return None
    try:
        info = os.fstat(fd)
        if not stat.S_ISREG(info.st_mode) or info.st_size > max_bytes:
            return None
        with os.fdopen(fd, "r", encoding="utf-8") as handle:
            fd = -1
            raw = handle.read(max_bytes + 1)
    except (OSError, ValueError, UnicodeDecodeError):
        return None
    finally:
        if fd >= 0:
            try:
                os.close(fd)
            except OSError:
                pass

    if len(raw.encode("utf-8", errors="ignore")) > max_bytes:
        return None
    try:
        return json.loads(raw)
    except (ValueError, TypeError):
        return None


def load_custom_cards(path: str) -> list[dict[str, str]]:
    """Read custom cards without ever writing, following symlinks or crashing.

    Missing files, unreadable files and malformed JSON all degrade to ``[]``.
    """
    decoded = _read_json_file(path, MAX_CARDS_FILE_BYTES)
    if isinstance(decoded, dict):
        decoded = decoded.get("cards", [])
    if not isinstance(decoded, list):
        return []

    cards: list[dict[str, str]] = []
    for item in decoded[:MAX_CARDS]:
        if not isinstance(item, dict):
            continue
        title = _clip(item.get("title", ""), MAX_CARD_TITLE)
        value = _clip(item.get("value", ""), MAX_CARD_VALUE)
        if not title and not value:
            continue
        status = _clip(item.get("status", ""), 16).lower()
        if status not in ALLOWED_CARD_STATUS:
            status = "info"
        cards.append({"title": title, "value": value, "status": status})
    return cards


# ---------------------------------------------------------------------------
# Collector telemetry (read-only, pre-sanitised by the collector process)
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class Telemetry:
    """Sanitised snapshot produced by ``hajimi_vps_collector.py``."""

    extra_services: tuple[dict[str, object], ...] = ()
    custom_cards: tuple[dict[str, str], ...] = ()
    collected_at: int = 0
    present: bool = False
    stale: bool = False
    age_sec: int = 0


def _normalize_extra_service(raw: object, index: int) -> dict[str, object] | None:
    """Validate one collector-provided service entry (no raw command lines)."""
    if not isinstance(raw, dict):
        return None
    service_id = _clip(raw.get("id", ""), 32) or f"extra-{index + 1}"
    label = _clip(raw.get("label", ""), 40) or service_id
    icon = _clip(raw.get("icon", ""), 16).lower()
    if icon not in ALLOWED_ICONS:
        icon = "server"
    source = _clip(raw.get("source", ""), 16).lower()
    if source not in ("docker", "local", "probe"):
        source = "probe"
    alive = raw.get("alive") is True
    uptime = raw.get("uptime_sec", 0)
    uptime_sec = int(uptime) if isinstance(uptime, (int, float)) and uptime > 0 else 0
    detail = _clip(raw.get("detail", ""), 48)
    return {
        "id": service_id,
        "label": label,
        "icon": icon,
        "process": "",
        "alive": alive,
        "uptime_sec": uptime_sec,
        "source": source,
        "detail": detail,
    }


def load_telemetry(
    path: str,
    max_age_sec: int = DEFAULT_TELEMETRY_MAX_AGE,
    now: float | None = None,
) -> Telemetry:
    """Load the collector snapshot; malformed or missing files degrade gracefully.

    ``present`` is ``False`` when the file is missing; a present but stale file
    (older than ``max_age_sec``) flags ``stale`` so the payload can warn that
    the collector timer stopped. Any entry that does not validate is dropped
    rather than surfacing raw collector output (which could contain environment
    variables or command lines).
    """
    decoded = _read_json_file(path, MAX_TELEMETRY_FILE_BYTES)
    if not isinstance(decoded, dict):
        return Telemetry()

    services: list[dict[str, object]] = []
    raw_services = decoded.get("extra_services", [])
    if isinstance(raw_services, list):
        for index, item in enumerate(raw_services[:MAX_SERVICES]):
            spec = _normalize_extra_service(item, index)
            if spec is not None:
                services.append(spec)

    cards: list[dict[str, str]] = []
    raw_cards = decoded.get("custom_cards", [])
    if isinstance(raw_cards, list):
        for item in raw_cards[:MAX_CARDS]:
            if not isinstance(item, dict):
                continue
            title = _clip(item.get("title", ""), MAX_CARD_TITLE)
            value = _clip(item.get("value", ""), MAX_CARD_VALUE)
            if not title and not value:
                continue
            status = _clip(item.get("status", ""), 16).lower()
            if status not in ALLOWED_CARD_STATUS:
                status = "info"
            cards.append({"title": title, "value": value, "status": status})

    try:
        collected_at = int(decoded.get("collected_at", 0) or 0)
    except (TypeError, ValueError):
        collected_at = 0
    collected_at = max(0, collected_at)
    current = int(time.time() if now is None else now)
    age = max(0, current - collected_at) if collected_at else 0
    # A missing timestamp is treated as stale (the collector is broken), while
    # a missing file simply means "this host never ran the collector".
    stale = collected_at <= 0 or age > max_age_sec
    return Telemetry(
        extra_services=tuple(services),
        custom_cards=tuple(cards),
        collected_at=collected_at,
        present=True,
        stale=stale,
        age_sec=age,
    )


def merge_cards(
    base: Sequence[dict[str, str]],
    extra: Sequence[dict[str, str]],
) -> list[dict[str, str]]:
    """Merge card lists, de-duplicating on ``(title, value)`` and capping at 20."""
    merged: list[dict[str, str]] = []
    seen: set[tuple[str, str]] = set()
    for card in list(base) + list(extra):
        key = (card.get("title", ""), card.get("value", ""))
        if key in seen:
            continue
        seen.add(key)
        merged.append(card)
        if len(merged) >= MAX_CARDS:
            break
    return merged


def merge_services(
    base: Sequence[dict[str, object]],
    extra: Sequence[dict[str, object]],
) -> list[dict[str, object]]:
    """Merge collector services after probe services, de-duplicating on ``id``."""
    merged: list[dict[str, object]] = []
    seen: set[str] = set()
    for service in list(base) + list(extra):
        service_id = str(service.get("id", ""))
        if not service_id or service_id in seen:
            continue
        seen.add(service_id)
        merged.append(service)
        if len(merged) >= MAX_SERVICES:
            break
    return merged


# ---------------------------------------------------------------------------
# Status snapshot
# ---------------------------------------------------------------------------


def collect_status(
    config: ProbeConfig,
    cpu_sampler: CpuSampler,
    process_scan: bool = True,
    telemetry: Telemetry | None = None,
) -> dict[str, object]:
    """Build the read-only status payload (pure reads, no side effects)."""
    process_targets = list(config.processes) + [spec.process for spec in config.services]
    cmdline_targets = [spec.process for spec in config.services if spec.match_cmdline]
    alive = _scan_processes(process_targets, cmdline_targets) if process_scan else {}

    processes = [
        {
            "name": name,
            "alive": name in alive,
            "uptime_sec": alive.get(name, 0),
        }
        for name in config.processes
    ]
    services: list[dict[str, object]] = [
        {
            "id": spec.id,
            "label": spec.label,
            "icon": spec.icon,
            "process": spec.process,
            "alive": spec.process in alive,
            "uptime_sec": alive.get(spec.process, 0),
        }
        for spec in config.services
    ]

    snapshot = telemetry if telemetry is not None else load_telemetry(
        config.telemetry_file, config.telemetry_max_age
    )
    cards = merge_cards(load_custom_cards(config.custom_cards_file), snapshot.custom_cards)
    if snapshot.present and snapshot.stale:
        cards = merge_cards(
            cards,
            [
                {
                    "title": "采集器",
                    "value": "数据过期，请检查 hajimi-probe-collector.timer",
                    "status": "warn",
                }
            ],
        )

    net_sent, net_recv = read_net_bytes()
    return {
        "protocol_version": PROTOCOL_VERSION,
        "host": socket.gethostname(),
        "node_name": config.node_name,
        "uptime_sec": read_system_uptime_sec(),
        "load_1m": read_load_1m(),
        "cpu_pct": cpu_sampler.sample(),
        "mem_pct": read_mem_pct(),
        "disk_pct": read_disk_pct(),
        "net": {"bytes_sent": net_sent, "bytes_recv": net_recv},
        "processes": processes,
        "services": merge_services(services, snapshot.extra_services),
        "custom_cards": cards,
        "security_summary": {
            "hmac_enforced": bool(config.require_hmac),
            "readonly": True,
        },
    }


class RateLimiter:
    """Bounded in-memory rate limiter with authentication failure punishment.

    * Sliding-window rate limiting per client (default 60 requests / 60 s).
    * ``AUTH_FAILURE_THRESHOLD`` consecutive auth failures lock a client for
      ``AUTH_LOCKOUT_SEC`` seconds; a successful auth clears the counter.
    * At most ``max_clients`` clients are tracked. When the table is full the
      oldest-touched entry is evicted, so memory cannot be exhausted by
      spraying spoofed addresses.
    """

    def __init__(
        self,
        limit: int = DEFAULT_RATE_LIMIT,
        window_sec: float = RATE_WINDOW_SEC,
        failure_threshold: int = AUTH_FAILURE_THRESHOLD,
        lockout_sec: float = AUTH_LOCKOUT_SEC,
        max_clients: int = MAX_TRACKED_CLIENTS,
        clock: object | None = None,
    ) -> None:
        self.limit = max(1, int(limit))
        self.window_sec = max(1.0, float(window_sec))
        self.failure_threshold = max(1, int(failure_threshold))
        self.lockout_sec = max(1.0, float(lockout_sec))
        self.max_clients = max(1, int(max_clients))
        self._clock = clock or time.monotonic
        self._lock = threading.Lock()
        # client -> [deque of request timestamps, consecutive failures, locked_until]
        self._clients: dict[str, list[object]] = {}

    def _now(self) -> float:
        return float(self._clock())  # type: ignore[operator]

    def _entry(self, client: str, now: float) -> "_ClientEntry":
        entry = self._clients.get(client)
        if entry is not None:
            # Refresh recency for LRU eviction.
            self._clients.pop(client, None)
            self._clients[client] = entry
            return entry  # type: ignore[return-value]
        if len(self._clients) >= self.max_clients:
            oldest = next(iter(self._clients), None)
            if oldest is not None:
                self._clients.pop(oldest, None)
        created = _ClientEntry()
        self._clients[client] = created  # type: ignore[assignment]
        return created

    def check(self, client: str) -> tuple[bool, int]:
        """Register a request; return ``(allowed, retry_after_seconds)``."""
        now = self._now()
        with self._lock:
            entry = self._entry(client, now)
            if entry.locked_until > now:
                return False, max(1, int(round(entry.locked_until - now)))
            cutoff = now - self.window_sec
            while entry.events and entry.events[0] < cutoff:
                entry.events.popleft()
            if len(entry.events) >= self.limit:
                retry = max(1, int(round(self.window_sec - (now - entry.events[0]))))
                return False, retry
            entry.events.append(now)
            return True, 0

    def register_failure(self, client: str) -> int:
        """Count an auth failure; return the remaining lockout seconds (0 = none)."""
        now = self._now()
        with self._lock:
            entry = self._entry(client, now)
            entry.failures += 1
            if entry.failures >= self.failure_threshold:
                entry.failures = 0
                entry.locked_until = now + self.lockout_sec
                return int(round(self.lockout_sec))
            return 0

    def register_success(self, client: str) -> None:
        now = self._now()
        with self._lock:
            entry = self._clients.get(client)
            if entry is None:
                return
            entry.failures = 0  # type: ignore[union-attr]
            entry.locked_until = 0.0  # type: ignore[union-attr]

    def locked_for(self, client: str) -> int:
        """Remaining punishment seconds for ``client`` (0 when not locked)."""
        now = self._now()
        with self._lock:
            entry = self._clients.get(client)
            if entry is None:
                return 0
            return max(0, int(round(entry.locked_until - now)))  # type: ignore[union-attr]

    def reset(self) -> None:
        with self._lock:
            self._clients.clear()


class _ClientEntry:
    """Per-client bookkeeping for :class:`RateLimiter`."""

    __slots__ = ("events", "failures", "locked_until")

    def __init__(self) -> None:
        self.events: deque[float] = deque()
        self.failures = 0
        self.locked_until = 0.0


class ProbeState:
    """Runtime state shared by request handlers (thread-safe CPU sampler)."""

    def __init__(self, config: ProbeConfig) -> None:
        self.config = config
        self.cpu = CpuSampler()
        self.limiter = RateLimiter(limit=config.rate_limit)

    def snapshot(self) -> dict[str, object]:
        return collect_status(self.config, self.cpu)


# ---------------------------------------------------------------------------
# HTTP server
# ---------------------------------------------------------------------------


class ReadOnlyProbeHandler(BaseHTTPRequestHandler):
    """Strictly read-only handler; ``probe_state`` is injected by the factory."""

    server_version = "hajimi-probe"
    sys_version = ""
    probe_state: ProbeState

    # -- logging ---------------------------------------------------------
    def log_message(self, format: str, *args: object) -> None:
        return  # never log request lines/headers (tokens must not leak)

    def log_error(self, format: str, *args: object) -> None:
        return

    def version_string(self) -> str:
        return f"hajimi-probe/{PROTOCOL_VERSION}"

    # -- helpers ---------------------------------------------------------
    def _security_headers(self) -> list[tuple[str, str]]:
        return [("Cache-Control", "no-store"), *SECURITY_HEADERS]

    def _send_json(
        self,
        status: int,
        payload: dict[str, object],
        headers: dict[str, str] | None = None,
        body_allowed: bool = True,
    ) -> None:
        body = json.dumps(payload, ensure_ascii=False, separators=(",", ":")).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        for key, value in self._security_headers():
            self.send_header(key, value)
        for key, value in (headers or {}).items():
            self.send_header(key, value)
        self.end_headers()
        if body_allowed:
            try:
                self.wfile.write(body)
            except (BrokenPipeError, ConnectionResetError):
                pass

    def _method_not_allowed(self) -> None:
        self._send_json(
            405,
            {"error": "method_not_allowed", "allow": "GET"},
            headers={"Allow": "GET"},
            body_allowed=self.command != "HEAD",
        )

    def __getattr__(self, name: str):
        # BaseHTTPRequestHandler looks up ``do_<COMMAND>`` dynamically; route
        # every method except our explicit GET handler to a 405 response.
        if name.startswith("do_"):
            return self._method_not_allowed
        raise AttributeError(name)

    def _client_ip(self) -> str:
        """Client identity, honouring ``X-Real-IP`` only in trusted-proxy mode."""
        config = self.probe_state.config
        if config.trust_proxy:
            forwarded = (self.headers.get("X-Real-IP", "") or "").strip()
            if forwarded:
                # Only a single, syntactically valid address is accepted so a
                # crafted header cannot poison the limiter dictionary.
                try:
                    return str(ipaddress.ip_address(forwarded))
                except ValueError:
                    pass
        try:
            return str(self.client_address[0])
        except (IndexError, TypeError):
            return "unknown"

    def _token_ok(self) -> bool:
        expected = self.probe_state.config.token
        if not expected:
            return False
        header = self.headers.get("Authorization", "")
        supplied = ""
        if header[:7].lower() == "bearer ":
            supplied = header[7:]
        if not supplied:
            supplied = self.headers.get("X-Hajimi-Token", "")
        try:
            return hmac.compare_digest(supplied.encode("utf-8"), expected.encode("utf-8"))
        except (UnicodeError, TypeError):
            return False

    def _hmac_configured(self) -> bool:
        return bool(self.probe_state.config.hmac_secret)

    def _hmac_ok(self) -> bool:
        """Validate either supported signature scheme in constant time."""
        config = self.probe_state.config
        secret = config.hmac_secret
        if not secret:
            # Signature is optional unless REQUIRE_HMAC=1, which already
            # demanded a secret at startup.
            return not config.require_hmac

        timestamp = (self.headers.get("X-Hajimi-Timestamp", "") or "").strip()
        signature = (self.headers.get("X-Hajimi-Signature", "") or "").strip()
        signed_value = f"GET:{timestamp}"
        if not timestamp or not signature:
            timestamp = (self.headers.get("X-Timestamp", "") or "").strip()
            signature = (self.headers.get("X-HMAC-Signature", "") or "").strip()
            signed_value = timestamp
        if not timestamp or not signature:
            return False
        try:
            skew = abs(int(time.time()) - int(timestamp))
        except (TypeError, ValueError):
            return False
        if skew > config.hmac_window:
            return False
        expected = hmac.new(
            secret.encode("utf-8"),
            signed_value.encode("utf-8"),
            hashlib.sha256,
        ).hexdigest()
        try:
            return hmac.compare_digest(signature.lower(), expected)
        except (UnicodeError, TypeError):
            return False

    def _path(self) -> str:
        try:
            return urlsplit(self.path).path
        except ValueError:
            return ""

    def _reject_origin(self) -> bool:
        """Return ``True`` when the request carried an ``Origin`` header."""
        origin = self.headers.get("Origin")
        if origin is None:
            return False
        self._send_json(403, {"error": "forbidden"})
        return True

    # -- request handling ------------------------------------------------
    def do_GET(self) -> None:  # noqa: N802 (BaseHTTPRequestHandler API)
        if self._reject_origin():
            return
        path = self._path()
        if path not in ("/status", "/health"):
            self._send_json(404, {"error": "not_found"})
            return

        client = self._client_ip()
        limiter = self.probe_state.limiter
        allowed, retry_after = limiter.check(client)
        if not allowed:
            self._send_json(
                429,
                {"error": "rate_limited"},
                headers={"Retry-After": str(retry_after)},
            )
            return

        if not (self._token_ok() and self._hmac_ok()):
            lockout = limiter.register_failure(client)
            headers = {"WWW-Authenticate": 'Bearer realm="hajimi-probe"'}
            if lockout:
                headers["Retry-After"] = str(lockout)
                self._send_json(429, {"error": "auth_locked"}, headers=headers)
                return
            self._send_json(401, {"error": "unauthorized"}, headers=headers)
            return
        limiter.register_success(client)

        try:
            payload = self.probe_state.snapshot()
        except Exception:  # never leak internals or tracebacks to stdout
            self._send_json(500, {"error": "internal_error"})
            return
        if path == "/health":
            payload = {**payload, "status": "ok"}
        self._send_json(200, payload)


def build_server(config: ProbeConfig) -> ThreadingHTTPServer:
    """Create the HTTP(S) server; caller owns ``serve_forever``."""

    class _Handler(ReadOnlyProbeHandler):
        probe_state = ProbeState(config)

    try:
        infos = socket.getaddrinfo(
            config.bind_host, config.bind_port, type=socket.SOCK_STREAM, flags=socket.AI_PASSIVE
        )
    except socket.gaierror as exc:
        raise ValueError(f"cannot resolve bind host {config.bind_host!r}: {exc}") from exc
    if not infos:
        raise ValueError(f"cannot resolve bind host {config.bind_host!r}")
    family, _, _, _, sockaddr = infos[0]

    class _Server(ThreadingHTTPServer):
        address_family = family
        daemon_threads = True
        allow_reuse_address = True

    server = _Server(sockaddr[:2], _Handler)
    if config.tls_cert and config.tls_key:
        context = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        context.minimum_version = ssl.TLSVersion.TLSv1_2
        context.options |= getattr(ssl, "OP_NO_COMPRESSION", 0)
        context.load_cert_chain(certfile=config.tls_cert, keyfile=config.tls_key)
        server.socket = context.wrap_socket(server.socket, server_side=True)
    return server


def _is_private_bind(host: str) -> bool:
    if host in _LOOPBACK_HOSTS:
        return True
    try:
        address = ipaddress.ip_address(host)
    except ValueError:
        return False
    return (
        address.is_loopback
        or address.is_private
        or address in ipaddress.ip_network("100.64.0.0/10")
    )


# ---------------------------------------------------------------------------
# Pairing URI and QR helpers
# ---------------------------------------------------------------------------


def generate_token() -> str:
    """Return a 256-bit cryptographically random hex token (64 chars)."""
    return secrets.token_hex(32)


def _normalize_fingerprint(raw: str) -> str:
    value = raw.strip().lower()
    if value.startswith("sha256:"):
        value = value[7:]
    if not re.fullmatch(r"[0-9a-f]{64}", value):
        raise ValueError("--cert-fp must be a 64-character SHA-256 hex fingerprint")
    return value


def build_pair_uri(
    node_name: str,
    public_url: str,
    token: str,
    cert_fp: str | None = None,
    hmac_secret: str | None = None,
) -> str:
    """Build ``hajimilink://vps?v=1&n=...&u=...&t=...[&h=...][&fp=...]``."""
    if not token:
        raise ValueError("a probe token is required")
    base = public_url.strip().rstrip("/")
    parsed = urlsplit(base)
    if parsed.scheme not in ("http", "https") or not parsed.netloc:
        raise ValueError("--public-url must be an absolute http(s) URL")
    if parsed.query or parsed.fragment:
        raise ValueError("--public-url must not contain a query string or fragment")
    node = node_name.strip() or socket.gethostname()
    parts = [
        "hajimilink://vps?v=1",
        f"n={quote(node, safe='')}",
        f"u={quote(base, safe='')}",
        f"t={quote(token, safe='')}",
    ]
    if hmac_secret:
        if len(hmac_secret) < MIN_HMAC_SECRET_LENGTH:
            raise ValueError(
                f"HMAC secret must be at least {MIN_HMAC_SECRET_LENGTH} characters"
            )
        parts.append(f"h={quote(hmac_secret, safe='')}")
    if cert_fp:
        parts.append(f"fp={quote(_normalize_fingerprint(cert_fp), safe='')}")
    return "&".join(parts)


def parse_pair_uri(uri: str) -> dict[str, str]:
    """Parse and validate a ``hajimilink://vps`` pairing URI."""
    parsed = urlsplit(uri)
    if parsed.scheme != "hajimilink" or parsed.netloc != "vps":
        raise ValueError("not a hajimilink://vps URI")
    query = parse_qs(parsed.query, keep_blank_values=True)
    for key in ("v", "n", "u", "t"):
        if key not in query or not query[key][0]:
            raise ValueError(f"missing pairing parameter: {key}")
    if query["v"][0] != "1":
        raise ValueError("unsupported pairing protocol version")
    result = {
        "v": "1",
        "n": query["n"][0],
        "u": query["u"][0],
        "t": query["t"][0],
    }
    if "fp" in query and query["fp"][0]:
        result["fp"] = _normalize_fingerprint(query["fp"][0])
    if "h" in query and query["h"][0]:
        secret = query["h"][0]
        if len(secret) < MIN_HMAC_SECRET_LENGTH:
            raise ValueError(
                f"pairing HMAC secret must be at least {MIN_HMAC_SECRET_LENGTH} characters"
            )
        result["h"] = secret
    url = urlsplit(result["u"])
    if url.scheme not in ("http", "https") or not url.netloc:
        raise ValueError("pairing URI contains an invalid public URL")
    return result


# --- Minimal QR Code encoder (byte mode, error correction level M) ---------
# ISO/IEC 18004. Reimplemented in pure Python; matrix layout follows the
# standard and is cross-checked against independent encoders/decoders.

_QR_ECC_M: tuple[tuple[tuple[int, int, int], ...], ...] = (
    ((1, 26, 16),),
    ((1, 44, 28),),
    ((1, 70, 44),),
    ((2, 50, 32),),
    ((2, 67, 43),),
    ((4, 43, 27),),
    ((4, 49, 31),),
    ((2, 60, 38), (2, 61, 39)),
    ((3, 58, 36), (2, 59, 37)),
    ((4, 69, 43), (1, 70, 44)),
    ((1, 80, 50), (4, 81, 51)),
    ((6, 58, 36), (2, 59, 37)),
    ((8, 59, 37), (1, 60, 38)),
    ((4, 64, 40), (5, 65, 41)),
    ((5, 65, 41), (5, 66, 42)),
    ((7, 73, 45), (3, 74, 46)),
    ((10, 74, 46), (1, 75, 47)),
    ((9, 69, 43), (4, 70, 44)),
    ((3, 70, 44), (11, 71, 45)),
    ((3, 67, 41), (13, 68, 42)),
    ((17, 68, 42),),
    ((17, 74, 46),),
    ((4, 75, 47), (14, 76, 48)),
    ((6, 73, 45), (14, 74, 46)),
    ((8, 75, 47), (13, 76, 48)),
    ((19, 74, 46), (4, 75, 47)),
    ((22, 73, 45), (3, 74, 46)),
    ((3, 73, 45), (23, 74, 46)),
    ((21, 73, 45), (7, 74, 46)),
    ((19, 75, 47), (10, 76, 48)),
    ((2, 74, 46), (29, 75, 47)),
    ((10, 74, 46), (23, 75, 47)),
    ((14, 74, 46), (21, 75, 47)),
    ((14, 74, 46), (23, 75, 47)),
    ((12, 75, 47), (26, 76, 48)),
    ((6, 75, 47), (34, 76, 48)),
    ((29, 74, 46), (14, 75, 47)),
    ((13, 74, 46), (32, 75, 47)),
    ((40, 75, 47), (7, 76, 48)),
    ((18, 75, 47), (31, 76, 48)),
)

_QR_ALIGN: tuple[tuple[int, ...], ...] = (
    (),
    (6, 18),
    (6, 22),
    (6, 26),
    (6, 30),
    (6, 34),
    (6, 22, 38),
    (6, 24, 42),
    (6, 26, 46),
    (6, 28, 50),
    (6, 30, 54),
    (6, 32, 58),
    (6, 34, 62),
    (6, 26, 46, 66),
    (6, 26, 48, 70),
    (6, 26, 50, 74),
    (6, 30, 54, 78),
    (6, 30, 56, 82),
    (6, 30, 58, 86),
    (6, 34, 62, 90),
    (6, 28, 50, 72, 94),
    (6, 26, 50, 74, 98),
    (6, 30, 54, 78, 102),
    (6, 28, 54, 80, 106),
    (6, 32, 58, 84, 110),
    (6, 30, 58, 86, 114),
    (6, 34, 62, 90, 118),
    (6, 26, 50, 74, 98, 122),
    (6, 30, 54, 78, 102, 126),
    (6, 26, 52, 78, 104, 130),
    (6, 30, 56, 82, 108, 134),
    (6, 34, 60, 86, 112, 138),
    (6, 30, 58, 86, 114, 142),
    (6, 34, 62, 90, 118, 146),
    (6, 30, 54, 78, 102, 126, 150),
    (6, 24, 50, 76, 102, 128, 154),
    (6, 28, 54, 80, 106, 132, 158),
    (6, 32, 58, 84, 110, 136, 162),
    (6, 26, 54, 82, 110, 138, 166),
    (6, 30, 58, 86, 114, 142, 170),
)

_QR_EXP = [0] * 512
_QR_LOG = [0] * 256
_qr_x = 1
for _qr_i in range(255):
    _QR_EXP[_qr_i] = _qr_x
    _QR_LOG[_qr_x] = _qr_i
    _qr_x <<= 1
    if _qr_x & 0x100:
        _qr_x ^= 0x11D
for _qr_i in range(255, 512):
    _QR_EXP[_qr_i] = _QR_EXP[_qr_i - 255]
del _qr_x, _qr_i


def _gf_mul(a: int, b: int) -> int:
    if a == 0 or b == 0:
        return 0
    return _QR_EXP[_QR_LOG[a] + _QR_LOG[b]]


def _rs_generator(degree: int) -> list[int]:
    poly = [1]
    for i in range(degree):
        nxt = [0] * (len(poly) + 1)
        factor = _QR_EXP[i]
        for j, coeff in enumerate(poly):
            nxt[j] ^= coeff
            nxt[j + 1] ^= _gf_mul(coeff, factor)
        poly = nxt
    return poly


def _rs_remainder(data: Iterable[int], degree: int) -> list[int]:
    poly = _rs_generator(degree)
    result = list(data) + [0] * degree
    for i in range(len(result) - degree):
        coef = result[i]
        if coef:
            for j in range(1, degree + 1):
                result[i + j] ^= _gf_mul(coef, poly[j])
    return result[-degree:]


def _qr_data_codewords(version: int) -> int:
    return sum(blocks * data for blocks, _total, data in _QR_ECC_M[version - 1])


def _qr_byte_capacity(version: int) -> int:
    overhead = 2 if version <= 9 else 3  # 4-bit mode + 8/16-bit length
    return _qr_data_codewords(version) - overhead


def _qr_pick_version(byte_length: int) -> int:
    for version in range(1, 41):
        if byte_length <= _qr_byte_capacity(version):
            return version
    raise ValueError(
        f"pairing URI is too long for a QR code ({byte_length} bytes); "
        "shorten the node name or public URL"
    )


def _qr_append(bits: list[int], value: int, length: int) -> None:
    for shift in range(length - 1, -1, -1):
        bits.append((value >> shift) & 1)


def _qr_codewords(payload: bytes, version: int) -> list[int]:
    capacity = _qr_data_codewords(version)
    capacity_bits = capacity * 8
    bits: list[int] = []
    _qr_append(bits, 0b0100, 4)
    _qr_append(bits, len(payload), 8 if version <= 9 else 16)
    for byte in payload:
        _qr_append(bits, byte, 8)
    if len(bits) > capacity_bits:  # defensive; version selection prevents this
        raise ValueError("QR payload exceeds capacity")
    _qr_append(bits, 0, min(4, capacity_bits - len(bits)))
    while len(bits) % 8:
        bits.append(0)
    data = bytes(
        int("".join(str(bit) for bit in bits[index : index + 8]), 2)
        for index in range(0, len(bits), 8)
    )
    pads = (0xEC, 0x11)
    codewords = list(data) + [pads[i % 2] for i in range(capacity - len(data))]
    return codewords


def _qr_interleave(
    data: list[int], version: int
) -> tuple[list[int], list[list[int]]]:
    blocks: list[tuple[list[int], list[int]]] = []
    offset = 0
    for count, total, data_len in _QR_ECC_M[version - 1]:
        for _ in range(count):
            chunk = data[offset : offset + data_len]
            offset += data_len
            blocks.append((chunk, _rs_remainder(chunk, total - data_len)))
    interleaved: list[int] = []
    for index in range(max(len(block) for block, _ in blocks)):
        for block, _ in blocks:
            if index < len(block):
                interleaved.append(block[index])
    ec: list[int] = []
    for index in range(max(len(parity) for _, parity in blocks)):
        for _, parity in blocks:
            if index < len(parity):
                ec.append(parity[index])
    return interleaved + ec, [parity for _, parity in blocks]


def _qr_bits(codewords: list[int]) -> list[int]:
    bits: list[int] = []
    for word in codewords:
        _qr_append(bits, word, 8)
    return bits


def _qr_format_bits(mask: int) -> int:
    """BCH(15,5) format information for error level M (bits ``00``)."""
    data = mask  # EC level M == 00, then 3 mask bits
    rem = data << 10
    for shift in range(14, 9, -1):
        if rem & (1 << shift):
            rem ^= 0x537 << (shift - 10)
    return ((data << 10) | rem) ^ 0x5412


def _qr_version_bits(version: int) -> int:
    rem = version << 12
    for shift in range(17, 11, -1):
        if rem & (1 << shift):
            rem ^= 0x1F25 << (shift - 12)
    return (version << 12) | rem


def _qr_new_matrix(version: int) -> list[list[bool | None]]:
    size = version * 4 + 17
    return [[None] * size for _ in range(size)]


def _qr_add_finder(matrix: list[list[bool | None]], row0: int, col0: int) -> None:
    size = len(matrix)
    for dr in range(-1, 8):
        for dc in range(-1, 8):
            row, col = row0 + dr, col0 + dc
            if not (0 <= row < size and 0 <= col < size):
                continue
            if 0 <= dr < 7 and 0 <= dc < 7:
                matrix[row][col] = (
                    dr in (0, 6)
                    or dc in (0, 6)
                    or (2 <= dr <= 4 and 2 <= dc <= 4)
                )
            else:
                matrix[row][col] = False


def _qr_add_function_patterns(matrix: list[list[bool | None]], version: int) -> None:
    size = len(matrix)
    _qr_add_finder(matrix, 0, 0)
    _qr_add_finder(matrix, 0, size - 7)
    _qr_add_finder(matrix, size - 7, 0)
    positions = _QR_ALIGN[version - 1]
    if positions:
        finder_centers = {
            (positions[0], positions[0]),
            (positions[0], positions[-1]),
            (positions[-1], positions[0]),
        }
        for row_center in positions:
            for col_center in positions:
                if (row_center, col_center) in finder_centers:
                    continue
                for dr in range(-2, 3):
                    for dc in range(-2, 3):
                        matrix[row_center + dr][col_center + dc] = max(
                            abs(dr), abs(dc)
                        ) != 1
    # Reserve format information areas (row 8 / column 8, both sides).
    for index in range(9):
        matrix[8][index] = False
        matrix[index][8] = False
    for index in range(8):
        matrix[8][size - 1 - index] = False
        matrix[size - 1 - index][8] = False
    matrix[size - 8][8] = True  # dark module
    # Timing patterns run after the reservation so (6,8)/(8,6) keep parity.
    for index in range(8, size - 8):
        matrix[6][index] = index % 2 == 0
        matrix[index][6] = index % 2 == 0
    if version >= 7:
        for index in range(6):
            for offset in range(3):
                matrix[index][size - 11 + offset] = False
                matrix[size - 11 + offset][index] = False


_MASKS = (
    lambda i, j: (i + j) % 2 == 0,
    lambda i, j: i % 2 == 0,
    lambda i, j: j % 3 == 0,
    lambda i, j: (i + j) % 3 == 0,
    lambda i, j: (i // 2 + j // 3) % 2 == 0,
    lambda i, j: (i * j) % 2 + (i * j) % 3 == 0,
    lambda i, j: ((i * j) % 2 + (i * j) % 3) % 2 == 0,
    lambda i, j: ((i + j) % 2 + (i * j) % 3) % 2 == 0,
)


def _qr_mask_matrix(
    matrix: list[list[bool | None]], cells: list[tuple[int, int]], mask: int
) -> list[list[bool]]:
    func = _MASKS[mask]
    result: list[list[bool]] = []
    for row in matrix:
        result.append([bool(value) for value in row])
    for row, col in cells:
        if func(row, col):
            result[row][col] = not result[row][col]
    return result


def _qr_penalty(matrix: list[list[bool]]) -> int:
    size = len(matrix)
    score = 0

    def run_score(sequence: list[bool]) -> int:
        total = 0
        run = 1
        for index in range(1, len(sequence)):
            if sequence[index] == sequence[index - 1]:
                run += 1
            else:
                if run >= 5:
                    total += run - 2
                run = 1
        if run >= 5:
            total += run - 2
        return total

    for row in matrix:
        score += run_score(row)
    for col in range(size):
        score += run_score([matrix[row][col] for row in range(size)])
    for row in range(size - 1):
        for col in range(size - 1):
            value = matrix[row][col]
            if (
                value == matrix[row][col + 1]
                == matrix[row + 1][col]
                == matrix[row + 1][col + 1]
            ):
                score += 3
    pattern = [True, False, True, True, True, False, True]

    def pattern_count(sequence: list[bool]) -> int:
        count = 0
        for start in range(size - 6):
            if sequence[start : start + 7] != pattern:
                continue
            before = sequence[max(0, start - 4) : start]
            after = sequence[start + 7 : start + 11]
            if (len(before) == 4 and not any(before)) or (
                len(after) == 4 and not any(after)
            ):
                count += 40
        return count

    for row in matrix:
        score += pattern_count(row)
    for col in range(size):
        score += pattern_count([matrix[row][col] for row in range(size)])
    dark = sum(1 for row in matrix for value in row if value)
    ratio = dark * 100.0 / (size * size)
    score += 10 * int(abs(ratio - 50) / 5)
    return score


def _qr_add_format(matrix: list[list[bool]], mask: int) -> None:
    """Place the 15 format bits (EC level M) in both copies."""
    size = len(matrix)
    info = _qr_format_bits(mask)
    vertical = 0
    horizontal = 0
    for index in range(8):
        vbit = bool((info >> index) & 1)
        hbit = bool((info >> (14 - index)) & 1)
        if index == 6:
            vertical += 1
            horizontal = 1
        matrix[index + vertical][8] = vbit
        matrix[8][index + horizontal] = hbit
        matrix[8][size - 1 - index] = vbit
        matrix[size - 1 - index][8] = hbit
    matrix[size - 8][8] = True


def _qr_add_version(matrix: list[list[bool]], version: int) -> None:
    if version < 7:
        return
    info = _qr_version_bits(version)
    for index in range(6):
        bit1 = bool((info >> (index * 3)) & 1)
        bit2 = bool((info >> (index * 3 + 1)) & 1)
        bit3 = bool((info >> (index * 3 + 2)) & 1)
        matrix[-11][index] = bit1
        matrix[-10][index] = bit2
        matrix[-9][index] = bit3
        matrix[index][-11] = bit1
        matrix[index][-10] = bit2
        matrix[index][-9] = bit3


def qr_matrix(text: str, version: int | None = None, mask: int | None = None) -> list[list[bool]]:
    """Encode UTF-8 text as a QR matrix (byte mode, error level M)."""
    payload = text.encode("utf-8")
    if version is None:
        version = _qr_pick_version(len(payload))
    if not 1 <= version <= 40:
        raise ValueError("QR version must be between 1 and 40")
    if len(payload) > _qr_byte_capacity(version):
        raise ValueError("payload does not fit the requested QR version")
    data = _qr_codewords(payload, version)
    codewords, _ = _qr_interleave(data, version)
    bits = _qr_bits(codewords)

    matrix = _qr_new_matrix(version)
    _qr_add_function_patterns(matrix, version)
    size = len(matrix)
    cells: list[tuple[int, int]] = []
    index = 0
    for right in range(size - 1, 0, -2):
        if right <= 6:
            right -= 1
        for vertical in range(size):
            for offset in range(2):
                col = right - offset
                upwards = (right & 2) == 0
                upwards ^= col < 6
                row = size - 1 - vertical if upwards else vertical
                if matrix[row][col] is None:
                    matrix[row][col] = bool(bits[index]) if index < len(bits) else False
                    index += 1
                    cells.append((row, col))

    if mask is None:
        best_score = None
        chosen = 0
        for candidate in range(8):
            trial = _qr_mask_matrix(matrix, cells, candidate)
            score = _qr_penalty(trial)
            if best_score is None or score < best_score:
                best_score = score
                chosen = candidate
        mask = chosen
    if not 0 <= mask <= 7:
        raise ValueError("mask must be between 0 and 7")
    final = _qr_mask_matrix(matrix, cells, mask)
    _qr_add_format(final, mask)
    _qr_add_version(final, version)
    return final


def render_qr_text(matrix: Sequence[Sequence[bool]], quiet: int = 4) -> str:
    """Plain Unicode blocks; best viewed with a light terminal background."""
    border = "  " * quiet
    lines = [border + "".join("██" if value else "  " for value in row) + border for row in matrix]
    blank = border + "  " * len(matrix[0]) + border
    return "\n".join([blank] * quiet + lines + [blank] * quiet)


def render_qr_ansi(matrix: Sequence[Sequence[bool]], quiet: int = 4) -> str:
    """High-contrast ANSI truecolor blocks, independent of terminal theme."""
    dark = "\x1b[48;2;0;0;0m  \x1b[0m"
    light = "\x1b[48;2;255;255;255m  \x1b[0m"
    border = light * quiet
    lines = [
        border + "".join(dark if value else light for value in row) + border
        for row in matrix
    ]
    blank = border + light * len(matrix[0]) + border
    return "\n".join([blank] * quiet + lines + [blank] * quiet)


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="hajimi_vps_probe.py",
        description="Hajimi read-only VPS probe (GET /status, GET /health).",
    )
    parser.add_argument("--generate-token", action="store_true", help="generate a 256-bit hex token and exit")
    parser.add_argument("--print-qr", action="store_true", help="print hajimilink://vps pairing URI and QR")
    parser.add_argument("--public-url", default="", help="public base URL used in the pairing URI")
    parser.add_argument("--node-name", default="", help="override HAJIMI_PROBE_NODE_NAME for the pairing URI")
    parser.add_argument("--cert-fp", default="", help="optional SHA-256 certificate fingerprint (hex)")
    parser.add_argument(
        "--hmac-secret",
        default="",
        help="optional HMAC secret embedded as &h=... (defaults to HAJIMI_PROBE_HMAC_SECRET)",
    )
    parser.add_argument("--plain-qr", action="store_true", help="force plain Unicode QR output")
    parser.add_argument("--ansi-qr", action="store_true", help="force ANSI truecolor QR output")
    return parser


def _cmd_print_qr(args: argparse.Namespace) -> int:
    if not args.public_url:
        print("error: --print-qr requires --public-url https://your.domain", file=sys.stderr)
        return 2
    token = os.environ.get("HAJIMI_PROBE_TOKEN", "").strip()
    hmac_secret = (args.hmac_secret or os.environ.get("HAJIMI_PROBE_HMAC_SECRET", "")).strip()
    try:
        validate_token(token)
        node = args.node_name.strip() or os.environ.get("HAJIMI_PROBE_NODE_NAME", "").strip()
        node = node or socket.gethostname()
        uri = build_pair_uri(
            node,
            args.public_url,
            token,
            args.cert_fp or None,
            hmac_secret or None,
        )
    except ValueError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    print(uri)
    print()
    try:
        matrix = qr_matrix(uri)
    except ValueError as exc:
        print(f"QR rendering skipped: {exc}", file=sys.stderr)
        return 0
    use_ansi = args.ansi_qr or (sys.stdout.isatty() and not args.plain_qr)
    print(render_qr_ansi(matrix) if use_ansi else render_qr_text(matrix))
    print()
    print("扫描二维码或导入 URI 即可接入；该 URI 含 Bearer Token，请勿截图分享。")
    return 0


def main(argv: Sequence[str] | None = None) -> int:
    args = _build_parser().parse_args(argv)
    if args.generate_token:
        print(generate_token())
        return 0
    if args.print_qr:
        return _cmd_print_qr(args)
    try:
        config = ProbeConfig.from_env()
        config.validate()
    except ValueError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    try:
        server = build_server(config)
    except (OSError, ValueError, ssl.SSLError) as exc:
        print(f"error: cannot start probe: {exc}", file=sys.stderr)
        return 1
    scheme = "https" if config.tls_cert else "http"
    print(
        f"hajimi-probe v{PROTOCOL_VERSION} listening on {scheme}://{config.bind_host}:"
        f"{config.bind_port} (node={config.node_name}, read-only)",
        flush=True,
    )
    if scheme == "http" and not _is_private_bind(config.bind_host):
        print(
            "warning: plaintext HTTP on a non-loopback/non-private address; "
            "use Tailscale or enable HAJIMI_PROBE_TLS_CERT/KEY",
            file=sys.stderr,
            flush=True,
        )
    try:
        server.serve_forever(poll_interval=0.5)
    except KeyboardInterrupt:
        pass
    finally:
        server.server_close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
