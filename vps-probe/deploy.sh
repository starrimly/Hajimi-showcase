#!/usr/bin/env bash
#
# Hajimi VPS read-only probe — one-shot deployer (protocol v3).
#
# What it does (idempotent, read-only probe, no outbound network calls):
#   1. Creates the unprivileged system user/group  hajimi-probe
#   2. Installs the probe to  /opt/hajimi-probe/hajimi_vps_probe.py
#   3. Installs the offline collector to /opt/hajimi-probe/hajimi_vps_collector.py
#   4. Generates a 256-bit random token (printed once, never re-generated)
#   5. Seeds  /var/lib/hajimi-probe/custom_cards.json  (owned by root, read-only)
#   6. Writes the collector config + systemd timer (every 2 minutes)
#   7. Writes a hardened systemd unit for the zero-privilege HTTP probe
#   8. Prints a hajimilink://vps?... pairing URI + QR code for the phone app
#
# Privilege split:
#   * hajimi-probe.service   -> unprivileged, read-only, no Docker socket,
#                               no log access, no TLS private key.
#   * hajimi-probe-collector -> separate oneshot, the only unit that may touch
#                               Docker / fail2ban / certificates, writes
#                               /var/lib/hajimi-probe/telemetry.json (0644).
#
# Usage:
#   sudo bash deploy.sh                 # interactive (asks for bind address)
#   sudo bash deploy.sh --bind 127.0.0.1
#   sudo bash deploy.sh --public-url https://probe.example.com
#   sudo bash deploy.sh --uninstall
#
# The script never enables a proxy, never opens a firewall port, and never
# contacts the network. TLS/Nginx/Tailscale remain explicit operator choices.

set -euo pipefail

PROBE_USER="hajimi-probe"
PROBE_GROUP="hajimi-probe"
PROBE_HOME="/var/lib/hajimi-probe"
PROBE_OPT="/opt/hajimi-probe"
PROBE_SCRIPT="${PROBE_OPT}/hajimi_vps_probe.py"
COLLECTOR_SCRIPT="${PROBE_OPT}/hajimi_vps_collector.py"
ENV_FILE="/etc/hajimi-probe.env"
UNIT_FILE="/etc/systemd/system/hajimi-probe.service"
COLLECTOR_ENV_DIR="/etc/hajimi-probe"
COLLECTOR_CONFIG="${COLLECTOR_ENV_DIR}/collector.json"
COLLECTOR_UNIT="/etc/systemd/system/hajimi-probe-collector.service"
COLLECTOR_TIMER="/etc/systemd/system/hajimi-probe-collector.timer"
DEFAULT_PORT="9108"
DEFAULT_BIND="127.0.0.1"

BIND_HOST=""
PUBLIC_URL=""
PORT="${DEFAULT_PORT}"
TLS_CERT=""
TLS_KEY=""
UNINSTALL=0
ASSUME_YES=0

SCRIPT_DIR="$(cd -- "$(dirname -- "${BASH_SOURCE[0]}")" && pwd)"
SOURCE_SCRIPT="${SCRIPT_DIR}/hajimi_vps_probe.py"
SOURCE_COLLECTOR="${SCRIPT_DIR}/hajimi_vps_collector.py"

# ---------------------------------------------------------------------------
# Helpers
# ---------------------------------------------------------------------------

c_reset=$'\033[0m'; c_bold=$'\033[1m'; c_cyan=$'\033[36m'; c_red=$'\033[31m'
c_green=$'\033[32m'; c_yellow=$'\033[33m'

info()  { printf '%s[*]%s %s\n' "${c_cyan}" "${c_reset}" "$*"; }
ok()    { printf '%s[+]%s %s\n' "${c_green}" "${c_reset}" "$*"; }
warn()  { printf '%s[!]%s %s\n' "${c_yellow}" "${c_reset}" "$*" >&2; }
die()   { printf '%s[x]%s %s\n' "${c_red}" "${c_reset}" "$*" >&2; exit 1; }

