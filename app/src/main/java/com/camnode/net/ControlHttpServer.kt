package com.camnode.net

import android.util.Log
import com.camnode.service.FocusMode
import com.camnode.telemetry.TelemetryCollector
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Built-in HTTP/1.1 streaming & control server (default port 8080).
 * - GET /                -> Clean browser viewer page (works on any phone/PC/smart-TV)
 * - GET /stream.mjpg     -> Live MJPEG video stream (embed directly via <img src=".../stream.mjpg"> or VLC)
 * - GET /snapshot.jpg    -> On-demand single JPEG frame
 * - GET /api/telemetry   -> JSON status & telemetry (+ CORS for HTTP dashboards)
 * - GET /metrics         -> Prometheus text format
 * - POST /api/{torch,bitrate,exposure,focus,keyframe,stream}
 */
class ControlHttpServer(
    private val telemetry: TelemetryCollector,
    private val onTorch: (Boolean) -> Unit,
    private val onBitrate: (Int) -> Unit,
    private val onExposure: (Int) -> Unit,
    private val onFocus: (FocusMode) -> Unit,
    private val onKeyframe: () -> Unit,
    private val onStreamAction: (String) -> Unit,
    private val onSnapshot: () -> ByteArray?,
    private val onMjpegViewerCountChanged: (Int) -> Unit,
    private val onResolutionsJson: () -> String = { "[]" },
    private val onApplyConfigQuery: (Map<String, String>) -> String = { "{\"ok\":true}" }
) {
    private val tag = "ControlHttpServer"
    private val running = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private var workerPool = Executors.newFixedThreadPool(4)

    private val mjpegClients = CopyOnWriteArrayList<MjpegClient>()
    private val mjpegCount = AtomicInteger(0)

    @Volatile private var port: Int = 8080
    @Volatile private var bindAddress: String = "0.0.0.0"
    @Volatile private var authToken: String = ""

    val webViewerCount: Int get() = mjpegCount.get()

    private class MjpegClient(val out: BufferedOutputStream) {
        val lock = Any()
        @Volatile var alive = true
        val frameReady = java.util.concurrent.atomic.AtomicReference<ByteArray?>(null)
        val signal = Object()
    }

    fun configure(port: Int, bindAddress: String, authToken: String) {
        this.port = port
        this.bindAddress = bindAddress.ifBlank { "0.0.0.0" }
        this.authToken = authToken
    }

    /** Called by Camera2Controller when a JPEG frame is ready for active browser viewers. */
    fun pushMjpegFrame(jpegBytes: ByteArray) {
        if (mjpegClients.isEmpty()) return
        for (client in mjpegClients) {
            if (!client.alive) continue
            client.frameReady.set(jpegBytes)
            synchronized(client.signal) { client.signal.notifyAll() }
        }
    }

    fun start() {
        if (!running.compareAndSet(false, true)) return
        if (workerPool.isShutdown) workerPool = Executors.newFixedThreadPool(4)
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(bindAddress, port), 16)
            serverSocket = ss
            acceptThread = Thread({ acceptLoop(ss) }, "CamNode-HttpAccept").apply {
                isDaemon = true
                start()
            }
            Log.i(tag, "HTTP web viewer & API listening on $bindAddress:$port")
        } catch (t: Throwable) {
            running.set(false)
            Log.e(tag, "Failed starting HTTP server on $bindAddress:$port", t)
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        for (c in mjpegClients) {
            c.alive = false
            synchronized(c.signal) { c.signal.notifyAll() }
        }
        mjpegClients.clear()
        mjpegCount.set(0)
        onMjpegViewerCountChanged(0)
        try { serverSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
        acceptThread?.let { try { it.join(1000) } catch (_: InterruptedException) {} }
        acceptThread = null
        workerPool.shutdownNow()
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val socket = try {
                ss.accept()
            } catch (_: Throwable) {
                break
            }
            try {
                workerPool.execute { handleClient(socket) }
            } catch (_: Throwable) {
                try { socket.close() } catch (_: Throwable) {}
            }
        }
    }

    private fun handleClient(socket: Socket) {
        var keepOpen = false
        try {
            socket.soTimeout = 3000
            socket.tcpNoDelay = true
            val input = socket.getInputStream()
            val out = BufferedOutputStream(socket.getOutputStream(), 16384)

            val headerBytes = ByteArrayOutputStream(512)
            var state = 0
            while (headerBytes.size() < 8192) {
                val b = input.read()
                if (b < 0) return
                headerBytes.write(b)
                when {
                    state == 0 && b == '\r'.code -> state = 1
                    state == 1 && b == '\n'.code -> state = 2
                    state == 2 && b == '\r'.code -> state = 3
                    state == 3 && b == '\n'.code -> break
                    else -> state = if (b == '\r'.code) 1 else 0
                }
            }
            if (headerBytes.size() >= 8192) {
                writeResponse(out, 431, "Header Too Large", "text/plain", "Header too large\n".toByteArray())
                return
            }

            val raw = headerBytes.toString("UTF-8")
            val lines = raw.split("\r\n")
            val reqLine = lines.firstOrNull()?.split(' ') ?: return
            if (reqLine.size < 2) return
            val method = reqLine[0].uppercase(Locale.US)
            val fullTarget = reqLine[1]

            if (method == "OPTIONS") {
                val hdr = "HTTP/1.1 204 No Content\r\n" +
                    "Access-Control-Allow-Origin: *\r\n" +
                    "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                    "Access-Control-Allow-Headers: Authorization, Content-Type\r\n" +
                    "Connection: close\r\n\r\n"
                out.write(hdr.toByteArray(Charsets.UTF_8))
                out.flush()
                return
            }

            val headers = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val c = lines[i].indexOf(':')
                if (c > 0) {
                    headers[lines[i].substring(0, c).trim().lowercase(Locale.US)] =
                        lines[i].substring(c + 1).trim()
                }
            }

            val path = fullTarget.substringBefore('?')
            val query = if (fullTarget.contains('?')) parseQuery(fullTarget.substringAfter('?')) else emptyMap()

            // Optional Bearer auth (or ?token=... for <img src="/stream.mjpg?token=...">)
            if (authToken.isNotEmpty()) {
                val auth = headers["authorization"] ?: ""
                val expected = "Bearer $authToken"
                val qToken = query["token"] ?: ""
                val hdrOk = MessageDigest.isEqual(expected.toByteArray(Charsets.UTF_8), auth.toByteArray(Charsets.UTF_8))
                val qOk = qToken.isNotEmpty() && MessageDigest.isEqual(authToken.toByteArray(Charsets.UTF_8), qToken.toByteArray(Charsets.UTF_8))
                if (!hdrOk && !qOk) {
                    writeResponse(out, 401, "Unauthorized", "application/json", "{\"error\":\"unauthorized\"}\n".toByteArray())
                    return
                }
            }

            when {
                method == "GET" && (path == "/" || path == "/index.html") -> {
                    val html = buildViewerHtml(query["token"] ?: "")
                    writeResponse(out, 200, "OK", "text/html; charset=utf-8", html.toByteArray(Charsets.UTF_8))
                }
                method == "GET" && (path == "/stream.mjpg" || path == "/video.mjpg" || path == "/stream") -> {
                    if (telemetry.latestSnapshot.cameraState == "COOLDOWN") {
                        writeResponse(out, 503, "Service Unavailable", "application/json", "{\"error\":\"thermal_cooldown\",\"text_only\":true}\n".toByteArray())
                        return
                    }
                    keepOpen = true
                    serveMjpegStream(socket, out)
                }
                method == "GET" && (path == "/api/telemetry" || path == "/status") -> {
                    val json = telemetry.latestSnapshot.toJson() + "\n"
                    writeResponse(out, 200, "OK", "application/json", json.toByteArray(Charsets.UTF_8))
                }
                method == "GET" && path == "/metrics" -> {
                    val prom = telemetry.latestSnapshot.toPrometheus()
                    writeResponse(out, 200, "OK", "text/plain; version=0.0.4; charset=utf-8", prom.toByteArray(Charsets.UTF_8))
                }
                method == "GET" && path == "/snapshot.jpg" -> {
                    val jpg = onSnapshot()
                    if (jpg != null && jpg.isNotEmpty()) {
                        writeResponse(out, 200, "OK", "image/jpeg", jpg)
                    } else {
                        writeResponse(out, 503, "Service Unavailable", "application/json", "{\"error\":\"snapshot_unavailable\"}\n".toByteArray())
                    }
                }
                method == "POST" && path == "/api/torch" -> {
                    val on = query["on"] == "1" || query["on"].equals("true", ignoreCase = true)
                    onTorch(on)
                    writeJsonOk(out, "{\"torch\":$on}")
                }
                method == "POST" && path == "/api/bitrate" -> {
                    val kbps = query["kbps"]?.toIntOrNull()
                    if (kbps == null || kbps !in 100..20000) {
                        writeResponse(out, 400, "Bad Request", "application/json", "{\"error\":\"invalid_kbps\"}\n".toByteArray())
                    } else {
                        onBitrate(kbps)
                        writeJsonOk(out, "{\"target_kbps\":$kbps}")
                    }
                }
                method == "POST" && path == "/api/exposure" -> {
                    val ev = query["ev"]?.toIntOrNull()
                    if (ev == null) {
                        writeResponse(out, 400, "Bad Request", "application/json", "{\"error\":\"invalid_ev\"}\n".toByteArray())
                    } else {
                        onExposure(ev)
                        writeJsonOk(out, "{\"ev\":$ev}")
                    }
                }
                method == "POST" && path == "/api/focus" -> {
                    val mode = FocusMode.fromName(query["mode"])
                    onFocus(mode)
                    writeJsonOk(out, "{\"focus\":\"${mode.name.lowercase(Locale.US)}\"}")
                }
                method == "POST" && path == "/api/keyframe" -> {
                    onKeyframe()
                    writeJsonOk(out, "{\"keyframe\":\"requested\"}")
                }
                method == "POST" && path == "/api/stream" -> {
                    val action = query["action"]?.lowercase(Locale.US) ?: ""
                    if (action !in setOf("start", "stop", "restart")) {
                        writeResponse(out, 400, "Bad Request", "application/json", "{\"error\":\"invalid_action\"}\n".toByteArray())
                    } else {
                        onStreamAction(action)
                        writeJsonOk(out, "{\"action\":\"$action\"}")
                    }
                }
                method == "GET" && path == "/api/resolutions" -> {
                    writeResponse(out, 200, "OK", "application/json", (onResolutionsJson() + "\n").toByteArray(Charsets.UTF_8))
                }
                method == "POST" && path == "/api/config" -> {
                    val resp = onApplyConfigQuery(query)
                    writeJsonOk(out, resp)
                }
                else -> {
                    writeResponse(out, 404, "Not Found", "application/json", "{\"error\":\"not_found\"}\n".toByteArray())
                }
            }
        } catch (_: Throwable) {
            // Dropped cleanly
        } finally {
            if (!keepOpen) {
                try { socket.close() } catch (_: Throwable) {}
            }
        }
    }

    private fun serveMjpegStream(socket: Socket, out: BufferedOutputStream) {
        val boundary = "camnodeframe"
        val client = MjpegClient(out)
        try {
            socket.sendBufferSize = 65536
            val hdr = "HTTP/1.1 200 OK\r\n" +
                "Content-Type: multipart/x-mixed-replace; boundary=$boundary\r\n" +
                "Cache-Control: no-store, no-cache, must-revalidate, max-age=0\r\n" +
                "Pragma: no-cache\r\n" +
                "Access-Control-Allow-Origin: *\r\n" +
                "Connection: close\r\n\r\n"
            out.write(hdr.toByteArray(Charsets.UTF_8))
            out.flush()

            // Limit to 3 concurrent MJPEG browsers so legacy devices stay cool
            if (mjpegClients.size >= 3) {
                socket.close()
                return
            }

            mjpegClients.add(client)
            val count = mjpegCount.incrementAndGet()
            onMjpegViewerCountChanged(count)

            // Push an immediate first snapshot so browsers paint instantly
            onSnapshot()?.let { client.frameReady.compareAndSet(null, it) }

            while (running.get() && client.alive && !socket.isClosed) {
                val frame = client.frameReady.getAndSet(null)
                if (frame != null) {
                    val partHdr = "--$boundary\r\n" +
                        "Content-Type: image/jpeg\r\n" +
                        "Content-Length: ${frame.size}\r\n\r\n"
                    synchronized(client.lock) {
                        out.write(partHdr.toByteArray(Charsets.UTF_8))
                        out.write(frame)
                        out.write("\r\n".toByteArray(Charsets.UTF_8))
                        out.flush()
                    }
                } else {
                    synchronized(client.signal) {
                        client.signal.wait(500L)
                    }
                }
            }
        } catch (_: Throwable) {
            // Browser closed tab or timed out
        } finally {
            client.alive = false
            mjpegClients.remove(client)
            val count = mjpegCount.decrementAndGet().coerceAtLeast(0)
            onMjpegViewerCountChanged(count)
            try { socket.close() } catch (_: Throwable) {}
        }
    }

    private fun buildViewerHtml(token: String): String {
        val snap = telemetry.latestSnapshot
        val rtsp = snap.rtspUrls.firstOrNull() ?: "rtsp://127.0.0.1:8554/live"
        val q = if (token.isNotEmpty()) "?token=$token" else ""
        if (snap.cameraState == "COOLDOWN") {
            val chargingNote = if (snap.batteryCharging) " (unplugging charger helps cool faster)" else ""
            return """<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<meta http-equiv="refresh" content="5">
<title>CamNode — Cooling Down</title>
<style>body{margin:0;background:#111;color:#e2e8f0;font-family:monospace;padding:24px;line-height:1.7}.box{max-width:520px;margin:0 auto;border:1px solid #334155;padding:18px;border-radius:8px}h2{margin:0 0 10px;color:#f59e0b;font-size:18px}</style>
</head>
<body>
<div class="box">
  <h2>PAUSED TO COOL DOWN (Text-Only Mode)</h2>
  <div>Battery Temp: ${snap.batteryTempC}&deg;C (limit ${snap.cooldownCutoffC}&deg;C)$chargingNote</div>
  <div>Battery Level: ${snap.batteryPct}% &bull; Health: ${snap.batteryHealth}</div>
  <div>Camera, GPU, encoder, audio &amp; torch are OFF.</div>
  <div>Auto-resumes when battery cools to &le; ${snap.cooldownResumeC}&deg;C.</div>
  <div style="margin-top:12px;color:#94a3b8;font-size:12px">Auto-refreshing text status every 5s &bull; JSON: /api/telemetry</div>
</div>
</body>
</html>"""
        }
        val statusText = if (snap.streaming) "Live" else "Stopped"
        val statusColor = if (snap.streaming) "#16a34a" else "#64748b"
        return """<!DOCTYPE html>
<html lang="en">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>CamNode Camera</title>
<style>
body{margin:0;background:#f3f5f8;color:#1e293b;font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;padding:16px}
.wrap{max-width:760px;margin:0 auto}
.top{display:flex;align-items:center;justify-content:space-between;margin-bottom:12px}
h1{font-size:20px;margin:0;font-weight:600}
.badge{background:$statusColor;color:#fff;padding:4px 10px;border-radius:999px;font-size:12px;font-weight:600}
.card{background:#fff;border:1px solid #e2e8f0;border-radius:10px;overflow:hidden;margin-bottom:12px}
.video{width:100%;display:block;background:#0f172a;min-height:200px;object-fit:contain}
.row{display:flex;flex-wrap:wrap;gap:8px;padding:12px;align-items:center}
button,a.btn{border:1px solid #cbd5e1;background:#fff;color:#0f172a;padding:8px 14px;border-radius:6px;font-size:13px;font-weight:500;cursor:pointer;text-decoration:none}
button.pri{background:#2563eb;color:#fff;border-color:#2563eb}
.info{padding:12px;font-size:13px;color:#475569;line-height:1.6}
code{background:#f1f5f9;padding:2px 6px;border-radius:4px;font-size:12px;color:#0f172a;word-break:break-all}
</style>
</head>
<body>
<div class="wrap">
  <div class="top">
    <h1>CamNode Camera</h1>
    <span class="badge">$statusText</span>
  </div>
  <div class="card">
    <img class="video" src="/stream.mjpg$q" alt="Live camera stream">
    <div class="row">
      <button class="pri" onclick="fetch('/api/stream?action=start$q',{method:'POST'})">Start</button>
      <button onclick="fetch('/api/stream?action=stop$q',{method:'POST'})">Stop</button>
      <button onclick="fetch('/api/torch?on=1$q',{method:'POST'})">Light On</button>
      <button onclick="fetch('/api/torch?on=0$q',{method:'POST'})">Light Off</button>
      <a class="btn" href="/snapshot.jpg$q" target="_blank">Snapshot</a>
    </div>
  </div>
  <div class="card">
    <div class="info">
      <div><strong>VLC / RTSP:</strong> <code>$rtsp</code></div>
      <div><strong>Direct MJPEG:</strong> <code>/stream.mjpg</code> (embed with &lt;img src&gt;)</div>
      <div><strong>Stats:</strong> ${snap.resolutionLabel} &bull; ${snap.encodedFps.toInt()} fps &bull; ${snap.actualBitrateKbps} kbps &bull; ${snap.batteryTempC}&deg;C &bull; ${snap.batteryPct}% battery</div>
    </div>
  </div>
</div>
</body>
</html>"""
    }

    private fun writeJsonOk(out: BufferedOutputStream, body: String) {
        writeResponse(out, 200, "OK", "application/json", "$body\n".toByteArray(Charsets.UTF_8))
    }

    private fun writeResponse(
        out: BufferedOutputStream,
        code: Int,
        reason: String,
        contentType: String,
        body: ByteArray
    ) {
        val hdr = "HTTP/1.1 $code $reason\r\n" +
            "Content-Type: $contentType\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            "Access-Control-Allow-Origin: *\r\n" +
            "Connection: close\r\n\r\n"
        out.write(hdr.toByteArray(Charsets.UTF_8))
        out.write(body)
        out.flush()
    }

    private fun parseQuery(q: String): Map<String, String> {
        val map = HashMap<String, String>()
        for (pair in q.split('&')) {
            if (pair.isBlank()) continue
            val k = URLDecoder.decode(pair.substringBefore('='), "UTF-8")
            val v = if (pair.contains('=')) URLDecoder.decode(pair.substringAfter('='), "UTF-8") else ""
            map[k] = v
        }
        return map
    }
}
