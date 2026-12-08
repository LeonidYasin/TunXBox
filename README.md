**English** · [Русский](README.ru.md) · [简体中文](README.zh-CN.md)

# TunXBox for Android TV & Phone

**Your own infrastructure. Your servers. Full local control.** TunXBox is an independent, open-source Android network client built on NekoBox/SagerNet and `sing-box` for Android TV (D-pad / Leanback) and smartphones. It provides structured profile & group management with automated subscription updates, built-in TCP packet segmentation compatibility (`ByeDPI`), a non-intrusive status overlay, seamless failover, and full local CLI / MCP / LAN diagnostics for authorized private, corporate, and self-hosted networks.

TunXBox does **not** sell VPN services, does **not** distribute public server lists or subscriptions, and contains no hidden advertising. You supply your own private, corporate, or lawfully authorized endpoint configurations and remain responsible for complying with applicable local laws and network policies.

- [Project Website](https://leonidyasin.github.io/TunXBox/) · [Documentation Index](docs/README.md) · [Architecture & Project Map](docs/project-map.md)

## Key Capabilities & Technical Focus

| Area | TunXBox Implementation |
|---|---|
| **Native Android TV (Leanback)** | Built specifically for D-pad remotes: large cards, stable row focus, shortcut actions (`Menu` / `Info` / `Play/Pause`), automatic URL/speed probes, and smart failover without tearing down active streams (`rx >= 8 KB/s` guard). |
| **Multilingual UI (`EN` / `RU` / `ZH-CN`)** | Complete interface localization in English, Russian, and Simplified Chinese across Phone, Android TV, notifications, overlays, and in-app documentation. |
| **TCP Compatibility Module (`ByeDPI` / `libbyedpi.so`)** | Compiled from MIT-licensed `ciadpi` v0.17.3 with Android `protect_path`. Operates as a local SOCKS5 compatibility helper or per-profile TCP detour (ClientHello / TLS record segmentation) with an automated speed & latency benchmarker across RFC/fragmentation presets. |
| **Non-Intrusive TV Status Overlay (opt-in)** | Lightweight bottom HUD (`alerts` or `all` modes, configurable duration) above fullscreen media or third-party apps that never steals remote focus (`FLAG_NOT_FOCUSABLE` / `FLAG_NOT_TOUCHABLE`). |
| **LAN Sharing & Discovery** | Local QR / browser transfer (`tv-transfer.html`) and LocalSend-style UDP (`224.0.0.167:8767`) + Hotspot HTTP subnet discovery between phone and TV without cloud accounts. |
| **On-Device CLI, Sandbox & LAN MCP/REST** | Embedded localhost/private-LAN HTTP & MCP server (`port 8766`, Bearer auth), interactive [CLI console](app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/CliConsoleActivity.kt), `.txb` script runner, isolated protocol matrix diagnostics, and signed APK LAN delivery. |

## Core Protocols, Transport & Diagnostics

| Component | Details |
|---|---|
| **Transport & Tunnel Formats** | `VLESS` (TCP Reality, XHTTP, gRPC, WS TLS), `VMess`, `Trojan`, `Shadowsocks`, `Hysteria2`, `TUIC`, `ShadowTLS`, `AnyTLS`, `SSH`, `WireGuard`, `SOCKS`, `HTTP`, custom `sing-box` JSON outbounds, and chained proxies. |
| **Subscription Management** | Automated periodic updates enabled cleanly (`1440` min default cadence), smart 404/mismatch hints, group latency ranking, and encrypted-secret redaction in all diagnostic outputs. |
| **Security & Privacy Model** | LAN HTTP/MCP binds locally with opt-in `mcpRemoteControl` + Bearer token authentication; UDP discovery beacons never broadcast secrets; logs redact UUIDs, private keys, and credentials via `DiagnosticLogRedactor`. |

## Quick Links for Developers & Contributors

- [Project Map](docs/project-map.md) · [Full Documentation](docs/README.md) · [Feature Catalog](docs/features.md) · [Roadmap](docs/roadmap.md)
- [Remote Diagnostics, LAN Discovery & CLI](docs/remote-diagnostics-and-cli.md) · [Security Model](docs/security.md)
- [Development, CI & Build Guide](docs/development.md) · [F-Droid Recipe Preparation](fdroid/metadata/com.tunxbox.app.yml)
- [Contributing & Support](docs/contributing-and-support.md) · Email: [leonidyasin@gmail.com](mailto:leonidyasin@gmail.com)

## Scope & Intent Notice

TunXBox is strictly a **client-side network administration, tunneling, and diagnostics utility** for connecting to servers and corporate/home infrastructure you own or have explicit permission to use. It is intended for technical network testing, transport reliability optimization, private homelab/enterprise connectivity, and Android TV integration. TunXBox makes no guarantee about third-party network availability or upstream protocol behavior.

## License & Attributions

GNU GPL v3 or later; see [LICENSE](LICENSE) and [COPYING](app/src/main/assets/COPYING). Built upon [NekoBox for Android](https://github.com/MatsuriDayo/NekoBoxForAndroid), [SagerNet](https://github.com/SagerNet/SagerNet), [sing-box](https://github.com/SagerNet/sing-box), [shadowsocks-android](https://github.com/shadowsocks/shadowsocks-android), [Yacd-meta](https://github.com/MetaCubeX/Yacd-meta), and integrates MIT-licensed [ByeDPI (`ciadpi`)](buildScript/lib/byedpi.sh).
