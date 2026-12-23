# Портирование TunXBox на Windows (архитектура и план W0–W5)

[English README](../README.md) · [Русский README](../README.ru.md) · [Документация](README.md) · [Общий Roadmap](roadmap.md)

Этот документ фиксирует план создания нативного клиента **TunXBox для Windows (x64 / ARM64)** внутри существующего монорепозитория с минимальным переписыванием кода — без запуска тяжёлого Android-эмулятора и без дублирования парсеров/политик.

---

## Почему нативный порт внутри монорепозитория

| Подход | Покрытие трафика Windows (`.exe`, TCP + UDP) | Память в фоне | Переиспользование кода TunXBox |
|---|---|---|---|
| **Android-эмулятор (`ApkStart` / QEMU)** | ❌ Только Android-приложения внутри ВМ; системный прокси на хост не закрывает UDP/WebRTC и `.exe`-исключения | 2–4 ГБ RAM + ~1.3 ГБ диск + гипервизор WHPX/AEHD | 100% APK без изменений, но не решает задачу VPN для Windows |
| **Нативный порт в этом репозитории (`libcore` + `:desktop` / `:core-common`)** | ✅ Нативный драйвер `wintun.dll` для всех `.exe` (TCP + UDP + QUIC) и System Proxy без прав админа | <50 МБ RAM + ~40–60 МБ диск | ~70–80%: общее ядро `libcore`, `sing-box`, `ConfigBuilder`, политики RU Protection, Exit VPS и REST/MCP |

---

## Архитектура минимального переписывания

```text
┌─────────────────────────────────────────────────────────────────────────┐
│                    Общий репозиторий TunXBox                            │
├───────────────────────────┬─────────────────────┬───────────────────────┤
│ `:app` (Android / TV)     │ `:desktop` (Windows)│ `libcore/` (Go)       │
│ - Room / DataStore        │ - SQLite / JSON     │ - `!windows`: gomobile│
│ - VpnService / Leanback   │ - Tray + WebView2   │   + protect_path + fd │
│ - QR / LAN / APK Updater  │ - Win Service/Proxy │ - `windows`:          │
│                           │                     │   `cmd/tunxbox-core`  │
│ (поэтапно переносится в `:core-common`: fmt/*, │   + `wintun.dll`      │
│  ConfigBuilder, RuProtectionPolicy, AppTelemetry│   + native `iphlpapi` │
│  и DiagnosticMcpProtocol / DiagnosticMcpServer) │   + `resilientHTTPS`  │
└───────────────────────────┴─────────────────────┴───────────────────────┘
```

### Ключевые адаптации Windows vs Android

1. **Ядро `libcore` (`sing-box` + `sing-tun`)**
   - В [`libcore/go.mod`](../libcore/go.mod) уже присутствует `golang.zx2c4.com/wintun` через `sing-tun`.
   - Android-специфика (`sendFdToProtect`, `protect_server`, `syscall.Dup(tunFd)`, `android_res_nsend`, `interfaceMonitorStub`) отделена build-тегами `//go:build !windows` (`protect_unix.go`, `platform_box_unix.go`, `assets_android.go`, `dns_android.go`).
   - Для Windows собирается единый бинарник `tunxbox-core.exe` ([`libcore/cmd/tunxbox-core/main.go`](../libcore/cmd/tunxbox-core/main.go)) — он использует те же реестры `libcore` (`registerResilientHTTPS`, `with_gvisor`, `with_quic`, `with_wireguard`, `with_utls`, `with_clash_api`), но вместо Android `fd` запускает нативный Windows `wintun`, нативный `DefaultInterfaceMonitor` и нативный `find_process` (`process_name` / `process_path`).
2. **Защита РФ (RU Protection) на Windows**
   - На Windows нет `VpnService.addDisallowedApplication(packageName)`. Разделение процессов выполняется двумя уровнями:
     - внутри `sing-box`: `tun` с `auto_detect_interface: true`, `find_process: true` и правилами `process_name` / `process_path -> direct` для российских/системных `.exe`;
     - доменно-сетевой контур остаётся прежним: `.ru`/`.рф`/`geosite:category-ru`/`geoip:ru` → `direct`, `dns.strategy = "ipv4_only"`, мгновенный `action: "reject"` для IPv6 на `tun-in`, блокировка STUN/WebRTC (`3478`/`19302`) и стороннего DoH.
   - **Direct DNS** на Windows разрешается через системный шлюз физического адаптера (или системный резолвер с привязкой к физическому интерфейсу), чтобы избежать петли маршрута через `wintun`.
3. **Global Exit VPS (постоянный внешний IP)**
   - Механизм цепочки `Proxy -> Exit VPS (detour)` в [`ConfigBuilder.kt`](../app/src/main/java/io/nekohasekai/sagernet/fmt/ConfigBuilder.kt) и [`WindowsRuPolicy.kt`](../desktop/src/main/kotlin/io/nekohasekai/sagernet/desktop/WindowsRuPolicy.kt) переносится без изменений протокола.
