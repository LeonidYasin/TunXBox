#!/usr/bin/env bash
# TunXBox Global Exit VPS one-command installer (sing-box + Shadowsocks 2022).
# Features:
#   - Auto-installs missing OS dependencies (curl, tar, openssl, iproute2/ss, ca-certificates, optional qrencode)
#   - Probes TCP+UDP (IPv4/IPv6) ports and automatically picks a free port when occupied
#   - Atomically validates config before applying, configures systemd + ufw/firewalld
#   - Outputs ready ss:// URI (IPv4 or [IPv6]) and terminal QR code for TunXBox

set -euo pipefail

APP_NAME="TunXBox Exit VPS"
DEFAULT_PORT="8443"
DEFAULT_METHOD="2022-blake3-aes-128-gcm"
DEFAULT_TAG="TunXBox-Exit-VPS"
CONFIG_DIR="/etc/tunxbox-exit"
SERVICE_NAME="tunxbox-exit"
SINGBOX_VERSION="1.11.4"

ACTION="install"
PORT=""
PUBLIC_HOST=""
DRY_RUN=0
ASSUME_YES=0
STRICT_PORT=0
BUSY_PORTS_OVERRIDE="${TUNXBOX_BUSY_PORTS:-}"

log() { printf '[tunxbox-exit] %s\n' "$*" >&2; }
warn() { printf '[tunxbox-exit][WARN] %s\n' "$*" >&2; }
die() { printf '[tunxbox-exit][ERROR] %s\n' "$*" >&2; exit 1; }

usage() {
    cat <<'EOF'
Usage: install-exit-vps.sh [OPTIONS]

Installs or manages a lightweight sing-box Shadowsocks 2022 endpoint for
TunXBox Global Exit VPS (TCP + UDP).

Options:
  --port <PORT>        Preferred TCP/UDP port (default: 8443; auto-picks free if busy)
  --strict-port        Fail instead of choosing another port if --port is busy
  --host <IP_OR_HOST>  Public server IPv4/IPv6/domain for generated ss:// link
  --config-dir <DIR>   Override config directory (default: /etc/tunxbox-exit)
  --busy-ports <LIST>  Comma-separated simulated busy ports (for --dry-run testing)
  --show               Print current status and ready ss:// URI (+ QR if available)
  --rotate             Generate a new Shadowsocks 2022 key and restart service
  --uninstall          Stop/remove tunxbox-exit service, firewall rule, and config dir
  --dry-run            Generate config & ss:// link locally without systemd/install
  --yes                Non-interactive mode
  -h, --help           Show this help message
EOF
}

while [ "$#" -gt 0 ]; do
    case "$1" in
        --port)
            [ "$#" -ge 2 ] || die "--port requires a value"
            PORT="$2"
            shift 2
            ;;
        --strict-port) STRICT_PORT=1; shift ;;
        --host)
            [ "$#" -ge 2 ] || die "--host requires a value"
            PUBLIC_HOST="$2"
            shift 2
            ;;
        --config-dir)
            [ "$#" -ge 2 ] || die "--config-dir requires a value"
            CONFIG_DIR="$2"
            shift 2
            ;;
        --busy-ports)
            [ "$#" -ge 2 ] || die "--busy-ports requires a value"
            BUSY_PORTS_OVERRIDE="$2"
            shift 2
            ;;
        --show) ACTION="show"; shift ;;
        --rotate) ACTION="rotate"; shift ;;
        --uninstall) ACTION="uninstall"; shift ;;
        --dry-run) DRY_RUN=1; shift ;;
        --yes|-y) ASSUME_YES=1; shift ;;
        -h|--help) usage; exit 0 ;;
        *) die "Unknown option: $1 (use --help)" ;;
    esac
done

CONFIG_FILE="${CONFIG_DIR}/config.json"
META_FILE="${CONFIG_DIR}/endpoint.env"
SERVICE_FILE="/etc/systemd/system/${SERVICE_NAME}.service"

