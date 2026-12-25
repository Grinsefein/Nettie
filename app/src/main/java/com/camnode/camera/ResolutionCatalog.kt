package com.camnode.camera

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build
import android.util.Log
import android.util.Size
import com.camnode.model.ResolutionProfile
import com.camnode.service.LensChoice
import com.camnode.service.VideoCodecType
import kotlin.math.abs

/**
 * Probes Camera2 SCALER_STREAM_CONFIGURATION_MAP ∩ hardware MediaCodec VideoCapabilities
 * to produce a crash-free, alignment-safe catalog of supported resolutions for the active lens and codec.
 */
object ResolutionCatalog {
    private const val TAG = "ResolutionCatalog"

    private data class Target(val w: Int, val h: Int, val tag: String)

    private val STANDARD_TARGETS = listOf(
        Target(3840, 2160, "4K"),
        Target(2560, 1440, "1440p"),
        Target(1920, 1080, "1080p"),
        Target(1440, 1080, "4:3 HD"),
        Target(1280, 720, "720p"),
        Target(960, 720, "4:3 720"),
        Target(848, 480, "480p"),
        Target(640, 480, "VGA"),
        Target(640, 360, "360p")
    )

    private val FALLBACK_PROFILES = listOf(
        ResolutionProfile(1920, 1080, 1920, 1080, 30, ResolutionProfile.computeRequiredAvcLevel(1920, 1080, 30), true, 4500, "1080p"),
        ResolutionProfile(1280, 720, 1280, 720, 30, ResolutionProfile.computeRequiredAvcLevel(1280, 720, 30), true, 2500, "720p"),
        ResolutionProfile(848, 480, 848, 480, 30, ResolutionProfile.computeRequiredAvcLevel(848, 480, 30), true, 1350, "480p"),
        ResolutionProfile(640, 480, 640, 480, 30, ResolutionProfile.computeRequiredAvcLevel(640, 480, 30), true, 1100, "VGA"),
        ResolutionProfile(640, 360, 640, 360, 30, ResolutionProfile.computeRequiredAvcLevel(640, 360, 30), true, 800, "360p")
    )

