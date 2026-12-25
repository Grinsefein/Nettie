package com.camnode.service

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.hardware.display.DisplayManager
import android.net.wifi.WifiManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Display
import android.view.Surface
import com.camnode.camera.Camera2Controller
import com.camnode.camera.GlSurfacePipeline
import com.camnode.camera.ResolutionCatalog
import com.camnode.media.AudioPipeline
import com.camnode.media.VideoEncoder
import com.camnode.model.ResolutionProfile
import com.camnode.net.AbrController
import com.camnode.net.ControlHttpServer
import com.camnode.net.FrameBufferPool
import com.camnode.net.NetworkRouter
import com.camnode.net.RtspPushClient
import com.camnode.net.RtspServer
import com.camnode.telemetry.TelemetryCollector
import com.camnode.telemetry.ThermalTier
import com.camnode.ui.MainActivity
import com.example.R
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 24/7 headless streaming foreground service owning WakeLock, WifiLock,
 * ResolutionCatalog probing, locked orientation on start (never re-orients mid-stream),
 * Camera2/GL/MediaCodec/Audio pipelines, RTSP pull/push, HTTP API, thermal governor, and stall watchdog.
 */
class StreamForegroundService : Service() {

    inner class LocalBinder : Binder() {
        val service: StreamForegroundService get() = this@StreamForegroundService
    }

    private val tag = "StreamFGService"
    private val binder = LocalBinder()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    lateinit var bufferPool: FrameBufferPool
        private set
    lateinit var networkRouter: NetworkRouter
        private set
    lateinit var telemetry: TelemetryCollector
        private set
    lateinit var abrController: AbrController
        private set
    lateinit var cameraController: Camera2Controller
        private set
    lateinit var videoEncoder: VideoEncoder
        private set
    lateinit var rtspServer: RtspServer
        private set
    lateinit var rtspPushClient: RtspPushClient
        private set
    lateinit var httpServer: ControlHttpServer
        private set

    private var glPipeline: GlSurfacePipeline? = null
    private var audioPipeline: AudioPipeline? = null

    @Volatile var config: StreamConfig = StreamConfig()
        private set
    @Volatile var isStreaming: Boolean = false
        private set
    @Volatile var activeProfile: ResolutionProfile = ResolutionProfile(1280, 720)
        private set
    @Volatile var activeTargetDeviceRotDeg: Int = 90
        private set
    @Volatile var activeNetRotationCw: Int = 0
        private set
    @Volatile var activeEncWidth: Int = 1280
        private set
    @Volatile var activeEncHeight: Int = 720
        private set
    @Volatile var activeFitMode: AspectFitMode = AspectFitMode.CENTER_CROP
        private set
    @Volatile var activeSensorDeg: Int = 90
        private set
    @Volatile var activeIsFront: Boolean = false
        private set

    @Volatile var forceBlackoutListener: (() -> Unit)? = null
    @Volatile var detachPreviewListener: (() -> Unit)? = null
    @Volatile var orientationChangedListener: ((sensorDeg: Int, camW: Int, camH: Int, isFront: Boolean, mirrorX: Boolean) -> Unit)? = null
    @Volatile private var previewSurface: Surface? = null

    private val profileCache = HashMap<String, List<ResolutionProfile>>()
    private val encoderRestarting = AtomicBoolean(false)
    private val recyclingPipeline = AtomicBoolean(false)
    private var thermalPaused = false
    private var thermalPausedAtMs = 0L
    private var lastWatchdogFrames = 0L
    private var cooldownResumeRunnable: Runnable? = null

    private val watchdogRunnable = object : Runnable {
        override fun run() {
            if (isStreaming && !thermalPaused && !recyclingPipeline.get()) {
                val cur = telemetry.framesCaptured.sum()
                if (cur == lastWatchdogFrames) {
                    val state = telemetry.cameraState
                    if (state == "STREAMING") {
                        Log.w(tag, "Camera watchdog: 0 frames in 5s, forcing reopen")
                        cameraController.forceReopen()
                    }
                }
                lastWatchdogFrames = cur
            }
            mainHandler.postDelayed(this, 5000L)
        }
    }

