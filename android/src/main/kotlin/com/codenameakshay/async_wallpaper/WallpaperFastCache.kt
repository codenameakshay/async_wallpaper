package com.codenameakshay.async_wallpaper

import android.app.WallpaperManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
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
 * 1. Bounded RAM (8 MiB) + disk (32 MiB) cache for verified, decoded HTTPS 200 image payloads whose
 *    response explicitly declares HTTP freshness (`Cache-Control: max-age=<N>` or future `Expires`).
 * 2. Bounded RAM (8 MiB) cache for display-sized, EXIF-normalized streams keyed by content digest.
 * 3. Authoritative [WallpaperManager.getWallpaperId] tracking for idempotent re-apply short-circuits.
 *
 * Automatically registers a [ComponentCallbacks2] listener to evict RAM caches under memory pressure
 * or when the app UI moves to the background.
 */
internal object WallpaperFastCache {
  data class CachedUrlEntry(
    val bytes: ByteArray,
    val contentType: String?,
    val expiresAtEpochMs: Long,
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

  private const val URL_MEMORY_CACHE_BYTES = 8 * 1024 * 1024
  private const val URL_DISK_CACHE_BYTES = 32L * 1024L * 1024L
  private const val URL_DISK_CACHE_TRIM_TARGET_BYTES = 24L * 1024L * 1024L
  private const val MAX_RAM_ENTRY_BYTES = 6 * 1024 * 1024
  private const val PREPARED_STREAM_CACHE_BYTES = 8 * 1024 * 1024
  private const val DISK_CACHE_DIR_NAME = "aw_url_cache"
  private const val DISK_MAGIC = 0x41575532 // "AWU2" (includes expiresAtEpochMs)
  private const val MAX_CONTENT_TYPE_BYTES = 256
  private const val MAX_FRESHNESS_SECONDS = 30L * 24L * 60L * 60L // Cap cache entries at 30 days

  private val urlMemoryCache = ByteLruCache<CachedUrlEntry>(URL_MEMORY_CACHE_BYTES) {
    it.bytes.size.coerceAtLeast(1)
  }

  private val preparedStreamCache = ByteLruCache<ByteArray>(PREPARED_STREAM_CACHE_BYTES) {
    it.size.coerceAtLeast(1)
  }

  private val appliedByFlag = ConcurrentHashMap<Int, AppliedRecord>()

  private val trimCallbackRegistered = AtomicBoolean(false)

  private val diskWriteLock = Any()

  private val diskWriterExecutor = Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "async-wallpaper-cache-io").apply {
      isDaemon = true
    }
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
   *
   * Responses without explicit freshness (`max-age > 0` or a future `Expires` date), or carrying
   * `no-store` / `no-cache`, return `0L` so dynamic/random endpoints (such as "image of the day" or
   * picsum) are never served stale.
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
        val maxAllowed = nowMs + MAX_FRESHNESS_SECONDS * 1_000L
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
            when {
              level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN -> evictMemoryCaches()
              level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW -> evictMemoryCaches()
              level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE -> trimMemoryCachesToHalf()
            }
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

  fun evictMemoryCaches() {
    urlMemoryCache.evictAll()
    preparedStreamCache.evictAll()
  }

  private fun trimMemoryCachesToHalf() {
    urlMemoryCache.trimToMaxBytes(URL_MEMORY_CACHE_BYTES / 2)
    preparedStreamCache.trimToMaxBytes(PREPARED_STREAM_CACHE_BYTES / 2)
  }

  fun getUrl(url: String, nowMs: Long = System.currentTimeMillis()): CachedUrlEntry? =
    getUrl(context = null, url = url, nowMs = nowMs)

