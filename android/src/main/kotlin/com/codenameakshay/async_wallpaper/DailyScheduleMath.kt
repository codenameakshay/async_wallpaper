package com.codenameakshay.async_wallpaper

import java.util.AbstractList
import java.util.TimeZone

/**
 * Pure clock math for the daily schedule.
 *
 * An entry owns the local wall-clock time from its minute up to the next entry's minute, wrapping
 * past midnight. The next switch is the first whole minute at which the owner changes. O(1)
 * lookup tables accelerate repeated lookups for immutable schedules while hourly-stepped offset
 * probes and minute-by-minute DST fallback handle gaps, repeated hours, and zone changes with
 * zero java.time dependency (minSdk 24).
 */
internal object DailyScheduleMath {
  const val MINUTES_PER_DAY = 1440
  private const val MINUTE_MS = 60_000L
  private const val HOUR_MS = 60L * MINUTE_MS
  private const val SCAN_MINUTES = 3 * MINUTES_PER_DAY
  private const val DST_SAMPLE_STEP_MS = 6L * HOUR_MS
  private const val MAX_LUT_ENTRIES = 127

  /** Immutable list of entry minutes carrying a precomputed 1440-byte O(1) minute-to-owner LUT and sorted search index. */
  internal class ImmutableScheduleMinutes(
    private val values: IntArray,
    val ownerLut: ByteArray?,
  ) : AbstractList<Int>(), RandomAccess {
    val sortedMinutes: IntArray
    val sortedOriginalIndices: IntArray

    init {
      val n = values.size
      val order = Array(n) { it }
      java.util.Arrays.sort(order) { a, b ->
        val cmp = values[a].compareTo(values[b])
        if (cmp != 0) cmp else a.compareTo(b)
      }
      sortedMinutes = IntArray(n) { values[order[it]] }
      sortedOriginalIndices = IntArray(n) { order[it] }
    }

    override val size: Int
      get() = values.size

    override fun get(index: Int): Int = values[index]
  }

  /** Builds a 1440-byte L1-resident LUT mapping each `minuteOfDay` (0..1439) to its owner index. */
  fun buildOwnerLut(minutes: List<Int>): ByteArray? {
    val size = minutes.size
    if (size !in 1..MAX_LUT_ENTRIES) return null
    val entryAtMinute = IntArray(MINUTES_PER_DAY) { -1 }
    var latestMinute = -1
    var latestIndex = 0
    for (i in 0 until size) {
      val m = minutes[i]
      if (m !in 0 until MINUTES_PER_DAY) return null
      if (m > latestMinute) {
        latestMinute = m
        latestIndex = i
      }
      if (entryAtMinute[m] == -1) {
        entryAtMinute[m] = i
      }
    }
    val lut = ByteArray(MINUTES_PER_DAY)
    var currentOwner = latestIndex
    for (minute in 0 until MINUTES_PER_DAY) {
      val starting = entryAtMinute[minute]
      if (starting != -1) {
        currentOwner = starting
      }
      lut[minute] = currentOwner.toByte()
    }
    return lut
  }

  fun asImmutableMinutes(entries: List<DailyScheduleEntry>): ImmutableScheduleMinutes {
    val arr = IntArray(entries.size) { entries[it].minuteOfDay }
    val list = ArrayList<Int>(entries.size)
    for (m in arr) list.add(m)
    return ImmutableScheduleMinutes(arr, buildOwnerLut(list))
  }

