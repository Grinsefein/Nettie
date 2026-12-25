package com.camnode.net

import com.camnode.media.CsdParser
import kotlin.random.Random

/**
 * Generates strict RFC 4566 / RFC 6184 / RFC 7798 / RFC 3640 SDP payloads for VLC & MediaMTX.
 * Never emits m=audio unless audio is enabled AND its AAC csd-0 config is ready.
 */
object SdpBuilder {

    fun build(
        hostIp: String,
        isHevc: Boolean,
        csd: CsdParser.CodecParameterSets?,
        includeAudio: Boolean,
        audioCsdReady: Boolean,
        audioSampleRate: Int,
        audioConfigHex: String,
        videoPt: Int = 96,
        audioPt: Int = 97,
        sessionId: Long = Random.nextLong(1L, Int.MAX_VALUE.toLong())
    ): String {
        val sb = StringBuilder(512)
        sb.append("v=0\r\n")
        sb.append("o=- ").append(sessionId).append(" 1 IN IP4 ").append(hostIp).append("\r\n")
        sb.append("s=CamNode Live\r\n")
        sb.append("c=IN IP4 0.0.0.0\r\n")
        sb.append("t=0 0\r\n")
        sb.append("a=tool:CamNode\r\n")
        sb.append("a=control:*\r\n")

        // Video track (trackID=0)
        sb.append("m=video 0 RTP/AVP ").append(videoPt).append("\r\n")
        if (isHevc) {
            sb.append("a=rtpmap:").append(videoPt).append(" H265/90000\r\n")
            if (csd != null && csd.hasRequired) {
                val parts = ArrayList<String>(3)
                if (csd.hevcSpropVps.isNotEmpty()) parts.add("sprop-vps=${csd.hevcSpropVps}")
                if (csd.hevcSpropSps.isNotEmpty()) parts.add("sprop-sps=${csd.hevcSpropSps}")
                if (csd.hevcSpropPps.isNotEmpty()) parts.add("sprop-pps=${csd.hevcSpropPps}")
                sb.append("a=fmtp:").append(videoPt).append(' ')
                    .append(parts.joinToString(";")).append("\r\n")
            }
        } else {
            sb.append("a=rtpmap:").append(videoPt).append(" H264/90000\r\n")
            if (csd != null && csd.hasRequired) {
                sb.append("a=fmtp:").append(videoPt)
                    .append(" packetization-mode=1;profile-level-id=")
                    .append(csd.profileLevelIdHex)
                    .append(";sprop-parameter-sets=")
                    .append(csd.spropParameterSetsBase64)
                    .append("\r\n")
            } else {
                sb.append("a=fmtp:").append(videoPt).append(" packetization-mode=1\r\n")
            }
        }
        sb.append("a=control:trackID=0\r\n")

        // Optional AAC-LC audio track (trackID=1) — ONLY when enabled and CSD is verified
        if (includeAudio && audioCsdReady && audioConfigHex.isNotBlank()) {
            sb.append("m=audio 0 RTP/AVP ").append(audioPt).append("\r\n")
            sb.append("a=rtpmap:").append(audioPt).append(" mpeg4-generic/")
                .append(audioSampleRate).append("/1\r\n")
            sb.append("a=fmtp:").append(audioPt)
                .append(" streamtype=5;profile-level-id=1;mode=AAC-hbr;sizelength=13;indexlength=3;indexdeltalength=3;config=")
                .append(audioConfigHex)
                .append("\r\n")
            sb.append("a=control:trackID=1\r\n")
        }
        return sb.toString()
    }
}
