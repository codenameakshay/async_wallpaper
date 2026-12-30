package com.codenameakshay.async_wallpaper

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

internal data class StoredWallpaperRotationConfig(
  val localSources: List<String>,
  /** Sources the caller asked for; [localSources] holds only the ones that could be cached. */
  val requestedSourceCount: Int,
  val target: Int,
  val intervalMinutes: Int,
  val enableIntervalTrigger: Boolean,
  val enableChargingTrigger: Boolean,
  val enableTimeOfDayTrigger: Boolean,
  val activeHoursStart: Int,
  val activeHoursEnd: Int,
  val orderType: Int,
)

internal class WallpaperRotationStore(private val prefs: SharedPreferences) {
  constructor(context: Context) : this(
    context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE),
  )

  fun saveConfig(config: StoredWallpaperRotationConfig): Boolean {
    val currentGeneration = getGeneration()
    val nextGeneration = if (currentGeneration == Long.MAX_VALUE) 1L else currentGeneration + 1L
    val rawLocalSources = JSONArray(config.localSources).toString()
    val nonBlankSources = config.localSources.filter { it.isNotBlank() }
    val editor = prefs.edit()
    editor.apply {
      putBoolean(KEY_IS_RUNNING, true)
      putString(KEY_LOCAL_SOURCES, rawLocalSources)
      putInt(KEY_CACHED_SOURCE_COUNT, nonBlankSources.size)
      putInt(KEY_REQUESTED_SOURCE_COUNT, config.requestedSourceCount)
      putInt(KEY_TARGET, config.target)
      putInt(KEY_INTERVAL_MINUTES, config.intervalMinutes)
      putBoolean(KEY_ENABLE_INTERVAL_TRIGGER, config.enableIntervalTrigger)
      putBoolean(KEY_ENABLE_CHARGING_TRIGGER, config.enableChargingTrigger)
      putBoolean(KEY_ENABLE_TIME_OF_DAY_TRIGGER, config.enableTimeOfDayTrigger)
      putInt(KEY_ACTIVE_HOURS_START, config.activeHoursStart)
      putInt(KEY_ACTIVE_HOURS_END, config.activeHoursEnd)
      putInt(KEY_ORDER_TYPE, config.orderType)
      putInt(KEY_CURRENT_INDEX, 0)
      putString(KEY_SHUFFLE_ORDER, null)
      putString(KEY_LAST_ERROR, null)
      putLong(KEY_GENERATION, nextGeneration)
      putBoolean(KEY_SCHEDULES_PENDING, true)
    }
    val committed = commitWithRollback(editor, CONFIG_KEYS)
    if (committed) {
      val stored = if (nonBlankSources.isEmpty()) null else config.copy(localSources = nonBlankSources)
      val cache = storeCacheFor(prefs)
      cache.sources = CachedSources(rawLocalSources, nonBlankSources)
      cache.shuffleOrder = null
      cache.config = if (stored != null) CachedConfig(rawLocalSources, nextGeneration, stored) else null
    }
    return committed
  }

  fun getConfig(): StoredWallpaperRotationConfig? = runCatching {
    if (!isRunning()) {
      return@runCatching null
    }
    val localSourcesRaw = prefs.getString(KEY_LOCAL_SOURCES, null) ?: return@runCatching null
    val generation = getGeneration()
    val cache = storeCacheFor(prefs)
    val cachedConfig = cache.config
    if (cachedConfig != null && cachedConfig.generation == generation && cachedConfig.rawSources == localSourcesRaw) {
      return@runCatching cachedConfig.config
    }
    val localSources = parseLocalSources(localSourcesRaw)
    if (localSources.isEmpty()) {
      return@runCatching null
    }
    val loaded = StoredWallpaperRotationConfig(
      localSources = localSources,
      requestedSourceCount = prefs.getInt(KEY_REQUESTED_SOURCE_COUNT, localSources.size),
      target = prefs.getInt(KEY_TARGET, 2),
      intervalMinutes = prefs.getInt(KEY_INTERVAL_MINUTES, DEFAULT_INTERVAL_MINUTES),
      enableIntervalTrigger = prefs.getBoolean(KEY_ENABLE_INTERVAL_TRIGGER, true),
      enableChargingTrigger = prefs.getBoolean(KEY_ENABLE_CHARGING_TRIGGER, false),
      enableTimeOfDayTrigger = prefs.getBoolean(KEY_ENABLE_TIME_OF_DAY_TRIGGER, false),
      activeHoursStart = prefs.getInt(KEY_ACTIVE_HOURS_START, DEFAULT_ACTIVE_HOURS_START),
      activeHoursEnd = prefs.getInt(KEY_ACTIVE_HOURS_END, DEFAULT_ACTIVE_HOURS_END),
      orderType = prefs.getInt(KEY_ORDER_TYPE, ORDER_TYPE_SEQUENTIAL),
    )
    cache.config = CachedConfig(localSourcesRaw, generation, loaded)
    loaded
  }.getOrNull()

  fun isRunning(): Boolean =
    runCatching { prefs.getBoolean(KEY_IS_RUNNING, false) }.getOrDefault(false)

  fun stopRotation(): Boolean {
    val editor = prefs.edit().apply {
      putBoolean(KEY_IS_RUNNING, false)
      putLong(KEY_NEXT_RUN_EPOCH_MS, 0L)
      putString(KEY_LAST_ERROR, null)
      putBoolean(KEY_SCHEDULES_PENDING, true)
    }
    val committed = commitWithRollback(editor, STOP_KEYS)
    if (committed) {
      storeCacheFor(prefs).config = null
    }
    return committed
  }

  fun areSchedulesPending(): Boolean =
    runCatching { prefs.getBoolean(KEY_SCHEDULES_PENDING, false) }.getOrDefault(false)

  fun clearSchedulesPending(): Boolean {
    val editor = prefs.edit().putBoolean(KEY_SCHEDULES_PENDING, false)
    return commitWithRollback(editor, PENDING_KEYS)
  }

  fun getCurrentIndex(): Int =
    runCatching { prefs.getInt(KEY_CURRENT_INDEX, 0) }.getOrDefault(0)

  /**
   * Persists the cursor and (optionally) the next shuffle order in one durable write.
   *
   * Writing them separately can leave a cursor paired with the wrong order if the process dies at
   * a shuffle-cycle boundary, which skips or repeats wallpapers after restart. A null [order]
   * leaves the stored order untouched; `saveConfig` clears it when a rotation starts.
   */
  fun setCurrentIndexAndShuffleOrder(index: Int, order: List<Int>?) {
    val rawOrder = order?.let { JSONArray(it).toString() }
    val editor = prefs.edit().putInt(KEY_CURRENT_INDEX, index)
    if (rawOrder != null) {
      editor.putString(KEY_SHUFFLE_ORDER, rawOrder)
    }
    commitDurable(editor)
    if (order != null && rawOrder != null) {
      storeCacheFor(prefs).shuffleOrder = CachedShuffleOrder(rawOrder, order)
    }
  }

  /** Persists a successful apply's cursor, optional new shuffle order, cleared error, and optional next run in one durable edit. */
  fun recordApplied(index: Int, order: List<Int>?, nextRunEpochMs: Long? = null) {
    val rawOrder = order?.let { JSONArray(it).toString() }
    val editor = prefs.edit()
      .putInt(KEY_CURRENT_INDEX, index)
      .putString(KEY_LAST_ERROR, null)
    if (rawOrder != null) {
      editor.putString(KEY_SHUFFLE_ORDER, rawOrder)
    }
    if (nextRunEpochMs != null) {
      editor.putLong(KEY_NEXT_RUN_EPOCH_MS, nextRunEpochMs)
    }
    commitDurable(editor)
    if (order != null && rawOrder != null) {
      storeCacheFor(prefs).shuffleOrder = CachedShuffleOrder(rawOrder, order)
    }
  }

  /** Persists an apply failure's error and optional next scheduled run time in one durable edit. */
  fun recordApplyFailure(error: String, nextRunEpochMs: Long? = null) {
    val editor = prefs.edit().putString(KEY_LAST_ERROR, error)
    if (nextRunEpochMs != null) {
      editor.putLong(KEY_NEXT_RUN_EPOCH_MS, nextRunEpochMs)
    }
    commitDurable(editor)
  }

  fun getShuffleOrder(): List<Int> {
    val json = runCatching { prefs.getString(KEY_SHUFFLE_ORDER, null) }.getOrNull() ?: return emptyList()
    val cache = storeCacheFor(prefs)
    val cached = cache.shuffleOrder
    if (cached != null && cached.raw == json) {
      return cached.order
    }
    val parsed = jsonArrayToIntList(json)
    cache.shuffleOrder = CachedShuffleOrder(json, parsed)
    return parsed
  }

  fun setNextRunEpochMs(epochMs: Long) {
    if (getNextRunEpochMs() == epochMs && prefs.contains(KEY_NEXT_RUN_EPOCH_MS)) {
      return
    }
    commitDurable(prefs.edit().putLong(KEY_NEXT_RUN_EPOCH_MS, epochMs))
  }

  fun getNextRunEpochMs(): Long =
    runCatching { prefs.getLong(KEY_NEXT_RUN_EPOCH_MS, 0L) }.getOrDefault(0L)

  fun getGeneration(): Long =
    runCatching { prefs.getLong(KEY_GENERATION, 0L) }.getOrDefault(0L)

  fun setLastError(error: String?) {
    commitDurable(prefs.edit().putString(KEY_LAST_ERROR, error))
  }

  fun getStatusData(): WallpaperRotationStatusData {
    val running = isRunning()
    if (!running) {
      return WallpaperRotationStatusData(
        isRunning = false,
        nextRunEpochMs = getNextRunEpochMs(),
        currentIndex = getCurrentIndex().toLong(),
        cachedCount = 0L,
        totalCount = 0L,
        lastError = runCatching { prefs.getString(KEY_LAST_ERROR, null) }.getOrNull(),
        effectiveIntervalMinutes = 0L,
      )
    }
    val localSourcesRaw = runCatching { prefs.getString(KEY_LOCAL_SOURCES, null) }.getOrNull()
    val cache = storeCacheFor(prefs)
    val cached = cache.sources
    val cachedCount = when {
      localSourcesRaw == null -> 0
      cached != null && cached.raw == localSourcesRaw -> cached.list.size
      prefs.contains(KEY_CACHED_SOURCE_COUNT) ->
        runCatching { prefs.getInt(KEY_CACHED_SOURCE_COUNT, 0) }.getOrDefault(0)
      else -> parseLocalSources(localSourcesRaw).size
    }
    val hasConfig = cachedCount > 0
    return WallpaperRotationStatusData(
      isRunning = true,
      nextRunEpochMs = getNextRunEpochMs(),
      currentIndex = getCurrentIndex().toLong(),
      cachedCount = cachedCount.toLong(),
      totalCount = if (hasConfig) {
        runCatching { prefs.getInt(KEY_REQUESTED_SOURCE_COUNT, cachedCount) }.getOrDefault(cachedCount).toLong()
      } else {
        0L
      },
      lastError = runCatching { prefs.getString(KEY_LAST_ERROR, null) }.getOrNull(),
      effectiveIntervalMinutes = if (hasConfig) {
        runCatching { prefs.getInt(KEY_INTERVAL_MINUTES, DEFAULT_INTERVAL_MINUTES) }
          .getOrDefault(DEFAULT_INTERVAL_MINUTES)
          .toLong()
      } else {
        0L
      },
    )
  }

  private fun parseLocalSources(raw: String): List<String> {
    val cache = storeCacheFor(prefs)
    val cached = cache.sources
    if (cached != null && cached.raw == raw) {
      return cached.list
    }
    val parsed = jsonArrayToStringList(raw)
    cache.sources = CachedSources(raw, parsed)
    return parsed
  }

  private fun jsonArrayToStringList(raw: String): List<String> {
    return runCatching {
      val jsonArray = JSONArray(raw)
      val output = ArrayList<String>(jsonArray.length())
      for (i in 0 until jsonArray.length()) {
        val item = jsonArray.optString(i)
        if (item.isNotBlank()) {
          output.add(item)
        }
      }
      output
    }.getOrElse { emptyList() }
  }

  private fun jsonArrayToIntList(raw: String): List<Int> {
    return runCatching {
      val jsonArray = JSONArray(raw)
      val output = ArrayList<Int>(jsonArray.length())
      for (i in 0 until jsonArray.length()) {
        output.add(jsonArray.optInt(i))
      }
      output
    }.getOrElse { emptyList() }
  }

  private fun commitDurable(editor: SharedPreferences.Editor) {
    if (!editor.commit()) {
      editor.apply()
    }
  }

  private fun readKeyForRollback(key: String): Any? {
    if (!prefs.contains(key)) return null
    return runCatching {
      when (key) {
        KEY_IS_RUNNING,
        KEY_ENABLE_INTERVAL_TRIGGER,
        KEY_ENABLE_CHARGING_TRIGGER,
        KEY_ENABLE_TIME_OF_DAY_TRIGGER,
        KEY_SCHEDULES_PENDING,
        -> prefs.getBoolean(key, false)
        KEY_CACHED_SOURCE_COUNT,
        KEY_REQUESTED_SOURCE_COUNT,
        KEY_TARGET,
        KEY_INTERVAL_MINUTES,
        KEY_ACTIVE_HOURS_START,
        KEY_ACTIVE_HOURS_END,
        KEY_ORDER_TYPE,
        KEY_CURRENT_INDEX,
        -> prefs.getInt(key, 0)
        KEY_NEXT_RUN_EPOCH_MS,
        KEY_GENERATION,
        -> prefs.getLong(key, 0L)
        KEY_LOCAL_SOURCES,
        KEY_SHUFFLE_ORDER,
        KEY_LAST_ERROR,
        -> prefs.getString(key, null)
        else -> prefs.all[key]
      }
    }.getOrElse { prefs.all[key] }
  }

  private fun restoreValue(editor: SharedPreferences.Editor, key: String, value: Any?) {
    when (value) {
      null -> editor.remove(key)
      is Boolean -> editor.putBoolean(key, value)
      is Int -> editor.putInt(key, value)
      is Long -> editor.putLong(key, value)
      is String -> editor.putString(key, value)
      is Set<*> -> editor.putStringSet(key, value.filterIsInstance<String>().toSet())
      else -> editor.remove(key)
    }
  }

  private fun commitWithRollback(
    editor: SharedPreferences.Editor,
    keys: List<String>,
  ): Boolean {
    val previousValues = HashMap<String, Any?>(keys.size * 2)
    for (i in 0 until keys.size) {
      val key = keys[i]
      previousValues[key] = readKeyForRollback(key)
    }
    if (editor.commit()) {
      return true
    }

    // SharedPreferences changes its in-memory map before writing to disk. Restore it immediately;
    // keep both cache generations until a commit succeeds, since disk may hold either config.
    val rollback = prefs.edit()
    previousValues.forEach { (key, value) -> restoreValue(rollback, key, value) }
    rollback.apply()
    return false
  }

  companion object {
    const val ORDER_TYPE_SEQUENTIAL = 0
    const val ORDER_TYPE_SHUFFLE = 1
    const val DEFAULT_INTERVAL_MINUTES = 60

    private data class CachedSources(val raw: String, val list: List<String>)
    private data class CachedShuffleOrder(val raw: String, val order: List<Int>)
    private data class CachedConfig(
      val rawSources: String,
      val generation: Long,
      val config: StoredWallpaperRotationConfig,
    )

    private class StoreCache(val prefs: SharedPreferences) {
      @Volatile
      var sources: CachedSources? = null

      @Volatile
      var shuffleOrder: CachedShuffleOrder? = null

      @Volatile
      var config: CachedConfig? = null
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
    const val DEFAULT_ACTIVE_HOURS_START = 6
    const val DEFAULT_ACTIVE_HOURS_END = 23
    private const val PREFS_NAME = "async_wallpaper_rotation"
    private const val KEY_IS_RUNNING = "is_running"
    private const val KEY_LOCAL_SOURCES = "local_sources"
    private const val KEY_CACHED_SOURCE_COUNT = "cached_source_count"
    private const val KEY_REQUESTED_SOURCE_COUNT = "requested_source_count"
    private const val KEY_TARGET = "target"
    private const val KEY_INTERVAL_MINUTES = "interval_minutes"
    private const val KEY_ENABLE_INTERVAL_TRIGGER = "enable_interval_trigger"
    private const val KEY_ENABLE_CHARGING_TRIGGER = "enable_charging_trigger"
    private const val KEY_ENABLE_TIME_OF_DAY_TRIGGER = "enable_time_of_day_trigger"
    private const val KEY_ACTIVE_HOURS_START = "active_hours_start"
    private const val KEY_ACTIVE_HOURS_END = "active_hours_end"
    private const val KEY_ORDER_TYPE = "order_type"
    private const val KEY_CURRENT_INDEX = "current_index"
    private const val KEY_SHUFFLE_ORDER = "shuffle_order"
    private const val KEY_NEXT_RUN_EPOCH_MS = "next_run_epoch_ms"
    private const val KEY_GENERATION = "generation"
    private const val KEY_LAST_ERROR = "last_error"
    private const val KEY_SCHEDULES_PENDING = "schedules_pending"
    private val STOP_KEYS = listOf(KEY_IS_RUNNING, KEY_NEXT_RUN_EPOCH_MS, KEY_LAST_ERROR, KEY_SCHEDULES_PENDING)
    private val PENDING_KEYS = listOf(KEY_SCHEDULES_PENDING)
    private val CONFIG_KEYS = listOf(
      KEY_IS_RUNNING,
      KEY_LOCAL_SOURCES,
      KEY_CACHED_SOURCE_COUNT,
      KEY_REQUESTED_SOURCE_COUNT,
      KEY_TARGET,
      KEY_INTERVAL_MINUTES,
      KEY_ENABLE_INTERVAL_TRIGGER,
      KEY_ENABLE_CHARGING_TRIGGER,
      KEY_ENABLE_TIME_OF_DAY_TRIGGER,
      KEY_ACTIVE_HOURS_START,
      KEY_ACTIVE_HOURS_END,
      KEY_ORDER_TYPE,
      KEY_CURRENT_INDEX,
      KEY_SHUFFLE_ORDER,
      KEY_GENERATION,
      KEY_LAST_ERROR,
      KEY_SCHEDULES_PENDING,
    )
  }
}

/** Serializes configuration changes, cache replacement, and scheduled applies across entry points. */
internal object WallpaperRotationCoordinator {
  private val transactionLock = ReentrantLock()

  fun <T> withLock(action: () -> T): T = transactionLock.withLock(action)

  /** Runs [action] only when the lock frees up within [timeoutMs]; null when it does not. */
  fun <T> tryWithLock(timeoutMs: Long, action: () -> T): T? {
    if (!transactionLock.tryLock(timeoutMs, TimeUnit.MILLISECONDS)) return null
    try {
      return action()
    } finally {
      transactionLock.unlock()
    }
  }
}
