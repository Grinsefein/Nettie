package com.camnode.media

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import com.camnode.camera.ResolutionCatalog
import com.camnode.model.ResolutionProfile
import com.camnode.net.FrameBufferPool
import com.camnode.service.StreamConfig
import com.camnode.service.VideoCodecType
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Hardware-probed MediaCodec H.264 / HEVC Surface encoder:
 * - Uses ResolutionCatalog alignment-safe dimensions and exact macroblock-rate AVCLevel
 * - Prefers AVCProfileMain (CABAC, no B-frames) for sharp, artifact-free video at lower bitrates
 * - Merges split SPS/PPS codec-config buffers cleanly and exposes awaitCsd() latch
 * - Enforces strictly monotonic output PTS and IDR keyframe watchdog
 * - Zero-GC chunk pooling
 */
class VideoEncoder(
    private val pool: FrameBufferPool,
    private val onParameterSets: (CsdParser.CodecParameterSets) -> Unit,
    private val onEncodedChunk: (FrameBufferPool.PacketChunk) -> Unit,
    private val onEncoderRestartNeeded: () -> Unit,
    private val onThreadStarted: (String, Int) -> Unit,
    private val onThreadStopped: (String) -> Unit
) {
    private val tag = "VideoEncoder"
    private val threadName = "VideoDrain"

    @Volatile private var codec: MediaCodec? = null
    @Volatile var inputSurface: Surface? = null
        private set
    @Volatile var negotiatedWidth: Int = 1280
        private set
    @Volatile var negotiatedHeight: Int = 720
        private set
    @Volatile var isHevc: Boolean = false
        private set
    @Volatile var currentBitrateKbps: Int = 2500
        private set
    @Volatile var parameterSets: CsdParser.CodecParameterSets? = null
        private set
    @Volatile var selectedCodecName: String = "unknown"
        private set

    @Volatile private var csdLatch = CountDownLatch(1)
    private var gopSeconds: Int = 2
    private val running = AtomicBoolean(false)
    private val syncRequested = AtomicBoolean(false)
    private val lastIdrMs = AtomicLong(0L)
    private val lastPtsNs = AtomicLong(0L)
    private val currentBitrateAtomic = AtomicInteger(2500)
    private var drainThread: Thread? = null

    fun start(
        cfg: StreamConfig,
        targetWidth: Int = cfg.width,
        targetHeight: Int = cfg.height,
        fpsCap: Int = cfg.targetFpsCap,
        bitrateKbps: Int = cfg.targetBitrateKbps
    ): Surface? {
        stop()
        parameterSets = null
        csdLatch = CountDownLatch(1)
        lastPtsNs.set(0L)
        gopSeconds = cfg.gopSeconds
        val safeFps = fpsCap.coerceIn(10, 60)
        val safeBitrate = bitrateKbps.coerceIn(250, 20_000)
        currentBitrateKbps = safeBitrate
        currentBitrateAtomic.set(safeBitrate)
        isHevc = cfg.codec == VideoCodecType.HEVC

        val info = ResolutionCatalog.selectBestEncoder(cfg.codec)
            ?: if (cfg.codec == VideoCodecType.HEVC) {
                Log.w(tag, "HEVC hardware encoder unavailable, falling back to H.264")
                isHevc = false
                ResolutionCatalog.selectBestEncoder(VideoCodecType.H264)
            } else null

        if (info == null) {
            Log.e(tag, "No suitable video encoder found")
            return null
        }

        val mime = if (isHevc) VideoCodecType.HEVC.mime else VideoCodecType.H264.mime
        selectedCodecName = info.name
        val caps = try { info.getCapabilitiesForType(mime) } catch (_: Throwable) { null }

        val (w, h) = validateAlignedSize(caps, targetWidth, targetHeight)
        negotiatedWidth = w
        negotiatedHeight = h

        val format = buildFormat(mime, caps, w, h, safeFps, safeBitrate, cfg.gopSeconds)

        val mc = try {
            MediaCodec.createByCodecName(info.name).also {
                it.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            }
        } catch (t: Throwable) {
            Log.w(tag, "Vendor codec ${info.name} failed configure (${t.message}), retrying safe fallback format")
            val fallbackFmt = MediaFormat.createVideoFormat(mime, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, safeBitrate * 1000)
                setInteger(MediaFormat.KEY_FRAME_RATE, safeFps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, cfg.gopSeconds)
            }
            try {
                MediaCodec.createEncoderByType(mime).also {
                    it.configure(fallbackFmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
            } catch (t2: Throwable) {
                Log.e(tag, "Fallback encoder configure failed for ${w}x${h}", t2)
                return null
            }
        }

        val surface = mc.createInputSurface()
        mc.start()
        codec = mc
        inputSurface = surface
        lastIdrMs.set(SystemClock.elapsedRealtime())
        running.set(true)

        drainThread = Thread({ drainLoop(mc) }, "CamNode-VideoDrain").apply {
            isDaemon = true
            start()
        }
        Log.i(tag, "Encoder started: $selectedCodecName ${w}x${h}@${safeFps}fps ${safeBitrate}kbps isHevc=$isHevc")
        return surface
    }

    /** Blocks up to timeoutMs waiting for SPS/PPS (or VPS/SPS/PPS) CSD from the active encoder. */
    fun awaitCsd(timeoutMs: Long = 2000L): Boolean {
        if (parameterSets?.hasRequired == true) return true
        return try {
            csdLatch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (_: InterruptedException) {
            false
        }
    }

    fun requestSyncFrame() {
        syncRequested.set(true)
        val mc = codec ?: return
        try {
            val bundle = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0)
            }
            mc.setParameters(bundle)
            syncRequested.set(false)
        } catch (t: Throwable) {
            Log.w(tag, "requestSyncFrame failed: ${t.message}")
        }
    }

    fun setBitrateKbps(kbps: Int) {
        val clamped = kbps.coerceIn(200, 20_000)
        if (currentBitrateAtomic.getAndSet(clamped) == clamped) return
        currentBitrateKbps = clamped
        val mc = codec ?: return
        try {
            val bundle = Bundle().apply {
                putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, clamped * 1000)
            }
            mc.setParameters(bundle)
        } catch (t: Throwable) {
            Log.w(tag, "setBitrateKbps failed: ${t.message}")
        }
    }

    fun stop() {
        running.set(false)
        val t = drainThread
        drainThread = null
        if (t != null) {
            try { t.join(1500) } catch (_: InterruptedException) {}
        }
        val mc = codec
        codec = null
        try { mc?.stop() } catch (_: Throwable) {}
        try { mc?.release() } catch (_: Throwable) {}
        try { inputSurface?.release() } catch (_: Throwable) {}
        inputSurface = null
    }

    private fun drainLoop(mc: MediaCodec) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        onThreadStarted(threadName, Process.myTid())
        val info = MediaCodec.BufferInfo()
        val watchdogMs = gopSeconds * 1000L + 500L

        try {
            while (running.get()) {
                if (syncRequested.get()) {
                    try {
                        mc.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
                        syncRequested.set(false)
                    } catch (_: Throwable) {}
                }

                val nowMs = SystemClock.elapsedRealtime()
                if (nowMs - lastIdrMs.get() > watchdogMs) {
                    lastIdrMs.set(nowMs)
                    requestSyncFrame()
                }

                val outIdx = try {
                    mc.dequeueOutputBuffer(info, 10_000L)
                } catch (ce: MediaCodec.CodecException) {
                    if (ce.isTransient) {
                        Log.w(tag, "Transient CodecException: ${ce.message}")
                        continue
                    }
                    Log.e(tag, "Fatal/recoverable CodecException: ${ce.diagnosticInfo}")
                    if (running.get()) onEncoderRestartNeeded()
                    break
                } catch (ise: IllegalStateException) {
                    if (running.get()) {
                        Log.e(tag, "IllegalStateException in drainLoop", ise)
                        onEncoderRestartNeeded()
                    }
                    break
                }

                when {
                    outIdx == MediaCodec.INFO_TRY_AGAIN_LATER -> Unit
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        extractCsdFromFormat(mc.outputFormat)
                    }
                    outIdx >= 0 -> {
                        val buf = try { mc.getOutputBuffer(outIdx) } catch (_: Throwable) { null }
                        if (buf != null && info.size > 0) {
                            val isConfig = (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0
                            if (isConfig) {
                                val prevPos = buf.position()
                                val prevLim = buf.limit()
                                val bytes = ByteArray(info.size)
                                buf.limit(info.offset + info.size)
                                buf.position(info.offset)
                                buf.get(bytes)
                                buf.limit(prevLim)
                                buf.position(prevPos)
                                updateParameterSets(CsdParser.parseCsd(isHevc, bytes, null))
                            } else {
                                var isKey = (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                                var ptsNs = info.presentationTimeUs * 1000L
                                val prevPts = lastPtsNs.get()
                                if (ptsNs <= 0L) {
                                    ptsNs = if (prevPts > 0L) prevPts + 33_333_333L else System.nanoTime()
                                } else if (prevPts > 0L && ptsNs < prevPts) {
                                    ptsNs = prevPts + 1_000_000L
                                }
                                lastPtsNs.set(ptsNs)

                                val chunk = pool.acquireAndCopy(
                                    buf, info.offset, info.size,
                                    FrameBufferPool.TRACK_VIDEO, ptsNs, isKey
                                )
                                if (chunk != null) {
                                    // Scan for inline SPS/PPS (some vendors emit them inside IDR) & verify IDR flag
                                    var inlineVps: ByteArray? = null
                                    var inlineSps: ByteArray? = null
                                    var inlinePps: ByteArray? = null
                                    CsdParser.forEachNalUnit(chunk.data, 0, chunk.length) { d, off, len ->
                                        if (len <= 0) return@forEachNalUnit
                                        val t = CsdParser.nalUnitType(isHevc, d[off])
                                        if (CsdParser.isIdrNal(isHevc, d[off])) isKey = true
                                        if (isHevc) {
                                            when (t) {
                                                32 -> inlineVps = d.copyOfRange(off, off + len)
                                                33 -> inlineSps = d.copyOfRange(off, off + len)
                                                34 -> inlinePps = d.copyOfRange(off, off + len)
                                            }
                                        } else {
                                            when (t) {
                                                7 -> inlineSps = d.copyOfRange(off, off + len)
                                                8 -> inlinePps = d.copyOfRange(off, off + len)
                                            }
                                        }
                                    }
                                    if (inlineSps != null || inlinePps != null || inlineVps != null) {
                                        updateParameterSets(CsdParser.CodecParameterSets(isHevc, inlineVps, inlineSps, inlinePps))
                                    }
                                    chunk.isKeyFrame = isKey
                                    if (isKey) {
                                        lastIdrMs.set(SystemClock.elapsedRealtime())
                                    }
                                    try {
                                        onEncodedChunk(chunk)
                                    } finally {
                                        chunk.release()
                                    }
                                }
                            }
                        }
                        try { mc.releaseOutputBuffer(outIdx, false) } catch (_: Throwable) {}
                    }
                }
            }
        } finally {
            onThreadStopped(threadName)
        }
    }

    private fun extractCsdFromFormat(fmt: MediaFormat) {
        val csd0 = fmt.getByteBuffer("csd-0")?.let { bb ->
            val dup = bb.duplicate()
            ByteArray(dup.remaining()).also { dup.get(it) }
        }
        val csd1 = fmt.getByteBuffer("csd-1")?.let { bb ->
            val dup = bb.duplicate()
            ByteArray(dup.remaining()).also { dup.get(it) }
        }
        updateParameterSets(CsdParser.parseCsd(isHevc, csd0, csd1))
    }

    private fun updateParameterSets(incoming: CsdParser.CodecParameterSets) {
        val prev = parameterSets
        val merged = if (prev != null && prev.isHevc == incoming.isHevc) prev.merge(incoming) else incoming
        if (merged.hasRequired) {
            val changed = prev?.profileLevelIdHex != merged.profileLevelIdHex ||
                !(prev?.sps?.contentEquals(merged.sps) ?: false) ||
                !(prev?.pps?.contentEquals(merged.pps) ?: false)
            parameterSets = merged
            csdLatch.countDown()
            if (changed) {
                onParameterSets(merged)
                Log.i(tag, "CSD ready (${if (isHevc) "HEVC" else "H.264"}) profile=${merged.profileLevelIdHex}")
            }
        } else {
            parameterSets = merged
        }
    }

    private fun validateAlignedSize(
        caps: MediaCodecInfo.CodecCapabilities?,
        reqW: Int,
        reqH: Int
    ): Pair<Int, Int> {
        val vcaps = caps?.videoCapabilities ?: return reqW to reqH
        val wAlign = vcaps.widthAlignment.coerceAtLeast(2)
        val hAlign = vcaps.heightAlignment.coerceAtLeast(2)
        val alignedW = (reqW / wAlign) * wAlign
        val alignedH = (reqH / hAlign) * hAlign
        if (alignedW >= 160 && alignedH >= 120 && try { vcaps.isSizeSupported(alignedW, alignedH) } catch (_: Throwable) { false }) {
            return alignedW to alignedH
        }
        if (try { vcaps.isSizeSupported(reqW, reqH) } catch (_: Throwable) { false }) {
            return reqW to reqH
        }
        val isPortrait = reqH > reqW
        for ((lw, lh) in StreamConfig.SUPPORTED_RESOLUTIONS) {
            val cw = if (isPortrait) lh else lw
            val ch = if (isPortrait) lw else lh
            if (cw <= reqW && ch <= reqH && try { vcaps.isSizeSupported(cw, ch) } catch (_: Throwable) { false }) {
                return cw to ch
            }
        }
        return if (isPortrait) 480 to 640 else 640 to 480
    }

    private fun buildFormat(
        mime: String,
        caps: MediaCodecInfo.CodecCapabilities?,
        w: Int,
        h: Int,
        fps: Int,
        bitrateKbps: Int,
        gopSec: Int
    ): MediaFormat {
        val fmt = MediaFormat.createVideoFormat(mime, w, h)
        fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
        fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrateKbps * 1000)
        fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps)
        fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, gopSec)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            fmt.setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            fmt.setInteger(MediaFormat.KEY_LATENCY, 1)
        }
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0) // Realtime priority

        // Prefer CBR for predictable network pacing; fallback to VBR if CBR unavailable
        val encCaps = caps?.encoderCapabilities
        if (encCaps != null) {
            if (encCaps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
                fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
            } else if (encCaps.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)) {
                fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR)
            }
        }

        // Exact macroblock-rate AVCLevel + prefer Main profile (CABAC, dramatically fewer blocking artifacts!)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O && mime == VideoCodecType.H264.mime) {
            val profiles = caps?.profileLevels
            if (profiles != null) {
                val targetLevel = ResolutionProfile.computeRequiredAvcLevel(w, h, fps)
                val match =
                    profiles.filter {
                        it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileMain && it.level >= targetLevel
                    }.minByOrNull { it.level }
                        ?: profiles.filter {
                            it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileConstrainedBaseline && it.level >= targetLevel
                        }.minByOrNull { it.level }
                        ?: profiles.filter {
                            it.profile == MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline && it.level >= targetLevel
                        }.minByOrNull { it.level }
                if (match != null) {
                    fmt.setInteger(MediaFormat.KEY_PROFILE, match.profile)
                    fmt.setInteger(MediaFormat.KEY_LEVEL, match.level)
                }
            }
        }
        return fmt
    }
}