usage() {
    cat <<'USAGE'
Hajimi VPS read-only probe — one-shot deployer (protocol v3).

USAGE:
  sudo bash deploy.sh [options]

OPTIONS:
  --bind <ip>         监听地址：127.0.0.1（配 Nginx）或 Tailscale 内网 IP
  --port <port>       监听端口，默认 9108
  --public-url <url>  手机访问的 HTTPS 基址，用于打印配对二维码
  --tls-cert <path>   PEM 证书路径（原生 TLS，需与 --tls-key 同时提供）
  --tls-key <path>    PEM 私钥路径
  --uninstall         停止并移除服务（保留数据目录与系统用户）
  -y, --yes           全部使用默认值，不交互
  -h, --help          显示本帮助

WHAT IT DOES:
  1. 创建低权限系统用户/组 hajimi-probe（nologin，无 sudo）
  2. 安装探针到 /opt/hajimi-probe/hajimi_vps_probe.py
  3. 安装离线采集器 /opt/hajimi-probe/hajimi_vps_collector.py
  4. 生成 256-bit 随机 Token（仅首次生成，之后复用）
  5. 初始化 /var/lib/hajimi-probe/custom_cards.json 示例文件
  6. 写采集器配置与 systemd timer（每 2 分钟一次，写 telemetry.json 0644）
  7. 写入零特权的 hajimi-probe.service（无 Docker socket、无日志/私钥读权限）
  8. 打印 hajimilink://vps?... 配对 URI 与终端二维码

本脚本不会开启代理、不会修改防火墙、不会主动访问网络。
USAGE
    exit 0
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        --bind)       BIND_HOST="${2:-}"; shift 2 ;;
        --bind=*)     BIND_HOST="${1#*=}"; shift ;;
        --port)       PORT="${2:-}"; shift 2 ;;
        --port=*)     PORT="${1#*=}"; shift ;;
        --public-url) PUBLIC_URL="${2:-}"; shift 2 ;;
        --public-url=*) PUBLIC_URL="${1#*=}"; shift ;;
        --tls-cert)   TLS_CERT="${2:-}"; shift 2 ;;
        --tls-cert=*) TLS_CERT="${1#*=}"; shift ;;
        --tls-key)    TLS_KEY="${2:-}"; shift 2 ;;
        --tls-key=*)  TLS_KEY="${1#*=}"; shift ;;
        --uninstall)  UNINSTALL=1; shift ;;
        -y|--yes)     ASSUME_YES=1; shift ;;
        -h|--help)    usage ;;
        *)            die "未知参数: $1（使用 --help 查看用法）" ;;
    esac
done

require_root() {
    [[ "$(id -u)" -eq 0 ]] || die "请使用 root 运行：sudo bash deploy.sh"
}

detect_python() {
    local candidate
    for candidate in python3 /usr/bin/python3 /usr/local/bin/python3; do
        if command -v "${candidate}" >/dev/null 2>&1; then
            if "${candidate}" -c 'import sys; raise SystemExit(0 if sys.version_info >= (3, 8) else 1)'; then
                command -v "${candidate}"
                return 0
            fi
        fi
    done
    die "需要 Python 3.8+（未找到可用的 python3）"
}

# Never echo the token; only the caller may print it once.
gen_token() {
    local py="$1"
    "${py}" -c 'import secrets; print(secrets.token_hex(32))'
}

detect_tailscale_ip() {
    command -v tailscale >/dev/null 2>&1 || return 1
    local ip
    ip="$(tailscale ip -4 2>/dev/null | head -n1 || true)"
    [[ -n "${ip}" ]] || return 1
    printf '%s\n' "${ip}"
}

guess_public_url() {
    if [[ -n "${PUBLIC_URL}" ]]; then
        printf '%s\n' "${PUBLIC_URL}"
        return 0
    fi
    local host="${BIND_HOST}"
    if [[ "${host}" == "127.0.0.1" || "${host}" == "::1" || -z "${host}" ]]; then
        printf 'https://<你的域名>\n'
        return 0
    fi
    printf 'https://%s:%s\n' "${host}" "${PORT}"
}

# ---------------------------------------------------------------------------
# Uninstall
# ---------------------------------------------------------------------------