    override fun onCreate() {
        super.onCreate()
        config = StreamConfig.load(this)
        createNotificationChannels()

        bufferPool = FrameBufferPool()

        networkRouter = NetworkRouter(this) { reason ->
            if (isStreaming && config.pushEnabled) {
                rtspPushClient.evictAndReconnect(reason)
            }
        }

        telemetry = TelemetryCollector(this, networkRouter) { tier ->
            mainHandler.post { applyThermalTier(tier) }
        }
        telemetry.setThermalThresholds(config.maxBatteryTempC)
        telemetry.poolSummaryProvider = { bufferPool.availableSummary() }
        telemetry.rtspUrlsProvider = { buildRtspUrls() }
        telemetry.httpUrlProvider = { buildHttpUrl() }

        abrController = AbrController(
            targetBitrateKbps = config.targetBitrateKbps,
            minBitrateKbps = config.minAbrBitrateKbps,
            onApplyBitrate = { kbps ->
                telemetry.abrTargetKbps.set(kbps)
                telemetry.abrState = abrController.stateLabel
                videoEncoder.setBitrateKbps(kbps)
            }
        )

        videoEncoder = VideoEncoder(
            pool = bufferPool,
            onParameterSets = { csd ->
                rtspServer.updateCsd(csd)
                rtspPushClient.updateCsd(csd)
            },
            onEncodedChunk = { chunk ->
                telemetry.framesEncoded.increment()
                if (chunk.isKeyFrame) telemetry.idrCount.increment()
                rtspServer.broadcastChunk(chunk)
                rtspPushClient.enqueueChunk(chunk)
            },
            onEncoderRestartNeeded = {
                mainHandler.post { restartVideoEncoderInPlace() }
            },
            onThreadStarted = { name, tid -> telemetry.registerThread(name, tid) },
            onThreadStopped = { name -> telemetry.unregisterThread(name) }
        )

        cameraController = Camera2Controller(
            context = this,
            onStateChanged = { st -> telemetry.cameraState = st },
            onFrameCaptured = { _ -> telemetry.framesCaptured.increment() },
            onThreadStarted = { name, tid -> telemetry.registerThread(name, tid) },
            onThreadStopped = { name -> telemetry.unregisterThread(name) }
        )

        rtspServer = RtspServer(
            abrController = abrController,
            onNeedsKeyframe = { videoEncoder.requestSyncFrame() },
            awaitCsd = { timeout -> videoEncoder.awaitCsd(timeout) },
            onClientCountChanged = { c ->
                telemetry.connectedClients.set(c)
                updateNotification()
            },
            onFrameSentStats = { bytes, writeMs, qDepthMs ->
                telemetry.framesSent.increment()
                telemetry.bytesSent.add(bytes.toLong())
                telemetry.lastWriteMs.set(writeMs)
                telemetry.queueDepthMs.set(qDepthMs)
                telemetry.abrState = abrController.stateLabel
            },
            onDroppedFrame = { telemetry.droppedFramesGop.increment() }
        )

        rtspPushClient = RtspPushClient(
            networkRouter = networkRouter,
            abrController = abrController,
            onNeedsKeyframe = { videoEncoder.requestSyncFrame() },
            awaitCsd = { timeout -> videoEncoder.awaitCsd(timeout) },
            onStateChanged = { st -> telemetry.pushState = st },
            onFrameSentStats = { bytes, writeMs, qDepthMs ->
                telemetry.framesSent.increment()
                telemetry.bytesSent.add(bytes.toLong())
                telemetry.lastWriteMs.set(writeMs)
                telemetry.queueDepthMs.set(qDepthMs)
                telemetry.abrState = abrController.stateLabel
            },
            onDroppedFrame = { telemetry.droppedFramesGop.increment() }
        )

        httpServer = ControlHttpServer(
            telemetry = telemetry,
            onTorch = { on -> mainHandler.post { setTorch(on) } },
            onBitrate = { kbps -> mainHandler.post { setTargetBitrate(kbps) } },
            onExposure = { ev -> mainHandler.post { setExposureEv(ev) } },
            onFocus = { mode -> mainHandler.post { setFocusMode(mode) } },
            onKeyframe = { videoEncoder.requestSyncFrame() },
            onStreamAction = { action ->
                mainHandler.post {
                    when (action) {
                        "start" -> startStreaming()
                        "stop" -> stopStreaming()
                        "restart" -> recyclePipelineAtomic()
                    }
                }
            },
            onSnapshot = { cameraController.captureSnapshotJpeg() },
            onMjpegViewerCountChanged = { count ->
                telemetry.webViewers.set(count)
                cameraController.setMjpegStreamingEnabled(count > 0 && isStreaming)
            },
            onResolutionsJson = { buildResolutionsJson() },
            onApplyConfigQuery = { query -> handleHttpConfigUpdate(query) }
        )
        cameraController.onMjpegFrame = { jpg -> httpServer.pushMjpegFrame(jpg) }

        networkRouter.start(config.networkPolicy, config.pinnedInterfaceName)
        telemetry.start()
        httpServer.configure(config.httpPort, config.httpBindAddress, config.httpAuthToken)
        httpServer.start()
        mainHandler.postDelayed(watchdogRunnable, 5000L)
    }