  fun getUrl(
    context: Context?,
    url: String,
    nowMs: Long = System.currentTimeMillis(),
  ): CachedUrlEntry? {
    urlMemoryCache.get(url)?.let { entry ->
      if (nowMs < entry.expiresAtEpochMs) {
        return entry
      }
      urlMemoryCache.remove(url)
    }
    if (context == null) return null

    val diskEntry = readUrlFromDisk(context, url, nowMs) ?: return null
    if (diskEntry.bytes.size <= MAX_RAM_ENTRY_BYTES) {
      registerMemoryTrimCallback(context)
      urlMemoryCache.put(url, diskEntry)
    }
    return diskEntry
  }

  fun putUrl(
    context: Context?,
    url: String,
    bytes: ByteArray,
    contentType: String?,
    expiresAtEpochMs: Long,
    nowMs: Long = System.currentTimeMillis(),
  ) {
    if (bytes.isEmpty() || expiresAtEpochMs <= nowMs) return
    registerMemoryTrimCallback(context)
    val entry = CachedUrlEntry(
      bytes = bytes,
      contentType = contentType,
      expiresAtEpochMs = expiresAtEpochMs,
    )
    if (bytes.size <= MAX_RAM_ENTRY_BYTES) {
      urlMemoryCache.put(url, entry)
    }
    if (context != null && bytes.size.toLong() <= URL_DISK_CACHE_BYTES) {
      val cacheDir = context.applicationContext.cacheDir
      diskWriterExecutor.execute {
        writeUrlToDisk(cacheDir, url, bytes, contentType, expiresAtEpochMs)
      }
    }
  }

  fun getPreparedStream(key: String): ByteArray? = preparedStreamCache.get(key)

  fun putPreparedStream(key: String, encodedBytes: ByteArray, context: Context? = null) {
    if (encodedBytes.isEmpty() || encodedBytes.size > MAX_RAM_ENTRY_BYTES) return
    registerMemoryTrimCallback(context)
    preparedStreamCache.put(key, encodedBytes)
  }

