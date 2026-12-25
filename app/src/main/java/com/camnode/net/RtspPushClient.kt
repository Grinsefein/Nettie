package com.camnode.net

import android.os.SystemClock
import android.util.Base64
import android.util.Log
import com.camnode.media.CsdParser
import com.camnode.service.StreamConfig
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URI
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory
import kotlin.random.Random

/**
 * Outbound NAT-bypass RTSP / RTSPS (TLS 1.2/1.3) Push client for MediaMTX / go2rtc.
 * Performs OPTIONS -> ANNOUNCE -> SETUP (mode=record, TCP interleaved) -> RECORD.
 * Uses SdpBuilder, 256 KB send buffer (IDR-safe for 1080p/4K), fast stale-socket eviction,
 * and exponential backoff reconnect.
 */
class RtspPushClient(
    private val networkRouter: NetworkRouter,
    private val abrController: AbrController,
    private val onNeedsKeyframe: () -> Unit,
    private val awaitCsd: (Long) -> Boolean,
    private val onStateChanged: (String) -> Unit,
    private val onFrameSentStats: (bytes: Int, writeMs: Long, queueDepthMs: Long) -> Unit,
    private val onDroppedFrame: () -> Unit
) {
    private val tag = "RtspPushClient"
    private val running = AtomicBoolean(false)
    private val queue = GopAwareQueue(capacity = 36, onNeedsKeyframe = onNeedsKeyframe)
    private val packetizer = RtpPacketizer()

    @Volatile private var pushUrl: String = ""
    @Volatile private var stapAEnabled: Boolean = true
    @Volatile private var audioEnabled: Boolean = false
    @Volatile private var audioSampleRate: Int = 44100
    @Volatile private var audioConfigHexProvider: () -> String = { "1208" }
    @Volatile private var audioCsdReadyProvider: () -> Boolean = { false }
    @Volatile private var isHevc: Boolean = false
    @Volatile private var csd: CsdParser.CodecParameterSets? = null
    @Volatile private var activeSocket: Socket? = null
    @Volatile private var connected: Boolean = false

    private var workerThread: Thread? = null
    private var cseq = 1

    fun configure(
        cfg: StreamConfig,
        audioCfgHexProvider: () -> String,
        audioReadyProvider: () -> Boolean
    ) {
        pushUrl = cfg.pushUrl.trim()
        stapAEnabled = cfg.stapAEnabled
        audioEnabled = cfg.audioEnabled
        audioSampleRate = cfg.audioSampleRate
        audioConfigHexProvider = audioCfgHexProvider
        audioCsdReadyProvider = audioReadyProvider
        isHevc = (cfg.codec.name == "HEVC")
    }

    fun updateCsd(newCsd: CsdParser.CodecParameterSets) {
        csd = newCsd
        isHevc = newCsd.isHevc
    }

    fun start() {
        if (pushUrl.isBlank()) {
            onStateChanged("NO_URL")
            return
        }
        if (!running.compareAndSet(false, true)) return
        onStateChanged("CONNECTING")
        workerThread = Thread({ runLoop() }, "CamNode-RtspPush").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) {
            onStateChanged("OFF")
            return
        }
        connected = false
        try { activeSocket?.close() } catch (_: Throwable) {}
        activeSocket = null
        queue.close()
        workerThread?.let { try { it.join(1500) } catch (_: InterruptedException) {} }
        workerThread = null
        onStateChanged("OFF")
    }

    /** Immediately closes the active socket so a route/interface/resolution change recovers cleanly. */
    fun evictAndReconnect(reason: String) {
        if (!running.get()) return
        Log.i(tag, "Evicting active push socket ($reason)")
        connected = false
        queue.flushToKeyframe()
        try { activeSocket?.close() } catch (_: Throwable) {}
    }

    fun enqueueChunk(chunk: FrameBufferPool.PacketChunk) {
        if (!running.get() || !connected) return
        if (chunk.track == FrameBufferPool.TRACK_AUDIO && !audioEnabled) return
        val ok = queue.offer(chunk)
        if (!ok) onDroppedFrame()
    }

    private fun runLoop() {
        var backoffMs = 250L
        while (running.get()) {
            val urlStr = pushUrl
            if (urlStr.isBlank()) {
                onStateChanged("NO_URL")
                break
            }
            var socket: Socket? = null
            try {
                // Ensure valid SPS/PPS before sending ANNOUNCE
                if (csd == null || csd?.hasRequired != true) {
                    onNeedsKeyframe()
                    awaitCsd(2000L)
                }
                val parsed = parsePushUri(urlStr)
                onStateChanged("CONNECTING")

                socket = connectSocket(parsed)
                activeSocket = socket

                val out = BufferedOutputStream(socket.getOutputStream(), 8192)
                val input = socket.getInputStream()
                val authHeader = parsed.basicAuthHeader()

                cseq = 1
                val baseUri = parsed.cleanRtspUrl

                // 1. OPTIONS
                sendReq(out, "OPTIONS", baseUri, authHeader)
                readStatusCode(input)

                // 2. ANNOUNCE (SDP)
                val includeAudioNow = audioEnabled && audioCsdReadyProvider()
                val sdp = SdpBuilder.build(
                    hostIp = socket.localAddress?.hostAddress ?: "0.0.0.0",
                    isHevc = isHevc,
                    csd = csd,
                    includeAudio = includeAudioNow,
                    audioCsdReady = includeAudioNow,
                    audioSampleRate = audioSampleRate,
                    audioConfigHex = audioConfigHexProvider(),
                    videoPt = packetizer.videoPayloadType,
                    audioPt = packetizer.audioPayloadType
                )
                val sdpBytes = sdp.toByteArray(Charsets.UTF_8)
                sendReq(
                    out, "ANNOUNCE", baseUri, authHeader,
                    extraHeaders = listOf("Content-Type: application/sdp"),
                    body = sdpBytes
                )
                val annCode = readStatusCode(input)
                if (annCode !in 200..299) {
                    throw IllegalStateException("ANNOUNCE rejected: RTSP $annCode")
                }

                // 3. SETUP video track
                sendReq(
                    out, "SETUP", "$baseUri/trackID=0", authHeader,
                    extraHeaders = listOf("Transport: RTP/AVP/TCP;unicast;interleaved=0-1;mode=record")
                )
                val (setupCode, sessionId) = readStatusAndSession(input)
                if (setupCode !in 200..299) {
                    throw IllegalStateException("SETUP video rejected: $setupCode")
                }

                // Optional audio SETUP
                if (includeAudioNow) {
                    val hdrs = ArrayList<String>(2)
                    hdrs.add("Transport: RTP/AVP/TCP;unicast;interleaved=2-3;mode=record")
                    if (sessionId != null) hdrs.add("Session: $sessionId")
                    sendReq(out, "SETUP", "$baseUri/trackID=1", authHeader, hdrs)
                    readStatusCode(input)
                }

                // 4. RECORD
                val recHeaders = ArrayList<String>(2)
                recHeaders.add("Range: npt=0.000-")
                if (sessionId != null) recHeaders.add("Session: $sessionId")
                sendReq(out, "RECORD", baseUri, authHeader, recHeaders)
                val recCode = readStatusCode(input)
                if (recCode !in 200..299) {
                    throw IllegalStateException("RECORD rejected: $recCode")
                }

                backoffMs = 250L
                connected = true
                onStateChanged(if (parsed.isTls) "LIVE_TLS" else "LIVE")
                queue.flushToKeyframe()
                onNeedsKeyframe()

                streamLoop(out, baseUri, authHeader, sessionId, includeAudioNow)
            } catch (t: Throwable) {
                Log.w(tag, "Push link error: ${t.message}")
                connected = false
                if (running.get()) {
                    onStateChanged("RETRY(${backoffMs}ms)")
                }
            } finally {
                connected = false
                try { socket?.close() } catch (_: Throwable) {}
                if (activeSocket === socket) activeSocket = null
            }

            if (running.get()) {
                val jitter = Random.nextLong(0, (backoffMs / 4).coerceAtLeast(1L))
                try {
                    Thread.sleep((backoffMs + jitter).coerceAtMost(10_500L))
                } catch (_: InterruptedException) {
                    break
                }
                backoffMs = (backoffMs * 2L).coerceAtMost(10_000L)
            }
        }
    }

    private fun streamLoop(
        out: BufferedOutputStream,
        baseUri: String,
        authHeader: String?,
        sessionId: String?,
        includeAudio: Boolean
    ) {
        val hdr4 = ByteArray(4)
        var lastSrMs = SystemClock.elapsedRealtime()
        var lastKeepaliveMs = lastSrMs

        while (running.get() && connected) {
            val nowMs = SystemClock.elapsedRealtime()

            if (nowMs - lastSrMs >= 2000L) {
                lastSrMs = nowMs
                val sr = packetizer.buildVideoSenderReport(System.currentTimeMillis())
                writeInterleaved(out, 1, sr, sr.size, hdr4)
                out.flush()
            }

            if (nowMs - lastKeepaliveMs >= 10_000L) {
                lastKeepaliveMs = nowMs
                val hdrs = if (sessionId != null) listOf("Session: $sessionId") else emptyList()
                sendReq(out, "OPTIONS", baseUri, authHeader, hdrs)
            }

            val chunk = queue.poll(500L) ?: continue
            val writeStartMs = SystemClock.elapsedRealtime()
            var chunkBytes = 0
            try {
                if (chunk.track == FrameBufferPool.TRACK_VIDEO) {
                    packetizer.packetizeVideo(chunk, isHevc, stapAEnabled, csd) { pkt, len ->
                        chunkBytes += len
                        writeInterleaved(out, 0, pkt, len, hdr4)
                    }
                } else if (includeAudio) {
                    packetizer.packetizeAudioAac(chunk) { pkt, len ->
                        chunkBytes += len
                        writeInterleaved(out, 2, pkt, len, hdr4)
                    }
                }
                out.flush()
            } finally {
                chunk.release()
            }

            val writeMs = (SystemClock.elapsedRealtime() - writeStartMs).coerceAtLeast(0L)
            if (writeMs > 4000L) {
                throw IllegalStateException("Push write blocked ${writeMs}ms")
            }
            onFrameSentStats(chunkBytes, writeMs, queue.queueDepthMs)
            val severe = abrController.onFeedback(writeMs, queue.fillRatio, 0f)
            if (severe) queue.triggerCongestionDrop()
        }
    }

    private fun connectSocket(parsed: PushTarget): Socket {
        val raw = Socket()
        networkRouter.bindSocketForPolicy(raw)
        raw.tcpNoDelay = true
        raw.sendBufferSize = 262144
        raw.soTimeout = 5000
        raw.connect(InetSocketAddress(parsed.host, parsed.port), 5000)

        if (!parsed.isTls) return raw
        val sslFactory = SSLSocketFactory.getDefault() as SSLSocketFactory
        val ssl = sslFactory.createSocket(raw, parsed.host, parsed.port, true) as SSLSocket
        ssl.tcpNoDelay = true
        ssl.soTimeout = 5000
        ssl.startHandshake()
        return ssl
    }

    private fun writeInterleaved(
        out: BufferedOutputStream,
        channel: Int,
        data: ByteArray,
        length: Int,
        hdr: ByteArray
    ) {
        hdr[0] = '$'.code.toByte()
        hdr[1] = channel.toByte()
        hdr[2] = ((length shr 8) and 0xFF).toByte()
        hdr[3] = (length and 0xFF).toByte()
        out.write(hdr, 0, 4)
        out.write(data, 0, length)
    }

    private fun sendReq(
        out: BufferedOutputStream,
        method: String,
        uri: String,
        authHeader: String?,
        extraHeaders: List<String> = emptyList(),
        body: ByteArray? = null
    ) {
        val sb = StringBuilder(256)
        sb.append(method).append(' ').append(uri).append(" RTSP/1.0\r\n")
        sb.append("CSeq: ").append(cseq++).append("\r\n")
        sb.append("User-Agent: CamNode/1.0\r\n")
        if (authHeader != null) sb.append("Authorization: ").append(authHeader).append("\r\n")
        for (h in extraHeaders) sb.append(h).append("\r\n")
        if (body != null) sb.append("Content-Length: ").append(body.size).append("\r\n")
        sb.append("\r\n")
        out.write(sb.toString().toByteArray(Charsets.UTF_8))
        if (body != null) out.write(body)
        out.flush()
    }

    private fun readStatusCode(input: InputStream): Int = readStatusAndSession(input).first

    private fun readStatusAndSession(input: InputStream): Pair<Int, String?> {
        val baos = ByteArrayOutputStream(512)
        var state = 0
        while (baos.size() < 8192) {
            val b = input.read()
            if (b < 0) throw IllegalStateException("EOF reading RTSP response")
            baos.write(b)
            when {
                state == 0 && b == '\r'.code -> state = 1
                state == 1 && b == '\n'.code -> state = 2
                state == 2 && b == '\r'.code -> state = 3
                state == 3 && b == '\n'.code -> break
                else -> state = if (b == '\r'.code) 1 else 0
            }
        }
        val text = baos.toString("UTF-8")
        val lines = text.split("\r\n")
        val statusParts = lines.firstOrNull()?.split(' ') ?: emptyList()
        val code = statusParts.getOrNull(1)?.toIntOrNull() ?: 500
        var session: String? = null
        for (line in lines) {
            if (line.startsWith("Session:", ignoreCase = true)) {
                session = line.substringAfter(':').trim().substringBefore(';').trim()
            }
        }
        return code to session
    }

    private data class PushTarget(
        val isTls: Boolean,
        val host: String,
        val port: Int,
        val path: String,
        val userInfo: String?
    ) {
        val cleanRtspUrl: String
            get() = "${if (isTls) "rtsps" else "rtsp"}://$host:$port$path"

        fun basicAuthHeader(): String? {
            val ui = userInfo ?: return null
            if (ui.isEmpty()) return null
            val b64 = Base64.encodeToString(ui.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            return "Basic $b64"
        }
    }

    private fun parsePushUri(url: String): PushTarget {
        val uri = URI(url)
        val scheme = uri.scheme?.lowercase(Locale.US) ?: "rtsp"
        val isTls = scheme == "rtsps"
        val host = uri.host ?: throw IllegalArgumentException("Invalid push URL host")
        val port = if (uri.port > 0) uri.port else if (isTls) 8322 else 8554
        val path = uri.rawPath?.ifEmpty { "/camnode" } ?: "/camnode"
        return PushTarget(isTls, host, port, path, uri.userInfo)
    }
}