    override fun onBind(intent: Intent?): IBinder = binder

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startStreaming()
            ACTION_STOP -> {
                stopStreaming()
                StreamConfig.setDesiredStreaming(this, false)
                stopSelf()
            }
            ACTION_KEYFRAME -> videoEncoder.requestSyncFrame()
            ACTION_RESTART -> recyclePipelineAtomic()
            null -> {
                if (StreamConfig.load(this).desiredStreaming) {
                    startStreaming()
                }
            }
        }
        return START_STICKY
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
            Log.w(tag, "TRIM_MEMORY_RUNNING_CRITICAL ($level): shedding OSD, preview & pool reserve")
            glPipeline?.setOsdEnabled(false)
            bufferPool.shrinkToReserve()
            detachPreviewListener?.invoke()
            cameraController.setPreviewSurface(null)
        }
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(watchdogRunnable)
        cooldownResumeRunnable?.let { mainHandler.removeCallbacks(it) }
        stopStreaming()
        httpServer.stop()
        telemetry.stop()
        networkRouter.stop()
        cameraController.stopThread()
        releaseLocks()
        super.onDestroy()
    }

    /** Returns validated Camera2 ∩ MediaCodec resolution profiles for the given lens & codec. */
    fun getSupportedProfiles(lens: LensChoice = config.lens, codec: VideoCodecType = config.codec): List<ResolutionProfile> {
        val key = "${lens.name}_${codec.name}"
        synchronized(profileCache) {
            profileCache[key]?.let { return it }
        }
        val probed = ResolutionCatalog.probeProfiles(this, lens, codec)
        synchronized(profileCache) {
            profileCache[key] = probed
        }
        return probed
    }

    fun startStreaming() {
        if (isStreaming) return
        if (!hasCameraPermission()) {
            telemetry.cameraState = "NO_PERM"
            Log.w(tag, "Cannot start streaming without CAMERA permission")
            return
        }

        config = StreamConfig.load(this)
        StreamConfig.setDesiredStreaming(this, true)
        promoteToForeground()
        acquireLocks()
        bufferPool.restoreNormalMode()

        activeTargetDeviceRotDeg = resolveInitialTargetDeviceRotation(config.orientationMode)
        if (!startMediaPipelineLocked()) {
            telemetry.cameraState = "ENC_ERR"
            return
        }

        val activeCfg = config.copy(audioEnabled = audioPipeline != null)
        rtspServer.configure(
            cfg = activeCfg,
            audioCfgHexProvider = { audioPipeline?.audioSpecificConfigHex ?: "" },
            audioReadyProvider = { audioPipeline?.csdReady == true }
        )
        rtspServer.start()

        rtspPushClient.configure(
            cfg = activeCfg,
            audioCfgHexProvider = { audioPipeline?.audioSpecificConfigHex ?: "" },
            audioReadyProvider = { audioPipeline?.csdReady == true }
        )
        if (config.pushEnabled && config.pushUrl.isNotBlank()) {
            rtspPushClient.start()
        } else {
            telemetry.pushState = "OFF"
        }

        isStreaming = true
        thermalPaused = false
        lastWatchdogFrames = telemetry.framesCaptured.sum()
        if (httpServer.webViewerCount > 0) {
            cameraController.setMjpegStreamingEnabled(true)
        }
        telemetry.markStreamStarted()
        updateNotification()
    }

    /**
     * Resolves profile, exact orientation math, portrait swap vs pillarbox fallback,
     * and Direct Bypass vs GL Passthrough path. Starts Audio, VideoEncoder, GL, and Camera2.
     */
    private fun startMediaPipelineLocked(): Boolean {
        val profiles = getSupportedProfiles(config.lens, config.codec)
        val profile = ResolutionCatalog.resolveProfile(profiles, config.width, config.height)
        activeProfile = profile

        val (sensorDeg, isFront, clockOffsetNs) = cameraController.probeLensInfo(config.lens)
        activeSensorDeg = sensorDeg
        activeIsFront = isFront

        val netRotCw = computeNetRotationCw(sensorDeg, isFront, activeTargetDeviceRotDeg)
        activeNetRotationCw = netRotCw

        val wantsPortraitSwap = (netRotCw == 90 || netRotCw == 270)
        val encW: Int
        val encH: Int
        val effFit: AspectFitMode
        if (wantsPortraitSwap) {
            if (profile.supportsNativePortrait) {
                encW = profile.height
                encH = profile.width
                effFit = config.aspectFitMode
            } else {
                // Rare legacy SoC rejects portrait dims -> pillarbox upright inside landscape!
                encW = profile.width
                encH = profile.height
                effFit = AspectFitMode.FIT_CENTER
            }
        } else {
            encW = profile.width
            encH = profile.height
            effFit = config.aspectFitMode
        }
        activeEncWidth = encW
        activeEncHeight = encH
        activeFitMode = effFit

        val mirrorX = config.effectiveMirrorX
        // Direct bypass only when raw back-camera sensor matches target orientation with zero GL overlays/mirroring
        val useDirect = netRotCw == 0 &&
            !isFront &&
            !config.glOsdEnabled &&
            !mirrorX &&
            profile.cameraWidth == encW &&
            profile.cameraHeight == encH &&
            effFit == AspectFitMode.CENTER_CROP

        val effFpsCap = config.targetFpsCap.coerceAtMost(profile.maxFps)
        val effBitrate = config.targetBitrateKbps.coerceIn(250, 20_000)

        abrController.setUserTarget(effBitrate)
        abrController.setMinFloor(config.minAbrBitrateKbps)
        telemetry.abrTargetKbps.set(effBitrate)
        telemetry.pipelineMode = if (useDirect) "DIRECT" else "GL(${netRotCw}°)"

        val audioGranted = hasAudioPermission()
        if (config.audioEnabled && audioGranted && audioPipeline == null) {
            val ap = AudioPipeline(
                pool = bufferPool,
                sampleRate = config.audioSampleRate,
                bitrateBps = config.audioBitrateBps,
                onEncodedAudio = { chunk ->
                    rtspServer.broadcastChunk(chunk)
                    rtspPushClient.enqueueChunk(chunk)
                },
                onThreadStarted = { name, tid -> telemetry.registerThread(name, tid) },
                onThreadStopped = { name -> telemetry.unregisterThread(name) }
            )
            if (ap.start()) {
                audioPipeline = ap
            }
        }

        val encoderInputSurface = videoEncoder.start(
            cfg = config,
            targetWidth = encW,
            targetHeight = encH,
            fpsCap = effFpsCap,
            bitrateKbps = effBitrate
        ) ?: return false

        activeEncWidth = videoEncoder.negotiatedWidth
        activeEncHeight = videoEncoder.negotiatedHeight
        telemetry.resolutionLabel = "${activeEncWidth}x${activeEncHeight}"
        telemetry.codecLabel = if (videoEncoder.isHevc) "H.265 / HEVC" else "H.264 / AVC"

        val cameraTargetSurface: Surface = if (!useDirect) {
            val gl = GlSurfacePipeline(
                camWidth = profile.cameraWidth,
                camHeight = profile.cameraHeight,
                encWidth = activeEncWidth,
                encHeight = activeEncHeight,
                sensorOrientationDeg = sensorDeg,
                isFront = isFront,
                targetDeviceRotDeg = activeTargetDeviceRotDeg,
                initialMirrorX = mirrorX,
                initialFitMode = effFit,
                osdEnabled = config.glOsdEnabled,
                clockOffsetNs = clockOffsetNs,
                onThreadStarted = { name, tid -> telemetry.registerThread(name, tid) },
                onThreadStopped = { name -> telemetry.unregisterThread(name) },
                onFrameRendered = { _ -> },
                tempProvider = { telemetry.latestSnapshot.batteryTempC }
            )
            glPipeline = gl
            gl.start(encoderInputSurface) ?: encoderInputSurface
        } else {
            encoderInputSurface
        }

        val activeCfg = config.copy(audioEnabled = audioPipeline != null)
        cameraController.openAndStart(
            cfg = activeCfg,
            maxFpsForResolution = profile.maxFps,
            jpegOrientationDeg = netRotCw,
            encoderSurface = cameraTargetSurface,
            preview = if (config.headlessBlackout) null else previewSurface
        )

        orientationChangedListener?.invoke(sensorDeg, profile.cameraWidth, profile.cameraHeight, isFront, mirrorX)
        return true
    }

    /**
     * Atomic live resolution / axis-swap recycle per blueprint:
     * 1. Pause RTSP server & disconnect pull clients so VLC reads fresh SDP cleanly
     * 2. Stop Camera2 -> Release GL -> Drain/release VideoEncoder
     * 3. Rebuild VideoEncoder -> GL -> Camera2
     * 4. Wait for first CSD (SPS/PPS) before resuming RTSP DESCRIBE acceptance
     */
    fun recyclePipelineAtomic() {
        if (!isStreaming) return
        if (!recyclingPipeline.compareAndSet(false, true)) return

        Thread({
            try {
                Log.i(tag, "Atomic pipeline recycle starting (${config.width}x${config.height} ${config.orientationMode.name})")
                rtspServer.pauseAndDisconnectForReconfigure()
                rtspServer.clearCsdForReconfigure()
                if (config.pushEnabled) {
                    rtspPushClient.evictAndReconnect("reconfigure")
                }

                cameraController.stop()
                glPipeline?.release()
                glPipeline = null
                videoEncoder.stop()

                if (!config.audioEnabled) {
                    audioPipeline?.stop()
                    audioPipeline = null
                }

                val ok = startMediaPipelineLocked()
                if (ok) {
                    // Wait for SPS/PPS so reconnecting VLC clients immediately get valid SDP
                    videoEncoder.awaitCsd(2000L)
                } else {
                    telemetry.cameraState = "ENC_ERR"
                }

                val activeCfg = config.copy(audioEnabled = audioPipeline != null)
                rtspServer.configure(
                    cfg = activeCfg,
                    audioCfgHexProvider = { audioPipeline?.audioSpecificConfigHex ?: "" },
                    audioReadyProvider = { audioPipeline?.csdReady == true }
                )
                rtspServer.resumeAfterReconfigure()
                lastWatchdogFrames = telemetry.framesCaptured.sum()
                mainHandler.post { updateNotification() }
            } finally {
                recyclingPipeline.set(false)
            }
        }, "CamNode-Recycle").apply {
            isDaemon = true
            start()
        }
    }

    fun stopStreaming() {
        if (!isStreaming && !thermalPaused) return
        isStreaming = false
        thermalPaused = false
        cooldownResumeRunnable?.let { mainHandler.removeCallbacks(it) }
        cooldownResumeRunnable = null
        telemetry.markStreamStopped()

        cameraController.setMjpegStreamingEnabled(false)
        cameraController.stop()
        glPipeline?.release()
        glPipeline = null
        videoEncoder.stop()
        audioPipeline?.stop()
        audioPipeline = null
        rtspPushClient.stop()
        rtspServer.stop()
        releaseLocks()
        stopForegroundCompat()
    }

    fun restartStreaming() {
        if (isStreaming) {
            recyclePipelineAtomic()
        } else {
            startStreaming()
        }
    }

    fun applyConfig(newCfg: StreamConfig, restartIfRunning: Boolean = false) {
        val old = config
        // Never re-orient a live stream (prevents cutting off / breaking VLC playback)
        val effectiveCfg = if (isStreaming && newCfg.orientationMode != old.orientationMode) {
            newCfg.copy(orientationMode = old.orientationMode)
        } else {
            newCfg
        }
        config = effectiveCfg
        StreamConfig.save(this, effectiveCfg)
        telemetry.setThermalThresholds(effectiveCfg.maxBatteryTempC)
        networkRouter.updatePolicy(effectiveCfg.networkPolicy, effectiveCfg.pinnedInterfaceName)

        if (old.httpPort != effectiveCfg.httpPort ||
            old.httpBindAddress != effectiveCfg.httpBindAddress ||
            old.httpAuthToken != effectiveCfg.httpAuthToken
        ) {
            httpServer.stop()
            httpServer.configure(effectiveCfg.httpPort, effectiveCfg.httpBindAddress, effectiveCfg.httpAuthToken)
            httpServer.start()
        }

        if (old.rtspPort != effectiveCfg.rtspPort && isStreaming) {
            stopStreaming()
            mainHandler.postDelayed({ startStreaming() }, 250L)
            return
        }

        if (restartIfRunning && isStreaming) {
            recyclePipelineAtomic()
        } else if (isStreaming) {
            abrController.setUserTarget(effectiveCfg.targetBitrateKbps)
            abrController.setMinFloor(effectiveCfg.minAbrBitrateKbps)
            cameraController.setTorch(effectiveCfg.torchEnabled)
            cameraController.setExposureEv(effectiveCfg.exposureEv)
            cameraController.setFocusMode(effectiveCfg.focusMode)
            if (old.mirrorFront != effectiveCfg.mirrorFront || old.aspectFitMode != effectiveCfg.aspectFitMode) {
                val effFit = if ((activeNetRotationCw == 90 || activeNetRotationCw == 270) && !activeProfile.supportsNativePortrait) {
                    AspectFitMode.FIT_CENTER
                } else {
                    effectiveCfg.aspectFitMode
                }
                activeFitMode = effFit
                glPipeline?.updateTransform(activeTargetDeviceRotDeg, effectiveCfg.effectiveMirrorX, effFit)
                orientationChangedListener?.invoke(
                    activeSensorDeg,
                    activeProfile.cameraWidth,
                    activeProfile.cameraHeight,
                    activeIsFront,
                    effectiveCfg.effectiveMirrorX
                )
            }
            rtspPushClient.configure(
                cfg = effectiveCfg,
                audioCfgHexProvider = { audioPipeline?.audioSpecificConfigHex ?: "" },
                audioReadyProvider = { audioPipeline?.csdReady == true }
            )
            if (effectiveCfg.pushEnabled && effectiveCfg.pushUrl.isNotBlank()) {
                rtspPushClient.start()
            } else {
                rtspPushClient.stop()
            }
        }
    }

    /** Quickly flips Back ↔ Front camera lens (keeps locked orientation). */
    fun flipLens() {
        val nextLens = if (config.lens == LensChoice.BACK) LensChoice.FRONT else LensChoice.BACK
        applyConfig(config.copy(lens = nextLens), restartIfRunning = true)
    }

    /** Cycles through explicit orientation modes. Only allowed while stream is stopped. */
    fun cycleOrientation(): OrientationMode {
        if (isStreaming) return config.orientationMode
        val next = when (config.orientationMode) {
            OrientationMode.LANDSCAPE_LEFT -> OrientationMode.PORTRAIT
            OrientationMode.PORTRAIT -> OrientationMode.LANDSCAPE_RIGHT
            OrientationMode.LANDSCAPE_RIGHT -> OrientationMode.PORTRAIT_UPSIDE_DOWN
            OrientationMode.PORTRAIT_UPSIDE_DOWN -> OrientationMode.AUTO_LOCK_ON_START
            OrientationMode.AUTO_LOCK_ON_START -> OrientationMode.LANDSCAPE_LEFT
        }
        applyConfig(config.copy(orientationMode = next), restartIfRunning = false)
        return next
    }

    fun setPreviewSurface(surface: Surface?) {
        previewSurface = surface
        if (isStreaming && !config.headlessBlackout) {
            cameraController.setPreviewSurface(surface)
        } else if (surface == null) {
            cameraController.setPreviewSurface(null)
        }
    }

    fun setHeadlessBlackout(enabled: Boolean) {
        config = config.copy(headlessBlackout = enabled)
        StreamConfig.save(this, config)
        if (isStreaming) {
            cameraController.setPreviewSurface(if (enabled) null else previewSurface)
        }
    }

    fun setTorch(on: Boolean) {
        config = config.copy(torchEnabled = on)
        StreamConfig.save(this, config)
        cameraController.setTorch(on)
    }

    fun setExposureEv(ev: Int) {
        config = config.copy(exposureEv = ev)
        StreamConfig.save(this, config)
        cameraController.setExposureEv(ev)
    }

    fun setFocusMode(mode: FocusMode) {
        config = config.copy(focusMode = mode)
        StreamConfig.save(this, config)
        cameraController.setFocusMode(mode)
    }

    fun setTargetBitrate(kbps: Int) {
        config = config.copy(targetBitrateKbps = kbps.coerceIn(250, 20_000))
        StreamConfig.save(this, config)
        abrController.setUserTarget(config.targetBitrateKbps)
    }

    fun setPushEnabled(enabled: Boolean) {
        config = config.copy(pushEnabled = enabled)
        StreamConfig.save(this, config)
        if (!isStreaming) return
        if (enabled && config.pushUrl.isNotBlank()) {
            rtspPushClient.configure(
                cfg = config,
                audioCfgHexProvider = { audioPipeline?.audioSpecificConfigHex ?: "" },
                audioReadyProvider = { audioPipeline?.csdReady == true }
            )
            rtspPushClient.start()
        } else {
            rtspPushClient.stop()
        }
    }

    fun buildRtspUrls(): List<String> {
        val ifaces = networkRouter.enumerateIpv4Interfaces()
        if (ifaces.isEmpty()) return listOf("rtsp://127.0.0.1:${config.rtspPort}${config.rtspPath}")
        return ifaces.map { "rtsp://${it.ip}:${config.rtspPort}${config.rtspPath}" }
    }

    fun buildHttpUrl(): String {
        val (_, ip) = networkRouter.getActiveNetworkInfoSnapshot()
        return "http://$ip:${config.httpPort}"
    }

    private fun buildResolutionsJson(): String {
        val profiles = getSupportedProfiles()
        val sb = StringBuilder(512).append('[')
        profiles.forEachIndexed { idx, p ->
            if (idx > 0) sb.append(',')
            sb.append("{\"width\":").append(p.width)
                .append(",\"height\":").append(p.height)
                .append(",\"camera_width\":").append(p.cameraWidth)
                .append(",\"camera_height\":").append(p.cameraHeight)
                .append(",\"max_fps\":").append(p.maxFps)
                .append(",\"native_portrait\":").append(p.supportsNativePortrait)
                .append(",\"recommended_kbps\":").append(p.recommendedBitrateKbps)
                .append(",\"label\":\"").append(p.displayLabel.replace("\"", "\\\"")).append("\"}")
        }
        return sb.append(']').toString()
    }

    private fun handleHttpConfigUpdate(query: Map<String, String>): String {
        var next = config
        var needsRecycle = false
        query["width"]?.toIntOrNull()?.let { w ->
            next = next.copy(width = w)
            needsRecycle = true
        }
        query["height"]?.toIntOrNull()?.let { h ->
            next = next.copy(height = h)
            needsRecycle = true
        }
        query["orientation"]?.let { o ->
            if (isStreaming) {
                return "{\"ok\":false,\"error\":\"Stop stream before changing orientation\"}"
            }
            next = next.copy(orientationMode = OrientationMode.fromName(o))
        }
        query["codec"]?.let { c ->
            next = next.copy(codec = VideoCodecType.fromName(c))
            needsRecycle = true
        }
        query["bitrate"]?.toIntOrNull()?.let { b ->
            next = next.copy(targetBitrateKbps = b.coerceIn(250, 20_000))
        }
        query["lens"]?.let { l ->
            next = next.copy(lens = LensChoice.fromName(l))
            needsRecycle = true
        }
        val finalCfg = next
        mainHandler.post { applyConfig(finalCfg, restartIfRunning = needsRecycle) }
        return "{\"ok\":true,\"width\":${finalCfg.width},\"height\":${finalCfg.height},\"orientation\":\"${finalCfg.orientationMode.name}\"}"
    }

    private fun resolveInitialTargetDeviceRotation(mode: OrientationMode): Int {
        return when {
            mode.targetDeviceRotDeg >= 0 -> mode.targetDeviceRotDeg
            else -> readCurrentDisplayRotationDeg()
        }
    }

    private fun readCurrentDisplayRotationDeg(): Int {
        val dm = getSystemService(DisplayManager::class.java)
        val rot = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        return when (rot) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
    }

    private fun computeNetRotationCw(sensorOrientation: Int, isFront: Boolean, targetDeviceRotDeg: Int): Int {
        return if (isFront) {
            (sensorOrientation + targetDeviceRotDeg) % 360
        } else {
            (sensorOrientation - targetDeviceRotDeg + 360) % 360
        }
    }

    private fun restartVideoEncoderInPlace() {
        if (!isStreaming || !encoderRestarting.compareAndSet(false, true)) return
        Log.w(tag, "Recreating MediaCodec in-place without dropping RTSP clients")
        try {
            val newSurface = videoEncoder.start(
                cfg = config,
                targetWidth = activeEncWidth,
                targetHeight = activeEncHeight,
                fpsCap = config.targetFpsCap.coerceAtMost(activeProfile.maxFps),
                bitrateKbps = abrController.targetKbps
            ) ?: return
            val gl = glPipeline
            if (gl != null) {
                gl.updateOutputSurface(newSurface)
            } else {
                cameraController.updateTargets(newSurface, if (config.headlessBlackout) null else previewSurface)
            }
            videoEncoder.requestSyncFrame()
        } finally {
            encoderRestarting.set(false)
        }
    }

    private fun applyThermalTier(tier: ThermalTier) {
        if (!isStreaming && !thermalPaused) return
        val snap = telemetry.latestSnapshot
        when (tier) {
            ThermalTier.NORMAL -> {
                abrController.setThermalCap(null)
                cameraController.setThermalFpsCap(null)
                if (thermalPaused) {
                    val elapsed = SystemClock.elapsedRealtime() - thermalPausedAtMs
                    val remainMs = (60_000L - elapsed).coerceAtLeast(0L)
                    if (remainMs == 0L) {
                        resumeFromThermalPause()
                    } else {
                        cooldownResumeRunnable?.let { mainHandler.removeCallbacks(it) }
                        val resume = Runnable {
                            if (thermalPaused && telemetry.latestSnapshot.thermalTier == ThermalTier.NORMAL) {
                                resumeFromThermalPause()
                            }
                        }
                        cooldownResumeRunnable = resume
                        mainHandler.postDelayed(resume, remainMs)
                    }
                }
            }
            ThermalTier.TIER1_WARN -> {
                if (thermalPaused) return
                abrController.setThermalCap((config.targetBitrateKbps * 0.6f).toInt().coerceAtLeast(350))
                cameraController.setThermalFpsCap(20)
            }
            ThermalTier.TIER2_SEVERE -> {
                if (thermalPaused) return
                // Aggressive cooling before pause: kill torch, OSD, MJPEG & preview, drop to low bitrate/fps
                abrController.setThermalCap(450)
                cameraController.setThermalFpsCap(10)
                cameraController.setTorch(false)
                cameraController.setMjpegStreamingEnabled(false)
                glPipeline?.setOsdEnabled(false)
                detachPreviewListener?.invoke()
                forceBlackoutListener?.invoke()
            }
            ThermalTier.TIER3_CRITICAL -> {
                cooldownResumeRunnable?.let { mainHandler.removeCallbacks(it) }
                cooldownResumeRunnable = null
                if (config.thermalAction == ThermalAction.STOP_STREAM) {
                    Log.e(tag, "Battery reached cutoff (${snap.batteryTempC}C) — stopping stream completely")
                    emergencyStopForHeat(
                        title = "Stream Stopped — Battery Too Hot",
                        text = "Stopped at ${snap.batteryTempC}°C to protect your battery. Wait until it cools down before restarting."
                    )
                    return
                }
                if (!thermalPaused && isStreaming) {
                    Log.e(tag, "Battery cutoff (${snap.batteryTempC}C) — pausing video/GPU/audio; text status only")
                    thermalPaused = true
                    thermalPausedAtMs = SystemClock.elapsedRealtime()
                    cameraController.setTorch(false)
                    cameraController.setMjpegStreamingEnabled(false)
                    cameraController.stop()
                    glPipeline?.release()
                    glPipeline = null
                    videoEncoder.stop()
                    audioPipeline?.stop()
                    audioPipeline = null
                    rtspPushClient.stop()
                    rtspServer.pauseAndDisconnectForReconfigure()
                    rtspServer.clearCsdForReconfigure()
                    try { wifiLock?.release() } catch (_: Throwable) {}
                    wifiLock = null
                    telemetry.cameraState = "COOLDOWN"
                    telemetry.pipelineMode = "TEXT_ONLY"
                    telemetry.markStreamStopped()
                    detachPreviewListener?.invoke()
                    forceBlackoutListener?.invoke()
                    updateNotification()
                }
            }
            ThermalTier.TIER4_EMERGENCY -> {
                Log.e(tag, "EMERGENCY battery heat (${snap.batteryTempC}C / ${snap.batteryHealth}) — full stop")
                emergencyStopForHeat(
                    title = "Emergency Stop — Battery Overheating",
                    text = "Stream halted at ${snap.batteryTempC}°C (${snap.batteryHealth}) to prevent battery damage."
                )
            }
        }
    }

    private fun resumeFromThermalPause() {
        cooldownResumeRunnable?.let { mainHandler.removeCallbacks(it) }
        cooldownResumeRunnable = null
        if (!thermalPaused) return
        if (!StreamConfig.load(this).desiredStreaming) {
            thermalPaused = false
            return
        }
        Log.i(tag, "Battery cooled (${telemetry.latestSnapshot.batteryTempC}C) — resuming stream")
        thermalPaused = false
        isStreaming = false
        startStreaming()
    }

    private fun emergencyStopForHeat(title: String, text: String) {
        StreamConfig.setDesiredStreaming(this, false)
        cameraController.setTorch(false)
        stopStreaming()
        postThermalAlertNotification(title, text)
    }

    private fun postThermalAlertNotification(title: String, text: String) {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val openIntent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val openPi = PendingIntent.getActivity(
                this, 3, openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
            )
            val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                Notification.Builder(this, CHANNEL_BOOT)
            } else {
                @Suppress("DEPRECATION")
                Notification.Builder(this)
            }
            val notif = builder
                .setSmallIcon(R.drawable.ic_stat_camnode)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(openPi)
                .setAutoCancel(true)
                .build()
            nm.notify(NOTIF_THERMAL_ID, notif)
        } catch (t: Throwable) {
            Log.w(tag, "Failed posting thermal alert notification: ${t.message}")
        }
    }

    private fun promoteToForeground() {
        val notif = buildNotification()
        val fgsType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            var type = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            if (config.audioEnabled && hasAudioPermission()) {
                type = type or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
            }
            type
        } else 0

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, fgsType)
            } else {
                startForeground(NOTIF_ID, notif)
            }
        } catch (t: Throwable) {
            Log.e(tag, "startForeground failed", t)
        }
    }

    private fun updateNotification() {
        if (!isStreaming) return
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        val openPi = PendingIntent.getActivity(
            this, 0, openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val stopIntent = Intent(this, StreamForegroundService::class.java).apply { action = ACTION_STOP }
        val stopPi = PendingIntent.getService(
            this, 1, stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val idrIntent = Intent(this, StreamForegroundService::class.java).apply { action = ACTION_KEYFRAME }
        val idrPi = PendingIntent.getService(
            this, 2, idrIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val (_, ip) = networkRouter.getActiveNetworkInfoSnapshot()
        val clients = telemetry.connectedClients.get()
        val snap = telemetry.latestSnapshot
        val title: String
        val contentText: String
        if (thermalPaused) {
            title = getString(R.string.notif_cooling_title)
            contentText = "Paused at ${snap.batteryTempC}°C (text status only) • resumes ≤ ${snap.cooldownResumeC.toInt()}°C"
        } else {
            title = getString(R.string.notif_streaming_title)
            contentText = "rtsp://$ip:${config.rtspPort}${config.rtspPath} • $clients client(s) • ${activeEncWidth}x${activeEncHeight}"
        }

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_STREAM)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setSmallIcon(R.drawable.ic_stat_camnode)
            .setContentTitle(title)
            .setContentText(contentText)
            .setContentIntent(openPi)
            .setOngoing(true)
            .addAction(0, getString(R.string.notif_action_keyframe), idrPi)
            .addAction(0, getString(R.string.notif_action_stop), stopPi)
            .build()
    }

    private fun createNotificationChannels() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val streamCh = NotificationChannel(
                CHANNEL_STREAM,
                getString(R.string.notif_channel_stream),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_stream_desc)
            }
            val bootCh = NotificationChannel(
                CHANNEL_BOOT,
                getString(R.string.notif_channel_boot),
                NotificationManager.IMPORTANCE_HIGH
            ).apply {
                description = getString(R.string.notif_channel_boot_desc)
            }
            nm.createNotificationChannel(streamCh)
            nm.createNotificationChannel(bootCh)
        }
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "CamNode:StreamWake").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            } else {
                @Suppress("DEPRECATION")
                WifiManager.WIFI_MODE_FULL_HIGH_PERF
            }
            wifiLock = wm.createWifiLock(mode, "CamNode:StreamWifi").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLocks() {
        try { wakeLock?.release() } catch (_: Throwable) {}
        wakeLock = null
        try { wifiLock?.release() } catch (_: Throwable) {}
        wifiLock = null
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    private fun hasCameraPermission(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun hasAudioPermission(): Boolean =
        checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    companion object {
        const val ACTION_START = "com.camnode.action.START"
        const val ACTION_STOP = "com.camnode.action.STOP"
        const val ACTION_RESTART = "com.camnode.action.RESTART"
        const val ACTION_KEYFRAME = "com.camnode.action.KEYFRAME"

        const val CHANNEL_STREAM = "camnode_stream"
        const val CHANNEL_BOOT = "camnode_boot"
        const val NOTIF_ID = 1001
        const val NOTIF_BOOT_ID = 1002
        const val NOTIF_THERMAL_ID = 1003
    }
}