require_root_if_live() {
    if [ "$DRY_RUN" -eq 0 ] && [ "${EUID:-$(id -u)}" -ne 0 ]; then
        die "Please run as root (e.g. curl -fsSL ... | sudo bash)"
    fi
}

validate_port() {
    local p="$1"
    case "$p" in
        ''|*[!0-9]*) die "Invalid port: '$p'" ;;
    esac
    if [ "$p" -lt 1 ] || [ "$p" -gt 65535 ]; then
        die "Port out of range (1..65535): $p"
    fi
}

install_os_dependencies() {
    if [ "$DRY_RUN" -eq 1 ]; then
        log "[dry-run] Skipping OS package installation"
        return 0
    fi

    local missing_core=()
    command -v curl >/dev/null 2>&1 || missing_core+=(curl)
    command -v tar >/dev/null 2>&1 || missing_core+=(tar)
    command -v gzip >/dev/null 2>&1 || missing_core+=(gzip)
    command -v openssl >/dev/null 2>&1 || missing_core+=(openssl)
    if ! command -v ss >/dev/null 2>&1 && ! command -v netstat >/dev/null 2>&1 && ! command -v lsof >/dev/null 2>&1; then
        missing_core+=(iproute2)
    fi

    local need_qrencode=0
    if ! command -v qrencode >/dev/null 2>&1; then
        need_qrencode=1
    fi

    if [ "${#missing_core[@]}" -eq 0 ] && [ "$need_qrencode" -eq 0 ]; then
        return 0
    fi

    if command -v apt-get >/dev/null 2>&1; then
        export DEBIAN_FRONTEND=noninteractive
        log "Updating apt index and installing dependencies: ${missing_core[*]} ca-certificates..."
        apt-get update -qq
        local apt_pkgs=(ca-certificates)
        for dep in "${missing_core[@]}"; do
            apt_pkgs+=("$dep")
        done
        apt-get install -y -qq "${apt_pkgs[@]}"
        if [ "$need_qrencode" -eq 1 ]; then
            apt-get install -y -qq qrencode >/dev/null 2>&1 || true
        fi
    elif command -v dnf >/dev/null 2>&1 || command -v yum >/dev/null 2>&1; then
        local pm="dnf"
        command -v dnf >/dev/null 2>&1 || pm="yum"
        local rpm_pkgs=(ca-certificates)
        for dep in "${missing_core[@]}"; do
            if [ "$dep" = "iproute2" ]; then
                rpm_pkgs+=(iproute)
            else
                rpm_pkgs+=("$dep")
            fi
        done
        log "Installing dependencies via ${pm}: ${rpm_pkgs[*]}..."
        "$pm" install -y -q "${rpm_pkgs[@]}"
        if [ "$need_qrencode" -eq 1 ]; then
            "$pm" install -y -q qrencode >/dev/null 2>&1 || true
        fi
    elif command -v pacman >/dev/null 2>&1; then
        local pac_pkgs=(ca-certificates)
        for dep in "${missing_core[@]}"; do
            pac_pkgs+=("$dep")
        done
        log "Installing dependencies via pacman: ${pac_pkgs[*]}..."
        pacman -Sy --noconfirm --needed "${pac_pkgs[@]}"
        if [ "$need_qrencode" -eq 1 ]; then
            pacman -S --noconfirm --needed qrencode >/dev/null 2>&1 || true
        fi
    elif command -v apk >/dev/null 2>&1; then
        local apk_pkgs=(ca-certificates bash)
        for dep in "${missing_core[@]}"; do
            apk_pkgs+=("$dep")
        done
        log "Installing dependencies via apk: ${apk_pkgs[*]}..."
        apk add --no-cache "${apk_pkgs[@]}"
        if [ "$need_qrencode" -eq 1 ]; then
            apk add --no-cache libqrencode-tools >/dev/null 2>&1 || true
        fi
    elif command -v zypper >/dev/null 2>&1; then
        local zyp_pkgs=(ca-certificates)
        for dep in "${missing_core[@]}"; do
            if [ "$dep" = "iproute2" ]; then
                zyp_pkgs+=(iproute2)
            else
                zyp_pkgs+=("$dep")
            fi
        done
        zypper --non-interactive install -y "${zyp_pkgs[@]}"
        if [ "$need_qrencode" -eq 1 ]; then
            zypper --non-interactive install -y qrencode >/dev/null 2>&1 || true
        fi
    else
        [ "${#missing_core[@]}" -eq 0 ] || die "Missing required tools (${missing_core[*]}) and no supported package manager found"
    fi
}

