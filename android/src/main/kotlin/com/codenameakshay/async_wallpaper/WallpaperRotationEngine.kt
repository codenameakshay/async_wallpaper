package com.codenameakshay.async_wallpaper

import android.app.WallpaperManager
import android.content.Context
import android.graphics.Bitmap
import android.os.Build
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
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

/**
 * Process-wide `Os.link` capability probe. On Android 10–15 where SELinux denies `link(2)` with
 * `EACCES`/`EPERM`, disables further attempts after the first denial to avoid SELinux audit spam.
 */
internal object HardlinkSupport {
  private val supported = AtomicBoolean(true)

  fun tryLink(source: File, destination: File): Boolean {
    if (!supported.get()) return false
    return try {
      Os.link(source.absolutePath, destination.absolutePath)
      true
    } catch (error: ErrnoException) {
      if (error.errno == OsConstants.EACCES || error.errno == OsConstants.EPERM) {
        supported.set(false)
      }
      false
    } catch (_: Throwable) {
      false
    }
  }
}

/** A prepared generation whose [RotationStagingLeases] lease was acquired before rename. */
internal class LeasedRotationGeneration(
  val prepared: PreparedRotationGeneration,
) : java.io.Closeable {
  private val released = AtomicBoolean(false)

  override fun close() {
    if (released.compareAndSet(false, true)) {
      RotationStagingLeases.release(prepared.directory)
    }
  }
}

/** Holds an off-lock staged rotation ready to be committed atomically under the coordinator lock. */
internal data class StagedRotation(
  val validated: WallpaperRotationRequestValidator.ValidatedRequest,
  val generationDir: File,
  val cachedPaths: List<String>,
  internal val config: WallpaperRotationConfigData,
  internal val prepared: PreparedRotationGeneration,
  private val onRelease: () -> Unit,
) : java.io.Closeable {
  private val closed = AtomicBoolean(false)

  override fun close() {
    if (closed.compareAndSet(false, true)) {
      onRelease()
    }
  }
}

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

/**
 * Writes each replacement into a new directory without mutating the currently referenced cache,
 * acquiring the `generation` lease BEFORE renaming `staging -> generation` so a concurrent cleanup
 * cannot delete the newly published directory during the handoff window.
 */
internal fun prepareLeasedRotationGeneration(
  cacheRoot: File,
  generationId: String = UUID.randomUUID().toString(),
  fill: (File) -> List<String>,
): LeasedRotationGeneration? {
  if (!cacheRoot.exists() && !cacheRoot.mkdirs()) {
    return null
  }
  val generation = File(cacheRoot, "generation-$generationId")
  if (generation.exists()) {
    return null
  }
  val staging = File(cacheRoot, ".staging-$generationId")
  RotationStagingLeases.acquire(staging)
  var generationLeased = false
  try {
    if (!staging.mkdirs()) {
      return null
    }
    val names = fill(staging)
    if (names.isEmpty()) {
      staging.deleteRecursively()
      return null
    }
    RotationStagingLeases.acquire(generation)
    generationLeased = true
    if (!staging.renameTo(generation)) {
      staging.deleteRecursively()
      return null
    }
    val prepared = PreparedRotationGeneration(generation, names.map { File(generation, it).absolutePath })
    val leased = LeasedRotationGeneration(prepared)
    generationLeased = false // Ownership transferred to LeasedRotationGeneration.
    return leased
  } finally {
    if (generationLeased) {
      RotationStagingLeases.release(generation)
    }
    RotationStagingLeases.release(staging)
  }
}

/** Writes each replacement into a new directory without mutating the currently referenced cache. */
internal fun prepareRotationGeneration(
  cacheRoot: File,
  generationId: String = UUID.randomUUID().toString(),
  fill: (File) -> List<String>,
): PreparedRotationGeneration? {
  return prepareLeasedRotationGeneration(cacheRoot, generationId, fill)?.use { it.prepared }
}

