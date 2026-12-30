package com.codenameakshay.async_wallpaper

import android.os.Build
import android.os.FileUtils
import android.system.ErrnoException
import android.system.Os
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/** The result of making a video the active wallpaper asset. */
data class PreparedVideo(
  val file: File,
  val metadata: VideoMetadata,
)

/** A stable active-video descriptor and its matching scale mode. */
internal data class ActiveVideoSnapshot(
  val input: FileInputStream,
  val scaleMode: VideoWallpaperScaleMode,
) : AutoCloseable {
  override fun close() = input.close()
}

/**
 * Filesystem seam for deterministic replacement tests. The production
 * implementation writes a temporary file in the same directory as the active
 * asset, flushes it to storage, then uses the platform's POSIX rename path.
 */
interface VideoFileSystem {
  fun createTempFile(directory: File, prefix: String, suffix: String): File

  fun copyAndSync(source: InputStream, destination: File)

  fun copyFileAndSync(source: File, destination: File) {
    source.inputStream().use { input -> copyAndSync(input, destination) }
  }

  fun replaceAtomically(source: File, destination: File)

  fun delete(file: File): Boolean
}

/** Default Android filesystem implementation for [VideoWallpaperRepository]. */
object DefaultVideoFileSystem : VideoFileSystem {
  private const val COPY_BUFFER_SIZE = 256 * 1024

  override fun createTempFile(directory: File, prefix: String, suffix: String): File {
    return File.createTempFile(prefix, suffix, directory)
  }

  override fun copyAndSync(source: InputStream, destination: File) {
    FileOutputStream(destination).use { output ->
      source.copyTo(output, bufferSize = COPY_BUFFER_SIZE)
      output.flush()
      output.channel.force(false)
    }
  }

  override fun copyFileAndSync(source: File, destination: File) {
    FileInputStream(source).use { input ->
      FileOutputStream(destination).use { output ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          FileUtils.copy(input.fd, output.fd)
        } else {
          val inChannel = input.channel
          val outChannel = output.channel
          val size = inChannel.size()
          var position = 0L
          while (position < size) {
            val transferred = inChannel.transferTo(position, size - position, outChannel)
            if (transferred <= 0L) {
              inChannel.position(position)
              input.copyTo(output, bufferSize = COPY_BUFFER_SIZE)
              break
            }
            position += transferred
          }
        }
        output.channel.force(false)
      }
    }
  }

  override fun replaceAtomically(source: File, destination: File) {
    val sourceDirectory = source.parentFile?.canonicalFile
    val destinationDirectory = destination.parentFile?.canonicalFile
    if (sourceDirectory == null || destinationDirectory == null || sourceDirectory != destinationDirectory) {
      throw IOException("Atomic replacement requires source and destination to share a directory.")
    }

    try {
      // rename(2) replaces an existing file atomically when both paths share
      // a filesystem, which is why candidates are created beside the target.
      Os.rename(source.absolutePath, destination.absolutePath)
    } catch (error: ErrnoException) {
      throw IOException("Unable to atomically replace ${destination.absolutePath}.", error)
    }
  }

  override fun delete(file: File): Boolean = !file.exists() || file.delete()
}

/**
 * Owns the single active video file used by [VideoLiveWallpaper]. A candidate
 * is never visible to the engine until it is fully written, synced, and
 * metadata-validated. Any error leaves the existing active file untouched.
 */
