package com.codenameakshay.async_wallpaper

import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

/**
 * Pure trigger math for wallpaper rotation.
 *
 * Deliberately free of Android types so the active-hour window and the next alarm instant stay
 * covered by plain JVM unit tests.
 */
internal object WallpaperRotationScheduleMath {
  const val HOURS_PER_DAY = 24

  fun isClockChangeAction(action: String?): Boolean {
    return action == ACTION_TIMEZONE_CHANGED || action == ACTION_TIME_SET
  }

  /** Clamps any caller-supplied hour into `0..23`. */
  fun normalizeHour(hour: Int): Int = hour.coerceIn(0, HOURS_PER_DAY - 1)

  /**
   * Whether [hour] falls inside a window that starts at [startHour] and ends at [endHour].
   *
   * A window may wrap past midnight (for example 22 to 6). Equal start and end hours describe a
   * full-day window rather than an empty one.
   */
  fun isWithinActiveHours(hour: Int, startHour: Int, endHour: Int): Boolean {
    val hourOfDay = normalizeHour(hour)
    val start = normalizeHour(startHour)
    val end = normalizeHour(endHour)
    return when {
      start == end -> true
      start < end -> hourOfDay in start until end
      else -> hourOfDay >= start || hourOfDay < end
    }
  }

  /** Returns the next occurrence of [startHour]:00 local time at or after [nowMillis]. */
  fun nextStartOfWindowMillis(
    startHour: Int,
    nowMillis: Long,
    timeZone: TimeZone = TimeZone.getDefault(),
    locale: Locale = Locale.getDefault(),
    strictlyAfterNow: Boolean = false,
  ): Long {
    val normalizedHour = normalizeHour(startHour)
    val offsetNow = timeZone.getOffset(nowMillis)
    val localMs = nowMillis + offsetNow
    val localDayStartMs = Math.floorDiv(localMs, DAY_MS) * DAY_MS
    var candidateMs = localDayStartMs + normalizedHour.toLong() * HOUR_MS - offsetNow
    if (candidateMs < nowMillis || (strictlyAfterNow && candidateMs == nowMillis)) {
      candidateMs += DAY_MS
    }
    val dayStartUtc = localDayStartMs - offsetNow
    val checkStart = if (dayStartUtc < nowMillis) dayStartUtc else nowMillis
    val checkEnd = candidateMs + DST_MARGIN_MS
    if (hasConstantOffset(timeZone, checkStart, candidateMs, checkEnd, offsetNow)) {
      return candidateMs
    }

    val calendar = Calendar.getInstance(timeZone, locale).apply {
      timeInMillis = nowMillis
      set(Calendar.HOUR_OF_DAY, normalizedHour)
      set(Calendar.MINUTE, 0)
      set(Calendar.SECOND, 0)
      set(Calendar.MILLISECOND, 0)
      if (timeInMillis < nowMillis || (strictlyAfterNow && timeInMillis == nowMillis)) {
        add(Calendar.DAY_OF_YEAR, 1)
        // Adding a day preserves a DST-normalized hour. Reapply the requested hour so a
        // nonexistent spring-forward time (for example 02:00) does not shift tomorrow to 03:00.
        set(Calendar.HOUR_OF_DAY, normalizedHour)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
      }
    }
    return calendar.timeInMillis
  }

  private fun hasConstantOffset(
    timeZone: TimeZone,
    startMs: Long,
    candidateMs: Long,
    endMs: Long,
    expectedOffset: Int,
  ): Boolean {
    if (timeZone.getOffset(startMs) != expectedOffset) return false
    if (timeZone.getOffset(candidateMs) != expectedOffset) return false
    if (timeZone.getOffset(endMs) != expectedOffset) return false
    var sample = startMs + DST_SAMPLE_STEP_MS
    while (sample < endMs) {
      if (timeZone.getOffset(sample) != expectedOffset) return false
      sample += DST_SAMPLE_STEP_MS
    }
    return true
  }

  private const val HOUR_MS = 60L * 60_000L
  private const val DAY_MS = 24L * HOUR_MS
  private const val DST_MARGIN_MS = 2L * HOUR_MS
  private const val DST_SAMPLE_STEP_MS = 6L * HOUR_MS
  private const val ACTION_TIMEZONE_CHANGED = "android.intent.action.TIMEZONE_CHANGED"
  private const val ACTION_TIME_SET = "android.intent.action.TIME_SET"
}
