package com.example.meshchat

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Local-only Wi-Fi hotspot + captive-portal HTTP chat server for no-app joiners (e.g. iPhone Safari).
 * Joiners lose internet while connected to the hotspot; messages bridge into Nearby/Public mesh.
 */
object WifiGateway {
    data class State(
        val active: Boolean,
        val starting: Boolean,
        val ssid: String,
        val passphrase: String,
        val url: String,
        val clients: Int,
        val error: String = "",
    )

    @Volatile var state = State(false, false, "", "", "", 0)
        private set

    private var reservation: WifiManager.LocalOnlyHotspotReservation? = null
    private var server: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val pool = Executors.newCachedThreadPool()
    private val seenClients = ConcurrentHashMap<String, Long>()
    private var onChange: (() -> Unit)? = null

    fun requiredPermission(): String =
        if (Build.VERSION.SDK_INT >= 33) Manifest.permission.NEARBY_WIFI_DEVICES
        else Manifest.permission.ACCESS_FINE_LOCATION

    fun hasPermission(ctx: Context): Boolean =
        ctx.checkSelfPermission(requiredPermission()) == PackageManager.PERMISSION_GRANTED

    fun start(ctx: Context, listener: (() -> Unit)? = null) {
        if (listener != null) onChange = listener
        if (state.active || state.starting) return
        if (!hasPermission(ctx)) {
            state = State(false, false, "", "", "", 0, "Wi-Fi permission required")
            notifyChange()
            return
        }
        val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        if (wm == null) {
            state = State(false, false, "", "", "", 0, "Wi-Fi unavailable")
            notifyChange()
            return
        }

        state = State(false, true, "", "", "", 0)
        notifyChange()

        try {
            wm.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(res: WifiManager.LocalOnlyHotspotReservation) {
                        reservation = res
                        @Suppress("DEPRECATION")
                        val ssid = if (Build.VERSION.SDK_INT >= 33) {
                            res.softApConfiguration.wifiSsid?.toString()?.trim('"') ?: "Halo-Mesh"
                        } else {
                            res.wifiConfiguration?.SSID ?: "Halo-Mesh"
                        }
                        @Suppress("DEPRECATION")
                        val pass = if (Build.VERSION.SDK_INT >= 33) {
                            res.softApConfiguration.passphrase ?: ""
                        } else {
                            res.wifiConfiguration?.preSharedKey ?: ""
                        }
                        val port = startHttpServer()
                        if (port <= 0) {
                            stop()
                            state = State(false, false, "", "", "", 0, "Could not bind local web server")
                            notifyChange()
                            return
                        }
                        val ip = localHotspotIp()
                        val url = "http://$ip:$port"
                        state = State(true, false, ssid, pass, url, 0)
                        MeshRuntime.logTransport("${TransportMode.GATEWAY_WEB.label}: started $ssid at $url")
                        notifyChange()
                    }

                    override fun onStopped() {
                        stopServerOnly()
                        reservation = null
                        state = State(false, false, "", "", "", 0)
                        notifyChange()
                    }

                    override fun onFailed(reason: Int) {
                        stopServerOnly()
                        reservation = null
                        state = State(false, false, "", "", "", 0, "Hotspot failed (code $reason)")
                        MeshRuntime.logTransport("${TransportMode.GATEWAY_WEB.label}: hotspot failed ($reason)")
                        notifyChange()
                    }
                },
                Handler(Looper.getMainLooper()),
            )
        } catch (t: Throwable) {
            state = State(false, false, "", "", "", 0, t.message ?: t.javaClass.simpleName)
            notifyChange()
        }
    }

    fun stop() {
        try {
            reservation?.close()
        } catch (_: Throwable) {
        }
        reservation = null
        stopServerOnly()
        seenClients.clear()
        state = State(false, false, "", "", "", 0)
        MeshRuntime.logTransport("${TransportMode.GATEWAY_WEB.label}: stopped")
        notifyChange()
    }

    private fun stopServerOnly() {
        try {
            server?.close()
        } catch (_: Throwable) {
        }
        server = null
        acceptThread?.interrupt()
        acceptThread = null
    }

    private fun startHttpServer(): Int {
        stopServerOnly()
        val ss = try {
            ServerSocket(8080)
        } catch (_: Throwable) {
            try {
                ServerSocket(0)
            } catch (_: Throwable) {
                return -1
            }
        }
        server = ss
        acceptThread = Thread({
            while (!ss.isClosed) {
                val sock = try {
                    ss.accept()
                } catch (_: Throwable) {
                    break
                }
                pool.execute { handleClient(sock) }
            }
        }, "halo-gateway-http").apply {
            isDaemon = true
            start()
        }
        return ss.localPort
    }

    private fun handleClient(sock: Socket) {
        sock.use { s ->
            s.soTimeout = 5000
            val addr = s.inetAddress?.hostAddress ?: "guest"
            seenClients[addr] = System.currentTimeMillis()
            updateClientCount()

            val inp = BufferedInputStream(s.getInputStream())
            val req = readHttpRequest(inp) ?: return
            val out = s.getOutputStream()

            when {
                req.path == "/generate_204" ||
                    req.path == "/gen_204" ||
                    req.path == "/hotspot-detect.html" ||
                    req.path == "/library/test/success.html" ||
                    req.path == "/connecttest.txt" ||
                    req.path == "/ncsi.txt" -> {
                    val host = req.headers["host"] ?: "${localHotspotIp()}:${server?.localPort ?: 8080}"
                    val resp = "HTTP/1.1 302 Found\r\nLocation: http://$host/\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    out.write(resp.toByteArray(Charsets.UTF_8))
                }

                req.method == "GET" && req.path.startsWith("/api/messages") -> {
                    val since = req.query["since"]?.toLongOrNull() ?: 0L
                    val msgs = MeshRuntime.messages("public").takeLast(60).filter { it.ts > since }
                    val arr = JSONArray()
                    for (m in msgs) {
                        arr.put(
                            JSONObject()
                                .put("id", m.id)
                                .put("ts", m.ts)
                                .put("author", if (m.mine) MeshRuntime.name else m.author.ifBlank { "Peer" })
                                .put("text", m.text)
                                .put("mine", m.mine)
                        )
                    }
                    val payload = JSONObject()
                        .put("peers", MeshRuntime.peers().size)
                        .put("messages", arr)
                        .toString()
                    writeJson(out, 200, payload)
                }

                req.method == "POST" && req.path == "/api/send" -> {
                    val obj = try {
                        JSONObject(req.body)
                    } catch (_: Throwable) {
                        writeJson(out, 400, """{"ok":false}""")
                        return
                    }
                    val sender = obj.optString("name", "Guest").trim().ifEmpty { "Guest" }.take(24)
                    val text = obj.optString("text", "").trim().take(1000)
                    if (text.isEmpty()) {
                        writeJson(out, 400, """{"ok":false}""")
                        return
                    }
                    val ok = MeshRuntime.sendGatewayMessage(sender, text)
                    writeJson(out, if (ok) 200 else 503, """{"ok":$ok}""")
                }

                else -> {
                    val html = webChatHtml(MeshRuntime.name)
                    val bytes = html.toByteArray(Charsets.UTF_8)
                    val head = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
                    out.write(head.toByteArray(Charsets.UTF_8))
                    out.write(bytes)
                }
            }
            out.flush()
        }
    }

    private fun writeJson(out: java.io.OutputStream, code: Int, json: String) {
        val bytes = json.toByteArray(Charsets.UTF_8)
        val status = if (code == 200) "200 OK" else if (code == 400) "400 Bad Request" else "503 Service Unavailable"
        val head = "HTTP/1.1 $status\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(head.toByteArray(Charsets.UTF_8))
        out.write(bytes)
    }

    private fun updateClientCount() {
        val cutoff = System.currentTimeMillis() - 30_000L
        seenClients.entries.removeIf { it.value < cutoff }
        val cur = state
        if (cur.active && cur.clients != seenClients.size) {
            state = cur.copy(clients = seenClients.size)
            notifyChange()
        }
    }

    private fun notifyChange() {
        val cb = onChange ?: return
        Handler(Looper.getMainLooper()).post { cb() }
    }

    private fun localHotspotIp(): String {
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return "192.168.43.1"
            for (ni in ifaces) {
                if (!ni.isUp || ni.isLoopback) continue
                val n = ni.name.lowercase()
                if (!n.contains("wlan") && !n.contains("ap") && !n.contains("swlan")) continue
                for (addr in ni.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        return addr.hostAddress ?: "192.168.43.1"
                    }
                }
            }
        } catch (_: Throwable) {
        }
        return "192.168.43.1"
    }

    private data class HttpReq(
        val method: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val body: String,
    )

    private fun readHttpRequest(inp: BufferedInputStream): HttpReq? {
        val rawHeaders = ByteArrayOutputStream()
        var prev = 0
        var cur: Int
        var blank = 0
        while (rawHeaders.size() < 16384) {
            cur = inp.read()
            if (cur < 0) break
            rawHeaders.write(cur)
            if (cur == '\n'.code) {
                if (prev == '\r'.code) blank++ else blank = 1
                if (blank >= 2) break
            } else if (cur != '\r'.code) {
                blank = 0
            }
            prev = cur
        }
        val headerText = rawHeaders.toString("UTF-8")
        val lines = headerText.split("\r\n", "\n").filter { it.isNotEmpty() }
        if (lines.isEmpty()) return null
        val first = lines[0].split(" ")
        if (first.size < 2) return null
        val method = first[0].uppercase()
        val rawTarget = first[1]
        val qIdx = rawTarget.indexOf('?')
        val path = if (qIdx >= 0) rawTarget.substring(0, qIdx) else rawTarget
        val query = mutableMapOf<String, String>()
        if (qIdx >= 0 && qIdx + 1 < rawTarget.length) {
            for (pair in rawTarget.substring(qIdx + 1).split("&")) {
                val eq = pair.indexOf('=')
                if (eq > 0) query[pair.substring(0, eq)] = pair.substring(eq + 1)
            }
        }
        val headers = mutableMapOf<String, String>()
        for (i in 1 until lines.size) {
            val col = lines[i].indexOf(':')
            if (col > 0) headers[lines[i].substring(0, col).trim().lowercase()] = lines[i].substring(col + 1).trim()
        }
        val len = headers["content-length"]?.toIntOrNull()?.coerceIn(0, 8192) ?: 0
        val bodyBytes = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = inp.read(bodyBytes, read, len - read)
            if (n <= 0) break
            read += n
        }
        return HttpReq(method, path, query, headers, String(bodyBytes, 0, read, Charsets.UTF_8))
    }

    private fun webChatHtml(hostName: String): String {
        val safeHost = hostName.replace("<", "&lt;").replace(">", "&gt;")
        return """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Halo · Wi-Fi Gateway</title>
<style>
body{margin:0;font-family:-apple-system,system-ui,sans-serif;background:#0b1117;color:#e6edf3;display:flex;flex-direction:column;height:100vh}
header{padding:14px 16px;background:#121b24;border-bottom:1px solid #243040;display:flex;justify-content:space-between;align-items:center}
.sub{font-size:12px;color:#8b9bb0}
#feed{flex:1;overflow-y:auto;padding:12px 16px;display:flex;flex-direction:column;gap:8px}
.msg{background:#16222e;border-radius:12px;padding:10px 12px;max-width:86%}
.who{font-size:12px;color:#34d399;font-weight:600;margin-bottom:2px}
.txt{font-size:15px;white-space:pre-wrap;word-break:break-word}
form{display:flex;gap:8px;padding:10px 12px;background:#121b24;border-top:1px solid #243040}
input,button{border-radius:10px;border:1px solid #243040;background:#0b1117;color:#e6edf3;padding:10px 12px;font-size:15px}
#name{width:92px} #text{flex:1} button{background:#059669;border:none;font-weight:600;cursor:pointer}
</style></head><body>
<header><div><strong>Halo</strong> <span class="sub">via $safeHost</span></div><div id="peers" class="sub">0 mesh peers</div></header>
<div id="feed"></div>
<form id="f"><input id="name" placeholder="Name" maxlength="24"><input id="text" placeholder="Message Nearby mesh..." autocomplete="off"><button type="submit">Send</button></form>
<script>
const feed=document.getElementById('feed'),peers=document.getElementById('peers'),nameEl=document.getElementById('name'),textEl=document.getElementById('text');
nameEl.value=localStorage.getItem('halo_gw_name')||'Guest';
nameEl.onchange=()=>localStorage.setItem('halo_gw_name',nameEl.value);
let last=0;
function esc(s){return s.replace(/[&<>]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;'}[c]));}
async function poll(){try{const r=await fetch('/api/messages?since='+last);const d=await r.json();peers.textContent=d.peers+' mesh peers';for(const m of d.messages){if(m.ts>last)last=m.ts;const div=document.createElement('div');div.className='msg';div.innerHTML='<div class="who">'+esc(m.author)+'</div><div class="txt">'+esc(m.text)+'</div>';feed.appendChild(div);feed.scrollTop=feed.scrollHeight;}}catch(e){}}
document.getElementById('f').onsubmit=async e=>{e.preventDefault();const t=textEl.value.trim();if(!t)return;textEl.value='';await fetch('/api/send',{method:'POST',headers:{'Content-Type':'application/json'},body:JSON.stringify({name:nameEl.value||'Guest',text:t})});poll();};
poll();setInterval(poll,2000);
</script></body></html>"""
    }
}