4. **Два режима сети и права UAC**
   - **System Proxy (без админ-прав):** локальный `mixed` (`SOCKS5`/`HTTP`) с автонастройкой WinINet/Registry (`127.0.0.1:<port>`).
   - **Wintun TUN (Service + UI split):** привилегированная служба `tunxbox-service` (`LocalSystem`) управляет `tunxbox-core.exe` и `wintun.dll`, а GUI/Tray работает от обычного пользователя через локальный защищённый API (по модели [`DiagnosticMcpServer.kt`](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticMcpServer.kt)).
5. **Минимальный UI**
   - **Этап 1:** системный трей + лёгкое окно **WebView2** поверх локального HTTP/REST/MCP-сервера (общий HTML/JS интерфейс и Bearer-токен; минимальные трудозатраты).
   - **Этап 2:** опционально нативный интерфейс **Compose Multiplatform Desktop** с переиспользованием строк `EN`/`RU`/`ZH-CN`.

---

## Дорожная карта портирования (W0–W5)

| Этап | Что делается | Статус / Артефакты |
|---|---|---|
| **W0 — Каркас и кросс-компиляция ядра** | Build-теги `!windows`/`windows` в `libcore`, точка входа [`libcore/cmd/tunxbox-core`](../libcore/cmd/tunxbox-core/main.go), модуль Gradle [`:desktop`](../desktop/build.gradle.kts), базовые политики [`WindowsRuPolicy`](../desktop/src/main/kotlin/io/nekohasekai/sagernet/desktop/WindowsRuPolicy.kt) и [`WindowsCoreProcess`](../desktop/src/main/kotlin/io/nekohasekai/sagernet/desktop/WindowsCoreProcess.kt), CI [`windows-preview.yml`](../.github/workflows/windows-preview.yml) | **Завершён** (зелёная сборка на `windows-latest`) |
| **W1 — System Proxy MVP + Трей/Web UI + `ciadpi.exe`** | Запуск `tunxbox-core.exe` без прав админа ([`WindowsSystemProxy`](../desktop/src/main/kotlin/io/nekohasekai/sagernet/desktop/WindowsSystemProxy.kt) с автосохранением/откатом реестра WinINet), парсер `ss://`/`vless://`/`trojan://`/`socks://`/JSON ([`DesktopProfileStore`](../desktop/src/main/kotlin/io/nekohasekai/sagernet/desktop/DesktopProfileStore.kt)), локальный веб-интерфейс [`DesktopWebServer`](../desktop/src/main/kotlin/io/nekohasekai/sagernet/desktop/DesktopWebServer.kt) с Bearer-токеном, [`WindowsTrayController`](../desktop/src/main/kotlin/io/nekohasekai/sagernet/desktop/WindowsTrayController.kt) и сборка `ciadpi.exe` | **Завершён** (зелёная сборка на `windows-latest`) |
| **W2 — Служба Wintun TUN и Защита РФ для `.exe`** | Нативная служба Windows `TunXBoxService` в [`service_windows.go`](../libcore/cmd/tunxbox-core/service_windows.go) + HTTP-демон [`daemon.go`](../libcore/cmd/tunxbox-core/daemon.go) (`127.0.0.1:8769`), клиент [`WindowsServiceClient`](../desktop/src/main/kotlin/io/nekohasekai/sagernet/desktop/WindowsServiceClient.kt), автоопределение физического DNS шлюза ([`WindowsSystemNetwork`](../desktop/src/main/kotlin/io/nekohasekai/sagernet/desktop/WindowsSystemNetwork.kt)), драйвер `wintun.dll` с проверкой Authenticode | **Реализован** (проверяется на `windows-latest`) |
| **W3 — Подписки, Монитор `.exe`, Утечки и UI/Меню** | Подписки с автообновлением и расширенные протоколы (`hy2://`/`tuic://`/`ssh://`) в `DesktopProfileStore`, трекинг `ProcessPath` (`.exe`) в `libcore`, аудит утечек [`DesktopLeakAuditor`](../desktop/src/main/kotlin/io/nekohasekai/sagernet/desktop/DesktopLeakAuditor.kt), мультиязычный Web UI (`RU`/`EN`/`ZH`) с вкладкой мониторинга `.exe`, Exit VPS-инструкцией и меню About/README/Help | **Реализован** (проверяется на `windows-latest`) |
| **W4 — Portable-пакет `jpackage` (`TunXBox.exe` + JRE)** | Самодостаточный архив `TunXBox-1.7.1-windows-x64-portable.zip` (GUI-лончер `TunXBox.exe` + встроенный JRE + `tunxbox-core.exe` + `ciadpi.exe` + `wintun.dll` + `TunXBox-Install-Wintun-Service.bat`) | **Реализован в CI** |
| **W5 — Нативный Desktop UI (Compose, опционально)** | Compose Multiplatform Desktop поверх вынесенного `:core-common` | Исследование |
