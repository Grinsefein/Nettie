package com.camnode.net

import com.camnode.media.CsdParser
import java.util.Locale
import kotlin.random.Random

/**
 * Zero-allocation RFC 6184 (H.264), RFC 7798 (HEVC), and RFC 3640 (AAC-LC) RTP packetizer
 * plus RTCP Sender Report (SR) builder and Receiver Report (RR) loss parser.
 *
 * Strict MTU ceiling = 1360 bytes payload to leave headroom for WireGuard/Tailscale/PPPoE/IPv6.
 */
class RtpPacketizer(
    val ssrcVideo: Int = Random.nextInt(),
    val ssrcAudio: Int = Random.nextInt(),
    val videoPayloadType: Int = 96,
    val audioPayloadType: Int = 97,
    private val audioSampleRate: Int = 44100
) {
    companion object {
        const val MAX_RTP_PAYLOAD = 1360
        const val RTP_HEADER_LEN = 12
        const val MAX_PACKET_SIZE = RTP_HEADER_LEN + MAX_RTP_PAYLOAD + 16
        const val PT_RTCP_SR = 200
        const val PT_RTCP_RR = 201
    }

    // Reusable per-session scratch buffer (ZERO allocation per packet)
    private val packetBuf = ByteArray(MAX_PACKET_SIZE)
    private val srBuf = ByteArray(28)

    private var videoSeq = Random.nextInt(0, 0xFFFF)
    private var audioSeq = Random.nextInt(0, 0xFFFF)
    private var videoBasePtsNs = -1L
    private var audioBasePtsNs = -1L
    private val videoBaseRtpTs = Random.nextInt(0, 0x7FFFFFFF).toLong()
    private val audioBaseRtpTs = Random.nextInt(0, 0x7FFFFFFF).toLong()

    private var videoPacketCount = 0L
    private var videoOctetCount = 0L
    // Initialize to videoBaseRtpTs so RTSP PLAY RTP-Info matches the very first RTP packet!
    private var lastVideoRtpTs = videoBaseRtpTs
    private var lastVideoDeltaNs = 0L

    val currentVideoSeq: Int get() = videoSeq and 0xFFFF
    val currentVideoRtpTs: Long get() = lastVideoRtpTs and 0xFFFFFFFFL
    val videoSsrcHex: String get() = String.format(Locale.US, "%08X", ssrcVideo)
    val audioSsrcHex: String get() = String.format(Locale.US, "%08X", ssrcAudio)

    /**
     * Packetizes an encoded video chunk (Annex-B) and invokes [sink] with (packetBuf, length)
     * for each RTP packet produced. Caller must write/copy immediately before returning.
     */
    fun packetizeVideo(
        chunk: FrameBufferPool.PacketChunk,
        isHevc: Boolean,
        stapAEnabled: Boolean,
        csd: CsdParser.CodecParameterSets?,
        sink: (data: ByteArray, length: Int) -> Unit
    ) {
        if (videoBasePtsNs < 0L) videoBasePtsNs = chunk.presentationTimeNs
        var deltaNs = chunk.presentationTimeNs - videoBasePtsNs
        if (deltaNs < lastVideoDeltaNs) {
            deltaNs = lastVideoDeltaNs + 1_000_000L
        }
        lastVideoDeltaNs = deltaNs

        // Overflow-safe 90 kHz clock calculation
        val sec = deltaNs / 1_000_000_000L
        val remNs = deltaNs % 1_000_000_000L
        val rtpTs = (videoBaseRtpTs + sec * 90_000L + (remNs * 90_000L) / 1_000_000_000L) and 0xFFFFFFFFL
        lastVideoRtpTs = rtpTs

        var emittedParams = false
        // Before every IDR slice, emit STAP-A (H.264) or individual VPS/SPS/PPS packets with M=0
        if (chunk.isKeyFrame && csd != null && csd.hasRequired) {
            val sps = csd.sps
            val pps = csd.pps
            if (!isHevc && stapAEnabled && sps != null && pps != null && sps.isNotEmpty() && pps.isNotEmpty()) {
                emitStapA(sps, pps, rtpTs, sink)
                emittedParams = true
            } else {
                csd.vps?.let { if (it.isNotEmpty()) emitSingleNal(it, 0, it.size, rtpTs, marker = false, sink = sink) }
                sps?.let { if (it.isNotEmpty()) emitSingleNal(it, 0, it.size, rtpTs, marker = false, sink = sink) }
                pps?.let { if (it.isNotEmpty()) emitSingleNal(it, 0, it.size, rtpTs, marker = false, sink = sink) }
                emittedParams = true
            }
        }

        // Two-pass count to guarantee RTP Marker bit (M=1) lands ONLY on the final packet of the access unit
        var nalCount = 0
        CsdParser.forEachNalUnit(chunk.data, 0, chunk.length) { d, off, len ->
            if (len > 0 && !shouldSkipDuplicateParam(emittedParams, isHevc, d[off])) nalCount++
        }
        var nalIdx = 0
        CsdParser.forEachNalUnit(chunk.data, 0, chunk.length) { data, off, len ->
            if (len <= 0 || shouldSkipDuplicateParam(emittedParams, isHevc, data[off])) return@forEachNalUnit
            nalIdx++
            val isLastNal = (nalIdx == nalCount)
            if (len <= MAX_RTP_PAYLOAD) {
                emitSingleNal(data, off, len, rtpTs, isLastNal, sink)
            } else if (isHevc) {
                emitHevcFu(data, off, len, rtpTs, isLastNal, sink)
            } else {
                emitH264FuA(data, off, len, rtpTs, isLastNal, sink)
            }
        }
    }

    private fun shouldSkipDuplicateParam(emittedParams: Boolean, isHevc: Boolean, headerByte: Byte): Boolean {
        if (!emittedParams) return false
        val t = CsdParser.nalUnitType(isHevc, headerByte)
        return if (isHevc) (t == 32 || t == 33 || t == 34) else (t == 7 || t == 8)
    }

    /**
     * Packetizes an AAC-LC access unit per RFC 3640 (AAC-hbr) with 4-byte AU-header block.
     */
    fun packetizeAudioAac(
        chunk: FrameBufferPool.PacketChunk,
        sink: (data: ByteArray, length: Int) -> Unit
    ) {
        if (chunk.length <= 0 || chunk.length > MAX_RTP_PAYLOAD - 4) return
        if (audioBasePtsNs < 0L) audioBasePtsNs = chunk.presentationTimeNs
        val deltaNs = (chunk.presentationTimeNs - audioBasePtsNs).coerceAtLeast(0L)
        val sec = deltaNs / 1_000_000_000L
        val remNs = deltaNs % 1_000_000_000L
        val rtpTs = (audioBaseRtpTs + sec * audioSampleRate + (remNs * audioSampleRate) / 1_000_000_000L) and 0xFFFFFFFFL

        writeRtpHeader(audioPayloadType, audioSeq++, marker = true, rtpTs = rtpTs, ssrc = ssrcAudio)
        // AU-headers-length = 16 bits (0x00, 0x10)
        packetBuf[12] = 0x00
        packetBuf[13] = 0x10
        // 13-bit AU-size + 3-bit AU-index (0)
        val auSize = chunk.length
        packetBuf[14] = ((auSize shr 5) and 0xFF).toByte()
        packetBuf[15] = ((auSize and 0x1F) shl 3).toByte()
        System.arraycopy(chunk.data, 0, packetBuf, 16, chunk.length)
        sink(packetBuf, 16 + chunk.length)
    }

    /**
     * Builds a 28-byte RTCP Sender Report (SR, PT=200) for the video track.
     */
    fun buildVideoSenderReport(wallTimeMs: Long): ByteArray {
        val ntpSec = (wallTimeMs / 1000L) + 2208988800L
        val ntpFrac = ((wallTimeMs % 1000L) * 0x100000000L) / 1000L

        srBuf[0] = 0x80.toByte() // V=2, P=0, RC=0
        srBuf[1] = PT_RTCP_SR.toByte()
        srBuf[2] = 0x00
        srBuf[3] = 0x06 // length = 6 (7 * 4 = 28 bytes)
        writeIntBe(srBuf, 4, ssrcVideo)
        writeIntBe(srBuf, 8, ntpSec.toInt())
        writeIntBe(srBuf, 12, ntpFrac.toInt())
        writeIntBe(srBuf, 16, lastVideoRtpTs.toInt())
        writeIntBe(srBuf, 20, videoPacketCount.toInt())
        writeIntBe(srBuf, 24, videoOctetCount.toInt())
        return srBuf
    }

    /**
     * Parses an incoming RTCP packet; if it is a Receiver Report (PT=201),
     * returns fractionLost in [0.0..1.0], else null.
     */
    fun parseRtcpFractionLost(data: ByteArray, offset: Int, length: Int): Float? {
        if (length < 16) return null
        val pt = data[offset + 1].toInt() and 0xFF
        val rc = data[offset].toInt() and 0x1F
        if (pt == PT_RTCP_RR && rc >= 1) {
            val frac = data[offset + 12].toInt() and 0xFF
            return frac / 256f
        }
        return null
    }

    private fun emitStapA(
        sps: ByteArray,
        pps: ByteArray,
        rtpTs: Long,
        sink: (ByteArray, Int) -> Unit
    ) {
        val totalLen = 1 + 2 + sps.size + 2 + pps.size
        if (totalLen > MAX_RTP_PAYLOAD) {
            emitSingleNal(sps, 0, sps.size, rtpTs, false, sink)
            emitSingleNal(pps, 0, pps.size, rtpTs, false, sink)
            return
        }
        writeRtpHeader(videoPayloadType, videoSeq++, marker = false, rtpTs = rtpTs, ssrc = ssrcVideo)
        var pos = RTP_HEADER_LEN
        val maxNri = maxOf(sps[0].toInt() and 0x60, pps[0].toInt() and 0x60)
        packetBuf[pos++] = (maxNri or 24).toByte() // STAP-A type 24
        packetBuf[pos++] = ((sps.size shr 8) and 0xFF).toByte()
        packetBuf[pos++] = (sps.size and 0xFF).toByte()
        System.arraycopy(sps, 0, packetBuf, pos, sps.size)
        pos += sps.size
        packetBuf[pos++] = ((pps.size shr 8) and 0xFF).toByte()
        packetBuf[pos++] = (pps.size and 0xFF).toByte()
        System.arraycopy(pps, 0, packetBuf, pos, pps.size)
        pos += pps.size
        recordVideoStats(pos - RTP_HEADER_LEN)
        sink(packetBuf, pos)
    }

    private fun emitSingleNal(
        data: ByteArray,
        off: Int,
        len: Int,
        rtpTs: Long,
        marker: Boolean,
        sink: (ByteArray, Int) -> Unit
    ) {
        writeRtpHeader(videoPayloadType, videoSeq++, marker = marker, rtpTs = rtpTs, ssrc = ssrcVideo)
        System.arraycopy(data, off, packetBuf, RTP_HEADER_LEN, len)
        recordVideoStats(len)
        sink(packetBuf, RTP_HEADER_LEN + len)
    }

    private fun emitH264FuA(
        data: ByteArray,
        off: Int,
        len: Int,
        rtpTs: Long,
        isLastNal: Boolean,
        sink: (ByteArray, Int) -> Unit
    ) {
        val nalHeader = data[off].toInt() and 0xFF
        val nri = nalHeader and 0x60
        val nalType = nalHeader and 0x1F
        val fuIndicator = (nri or 28).toByte() // FU-A type 28

        val maxChunk = MAX_RTP_PAYLOAD - 2
        var srcPos = off + 1
        val end = off + len
        var first = true
        while (srcPos < end) {
            val remaining = end - srcPos
            val chunkLen = remaining.coerceAtMost(maxChunk)
            val last = (srcPos + chunkLen >= end)
            var fuHeader = nalType
            if (first) fuHeader = fuHeader or 0x80 // S bit
            if (last) fuHeader = fuHeader or 0x40  // E bit

            writeRtpHeader(videoPayloadType, videoSeq++, marker = (last && isLastNal), rtpTs = rtpTs, ssrc = ssrcVideo)
            packetBuf[RTP_HEADER_LEN] = fuIndicator
            packetBuf[RTP_HEADER_LEN + 1] = fuHeader.toByte()
            System.arraycopy(data, srcPos, packetBuf, RTP_HEADER_LEN + 2, chunkLen)
            recordVideoStats(chunkLen + 2)
            sink(packetBuf, RTP_HEADER_LEN + 2 + chunkLen)

            srcPos += chunkLen
            first = false
        }
    }

    private fun emitHevcFu(
        data: ByteArray,
        off: Int,
        len: Int,
        rtpTs: Long,
        isLastNal: Boolean,
        sink: (ByteArray, Int) -> Unit
    ) {
        if (len < 3) return
        val hdr0 = data[off].toInt() and 0xFF
        val hdr1 = data[off + 1].toInt() and 0xFF
        val nalType = (hdr0 shr 1) and 0x3F
        // HEVC FU PayloadHdr has type=49, preserving F, LayerId, TID
        val fuHdr0 = ((hdr0 and 0x81) or (49 shl 1)).toByte()
        val fuHdr1 = hdr1.toByte()

        val maxChunk = MAX_RTP_PAYLOAD - 3
        var srcPos = off + 2
        val end = off + len
        var first = true
        while (srcPos < end) {
            val remaining = end - srcPos
            val chunkLen = remaining.coerceAtMost(maxChunk)
            val last = (srcPos + chunkLen >= end)
            var fuHeader = nalType
            if (first) fuHeader = fuHeader or 0x80
            if (last) fuHeader = fuHeader or 0x40

            writeRtpHeader(videoPayloadType, videoSeq++, marker = (last && isLastNal), rtpTs = rtpTs, ssrc = ssrcVideo)
            packetBuf[RTP_HEADER_LEN] = fuHdr0
            packetBuf[RTP_HEADER_LEN + 1] = fuHdr1
            packetBuf[RTP_HEADER_LEN + 2] = fuHeader.toByte()
            System.arraycopy(data, srcPos, packetBuf, RTP_HEADER_LEN + 3, chunkLen)
            recordVideoStats(chunkLen + 3)
            sink(packetBuf, RTP_HEADER_LEN + 3 + chunkLen)

            srcPos += chunkLen
            first = false
        }
    }

    private fun writeRtpHeader(pt: Int, seq: Int, marker: Boolean, rtpTs: Long, ssrc: Int) {
        packetBuf[0] = 0x80.toByte() // V=2
        packetBuf[1] = ((if (marker) 0x80 else 0x00) or (pt and 0x7F)).toByte()
        packetBuf[2] = ((seq shr 8) and 0xFF).toByte()
        packetBuf[3] = (seq and 0xFF).toByte()
        writeIntBe(packetBuf, 4, rtpTs.toInt())
        writeIntBe(packetBuf, 8, ssrc)
    }

    private fun recordVideoStats(payloadBytes: Int) {
        videoPacketCount++
        videoOctetCount += payloadBytes.toLong()
    }

    private fun writeIntBe(buf: ByteArray, pos: Int, value: Int) {
        buf[pos] = ((value ushr 24) and 0xFF).toByte()
        buf[pos + 1] = ((value ushr 16) and 0xFF).toByte()
        buf[pos + 2] = ((value ushr 8) and 0xFF).toByte()
        buf[pos + 3] = (value and 0xFF).toByte()
    }
}