  /**
   * Computes a content-based fingerprint for local files and in-memory byte arrays.
   *
   * URLs intentionally return `null` here: a URL string is never a stable content key unless its
   * response has a fresh, unexpired cache entry (in which case callers compute [bytesFingerprint]
   * over the cached bytes).
   */
  fun sourceFingerprint(source: WallpaperSourceData): String? {
    return when (source.kind) {
      WallpaperSourceKindData.FILE_PATH -> {
        val path = source.filePath?.takeIf { it.isNotBlank() } ?: return null
        val file = File(path)
        if (!file.isFile || !file.canRead()) return null
        val length = file.length()
        if (length <= 0L) return null
        "file:${file.absolutePath}:$length:${file.lastModified()}"
      }
      WallpaperSourceKindData.BYTES -> {
        val bytes = source.bytes?.takeIf { it.isNotEmpty() } ?: return null
        bytesFingerprint(bytes)
      }
      WallpaperSourceKindData.URL, WallpaperSourceKindData.CONTENT_URI, null -> null
    }
  }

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
    val recorded = appliedByFlag[flag] ?: return false
    if (recorded.wallpaperId <= 0 || recorded.cacheKey != cacheKey) {
      return false
    }
    return try {
      val currentId = wallpaperManager.getWallpaperId(flag)
      if (recorded.mirrorsSystemWallpaper && flag == WallpaperManager.FLAG_LOCK) {
        if (currentId > 0) {
          // Lock screen now has its own independent wallpaper ID; no longer mirrored.
          false
        } else {
          val currentHomeId = wallpaperManager.getWallpaperId(WallpaperManager.FLAG_SYSTEM)
          currentHomeId > 0 && currentHomeId == recorded.wallpaperId
        }
      } else {
        currentId > 0 && currentId == recorded.wallpaperId
      }
    } catch (_: Throwable) {
      false
    }
  }

  fun clearAll(context: Context? = null) {
    urlMemoryCache.evictAll()
    preparedStreamCache.evictAll()
    appliedByFlag.clear()
    if (context != null) {
      val dir = File(context.applicationContext.cacheDir, DISK_CACHE_DIR_NAME)
      synchronized(diskWriteLock) {
        dir.listFiles()?.forEach { it.delete() }
      }
    }
  }

  private fun fingerprintBytes(bytes: ByteArray): String {
    val digest = MessageDigest.getInstance("SHA-256")
    digest.update(bytes)
    return toHex(digest.digest())
  }

  private fun readUrlFromDisk(context: Context, url: String, nowMs: Long): CachedUrlEntry? {
    val dir = File(context.applicationContext.cacheDir, DISK_CACHE_DIR_NAME)
    val file = File(dir, "${sha256Hex(url)}.bin")
    if (!file.isFile) return null
    return try {
      DataInputStream(FileInputStream(file).buffered(64 * 1024)).use { input ->
        val magic = input.readInt()
        if (magic != DISK_MAGIC) {
          file.delete()
          return null
        }
        val expiresAtEpochMs = input.readLong()
        if (expiresAtEpochMs <= nowMs) {
          file.delete()
          return null
        }
        val contentTypeLen = input.readUnsignedShort()
        if (contentTypeLen > MAX_CONTENT_TYPE_BYTES) {
          file.delete()
          return null
        }
        val contentType = if (contentTypeLen == 0) {
          null
        } else {
          val ctBytes = ByteArray(contentTypeLen)
          input.readFully(ctBytes)
          String(ctBytes, Charsets.UTF_8)
        }
        val payloadLen = input.readInt()
        if (payloadLen <= 0 || payloadLen.toLong() > URL_DISK_CACHE_BYTES) {
          file.delete()
          return null
        }
        val payload = ByteArray(payloadLen)
        input.readFully(payload)
        file.setLastModified(nowMs)
        CachedUrlEntry(
          bytes = payload,
          contentType = contentType,
          expiresAtEpochMs = expiresAtEpochMs,
        )
      }
    } catch (_: IOException) {
      file.delete()
      null
    }
  }

  private fun writeUrlToDisk(
    cacheDir: File,
    url: String,
    bytes: ByteArray,
    contentType: String?,
    expiresAtEpochMs: Long,
  ) {
    synchronized(diskWriteLock) {
      val dir = File(cacheDir, DISK_CACHE_DIR_NAME)
      if (!dir.exists() && !dir.mkdirs()) return
      val keyHash = sha256Hex(url)
      val target = File(dir, "$keyHash.bin")
      val temp = File(dir, "$keyHash.tmp")
      val ctBytes = contentType
        ?.takeIf { it.isNotEmpty() }
        ?.toByteArray(Charsets.UTF_8)
        ?.takeIf { it.size <= MAX_CONTENT_TYPE_BYTES }
        ?: ByteArray(0)
      try {
        DataOutputStream(FileOutputStream(temp).buffered(64 * 1024)).use { out ->
          out.writeInt(DISK_MAGIC)
          out.writeLong(expiresAtEpochMs)
          out.writeShort(ctBytes.size)
          if (ctBytes.isNotEmpty()) {
            out.write(ctBytes)
          }
          out.writeInt(bytes.size)
          out.write(bytes)
        }
        if (target.exists()) {
          target.delete()
        }
        if (!temp.renameTo(target)) {
          temp.delete()
          return
        }
        trimDiskCacheLocked(dir)
      } catch (_: IOException) {
        temp.delete()
      }
    }
  }

  private fun trimDiskCacheLocked(dir: File) {
    val files = dir.listFiles { file -> file.isFile && file.name.endsWith(".bin") } ?: return
    var totalBytes = 0L
    for (file in files) {
      totalBytes += file.length()
    }
    if (totalBytes <= URL_DISK_CACHE_BYTES) return

    files.sortBy { it.lastModified() }
    for (file in files) {
      if (totalBytes <= URL_DISK_CACHE_TRIM_TARGET_BYTES) break
      val size = file.length()
      if (file.delete()) {
        totalBytes -= size
      }
    }
  }

  private fun sha256Hex(value: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8))
    return toHex(digest)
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
