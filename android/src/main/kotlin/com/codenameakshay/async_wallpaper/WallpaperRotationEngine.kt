package com.codenameakshay.async_wallpaper

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.util.Log
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.net.URI
import java.security.MessageDigest
import java.util.Collections
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.withLock

/** Why a rotation start did or did not take effect, so callers can roll back only when needed. */
internal enum class RotationStartResult {
  /** Rotation is configured and the first wallpaper was applied. */
  STARTED,

  /** The request was rejected before anything was persisted; any existing rotation is untouched. */
  REJECTED,

  /** The new configuration was persisted but the first wallpaper could not be applied. */
  FAILED_AFTER_SAVE,
}

/** A fully-written immutable playlist directory and the paths that will be persisted for it. */
internal data class PreparedRotationGeneration(val directory: File, val paths: List<String>)

/** Tracks active staging and in-flight generation directories so concurrent cleanup never deletes them. */
internal object RotationStagingLeases {
  private val lock = Any()
  private val leases = HashMap<File, Int>()

  fun acquire(directory: File) {
    val key = canonicalOrAbsolute(directory)
    synchronized(lock) {
      leases[key] = (leases[key] ?: 0) + 1
    }
  }

  fun release(directory: File) {
    val key = canonicalOrAbsolute(directory)
    synchronized(lock) {
      val count = leases[key] ?: return
      if (count <= 1) {
        leases.remove(key)
      } else {
        leases[key] = count - 1
      }
    }
  }

  fun isProtected(directory: File): Boolean {
    val key = canonicalOrAbsolute(directory)
    synchronized(lock) {
      return leases.containsKey(key)
    }
  }

  private fun canonicalOrAbsolute(directory: File): File =
    runCatching { directory.canonicalFile }.getOrElse { directory.absoluteFile }
}

/** Lightweight file-to-wallpaper applier shared by rotation and daily schedule without allocating a source loader. */
internal object WallpaperFileApplier {
  private const val TAG = "WallpaperFileApplier"
  private const val STREAM_BUFFER_BYTES = 64 * 1024
  internal const val TARGET_HOME = 0
  internal const val TARGET_LOCK = 1
  internal const val TARGET_BOTH = 2

  fun applyPath(context: Context, path: String, target: Int): Boolean {
    return runCatching {
      val appContext = context.applicationContext
      val wallpaperManager = WallpaperManager.getInstance(appContext)
      val flag = targetToFlag(target)
      wallpaperMutationLock.withLock {
        BufferedInputStream(FileInputStream(path), STREAM_BUFFER_BYTES).use { input ->
          wallpaperManager.setStream(input, null, true, flag)
        }
        invalidateFastCache(flag)
      }
      true
    }.getOrElse {
      Log.e(TAG, "Failed to apply cached wallpaper: $path", it)
      false
    }
  }

  fun targetToFlag(target: Int): Int {
    return when (target) {
      TARGET_HOME -> WallpaperManager.FLAG_SYSTEM
      TARGET_LOCK -> WallpaperManager.FLAG_LOCK
      else -> WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK
    }
  }

  fun targetToStored(target: WallpaperTargetData?): Int {
    return when (target) {
      WallpaperTargetData.HOME -> TARGET_HOME
      WallpaperTargetData.LOCK -> TARGET_LOCK
      WallpaperTargetData.BOTH, null -> TARGET_BOTH
    }
  }

  private fun invalidateFastCache(flag: Int) {
    if (flag and WallpaperManager.FLAG_SYSTEM != 0) {
      WallpaperFastCache.invalidateApplied(WallpaperManager.FLAG_SYSTEM)
    }
    if (flag and WallpaperManager.FLAG_LOCK != 0) {
      WallpaperFastCache.invalidateApplied(WallpaperManager.FLAG_LOCK)
    }
  }
}

/** Writes each replacement into a new directory without mutating the currently referenced cache. */
internal fun prepareRotationGeneration(
  cacheRoot: File,
  generationId: String = UUID.randomUUID().toString(),
  fill: (File) -> List<String>,
): PreparedRotationGeneration? {
  if (!cacheRoot.exists() && !cacheRoot.mkdirs()) {
    return null
  }
  val generation = File(cacheRoot, "generation-$generationId")
  if (generation.exists()) {
    return null
  }
  val staging = File(cacheRoot, ".staging-$generationId")
  RotationStagingLeases.acquire(staging)
  try {
    if (!staging.mkdirs()) {
      return null
    }
    val names = fill(staging)
    if (names.isEmpty()) {
      staging.deleteRecursively()
      return null
    }
    if (!staging.renameTo(generation)) {
      staging.deleteRecursively()
      return null
    }
    return PreparedRotationGeneration(generation, names.map { File(generation, it).absolutePath })
  } finally {
    RotationStagingLeases.release(staging)
  }
}

