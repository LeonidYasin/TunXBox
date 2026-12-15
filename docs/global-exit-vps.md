# Глобальный выходной VPS (постоянный внешний IP)

[English README](../README.md) · [Русский README](../README.ru.md) · [简体中文 README](../README.zh-CN.md) · [Документация](README.md)

Функция **Выходной VPS (Global Exit VPS)** в TunXBox добавляет ваш собственный сервер последним выходным звеном (`detour`) поверх **любого** выбранного профиля или узла автопереключения. Целевые сайты, банковские/корпоративные сервисы, биржи и SSH-серверы всегда видят один и тот же постоянный внешний IP вашего VPS, тогда как прямой региональный маршрут **Защиты РФ** (`.ru`/`.рф`/`geoip:ru` и исключённые приложения) продолжает идти напрямую.

```text
[Приложение / Браузер]
   ├─► Защита РФ (банки, .ru, geoip:ru) ──► Прямой выход провайдера (ваш домашний/мобильный IP)
   └─► Внешний трафик ─► [Активный профиль подписки / Auto-Failover] ─► [Ваш Выходной VPS] ─► Интернет (постоянный IP VPS)
```

Реализация цепочки находится в [`ConfigBuilder.kt`](../app/src/main/java/io/nekohasekai/sagernet/fmt/ConfigBuilder.kt), UI-выбор и встроенная справка — в [`RuExitAndMonitorUiHelper.kt`](../app/src/main/java/io/nekohasekai/sagernet/ui/RuExitAndMonitorUiHelper.kt).

---

## Что установить на свой VPS

Для второго звена цепочки важны два требования: **поддержка TCP + UDP** (чтобы работали HTTP/3 QUIC, YouTube и DNS без лишних таймаутов) и **минимальный оверхед**, так как первый узел подписки уже шифрует трафик внутри туннеля.

### Быстрая установка в 1 команду (рекомендуемый способ)

На чистом Linux VPS (Ubuntu / Debian) с root-доступом выполните:

```bash
curl -fsSL https://raw.githubusercontent.com/LeonidYasin/TunXBox/master/scripts/install-exit-vps.sh | sudo bash
```

Скрипт [`scripts/install-exit-vps.sh`](../scripts/install-exit-vps.sh) сам:
- доустановит недостающие системные пакеты (`curl`, `tar`, `openssl`, `iproute2`/`ss`, `ca-certificates` и `qrencode` при наличии через `apt` / `dnf` / `yum` / `pacman` / `apk` / `zypper`),
- поставит официальный бинарник `sing-box` (если не установлен),
- проверит занятость порта по **TCP и UDP** (IPv4 + IPv6) и автоматически подберёт следующий свободный порт, если `8443` (или указанный `--port`) уже занят другим сервисом (для жёсткой фиксации порта есть `--strict-port`),
- сгенерирует криптостойкий ключ **Shadowsocks 2022** (`2022-blake3-aes-128-gcm`),
- создаст отдельный сервис `tunxbox-exit.service` (`/etc/tunxbox-exit/config.json`, без конфликта с существующим `/etc/sing-box`), при доступности включит BBR,
- откроет выбранный порт **TCP + UDP** в `ufw` / `firewalld` (правила также очищаются при `--uninstall`),
- сразу выведет готовую ссылку **`ss://...#TunXBox-Exit-VPS`** (с корректной обработкой IPv4 и `[IPv6]`) и QR-код.

Дополнительные опции установщика:

```bash
# Другой порт или свой домен/IP:
curl -fsSL https://raw.githubusercontent.com/LeonidYasin/TunXBox/master/scripts/install-exit-vps.sh | sudo bash -s -- --port 9443 --host vps.example.com

# Показать текущую ссылку ss://, сменить ключ или полностью удалить сервис:
sudo bash -c "$(curl -fsSL https://raw.githubusercontent.com/LeonidYasin/TunXBox/master/scripts/install-exit-vps.sh)" -- --show
sudo bash -c "$(curl -fsSL https://raw.githubusercontent.com/LeonidYasin/TunXBox/master/scripts/install-exit-vps.sh)" -- --rotate
sudo bash -c "$(curl -fsSL https://raw.githubusercontent.com/LeonidYasin/TunXBox/master/scripts/install-exit-vps.sh)" -- --uninstall
```

| Вариант на VPS | Плюсы | Минусы / ограничения | Рекомендация |
|---|---|---|---|
| **A. `sing-box` + Shadowsocks 2022** | Лёгкое AEAD-шифрование без двойного TLS, минимальная задержка, полный TCP + UDP | Нужен базовый SSH-доступ и редактирование JSON | **Рекомендуемый вариант** |
| **B. `3x-ui` / `Xray` (Shadowsocks 2022 или VLESS TCP+UDP)** | Удобная веб-панель и готовая выдача ссылки `ss://` / `vless://` | Для VLESS предпочтителен режим без тяжёлого двойного TLS поверх прокси | **Отлично, если уже стоит панель** |
| **C. Обычный `SSH`** | На VPS ничего не нужно устанавливать дополнительно | **Только TCP**: UDP / QUIC (HTTP/3) не проходит | Только как запасной вариант для TCP |
| Plain `SOCKS5` без шифрования | Нет | Слабая защита UDP, риск открытого релея при ошибке файрвола | **Не рекомендуется** |

