#!/usr/bin/env python3
"""
Hajimi VPS offline read-only collector (Python 3 standard library only).

Why a second process?
---------------------
The HTTP probe (``hajimi_vps_probe.py``) must stay **completely unprivileged**:
no Docker socket access, no log-file access, no TLS private-key read permission.
Everything that needs those privileges is gathered here, on a ``systemd timer``
(every 2 minutes), sanitised, and written atomically to
``/var/lib/hajimi-probe/telemetry.json`` (mode ``0644``). The probe only ever
reads that one small JSON file.

Built-in read-only modules (each independently switchable, all degrade
gracefully when the tool or permission is missing):

``docker``    ``docker ps --format '{{.Names}}\\t{{.Status}}'`` for whitelisted
              containers -> ``extra_services`` + a summary card.
``fail2ban``  ``fail2ban-client status <jail>`` -> counters only, never an IP,
              a username, a log path or a jail file list.
``certs``     ``openssl x509 -enddate -noout`` over a certificate directory ->
              valid-site count and days until the soonest expiry.
``ports``     TCP connect probes against **loopback-only** whitelisted ports ->
              local service availability + optional ``extra_services``.

No network egress: every socket target is validated to be ``127.0.0.0/8`` or
``::1`` *before* connecting, so a hostile config cannot turn this into an SSRF
primitive. No user input is ever passed through a shell: every subprocess call
uses an argument list with ``shell=False``.

Usage
-----
    sudo python3 hajimi_vps_collector.py --config /etc/hajimi-probe/collector.json
    python3 hajimi_vps_collector.py --config ./collector.example.json --dry-run

Exit codes: ``0`` success (including "nothing to collect"), ``2`` bad config,
``1`` unexpected failure.
"""

from __future__ import annotations

import argparse
import ipaddress
import json
import os
import re
import socket
import stat
import subprocess
import sys
import tempfile
import time
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Callable, Iterable, Sequence

DEFAULT_TELEMETRY_FILE = "/var/lib/hajimi-probe/telemetry.json"
DEFAULT_CONFIG_FILE = "/etc/hajimi-probe/collector.json"
DEFAULT_CERT_DIR = "/etc/letsencrypt/live"
DEFAULT_TIMEOUT = 5.0
MAX_TELEMETRY_BYTES = 128 * 1024
MAX_EXTRA_SERVICES = 32
MAX_CARDS = 20
MAX_TITLE = 64
MAX_VALUE = 96
ALLOWED_ICONS = ("bot", "server", "script", "globe", "cpu")
ALLOWED_STATUS = ("ok", "warn", "error", "info")
DOCKER_FORMAT = "{{.Names}}\t{{.Status}}"
LOOPBACK_NETWORKS = (
    ipaddress.ip_network("127.0.0.0/8"),
    ipaddress.ip_network("::1/128"),
)


# ---------------------------------------------------------------------------
# Configuration
# ---------------------------------------------------------------------------


@dataclass(frozen=True)
class DockerConfig:
    enabled: bool = True
    containers: tuple[str, ...] = ()

    @property
    def active(self) -> bool:
        return self.enabled and bool(self.containers)


@dataclass(frozen=True)
class Fail2BanConfig:
    enabled: bool = True
    jail: str = "sshd"
    warn_banned: int = 5


@dataclass(frozen=True)
class CertConfig:
    enabled: bool = True
    directory: str = DEFAULT_CERT_DIR
    ignore_domains: tuple[str, ...] = ()
    warn_days: int = 14


@dataclass(frozen=True)
class PortTarget:
    id: str
    label: str
    host: str
    port: int
    icon: str = "server"
    attach_service: bool = True


@dataclass(frozen=True)
class PortConfig:
    enabled: bool = True
    targets: tuple[PortTarget, ...] = ()
    timeout_sec: float = 1.5


@dataclass(frozen=True)
class CollectorConfig:
    telemetry_file: str = DEFAULT_TELEMETRY_FILE
    timeout_sec: float = DEFAULT_TIMEOUT
    docker: DockerConfig = field(default_factory=DockerConfig)
    fail2ban: Fail2BanConfig = field(default_factory=Fail2BanConfig)
    certs: CertConfig = field(default_factory=CertConfig)
    ports: PortConfig = field(default_factory=PortConfig)


