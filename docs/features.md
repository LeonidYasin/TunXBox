# Каталог функций

Идентификаторы F/S — стабильные ссылки для обсуждения требований, ошибок и тестов. Источники находятся в текущей ветке; URI подписок и ключи пользователей не нужны для понимания функций.

## Интерфейсы

```mermaid
%%{init: {"theme": "base", "themeVariables": {"primaryColor": "#E5F2FC", "primaryTextColor": "#2C2C2B", "primaryBorderColor": "#2783DE", "lineColor": "#7D7A75", "secondaryColor": "#E8F1EC", "tertiaryColor": "#F9F8F7", "fontFamily": "Arial", "cScale0": "#E5F2FC", "cScaleLabel0": "#2C2C2B", "cScale1": "#E5F2FC", "cScaleLabel1": "#2C2C2B", "cScale2": "#E5F2FC", "cScaleLabel2": "#2C2C2B", "cScale3": "#E5F2FC", "cScaleLabel3": "#2C2C2B", "cScale4": "#E5F2FC", "cScaleLabel4": "#2C2C2B", "cScale5": "#E5F2FC", "cScaleLabel5": "#2C2C2B", "cScale6": "#E5F2FC", "cScaleLabel6": "#2C2C2B", "cScale7": "#E5F2FC", "cScaleLabel7": "#2C2C2B", "cScale8": "#E5F2FC", "cScaleLabel8": "#2C2C2B", "cScale9": "#E5F2FC", "cScaleLabel9": "#2C2C2B", "cScale10": "#E5F2FC", "cScaleLabel10": "#2C2C2B", "cScale11": "#E5F2FC", "cScaleLabel11": "#2C2C2B"}}}%%
mindmap
  root((Интерфейсы))
    Выбор режима
      Первый запуск
      Последний выбор как фокус
    TV
      Карточки и пульт
      Поворот на телефоне
      Полные общие экраны
    Smartphone
      Меню и плюс
      Полные редакторы
    Общие
      Темы и языки
      About и обновления
      Выход и перезапуск UI
```

