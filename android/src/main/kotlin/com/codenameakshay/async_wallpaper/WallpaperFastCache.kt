package com.codenameakshay.async_wallpaper

import android.app.WallpaperManager
import android.content.Context
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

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
 * 1. Bounded RAM (16 MiB) + disk (48 MiB) cache for verified HTTPS 200 image payloads.
 * 2. Bounded RAM (16 MiB) cache for display-sized, EXIF-normalized, opaque JPEG Q95 streams.
 * 3. Authoritative [WallpaperManager.getWallpaperId] tracking for idempotent re-apply short-circuits.
 */
internal object WallpaperFastCache {
  data class CachedUrlEntry(
    val bytes: ByteArray,
    val contentType: String?,
  )

  private data class AppliedRecord(
    val wallpaperId: Int,
    val cacheKey: String,
  )

  private const val URL_MEMORY_CACHE_BYTES = 16 * 1024 * 1024
  private const val URL_DISK_CACHE_BYTES = 48L * 1024L * 1024L
  private const val URL_DISK_CACHE_TRIM_TARGET_BYTES = 36L * 1024L * 1024L
  private const val MAX_RAM_ENTRY_BYTES = 12 * 1024 * 1024
  private const val PREPARED_STREAM_CACHE_BYTES = 16 * 1024 * 1024
  private const val FULL_HASH_THRESHOLD_BYTES = 256 * 1024
  private const val SAMPLE_END_BYTES = 8 * 1024
  private const val SAMPLE_SLICE_BYTES = 4 * 1024
  private const val DISK_CACHE_DIR_NAME = "aw_url_cache"
  private const val DISK_MAGIC = 0x41575543 // "AWUC"
  private const val MAX_CONTENT_TYPE_BYTES = 256

  private val urlMemoryCache = ByteLruCache<CachedUrlEntry>(URL_MEMORY_CACHE_BYTES) {
    it.bytes.size.coerceAtLeast(1)
  }

  private val preparedStreamCache = ByteLruCache<ByteArray>(PREPARED_STREAM_CACHE_BYTES) {
    it.size.coerceAtLeast(1)
  }

  private val appliedByFlag = ConcurrentHashMap<Int, AppliedRecord>()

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

  fun getUrl(url: String): CachedUrlEntry? = getUrl(context = null, url = url)

  fun getUrl(context: Context?, url: String): CachedUrlEntry? {
    urlMemoryCache.get(url)?.let { return it }
    if (context == null) return null

    val diskEntry = readUrlFromDisk(context, url) ?: return null
    if (diskEntry.bytes.size <= MAX_RAM_ENTRY_BYTES) {
      urlMemoryCache.put(url, diskEntry)
    }
    return diskEntry
  }

  fun putUrl(
    context: Context?,
    url: String,
    bytes: ByteArray,
    contentType: String?,
    cacheControl: String? = null,
  ) {
    if (bytes.isEmpty() || isNoStore(cacheControl)) return
    val entry = CachedUrlEntry(bytes = bytes, contentType = contentType)
    if (bytes.size <= MAX_RAM_ENTRY_BYTES) {
      urlMemoryCache.put(url, entry)
    }
    if (context != null && bytes.size.toLong() <= URL_DISK_CACHE_BYTES) {
      val cacheDir = context.applicationContext.cacheDir
      diskWriterExecutor.execute {
        writeUrlToDisk(cacheDir, url, bytes, contentType)
      }
    }
  }

  fun getPreparedStream(key: String): ByteArray? = preparedStreamCache.get(key)

  fun putPreparedStream(key: String, jpegBytes: ByteArray) {
    if (jpegBytes.isEmpty() || jpegBytes.size > MAX_RAM_ENTRY_BYTES) return
    preparedStreamCache.put(key, jpegBytes)
  }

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
      WallpaperSourceKindData.URL -> {
        val url = source.url?.takeIf { it.isNotBlank() } ?: return null
        "url:$url"
      }
      WallpaperSourceKindData.BYTES -> {
        val bytes = source.bytes?.takeIf { it.isNotEmpty() } ?: return null
        "bytes:${bytes.size}:${fingerprintBytes(bytes)}"
      }
      WallpaperSourceKindData.CONTENT_URI, null -> null
    }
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
      currentId > 0 && currentId == recorded.wallpaperId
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
    val len = bytes.size
    digest.update(
      byteArrayOf(
        (len ushr 24).toByte(),
        (len ushr 16).toByte(),
        (len ushr 8).toByte(),
        len.toByte(),
      ),
    )
    if (len <= FULL_HASH_THRESHOLD_BYTES) {
      digest.update(bytes, 0, len)
    } else {
      // First 8 KiB, middle 8 KiB, last 8 KiB, plus 4 evenly spaced 4 KiB interior slices.
      digest.update(bytes, 0, SAMPLE_END_BYTES)
      val midStart = (len / 2 - SAMPLE_END_BYTES / 2).coerceIn(0, len - SAMPLE_END_BYTES)
      digest.update(bytes, midStart, SAMPLE_END_BYTES)
      digest.update(bytes, len - SAMPLE_END_BYTES, SAMPLE_END_BYTES)
      val interiorSpan = (len - 2 * SAMPLE_END_BYTES - SAMPLE_SLICE_BYTES).coerceAtLeast(1)
      for (i in 1..4) {
        val offset = SAMPLE_END_BYTES + ((interiorSpan.toLong() * i) / 5L).toInt()
        val count = minOf(SAMPLE_SLICE_BYTES, len - offset)
        if (count > 0) {
          digest.update(bytes, offset, count)
        }
      }
    }
    return toHex(digest.digest())
  }

  private fun readUrlFromDisk(context: Context, url: String): CachedUrlEntry? {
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
        file.setLastModified(System.currentTimeMillis())
        CachedUrlEntry(bytes = payload, contentType = contentType)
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
      trimToSize()
    }

    @Synchronized
    fun evictAll() {
      map.clear()
      currentBytes = 0
    }

    private fun trimToSize() {
      val iterator = map.entries.iterator()
      while (currentBytes > maxBytes && iterator.hasNext()) {
        val oldest = iterator.next()
        currentBytes -= sizeOfValue(oldest.value)
        iterator.remove()
      }
    }
  }
}
