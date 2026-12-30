package com.codenameakshay.async_wallpaper

import android.content.Context
import android.content.SharedPreferences
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

internal data class DailyScheduleEntry(val minuteOfDay: Int, val path: String)

internal data class StoredDailySchedule(val entries: List<DailyScheduleEntry>, val target: Int) {
  val minutes: List<Int> = DailyScheduleMath.asImmutableMinutes(entries)
  val sharedParentPath: String?
  val entryFileNames: Array<String>

  init {
    if (entries.isEmpty()) {
      sharedParentPath = null
      entryFileNames = emptyArray()
    } else {
      val firstFile = File(entries[0].path)
      val parent = firstFile.parent
      var sameParent = parent != null
      val names = Array(entries.size) { idx ->
        val file = if (idx == 0) firstFile else File(entries[idx].path)
        if (sameParent && idx > 0 && file.parent != parent) {
          sameParent = false
        }
        file.name
      }
      sharedParentPath = if (sameParent) parent else null
      entryFileNames = names
    }
  }
}

internal data class DailyScheduleSnapshot(val values: Map<String, *>)

internal class DailyScheduleStore(private val prefs: SharedPreferences) {
  constructor(context: Context) : this(
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
  )

  /** Saves a running schedule whose entry [appliedIndex] is already on screen. */
  fun save(schedule: StoredDailySchedule, appliedIndex: Int): Boolean {
    val previous = snapshot()
    val entries = JSONArray()
    schedule.entries.forEach { entry ->
      entries.put(JSONObject().put(JSON_MINUTE, entry.minuteOfDay).put(JSON_PATH, entry.path))
    }
    val rawEntries = entries.toString()
    val saved = prefs.edit()
      .putBoolean(KEY_IS_RUNNING, true)
      .putString(KEY_ENTRIES, rawEntries)
      .putInt(KEY_TARGET, schedule.target)
      .putInt(KEY_LAST_APPLIED_INDEX, appliedIndex)
      .putLong(KEY_NEXT_SWITCH_EPOCH_MS, 0L)
      .remove(KEY_LAST_ERROR)
      .commit()
    if (saved) {
      val validParsed = if (isValidSchedule(schedule)) schedule else null
      storeCacheFor(prefs).schedule = CachedSchedule(rawEntries, schedule.target, validParsed)
    } else {
      storeCacheFor(prefs).schedule = null
      restore(previous)
    }
    return saved
  }

  private fun isValidSchedule(schedule: StoredDailySchedule): Boolean {
    if (schedule.target !in 0..TARGET_BOTH) return false
    val length = schedule.entries.size
    if (length !in MIN_ENTRIES..DailyScheduleRequestValidator.MAX_ENTRIES) return false
    val seenMinutes = BooleanArray(DailyScheduleMath.MINUTES_PER_DAY)
    for (i in 0 until length) {
      val entry = schedule.entries[i]
      if (entry.minuteOfDay !in 0 until DailyScheduleMath.MINUTES_PER_DAY ||
        entry.path.isBlank() ||
        seenMinutes[entry.minuteOfDay]
      ) {
        return false
      }
      seenMinutes[entry.minuteOfDay] = true
    }
    return true
  }

  fun getSchedule(): StoredDailySchedule? = runCatching {
    if (!isRunning()) return@runCatching null
    val raw = prefs.getString(KEY_ENTRIES, null) ?: return@runCatching null
    val target = prefs.getInt(KEY_TARGET, TARGET_BOTH)
    if (target !in 0..TARGET_BOTH) return@runCatching null
    val cache = storeCacheFor(prefs)
    val cached = cache.schedule
    if (cached != null && cached.rawEntries == raw && cached.target == target) {
      return@runCatching cached.schedule
    }
    val parsed = parseSchedule(raw, target)
    cache.schedule = CachedSchedule(raw, target, parsed)
    parsed
  }.getOrNull()

