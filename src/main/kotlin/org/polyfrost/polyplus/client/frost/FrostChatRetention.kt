package org.polyfrost.polyplus.client.frost

import java.util.Locale

internal object FrostChatRetention {
    const val IST_OFFSET_MS = (5L * 60L + 30L) * 60L * 1000L
    const val ONE_DAY_MS = 24L * 60L * 60L * 1000L
    const val CHAT_RESET_TIME_LABEL = "12:00 AM IST"

    /**
     * Epoch millis of the most recent 00:00:00 IST (UTC+05:30) boundary at or before [nowMs].
     * Uses pure UTC offset arithmetic so behavior is identical regardless of the player's OS timezone.
     */
    fun latestIstMidnightEpochMs(nowMs: Long = System.currentTimeMillis()): Long {
        val shifted = nowMs + IST_OFFSET_MS
        val dayIndex = if (shifted >= 0L) shifted / ONE_DAY_MS else (shifted - ONE_DAY_MS + 1L) / ONE_DAY_MS
        return dayIndex * ONE_DAY_MS - IST_OFFSET_MS
    }

    /** Epoch millis of the upcoming 00:00:00 IST (UTC+05:30) reset boundary strictly after [nowMs]. */
    fun nextIstMidnightEpochMs(nowMs: Long = System.currentTimeMillis()): Long =
        latestIstMidnightEpochMs(nowMs) + ONE_DAY_MS

    /** True when a message sent at [sentAtMs] belongs to an earlier IST day and must be cleared. */
    fun isMessageExpired(sentAtMs: Long, nowMs: Long = System.currentTimeMillis()): Boolean =
        sentAtMs <= 0L || sentAtMs < latestIstMidnightEpochMs(nowMs)

    /** Live countdown formatted consistently with the Frost Launcher drawer (`HHh MMm SSs`). */
    fun formatCountdownRemaining(nowMs: Long = System.currentTimeMillis()): String {
        val totalSeconds = ((nextIstMidnightEpochMs(nowMs) - nowMs).coerceAtLeast(0L) + 999L) / 1000L
        val hours = totalSeconds / 3600L
        val minutes = (totalSeconds % 3600L) / 60L
        val seconds = totalSeconds % 60L
        return String.format(Locale.ROOT, "%02dh %02dm %02ds", hours, minutes, seconds)
    }
}
