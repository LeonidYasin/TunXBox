[English](README.md) · **Русский** · [简体中文](README.zh-CN.md)

# TunXBox для Android TV и смартфонов

[![GitHub Release](https://img.shields.io/github/v/release/LeonidYasin/TunXBox?label=stable&color=2ea44f)](https://github.com/LeonidYasin/TunXBox/releases/tag/v1.7.0)
[![GitHub Pre-release](https://img.shields.io/github/v/release/LeonidYasin/TunXBox?include_prereleases&label=preview&color=0969da)](https://github.com/LeonidYasin/TunXBox/releases)
[![License: GPL-3.0+](https://img.shields.io/badge/license-GPL--3.0%2B-blue.svg)](LICENSE)
[![Platforms](https://img.shields.io/badge/platform-Android%20TV%20%7C%20Android%20%7C%20Windows%20(rc)-3ddc84)](#быстрый-старт-и-установка)
[![Docs Site](https://img.shields.io/badge/docs-GitHub%20Pages-informational)](https://leonidyasin.github.io/TunXBox/)

**Ваша инфраструктура. Ваши серверы. Ваш контроль.** TunXBox — независимый открытый Android-клиент на базе [NekoBox for Android](https://github.com/MatsuriDayo/NekoBoxForAndroid), [SagerNet](https://github.com/SagerNet/SagerNet) и `sing-box` для **Android TV (пульт ДУ / Leanback)** и **смартфонов**. Приложение предназначено для подключения к собственным, корпоративным и легально доступным удалённым узлам, диагностики качества каналов и локальной отладки сети.

> [!NOTE]
> **Основа и атрибуция:** основан на [MatsuriDayo/NekoBoxForAndroid](https://github.com/MatsuriDayo/NekoBoxForAndroid) и [SagerNet/SagerNet](https://github.com/SagerNet/SagerNet) под лицензией GNU GPL v3+. TunXBox **не продаёт** VPN-подписки, не распространяет публичные серверы и не содержит скрытой рекламы. Пользователь самостоятельно задаёт параметры своих доверенных подключений и несёт ответственность за соблюдение законодательства своей страны.

- [Сайт проекта](https://leonidyasin.github.io/TunXBox/) · [Стабильный релиз `v1.7.0`](https://github.com/LeonidYasin/TunXBox/releases/tag/v1.7.0) · [Тестовый выпуск `v1.7.1-rc` (Android + Windows)](https://github.com/LeonidYasin/TunXBox/releases/tag/v1.7.1-rc) · [Видеообзор (RU)](https://youtu.be/hg0dWssZcjI) · [Скриншоты](screenshots/) · [Навигация по документации](docs/README.md)

![TunXBox для Android TV, CLI и LAN MCP](screenshots/01-tunxbox-showcase.jpg)

## Быстрый старт и установка

1. Скачайте подписанный APK из [**TunXBox v1.7.0 Releases**](https://github.com/LeonidYasin/TunXBox/releases/tag/v1.7.0) (`arm64-v8a` для современных ТВ-приставок и смартфонов, `armeabi-v7a` для 32-битных Android TV или `universal`), либо отслеживайте релизы автоматически через **Obtainium** / **Komi Store** / **RepoStore**.
2. Установите на приставку или телефон и при первом запуске выберите режим **TV** (пульт ДУ) или **Смартфон**.
3. Импортируйте свою ссылку, подписку или JSON-конфиг прямо на ТВ либо передайте со смартфона через **QR / браузер (`tv-transfer.html`)** и **LocalSend UDP**.
4. Обновляйтесь прямо внутри приложения по каналу **Stable** (`v1.7.0`) или **Test** (`v1.7.1-rc`: защита от утечек RU IP, выходной VPS, монитор телеметрии приложений и portable-сборка для Windows x64) с проверкой SHA-256 и подписи.

## Что добавлено относительно оригинала (`NekoBoxForAndroid`)

| Направление | Отличия и доработки в TunXBox v1.7.0 |
|---|---|
| **Нативный интерфейс Android TV (Leanback)** | Полноценное управление с пульта (`MainBrowseFragment`), крупные карточки, стабильный фокус строк, быстрые кнопки (`Menu` / `Info` / `Play/Pause`), автопроверка URL и плавный failover без разрыва активного видеопотока (`rx >= 8 КБ/с`). |
| **Мультиязычный интерфейс (`EN` / `RU` / `ZH-CN`)** | Полная локализация интерфейса, настроек, уведомлений, ТВ-оверлея и встроенного руководства на английском, русском и упрощённом китайском языках с переключателем внутри приложения. |
| **Модуль TCP-совместимости (`ByeDPI` / `libbyedpi.so`)** | Сборка из MIT-исходников `ciadpi` v0.17.3 с поддержкой `protect_path`. Работает как локальный SOCKS5-сервис или TCP-маршрут совместимости с автоподбором пресета по задержке и скорости. |
| **Защита РФ и прямой региональный маршрут** | Единый тумблер для телефона и ТВ: автоисключение банков, Госуслуг и RU-сервисов на уровне ОС (`addDisallowedApplication`, включая новые установки), отключение FakeDNS/IPv6 и неиспользуемого порта `2080`, блокировка STUN/WebRTC-зондов и стороннего DoH, локальный DNS и прямой маршрут для `.ru`/`.рф`/`geosite:category-ru`/`geoip:ru`. |
| **Глобальный выходной VPS (постоянный IP)** | Выпускает любой выбранный профиль подписки/failover через ваш собственный VPS (`detour`), сохраняя единый постоянный внешний IP и прямой RU-маршрут; в диалог встроена пошаговая инструкция и готовый шаблон JSON `sing-box` ([подробное руководство](docs/global-exit-vps.md)). |
| **Монитор приложений и автообновление списка** | Фиксирует реальные соединения и пробы (`STUN`, `DoH`, `LAN/Multicast`, `IP-чекеры`, `RU-телеметрия`) на смартфоне, TV и в CLI/MCP (`29` инструментов, включая `get_app_telemetry`, `configure_ru_protection`, `ip_leak_check`), позволяя автоматически исключать RU-приложения (кроме браузеров) с откатом в 1 клик. |
| **Ненавязчивый ТВ-оверлей (opt-in)** | Нижняя панель состояния (`alerts` / `all`, настройка длительности) поверх полноэкранного видео без перехвата фокуса пульта (`FLAG_NOT_FOCUSABLE` / `FLAG_NOT_TOUCHABLE`). |
| **Локальный перенос и LAN Discovery** | Обмен профилями и группами по QR / локальному веб-интерфейсу (`tv-transfer.html`), а также UDP-обнаружение (`224.0.0.167:8767`) и HTTP-скан подсети без облачных аккаунтов. |
| **Встроенный CLI, сэндбокс и LAN MCP/REST** | Встроенный HTTP/MCP-сервер на порту `8766` (27 инструментов, Bearer-авторизация), экранная [CLI-консоль](app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/CliConsoleActivity.kt), `.txb`-сценарии и передача APK по Wi-Fi (`tunxbox-cli`). |

<p align="center">
  <img src="docs/images/tv-cli-console.png" alt="Встроенная CLI-консоль и телеметрия на Xiaomi Mi Box 4" width="760">
</p>

## Протоколы, диагностика и безопасность

| Компонент | Подробности |
|---|---|
| **Поддерживаемые протоколы** | `VLESS` (TCP Reality, XHTTP, gRPC, WS TLS), `VMess`, `Trojan`, `Shadowsocks`, `Hysteria2`, `TUIC`, `ShadowTLS`, `AnyTLS`, `SSH`, `WireGuard`, `SOCKS`, `HTTP`, пользовательские JSON-конфигурации `sing-box` и цепочки прокси. |
| **Подписки и группы** | Фоновое автообновление по умолчанию (`1440` мин), диагностика ошибок ответа сервера (404, TLS, DNS, таймауты), сортировка по задержке и автоматическое редактирование секретов. |
| **Модель безопасности** | LAN HTTP/MCP принимает запросы только из loopback/частных подсетей с Bearer-токеном и флагом `mcpRemoteControl`; UDP-маяки не раскрывают токены; `DiagnosticLogRedactor` маскирует UUID, пароли и ключи. |

## Полезные ссылки и документация

- [Карта проекта](docs/project-map.md) · [Полный индекс документации](docs/README.md) · [Каталог функций](docs/features.md) · [Дорожная карта](docs/roadmap.md)
- [Удалённая диагностика, LAN Discovery и CLI](docs/remote-diagnostics-and-cli.md) · [Модель безопасности](docs/security.md)
- [Сборка, CI и выпуск](docs/development.md) · [Черновик метаданных F-Droid](fdroid/metadata/com.tunxbox.app.yml)
- [Участие в разработке](docs/contributing-and-support.md) · Почта: [leonidyasin@gmail.com](mailto:leonidyasin@gmail.com)

## Лицензия и заимствования

GNU GPL v3 или более поздняя версия; файлы [LICENSE](LICENSE) и [COPYING](app/src/main/assets/COPYING) сохранены. Основан на [NekoBox for Android](https://github.com/MatsuriDayo/NekoBoxForAndroid), [SagerNet](https://github.com/SagerNet/SagerNet), [sing-box](https://github.com/SagerNet/sing-box), [shadowsocks-android](https://github.com/shadowsocks/shadowsocks-android), [Yacd-meta](https://github.com/MetaCubeX/Yacd-meta), с интеграцией MIT-модуля [ByeDPI (`ciadpi`)](buildScript/lib/byedpi.sh).
