package com.camnode.service

import android.content.Context
import android.content.SharedPreferences

enum class VideoCodecType(val mime: String, val sdpName: String, val label: String) {
    H264("video/avc", "H264", "H.264 / AVC"),
    HEVC("video/hevc", "H265", "H.265 / HEVC");

    companion object {
        fun fromName(name: String?): VideoCodecType =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: H264
    }
}

enum class FpsMode(val label: String) {
    SURVEILLANCE_AUTO("Auto 10-30 (Low-Light)"),
    LOW_LIGHT_8_24("Night 8-24 (Extra Low-Light)"),
    FIXED_30("Fixed 30 fps"),
    FIXED_15("Fixed 15 fps");

    companion object {
        fun fromName(name: String?): FpsMode =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: SURVEILLANCE_AUTO
    }
}

enum class FocusMode(val label: String) {
    INFINITY("Infinity / Fixed"),
    LOCK("AF Lock"),
    AUTO("CAF Video");

    companion object {
        fun fromName(name: String?): FocusMode =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: INFINITY
    }
}

/**
 * Physical target orientation modes matching the blueprint rotation math:
 * Back camera:  netRotationCw = (sensorOrientation - targetDeviceRotDeg + 360) % 360
 * Front camera: netRotationCw = (sensorOrientation + targetDeviceRotDeg) % 360
 */
enum class OrientationMode(val targetDeviceRotDeg: Int, val label: String) {
    LANDSCAPE_LEFT(90, "Landscape Left (90°)"),
    LANDSCAPE_RIGHT(270, "Landscape Right (270°)"),
    PORTRAIT(0, "Portrait (Upright)"),
    PORTRAIT_UPSIDE_DOWN(180, "Portrait (180° Flip)"),
    AUTO_LOCK_ON_START(-1, "Auto (Lock on Start)");

    companion object {
        fun fromName(name: String?): OrientationMode {
            if (name == null) return LANDSCAPE_LEFT
            if (name.equals("AUTO_DYNAMIC", ignoreCase = true)) return AUTO_LOCK_ON_START
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) }?.let { return it }
            // Migrate legacy RotationMode values cleanly
            return when (name.uppercase()) {
                "DIRECT_0" -> LANDSCAPE_LEFT
                "ROT_90" -> PORTRAIT
                "ROT_180" -> LANDSCAPE_RIGHT
                "ROT_270" -> PORTRAIT_UPSIDE_DOWN
                else -> LANDSCAPE_LEFT
            }
        }
    }
}

enum class AspectFitMode(val label: String) {
    CENTER_CROP("Fill Frame (Center Crop)"),
    FIT_CENTER("Keep Full View (Letterbox)");

    companion object {
        fun fromName(name: String?): AspectFitMode =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: CENTER_CROP
    }
}

enum class NetworkPolicy(val label: String) {
    AUTO("Auto (Eth > Wi-Fi > Cell)"),
    WIFI_ETH_ONLY("Wi-Fi / Ethernet Only"),
    PINNED("Pinned Interface");

    companion object {
        fun fromName(name: String?): NetworkPolicy =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: AUTO
    }
}

enum class LensChoice(val label: String) {
    BACK("Back Camera"),
    FRONT("Front Camera");

    companion object {
        fun fromName(name: String?): LensChoice =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: BACK
    }
}

enum class ThermalAction(val label: String) {
    PAUSE_AND_RESUME("Pause & Text Status (Auto-Resume)"),
    STOP_STREAM("Stop Stream Completely");

    companion object {
        fun fromName(name: String?): ThermalAction =
            entries.firstOrNull { it.name.equals(name, ignoreCase = true) } ?: PAUSE_AND_RESUME
    }
}

