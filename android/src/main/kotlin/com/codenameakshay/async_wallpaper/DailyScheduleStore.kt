package com.codenameakshay.async_wallpaper

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

internal data class DailyScheduleEntry(val minuteOfDay: Int, val path: String)

internal data class StoredDailySchedule(val entries: List<DailyScheduleEntry>, val target: Int) {
  val minutes: List<Int> = entries.map { it.minuteOfDay }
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
    val saved = prefs.edit()
      .putBoolean(KEY_IS_RUNNING, true)
      .putString(KEY_ENTRIES, entries.toString())
      .putInt(KEY_TARGET, schedule.target)
      .putInt(KEY_LAST_APPLIED_INDEX, appliedIndex)
      .putLong(KEY_NEXT_SWITCH_EPOCH_MS, 0L)
      .remove(KEY_LAST_ERROR)
      .commit()
    cachedSchedule = null
    if (!saved) restore(previous)
    return saved
  }

  fun getSchedule(): StoredDailySchedule? = runCatching {
    if (!isRunning()) return@runCatching null
    val raw = prefs.getString(KEY_ENTRIES, null) ?: return@runCatching null
    val target = prefs.getInt(KEY_TARGET, TARGET_BOTH)
    if (target !in 0..TARGET_BOTH) return@runCatching null
    val cached = cachedSchedule
    if (cached != null && cached.rawEntries == raw && cached.target == target) {
      return@runCatching cached.schedule
    }
    val parsed = parseSchedule(raw, target)
    cachedSchedule = CachedSchedule(raw, target, parsed)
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
    cachedSchedule = null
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

  fun recordApplied(index: Int): Boolean {
    val previous = snapshot()
    val saved = prefs.edit().putInt(KEY_LAST_APPLIED_INDEX, index).remove(KEY_LAST_ERROR).commit()
    if (!saved) restore(previous)
    return saved
  }

  fun clearLastAppliedIndex() {
    prefs.edit().remove(KEY_LAST_APPLIED_INDEX).commit()
  }

  fun snapshot() = DailyScheduleSnapshot(prefs.all)

  fun restore(snapshot: DailyScheduleSnapshot): Boolean {
    val restored = restoreEditor(snapshot).commit()
    cachedSchedule = null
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

    @Volatile
    private var cachedSchedule: CachedSchedule? = null
  }
}