/** Remove only unreferenced generation directories after the preference pointer has committed. */
internal fun cleanupUnusedRotationGenerations(cacheRoot: File, current: File) {
  try {
    val currentPath = current.canonicalFile
    cacheRoot.listFiles().orEmpty().forEach { candidate ->
      try {
        if (RotationStagingLeases.isProtected(candidate)) {
          return@forEach
        }
        if (candidate.name.startsWith(GENERATION_PREFIX) && candidate.canonicalFile != currentPath) {
          candidate.deleteRecursively()
        } else if (candidate.name.startsWith(STAGING_PREFIX)) {
          candidate.deleteRecursively()
        }
      } catch (_: IOException) {
        // Cache cleanup is best-effort; the committed config already points at a complete folder.
      } catch (_: SecurityException) {
        // Cache cleanup must not turn a successful preference commit into a failed start.
      }
    }
  } catch (_: IOException) {
    // Cache cleanup is best-effort; the committed config already points at a complete folder.
  } catch (_: SecurityException) {
    // Cache cleanup must not turn a successful preference commit into a failed start.
  }
}

private const val GENERATION_PREFIX = "generation-"
private const val STAGING_PREFIX = ".staging-"

/** Persist the playlist pointer before pruning any old or abandoned generation. */
internal fun commitRotationGeneration(
  cacheRoot: File,
  prepared: PreparedRotationGeneration,
  persistConfig: (List<String>) -> Boolean,
): Boolean {
  if (!persistConfig(prepared.paths)) {
    return false
  }
  cleanupUnusedRotationGenerations(cacheRoot, prepared.directory)
  return true
}

internal fun requireSuccessfulBitmapCompression(compressed: Boolean) {
  if (!compressed) {
    throw IOException("Unable to compress the cached rotation wallpaper.")
  }
}

