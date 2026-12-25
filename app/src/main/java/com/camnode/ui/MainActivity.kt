package com.camnode.ui

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.hardware.display.DisplayManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Display
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Spinner
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.camnode.model.ResolutionProfile
import com.camnode.service.AspectFitMode
import com.camnode.service.FocusMode
import com.camnode.service.FpsMode
import com.camnode.service.LensChoice
import com.camnode.service.NetworkPolicy
import com.camnode.service.OrientationMode
import com.camnode.service.StreamConfig
import com.camnode.service.StreamForegroundService
import com.camnode.service.ThermalAction
import com.camnode.service.VideoCodecType
import com.camnode.telemetry.TelemetrySnapshot
import com.camnode.telemetry.ThermalTier
import com.example.R
import kotlin.math.min
import kotlin.random.Random

/**
 * Clean, lightweight pure XML UI with upright Matrix-transformed TextureView preview,
 * 1-tap Flip Cam / Rotate controls, hardware-probed ResolutionCatalog settings,
 * and OLED Headless Blackout mode.
 */
class MainActivity : Activity(), TextureView.SurfaceTextureListener {

    private val mainHandler = Handler(Looper.getMainLooper())
    private val sb = StringBuilder(512)

    private var service: StreamForegroundService? = null
    private var bound = false
    private var listenerAttached = false
    private var previewTextureReady = false
    private var previewSurfaceObj: Surface? = null
    private var blackoutActive = false
    private var blackoutMetricsVisible = false
    private var blackoutSpotIndex = 0
    private var lastBlackoutTapMs = 0L

    private val blackoutSpots = intArrayOf(
        Gravity.TOP or Gravity.START,
        Gravity.BOTTOM or Gravity.END,
        Gravity.TOP or Gravity.END,
        Gravity.BOTTOM or Gravity.START,
        Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
    )

    private var primaryRtspUrl = "rtsp://0.0.0.0:8554/live"
    private var primaryWebUrl = "http://0.0.0.0:8080"

    private var lastStreamingUi = false
    private var lastTorchUi = false
    private var lastFocusUi: FocusMode? = null
    private var lastPushUi = false
    private var lastLensUi: LensChoice? = null
    private var lastOrientUi: OrientationMode? = null
    private var lastStatusColor = 0

    private var previewCamW = 1280
    private var previewCamH = 720
    private var previewSensorDeg = 90
    private var previewIsFront = false
    private var previewMirrorX = false

    private var colWhite = 0
    private var colTextDark = 0
    private var colTextMuted = 0
    private var colBlue = 0
    private var colGreen = 0
    private var colAmber = 0
    private var colRed = 0
    private var colBtnNeutral = 0
    private var colBtnActive = 0

    private lateinit var dashboardScroll: View
    private lateinit var dashboardContent: LinearLayout
    private lateinit var tvStatus: TextView
    private lateinit var btnGrantPerms: Button
    private lateinit var previewContainer: FrameLayout
    private lateinit var previewTexture: TextureView
    private lateinit var btnStartStop: Button
    private lateinit var btnFlipCam: Button
    private lateinit var btnRotate: Button
    private lateinit var btnTorch: Button
    private lateinit var btnFocus: Button
    private lateinit var btnPush: Button
    private lateinit var tvSummary: TextView
    private lateinit var blackoutOverlay: FrameLayout
    private lateinit var tvBlackoutLine: TextView

    private val telemetryListener: (TelemetrySnapshot) -> Unit = { snap ->
        mainHandler.post { renderTelemetry(snap) }
    }

    private val hideBlackoutMetricsRunnable = Runnable {
        if (blackoutActive) {
            blackoutMetricsVisible = false
            tvBlackoutLine.visibility = View.INVISIBLE
        }
    }

    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            val svc = (binder as StreamForegroundService.LocalBinder).service
            service = svc
            bound = true
            svc.forceBlackoutListener = { mainHandler.post { enterBlackout(true) } }
            svc.detachPreviewListener = {
                mainHandler.post {
                    previewContainer.visibility = View.GONE
                }
            }
            svc.orientationChangedListener = { sensorDeg, camW, camH, isFront, mirrorX ->
                mainHandler.post {
                    previewSensorDeg = sensorDeg
                    previewCamW = camW
                    previewCamH = camH
                    previewIsFront = isFront
                    previewMirrorX = mirrorX
                    configurePreviewTransform(previewTexture.width, previewTexture.height)
                }
            }

            if (intent.getBooleanExtra(EXTRA_AUTO_START, false) && hasCameraPerm()) {
                intent.removeExtra(EXTRA_AUTO_START)
                svc.startStreaming()
            }
            previewSensorDeg = svc.activeSensorDeg
            previewCamW = svc.activeProfile.cameraWidth
            previewCamH = svc.activeProfile.cameraHeight
            previewIsFront = svc.activeIsFront
            previewMirrorX = svc.config.effectiveMirrorX

