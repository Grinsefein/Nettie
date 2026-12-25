package com.camnode.telemetry

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.camnode.net.NetworkRouter
import java.io.File
import java.io.RandomAccessFile
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.atomic.LongAdder

enum class ThermalTier(val level: Int, val label: String) {
    NORMAL(0, "NORMAL"),
    TIER1_WARN(1, "THROTTLE-1"),
    TIER2_SEVERE(2, "THROTTLE-2"),
    TIER3_CRITICAL(3, "COOLDOWN"),
    TIER4_EMERGENCY(4, "EMERGENCY")
}

data class ThreadCpuStat(
    val name: String,
    val tid: Int,
    val cpuPercent: Float
)

data class TelemetrySnapshot(
    val timestampMs: Long = System.currentTimeMillis(),
    val uptimeSec: Long = 0L,
    val streaming: Boolean = false,
    val cameraState: String = "IDLE",
    val pipelineMode: String = "DIRECT",
    val appCpuPercent: Float = 0f,
    val systemCpuPercent: Float? = null,
    val threadCpu: List<ThreadCpuStat> = emptyList(),
    val ramRssMb: Float = 0f,
    val ramPssMb: Float = 0f,
    val javaHeapMb: Float = 0f,
    val nativeHeapMb: Float = 0f,
    val sysAvailRamMb: Long = 0L,
    val sysTotalRamMb: Long = 0L,
    val sysLowMemory: Boolean = false,
    val batteryPct: Int = -1,
    val batteryTempC: Float = 0f,
    val batteryVoltageMv: Int = 0,
    val batteryCurrentMa: Float = 0f,
    val batteryCharging: Boolean = false,
    val batteryHealth: String = "UNKNOWN",
    val thermalStatus: String = "NONE",
    val thermalHeadroom: Float = Float.NaN,
    val socTempC: Float? = null,
    val thermalTier: ThermalTier = ThermalTier.NORMAL,
    val cooldownCutoffC: Float = 43f,
    val cooldownResumeC: Float = 38f,
    val activeInterface: String = "none",
    val activeIp: String = "0.0.0.0",
    val networkType: String = "NONE",
    val wifiRssiDbm: Int? = null,
    val wifiLinkSpeedMbps: Int? = null,
    val wifiFreqMhz: Int? = null,
    val captureFps: Float = 0f,
    val encodedFps: Float = 0f,
    val sentFps: Float = 0f,
    val actualBitrateKbps: Int = 0,
    val abrTargetKbps: Int = 0,
    val abrState: String = "STEADY",
    val idrCount: Long = 0L,
    val droppedFramesGop: Long = 0L,
    val queueDepthMs: Long = 0L,
    val lastWriteMs: Long = 0L,
    val connectedClients: Int = 0,
    val webViewers: Int = 0,
    val pushState: String = "OFF",
    val rtspUrls: List<String> = emptyList(),
    val httpUrl: String = "",
    val poolSummary: String = "",
    val codecLabel: String = "H.264",
    val resolutionLabel: String = "1280x720"
) {
    fun toJson(): String {
        val sb = StringBuilder(1536)
        sb.append('{')
        sb.append("\"ts\":").append(timestampMs)
        sb.append(",\"uptime_sec\":").append(uptimeSec)
        sb.append(",\"streaming\":").append(streaming)
        sb.append(",\"camera_state\":\"").append(esc(cameraState)).append('"')
        sb.append(",\"pipeline_mode\":\"").append(esc(pipelineMode)).append('"')
        sb.append(",\"codec\":\"").append(esc(codecLabel)).append('"')
        sb.append(",\"resolution\":\"").append(esc(resolutionLabel)).append('"')
        sb.append(",\"cpu_percent\":").append(fmt1(appCpuPercent))
        sb.append(",\"system_cpu_percent\":").append(if (systemCpuPercent != null) fmt1(systemCpuPercent) else "null")
        sb.append(",\"threads\":{")
        threadCpu.forEachIndexed { idx, t ->
            if (idx > 0) sb.append(',')
            sb.append('"').append(esc(t.name)).append("\":").append(fmt1(t.cpuPercent))
        }
        sb.append('}')
        sb.append(",\"ram_rss_mb\":").append(fmt1(ramRssMb))
        sb.append(",\"ram_pss_mb\":").append(fmt1(ramPssMb))
        sb.append(",\"java_heap_mb\":").append(fmt1(javaHeapMb))
        sb.append(",\"native_heap_mb\":").append(fmt1(nativeHeapMb))
        sb.append(",\"sys_avail_ram_mb\":").append(sysAvailRamMb)
        sb.append(",\"sys_total_ram_mb\":").append(sysTotalRamMb)
        sb.append(",\"sys_low_memory\":").append(sysLowMemory)
        sb.append(",\"battery_pct\":").append(batteryPct)
        sb.append(",\"temp_c\":").append(fmt1(batteryTempC))
        sb.append(",\"voltage_mv\":").append(batteryVoltageMv)
        sb.append(",\"current_ma\":").append(fmt1(batteryCurrentMa))
        sb.append(",\"charging\":").append(batteryCharging)
        sb.append(",\"battery_health\":\"").append(esc(batteryHealth)).append('"')
        sb.append(",\"thermal_status\":\"").append(esc(thermalStatus)).append('"')
        sb.append(",\"thermal_headroom\":").append(if (thermalHeadroom.isNaN()) "null" else fmt2(thermalHeadroom))
        sb.append(",\"soc_temp_c\":").append(if (socTempC != null) fmt1(socTempC) else "null")
        sb.append(",\"thermal_tier\":\"").append(thermalTier.label).append('"')
        sb.append(",\"cooldown_cutoff_c\":").append(fmt1(cooldownCutoffC))
        sb.append(",\"cooldown_resume_c\":").append(fmt1(cooldownResumeC))
        sb.append(",\"net_iface\":\"").append(esc(activeInterface)).append('"')
        sb.append(",\"net_ip\":\"").append(esc(activeIp)).append('"')
        sb.append(",\"net_type\":\"").append(esc(networkType)).append('"')
        sb.append(",\"wifi_rssi_dbm\":").append(wifiRssiDbm ?: "null")
        sb.append(",\"wifi_link_mbps\":").append(wifiLinkSpeedMbps ?: "null")
        sb.append(",\"wifi_freq_mhz\":").append(wifiFreqMhz ?: "null")
        sb.append(",\"capture_fps\":").append(fmt1(captureFps))
        sb.append(",\"encoded_fps\":").append(fmt1(encodedFps))
        sb.append(",\"sent_fps\":").append(fmt1(sentFps))
        sb.append(",\"bitrate_kbps\":").append(actualBitrateKbps)
        sb.append(",\"abr_target_kbps\":").append(abrTargetKbps)
        sb.append(",\"abr_state\":\"").append(esc(abrState)).append('"')
        sb.append(",\"idr_count\":").append(idrCount)
        sb.append(",\"dropped_frames_gop\":").append(droppedFramesGop)
        sb.append(",\"queue_depth_ms\":").append(queueDepthMs)
        sb.append(",\"last_write_ms\":").append(lastWriteMs)
        sb.append(",\"connected_clients\":").append(connectedClients)
        sb.append(",\"web_viewers\":").append(webViewers)
        sb.append(",\"push_state\":\"").append(esc(pushState)).append('"')
        sb.append(",\"pool\":\"").append(esc(poolSummary)).append('"')
        sb.append(",\"http_url\":\"").append(esc(httpUrl)).append('"')
        sb.append(",\"rtsp_urls\":[")
        rtspUrls.forEachIndexed { idx, u ->
            if (idx > 0) sb.append(',')
            sb.append('"').append(esc(u)).append('"')
        }
        sb.append("]}")
        return sb.toString()
    }

    fun toPrometheus(): String {
        val sb = StringBuilder(1200)
        sb.append("# HELP camnode_cpu_percent Normalized app CPU percentage\n")
        sb.append("# TYPE camnode_cpu_percent gauge\n")
        sb.append("camnode_cpu_percent ").append(fmt1(appCpuPercent)).append('\n')

        sb.append("# HELP camnode_ram_rss_bytes Process RSS memory in bytes\n")
        sb.append("# TYPE camnode_ram_rss_bytes gauge\n")
        sb.append("camnode_ram_rss_bytes ").append((ramRssMb * 1024f * 1024f).toLong()).append('\n')

        sb.append("# HELP camnode_ram_pss_bytes Process PSS memory in bytes\n")
        sb.append("# TYPE camnode_ram_pss_bytes gauge\n")
        sb.append("camnode_ram_pss_bytes ").append((ramPssMb * 1024f * 1024f).toLong()).append('\n')

        sb.append("# HELP camnode_battery_temp_celsius Battery temperature in Celsius\n")
        sb.append("# TYPE camnode_battery_temp_celsius gauge\n")
        sb.append("camnode_battery_temp_celsius ").append(fmt1(batteryTempC)).append('\n')

        sb.append("# HELP camnode_battery_percent Battery charge percentage\n")
        sb.append("# TYPE camnode_battery_percent gauge\n")
        sb.append("camnode_battery_percent ").append(batteryPct).append('\n')

        sb.append("# HELP camnode_battery_voltage_mv Battery voltage in millivolts\n")
        sb.append("# TYPE camnode_battery_voltage_mv gauge\n")
        sb.append("camnode_battery_voltage_mv ").append(batteryVoltageMv).append('\n')

        sb.append("# HELP camnode_thermal_tier Thermal governor tier (0=Normal..3=Cooldown)\n")
        sb.append("# TYPE camnode_thermal_tier gauge\n")
        sb.append("camnode_thermal_tier ").append(thermalTier.level).append('\n')

        if (!thermalHeadroom.isNaN()) {
            sb.append("# HELP camnode_thermal_headroom Android thermal headroom forecast\n")
            sb.append("# TYPE camnode_thermal_headroom gauge\n")
            sb.append("camnode_thermal_headroom ").append(fmt2(thermalHeadroom)).append('\n')
        }

        sb.append("# HELP camnode_capture_fps Camera capture FPS\n")
        sb.append("# TYPE camnode_capture_fps gauge\n")
        sb.append("camnode_capture_fps ").append(fmt1(captureFps)).append('\n')

        sb.append("# HELP camnode_encoded_fps Hardware encoder output FPS\n")
        sb.append("# TYPE camnode_encoded_fps gauge\n")
        sb.append("camnode_encoded_fps ").append(fmt1(encodedFps)).append('\n')

        sb.append("# HELP camnode_sent_fps Transmitted video FPS\n")
        sb.append("# TYPE camnode_sent_fps gauge\n")
        sb.append("camnode_sent_fps ").append(fmt1(sentFps)).append('\n')

        sb.append("# HELP camnode_video_bitrate_bps Actual transmitted video bitrate in bps\n")
        sb.append("# TYPE camnode_video_bitrate_bps gauge\n")
        sb.append("camnode_video_bitrate_bps ").append(actualBitrateKbps * 1000L).append('\n')

        sb.append("# HELP camnode_abr_target_bps ABR target bitrate in bps\n")
        sb.append("# TYPE camnode_abr_target_bps gauge\n")
        sb.append("camnode_abr_target_bps ").append(abrTargetKbps * 1000L).append('\n')

        sb.append("# HELP camnode_idr_frames_total Total IDR keyframes produced\n")
        sb.append("# TYPE camnode_idr_frames_total counter\n")
        sb.append("camnode_idr_frames_total ").append(idrCount).append('\n')

        sb.append("# HELP camnode_dropped_frames_total Total frames dropped due to GOP-aware backpressure\n")
        sb.append("# TYPE camnode_dropped_frames_total counter\n")
        sb.append("camnode_dropped_frames_total ").append(droppedFramesGop).append('\n')

        sb.append("# HELP camnode_queue_depth_ms Current worst queue depth in milliseconds\n")
        sb.append("# TYPE camnode_queue_depth_ms gauge\n")
        sb.append("camnode_queue_depth_ms ").append(queueDepthMs).append('\n')

        sb.append("# HELP camnode_connected_clients Active RTSP pull clients\n")
        sb.append("# TYPE camnode_connected_clients gauge\n")
        sb.append("camnode_connected_clients ").append(connectedClients).append('\n')

        if (wifiRssiDbm != null) {
            sb.append("# HELP camnode_wifi_rssi_dbm Wi-Fi RSSI in dBm\n")
            sb.append("# TYPE camnode_wifi_rssi_dbm gauge\n")
            sb.append("camnode_wifi_rssi_dbm ").append(wifiRssiDbm).append('\n')
        }

        sb.append("# HELP camnode_uptime_seconds Streaming node uptime in seconds\n")
        sb.append("# TYPE camnode_uptime_seconds counter\n")
        sb.append("camnode_uptime_seconds ").append(uptimeSec).append('\n')
        return sb.toString()
    }

    private fun fmt1(v: Float): String = String.format(Locale.US, "%.1f", v)
    private fun fmt2(v: Float): String = String.format(Locale.US, "%.2f", v)
    private fun esc(s: String): String = s
        .replace("\\", "\\\\")
        .replace("\"", "\\\"")
        .replace("\n", "\\n")
        .replace("\r", "")
}