url_encode_ascii() {
    local s="$1"
    local i ch out=""
    local LC_ALL=C
    for ((i = 0; i < ${#s}; i++)); do
        ch="${s:i:1}"
        case "$ch" in
            [A-Za-z0-9._~-]) out+="$ch" ;;
            *)
                printf -v ch '%%%02X' "'$ch"
                out+="$ch"
                ;;
        esac
    done
    printf '%s' "$out"
}

format_host_for_uri() {
    local h="$1"
    if [[ "$h" == *:* ]] && [[ "$h" != \[*\] ]]; then
        printf '[%s]' "$h"
    else
        printf '%s' "$h"
    fi
}

generate_ss2022_key() {
    if command -v openssl >/dev/null 2>&1; then
        openssl rand -base64 16 | tr -d '\r\n'
    elif command -v python3 >/dev/null 2>&1; then
        python3 -c 'import os,base64; print(base64.b64encode(os.urandom(16)).decode(), end="")'
    else
        head -c 16 /dev/urandom | base64 | tr -d '\r\n'
    fi
}

is_own_service_port() {
    local port="$1"
    [ "$DRY_RUN" -eq 0 ] || return 1
    [ -f "$META_FILE" ] || return 1
    local saved_port
    saved_port="$(grep -E '^PORT=' "$META_FILE" 2>/dev/null | cut -d= -f2- || true)"
    [ "$saved_port" = "$port" ] || return 1
    command -v systemctl >/dev/null 2>&1 && systemctl is-active --quiet "${SERVICE_NAME}" 2>/dev/null
}

is_port_busy() {
    local port="$1"

    # Simulated busy list (deterministic tests + offline dry-run verification)
    if [ -n "$BUSY_PORTS_OVERRIDE" ]; then
        local IFS=','
        for bp in $BUSY_PORTS_OVERRIDE; do
            if [ "${bp// /}" = "$port" ]; then
                return 0
            fi
        done
    fi

    if [ "$DRY_RUN" -eq 1 ]; then
        return 1
    fi

    if is_own_service_port "$port"; then
        return 1
    fi

    if command -v ss >/dev/null 2>&1; then
        if ss -H -tuln 2>/dev/null | awk '{print $5}' | grep -Eq "(:|\\])${port}\$"; then
            return 0
        fi
    elif command -v netstat >/dev/null 2>&1; then
        if netstat -tuln 2>/dev/null | awk '{print $4}' | grep -Eq "(:|\\])${port}\$"; then
            return 0
        fi
    elif command -v lsof >/dev/null 2>&1; then
        if lsof -iTCP:"${port}" -iUDP:"${port}" -sTCP:LISTEN -nP >/dev/null 2>&1; then
            return 0
        fi
        if lsof -iUDP:"${port}" -nP >/dev/null 2>&1; then
            return 0
        fi
    fi

    if command -v python3 >/dev/null 2>&1; then
        if ! python3 - "$port" <<'PYEOF' >/dev/null 2>&1; then
import socket, sys
port = int(sys.argv[1])
for fam in (socket.AF_INET6, socket.AF_INET):
    for kind in (socket.SOCK_STREAM, socket.SOCK_DGRAM):
        try:
            s = socket.socket(fam, kind)
        except OSError:
            continue
        try:
            if fam == socket.AF_INET6:
                s.setsockopt(socket.IPPROTO_IPV6, socket.IPV6_V6ONLY, 1)
                s.bind(("::", port))
            else:
                s.bind(("0.0.0.0", port))
        except OSError:
            s.close()
            sys.exit(1)
        s.close()
PYEOF
            return 0
        fi
    fi

    return 1
}

choose_free_port() {
    local preferred="$1"
    validate_port "$preferred"

    if ! is_port_busy "$preferred"; then
        printf '%s' "$preferred"
        return 0
    fi

    if [ "$STRICT_PORT" -eq 1 ]; then
        die "Port ${preferred} (TCP/UDP) is already in use and --strict-port was specified"
    fi

    warn "Port ${preferred} (TCP/UDP) is already in use — searching for a free port..."

    local candidate offset
    for ((offset = 1; offset <= 50; offset++)); do
        candidate=$((preferred + offset))
        if [ "$candidate" -le 65535 ] && ! is_port_busy "$candidate"; then
            log "Selected free port: ${candidate}"
            printf '%s' "$candidate"
            return 0
        fi
    done

    for candidate in 9443 10443 18443 24443 34443 44443; do
        if ! is_port_busy "$candidate"; then
            log "Selected free fallback port: ${candidate}"
            printf '%s' "$candidate"
            return 0
        fi
    done

    local tries=0
    while [ "$tries" -lt 30 ]; do
        candidate=$((10000 + (RANDOM % 45000)))
        if ! is_port_busy "$candidate"; then
            log "Selected free random port: ${candidate}"
            printf '%s' "$candidate"
            return 0
        fi
        tries=$((tries + 1))
    done

    die "Could not find an available TCP/UDP port"
}

detect_public_ip() {
    if [ -n "$PUBLIC_HOST" ]; then
        printf '%s' "$PUBLIC_HOST"
        return 0
    fi
    if [ "$DRY_RUN" -eq 1 ]; then
        printf '%s' "203.0.113.10"
        return 0
    fi
    local ip=""
    for url in "https://api.ipify.org" "https://ifconfig.me/ip" "https://icanhazip.com" "https://ident.me"; do
        ip=$(curl -fsS --max-time 4 -4 "$url" 2>/dev/null | tr -d '[:space:]' || true)
        if [[ "$ip" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
            printf '%s' "$ip"
            return 0
        fi
    done
    # IPv6 fallback if server has no IPv4 egress
    for url in "https://api64.ipify.org" "https://ifconfig.me/ip"; do
        ip=$(curl -fsS --max-time 4 -6 "$url" 2>/dev/null | tr -d '[:space:]' || true)
        if [[ "$ip" == *:* ]]; then
            printf '%s' "$ip"
            return 0
        fi
    done
    ip=$(hostname -I 2>/dev/null | awk '{print $1}' || true)
    printf '%s' "${ip:-YOUR_VPS_IP}"
}

detect_arch() {
    case "$(uname -m)" in
        x86_64|amd64) printf 'amd64' ;;
        aarch64|arm64) printf 'arm64' ;;
        armv7l|armhf) printf 'armv7' ;;
        i386|i686) printf '386' ;;
        *) die "Unsupported CPU architecture: $(uname -m)" ;;
    esac
}

