package com.camnode.media

import android.util.Base64
import java.util.Locale

/**
 * Zero-allocation Annex-B start-code scanner and H.264/HEVC CSD (VPS/SPS/PPS) extractor.
 */
object CsdParser {

    data class CodecParameterSets(
        val isHevc: Boolean,
        val vps: ByteArray? = null,
        val sps: ByteArray? = null,
        val pps: ByteArray? = null
    ) {
        val hasRequired: Boolean
            get() = sps != null && pps != null

        val profileLevelIdHex: String
            get() {
                val s = sps ?: return "42C01F"
                if (s.size < 4) return "42C01F"
                return String.format(
                    Locale.US,
                    "%02X%02X%02X",
                    s[1].toInt() and 0xFF,
                    s[2].toInt() and 0xFF,
                    s[3].toInt() and 0xFF
                )
            }

        val spropParameterSetsBase64: String
            get() {
                val s = sps ?: return ""
                val p = pps ?: return ""
                return Base64.encodeToString(s, Base64.NO_WRAP) + "," +
                    Base64.encodeToString(p, Base64.NO_WRAP)
            }

        val hevcSpropVps: String get() = vps?.let { Base64.encodeToString(it, Base64.NO_WRAP) } ?: ""
        val hevcSpropSps: String get() = sps?.let { Base64.encodeToString(it, Base64.NO_WRAP) } ?: ""
        val hevcSpropPps: String get() = pps?.let { Base64.encodeToString(it, Base64.NO_WRAP) } ?: ""

        /** Merges newly received parameter sets with existing ones so split SPS/PPS configs never wipe each other. */
        fun merge(other: CodecParameterSets): CodecParameterSets = CodecParameterSets(
            isHevc = other.isHevc,
            vps = other.vps ?: vps,
            sps = other.sps ?: sps,
            pps = other.pps ?: pps
        )
    }

    /**
     * Parses concatenated csd-0 / csd-1 Annex-B buffers into stripped VPS/SPS/PPS NAL units.
     */
    fun parseCsd(isHevc: Boolean, csd0: ByteArray?, csd1: ByteArray?): CodecParameterSets {
        var vps: ByteArray? = null
        var sps: ByteArray? = null
        var pps: ByteArray? = null

        val combined = when {
            csd0 != null && csd1 != null -> ByteArray(csd0.size + csd1.size).also {
                System.arraycopy(csd0, 0, it, 0, csd0.size)
                System.arraycopy(csd1, 0, it, csd0.size, csd1.size)
            }
            csd0 != null -> csd0
            csd1 != null -> csd1
            else -> return CodecParameterSets(isHevc)
        }

        forEachNalUnit(combined, 0, combined.size) { data, offset, length ->
            if (length <= 0) return@forEachNalUnit
            val nalType = nalUnitType(isHevc, data[offset])
            if (isHevc) {
                when (nalType) {
                    32 -> vps = data.copyOfRange(offset, offset + length)
                    33 -> sps = data.copyOfRange(offset, offset + length)
                    34 -> pps = data.copyOfRange(offset, offset + length)
                }
            } else {
                when (nalType) {
                    7 -> sps = data.copyOfRange(offset, offset + length)
                    8 -> pps = data.copyOfRange(offset, offset + length)
                }
            }
        }
        return CodecParameterSets(isHevc, vps, sps, pps)
    }

    fun nalUnitType(isHevc: Boolean, headerByte: Byte): Int =
        if (isHevc) (headerByte.toInt() shr 1) and 0x3F else headerByte.toInt() and 0x1F

    fun isIdrNal(isHevc: Boolean, headerByte: Byte): Boolean {
        val type = nalUnitType(isHevc, headerByte)
        return if (isHevc) type in 19..21 else type == 5
    }

    /**
     * Iterates over every Annex-B NAL unit inside [data[startOffset..startOffset+length)]
     * with start codes stripped and ZERO heap allocation.
     */
    inline fun forEachNalUnit(
        data: ByteArray,
        startOffset: Int,
        length: Int,
        action: (data: ByteArray, nalOffset: Int, nalLength: Int) -> Unit
    ) {
        val end = startOffset + length
        var pos = findStartCode(data, startOffset, end)
        if (pos < 0) {
            // Buffer has no Annex-B prefix; emit whole payload as a single NAL
            if (length > 0) action(data, startOffset, length)
            return
        }

        while (pos < end) {
            val scLen = if (pos + 3 < end && data[pos] == 0.toByte() && data[pos + 1] == 0.toByte() &&
                data[pos + 2] == 0.toByte() && data[pos + 3] == 1.toByte()
            ) 4 else 3
            val nalStart = pos + scLen
            val nextSc = findStartCode(data, nalStart, end)
            val nalEnd = if (nextSc < 0) end else nextSc
            // Trim trailing zero padding bytes before next start code
            var trimmedEnd = nalEnd
            while (trimmedEnd > nalStart && data[trimmedEnd - 1] == 0.toByte()) {
                trimmedEnd--
            }
            if (trimmedEnd > nalStart) {
                action(data, nalStart, trimmedEnd - nalStart)
            }
            if (nextSc < 0) break
            pos = nextSc
        }
    }

    fun findStartCode(data: ByteArray, from: Int, end: Int): Int {
        var i = from
        val limit = end - 3
        while (i <= limit) {
            if (data[i] == 0.toByte() && data[i + 1] == 0.toByte()) {
                if (data[i + 2] == 1.toByte()) return i
                if (i + 3 < end && data[i + 2] == 0.toByte() && data[i + 3] == 1.toByte()) return i
            }
            i++
        }
        return -1
    }
}