def _as_bool(value: object, default: bool) -> bool:
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float)):
        return bool(value)
    if isinstance(value, str):
        return value.strip().lower() in ("1", "true", "yes", "on")
    return default


def _as_int(value: object, default: int, minimum: int = 0) -> int:
    try:
        parsed = int(value)  # type: ignore[arg-type]
    except (TypeError, ValueError):
        return default
    return parsed if parsed >= minimum else default


def _as_float(value: object, default: float, minimum: float = 0.1) -> float:
    try:
        parsed = float(value)  # type: ignore[arg-type]
    except (TypeError, ValueError):
        return default
    return parsed if parsed >= minimum else default


def _as_str_list(value: object, limit: int = 64) -> tuple[str, ...]:
    if not isinstance(value, list):
        return ()
    items: list[str] = []
    for entry in value[:limit]:
        if not isinstance(entry, str):
            continue
        cleaned = entry.strip()
        if cleaned and cleaned not in items:
            items.append(cleaned[:128])
    return tuple(items)


def _clip(value: object, limit: int) -> str:
    text = value if isinstance(value, str) else str(value)
    return text.strip()[:limit]


def _slugify(value: str, fallback: str = "local") -> str:
    slug = re.sub(r"[^a-z0-9]+", "-", value.lower()).strip("-")
    return (slug or fallback)[:32]


def parse_config(raw: object) -> CollectorConfig:
    """Validate a decoded collector config; never raise on optional junk."""
    if not isinstance(raw, dict):
        raise ValueError("collector config must be a JSON object")

    telemetry_file = _clip(raw.get("telemetry_file", "") or DEFAULT_TELEMETRY_FILE, 256)
    timeout_sec = _as_float(raw.get("timeout_sec"), DEFAULT_TIMEOUT, 0.5)

    docker_raw = raw.get("docker", {})
    docker_raw = docker_raw if isinstance(docker_raw, dict) else {}
    docker = DockerConfig(
        enabled=_as_bool(docker_raw.get("enabled"), True),
        containers=_as_str_list(docker_raw.get("containers")),
    )

    f2b_raw = raw.get("fail2ban", {})
    f2b_raw = f2b_raw if isinstance(f2b_raw, dict) else {}
    jail = _clip(f2b_raw.get("jail", "sshd") or "sshd", 64)
    fail2ban = Fail2BanConfig(
        enabled=_as_bool(f2b_raw.get("enabled"), True),
        jail=jail,
        warn_banned=_as_int(f2b_raw.get("warn_banned"), 5, 1),
    )

    certs_raw = raw.get("certs", {})
    certs_raw = certs_raw if isinstance(certs_raw, dict) else {}
    certs = CertConfig(
        enabled=_as_bool(certs_raw.get("enabled"), True),
        directory=_clip(certs_raw.get("directory", "") or DEFAULT_CERT_DIR, 256),
        ignore_domains=_as_str_list(certs_raw.get("ignore_domains")),
        warn_days=_as_int(certs_raw.get("warn_days"), 14, 1),
    )

    ports_raw = raw.get("ports", {})
    ports_raw = ports_raw if isinstance(ports_raw, dict) else {}
    targets: list[PortTarget] = []
    raw_targets = ports_raw.get("targets", [])
    if isinstance(raw_targets, list):
        for index, item in enumerate(raw_targets[:MAX_EXTRA_SERVICES]):
            if not isinstance(item, dict):
                continue
            label = _clip(item.get("label", ""), 40)
            host = _clip(item.get("host", "127.0.0.1") or "127.0.0.1", 64)
            port = _as_int(item.get("port"), 0, 1)
            if not label or not 1 <= port <= 65535:
                continue
            icon = _clip(item.get("icon", ""), 16).lower()
            service_id = _clip(item.get("id", ""), 32) or _slugify(label, f"local-{index + 1}")
            targets.append(
                PortTarget(
                    id=service_id,
                    label=label,
                    host=host,
                    port=port,
                    icon=icon if icon in ALLOWED_ICONS else "server",
                    attach_service=_as_bool(item.get("attach_service"), True),
                )
            )
    ports = PortConfig(
        enabled=_as_bool(ports_raw.get("enabled"), True),
        targets=tuple(targets),
        timeout_sec=_as_float(ports_raw.get("timeout_sec"), 1.5, 0.1),
    )

    return CollectorConfig(
        telemetry_file=telemetry_file,
        timeout_sec=timeout_sec,
        docker=docker,
        fail2ban=fail2ban,
        certs=certs,
        ports=ports,
    )


