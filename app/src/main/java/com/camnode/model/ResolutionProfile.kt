package com.camnode.model

import android.media.MediaCodecInfo
import kotlin.math.ceil

/**
 * Validated resolution profile produced by intersecting Camera2 output sizes
 * with hardware MediaCodec VideoCapabilities.
 */
data class ResolutionProfile(
    val width: Int,
    val height: Int,
    val cameraWidth: Int = width,
    val cameraHeight: Int = height,
    val maxFps: Int = 30,
    val avcLevel: Int = MediaCodecInfo.CodecProfileLevel.AVCLevel31,
    val supportsNativePortrait: Boolean = true,
    val recommendedBitrateKbps: Int = 2500,
    val tag: String = "",
    val requiresDownscale: Boolean = (cameraWidth != width || cameraHeight != height)
) {
    val aspectLabel: String
        get() {
            val r = width.toFloat() / height.coerceAtLeast(1).toFloat()
            return when {
                r in 1.72f..1.84f -> "16:9"
                r in 1.28f..1.39f -> "4:3"
                r in 1.95f..2.30f -> "2:1+"
                else -> String.format("%.2f:1", r)
            }
        }

    val displayLabel: String
        get() {
            val prefix = if (tag.isNotEmpty()) "$tag " else ""
            val portraitNote = if (supportsNativePortrait) "" else " (L-only)"
            return "$prefix${width}×${height} ($aspectLabel, ${maxFps}fps)$portraitNote"
        }

    val key: String get() = "${width}x${height}"

    companion object {
        fun computeRequiredAvcLevel(width: Int, height: Int, fps: Int): Int {
            val mbW = ceil(width / 16.0).toLong()
            val mbH = ceil(height / 16.0).toLong()
            val mbFrame = mbW * mbH
            val mbPerSec = mbFrame * fps.coerceAtLeast(15)
            return when {
                mbPerSec <= 40_500L && mbFrame <= 3_600L -> MediaCodecInfo.CodecProfileLevel.AVCLevel31
                mbPerSec <= 108_000L && mbFrame <= 5_120L -> MediaCodecInfo.CodecProfileLevel.AVCLevel32
                mbPerSec <= 245_760L && mbFrame <= 8_192L -> MediaCodecInfo.CodecProfileLevel.AVCLevel4
                mbPerSec <= 522_240L && mbFrame <= 8_704L -> MediaCodecInfo.CodecProfileLevel.AVCLevel42
                mbPerSec <= 589_824L && mbFrame <= 22_080L -> MediaCodecInfo.CodecProfileLevel.AVCLevel5
                else -> MediaCodecInfo.CodecProfileLevel.AVCLevel51
            }
        }

        fun recommendedBitrateKbps(width: Int, height: Int, fps: Int, isHevc: Boolean): Int {
            val pixels = width.toLong() * height.toLong()
            val base = when {
                pixels >= 3840L * 2160L -> 14_000
                pixels >= 2560L * 1440L -> 8_000
                pixels >= 1920L * 1080L -> 4_500
                pixels >= 1440L * 1080L -> 3_600
                pixels >= 1280L * 720L -> 2_500
                pixels >= 960L * 720L -> 2_000
                pixels >= 848L * 480L -> 1_350
                pixels >= 640L * 480L -> 1_100
                else -> 800
            }
            val fpsScale = if (fps <= 15) 0.65f else if (fps >= 50) 1.35f else 1.0f
            val codecScale = if (isHevc) 0.72f else 1.0f
            return (base * fpsScale * codecScale).toInt().coerceIn(400, 20_000)
        }
    }
}