do_uninstall() {
    require_root
    info "停止并移除 hajimi-probe"
    systemctl stop hajimi-probe-collector.timer 2>/dev/null || true
    systemctl stop hajimi-probe-collector.service 2>/dev/null || true
    systemctl disable hajimi-probe-collector.timer 2>/dev/null || true
    systemctl stop hajimi-probe.service 2>/dev/null || true
    systemctl disable hajimi-probe.service 2>/dev/null || true
    rm -f "${COLLECTOR_TIMER}" "${COLLECTOR_UNIT}" "${UNIT_FILE}"
    systemctl daemon-reload 2>/dev/null || true
    rm -rf "${PROBE_OPT}"
    rm -f "${ENV_FILE}"
    warn "保留 ${PROBE_HOME}/（custom_cards.json、telemetry.json）、${COLLECTOR_CONFIG} 与系统用户 ${PROBE_USER}"
    warn "如需彻底清理：sudo rm -rf ${PROBE_HOME} ${COLLECTOR_ENV_DIR} && sudo userdel ${PROBE_USER}"
    ok "已卸载服务；数据目录与用户保留，便于回滚"
    exit 0
}

# ---------------------------------------------------------------------------
# Main
# ---------------------------------------------------------------------------

[[ "${UNINSTALL}" -eq 1 ]] && do_uninstall

require_root
[[ -f "${SOURCE_SCRIPT}" ]] || die "未找到 ${SOURCE_SCRIPT}，请在 vps-probe/ 目录内运行本脚本"
[[ -f "${SOURCE_COLLECTOR}" ]] || die "未找到 ${SOURCE_COLLECTOR}，请确认采集器已随包上传"

PYTHON_BIN="$(detect_python)"
info "使用 Python: ${PYTHON_BIN}"

if [[ -z "${BIND_HOST}" ]]; then
    TS_IP="$(detect_tailscale_ip || true)"
    printf '\n%s请选择探针监听方式：%s\n' "${c_bold}" "${c_reset}"
    printf '  1) 127.0.0.1       仅本机，经 Nginx/HTTPS 反代（推荐，公网 VPS）\n'
    if [[ -n "${TS_IP}" ]]; then
        printf '  2) %-15s Tailscale 内网地址（推荐，手机与 VPS 同 tailnet）\n' "${TS_IP}"
    else
        printf '  2) <Tailscale IP>  未检测到 tailscale 命令\n'
    fi
    printf '  3) 手动输入内网 IP\n'
    printf '选择 [1]: '
    choice=""
    if [[ "${ASSUME_YES}" -eq 0 ]]; then read -r choice || true; fi
    case "${choice:-1}" in
        1) BIND_HOST="127.0.0.1" ;;
        2)
            [[ -n "${TS_IP}" ]] || die "未检测到 Tailscale IP，请先运行 tailscale up"
            BIND_HOST="${TS_IP}" ;;
        3)
            printf '请输入要绑定的内网 IP（例如 100.x.y.z 或 10.0.0.5）: '
            read -r BIND_HOST || true
            [[ -n "${BIND_HOST}" ]] || die "未提供 IP" ;;
        *) die "无效选择: ${choice}" ;;
    esac
fi

[[ "${PORT}" =~ ^[0-9]+$ ]] || die "--port 必须是数字"
(( PORT >= 1 && PORT <= 65535 )) || die "--port 超出范围"
[[ "${BIND_HOST}" != "0.0.0.0" && "${BIND_HOST}" != "::" ]] || \
    die "拒绝绑定 0.0.0.0/::（请使用 127.0.0.1 + Nginx，或 Tailscale 内网 IP）"
if [[ -n "${TLS_CERT}" || -n "${TLS_KEY}" ]]; then
    [[ -n "${TLS_CERT}" && -n "${TLS_KEY}" ]] || die "--tls-cert 与 --tls-key 必须同时提供"
    [[ -r "${TLS_CERT}" && -r "${TLS_KEY}" ]] || die "TLS 证书/私钥不可读"
fi

# --- user & directories ----------------------------------------------------
if ! getent group "${PROBE_GROUP}" >/dev/null 2>&1; then
    groupadd --system "${PROBE_GROUP}"
    ok "创建系统组 ${PROBE_GROUP}"
fi
if ! id -u "${PROBE_USER}" >/dev/null 2>&1; then
    useradd --system --gid "${PROBE_GROUP}" --home-dir "${PROBE_HOME}" \
            --no-create-home --shell /usr/sbin/nologin "${PROBE_USER}"
    ok "创建系统用户 ${PROBE_USER}（nologin，无 sudo）"
