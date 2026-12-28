# Удалённая диагностика, LAN Discovery, CLI-терминал и сэндбокс (1.7.0)

Этот документ описывает подсистему удалённой и локальной диагностики TunXBox на базе embedded HTTP/MCP сервера ([DiagnosticMcpServer](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticMcpServer.kt)) и контроллера ([DiagnosticMcpController](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticMcpController.kt)).

## Основные компоненты

| Компонент | Назначение | Исходник |
|---|---|---|
| HTTP / MCP сервер | Локальный REST + JSON-RPC (`POST /mcp`, `/api/v1/*`, `/api/v1/cli`, streaming `POST /api/v1/update/apk`), Bearer-авторизация, только loopback/private LAN, автоматический failover в `:bg` при выгрузке UI-процесса из памяти ([DiagnosticMcpHandoffPolicy](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticMcpHandoffPolicy.kt)) | [DiagnosticMcpServer](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticMcpServer.kt), [DiagnosticMcpController](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticMcpController.kt), [DiagnosticMcpProtocol](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticMcpProtocol.kt) |
| NanoHTTPD PTR Fix | Исключает блокирующий 10-секундный reverse-DNS PTR-запрос на каждый LAN-запрос | [LanNanoHttpdSocket](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/LanNanoHttpdSocket.kt) |
| UDP / HTTP Discovery | Автообнаружение в стиле LocalSend: UDP-маячки (`224.0.0.167:8767` + broadcast), ответ на `TUNXBOX_DISCOVER` без утечки токена, фильтрация `tun0`; HTTP-скан подсети для Android Hotspot | [LanDiscoveryService](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/LanDiscoveryService.kt), [tunxbox-cli](../scripts/tunxbox-cli) |
| Событийная телеметрия | Запись `UI_KEY`, `UI_TAP`, `UI_FOCUS`, `UI_FRAGMENT`, `UI_DIALOG`, `UI_ACTIVITY`, `UI_TOAST`, `VPN_STATE`, `FAILOVER_BG`, а также перехват `[libbyedpi]` в `byedpi.log` | [DiagnosticTimeline](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticTimeline.kt), [DiagnosticUiBridge](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticUiBridge.kt), [GuardedProcessPool](../app/src/main/java/io/nekohasekai/sagernet/bg/GuardedProcessPool.kt) |
| Встроенный CLI и скрипты | Единый интерпретатор команд, переменных/циклов (`set`, `repeat`, `sleep`), сохранённых скриптов и отдельная ТВ/телефон страница консоли | [DiagnosticCliEngine](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticCliEngine.kt), [CliConsoleActivity](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/CliConsoleActivity.kt) |
| Сэндбокс диагностики | Allowlisted-проверки на устройстве: `runtime_env`, `dns_lookup`, `tcp_tls_probe`, `url_probe`, `byedpi_probe` (с обходом FakeIP `198.18.0.x` через физическую сеть), `inspect_built_config`, `protocol_matrix_benchmark` | [DiagnosticSandboxRunner](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticSandboxRunner.kt), [DiagnosticSandboxPolicy](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticSandboxPolicy.kt) |

## Клиент для смартфона / терминала

Консольный клиент [tunxbox-cli](../scripts/tunxbox-cli) поддерживает:

- Автопоиск приставки по UDP и в режиме Android Hotspot HTTP-сканом: `python3 scripts/tunxbox-cli --discover`
- Однострочные и интерактивные команды: `python3 scripts/tunxbox-cli status`, `events 30`, `byedpi probe --preset tls_split`
- Выполнение многострочных сценариев: `python3 scripts/tunxbox-cli --file check.txb`
- Потоковую передачу подписанного APK обновления (`SHA-256` + запуск системного установщика): `python3 scripts/tunxbox-cli --apk update.apk`
- Ленту живых событий приставки: `python3 scripts/tunxbox-cli --events-follow`

## Модель безопасности

- Сервер принимает подключения только с loopback и приватных LAN-подсетей, а все мутирующие вызовы требуют включённого флага удалённого управления (`mcpRemoteControl`) и валидного Bearer-токена.
- Широковещательные UDP-анонсы (`LanDiscoveryService`) и выдачи диагностики редактируются через [DiagnosticLogRedactor](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticLogRedactor.kt) и никогда не передают Bearer-токен, UUID, пароли или private keys.
