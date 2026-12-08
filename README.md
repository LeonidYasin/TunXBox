# TunXBox for Android TV & Phone

**Ваш VPN-клиент. Ваши серверы. Ваш контроль.** TunXBox — независимый открытый Android-клиент на базе NekoBox/SagerNet и `sing-box` для Android TV (пульт/Leanback) и смартфонов: профили/группы с автообновлением подписок, встроенный обход DPI (`ByeDPI`), ТВ-оверлей статуса, умный failover без разрыва активного трафика и полная локальная/CLI/MCP-диагностика прямо на устройстве. Проект не продаёт VPN-серверы и не содержит скрытой рекламы.

- [Сайт TunXBox](https://leonidyasin.github.io/TunXBox/) · [English](https://leonidyasin.github.io/TunXBox/en/)
- [Резервирование исходников](docs/source-preservation.md) · [Подготовка F-Droid](fdroid/README.md) · [Удалённая диагностика и CLI](docs/remote-diagnostics-and-cli.md)

## Почему TunXBox выделяется среди аналогов (Happ, v2rayNG, NekoBox)

| Возможность | TunXBox | Обычные клиенты (Happ / v2rayNG) |
|---|---|---|
| **Нативный Android TV UX** | Отдельный Leanback UI для пульта D-pad, фокус, режим Phone/TV в одном APK | Вертикальный мобильный UI с плохой навигацией пультом |
| **Встроенный ByeDPI (`libbyedpi.so`)** | Автономный режим без VPN + усиление (detour) для любых TCP-профилей + автотюнер скорости пресетов | Либо отсутствует, либо требует отдельное приложение (конфликт Android VPN) |
| **ТВ-оверлей поверх YouTube** | Ненавязчивая нижняя плашка (`alerts` / `all`, настройка длительности) о сбоях, задержках и автопереключениях без перехвата фокуса | Ошибки скрыты в фоне, ролик просто зависает |
| **Интеллектуальный Failover** | Рейтинг профилей по стабильности, скорости и пингу; переключение без разрыва, пока идёт активный RX-трафик (≥ 8 КБ/с) | Статичный ручной выбор или примитивный перебор |
| **Автообновление подписок по умолчанию** | Новые подписки включаются с ежедневным автообновлением (`autoUpdate = true`, 24 ч) и управлением прямо с ТВ | При сдвиге путей XHTTP старая подписка молча протухает |
| **Локальный CLI, сэндбокс и MCP** | Встроенная консоль (`CliConsoleActivity`), allowlisted сэндбокс, UDP/Hotspot автообнаружение (`:8767`) и потоковое обновление APK по LAN | Закрытые бинарники без локальной инспекции и удалённой отладки |

## Продолжить разработку

[AGENTS.md](AGENTS.md) → [актуальная передача работы](docs/agent-handoff.md) → [triage PR/issues](docs/release-triage.md) → [удалённая диагностика и CLI](docs/remote-diagnostics-and-cli.md). Инструменты: [tunxbox-cli](scripts/tunxbox-cli) (`--discover`, `--apk`, `--events-follow`) и `scripts/github_mcp_cli.py`. Стабильная **1.6.0** опубликована из master `5a7a2d1`; активный цикл разработки — **1.7.0** (`VERSION_CODE` base 49, rolling pre-release канал `v1.7.0-rc`).

## Скачать и проверить

- [Тестовый канал 1.7.0-rc](https://github.com/LeonidYasin/TunXBox/releases/tag/v1.7.0-rc) — rolling pre-release (встроенный updater + потоковая передача `tunxbox --apk`), публикуется после прохождения unit-тестов, эмуляторов Android 15 (4KB) / Android 16 (16KB), 16KB alignment и F-Droid source checks.
- [Стабильная 1.6.0](https://github.com/LeonidYasin/TunXBox/releases/tag/v1.6.0) — последний неизменяемый опубликованный выпуск (versionCode 48 999 999). [Предыдущая 1.5.0](https://github.com/LeonidYasin/TunXBox/releases/tag/v1.5.0) остаётся доступной.
- Каждый APK содержит Phone/TV UI и подписывается закреплённым сертификатом. Проверяйте `SHA256SUMS.txt`.
- [Подпись и обновления](docs/signing-and-updates.md), [проверка устройства](docs/emulator-testing.md), [обновление через меню](docs/app-updates.md), [подписка по словарной фразе](docs/subscription-passphrase.md).

## Актуальный статус (проверено в цикле 1.7.0-rc)

| Направление | Состояние |
|---|---|
| VLESS TCP Reality / gRPC Reality / WS TLS | Проверены вживую на Android TV (`MIBOX4`, API 28): стабильная работа с прямым маршрутом и в связке с ByeDPI detour |
| VLESS XHTTP (`splithttp`) | Реализован в `sing-box` ([xhttp-transport.patch](buildScript/lib/core/xhttp-transport.patch)), проверен вживую на `packet-up` / `auto` узлах на свежей подписке (`204 OK`) |
| Встроенный ByeDPI + автотюнер | Работает как автономный SOCKS5 (`--protect-path`) и как detour к VLESS/VMess/Trojan; автоподбор пресета по скорости + живые `[libbyedpi]` логи |
| ТВ-оверлей + умный Failover | Настраиваемая длительность (5 с), защита активного видеопотока от ложных переключений, рейтинг качества `ProfileQualityStore` |
| Автообновление подписок | Включено по умолчанию (`autoUpdate = true`, раз в 24 ч), управляется из ТВ-меню группы, CLI и MCP `update_subscription` |
| LAN MCP / REST / CLI / Discovery | Устранён 10 с PTR-таймаут NanoHTTPD (~15–40 мс), добавлены LocalSend-style UDP `224.0.0.167:8767` + Hotspot HTTP скан, [CliConsoleActivity](app/src/main/java/io/nekohasekai/sagernet/ui/diagnostics/CliConsoleActivity.kt) и потоковая установка APK по LAN |
| Hysteria2 | Требует дальнейшего исследования просадок скорости на части сетей — [расследование](docs/hysteria-health.md) |

## Документация и сайт

- [Полная карта проекта](docs/project-map.md), [документация](docs/README.md), [roadmap и план YouTube-релиза](docs/roadmap.md).
- [Каталог функций](docs/features.md), [архитектура](docs/architecture.md), [удалённая диагностика и CLI](docs/remote-diagnostics-and-cli.md), [сценарии](docs/scenarios.md), [QR/LAN](docs/tv-transfer.md), [реестр каждого файла](docs/reference/repository-index.md).
- [Исходник сайта](website/index.html) и [публикация GitHub Pages](docs/github-pages.md).

## Поддержать TunXBox

Помощь не сводится к деньгам: [варианты участия](docs/contributing-and-support.md).

- Тестирование на телефонах/Android TV, разных версиях Android и сетях, доступность пульта/экранных читалок.
- Воспроизводимые баг-репорты и обезличенные диагностические сводки (через встроенную CLI-консоль или TXT/QR-отчёт).
- Код: Kotlin/Android, Go/ядро, импорт протоколов, тесты/CI, безопасность.
- Переводы, документация, обзоры и видео на YouTube.

**Публичный контакт:** [leonidyasin@gmail.com](mailto:leonidyasin@gmail.com). Telegram: [@LEONI_YA](https://t.me/LEONI_YA). [GitHub Issues](https://github.com/LeonidYasin/TunXBox/issues). Не публикуйте подписки, UUID, пароли, private keys или сырые логи.

## Лицензия и Credits

GNU GPL v3 или более поздняя версия; [уведомление](LICENSE) и [COPYING](app/src/main/assets/COPYING) сохранены. Основан на [NekoBox for Android](https://github.com/MatsuriDayo/NekoBoxForAndroid), [SagerNet](https://github.com/SagerNet/SagerNet), [sing-box](https://github.com/SagerNet/sing-box), [shadowsocks-android](https://github.com/shadowsocks/shadowsocks-android), [Yacd-meta](https://github.com/MetaCubeX/Yacd-meta), с интегрированным [ByeDPI (`ciadpi`)](buildScript/lib/byedpi.sh).
