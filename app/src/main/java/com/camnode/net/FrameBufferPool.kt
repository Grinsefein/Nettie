package com.camnode.net

import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.LongAdder

/**
 * Tiered zero-GC reusable buffer pool for encoded video NAL units and AAC frames.
 * Reference counted so multiple RTSP Pull sessions and the outbound Push session
 * share a single encoded chunk without copying bytes or allocating per frame.
 */
class FrameBufferPool(
    smallCount: Int = 64,
    mediumCount: Int = 56,
    largeCount: Int = 16
) {
    companion object {
        const val TIER_SMALL_BYTES = 4 * 1024
        const val TIER_MEDIUM_BYTES = 64 * 1024
        const val TIER_LARGE_BYTES = 256 * 1024
        const val TIER_OVERFLOW_CAP = 1024 * 1024

        const val TRACK_VIDEO = 0
        const val TRACK_AUDIO = 1
    }

    enum class Tier { SMALL, MEDIUM, LARGE, OVERFLOW }

    class PacketChunk internal constructor(
        val data: ByteArray,
        val tier: Tier,
        private val pool: FrameBufferPool
    ) {
        val capacity: Int get() = data.size
        @Volatile var length: Int = 0
        @Volatile var presentationTimeNs: Long = 0L
        @Volatile var isKeyFrame: Boolean = false
        @Volatile var track: Int = TRACK_VIDEO
        @Volatile var sequenceId: Long = 0L

        private val refCount = AtomicInteger(0)

        fun resetForWrite(track: Int, ptsNs: Long, isKeyFrame: Boolean, seq: Long): PacketChunk {
            this.track = track
            this.length = 0
            this.presentationTimeNs = ptsNs
            this.isKeyFrame = isKeyFrame
            this.sequenceId = seq
            refCount.set(1)
            return this
        }

        fun retain(): PacketChunk {
            refCount.incrementAndGet()
            return this
        }

        fun release() {
            val remaining = refCount.decrementAndGet()
            if (remaining <= 0) {
                length = 0
                pool.recycle(this)
            }
        }
    }

    private val smallQueue = ArrayBlockingQueue<PacketChunk>(smallCount)
    private val mediumQueue = ArrayBlockingQueue<PacketChunk>(mediumCount)
    private val largeQueue = ArrayBlockingQueue<PacketChunk>(largeCount)

    private val seqGen = java.util.concurrent.atomic.AtomicLong(0L)
    val overflowAllocations = LongAdder()
    val poolExhaustions = LongAdder()
    @Volatile private var lowMemoryMode = false

    init {
        repeat(smallCount) { smallQueue.offer(PacketChunk(ByteArray(TIER_SMALL_BYTES), Tier.SMALL, this)) }
        repeat(mediumCount) { mediumQueue.offer(PacketChunk(ByteArray(TIER_MEDIUM_BYTES), Tier.MEDIUM, this)) }
        repeat(largeCount) { largeQueue.offer(PacketChunk(ByteArray(TIER_LARGE_BYTES), Tier.LARGE, this)) }
    }

    fun acquire(minBytes: Int, track: Int, ptsNs: Long, isKeyFrame: Boolean): PacketChunk? {
        val seq = seqGen.incrementAndGet()
        val chunk = when {
            minBytes <= TIER_SMALL_BYTES ->
                smallQueue.poll() ?: mediumQueue.poll() ?: largeQueue.poll()
            minBytes <= TIER_MEDIUM_BYTES ->
                mediumQueue.poll() ?: largeQueue.poll()
            minBytes <= TIER_LARGE_BYTES ->
                largeQueue.poll()
            minBytes <= TIER_OVERFLOW_CAP && !lowMemoryMode -> {
                overflowAllocations.increment()
                PacketChunk(ByteArray(minBytes), Tier.OVERFLOW, this)
            }
            else -> null
        }

        if (chunk == null) {
            if (minBytes <= TIER_LARGE_BYTES) {
                poolExhaustions.increment()
            }
            return null
        }
        return chunk.resetForWrite(track, ptsNs, isKeyFrame, seq)
    }

    fun acquireAndCopy(
        src: ByteBuffer,
        offset: Int,
        size: Int,
        track: Int,
        ptsNs: Long,
        isKeyFrame: Boolean
    ): PacketChunk? {
        val chunk = acquire(size, track, ptsNs, isKeyFrame) ?: return null
        val prevPos = src.position()
        val prevLim = src.limit()
        try {
            src.limit(offset + size)
            src.position(offset)
            src.get(chunk.data, 0, size)
            chunk.length = size
        } finally {
            src.limit(prevLim)
            src.position(prevPos)
        }
        return chunk
    }

    fun acquireAndCopy(
        src: ByteArray,
        offset: Int,
        size: Int,
        track: Int,
        ptsNs: Long,
        isKeyFrame: Boolean
    ): PacketChunk? {
        val chunk = acquire(size, track, ptsNs, isKeyFrame) ?: return null
        System.arraycopy(src, offset, chunk.data, 0, size)
        chunk.length = size
        return chunk
    }

    internal fun recycle(chunk: PacketChunk) {
        when (chunk.tier) {
            Tier.SMALL -> if (!lowMemoryMode || smallQueue.size < 16) smallQueue.offer(chunk)
            Tier.MEDIUM -> if (!lowMemoryMode || mediumQueue.size < 16) mediumQueue.offer(chunk)
            Tier.LARGE -> if (!lowMemoryMode || largeQueue.size < 4) largeQueue.offer(chunk)
            Tier.OVERFLOW -> { /* allow GC to reclaim rare oversized IDR buffer */ }
        }
    }

    /** Shrinks cached pool reserve on TRIM_MEMORY_RUNNING_CRITICAL. */
    fun shrinkToReserve() {
        lowMemoryMode = true
        while (smallQueue.size > 16) smallQueue.poll()
        while (mediumQueue.size > 16) mediumQueue.poll()
        while (largeQueue.size > 4) largeQueue.poll()
    }

    fun restoreNormalMode() {
        lowMemoryMode = false
    }

    fun availableSummary(): String =
        "S:${smallQueue.size} M:${mediumQueue.size} L:${largeQueue.size}"
}