---

## Вариант A (рекомендуемый): `sing-box` с Shadowsocks 2022

Подойдёт любой чистый Linux VPS (Ubuntu / Debian) с постоянным IPv4 и root-доступом по SSH.

### 1. Установите `sing-box`

На Debian/Ubuntu:

```bash
curl -fsSL https://sing-box.app/gpg.key | sudo tee /etc/apt/keyrings/sing-box.asc >/dev/null
# Либо установите актуальный .deb / бинарный релиз из официального репозитория SagerNet/sing-box
sudo apt-get update && sudo apt-get install -y sing-box
```

### 2. Сгенерируйте ключ и откройте порт TCP + UDP

```bash
openssl rand -base64 16
```

Откройте порт в файрволе для **TCP и UDP** (пример для порта `8443`):

```bash
sudo ufw allow 8443/tcp
sudo ufw allow 8443/udp
```

> Не забудьте также открыть `8443/tcp` и `8443/udp` в Security Group / Firewall панели вашего хостинг-провайдера.

### 3. Сохраните `/etc/sing-box/config.json`

Этот же шаблон доступен по кнопке **«Копировать JSON sing-box»** прямо внутри диалога *Выходной VPS* в приложении TunXBox:

```json
{
  "inbounds": [
    {
      "type": "shadowsocks",
      "tag": "ss-in",
      "listen": "::",
      "listen_port": 8443,
      "method": "2022-blake3-aes-128-gcm",
      "password": "ВСТАВЬТЕ_КЛЮЧ_ИЗ_OPENSSL_RAND_BASE64_16"
    }
  ],
  "outbounds": [
    {
      "type": "direct",
      "tag": "direct"
    }
  ]
}
```

Запустите сервис и проверьте статус:

```bash
sudo sing-box check -c /etc/sing-box/config.json
sudo systemctl enable --now sing-box
sudo systemctl restart sing-box
sudo systemctl status sing-box --no-pager
```

### 4. Сформируйте ссылку для TunXBox

В TunXBox добавьте профиль вручную (**Shadowsocks**, адрес вашего VPS, порт `8443`, метод `2022-blake3-aes-128-gcm`, пароль из шага 2) либо импортируйте URI:

```text
ss://2022-blake3-aes-128-gcm:<URL_ENCODED_KEY>@<VPS_IP>:8443#My-Exit-VPS
```

---

## Вариант B: панель `3x-ui` / `Xray`

Если на вашем VPS уже развёрнута панель `3x-ui`:

1. Создайте новый inbound с протоколом **Shadowsocks 2022** (`2022-blake3-aes-128-gcm`) или **VLESS** (`network = tcp`, без лишнего двойного TLS/Reality на внутреннем звене — т.к. внешний профиль подписки уже даёт шифрование, либо со стандартным TLS при необходимости).
2. Убедитесь, что порт открыт в файрволе **для TCP и UDP**.
3. Скопируйте клиентскую ссылку / QR из панели и импортируйте её в TunXBox как обычный профиль (рекомендуется поместить его в отдельную группу «Мои серверы», чтобы подписки не перезатёрли его при автообновлении).

---

## Как включить в TunXBox и проверить постоянный IP

1. Убедитесь, что сам профиль Выходного VPS работает при прямом подключении (быстрая проверка URL-теста).
2. Откройте настройки **Выходной VPS (постоянный IP)**:
   - **Android TV**: главный экран → плитка **Выходной VPS** → выберите профиль VPS.
   - **Смартфон**: **Настройки → Выходной VPS (постоянный IP) → Профиль выходного VPS** (либо долгое нажатие/меню на профиле → *Назначить как выходной VPS*).
   - **MCP / CLI**: `configure_ru_protection` (параметр `globalExitProxyEnabled=true`, `globalExitProxyId=<id>`).
3. Подключите любой профиль подписки (или дайте сработать автопереключению при сбое).
4. Откройте в браузере `2ip.io` или `ipinfo.io`:
   - Внешний IP должен совпадать с IP вашего VPS даже после переключения страны в подписке.
   - Российские сервисы (`.ru`, банки, Госуслуги) при активной **Защите РФ** продолжают открываться напрямую.

> [!TIP]
> Диагностику активных маршрутов, блокировок STUN/DoH и проверку утечек IP можно в любой момент выполнить через встроенный CLI (`ip_leak_check` / `diagnostics`) или LAN MCP (`:8766`), см. [remote-diagnostics-and-cli.md](remote-diagnostics-and-cli.md).
