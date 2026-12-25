package com.camnode.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraAccessException
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import android.util.Log
import android.util.Range
import android.view.Surface
import com.camnode.service.FocusMode
import com.camnode.service.FpsMode
import com.camnode.service.LensChoice
import com.camnode.service.StreamConfig
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Single-writer Camera2 state machine on dedicated CameraThread.
 * - Direct zero-EGL or GL passthrough surface targeting
 * - HAL-validated JPEG snapshot/MJPEG ImageReader (with graceful fallback on constrained 4K sessions)
 * - Low-light AE target FPS ranges capped to the active resolution's true max FPS
 * - Accurate JPEG_ORIENTATION synced to active device orientation
 * - Eviction/HAL crash auto-recovery
 */
class Camera2Controller(
    context: Context,
    private val onStateChanged: (String) -> Unit,
    private val onFrameCaptured: (Long) -> Unit,
    private val onThreadStarted: (String, Int) -> Unit,
    private val onThreadStopped: (String) -> Unit
) {
    private val tag = "Camera2Controller"
    private val threadName = "Camera"
    private val cameraManager = context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager

    private var cameraThread: HandlerThread? = null
    private var cameraHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var requestBuilder: CaptureRequest.Builder? = null
    private var activeCameraId: String? = null
    private var characteristics: CameraCharacteristics? = null

    private var encoderTargetSurface: Surface? = null
    private var previewSurface: Surface? = null
    private var snapshotReader: ImageReader? = null
    private var snapshotSizeKey: String = ""

    private var config: StreamConfig = StreamConfig()
    private val running = AtomicBoolean(false)
    private val afLockPending = AtomicBoolean(false)
    private val retryScheduled = AtomicBoolean(false)
    private val sessionFallbackWithoutJpeg = AtomicBoolean(false)

    @Volatile var clockOffsetNs: Long = 0L
        private set
    @Volatile var sensorOrientationDeg: Int = 90
        private set
    @Volatile var isFrontLens: Boolean = false
        private set
    @Volatile var activeJpegOrientationDeg: Int = 90
        private set
    @Volatile var resolutionMaxFps: Int = 30
        private set
    @Volatile private var currentFpsCapOverride: Int? = null
    @Volatile private var currentTorch: Boolean = false
    @Volatile private var currentExposureEv: Int = 0
    @Volatile private var currentFocusMode: FocusMode = FocusMode.INFINITY

    private val pendingSnapshotLatch = AtomicReference<CountDownLatch?>(null)
    private val pendingSnapshotBytes = AtomicReference<ByteArray?>(null)
    private val mjpegStreamingActive = AtomicBoolean(false)
    @Volatile var onMjpegFrame: ((ByteArray) -> Unit)? = null
    @Volatile private var lastMjpegEmitMs = 0L

    fun startThread() {
        if (cameraThread != null) return
        val thread = HandlerThread("CamNode-Camera", Process.THREAD_PRIORITY_URGENT_DISPLAY)
        thread.start()
        cameraThread = thread
        cameraHandler = Handler(thread.looper).also { h ->
            h.post { onThreadStarted(threadName, Process.myTid()) }
        }
    }

    fun stopThread() {
        val h = cameraHandler
        val t = cameraThread
        if (h != null && t != null) {
            val latch = CountDownLatch(1)
            h.post {
                closeInternal()
                onThreadStopped(threadName)
                latch.countDown()
            }
            latch.await(2, TimeUnit.SECONDS)
            t.quitSafely()
        }
        cameraHandler = null
        cameraThread = null
    }

    /** Queries sensor orientation, facing, and clock offset for a lens before creating GL/encoder. */
    fun probeLensInfo(lens: LensChoice): Triple<Int, Boolean, Long> {
        val id = selectCameraId(lens) ?: return Triple(90, lens == LensChoice.FRONT, 0L)
        return try {
            val chars = cameraManager.getCameraCharacteristics(id)
            val sensorDeg = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            val front = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            val source = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
            val offset = if (source == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) {
                SystemClock.elapsedRealtimeNanos() - System.nanoTime()
            } else {
                0L
            }
            sensorOrientationDeg = sensorDeg
            isFrontLens = front
            clockOffsetNs = offset
            Triple(sensorDeg, front, offset)
        } catch (_: Throwable) {
            Triple(90, lens == LensChoice.FRONT, 0L)
        }
    }

    fun setActiveJpegOrientation(netRotationCw: Int) {
        activeJpegOrientationDeg = ((netRotationCw % 360) + 360) % 360
        cameraHandler?.post {
            val builder = requestBuilder ?: return@post
            if (mjpegStreamingActive.get()) {
                builder.set(CaptureRequest.JPEG_ORIENTATION, activeJpegOrientationDeg)
                pushRepeatingRequest()
            }
        }
    }

    fun openAndStart(
        cfg: StreamConfig,
        maxFpsForResolution: Int,
        jpegOrientationDeg: Int,
        encoderSurface: Surface,
        preview: Surface?
    ) {
        startThread()
        config = cfg
        resolutionMaxFps = maxFpsForResolution.coerceIn(10, 60)
        activeJpegOrientationDeg = ((jpegOrientationDeg % 360) + 360) % 360
        currentTorch = cfg.torchEnabled
        currentExposureEv = cfg.exposureEv
        currentFocusMode = cfg.focusMode
        encoderTargetSurface = encoderSurface
        previewSurface = preview
        sessionFallbackWithoutJpeg.set(false)
        running.set(true)
        cameraHandler?.post { openCameraInternal() }
    }

    /** Rebuilds the capture session cleanly when encoder surface or preview surface changes. */
    fun updateTargets(encoderSurface: Surface?, preview: Surface?) {
        encoderTargetSurface = encoderSurface
        previewSurface = preview
        if (!running.get()) return
        cameraHandler?.post {
            if (cameraDevice != null && encoderTargetSurface != null) {
                createCaptureSessionInternal()
            }
        }
    }

    fun setPreviewSurface(preview: Surface?) {
        if (previewSurface === preview) return
        previewSurface = preview
        if (!running.get()) return
        cameraHandler?.post {
            if (cameraDevice != null && encoderTargetSurface != null) {
                createCaptureSessionInternal()
            }
        }
    }

    fun setTorch(on: Boolean) {
        currentTorch = on
        cameraHandler?.post {
            val builder = requestBuilder ?: return@post
            val chars = characteristics ?: return@post
            val hasFlash = chars.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            if (!hasFlash) return@post
            builder.set(
                CaptureRequest.FLASH_MODE,
                if (on) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
            )
            pushRepeatingRequest()
        }
    }

    fun setExposureEv(ev: Int) {
        currentExposureEv = ev
        cameraHandler?.post {
            val builder = requestBuilder ?: return@post
            val range = characteristics?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: return@post
            val clamped = ev.coerceIn(range.lower, range.upper)
            builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, clamped)
            pushRepeatingRequest()
        }
    }

    fun setFocusMode(mode: FocusMode) {
        currentFocusMode = mode
        cameraHandler?.post {
            val builder = requestBuilder ?: return@post
            applyFocusMode(builder, mode)
            if (mode == FocusMode.LOCK) {
                afLockPending.set(true)
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_START)
                try {
                    captureSession?.capture(builder.build(), captureCallback, cameraHandler)
                } catch (t: Throwable) {
                    Log.w(tag, "AF lock capture failed: ${t.message}")
                }
                builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
            } else {
                afLockPending.set(false)
                pushRepeatingRequest()
            }
        }
    }

    fun setThermalFpsCap(fpsCap: Int?) {
        currentFpsCapOverride = fpsCap
        cameraHandler?.post {
            val builder = requestBuilder ?: return@post
            applyFpsRange(builder)
            pushRepeatingRequest()
        }
    }

    /** Dynamically adds/removes the JPEG ImageReader from the repeating request (no session recreate!). */
    fun setMjpegStreamingEnabled(enabled: Boolean) {
        if (mjpegStreamingActive.getAndSet(enabled) == enabled) return
        cameraHandler?.post {
            if (sessionFallbackWithoutJpeg.get()) return@post
            val builder = requestBuilder ?: return@post
            val reader = snapshotReader ?: return@post
            val surf = reader.surface
            if (!surf.isValid) return@post
            if (enabled) {
                builder.addTarget(surf)
                builder.set(CaptureRequest.JPEG_QUALITY, 72.toByte())
                builder.set(CaptureRequest.JPEG_ORIENTATION, activeJpegOrientationDeg)
            } else {
                builder.removeTarget(surf)
            }
            pushRepeatingRequest()
        }
    }

    fun captureSnapshotJpeg(timeoutMs: Long = 2500L): ByteArray? {
        if (!running.get() || cameraDevice == null || captureSession == null || sessionFallbackWithoutJpeg.get()) {
            return null
        }
        val latch = CountDownLatch(1)
        pendingSnapshotBytes.set(null)
        pendingSnapshotLatch.set(latch)

        cameraHandler?.post {
            try {
                val reader = snapshotReader
                val dev = cameraDevice
                val session = captureSession
                if (reader == null || dev == null || session == null) {
                    latch.countDown()
                    return@post
                }
                val snapReq = dev.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(reader.surface)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    set(CaptureRequest.JPEG_QUALITY, 82.toByte())
                    set(CaptureRequest.JPEG_ORIENTATION, activeJpegOrientationDeg)
                }
                session.capture(snapReq.build(), null, cameraHandler)
            } catch (t: Throwable) {
                Log.w(tag, "Snapshot capture failed: ${t.message}")
                pendingSnapshotLatch.getAndSet(null)?.countDown()
            }
        }

        val ok = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        pendingSnapshotLatch.set(null)
        return if (ok) pendingSnapshotBytes.getAndSet(null) else null
    }

    fun forceReopen() {
        if (!running.get()) return
        Log.w(tag, "Watchdog forcing Camera2 reopen")
        onStateChanged("RECOVERING")
        cameraHandler?.post {
            closeInternal()
            scheduleRetry(1500L)
        }
    }

    fun stop() {
        running.set(false)
        retryScheduled.set(false)
        val h = cameraHandler
        if (h != null) {
            val latch = CountDownLatch(1)
            h.post {
                closeInternal()
                onStateChanged("IDLE")
                latch.countDown()
            }
            latch.await(2, TimeUnit.SECONDS)
        } else {
            closeInternal()
            onStateChanged("IDLE")
        }
    }

    private fun selectCameraId(lens: LensChoice): String? {
        val desiredFacing = if (lens == LensChoice.FRONT) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        return try {
            val ids = cameraManager.cameraIdList
            ids.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == desiredFacing
            } ?: ids.firstOrNull()
        } catch (t: Throwable) {
            Log.e(tag, "Failed enumerating cameras", t)
            null
        }
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal() {
        if (!running.get()) return
        val id = selectCameraId(config.lens)
        if (id == null) {
            onStateChanged("ERROR")
            return
        }
        activeCameraId = id
        try {
            val chars = cameraManager.getCameraCharacteristics(id)
            characteristics = chars
            sensorOrientationDeg = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            isFrontLens = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            val source = chars.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)
            clockOffsetNs = if (source == CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME) {
                SystemClock.elapsedRealtimeNanos() - System.nanoTime()
            } else {
                0L
            }

            onStateChanged("OPENING")
            cameraManager.openCamera(id, deviceStateCallback, cameraHandler)
        } catch (e: CameraAccessException) {
            Log.w(tag, "CameraAccessException: ${e.message}")
            onStateChanged("RECOVERING")
            scheduleRetry(2500L)
        } catch (e: SecurityException) {
            Log.e(tag, "Missing CAMERA permission", e)
            onStateChanged("NO_PERM")
        } catch (t: Throwable) {
            Log.w(tag, "openCamera error: ${t.message}")
            onStateChanged("RECOVERING")
            scheduleRetry(2500L)
        }
    }

    private val deviceStateCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if (!running.get()) {
                camera.close()
                return
            }
            cameraDevice = camera
            retryScheduled.set(false)
            createCaptureSessionInternal()
        }

        override fun onDisconnected(camera: CameraDevice) {
            Log.w(tag, "Camera disconnected / evicted")
            camera.close()
            if (cameraDevice === camera) cameraDevice = null
            captureSession = null
            onStateChanged("RECOVERING")
            if (running.get()) scheduleRetry(2500L)
        }

        override fun onError(camera: CameraDevice, error: Int) {
            Log.e(tag, "CameraDevice onError=$error")
            camera.close()
            if (cameraDevice === camera) cameraDevice = null
            captureSession = null
            onStateChanged("RECOVERING")
            if (running.get()) scheduleRetry(2500L)
        }
    }

    private fun ensureSnapshotReader() {
        if (sessionFallbackWithoutJpeg.get()) return
        val jpegSize = ResolutionCatalog.pickSafeJpegSize(characteristics, config.width, config.height, maxWidth = 960)
        val key = "${jpegSize.width}x${jpegSize.height}"
        if (snapshotReader != null && snapshotSizeKey == key) return
        try { snapshotReader?.close() } catch (_: Throwable) {}
        snapshotSizeKey = key
        snapshotReader = ImageReader.newInstance(
            jpegSize.width,
            jpegSize.height,
            ImageFormat.JPEG,
            2
        ).also { reader ->
            reader.setOnImageAvailableListener({ r ->
                val img = try { r.acquireLatestImage() } catch (_: Throwable) { null }
                if (img != null) {
                    try {
                        val wantSnap = pendingSnapshotLatch.get() != null
                        val now = SystemClock.elapsedRealtime()
                        val wantMjpeg = mjpegStreamingActive.get() && (now - lastMjpegEmitMs >= 90L)
                        if (wantSnap || wantMjpeg) {
                            val buf = img.planes[0].buffer
                            val bytes = ByteArray(buf.remaining())
                            buf.get(bytes)
                            if (wantSnap) {
                                pendingSnapshotBytes.set(bytes)
                            }
                            if (wantMjpeg) {
                                lastMjpegEmitMs = now
                                onMjpegFrame?.invoke(bytes)
                            }
                        }
                    } finally {
                        img.close()
                        pendingSnapshotLatch.getAndSet(null)?.countDown()
                    }
                }
            }, cameraHandler)
        }
    }

    private fun createCaptureSessionInternal() {
        val dev = cameraDevice ?: return
        val encSurface = encoderTargetSurface ?: return
        if (!encSurface.isValid) {
            Log.w(tag, "Encoder surface invalid, waiting for rebind")
            return
        }

        try {
            captureSession?.close()
            captureSession = null

            val includeJpeg = !sessionFallbackWithoutJpeg.get()
            if (includeJpeg) {
                ensureSnapshotReader()
            } else {
                try { snapshotReader?.close() } catch (_: Throwable) {}
                snapshotReader = null
                snapshotSizeKey = ""
            }

            val targets = ArrayList<Surface>(3)
            targets.add(encSurface)
            val prev = previewSurface
            if (prev != null && prev.isValid) {
                targets.add(prev)
            }
            if (includeJpeg) {
                snapshotReader?.surface?.let { if (it.isValid) targets.add(it) }
            }

            val builder = dev.createCaptureRequest(CameraDevice.TEMPLATE_RECORD)
            builder.addTarget(encSurface)
            if (prev != null && prev.isValid) {
                builder.addTarget(prev)
            }
            if (includeJpeg && mjpegStreamingActive.get()) {
                snapshotReader?.surface?.let { surf ->
                    if (surf.isValid) {
                        builder.addTarget(surf)
                        builder.set(CaptureRequest.JPEG_QUALITY, 72.toByte())
                        builder.set(CaptureRequest.JPEG_ORIENTATION, activeJpegOrientationDeg)
                    }
                }
            }
            applyFpsRange(builder)
            applyFocusMode(builder, currentFocusMode)

            val chars = characteristics
            if (chars?.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true) {
                builder.set(
                    CaptureRequest.FLASH_MODE,
                    if (currentTorch) CaptureRequest.FLASH_MODE_TORCH else CaptureRequest.FLASH_MODE_OFF
                )
            }
            chars?.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.let { range ->
                builder.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, currentExposureEv.coerceIn(range.lower, range.upper))
            }
            requestBuilder = builder

            @Suppress("DEPRECATION")
            dev.createCaptureSession(targets, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(session: CameraCaptureSession) {
                    if (!running.get() || cameraDevice == null) {
                        session.close()
                        return
                    }
                    captureSession = session
                    pushRepeatingRequest()
                    onStateChanged("STREAMING")
                }

                override fun onConfigureFailed(session: CameraCaptureSession) {
                    if (includeJpeg && sessionFallbackWithoutJpeg.compareAndSet(false, true)) {
                        Log.w(tag, "CaptureSession configure failed with JPEG target (likely 4K stream limit); retrying without JPEG")
                        createCaptureSessionInternal()
                    } else if (prev != null) {
                        Log.w(tag, "CaptureSession configure failed with preview target; retrying encoder-only")
                        previewSurface = null
                        createCaptureSessionInternal()
                    } else {
                        Log.e(tag, "CaptureSession configure failed")
                        onStateChanged("RECOVERING")
                        if (running.get()) scheduleRetry(2500L)
                    }
                }
            }, cameraHandler)
        } catch (t: Throwable) {
            Log.e(tag, "createCaptureSession error", t)
            if (!sessionFallbackWithoutJpeg.getAndSet(true)) {
                createCaptureSessionInternal()
            } else {
                onStateChanged("RECOVERING")
                if (running.get()) scheduleRetry(2500L)
            }
        }
    }

    private fun pushRepeatingRequest() {
        val session = captureSession ?: return
        val builder = requestBuilder ?: return
        try {
            session.setRepeatingRequest(builder.build(), captureCallback, cameraHandler)
        } catch (t: Throwable) {
            Log.w(tag, "setRepeatingRequest failed: ${t.message}")
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult
        ) {
            val rawTs = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
            onFrameCaptured(rawTs - clockOffsetNs)

            if (afLockPending.get()) {
                val afState = result.get(CaptureResult.CONTROL_AF_STATE)
                if (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                    afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
                ) {
                    afLockPending.set(false)
                    requestBuilder?.let { b ->
                        b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        b.set(CaptureRequest.CONTROL_AF_TRIGGER, CaptureRequest.CONTROL_AF_TRIGGER_IDLE)
                        pushRepeatingRequest()
                    }
                }
            }
        }
    }

    private fun applyFpsRange(builder: CaptureRequest.Builder) {
        val ranges = characteristics?.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: return
        if (ranges.isEmpty()) return

        val resCap = resolutionMaxFps.coerceIn(10, 60)
        val overrideCap = currentFpsCapOverride
        val effCap = if (overrideCap != null) overrideCap.coerceAtMost(resCap) else resCap
        val eligible = ranges.filter { it.upper <= effCap }.ifEmpty { ranges.toList() }

        val desired: Range<Int> = when {
            overrideCap != null -> {
                eligible.maxByOrNull { it.upper * 100 - (it.upper - it.lower) } ?: ranges[0]
            }
            config.fpsMode == FpsMode.FIXED_30 -> {
                val target = effCap.coerceAtMost(30)
                eligible.firstOrNull { it.lower == target && it.upper == target }
                    ?: eligible.maxByOrNull { it.lower * 100 + it.upper }
                    ?: ranges[0]
            }
            config.fpsMode == FpsMode.FIXED_15 -> {
                eligible.firstOrNull { it.lower == 15 && it.upper == 15 }
                    ?: eligible.firstOrNull { it.upper == 15 }
                    ?: eligible.minByOrNull { it.upper }
                    ?: ranges[0]
            }
            config.fpsMode == FpsMode.LOW_LIGHT_8_24 -> {
                val targetUpper = effCap.coerceAtMost(24)
                eligible.firstOrNull { it.lower in 6..10 && it.upper in 20..targetUpper }
                    ?: eligible.filter { it.upper <= targetUpper }.minByOrNull { it.lower }
                    ?: eligible.minByOrNull { it.lower }
                    ?: ranges[0]
            }
            else -> {
                // Surveillance Auto: prefer [10, 30] or [15, 30] for crisp low-light shutter exposure
                val targetUpper = effCap.coerceAtMost(30)
                eligible.firstOrNull { it.lower in 8..12 && it.upper == targetUpper }
                    ?: eligible.firstOrNull { it.lower in 13..16 && it.upper == targetUpper }
                    ?: eligible.filter { it.upper == targetUpper }.minByOrNull { it.lower }
                    ?: eligible.maxByOrNull { it.upper }
                    ?: ranges[0]
            }
        }
        builder.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, desired)
    }

    private fun applyFocusMode(builder: CaptureRequest.Builder, mode: FocusMode) {
        val chars = characteristics ?: return
        val modes = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: return
        val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f

        when (mode) {
            FocusMode.INFINITY -> {
                if (minFocusDist > 0f && modes.contains(CaptureRequest.CONTROL_AF_MODE_OFF)) {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    builder.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0.0f)
                } else if (modes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                }
            }
            FocusMode.LOCK -> {
                if (modes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO)) {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                } else if (modes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)) {
                    builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                }
            }
            FocusMode.AUTO -> {
                when {
                    modes.contains(CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO) ->
                        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    modes.contains(CaptureRequest.CONTROL_AF_MODE_AUTO) ->
                        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    else ->
                        builder.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                }
            }
        }
    }

    private fun scheduleRetry(delayMs: Long) {
        if (!running.get()) return
        if (!retryScheduled.compareAndSet(false, true)) return
        cameraHandler?.postDelayed({
            retryScheduled.set(false)
            if (running.get() && cameraDevice == null) {
                openCameraInternal()
            }
        }, delayMs)
    }

    private fun closeInternal() {
        try {
            captureSession?.close()
            captureSession = null
            cameraDevice?.close()
            cameraDevice = null
            requestBuilder = null
            snapshotReader?.close()
            snapshotReader = null
            snapshotSizeKey = ""
        } catch (t: Throwable) {
            Log.w(tag, "Camera close error: ${t.message}")
        }
    }
}
