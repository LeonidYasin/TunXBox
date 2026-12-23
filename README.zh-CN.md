[English](README.md) · [Русский](README.ru.md) · **简体中文**

# TunXBox (Android TV 与手机网络客户端)

[![GitHub Release](https://img.shields.io/github/v/release/LeonidYasin/TunXBox?label=stable&color=2ea44f)](https://github.com/LeonidYasin/TunXBox/releases/tag/v1.7.0)
[![GitHub Pre-release](https://img.shields.io/github/v/release/LeonidYasin/TunXBox?include_prereleases&label=preview&color=0969da)](https://github.com/LeonidYasin/TunXBox/releases)
[![License: GPL-3.0+](https://img.shields.io/badge/license-GPL--3.0%2B-blue.svg)](LICENSE)
[![Platforms](https://img.shields.io/badge/platform-Android%20TV%20%7C%20Android%20%7C%20Windows%20(rc)-3ddc84)](#快速开始与安装)
[![Docs Site](https://img.shields.io/badge/docs-GitHub%20Pages-informational)](https://leonidyasin.github.io/TunXBox/en/)

**您的基础设施，您的服务器，本地自主可控。** TunXBox 是一款基于 [NekoBox for Android](https://github.com/MatsuriDayo/NekoBoxForAndroid)、[SagerNet](https://github.com/SagerNet/SagerNet) 与 `sing-box` 的开源 Android 客户端，专为 **Android TV（遥控器 / Leanback）** 与 **智能手机** 打造，用于连接自建节点、企业内网及合规授权的远程资源，并提供链路质量与局域网诊断能力。

> [!NOTE]
> **项目渊源与声明：** 基于 GNU GPL v3+ 开源项目 [MatsuriDayo/NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid) 与 [SagerNet/SagerNet](https://github.com/SagerNet/SagerNet) 衍生开发。TunXBox **不出售** VPN 服务、不内置公共节点，也不含任何隐藏广告。用户需自行配置合规授权的服务器参数并遵守当地法律法规。

- [项目主页](https://leonidyasin.github.io/TunXBox/en/) · [正式版 `v1.7.0`](https://github.com/LeonidYasin/TunXBox/releases/tag/v1.7.0) · [测试版 `v1.7.1-rc`（Android + Windows 便携版）](https://github.com/LeonidYasin/TunXBox/releases/tag/v1.7.1-rc) · [英文介绍视频](https://youtu.be/BhYEbhZ4eCk) · [界面截图](screenshots/) · [文档目录](docs/README.md)

![TunXBox Android TV、CLI 与局域网 MCP 展示](screenshots/01-tunxbox-showcase.jpg)

## 快速开始与安装

1. 前往 [**TunXBox v1.7.0 Releases**](https://github.com/LeonidYasin/TunXBox/releases/tag/v1.7.0) 下载签名 APK（现代电视盒子/手机推荐 `arm64-v8a`，32 位电视推荐 `armeabi-v7a`，不确定可选 `universal`），或通过 **Obtainium** / **Komi Store** / **RepoStore** 自动跟踪 GitHub Releases 更新。
2. 安装后首次启动可选择 **TV 模式**（Leanback 遥控器）或 **手机模式**。
3. 可直接在电视导入节点/订阅链接或 JSON 配置，也可通过手机浏览器扫码（`tv-transfer.html`）或 **LocalSend 局域网发现** 快速发送配置。
4. 应用内支持随时在 **稳定版 (`v1.7.0`)** 或 **测试版 (`v1.7.1-rc`，新增区域直连防泄漏、出口 VPS 链式路由、应用网络遥测与 Windows x64 便携预览版)** 通道检查、校验 SHA-256 签名并一键更新。

## 相比上游 (`NekoBoxForAndroid`) 的主要改进

| 模块 | TunXBox v1.7.0 增强特性 |
|---|---|
| **原生 Android TV 界面 (Leanback)** | 专为电视遥控器优化（`MainBrowseFragment`）：大卡片、稳定行焦点、快捷键（`Menu` / `Info` / `Play/Pause`）、自动 URL 检测，并在检测到活跃媒体流量 (`rx >= 8 KB/s`) 时保护视频播放不被误切换。 |
| **多语言支持 (`EN` / `RU` / `ZH-CN`)** | 完整覆盖英语、俄语与简体中文界面、设置、通知、底部悬浮条及应用内文档，支持界面内即时切换语言。 |
| **TCP 传输兼容性模块 (`ByeDPI` / `libbyedpi.so`)** | 基于 MIT 协议 `ciadpi` v0.17.3 编译并集成 `protect_path`。支持独立本地 SOCKS5 模式及 TCP 配置兼容性增强，内置延迟与吞吐量自动优选器。 |
| **俄罗斯直连与防泄漏保护** | 手机与 TV 一键启用：在系统层自动排除常见俄语区银行/政务/流媒体应用（含新装应用自动识别），关闭 FakeDNS 与 IPv6、隐藏闲置 `2080` 本地端口，拦截 STUN/WebRTC 探测与第三方 DoH 绕过，并使用本地 DNS 与 `.ru`/`.рф`/`geosite:category-ru`/`geoip:ru` 直连分流。 |
| **全局出口 VPS（固定出口 IP）** | 在任意订阅节点或自动切换节点后串联您的固定 IP VPS（`detour`），外网始终保持固定 IP 且不影响俄区直连；弹窗内自带 VPS 部署教程与 `sing-box` 示例 JSON（[详细配置指南](docs/global-exit-vps.md)）。 |
| **应用网络监控与遥测自动排除** | 采集真实连接与拦截探针审计（`STUN`、`DoH`、局域网扫描、IP 查询、RU 遥测），支持手机、TV 及 CLI/MCP（`29` 个工具，含 `get_app_telemetry`、`configure_ru_protection`、`ip_leak_check`）查看，并可自动识别非浏览器俄区应用（支持一键回退）。 |
| **无干扰 TV 底部状态提示条 (可选)** | 轻量级底部 HUD（`alerts` / `all` 模式，可调停留时长），在全屏应用上方显示状态与切换提示，同时通过 `FLAG_NOT_FOCUSABLE` / `FLAG_NOT_TOUCHABLE` 保证不抢占遥控器焦点。 |
| **局域网传输与设备发现** | 支持手机与电视间通过二维码/本地网页 (`tv-transfer.html`) 传输配置与分组，并通过局域网 UDP 发现 (`224.0.0.167:8767`) 与热点 HTTP 子网扫描快速配对，无需云账号。 |
| **内置 CLI 控制台、沙盒诊断与 LAN MCP/REST** | 集成 `8766` 端口 HTTP/MCP 服务（27 个工具，仅限本机与私有局域网且需 Bearer 鉴权）、可视化 [CLI 终端](app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/CliConsoleActivity.kt)、`.txb` 脚本执行与局域网 APK 签名推送。 |

<p align="center">
  <img src="docs/images/tv-cli-console.png" alt="小米盒子上的 TunXBox 内置 CLI 终端与遥测界面" width="760">
</p>

## 协议支持、诊断与安全模型

| 组件 | 说明 |
|---|---|
| **支持协议与传输** | `VLESS`（TCP Reality、XHTTP、gRPC、WS TLS）、`VMess`、`Trojan`、`Shadowsocks`、`Hysteria2`、`TUIC`、`ShadowTLS`、`AnyTLS`、`SSH`、`WireGuard`、`SOCKS`、`HTTP`、自定义 `sing-box` JSON 及代理链。 |
| **订阅与分组管理** | 默认开启定期自动更新（默认间隔 `1440` 分钟）、针对 404/TLS/DNS/超时等状态的分类诊断、分组测速排序以及日志敏感字段自动脱敏。 |
| **安全机制** | LAN HTTP/MCP 仅允许本机及私有局域网访问并受 `mcpRemoteControl` 开关与 Bearer Token 保护；UDP 广播不含任何令牌；`DiagnosticLogRedactor` 自动隐藏 UUID、私钥与密码。 |

## 文档导航与开发资源

- [项目总览图](docs/project-map.md) · [完整文档索引](docs/README.md) · [功能清单](docs/features.md) · [开发路线图](docs/roadmap.md)
- [远程诊断、局域网发现与 CLI](docs/remote-diagnostics-and-cli.md) · [安全说明](docs/security.md)
- [构建、CI 与发布指南](docs/development.md) · [F-Droid 构建清单草案](fdroid/metadata/com.tunxbox.app.yml)
- [参与贡献](docs/contributing-and-support.md) · 联系邮箱：[leonidyasin@gmail.com](mailto:leonidyasin@gmail.com)

## 开源协议与致谢

采用 GNU GPL v3 或更高版本授权，完整保留 [LICENSE](LICENSE) 与 [COPYING](app/src/main/assets/COPYING)。项目基于 [NekoBox for Android](https://github.com/MatsuriDayo/NekoBoxForAndroid)、[SagerNet](https://github.com/SagerNet/SagerNet)、[sing-box](https://github.com/SagerNet/sing-box)、[shadowsocks-android](https://github.com/shadowsocks/shadowsocks-android)、[Yacd-meta](https://github.com/MetaCubeX/Yacd-meta) 开发，并集成 MIT 授权的 [ByeDPI (`ciadpi`)](buildScript/lib/byedpi.sh)。