  private fun parseSchedule(raw: String, target: Int): StoredDailySchedule? {
    val array = JSONArray(raw)
    val length = array.length()
    if (length !in MIN_ENTRIES..DailyScheduleRequestValidator.MAX_ENTRIES) return null
    val seenMinutes = BooleanArray(DailyScheduleMath.MINUTES_PER_DAY)
    val entries = ArrayList<DailyScheduleEntry>(length)
    for (index in 0 until length) {
      val entry = array.getJSONObject(index)
      val minute = entry.getInt(JSON_MINUTE)
      val path = entry.getString(JSON_PATH)
      if (minute !in 0 until DailyScheduleMath.MINUTES_PER_DAY || path.isBlank() || seenMinutes[minute]) {
        return null
      }
      seenMinutes[minute] = true
      entries.add(DailyScheduleEntry(minute, path))
    }
    return StoredDailySchedule(entries, target)
  }

  fun isRunning(): Boolean =
    runCatching { prefs.getBoolean(KEY_IS_RUNNING, false) }.getOrDefault(false)

  fun stop(): Boolean {
    val stopped = stopEditor().commit()
    storeCacheFor(prefs).schedule = null
    if (!stopped) stopEditor().apply()
    return stopped
  }

  private fun stopEditor(): SharedPreferences.Editor = prefs.edit()
    .putBoolean(KEY_IS_RUNNING, false)
    .remove(KEY_ENTRIES)
    .remove(KEY_LAST_APPLIED_INDEX)
    .putLong(KEY_NEXT_SWITCH_EPOCH_MS, 0L)
    .remove(KEY_LAST_ERROR)

  fun getLastAppliedIndex(entryCount: Int): Int? {
    if (entryCount <= 0) return null
    val value = runCatching { prefs.getInt(KEY_LAST_APPLIED_INDEX, -1) }.getOrDefault(-1)
    return value.takeIf { it in 0 until entryCount }
  }

  fun getLastAppliedIndex(): Int? = getLastAppliedIndex(getSchedule()?.entries?.size ?: 0)

  fun recordApplied(index: Int, nextSwitchEpochMs: Long? = null): Boolean {
    val hadLastApplied = prefs.contains(KEY_LAST_APPLIED_INDEX)
    val prevLastApplied = if (hadLastApplied) runCatching { prefs.getInt(KEY_LAST_APPLIED_INDEX, -1) }.getOrNull() else null
    val hadLastError = prefs.contains(KEY_LAST_ERROR)
    val prevLastError = if (hadLastError) runCatching { prefs.getString(KEY_LAST_ERROR, null) }.getOrNull() else null
    val hadNextSwitch = nextSwitchEpochMs != null && prefs.contains(KEY_NEXT_SWITCH_EPOCH_MS)
    val prevNextSwitch = if (hadNextSwitch) runCatching { prefs.getLong(KEY_NEXT_SWITCH_EPOCH_MS, 0L) }.getOrNull() else null

    val editor = prefs.edit()
      .putInt(KEY_LAST_APPLIED_INDEX, index)
      .remove(KEY_LAST_ERROR)
    if (nextSwitchEpochMs != null) {
      editor.putLong(KEY_NEXT_SWITCH_EPOCH_MS, nextSwitchEpochMs)
    }
    val saved = editor.commit()
    if (!saved) {
      val rollback = prefs.edit()
      if (hadLastApplied && prevLastApplied != null) {
        rollback.putInt(KEY_LAST_APPLIED_INDEX, prevLastApplied)
      } else {
        rollback.remove(KEY_LAST_APPLIED_INDEX)
      }
      if (hadLastError && prevLastError != null) {
        rollback.putString(KEY_LAST_ERROR, prevLastError)
      } else {
        rollback.remove(KEY_LAST_ERROR)
      }
      if (nextSwitchEpochMs != null) {
        if (hadNextSwitch && prevNextSwitch != null) {
          rollback.putLong(KEY_NEXT_SWITCH_EPOCH_MS, prevNextSwitch)
        } else {
          rollback.remove(KEY_NEXT_SWITCH_EPOCH_MS)
        }
      }
      rollback.apply()
    }
    return saved
  }