def load_config(path: str) -> tuple[CollectorConfig, list[str]]:
    """Load config from JSON; a missing file yields defaults plus a warning."""
    warnings: list[str] = []
    try:
        raw_text = Path(path).read_text(encoding="utf-8")
    except FileNotFoundError:
        warnings.append(f"config not found ({path}); using defaults")
        return CollectorConfig(), warnings
    except (OSError, UnicodeDecodeError) as exc:
        raise ValueError(f"cannot read config {path}: {exc}") from exc
    try:
        decoded = json.loads(raw_text)
    except (ValueError, TypeError) as exc:
        raise ValueError(f"config {path} is not valid JSON: {exc}") from exc
    return parse_config(decoded), warnings


# ---------------------------------------------------------------------------
# Read-only subprocess helper
# ---------------------------------------------------------------------------

Runner = Callable[[Sequence[str], float], str]


def run_readonly(args: Sequence[str], timeout: float = DEFAULT_TIMEOUT) -> str:
    """Run a read-only command with an argument list; never use a shell."""
    if not args:
        raise ValueError("empty command")
    try:
        completed = subprocess.run(
            list(args),
            shell=False,
            check=False,
            stdin=subprocess.DEVNULL,
            stdout=subprocess.PIPE,
            stderr=subprocess.DEVNULL,
            timeout=timeout,
            text=True,
            encoding="utf-8",
            errors="replace",
        )
    except (FileNotFoundError, PermissionError, OSError, subprocess.SubprocessError):
        return ""
    if completed.returncode != 0:
        return ""
    return completed.stdout or ""


# ---------------------------------------------------------------------------
# Module 1: Docker container health
# ---------------------------------------------------------------------------

_DOCKER_UNIT_SEC = {
    "second": 1,
    "minute": 60,
    "hour": 3600,
    "day": 86400,
    "week": 604800,
    "month": 2592000,
    "year": 31536000,
}


def parse_docker_uptime(status: str) -> int:
    """Approximate seconds from strings like ``Up 3 days, 2 hours (healthy)``."""
    total = 0
    for amount, unit in re.findall(
        r"(\d+)\s*(second|minute|hour|day|week|month|year)s?", status.lower()
    ):
        total += int(amount) * _DOCKER_UNIT_SEC.get(unit, 0)
    if total == 0 and "less than a second" in status.lower():
        return 1
    if total == 0 and "about a minute" in status.lower():
        return 60
    return total


def parse_docker_ps(output: str) -> dict[str, dict[str, object]]:
    """Parse ``{{.Names}}\\t{{.Status}}`` output into a name -> state mapping."""
    parsed: dict[str, dict[str, object]] = {}
    for line in (output or "").splitlines():
        if "\t" not in line:
            continue
        name, _, status = line.partition("\t")
        name = name.strip()
        status = status.strip()
        if not name:
            continue
        lowered = status.lower()
        alive = lowered.startswith("up")
        if lowered.startswith("up") and "(unhealthy)" in lowered:
            health = "unhealthy"
        elif lowered.startswith("up") and "(healthy)" in lowered:
            health = "healthy"
        elif lowered.startswith("up"):
            health = "running"
        else:
            health = "stopped"
        parsed[name] = {
            "alive": alive,
            "health": health,
            "uptime_sec": parse_docker_uptime(status) if alive else 0,
            "status": _clip(status, 48),
        }
    return parsed


