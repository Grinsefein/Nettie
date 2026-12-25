package com.camnode.media

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaRecorder
import android.os.Process
import android.util.Log
import com.camnode.net.FrameBufferPool
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Optional AudioRecord -> AAC-LC MediaCodec encoder synchronized to CLOCK_MONOTONIC.
 * Captures verified csd-0 AudioSpecificConfig from INFO_OUTPUT_FORMAT_CHANGED before advertising m=audio in SDP.
 * Zero heap allocation inside the capture/encode hot loop.
 */
class AudioPipeline(
    private val pool: FrameBufferPool,
    private val sampleRate: Int = 44100,
    private val bitrateBps: Int = 64000,
    private val onEncodedAudio: (FrameBufferPool.PacketChunk) -> Unit,
    private val onThreadStarted: (String, Int) -> Unit,
    private val onThreadStopped: (String) -> Unit
) {
    private val tag = "AudioPipeline"
    private val threadName = "Audio"

    private val running = AtomicBoolean(false)
    private var workerThread: Thread? = null
    private var audioRecord: AudioRecord? = null
    private var audioCodec: MediaCodec? = null

    @Volatile var csdReady: Boolean = false
        private set
    @Volatile var audioSpecificConfigHex: String = computeDefaultAscHex(sampleRate)
        private set

    @SuppressLint("MissingPermission")
    fun start(): Boolean {
        if (running.get()) return true
        csdReady = false
        audioSpecificConfigHex = computeDefaultAscHex(sampleRate)

        val minBuf = AudioRecord.getMinBufferSize(
            sampleRate,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        if (minBuf <= 0) {
            Log.e(tag, "Invalid AudioRecord buffer size for $sampleRate Hz")
            return false
        }
        val recBufSize = (minBuf * 2).coerceAtLeast(4096)
        return try {
            val rec = AudioRecord(
                MediaRecorder.AudioSource.CAMCORDER,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                recBufSize
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                return false
            }

            val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sampleRate, 1).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, recBufSize)
            }
            val mc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC).apply {
                configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                start()
            }

            audioRecord = rec
            audioCodec = mc
            rec.startRecording()
            running.set(true)
            workerThread = Thread({ loop(rec, mc) }, "CamNode-Audio").apply {
                isDaemon = true
                start()
            }
            Log.i(tag, "AudioPipeline started: AAC-LC ${sampleRate}Hz ${bitrateBps / 1000}kbps")
            true
        } catch (t: Throwable) {
            Log.e(tag, "AudioPipeline start failed", t)
            stop()
            false
        }
    }

    fun stop() {
        running.set(false)
        csdReady = false
        workerThread?.let { t ->
            try { t.join(1500) } catch (_: InterruptedException) {}
        }
        workerThread = null
        try { audioRecord?.stop() } catch (_: Throwable) {}
        try { audioRecord?.release() } catch (_: Throwable) {}
        audioRecord = null
        try { audioCodec?.stop() } catch (_: Throwable) {}
        try { audioCodec?.release() } catch (_: Throwable) {}
        audioCodec = null
    }

    private fun loop(rec: AudioRecord, mc: MediaCodec) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        onThreadStarted(threadName, Process.myTid())

        val pcmBuf = ByteArray(2048)
        val outInfo = MediaCodec.BufferInfo()
        val audioTs = AudioTimestamp()
        var fallbackPtsNs = System.nanoTime()

        try {
            while (running.get()) {
                val read = rec.read(pcmBuf, 0, pcmBuf.size)
                if (read <= 0) continue

                val samplesRead = read / 2
                val frameDurationNs = (samplesRead * 1_000_000_000L) / sampleRate
                val ptsNs = if (rec.getTimestamp(audioTs, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS &&
                    audioTs.nanoTime > 0L
                ) {
                    val drifted = kotlin.math.abs(audioTs.nanoTime - fallbackPtsNs) > 40_000_000L
                    if (drifted) fallbackPtsNs = audioTs.nanoTime
                    val res = audioTs.nanoTime
                    fallbackPtsNs += frameDurationNs
                    res
                } else {
                    val res = fallbackPtsNs
                    fallbackPtsNs += frameDurationNs
                    val now = System.nanoTime()
                    if (kotlin.math.abs(now - fallbackPtsNs) > 100_000_000L) {
                        fallbackPtsNs = now
                    }
                    res
                }

                val inIdx = try { mc.dequeueInputBuffer(10_000L) } catch (_: Throwable) { -1 }
                if (inIdx >= 0) {
                    val inBuf = mc.getInputBuffer(inIdx)
                    if (inBuf != null) {
                        inBuf.clear()
                        val copyLen = read.coerceAtMost(inBuf.remaining())
                        inBuf.put(pcmBuf, 0, copyLen)
                        mc.queueInputBuffer(inIdx, 0, copyLen, ptsNs / 1000L, 0)
                    }
                }

                while (running.get()) {
                    val outIdx = try { mc.dequeueOutputBuffer(outInfo, 0L) } catch (_: Throwable) { -1 }
                    if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        captureCsdFromFormat(mc.outputFormat)
                        continue
                    }
                    if (outIdx < 0) break
                    val outBuf = mc.getOutputBuffer(outIdx)
                    if (outBuf != null && outInfo.size > 0) {
                        if ((outInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            val dup = outBuf.duplicate()
                            dup.limit(outInfo.offset + outInfo.size)
                            dup.position(outInfo.offset)
                            val bytes = ByteArray(outInfo.size)
                            dup.get(bytes)
                            if (bytes.size >= 2) {
                                audioSpecificConfigHex = bytes.joinToString("") { String.format(Locale.US, "%02X", it.toInt() and 0xFF) }
                                csdReady = true
                            }
                        } else {
                            val chunk = pool.acquireAndCopy(
                                outBuf, outInfo.offset, outInfo.size,
                                FrameBufferPool.TRACK_AUDIO, outInfo.presentationTimeUs * 1000L, false
                            )
                            if (chunk != null) {
                                try {
                                    onEncodedAudio(chunk)
                                } finally {
                                    chunk.release()
                                }
                            }
                        }
                    }
                    mc.releaseOutputBuffer(outIdx, false)
                }
            }
        } finally {
            onThreadStopped(threadName)
        }
    }

    private fun captureCsdFromFormat(fmt: MediaFormat) {
        val csd0 = fmt.getByteBuffer("csd-0") ?: return
        val dup = csd0.duplicate()
        val bytes = ByteArray(dup.remaining())
        dup.get(bytes)
        if (bytes.size >= 2) {
            audioSpecificConfigHex = bytes.joinToString("") { String.format(Locale.US, "%02X", it.toInt() and 0xFF) }
            csdReady = true
            Log.i(tag, "Audio CSD ready: config=$audioSpecificConfigHex")
        }
    }

    companion object {
        private fun computeDefaultAscHex(sr: Int): String {
            val srIdx = sampleRateIndex(sr)
            // AAC-LC (objectType=2), mono (channels=1)
            val byte0 = (2 shl 3) or (srIdx shr 1)
            val byte1 = ((srIdx and 1) shl 7) or (1 shl 3)
            return String.format(Locale.US, "%02X%02X", byte0 and 0xFF, byte1 and 0xFF)
        }

        private fun sampleRateIndex(sr: Int): Int = when (sr) {
            96000 -> 0
            88200 -> 1
            64000 -> 2
            48000 -> 3
            44100 -> 4
            32000 -> 5
            24000 -> 6
            22050 -> 7
            16000 -> 8
            12000 -> 9
            11025 -> 10
            8000 -> 11
            else -> 4
        }
    }
}