find_singbox_bin() {
    if command -v sing-box >/dev/null 2>&1; then
        command -v sing-box
        return 0
    fi
    if [ -x /usr/local/bin/sing-box ]; then
        printf '/usr/local/bin/sing-box'
        return 0
    fi
    return 1
}

install_singbox() {
    if find_singbox_bin >/dev/null 2>&1; then
        log "Found existing $(find_singbox_bin): $($(find_singbox_bin) version 2>/dev/null | head -n1 || true)"
        return 0
    fi
    if [ "$DRY_RUN" -eq 1 ]; then
        log "[dry-run] Skipping sing-box binary installation"
        return 0
    fi

    local arch tarball url tmpdir
    arch="$(detect_arch)"
    tmpdir="$(mktemp -d)"
    trap 'rm -rf "$tmpdir"' RETURN

    log "Installing sing-box v${SINGBOX_VERSION} (linux-${arch})..."
    url="https://github.com/SagerNet/sing-box/releases/download/v${SINGBOX_VERSION}/sing-box-${SINGBOX_VERSION}-linux-${arch}.tar.gz"
    tarball="${tmpdir}/sing-box.tar.gz"
    curl -fsSL --retry 3 --retry-delay 2 "$url" -o "$tarball"
    tar -xzf "$tarball" -C "$tmpdir"
    install -m 0755 "${tmpdir}/sing-box-${SINGBOX_VERSION}-linux-${arch}/sing-box" /usr/local/bin/sing-box
    log "Installed /usr/local/bin/sing-box ($("/usr/local/bin/sing-box" version 2>/dev/null | head -n1 || true))"
}