def collect_docker(
    config: DockerConfig,
    timeout: float = DEFAULT_TIMEOUT,
    runner: Runner = run_readonly,
) -> tuple[list[dict[str, object]], list[dict[str, str]], list[str]]:
    """Return ``(extra_services, custom_cards, warnings)`` for whitelisted containers."""
    warnings: list[str] = []
    if not config.active:
        return [], [], warnings
    output = runner(["docker", "ps", "--format", DOCKER_FORMAT], timeout)
    if not output.strip():
        warnings.append("docker unavailable or returned no data")
        return [], [], warnings
    states = parse_docker_ps(output)
    services: list[dict[str, object]] = []
    healthy = 0
    running = 0
    for name in config.containers:
        state = states.get(name)
        alive = bool(state and state["alive"])
        health = str(state["health"]) if state else "missing"
        if alive:
            running += 1
        if health == "healthy" or (alive and health == "running"):
            healthy += 1
        services.append(
            {
                "id": "docker-" + _slugify(name, "container"),
                "label": _clip(name, 40),
                "icon": "server",
                "process": "",
                "alive": alive,
                "uptime_sec": int(state["uptime_sec"]) if state else 0,
                "source": "docker",
                "detail": health if alive else "未运行",
            }
        )
    total = len(config.containers)
    unhealthy = sum(1 for item in services if item["alive"] and item["detail"] == "unhealthy")
    if running == 0:
        status = "error"
    elif running < total or unhealthy:
        status = "warn"
    else:
        status = "ok"
    cards = [
        {
            "title": "Docker 容器",
            "value": f"{running}/{total} 运行 · {healthy}/{total} Healthy",
            "status": status,
        }
    ]
    return services, cards, warnings


# ---------------------------------------------------------------------------
# Module 2: Fail2Ban SSH sentinel
# ---------------------------------------------------------------------------

F2B_PATTERNS = {
    "currently_failed": re.compile(r"Currently failed:\s*(\d+)", re.IGNORECASE),
    "total_failed": re.compile(r"Total failed:\s*(\d+)", re.IGNORECASE),
    "currently_banned": re.compile(r"Currently banned:\s*(\d+)", re.IGNORECASE),
    "total_banned": re.compile(r"Total banned:\s*(\d+)", re.IGNORECASE),
}


def parse_fail2ban_status(output: str) -> dict[str, int]:
    """Extract numeric counters only - banned IPs and usernames are discarded."""
    stats: dict[str, int] = {}
    for key, pattern in F2B_PATTERNS.items():
        match = pattern.search(output or "")
        if match:
            stats[key] = int(match.group(1))
    return stats


def build_fail2ban_card(stats: dict[str, int], warn_banned: int = 5) -> dict[str, str]:
    """Fun security card: totals only, no source IP and no username."""
    total_failed = max(0, int(stats.get("total_failed", 0)))
    banned = max(0, int(stats.get("currently_banned", stats.get("total_banned", 0))))
    status = "warn" if banned > warn_banned else "ok"
    return {
        "title": "安全哨兵",
        "value": f"拦截 {total_failed} 次 · 封禁 {banned} IP",
        "status": status,
    }


def collect_fail2ban(
    config: Fail2BanConfig,
    timeout: float = DEFAULT_TIMEOUT,
    runner: Runner = run_readonly,
) -> tuple[list[dict[str, str]], list[str]]:
    warnings: list[str] = []
    if not config.enabled:
        return [], warnings
    output = runner(["fail2ban-client", "status", config.jail], timeout)
    if not output.strip():
        warnings.append("fail2ban unavailable or jail not found")
        return [], warnings
    stats = parse_fail2ban_status(output)
    if not stats:
        warnings.append("fail2ban output not recognised")
        return [], warnings
    return [build_fail2ban_card(stats, config.warn_banned)], warnings


# ---------------------------------------------------------------------------
# Module 3: Let's Encrypt certificate health
# ---------------------------------------------------------------------------

_MONTHS = {
    "jan": 1, "feb": 2, "mar": 3, "apr": 4, "may": 5, "jun": 6,
    "jul": 7, "aug": 8, "sep": 9, "oct": 10, "nov": 11, "dec": 12,
}


