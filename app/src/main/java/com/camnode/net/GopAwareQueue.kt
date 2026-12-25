package com.camnode.net

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.LongAdder
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * Bounded per-client ring buffer with GOP-aware drop semantics.
 * If full, drops frames from the head forward to the next IDR keyframe boundary
 * so remote decoders recover cleanly without grey/green macroblock smear.
 */
class GopAwareQueue(
    private val capacity: Int = 36,
    private val onNeedsKeyframe: (() -> Unit)? = null
) {
    private val buffer = arrayOfNulls<FrameBufferPool.PacketChunk>(capacity)
    private var head = 0
    private var tail = 0
    private var count = 0

    private val lock = ReentrantLock()
    private val notEmpty = lock.newCondition()
    private val closed = AtomicBoolean(false)

    val droppedFramesGop = LongAdder()
    @Volatile private var waitingForKeyframe = true

    val size: Int get() = lock.withLock { count }

    val fillRatio: Float
        get() = lock.withLock { count.toFloat() / capacity.toFloat() }

    /** Estimated buffered video span in milliseconds. */
    val queueDepthMs: Long
        get() = lock.withLock {
            if (count < 2) return@withLock 0L
            val first = buffer[head] ?: return@withLock 0L
            val lastIdx = (tail - 1 + capacity) % capacity
            val last = buffer[lastIdx] ?: return@withLock 0L
            ((last.presentationTimeNs - first.presentationTimeNs) / 1_000_000L).coerceAtLeast(0L)
        }

    /**
     * Retains the chunk and enqueues it. Ownership of the extra retain belongs to this queue.
     * Caller keeps its own ref and must release it independently.
     */
    fun offer(chunk: FrameBufferPool.PacketChunk): Boolean {
        if (closed.get()) return false
        var triggerSync = false
        val accepted: Boolean

        lock.withLock {
            if (closed.get()) return false

            if (chunk.track == FrameBufferPool.TRACK_VIDEO && waitingForKeyframe) {
                if (!chunk.isKeyFrame) {
                    droppedFramesGop.increment()
                    return false
                }
                waitingForKeyframe = false
            }

            if (count == capacity) {
                val keptValidGop = dropPartialGopLocked()
                triggerSync = true
                if (!keptValidGop && chunk.track == FrameBufferPool.TRACK_VIDEO && !chunk.isKeyFrame) {
                    // Queue is now empty and incoming frame isn't an IDR — wait for next IDR
                    waitingForKeyframe = true
                    droppedFramesGop.increment()
                    accepted = false
                } else {
                    if (count == capacity) {
                        evictHeadLocked()
                        droppedFramesGop.increment()
                    }
                    enqueueLocked(chunk.retain())
                    if (chunk.track == FrameBufferPool.TRACK_VIDEO && chunk.isKeyFrame) {
                        waitingForKeyframe = false
                    }
                    accepted = true
                }
            } else {
                enqueueLocked(chunk.retain())
                accepted = true
            }
        }

        if (triggerSync) {
            onNeedsKeyframe?.invoke()
        }
        return accepted
    }

    /**
     * Blocks up to timeoutMs waiting for the next chunk.
     * Caller owns the returned chunk reference and MUST call release().
     */
    fun poll(timeoutMs: Long): FrameBufferPool.PacketChunk? {
        var remainingNs = timeoutMs * 1_000_000L
        lock.withLock {
            while (count == 0 && !closed.get()) {
                if (remainingNs <= 0L) return null
                remainingNs = notEmpty.awaitNanos(remainingNs)
            }
            if (count == 0) return null
            val item = buffer[head]
            buffer[head] = null
            head = (head + 1) % capacity
            count--
            return item
        }
    }

    /** Drops all queued frames cleanly and waits for the next IDR keyframe. */
    fun flushToKeyframe() {
        lock.withLock {
            while (count > 0) {
                evictHeadLocked()
                droppedFramesGop.increment()
            }
            waitingForKeyframe = true
        }
        onNeedsKeyframe?.invoke()
    }

    /** Forces a GOP drop if network stall exceeds severe threshold. */
    fun triggerCongestionDrop() {
        var triggerSync = false
        lock.withLock {
            if (count > 0) {
                dropPartialGopLocked()
                triggerSync = true
            }
        }
        if (triggerSync) {
            onNeedsKeyframe?.invoke()
        }
    }

    fun close() {
        closed.set(true)
        lock.withLock {
            while (count > 0) {
                evictHeadLocked()
            }
            notEmpty.signalAll()
        }
    }

    private fun enqueueLocked(chunk: FrameBufferPool.PacketChunk) {
        buffer[tail] = chunk
        tail = (tail + 1) % capacity
        count++
        notEmpty.signal()
    }

    private fun evictHeadLocked() {
        val item = buffer[head]
        buffer[head] = null
        head = (head + 1) % capacity
        count--
        item?.release()
    }

    /**
     * Evicts the oldest GOP from the head. Returns true if a newer valid IDR keyframe remains at head.
     */
    private fun dropPartialGopLocked(): Boolean {
        var evictedAny = false
        while (count > 0) {
            val item = buffer[head]
            if (evictedAny && item != null && item.track == FrameBufferPool.TRACK_VIDEO && item.isKeyFrame) {
                waitingForKeyframe = false
                return true
            }
            evictHeadLocked()
            droppedFramesGop.increment()
            evictedAny = true
        }
        waitingForKeyframe = true
        return false
    }
}
