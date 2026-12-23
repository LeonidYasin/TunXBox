**English** · [Русский](README.ru.md) · [简体中文](README.zh-CN.md)

# TunXBox for Android TV & Phone

[![GitHub Release](https://img.shields.io/github/v/release/LeonidYasin/TunXBox?label=stable&color=2ea44f)](https://github.com/LeonidYasin/TunXBox/releases/tag/v1.7.0)
[![GitHub Pre-release](https://img.shields.io/github/v/release/LeonidYasin/TunXBox?include_prereleases&label=preview&color=0969da)](https://github.com/LeonidYasin/TunXBox/releases)
[![License: GPL-3.0+](https://img.shields.io/badge/license-GPL--3.0%2B-blue.svg)](LICENSE)
[![Platforms](https://img.shields.io/badge/platform-Android%20TV%20%7C%20Android%20%7C%20Windows%20(rc)-3ddc84)](#quick-start--installation)
[![Docs Site](https://img.shields.io/badge/docs-GitHub%20Pages-informational)](https://leonidyasin.github.io/TunXBox/en/)

**Your own infrastructure. Your servers. Full local control.** TunXBox is an independent, open-source Android VPN & proxy client built on [NekoBox for Android](https://github.com/MatsuriDayo/NekoBoxForAndroid), [SagerNet](https://github.com/SagerNet/SagerNet), and `sing-box` for **Android TV (D-pad / Leanback)** and **smartphones**. It provides unified profile & group management, automated subscription updates, built-in TCP packet compatibility (`ByeDPI`), stream-safe auto-failover, and full local CLI / MCP / LAN diagnostics for your own self-hosted, corporate, and authorized remote networks.

> [!NOTE]
> **Based on / Forked from:** [MatsuriDayo/NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid) and [SagerNet/SagerNet](https://github.com/SagerNet/SagerNet) under GNU GPL v3+. TunXBox does **not** sell VPN services, does **not** distribute public servers, and contains no hidden advertising. You supply your own authorized configurations and remain responsible for complying with local laws.

- [Project Website (Docs & Downloads)](https://leonidyasin.github.io/TunXBox/en/) · [Latest Stable Release (`v1.7.0`)](https://github.com/LeonidYasin/TunXBox/releases/tag/v1.7.0) · [Test Pre-release (`v1.7.1-rc`, Android + Windows Portable)](https://github.com/LeonidYasin/TunXBox/releases/tag/v1.7.1-rc) · [Video Overview (EN)](https://youtu.be/BhYEbhZ4eCk) · [Screenshots](screenshots/) · [Documentation Index](docs/README.md)

![TunXBox Android TV, CLI & LAN MCP Showcase](screenshots/01-tunxbox-showcase.jpg)

## Quick Start / Installation

1. Download the signed APK from [**TunXBox v1.7.0 Releases**](https://github.com/LeonidYasin/TunXBox/releases/tag/v1.7.0) (`arm64-v8a` for modern TV boxes/phones, `armeabi-v7a` for 32-bit Android TV, or `universal`), or track GitHub Releases automatically via **Obtainium** / **GitHub Store / RepoStore**.
2. Install on your Android TV or smartphone and choose **TV** (Leanback D-pad) or **Smartphone** mode on first launch.
3. Import your own server URI, subscription URL, or JSON config directly on TV or transfer from your phone via **QR / browser (`tv-transfer.html`)** or **LocalSend UDP discovery**.
4. Update in-app anytime on the **Stable** (`v1.7.0`) or **Test** (`v1.7.1-rc`, adding RU Leak Protection, Global Exit VPS chaining, App Network Telemetry, and Windows x64 portable preview) channel with SHA-256 & signing certificate verification.

## What's New & Differences from Upstream (`NekoBoxForAndroid`)

| Area | TunXBox v1.7.0 Enhancements |
|---|---|
| **Native Android TV (Leanback)** | Dedicated D-pad UI (`MainBrowseFragment`), large cards, stable row focus, `Menu` / `Info` / `Play/Pause` remote shortcuts, automatic post-connect URL probe, and stream-safe Smart Failover (`rx >= 8 KB/s` playback guard). |
| **Multilingual UI (`EN` / `RU` / `ZH-CN`)** | Complete localization across Phone, Android TV, notifications, overlays, and bundled READMEs with an in-app language switcher (`Settings -> Language` or TV `All functions`). |
| **TCP Compatibility (`ByeDPI` / `libbyedpi.so`)** | Compiled from MIT-licensed `ciadpi` v0.17.3 with Android `protect_path`. Runs as a standalone SOCKS5 profile or per-profile TCP detour with an automated speed & latency benchmarker. |
| **RU Protection & Direct Routing** | One-tap regional direct mode & leak shield for Phone & TV: auto-excludes trusted local/banking apps from VPN (`addDisallowedApplication`), disables FakeDNS & IPv6 leaks, blocks STUN/WebRTC and third-party DoH bypass, hides unused port `2080`, uses local ISP DNS for GeoDNS accuracy, and routes `.ru`/`.рф`/`geosite:category-ru`/`geoip:ru` directly. |
| **Global Exit VPS (Static External IP)** | Chains any active subscription/failover profile through your own static-IP VPS (`detour`) while preserving direct regional routing and preventing accidental node-IP leaks; includes an in-app VPS setup wizard & one-tap `sing-box` server JSON template ([VPS setup guide](docs/global-exit-vps.md)). |
| **App Network Monitor & Telemetry Audit** | Collects real `find_process` & blocked probe audit (`STUN`, `DoH`, `LAN/Multicast`, `IP-check`, `RU telemetry`), displays per-app stats on Phone, TV & CLI/MCP (`29` tools including `get_app_telemetry`, `configure_ru_protection`, `ip_leak_check`), and safely auto-excludes non-browser RU apps with 1-tap rollback. |
| **Non-Intrusive TV Status Overlay (opt-in)** | Bottom HUD (`alerts` or `all` modes, configurable duration) over fullscreen apps without stealing remote focus (`FLAG_NOT_FOCUSABLE` / `FLAG_NOT_TOUCHABLE`). |
| **LAN Sharing & LocalSend Discovery** | Local QR / browser transfer (`tv-transfer.html`) and LocalSend-style UDP (`224.0.0.167:8767`) + Hotspot HTTP subnet discovery without cloud accounts. |
| **On-Device CLI, Sandbox & LAN MCP/REST** | Embedded localhost/private-LAN HTTP & MCP server (`port 8766`, 27 tools, Bearer auth), interactive [CLI console](app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/CliConsoleActivity.kt), `.txb` script runner, and signed APK Wi-Fi push (`tunxbox-cli`). |

<p align="center">
  <img src="docs/images/tv-cli-console.png" alt="TunXBox On-Device CLI and Telemetry on Xiaomi Mi Box 4" width="760">
</p>

## Core Protocols, Transport & Security

| Component | Details |
|---|---|
| **Transport & Tunnel Formats** | `VLESS` (TCP Reality, XHTTP, gRPC, WS TLS), `VMess`, `Trojan`, `Shadowsocks`, `Hysteria2`, `TUIC`, `ShadowTLS`, `AnyTLS`, `SSH`, `WireGuard`, `SOCKS`, `HTTP`, custom `sing-box` JSON outbounds, and chained proxies. |
| **Subscription Management** | Automated periodic updates enabled cleanly (`1440` min default cadence), smart 404/mismatch hints, group latency ranking, and secret redaction across diagnostics. |
| **Security & Privacy Model** | LAN HTTP/MCP binds locally with opt-in `mcpRemoteControl` + Bearer token auth; UDP discovery beacons never broadcast secrets; `DiagnosticLogRedactor` redacts UUIDs, private keys, and credentials. |

## Developer Links & Documentation

- [Project Map](docs/project-map.md) · [Full Documentation](docs/README.md) · [Feature Catalog](docs/features.md) · [Roadmap](docs/roadmap.md)
- [Remote Diagnostics, LAN Discovery & CLI](docs/remote-diagnostics-and-cli.md) · [Security Model](docs/security.md)
- [Development, CI & Build Guide](docs/development.md) · [F-Droid Recipe Preparation](fdroid/metadata/com.tunxbox.app.yml)
- [Contributing & Support](docs/contributing-and-support.md) · Email: [leonidyasin@gmail.com](mailto:leonidyasin@gmail.com)

## License & Attributions

GNU GPL v3 or later; see [LICENSE](LICENSE) and [COPYING](app/src/main/assets/COPYING). Built upon [NekoBox for Android](https://github.com/MatsuriDayo/NekoBoxForAndroid), [SagerNet](https://github.com/SagerNet/SagerNet), [sing-box](https://github.com/SagerNet/sing-box), [shadowsocks-android](https://github.com/shadowsocks/shadowsocks-android), [Yacd-meta](https://github.com/MetaCubeX/Yacd-meta), and integrates MIT-licensed [ByeDPI (`ciadpi`)](buildScript/lib/byedpi.sh).
