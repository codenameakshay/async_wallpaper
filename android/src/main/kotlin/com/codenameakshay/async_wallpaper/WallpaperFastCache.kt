package com.codenameakshay.async_wallpaper

import android.app.WallpaperColors
import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import androidx.core.net.toUri
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.Condition
import java.util.concurrent.locks.ReentrantLock
import java.util.zip.CRC32

/**
 * [ByteArrayOutputStream] exposing its backing array so callers can feed [WallpaperManager.setStream]
 * or trim exact-size payloads without an extra defensive array copy.
 */
internal class DirectByteArrayOutputStream(
  initialCapacity: Int = 64 * 1024,
) : ByteArrayOutputStream(initialCapacity) {
  fun rawBuffer(): ByteArray = buf

  fun toInputStream(): ByteArrayInputStream = ByteArrayInputStream(buf, 0, count)

  fun toExactByteArray(): ByteArray = if (count == buf.size) buf else buf.copyOf(count)
}

/**
 * Thread-safe, zero-dependency process cache accelerating static wallpaper loads and applications:
 * 1. Bounded dynamic RAM + disk (32 MiB) cache for verified, decoded HTTPS 200 image payloads whose
 *    response declares HTTP freshness (`Cache-Control: max-age=<N>` or future `Expires`), plus
 *    header-only conditional revalidation (`ETag` / `Last-Modified` -> 304 Not Modified) with a
 *    20-byte `.exp` expiry sidecar so 304 responses never rewrite multi-megabyte payloads.
 * 2. Bounded dynamic RAM + persistent disk (24 MiB) cache for display-sized, EXIF-normalized
 *    streams keyed by content digest.
 * 3. Authoritative [WallpaperManager.getWallpaperId] tracking with live-wallpaper & non-monotonic
 *    OEM guards and wallpaper-ID-verified OS change invalidation.
 * 4. Race-free singleflight in-flight URL request coalescing with reference-counted TempFile handoff.
 */
internal object WallpaperFastCache {
  data class CachedUrlEntry(
    val bytes: ByteArray,
    val contentType: String?,
    val expiresAtEpochMs: Long,
    val etag: String? = null,
    val lastModified: String? = null,
    val contentFingerprint: String = bytesFingerprint(bytes),
    val expiresAtElapsedMs: Long = 0L,
  )

  data class UrlRevalidationMetadata(
    val etag: String?,
    val lastModified: String?,
    val contentType: String?,
    val contentFingerprint: String?,
  )

  private data class AppliedRecord(
    val wallpaperId: Int,
    val cacheKey: String,
    /**
     * On API 24–33 a combined `FLAG_SYSTEM or FLAG_LOCK` apply leaves the lock screen mirroring
     * home (`getWallpaperId(FLAG_LOCK) <= 0`). When true, [wallpaperId] holds the home wallpaper ID
     * that the mirrored lock screen inherits.
     */
    val mirrorsSystemWallpaper: Boolean = false,
  )

  private class CoalescedSlot<T : Any> {
    val lock = ReentrantLock()
    val done: Condition = lock.newCondition()
    var waiters = 0
    var completed = false
    var value: T? = null
    var error: Throwable? = null
    var leaderInterrupted = false
  }

  private data class UrlExpirySidecar(
    val expiresAtEpochMs: Long,
    val binPayloadCrc32: Long,
    val file: File,
    val observedLastModified: Long,
    val observedLength: Long,
  )

  private const val MAX_URL_MEMORY_CACHE_BYTES = 8 * 1024 * 1024
  private const val MAX_PREPARED_STREAM_CACHE_BYTES = 8 * 1024 * 1024
  private const val MIN_RAM_CACHE_BYTES = 1 * 1024 * 1024
  private const val URL_DISK_CACHE_BYTES = 32L * 1024L * 1024L
  private const val URL_DISK_CACHE_TRIM_TARGET_BYTES = 24L * 1024L * 1024L
  private const val PREPARED_DISK_CACHE_BYTES = 24L * 1024L * 1024L
  private const val PREPARED_DISK_CACHE_TRIM_TARGET_BYTES = 18L * 1024L * 1024L
  private const val DISK_CACHE_DIR_NAME = "aw_url_cache"
  private const val PREPARED_DISK_CACHE_DIR_NAME = "aw_prepared_cache"
  private const val URL_DISK_MAGIC = 0x41575533 // "AWU3" (expiry + ct + etag + lm + fp + payload + crc32)
  private const val URL_EXPIRY_SIDECAR_MAGIC = 0x45585032 // "EXP2" (expiry + binPayloadCrc32 + sidecarCrc32)
  private const val PREPARED_DISK_MAGIC = 0x41575031 // "AWP1" (payload + crc32)
  private const val MAX_HEADER_FIELD_BYTES = 512
  private const val MAX_FRESHNESS_SECONDS = 30L * 24L * 60L * 60L // Cap cache entries at 30 days
  private const val MAX_FRESHNESS_MILLIS = MAX_FRESHNESS_SECONDS * 1_000L
  private const val LAZY_TOUCH_INTERVAL_MS = 60_000L
  private const val ORPHAN_TMP_MAX_AGE_MS = 10L * 60L * 1_000L
  private const val MAX_VERIFIED_PASSTHROUGH_ENTRIES = 128

  private val dynamicRamBudgetBytes: Int = computeDynamicRamBudget(Runtime.getRuntime().maxMemory())
  private val urlMemoryCacheLimitBytes: Int = minOf(MAX_URL_MEMORY_CACHE_BYTES, dynamicRamBudgetBytes)
  private val preparedMemoryCacheLimitBytes: Int = minOf(MAX_PREPARED_STREAM_CACHE_BYTES, dynamicRamBudgetBytes)
  private val maxRamEntryBytes: Int = minOf(6 * 1024 * 1024, dynamicRamBudgetBytes)

  private val urlMemoryCache = ByteLruCache<CachedUrlEntry>(urlMemoryCacheLimitBytes) {
    it.bytes.size.coerceAtLeast(1)
  }

  private val preparedStreamCache = ByteLruCache<ByteArray>(preparedMemoryCacheLimitBytes) {
    it.size.coerceAtLeast(1)
  }

  private val verifiedPassthroughCache = ByteLruCache<Boolean>(MAX_VERIFIED_PASSTHROUGH_ENTRIES) { 1 }

  private val appliedByFlag = ConcurrentHashMap<Int, AppliedRecord>()
  private val nonMonotonicWallpaperIds = AtomicBoolean(false)

  private val trimCallbackRegistered = AtomicBoolean(false)
  private val wallpaperObserverRegistered = AtomicBoolean(false)

  private val diskWriteLock = Any()
  private val diskGeneration = AtomicLong(0L)

  private val inFlightUrlFetches = ConcurrentHashMap<String, CoalescedSlot<Any>>()

  private val sha256Local = object : ThreadLocal<MessageDigest>() {
    override fun initialValue(): MessageDigest = MessageDigest.getInstance("SHA-256")
  }