  /** Coalesces error + optional next-switch + optional clear-last-applied into one commit. */
  fun recordApplyFailure(
    error: String,
    nextSwitchEpochMs: Long? = null,
    clearLastApplied: Boolean = false,
  ) {
    val editor = prefs.edit().putString(KEY_LAST_ERROR, error)
    if (nextSwitchEpochMs != null) {
      editor.putLong(KEY_NEXT_SWITCH_EPOCH_MS, nextSwitchEpochMs)
    }
    if (clearLastApplied) {
      editor.remove(KEY_LAST_APPLIED_INDEX)
    }
    editor.commit()
  }

  fun clearLastAppliedIndex() {
    if (!prefs.contains(KEY_LAST_APPLIED_INDEX)) return
    prefs.edit().remove(KEY_LAST_APPLIED_INDEX).commit()
  }

  fun snapshot() = DailyScheduleSnapshot(prefs.all)

  fun restore(snapshot: DailyScheduleSnapshot): Boolean {
    val restored = restoreEditor(snapshot).commit()
    storeCacheFor(prefs).schedule = null
    if (!restored) restoreEditor(snapshot).apply()
    return restored
  }

  private fun restoreEditor(snapshot: DailyScheduleSnapshot): SharedPreferences.Editor {
    val editor = prefs.edit().clear()
    snapshot.values.forEach { (key, value) ->
      when (value) {
        is Boolean -> editor.putBoolean(key, value)
        is Int -> editor.putInt(key, value)
        is Long -> editor.putLong(key, value)
        is Float -> editor.putFloat(key, value)
        is String -> editor.putString(key, value)
        is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
        else -> Unit
      }
    }
    return editor
  }

  fun getNextSwitchEpochMs(): Long =
    runCatching { prefs.getLong(KEY_NEXT_SWITCH_EPOCH_MS, 0L) }.getOrDefault(0L)

  fun setNextSwitchEpochMs(epochMs: Long) {
    if (prefs.contains(KEY_NEXT_SWITCH_EPOCH_MS) && getNextSwitchEpochMs() == epochMs) {
      return
    }
    prefs.edit().putLong(KEY_NEXT_SWITCH_EPOCH_MS, epochMs).commit()
  }

  fun getLastError(): String? =
    runCatching { prefs.getString(KEY_LAST_ERROR, null) }.getOrNull()

  fun setLastError(error: String?) {
    prefs.edit().putString(KEY_LAST_ERROR, error).commit()
  }

  companion object {
    const val MIN_ENTRIES = 2
    const val TARGET_BOTH = 2
    private const val PREFS_NAME = "async_wallpaper_daily_schedule"
    private const val KEY_IS_RUNNING = "is_running"
    private const val KEY_ENTRIES = "entries"
    private const val KEY_TARGET = "target"
    private const val KEY_LAST_APPLIED_INDEX = "last_applied_index"
    private const val KEY_NEXT_SWITCH_EPOCH_MS = "next_switch_epoch_ms"
    private const val KEY_LAST_ERROR = "last_error"
    private const val JSON_MINUTE = "minute"
    private const val JSON_PATH = "path"

    private data class CachedSchedule(
      val rawEntries: String,
      val target: Int,
      val schedule: StoredDailySchedule?,
    )

    private class StoreCache(val prefs: SharedPreferences) {
      @Volatile
      var schedule: CachedSchedule? = null
    }

    @Volatile
    private var lastStoreCache: StoreCache? = null

    private fun storeCacheFor(prefs: SharedPreferences): StoreCache {
      val existing = lastStoreCache
      if (existing != null && existing.prefs === prefs) {
        return existing
      }
      return StoreCache(prefs).also { lastStoreCache = it }
    }
  }
}