    fun selectBestEncoder(codecType: VideoCodecType): MediaCodecInfo? {
        val list = try {
            MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        } catch (_: Throwable) {
            return null
        }
        val mime = codecType.mime
        var softwareFallback: MediaCodecInfo? = null
        for (info in list) {
            if (!info.isEncoder) continue
            if (!info.supportedTypes.any { it.equals(mime, ignoreCase = true) }) continue
            val isHw = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                info.isHardwareAccelerated && !info.isSoftwareOnly
            } else {
                val n = info.name
                !n.startsWith("OMX.google.", ignoreCase = true) &&
                    !n.startsWith("c2.android.", ignoreCase = true) &&
                    !n.startsWith("OMX.ffmpeg.", ignoreCase = true)
            }
            if (isHw) return info
            if (softwareFallback == null) softwareFallback = info
        }
        return softwareFallback
    }

    fun selectCameraId(context: Context, lens: LensChoice): String? {
        val cm = context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val desiredFacing = if (lens == LensChoice.FRONT) {
            CameraCharacteristics.LENS_FACING_FRONT
        } else {
            CameraCharacteristics.LENS_FACING_BACK
        }
        return try {
            val ids = cm.cameraIdList
            ids.firstOrNull { id ->
                cm.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == desiredFacing
            } ?: ids.firstOrNull()
        } catch (t: Throwable) {
            Log.e(TAG, "Failed enumerating cameras", t)
            null
        }
    }

    fun probeProfiles(
        context: Context,
        lens: LensChoice,
        codecType: VideoCodecType
    ): List<ResolutionProfile> {
        val cm = context.applicationContext.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val cameraId = selectCameraId(context, lens) ?: return FALLBACK_PROFILES
        val chars = try { cm.getCameraCharacteristics(cameraId) } catch (_: Throwable) { return FALLBACK_PROFILES }
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return FALLBACK_PROFILES

        val rawSizes = map.getOutputSizes(MediaCodec::class.java)
            ?: map.getOutputSizes(SurfaceTexture::class.java)
            ?: return FALLBACK_PROFILES
        val cameraSizes = rawSizes.filter { it.width >= 320 && it.height >= 240 }
        if (cameraSizes.isEmpty()) return FALLBACK_PROFILES

        val isHevc = codecType == VideoCodecType.HEVC
        val encInfo = selectBestEncoder(codecType) ?: selectBestEncoder(VideoCodecType.H264)
        val effectiveMime = if (encInfo?.supportedTypes?.any { it.equals(codecType.mime, ignoreCase = true) } == true) {
            codecType.mime
        } else {
            VideoCodecType.H264.mime
        }
        val caps = try { encInfo?.getCapabilitiesForType(effectiveMime) } catch (_: Throwable) { null }
        val vcaps = caps?.videoCapabilities

        val wAlign = vcaps?.widthAlignment?.coerceAtLeast(2) ?: 16
        val hAlign = vcaps?.heightAlignment?.coerceAtLeast(2) ?: 16

        val seenKeys = HashSet<String>()
        val results = ArrayList<ResolutionProfile>()

        // 1. Check standard surveillance targets (exact match or aspect-matched camera downscale)
        for (target in STANDARD_TARGETS) {
            val alignedW = alignDimension(target.w, wAlign)
            val alignedH = alignDimension(target.h, hAlign)
            if (alignedW < 320 || alignedH < 240) continue

            val camSize = findExactOrAspectMatchedCameraSize(cameraSizes, alignedW, alignedH) ?: continue
            val maxFps = queryMaxFps(map, camSize)

            val encSupports = if (vcaps != null) {
                isEncoderCapable(vcaps, alignedW, alignedH, maxFps.coerceAtMost(30))
            } else true
            if (!encSupports) continue

            val supportsPortrait = vcaps?.let {
                try { it.isSizeSupported(alignedH, alignedW) } catch (_: Throwable) { false }
            } ?: true

            val key = "${alignedW}x${alignedH}"
            if (!seenKeys.add(key)) continue

            val safeFps = maxFps.coerceIn(10, 60)
            val avcLevel = ResolutionProfile.computeRequiredAvcLevel(alignedW, alignedH, safeFps.coerceAtMost(30))
            val recBitrate = ResolutionProfile.recommendedBitrateKbps(alignedW, alignedH, safeFps.coerceAtMost(30), isHevc)
            results.add(
                ResolutionProfile(
                    width = alignedW,
                    height = alignedH,
                    cameraWidth = camSize.width,
                    cameraHeight = camSize.height,
                    maxFps = safeFps,
                    avcLevel = avcLevel,
                    supportsNativePortrait = supportsPortrait,
                    recommendedBitrateKbps = recBitrate,
                    tag = target.tag
                )
            )
        }

        // 2. Include up to 6 native Camera2 sensor intersection sizes not already represented
        val nativeCandidates = cameraSizes
            .filter { it.width >= it.height && it.width in 640..3840 }
            .sortedByDescending { it.width.toLong() * it.height.toLong() }

        var nativeAdded = 0
        for (sz in nativeCandidates) {
            if (nativeAdded >= 6) break
            val alignedW = alignDimension(sz.width, wAlign)
            val alignedH = alignDimension(sz.height, hAlign)
            val key = "${alignedW}x${alignedH}"
            if (seenKeys.contains(key)) continue

            val aspect = sz.width.toFloat() / sz.height.toFloat()
            if (aspect !in 1.25f..2.35f) continue

            val maxFps = queryMaxFps(map, sz)
            val encSupports = if (vcaps != null) {
                isEncoderCapable(vcaps, alignedW, alignedH, maxFps.coerceAtMost(30))
            } else true
            if (!encSupports) continue

            val supportsPortrait = vcaps?.let {
                try { it.isSizeSupported(alignedH, alignedW) } catch (_: Throwable) { false }
            } ?: true

            seenKeys.add(key)
            val safeFps = maxFps.coerceIn(10, 60)
            results.add(
                ResolutionProfile(
                    width = alignedW,
                    height = alignedH,
                    cameraWidth = sz.width,
                    cameraHeight = sz.height,
                    maxFps = safeFps,
                    avcLevel = ResolutionProfile.computeRequiredAvcLevel(alignedW, alignedH, safeFps.coerceAtMost(30)),
                    supportsNativePortrait = supportsPortrait,
                    recommendedBitrateKbps = ResolutionProfile.recommendedBitrateKbps(alignedW, alignedH, safeFps.coerceAtMost(30), isHevc),
                    tag = "Native"
                )
            )
            nativeAdded++
        }

        if (results.isEmpty()) return FALLBACK_PROFILES
        return results.sortedByDescending { it.width.toLong() * it.height.toLong() }
    }

    fun resolveProfile(
        profiles: List<ResolutionProfile>,
        reqWidth: Int,
        reqHeight: Int
    ): ResolutionProfile {
        if (profiles.isEmpty()) return FALLBACK_PROFILES.first { it.width == 1280 }
        // Exact match
        profiles.firstOrNull { it.width == reqWidth && it.height == reqHeight }?.let { return it }
        // Exact swapped match (e.g., if saved portrait dims)
        profiles.firstOrNull { it.width == reqHeight && it.height == reqWidth }?.let { return it }
        // Closest area match <= requested
        val reqArea = reqWidth.toLong() * reqHeight.toLong()
        profiles.filter { it.width.toLong() * it.height.toLong() <= reqArea }
            .maxByOrNull { it.width.toLong() * it.height.toLong() }
            ?.let { return it }
        // Otherwise 720p or smallest
        return profiles.firstOrNull { it.width == 1280 && it.height == 720 } ?: profiles.last()
    }

    /** Picks a genuine HAL-supported JPEG size for snapshots / MJPEG matching target aspect ratio. */
    fun pickSafeJpegSize(
        chars: CameraCharacteristics?,
        targetW: Int,
        targetH: Int,
        maxWidth: Int = 960
    ): Size {
        val map = chars?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val jpegSizes = map?.getOutputSizes(ImageFormat.JPEG)
        if (jpegSizes == null || jpegSizes.isEmpty()) {
            return Size(640, 480)
        }
        val targetAspect = targetW.toFloat() / targetH.coerceAtLeast(1).toFloat()
        val bounded = jpegSizes.filter { it.width <= maxWidth && it.width >= 320 && it.height >= 240 }
        val pool = if (bounded.isNotEmpty()) bounded else jpegSizes.toList()
        return pool.minByOrNull { sz ->
            val asp = sz.width.toFloat() / sz.height.coerceAtLeast(1).toFloat()
            val aspDiff = abs(asp - targetAspect) * 1000f
            val sizeDiff = abs(sz.width - maxWidth.coerceAtMost(targetW)) * 0.2f
            aspDiff + sizeDiff
        } ?: Size(640, 480)
    }

    /** Computes an aligned dimension rounded down to the encoder's required alignment (or up if too small). */
    private fun alignDimension(value: Int, alignment: Int): Int {
        if (alignment <= 1) return value
        val rem = value % alignment
        if (rem == 0) return value
        val down = value - rem
        val up = down + alignment
        // Choose whichever is closer while keeping 16:9 / 4:3 cleanly
        return if (rem >= alignment / 2) up else down
    }

    private fun findExactOrAspectMatchedCameraSize(
        cameraSizes: List<Size>,
        targetW: Int,
        targetH: Int
    ): Size? {
        cameraSizes.firstOrNull { it.width == targetW && it.height == targetH }?.let { return it }

        val targetAspect = targetW.toFloat() / targetH.toFloat()
        // Allow small alignment tolerance (e.g., 848x480 matching 854x480 or 1280x720 downscale)
        cameraSizes.firstOrNull {
            abs(it.width - targetW) <= 16 && abs(it.height - targetH) <= 16
        }?.let { return it }

        // Otherwise pick smallest larger camera size with matching aspect ratio (within 3%) for clean GL downscale
        val largerMatched = cameraSizes.filter {
            it.width >= targetW && it.height >= targetH &&
                abs((it.width.toFloat() / it.height.toFloat()) - targetAspect) <= 0.05f
        }
        return largerMatched.minByOrNull { it.width.toLong() * it.height.toLong() }
    }

    private fun isEncoderCapable(
        vcaps: MediaCodecInfo.VideoCapabilities,
        w: Int,
        h: Int,
        fps: Int
    ): Boolean {
        return try {
            if (!vcaps.isSizeSupported(w, h)) return false
            val targetFps = fps.coerceIn(10, 30).toDouble()
            // On some vendors areSizeAndRateSupported is overly strict for 4K; fallback to isSizeSupported if min check fails
            vcaps.areSizeAndRateSupported(w, h, targetFps) || vcaps.areSizeAndRateSupported(w, h, 15.0)
        } catch (_: Throwable) {
            false
        }
    }

    private fun queryMaxFps(map: StreamConfigurationMap, size: Size): Int {
        return try {
            val minDurNs = map.getOutputMinFrameDuration(MediaCodec::class.java, size)
            if (minDurNs > 0L) {
                (1_000_000_000.0 / minDurNs.toDouble()).toInt().coerceIn(10, 60)
            } else {
                30
            }
        } catch (_: Throwable) {
            30
        }
    }
}