            attachTelemetryListener()
            syncPreviewAttachment()
            syncButtonsFromConfig(force = true)
            renderTelemetry(svc.telemetry.latestSnapshot)
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            detachTelemetryListener()
            service = null
            bound = false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        colWhite = getColor(R.color.white)
        colTextDark = getColor(R.color.text_dark)
        colTextMuted = getColor(R.color.text_muted)
        colBlue = getColor(R.color.accent_blue)
        colGreen = getColor(R.color.accent_green)
        colAmber = getColor(R.color.accent_amber)
        colRed = getColor(R.color.accent_red)
        colBtnNeutral = getColor(R.color.bg_btn_neutral)
        colBtnActive = getColor(R.color.bg_active_tint)

        bindViews()
        applyWindowInsets()
        wireActions()
        updatePermissionButton()

        previewTexture.surfaceTextureListener = this

        if (StreamConfig.load(this).headlessBlackout) {
            enterBlackout(persist = false)
        }

        val svcIntent = Intent(this, StreamForegroundService::class.java)
        startService(svcIntent)
        bindService(svcIntent, connection, Context.BIND_AUTO_CREATE)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.post {
            configurePreviewTransform(previewTexture.width, previewTexture.height)
        }
    }

    override fun onResume() {
        super.onResume()
        updatePermissionButton()
        attachTelemetryListener()
        syncPreviewAttachment()
        syncButtonsFromConfig(force = true)
        service?.let { renderTelemetry(it.telemetry.latestSnapshot) }
    }

    override fun onPause() {
        detachTelemetryListener()
        service?.setPreviewSurface(null)
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacks(hideBlackoutMetricsRunnable)
        detachTelemetryListener()
        previewSurfaceObj?.release()
        previewSurfaceObj = null
        if (bound) {
            service?.forceBlackoutListener = null
            service?.detachPreviewListener = null
            service?.orientationChangedListener = null
            unbindService(connection)
            bound = false
        }
        super.onDestroy()
    }

    override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
        previewSurfaceObj?.release()
        surface.setDefaultBufferSize(previewCamW, previewCamH)
        previewSurfaceObj = Surface(surface)
        previewTextureReady = true
        configurePreviewTransform(width, height)
        syncPreviewAttachment()
    }

    override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
        configurePreviewTransform(width, height)
    }

    override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
        previewTextureReady = false
        service?.setPreviewSurface(null)
        previewSurfaceObj?.release()
        previewSurfaceObj = null
        return true
    }

    override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit

    /**
     * Exact FIT_CENTER TextureView transform so the local preview is always upright and
     * un-squished across all 4 display rotations (0°, 90°, 180°, 270°), phones (sensor 90°/270°),
     * tablets/emulators (sensor 0°/180°), and front/back lenses.
     *
     * Camera2's internal SurfaceTexture transform already orients the stream upright in ROTATION_0.
     * This matrix only compensates for the current display rotation and preserves true aspect ratio.
     */
    private fun configurePreviewTransform(viewWidth: Int, viewHeight: Int) {
        if (viewWidth <= 0 || viewHeight <= 0 || !previewTexture.isAvailable) return
        val dm = getSystemService(DisplayManager::class.java)
        val rotation = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        val matrix = Matrix()
        val viewW = viewWidth.toFloat()
        val viewH = viewHeight.toFloat()
        val centerX = viewW * 0.5f
        val centerY = viewH * 0.5f

        previewTexture.surfaceTexture?.setDefaultBufferSize(previewCamW, previewCamH)

        // Effective upright aspect ratio in ROTATION_0 after Camera2's internal SurfaceTexture transform
        val sensorSwaps = (previewSensorDeg == 90 || previewSensorDeg == 270)
        val baseW = (if (sensorSwaps) previewCamH else previewCamW).toFloat().coerceAtLeast(1f)
        val baseH = (if (sensorSwaps) previewCamW else previewCamH).toFloat().coerceAtLeast(1f)

        val rotDeg: Float
        val isQuarterTurn: Boolean
        when (rotation) {
            Surface.ROTATION_90 -> {
                rotDeg = -90f
                isQuarterTurn = true
            }
            Surface.ROTATION_270 -> {
                rotDeg = 90f
                isQuarterTurn = true
            }
            Surface.ROTATION_180 -> {
                rotDeg = 180f
                isQuarterTurn = false
            }
            else -> {
                rotDeg = 0f
                isQuarterTurn = false
            }
        }

        val rotImgW = if (isQuarterTurn) baseH else baseW
        val rotImgH = if (isQuarterTurn) baseW else baseH
        val fitScale = min(viewW / rotImgW, viewH / rotImgH)

        // Pre-scale in the unrotated texture space so that AFTER postRotate(), the drawn quad
        // has exact screen dimensions (rotImgW * fitScale) x (rotImgH * fitScale) with zero squish.
        val preScaleX = if (isQuarterTurn) (rotImgH * fitScale) / viewW else (rotImgW * fitScale) / viewW
        val preScaleY = if (isQuarterTurn) (rotImgW * fitScale) / viewH else (rotImgH * fitScale) / viewH

        matrix.setScale(preScaleX, preScaleY, centerX, centerY)
        if (rotDeg != 0f) {
            matrix.postRotate(rotDeg, centerX, centerY)
        }
        // Camera2 auto-mirrors the front SurfaceTexture; un-mirror when surveillance mirrorFront=false
        if (previewIsFront && !previewMirrorX) {
            matrix.postScale(-1f, 1f, centerX, centerY)
        }
        previewTexture.setTransform(matrix)
    }

    private fun attachTelemetryListener() {
        val svc = service ?: return
        if (!listenerAttached) {
            svc.telemetry.addListener(telemetryListener)
            listenerAttached = true
        }
    }

    private fun detachTelemetryListener() {
        if (listenerAttached) {
            service?.telemetry?.removeListener(telemetryListener)
            listenerAttached = false
        }
    }

    private fun bindViews() {
        dashboardScroll = findViewById(R.id.dashboard_scroll)
        dashboardContent = findViewById(R.id.dashboard_content)
        tvStatus = findViewById(R.id.tv_status)
        btnGrantPerms = findViewById(R.id.btn_grant_perms)
        previewContainer = findViewById(R.id.preview_container)
        previewTexture = findViewById(R.id.preview_texture)
        btnStartStop = findViewById(R.id.btn_start_stop)
        btnFlipCam = findViewById(R.id.btn_flip_cam)
        btnRotate = findViewById(R.id.btn_rotate)
        btnTorch = findViewById(R.id.btn_torch)
        btnFocus = findViewById(R.id.btn_focus)
        btnPush = findViewById(R.id.btn_push)
        tvSummary = findViewById(R.id.tv_summary)
        blackoutOverlay = findViewById(R.id.blackout_overlay)
        tvBlackoutLine = findViewById(R.id.tv_blackout_line)
    }

    private fun applyWindowInsets() {
        val root = findViewById<View>(R.id.root_container)
        val padH = (16 * resources.displayMetrics.density).toInt()
        val padT = (14 * resources.displayMetrics.density).toInt()
        val padB = (20 * resources.displayMetrics.density).toInt()
        root.setOnApplyWindowInsetsListener { _, insets ->
            val top = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(android.view.WindowInsets.Type.systemBars()).top
            } else {
                @Suppress("DEPRECATION") insets.systemWindowInsetTop
            }
            val bottom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                insets.getInsets(android.view.WindowInsets.Type.systemBars()).bottom
            } else {
                @Suppress("DEPRECATION") insets.systemWindowInsetBottom
            }
            dashboardContent.setPadding(padH, padT + top, padH, padB + bottom)
            insets
        }
    }

    private fun wireActions() {
        btnGrantPerms.setOnClickListener { requestRuntimePermissions() }

        btnStartStop.setOnClickListener {
            val svc = service ?: return@setOnClickListener
            if (svc.isStreaming) {
                svc.stopStreaming()
            } else {
                if (!hasCameraPerm()) {
                    requestRuntimePermissions()
                    return@setOnClickListener
                }
                val startIntent = Intent(this, StreamForegroundService::class.java).apply {
                    action = StreamForegroundService.ACTION_START
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(startIntent)
                } else {
                    startService(startIntent)
                }
            }
            mainHandler.postDelayed({
                syncPreviewAttachment()
                syncButtonsFromConfig(force = true)
            }, 300L)
        }

        btnFlipCam.setOnClickListener {
            val svc = service ?: return@setOnClickListener
            svc.flipLens()
            syncButtonsFromConfig(force = true)
            Toast.makeText(
                this,
                if (svc.config.lens == LensChoice.FRONT) "Switched to Front Camera" else "Switched to Back Camera",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnRotate.setOnClickListener {
            val svc = service ?: return@setOnClickListener
            if (svc.isStreaming) {
                Toast.makeText(this, "Stop stream before changing orientation", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            val next = svc.cycleOrientation()
            syncButtonsFromConfig(force = true)
            Toast.makeText(this, "Orientation: ${next.label}", Toast.LENGTH_SHORT).show()
        }

        findViewById<Button>(R.id.btn_headless).setOnClickListener { enterBlackout(persist = true) }

        blackoutOverlay.setOnClickListener {
            val now = System.currentTimeMillis()
            if (now - lastBlackoutTapMs < 450L) {
                exitBlackout()
            } else {
                lastBlackoutTapMs = now
                showBlackoutPeek()
            }
        }

        findViewById<Button>(R.id.btn_background).setOnClickListener {
            val live = service?.isStreaming == true
            Toast.makeText(
                this,
                if (live) "Running in background — stream stays live" else "Moved to background",
                Toast.LENGTH_SHORT
            ).show()
            moveTaskToBack(true)
        }

        findViewById<Button>(R.id.btn_settings).setOnClickListener { showSettingsDialog() }

        btnTorch.setOnClickListener {
            val svc = service ?: return@setOnClickListener
            svc.setTorch(!svc.config.torchEnabled)
            syncButtonsFromConfig(force = false)
        }

        btnFocus.setOnClickListener {
            val svc = service ?: return@setOnClickListener
            val next = when (svc.config.focusMode) {
                FocusMode.INFINITY -> FocusMode.LOCK
                FocusMode.LOCK -> FocusMode.AUTO
                FocusMode.AUTO -> FocusMode.INFINITY
            }
            svc.setFocusMode(next)
            syncButtonsFromConfig(force = false)
        }

        btnPush.setOnClickListener {
            val svc = service ?: return@setOnClickListener
            if (!svc.config.pushEnabled && svc.config.pushUrl.isBlank()) {
                Toast.makeText(this, "Add a Remote Push URL in Settings first", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            svc.setPushEnabled(!svc.config.pushEnabled)
            syncButtonsFromConfig(force = false)
        }

        findViewById<Button>(R.id.btn_copy_vlc).setOnClickListener {
            copyText("VLC Stream Link", primaryRtspUrl)
        }

        findViewById<Button>(R.id.btn_copy_web).setOnClickListener {
            copyText("Web Viewer Link", primaryWebUrl)
        }
    }

    private fun copyText(label: String, value: String) {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, value))
        Toast.makeText(this, "Copied: $value", Toast.LENGTH_SHORT).show()
    }

    private fun enterBlackout(persist: Boolean) {
        blackoutActive = true
        dashboardScroll.visibility = View.GONE
        blackoutOverlay.visibility = View.VISIBLE
        previewContainer.visibility = View.GONE
        if (persist) service?.setHeadlessBlackout(true)

        val lp = window.attributes
        lp.screenBrightness = 0.01f
        window.attributes = lp
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.hide(android.view.WindowInsets.Type.systemBars())
        }
        showBlackoutPeek()
    }

    /** Moves the dim metrics text to a different corner/edge and hides it completely after 6s (pure #000000). */
    private fun showBlackoutPeek() {
        val density = resources.displayMetrics.density
        val marginH = (28 * density).toInt()
        val marginV = (56 * density).toInt()
        val gravity = blackoutSpots[blackoutSpotIndex % blackoutSpots.size]
        blackoutSpotIndex = (blackoutSpotIndex + 1) % blackoutSpots.size

        val lp = (tvBlackoutLine.layoutParams as FrameLayout.LayoutParams).apply {
            this.gravity = gravity
            setMargins(marginH, marginV, marginH, marginV)
        }
        tvBlackoutLine.layoutParams = lp
        tvBlackoutLine.translationX = Random.nextInt(-18, 19).toFloat()
        tvBlackoutLine.translationY = Random.nextInt(-18, 19).toFloat()
        tvBlackoutLine.visibility = View.VISIBLE
        blackoutMetricsVisible = true
        service?.telemetry?.latestSnapshot?.let { updateBlackoutText(it) }

        mainHandler.removeCallbacks(hideBlackoutMetricsRunnable)
        mainHandler.postDelayed(hideBlackoutMetricsRunnable, 6_000L)
    }

    private fun exitBlackout() {
        blackoutActive = false
        blackoutMetricsVisible = false
        mainHandler.removeCallbacks(hideBlackoutMetricsRunnable)
        blackoutOverlay.visibility = View.GONE
        dashboardScroll.visibility = View.VISIBLE
        tvBlackoutLine.translationX = 0f
        tvBlackoutLine.translationY = 0f
        tvBlackoutLine.visibility = View.VISIBLE
        service?.setHeadlessBlackout(false)

        val lp = window.attributes
        lp.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        window.attributes = lp
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.show(android.view.WindowInsets.Type.systemBars())
        }
        syncPreviewAttachment()
    }

    private fun syncPreviewAttachment() {
        val svc = service ?: return
        val shouldShow = svc.isStreaming && !blackoutActive
        val wantVis = if (shouldShow) View.VISIBLE else View.GONE
        if (previewContainer.visibility != wantVis) {
            previewContainer.visibility = wantVis
        }
        val surf = if (shouldShow && previewTextureReady) previewSurfaceObj else null
        svc.setPreviewSurface(surf)
        if (shouldShow && previewTextureReady) {
            configurePreviewTransform(previewTexture.width, previewTexture.height)
        }
    }

    private fun syncButtonsFromConfig(force: Boolean) {
        val svc = service ?: return
        val cfg = svc.config

        val streamingChanged = lastStreamingUi != svc.isStreaming
        if (force || streamingChanged) {
            lastStreamingUi = svc.isStreaming
            if (svc.isStreaming) {
                btnStartStop.setText(R.string.btn_stop)
                btnStartStop.setBackgroundColor(colRed)
                btnStartStop.setTextColor(colWhite)
            } else {
                btnStartStop.setText(R.string.btn_start)
                btnStartStop.setBackgroundColor(colBlue)
                btnStartStop.setTextColor(colWhite)
            }
        }

        if (force || lastLensUi != cfg.lens) {
            lastLensUi = cfg.lens
            btnFlipCam.text = if (cfg.lens == LensChoice.FRONT) "Front Cam" else "Back Cam"
            btnFlipCam.setBackgroundColor(if (cfg.lens == LensChoice.FRONT) colBtnActive else colBtnNeutral)
            btnFlipCam.setTextColor(if (cfg.lens == LensChoice.FRONT) colBlue else colTextDark)
        }

        if (force || streamingChanged || lastOrientUi != cfg.orientationMode) {
            lastOrientUi = cfg.orientationMode
            btnRotate.text = when (cfg.orientationMode) {
                OrientationMode.AUTO_LOCK_ON_START -> "Lock Auto"
                OrientationMode.LANDSCAPE_LEFT -> "Land 90°"
                OrientationMode.LANDSCAPE_RIGHT -> "Land 270°"
                OrientationMode.PORTRAIT -> "Portrait"
                OrientationMode.PORTRAIT_UPSIDE_DOWN -> "Port 180°"
            }
            btnRotate.isEnabled = !svc.isStreaming
            btnRotate.alpha = if (svc.isStreaming) 0.45f else 1.0f
        }

        if (force || lastTorchUi != cfg.torchEnabled) {
            lastTorchUi = cfg.torchEnabled
            btnTorch.setText(if (cfg.torchEnabled) R.string.btn_torch_on else R.string.btn_torch_off)
            btnTorch.setBackgroundColor(if (cfg.torchEnabled) colBtnActive else colBtnNeutral)
            btnTorch.setTextColor(if (cfg.torchEnabled) colBlue else colTextDark)
        }

        if (force || lastFocusUi != cfg.focusMode) {
            lastFocusUi = cfg.focusMode
            when (cfg.focusMode) {
                FocusMode.AUTO -> {
                    btnFocus.setText(R.string.btn_af_auto)
                    btnFocus.setBackgroundColor(colBtnNeutral)
                    btnFocus.setTextColor(colTextDark)
                }
                FocusMode.LOCK -> {
                    btnFocus.setText(R.string.btn_af_lock)
                    btnFocus.setBackgroundColor(colBtnActive)
                    btnFocus.setTextColor(colBlue)
                }
                FocusMode.INFINITY -> {
                    btnFocus.setText(R.string.btn_af_inf)
                    btnFocus.setBackgroundColor(colBtnActive)
                    btnFocus.setTextColor(colBlue)
                }
            }
        }

        if (force || lastPushUi != cfg.pushEnabled) {
            lastPushUi = cfg.pushEnabled
            btnPush.setText(if (cfg.pushEnabled) R.string.btn_push_on else R.string.btn_push_off)
            btnPush.setBackgroundColor(if (cfg.pushEnabled) colBtnActive else colBtnNeutral)
            btnPush.setTextColor(if (cfg.pushEnabled) colBlue else colTextDark)
        }
    }

    private fun renderTelemetry(s: TelemetrySnapshot) {
        if (s.rtspUrls.isNotEmpty()) primaryRtspUrl = s.rtspUrls[0]
        if (s.httpUrl.isNotBlank()) primaryWebUrl = s.httpUrl

        if (blackoutActive) {
            if (blackoutMetricsVisible) {
                updateBlackoutText(s)
            }
            return
        }

        val statusLabel: String
        val statusColor: Int
        when {
            s.thermalTier == ThermalTier.TIER4_EMERGENCY -> {
                statusLabel = "Emergency stop — overheat"
                statusColor = colRed
            }
            s.cameraState == "COOLDOWN" || s.thermalTier == ThermalTier.TIER3_CRITICAL -> {
                statusLabel = "Cooling down — text only"
                statusColor = colAmber
            }
            s.thermalTier.level >= 1 -> {
                statusLabel = "Warm — throttled"
                statusColor = colAmber
            }
            s.streaming && s.cameraState == "STREAMING" -> {
                statusLabel = "● Live"
                statusColor = colGreen
            }
            s.streaming -> {
                statusLabel = "Starting..."
                statusColor = colAmber
            }
            else -> {
                statusLabel = "Ready"
                statusColor = colTextMuted
            }
        }

        tvStatus.text = statusLabel
        if (statusColor != lastStatusColor) {
            lastStatusColor = statusColor
            tvStatus.setTextColor(statusColor)
        }

        sb.setLength(0)
        sb.append("VLC / RTSP Link\n")
        if (s.rtspUrls.isEmpty()) {
            sb.append("rtsp://0.0.0.0:8554/live\n")
        } else {
            for (u in s.rtspUrls) {
                sb.append(u).append('\n')
            }
        }

        sb.append("\nWeb Browser Viewer\n")
        sb.append(primaryWebUrl).append('\n')
        sb.append("Direct image stream: ").append(primaryWebUrl).append("/stream.mjpg\n")

        sb.append("\nVideo\n")
        sb.append(s.resolutionLabel).append(" • ").append(s.codecLabel)
        sb.append(" • ").append(s.pipelineMode)
        sb.append(" • ").append(s.encodedFps.toInt()).append(" fps")
        sb.append(" • ").append(s.actualBitrateKbps).append(" kbps\n")

        sb.append("\nViewers\n")
        sb.append(s.connectedClients).append(" VLC/RTSP • ").append(s.webViewers).append(" Web")
        if (s.pushState != "OFF") sb.append(" • Push: ").append(s.pushState)
        sb.append('\n')

        sb.append("\nDevice Health\n")
        sb.append("CPU ").append(tenths(s.appCpuPercent)).append("% • ")
        sb.append("RAM ").append(s.ramRssMb.toInt()).append(" MB • ")
        sb.append(tenths(s.batteryTempC)).append("°C")
        if (s.batteryPct >= 0) {
            sb.append(" • ").append(s.batteryPct).append('%')
            if (s.batteryCharging) sb.append(" charging")
        }
        if (s.cameraState == "COOLDOWN") {
            sb.append("\nSafety pause: video/camera OFF • resumes ≤ ")
                .append(s.cooldownResumeC.toInt()).append("°C (min 60s)")
        } else if (s.thermalTier == ThermalTier.TIER4_EMERGENCY) {
            sb.append("\nEmergency stop triggered at ").append(tenths(s.batteryTempC)).append("°C")
        }
        sb.append('\n')

        sb.append("\nNetwork\n")
        sb.append(s.networkType).append(" (").append(s.activeInterface).append(") • ").append(s.activeIp)
        if (s.wifiRssiDbm != null) sb.append(" • ").append(s.wifiRssiDbm).append(" dBm")

        if (s.streaming) {
            sb.append("\n\nRunning time: ")
            appendUptime(sb, s.uptimeSec)
        }
        tvSummary.text = sb
    }

    private fun updateBlackoutText(s: TelemetrySnapshot) {
        sb.setLength(0)
        if (s.cameraState == "COOLDOWN") {
            sb.append("COOLING ").append(tenths(s.batteryTempC))
                .append("°C → resumes ≤ ").append(s.cooldownResumeC.toInt())
                .append("°C (video OFF)\n")
        } else if (s.thermalTier == ThermalTier.TIER4_EMERGENCY) {
            sb.append("OVERHEAT STOP • ").append(tenths(s.batteryTempC)).append("°C\n")
        } else {
            sb.append(if (s.streaming) "Live" else "Ready")
            sb.append(" • ").append(s.encodedFps.toInt()).append(" fps")
            sb.append(" • ").append(tenths(s.batteryTempC)).append("°C")
            sb.append(" • ").append(s.connectedClients + s.webViewers).append(" watching\n")
        }
        sb.append("Tap to peek • Double-tap to wake")
        tvBlackoutLine.text = sb
    }

    private fun tenths(v: Float): String {
        val scaled = (v * 10f).toInt()
        return "${scaled / 10}.${kotlin.math.abs(scaled % 10)}"
    }

    private fun appendUptime(out: StringBuilder, sec: Long) {
        val h = sec / 3600L
        val m = (sec % 3600L) / 60L
        val s = sec % 60L
        if (h < 10) out.append('0')
        out.append(h).append(':')
        if (m < 10) out.append('0')
        out.append(m).append(':')
        if (s < 10) out.append('0')
        out.append(s)
    }

    @SuppressLint("BatteryLife")
    private fun showSettingsDialog() {
        val svc = service ?: return
        val cfg = svc.config

        val dialog = Dialog(this, R.style.Theme_CamNode)
        dialog.setContentView(R.layout.dialog_settings)
        dialog.window?.setLayout(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT
        )

        val spLens = dialog.findViewById<Spinner>(R.id.sp_lens)
        spLens.adapter = makeSpinnerAdapter(LensChoice.entries.map { it.label })
        spLens.setSelection(cfg.lens.ordinal)

        val spCodec = dialog.findViewById<Spinner>(R.id.sp_codec)
        spCodec.adapter = makeSpinnerAdapter(VideoCodecType.entries.map { it.label })
        spCodec.setSelection(cfg.codec.ordinal)

        val spRes = dialog.findViewById<Spinner>(R.id.sp_resolution)
        val etBitrate = dialog.findViewById<EditText>(R.id.et_bitrate).apply { setText(cfg.targetBitrateKbps.toString()) }
        var probedProfiles: List<ResolutionProfile> = svc.getSupportedProfiles(cfg.lens, cfg.codec)
        var suppressBitrateAutoUpdate = true

        fun reloadResolutionSpinner(preferredW: Int, preferredH: Int) {
            val selLens = LensChoice.entries[spLens.selectedItemPosition]
            val selCodec = VideoCodecType.entries[spCodec.selectedItemPosition]
            probedProfiles = svc.getSupportedProfiles(selLens, selCodec)
            spRes.adapter = makeSpinnerAdapter(probedProfiles.map { it.displayLabel })
            val idx = probedProfiles.indexOfFirst { it.width == preferredW && it.height == preferredH }
                .takeIf { it >= 0 }
                ?: probedProfiles.indexOfFirst { it.width == 1280 && it.height == 720 }.takeIf { it >= 0 }
                ?: 0
            suppressBitrateAutoUpdate = true
            spRes.setSelection(idx)
        }
        reloadResolutionSpinner(cfg.width, cfg.height)

        spRes.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (suppressBitrateAutoUpdate) {
                    suppressBitrateAutoUpdate = false
                    return
                }
                probedProfiles.getOrNull(position)?.let { prof ->
                    etBitrate.setText(prof.recommendedBitrateKbps.toString())
                }
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }

        val lensCodecListener = object : AdapterView.OnItemSelectedListener {
            private var initSkip = 2
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, position: Int, id: Long) {
                if (initSkip > 0) {
                    initSkip--
                    return
                }
                val curProf = probedProfiles.getOrNull(spRes.selectedItemPosition)
                reloadResolutionSpinner(curProf?.width ?: cfg.width, curProf?.height ?: cfg.height)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) = Unit
        }
        spLens.onItemSelectedListener = lensCodecListener
        spCodec.onItemSelectedListener = lensCodecListener

        val spRot = dialog.findViewById<Spinner>(R.id.sp_rotation)
        spRot.adapter = makeSpinnerAdapter(OrientationMode.entries.map { it.label })
        spRot.setSelection(cfg.orientationMode.ordinal)
        spRot.isEnabled = !svc.isStreaming
        spRot.alpha = if (svc.isStreaming) 0.45f else 1.0f

        val spFit = dialog.findViewById<Spinner>(R.id.sp_fit_mode)
        spFit.adapter = makeSpinnerAdapter(AspectFitMode.entries.map { it.label })
        spFit.setSelection(cfg.aspectFitMode.ordinal)

        val spFps = dialog.findViewById<Spinner>(R.id.sp_fps_mode)
        spFps.adapter = makeSpinnerAdapter(FpsMode.entries.map { it.label })
        spFps.setSelection(cfg.fpsMode.ordinal)

        val spNet = dialog.findViewById<Spinner>(R.id.sp_net_policy)
        spNet.adapter = makeSpinnerAdapter(NetworkPolicy.entries.map { it.label })
        spNet.setSelection(cfg.networkPolicy.ordinal)

        val etMinBitrate = dialog.findViewById<EditText>(R.id.et_min_bitrate).apply { setText(cfg.minAbrBitrateKbps.toString()) }
        val swMirrorFront = dialog.findViewById<Switch>(R.id.sw_mirror_front).apply { isChecked = cfg.mirrorFront }
        val swOsd = dialog.findViewById<Switch>(R.id.sw_osd).apply { isChecked = cfg.glOsdEnabled }
        val swAudio = dialog.findViewById<Switch>(R.id.sw_audio).apply { isChecked = cfg.audioEnabled }
        val swStapA = dialog.findViewById<Switch>(R.id.sw_stap_a).apply { isChecked = cfg.stapAEnabled }
        val swAutoBoot = dialog.findViewById<Switch>(R.id.sw_auto_boot).apply { isChecked = cfg.autoStartOnBoot }
        val etPinned = dialog.findViewById<EditText>(R.id.et_pinned_iface).apply { setText(cfg.pinnedInterfaceName) }
        val etPushUrl = dialog.findViewById<EditText>(R.id.et_push_url).apply { setText(cfg.pushUrl) }
        val etRtspPort = dialog.findViewById<EditText>(R.id.et_rtsp_port).apply { setText(cfg.rtspPort.toString()) }
        val etHttpPort = dialog.findViewById<EditText>(R.id.et_http_port).apply { setText(cfg.httpPort.toString()) }
        val etRtspUser = dialog.findViewById<EditText>(R.id.et_rtsp_user).apply { setText(cfg.rtspUser) }
        val etRtspPass = dialog.findViewById<EditText>(R.id.et_rtsp_pass).apply { setText(cfg.rtspPass) }
        val etHttpBind = dialog.findViewById<EditText>(R.id.et_http_bind).apply { setText(cfg.httpBindAddress) }
        val etHttpToken = dialog.findViewById<EditText>(R.id.et_http_token).apply { setText(cfg.httpAuthToken) }
        val etMaxBattTemp = dialog.findViewById<EditText>(R.id.et_max_batt_temp).apply { setText(cfg.maxBatteryTempC.toString()) }
        val spThermalAction = dialog.findViewById<Spinner>(R.id.sp_thermal_action).apply {
            adapter = makeSpinnerAdapter(ThermalAction.entries.map { it.label })
            setSelection(cfg.thermalAction.ordinal)
        }

        dialog.findViewById<Button>(R.id.btn_battery_opt).setOnClickListener {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            if (!pm.isIgnoringBatteryOptimizations(packageName)) {
                try {
                    startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                        data = Uri.parse("package:$packageName")
                    })
                } catch (_: Throwable) {
                    Toast.makeText(this, "Open Battery settings to allow background running", Toast.LENGTH_SHORT).show()
                }
            } else {
                Toast.makeText(this, "Background running is already allowed", Toast.LENGTH_SHORT).show()
            }
        }

        dialog.findViewById<Button>(R.id.btn_cfg_close).setOnClickListener { dialog.dismiss() }
        dialog.findViewById<Button>(R.id.btn_cfg_save).setOnClickListener {
            val prof = probedProfiles.getOrNull(spRes.selectedItemPosition)
            val updated = cfg.copy(
                width = prof?.width ?: cfg.width,
                height = prof?.height ?: cfg.height,
                codec = VideoCodecType.entries[spCodec.selectedItemPosition],
                fpsMode = FpsMode.entries[spFps.selectedItemPosition],
                lens = LensChoice.entries[spLens.selectedItemPosition],
                orientationMode = if (svc.isStreaming) cfg.orientationMode else OrientationMode.entries[spRot.selectedItemPosition],
                aspectFitMode = AspectFitMode.entries[spFit.selectedItemPosition],
                mirrorFront = swMirrorFront.isChecked,
                networkPolicy = NetworkPolicy.entries[spNet.selectedItemPosition],
                targetBitrateKbps = etBitrate.text.toString().toIntOrNull()?.coerceIn(250, 20_000)
                    ?: prof?.recommendedBitrateKbps
                    ?: cfg.targetBitrateKbps,
                minAbrBitrateKbps = etMinBitrate.text.toString().toIntOrNull()?.coerceIn(150, 10_000) ?: cfg.minAbrBitrateKbps,
                glOsdEnabled = swOsd.isChecked,
                audioEnabled = swAudio.isChecked,
                stapAEnabled = swStapA.isChecked,
                autoStartOnBoot = swAutoBoot.isChecked,
                pinnedInterfaceName = etPinned.text.toString().trim(),
                pushUrl = etPushUrl.text.toString().trim(),
                rtspPort = etRtspPort.text.toString().toIntOrNull()?.coerceIn(1024, 65535) ?: cfg.rtspPort,
                httpPort = etHttpPort.text.toString().toIntOrNull()?.coerceIn(1024, 65535) ?: cfg.httpPort,
                rtspUser = etRtspUser.text.toString(),
                rtspPass = etRtspPass.text.toString(),
                httpBindAddress = etHttpBind.text.toString().trim().ifBlank { "0.0.0.0" },
                httpAuthToken = etHttpToken.text.toString(),
                maxBatteryTempC = etMaxBattTemp.text.toString().toIntOrNull()?.coerceIn(38, 48) ?: cfg.maxBatteryTempC,
                thermalAction = ThermalAction.entries[spThermalAction.selectedItemPosition]
            )
            val needsRestart = updated.width != cfg.width ||
                updated.height != cfg.height ||
                updated.codec != cfg.codec ||
                updated.lens != cfg.lens ||
                updated.fpsMode != cfg.fpsMode ||
                updated.glOsdEnabled != cfg.glOsdEnabled ||
                updated.audioEnabled != cfg.audioEnabled ||
                updated.rtspPort != cfg.rtspPort
            svc.applyConfig(updated, restartIfRunning = needsRestart)
            syncButtonsFromConfig(force = true)
            Toast.makeText(
                this,
                if (needsRestart && svc.isStreaming) "Saved — updating stream" else "Settings saved",
                Toast.LENGTH_SHORT
            ).show()
            dialog.dismiss()
        }

        dialog.show()
    }

    private fun makeSpinnerAdapter(items: List<String>): ArrayAdapter<String> =
        ArrayAdapter(this, android.R.layout.simple_spinner_item, items).apply {
            setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }

    private fun updatePermissionButton() {
        btnGrantPerms.visibility = if (hasCameraPerm()) View.GONE else View.VISIBLE
    }

    private fun hasCameraPerm(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    private fun requestRuntimePermissions() {
        val perms = ArrayList<String>()
        if (!hasCameraPerm()) perms.add(Manifest.permission.CAMERA)
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            perms.add(Manifest.permission.RECORD_AUDIO)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            perms.add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (perms.isNotEmpty()) {
            requestPermissions(perms.toTypedArray(), REQ_PERMS)
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS) updatePermissionButton()
    }

    companion object {
        const val EXTRA_AUTO_START = "com.camnode.extra.AUTO_START"
        private const val REQ_PERMS = 101
    }
}