write_config() {
    local port="$1"
    local password="$2"
    local host="$3"

    mkdir -p "$CONFIG_DIR"
    chmod 700 "$CONFIG_DIR"

    local tmp_cfg="${CONFIG_FILE}.tmp.$$"
    cat > "$tmp_cfg" <<EOF
{
  "log": {
    "level": "warn",
    "timestamp": true
  },
  "inbounds": [
    {
      "type": "shadowsocks",
      "tag": "ss-exit-in",
      "listen": "::",
      "listen_port": ${port},
      "method": "${DEFAULT_METHOD}",
      "password": "${password}"
    }
  ],
  "outbounds": [
    {
      "type": "direct",
      "tag": "direct"
    }
  ]
}
EOF
    chmod 600 "$tmp_cfg"

    if find_singbox_bin >/dev/null 2>&1; then
        "$(find_singbox_bin)" check -c "$tmp_cfg" || {
            rm -f "$tmp_cfg"
            die "Generated sing-box config failed validation"
        }
    fi

    mv -f "$tmp_cfg" "$CONFIG_FILE"

    cat > "$META_FILE" <<EOF
PORT=${port}
METHOD=${DEFAULT_METHOD}
PASSWORD=${password}
HOST=${host}
EOF
    chmod 600 "$META_FILE"
}

tune_network_sysctl() {
    # Best-effort BBR + UDP buffer tuning (ignored silently on restricted containers like OpenVZ/LXC)
    [ "$DRY_RUN" -eq 0 ] || return 0
    if [ -w /proc/sys/net/core/default_qdisc ] && [ -w /proc/sys/net/ipv4/tcp_congestion_control ]; then
        if grep -qw bbr /proc/sys/net/ipv4/tcp_available_congestion_control 2>/dev/null; then
            sysctl -q -w net.core.default_qdisc=fq 2>/dev/null || true
            sysctl -q -w net.ipv4.tcp_congestion_control=bbr 2>/dev/null || true
        fi
    fi
}

install_systemd_service() {
    local sb_bin
    sb_bin="$(find_singbox_bin)" || die "sing-box binary not found"
    command -v systemctl >/dev/null 2>&1 || die "systemd/systemctl is required for live service management"

    cat > "$SERVICE_FILE" <<EOF
[Unit]
Description=${APP_NAME} (sing-box Shadowsocks 2022)
Documentation=https://github.com/LeonidYasin/TunXBox/blob/master/docs/global-exit-vps.md
After=network-online.target
Wants=network-online.target

[Service]
Type=simple
ExecStart=${sb_bin} run -c ${CONFIG_FILE}
Restart=on-failure
RestartSec=3s
LimitNOFILE=65536
CapabilityBoundingSet=CAP_NET_BIND_SERVICE
AmbientCapabilities=CAP_NET_BIND_SERVICE
NoNewPrivileges=true

[Install]
WantedBy=multi-user.target
EOF

    systemctl daemon-reload
    systemctl enable --now "${SERVICE_NAME}"
    systemctl restart "${SERVICE_NAME}"
    sleep 1
    systemctl is-active --quiet "${SERVICE_NAME}" || die "${SERVICE_NAME} failed to start (check: journalctl -u ${SERVICE_NAME} -n 30)"
}

