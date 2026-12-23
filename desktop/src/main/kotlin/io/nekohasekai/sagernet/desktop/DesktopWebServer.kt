package io.nekohasekai.sagernet.desktop

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import fi.iki.elonen.NanoHTTPD
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Localhost-only HTTP + REST Web UI backend for TunXBox Desktop (W1-W3).
 * Features: Profiles & Subscriptions, RU Protection (.exe exclusions), Global Exit VPS + guide,
 * Wintun Service UAC installer, Process Telemetry Audit, Leak Audit, and About/README/Help System Menu.
 */
class DesktopWebServer(
    port: Int = 8768,
    private val controller: DesktopController,
    val sessionToken: String = UUID.randomUUID().toString(),
    private val onStateChanged: () -> Unit = {},
) : NanoHTTPD("127.0.0.1", port) {

    private val gson = GsonBuilder().create()

    override fun serve(session: IHTTPSession): Response {
        val uri = session.uri
        val method = session.method.name
        if (method == "GET" && uri == "/") {
            return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", renderIndexHtml(sessionToken))
        }
        if (uri.startsWith("/api/")) {
            val auth = session.headers["authorization"]?.removePrefix("Bearer ")?.trim()
            if (method != "GET" && auth != sessionToken) {
                return json(Response.Status.UNAUTHORIZED, JsonObject().apply { addProperty("error", "Invalid session token") })
            }
            return handleApi(method, uri, session)
        }
        return newFixedLengthResponse(Response.Status.NOT_FOUND, "text/plain", "Not Found")
    }

    private fun handleApi(method: String, uri: String, session: IHTTPSession): Response {
        return try {
            when {
                method == "GET" && uri == "/api/status" -> json(Response.Status.OK, statusJson())
                method == "POST" && uri == "/api/profiles/import" -> {
                    val body = readBody(session)
                    val raw = body.get("input")?.asString.orEmpty()
                    val added = controller.importProfiles(raw)
                    onStateChanged()
                    json(
                        if (added.isEmpty()) Response.Status.BAD_REQUEST else Response.Status.OK,
                        JsonObject().apply {
                            addProperty("imported", added.size)
                            add("status", statusJson())
                        },
                    )
                }
                method == "POST" && uri == "/api/subscriptions/add" -> {
                    val body = readBody(session)
                    val res = controller.addAndFetchSubscription(body.get("url")?.asString.orEmpty())
                    onStateChanged()
                    if (res.isSuccess) {
                        json(Response.Status.OK, JsonObject().apply {
                            addProperty("imported", res.getOrDefault(0))
                            add("status", statusJson())
                        })
                    } else {
                        json(Response.Status.BAD_REQUEST, JsonObject().apply {
                            addProperty("error", res.exceptionOrNull()?.message ?: "Subscription error")
                            add("status", statusJson())
                        })
                    }
                }
                method == "POST" && uri == "/api/subscriptions/update" -> {
                    val count = controller.updateAllSubscriptions()
                    onStateChanged()
                    json(Response.Status.OK, JsonObject().apply {
                        addProperty("updatedProfiles", count)
                        add("status", statusJson())
                    })
                }
                method == "POST" && uri == "/api/profiles/select" -> {
                    controller.selectProfile(readBody(session).get("id")?.asString.orEmpty())
                    onStateChanged()
                    json(Response.Status.OK, statusJson())
                }
                method == "POST" && uri == "/api/profiles/delete" -> {
                    controller.deleteProfile(readBody(session).get("id")?.asString.orEmpty())
                    onStateChanged()
                    json(Response.Status.OK, statusJson())
                }
                method == "POST" && uri == "/api/processes/exclude" -> {
                    controller.addExcludedProcess(readBody(session).get("process")?.asString.orEmpty())
                    onStateChanged()
                    json(Response.Status.OK, statusJson())
                }
                method == "POST" && uri == "/api/processes/include" -> {
                    controller.removeExcludedProcess(readBody(session).get("process")?.asString.orEmpty())
                    onStateChanged()
                    json(Response.Status.OK, statusJson())
                }
                method == "POST" && uri == "/api/settings" -> {
                    val body = readBody(session)
                    val mode = body.get("networkMode")?.asString?.let {
                        runCatching { WindowsNetworkMode.valueOf(it) }.getOrNull()
                    }
                    controller.updateSettings(
                        ruProtection = body.get("ruProtection")?.asBoolean,
                        networkMode = mode,
                        mixedPort = body.get("mixedPort")?.asInt,
                        exitVpsEnabled = body.get("exitVpsEnabled")?.asBoolean,
                        exitVpsProfileId = body.get("exitVpsProfileId")?.asString,
                        byeDpiEnabled = body.get("byeDpiEnabled")?.asBoolean,
                        byeDpiArgs = body.get("byeDpiArgs")?.asString,
                        language = body.get("language")?.asString,
                    )
                    onStateChanged()
                    json(Response.Status.OK, statusJson())
                }
                method == "POST" && uri == "/api/service/install" -> {
                    val (ok, msg) = controller.installWindowsService()
                    onStateChanged()
                    json(
                        if (ok) Response.Status.OK else Response.Status.BAD_REQUEST,
                        JsonObject().apply {
                            addProperty("message", msg)
                            add("status", statusJson())
                        },
                    )
                }
                method == "POST" && uri == "/api/audit/leak" -> {
                    val audit = controller.runLeakAudit()
                    json(Response.Status.OK, JsonObject().apply {
                        addProperty("tunnelExitIp", audit.tunnelExitIp)
                        addProperty("directRuOk", audit.directRuOk)
                        addProperty("directRuDetails", audit.directRuDetails)
                    })
                }
                method == "POST" && uri == "/api/connect" -> {
                    val res = controller.connect()
                    onStateChanged()
                    if (res.isSuccess) {
                        json(Response.Status.OK, statusJson())
                    } else {
                        json(
                            Response.Status.BAD_REQUEST,
                            JsonObject().apply {
                                addProperty("error", res.exceptionOrNull()?.message ?: "Connect failed")
                                add("status", statusJson())
                            },
                        )
                    }
                }
                method == "POST" && uri == "/api/disconnect" -> {
                    controller.disconnect()
                    onStateChanged()
                    json(Response.Status.OK, statusJson())
                }
                else -> json(Response.Status.NOT_FOUND, JsonObject().apply { addProperty("error", "Unknown endpoint") })
            }
        } catch (t: Throwable) {
            json(Response.Status.INTERNAL_ERROR, JsonObject().apply { addProperty("error", t.message ?: t.javaClass.simpleName) })
        }
    }

    private fun statusJson(): JsonObject {
        val s = controller.state()
        val svc = controller.windowsServiceStatus()
        return JsonObject().apply {
            addProperty("running", controller.isRunning())
            addProperty("byeDpiRunning", controller.isByeDpiRunning())
            addProperty("byeDpiAvailable", WindowsCoreProcess().isByeDpiAvailable())
            addProperty("systemProxyActive", controller.isSystemProxyActive())
            addProperty("serviceInstalled", svc.installed)
            addProperty("serviceRunning", svc.running)
            addProperty("daemonReachable", svc.daemonReachable)
            addProperty("lastError", controller.lastError)
            addProperty("corePath", WindowsCoreProcess.resolveBundledExecutable(WindowsCoreProcess.defaultExecutableName()))
            addProperty("selectedProfileId", s.selectedProfileId)
            addProperty("exitVpsEnabled", s.exitVpsEnabled)
            addProperty("exitVpsProfileId", s.exitVpsProfileId)
            addProperty("ruProtection", s.ruProtection)
            addProperty("networkMode", s.networkMode.name)
            addProperty("mixedPort", s.mixedPort)
            addProperty("byeDpiEnabled", s.byeDpiEnabled)
            addProperty("byeDpiArgs", s.byeDpiArgs)
            addProperty("language", s.language)
            add("excludedProcesses", gson.toJsonTree(s.excludedProcesses))
            add("profiles", gson.toJsonTree(s.profiles))
            add("subscriptions", gson.toJsonTree(s.subscriptions))
            add("telemetry", controller.telemetrySummary())
            add("logs", JsonArray().apply { controller.logs().forEach { add(it) } })
        }
    }

    private fun readBody(session: IHTTPSession): JsonObject {
        val len = session.headers["content-length"]?.toIntOrNull() ?: 0
        if (len <= 0 || len > 1_048_576) return JsonObject()
        val buf = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = session.inputStream.read(buf, read, len - read)
            if (n <= 0) break
            read += n
        }
        val text = String(buf, 0, read, StandardCharsets.UTF_8)
        return runCatching { JsonParser.parseString(text).asJsonObject }.getOrDefault(JsonObject())
    }

    private fun json(status: Response.Status, obj: JsonObject): Response =
        newFixedLengthResponse(status, "application/json; charset=utf-8", obj.toString())

    companion object {
        private val SAMPLE_VPS_JSON = """
{
  "inbounds": [
    {
      "type": "shadowsocks",
      "tag": "ss-in",
      "listen": "::",
      "listen_port": 8443,
      "method": "2022-blake3-aes-128-gcm",
      "password": "CHANGE_TO_OPENSSL_RAND_BASE64_16"
    }
  ],
  "outbounds": [
    { "type": "direct", "tag": "direct" }
  ]
}
        """.trimIndent()

        fun renderIndexHtml(token: String): String = """
<!doctype html>
<html lang="ru">
<head>
  <meta charset="utf-8" />
  <meta name="viewport" content="width=device-width,initial-scale=1" />
  <title>TunXBox Desktop (Windows)</title>
  <style>
    :root { --bg:#0b1220; --card:#131c2e; --muted:#94a3b8; --text:#e2e8f0; --accent:#38bdf8; --ok:#22c55e; --bad:#ef4444; --border:#1e293b; }
    * { box-sizing:border-box; }
    body { margin:0; font-family:Segoe UI,system-ui,sans-serif; background:var(--bg); color:var(--text); }
    .wrap { max-width:1040px; margin:0 auto; padding:18px; }
    .top { display:flex; align-items:center; justify-content:space-between; gap:12px; flex-wrap:wrap; margin-bottom:14px; }
    .tabs { display:flex; gap:8px; flex-wrap:wrap; margin-bottom:14px; border-bottom:1px solid var(--border); padding-bottom:10px; }
    .tab { background:#1e293b; color:var(--text); border:0; border-radius:8px; padding:7px 14px; font-weight:600; cursor:pointer; }
    .tab.active { background:var(--accent); color:#082f49; }
    .badge { padding:5px 12px; border-radius:999px; font-size:12px; font-weight:600; background:#1e293b; }
    .badge.on { background:rgba(34,197,94,.18); color:#86efac; border:1px solid rgba(34,197,94,.4); }
    .grid { display:grid; grid-template-columns:1fr 1fr; gap:14px; }
    @media (max-width:780px){ .grid { grid-template-columns:1fr; } }
    .card { background:var(--card); border:1px solid var(--border); border-radius:14px; padding:16px; }
    h2 { margin:0 0 10px; font-size:16px; }
    textarea,input,select { width:100%; background:#0f172a; color:var(--text); border:1px solid #334155; border-radius:8px; padding:8px 10px; font-size:13px; }
    button { background:var(--accent); color:#082f49; border:0; border-radius:8px; padding:7px 13px; font-weight:600; cursor:pointer; }
    button.sec { background:#1e293b; color:var(--text); }
    button.danger { background:#7f1d1d; color:#fecaca; }
    .row { display:flex; gap:8px; align-items:center; margin-top:10px; flex-wrap:wrap; }
    .profile { display:flex; justify-content:space-between; align-items:center; gap:8px; padding:8px 10px; border:1px solid var(--border); border-radius:10px; margin-top:8px; }
    .profile.active { border-color:var(--accent); background:rgba(56,189,248,.08); }
    .chip { display:inline-flex; align-items:center; gap:6px; background:#0f172a; border:1px solid #334155; border-radius:999px; padding:3px 10px; font-size:12px; margin:3px; }
    pre { background:#060a14; padding:10px; border-radius:8px; max-height:240px; overflow:auto; font-size:12px; color:#cbd5e1; white-space:pre-wrap; }
    .muted { color:var(--muted); font-size:12px; }
    .hidden { display:none !important; }
    table { width:100%; border-collapse:collapse; font-size:12px; }
    th,td { text-align:left; padding:6px 8px; border-bottom:1px solid var(--border); }
  </style>
</head>
<body>
  <div class="wrap">
    <div class="top">
      <div>
        <strong style="font-size:20px;">TunXBox Desktop</strong>
        <span class="muted" id="subTitle"> · Windows (sing-box + Wintun + System Proxy)</span>
      </div>
      <div class="row" style="margin-top:0;">
        <select id="langSelect" style="width:auto;" onchange="changeLang()">
          <option value="ru">Русский</option>
          <option value="en">English</option>
          <option value="zh">简体中文</option>
        </select>
        <span id="connBadge" class="badge">Disconnected</span>
        <button id="btnToggle" onclick="toggleConn()">Connect</button>
      </div>
    </div>

    <div class="tabs">
      <button class="tab active" onclick="showTab('profiles', this)" id="tabProfiles">Профили и Подписки</button>
      <button class="tab" onclick="showTab('routing', this)" id="tabRouting">Защита РФ, Exit VPS и Wintun</button>
      <button class="tab" onclick="showTab('monitor', this)" id="tabMonitor">Монитор (.exe) и Утечки IP</button>
      <button class="tab" onclick="showTab('system', this)" id="tabSystem">Меню: О программе / README / Справка</button>
    </div>

    <div id="errBox" class="card" style="display:none;border-color:var(--bad);margin-bottom:14px;color:#fca5a5;"></div>

    <section id="sec-profiles">
      <div class="grid">
        <div class="card">
          <h2 id="hImport">Импорт ссылок или JSON</h2>
          <textarea id="importBox" rows="3" placeholder="ss://, vless://, trojan://, hy2://, tuic://, ssh://, socks:// или JSON sing-box"></textarea>
          <div class="row">
            <button onclick="importProfiles()" id="btnImport">Импортировать</button>
          </div>
          <h2 style="margin-top:16px;" id="hSubs">Подписка по URL</h2>
          <div class="row" style="margin-top:4px;">
            <input id="subUrlBox" placeholder="https://..." style="flex:1;" />
            <button onclick="addSub()" id="btnAddSub">Добавить</button>
            <button class="sec" onclick="updateSubs()" id="btnUpdSubs">Обновить все</button>
          </div>
          <div id="subsList" style="margin-top:8px;"></div>
        </div>
        <div class="card">
          <h2 id="hProfiles">Профили</h2>
          <div id="profilesList"></div>
        </div>
      </div>
    </section>

    <section id="sec-routing" class="hidden">
      <div class="grid">
        <div class="card">
          <h2>Режим Windows и Служба Wintun</h2>
          <label class="muted">Режим перехвата</label>
          <select id="networkMode" onchange="saveSettings()">
            <option value="SYSTEM_PROXY">System Proxy (без прав администратора)</option>
            <option value="WINTUN">Wintun TUN (все .exe и UDP/QUIC через драйвер)</option>
          </select>
          <div class="row">
            <span class="muted" id="svcStatusText">Служба TunXBoxService: проверка...</span>
            <button class="sec" onclick="installService()">Установить службу Wintun (UAC)</button>
          </div>
          <div class="row">
            <label><input type="checkbox" id="ruProtection" onchange="saveSettings()" style="width:auto;" /> Защита РФ (.ru напрямую, блок IPv6 и STUN)</label>
          </div>
          <div class="row">
            <label><input type="checkbox" id="byeDpiEnabled" onchange="saveSettings()" style="width:auto;" /> ByeDPI (ciadpi.exe TCP detour)</label>
          </div>
          <input id="byeDpiArgs" placeholder="-Ku -a1 -An -o1 -s5 -r1+s -d1" onchange="saveSettings()" style="margin-top:6px;" />
          <h2 style="margin-top:16px;">Исключения процессов (.exe) — напрямую</h2>
          <div class="row" style="margin-top:4px;">
            <input id="addProcBox" placeholder="например, sberbank.exe или путь к .exe" style="flex:1;" />
            <button class="sec" onclick="addExcludedProc()">Добавить</button>
          </div>
          <div id="procChips" style="margin-top:8px;"></div>
        </div>

        <div class="card">
          <h2>Глобальный Выходной VPS (постоянный IP)</h2>
          <div class="row" style="margin-top:4px;">
            <label><input type="checkbox" id="exitVpsEnabled" onchange="saveSettings()" style="width:auto;" /> Включить Выходной VPS поверх выбранного профиля</label>
          </div>
          <select id="exitVpsSelect" onchange="saveSettings()" style="margin-top:8px;"></select>
          <h2 style="margin-top:16px;">Инструкция: что установить на VPS</h2>
          <pre id="vpsGuideBox">1. Установка на Ubuntu/Debian VPS в 1 команду (sing-box + Shadowsocks 2022, сразу выдаёт ссылку ss://):
curl -fsSL https://raw.githubusercontent.com/LeonidYasin/TunXBox/master/scripts/install-exit-vps.sh | sudo bash
2. Либо вручную: sing-box Shadowsocks 2022 (2022-blake3-aes-128-gcm) или панель 3x-ui (открыть TCP+UDP порт).
3. Импортируйте выданную ss:// или vless:// в TunXBox и выберите этот профиль выше.
4. Схема цепочки: ПК -&gt; [ByeDPI] -&gt; Узел подписки -&gt; Ваш Exit VPS -&gt; Сайты (постоянный IP).</pre>
          <button class="sec" onclick="copyVpsCmd()">Копировать команду установки VPS</button>
          <button class="sec" onclick="copyVpsJson()" style="margin-left:8px;">Копировать JSON sing-box для VPS</button>
        </div>
      </div>
    </section>

    <section id="sec-monitor" class="hidden">
      <div class="grid">
        <div class="card">
          <h2>Проверка утечек IP и доступности РФ</h2>
          <button onclick="runLeakAudit()">Запустить проверку IP и .ru</button>
          <pre id="leakBox" style="margin-top:10px;">Нажмите «Запустить проверку» после подключения VPN.</pre>
          <h2 style="margin-top:14px;">Журнал ядра</h2>
          <pre id="logsBox">(пусто)</pre>
        </div>
        <div class="card">
          <h2>Монитор процессов (.exe) и соединений</h2>
          <p class="muted">Реальный учёт процессов из sing-box find_process (на Windows работает в режиме Wintun TUN; в System Proxy отображаются входящие соединения).</p>
          <table>
            <thead><tr><th>Процесс</th><th>Всего</th><th>VPN / Прямо / Блок</th><th>Действие</th></tr></thead>
            <tbody id="procTable"></tbody>
          </table>
        </div>
      </div>
    </section>

    <section id="sec-system" class="hidden">
      <div class="grid">
        <div class="card">
          <h2>О программе TunXBox Desktop</h2>
          <pre id="aboutBox"></pre>
        </div>
        <div class="card">
          <h2>Справка и README (docs/windows-port.md)</h2>
          <pre>TunXBox Desktop — открытый Windows-клиент на базе общего ядра libcore (sing-box + Wintun + ByeDPI).
TunXBox не продаёт VPN-подписки и не распространяет сторонние серверы.

Режимы:
• System Proxy: работает сразу без прав администратора (через WinINet HKCU), автоматически восстанавливает исходные настройки реестра при выходе.
• Wintun TUN: перехватывает весь TCP/UDP/QUIC-трафик Windows (включая игры, мессенджеры и браузеры) и позволяет исключать конкретные .exe. Для установки службы Wintun нажмите «Установить службу Wintun (UAC)».

Документация в репозитории:
• docs/windows-port.md — архитектура порта на Windows
• docs/global-exit-vps.md — настройка своего Выходного VPS
• README.md / README.ru.md / README.zh-CN.md — лицензия GNU GPL v3+</pre>
        </div>
      </div>
    </section>
  </div>
<script>
const TOKEN = ${GsonBuilder().create().toJson(token)};
const VPS_JSON = ${GsonBuilder().create().toJson(SAMPLE_VPS_JSON)};
let state = {};
const I18N = {
  ru: { connect:'Подключить', disconnect:'Отключить', disc:'Отключено', conn:'Подключено' },
  en: { connect:'Connect', disconnect:'Disconnect', disc:'Disconnected', conn:'Connected' },
  zh: { connect:'连接', disconnect:'断开', disc:'未连接', conn:'已连接' },
};
function showTab(name, btn){
  ['profiles','routing','monitor','system'].forEach(t => document.getElementById('sec-'+t).classList.toggle('hidden', t!==name));
  document.querySelectorAll('.tab').forEach(b => b.classList.remove('active'));
  btn.classList.add('active');
}
async function api(path, body) {
  const opts = body !== undefined ? { method:'POST', headers:{'Content-Type':'application/json','Authorization':'Bearer '+TOKEN}, body:JSON.stringify(body) } : {};
  const r = await fetch(path, opts);
  const data = await r.json();
  if (!r.ok) showErr(data.error || 'Error'); else showErr('');
  if (data.status || path === '/api/status') { state = data.status || data; render(); }
  return data;
}
function showErr(msg){ const b=document.getElementById('errBox'); b.style.display=msg?'block':'none'; b.textContent=msg; }
async function refresh(){ await api('/api/status'); }
async function importProfiles(){
  const input = document.getElementById('importBox').value;
  if (!input.trim()) return;
  await api('/api/profiles/import', { input });
  document.getElementById('importBox').value = '';
}
async function addSub(){
  const url = document.getElementById('subUrlBox').value;
  if (!url.trim()) return;
  await api('/api/subscriptions/add', { url });
  document.getElementById('subUrlBox').value = '';
}
async function updateSubs(){ await api('/api/subscriptions/update', {}); }
async function toggleConn(){ await api(state.running ? '/api/disconnect' : '/api/connect', {}); }
async function selectProfile(id){ await api('/api/profiles/select', { id }); }
async function deleteProfile(id){ await api('/api/profiles/delete', { id }); }
async function addExcludedProc(){
  const p = document.getElementById('addProcBox').value;
  if (!p.trim()) return;
  await api('/api/processes/exclude', { process: p });
  document.getElementById('addProcBox').value = '';
}
async function removeProc(p){ await api('/api/processes/include', { process: p }); }
async function excludeFromTable(p){ await api('/api/processes/exclude', { process: p }); }
async function installService(){
  const res = await api('/api/service/install', {});
  if (res.message) alert(res.message);
}
async function runLeakAudit(){
  document.getElementById('leakBox').textContent = 'Проверка...';
  const res = await api('/api/audit/leak', {});
  document.getElementById('leakBox').textContent =
    'Tunnel Exit IP: ' + (res.tunnelExitIp || 'VPN выкл / недоступен') + '\n' +
    'Direct RU (yandex.ru): ' + (res.directRuOk ? 'OK ' : 'FAIL ') + (res.directRuDetails || '');
}
function copyVpsCmd(){
  navigator.clipboard.writeText('curl -fsSL https://raw.githubusercontent.com/LeonidYasin/TunXBox/master/scripts/install-exit-vps.sh | sudo bash')
    .then(() => alert('Команда установки VPS скопирована'));
}
function copyVpsJson(){
  navigator.clipboard.writeText(VPS_JSON).then(() => alert('sing-box JSON скопирован'));
}
async function changeLang(){ await saveSettings(); }
async function saveSettings(){
  await api('/api/settings', {
    networkMode: document.getElementById('networkMode').value,
    ruProtection: document.getElementById('ruProtection').checked,
    exitVpsEnabled: document.getElementById('exitVpsEnabled').checked,
    exitVpsProfileId: document.getElementById('exitVpsSelect').value || null,
    byeDpiEnabled: document.getElementById('byeDpiEnabled').checked,
    byeDpiArgs: document.getElementById('byeDpiArgs').value,
    language: document.getElementById('langSelect').value,
  });
}
function render(){
  const lang = I18N[state.language || 'ru'] || I18N.ru;
  document.getElementById('langSelect').value = state.language || 'ru';
  const badge = document.getElementById('connBadge');
  badge.textContent = state.running ? (lang.conn + ' · ' + state.networkMode + (state.systemProxyActive?' (WinINet)':'')) : lang.disc;
  badge.className = 'badge' + (state.running ? ' on' : '');
  document.getElementById('btnToggle').textContent = state.running ? lang.disconnect : lang.connect;
  document.getElementById('networkMode').value = state.networkMode || 'SYSTEM_PROXY';
  document.getElementById('ruProtection').checked = !!state.ruProtection;
  document.getElementById('exitVpsEnabled').checked = !!state.exitVpsEnabled;
  document.getElementById('byeDpiEnabled').checked = !!state.byeDpiEnabled;
  if (document.activeElement !== document.getElementById('byeDpiArgs')) {
    document.getElementById('byeDpiArgs').value = state.byeDpiArgs || '';
  }
  document.getElementById('svcStatusText').textContent =
    'TunXBoxService: ' + (state.serviceInstalled ? (state.serviceRunning ? 'Установлена и запущена' : 'Установлена (остановлена)') : 'Не установлена') +
    ' · ciadpi.exe: ' + (state.byeDpiAvailable ? 'OK' : 'не найден');

  const subsDiv = document.getElementById('subsList');
  subsDiv.innerHTML = '';
  (state.subscriptions || []).forEach(s => {
    subsDiv.innerHTML += '<div class="muted">• <b>'+esc(s.name)+'</b> — '+esc(s.url)+(s.lastError?' ('+esc(s.lastError)+')':'')+'</div>';
  });

  const list = document.getElementById('profilesList');
  list.innerHTML = '';
  const sel = document.getElementById('exitVpsSelect');
  sel.innerHTML = '<option value="">-- не выбран --</option>';
  (state.profiles || []).forEach(p => {
    const div = document.createElement('div');
    div.className = 'profile' + (p.id === state.selectedProfileId ? ' active' : '');
    div.innerHTML = '<div><b>'+esc(p.name)+'</b><div class="muted">['+esc(p.group)+'] '+esc(p.type)+' · '+esc(p.server)+':'+p.serverPort+'</div></div>'
      + '<div class="row" style="margin:0;"><button class="sec" onclick="selectProfile(\''+p.id+'\')">Выбрать</button>'
      + '<button class="danger" onclick="deleteProfile(\''+p.id+'\')">Удалить</button></div>';
    list.appendChild(div);
    const opt = document.createElement('option');
    opt.value = p.id; opt.textContent = p.name + ' (' + p.server + ':' + p.serverPort + ')';
    if (p.id === state.exitVpsProfileId) opt.selected = true;
    sel.appendChild(opt);
  });

  const chips = document.getElementById('procChips');
  chips.innerHTML = '';
  (state.excludedProcesses || []).forEach(p => {
    chips.innerHTML += '<span class="chip">'+esc(p)+' <a href="#" onclick="removeProc(\''+esc(p)+'\');return false;" style="color:#f87171;">×</a></span>';
  });

  const tbody = document.getElementById('procTable');
  tbody.innerHTML = '';
  ((state.telemetry && state.telemetry.processes) || []).forEach(pr => {
    tbody.innerHTML += '<tr><td><b>'+esc(pr.process)+'</b><div class="muted">'+esc(pr.sampleHosts)+'</div></td>'
      + '<td>'+pr.total+'</td><td>'+pr.proxy+' / '+pr.direct+' / '+pr.blocked+'</td>'
      + '<td><button class="sec" onclick="excludeFromTable(\''+esc(pr.process)+'\')">Исключить</button></td></tr>';
  });

  document.getElementById('logsBox').textContent = (state.logs || []).join('\n') || '(пусто)';
  document.getElementById('aboutBox').textContent =
    'Application: TunXBox Desktop (Windows x64)\n' +
    'Version: 1.7.1-desktop (W1-W4)\n' +
    'Core binary: ' + (state.corePath || 'tunxbox-core.exe') + '\n' +
    'ByeDPI (ciadpi.exe): ' + (state.byeDpiAvailable ? 'bundled' : 'missing') + '\n' +
    'Profiles loaded: ' + (state.profiles ? state.profiles.length : 0) + '\n' +
    'License: GNU GPL v3+ (LeonidYasin/TunXBox)';
}
function esc(s){ return String(s||'').replace(/[&<>"]/g, c => ({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c])); }
refresh();
setInterval(refresh, 3000);
</script>
</body>
</html>
        """.trimIndent()
    }
}