else
    info "系统用户 ${PROBE_USER} 已存在，复用"
fi

install -d -o root -g root -m 0755 "${PROBE_OPT}"
# The data directory is owned by the service user so the collector can create
# its temporary file and atomically replace telemetry.json; the probe (same
# user) reads it. custom_cards.json stays root-owned and read-only for them.
install -d -o "${PROBE_USER}" -g "${PROBE_GROUP}" -m 0770 "${PROBE_HOME}"
install -d -o root -g "${PROBE_GROUP}" -m 0750 "${COLLECTOR_ENV_DIR}"
install -o root -g root -m 0755 "${SOURCE_SCRIPT}" "${PROBE_SCRIPT}"
install -o root -g root -m 0755 "${SOURCE_COLLECTOR}" "${COLLECTOR_SCRIPT}"

# --- token & env file ------------------------------------------------------
if [[ -f "${ENV_FILE}" ]] && grep -q '^HAJIMI_PROBE_TOKEN=.\+' "${ENV_FILE}" 2>/dev/null; then
    info "复用现有 Token（${ENV_FILE}）"
    TOKEN="$(sed -n 's/^HAJIMI_PROBE_TOKEN=//p' "${ENV_FILE}" | head -n1)"
    TOKEN_REUSED=1
else
    TOKEN="$(gen_token "${PYTHON_BIN}")"
    TOKEN_REUSED=0
    ok "已生成 256-bit 随机 Token"
fi

HMAC_SECRET=""
if [[ -f "${ENV_FILE}" ]]; then
    HMAC_SECRET="$(sed -n 's/^HAJIMI_PROBE_HMAC_SECRET=//p' "${ENV_FILE}" | head -n1 || true)"
fi
CHOSEN_PORT="${PORT}"
RATE_LIMIT="60"

