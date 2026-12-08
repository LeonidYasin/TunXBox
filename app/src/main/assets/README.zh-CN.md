[English](README.md) · [Русский](README.ru.md) · **简体中文**

# TunXBox (Android TV 与手机网络客户端)

**您的基础设施，您的服务器，本地自主可控。** TunXBox 是一款基于 NekoBox/SagerNet 与 `sing-box` 的开源 Android 客户端，专为 Android TV（遥控器 / Leanback）与智能手机打造，用于连接自建节点、企业内网及合规授权的远程资源，并提供链路质量与局域网诊断能力。

TunXBox **不出售** VPN 服务、不内置公共订阅节点，也不包含任何隐藏广告。用户需自行配置合规授权的服务器参数，并遵守所在地法律法规及网络使用规范。

- [项目主页](https://leonidyasin.github.io/TunXBox/) · [文档目录](docs/README.md) · [项目架构图](docs/project-map.md)

## 核心特性与技术模块

| 模块 | TunXBox 实现方案 |
|---|---|
| **原生 Android TV 界面 (Leanback)** | 专为电视遥控器优化：大尺寸卡片、稳定的行焦点管理、快捷键（`Menu` / `Info` / `Play/Pause`）、自动 URL 与测速检测，并在检测到活跃媒体流量 (`rx >= 8 KB/s`) 时保护视频播放不被误切换。 |
| **多语言支持 (`EN` / `RU` / `ZH-CN`)** | 完整覆盖英语、俄语与简体中文界面，涵盖手机端、TV 端、通知栏、悬浮提示条以及应用内 README 帮助文档。 |
| **TCP 传输兼容性模块 (`ByeDPI` / `libbyedpi.so`)** | 基于 MIT 协议 `ciadpi` v0.17.3 编译并集成 Android `protect_path`。支持独立本地 SOCKS5 模式及 TCP 配置兼容性增强（ClientHello/TLS 分片参数），内置延迟与吞吐量自动优选器。 |
| **无干扰 TV 底部状态提示条 (可选)** | 轻量级底部 HUD（`alerts` / `all` 模式，可调停留时长），可在全屏视频或第三方应用上方显示故障与切换提示，同时通过 `FLAG_NOT_FOCUSABLE` / `FLAG_NOT_TOUCHABLE` 确保不抢占遥控器焦点。 |
| **局域网传输与设备发现** | 支持手机与电视间通过二维码/本地网页 (`tv-transfer.html`) 传输配置与分组，并通过局域网 UDP 发现 (`224.0.0.167:8767`) 与热点 HTTP 子网扫描快速配对，无需云账号。 |
| **内置 CLI 控制台、沙盒诊断与 LAN MCP/REST** | 集成 `8766` 端口 HTTP/MCP 服务（仅限本机与私有局域网且需 Bearer 鉴权）、可视化 [CLI 终端](app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/CliConsoleActivity.kt)、`.txb` 脚本执行、协议矩阵测试与局域网 APK 签名推送安装。 |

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

## 用途与合规声明

TunXBox 是一款面向客户端网络管理、加密隧道连接与链路诊断的开源工具，旨在帮助用户访问合法授权的企业、家庭或自建远程服务器，并评估 Android / Android TV 设备在不同网络环境下的传输兼容性与连接质量。请勿将本软件用于任何违反适用法律法规或未经授权的网络活动。

## 开源协议与致谢

采用 GNU GPL v3 或更高版本授权，完整保留 [LICENSE](LICENSE) 与 [COPYING](app/src/main/assets/COPYING)。项目基于 [NekoBox for Android](https://github.com/MatsuriDayo/NekoBoxForAndroid)、[SagerNet](https://github.com/SagerNet/SagerNet)、[sing-box](https://github.com/SagerNet/sing-box)、[shadowsocks-android](https://github.com/shadowsocks/shadowsocks-android)、[Yacd-meta](https://github.com/MetaCubeX/Yacd-meta) 开发，并集成 MIT 授权的 [ByeDPI (`ciadpi`)](buildScript/lib/byedpi.sh)。