/** Remove only unreferenced generation directories after the preference pointer has committed. */
internal fun cleanupUnusedRotationGenerations(cacheRoot: File, current: File) {
  try {
    val currentPath = current.canonicalFile
    cacheRoot.listFiles().orEmpty().forEach { candidate ->
      try {
        val candidateCanonical = candidate.canonicalFile
        if (RotationStagingLeases.isProtected(candidateCanonical)) {
          return@forEach
        }
        val name = candidate.name
        if (name.startsWith(GENERATION_PREFIX) && candidateCanonical != currentPath) {
          candidate.deleteRecursively()
        } else if (name.startsWith(STAGING_PREFIX)) {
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
   * Stages all rotation sources into a leased, immutable generation directory completely outside
   * [WallpaperRotationCoordinator]. Callers must close the returned [StagedRotation] (typically
   * via `.use { ... }`) after committing under the coordinator lock.
   */
  internal fun stageRotation(config: WallpaperRotationConfigData): StagedRotation? {
    val intervalMinutes = config.intervalMinutes?.toInt() ?: return null
    if (intervalMinutes < MIN_INTERVAL_MINUTES) {
      WallpaperRotationCoordinator.withLock {
        store.setLastError("Rotation interval must be at least 15 minutes.")
      }
      return null
    }

    val sources = config.sources.orEmpty()
    val leased = prepareLeasedLocalFiles(sources)
    if (leased == null) {
      WallpaperRotationCoordinator.withLock {
        store.setLastError("No valid wallpapers available for rotation.")
      }
      return null
    }
    return StagedRotation(
      validated = WallpaperRotationRequestValidator.ValidatedRequest(intervalMinutes),
      generationDir = leased.prepared.directory,
      cachedPaths = leased.prepared.paths,
      config = config,
      prepared = leased.prepared,
      onRelease = { leased.close() },
    )
  }

  /** Commits a [StagedRotation] under [WallpaperRotationCoordinator] and applies wallpaper #0. */
  internal fun commitStagedRotation(staged: StagedRotation): RotationStartResult {
    return WallpaperRotationCoordinator.withLock {
      val config = staged.config
      val sources = config.sources.orEmpty()
      val storedConfig = StoredWallpaperRotationConfig(
        localSources = staged.cachedPaths,
        requestedSourceCount = sources.size,
        target = targetToStored(config.target),
        intervalMinutes = staged.validated.intervalMinutes,
        enableIntervalTrigger = config.enableIntervalTrigger == true,
        enableChargingTrigger = config.enableChargingTrigger == true,
        enableTimeOfDayTrigger = config.enableTimeOfDayTrigger == true,
        activeHoursStart = config.activeHoursStart?.toInt() ?: WallpaperRotationStore.DEFAULT_ACTIVE_HOURS_START,
        activeHoursEnd = config.activeHoursEnd?.toInt() ?: WallpaperRotationStore.DEFAULT_ACTIVE_HOURS_END,
        orderType = orderTypeToStored(config.orderType),
      )
      val saved = commitRotationGeneration(getRotationCacheDirectory(), staged.prepared) { paths ->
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
  }

  /**
   * Replaces the cached playlist and starts rotation.
   *
   * Prepares the immutable generation directory outside the coordinator lock (protected by
   * [RotationStagingLeases]) so network/decode work does not block background workers or receivers,
   * then acquires the coordinator lock for the atomic pointer swap and initial wallpaper apply.
   */
  fun startRotation(config: WallpaperRotationConfigData): RotationStartResult {
    val staged = stageRotation(config) ?: return RotationStartResult.REJECTED
    return staged.use { prepared -> commitStagedRotation(prepared) }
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

  private fun prepareLeasedLocalFiles(sources: List<RotationSourceData?>): LeasedRotationGeneration? =
    prepareLeasedRotationGeneration(getRotationCacheDirectory()) { stagingDir ->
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
      val key = sha256Hex("$BLOB_KEY_VERSION$identity|${canvasW}x${canvasH}")
      blobFile = File(blobDir, "$key.jpg")
      if (tryHitBlobCache(blobFile, targetFile)) {
        return true
      }

      // Zero-recompress passthrough for already display-sized, upright, non-truncated, privacy-clean JPEGs.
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
      // Content-keyed display-sized JPEG reuse for URLs with fresh cached bytes (zero double SHA-256).
      val cachedUrl = WallpaperFastCache.getUrl(appContext, trimmed)
      if (cachedUrl != null) {
        val urlBytesKey = sha256Hex(
          "${BLOB_KEY_VERSION}URL:${cachedUrl.contentFingerprint}|${canvasW}x${canvasH}",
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
    var decodedContentFingerprint: String? = null
    val cached = try {
      if (failFast && failed?.get() == true) {
        false
      } else {
        val result = cacheSource(wallpaperSource, targetFile, canvasW, canvasH)
        decodedContentFingerprint = result.contentFingerprint
        result.cached
      }
    } finally {
      decodePermits.release()
    }

    if (cached) {
      // Always key URL blobs by the exact fingerprint of the bytes actually decoded (never re-query).
      val resolvedBlob = if (type == RotationSourceTypeData.FILE) {
        blobFile
      } else {
        decodedContentFingerprint?.let { fp ->
          val urlBytesKey = sha256Hex("${BLOB_KEY_VERSION}URL:$fp|${canvasW}x${canvasH}")
          File(blobDir, "$urlBytesKey.jpg")
        }
      }
      if (resolvedBlob != null) {
        storeInBlobCache(targetFile, blobDir, resolvedBlob)
      }
    }
    return cached
  }

  private data class CacheSourceOutcome(val cached: Boolean, val contentFingerprint: String? = null)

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
  ): CacheSourceOutcome {
    return runCatching {
      val loaded = sourceLoader.loadWithMetadata(
        source,
        canvasWidth,
        canvasHeight,
        WallpaperScaleModeData.CENTER_CROP,
      )
      val bitmap = loaded.bitmap
      try {
        writeCachedJpeg(bitmap, targetFile, canvasWidth, canvasHeight)
      } finally {
        if (!bitmap.isRecycled) {
          bitmap.recycle()
        }
      }
      CacheSourceOutcome(cached = true, contentFingerprint = loaded.contentFingerprint)
    }.getOrElse {
      Log.e(TAG, "Failed to cache rotation wallpaper: ${logSafeSourceLabel(source)}", it)
      CacheSourceOutcome(cached = false)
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
      val entries = blobDir.listFiles() ?: return
      val nowMs = System.currentTimeMillis()
      val files = ArrayList<File>(entries.size)
      for (file in entries) {
        if (!file.isFile) continue
        val name = file.name
        if (name.startsWith(".tmp-")) {
          if (nowMs - file.lastModified() > ABANDONED_TEMP_BLOB_AGE_MS) {
            file.delete()
          }
        } else if (name.endsWith(".jpg")) {
          files.add(file)
        }
      }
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
    if (HardlinkSupport.tryLink(source, destination)) {
      return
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

  /** Dedicated top-level blob cache so stopping rotation or committing a daily schedule keeps blobs warm. */
  private fun getBlobCacheDirectory(): File = File(appContext.filesDir, BLOB_CACHE_DIR_NAME)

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
    internal const val BLOB_CACHE_DIR_NAME = "async_wallpaper_blobs"
    private const val BLOB_KEY_VERSION = "v1:"
    private const val MAX_BLOB_CACHE_ENTRIES = 64
    private const val BLOB_TRIM_INTERVAL = 8
    private const val BLOB_TOUCH_INTERVAL_MS = 60_000L
    private const val ABANDONED_TEMP_BLOB_AGE_MS = 10L * 60_000L
    private const val STREAM_BUFFER_BYTES = 64 * 1024
    private const val COPY_BUFFER_BYTES = 128 * 1024
    private const val MIN_INTERVAL_MINUTES = 15
    private const val JPEG_QUALITY = 95
    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    private val blobEvictionLock = Any()
    private val blobInsertCounter = AtomicInteger(0)
    // API 24-compatible ThreadLocal (ThreadLocal.withInitial requires API 26).
    private val threadLocalSha256 = object : ThreadLocal<MessageDigest>() {
      override fun initialValue(): MessageDigest = MessageDigest.getInstance("SHA-256")
    }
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

    /** Single-syscall file identity including `st_ctim` when `Os.stat` is available, with safe File fallback. */
    internal fun statFileIdentity(path: String): String? {
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
        try {
          val st = Os.stat(path)
          // Check regular file (S_IFMT = 0170000, S_IFREG = 0100000) and non-empty.
          if ((st.st_mode and 0xF000) != 0x8000 || st.st_size <= 0L) {
            return null
          }
          val mt = st.st_mtim
          val ct = st.st_ctim
          if (mt.tv_nsec != 0L || ct.tv_nsec != 0L) {
            return "S:${st.st_dev}:${st.st_ino}:${st.st_size}:${mt.tv_sec}:${mt.tv_nsec}:${ct.tv_sec}:${ct.tv_nsec}"
          }
          return "P:$path:${st.st_size}:${mt.tv_sec}:${ct.tv_sec}"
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
     * Single-open check for whether [file] is a complete, non-truncated, RGB/grayscale upright JPEG
     * already sized to [targetWidth]x[targetHeight] with no EXIF/XMP metadata (so passthrough
     * neither mis-orients nor leaks GPS/EXIF metadata compared to re-encoding).
     */
    internal fun isExactSizeUprightJpeg(file: File, targetWidth: Int, targetHeight: Int): Boolean {
      if (targetWidth <= 0 || targetHeight <= 0) return false
      return runCatching {
        val length = file.length()
        if (length < 16L || length > MAX_PASSTHROUGH_JPEG_BYTES) return@runCatching false
        RandomAccessFile(file, "r").use { raf ->
          if (raf.read() != 0xFF || raf.read() != 0xD8) return@runCatching false

          // Single-pass marker walk: find SOF dimensions/components; skip passthrough if APP1
          // (EXIF/GPS/XMP) is present so metadata is always stripped by the normal re-encode path.
          var sofWidth = -1
          var sofHeight = -1
          var sofComponents = -1
          while (raf.filePointer < length) {
            var b = raf.read()
            if (b < 0) return@runCatching false
            while (b != 0xFF) {
              b = raf.read()
              if (b < 0) return@runCatching false
            }
            var marker = raf.read()
            while (marker == 0xFF) {
              marker = raf.read()
            }
            if (marker < 0 || marker == 0xD9 || marker == 0xDA) break
            if (marker in 0xD0..0xD8 || marker == 0x01) continue
            val segLen = raf.readUnsignedShort()
            if (segLen < 2) return@runCatching false
            val payloadLen = segLen - 2
            if (marker == 0xE1) {
              // APP1 (EXIF / XMP): fall back to normal decode+re-encode to preserve orientation & strip GPS/EXIF.
              return@runCatching false
            }
            val isSof = (marker in 0xC0..0xC3) || (marker in 0xC5..0xC7) ||
              (marker in 0xC9..0xCB) || (marker in 0xCD..0xCF)
            if (isSof) {
              if (payloadLen < 6) return@runCatching false
              raf.read() // precision
              sofHeight = raf.readUnsignedShort()
              sofWidth = raf.readUnsignedShort()
              sofComponents = raf.read()
              break
            }
            val nextPos = raf.filePointer + payloadLen
            if (nextPos > length) return@runCatching false
            raf.seek(nextPos)
          }

          if (sofWidth != targetWidth || sofHeight != targetHeight) return@runCatching false
          if (sofComponents != 1 && sofComponents != 3) return@runCatching false

          // Verify JPEG EOI (FF D9) near EOF so truncated files never pass through.
          val tailSize = minOf(16L, length - 2L).toInt()
          raf.seek(length - tailSize)
          val tail = ByteArray(tailSize)
          raf.readFully(tail)
          for (i in tail.size - 2 downTo 0) {
            if ((tail[i].toInt() and 0xFF) == 0xFF && (tail[i + 1].toInt() and 0xFF) == 0xD9) {
              return@runCatching true
            }
          }
          false
        }
      }.getOrDefault(false)
    }

    private const val MAX_PASSTHROUGH_JPEG_BYTES = 16L * 1024L * 1024L
  }
}
