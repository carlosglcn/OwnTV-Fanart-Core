package tv.own.owntv.core.util

import android.os.SystemClock
import kotlinx.coroutines.delay

/**
 * glcn: background work that gives way to the person using the remote.
 *
 * The box has four modest cores. Right after start-up the app has a lot to do in the background (the guide warm-up,
 * the start-up sync, matching guides, pictures), and doing it while the person moves through the menus is what made
 * those first minutes feel laggy. The app tells [Calm] when a key is pressed ([onKey]); heavy work asks [quiet] to wait
 * for a calm moment before it starts, and long loops call [breathe] between their batches, which pauses them briefly
 * while keys are being pressed. Nothing is skipped — it only runs a little later, when nobody is moving.
 */
object Calm {
    @Volatile private var lastKeyAt = 0L

    /** The app's own start, for "not in the first seconds". */
    @Volatile var startedAt = SystemClock.uptimeMillis()

    /** A key was pressed (any key, down). */
    fun onKey() { lastKeyAt = SystemClock.uptimeMillis() }

    /** Milliseconds since the last key. */
    fun sinceKeyMs(): Long = SystemClock.uptimeMillis() - lastKeyAt

    /**
     * Waits until no key has been pressed for [quietMs] and at least [afterStartMs] have passed since the app started —
     * but never longer than [maxWaitMs], so the work always gets done.
     */
    suspend fun quiet(quietMs: Long = 2_500, afterStartMs: Long = 0, maxWaitMs: Long = 60_000) {
        val until = SystemClock.uptimeMillis() + maxWaitMs
        while (SystemClock.uptimeMillis() < until) {
            val sinceStart = SystemClock.uptimeMillis() - startedAt
            val sinceKey = sinceKeyMs()
            if (sinceStart >= afterStartMs && sinceKey >= quietMs) return
            delay(maxOf(200L, minOf(quietMs - sinceKey, 1_000L), afterStartMs - sinceStart).coerceAtMost(2_000L))
        }
    }

    /**
     * Between two batches of a long job: while keys are being pressed (the last one under [activeMs] ago), pause a
     * moment so the screen gets the processor. Up to [maxPauseMs] in all per call.
     */
    suspend fun breathe(activeMs: Long = 1_200, maxPauseMs: Long = 1_500) {
        var paused = 0L
        while (sinceKeyMs() < activeMs && paused < maxPauseMs) {
            delay(150)
            paused += 150
        }
    }
}
