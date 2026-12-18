package com.codenameakshay.async_wallpaper

import java.util.TimeZone

/**
 * Pure clock math for the daily schedule.
 *
 * An entry owns the local wall-clock time from its minute up to the next entry's minute, wrapping
 * past midnight. The next switch is the first whole minute at which the owner changes. Scanning
 * minute by minute with the zone's real offsets handles DST gaps, repeated hours, and zone
 * changes with one rule, and needs no java.time (minSdk 24).
 */
internal object DailyScheduleMath {
  const val MINUTES_PER_DAY = 1440
  private const val MINUTE_MS = 60_000L
  private const val SCAN_MINUTES = 3 * MINUTES_PER_DAY
  private const val DST_SAMPLE_STEP_MS = 6L * 60L * MINUTE_MS

  /** The index in [minutes] of the entry that owns [minuteOfDay]. [minutes] must be non-empty. */
  fun ownerIndex(minutes: List<Int>, minuteOfDay: Int): Int {
    require(minutes.isNotEmpty())
    var owner = -1
    var ownerMinute = Int.MIN_VALUE
    var latest = Int.MIN_VALUE
    var latestIndex = 0
    for (index in 0 until minutes.size) {
      val minute = minutes[index]
      if (minute > latest) {
        latest = minute
        latestIndex = index
      }
      if (minute <= minuteOfDay && (owner == -1 || minute > ownerMinute)) {
        owner = index
        ownerMinute = minute
      }
    }
    return if (owner != -1) owner else latestIndex
  }

  private fun localMinuteOfDay(epochMs: Long, offsetMs: Int): Int {
    val localMinutes = Math.floorDiv(epochMs + offsetMs, MINUTE_MS)
    return Math.floorMod(localMinutes, MINUTES_PER_DAY.toLong()).toInt()
  }

  fun localMinuteOfDay(epochMs: Long, timeZone: TimeZone): Int =
    localMinuteOfDay(epochMs, timeZone.getOffset(epochMs))

  fun ownerIndexAt(minutes: List<Int>, epochMs: Long, timeZone: TimeZone): Int =
    ownerIndex(minutes, localMinuteOfDay(epochMs, timeZone))

  /** The first whole minute after [nowMs] at which a different entry owns the clock, or null. */
  fun nextSwitchMs(minutes: List<Int>, nowMs: Long, timeZone: TimeZone): Long? {
    val size = minutes.size
    require(size > 0)
    if (size < 2) return null

    val floorMin = Math.floorDiv(nowMs, MINUTE_MS) * MINUTE_MS
    val usesDst = timeZone.useDaylightTime()
    val offsetNow = if (usesDst) timeZone.getOffset(nowMs) else timeZone.rawOffset
    val localNow = localMinuteOfDay(nowMs, offsetNow)

    // Single fused pass computes owner, smallest minute, and smallest minute strictly after localNow.
    var owner = -1
    var ownerMinute = Int.MIN_VALUE
    var latest = Int.MIN_VALUE
    var latestIndex = 0
    var nextGreater = Int.MAX_VALUE
    var nextGreaterIndex = -1
    var smallest = Int.MAX_VALUE
    var smallestIndex = -1
    var allInRange = true

    for (i in 0 until size) {
      val m = minutes[i]
      if (m > latest) {
        latest = m
        latestIndex = i
      }
      if (m <= localNow && (owner == -1 || m > ownerMinute)) {
        owner = i
        ownerMinute = m
      }
      if (allInRange) {
        if (m !in 0 until MINUTES_PER_DAY) {
          allInRange = false
        } else {
          if (m < smallest) {
            smallest = m
            smallestIndex = i
          }
          if (m > localNow && m < nextGreater) {
            nextGreater = m
            nextGreaterIndex = i
          }
        }
      }
    }
    if (owner == -1) {
      owner = latestIndex
    }

    if (allInRange) {
      val nextMinute: Int
      val nextIndex: Int
      if (nextGreaterIndex != -1) {
        nextMinute = nextGreater
        nextIndex = nextGreaterIndex
      } else {
        nextMinute = smallest
        nextIndex = smallestIndex
      }
      if (nextIndex != owner) {
        val deltaMinutes = if (nextMinute > localNow) {
          nextMinute - localNow
        } else {
          nextMinute - localNow + MINUTES_PER_DAY
        }
        if (deltaMinutes in 1..MINUTES_PER_DAY) {
          val candidate = floorMin + deltaMinutes * MINUTE_MS
          if (!usesDst || hasConstantDstOffset(timeZone, floorMin, candidate, offsetNow)) {
            return candidate
          }
        }
      }
    }

    // DST transition window or non-standard input: fall back to exact minute-by-minute scan.
    var candidate = floorMin + MINUTE_MS
    repeat(SCAN_MINUTES) {
      if (ownerIndexAt(minutes, candidate, timeZone) != owner) return candidate
      candidate += MINUTE_MS
    }
    return null
  }

  private fun hasConstantDstOffset(
    timeZone: TimeZone,
    startMs: Long,
    endMs: Long,
    expectedOffset: Int,
  ): Boolean {
    if (timeZone.getOffset(startMs) != expectedOffset) return false
    if (timeZone.getOffset(endMs) != expectedOffset) return false
    if (endMs - startMs > MINUTE_MS && timeZone.getOffset(endMs - MINUTE_MS) != expectedOffset) {
      return false
    }
    var sample = startMs + DST_SAMPLE_STEP_MS
    while (sample < endMs) {
      if (timeZone.getOffset(sample) != expectedOffset) return false
      sample += DST_SAMPLE_STEP_MS
    }
    return true
  }
}