def parse_openssl_enddate(output: str) -> datetime | None:
    """Parse ``notAfter=Sep  1 12:00:00 2026 GMT`` into an aware UTC datetime."""
    match = re.search(
        r"notAfter\s*=\s*([A-Za-z]{3})\s+(\d{1,2})\s+(\d{2}):(\d{2}):(\d{2})\s+(\d{4})\s*GMT",
        output or "",
    )
    if not match:
        return None
    month = _MONTHS.get(match.group(1).lower())
    if month is None:
        return None
    try:
        return datetime(
            int(match.group(6)),
            month,
            int(match.group(2)),
            int(match.group(3)),
            int(match.group(4)),
            int(match.group(5)),
            tzinfo=timezone.utc,
        )
    except ValueError:
        return None


def _is_archived_domain(name: str, ignore_domains: Iterable[str]) -> bool:
    lowered = name.lower()
    if any(lowered == item.lower() for item in ignore_domains):
        return True
    # certbot renewal copies (-0001, -0002, ...) and explicit archive dirs.
    return bool(re.search(r"-\d{4}$", lowered)) or "archive" in lowered or lowered.startswith(".")


def scan_certificates(directory: str, ignore_domains: Sequence[str] = ()) -> list[str]:
    """List ``fullchain.pem`` files for live, non-ignored, non-archived domains."""
    root = Path(directory)
    try:
        if not root.is_dir():
            return []
        entries = sorted(root.iterdir(), key=lambda item: item.name.lower())
    except (OSError, ValueError):
        return []
    found: list[str] = []
    for entry in entries:
        try:
            if not entry.is_dir() or _is_archived_domain(entry.name, ignore_domains):
                continue
        except OSError:
            continue
        candidate = entry / "fullchain.pem"
        if candidate.is_file():
            found.append(str(candidate))
    return found


