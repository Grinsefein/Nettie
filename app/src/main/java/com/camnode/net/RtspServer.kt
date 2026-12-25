package com.camnode.net

import android.os.SystemClock
import android.util.Log
import com.camnode.media.CsdParser
import com.camnode.service.StreamConfig
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Local RTSP Pull server (0.0.0.0:8554) supporting TCP interleaved (RTP/AVP/TCP)
 * and UDP unicast (RTP/AVP) transport with optional Basic Auth, GOP-aware
 * per-client ring queues, 256 KB send buffer (IDR-safe for 1080p/4K),
 * clean reconfigure disconnect, and RTCP SR/RR feedback.
 */
class RtspServer(
    private val abrController: AbrController,
    private val onNeedsKeyframe: () -> Unit,
    private val awaitCsd: (Long) -> Boolean,
    private val onClientCountChanged: (Int) -> Unit,
    private val onFrameSentStats: (bytes: Int, writeMs: Long, queueDepthMs: Long) -> Unit,
    private val onDroppedFrame: () -> Unit
) {
    private val tag = "RtspServer"
    private val running = AtomicBoolean(false)
    private val reconfiguring = AtomicBoolean(false)
    private var serverSocket: ServerSocket? = null
    private var acceptThread: Thread? = null
    private val sessions = CopyOnWriteArrayList<ClientSession>()
    private val sessionIdCounter = AtomicInteger(1000)

    @Volatile private var port: Int = 8554
    @Volatile private var path: String = "/live"
    @Volatile private var authUser: String = ""
    @Volatile private var authPass: String = ""
    @Volatile private var maxClients: Int = 4
    @Volatile private var stapAEnabled: Boolean = true
    @Volatile private var audioEnabled: Boolean = false
    @Volatile private var audioCsdReadyProvider: () -> Boolean = { false }
    @Volatile private var audioSampleRate: Int = 44100
    @Volatile private var audioConfigHexProvider: () -> String = { "1208" }
    @Volatile private var csd: CsdParser.CodecParameterSets? = null
    @Volatile private var isHevc: Boolean = false

    val clientCount: Int get() = sessions.count { it.isPlaying.get() }

    fun configure(
        cfg: StreamConfig,
        audioCfgHexProvider: () -> String,
        audioReadyProvider: () -> Boolean
    ) {
        port = cfg.rtspPort
        path = cfg.rtspPath
        authUser = cfg.rtspUser
        authPass = cfg.rtspPass
        maxClients = cfg.maxPullClients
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

    fun clearCsdForReconfigure() {
        csd = null
    }

    /**
     * Pauses packet emission and closes active clients cleanly so VLC reconnects
     * and parses the new SDP sprop-parameter-sets / resolution / orientation without decoder crashes.
     */
    fun pauseAndDisconnectForReconfigure() {
        reconfiguring.set(true)
        for (s in sessions) {
            s.close()
        }
        sessions.clear()
        onClientCountChanged(0)
    }

    fun resumeAfterReconfigure() {
        reconfiguring.set(false)
    }

    fun start() {
        reconfiguring.set(false)
        if (!running.compareAndSet(false, true)) return
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress("0.0.0.0", port), 16)
            serverSocket = ss
            acceptThread = Thread({ acceptLoop(ss) }, "CamNode-RtspAccept").apply {
                isDaemon = true
                start()
            }
            Log.i(tag, "RTSP server listening on 0.0.0.0:$port$path")
        } catch (t: Throwable) {
            running.set(false)
            Log.e(tag, "Failed starting RTSP server on port $port", t)
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        try { serverSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
        acceptThread?.let { try { it.join(1000) } catch (_: InterruptedException) {} }
        acceptThread = null
        for (s in sessions) s.close()
        sessions.clear()
        onClientCountChanged(0)
    }

    /** Enqueues a ref-counted encoded chunk to every playing Pull client (zero copy). */
    fun broadcastChunk(chunk: FrameBufferPool.PacketChunk) {
        if (reconfiguring.get() || sessions.isEmpty()) return
        for (s in sessions) {
            if (!s.isPlaying.get()) continue
            if (chunk.track == FrameBufferPool.TRACK_AUDIO && !s.audioSetup) continue
            val ok = s.queue.offer(chunk)
            if (!ok) {
                onDroppedFrame()
            }
        }
    }

    fun getWorstQueueDepthMs(): Long {
        var worst = 0L
        for (s in sessions) {
            if (s.isPlaying.get()) {
                val d = s.queue.queueDepthMs
                if (d > worst) worst = d
            }
        }
        return worst
    }

    private fun acceptLoop(ss: ServerSocket) {
        while (running.get()) {
            val socket = try {
                ss.accept()
            } catch (_: Throwable) {
                break
            }
            if (reconfiguring.get() || sessions.size >= maxClients) {
                val status = if (reconfiguring.get()) "503 Reconfiguring" else "503 Service Unavailable"
                try {
                    socket.getOutputStream().write("RTSP/1.0 $status\r\n\r\n".toByteArray())
                    socket.close()
                } catch (_: Throwable) {}
                continue
            }

            try {
                socket.tcpNoDelay = true
                // 256 KB buffer prevents single 1080p/4K IDR frames from stalling TCP & collapsing ABR
                socket.sendBufferSize = 262144
                socket.soTimeout = 5000
            } catch (_: Throwable) {}

            val session = ClientSession(socket)
            sessions.add(session)
            session.start()
        }
    }

    private inner class ClientSession(private val socket: Socket) {
        val id = sessionIdCounter.incrementAndGet().toString()
        val isPlaying = AtomicBoolean(false)
        val closed = AtomicBoolean(false)
        val queue = GopAwareQueue(capacity = 36, onNeedsKeyframe = onNeedsKeyframe)
        val packetizer = RtpPacketizer(audioSampleRate = audioSampleRate)
        private val outLock = Any()
        private val out = BufferedOutputStream(socket.getOutputStream(), 8192)

        private var ioThread: Thread? = null
        private var writerThread: Thread? = null

        var useTcpInterleaved = true
        var videoRtpChannel = 0
        var videoRtcpChannel = 1
        var audioRtpChannel = 2
        var audioRtcpChannel = 3
        var audioSetup = false

        // UDP transport fields
        private var udpVideoSocket: DatagramSocket? = null
        private var udpVideoRtcpSocket: DatagramSocket? = null
        private var udpAudioSocket: DatagramSocket? = null
        private var udpAudioRtcpSocket: DatagramSocket? = null
        private var clientAddr: InetAddress = socket.inetAddress
        private var clientVideoRtpPort = 0
        private var clientVideoRtcpPort = 0
        private var clientAudioRtpPort = 0
        private var clientAudioRtcpPort = 0

        private val lastRtcpLoss = AtomicLong(0L)
        private val lastKeepaliveMs = AtomicLong(SystemClock.elapsedRealtime())
        private var lastSrMs = 0L

        fun start() {
            ioThread = Thread({ readLoop() }, "CamNode-RtspIn-$id").apply {
                isDaemon = true
                start()
            }
        }

        fun close() {
            if (!closed.compareAndSet(false, true)) return
            isPlaying.set(false)
            queue.close()
            try { socket.close() } catch (_: Throwable) {}
            try { udpVideoSocket?.close() } catch (_: Throwable) {}
            try { udpVideoRtcpSocket?.close() } catch (_: Throwable) {}
            try { udpAudioSocket?.close() } catch (_: Throwable) {}
            try { udpAudioRtcpSocket?.close() } catch (_: Throwable) {}
            sessions.remove(this)
            onClientCountChanged(clientCount)
        }

        private fun readLoop() {
            val input = try { socket.getInputStream() } catch (_: Throwable) { close(); return }
            try {
                while (!closed.get() && running.get()) {
                    val first = try {
                        input.read()
                    } catch (_: SocketTimeoutException) {
                        // Drop idle UDP/TCP clients only if silent for > 95 seconds (VLC sends GET_PARAMETER ~30s)
                        if (isPlaying.get() && SystemClock.elapsedRealtime() - lastKeepaliveMs.get() > 95_000L) {
                            Log.i(tag, "Client $id keepalive timeout")
                            break
                        }
                        continue
                    }
                    if (first < 0) break
                    lastKeepaliveMs.set(SystemClock.elapsedRealtime())

                    // Interleaved binary RTCP/RTP packet from client (starts with '$')
                    if (first == '$'.code) {
                        val ch = input.read()
                        val lenHi = input.read()
                        val lenLo = input.read()
                        if (ch < 0 || lenHi < 0 || lenLo < 0) break
                        val len = ((lenHi and 0xFF) shl 8) or (lenLo and 0xFF)
                        if (len > 4096) break
                        val payload = readExact(input, len) ?: break
                        if (ch == videoRtcpChannel) {
                            packetizer.parseRtcpFractionLost(payload, 0, len)?.let { loss ->
                                lastRtcpLoss.set(java.lang.Float.floatToIntBits(loss).toLong())
                            }
                        }
                        continue
                    }

                    val reqText = readRtspRequest(first, input) ?: break
                    val req = RtspSessionHandler.parseRequest(reqText) ?: continue
                    handleRequest(req)
                }
            } catch (_: Throwable) {
                // client disconnected
            } finally {
                close()
            }
        }

        private fun handleRequest(req: RtspSessionHandler.RtspRequest) {
            if (req.method != "OPTIONS" && (authUser.isNotEmpty() || authPass.isNotEmpty())) {
                if (!RtspSessionHandler.verifyBasicAuth(req.headers["authorization"], authUser, authPass)) {
                    sendResponse(
                        401, "Unauthorized", req.cseq,
                        listOf("WWW-Authenticate: Basic realm=\"CamNode\"")
                    )
                    return
                }
            }

            when (req.method) {
                "OPTIONS" -> sendResponse(
                    200, "OK", req.cseq,
                    listOf("Public: OPTIONS, DESCRIBE, SETUP, PLAY, PAUSE, GET_PARAMETER, TEARDOWN")
                )
                "DESCRIBE" -> {
                    // Wait up to 2000ms for encoder CSD so VLC ALWAYS receives valid sprop-parameter-sets
                    if (csd == null || csd?.hasRequired != true) {
                        onNeedsKeyframe()
                        awaitCsd(2000L)
                    }
                    val localIp = socket.localAddress?.hostAddress ?: "0.0.0.0"
                    val base = RtspSessionHandler.normalizeBaseUri(req.uri, localIp, port, path)
                    val sdp = SdpBuilder.build(
                        hostIp = localIp,
                        isHevc = isHevc,
                        csd = csd,
                        includeAudio = audioEnabled,
                        audioCsdReady = audioCsdReadyProvider(),
                        audioSampleRate = audioSampleRate,
                        audioConfigHex = audioConfigHexProvider(),
                        videoPt = packetizer.videoPayloadType,
                        audioPt = packetizer.audioPayloadType
                    )
                    val body = sdp.toByteArray(Charsets.UTF_8)
                    sendResponse(
                        200, "OK", req.cseq,
                        listOf(
                            "Content-Type: application/sdp",
                            "Content-Base: $base"
                        ),
                        body
                    )
                }
                "SETUP" -> {
                    val isAudioTrack = req.uri.contains("trackID=1") || req.uri.contains("streamid=1")
                    val setup = RtspSessionHandler.parseTransport(req.headers["transport"], isAudioTrack)
                    val ssrcHex = if (isAudioTrack) packetizer.audioSsrcHex else packetizer.videoSsrcHex

                    if (setup.isTcpInterleaved) {
                        useTcpInterleaved = true
                        if (isAudioTrack) {
                            audioRtpChannel = setup.interleavedRtp
                            audioRtcpChannel = setup.interleavedRtcp
                            audioSetup = true
                        } else {
                            videoRtpChannel = setup.interleavedRtp
                            videoRtcpChannel = setup.interleavedRtcp
                        }
                        sendResponse(
                            200, "OK", req.cseq,
                            listOf(
                                "Session: $id;timeout=60",
                                "Transport: RTP/AVP/TCP;unicast;interleaved=${setup.interleavedRtp}-${setup.interleavedRtcp};ssrc=$ssrcHex"
                            )
                        )
                    } else {
                        useTcpInterleaved = false
                        val (rtpSock, rtcpSock) = allocateUdpSocketPair()
                        if (isAudioTrack) {
                            clientAudioRtpPort = setup.clientRtpPort
                            clientAudioRtcpPort = setup.clientRtcpPort
                            udpAudioSocket = rtpSock
                            udpAudioRtcpSocket = rtcpSock
                            audioSetup = true
                        } else {
                            clientVideoRtpPort = setup.clientRtpPort
                            clientVideoRtcpPort = setup.clientRtcpPort
                            udpVideoSocket = rtpSock
                            udpVideoRtcpSocket = rtcpSock
                        }
                        sendResponse(
                            200, "OK", req.cseq,
                            listOf(
                                "Session: $id;timeout=60",
                                "Transport: RTP/AVP;unicast;client_port=${setup.clientRtpPort}-${setup.clientRtcpPort};server_port=${rtpSock.localPort}-${rtcpSock.localPort};ssrc=$ssrcHex"
                            )
                        )
                    }
                }
                "PLAY" -> {
                    val localIp = socket.localAddress?.hostAddress ?: "0.0.0.0"
                    val base = RtspSessionHandler.normalizeBaseUri(req.uri, localIp, port, path)
                    sendResponse(
                        200, "OK", req.cseq,
                        listOf(
                            "Session: $id;timeout=60",
                            "Range: npt=0.000-",
                            "RTP-Info: url=${base}trackID=0;seq=${packetizer.currentVideoSeq};rtptime=${packetizer.currentVideoRtpTs}"
                        )
                    )
                    if (isPlaying.compareAndSet(false, true)) {
                        lastKeepaliveMs.set(SystemClock.elapsedRealtime())
                        onClientCountChanged(clientCount)
                        // Immediately request IDR so VLC renders crisp video in < 300ms
                        onNeedsKeyframe()
                        startWriterThread()
                    }
                }
                "PAUSE" -> {
                    isPlaying.set(false)
                    onClientCountChanged(clientCount)
                    sendResponse(200, "OK", req.cseq, listOf("Session: $id;timeout=60"))
                }
                "GET_PARAMETER" -> {
                    lastKeepaliveMs.set(SystemClock.elapsedRealtime())
                    sendResponse(200, "OK", req.cseq, listOf("Session: $id;timeout=60"))
                }
                "TEARDOWN" -> {
                    sendResponse(200, "OK", req.cseq, listOf("Session: $id"))
                    close()
                }
                else -> sendResponse(405, "Method Not Allowed", req.cseq)
            }
        }

        private fun allocateUdpSocketPair(): Pair<DatagramSocket, DatagramSocket> {
            // Try up to 10 attempts for an RFC 3550 even RTP + odd RTCP port pair
            repeat(10) {
                val basePort = 52000 + ((sessionIdCounter.get() * 4 + it * 2) % 8000)
                val evenPort = if (basePort % 2 == 0) basePort else basePort + 1
                var s1: DatagramSocket? = null
                try {
                    s1 = DatagramSocket(evenPort)
                    val s2 = DatagramSocket(evenPort + 1)
                    s1.sendBufferSize = 262144
                    return s1 to s2
                } catch (_: Throwable) {
                    try { s1?.close() } catch (_: Throwable) {}
                }
            }
            val rtp = DatagramSocket().apply { try { sendBufferSize = 262144 } catch (_: Throwable) {} }
            val rtcp = DatagramSocket()
            return rtp to rtcp
        }

        private fun startWriterThread() {
            if (writerThread != null) return
            writerThread = Thread({ writerLoop() }, "CamNode-NetOut-$id").apply {
                isDaemon = true
                start()
            }
        }

        private fun writerLoop() {
            val header4 = ByteArray(4)
            lastSrMs = SystemClock.elapsedRealtime()
            try {
                while (!closed.get() && running.get()) {
                    val chunk = queue.poll(500L)
                    val nowMs = SystemClock.elapsedRealtime()

                    // Send RTCP Sender Report every 2 seconds
                    if (nowMs - lastSrMs >= 2000L) {
                        lastSrMs = nowMs
                        val sr = packetizer.buildVideoSenderReport(System.currentTimeMillis())
                        if (useTcpInterleaved) {
                            writeInterleaved(videoRtcpChannel, sr, sr.size, header4)
                        } else {
                            udpVideoRtcpSocket?.let { s ->
                                s.send(DatagramPacket(sr, sr.size, clientAddr, clientVideoRtcpPort))
                            }
                        }
                    }

                    if (chunk == null) continue
                    val writeStartMs = SystemClock.elapsedRealtime()
                    var chunkBytes = 0
                    try {
                        if (chunk.track == FrameBufferPool.TRACK_VIDEO) {
                            packetizer.packetizeVideo(chunk, isHevc, stapAEnabled, csd) { pkt, len ->
                                chunkBytes += len
                                if (useTcpInterleaved) {
                                    writeInterleaved(videoRtpChannel, pkt, len, header4)
                                } else {
                                    udpVideoSocket?.send(DatagramPacket(pkt, len, clientAddr, clientVideoRtpPort))
                                }
                            }
                        } else {
                            packetizer.packetizeAudioAac(chunk) { pkt, len ->
                                chunkBytes += len
                                if (useTcpInterleaved) {
                                    writeInterleaved(audioRtpChannel, pkt, len, header4)
                                } else {
                                    udpAudioSocket?.send(DatagramPacket(pkt, len, clientAddr, clientAudioRtpPort))
                                }
                            }
                        }
                        if (useTcpInterleaved) {
                            synchronized(outLock) { out.flush() }
                        }
                    } finally {
                        chunk.release()
                    }

                    val writeMs = (SystemClock.elapsedRealtime() - writeStartMs).coerceAtLeast(0L)
                    if (writeMs > 4000L) {
                        Log.w(tag, "Client $id write blocked ${writeMs}ms — disconnecting dead peer")
                        break
                    }
                    onFrameSentStats(chunkBytes, writeMs, queue.queueDepthMs)

                    val loss = java.lang.Float.intBitsToFloat(lastRtcpLoss.get().toInt())
                    val severe = abrController.onFeedback(writeMs, queue.fillRatio, loss)
                    if (severe) {
                        queue.triggerCongestionDrop()
                    }
                }
            } catch (t: Throwable) {
                Log.w(tag, "Client $id writer exited: ${t.message}")
            } finally {
                close()
            }
        }

        private fun writeInterleaved(channel: Int, data: ByteArray, length: Int, hdr: ByteArray) {
            hdr[0] = '$'.code.toByte()
            hdr[1] = channel.toByte()
            hdr[2] = ((length shr 8) and 0xFF).toByte()
            hdr[3] = (length and 0xFF).toByte()
            synchronized(outLock) {
                out.write(hdr, 0, 4)
                out.write(data, 0, length)
            }
        }

        private fun sendResponse(
            code: Int,
            reason: String,
            cseq: String,
            extraHeaders: List<String> = emptyList(),
            body: ByteArray? = null
        ) {
            val hdrBytes = RtspSessionHandler.buildResponseBytes(code, reason, cseq, extraHeaders, body)
            synchronized(outLock) {
                out.write(hdrBytes)
                if (body != null) out.write(body)
                out.flush()
            }
        }
    }

    private fun readRtspRequest(firstByte: Int, input: InputStream): String? {
        val baos = ByteArrayOutputStream(512)
        baos.write(firstByte)
        var state = 0
        while (baos.size() < 8192) {
            val b = input.read()
            if (b < 0) return null
            baos.write(b)
            when {
                state == 0 && b == '\r'.code -> state = 1
                state == 1 && b == '\n'.code -> state = 2
                state == 2 && b == '\r'.code -> state = 3
                state == 3 && b == '\n'.code -> return baos.toString("UTF-8")
                else -> state = if (b == '\r'.code) 1 else 0
            }
        }
        return null
    }

    private fun readExact(input: InputStream, len: Int): ByteArray? {
        val buf = ByteArray(len)
        var read = 0
        while (read < len) {
            val n = input.read(buf, read, len - read)
            if (n <= 0) return null
            read += n
        }
        return buf
    }
}