  private val diskWriterExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "async-wallpaper-cache-io").apply {
      isDaemon = true
    }
  }

  internal fun computeDynamicRamBudget(maxHeapBytes: Long): Int {
    if (maxHeapBytes <= 0L || maxHeapBytes == Long.MAX_VALUE) {
      return MAX_URL_MEMORY_CACHE_BYTES
    }
    val budget = (maxHeapBytes / 24L).coerceIn(
      MIN_RAM_CACHE_BYTES.toLong(),
      MAX_URL_MEMORY_CACHE_BYTES.toLong(),
    )
    return budget.toInt()
  }

  fun isNoStore(cacheControl: String?): Boolean {
    if (cacheControl.isNullOrBlank()) return false
    return cacheControl
      .split(',')
      .any { directive ->
        directive.substringBefore('=').trim().equals("no-store", ignoreCase = true)
      }
  }

  /**
   * Computes the absolute epoch-ms expiration for an HTTP response, or `0L` if the response MUST NOT
   * be served from cache without revalidation.
   */
  fun parseFreshnessExpiryEpochMs(
    cacheControl: String?,
    expiresHeader: String?,
    nowMs: Long = System.currentTimeMillis(),
    ageHeader: String? = null,
  ): Long {
    var maxAgeSeconds: Long? = null
    if (!cacheControl.isNullOrBlank()) {
      for (rawDirective in cacheControl.split(',')) {
        val trimmed = rawDirective.trim()
        if (trimmed.isEmpty()) continue
        val eqIdx = trimmed.indexOf('=')
        val name = (if (eqIdx >= 0) trimmed.substring(0, eqIdx) else trimmed).trim()
        if (name.equals("no-store", ignoreCase = true) || name.equals("no-cache", ignoreCase = true)) {
          return 0L
        }
        if (name.equals("max-age", ignoreCase = true) && eqIdx >= 0) {
          val rawVal = trimmed.substring(eqIdx + 1).trim().trim('"')
          val parsed = rawVal.toLongOrNull() ?: return 0L
          if (parsed <= 0L) return 0L
          maxAgeSeconds = parsed.coerceAtMost(MAX_FRESHNESS_SECONDS)
        }
      }
    }
    if (maxAgeSeconds != null) {
      val ageSeconds = ageHeader?.trim()?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
      val remainingSeconds = maxAgeSeconds - ageSeconds
      if (remainingSeconds <= 0L) return 0L
      return nowMs + remainingSeconds * 1_000L
    }
    if (!expiresHeader.isNullOrBlank()) {
      val expiresMs = parseHttpDate(expiresHeader.trim())
      if (expiresMs != null && expiresMs > nowMs) {
        val maxAllowed = nowMs + MAX_FRESHNESS_MILLIS
        return expiresMs.coerceAtMost(maxAllowed)
      }
    }
    return 0L
  }

  private fun parseHttpDate(value: String): Long? {
    val formats = arrayOf(
      "EEE, dd MMM yyyy HH:mm:ss zzz",
      "EEEE, dd-MMM-yy HH:mm:ss zzz",
      "EEE MMM d HH:mm:ss yyyy",
    )
    for (pattern in formats) {
      try {
        val sdf = SimpleDateFormat(pattern, Locale.US).apply {
          isLenient = false
          timeZone = TimeZone.getTimeZone("GMT")
        }
        val parsed = sdf.parse(value)
        if (parsed != null) return parsed.time
      } catch (_: Exception) {
        // Try next RFC 7231 HTTP-date format.
      }
    }
    return null
  }

  fun registerMemoryTrimCallback(context: Context?) {
    if (context == null || !trimCallbackRegistered.compareAndSet(false, true)) return
    runCatching {
      context.applicationContext.registerComponentCallbacks(
        object : ComponentCallbacks2 {
          override fun onTrimMemory(level: Int) {
            applyMemoryTrimLevel(level)
          }

          override fun onConfigurationChanged(newConfig: Configuration) = Unit

          @Deprecated("Deprecated in Java")
          override fun onLowMemory() {
            evictMemoryCaches()
          }
        },
      )
    }.onFailure {
      trimCallbackRegistered.set(false)
    }
  }

  /**
   * Preserves half of the RAM cache on [ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN] (which fires
   * every time a user presses Home to inspect a newly applied wallpaper), evicting completely only
   * under genuine background or critical memory pressure.
   */
  @Suppress("DEPRECATION")
  internal fun applyMemoryTrimLevel(level: Int) {
    when {
      level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND -> evictMemoryCaches()
      level == ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> trimMemoryCachesToHalf()
      level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL -> evictMemoryCaches()
      level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> trimMemoryCachesToHalf()
    }
  }

  /**
   * Registers OS wallpaper-change listeners that evict an entry from [appliedByFlag] ONLY when the
   * authoritative OS `getWallpaperId` actually differs from the recorded ID (so async callbacks
   * fired ~10 ms after our OWN `setStream()` never wipe Fast Path 0!).
   */
  fun registerWallpaperChangeObserver(context: Context?) {
    if (context == null || !wallpaperObserverRegistered.compareAndSet(false, true)) return
    val appContext = context.applicationContext
    var registeredAny = false
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
      runCatching {
        val manager = WallpaperManager.getInstance(appContext)
        val mainHandler = Handler(Looper.getMainLooper())
        manager.addOnColorsChangedListener(
          object : WallpaperManager.OnColorsChangedListener {
            override fun onColorsChanged(colors: WallpaperColors?, which: Int) {
              if ((which and WallpaperManager.FLAG_SYSTEM) != 0) {
                evictIfWallpaperIdChanged(manager, WallpaperManager.FLAG_SYSTEM)
              }
              if ((which and WallpaperManager.FLAG_LOCK) != 0) {
                evictIfWallpaperIdChanged(manager, WallpaperManager.FLAG_LOCK)
              }
            }
          },
          mainHandler,
        )
        registeredAny = true
      }
    }
    runCatching {
      @Suppress("DEPRECATION")
      val filter = IntentFilter(Intent.ACTION_WALLPAPER_CHANGED)
      val receiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
          val manager = runCatching { WallpaperManager.getInstance(appContext) }.getOrNull() ?: return
          evictIfWallpaperIdChanged(manager, WallpaperManager.FLAG_SYSTEM)
          evictIfWallpaperIdChanged(manager, WallpaperManager.FLAG_LOCK)
        }
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
      } else {
        @Suppress("UnspecifiedRegisterReceiverFlag")
        appContext.registerReceiver(receiver, filter)
      }
      registeredAny = true
    }
    if (!registeredAny) {
      wallpaperObserverRegistered.set(false)
    }
  }

  internal fun evictIfWallpaperIdChanged(manager: WallpaperManager, flag: Int) {
    val recorded = appliedByFlag[flag] ?: return
    val stillMatches = try {
      val currentId = manager.getWallpaperId(flag)
      if (recorded.mirrorsSystemWallpaper && flag == WallpaperManager.FLAG_LOCK) {
        if (currentId > 0) {
          false
        } else {
          val currentHomeId = manager.getWallpaperId(WallpaperManager.FLAG_SYSTEM)
          currentHomeId > 0 && currentHomeId == recorded.wallpaperId &&
            isStaticWallpaperActive(manager, WallpaperManager.FLAG_SYSTEM)
        }
      } else {
        currentId > 0 && currentId == recorded.wallpaperId &&
          isStaticWallpaperActive(manager, flag)
      }
    } catch (_: Throwable) {
      false
    }
    if (!stillMatches) {
      appliedByFlag.remove(flag, recorded)
    }
  }

  fun evictMemoryCaches() {
    urlMemoryCache.evictAll()
    preparedStreamCache.evictAll()
    verifiedPassthroughCache.evictAll()
    IoBufferPool.clear()
  }

  private fun trimMemoryCachesToHalf() {
    urlMemoryCache.trimToMaxBytes(urlMemoryCacheLimitBytes / 2)
    preparedStreamCache.trimToMaxBytes(preparedMemoryCacheLimitBytes / 2)
  }

  fun getUrl(url: String, nowMs: Long = System.currentTimeMillis()): CachedUrlEntry? =
    getUrl(context = null, url = url, nowMs = nowMs)

  fun getUrl(
    context: Context?,
    url: String,
    nowMs: Long = System.currentTimeMillis(),
  ): CachedUrlEntry? {
    val nowElapsed = safeElapsedRealtime()
    urlMemoryCache.get(url)?.let { entry ->
      if (isEntryFresh(entry, nowMs, nowElapsed)) {
        return entry
      }
      if (!hasConditionalValidators(entry)) {
        urlMemoryCache.remove(url)
      }
    }
    if (context == null) return null

    val diskEntry = readUrlFromDisk(context, url, nowMs, allowStaleForRevalidation = false) ?: return null
    if (diskEntry.bytes.size <= maxRamEntryBytes) {
      registerMemoryTrimCallback(context)
      urlMemoryCache.put(url, diskEntry)
    }
    return diskEntry
  }

  /**
   * Reads only the lightweight validator header (`ETag`, `Last-Modified`, `Content-Type`,
   * `contentFingerprint`) for conditional GET requests without reading or CRCing up to 32 MiB of
   * cached payload from disk before knowing whether the server will return 304 Not Modified.
   */
  fun getUrlMetadataForRevalidation(
    context: Context?,
    url: String,
  ): UrlRevalidationMetadata? {
    urlMemoryCache.get(url)?.let { entry ->
      if (hasConditionalValidators(entry)) {
        return UrlRevalidationMetadata(
          etag = entry.etag,
          lastModified = entry.lastModified,
          contentType = entry.contentType,
          contentFingerprint = entry.contentFingerprint,
        )
      }
    }
    if (context == null) return null
    return readUrlHeaderFromDiskDir(context.applicationContext.cacheDir, url)
  }

  /**
   * Returns a cached entry carrying an `ETag` or `Last-Modified` validator even when expired, so
   * callers can load the verified body after receiving HTTP 304 Not Modified.
   */
  fun getUrlForRevalidation(
    context: Context?,
    url: String,
    nowMs: Long = System.currentTimeMillis(),
  ): CachedUrlEntry? {
    urlMemoryCache.get(url)?.let { entry ->
      if (hasConditionalValidators(entry)) {
        return entry
      }
    }
    if (context == null) return null
    val diskEntry = readUrlFromDisk(context, url, nowMs, allowStaleForRevalidation = true) ?: return null
    return diskEntry.takeIf { hasConditionalValidators(it) }
  }

  /**
   * Evicts a cached URL from RAM and disk (for example when HTTP 304 arrives with
   * `Cache-Control: no-store`).
   */
  fun removeUrl(context: Context?, url: String) {
    urlMemoryCache.remove(url)
    if (context != null) {
      removeUrlFromDiskDir(context.applicationContext.cacheDir, url)
    }
  }

  internal fun removeUrlFromDiskDir(cacheDir: File, url: String) {
    val dir = File(cacheDir, DISK_CACHE_DIR_NAME)
    val keyHash = sha256Hex(url)
    synchronized(diskWriteLock) {
      File(dir, "$keyHash.bin").delete()
      File(dir, "$keyHash.exp").delete()
    }
  }

  /**
   * Refreshes an already-cached URL entry's expiry after HTTP 304 Not Modified without rewriting a
   * multi-megabyte `.bin` file when validators (`ETag`/`Last-Modified`) are unchanged — writes a
   * tiny atomic 20-byte `.exp` sidecar instead.
   */
  fun refreshUrlAfter304(
    context: Context?,
    url: String,
    existing: CachedUrlEntry,
    newExpiresAtEpochMs: Long,
    newEtag: String?,
    newLastModified: String?,
    nowMs: Long = System.currentTimeMillis(),
  ) {
    val clampedExpiry = if (newExpiresAtEpochMs > nowMs) {
      newExpiresAtEpochMs.coerceAtMost(nowMs + MAX_FRESHNESS_MILLIS)
    } else {
      0L
    }
    val cleanEtag = newEtag?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_HEADER_FIELD_BYTES }
    val cleanLm = newLastModified?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_HEADER_FIELD_BYTES }
    val elapsedNow = safeElapsedRealtime()
    val expiresAtElapsed = if (clampedExpiry > nowMs && elapsedNow > 0L) {
      elapsedNow + (clampedExpiry - nowMs)
    } else {
      0L
    }
    val updated = existing.copy(
      expiresAtEpochMs = clampedExpiry,
      etag = cleanEtag,
      lastModified = cleanLm,
      expiresAtElapsedMs = expiresAtElapsed,
    )
    if (updated.bytes.size <= maxRamEntryBytes) {
      registerMemoryTrimCallback(context)
      urlMemoryCache.put(url, updated)
    }
    if (context == null) return
    val cacheDir = context.applicationContext.cacheDir
    val generation = diskGeneration.get()
    val validatorsUnchanged = cleanEtag == existing.etag && cleanLm == existing.lastModified
    if (validatorsUnchanged && clampedExpiry > nowMs) {
      val payloadCrc = crc32Of(existing.bytes)
      diskWriterExecutor.execute {
        writeUrlExpirySidecar(cacheDir, url, clampedExpiry, payloadCrc, generation)
      }
    } else if (updated.bytes.size.toLong() <= URL_DISK_CACHE_BYTES) {
      diskWriterExecutor.execute {
        writeUrlToDisk(cacheDir, url, updated, generation)
      }
    }
  }

  fun putUrl(
    context: Context?,
    url: String,
    bytes: ByteArray,
    contentType: String?,
    expiresAtEpochMs: Long,
    nowMs: Long = System.currentTimeMillis(),
  ) {
    putUrl(
      context = context,
      url = url,
      bytes = bytes,
      contentType = contentType,
      expiresAtEpochMs = expiresAtEpochMs,
      nowMs = nowMs,
      etag = null,
      lastModified = null,
      contentFingerprint = null,
      noStore = false,
    )
  }

  fun putUrl(
    context: Context?,
    url: String,
    bytes: ByteArray,
    contentType: String?,
    expiresAtEpochMs: Long,
    nowMs: Long = System.currentTimeMillis(),
    etag: String? = null,
    lastModified: String? = null,
    contentFingerprint: String? = null,
    noStore: Boolean = false,
  ) {
    if (bytes.isEmpty() || noStore) return
    val cleanEtag = etag?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_HEADER_FIELD_BYTES }
    val cleanLastModified = lastModified?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_HEADER_FIELD_BYTES }
    val hasValidators = cleanEtag != null || cleanLastModified != null
    val clampedExpiry = if (expiresAtEpochMs > nowMs) {
      expiresAtEpochMs.coerceAtMost(nowMs + MAX_FRESHNESS_MILLIS)
    } else {
      0L
    }
    if (clampedExpiry <= nowMs && !hasValidators) return

    registerMemoryTrimCallback(context)
    val fp = contentFingerprint ?: bytesFingerprint(bytes)
    val elapsedNow = safeElapsedRealtime()
    val expiresAtElapsed = if (clampedExpiry > nowMs && elapsedNow > 0L) {
      elapsedNow + (clampedExpiry - nowMs)
    } else {
      0L
    }
    val entry = CachedUrlEntry(
      bytes = bytes,
      contentType = contentType,
      expiresAtEpochMs = clampedExpiry,
      etag = cleanEtag,
      lastModified = cleanLastModified,
      contentFingerprint = fp,
      expiresAtElapsedMs = expiresAtElapsed,
    )
    if (bytes.size <= maxRamEntryBytes) {
      urlMemoryCache.put(url, entry)
    }
    if (context != null && bytes.size.toLong() <= URL_DISK_CACHE_BYTES) {
      val cacheDir = context.applicationContext.cacheDir
      val generation = diskGeneration.get()
      diskWriterExecutor.execute {
        writeUrlToDisk(cacheDir, url, entry, generation)
      }
    }
  }

  fun getPreparedStream(key: String): ByteArray? = preparedStreamCache.get(key)

  fun getPreparedStream(context: Context?, key: String): ByteArray? {
    preparedStreamCache.get(key)?.let { return it }
    if (context == null) return null
    val diskBytes = readPreparedStreamFromDisk(context, key) ?: return null
    if (diskBytes.size <= maxRamEntryBytes) {
      registerMemoryTrimCallback(context)
      preparedStreamCache.put(key, diskBytes)
    }
    return diskBytes
  }

  fun putPreparedStream(key: String, encodedBytes: ByteArray, context: Context? = null) {
    if (encodedBytes.isEmpty()) return
    registerMemoryTrimCallback(context)
    if (encodedBytes.size <= maxRamEntryBytes) {
      preparedStreamCache.put(key, encodedBytes)
    }
    if (context != null && encodedBytes.size.toLong() <= PREPARED_DISK_CACHE_BYTES) {
      val cacheDir = context.applicationContext.cacheDir
      val generation = diskGeneration.get()
      val bytesToWrite = encodedBytes
      diskWriterExecutor.execute {
        writePreparedStreamToDisk(cacheDir, key, bytesToWrite, generation)
      }
    }
  }

  fun isPassthroughVerified(fingerprint: String): Boolean =
    verifiedPassthroughCache.get(fingerprint) == true

  fun markPassthroughVerified(fingerprint: String) {
    verifiedPassthroughCache.put(fingerprint, true)
  }

  /**
   * Deduplicates concurrent in-flight network fetches for the same [key].
   *
   * [onShare] is invoked atomically under the slot lock with `(result, followerCount)` BEFORE
   * followers wake, allowing reference-counted resources (such as spilled temp files) to retain
   * ownership for every follower with zero race window. If a follower is interrupted after the
   * leader already shared ownership, [onRelease] balances the count. If the leader itself is
   * interrupted, followers retry independently rather than inheriting the leader's interrupt.
   */
  @Suppress("UNCHECKED_CAST")
  fun <T : Any> coalesceUrlFetch(
    key: String,
    onShare: ((value: T, followerCount: Int) -> Unit)? = null,
    onRelease: ((value: T) -> Unit)? = null,
    fetch: () -> T,
  ): T {
    while (true) {
      val mine = CoalescedSlot<Any>()
      val existing = inFlightUrlFetches.putIfAbsent(key, mine)
      if (existing != null) {
        var joined = false
        var retryIndependently = false
        existing.lock.lock()
        try {
          if (!existing.completed) {
            existing.waiters += 1
            joined = true
            while (!existing.completed) {
              try {
                existing.done.await()
              } catch (interrupted: InterruptedException) {
                if (!existing.completed) {
                  existing.waiters -= 1
                  Thread.currentThread().interrupt()
                  throw IOException("Coalesced URL fetch interrupted.", interrupted)
                }
                // Leader completed concurrently before we woke; release our shared reference.
                val completedValue = existing.value as T?
                if (completedValue != null && onRelease != null) {
                  onRelease(completedValue)
                }
                Thread.currentThread().interrupt()
                throw IOException("Coalesced URL fetch interrupted.", interrupted)
              }
            }
            if (existing.leaderInterrupted) {
              retryIndependently = true
            } else {
              val err = existing.error
              if (err != null) {
                rethrowCoalescedError(err)
              }
              return existing.value as T
            }
          }
        } finally {
          existing.lock.unlock()
        }
        if (!joined || retryIndependently) {
          continue
        }
      }

      try {
        val result = fetch()
        mine.lock.lock()
        try {
          inFlightUrlFetches.remove(key, mine)
          if (mine.waiters > 0 && onShare != null) {
            onShare(result, mine.waiters)
          }
          mine.value = result
          mine.completed = true
          mine.done.signalAll()
        } finally {
          mine.lock.unlock()
        }
        return result
      } catch (error: Throwable) {
        val isInterrupt = isInterruptCause(error) || Thread.currentThread().isInterrupted
        mine.lock.lock()
        try {
          inFlightUrlFetches.remove(key, mine)
          if (isInterrupt) {
            mine.leaderInterrupted = true
          } else {
            mine.error = error
          }
          mine.completed = true
          mine.done.signalAll()
        } finally {
          mine.lock.unlock()
        }
        throw error
      }
    }
  }

  private fun isInterruptCause(error: Throwable): Boolean {
    var cur: Throwable? = error
    var depth = 0
    while (cur != null && depth < 8) {
      if (cur is InterruptedException) return true
      cur = cur.cause
      depth++
    }
    return false
  }

  private fun rethrowCoalescedError(cause: Throwable): Nothing {
    if (cause is RuntimeException) throw cause
    if (cause is IOException) throw cause
    if (cause is Error) throw cause
    throw IOException("Coalesced URL fetch failed.", cause)
  }

  /**
   * Computes a content-based fingerprint for local files and in-memory byte arrays.
   */
  fun sourceFingerprint(source: WallpaperSourceData): String? =
    sourceFingerprint(context = null, source = source)

  fun sourceFingerprint(context: Context?, source: WallpaperSourceData): String? {
    return when (source.kind) {
      WallpaperSourceKindData.FILE_PATH -> {
        val path = source.filePath?.takeIf { it.isNotBlank() } ?: return null
        statFileFingerprint(path)
      }
      WallpaperSourceKindData.BYTES -> {
        val bytes = source.bytes?.takeIf { it.isNotEmpty() } ?: return null
        bytesFingerprint(bytes)
      }
      WallpaperSourceKindData.CONTENT_URI -> {
        if (context == null) return null
        val rawUri = source.contentUri?.takeIf { it.isNotBlank() } ?: return null
        contentUriFingerprint(context, rawUri)
      }
      WallpaperSourceKindData.URL, null -> null
    }
  }

  /**
   * Single-syscall POSIX `Os.stat` + `Os.access` file fingerprint including `(st_dev, st_ino,
   * st_size, st_mtim, st_ctim)` so in-place atomic renames, sub-second edits, and `O_TRUNC` /
   * `setLastModified` mutations never collide. Falls back cleanly to `java.io.File` on local JVM
   * unit tests where `android.system.Os` is unimplemented.
   */
  internal fun statFileFingerprint(path: String): String? {
    val canonicalOrAbs = File(path).absolutePath
    try {
      val st = Os.stat(canonicalOrAbs)
      if (!OsConstants.S_ISREG(st.st_mode) || st.st_size <= 0L) {
        return null
      }
      if (!Os.access(canonicalOrAbs, OsConstants.R_OK)) {
        return null
      }
      return formatStatFingerprint("file:$canonicalOrAbs", st)
    } catch (_: android.system.ErrnoException) {
      return null
    } catch (_: Throwable) {
      val file = File(canonicalOrAbs)
      if (!file.isFile || !file.canRead()) return null
      val length = file.length()
      if (length <= 0L) return null
      return "file:$canonicalOrAbs:$length:${file.lastModified()}"
    }
  }

  /** Computes an inode+ctime-accurate fingerprint directly from an already-open [FileDescriptor]. */
  internal fun fstatFingerprint(prefix: String, fd: FileDescriptor): String? {
    return try {
      val st = Os.fstat(fd)
      if (!OsConstants.S_ISREG(st.st_mode) || st.st_size <= 0L || st.st_ino == 0L) {
        return null
      }
      formatStatFingerprint(prefix, st)
    } catch (_: Throwable) {
      null
    }
  }

  private fun contentUriFingerprint(context: Context, rawUri: String): String? {
    val uri: Uri = try {
      rawUri.toUri()
    } catch (_: Throwable) {
      return null
    }
    if (!uri.scheme.equals("content", ignoreCase = true) || uri.authority.isNullOrBlank()) {
      return null
    }
    return try {
      context.applicationContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
        fstatFingerprint("content:$rawUri", afd.fileDescriptor)
      }
    } catch (_: Throwable) {
      null
    }
  }

  private fun formatStatFingerprint(prefix: String, st: android.system.StructStat): String {
    val mtimeSec: Long
    val mtimeNsec: Long
    val ctimeSec: Long
    val ctimeNsec: Long
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
      mtimeSec = st.st_mtim.tv_sec
      mtimeNsec = st.st_mtim.tv_nsec
      ctimeSec = st.st_ctim.tv_sec
      ctimeNsec = st.st_ctim.tv_nsec
    } else {
      mtimeSec = st.st_mtime
      mtimeNsec = 0L
      ctimeSec = st.st_ctime
      ctimeNsec = 0L
    }
    return formatStatComponents(
      prefix = prefix,
      dev = st.st_dev,
      ino = st.st_ino,
      size = st.st_size,
      mtimeSec = mtimeSec,
      mtimeNsec = mtimeNsec,
      ctimeSec = ctimeSec,
      ctimeNsec = ctimeNsec,
    )
  }

  internal fun formatStatComponents(
    prefix: String,
    dev: Long,
    ino: Long,
    size: Long,
    mtimeSec: Long,
    mtimeNsec: Long,
    ctimeSec: Long,
    ctimeNsec: Long,
  ): String = "$prefix:$dev:$ino:$size:$mtimeSec:$mtimeNsec:$ctimeSec:$ctimeNsec"

  fun bytesFingerprint(bytes: ByteArray): String {
    return "bytes:${bytes.size}:${fingerprintBytes(bytes)}"
  }

  fun queryWallpaperId(wallpaperManager: WallpaperManager, flag: Int): Int {
    return try {
      wallpaperManager.getWallpaperId(flag)
    } catch (_: Throwable) {
      -1
    }
  }

  fun recordApplied(flag: Int, wallpaperId: Int, cacheKey: String) {
    if (wallpaperId <= 0) return
    val previous = appliedByFlag[flag]
    if (previous != null && previous.wallpaperId == wallpaperId && previous.cacheKey != cacheKey) {
      nonMonotonicWallpaperIds.set(true)
      appliedByFlag.clear()
      return
    }
    appliedByFlag[flag] = AppliedRecord(wallpaperId = wallpaperId, cacheKey = cacheKey)
  }

  fun recordAppliedLockMirrorsHome(homeWallpaperId: Int, cacheKey: String) {
    if (homeWallpaperId <= 0) return
    appliedByFlag[WallpaperManager.FLAG_LOCK] = AppliedRecord(
      wallpaperId = homeWallpaperId,
      cacheKey = cacheKey,
      mirrorsSystemWallpaper = true,
    )
  }

  fun invalidateApplied(flag: Int) {
    appliedByFlag.remove(flag)
  }

  fun isAlreadyApplied(
    wallpaperManager: WallpaperManager,
    flag: Int,
    cacheKey: String,
  ): Boolean {
    if (nonMonotonicWallpaperIds.get()) return false
    val recorded = appliedByFlag[flag] ?: return false
    if (recorded.wallpaperId <= 0 || recorded.cacheKey != cacheKey) {
      return false
    }
    return try {
      val currentId = wallpaperManager.getWallpaperId(flag)
      if (recorded.mirrorsSystemWallpaper && flag == WallpaperManager.FLAG_LOCK) {
        if (currentId > 0) {
          false
        } else {
          val currentHomeId = wallpaperManager.getWallpaperId(WallpaperManager.FLAG_SYSTEM)
          currentHomeId > 0 &&
            currentHomeId == recorded.wallpaperId &&
            isStaticWallpaperActive(wallpaperManager, WallpaperManager.FLAG_SYSTEM)
        }
      } else {
        currentId > 0 &&
          currentId == recorded.wallpaperId &&
          isStaticWallpaperActive(wallpaperManager, flag)
      }
    } catch (_: Throwable) {
      false
    }
  }

  /**
   * Checks whether BOTH home and lock screens already display [cacheKey], sharing the single
   * `FLAG_SYSTEM` Binder IPC when the lock screen mirrors home (2 Binder IPCs instead of 3).
   */
  fun isBothAlreadyApplied(
    wallpaperManager: WallpaperManager,
    cacheKey: String,
  ): Boolean {
    if (nonMonotonicWallpaperIds.get()) return false
    val homeRec = appliedByFlag[WallpaperManager.FLAG_SYSTEM] ?: return false
    val lockRec = appliedByFlag[WallpaperManager.FLAG_LOCK] ?: return false
    if (
      homeRec.wallpaperId <= 0 ||
      homeRec.cacheKey != cacheKey ||
      lockRec.wallpaperId <= 0 ||
      lockRec.cacheKey != cacheKey
    ) {
      return false
    }
    return try {
      val currentHomeId = wallpaperManager.getWallpaperId(WallpaperManager.FLAG_SYSTEM)
      if (currentHomeId <= 0 || currentHomeId != homeRec.wallpaperId) {
        return false
      }
      if (!isStaticWallpaperActive(wallpaperManager, WallpaperManager.FLAG_SYSTEM)) {
        return false
      }
      val currentLockId = wallpaperManager.getWallpaperId(WallpaperManager.FLAG_LOCK)
      if (lockRec.mirrorsSystemWallpaper) {
        currentLockId <= 0 && currentHomeId == lockRec.wallpaperId
      } else {
        currentLockId > 0 &&
          currentLockId == lockRec.wallpaperId &&
          isStaticWallpaperActive(wallpaperManager, WallpaperManager.FLAG_LOCK)
      }
    } catch (_: Throwable) {
      false
    }
  }

  internal fun isNonMonotonicDetected(): Boolean = nonMonotonicWallpaperIds.get()

  private fun isStaticWallpaperActive(wallpaperManager: WallpaperManager, flag: Int): Boolean {
    return try {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        wallpaperManager.getWallpaperInfo(flag) == null
      } else if (flag == WallpaperManager.FLAG_SYSTEM) {
        wallpaperManager.wallpaperInfo == null
      } else {
        true
      }
    } catch (error: RuntimeException) {
      error.message?.contains("not mocked", ignoreCase = true) == true
    } catch (_: Throwable) {
      false
    }
  }

  fun clearAll(context: Context? = null) {
    diskGeneration.incrementAndGet()
    urlMemoryCache.evictAll()
    preparedStreamCache.evictAll()
    verifiedPassthroughCache.evictAll()
    IoBufferPool.clear()
    appliedByFlag.clear()
    nonMonotonicWallpaperIds.set(false)
    if (context != null) {
      val cacheDir = context.applicationContext.cacheDir
      synchronized(diskWriteLock) {
        File(cacheDir, DISK_CACHE_DIR_NAME).listFiles()?.forEach { it.delete() }
        File(cacheDir, PREPARED_DISK_CACHE_DIR_NAME).listFiles()?.forEach { it.delete() }
      }
    }
  }

  internal fun clearAllInDir(cacheDir: File) {
    diskGeneration.incrementAndGet()
    urlMemoryCache.evictAll()
    preparedStreamCache.evictAll()
    verifiedPassthroughCache.evictAll()
    IoBufferPool.clear()
    appliedByFlag.clear()
    nonMonotonicWallpaperIds.set(false)
    synchronized(diskWriteLock) {
      File(cacheDir, DISK_CACHE_DIR_NAME).listFiles()?.forEach { it.delete() }
      File(cacheDir, PREPARED_DISK_CACHE_DIR_NAME).listFiles()?.forEach { it.delete() }
    }
  }

  private fun isEntryFresh(entry: CachedUrlEntry, nowMs: Long, nowElapsed: Long): Boolean {
    if (entry.expiresAtEpochMs <= nowMs) return false
    if (entry.expiresAtEpochMs - nowMs > MAX_FRESHNESS_MILLIS) return false
    if (entry.expiresAtElapsedMs > 0L && nowElapsed > 0L && nowElapsed >= entry.expiresAtElapsedMs) {
      return false
    }
    return true
  }

  private fun hasConditionalValidators(entry: CachedUrlEntry): Boolean =
    !entry.etag.isNullOrBlank() || !entry.lastModified.isNullOrBlank()

  private fun safeElapsedRealtime(): Long {
    return try {
      SystemClock.elapsedRealtime()
    } catch (_: Throwable) {
      0L
    }
  }

  private fun fingerprintBytes(bytes: ByteArray): String {
    val digest = sha256Local.get() ?: MessageDigest.getInstance("SHA-256")
    digest.reset()
    return toHex(digest.digest(bytes))
  }

  internal fun readUrlHeaderFromDiskDir(cacheDir: File, url: String): UrlRevalidationMetadata? {
    val dir = File(cacheDir, DISK_CACHE_DIR_NAME)
    val file = File(dir, "${sha256Hex(url)}.bin")
    if (!file.isFile) return null
    val observedMod = file.lastModified()
    val observedLen = file.length()
    return try {
      DataInputStream(FileInputStream(file).buffered(2 * 1024)).use { input ->
        val magic = input.readInt()
        if (magic != URL_DISK_MAGIC) {
          deleteCacheFileSafely(file, observedMod, observedLen)
          return null
        }
        input.readLong() // expiresAtEpochMs
        val contentType = readBoundedUtf8(input) ?: return null
        val etag = readBoundedUtf8(input) ?: return null
        val lastModified = readBoundedUtf8(input) ?: return null
        val storedFp = readBoundedUtf8(input) ?: return null
        val cleanEtag = etag.takeIf { it.isNotEmpty() }
        val cleanLm = lastModified.takeIf { it.isNotEmpty() }
        if (cleanEtag == null && cleanLm == null) return null
        UrlRevalidationMetadata(
          etag = cleanEtag,
          lastModified = cleanLm,
          contentType = contentType.takeIf { it.isNotEmpty() },
          contentFingerprint = storedFp.takeIf { it.isNotEmpty() },
        )
      }
    } catch (_: IOException) {
      null
    }
  }

  internal fun readUrlFromDiskDir(
    cacheDir: File,
    url: String,
    nowMs: Long,
    allowStaleForRevalidation: Boolean = false,
  ): CachedUrlEntry? {
    val dir = File(cacheDir, DISK_CACHE_DIR_NAME)
    val keyHash = sha256Hex(url)
    val file = File(dir, "$keyHash.bin")
    if (!file.isFile) return null
    val observedMod = file.lastModified()
    val observedLen = file.length()
    val sidecar = readUrlExpirySidecar(dir, keyHash)
    return try {
      DataInputStream(FileInputStream(file).buffered(64 * 1024)).use { input ->
        val magic = input.readInt()
        if (magic != URL_DISK_MAGIC) {
          deleteCacheFileSafely(file, observedMod, observedLen)
          return null
        }
        val binExpiry = input.readLong()
        val contentType = readBoundedUtf8(input) ?: return deleteAndNullSafely(file, observedMod, observedLen)
        val etag = readBoundedUtf8(input) ?: return deleteAndNullSafely(file, observedMod, observedLen)
        val lastModified = readBoundedUtf8(input) ?: return deleteAndNullSafely(file, observedMod, observedLen)
        val storedFp = readBoundedUtf8(input) ?: return deleteAndNullSafely(file, observedMod, observedLen)
        val payloadLen = input.readInt()
        if (payloadLen <= 0 || payloadLen.toLong() > URL_DISK_CACHE_BYTES) {
          return deleteAndNullSafely(file, observedMod, observedLen)
        }
        val payload = ByteArray(payloadLen)
        input.readFully(payload)
        val expectedCrc = input.readLong()
        if (input.read() != -1) {
          return deleteAndNullSafely(file, observedMod, observedLen)
        }
        val actualCrc = crc32Of(payload)
        if (actualCrc != expectedCrc) {
          return deleteAndNullSafely(file, observedMod, observedLen)
        }
        val sidecarExpiry = if (sidecar != null) {
          if (sidecar.binPayloadCrc32 == actualCrc) {
            sidecar.expiresAtEpochMs
          } else {
            // Sidecar belongs to a different payload version; discard it safely.
            deleteCacheFileSafely(sidecar.file, sidecar.observedLastModified, sidecar.observedLength)
            0L
          }
        } else {
          0L
        }
        val rawExpiry = maxOf(binExpiry, sidecarExpiry)
        val cleanCt = contentType.takeIf { it.isNotEmpty() }
        val cleanEtag = etag.takeIf { it.isNotEmpty() }
        val cleanLm = lastModified.takeIf { it.isNotEmpty() }
        val hasValidators = cleanEtag != null || cleanLm != null
        val clampedExpiry = if (rawExpiry > nowMs) {
          rawExpiry.coerceAtMost(nowMs + MAX_FRESHNESS_MILLIS)
        } else {
          0L
        }
        if (clampedExpiry <= nowMs) {
          if (!hasValidators) {
            deleteCacheFileSafely(file, observedMod, observedLen)
            return null
          }
          if (!allowStaleForRevalidation) {
            return null
          }
        }
        touchLazily(file, nowMs)
        val fp = storedFp.takeIf { it.isNotEmpty() } ?: bytesFingerprint(payload)
        val elapsedNow = safeElapsedRealtime()
        val expiresAtElapsed = if (clampedExpiry > nowMs && elapsedNow > 0L) {
          elapsedNow + (clampedExpiry - nowMs)
        } else {
          0L
        }
        CachedUrlEntry(
          bytes = payload,
          contentType = cleanCt,
          expiresAtEpochMs = clampedExpiry,
          etag = cleanEtag,
          lastModified = cleanLm,
          contentFingerprint = fp,
          expiresAtElapsedMs = expiresAtElapsed,
        )
      }
    } catch (_: IOException) {
      null
    }
  }

  private fun readUrlExpirySidecar(dir: File, keyHash: String): UrlExpirySidecar? {
    val sidecar = File(dir, "$keyHash.exp")
    if (!sidecar.isFile) return null
    val observedMod = sidecar.lastModified()
    val observedLen = sidecar.length()
    return try {
      DataInputStream(FileInputStream(sidecar)).use { input ->
        if (input.readInt() != URL_EXPIRY_SIDECAR_MAGIC) {
          deleteCacheFileSafely(sidecar, observedMod, observedLen)
          return null
        }
        val expiry = input.readLong()
        val binPayloadCrc = input.readLong()
        val expectedCrc = input.readLong()
        if (input.read() != -1 || crc32OfTwoLongs(expiry, binPayloadCrc) != expectedCrc) {
          deleteCacheFileSafely(sidecar, observedMod, observedLen)
          return null
        }
        UrlExpirySidecar(
          expiresAtEpochMs = expiry,
          binPayloadCrc32 = binPayloadCrc,
          file = sidecar,
          observedLastModified = observedMod,
          observedLength = observedLen,
        )
      }
    } catch (_: IOException) {
      null
    }
  }

  internal fun writeUrlExpirySidecarSync(
    cacheDir: File,
    url: String,
    expiresAtEpochMs: Long,
    binPayloadCrc32: Long,
    expectedGeneration: Long = diskGeneration.get(),
  ) {
    writeUrlExpirySidecar(cacheDir, url, expiresAtEpochMs, binPayloadCrc32, expectedGeneration)
  }

  internal fun payloadCrc32ForTest(bytes: ByteArray): Long = crc32Of(bytes)

  private fun writeUrlExpirySidecar(
    cacheDir: File,
    url: String,
    expiresAtEpochMs: Long,
    binPayloadCrc32: Long,
    expectedGeneration: Long,
  ) {
    synchronized(diskWriteLock) {
      if (diskGeneration.get() != expectedGeneration) return
      val dir = File(cacheDir, DISK_CACHE_DIR_NAME)
      val keyHash = sha256Hex(url)
      val binTarget = File(dir, "$keyHash.bin")
      if (!binTarget.isFile) return
      val sidecarTarget = File(dir, "$keyHash.exp")
      val temp = File(dir, "$keyHash.${System.nanoTime()}.exp.tmp")
      try {
        DataOutputStream(FileOutputStream(temp)).use { out ->
          out.writeInt(URL_EXPIRY_SIDECAR_MAGIC)
          out.writeLong(expiresAtEpochMs)
          out.writeLong(binPayloadCrc32)
          out.writeLong(crc32OfTwoLongs(expiresAtEpochMs, binPayloadCrc32))
        }
        if (diskGeneration.get() != expectedGeneration) {
          temp.delete()
          return
        }
        if (!temp.renameTo(sidecarTarget)) {
          temp.delete()
        }
        Unit
      } catch (_: IOException) {
        temp.delete()
      }
    }
  }

  private fun readUrlFromDisk(
    context: Context,
    url: String,
    nowMs: Long,
    allowStaleForRevalidation: Boolean,
  ): CachedUrlEntry? = readUrlFromDiskDir(
    context.applicationContext.cacheDir,
    url,
    nowMs,
    allowStaleForRevalidation,
  )

  internal fun writeUrlToDiskSync(
    cacheDir: File,
    url: String,
    entry: CachedUrlEntry,
    expectedGeneration: Long = diskGeneration.get(),
  ) {
    writeUrlToDisk(cacheDir, url, entry, expectedGeneration)
  }

  private fun writeUrlToDisk(
    cacheDir: File,
    url: String,
    entry: CachedUrlEntry,
    expectedGeneration: Long,
  ) {
    synchronized(diskWriteLock) {
      if (diskGeneration.get() != expectedGeneration) return
      val dir = File(cacheDir, DISK_CACHE_DIR_NAME)
      if (!dir.exists() && !dir.mkdirs()) return
      val keyHash = sha256Hex(url)
      val target = File(dir, "$keyHash.bin")
      val sidecar = File(dir, "$keyHash.exp")
      val temp = File(dir, "$keyHash.${System.nanoTime()}.tmp")
      val ctBytes = boundedUtf8Bytes(entry.contentType)
      val etagBytes = boundedUtf8Bytes(entry.etag)
      val lmBytes = boundedUtf8Bytes(entry.lastModified)
      val fpBytes = boundedUtf8Bytes(entry.contentFingerprint)
      try {
        DataOutputStream(FileOutputStream(temp).buffered(64 * 1024)).use { out ->
          out.writeInt(URL_DISK_MAGIC)
          out.writeLong(entry.expiresAtEpochMs)
          writeBoundedUtf8(out, ctBytes)
          writeBoundedUtf8(out, etagBytes)
          writeBoundedUtf8(out, lmBytes)
          writeBoundedUtf8(out, fpBytes)
          out.writeInt(entry.bytes.size)
          out.write(entry.bytes)
          out.writeLong(crc32Of(entry.bytes))
        }
        if (diskGeneration.get() != expectedGeneration) {
          temp.delete()
          return
        }
        if (!temp.renameTo(target)) {
          temp.delete()
          return
        }
        sidecar.delete()
        trimDiskCacheLocked(dir, URL_DISK_CACHE_BYTES, URL_DISK_CACHE_TRIM_TARGET_BYTES)
      } catch (_: IOException) {
        temp.delete()
      }
    }
  }

  internal fun readPreparedStreamFromDiskDir(
    cacheDir: File,
    key: String,
    nowMs: Long = System.currentTimeMillis(),
  ): ByteArray? {
    val dir = File(cacheDir, PREPARED_DISK_CACHE_DIR_NAME)
    val file = File(dir, "${sha256Hex(key)}.bin")
    if (!file.isFile) return null
    val observedMod = file.lastModified()
    val observedLen = file.length()
    return try {
      DataInputStream(FileInputStream(file).buffered(64 * 1024)).use { input ->
        val magic = input.readInt()
        if (magic != PREPARED_DISK_MAGIC) {
          deleteCacheFileSafely(file, observedMod, observedLen)
          return null
        }
        val payloadLen = input.readInt()
        if (payloadLen <= 0 || payloadLen.toLong() > PREPARED_DISK_CACHE_BYTES) {
          deleteCacheFileSafely(file, observedMod, observedLen)
          return null
        }
        val payload = ByteArray(payloadLen)
        input.readFully(payload)
        val expectedCrc = input.readLong()
        if (input.read() != -1 || crc32Of(payload) != expectedCrc) {
          deleteCacheFileSafely(file, observedMod, observedLen)
          return null
        }
        touchLazily(file, nowMs)
        payload
      }
    } catch (_: IOException) {
      null
    }
  }

  private fun readPreparedStreamFromDisk(context: Context, key: String): ByteArray? =
    readPreparedStreamFromDiskDir(context.applicationContext.cacheDir, key)

  internal fun writePreparedStreamToDiskSync(
    cacheDir: File,
    key: String,
    bytes: ByteArray,
    expectedGeneration: Long = diskGeneration.get(),
  ) {
    writePreparedStreamToDisk(cacheDir, key, bytes, expectedGeneration)
  }

  private fun writePreparedStreamToDisk(
    cacheDir: File,
    key: String,
    bytes: ByteArray,
    expectedGeneration: Long,
  ) {
    synchronized(diskWriteLock) {
      if (diskGeneration.get() != expectedGeneration) return
      val dir = File(cacheDir, PREPARED_DISK_CACHE_DIR_NAME)
      if (!dir.exists() && !dir.mkdirs()) return
      val keyHash = sha256Hex(key)
      val target = File(dir, "$keyHash.bin")
      val temp = File(dir, "$keyHash.${System.nanoTime()}.tmp")
      try {
        DataOutputStream(FileOutputStream(temp).buffered(64 * 1024)).use { out ->
          out.writeInt(PREPARED_DISK_MAGIC)
          out.writeInt(bytes.size)
          out.write(bytes)
          out.writeLong(crc32Of(bytes))
        }
        if (diskGeneration.get() != expectedGeneration) {
          temp.delete()
          return
        }
        if (!temp.renameTo(target)) {
          temp.delete()
          return
        }
        trimDiskCacheLocked(dir, PREPARED_DISK_CACHE_BYTES, PREPARED_DISK_CACHE_TRIM_TARGET_BYTES)
      } catch (_: IOException) {
        temp.delete()
      }
    }
  }

  /**
   * Deletes [file] under [diskWriteLock] only if it still matches the size and last-modified
   * timestamp observed when the reader opened it, preventing a concurrent reader from deleting a
   * freshly renamed file written by [writeUrlToDisk] / [writePreparedStreamToDisk].
   */
  private fun deleteCacheFileSafely(file: File, observedLastModified: Long, observedLength: Long) {
    synchronized(diskWriteLock) {
      if (file.isFile && file.lastModified() == observedLastModified && file.length() == observedLength) {
        file.delete()
        if (file.name.endsWith(".bin")) {
          File(file.parentFile, file.name.removeSuffix(".bin") + ".exp").delete()
        }
      }
    }
  }

  private fun deleteAndNullSafely(
    file: File,
    observedLastModified: Long,
    observedLength: Long,
  ): CachedUrlEntry? {
    deleteCacheFileSafely(file, observedLastModified, observedLength)
    return null
  }

  private fun touchLazily(file: File, nowMs: Long) {
    val lastMod = file.lastModified()
    if (lastMod <= 0L || nowMs - lastMod > LAZY_TOUCH_INTERVAL_MS) {
      file.setLastModified(nowMs)
    }
  }

  private fun boundedUtf8Bytes(value: String?): ByteArray {
    if (value.isNullOrEmpty()) return ByteArray(0)
    val bytes = value.toByteArray(Charsets.UTF_8)
    return if (bytes.size <= MAX_HEADER_FIELD_BYTES) bytes else ByteArray(0)
  }

  private fun writeBoundedUtf8(out: DataOutputStream, bytes: ByteArray) {
    out.writeShort(bytes.size)
    if (bytes.isNotEmpty()) {
      out.write(bytes)
    }
  }

  private fun readBoundedUtf8(input: DataInputStream): String? {
    val len = input.readUnsignedShort()
    if (len > MAX_HEADER_FIELD_BYTES) return null
    if (len == 0) return ""
    val bytes = ByteArray(len)
    input.readFully(bytes)
    return String(bytes, Charsets.UTF_8)
  }

  private fun crc32Of(bytes: ByteArray): Long {
    val crc = CRC32()
    crc.update(bytes)
    return crc.value
  }

  private fun crc32OfTwoLongs(first: Long, second: Long): Long {
    val crc = CRC32()
    val buf = ByteArray(16)
    for (i in 0 until 8) {
      buf[i] = ((first ushr ((7 - i) * 8)) and 0xFFL).toByte()
      buf[8 + i] = ((second ushr ((7 - i) * 8)) and 0xFFL).toByte()
    }
    crc.update(buf)
    return crc.value
  }

  private fun trimDiskCacheLocked(dir: File, maxBytes: Long, trimTargetBytes: Long) {
    val nowMs = System.currentTimeMillis()
    val allFiles = dir.listFiles() ?: return
    val binFiles = ArrayList<File>(allFiles.size)
    var totalBytes = 0L
    for (file in allFiles) {
      if (!file.isFile) continue
      val name = file.name
      if (name.endsWith(".tmp")) {
        val lastMod = file.lastModified()
        if (lastMod > 0L && nowMs - lastMod > ORPHAN_TMP_MAX_AGE_MS) {
          file.delete()
        }
      } else if (name.endsWith(".bin")) {
        binFiles.add(file)
        totalBytes += file.length()
      }
    }
    if (totalBytes <= maxBytes) return

    binFiles.sortBy { it.lastModified() }
    for (file in binFiles) {
      if (totalBytes <= trimTargetBytes) break
      val size = file.length()
      if (file.delete()) {
        File(dir, file.name.removeSuffix(".bin") + ".exp").delete()
        totalBytes -= size
      }
    }
  }

  private fun sha256Hex(value: String): String {
    val digest = sha256Local.get() ?: MessageDigest.getInstance("SHA-256")
    digest.reset()
    return toHex(digest.digest(value.toByteArray(Charsets.UTF_8)))
  }

  private fun toHex(bytes: ByteArray): String {
    val chars = CharArray(bytes.size * 2)
    for (i in bytes.indices) {
      val v = bytes[i].toInt() and 0xFF
      chars[i * 2] = HEX_DIGITS[v ushr 4]
      chars[i * 2 + 1] = HEX_DIGITS[v and 0x0F]
    }
    return String(chars)
  }

  private val HEX_DIGITS = "0123456789abcdef".toCharArray()

  private class ByteLruCache<V : Any>(
    private val maxBytes: Int,
    private val sizeOfValue: (V) -> Int,
  ) {
    private val map = LinkedHashMap<String, V>(16, 0.75f, true)
    private var currentBytes = 0

    @Synchronized
    fun get(key: String): V? = map[key]

    @Synchronized
    fun put(key: String, value: V) {
      val entrySize = sizeOfValue(value)
      if (entrySize > maxBytes) return
      val previous = map.put(key, value)
      if (previous != null) {
        currentBytes -= sizeOfValue(previous)
      }
      currentBytes += entrySize
      trimToMaxBytesLocked(maxBytes)
    }

    @Synchronized
    fun remove(key: String) {
      val removed = map.remove(key) ?: return
      currentBytes -= sizeOfValue(removed)
    }

    @Synchronized
    fun evictAll() {
      map.clear()
      currentBytes = 0
    }

    @Synchronized
    fun trimToMaxBytes(targetBytes: Int) {
      trimToMaxBytesLocked(targetBytes.coerceAtLeast(0))
    }

    private fun trimToMaxBytesLocked(targetBytes: Int) {
      val iterator = map.entries.iterator()
      while (currentBytes > targetBytes && iterator.hasNext()) {
        val oldest = iterator.next()
        currentBytes -= sizeOfValue(oldest.value)
        iterator.remove()
      }
    }
  }
}