def collect_certificates(
    config: CertConfig,
    timeout: float = DEFAULT_TIMEOUT,
    runner: Runner = run_readonly,
    now: datetime | None = None,
) -> tuple[list[dict[str, str]], list[str]]:
    warnings: list[str] = []
    if not config.enabled:
        return [], warnings
    certificates = scan_certificates(config.directory, config.ignore_domains)
    if not certificates:
        warnings.append("no certificates found")
        return [], warnings
    current = now or datetime.now(timezone.utc)
    valid = 0
    soonest: int | None = None
    for path in certificates:
        expiry = parse_openssl_enddate(
            runner(["openssl", "x509", "-enddate", "-noout", "-in", path], timeout)
        )
        if expiry is None:
            continue
        valid += 1
        days = int((expiry - current).total_seconds() // 86400)
        soonest = days if soonest is None else min(soonest, days)
    if valid == 0:
        warnings.append("certificate expiry could not be parsed")
        return [], warnings
    days_left = 0 if soonest is None else soonest
    if days_left <= 0:
        status = "error"
    elif days_left < config.warn_days:
        status = "warn"
    else:
        status = "ok"
    card = {
        "title": "HTTPS 证书",
        "value": f"{valid} 站有效 · 最近 {days_left} 天",
        "status": status,
    }
    return [card], warnings


# ---------------------------------------------------------------------------
# Module 4: loopback-only local service ports
# ---------------------------------------------------------------------------


def validate_loopback(host: str) -> str:
    """Return the canonical literal IP, or raise for anything non-loopback.

    Hostnames (including ``localhost``) are rejected outright: DNS resolution
    could point anywhere, which would turn this module into an SSRF primitive.
    """
    try:
        address = ipaddress.ip_address((host or "").strip())
    except ValueError as exc:
        raise ValueError("host must be a literal loopback IP address") from exc
    if not any(address in network for network in LOOPBACK_NETWORKS):
        raise ValueError("only 127.0.0.0/8 or ::1 targets are allowed")
    return str(address)


def probe_port(host: str, port: int, timeout: float = 1.5) -> bool:
    """TCP connect to a validated loopback address only."""
    address = validate_loopback(host)
    if not isinstance(port, int) or not 1 <= port <= 65535:
        raise ValueError("port must be between 1 and 65535")
    family = socket.AF_INET6 if ":" in address else socket.AF_INET
    try:
        with socket.socket(family, socket.SOCK_STREAM) as sock:
            sock.settimeout(max(0.1, float(timeout)))
            return sock.connect_ex((address, port)) == 0
    except (OSError, ValueError):
        return False


def collect_ports(
    config: PortConfig,
    prober: Callable[[str, int, float], bool] = probe_port,
) -> tuple[list[dict[str, object]], list[dict[str, str]], list[str]]:
    """Probe configured loopback ports; non-loopback targets are skipped."""
    warnings: list[str] = []
    if not config.enabled or not config.targets:
        return [], [], warnings
    services: list[dict[str, object]] = []
    online = 0
    for target in config.targets:
        try:
            # Validate before *any* connect call so a bad target can never
            # reach a custom prober or leak a DNS lookup.
            validate_loopback(target.host)
            if not isinstance(target.port, int) or not 1 <= target.port <= 65535:
                raise ValueError("invalid port")
            alive = bool(prober(target.host, target.port, config.timeout_sec))
        except ValueError:
            warnings.append(f"port target {target.id!r} rejected: not a loopback target")
            continue
        except (OSError, TypeError):
            alive = False
        if alive:
            online += 1
        if target.attach_service:
            services.append(
                {
                    "id": target.id,
                    "label": target.label,
                    "icon": target.icon,
                    "process": "",
                    "alive": alive,
                    "uptime_sec": 0,
                    "source": "local",
                    "detail": f"{target.host}:{target.port}",
                }
            )
    total = len(config.targets)
    if total == 0:
        return [], [], warnings
    # Targets rejected as non-loopback are excluded from the denominator.
    rejected = sum(1 for warning in warnings if "rejected" in warning)
    total -= rejected
    if total <= 0:
        return [], [], warnings
    status = "ok" if online == total else ("warn" if online else "error")
    card = {
        "title": "本机服务",
        "value": f"{online}/{total} 在线",
        "status": status,
    }
    return services, [card], warnings


# ---------------------------------------------------------------------------
# Telemetry assembly + atomic write
# ---------------------------------------------------------------------------


def _dedupe(items: Sequence[dict[str, object]], key: str, limit: int) -> list[dict[str, object]]:
    seen: set[str] = set()
    result: list[dict[str, object]] = []
    for item in items:
        marker = str(item.get(key, ""))
        if not marker or marker in seen:
            continue
        seen.add(marker)
        result.append(item)
        if len(result) >= limit:
            break
    return result


def build_telemetry(
    config: CollectorConfig,
    timeout: float | None = None,
    runner: Runner = run_readonly,
    prober: Callable[[str, int, float], bool] = probe_port,
    now: float | None = None,
) -> dict[str, object]:
    """Run every enabled module and return the sanitised snapshot."""
    effective_timeout = config.timeout_sec if timeout is None else timeout
    warnings: list[str] = []
    services: list[dict[str, object]] = []
    cards: list[dict[str, str]] = []

    docker_services, docker_cards, docker_warnings = collect_docker(
        config.docker, effective_timeout, runner
    )
    services.extend(docker_services)
    cards.extend(docker_cards)
    warnings.extend(docker_warnings)

    fail2ban_cards, fail2ban_warnings = collect_fail2ban(
        config.fail2ban, effective_timeout, runner
    )
    cards.extend(fail2ban_cards)
    warnings.extend(fail2ban_warnings)

    cert_cards, cert_warnings = collect_certificates(
        config.certs, effective_timeout, runner
    )
    cards.extend(cert_cards)
    warnings.extend(cert_warnings)

    port_services, port_cards, port_warnings = collect_ports(config.ports, prober)
    services.extend(port_services)
    cards.extend(port_cards)
    warnings.extend(port_warnings)

    unique_cards: list[dict[str, str]] = []
    seen_cards: set[tuple[str, str]] = set()
    for card in cards:
        key = (card.get("title", ""), card.get("value", ""))
        if key in seen_cards:
            continue
        seen_cards.add(key)
        unique_cards.append(card)
        if len(unique_cards) >= MAX_CARDS:
            break

    return {
        "schema_version": 1,
        "collected_at": int(time.time() if now is None else now),
        "extra_services": _dedupe(services, "id", MAX_EXTRA_SERVICES),
        "custom_cards": unique_cards,
        "warnings": warnings[:16],
    }


def write_telemetry_atomic(path: str, payload: dict[str, object]) -> int:
    """Write ``payload`` via a same-directory temp file + ``os.replace``.

    Returns the number of bytes written. The final file is ``0644``; the temp
    file is created ``0600`` so a half-written snapshot is never world-readable.
    """
    body = (
        json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True) + "\n"
    ).encode("utf-8")
    if len(body) > MAX_TELEMETRY_BYTES:
        raise ValueError(f"telemetry payload exceeds {MAX_TELEMETRY_BYTES} bytes")
    target = Path(path)
    directory = target.parent
    directory.mkdir(parents=True, exist_ok=True)
    fd, temporary = tempfile.mkstemp(prefix=".telemetry-", suffix=".tmp", dir=str(directory))
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(body)
            handle.flush()
            os.fsync(handle.fileno())
        os.chmod(temporary, stat.S_IRUSR | stat.S_IWUSR | stat.S_IRGRP | stat.S_IROTH)
        os.replace(temporary, target)
        temporary = ""
        try:
            dir_fd = os.open(str(directory), os.O_RDONLY)
        except OSError:
            dir_fd = -1
        if dir_fd >= 0:
            try:
                os.fsync(dir_fd)
            except OSError:
                pass
            finally:
                os.close(dir_fd)
    finally:
        if temporary:
            try:
                os.unlink(temporary)
            except OSError:
                pass
    return len(body)


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def _build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="hajimi_vps_collector.py",
        description="Read-only offline collector for the Hajimi VPS probe.",
    )
    parser.add_argument(
        "--config",
        default=DEFAULT_CONFIG_FILE,
        help=f"JSON config path (default {DEFAULT_CONFIG_FILE})",
    )
    parser.add_argument(
        "--telemetry-file",
        default="",
        help="override telemetry output path from the config",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="print the telemetry JSON instead of writing it",
    )
    parser.add_argument(
        "--print-config",
        action="store_true",
        help="print the effective config as JSON and exit",
    )
    return parser


