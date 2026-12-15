package io.nekohasekai.sagernet.desktop

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import fi.iki.elonen.NanoHTTPD
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Localhost-only HTTP + REST Web UI backend for TunXBox Desktop (W1 MVP).
 * Requires a session Bearer token on all state-mutating endpoints.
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
                method == "POST" && uri == "/api/profiles/select" -> {
                    val body = readBody(session)
                    controller.selectProfile(body.get("id")?.asString.orEmpty())
                    onStateChanged()
                    json(Response.Status.OK, statusJson())
                }
                method == "POST" && uri == "/api/profiles/delete" -> {
                    val body = readBody(session)
                    controller.deleteProfile(body.get("id")?.asString.orEmpty())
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
                        language = body.get("language")?.asString,
                    )
                    onStateChanged()
                    json(Response.Status.OK, statusJson())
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
        return JsonObject().apply {
            addProperty("running", controller.isRunning())
            addProperty("byeDpiRunning", controller.isByeDpiRunning())
            addProperty("systemProxyActive", controller.isSystemProxyActive())
            addProperty("lastError", controller.lastError)
            addProperty("corePath", WindowsCoreProcess.resolveBundledExecutable(WindowsCoreProcess.defaultExecutableName()))
            addProperty("selectedProfileId", s.selectedProfileId)
            addProperty("exitVpsEnabled", s.exitVpsEnabled)
            addProperty("exitVpsProfileId", s.exitVpsProfileId)
            addProperty("ruProtection", s.ruProtection)
            addProperty("networkMode", s.networkMode.name)
            addProperty("mixedPort", s.mixedPort)
            addProperty("byeDpiEnabled", s.byeDpiEnabled)
            addProperty("language", s.language)
            add("profiles", gson.toJsonTree(s.profiles))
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
    .wrap { max-width:980px; margin:0 auto; padding:20px; }
    .top { display:flex; align-items:center; justify-content:space-between; gap:12px; flex-wrap:wrap; margin-bottom:18px; }
    .badge { padding:5px 12px; border-radius:999px; font-size:13px; font-weight:600; background:#1e293b; }
    .badge.on { background:rgba(34,197,94,.18); color:#86efac; border:1px solid rgba(34,197,94,.4); }
    .grid { display:grid; grid-template-columns:1fr 1fr; gap:14px; }
    @media (max-width:760px){ .grid { grid-template-columns:1fr; } }
    .card { background:var(--card); border:1px solid var(--border); border-radius:14px; padding:16px; }
    h2 { margin:0 0 10px; font-size:16px; }
    textarea,input,select { width:100%; background:#0f172a; color:var(--text); border:1px solid #334155; border-radius:8px; padding:9px 10px; font-size:13px; }
    button { background:var(--accent); color:#082f49; border:0; border-radius:8px; padding:8px 14px; font-weight:600; cursor:pointer; }
    button.sec { background:#1e293b; color:var(--text); }
    button.danger { background:#7f1d1d; color:#fecaca; }
    .row { display:flex; gap:8px; align-items:center; margin-top:10px; flex-wrap:wrap; }
    .profile { display:flex; justify-content:space-between; align-items:center; gap:8px; padding:8px 10px; border:1px solid var(--border); border-radius:10px; margin-top:8px; }
    .profile.active { border-color:var(--accent); background:rgba(56,189,248,.08); }
    pre { background:#060a14; padding:10px; border-radius:8px; max-height:220px; overflow:auto; font-size:12px; color:#cbd5e1; white-space:pre-wrap; }
    .muted { color:var(--muted); font-size:12px; }
  </style>
</head>
<body>
  <div class="wrap">
    <div class="top">
      <div>
        <strong style="font-size:20px;">TunXBox Desktop</strong>
        <span class="muted">· Windows MVP (W1)</span>
      </div>
      <div class="row" style="margin-top:0;">
        <span id="connBadge" class="badge">Disconnected</span>
        <button id="btnToggle" onclick="toggleConn()">Connect</button>
      </div>
    </div>

    <div id="errBox" class="card" style="display:none;border-color:var(--bad);margin-bottom:14px;color:#fca5a5;"></div>

    <div class="grid">
      <div class="card">
        <h2>Профили и импорт</h2>
        <textarea id="importBox" rows="3" placeholder="Вставьте ss://, vless://, trojan://, socks:// или JSON outbound"></textarea>
        <div class="row">
          <button onclick="importProfiles()">Импортировать</button>
        </div>
        <div id="profilesList" style="margin-top:12px;"></div>
      </div>

      <div class="card">
        <h2>Режим Windows, Защита РФ и Выходной VPS</h2>
        <label class="muted">Режим сети</label>
        <select id="networkMode" onchange="saveSettings()">
          <option value="SYSTEM_PROXY">System Proxy (без прав администратора)</option>
          <option value="WINTUN">Wintun TUN (для .exe — этап W2 / от админа)</option>
        </select>
        <div class="row">
          <label><input type="checkbox" id="ruProtection" onchange="saveSettings()" style="width:auto;" /> Защита РФ (.ru напрямую, блок IPv6 и STUN)</label>
        </div>
        <div class="row">
          <label><input type="checkbox" id="exitVpsEnabled" onchange="saveSettings()" style="width:auto;" /> Выходной VPS (постоянный IP)</label>
        </div>
        <select id="exitVpsSelect" onchange="saveSettings()" style="margin-top:6px;"></select>
        <div class="row">
          <label><input type="checkbox" id="byeDpiEnabled" onchange="saveSettings()" style="width:auto;" /> ByeDPI (ciadpi.exe)</label>
        </div>
        <p class="muted" style="margin-top:12px;">
          На VPS лучше поставить <b>sing-box</b> (Shadowsocks 2022) или <b>3x-ui</b> (TCP+UDP).
          Открытый порт 8443/tcp+udp и шаблон JSON см. в <code>docs/global-exit-vps.md</code>.
        </p>
      </div>
    </div>

    <div class="card" style="margin-top:14px;">
      <h2>Журнал tunxbox-core</h2>
      <pre id="logsBox">(пусто)</pre>
    </div>
  </div>
<script>
const TOKEN = ${GsonBuilder().create().toJson(token)};
let state = {};
async function api(path, body) {
  const opts = body ? { method:'POST', headers:{'Content-Type':'application/json','Authorization':'Bearer '+TOKEN}, body:JSON.stringify(body) } : {};
  const r = await fetch(path, opts);
  const data = await r.json();
  if (!r.ok) showErr(data.error || 'Error'); else showErr('');
  state = data.status || data;
  render();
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
async function toggleConn(){ await api(state.running ? '/api/disconnect' : '/api/connect', {}); }
async function selectProfile(id){ await api('/api/profiles/select', { id }); }
async function deleteProfile(id){ await api('/api/profiles/delete', { id }); }
async function saveSettings(){
  await api('/api/settings', {
    networkMode: document.getElementById('networkMode').value,
    ruProtection: document.getElementById('ruProtection').checked,
    exitVpsEnabled: document.getElementById('exitVpsEnabled').checked,
    exitVpsProfileId: document.getElementById('exitVpsSelect').value || null,
    byeDpiEnabled: document.getElementById('byeDpiEnabled').checked,
  });
}
function render(){
  const badge = document.getElementById('connBadge');
  badge.textContent = state.running ? ('Connected · ' + state.networkMode + (state.systemProxyActive?' (WinINet)':'')) : 'Disconnected';
  badge.className = 'badge' + (state.running ? ' on' : '');
  document.getElementById('btnToggle').textContent = state.running ? 'Disconnect' : 'Connect';
  document.getElementById('networkMode').value = state.networkMode || 'SYSTEM_PROXY';
  document.getElementById('ruProtection').checked = !!state.ruProtection;
  document.getElementById('exitVpsEnabled').checked = !!state.exitVpsEnabled;
  document.getElementById('byeDpiEnabled').checked = !!state.byeDpiEnabled;

  const list = document.getElementById('profilesList');
  list.innerHTML = '';
  const sel = document.getElementById('exitVpsSelect');
  sel.innerHTML = '<option value="">-- не выбран --</option>';
  (state.profiles || []).forEach(p => {
    const div = document.createElement('div');
    div.className = 'profile' + (p.id === state.selectedProfileId ? ' active' : '');
    div.innerHTML = '<div><b>'+esc(p.name)+'</b><div class="muted">'+esc(p.type)+' · '+esc(p.server)+':'+p.serverPort+'</div></div>'
      + '<div class="row" style="margin:0;"><button class="sec" onclick="selectProfile(\''+p.id+'\')">Выбрать</button>'
      + '<button class="danger" onclick="deleteProfile(\''+p.id+'\')">Удалить</button></div>';
    list.appendChild(div);
    const opt = document.createElement('option');
    opt.value = p.id; opt.textContent = p.name + ' (' + p.server + ':' + p.serverPort + ')';
    if (p.id === state.exitVpsProfileId) opt.selected = true;
    sel.appendChild(opt);
  });
  document.getElementById('logsBox').textContent = (state.logs || []).join('\n') || '(пусто)';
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
