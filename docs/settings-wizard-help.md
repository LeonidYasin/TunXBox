# Мастер настройки, пресеты и подробная справка по настройкам

## 1. Оптимальная конфигурация по умолчанию для России
Из коробки (`DataStore` и [global_preferences.xml](../app/src/main/res/xml/global_preferences.xml)) выставлены настройки для безопасной и быстрой работы в РФ без ручного тюнинга:
- **Защита РФ (`ruProtection`)** = `true` (прямой маршрут `.ru`/`.рф`/`geoip:ru`, автоисключение RU-банков/Госуслуг/маркетплейсов, блок STUN/WebRTC, стороннего DoH и IPv6).
- **Монитор приложений (`appMonitorEnabled` + `appMonitorAutoExcludeRu`)** = `true`.
- **Обход LAN (`bypassLan`)** = `true` (локальная сеть, роутер, NAS, DLNA и LAN MCP `:8766` идут напрямую).
- **Прямой DNS (`directDns`)** = `"local"` (вместо унаследованного `223.5.5.5` используется локальный DNS роутера/провайдера).
- **Удалённый DNS (`remoteDns`)** = `"https://dns.google/dns-query"`, `enableDnsRouting = true`, `trafficSniffing = 1`, `ipv6Mode = 0 (DISABLE)`, `tunImplementation = gVisor`.

## 2. Мастер настройки (`SetupWizardFragment` / `SetupWizardUi` / `ConfigPresetPolicy`)
Доступен из бокового меню, из раздела **Все возможности** на TV (`nav_setup_wizard`), сверху в **Настройках** и по кнопке тулбара:
1. **🇷🇺 Россия — Оптимальный (По умолчанию)** (`RU_OPTIMAL`)
2. **📺 ТВ-приставка / YouTube 4K** (`TV_STREAMING` — + `wakeResetConnections = true`, автотест 30 мин)
3. **🤖 ИИ и строгие сервисы** (`AI_COMPAT` — отключает `FakeDNS` и запускает реальную проверку `AiCapabilityProbe` для Gemini/OpenAI/Anthropic)
4. **🔐 Постоянный внешний IP (Выходной VPS)** (`STATIC_EXIT_VPS` — подключает цепочку через выбранный личный VPS)
5. **⚡ Весь трафик через VPN** (`FULL_TUNNEL` — отключает `ruProtection`, оставляет `bypassLan = true`)
6. **Пошаговый мастер** из 4 простых вопросов без сетевого жаргона (`buildGuidedPlan`).

## 3. Подробные объяснения настроек (`SettingsHelpCatalog` и `HelpReadmeFragment`)
- Для каждой сложной настройки описаны **Как работает**, **Зачем нужно и когда менять** и **Рекомендация для РФ** в трёх локалях (`values/`, `values-ru/`, `values-zh-rCN/`).
- Просмотр доступен:
  - Через **Справочник по настройкам [?]** вверху экрана Настроек и в тулбаре;
  - По **долгому нажатию** (или удержанию `OK` на ТВ-пульте) на любой сложной настройке в списке (кроме `logLevel`, где долгое нажатие сохранено для настройки размера буфера логов);
  - На новой вкладке **Настройки [?]** внутри экрана **Справка и README** (`HelpReadmeFragment`).