| ID | Возможность | Реализация / ограничения |
|---|---|---|
| F01 | Launcher TunXBox, TV banner, TV/Phone picker | [ModeSelectionActivity](../app/src/main/java/io/nekohasekai/sagernet/ui/ModeSelectionActivity.kt), [manifest](../app/src/main/AndroidManifest.xml). Выбор перед загрузкой основного UI; deep links сохраняют свой обработчик. Кандидат R16: три карточки, версия в верхней, [встроенные сведения о выпуске](../app/src/main/java/io/nekohasekai/sagernet/ui/ReleaseNotesActivity.kt) и About без выбора режима; [приёмка](tv-groups-subscriptions.md). |
| F02 | TV: верхние действия, Connection, Profiles, Tools | [MainBrowseFragment](../app/src/main/java/io/nekohasekai/sagernet/ui/tv/MainBrowseFragment.kt), presenters и layout policy. Connect первым, Add постоянно, Smartphone последним. Выбранный и активный профиль различаются. Плитка группы открывает меню (выбор, проверка, обновление подписки, сортировка профилей, свернуть/развернуть, переименование, удаление); свёрнутая группа оставляет только плитку, состояние по группе сохраняется — [подробности](tv-groups-subscriptions.md). При подключённом VPN и включённом доступе из LAN второй плиткой ряда Connection показываются все IPv4-адреса устройства, кроме loopback, каждый полной строкой `IP:порт` без обрезки — [адрес прокси](lan-access.md#адрес-прокси-для-клиентов-в-сети-тв-и-настройки). Плитка «Автопереключение при сбое» (opt-in) хранит пользовательский список профилей и при сбое переключает на следующий профиль списка, не повторяя сбойные, пока круг не пройден — [концепт, дефекты rc.166 и rc.167](tv-auto-failover.md). |
| F03 | Пульт и доступность общих экранов | [RemoteRowActions](../app/src/main/java/io/nekohasekai/sagernet/ui/RemoteRowActions.kt), [RemoteFocusHighlighter](../app/src/main/java/io/nekohasekai/sagernet/ui/RemoteFocusHighlighter.kt). OK, DPAD, Menu/Info, Play/Pause, Back, видимые действия вместо обязательных swipe/drag. Не каждый редактор переписан в Leanback. |
| F04 | Smartphone, темы/языки, About, реклама, документация | [MainActivity](../app/src/main/java/io/nekohasekai/sagernet/ui/MainActivity.kt), [About](../app/src/main/java/io/nekohasekai/sagernet/ui/AboutFragment.kt), [Promotions](../app/src/main/java/io/nekohasekai/sagernet/ui/PromotionsFragment.kt), [menu](../app/src/main/res/menu/main_drawer_menu.xml). Dashboard/реклама имеют условную доступность; upstream attribution отделён от TunXBox. |

## Профили и группы

```mermaid
%%{init: {"theme": "base", "themeVariables": {"primaryColor": "#E5F2FC", "primaryTextColor": "#2C2C2B", "primaryBorderColor": "#2783DE", "lineColor": "#7D7A75", "secondaryColor": "#E8F1EC", "tertiaryColor": "#F9F8F7", "fontFamily": "Arial", "cScale0": "#E5F2FC", "cScaleLabel0": "#2C2C2B", "cScale1": "#E5F2FC", "cScaleLabel1": "#2C2C2B", "cScale2": "#E5F2FC", "cScaleLabel2": "#2C2C2B", "cScale3": "#E5F2FC", "cScaleLabel3": "#2C2C2B", "cScale4": "#E5F2FC", "cScaleLabel4": "#2C2C2B", "cScale5": "#E5F2FC", "cScaleLabel5": "#2C2C2B", "cScale6": "#E5F2FC", "cScaleLabel6": "#2C2C2B", "cScale7": "#E5F2FC", "cScaleLabel7": "#2C2C2B", "cScale8": "#E5F2FC", "cScaleLabel8": "#2C2C2B", "cScale9": "#E5F2FC", "cScaleLabel9": "#2C2C2B", "cScale10": "#E5F2FC", "cScaleLabel10": "#2C2C2B", "cScale11": "#E5F2FC", "cScaleLabel11": "#2C2C2B"}}}%%
mindmap
  root((Конфигурации))
    Получение
      Ссылка и подписка
      Буфер и файл
      QR и браузер
      LAN поиск — кандидат 1.6.0
    Редактирование
      17 редакторов
      Цепочки и custom config
    Организация
      Профили и группы
      Сортировка и дубликаты
    Передача
      Один профиль
      Полная группа по LAN
```

| ID | Возможность | Реализация / ограничения |
|---|---|---|
| F05 | CRUD, выбор, детали, QR/share, порядок профилей | [ConfigurationFragment](../app/src/main/java/io/nekohasekai/sagernet/ui/ConfigurationFragment.kt), [ProfileManager](../app/src/main/java/io/nekohasekai/sagernet/database/ProfileManager.kt), TV profile actions. Изменение активного профиля требует безопасного состояния сервиса. |
| F06 | Все ручные редакторы из Phone + доступны TV | [ProfileCreationActions](../app/src/main/java/io/nekohasekai/sagernet/ui/ProfileCreationActions.kt), [menu](../app/src/main/res/menu/add_profile_menu.xml). SOCKS, HTTP(S), Shadowsocks, VMess, VLESS, Trojan, Trojan-Go, Mieru, Naïve, Hysteria, TUIC, ShadowTLS, AnyTLS, SSH, WireGuard, custom config, chain. Наличие редактора не гарантирует работу без нужного плагина. |
| F07 | Импорт стандартных ссылок, JSON/YAML, sing-box outbound, файлов/буфера/QR | [RawUpdater](../app/src/main/java/io/nekohasekai/sagernet/group/RawUpdater.kt), [TvProfileImporter](../app/src/main/java/io/nekohasekai/sagernet/ui/tv/TvProfileImporter.kt), fmt packages. Это импорт профилей/outbounds, не гарантированный перенос всех правил и настроек стороннего приложения. |
| F08 | Группы и подписки, обновление и metadata | [GroupFragment](../app/src/main/java/io/nekohasekai/sagernet/ui/GroupFragment.kt), [GroupUpdater](../app/src/main/java/io/nekohasekai/sagernet/group/GroupUpdater.kt), [SubscriptionUpdater](../app/src/main/java/io/nekohasekai/sagernet/bg/SubscriptionUpdater.kt). Новые подписки по умолчанию включаются с ежедневным автообновлением (`autoUpdate = true`, `1440` мин), управлением из ТВ-меню группы, CLI (`subscriptions auto`) и MCP (`update_subscription`). |
| F09 | Цепочки, selector group, front/landing proxy | [ProxyGroup](../app/src/main/java/io/nekohasekai/sagernet/database/ProxyGroup.kt), [ConfigBuilder](../app/src/main/java/io/nekohasekai/sagernet/fmt/ConfigBuilder.kt), ChainSettings. Связи используют локальные DB IDs. Остаточные XML balancer resources сами по себе не доказывают доступную автоматическую балансировку. |
| F10 | Явные QR receive/send; копия целой группы | [TvTransferServer](../app/src/main/java/io/nekohasekai/sagernet/ui/tv/TvTransferServer.kt), [TvTransferClient](../app/src/main/java/io/nekohasekai/sagernet/ui/tv/TvTransferClient.kt), [TvGroupTransfer](../app/src/main/java/io/nekohasekai/sagernet/ui/tv/TvGroupTransfer.kt), [TransferSelection](../app/src/main/java/io/nekohasekai/sagernet/ui/tv/TransferSelection.kt). Группа не сводится к одному выбранному профилю. Обычная группа копируется beans/порядком/внутренними ссылками; группа-подписка переносится как обновляемая HTTP(S)-ссылка. Глобальные настройки не копируются. Клиент привязан к физической LAN-сети (работает при активном VPN). |

| F19 | Ручной LAN-поиск: кандидат 1.6.0, не stable 1.5.0 | [Scope/архитектура/приёмка](lan-discovery.md). Shared TV/Phone; opt-in, физическая сеть, protocol evidence, cancel/deadline, ручной save/dedupe. Не Internet-health test и не auto-connect. |
| F20 | Встроенный ByeDPI (`ciadpi` v0.17.3): локальные профили и TCP-совместимость для VPN + автоподбор по скорости | [ByeDpiPresets](../app/src/main/java/io/nekohasekai/sagernet/byedpi/ByeDpiPresets.kt), [ByeDpiAutoTuner](../app/src/main/java/io/nekohasekai/sagernet/byedpi/ByeDpiAutoTuner.kt), [byedpi build](../buildScript/lib/byedpi.sh). Компилируется из pinned MIT-исходников в `libbyedpi.so` с `protect_path`. Автоподбор проверяет URL-доступность и итоговую скорость загрузки (`SpeedTestInstance`). Применяется к TCP-профилям, не к QUIC/UDP (Hysteria, TUIC, WireGuard). |
| F21 | Нижний ТВ-оверлей поверх полноэкранного видео и сторонних приложений (opt-in) | [TvStatusOverlayManager](../app/src/main/java/io/nekohasekai/sagernet/ui/tv/TvStatusOverlayManager.kt), [TvOverlayPolicy](../app/src/main/java/io/nekohasekai/sagernet/ui/tv/TvOverlayPolicy.kt), [TvOverlayUiHelper](../app/src/main/java/io/nekohasekai/sagernet/ui/tv/TvOverlayUiHelper.kt). Не перехватывает фокус пульта (`FLAG_NOT_FOCUSABLE` и `FLAG_NOT_TOUCHABLE`); настраиваемая длительность показа (по умолчанию 5 с); защита активного видеопотока от ложных переключений failover (`rx >= 8 КБ/с`). |
| F22 | Удалённый LAN MCP/REST, UDP/HTTP discovery и потоковая передача APK | [DiagnosticMcpServer](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticMcpServer.kt), [LanNanoHttpdSocket](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/LanNanoHttpdSocket.kt), [LanDiscoveryService](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/LanDiscoveryService.kt), [remote-diagnostics-and-cli](remote-diagnostics-and-cli.md). Фиксирует ~15–40 мс отклик по LAN, автообнаружение `224.0.0.167:8767` + HTTP fallback для Android Hotspot и загрузку APK по `/api/v1/update/apk`. |
| F23 | Встроенный CLI-терминал, скрипты и on-device диагностический сэндбокс | [CliConsoleActivity](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/CliConsoleActivity.kt), [DiagnosticCliEngine](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticCliEngine.kt), [DiagnosticSandboxRunner](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticSandboxRunner.kt), [DiagnosticTimeline](../app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/DiagnosticTimeline.kt). Прямая плитка на главном ТВ-экране, полная телеметрия `events`/`byedpi`, изолированные `byedpi_probe`/`matrix` тесты. |
| F24 | Режим «Защита РФ» (прямой RU-маршрут, анти-утечки и автоисключение приложений) | [RuProtectionPolicy](../app/src/main/java/io/nekohasekai/sagernet/bg/RuProtectionPolicy.kt), [RuProtectionManager](../app/src/main/java/io/nekohasekai/sagernet/bg/RuProtectionManager.kt), [ru_packagename.txt](../app/src/main/assets/ru_packagename.txt), [ConfigBuilder](../app/src/main/java/io/nekohasekai/sagernet/fmt/ConfigBuilder.kt), [VpnService](../app/src/main/java/io/nekohasekai/sagernet/bg/VpnService.kt), [dns_https.go](../libcore/dns_https.go). Включён по умолчанию (с тумблером на смартфоне, в настройках и на ТВ): отключает FakeDNS (`198.18.0.0/15`), переключает Direct DNS на `local`, привязывает `dns-remote` (`https://dns.google/dns-query` → `https://8.8.8.8/dns-query` с `detour = "proxy"`) через устойчивый DoH-транспорт (`persistentHTTPSDialer` с защитой потоков VLESS gRPC и автосбросом пула), фиксирует `dns.strategy = "ipv4_only"` для подавления `AAAA`/FakeIPv6-утечек, перехватывает IPv6 внутри `tun-in` с мгновенным `action = "reject"` (исключая подвисание QUIC/UDP и прямой обход у мобильных операторов), скрывает неиспользуемый локальный порт `2080`, блокирует STUN/WebRTC-зонды (оставляя браузерный DoH вроде `chrome.cloudflare-dns.com` работать через зашифрованный `proxy`-туннель без блокировки Chrome), маршрутизирует `.ru`/`.рф`/RU CDN и SmartCaptcha (`yandexcloud.net`, `ozonusercontent.com`, `wbcontent.net`, `avito.st`/`avito.tech`, `cdn-vk.net`, `vkuser*.net`, `hh.kz`, `my.com`)/`geosite:category-ru`/`geoip:ru` напрямую, поддерживает точечные прямые правила по приложениям (`configure_direct_domains` / CLI `direct --pkg --rule`, включая opt-in выравнивание `geetest.com` и `hcaptcha.com` без влияния на зарубежные приложения) и автоматически исключает банки, Госуслуги и RU-сервисы с автовосстановлением инвертированного списка (через потокобезопасный `PackageCache.safeInstalledPackageKeys()`) и поддержкой ручных переопределений. |
| F25 | Глобальный выходной VPS-прокси (постоянный внешний IP поверх любого профиля) | [ConfigBuilder](../app/src/main/java/io/nekohasekai/sagernet/fmt/ConfigBuilder.kt), [RuExitAndMonitorUiHelper](../app/src/main/java/io/nekohasekai/sagernet/ui/RuExitAndMonitorUiHelper.kt), [инструкция настройки VPS](global-exit-vps.md). При активации добавляет выбранный VPS-профиль выходным звеном (`detour`) поверх любого активного профиля и сквозных тестов качества, сохраняя прямой RU-обход и защищая от случайной утечки IP промежуточной ноды; встроенная инструкция и шаблон JSON `sing-box` доступны прямо в диалоге выбора VPS. |
| F26 | Монитор приложений и телеметрии + умное автопополнение RU-исключений | [AppTelemetryPolicy](../app/src/main/java/io/nekohasekai/sagernet/bg/AppTelemetryPolicy.kt), [AppTelemetryJournal](../app/src/main/java/io/nekohasekai/sagernet/bg/AppTelemetryJournal.kt), [AppMonitorActivity](../app/src/main/java/io/nekohasekai/sagernet/ui/AppMonitorActivity.kt), [BaseService](../app/src/main/java/io/nekohasekai/sagernet/bg/BaseService.kt). Собирает реальный аудит соединений через `find_process=true` и `TAG_BLOCK` (`STUN`, `DoH`, `LAN/Multicast`, `IP-чекеры`, `RU-телеметрия`), отображает статистику по приложениям на смартфоне, TV и в CLI/MCP (`get_app_telemetry`), и автоматически добавляет неподзащитные не-браузерные RU-приложения в исключения с возможностью 1-клик отката. |

### Форматы и протоколы

Протоколы отличаются от способов доставки: VLESS/SSH — форматы профиля; LAN/файл/QR — перенос. Ключи, TLS, transport, multiplexing и другие поля зависят от редактора. Полный список XML-полей с источниками находится в [справочнике](reference/preferences.md). `fmt/TypeMap.kt` содержит aliases отдельных universal links; внутренний групповой codec отдельно учитывает chain и ShadowTLS, поэтому отсутствие alias не означает пропуск профиля.

## Подключение и диагностика

| ID | Возможность | Реализация / ограничения |
|---|---|---|
| F11 | VPN и локальный proxy, consent, foreground service, tile/shortcuts, boot/power policies | [VpnService](../app/src/main/java/io/nekohasekai/sagernet/bg/VpnService.kt), [ProxyService](../app/src/main/java/io/nekohasekai/sagernet/bg/ProxyService.kt), [BaseService](../app/src/main/java/io/nekohasekai/sagernet/bg/BaseService.kt), [manifest](../app/src/main/AndroidManifest.xml). ОС может ограничивать фоновые процессы; consent — системный диалог. |
| F12 | Статус, активный профиль, скорости/счётчики | [TrafficLooper](../app/src/main/java/io/nekohasekai/sagernet/bg/proto/TrafficLooper.kt), [TrafficUpdater](../app/src/main/java/io/nekohasekai/sagernet/bg/proto/TrafficUpdater.kt), AIDL/Connection row/StatsBar. Нулевой трафик при простое нормален; Connected не гарантирует доступ в Интернет. |
| F13 | TCP/URL проверки группы, отмена, результаты, сортировка; active-tunnel URL test | [TvDiagnostics](../app/src/main/java/io/nekohasekai/sagernet/ui/tv/TvDiagnostics.kt), [TestInstance](../app/src/main/java/io/nekohasekai/sagernet/bg/proto/TestInstance.kt), [UrlTest](../app/src/main/java/io/nekohasekai/sagernet/bg/proto/UrlTest.kt). URL test зависит от тестового URL; TCP port connect не равен ICMP ping или исправному VPN. |
| F14 | Logs, Clash-compatible dashboard, STUN; Home/YouTube | [LogcatFragment](../app/src/main/java/io/nekohasekai/sagernet/ui/LogcatFragment.kt), [WebviewFragment](../app/src/main/java/io/nekohasekai/sagernet/ui/WebviewFragment.kt), [StunActivity](../app/src/main/java/io/nekohasekai/sagernet/ui/StunActivity.kt). YouTube может отсутствовать. Home/YouTube и закрытие UI не отправляют VPN stop. |

## Настройки и инструменты

| ID | Возможность | Реализация / ограничения |
|---|---|---|
| F15 | Правила маршрутизации, DNS/IPv6, per-app routing | [RouteFragment](../app/src/main/java/io/nekohasekai/sagernet/ui/RouteFragment.kt), [RouteSettings](../app/src/main/java/io/nekohasekai/sagernet/ui/RouteSettingsActivity.kt), [AppListActivity](../app/src/main/java/io/nekohasekai/sagernet/ui/AppListActivity.kt), ConfigBuilder. |
| F16 | TUN/MTU, mixed port/LAN access, sniffing, TLS и custom config | [global_preferences](../app/src/main/res/xml/global_preferences.xml), [DataStore](../app/src/main/java/io/nekohasekai/sagernet/database/DataStore.kt), [native configuration](../app/src/main/java/moe/matsuri/nb4a/SingBoxOptions.java). Некоторые overrides меняют гарантии безопасности. Обход LAN и локальные адреса при VPN — [доступ к локальной сети](lan-access.md). У переключателя доступа из LAN подпись показывает актуальные адреса `IP:порт` для клиентов (все IPv4, кроме loopback). |
| F17 | GeoIP/GeoSite/custom assets, backup/restore | [AssetsActivity](../app/src/main/java/io/nekohasekai/sagernet/ui/AssetsActivity.kt), [BackupFragment](../app/src/main/java/io/nekohasekai/sagernet/ui/BackupFragment.kt), [asset build](../buildScript/lib/assets.sh). Backup — отдельная операция и может содержать секреты; полный restore может перезапускать VPN. |
| F18 | Проверка TunXBox updates, установка поверх, выход/перезапуск UI | [Updater-кандидат R10](app-updates.md), [ReleaseUpdatePolicy](../app/src/main/java/io/nekohasekai/sagernet/ui/ReleaseUpdatePolicy.kt), [AppLifecycleActions](../app/src/main/java/io/nekohasekai/sagernet/ui/AppLifecycleActions.kt), signing docs. Сравниваются package/certificate/versionCode; для старых временных ключей возможна однократная миграция. |

Порядок дальнейшей разработки и критерии принятия — [roadmap](roadmap.md).

## Не считать реализованным

- Новый непрерывный UI health monitor и автоматический переход на живой профиль — отдельный будущий объём. Концепт: [tv-auto-failover.md](tv-auto-failover.md). Native selector/custom core config не равны проверенному end-to-end failover сценариям TunXBox.
- Специальная миграция Happ/Incy — не заявлена. Стандартный экспорт может подойти общему parser, но это нужно проверять на образцах.
- Облачная синхронизация, учётная запись TunXBox, выдача VPN-подписок — не входят в приложение.
- Физическая плавность анимации, каждый OEM/пульт/ABI/Android API, реальные VPN-провайдеры и throughput не сертифицированы набором smoke tests.