umask 077
{
    printf '# Hajimi VPS probe environment — mode 0600, root only.\n'
    printf '# The HTTP process reads this file but never gains Docker/log/key access.\n'
    printf 'HAJIMI_PROBE_TOKEN=%s\n' "${TOKEN}"
    if [[ -n "${HMAC_SECRET}" ]]; then
        printf 'HAJIMI_PROBE_HMAC_SECRET=%s\n' "${HMAC_SECRET}"
        # A stored >=32 char secret means HMAC was deliberately enabled before.
        if [[ ${#HMAC_SECRET} -ge 32 ]]; then
            printf 'HAJIMI_PROBE_REQUIRE_HMAC=1\n'
        fi
    fi
    printf 'HAJIMI_PROBE_BIND=%s\n' "${BIND_HOST}"
    printf 'HAJIMI_PROBE_PORT=%s\n' "${CHOSEN_PORT}"
    printf 'HAJIMI_PROBE_NODE_NAME=%s\n' "$(hostname -s 2>/dev/null || hostname)"
    printf 'HAJIMI_PROBE_PROCESSES=%s\n' "dsh-agent,fun-bot"
    printf 'HAJIMI_PROBE_SERVICES=%s\n' "dsh:DSH 助手:bot:dsh-agent,bot:趣味守护:script:fun-bot"
    printf 'HAJIMI_PROBE_CUSTOM_CARDS_FILE=%s/custom_cards.json\n' "${PROBE_HOME}"
    printf 'HAJIMI_PROBE_TELEMETRY_FILE=%s/telemetry.json\n' "${PROBE_HOME}"
    printf 'HAJIMI_PROBE_TELEMETRY_MAX_AGE=600\n'
    printf 'HAJIMI_PROBE_RATE_LIMIT=%s\n' "${RATE_LIMIT}"
    printf 'HAJIMI_PROBE_HMAC_WINDOW=60\n'
    # Only trust X-Real-IP when Nginx is the sole ingress.
    if [[ "${BIND_HOST}" == "127.0.0.1" || "${BIND_HOST}" == "::1" ]]; then
        printf 'HAJIMI_PROBE_TRUST_PROXY=1\n'
    else
        printf 'HAJIMI_PROBE_TRUST_PROXY=0\n'
    fi
    if [[ -n "${TLS_CERT}" ]]; then
        printf 'HAJIMI_PROBE_TLS_CERT=%s\n' "${TLS_CERT}"
        printf 'HAJIMI_PROBE_TLS_KEY=%s\n' "${TLS_KEY}"
    fi
} > "${ENV_FILE}"
chown root:root "${ENV_FILE}"
chmod 0600 "${ENV_FILE}"
ok "写入 ${ENV_FILE}（0600，仅 root 可读）"

# --- custom cards sample ---------------------------------------------------
CARDS_FILE="${PROBE_HOME}/custom_cards.json"
if [[ ! -f "${CARDS_FILE}" ]]; then
    cat > "${CARDS_FILE}" <<'JSON'
[
  {
    "title": "示例指标",
    "value": "改为你的自定义数值",
    "status": "info"
  },
  {
    "title": "CPU 温度",
    "value": "48 °C",
    "status": "ok"
  }
]
JSON
    ok "创建示例 ${CARDS_FILE}（最多 20 张，title ≤64 / value ≤96）"
else
    info "${CARDS_FILE} 已存在，未覆盖"
fi
chown root:"${PROBE_GROUP}" "${CARDS_FILE}"
chmod 0640 "${CARDS_FILE}"

# --- collector config ------------------------------------------------------
# The collector is the ONLY component allowed near Docker / fail2ban / certs.
# Container whitelist and port targets stay empty until the operator opts in.
# 0644 (not 0640) is required: the probe runs as hajimi-probe but must read the
# file to validate it; it contains no secrets (whitelists and thresholds only).
if [[ ! -f "${COLLECTOR_CONFIG}" ]]; then
    cat > "${COLLECTOR_CONFIG}" <<'JSON'
{
  "telemetry_file": "/var/lib/hajimi-probe/telemetry.json",
  "timeout_sec": 5,
  "docker": {
    "enabled": true,
    "containers": []
  },
  "fail2ban": {
    "enabled": true,
    "jail": "sshd",
    "warn_banned": 5
  },
  "certs": {
    "enabled": true,
    "directory": "/etc/letsencrypt/live",
    "ignore_domains": [],
    "warn_days": 14
  },
  "ports": {
    "enabled": true,
    "timeout_sec": 1.5,
    "targets": []
  }
}
JSON
    ok "创建采集器配置 ${COLLECTOR_CONFIG}（按需填写容器白名单/端口白名单）"
else
    info "${COLLECTOR_CONFIG} 已存在，未覆盖"
fi
chown root:root "${COLLECTOR_CONFIG}"
chmod 0644 "${COLLECTOR_CONFIG}"

# SupplementaryGroups=docker fails to start the unit when the group is absent
# (Docker not installed). Build the line conditionally.
COLLECTOR_GROUPS_LINE=""
if getent group docker >/dev/null 2>&1; then
    COLLECTOR_GROUPS_LINE="SupplementaryGroups=docker"
else
    warn "未检测到 docker 组：采集器将以无 Docker 权限运行（其余模块不受影响）"
fi

# --- collector systemd units (separate oneshot + timer) --------------------
cat > "${COLLECTOR_UNIT}" <<UNIT
[Unit]
Description=Hajimi VPS offline read-only collector (telemetry.json)
Documentation=file://${PROBE_OPT}/README.md
After=network-online.target
Wants=network-online.target

[Service]
Type=oneshot
User=root
Group=${PROBE_GROUP}
ExecStart=${PYTHON_BIN} ${COLLECTOR_SCRIPT} --config ${COLLECTOR_CONFIG}
TimeoutStartSec=120
${COLLECTOR_GROUPS_LINE}
# The collector only ever writes telemetry.json, atomically, via os.replace.
ReadWritePaths=${PROBE_HOME}
UMask=0022

# --- read-only hardening sandbox (loopback-only, no external network) -----
NoNewPrivileges=true
ProtectSystem=strict
ProtectHome=true
PrivateTmp=true
PrivateDevices=true
ProtectKernelTunables=true
ProtectKernelModules=true
ProtectKernelLogs=true
ProtectControlGroups=true
ProtectClock=true
ProtectHostname=true
RestrictAddressFamilies=AF_INET AF_INET6 AF_UNIX
IPAddressDeny=any
IPAddressAllow=localhost
RestrictSUIDSGID=true
RestrictRealtime=true
RestrictNamespaces=true
LockPersonality=true
SystemCallArchitectures=native
CapabilityBoundingSet=CAP_DAC_READ_SEARCH CAP_CHOWN CAP_FOWNER
AmbientCapabilities=
# Needed: docker (unix socket in /var/run), fail2ban socket, and cert expiry.
InaccessiblePaths=/root /home
UNIT
chmod 0644 "${COLLECTOR_UNIT}"

cat > "${COLLECTOR_TIMER}" <<'UNIT'
[Unit]
Description=Run the Hajimi VPS collector every 2 minutes

[Timer]
OnBootSec=30s
OnUnitActiveSec=2min
AccuracySec=15s
Unit=hajimi-probe-collector.service

[Install]
WantedBy=timers.target
UNIT
chmod 0644 "${COLLECTOR_TIMER}"
ok "写入采集器单元 ${COLLECTOR_UNIT} 与定时器 ${COLLECTOR_TIMER}"

# --- systemd unit ----------------------------------------------------------
cat > "${UNIT_FILE}" <<UNIT
[Unit]
Description=Hajimi read-only VPS probe (GET /status)
Documentation=file://${PROBE_OPT}/README.md
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
User=${PROBE_USER}
Group=${PROBE_GROUP}
EnvironmentFile=${ENV_FILE}
ExecStart=${PYTHON_BIN} ${PROBE_SCRIPT}
Restart=on-failure
RestartSec=3
TimeoutStopSec=10

# --- read-only hardening sandbox ------------------------------------------
NoNewPrivileges=true
ProtectSystem=strict
ProtectHome=true
PrivateTmp=true
PrivateDevices=true
PrivateUsers=true
ProtectKernelTunables=true
ProtectKernelModules=true
ProtectKernelLogs=true
ProtectControlGroups=true
ProtectClock=true
ProtectHostname=true
RestrictSUIDSGID=true
RestrictRealtime=true
RestrictNamespaces=true
LockPersonality=true
MemoryDenyWriteExecute=true
SystemCallArchitectures=native
SystemCallFilter=@system-service
SystemCallFilter=~@privileged @resources @obsolete @mount @debug @cpu-emulation
CapabilityBoundingSet=
AmbientCapabilities=
UMask=0077

# The HTTP probe reads only system counters, /proc, and two 0644/0640 files.
# No Docker socket, no journal access, no TLS private key path is reachable.
ReadOnlyPaths=/ /etc /usr /opt /var/lib/hajimi-probe
ReadWritePaths=
InaccessiblePaths=/root /home /var/run/docker.sock /etc/letsencrypt /var/log

[Install]
WantedBy=multi-user.target
UNIT
chmod 0644 "${UNIT_FILE}"
ok "写入加固版 systemd 单元 ${UNIT_FILE}"

systemctl daemon-reload
systemctl enable hajimi-probe.service >/dev/null 2>&1 || true
systemctl restart hajimi-probe.service
systemctl start hajimi-probe-collector.service >/dev/null 2>&1 || \
    warn "首轮采集失败（Docker/Fail2Ban/证书未安装属正常），后续由 timer 重试"
if systemctl enable --now hajimi-probe-collector.timer >/dev/null 2>&1; then
    ok "采集器定时器已启用（每 2 分钟写 telemetry.json）"
else
    warn "无法启用 hajimi-probe-collector.timer，请检查 systemd"
fi

sleep 1
if ! systemctl is-active --quiet hajimi-probe.service; then
    die "服务启动失败，请运行：journalctl -u hajimi-probe.service -n 50 --no-pager"
fi
ok "服务已启动并设为开机自启"

# --- self-check (loopback works regardless of bind address) ----------------
CHECK_URL="http://127.0.0.1:${CHOSEN_PORT}/status"
if command -v curl >/dev/null 2>&1; then
    code="$(curl -s -o /dev/null -w '%{http_code}' --max-time 3 "${CHECK_URL}" || true)"
    [[ "${code}" == "401" ]] && ok "鉴权自检通过（未带 Token 返回 401）" || \
        warn "自检返回 ${code:-无响应}（若绑定到非回环地址，这是正常的）"
fi

# --- pairing QR ------------------------------------------------------------
EFFECTIVE_URL="${PUBLIC_URL}"
if [[ -z "${EFFECTIVE_URL}" ]]; then
    echo
    printf '%s请输入手机访问该探针的公网 HTTPS 地址（留空则跳过二维码）%s\n' "${c_bold}" "${c_reset}"
    printf '  例如 https://probe.example.com\n> '
    read -r EFFECTIVE_URL || true
fi

QR_ARGS=()
if [[ -n "${EFFECTIVE_URL}" ]]; then
    QR_ARGS=(--print-qr --public-url "${EFFECTIVE_URL}")
    [[ "${ASSUME_YES}" -eq 1 ]] && QR_ARGS+=(--plain-qr)
fi

echo
printf '%s==================== 部署完成 ====================%s\n' "${c_bold}" "${c_reset}"
printf '  监听地址 : %s:%s (只读 GET /status, GET /health)\n' "${BIND_HOST}" "${CHOSEN_PORT}"
printf '  服务命令 : systemctl status hajimi-probe\n'
printf '  实时日志 : journalctl -u hajimi-probe -f\n'
printf '  配置文件 : %s (0600)\n' "${ENV_FILE}"
printf '  自定义卡 : %s\n' "${CARDS_FILE}"
printf '  采集配置 : %s (0640，容器/端口白名单)\n' "${COLLECTOR_CONFIG}"
printf '  遥测快照 : %s/telemetry.json (0644，每 2 分钟刷新)\n' "${PROBE_HOME}"
printf '  采集状态 : systemctl status hajimi-probe-collector.timer\n'
printf '  采集日志 : journalctl -u hajimi-probe-collector -n 50 --no-pager\n'
echo

if [[ "${TOKEN_REUSED}" -eq 0 ]]; then
    printf '%sToken（只显示这一次，请立即保存到密码管理器）：%s\n' "${c_yellow}" "${c_reset}"
    printf '  %s\n\n' "${TOKEN}"
else
    printf 'Token 已复用，可用以下命令查看（需 root）：\n'
    printf '  sudo sed -n "s/^HAJIMI_PROBE_TOKEN=//p" %s\n\n' "${ENV_FILE}"
fi

if [[ ${#QR_ARGS[@]} -gt 0 ]]; then
    HAJIMI_PROBE_TOKEN="${TOKEN}" HAJIMI_PROBE_HMAC_SECRET="${HMAC_SECRET}" \
        "${PYTHON_BIN}" "${PROBE_SCRIPT}" "${QR_ARGS[@]}" || \
        warn "二维码生成失败，可手动拼接 URI"
else
    printf '未提供公网地址，稍后可手动生成二维码：\n'
    printf '  sudo HAJIMI_PROBE_TOKEN=$(sed -n "s/^HAJIMI_PROBE_TOKEN=//p" %s) \\\n' "${ENV_FILE}"
    printf '    %s %s --print-qr --public-url https://<你的域名>\n' "${PYTHON_BIN}" "${PROBE_SCRIPT}"
fi

echo
printf '%s下一步（按需二选一）：%s\n' "${c_bold}" "${c_reset}"
cat <<'HINT'
  A. Nginx HTTPS 反代（仅当绑定 127.0.0.1）—— 追加到 server{} 中：

       location = /status {
           proxy_pass http://127.0.0.1:9108/status;
           proxy_set_header Host $host;
           proxy_set_header X-Real-IP $remote_addr;
           add_header Cache-Control "no-store" always;
       }
       location = /health {
           proxy_pass http://127.0.0.1:9108/health;
           proxy_set_header Host $host;
           proxy_set_header X-Real-IP $remote_addr;
       }

     Nginx 固定 Host，探针自身再拒绝任何带 Origin 的浏览器请求；
     不要额外下发 Access-Control-Allow-Origin。

     然后：nginx -t && systemctl reload nginx

  B. Tailscale 直连（绑定 100.x.y.z 时）：
       tailscale up --advertise-tags=tag:vps
       手机安装 Tailscale 并登录同一 tailnet，再在内网地址访问 /status

  安全提示：URI 内含 Bearer Token（以及可选的 HMAC Secret），等同于密码；
  不要截图发群、不要提交 Git。
HINT