configure_firewall() {
    local port="$1"
    local opened=0
    if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -qi "Status: active"; then
        ufw allow "${port}/tcp" comment "TunXBox Exit VPS" >/dev/null || true
        ufw allow "${port}/udp" comment "TunXBox Exit VPS" >/dev/null || true
        log "Allowed ${port}/tcp and ${port}/udp in ufw"
        opened=1
    fi
    if command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd --state >/dev/null 2>&1; then
        firewall-cmd --permanent --add-port="${port}/tcp" >/dev/null || true
        firewall-cmd --permanent --add-port="${port}/udp" >/dev/null || true
        firewall-cmd --reload >/dev/null || true
        log "Allowed ${port}/tcp and ${port}/udp in firewalld"
        opened=1
    fi
    if [ "$opened" -eq 0 ]; then
        log "No active ufw/firewalld detected — ensure ${port}/tcp and ${port}/udp are open in your cloud firewall / Security Group"
    fi
}

print_endpoint_summary() {
    [ -f "$META_FILE" ] || die "Endpoint metadata not found at ${META_FILE}"
    local SAVED_PORT SAVED_METHOD SAVED_PASSWORD SAVED_HOST
    SAVED_PORT="$(grep -E '^PORT=' "$META_FILE" | cut -d= -f2-)"
    SAVED_METHOD="$(grep -E '^METHOD=' "$META_FILE" | cut -d= -f2-)"
    SAVED_PASSWORD="$(grep -E '^PASSWORD=' "$META_FILE" | cut -d= -f2-)"
    SAVED_HOST="$(grep -E '^HOST=' "$META_FILE" | cut -d= -f2-)"

    local enc_pass uri_host uri
    # Keep ':' unencoded between method and password so OkHttp (Android) and URI parsers split user:pass cleanly.
    enc_pass="$(url_encode_ascii "${SAVED_PASSWORD}")"
    uri_host="$(format_host_for_uri "${SAVED_HOST}")"
    uri="ss://${SAVED_METHOD}:${enc_pass}@${uri_host}:${SAVED_PORT}#${DEFAULT_TAG}"

    printf '\n============================================================\n'
    printf ' %s Ready\n' "$APP_NAME"
    printf '============================================================\n'
    printf 'Host:      %s\n' "$SAVED_HOST"
    printf 'Port:      %s (TCP + UDP)\n' "$SAVED_PORT"
    printf 'Method:    %s\n' "$SAVED_METHOD"
    printf 'Config:    %s\n' "$CONFIG_FILE"
    printf '\nTunXBox Import URI (copy & paste or scan QR):\n%s\n\n' "$uri"

    if [ "$DRY_RUN" -eq 0 ]; then
        if command -v qrencode >/dev/null 2>&1; then
            qrencode -t ANSIUTF8 "$uri" || true
        elif command -v python3 >/dev/null 2>&1 && python3 -c "import qrcode" >/dev/null 2>&1; then
            python3 - "$uri" <<'PYEOF'
import sys, qrcode
qr = qrcode.QRCode(border=1)
qr.add_data(sys.argv[1])
qr.print_ascii(invert=True)
PYEOF
        else
            log "Tip: paste the ss:// URI above into TunXBox (or transfer via QR / browser tv-transfer.html)."
        fi
    fi

    printf 'Next steps in TunXBox:\n'
    printf '  1. Import the ss:// link above (keep it in "My Servers" group).\n'
    printf '  2. Open "Global Exit VPS (Static IP)" and select "%s".\n' "$DEFAULT_TAG"
    printf '  3. Keep RU Protection ON — external sites will see %s.\n' "$SAVED_HOST"
    printf '============================================================\n'
}

