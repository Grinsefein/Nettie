package com.camnode.net

import android.os.SystemClock
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Closed-loop AIMD Adaptive Bitrate (ABR) controller.
 * - Ignores isolated single-IDR write spikes so crisp 1080p/4K keyframes never falsely collapse bitrate!
 * - Multiplicative decrease (-25%) only on sustained write stalls, high queue fill (>65%), or RTCP loss (>4%).
 * - Additive increase (+10% every 4s) after 8 consecutive healthy seconds.
 */
class AbrController(
    targetBitrateKbps: Int,
    minBitrateKbps: Int,
    private val onApplyBitrate: (Int) -> Unit
) {
    private val userTargetKbps = AtomicInteger(targetBitrateKbps.coerceAtLeast(250))
    private val minFloorKbps = AtomicInteger(minBitrateKbps.coerceAtLeast(150))
    private val thermalCapKbps = AtomicInteger(Int.MAX_VALUE)
    private val currentTargetKbps = AtomicInteger(targetBitrateKbps.coerceAtLeast(250))

    private val lastDecreaseMs = AtomicLong(0L)
    private val healthySinceMs = AtomicLong(SystemClock.elapsedRealtime())
    private val lastIncreaseMs = AtomicLong(0L)
    private val consecutiveSlowWrites = AtomicInteger(0)

    @Volatile var stateLabel: String = "STEADY"
        private set

    val targetKbps: Int get() = currentTargetKbps.get()
    val ceilingKbps: Int get() = userTargetKbps.get().coerceAtMost(thermalCapKbps.get())

    fun setUserTarget(kbps: Int) {
        val clamped = kbps.coerceIn(200, 20_000)
        userTargetKbps.set(clamped)
        consecutiveSlowWrites.set(0)
        val newEff = clamped.coerceAtMost(thermalCapKbps.get()).coerceAtLeast(minFloorKbps.get().coerceAtMost(clamped))
        currentTargetKbps.set(newEff)
        stateLabel = "STEADY"
        onApplyBitrate(newEff)
    }

    fun setMinFloor(kbps: Int) {
        minFloorKbps.set(kbps.coerceIn(150, 10_000))
    }

    fun setThermalCap(capKbps: Int?) {
        val cap = capKbps ?: Int.MAX_VALUE
        thermalCapKbps.set(cap)
        val eff = currentTargetKbps.get().coerceAtMost(ceilingKbps).coerceAtLeast(minFloorKbps.get().coerceAtMost(cap))
        if (eff != currentTargetKbps.get()) {
            currentTargetKbps.set(eff)
            stateLabel = if (cap < Int.MAX_VALUE) "THERMAL" else "STEADY"
            onApplyBitrate(eff)
        } else if (cap == Int.MAX_VALUE && stateLabel == "THERMAL") {
            stateLabel = "STEADY"
        }
    }

    /**
     * Called by NetWriterThread after sending a frame or receiving an RTCP Receiver Report.
     * Returns true if severe stall warrants an immediate GOP-aware queue drop.
     */
    fun onFeedback(
        writeDurationMs: Long,
        queueFillRatio: Float,
        rtcpFractionLost: Float
    ): Boolean {
        val now = SystemClock.elapsedRealtime()
        val slowWrite = writeDurationMs > 120L
        val slowStreak = if (slowWrite) consecutiveSlowWrites.incrementAndGet() else {
            consecutiveSlowWrites.set(0)
            0
        }

        val severe = writeDurationMs > 350L || (queueFillRatio > 0.90f)
        val congested = slowStreak >= 3 || writeDurationMs > 300L || queueFillRatio > 0.65f || rtcpFractionLost > 0.04f

        if (congested) {
            healthySinceMs.set(now)
            if (now - lastDecreaseMs.get() >= 2000L) {
                lastDecreaseMs.set(now)
                val cur = currentTargetKbps.get()
                val floor = minFloorKbps.get().coerceAtMost(ceilingKbps)
                val next = (cur * 0.75f).toInt().coerceAtLeast(floor)
                if (next < cur) {
                    currentTargetKbps.set(next)
                    stateLabel = "BACKOFF"
                    onApplyBitrate(next)
                }
            }
            return severe
        }

        val healthy = queueFillRatio < 0.15f && rtcpFractionLost < 0.005f && writeDurationMs < 60L
        if (healthy) {
            val ceil = ceilingKbps
            val cur = currentTargetKbps.get()
            if (cur < ceil &&
                now - healthySinceMs.get() >= 8_000L &&
                now - lastIncreaseMs.get() >= 4_000L
            ) {
                lastIncreaseMs.set(now)
                val next = (cur * 1.10f).toInt().coerceAtMost(ceil).coerceAtLeast(cur + 50)
                val finalNext = next.coerceAtMost(ceil)
                currentTargetKbps.set(finalNext)
                stateLabel = if (finalNext >= ceil) {
                    if (thermalCapKbps.get() < userTargetKbps.get()) "THERMAL" else "STEADY"
                } else {
                    "RAMPING"
                }
                onApplyBitrate(finalNext)
            } else if (cur >= ceil && stateLabel == "BACKOFF") {
                stateLabel = if (thermalCapKbps.get() < userTargetKbps.get()) "THERMAL" else "STEADY"
            }
        } else {
            healthySinceMs.set(now)
        }
        return false
    }
}