class VideoWallpaperRepository(
  private val storageDirectory: File,
  private val validator: VideoFileValidator = DEFAULT_VALIDATOR,
  private val fileSystem: VideoFileSystem = DefaultVideoFileSystem,
) {
  /** Last pending candidate successfully prepared by this repository instance. */
  private var preparedPendingToken: Any? = null

  val activeFile: File
    get() = File(storageDirectory, ACTIVE_VIDEO_FILE_NAME)

  val pendingFile: File
    get() = File(storageDirectory, PENDING_VIDEO_FILE_NAME)

  /**
   * Copies [source] into a unique temporary file, validates that exact file,
   * then atomically replaces [activeFile]. Passing the active file itself is a
   * no-op after validation, preventing accidental self-truncation.
   */
  @Throws(IOException::class, VideoMetadataValidationException::class)
  fun prepare(source: File): PreparedVideo = mutationLock.withLock {
    beginMutationLocked()

    val destination = activeFile
    if (source.isSameFileAs(destination)) {
      return@withLock PreparedVideo(destination, validator.validate(destination))
    }

    val directoryKey = canonicalStorageDirectoryKey()
    matchCachedFingerprintLocked(source, destination, activeFingerprintsByDirectory[directoryKey])?.let { metadata ->
      return@withLock PreparedVideo(destination, metadata)
    }

    val preCopySnapshot = snapshotSourceFile(source)
    prepareFileLocked(source, destination) { metadata ->
      recordFingerprintLocked(activeFingerprintsByDirectory, directoryKey, preCopySnapshot, destination, metadata)
    }
  }

  /**
   * Equivalent to [prepare] for callers that load a content URI, byte array,
   * or network source themselves. This method does not close [source].
   */
  @Throws(IOException::class, VideoMetadataValidationException::class)
  fun prepare(source: InputStream): PreparedVideo = mutationLock.withLock {
    beginMutationLocked()
    val directoryKey = canonicalStorageDirectoryKey()
    prepareLocked(source, activeFile) {
      activeFingerprintsByDirectory.remove(directoryKey)
    }
  }

  /** Writes a validated file candidate without changing the active wallpaper. */
  @Throws(IOException::class, VideoMetadataValidationException::class)
  fun preparePending(source: File): PreparedVideo = mutationLock.withLock {
    beginMutationLocked()
    val directoryKey = canonicalStorageDirectoryKey()
    val destination = pendingFile
    val token = Any()

    if (source.isSameFileAs(destination)) {
      val metadata = validator.validate(destination)
      publishPendingCandidateLocked(directoryKey, token, destination, metadata)
      return@withLock PreparedVideo(destination, metadata)
    }

    matchCachedFingerprintLocked(source, destination, pendingFingerprintsByDirectory[directoryKey])?.let { metadata ->
      publishPendingCandidateLocked(directoryKey, token, destination, metadata)
      return@withLock PreparedVideo(destination, metadata)
    }

    // Active -> Pending zero-copy reuse marker fast path (e.g. scale-mode change or re-preview of
    // the already-active video). Avoids Os.link (SELinux-denied on Android 10–15 and makes POSIX
    // rename a no-op) while preserving full V2 crash recovery via file.mp4.pending_reuse.
    val activeFingerprint = activeFingerprintsByDirectory[directoryKey]
    matchCachedFingerprintLocked(source, activeFile, activeFingerprint)?.let { metadata ->
      if (stagePendingReuseLocked(activeFile, metadata)) {
        publishPendingReuseCandidateLocked(directoryKey, token, activeFile, metadata)
        if (activeFingerprint != null) {
          pendingFingerprintsByDirectory[directoryKey] = activeFingerprint
        }
        return@withLock PreparedVideo(activeFile, metadata)
      }
    }

    val preCopySnapshot = snapshotSourceFile(source)
    prepareFileLocked(source, destination) { metadata ->
      runCatching { fileSystem.delete(pendingReuseFile) }
      publishPendingCandidateLocked(directoryKey, token, destination, metadata)
      recordFingerprintLocked(pendingFingerprintsByDirectory, directoryKey, preCopySnapshot, destination, metadata)
    }
  }

  /** Writes a validated candidate without changing the active wallpaper. */
  @Throws(IOException::class, VideoMetadataValidationException::class)
  fun preparePending(source: InputStream): PreparedVideo = mutationLock.withLock {
    beginMutationLocked()
    // Resolve the key before the rename. If key resolution fails, the pending candidate remains
    // untouched; after the rename, publishing the token is an in-memory operation only.
    val directoryKey = canonicalStorageDirectoryKey()
    val token = Any()
    val destination = pendingFile
    prepareLocked(source, destination) { metadata ->
      runCatching { fileSystem.delete(pendingReuseFile) }
      pendingFingerprintsByDirectory.remove(directoryKey)
      publishPendingCandidateLocked(directoryKey, token, destination, metadata)
    }
  }

  /**
   * Promotes the validated pending candidate and records its active scale mode.
   *
   * Promotion does not wait for another repository mutation: callers may invoke it on the main
   * thread immediately before opening the system wallpaper UI. If a copy or cleanup already owns
   * the mutation lock, this throws before recovery, cleanup, or any other filesystem mutation;
   * the caller can retry after that mutation completes.
   */
  @Throws(IOException::class, VideoMetadataValidationException::class)
  fun promotePending(scaleMode: VideoWallpaperScaleMode): PreparedVideo {
    if (!mutationLock.tryLock()) {
      throw IOException("Unable to promote the video wallpaper while another repository mutation is in progress.")
    }
    try {
      val directoryKey = canonicalStorageDirectoryKey()
      val token = preparedPendingToken
      if (token != null && pendingCandidateTokensByDirectory[directoryKey] !== token) {
        throw IOException("The pending video candidate was replaced by another repository mutation.")
      }

      val promoted = replacementLock.withLock { promotePendingLocked(scaleMode, directoryKey, token) }
      pendingCandidateTokensByDirectory.remove(directoryKey)
      pendingSnapshotsByDirectory.remove(directoryKey)
      val promotedFingerprint = pendingFingerprintsByDirectory.remove(directoryKey)
      if (promotedFingerprint != null &&
        activeFile.isFile &&
        activeFile.length() == promotedFingerprint.targetLength &&
        activeFile.lastModified() == promotedFingerprint.targetLastModified
      ) {
        activeFingerprintsByDirectory[directoryKey] = promotedFingerprint
      } else {
        activeFingerprintsByDirectory.remove(directoryKey)
      }
      return promoted
    } finally {
      mutationLock.unlock()
    }
  }

  private fun promotePendingLocked(
    scaleMode: VideoWallpaperScaleMode,
    directoryKey: String,
    token: Any?,
  ): PreparedVideo {
    ensureStorageDirectory()
    recoverPromotionLocked()
    cleanupTemporaryFilesLocked()
    val pending = pendingFile
    // Fast path for reusing the already-active video file (only scale mode may change).
    if (!pending.exists() && pendingReuseFile.isFile) {
      val reuseMetadata = readValidPendingReuseLocked(activeFile)
      if (reuseMetadata != null) {
        return promotePendingReuseLocked(scaleMode, reuseMetadata)
      }
      runCatching { fileSystem.delete(pendingReuseFile) }
    }

    val recorded = if (token != null) pendingSnapshotsByDirectory[directoryKey] else null
    val pendingStat = statFilePrecise(pending.path)
    val metadata = if (
      recorded != null &&
      recorded.token === token &&
      recorded.validator === validator &&
      pending.isFile &&
      pending.length() == recorded.pendingLength &&
      pending.lastModified() == recorded.pendingLastModified &&
      (recorded.pendingStat == null || pendingStat == recorded.pendingStat)
    ) {
      recorded.metadata
    } else if (validator === DEFAULT_VALIDATOR) {
      readPersistedPendingMetadataLocked(pending, pendingStat) ?: validator.validate(pending)
    } else {
      validator.validate(pending)
    }

    val scaleModeUnchanged = !promotionJournalFile.exists() &&
      activeScaleModeFile.isFile &&
      VideoScaleModePersistence.readExact(activeScaleModeFile) == scaleMode
    if (scaleModeUnchanged) {
      fileSystem.replaceAtomically(pending, activeFile)
      runCatching { fileSystem.delete(pendingMetadataFile) }
      runCatching { fileSystem.delete(pendingReuseFile) }
      return PreparedVideo(activeFile, metadata)
    }

    try {
      writePromotionJournalLocked()
      val candidate = stageScaleModeLocked(scaleMode)
      var scaleModeReplaced = false
      try {
        fileSystem.replaceAtomically(candidate, activeScaleModeFile)
        scaleModeReplaced = true
      } finally {
        if (!scaleModeReplaced) {
          fileSystem.delete(candidate)
        }
      }
      // Keep the active video at its canonical path until this final atomic replacement.
      fileSystem.replaceAtomically(pending, activeFile)
    } catch (error: Exception) {
      runCatching { recoverPromotionLocked() }.onFailure(error::addSuppressed)
      throw error
    }
    // Journal cleanup cannot undo the committed rename. A later read can use the committed
    // mode while mutations keep the marker as a witness until a repository entry clears it.
    runCatching { fileSystem.delete(promotionJournalFile) }
    runCatching { fileSystem.delete(pendingMetadataFile) }
    runCatching { fileSystem.delete(pendingReuseFile) }
    return PreparedVideo(activeFile, metadata)
  }

  /**
   * Commits a reuse promotion (active video stays in place; only scale mode updates).
   * Deleting [pendingReuseFile] is the atomic commit point mirrored by [recoverPromotionLocked].
   */
  private fun promotePendingReuseLocked(
    scaleMode: VideoWallpaperScaleMode,
    metadata: VideoMetadata,
  ): PreparedVideo {
    val scaleModeUnchanged = !promotionJournalFile.exists() &&
      activeScaleModeFile.isFile &&
      VideoScaleModePersistence.readExact(activeScaleModeFile) == scaleMode
    if (scaleModeUnchanged) {
      if (!fileSystem.delete(pendingReuseFile)) {
        throw IOException("Unable to clear pending video reuse marker.")
      }
      runCatching { fileSystem.delete(pendingMetadataFile) }
      return PreparedVideo(activeFile, metadata)
    }

    try {
      writePromotionJournalLocked()
      val candidate = stageScaleModeLocked(scaleMode)
      var scaleModeReplaced = false
      try {
        fileSystem.replaceAtomically(candidate, activeScaleModeFile)
        scaleModeReplaced = true
      } finally {
        if (!scaleModeReplaced) {
          fileSystem.delete(candidate)
        }
      }
      // Atomic commit point: removing the reuse marker finalizes the new scale mode.
      if (!fileSystem.delete(pendingReuseFile)) {
        throw IOException("Unable to commit pending video reuse promotion.")
      }
    } catch (error: Exception) {
      runCatching { recoverPromotionLocked() }.onFailure(error::addSuppressed)
      throw error
    }
    runCatching { fileSystem.delete(promotionJournalFile) }
    runCatching { fileSystem.delete(pendingMetadataFile) }
    return PreparedVideo(activeFile, metadata)
  }

  /** Reads the active asset's scale mode, defaulting safely for old installs. */
  fun activeScaleMode(): VideoWallpaperScaleMode = replacementLock.withLock {
    ensureStorageDirectory()
    recoverPromotionLocked(allowCommittedJournalRead = true)
    readActiveScaleModeLocked()
  }

  /** Opens the active video and reads its mode while promotion is excluded by the shared lock. */
  internal fun openActiveSnapshot(): ActiveVideoSnapshot = replacementLock.withLock {
    ensureStorageDirectory()
    recoverPromotionLocked(allowCommittedJournalRead = true)
    val input = FileInputStream(activeFile)
    try {
      val scaleMode = readActiveScaleModeLocked()
      ActiveVideoSnapshot(input, scaleMode)
    } catch (error: Exception) {
      input.close()
      throw error
    }
  }

  /** Removes abandoned temporary candidates left behind by a process interruption. */
  fun cleanupTemporaryFiles(): Int = mutationLock.withLock { beginMutationLocked() }

  /** Recovers an interrupted promotion and removes abandoned candidates before a mutation. */
  private fun beginMutationLocked(): Int = replacementLock.withLock {
    ensureStorageDirectory()
    recoverPromotionLocked()
    cleanupTemporaryFilesLocked()
  }

  /**
   * Copies and validates outside [replacementLock], which the wallpaper engine takes on the main
   * thread. A network or large-file source can take minutes. Only the final rename is exclusive.
   */
  private fun prepareLocked(
    source: InputStream,
    destination: File,
    onReplaced: ((VideoMetadata) -> Unit)? = null,
  ): PreparedVideo {
    var temporaryFile: File? = null
    try {
      temporaryFile = fileSystem.createTempFile(storageDirectory, tempFilePrefix(), TEMP_FILE_SUFFIX)
      val metadata = if (fileSystem === DefaultVideoFileSystem && validator === DEFAULT_VALIDATOR) {
        val streamSha256 = copyStreamAndDigest(source, temporaryFile)
        val cached = synchronized(validatedStreamCacheLock) {
          validatedStreamMetadataCache[streamSha256]
        }
        cached ?: validator.validate(temporaryFile).also { validated ->
          synchronized(validatedStreamCacheLock) {
            validatedStreamMetadataCache[streamSha256] = validated
          }
        }
      } else {
        fileSystem.copyAndSync(source, temporaryFile)
        validator.validate(temporaryFile)
      }
      replacementLock.withLock { fileSystem.replaceAtomically(temporaryFile, destination) }
      onReplaced?.invoke(metadata)
      return PreparedVideo(destination, metadata)
    } finally {
      temporaryFile?.let(fileSystem::delete)
    }
  }

  private fun prepareFileLocked(
    source: File,
    destination: File,
    onReplaced: ((VideoMetadata) -> Unit)? = null,
  ): PreparedVideo {
    var temporaryFile: File? = null
    try {
      temporaryFile = fileSystem.createTempFile(storageDirectory, tempFilePrefix(), TEMP_FILE_SUFFIX)
      fileSystem.copyFileAndSync(source, temporaryFile)
      val metadata = validator.validate(temporaryFile)
      replacementLock.withLock { fileSystem.replaceAtomically(temporaryFile, destination) }
      onReplaced?.invoke(metadata)
      return PreparedVideo(destination, metadata)
    } finally {
      temporaryFile?.let(fileSystem::delete)
    }
  }

  private fun stagePendingReuseLocked(active: File, metadata: VideoMetadata): Boolean {
    if (!active.isFile) return false
    val activeLength = active.length()
    if (activeLength <= 0L) return false
    val activeLastModified = active.lastModified()
    val stat = statFilePrecise(active.path)
    val payload = buildString {
      append("REUSE|")
      if (stat != null) {
        append("S|${stat.dev}|${stat.ino}|${stat.size}|${stat.mtimeSec}|${stat.mtimeNsec}|${stat.ctimeSec}|${stat.ctimeNsec}|")
      } else {
        append("F|0|0|$activeLength|$activeLastModified|0|0|0|")
      }
      append("${metadata.mimeType}|${metadata.width}|${metadata.height}|${metadata.rotationDegrees}|${metadata.durationMillis}")
    }
    var tempFile: File? = null
    return try {
      val stagedTemp = fileSystem.createTempFile(storageDirectory, tempFilePrefix(), TEMP_FILE_SUFFIX)
      tempFile = stagedTemp
      ByteArrayInputStream(payload.toByteArray(StandardCharsets.UTF_8)).use { input ->
        fileSystem.copyAndSync(input, stagedTemp)
      }
      replacementLock.withLock {
        fileSystem.replaceAtomically(stagedTemp, pendingReuseFile)
        tempFile = null
        // Never leave a stale pending.mp4 alongside pending_reuse.
        runCatching { fileSystem.delete(pendingFile) }
        runCatching { fileSystem.delete(pendingMetadataFile) }
      }
      true
    } catch (_: Exception) {
      false
    } finally {
      tempFile?.let(fileSystem::delete)
    }
  }

  private fun readValidPendingReuseLocked(active: File): VideoMetadata? {
    if (!active.isFile || !pendingReuseFile.isFile) return null
    return runCatching {
      val parts = pendingReuseFile.readText(StandardCharsets.UTF_8).trim().split('|')
      if (parts.size != 14 || parts[0] != "REUSE") return@runCatching null
      val kind = parts[1]
      val dev = parts[2].toLongOrNull() ?: return@runCatching null
      val ino = parts[3].toLongOrNull() ?: return@runCatching null
      val size = parts[4].toLongOrNull() ?: return@runCatching null
      val mtimeSec = parts[5].toLongOrNull() ?: return@runCatching null
      val mtimeNsec = parts[6].toLongOrNull() ?: return@runCatching null
      val ctimeSec = parts[7].toLongOrNull() ?: return@runCatching null
      val ctimeNsec = parts[8].toLongOrNull() ?: return@runCatching null
      if (kind == "S") {
        val currentStat = statFilePrecise(active.path) ?: return@runCatching null
        if (currentStat.dev != dev ||
          currentStat.ino != ino ||
          currentStat.size != size ||
          currentStat.mtimeSec != mtimeSec ||
          currentStat.mtimeNsec != mtimeNsec ||
          currentStat.ctimeSec != ctimeSec ||
          currentStat.ctimeNsec != ctimeNsec
        ) {
          return@runCatching null
        }
      } else if (kind == "F") {
        if (active.length() != size || active.lastModified() != mtimeSec) {
          return@runCatching null
        }
      } else {
        return@runCatching null
      }
      val mimeType = parts[9].takeIf { it.startsWith("video/") } ?: return@runCatching null
      val width = parts[10].toIntOrNull()?.takeIf { it > 0 } ?: return@runCatching null
      val height = parts[11].toIntOrNull()?.takeIf { it > 0 } ?: return@runCatching null
      val rotation = parts[12].toIntOrNull() ?: return@runCatching null
      val duration = parts[13].toLongOrNull()?.takeIf { it > 0L } ?: return@runCatching null
      VideoMetadata(mimeType, width, height, rotation, duration)
    }.getOrNull()
  }

  private fun publishPendingReuseCandidateLocked(
    directoryKey: String,
    token: Any,
    active: File,
    metadata: VideoMetadata,
  ) {
    pendingCandidateTokensByDirectory[directoryKey] = token
    preparedPendingToken = token
    pendingSnapshotsByDirectory[directoryKey] = PendingValidationSnapshot(
      token = token,
      pendingLength = active.length(),
      pendingLastModified = active.lastModified(),
      pendingStat = statFilePrecise(active.path),
      metadata = metadata,
      validator = validator,
    )
  }

  private fun publishPendingCandidateLocked(
    directoryKey: String,
    token: Any,
    destination: File,
    metadata: VideoMetadata,
  ) {
    pendingCandidateTokensByDirectory[directoryKey] = token
    preparedPendingToken = token
    val stat = statFilePrecise(destination.path)
    pendingSnapshotsByDirectory[directoryKey] = PendingValidationSnapshot(
      token = token,
      pendingLength = destination.length(),
      pendingLastModified = destination.lastModified(),
      pendingStat = stat,
      metadata = metadata,
      validator = validator,
    )
    if (fileSystem === DefaultVideoFileSystem && validator === DEFAULT_VALIDATOR && stat != null) {
      writePersistedPendingMetadataLocked(stat, metadata)
    }
  }

  private fun writePersistedPendingMetadataLocked(stat: PreciseFileStat, metadata: VideoMetadata) {
    runCatching {
      val payload = "${stat.dev}|${stat.ino}|${stat.size}|${stat.mtimeSec}|${stat.mtimeNsec}|" +
        "${stat.ctimeSec}|${stat.ctimeNsec}|" +
        "${metadata.mimeType}|${metadata.width}|${metadata.height}|${metadata.rotationDegrees}|${metadata.durationMillis}"
      // Use tempFilePrefix() ("file.mp4.") so cleanupTemporaryFilesLocked sweeps orphans after crashes.
      val temp = File(storageDirectory, "${tempFilePrefix()}meta.${java.util.UUID.randomUUID()}$TEMP_FILE_SUFFIX")
      try {
        FileOutputStream(temp).use { out ->
          out.write(payload.toByteArray(StandardCharsets.UTF_8))
        }
        if (!temp.renameTo(pendingMetadataFile)) {
          temp.delete()
        }
        Unit
      } catch (_: Throwable) {
        temp.delete()
        Unit
      }
    }
  }

  private fun readPersistedPendingMetadataLocked(
    pending: File,
    pendingStat: PreciseFileStat?,
  ): VideoMetadata? {
    if (pendingStat == null || !pending.isFile || !pendingMetadataFile.isFile) return null
    return runCatching {
      val parts = pendingMetadataFile.readText(StandardCharsets.UTF_8).trim().split('|')
      if (parts.size != 12) return@runCatching null
      val dev = parts[0].toLongOrNull() ?: return@runCatching null
      val ino = parts[1].toLongOrNull() ?: return@runCatching null
      val size = parts[2].toLongOrNull() ?: return@runCatching null
      val mtimeSec = parts[3].toLongOrNull() ?: return@runCatching null
      val mtimeNsec = parts[4].toLongOrNull() ?: return@runCatching null
      val ctimeSec = parts[5].toLongOrNull() ?: return@runCatching null
      val ctimeNsec = parts[6].toLongOrNull() ?: return@runCatching null
      if (dev != pendingStat.dev ||
        ino != pendingStat.ino ||
        size != pendingStat.size ||
        mtimeSec != pendingStat.mtimeSec ||
        mtimeNsec != pendingStat.mtimeNsec ||
        ctimeSec != pendingStat.ctimeSec ||
        ctimeNsec != pendingStat.ctimeNsec
      ) {
        return@runCatching null
      }
      val mimeType = parts[7].takeIf { it.startsWith("video/") } ?: return@runCatching null
      val width = parts[8].toIntOrNull()?.takeIf { it > 0 } ?: return@runCatching null
      val height = parts[9].toIntOrNull()?.takeIf { it > 0 } ?: return@runCatching null
      val rotation = parts[10].toIntOrNull() ?: return@runCatching null
      val duration = parts[11].toLongOrNull()?.takeIf { it > 0L } ?: return@runCatching null
      VideoMetadata(mimeType, width, height, rotation, duration)
    }.getOrNull()
  }

  private fun matchCachedFingerprintLocked(
    source: File,
    destination: File,
    cached: VideoFingerprint?,
  ): VideoMetadata? {
    if (cached == null || cached.validator !== validator) {
      return null
    }
    // O(1) Os.stat fast path: when device, inode, size, and nanosecond mtime all match on both
    // source and destination, skip canonicalPath resolution and disk hash reads.
    if (cached.sourceStat != null && cached.targetStat != null && source.path == cached.sourceRawPath) {
      val currentSourceStat = statFilePrecise(source.path)
      if (currentSourceStat == cached.sourceStat) {
        val currentTargetStat = statFilePrecise(destination.path)
        if (currentTargetStat == cached.targetStat) {
          return cached.metadata
        }
      }
    }
    if (!source.isFile || !destination.isFile) {
      return null
    }
    val sourceLength = source.length()
    if (sourceLength <= 0L || sourceLength != cached.sourceLength) {
      return null
    }
    if (source.lastModified() != cached.sourceLastModified) {
      return null
    }
    val sourceCanonicalPath = runCatching { source.canonicalPath }.getOrElse { source.absolutePath }
    if (sourceCanonicalPath != cached.sourceCanonicalPath) {
      return null
    }
    if (destination.length() != cached.targetLength || destination.lastModified() != cached.targetLastModified) {
      return null
    }
    val expectedHash = cached.sampledHashHex ?: return null
    val sampledHash = computeSampledSha256(source) ?: return null
    return if (sampledHash == expectedHash) cached.metadata else null
  }

  private fun snapshotSourceFile(source: File): SourceFileSnapshot? {
    if (!source.isFile) return null
    val length = source.length()
    if (length <= 0L) return null
    val stat = statFilePrecise(source.path)
    // When nanosecond Os.stat identity is available, avoid the 192 KiB pre-copy disk read.
    val sampledHash = if (stat != null) null else (computeSampledSha256(source) ?: return null)
    val canonicalPath = runCatching { source.canonicalPath }.getOrElse { source.absolutePath }
    val lastModified = source.lastModified()
    return SourceFileSnapshot(
      rawPath = source.path,
      canonicalPath = canonicalPath,
      length = length,
      lastModified = lastModified,
      sampledHashHex = sampledHash,
      stat = stat,
    )
  }

  private fun recordFingerprintLocked(
    fingerprints: MutableMap<String, VideoFingerprint>,
    directoryKey: String,
    sourceSnapshot: SourceFileSnapshot?,
    destination: File,
    metadata: VideoMetadata,
  ) {
    if (sourceSnapshot == null || !destination.isFile) {
      fingerprints.remove(directoryKey)
      return
    }
    fingerprints[directoryKey] = VideoFingerprint(
      sourceRawPath = sourceSnapshot.rawPath,
      sourceCanonicalPath = sourceSnapshot.canonicalPath,
      sourceLength = sourceSnapshot.length,
      sourceLastModified = sourceSnapshot.lastModified,
      sampledHashHex = sourceSnapshot.sampledHashHex,
      sourceStat = sourceSnapshot.stat,
      targetLength = destination.length(),
      targetLastModified = destination.lastModified(),
      targetStat = statFilePrecise(destination.path),
      metadata = metadata,
      validator = validator,
    )
  }

  private fun stageScaleModeLocked(scaleMode: VideoWallpaperScaleMode): File {
    val temporaryFile = fileSystem.createTempFile(storageDirectory, tempFilePrefix(), TEMP_FILE_SUFFIX)
    try {
      ByteArrayInputStream(VideoScaleModePersistence.encode(scaleMode).toByteArray(StandardCharsets.UTF_8)).use {
        fileSystem.copyAndSync(it, temporaryFile)
      }
      return temporaryFile
    } catch (error: Exception) {
      fileSystem.delete(temporaryFile)
      throw error
    }
  }

  private fun writePromotionJournalLocked() {
    val previousMode = if (activeScaleModeFile.isFile) {
      VideoScaleModePersistence.decode(activeScaleModeFile.readText(StandardCharsets.UTF_8)).name
    } else {
      SCALE_MODE_ABSENT
    }
    val candidate = fileSystem.createTempFile(storageDirectory, tempFilePrefix(), TEMP_FILE_SUFFIX)
    try {
      ByteArrayInputStream(previousMode.toByteArray(StandardCharsets.UTF_8)).use {
        fileSystem.copyAndSync(it, candidate)
      }
      fileSystem.replaceAtomically(candidate, promotionJournalFile)
    } finally {
      fileSystem.delete(candidate)
    }
  }

  /** Restores the old generation while pending/reuse exists, or keeps the committed mode after commit. */
  private fun recoverPromotionLocked(allowCommittedJournalRead: Boolean = false) {
    if (!promotionJournalFile.isFile) return

    if (!pendingFile.exists() && !pendingReuseFile.exists()) {
      val journalCleared = runCatching { fileSystem.delete(promotionJournalFile) }.getOrDefault(false)
      if (!journalCleared && !allowCommittedJournalRead) {
        throw IOException("Unable to clear the committed video promotion journal.")
      }
      return
    }

    val previousMode = promotionJournalFile.readText(StandardCharsets.UTF_8).trim()
    if (previousMode == SCALE_MODE_ABSENT) {
      if (!fileSystem.delete(activeScaleModeFile)) {
        throw IOException("Unable to restore the previous video scale mode.")
      }
    } else {
      val candidate = fileSystem.createTempFile(storageDirectory, tempFilePrefix(), TEMP_FILE_SUFFIX)
      try {
        ByteArrayInputStream(previousMode.toByteArray(StandardCharsets.UTF_8)).use {
          fileSystem.copyAndSync(it, candidate)
        }
        fileSystem.replaceAtomically(candidate, activeScaleModeFile)
      } finally {
        fileSystem.delete(candidate)
      }
    }

    if (!fileSystem.delete(promotionJournalFile)) {
      throw IOException("Unable to clear the video promotion journal.")
    }
  }

  private fun readActiveScaleModeLocked(): VideoWallpaperScaleMode {
    return runCatching {
      if (!activeScaleModeFile.isFile) {
        return@runCatching VideoWallpaperScaleMode.CENTER_CROP
      }
      VideoScaleModePersistence.decode(activeScaleModeFile.readText(StandardCharsets.UTF_8))
    }.getOrDefault(VideoWallpaperScaleMode.CENTER_CROP)
  }

  private fun ensureStorageDirectory() {
    if (!storageDirectory.exists() && !storageDirectory.mkdirs()) {
      throw IOException("Unable to create video wallpaper directory: ${storageDirectory.absolutePath}")
    }
    if (!storageDirectory.isDirectory) {
      throw IOException("Video wallpaper storage is not a directory: ${storageDirectory.absolutePath}")
    }
  }

  /** Caller must hold [mutationLock], and the directory must already exist. */
  private fun canonicalStorageDirectoryKey(): String = storageDirectory.canonicalPath

  private fun cleanupTemporaryFilesLocked(): Int {
    return storageDirectory.listFiles()
      ?.asSequence()
      ?.filter { file ->
        file.isFile && file.name.startsWith(tempFilePrefix()) && file.name.endsWith(TEMP_FILE_SUFFIX)
      }
      ?.count { file -> fileSystem.delete(file) }
      ?: 0
  }

  private fun tempFilePrefix(): String = "$ACTIVE_VIDEO_FILE_NAME."

  private val activeScaleModeFile: File
    get() = File(storageDirectory, ACTIVE_SCALE_MODE_FILE_NAME)

  private val promotionJournalFile: File
    get() = File(storageDirectory, PROMOTION_JOURNAL_FILE_NAME)

  private val pendingMetadataFile: File
    get() = File(storageDirectory, PENDING_METADATA_FILE_NAME)

  internal val pendingReuseFile: File
    get() = File(storageDirectory, PENDING_REUSE_FILE_NAME)

  private fun File.isSameFileAs(other: File): Boolean {
    val sourcePath = runCatching { canonicalFile }.getOrElse { absoluteFile }
    val destinationPath = runCatching { other.canonicalFile }.getOrElse { other.absoluteFile }
    return sourcePath == destinationPath
  }

  private data class PreciseFileStat(
    val dev: Long,
    val ino: Long,
    val size: Long,
    val mtimeSec: Long,
    val mtimeNsec: Long,
    val ctimeSec: Long,
    val ctimeNsec: Long,
  )

  private data class SourceFileSnapshot(
    val rawPath: String,
    val canonicalPath: String,
    val length: Long,
    val lastModified: Long,
    val sampledHashHex: String?,
    val stat: PreciseFileStat?,
  )

  private data class VideoFingerprint(
    val sourceRawPath: String,
    val sourceCanonicalPath: String,
    val sourceLength: Long,
    val sourceLastModified: Long,
    val sampledHashHex: String?,
    val sourceStat: PreciseFileStat?,
    val targetLength: Long,
    val targetLastModified: Long,
    val targetStat: PreciseFileStat?,
    val metadata: VideoMetadata,
    val validator: VideoFileValidator,
  )

  private data class PendingValidationSnapshot(
    val token: Any,
    val pendingLength: Long,
    val pendingLastModified: Long,
    val pendingStat: PreciseFileStat?,
    val metadata: VideoMetadata,
    val validator: VideoFileValidator,
  )

  companion object {
    const val ACTIVE_VIDEO_FILE_NAME = "file.mp4"
    const val PENDING_VIDEO_FILE_NAME = "pending.mp4"

    private const val ACTIVE_SCALE_MODE_FILE_NAME = "file.mp4.scale-mode"
    private const val PROMOTION_JOURNAL_FILE_NAME = "file.mp4.promotion-journal"
    private const val PENDING_METADATA_FILE_NAME = "pending.mp4.meta"
    internal const val PENDING_REUSE_FILE_NAME = "file.mp4.pending_reuse"
    private const val SCALE_MODE_ABSENT = "ABSENT"
    private const val TEMP_FILE_SUFFIX = ".tmp"
    private const val FINGERPRINT_SAMPLE_BYTES = 64 * 1024

    private val DEFAULT_VALIDATOR: VideoFileValidator = VideoMetadataValidator()

    // Process-wide locks, shared by separate repository instances. Mutations hold mutationLock
    // for their whole duration, including slow copies, so their temporary files and journal steps
    // never interleave. replacementLock guards only the short active-file hand-off and is the only
    // lock readers take. Always acquire mutationLock before replacementLock.
    private val mutationLock = ReentrantLock()
    private val replacementLock = ReentrantLock()
    // Accessed only while mutationLock is held. Tokens are identity markers, not persisted IDs.
    private val pendingCandidateTokensByDirectory = mutableMapOf<String, Any>()
    private val pendingSnapshotsByDirectory = mutableMapOf<String, PendingValidationSnapshot>()
    private val activeFingerprintsByDirectory = mutableMapOf<String, VideoFingerprint>()
    private val pendingFingerprintsByDirectory = mutableMapOf<String, VideoFingerprint>()
    private val validatedStreamCacheLock = Any()
    private val validatedStreamMetadataCache = object : LinkedHashMap<String, VideoMetadata>(32, 0.75f, true) {
      override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, VideoMetadata>?): Boolean = size > 32
    }

    private fun statFilePrecise(path: String): PreciseFileStat? {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O_MR1) return null
      return try {
        val st = Os.stat(path)
        val mt = st.st_mtim
        val ct = st.st_ctim
        if (st.st_size <= 0L || (mt.tv_nsec == 0L && ct.tv_nsec == 0L)) null else PreciseFileStat(
          dev = st.st_dev,
          ino = st.st_ino,
          size = st.st_size,
          mtimeSec = mt.tv_sec,
          mtimeNsec = mt.tv_nsec,
          ctimeSec = ct.tv_sec,
          ctimeNsec = ct.tv_nsec,
        )
      } catch (_: Throwable) {
        null
      }
    }

    private fun copyStreamAndDigest(source: InputStream, destination: File): String {
      val digest = MessageDigest.getInstance("SHA-256")
      val buffer = ByteArray(256 * 1024)
      FileOutputStream(destination).use { output ->
        while (true) {
          val read = source.read(buffer)
          if (read < 0) break
          if (read > 0) {
            output.write(buffer, 0, read)
            digest.update(buffer, 0, read)
          }
        }
        output.flush()
        output.channel.force(false)
      }
      return bytesToHex(digest.digest())
    }

    internal fun computeSampledSha256(file: File): String? {
      return runCatching {
        val digest = MessageDigest.getInstance("SHA-256")
        RandomAccessFile(file, "r").use { raf ->
          val length = raf.length()
          for (shift in 56 downTo 0 step 8) {
            digest.update(((length ushr shift) and 0xFFL).toByte())
          }
          val buffer = ByteArray(FINGERPRINT_SAMPLE_BYTES)
          if (length <= FINGERPRINT_SAMPLE_BYTES * 3L) {
            updateDigest(raf, digest, buffer, length)
          } else {
            updateDigest(raf, digest, buffer, FINGERPRINT_SAMPLE_BYTES.toLong())
            raf.seek((length - FINGERPRINT_SAMPLE_BYTES) / 2L)
            updateDigest(raf, digest, buffer, FINGERPRINT_SAMPLE_BYTES.toLong())
            raf.seek(length - FINGERPRINT_SAMPLE_BYTES)
            updateDigest(raf, digest, buffer, FINGERPRINT_SAMPLE_BYTES.toLong())
          }
        }
        bytesToHex(digest.digest())
      }.getOrNull()
    }

    private fun updateDigest(raf: RandomAccessFile, digest: MessageDigest, buffer: ByteArray, byteCount: Long) {
      var remaining = byteCount
      while (remaining > 0L) {
        val toRead = minOf(buffer.size.toLong(), remaining).toInt()
        val read = raf.read(buffer, 0, toRead)
        if (read <= 0) break
        digest.update(buffer, 0, read)
        remaining -= read.toLong()
      }
    }

    private fun bytesToHex(bytes: ByteArray): String {
      val chars = CharArray(bytes.size * 2)
      for (index in bytes.indices) {
        val value = bytes[index].toInt() and 0xFF
        chars[index * 2] = HEX_DIGITS[value ushr 4]
        chars[index * 2 + 1] = HEX_DIGITS[value and 0x0F]
      }
      return String(chars)
    }

    private val HEX_DIGITS = charArrayOf(
      '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
    )
  }
}

internal object VideoScaleModePersistence {
  fun encode(scaleMode: VideoWallpaperScaleMode): String = scaleMode.name

  fun decode(value: String?): VideoWallpaperScaleMode {
    return when (value?.trim()) {
      VideoWallpaperScaleMode.FIT_CENTER.name -> VideoWallpaperScaleMode.FIT_CENTER
      else -> VideoWallpaperScaleMode.CENTER_CROP
    }
  }

  fun readExact(file: File): VideoWallpaperScaleMode? {
    return runCatching {
      when (file.readText(StandardCharsets.UTF_8).trim()) {
        VideoWallpaperScaleMode.FIT_CENTER.name -> VideoWallpaperScaleMode.FIT_CENTER
        VideoWallpaperScaleMode.CENTER_CROP.name -> VideoWallpaperScaleMode.CENTER_CROP
        else -> null
      }
    }.getOrNull()
  }
}