def main(argv: Sequence[str] | None = None) -> int:
    args = _build_parser().parse_args(argv)
    try:
        config, warnings = load_config(args.config)
    except ValueError as exc:
        print(f"error: {exc}", file=sys.stderr)
        return 2
    if args.telemetry_file:
        config = CollectorConfig(
            telemetry_file=args.telemetry_file,
            timeout_sec=config.timeout_sec,
            docker=config.docker,
            fail2ban=config.fail2ban,
            certs=config.certs,
            ports=config.ports,
        )
    if args.print_config:
        print(
            json.dumps(
                {
                    "telemetry_file": config.telemetry_file,
                    "timeout_sec": config.timeout_sec,
                    "docker": {
                        "enabled": config.docker.enabled,
                        "containers": list(config.docker.containers),
                    },
                    "fail2ban": {
                        "enabled": config.fail2ban.enabled,
                        "jail": config.fail2ban.jail,
                        "warn_banned": config.fail2ban.warn_banned,
                    },
                    "certs": {
                        "enabled": config.certs.enabled,
                        "directory": config.certs.directory,
                        "ignore_domains": list(config.certs.ignore_domains),
                        "warn_days": config.certs.warn_days,
                    },
                    "ports": {
                        "enabled": config.ports.enabled,
                        "targets": [
                            {
                                "id": target.id,
                                "label": target.label,
                                "host": target.host,
                                "port": target.port,
                            }
                            for target in config.ports.targets
                        ],
                    },
                },
                ensure_ascii=False,
                indent=2,
                sort_keys=True,
            )
        )
        return 0

    payload = build_telemetry(config)
    for warning in warnings + list(payload.get("warnings", [])):
        print(f"warning: {warning}", file=sys.stderr)
    if args.dry_run:
        print(json.dumps(payload, ensure_ascii=False, indent=2, sort_keys=True))
        return 0
    try:
        write_telemetry_atomic(config.telemetry_file, payload)
    except (OSError, ValueError) as exc:
        print(f"error: cannot write telemetry: {exc}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