do_uninstall() {
    require_root_if_live
    if [ "$DRY_RUN" -eq 1 ]; then
        rm -rf "$CONFIG_DIR"
        log "[dry-run] Removed ${CONFIG_DIR}"
        return 0
    fi
    local old_port=""
    if [ -f "$META_FILE" ]; then
        old_port="$(grep -E '^PORT=' "$META_FILE" | cut -d= -f2- || true)"
    fi
    if command -v systemctl >/dev/null 2>&1 && systemctl list-unit-files | grep -q "^${SERVICE_NAME}.service"; then
        systemctl disable --now "${SERVICE_NAME}" >/dev/null 2>&1 || true
        rm -f "$SERVICE_FILE"
        systemctl daemon-reload || true
        log "Removed systemd unit ${SERVICE_NAME}.service"
    fi
    if [ -n "$old_port" ]; then
        if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -qi "Status: active"; then
            ufw delete allow "${old_port}/tcp" >/dev/null 2>&1 || true
            ufw delete allow "${old_port}/udp" >/dev/null 2>&1 || true
        fi
        if command -v firewall-cmd >/dev/null 2>&1 && firewall-cmd --state >/dev/null 2>&1; then
            firewall-cmd --permanent --remove-port="${old_port}/tcp" >/dev/null 2>&1 || true
            firewall-cmd --permanent --remove-port="${old_port}/udp" >/dev/null 2>&1 || true
            firewall-cmd --reload >/dev/null 2>&1 || true
        fi
    fi
    rm -rf "$CONFIG_DIR"
    log "Removed ${CONFIG_DIR} (system sing-box binary kept intact)"
}

case "$ACTION" in
    show)
        [ -f "$META_FILE" ] || die "Not installed yet (missing ${META_FILE})"
        if [ "$DRY_RUN" -eq 0 ] && command -v systemctl >/dev/null 2>&1; then
            systemctl status "${SERVICE_NAME}" --no-pager -l | head -n 12 || true
        fi
        print_endpoint_summary
        ;;
    uninstall)
        do_uninstall
        ;;
    rotate)
        require_root_if_live
        [ -f "$META_FILE" ] || die "Not installed yet (missing ${META_FILE})"
        SAVED_PORT="$(grep -E '^PORT=' "$META_FILE" | cut -d= -f2- || true)"
        SAVED_HOST="$(grep -E '^HOST=' "$META_FILE" | cut -d= -f2- || true)"
        TARGET_PORT="$(choose_free_port "${PORT:-$SAVED_PORT}")"
        HOST_OUT="${PUBLIC_HOST:-$SAVED_HOST}"
        NEW_KEY="$(generate_ss2022_key)"
        write_config "$TARGET_PORT" "$NEW_KEY" "$HOST_OUT"
        if [ "$DRY_RUN" -eq 0 ]; then
            systemctl restart "${SERVICE_NAME}"
            configure_firewall "$TARGET_PORT"
        fi
        print_endpoint_summary
        ;;
    install)
        require_root_if_live
        install_os_dependencies
        install_singbox

        PREFERRED_PORT="${PORT:-}"
        if [ -z "$PREFERRED_PORT" ] && [ -f "$META_FILE" ]; then
            PREFERRED_PORT="$(grep -E '^PORT=' "$META_FILE" | cut -d= -f2- || true)"
        fi
        PREFERRED_PORT="${PREFERRED_PORT:-$DEFAULT_PORT}"
        TARGET_PORT="$(choose_free_port "$PREFERRED_PORT")"

        HOST_OUT="$(detect_public_ip)"
        EXISTING_KEY=""
        if [ -f "$META_FILE" ] && [ "$DRY_RUN" -eq 0 ]; then
            EXISTING_KEY="$(grep -E '^PASSWORD=' "$META_FILE" | cut -d= -f2- || true)"
        fi
        FINAL_KEY="${EXISTING_KEY:-$(generate_ss2022_key)}"

        write_config "$TARGET_PORT" "$FINAL_KEY" "$HOST_OUT"
        if [ "$DRY_RUN" -eq 0 ]; then
            tune_network_sysctl
            install_systemd_service
            configure_firewall "$TARGET_PORT"
        fi
        print_endpoint_summary
        ;;
esac
