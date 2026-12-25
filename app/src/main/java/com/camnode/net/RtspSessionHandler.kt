package com.camnode.net

import android.util.Base64
import java.security.MessageDigest
import java.util.Locale

/**
 * Shared RFC 2326 RTSP protocol parser and response formatter.
 * Handles OPTIONS, DESCRIBE, SETUP (TCP interleaved & UDP unicast), PLAY, PAUSE, GET_PARAMETER, TEARDOWN.
 */
object RtspSessionHandler {

    data class RtspRequest(
        val method: String,
        val uri: String,
        val headers: Map<String, String>,
        val cseq: String
    )

    data class TransportSetup(
        val isTcpInterleaved: Boolean,
        val interleavedRtp: Int = 0,
        val interleavedRtcp: Int = 1,
        val clientRtpPort: Int = 50000,
        val clientRtcpPort: Int = 50001
    )

    fun parseRequest(raw: String): RtspRequest? {
        val lines = raw.split("\r\n")
        if (lines.isEmpty()) return null
        val startParts = lines[0].split(' ')
        if (startParts.size < 2) return null
        val method = startParts[0].uppercase(Locale.US)
        val uri = startParts[1]
        val headers = HashMap<String, String>(lines.size)
        for (i in 1 until lines.size) {
            val colon = lines[i].indexOf(':')
            if (colon > 0) {
                headers[lines[i].substring(0, colon).trim().lowercase(Locale.US)] =
                    lines[i].substring(colon + 1).trim()
            }
        }
        val cseq = headers["cseq"] ?: "1"
        return RtspRequest(method, uri, headers, cseq)
    }

    fun parseTransport(transportHeader: String?, isAudioTrack: Boolean): TransportSetup {
        val hdr = transportHeader ?: "RTP/AVP/TCP;unicast;interleaved=0-1"
        return if (hdr.contains("TCP", ignoreCase = true)) {
            val match = Regex("interleaved=(\\d+)-(\\d+)", RegexOption.IGNORE_CASE).find(hdr)
            val defRtp = if (isAudioTrack) 2 else 0
            val defRtcp = defRtp + 1
            TransportSetup(
                isTcpInterleaved = true,
                interleavedRtp = match?.groupValues?.get(1)?.toIntOrNull() ?: defRtp,
                interleavedRtcp = match?.groupValues?.get(2)?.toIntOrNull() ?: defRtcp
            )
        } else {
            val match = Regex("client_port=(\\d+)-(\\d+)", RegexOption.IGNORE_CASE).find(hdr)
            TransportSetup(
                isTcpInterleaved = false,
                clientRtpPort = match?.groupValues?.get(1)?.toIntOrNull() ?: 50000,
                clientRtcpPort = match?.groupValues?.get(2)?.toIntOrNull() ?: 50001
            )
        }
    }

    fun buildResponseBytes(
        code: Int,
        reason: String,
        cseq: String,
        extraHeaders: List<String> = emptyList(),
        body: ByteArray? = null
    ): ByteArray {
        val sb = StringBuilder(256)
        sb.append("RTSP/1.0 ").append(code).append(' ').append(reason).append("\r\n")
        sb.append("CSeq: ").append(cseq).append("\r\n")
        sb.append("Server: CamNode/1.0\r\n")
        for (h in extraHeaders) sb.append(h).append("\r\n")
        if (body != null) {
            sb.append("Content-Length: ").append(body.size).append("\r\n")
        }
        sb.append("\r\n")
        return sb.toString().toByteArray(Charsets.UTF_8)
    }

    fun verifyBasicAuth(header: String?, expectedUser: String, expectedPass: String): Boolean {
        if (header == null || !header.startsWith("Basic ", ignoreCase = true)) return false
        val expected = Base64.encodeToString("$expectedUser:$expectedPass".toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        val actual = header.substring(6).trim()
        return MessageDigest.isEqual(
            expected.toByteArray(Charsets.UTF_8),
            actual.toByteArray(Charsets.UTF_8)
        )
    }

    fun normalizeBaseUri(reqUri: String, localIp: String, port: Int, path: String): String {
        return if (reqUri.startsWith("rtsp://", ignoreCase = true)) {
            if (reqUri.endsWith("/")) reqUri else "$reqUri/"
        } else {
            "rtsp://$localIp:$port$path/"
        }
    }
}
