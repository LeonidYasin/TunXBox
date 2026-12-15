#!/usr/bin/env bash
# TunXBox Global Exit VPS one-command installer (sing-box + Shadowsocks 2022).
# Safe defaults: dedicated config/service (/etc/tunxbox-exit, tunxbox-exit.service),
# TCP+UDP AEAD relay for minimal chaining overhead, and ready ss:// URI output.

set -euo pipefail

APP_NAME="TunXBox Exit VPS"
DEFAULT_PORT="8443"
DEFAULT_METHOD="2022-blake3-aes-128-gcm"
DEFAULT_TAG="TunXBox-Exit-VPS"
CONFIG_DIR="/etc/tunxbox-exit"
SERVICE_NAME="tunxbox-exit"

ACTION="install"
PORT=""
PUBLIC_HOST=""
DRY_RUN=0
ASSUME_YES=0
SINGBOX_VERSION="1.11.4"

log() { printf '[tunxbox-exit] %s\n' "$*"; }
warn() { printf '[tunxbox-exit][WARN] %s\n' "$*" >&2; }
die() { printf '[tunxbox-exit][ERROR] %s\n' "$*" >&2; exit 1; }

usage() {
    cat <<'EOF'
Usage: install-exit-vps.sh [OPTIONS]

Installs or manages a lightweight sing-box Shadowsocks 2022 endpoint for
TunXBox Global Exit VPS (TCP + UDP).

Options:
  --port <PORT>        Listen TCP/UDP port (default: 8443)
  --host <IP_OR_HOST>  Public server IPv4/domain for generated ss:// link
  --config-dir <DIR>   Override config directory (default: /etc/tunxbox-exit)
  --show               Print current status and ready ss:// URI (+ QR if available)
  --rotate             Generate a new Shadowsocks 2022 key and restart service
  --uninstall          Stop/remove tunxbox-exit service and config directory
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

url_encode_ascii() {
    # Encodes base64 characters (+, /, =) and non-unreserved ASCII without requiring Python.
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

generate_ss2022_key() {
    if command -v openssl >/dev/null 2>&1; then
        openssl rand -base64 16 | tr -d '\r\n'
    elif command -v python3 >/dev/null 2>&1; then
        python3 -c 'import os,base64; print(base64.b64encode(os.urandom(16)).decode(), end="")'
    else
        head -c 16 /dev/urandom | base64 | tr -d '\r\n'
    fi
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
    for url in "https://api.ipify.org" "https://ifconfig.me/ip" "https://icanhazip.com"; do
        ip=$(curl -fsS --max-time 4 -4 "$url" 2>/dev/null | tr -d '[:space:]' || true)
        if [[ "$ip" =~ ^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+$ ]]; then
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

    command -v curl >/dev/null 2>&1 || {
        if command -v apt-get >/dev/null 2>&1; then
            apt-get update -qq && apt-get install -y -qq curl tar ca-certificates openssl
        else
            die "curl is required to install sing-box"
        fi
    }

    local arch tarball url tmpdir
    arch="$(detect_arch)"
    tmpdir="$(mktemp -d)"
    trap 'rm -rf "$tmpdir"' RETURN

    log "Installing sing-box v${SINGBOX_VERSION} (linux-${arch})..."
    url="https://github.com/SagerNet/sing-box/releases/download/v${SINGBOX_VERSION}/sing-box-${SINGBOX_VERSION}-linux-${arch}.tar.gz"
    tarball="${tmpdir}/sing-box.tar.gz"
    curl -fsSL "$url" -o "$tarball"
    tar -xzf "$tarball" -C "$tmpdir"
    install -m 0755 "${tmpdir}/sing-box-${SINGBOX_VERSION}-linux-${arch}/sing-box" /usr/local/bin/sing-box
    log "Installed /usr/local/bin/sing-box"
}

write_config() {
    local port="$1"
    local password="$2"
    local host="$3"

    mkdir -p "$CONFIG_DIR"
    chmod 700 "$CONFIG_DIR"

    cat > "$CONFIG_FILE" <<EOF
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
    chmod 600 "$CONFIG_FILE"

    cat > "$META_FILE" <<EOF
PORT=${port}
METHOD=${DEFAULT_METHOD}
PASSWORD=${password}
HOST=${host}
EOF
    chmod 600 "$META_FILE"

    if find_singbox_bin >/dev/null 2>&1; then
        "$(find_singbox_bin)" check -c "$CONFIG_FILE"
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
    if command -v ufw >/dev/null 2>&1 && ufw status 2>/dev/null | grep -qi "Status: active"; then
        ufw allow "${port}/tcp" comment "TunXBox Exit VPS" >/dev/null || true
        ufw allow "${port}/udp" comment "TunXBox Exit VPS" >/dev/null || true
        log "Allowed ${port}/tcp and ${port}/udp in ufw"
    else
        log "ufw inactive/not present — ensure ${port}/tcp and ${port}/udp are open in your cloud firewall"
    fi
}

print_endpoint_summary() {
    [ -f "$META_FILE" ] || die "Endpoint metadata not found at ${META_FILE}"
    # shellcheck disable=SC1090
    source "$META_FILE"

    local enc_pass uri
    # Keep ':' unencoded between method and password so OkHttp (Android) and URI parsers split user:pass cleanly.
    enc_pass="$(url_encode_ascii "${PASSWORD}")"
    uri="ss://${METHOD}:${enc_pass}@${HOST}:${PORT}#${DEFAULT_TAG}"

    printf '\n============================================================\n'
    printf ' %s Ready\n' "$APP_NAME"
    printf '============================================================\n'
    printf 'Host:      %s\n' "$HOST"
    printf 'Port:      %s (TCP + UDP)\n' "$PORT"
    printf 'Method:    %s\n' "$METHOD"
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
            log "Tip: install 'qrencode' to also render QR in terminal, or paste the ss:// URI into TunXBox."
        fi
    fi

    printf 'Next steps in TunXBox:\n'
    printf '  1. Import the ss:// link above (keep it in "My Servers" group).\n'
    printf '  2. Open "Global Exit VPS (Static IP)" and select "%s".\n' "$DEFAULT_TAG"
    printf '  3. Keep RU Protection ON — external sites will see %s.\n' "$HOST"
    printf '============================================================\n'
}

do_uninstall() {
    require_root_if_live
    if [ "$DRY_RUN" -eq 1 ]; then
        rm -rf "$CONFIG_DIR"
        log "[dry-run] Removed ${CONFIG_DIR}"
        return 0
    fi
    if command -v systemctl >/dev/null 2>&1 && systemctl list-unit-files | grep -q "^${SERVICE_NAME}.service"; then
        systemctl disable --now "${SERVICE_NAME}" >/dev/null 2>&1 || true
        rm -f "$SERVICE_FILE"
        systemctl daemon-reload || true
        log "Removed systemd unit ${SERVICE_NAME}.service"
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
        SAVED_PORT="$(grep -E '^PORT=' "$META_FILE" | cut -d= -f2 || true)"
        SAVED_HOST="$(grep -E '^HOST=' "$META_FILE" | cut -d= -f2 || true)"
        TARGET_PORT="${PORT:-$SAVED_PORT}"
        validate_port "$TARGET_PORT"
        HOST_OUT="${PUBLIC_HOST:-$SAVED_HOST}"
        NEW_KEY="$(generate_ss2022_key)"
        write_config "$TARGET_PORT" "$NEW_KEY" "$HOST_OUT"
        if [ "$DRY_RUN" -eq 0 ]; then
            systemctl restart "${SERVICE_NAME}"
        fi
        print_endpoint_summary
        ;;
    install)
        require_root_if_live
        TARGET_PORT="${PORT:-$DEFAULT_PORT}"
        validate_port "$TARGET_PORT"
        install_singbox
        HOST_OUT="$(detect_public_ip)"
        if [ -f "$META_FILE" ] && [ "$DRY_RUN" -eq 0 ]; then
            EXISTING_KEY="$(grep -E '^PASSWORD=' "$META_FILE" | cut -d= -f2 || true)"
        else
            EXISTING_KEY=""
        fi
        FINAL_KEY="${EXISTING_KEY:-$(generate_ss2022_key)}"
        write_config "$TARGET_PORT" "$FINAL_KEY" "$HOST_OUT"
        if [ "$DRY_RUN" -eq 0 ]; then
            install_systemd_service
            configure_firewall "$TARGET_PORT"
        fi
        print_endpoint_summary
        ;;
esac