data class StreamConfig(
    val width: Int = 1280,
    val height: Int = 720,
    val codec: VideoCodecType = VideoCodecType.H264,
    val fpsMode: FpsMode = FpsMode.SURVEILLANCE_AUTO,
    val focusMode: FocusMode = FocusMode.INFINITY,
    val targetBitrateKbps: Int = 2500,
    val minAbrBitrateKbps: Int = 400,
    val gopSeconds: Int = 2,
    val lens: LensChoice = LensChoice.BACK,
    val orientationMode: OrientationMode = OrientationMode.LANDSCAPE_LEFT,
    val mirrorFront: Boolean = false,
    val aspectFitMode: AspectFitMode = AspectFitMode.CENTER_CROP,
    val glOsdEnabled: Boolean = false,
    val audioEnabled: Boolean = false,
    val audioSampleRate: Int = 44100,
    val audioBitrateBps: Int = 64000,
    val stapAEnabled: Boolean = true,
    val rtspPort: Int = 8554,
    val rtspPath: String = "/live",
    val rtspUser: String = "",
    val rtspPass: String = "",
    val maxPullClients: Int = 4,
    val pushEnabled: Boolean = false,
    val pushUrl: String = "",
    val networkPolicy: NetworkPolicy = NetworkPolicy.AUTO,
    val pinnedInterfaceName: String = "",
    val httpPort: Int = 8080,
    val httpBindAddress: String = "0.0.0.0",
    val httpAuthToken: String = "",
    val autoStartOnBoot: Boolean = false,
    val headlessBlackout: Boolean = false,
    val torchEnabled: Boolean = false,
    val exposureEv: Int = 0,
    val desiredStreaming: Boolean = false,
    val maxBatteryTempC: Int = 43,
    val thermalAction: ThermalAction = ThermalAction.PAUSE_AND_RESUME
) {
    val targetFpsCap: Int
        get() = when (fpsMode) {
            FpsMode.FIXED_15 -> 15
            FpsMode.LOW_LIGHT_8_24 -> 24
            else -> 30
        }

    val effectiveMirrorX: Boolean
        get() = lens == LensChoice.FRONT && mirrorFront

    companion object {
        private const val PREFS_NAME = "camnode_config"

        // Alignment-safe fallback resolutions (848x480 is 16px aligned, unlike 854x480!)
        val SUPPORTED_RESOLUTIONS: List<Pair<Int, Int>> = listOf(
            3840 to 2160,
            2560 to 1440,
            1920 to 1080,
            1440 to 1080,
            1280 to 720,
            960 to 720,
            848 to 480,
            640 to 480,
            640 to 360
        )

        fun prefs(ctx: Context): SharedPreferences =
            ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

        fun load(ctx: Context): StreamConfig {
            val p = prefs(ctx)
            val savedOrient = p.getString("orientationMode", null)
                ?: p.getString("rotationMode", OrientationMode.LANDSCAPE_LEFT.name)
            val w = p.getInt("width", 1280)
            // Migrate legacy unaligned 854x480 to 848x480
            val fixedW = if (w == 854) 848 else w
            return StreamConfig(
                width = fixedW,
                height = p.getInt("height", 720),
                codec = VideoCodecType.fromName(p.getString("codec", VideoCodecType.H264.name)),
                fpsMode = FpsMode.fromName(p.getString("fpsMode", FpsMode.SURVEILLANCE_AUTO.name)),
                focusMode = FocusMode.fromName(p.getString("focusMode", FocusMode.INFINITY.name)),
                targetBitrateKbps = p.getInt("targetBitrateKbps", 2500).coerceIn(250, 20000),
                minAbrBitrateKbps = p.getInt("minAbrBitrateKbps", 400).coerceIn(150, 10000),
                gopSeconds = p.getInt("gopSeconds", 2).coerceIn(1, 10),
                lens = LensChoice.fromName(p.getString("lens", LensChoice.BACK.name)),
                orientationMode = OrientationMode.fromName(savedOrient),
                mirrorFront = p.getBoolean("mirrorFront", false),
                aspectFitMode = AspectFitMode.fromName(p.getString("aspectFitMode", AspectFitMode.CENTER_CROP.name)),
                glOsdEnabled = p.getBoolean("glOsdEnabled", false),
                audioEnabled = p.getBoolean("audioEnabled", false),
                audioSampleRate = p.getInt("audioSampleRate", 44100),
                audioBitrateBps = p.getInt("audioBitrateBps", 64000),
                stapAEnabled = p.getBoolean("stapAEnabled", true),
                rtspPort = p.getInt("rtspPort", 8554).coerceIn(1024, 65535),
                rtspPath = normalizePath(p.getString("rtspPath", "/live") ?: "/live"),
                rtspUser = p.getString("rtspUser", "") ?: "",
                rtspPass = p.getString("rtspPass", "") ?: "",
                maxPullClients = p.getInt("maxPullClients", 4).coerceIn(1, 16),
                pushEnabled = p.getBoolean("pushEnabled", false),
                pushUrl = p.getString("pushUrl", "") ?: "",
                networkPolicy = NetworkPolicy.fromName(p.getString("networkPolicy", NetworkPolicy.AUTO.name)),
                pinnedInterfaceName = p.getString("pinnedInterfaceName", "") ?: "",
                httpPort = p.getInt("httpPort", 8080).coerceIn(1024, 65535),
                httpBindAddress = p.getString("httpBindAddress", "0.0.0.0")?.ifBlank { "0.0.0.0" } ?: "0.0.0.0",
                httpAuthToken = p.getString("httpAuthToken", "") ?: "",
                autoStartOnBoot = p.getBoolean("autoStartOnBoot", false),
                headlessBlackout = p.getBoolean("headlessBlackout", false),
                torchEnabled = p.getBoolean("torchEnabled", false),
                exposureEv = p.getInt("exposureEv", 0),
                desiredStreaming = p.getBoolean("desiredStreaming", false),
                maxBatteryTempC = p.getInt("maxBatteryTempC", 43).coerceIn(38, 48),
                thermalAction = ThermalAction.fromName(p.getString("thermalAction", ThermalAction.PAUSE_AND_RESUME.name))
            )
        }

        fun save(ctx: Context, cfg: StreamConfig) {
            prefs(ctx).edit().apply {
                putInt("width", cfg.width)
                putInt("height", cfg.height)
                putString("codec", cfg.codec.name)
                putString("fpsMode", cfg.fpsMode.name)
                putString("focusMode", cfg.focusMode.name)
                putInt("targetBitrateKbps", cfg.targetBitrateKbps)
                putInt("minAbrBitrateKbps", cfg.minAbrBitrateKbps)
                putInt("gopSeconds", cfg.gopSeconds)
                putString("lens", cfg.lens.name)
                putString("orientationMode", cfg.orientationMode.name)
                putBoolean("mirrorFront", cfg.mirrorFront)
                putString("aspectFitMode", cfg.aspectFitMode.name)
                putBoolean("glOsdEnabled", cfg.glOsdEnabled)
                putBoolean("audioEnabled", cfg.audioEnabled)
                putInt("audioSampleRate", cfg.audioSampleRate)
                putInt("audioBitrateBps", cfg.audioBitrateBps)
                putBoolean("stapAEnabled", cfg.stapAEnabled)
                putInt("rtspPort", cfg.rtspPort)
                putString("rtspPath", normalizePath(cfg.rtspPath))
                putString("rtspUser", cfg.rtspUser)
                putString("rtspPass", cfg.rtspPass)
                putInt("maxPullClients", cfg.maxPullClients)
                putBoolean("pushEnabled", cfg.pushEnabled)
                putString("pushUrl", cfg.pushUrl.trim())
                putString("networkPolicy", cfg.networkPolicy.name)
                putString("pinnedInterfaceName", cfg.pinnedInterfaceName.trim())
                putInt("httpPort", cfg.httpPort)
                putString("httpBindAddress", cfg.httpBindAddress.trim().ifBlank { "0.0.0.0" })
                putString("httpAuthToken", cfg.httpAuthToken)
                putBoolean("autoStartOnBoot", cfg.autoStartOnBoot)
                putBoolean("headlessBlackout", cfg.headlessBlackout)
                putBoolean("torchEnabled", cfg.torchEnabled)
                putInt("exposureEv", cfg.exposureEv)
                putBoolean("desiredStreaming", cfg.desiredStreaming)
                putInt("maxBatteryTempC", cfg.maxBatteryTempC.coerceIn(38, 48))
                putString("thermalAction", cfg.thermalAction.name)
                apply()
            }
        }

        fun setDesiredStreaming(ctx: Context, desired: Boolean) {
            prefs(ctx).edit().putBoolean("desiredStreaming", desired).apply()
        }

        private fun normalizePath(path: String): String {
            val trimmed = path.trim()
            return when {
                trimmed.isEmpty() -> "/live"
                trimmed.startsWith("/") -> trimmed
                else -> "/$trimmed"
            }
        }
    }
}