/**
 * 1 Hz hardware & pipeline telemetry collector with zero per-frame allocations.
 * Drives the 3-tier thermal runaway governor with 3°C hysteresis.
 */
class TelemetryCollector(
    private val context: Context,
    private val networkRouter: NetworkRouter,
    private val onThermalTierChanged: (ThermalTier) -> Unit
) {
    private val tag = "TelemetryCollector"
    private val appCtx = context.applicationContext
    private val activityManager = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
    private val batteryManager = appCtx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
    private val powerManager = appCtx.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val connectivityManager = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
    private val wifiManager = appCtx.getSystemService(Context.WIFI_SERVICE) as WifiManager

    private val numCores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
    private val clockTicksPerSec = try {
        Os.sysconf(OsConstants._SC_CLK_TCK).coerceAtLeast(1L)
    } catch (_: Throwable) {
        100L
    }
    private val pageSizeBytes = try {
        Os.sysconf(OsConstants._SC_PAGESIZE).coerceAtLeast(4096L)
    } catch (_: Throwable) {
        4096L
    }

    // Pipeline atomic counters (zero lock contention on hot paths)
    val framesCaptured = LongAdder()
    val framesEncoded = LongAdder()
    val framesSent = LongAdder()
    val bytesSent = LongAdder()
    val idrCount = LongAdder()
    val droppedFramesGop = LongAdder()

    val queueDepthMs = AtomicLong(0L)
    val lastWriteMs = AtomicLong(0L)
    val abrTargetKbps = AtomicInteger(2500)
    val connectedClients = AtomicInteger(0)
    val webViewers = AtomicInteger(0)
    @Volatile var abrState: String = "STEADY"
    @Volatile var pushState: String = "OFF"
    @Volatile var cameraState: String = "IDLE"
    @Volatile var pipelineMode: String = "DIRECT"
    @Volatile var streaming: Boolean = false
    @Volatile var rtspUrlsProvider: () -> List<String> = { emptyList() }
    @Volatile var httpUrlProvider: () -> String = { "" }
    @Volatile var poolSummaryProvider: () -> String = { "" }
    @Volatile var codecLabel: String = "H.264"
    @Volatile var resolutionLabel: String = "1280x720"

    // Tracked thread IDs for per-thread CPU %
    private val trackedThreads = ConcurrentHashMap<String, Int>()
    private val lastThreadTicks = ConcurrentHashMap<Int, Long>()

    // Delta baseline state
    private var startWallNs = SystemClock.elapsedRealtimeNanos()
    private var lastWallMs = SystemClock.elapsedRealtime()
    private var lastProcCpuMs = Process.getElapsedCpuTime()
    private var lastCaptured = 0L
    private var lastEncoded = 0L
    private var lastSent = 0L
    private var lastBytes = 0L
    private var lastSysTotal = 0L
    private var lastSysIdle = 0L
    private var sysStatSupported = Build.VERSION.SDK_INT < Build.VERSION_CODES.O

    private var socTempPath: String? = null
    private var socProbeDone = false
    private var pssSampleCounter = 0
    private var lastPssMb = 0f

    @Volatile private var currentThermalTier = ThermalTier.NORMAL
    @Volatile private var latestHeadroom: Float = Float.NaN
    @Volatile private var cutoffTempC: Float = 43f

    private val snapshotRef = AtomicReference(TelemetrySnapshot())
    private val listeners = ConcurrentHashMap.newKeySet<(TelemetrySnapshot) -> Unit>()
    private var executor: ScheduledExecutorService? = null

    val latestSnapshot: TelemetrySnapshot get() = snapshotRef.get()

    fun setThermalThresholds(maxBatteryTempC: Int) {
        cutoffTempC = maxBatteryTempC.coerceIn(38, 48).toFloat()
    }

    fun registerThread(name: String, tid: Int) {
        trackedThreads[name] = tid
    }

    fun unregisterThread(name: String) {
        val tid = trackedThreads.remove(name)
        if (tid != null) lastThreadTicks.remove(tid)
    }

    fun addListener(listener: (TelemetrySnapshot) -> Unit) {
        listeners.add(listener)
        listener(latestSnapshot)
    }

    fun removeListener(listener: (TelemetrySnapshot) -> Unit) {
        listeners.remove(listener)
    }

    fun markStreamStarted() {
        startWallNs = SystemClock.elapsedRealtimeNanos()
        streaming = true
    }

    fun markStreamStopped() {
        streaming = false
    }

    fun start() {
        if (executor != null) return
        probeSocTempPathOnce()
        lastWallMs = SystemClock.elapsedRealtime()
        lastProcCpuMs = Process.getElapsedCpuTime()
        executor = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "CamNode-Telemetry").apply { isDaemon = true }
        }.also { exec ->
            exec.scheduleAtFixedRate({ sampleSafely() }, 0L, 1000L, TimeUnit.MILLISECONDS)
        }
    }

    fun stop() {
        executor?.shutdownNow()
        executor = null
    }

    private fun sampleSafely() {
        try {
            sampleOnce()
        } catch (t: Throwable) {
            Log.w(tag, "Telemetry sample error: ${t.message}")
        }
    }

    private fun sampleOnce() {
        val nowWallMs = SystemClock.elapsedRealtime()
        val wallDeltaMs = (nowWallMs - lastWallMs).coerceAtLeast(1L)
        lastWallMs = nowWallMs

        // App CPU %
        val nowProcCpuMs = Process.getElapsedCpuTime()
        val cpuDeltaMs = (nowProcCpuMs - lastProcCpuMs).coerceAtLeast(0L)
        lastProcCpuMs = nowProcCpuMs
        val appCpuPct = ((cpuDeltaMs.toFloat() / (wallDeltaMs.toFloat() * numCores)) * 100f)
            .coerceIn(0f, 100f)

        // System total CPU % (API 24-25; cleanly null on API 26+)
        val sysCpuPct = if (sysStatSupported) readSystemCpuPercent() else null

        // Per-thread CPU %
        val threadStats = ArrayList<ThreadCpuStat>(trackedThreads.size)
        for ((name, tid) in trackedThreads) {
            val pct = readThreadCpuPercent(tid, wallDeltaMs)
            if (pct != null) {
                threadStats.add(ThreadCpuStat(name, tid, pct))
            }
        }

        // Memory
        val rssMb = readProcessRssMb()
        // Sample PSS every 5s to keep CPU overhead negligible
        if (pssSampleCounter++ % 5 == 0) {
            val memInfo = Debug.MemoryInfo()
            Debug.getMemoryInfo(memInfo)
            lastPssMb = memInfo.totalPss / 1024f
        }
        val runtime = Runtime.getRuntime()
        val javaHeapMb = (runtime.totalMemory() - runtime.freeMemory()) / (1024f * 1024f)
        val nativeHeapMb = Debug.getNativeHeapAllocatedSize() / (1024f * 1024f)
        val sysMemInfo = ActivityManager.MemoryInfo()
        activityManager.getMemoryInfo(sysMemInfo)

        // Battery
        val battIntent = appCtx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val battLevel = battIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val battScale = battIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, 100)?.coerceAtLeast(1) ?: 100
        val battPct = if (battLevel >= 0) (battLevel * 100 / battScale) else -1
        val battTempC = (battIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10f
        val battVoltageMv = battIntent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0) ?: 0
        val battPlugged = battIntent?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val battHealthCode = battIntent?.getIntExtra(BatteryManager.EXTRA_HEALTH, BatteryManager.BATTERY_HEALTH_UNKNOWN)
            ?: BatteryManager.BATTERY_HEALTH_UNKNOWN
        val battCurrentUa = batteryManager.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
        val battCurrentMa = if (battCurrentUa != Int.MIN_VALUE && battCurrentUa != 0) {
            battCurrentUa / 1000f
        } else 0f

        // Thermal API (API 29+ / API 30+)
        val thermalStatusCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try { powerManager.currentThermalStatus } catch (_: Throwable) { 0 }
        } else 0
        val thermalStatusStr = thermalStatusLabel(thermalStatusCode)
        val headroom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            try {
                powerManager.getThermalHeadroom(10).also { latestHeadroom = it }
            } catch (_: Throwable) {
                Float.NaN
            }
        } else latestHeadroom

        val socTempC = readSocTempC()

        // Thermal safety governor with user cutoff & strict hysteresis (prevents lithium-ion damage)
        val newTier = evaluateThermalTier(battTempC, battHealthCode, thermalStatusCode, headroom)
        if (newTier != currentThermalTier) {
            currentThermalTier = newTier
            Log.w(
                tag,
                "Thermal governor -> ${newTier.label} (batt=${battTempC}C, cutoff=${cutoffTempC}C, " +
                    "health=${batteryHealthLabel(battHealthCode)}, status=$thermalStatusStr, headroom=$headroom)"
            )
            onThermalTierChanged(newTier)
        }

        // Network & Radio
        val activeNetInfo = networkRouter.getActiveNetworkInfoSnapshot()
        var wifiRssi: Int? = null
        var wifiLinkMbps: Int? = null
        var wifiFreqMhz: Int? = null
        val netType = detectNetworkType()
        if (netType == "WIFI") {
            try {
                @Suppress("DEPRECATION")
                val info: WifiInfo? = wifiManager.connectionInfo
                if (info != null && info.rssi != -127) {
                    wifiRssi = info.rssi
                    wifiLinkMbps = info.linkSpeed.takeIf { it > 0 }
                    wifiFreqMhz = info.frequency.takeIf { it > 0 }
                }
            } catch (_: Throwable) { /* ignore security exception */ }
        }

        // Pipeline rates
        val curCaptured = framesCaptured.sum()
        val curEncoded = framesEncoded.sum()
        val curSent = framesSent.sum()
        val curBytes = bytesSent.sum()

        val sec = wallDeltaMs / 1000f
        val capFps = (curCaptured - lastCaptured).coerceAtLeast(0L) / sec
        val encFps = (curEncoded - lastEncoded).coerceAtLeast(0L) / sec
        val sntFps = (curSent - lastSent).coerceAtLeast(0L) / sec
        val bitrateKbps = (((curBytes - lastBytes).coerceAtLeast(0L) * 8L) / wallDeltaMs).toInt()

        lastCaptured = curCaptured
        lastEncoded = curEncoded
        lastSent = curSent
        lastBytes = curBytes

        val uptimeSec = if (streaming) {
            ((SystemClock.elapsedRealtimeNanos() - startWallNs) / 1_000_000_000L).coerceAtLeast(0L)
        } else 0L

        val snap = TelemetrySnapshot(
            timestampMs = System.currentTimeMillis(),
            uptimeSec = uptimeSec,
            streaming = streaming,
            cameraState = cameraState,
            pipelineMode = pipelineMode,
            appCpuPercent = appCpuPct,
            systemCpuPercent = sysCpuPct,
            threadCpu = threadStats,
            ramRssMb = rssMb,
            ramPssMb = lastPssMb,
            javaHeapMb = javaHeapMb,
            nativeHeapMb = nativeHeapMb,
            sysAvailRamMb = sysMemInfo.availMem / (1024L * 1024L),
            sysTotalRamMb = sysMemInfo.totalMem / (1024L * 1024L),
            sysLowMemory = sysMemInfo.lowMemory,
            batteryPct = battPct,
            batteryTempC = battTempC,
            batteryVoltageMv = battVoltageMv,
            batteryCurrentMa = battCurrentMa,
            batteryCharging = battPlugged != 0,
            batteryHealth = batteryHealthLabel(battHealthCode),
            thermalStatus = thermalStatusStr,
            thermalHeadroom = headroom,
            socTempC = socTempC,
            thermalTier = currentThermalTier,
            cooldownCutoffC = cutoffTempC,
            cooldownResumeC = (cutoffTempC - 5f).coerceAtLeast(33f),
            activeInterface = activeNetInfo.first,
            activeIp = activeNetInfo.second,
            networkType = netType,
            wifiRssiDbm = wifiRssi,
            wifiLinkSpeedMbps = wifiLinkMbps,
            wifiFreqMhz = wifiFreqMhz,
            captureFps = capFps,
            encodedFps = encFps,
            sentFps = sntFps,
            actualBitrateKbps = bitrateKbps,
            abrTargetKbps = abrTargetKbps.get(),
            abrState = abrState,
            idrCount = idrCount.sum(),
            droppedFramesGop = droppedFramesGop.sum(),
            queueDepthMs = queueDepthMs.get(),
            lastWriteMs = lastWriteMs.get(),
            connectedClients = connectedClients.get(),
            webViewers = webViewers.get(),
            pushState = pushState,
            rtspUrls = rtspUrlsProvider(),
            httpUrl = httpUrlProvider(),
            poolSummary = poolSummaryProvider(),
            codecLabel = codecLabel,
            resolutionLabel = resolutionLabel
        )
        snapshotRef.set(snap)
        for (l in listeners) {
            l(snap)
        }
    }

    private fun evaluateThermalTier(
        battTempC: Float,
        battHealthCode: Int,
        thermalStatus: Int,
        headroom: Float
    ): ThermalTier {
        val prev = currentThermalTier
        val hr = if (headroom.isNaN()) 0f else headroom
        val cutoff = cutoffTempC
        val severeC = cutoff - 2f
        val warnC = cutoff - 5f
        val resumeC = (cutoff - 5f).coerceAtLeast(33f)
        val emergencyC = (cutoff + 5f).coerceIn(47f, 50f)
        val isOverheatHealth = battHealthCode == BatteryManager.BATTERY_HEALTH_OVERHEAT

        val isOsEmergency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            (thermalStatus >= PowerManager.THERMAL_STATUS_EMERGENCY)

        return when {
            isOverheatHealth || battTempC >= emergencyC || isOsEmergency ->
                ThermalTier.TIER4_EMERGENCY
            prev == ThermalTier.TIER4_EMERGENCY && battTempC > resumeC ->
                ThermalTier.TIER4_EMERGENCY
            battTempC >= cutoff || thermalStatus >= PowerManager.THERMAL_STATUS_CRITICAL ->
                ThermalTier.TIER3_CRITICAL
            prev == ThermalTier.TIER3_CRITICAL && battTempC > resumeC ->
                ThermalTier.TIER3_CRITICAL
            battTempC >= severeC || thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE ->
                ThermalTier.TIER2_SEVERE
            prev == ThermalTier.TIER2_SEVERE && battTempC > (severeC - 3f) ->
                ThermalTier.TIER2_SEVERE
            battTempC >= warnC || thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE || hr >= 0.85f ->
                ThermalTier.TIER1_WARN
            prev == ThermalTier.TIER1_WARN && battTempC > (warnC - 3f) ->
                ThermalTier.TIER1_WARN
            else ->
                ThermalTier.NORMAL
        }
    }

    private fun readSystemCpuPercent(): Float? {
        return try {
            RandomAccessFile("/proc/stat", "r").use { raf ->
                val line = raf.readLine() ?: return null
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size < 5) return null
                val user = parts[1].toLong()
                val nice = parts[2].toLong()
                val sys = parts[3].toLong()
                val idle = parts[4].toLong()
                val iowait = if (parts.size > 5) parts[5].toLong() else 0L
                val total = user + nice + sys + idle + iowait
                val totalIdle = idle + iowait
                if (lastSysTotal == 0L) {
                    lastSysTotal = total
                    lastSysIdle = totalIdle
                    return null
                }
                val dTotal = (total - lastSysTotal).coerceAtLeast(1L)
                val dIdle = (totalIdle - lastSysIdle).coerceAtLeast(0L)
                lastSysTotal = total
                lastSysIdle = totalIdle
                (((dTotal - dIdle).toFloat() / dTotal.toFloat()) * 100f).coerceIn(0f, 100f)
            }
        } catch (_: Throwable) {
            sysStatSupported = false
            null
        }
    }

    private fun readThreadCpuPercent(tid: Int, wallDeltaMs: Long): Float? {
        return try {
            val text = File("/proc/self/task/$tid/stat").readText()
            val closeIdx = text.lastIndexOf(')')
            if (closeIdx < 0 || closeIdx + 2 >= text.length) return null
            val fields = text.substring(closeIdx + 2).trim().split(' ')
            if (fields.size < 13) return null
            val utime = fields[11].toLong()
            val stime = fields[12].toLong()
            val totalTicks = utime + stime
            val prevTicks = lastThreadTicks.put(tid, totalTicks) ?: return 0f
            val deltaMs = ((totalTicks - prevTicks).coerceAtLeast(0L) * 1000f) / clockTicksPerSec
            (deltaMs / wallDeltaMs.toFloat() * 100f).coerceIn(0f, 100f)
        } catch (_: Throwable) {
            null
        }
    }

    private fun readProcessRssMb(): Float {
        return try {
            val line = File("/proc/self/statm").readText().trim()
            val parts = line.split(' ')
            if (parts.size < 2) return 0f
            val rssPages = parts[1].toLong()
            (rssPages * pageSizeBytes) / (1024f * 1024f)
        } catch (_: Throwable) {
            0f
        }
    }

    private fun probeSocTempPathOnce() {
        if (socProbeDone) return
        socProbeDone = true
        try {
            val thermalDir = File("/sys/class/thermal")
            val zones = thermalDir.listFiles { f -> f.name.startsWith("thermal_zone") } ?: return
            var fallback: String? = null
            for (zone in zones) {
                val tempFile = File(zone, "temp")
                if (!tempFile.canRead()) continue
                val type = try { File(zone, "type").readText().trim().lowercase(Locale.US) } catch (_: Throwable) { "" }
                if (type.contains("cpu") || type.contains("soc") || type.contains("tsens") || type.contains("ap")) {
                    socTempPath = tempFile.absolutePath
                    return
                }
                if (fallback == null) fallback = tempFile.absolutePath
            }
            socTempPath = fallback
        } catch (_: Throwable) {
            socTempPath = null
        }
    }

    private fun readSocTempC(): Float? {
        val path = socTempPath ?: return null
        return try {
            val raw = File(path).readText().trim().toFloat()
            val c = if (raw > 1000f) raw / 1000f else if (raw > 150f) raw / 10f else raw
            if (c in -20f..130f) c else null
        } catch (_: Throwable) {
            socTempPath = null
            null
        }
    }

    private fun detectNetworkType(): String {
        return try {
            val active = connectivityManager.activeNetwork ?: return "NONE"
            val caps = connectivityManager.getNetworkCapabilities(active) ?: return "NONE"
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ETH"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WIFI"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "CELL"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "VPN"
                else -> "OTHER"
            }
        } catch (_: Throwable) {
            "UNKNOWN"
        }
    }

    private fun thermalStatusLabel(code: Int): String = when (code) {
        0 -> "NONE"
        1 -> "LIGHT"
        2 -> "MODERATE"
        3 -> "SEVERE"
        4 -> "CRITICAL"
        5 -> "EMERGENCY"
        6 -> "SHUTDOWN"
        else -> "UNKNOWN($code)"
    }

    private fun batteryHealthLabel(code: Int): String = when (code) {
        BatteryManager.BATTERY_HEALTH_GOOD -> "GOOD"
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> "OVERHEAT"
        BatteryManager.BATTERY_HEALTH_DEAD -> "DEAD"
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "OVER_VOLT"
        BatteryManager.BATTERY_HEALTH_COLD -> "COLD"
        else -> "UNKNOWN"
    }
}