  /** The index in [minutes] of the entry that owns [minuteOfDay]. [minutes] must be non-empty. */
  fun ownerIndex(minutes: List<Int>, minuteOfDay: Int): Int {
    if (minutes is ImmutableScheduleMinutes) {
      val lut = minutes.ownerLut
      if (lut != null && minuteOfDay in 0 until MINUTES_PER_DAY) {
        return lut[minuteOfDay].toInt() and 0xFF
      }
    }
    val size = minutes.size
    require(size > 0)
    if (size == 2) {
      val m0 = minutes[0]
      val m1 = minutes[1]
      return if (m0 <= m1) {
        if (minuteOfDay in m0 until m1) 0 else 1
      } else {
        if (minuteOfDay in m1 until m0) 1 else 0
      }
    }
    var owner = -1
    var ownerMinute = Int.MIN_VALUE
    var latest = Int.MIN_VALUE
    var latestIndex = 0
    for (index in 0 until size) {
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
    val localMs = epochMs + offsetMs
    if (localMs >= 0L) {
      return ((localMs / MINUTE_MS) % MINUTES_PER_DAY).toInt()
    }
    val localMinutes = Math.floorDiv(localMs, MINUTE_MS)
    return Math.floorMod(localMinutes, MINUTES_PER_DAY.toLong()).toInt()
  }

  fun localMinuteOfDay(epochMs: Long, timeZone: TimeZone): Int =
    localMinuteOfDay(epochMs, fastOffset(timeZone, epochMs))

  fun ownerIndexAt(minutes: List<Int>, epochMs: Long, timeZone: TimeZone): Int =
    ownerIndex(minutes, localMinuteOfDay(epochMs, timeZone))

  /** The first whole minute after [nowMs] at which a different entry owns the clock, or null. */
  fun nextSwitchMs(minutes: List<Int>, nowMs: Long, timeZone: TimeZone): Long? {
    val size = minutes.size
    require(size > 0)
    if (size < 2) return null

    val floorMin = Math.floorDiv(nowMs, MINUTE_MS) * MINUTE_MS
    val offsetNow = fastOffset(timeZone, floorMin)
    val localNow = localMinuteOfDay(floorMin, offsetNow)

    // Fast O(log N) binary-search path for immutable schedules (StoredDailySchedule).
    if (minutes is ImmutableScheduleMinutes && minutes.ownerLut != null) {
      val owner = minutes.ownerLut[localNow].toInt() and 0xFF
      val sorted = minutes.sortedMinutes
      val indices = minutes.sortedOriginalIndices
      // Find first index in sortedMinutes strictly greater than localNow.
      var lo = 0
      var hi = sorted.size
      while (lo < hi) {
        val mid = (lo + hi) ushr 1
        if (sorted[mid] <= localNow) lo = mid + 1 else hi = mid
      }
      val nextPos = if (lo < sorted.size) lo else 0
      val nextMinute = sorted[nextPos]
      val nextIndex = indices[nextPos]
      if (nextIndex != owner) {
        val deltaMinutes = if (nextMinute > localNow) {
          nextMinute - localNow
        } else {
          nextMinute - localNow + MINUTES_PER_DAY
        }
        if (deltaMinutes in 1..MINUTES_PER_DAY) {
          val candidate = floorMin + deltaMinutes * MINUTE_MS
          if (hasConstantOffset(timeZone, floorMin, candidate, offsetNow)) {
            return candidate
          }
        }
      }
      return scanNextSwitchDst(minutes, floorMin, owner, timeZone)
    }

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
          if (hasConstantOffset(timeZone, floorMin, candidate, offsetNow)) {
            return candidate
          }
        }
      }
    }

    return scanNextSwitchDst(minutes, floorMin, owner, timeZone)
  }

  private fun scanNextSwitchDst(
    minutes: List<Int>,
    floorMin: Long,
    owner: Int,
    timeZone: TimeZone,
  ): Long? {
    // DST transition window or non-standard input: step in 1-hour chunks where offset is constant
    // and no schedule entry triggers a switch, falling back to exact minute scan inside any hour
    // containing a DST transition or candidate switch.
    val lut = (minutes as? ImmutableScheduleMinutes)?.ownerLut ?: buildOwnerLut(minutes)
    var remaining = SCAN_MINUTES
    var candidate = floorMin + MINUTE_MS
    while (remaining > 0) {
      val chunkMinutes = minOf(60, remaining)
      if (lut != null && chunkMinutes == 60) {
        val startOffset = timeZone.getOffset(candidate)
        val chunkEnd = candidate + 59L * MINUTE_MS
        if (timeZone.getOffset(chunkEnd) == startOffset &&
          timeZone.getOffset(candidate + 30L * MINUTE_MS) == startOffset
        ) {
          var localMinute = localMinuteOfDay(candidate, startOffset)
          for (step in 0 until 60) {
            if ((lut[localMinute].toInt() and 0xFF) != owner) {
              return candidate + step * MINUTE_MS
            }
            localMinute += 1
            if (localMinute == MINUTES_PER_DAY) localMinute = 0
          }
          candidate += 60L * MINUTE_MS
          remaining -= 60
          continue
        }
      }
      for (step in 0 until chunkMinutes) {
        val minuteOwner = if (lut != null) {
          lut[localMinuteOfDay(candidate, timeZone.getOffset(candidate))].toInt() and 0xFF
        } else {
          ownerIndexAt(minutes, candidate, timeZone)
        }
        if (minuteOwner != owner) return candidate
        candidate += MINUTE_MS
      }
      remaining -= chunkMinutes
    }
    return null
  }

  private fun hasConstantOffset(
    timeZone: TimeZone,
    startMs: Long,
    endMs: Long,
    expectedOffset: Int,
  ): Boolean {
    if (timeZone.getOffset(endMs) != expectedOffset) return false
    var sample = startMs + DST_SAMPLE_STEP_MS
    while (sample < endMs) {
      if (timeZone.getOffset(sample) != expectedOffset) return false
      sample += DST_SAMPLE_STEP_MS
    }
    return true
  }

  private class HourlyOffsetCache(
    val zoneId: String,
    val rawOffset: Int,
    val usesDst: Boolean,
    val hourBucket: Long,
    val offsetMs: Int,
  )

  // Tiny 2-slot lock-free cache keyed by (zoneId, rawOffset, useDaylightTime, hourBucket) so
  // cloned TimeZone.getDefault() instances still hit on every call.
  @Volatile
  private var offsetCacheA: HourlyOffsetCache? = null

  @Volatile
  private var offsetCacheB: HourlyOffsetCache? = null

  internal fun fastOffset(timeZone: TimeZone, epochMs: Long): Int {
    val bucket = Math.floorDiv(epochMs, HOUR_MS)
    val id = timeZone.id
    val raw = timeZone.rawOffset
    val dst = timeZone.useDaylightTime()
    val a = offsetCacheA
    if (a != null && a.hourBucket == bucket && a.rawOffset == raw && a.usesDst == dst && a.zoneId == id) {
      return a.offsetMs
    }
    val b = offsetCacheB
    if (b != null && b.hourBucket == bucket && b.rawOffset == raw && b.usesDst == dst && b.zoneId == id) {
      return b.offsetMs
    }
    val offset = timeZone.getOffset(epochMs)
    val bucketStart = bucket * HOUR_MS
    val bucketMid = bucketStart + HOUR_MS / 2L
    val bucketEnd = bucketStart + HOUR_MS - 1L
    if (timeZone.getOffset(bucketStart) == offset &&
      timeZone.getOffset(bucketMid) == offset &&
      timeZone.getOffset(bucketEnd) == offset
    ) {
      val entry = HourlyOffsetCache(id, raw, dst, bucket, offset)
      if (a == null || (a.zoneId == id && a.rawOffset == raw && a.usesDst == dst)) {
        offsetCacheA = entry
      } else {
        offsetCacheB = entry
      }
    }
    return offset
  }
}