internal class WallpaperRotationEngine(
  context: Context,
  private val store: WallpaperRotationStore,
  sourceLoader: WallpaperSourceLoader? = null,
) {
  private val appContext = context.applicationContext
  private val sourceLoader: WallpaperSourceLoader by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    sourceLoader ?: WallpaperSourceLoader(appContext)
  }

  /**
   * Replaces the cached playlist and starts rotation.
   *
   * Prepares the immutable generation directory outside the coordinator lock (protected by
   * [RotationStagingLeases]) so network/decode work does not block background workers or receivers,
   * then acquires the coordinator lock for the atomic pointer swap and initial wallpaper apply.
   */
  fun startRotation(config: WallpaperRotationConfigData): RotationStartResult {
    val intervalMinutes = config.intervalMinutes?.toInt() ?: return RotationStartResult.REJECTED
    if (intervalMinutes < MIN_INTERVAL_MINUTES) {
      WallpaperRotationCoordinator.withLock {
        store.setLastError("Rotation interval must be at least 15 minutes.")
      }
      return RotationStartResult.REJECTED
    }

    val sources = config.sources.orEmpty()
    val prepared = prepareLocalFiles(sources)
    if (prepared == null) {
      WallpaperRotationCoordinator.withLock {
        store.setLastError("No valid wallpapers available for rotation.")
      }
      return RotationStartResult.REJECTED
    }

    RotationStagingLeases.acquire(prepared.directory)
    try {
      return WallpaperRotationCoordinator.withLock {
        val storedConfig = StoredWallpaperRotationConfig(
          localSources = prepared.paths,
          requestedSourceCount = sources.size,
          target = targetToStored(config.target),
          intervalMinutes = intervalMinutes,
          enableIntervalTrigger = config.enableIntervalTrigger == true,
          enableChargingTrigger = config.enableChargingTrigger == true,
          enableTimeOfDayTrigger = config.enableTimeOfDayTrigger == true,
          activeHoursStart = config.activeHoursStart?.toInt() ?: WallpaperRotationStore.DEFAULT_ACTIVE_HOURS_START,
          activeHoursEnd = config.activeHoursEnd?.toInt() ?: WallpaperRotationStore.DEFAULT_ACTIVE_HOURS_END,
          orderType = orderTypeToStored(config.orderType),
        )
        val saved = commitRotationGeneration(getRotationCacheDirectory(), prepared) { paths ->
          store.saveConfig(storedConfig.copy(localSources = paths))
        }
        if (!saved) {
          store.setLastError("Unable to save rotation configuration.")
          return@withLock RotationStartResult.REJECTED
        }

        val firstApplySuccess = applyNextWallpaper()
        if (!firstApplySuccess) {
          store.setLastError("Unable to apply initial wallpaper from playlist.")
        }
        if (firstApplySuccess) {
          RotationStartResult.STARTED
        } else {
          RotationStartResult.FAILED_AFTER_SAVE
        }
      }
    } finally {
      RotationStagingLeases.release(prepared.directory)
    }
  }

  fun applyNextWallpaper(): Boolean = applyNextWallpaper(updateIntervalNextRun = false)

  internal fun applyNextWallpaper(updateIntervalNextRun: Boolean): Boolean {
    return WallpaperRotationCoordinator.withLock {
      val config = store.getConfig()
      if (config == null || config.localSources.isEmpty()) {
        store.setLastError("Rotation is not configured.")
        return@withLock false
      }

      val sourceCount = config.localSources.size
      val basePosition = positiveModulo(store.getCurrentIndex(), sourceCount)
      val shuffleOrder = if (config.orderType == WallpaperRotationStore.ORDER_TYPE_SHUFFLE) {
        resolveShuffleOrder(sourceCount)
      } else {
        null
      }

      for (offset in 0 until sourceCount) {
        val position = (basePosition + offset) % sourceCount
        val sourceIndex = shuffleOrder?.get(position) ?: position
        val path = config.localSources[sourceIndex]
        if (applyPathToWallpaper(path, config.target)) {
          val nextPosition = (position + 1) % sourceCount
          val nextShuffleOrder = if (
            config.orderType == WallpaperRotationStore.ORDER_TYPE_SHUFFLE && nextPosition == 0
          ) {
            generateShuffleOrder(sourceCount)
          } else {
            null
          }
          val nextRunEpochMs = if (updateIntervalNextRun && config.enableIntervalTrigger) {
            System.currentTimeMillis() + config.intervalMinutes.toLong() * 60_000L
          } else {
            null
          }
          store.recordApplied(nextPosition, nextShuffleOrder, nextRunEpochMs)
          return@withLock true
        }
      }

      val nextRunEpochMs = if (updateIntervalNextRun && config.enableIntervalTrigger) {
        System.currentTimeMillis() + config.intervalMinutes.toLong() * 60_000L
      } else {
        null
      }
      store.recordApplyFailure("Failed to apply wallpaper from cached playlist.", nextRunEpochMs)
      false
    }
  }

  fun clearRotationCache() {
    WallpaperRotationCoordinator.withLock {
      getRotationCacheDirectory().deleteRecursively()
    }
  }

  private fun resolveShuffleOrder(sourceCount: Int): List<Int> {
    val savedOrder = store.getShuffleOrder()
    if (savedOrder.isPermutationOf(sourceCount)) {
      return savedOrder
    }
    val newOrder = generateShuffleOrder(sourceCount)
    // Keep the regenerated order and the cursor consistent in a single write.
    store.setCurrentIndexAndShuffleOrder(store.getCurrentIndex(), newOrder)
    return newOrder
  }

  /** A stored order is only usable when it names every playlist position exactly once. */
  private fun List<Int>.isPermutationOf(size: Int): Boolean {
    if (this.size != size) {
      return false
    }
    val seen = BooleanArray(size)
    for (i in 0 until size) {
      val index = this[i]
      if (index !in 0 until size || seen[index]) {
        return false
      }
      seen[index] = true
    }
    return true
  }

  private fun generateShuffleOrder(sourceCount: Int): List<Int> {
    val list = MutableList(sourceCount) { it }
    Collections.shuffle(list)
    return list
  }

  private fun prepareLocalFiles(sources: List<RotationSourceData?>): PreparedRotationGeneration? =
    prepareRotationGeneration(getRotationCacheDirectory()) { stagingDir ->
      cacheSourcesBatch(
        sources = sources,
        stagingDir = stagingDir,
        fileNameForIndex = { index -> "wallpaper_$index.jpg" },
        failFast = false,
      )
    }

  /**
   * Caches a batch of rotation or daily-schedule sources into [stagingDir] using a bounded
   * parallel pool, scaled decode permits, pre-submission local-file deduplication, zero-recompress
   * exact-size JPEG passthrough, and a same-filesystem `.blobs` hardlink cache.
   *
   * Returns cached filenames in original index order, or an empty list if [failFast] is true and
   * any source fails.
   */
  internal fun cacheSourcesBatch(
    sources: List<RotationSourceData?>,
    stagingDir: File,
    fileNameForIndex: (Int) -> String,
    failFast: Boolean,
  ): List<String> {
    if (sources.isEmpty()) {
      return emptyList()
    }
    if (failFast) {
      for (i in 0 until sources.size) {
        val sourceData = sources[i]
        val trimmed = sourceData?.source?.trim().orEmpty()
        val type = sourceData?.sourceType
        if (trimmed.isEmpty() || type == null) {
          return emptyList()
        }
        if (type == RotationSourceTypeData.FILE && statFileIdentity(trimmed) == null) {
          return emptyList()
        }
      }
    }

    val (canvasW, canvasH) = BitmapTransformer.wallpaperCanvasSize(appContext)
    if (sources.size == 1) {
      val sourceData = sources[0]
      val trimmed = sourceData?.source?.trim().orEmpty()
      val type = sourceData?.sourceType
      if (trimmed.isEmpty() || type == null) {
        return emptyList()
      }
      val fileName = fileNameForIndex(0)
      val targetFile = File(stagingDir, fileName)
      return if (cacheSingleSource(type, trimmed, targetFile, canvasW, canvasH, failFast, null)) {
        listOf(fileName)
      } else {
        emptyList()
      }
    }

    // Pre-deduplicate identical local FILE sources before submitting to cacheExecutor so worker
    // threads never block waiting on each other. Repeated URL sources still fetch independently.
    val primaryByFileKey = HashMap<String, Int>(sources.size)
    val uniqueIndices = ArrayList<Int>(sources.size)
    val duplicateOfPrimary = ArrayList<Pair<Int, Int>>()
    val trimmedSources = arrayOfNulls<String>(sources.size)
    val fileIdentities = arrayOfNulls<String>(sources.size)

    for (index in 0 until sources.size) {
      val sourceData = sources[index]
      val trimmed = sourceData?.source?.trim().orEmpty()
      val type = sourceData?.sourceType
      trimmedSources[index] = trimmed
      if (trimmed.isEmpty() || type == null) {
        if (failFast) return emptyList()
        continue
      }
      if (type == RotationSourceTypeData.FILE) {
        val fileIdentity = statFileIdentity(trimmed)
        if (fileIdentity == null) {
          if (failFast) return emptyList()
          Log.e(
            TAG,
            "Failed to cache rotation wallpaper: ${
              logSafeSourceLabel(WallpaperSourceData(kind = WallpaperSourceKindData.FILE_PATH, filePath = trimmed))
            }",
          )
          continue
        }
        fileIdentities[index] = fileIdentity
        val existingPrimary = primaryByFileKey[fileIdentity]
        if (existingPrimary != null) {
          duplicateOfPrimary.add(index to existingPrimary)
          continue
        }
        primaryByFileKey[fileIdentity] = index
      }
      uniqueIndices.add(index)
    }

    val failed = AtomicBoolean(false)
    val results = arrayOfNulls<String>(sources.size)
    val futures = ArrayList<Future<Boolean>>(uniqueIndices.size)

    for (u in 0 until uniqueIndices.size) {
      val index = uniqueIndices[u]
      val type = sources[index]?.sourceType ?: continue
      val trimmed = trimmedSources[index].orEmpty()
      val precomputedIdentity = fileIdentities[index]
      val fileName = fileNameForIndex(index)
      val targetFile = File(stagingDir, fileName)
      futures.add(
        cacheExecutor.submit(
          Callable {
            if (failFast && failed.get()) {
              return@Callable false
            }
            val ok = cacheSingleSource(
              type = type,
              trimmed = trimmed,
              targetFile = targetFile,
              canvasW = canvasW,
              canvasH = canvasH,
              failFast = failFast,
              failed = failed,
              precomputedFileIdentity = precomputedIdentity,
            )
            if (ok) {
              results[index] = fileName
              true
            } else {
              if (failFast) failed.set(true)
              false
            }
          },
        ),
      )
    }

    var anyFailed = false
    for (i in 0 until futures.size) {
      val future = futures[i]
      if (failFast && failed.get()) {
        if (future.isCancelled || future.cancel(false)) {
          anyFailed = true
          continue
        }
      }
      val ok = try {
        future.get()
      } catch (_: Exception) {
        false
      }
      if (!ok) {
        anyFailed = true
        if (failFast) {
          failed.set(true)
          for (j in i + 1 until futures.size) {
            futures[j].cancel(false)
          }
        }
      }
    }

    if (failFast && (anyFailed || failed.get())) {
      return emptyList()
    }

    // Link pre-deduplicated local file slots from their primary cached files.
    for (i in 0 until duplicateOfPrimary.size) {
      val (dupIndex, primaryIndex) = duplicateOfPrimary[i]
      val primaryName = results[primaryIndex]
      if (primaryName == null) {
        if (failFast) return emptyList()
        continue
      }
      val dupName = fileNameForIndex(dupIndex)
      val masterFile = File(stagingDir, primaryName)
      val dupFile = File(stagingDir, dupName)
      val linked = runCatching {
        linkOrCopy(masterFile, dupFile, syncOnCopy = false)
        true
      }.getOrElse {
        Log.e(TAG, "Failed to link duplicate cached wallpaper", it)
        false
      }
      if (linked) {
        results[dupIndex] = dupName
      } else if (failFast) {
        return emptyList()
      }
    }

    val prepared = ArrayList<String>(sources.size)
    for (name in results) {
      if (name != null) {
        prepared.add(name)
      }
    }
    return prepared
  }

  /** Caches one URL or file source as a display-sized JPEG at [targetFile]. */
  fun cacheRotationSource(
    sourceData: RotationSourceData?,
    targetFile: File,
    canvasWidth: Int? = null,
    canvasHeight: Int? = null,
  ): Boolean {
    val source = sourceData?.source?.trim().orEmpty()
    val type = sourceData?.sourceType
    if (source.isEmpty() || type == null) {
      return false
    }
    val (width, height) = if (canvasWidth != null && canvasHeight != null) {
      canvasWidth to canvasHeight
    } else {
      BitmapTransformer.wallpaperCanvasSize(appContext)
    }
    return cacheSingleSource(type, source, targetFile, width, height, failFast = false, failed = null)
  }

  private fun cacheSingleSource(
    type: RotationSourceTypeData,
    trimmed: String,
    targetFile: File,
    canvasW: Int,
    canvasH: Int,
    failFast: Boolean,
    failed: AtomicBoolean?,
    precomputedFileIdentity: String? = null,
  ): Boolean {
    if (failFast && failed?.get() == true) {
      return false
    }
    val blobDir = getBlobCacheDirectory()
    var blobFile: File? = null
    if (type == RotationSourceTypeData.FILE) {
      val identity = precomputedFileIdentity ?: statFileIdentity(trimmed)
      if (identity == null) {
        Log.e(
          TAG,
          "Failed to cache rotation wallpaper: ${
            logSafeSourceLabel(WallpaperSourceData(kind = WallpaperSourceKindData.FILE_PATH, filePath = trimmed))
          }",
        )
        return false
      }
      val key = sha256Hex("$identity|${canvasW}x${canvasH}")
      blobFile = File(blobDir, "$key.jpg")
      if (tryHitBlobCache(blobFile, targetFile)) {
        return true
      }

      // Zero-recompress passthrough for already display-sized, upright, non-truncated JPEGs.
      val sourceFile = File(trimmed)
      if (isExactSizeUprightJpeg(sourceFile, canvasW, canvasH)) {
        val copied = runCatching {
          copyFileFast(sourceFile, targetFile, sync = false)
          true
        }.getOrDefault(false)
        if (copied) {
          storeInBlobCache(targetFile, blobDir, blobFile)
          return true
        }
      }
    } else if (type == RotationSourceTypeData.URL) {
      // Content-keyed display-sized JPEG reuse for URLs with fresh cached bytes.
      val cachedUrl = WallpaperFastCache.getUrl(appContext, trimmed)
      if (cachedUrl != null) {
        val urlBytesKey = sha256Hex(
          "URL:${WallpaperFastCache.bytesFingerprint(cachedUrl.bytes)}|${canvasW}x${canvasH}",
        )
        blobFile = File(blobDir, "$urlBytesKey.jpg")
        if (tryHitBlobCache(blobFile, targetFile)) {
          return true
        }
      }
    }

    val wallpaperSource = when (type) {
      RotationSourceTypeData.URL -> WallpaperSourceData(kind = WallpaperSourceKindData.URL, url = trimmed)
      RotationSourceTypeData.FILE -> WallpaperSourceData(kind = WallpaperSourceKindData.FILE_PATH, filePath = trimmed)
    }

    if (failFast && failed?.get() == true) {
      return false
    }
    try {
      decodePermits.acquire()
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      return false
    }
    val cached = try {
      if (failFast && failed?.get() == true) {
        false
      } else {
        cacheSource(wallpaperSource, targetFile, canvasW, canvasH)
      }
    } finally {
      decodePermits.release()
    }

    if (cached) {
      val resolvedBlob = blobFile ?: if (type == RotationSourceTypeData.URL) {
        WallpaperFastCache.getUrl(appContext, trimmed)?.let { freshUrl ->
          val urlBytesKey = sha256Hex(
            "URL:${WallpaperFastCache.bytesFingerprint(freshUrl.bytes)}|${canvasW}x${canvasH}",
          )
          File(blobDir, "$urlBytesKey.jpg")
        }
      } else {
        null
      }
      if (resolvedBlob != null) {
        storeInBlobCache(targetFile, blobDir, resolvedBlob)
      }
    }
    return cached
  }

  private fun tryHitBlobCache(blobFile: File, targetFile: File): Boolean {
    if (!blobFile.isFile || blobFile.length() <= 0L) {
      return false
    }
    return runCatching {
      linkOrCopy(blobFile, targetFile, syncOnCopy = false)
      val now = System.currentTimeMillis()
      if (now - blobFile.lastModified() > BLOB_TOUCH_INTERVAL_MS) {
        blobFile.setLastModified(now)
      }
      true
    }.getOrDefault(false)
  }

  /**
   * Downloads or opens [source] through the shared bounded loader, so rotation obeys the same
   * HTTPS-only, redirect, content-type, encoded-size, and decoded-pixel policy as every other
   * wallpaper path.
   */
  private fun cacheSource(
    source: WallpaperSourceData,
    targetFile: File,
    canvasWidth: Int,
    canvasHeight: Int,
  ): Boolean {
    return runCatching {
      val bitmap = sourceLoader.load(
        source,
        canvasWidth,
        canvasHeight,
        WallpaperScaleModeData.CENTER_CROP,
      )
      try {
        writeCachedJpeg(bitmap, targetFile, canvasWidth, canvasHeight)
      } finally {
        if (!bitmap.isRecycled) {
          bitmap.recycle()
        }
      }
      true
    }.getOrElse {
      Log.e(TAG, "Failed to cache rotation wallpaper: ${logSafeSourceLabel(source)}", it)
      false
    }
  }

  /** Center-crops to the display size, then persists a JPEG cache entry. */
  private fun writeCachedJpeg(bitmap: Bitmap, targetFile: File, width: Int, height: Int) {
    val output = if (bitmap.width == width && bitmap.height == height && !bitmap.hasAlpha()) {
      bitmap
    } else {
      BitmapTransformer.transform(
        bitmap = bitmap,
        mode = WallpaperScaleModeData.CENTER_CROP,
        targetWidth = width,
        targetHeight = height,
      )
    }

    try {
      BufferedOutputStream(FileOutputStream(targetFile), STREAM_BUFFER_BYTES).use { stream ->
        requireSuccessfulBitmapCompression(output.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, stream))
      }
    } finally {
      if (output !== bitmap && !output.isRecycled) {
        output.recycle()
      }
    }
  }

  private fun storeInBlobCache(sourceFile: File, blobDir: File, blobFile: File) {
    runCatching {
      if (!sourceFile.isFile || sourceFile.length() <= 0L) return
      if (!blobDir.exists() && !blobDir.mkdirs() && !blobDir.isDirectory) return
      val temp = File(blobDir, ".tmp-${UUID.randomUUID()}.jpg")
      try {
        linkOrCopy(sourceFile, temp, syncOnCopy = true)
        if (!temp.renameTo(blobFile)) {
          temp.delete()
        } else if (blobInsertCounter.incrementAndGet() % BLOB_TRIM_INTERVAL == 0) {
          trimBlobCache(blobDir)
        }
        Unit
      } catch (_: Exception) {
        temp.delete()
        Unit
      }
    }
  }

  private fun trimBlobCache(blobDir: File) {
    synchronized(blobEvictionLock) {
      val files = blobDir.listFiles { file ->
        file.isFile && !file.name.startsWith(".tmp-") && file.name.endsWith(".jpg")
      } ?: return
      if (files.size <= MAX_BLOB_CACHE_ENTRIES) {
        return
      }
      files.sortBy { it.lastModified() }
      val excess = files.size - MAX_BLOB_CACHE_ENTRIES
      for (i in 0 until excess) {
        files[i].delete()
      }
    }
  }

  private fun linkOrCopy(source: File, destination: File, syncOnCopy: Boolean) {
    if (destination.exists()) {
      destination.delete()
    }
    try {
      Os.link(source.absolutePath, destination.absolutePath)
      return
    } catch (_: ErrnoException) {
      // Cross-filesystem (EXDEV) or unsupported filesystem; fall back to channel copy.
    } catch (_: Throwable) {
      // Safe fallback in JVM unit tests where android.system.Os may be stubbed.
    }
    copyFileFast(source, destination, sync = syncOnCopy)
  }

  private fun copyFileFast(source: File, destination: File, sync: Boolean) {
    FileInputStream(source).use { input ->
      FileOutputStream(destination).use { output ->
        val inChannel = input.channel
        val outChannel = output.channel
        var position = 0L
        val size = inChannel.size()
        while (position < size) {
          val transferred = inChannel.transferTo(position, size - position, outChannel)
          if (transferred <= 0L) {
            break
          }
          position += transferred
        }
        if (position < size) {
          val buffer = ByteArray(COPY_BUFFER_BYTES)
          inChannel.position(position)
          while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
          }
        }
        if (sync) {
          outChannel.force(false)
        }
      }
    }
  }

  private fun sha256Hex(value: String): String {
    val md = threadLocalSha256.get()!!
    md.reset()
    val digest = md.digest(value.toByteArray(Charsets.UTF_8))
    val chars = CharArray(digest.size * 2)
    for (i in digest.indices) {
      val v = digest[i].toInt() and 0xFF
      chars[i * 2] = HEX_CHARS[v ushr 4]
      chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
    }
    return String(chars)
  }

  fun applyPathToWallpaper(path: String, target: Int): Boolean =
    WallpaperFileApplier.applyPath(appContext, path, target)

  fun targetToStored(target: WallpaperTargetData?): Int =
    WallpaperFileApplier.targetToStored(target)

  private fun orderTypeToStored(orderType: RotationOrderData?): Int {
    return when (orderType) {
      RotationOrderData.SEQUENTIAL, null -> WallpaperRotationStore.ORDER_TYPE_SEQUENTIAL
      RotationOrderData.SHUFFLE -> WallpaperRotationStore.ORDER_TYPE_SHUFFLE
    }
  }

  private fun getRotationCacheDirectory(): File = File(appContext.filesDir, CACHE_DIR_NAME)

  private fun getBlobCacheDirectory(): File = File(getRotationCacheDirectory(), BLOB_CACHE_DIR_NAME)

  private fun positiveModulo(value: Int, size: Int): Int {
    if (size == 0) {
      return 0
    }
    return ((value % size) + size) % size
  }

  /**
   * Log-safe source label: scheme plus host for URLs, file name for local paths. Rotation sources
   * can carry signed query parameters or private paths, so never log the raw value.
   */
  private fun logSafeSourceLabel(source: WallpaperSourceData): String {
    val value = source.url ?: source.filePath ?: source.contentUri ?: return "<redacted>"
    val host = runCatching { URI(value).host }.getOrNull()
    if (!host.isNullOrBlank()) {
      val scheme = runCatching { URI(value).scheme }.getOrNull()
      return "$scheme://$host"
    }
    return File(value).name.takeIf { it.isNotBlank() } ?: "<redacted>"
  }

  companion object {
    private const val TAG = "WallpaperRotation"
    internal const val CACHE_DIR_NAME = "wallpaper_rotation"
    private const val BLOB_CACHE_DIR_NAME = ".blobs"
    private const val MAX_BLOB_CACHE_ENTRIES = 64
    private const val BLOB_TRIM_INTERVAL = 8
    private const val BLOB_TOUCH_INTERVAL_MS = 60_000L
    private const val STREAM_BUFFER_BYTES = 64 * 1024
    private const val COPY_BUFFER_BYTES = 128 * 1024
    private const val MIN_INTERVAL_MINUTES = 15
    private const val JPEG_QUALITY = 95
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val blobEvictionLock = Any()
    private val blobInsertCounter = AtomicInteger(0)
    private val threadLocalSha256 = ThreadLocal.withInitial { MessageDigest.getInstance("SHA-256") }
    private val decodePermits = Semaphore(
      minOf(4, maxOf(2, Runtime.getRuntime().availableProcessors() / 2)),
    )
    private val cacheExecutor: ExecutorService = run {
      val threads = minOf(4, maxOf(2, Runtime.getRuntime().availableProcessors()))
      ThreadPoolExecutor(
        threads,
        threads,
        30L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        ThreadFactory { runnable ->
          Thread(runnable, "async_wallpaper_cache").apply { isDaemon = true }
        },
      ).apply { allowCoreThreadTimeOut(true) }
    }

    /** Single-syscall file identity when `Os.stat` is available, with safe File fallback. */
    internal fun statFileIdentity(path: String): String? {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
        try {
          val st = Os.stat(path)
          // Check regular file (S_IFMT = 0170000, S_IFREG = 0100000) and non-empty.
          if ((st.st_mode and 0xF000) != 0x8000 || st.st_size <= 0L) {
            return null
          }
          val mt = st.st_mtim
          if (mt.tv_nsec != 0L) {
            return "S:${st.st_dev}:${st.st_ino}:${st.st_size}:${mt.tv_sec}:${mt.tv_nsec}"
          }
          return "P:$path:${st.st_size}:${mt.tv_sec}"
        } catch (_: ErrnoException) {
          return null
        } catch (_: Throwable) {
          // Fall through to java.io.File in JVM unit tests where android.system.Os is stubbed.
        }
      }
      val file = File(path)
      if (!file.isFile || !file.canRead()) return null
      val length = file.length()
      if (length <= 0L) return null
      return "F:${file.absolutePath}:$length:${file.lastModified()}"
    }

    /**
     * Checks whether [file] is a complete, non-truncated, upright JPEG already sized to
     * [targetWidth]x[targetHeight] so rotation caching can copy it directly without decode/re-encode.
     */
    internal fun isExactSizeUprightJpeg(file: File, targetWidth: Int, targetHeight: Int): Boolean {
      if (targetWidth <= 0 || targetHeight <= 0) return false
      return runCatching {
        val length = file.length()
        if (length < 4L || length > MAX_PASSTHROUGH_JPEG_BYTES) return@runCatching false
        RandomAccessFile(file, "r").use { raf ->
          val b0 = raf.read()
          val b1 = raf.read()
          if (b0 != 0xFF || b1 != 0xD8) return@runCatching false
          // Check trailing bytes for JPEG EOI (FF D9), allowing minor trailing padding up to 16 bytes.
          val tailSize = minOf(16L, length - 2L).toInt()
          raf.seek(length - tailSize)
          val tail = ByteArray(tailSize)
          raf.readFully(tail)
          var hasEoi = false
          for (i in tail.size - 2 downTo 0) {
            if ((tail[i].toInt() and 0xFF) == 0xFF && (tail[i + 1].toInt() and 0xFF) == 0xD9) {
              hasEoi = true
              break
            }
          }
          if (!hasEoi) return@runCatching false
        }
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth != targetWidth || bounds.outHeight != targetHeight) return@runCatching false
        if (!"image/jpeg".equals(bounds.outMimeType, ignoreCase = true)) return@runCatching false
        val orientation = ExifInterface(file.absolutePath).getAttributeInt(
          ExifInterface.TAG_ORIENTATION,
          ExifInterface.ORIENTATION_NORMAL,
        )
        orientation == ExifInterface.ORIENTATION_UNDEFINED || orientation == ExifInterface.ORIENTATION_NORMAL
      }.getOrDefault(false)
    }

    private const val MAX_PASSTHROUGH_JPEG_BYTES = 16L * 1024L * 1024L
  }
}
