package com.codenameakshay.async_wallpaper

import android.app.Activity
import android.app.WallpaperManager
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import kotlin.concurrent.withLock

/**
 * Applies a structured static-wallpaper request without requiring a foreground Activity for the
 * direct path. System UI strategies are intentionally kept separate from bitmap application so
 * their caller can dispatch them on the main thread with a current Activity.
 */
class StaticWallpaperEngine(
  context: Context,
  private val sourceLoader: WallpaperSourceLoader = WallpaperSourceLoader(context.applicationContext),
  private val wallpaperManagerProvider: () -> WallpaperManager = {
    WallpaperManager.getInstance(context.applicationContext)
  },
) {
  private val appContext = context.applicationContext

  /** Applies [request] directly, returning structured failures instead of throwing. */
  fun applyDirect(request: StaticWallpaperRequestData): OperationResultData {
    val validated = validate(request) ?: return invalidRequest(request.target)
    return when (validated.strategy) {
      WallpaperApplyStrategyData.SYSTEM_CROPPER,
      WallpaperApplyStrategyData.SYSTEM_PICKER,
      -> OperationResultPolicy.failed(
        validated.target,
        code = ERROR_UI_STRATEGY_REQUIRES_FOREGROUND,
        message = "The requested system UI strategy must run with a foreground Activity.",
      )
      WallpaperApplyStrategyData.DIRECT,
      WallpaperApplyStrategyData.AUTOMATIC,
      -> applyBitmap(validated)
    }
  }

  /**
   * Opens Android's crop-and-set flow. It never reports an applied wallpaper because control is
   * handed to the system UI after this method returns.
   */
  fun openSystemCropper(
    request: StaticWallpaperRequestData,
    activity: Activity?,
  ): OperationResultData {
    val validated = validate(request) ?: return invalidRequest(request.target)
    if (validated.strategy != WallpaperApplyStrategyData.SYSTEM_CROPPER) {
      return OperationResultPolicy.failed(
        validated.target,
        code = ERROR_INVALID_REQUEST,
        message = "The system cropper can only be used with the systemCropper strategy.",
      )
    }
    val liveActivity = activity.takeIf { it.isUsable() }
      ?: return OperationResultPolicy.foregroundRequired(validated.target)
    val uri = validated.source.contentUri
      ?.takeIf { validated.source.kind == WallpaperSourceKindData.CONTENT_URI }
      ?.let(Uri::parse)
      ?.takeIf { it.scheme.equals(CONTENT_SCHEME, ignoreCase = true) && !it.authority.isNullOrBlank() }
      ?: return OperationResultPolicy.failed(
        validated.target,
        code = ERROR_SYSTEM_CROPPER_REQUIRES_CONTENT_URI,
        message = "The system cropper requires a readable content URI source.",
      )
    val mimeType = try {
      appContext.contentResolver.getType(uri)
    } catch (_: SecurityException) {
      null
    }
    cropperSourceError(mimeType)?.let { (code, message) ->
      return OperationResultPolicy.failed(validated.target, code = code, message = message)
    }

    return try {
      val intent = wallpaperManagerProvider().getCropAndSetWallpaperIntent(uri)
      val resolvedIntent = AndroidCapabilities.resolveExplicit(liveActivity.packageManager, intent)
      if (resolvedIntent == null) {
        OperationResultPolicy.failed(
          validated.target,
          code = ERROR_SYSTEM_UI_UNAVAILABLE,
          message = "This device has no app that can crop and set wallpapers.",
        )
      } else {
        liveActivity.startActivity(resolvedIntent)
        OperationResultPolicy.previewOpened(validated.target)
      }
    } catch (_: ActivityNotFoundException) {
      OperationResultPolicy.failed(
        validated.target,
        code = ERROR_SYSTEM_UI_UNAVAILABLE,
        message = "This device has no app that can crop and set wallpapers.",
      )
    } catch (error: SecurityException) {
      OperationResultPolicy.failed(
        validated.target,
        code = ERROR_PERMISSION_DENIED,
        message = "Permission to open the wallpaper cropper was denied.",
        details = error.message,
      )
    } catch (error: Exception) {
      OperationResultPolicy.failed(
        validated.target,
        code = ERROR_SYSTEM_UI_FAILED,
        message = "Unable to open the wallpaper cropper.",
        details = error.message,
      )
    }
  }

  /** Opens the system wallpaper picker and reports only that user confirmation is outstanding. */
  fun openSystemPicker(
    request: StaticWallpaperRequestData,
    activity: Activity?,
  ): OperationResultData {
    val validated = validate(request) ?: return invalidRequest(request.target)
    if (validated.strategy != WallpaperApplyStrategyData.SYSTEM_PICKER) {
      return OperationResultPolicy.failed(
        validated.target,
        code = ERROR_INVALID_REQUEST,
        message = "The system picker can only be used with the systemPicker strategy.",
      )
    }
    val liveActivity = activity.takeIf { it.isUsable() }
      ?: return OperationResultPolicy.foregroundRequired(validated.target)
    val intent = Intent(Intent.ACTION_SET_WALLPAPER)
    return try {
      val resolvedIntent = AndroidCapabilities.resolveExplicit(liveActivity.packageManager, intent)
      if (resolvedIntent == null) {
        OperationResultPolicy.failed(
          validated.target,
          code = ERROR_SYSTEM_UI_UNAVAILABLE,
          message = "This device has no system wallpaper picker.",
        )
      } else {
        liveActivity.startActivity(resolvedIntent)
        OperationResultPolicy.awaitingUserConfirmation(validated.target)
      }
    } catch (_: ActivityNotFoundException) {
      OperationResultPolicy.failed(
        validated.target,
        code = ERROR_SYSTEM_UI_UNAVAILABLE,
        message = "This device has no system wallpaper picker.",
      )
    } catch (error: SecurityException) {
      OperationResultPolicy.failed(
        validated.target,
        code = ERROR_PERMISSION_DENIED,
        message = "Permission to open the system wallpaper picker was denied.",
        details = error.message,
      )
    } catch (error: Exception) {
      OperationResultPolicy.failed(
        validated.target,
        code = ERROR_SYSTEM_UI_FAILED,
        message = "Unable to open the system wallpaper picker.",
        details = error.message,
      )
    }
  }

  /** Rejects malformed nested Pigeon data before any Android or bitmap work starts. */
  fun validate(request: StaticWallpaperRequestData): ValidatedStaticWallpaperRequest? {
    val source = request.source ?: return null
    val target = request.target ?: return null
    val scaleMode = request.scaleMode ?: return null
    val strategy = request.strategy ?: return null
    if (!source.hasValueForKind()) {
      return null
    }
    return ValidatedStaticWallpaperRequest(source, target, scaleMode, strategy)
  }

  private fun applyBitmap(request: ValidatedStaticWallpaperRequest): OperationResultData {
    val capability = AndroidCapabilities.staticWallpaperSupport(appContext)
    if (!capability.wallpaperSupported) {
      return OperationResultPolicy.unsupported(
        request.target,
        code = ERROR_WALLPAPER_UNSUPPORTED,
        message = "This device does not support static wallpapers.",
      )
    }
    if (!capability.settingAllowed) {
      return OperationResultPolicy.unsupported(
        request.target,
        code = ERROR_WALLPAPER_NOT_ALLOWED,
        message = "Wallpaper changes are restricted on this device.",
      )
    }

    val (targetWidth, targetHeight) = BitmapTransformer.wallpaperCanvasSize(appContext)
    val sourceFingerprint = resolveInitialFingerprint(request.source)
    var preparedKey = sourceFingerprint?.let {
      "$it|${targetWidth}x${targetHeight}|${request.scaleMode.name}"
    }

    // Fast Path 0: authoritative OS WallpaperManager.getWallpaperId short-circuit. BOTH checks both
    // screens under wallpaperMutationLock (skipping when busy); applyBothScreens decides partial
    // skips under the lock.
    val initialKey = preparedKey
    if (initialKey != null) {
      val manager by lazy(LazyThreadSafetyMode.NONE) { wallpaperManagerProvider() }
      when (request.target) {
        WallpaperTargetData.HOME -> {
          if (WallpaperFastCache.isAlreadyApplied(manager, WallpaperManager.FLAG_SYSTEM, initialKey)) {
            return OperationResultPolicy.applied(WallpaperTargetData.HOME)
          }
        }
        WallpaperTargetData.LOCK -> {
          if (WallpaperFastCache.isAlreadyApplied(manager, WallpaperManager.FLAG_LOCK, initialKey)) {
            return OperationResultPolicy.applied(WallpaperTargetData.LOCK)
          }
        }
        WallpaperTargetData.BOTH -> {
          if (bothScreensAlreadyApplied { flag -> WallpaperFastCache.isAlreadyApplied(manager, flag, initialKey) }) {
            return OperationResultPolicy.applied(WallpaperTargetData.BOTH)
          }
        }
      }
    }

    // Fast Path 1: reuse pre-encoded display-sized stream from memory cache.
    if (preparedKey != null) {
      val cachedBytes = WallpaperFastCache.getPreparedStream(preparedKey)
      if (cachedBytes != null) {
        return applyPreparedStream(
          target = request.target,
          encodedBytes = cachedBytes,
          length = cachedBytes.size,
          targetWidth = targetWidth,
          targetHeight = targetHeight,
          preparedKey = preparedKey,
        )
      }
    }

    // Fast Path 2: zero-decode passthrough for upright exact-display-size JPEG/PNG files/bytes.
    val passthroughBytes = tryExactMatchPassthrough(request.source, targetWidth, targetHeight)
    if (passthroughBytes != null) {
      if (preparedKey != null) {
        WallpaperFastCache.putPreparedStream(preparedKey, passthroughBytes, appContext)
      }
      return applyPreparedStream(
        target = request.target,
        encodedBytes = passthroughBytes,
        length = passthroughBytes.size,
        targetWidth = targetWidth,
        targetHeight = targetHeight,
        preparedKey = preparedKey,
      )
    }

    // Fast Path 3: target-aware decode + transform + encode once outside wallpaperMutationLock.
    // Preserves lossless PNG encoding for PNG sources or bitmaps with alpha, and uses fast NEON
    // JPEG Q95 encoding for opaque photographic sources (JPEG/WebP/HEIF).
    var sourceBitmap: Bitmap? = null
    var transformedBitmap: Bitmap? = null
    return try {
      val loaded = sourceLoader.loadWithMetadata(
        source = request.source,
        targetWidth = targetWidth,
        targetHeight = targetHeight,
        scaleMode = request.scaleMode,
      )
      sourceBitmap = loaded.bitmap
      if (preparedKey == null && loaded.contentFingerprint != null) {
        val loadedKey = "${loaded.contentFingerprint}|${targetWidth}x${targetHeight}|${request.scaleMode.name}"
        preparedKey = loadedKey
        val manager = wallpaperManagerProvider()
        when (request.target) {
          WallpaperTargetData.HOME -> {
            if (WallpaperFastCache.isAlreadyApplied(manager, WallpaperManager.FLAG_SYSTEM, loadedKey)) {
              sourceBitmap.recycleOwned()
              sourceBitmap = null
              return OperationResultPolicy.applied(WallpaperTargetData.HOME)
            }
          }
          WallpaperTargetData.LOCK -> {
            if (WallpaperFastCache.isAlreadyApplied(manager, WallpaperManager.FLAG_LOCK, loadedKey)) {
              sourceBitmap.recycleOwned()
              sourceBitmap = null
              return OperationResultPolicy.applied(WallpaperTargetData.LOCK)
            }
          }
          WallpaperTargetData.BOTH -> {
            if (bothScreensAlreadyApplied { flag -> WallpaperFastCache.isAlreadyApplied(manager, flag, loadedKey) }) {
              sourceBitmap.recycleOwned()
              sourceBitmap = null
              return OperationResultPolicy.applied(WallpaperTargetData.BOTH)
            }
          }
        }
      }
      transformedBitmap = BitmapTransformer.transform(
        bitmap = sourceBitmap,
        mode = request.scaleMode,
        targetWidth = targetWidth,
        targetHeight = targetHeight,
      )
      val useLosslessPng = loaded.sourceMimeType.equals(MIME_PNG, ignoreCase = true) ||
        transformedBitmap.hasAlpha()
      val compressFormat = if (useLosslessPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
      val compressQuality = if (useLosslessPng) 100 else JPEG_ENCODE_QUALITY
      val encodedStream = DirectByteArrayOutputStream(ENCODED_STREAM_INITIAL_BYTES)
      val compressed = transformedBitmap.compress(
        compressFormat,
        compressQuality,
        encodedStream,
      )
      // Recycle bitmaps immediately before acquiring the mutation lock / invoking WallpaperManager IPC.
      transformedBitmap.recycleOwned(except = sourceBitmap)
      transformedBitmap = null
      sourceBitmap.recycleOwned()
      sourceBitmap = null

      if (!compressed || encodedStream.size() == 0) {
        throw IOException("Unable to encode the transformed wallpaper bitmap.")
      }
      val encodedBytes: ByteArray
      val encodedLength: Int
      if (preparedKey != null) {
        encodedBytes = encodedStream.toExactByteArray()
        encodedLength = encodedBytes.size
        WallpaperFastCache.putPreparedStream(preparedKey, encodedBytes, appContext)
      } else {
        encodedBytes = encodedStream.rawBuffer()
        encodedLength = encodedStream.size()
      }
      applyPreparedStream(
        target = request.target,
        encodedBytes = encodedBytes,
        length = encodedLength,
        targetWidth = targetWidth,
        targetHeight = targetHeight,
        preparedKey = preparedKey,
      )
    } catch (error: WallpaperSourceException) {
      OperationResultPolicy.failed(
        request.target,
        code = error.code,
        message = error.message ?: "Unable to load the wallpaper source.",
      )
    } catch (error: SecurityException) {
      OperationResultPolicy.failed(
        request.target,
        code = ERROR_PERMISSION_DENIED,
        message = "Permission to set the wallpaper was denied.",
        details = error.message,
      )
    } catch (error: OutOfMemoryError) {
      OperationResultPolicy.failed(
        request.target,
        code = ERROR_OUT_OF_MEMORY,
        message = "The wallpaper image could not be transformed within available memory.",
      )
    } catch (error: Exception) {
      OperationResultPolicy.failed(
        request.target,
        code = ERROR_WALLPAPER_APPLY_FAILED,
        message = "Unable to apply the static wallpaper.",
        details = error.message,
      )
    } finally {
      transformedBitmap.recycleOwned(except = sourceBitmap)
      sourceBitmap.recycleOwned()
    }
  }

  private fun resolveInitialFingerprint(source: WallpaperSourceData): String? {
    if (source.kind == WallpaperSourceKindData.URL) {
      val rawUrl = source.url?.takeIf { it.isNotBlank() } ?: return null
      val normalizedUrl = try {
        HttpsSourceUrlParser.parse(rawUrl, allowUserInfo = false).toString()
      } catch (_: Exception) {
        return null
      }
      val freshCached = WallpaperFastCache.getUrl(appContext, normalizedUrl) ?: return null
      return WallpaperFastCache.bytesFingerprint(freshCached.bytes)
    }
    return WallpaperFastCache.sourceFingerprint(source)
  }

  private fun tryExactMatchPassthrough(
    source: WallpaperSourceData,
    targetWidth: Int,
    targetHeight: Int,
  ): ByteArray? {
    if (targetWidth.toLong() * targetHeight.toLong() > sourceLoader.maxDecodedPixels) {
      return null
    }
    return when (source.kind) {
      WallpaperSourceKindData.FILE_PATH -> {
        val path = source.filePath?.takeIf { it.isNotBlank() } ?: return null
        val file = File(path)
        if (!file.isFile || !file.canRead()) return null
        val fileLength = file.length()
        if (fileLength !in 1L..sourceLoader.maxEncodedBytes || fileLength > Int.MAX_VALUE) {
          return null
        }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val bytes = try {
          FileInputStream(file).use { fis ->
            BitmapFactory.decodeFileDescriptor(fis.fd, null, opts)
            if (
              opts.outMimeType != MIME_JPEG ||
              opts.outWidth != targetWidth ||
              opts.outHeight != targetHeight
            ) {
              return null
            }
            fis.channel.position(0L)
            val orientation = ExifInterface(fis.fd).getAttributeInt(
              ExifInterface.TAG_ORIENTATION,
              ExifInterface.ORIENTATION_NORMAL,
            )
            if (
              orientation != ExifInterface.ORIENTATION_NORMAL &&
              orientation != ExifInterface.ORIENTATION_UNDEFINED
            ) {
              return null
            }
            fis.channel.position(0L)
            val result = ByteArray(fileLength.toInt())
            var offset = 0
            while (offset < result.size) {
              val read = fis.read(result, offset, result.size - offset)
              if (read < 0) break
              offset += read
            }
            if (offset != result.size) return null
            result
          }
        } catch (_: Exception) {
          return null
        }
        if (!verifyJpegIntegrity(bytes)) {
          return null
        }
        bytes
      }
      WallpaperSourceKindData.BYTES -> {
        val bytes = source.bytes ?: return null
        if (bytes.isEmpty() || bytes.size.toLong() > sourceLoader.maxEncodedBytes) {
          return null
        }
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (
          opts.outMimeType != MIME_JPEG ||
          opts.outWidth != targetWidth ||
          opts.outHeight != targetHeight
        ) {
          return null
        }
        val orientation = try {
          ByteArrayInputStream(bytes).use { input ->
            ExifInterface(input).getAttributeInt(
              ExifInterface.TAG_ORIENTATION,
              ExifInterface.ORIENTATION_NORMAL,
            )
          }
        } catch (_: Exception) {
          return null
        }
        if (
          orientation != ExifInterface.ORIENTATION_NORMAL &&
          orientation != ExifInterface.ORIENTATION_UNDEFINED
        ) {
          return null
        }
        if (!verifyJpegIntegrity(bytes)) {
          return null
        }
        bytes.copyOf()
      }
      else -> null
    }
  }

  private fun verifyJpegIntegrity(bytes: ByteArray): Boolean {
    if (bytes.size < 4) return false
    if (bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return false
    val scanStart = (bytes.size - JPEG_EOI_TAIL_SCAN_BYTES).coerceAtLeast(2)
    var index = bytes.size - 2
    while (index >= scanStart) {
      if (bytes[index] == 0xFF.toByte() && bytes[index + 1] == 0xD9.toByte()) {
        return true
      }
      index--
    }
    val probeOpts = BitmapFactory.Options().apply {
      inSampleSize = 8
      inPreferredConfig = Bitmap.Config.RGB_565
    }
    val probe = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, probeOpts) ?: return false
    probe.recycle()
    return true
  }

  private fun applyPreparedStream(
    target: WallpaperTargetData,
    encodedBytes: ByteArray,
    length: Int,
    targetWidth: Int,
    targetHeight: Int,
    preparedKey: String?,
  ): OperationResultData {
    val manager = wallpaperManagerProvider()
    return when (target) {
      WallpaperTargetData.HOME -> applyOneStream(
        manager = manager,
        target = target,
        encodedBytes = encodedBytes,
        length = length,
        targetWidth = targetWidth,
        targetHeight = targetHeight,
        flag = WallpaperManager.FLAG_SYSTEM,
        preparedKey = preparedKey,
      )
      WallpaperTargetData.LOCK -> applyOneStream(
        manager = manager,
        target = target,
        encodedBytes = encodedBytes,
        length = length,
        targetWidth = targetWidth,
        targetHeight = targetHeight,
        flag = WallpaperManager.FLAG_LOCK,
        preparedKey = preparedKey,
      )
      WallpaperTargetData.BOTH -> applyBothStream(
        manager = manager,
        encodedBytes = encodedBytes,
        length = length,
        targetWidth = targetWidth,
        targetHeight = targetHeight,
        preparedKey = preparedKey,
      )
    }
  }

  private fun applyOneStream(
    manager: WallpaperManager,
    target: WallpaperTargetData,
    encodedBytes: ByteArray,
    length: Int,
    targetWidth: Int,
    targetHeight: Int,
    flag: Int,
    preparedKey: String?,
  ): OperationResultData {
    return try {
      applySingleScreen(
        apply = { setStreamLocked(manager, encodedBytes, length, targetWidth, targetHeight, flag) },
        recordApplied = { returnedId -> recordAppliedFlag(manager, flag, returnedId, preparedKey) },
      )
      OperationResultPolicy.applied(target)
    } catch (error: Exception) {
      if (error is SecurityException) {
        AndroidCapabilities.invalidateSetWallpaperAllowed()
      }
      OperationResultPolicy.failed(
        target,
        code = errorCodeForStaticApply(error),
        message = "Unable to apply the requested wallpaper target.",
        details = error.message,
      )
    }
  }

  private fun applyBothStream(
    manager: WallpaperManager,
    encodedBytes: ByteArray,
    length: Int,
    targetWidth: Int,
    targetHeight: Int,
    preparedKey: String?,
  ): OperationResultData = applyBothScreens(
    isApplied = { flag ->
      preparedKey != null && WallpaperFastCache.isAlreadyApplied(manager, flag, preparedKey)
    },
    applyTarget = { flag ->
      applyTargetStreamResultLocked(
        manager = manager,
        encodedBytes = encodedBytes,
        length = length,
        targetWidth = targetWidth,
        targetHeight = targetHeight,
        flag = flag,
        preparedKey = preparedKey,
      )
    },
    applyCombined = {
      val combinedId = setStreamLocked(
        manager = manager,
        encodedBytes = encodedBytes,
        length = length,
        targetWidth = targetWidth,
        targetHeight = targetHeight,
        flag = WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK,
      )
      recordAppliedBoth(manager, combinedId, preparedKey)
    },
  )

  private fun applyTargetStreamResultLocked(
    manager: WallpaperManager,
    encodedBytes: ByteArray,
    length: Int,
    targetWidth: Int,
    targetHeight: Int,
    flag: Int,
    preparedKey: String?,
  ): TargetResultData = applyTargetStreamResult(
    apply = {
      val returnedId = setStreamLocked(
        manager = manager,
        encodedBytes = encodedBytes,
        length = length,
        targetWidth = targetWidth,
        targetHeight = targetHeight,
        flag = flag,
      )
      recordAppliedFlag(manager, flag, returnedId, preparedKey)
    },
  )

  private fun setStreamLocked(
    manager: WallpaperManager,
    encodedBytes: ByteArray,
    length: Int,
    targetWidth: Int,
    targetHeight: Int,
    flag: Int,
  ): Int {
    // The stream is already cropped and sized to the exact display canvas (targetWidth x targetHeight).
    // Passing null for visibleCropHint matches WallpaperRotationEngine and avoids forcing an extra
    // explicit crop hint pass in WallpaperManagerService.
    return ByteArrayInputStream(encodedBytes, 0, length).use { stream ->
      manager.setStream(
        stream,
        null,
        true,
        flag,
      )
    }
  }

  private fun recordAppliedFlag(
    manager: WallpaperManager,
    flag: Int,
    returnedId: Int,
    preparedKey: String?,
  ) {
    if (preparedKey == null) {
      WallpaperFastCache.invalidateApplied(flag)
      return
    }
    val effectiveId = returnedId.takeIf { it > 0 } ?: WallpaperFastCache.queryWallpaperId(manager, flag)
    if (effectiveId > 0) {
      WallpaperFastCache.recordApplied(flag, effectiveId, preparedKey)
    } else {
      WallpaperFastCache.invalidateApplied(flag)
    }
  }

  private fun recordAppliedBoth(
    manager: WallpaperManager,
    returnedId: Int,
    preparedKey: String?,
  ) {
    if (preparedKey == null) {
      WallpaperFastCache.invalidateApplied(WallpaperManager.FLAG_SYSTEM)
      WallpaperFastCache.invalidateApplied(WallpaperManager.FLAG_LOCK)
      return
    }
    val homeId = WallpaperFastCache.queryWallpaperId(manager, WallpaperManager.FLAG_SYSTEM)
      .takeIf { it > 0 } ?: returnedId
    if (homeId > 0) {
      WallpaperFastCache.recordApplied(WallpaperManager.FLAG_SYSTEM, homeId, preparedKey)
    } else {
      WallpaperFastCache.invalidateApplied(WallpaperManager.FLAG_SYSTEM)
    }
    val lockId = WallpaperFastCache.queryWallpaperId(manager, WallpaperManager.FLAG_LOCK)
    if (lockId > 0) {
      WallpaperFastCache.recordApplied(WallpaperManager.FLAG_LOCK, lockId, preparedKey)
    } else if (homeId > 0) {
      // On API 24–33 a combined FLAG_SYSTEM|FLAG_LOCK apply keeps the lock screen mirroring home
      // (getWallpaperId(FLAG_LOCK) returns -1). Record that mirrored link so identical BOTH
      // requests do not trigger a separate FLAG_LOCK setStream call.
      WallpaperFastCache.recordAppliedLockMirrorsHome(homeId, preparedKey)
    } else {
      WallpaperFastCache.invalidateApplied(WallpaperManager.FLAG_LOCK)
    }
  }

  private fun invalidRequest(target: WallpaperTargetData?): OperationResultData {
    return OperationResultPolicy.failed(
      target ?: WallpaperTargetData.HOME,
      code = ERROR_INVALID_REQUEST,
      message = "A complete static wallpaper source, target, scale mode, and strategy are required.",
    )
  }

  private fun Bitmap?.recycleOwned(except: Bitmap? = null) {
    if (this != null && this !== except && !isRecycled) {
      recycle()
    }
  }

  data class ValidatedStaticWallpaperRequest(
    val source: WallpaperSourceData,
    val target: WallpaperTargetData,
    val scaleMode: WallpaperScaleModeData,
    val strategy: WallpaperApplyStrategyData,
  )

  companion object {
    const val ERROR_INVALID_REQUEST = "invalid-request"
    const val ERROR_WALLPAPER_UNSUPPORTED = "wallpaper-unsupported"
    const val ERROR_WALLPAPER_NOT_ALLOWED = "wallpaper-not-allowed"
    const val ERROR_WALLPAPER_APPLY_FAILED = "wallpaper-apply-failed"
    const val ERROR_PERMISSION_DENIED = "permission-denied"
    const val ERROR_OUT_OF_MEMORY = "out-of-memory"
    const val ERROR_UI_STRATEGY_REQUIRES_FOREGROUND = "ui-strategy-requires-foreground"
    const val ERROR_SYSTEM_CROPPER_REQUIRES_CONTENT_URI = "system-cropper-requires-content-uri"
    const val ERROR_SYSTEM_UI_UNAVAILABLE = "system-ui-unavailable"
    const val ERROR_SYSTEM_UI_FAILED = "system-ui-failed"

    /**
     * Android resolves the crop intent by the URI's MIME type, so an unreadable URI or a non-image
     * type would otherwise fail as a generic "unable to open the cropper".
     */
    internal fun cropperSourceError(mimeType: String?): Pair<String, String>? = when {
      mimeType == null ->
        WallpaperSourceLoader.ERROR_SOURCE_UNAVAILABLE to "The content URI could not be read."
      !mimeType.startsWith("image/", ignoreCase = true) ->
        WallpaperSourceLoader.ERROR_INVALID_CONTENT_TYPE to "The content URI does not identify an image."
      else -> null
    }

    private const val CONTENT_SCHEME = "content"
    private const val MIME_JPEG = "image/jpeg"
    private const val MIME_PNG = "image/png"
    private const val JPEG_ENCODE_QUALITY = 95
    private const val ENCODED_STREAM_INITIAL_BYTES = 256 * 1024
    private const val JPEG_EOI_TAIL_SCAN_BYTES = 64
  }
}

/**
 * Returns true only when both screens match under [wallpaperMutationLock], preventing a
 * multi-engine torn read across separate home and lock checks. Skips immediately when the lock
 * is busy so callers do not stall decode/prepare behind an active write; [applyBothScreens]
 * still rechecks both screens under the lock before writing.
 */
internal fun bothScreensAlreadyApplied(
  isApplied: (flag: Int) -> Boolean,
): Boolean {
  if (!wallpaperMutationLock.tryLock()) {
    return false
  }
  return try {
    isApplied(WallpaperManager.FLAG_SYSTEM) && isApplied(WallpaperManager.FLAG_LOCK)
  } finally {
    wallpaperMutationLock.unlock()
  }
}

/**
 * Runs a single-screen write and its cache update under [wallpaperMutationLock] so a
 * concurrent rotation cannot land between `setStream` and `queryWallpaperId` when the platform
 * returns a non-positive ID.
 */
internal fun applySingleScreen(
  apply: () -> Int,
  recordApplied: (returnedId: Int) -> Unit,
) {
  wallpaperMutationLock.withLock {
    val returnedId = apply()
    recordApplied(returnedId)
  }
}

internal fun errorCodeForStaticApply(error: Exception): String {
  return when (error) {
    is SecurityException -> StaticWallpaperEngine.ERROR_PERMISSION_DENIED
    is IllegalArgumentException -> StaticWallpaperEngine.ERROR_INVALID_REQUEST
    else -> StaticWallpaperEngine.ERROR_WALLPAPER_APPLY_FAILED
  }
}

internal fun applyTargetStreamResult(
  apply: () -> Unit,
  onSecurityException: () -> Unit = AndroidCapabilities::invalidateSetWallpaperAllowed,
): TargetResultData {
  return try {
    apply()
    OperationResultPolicy.appliedTarget()
  } catch (error: Exception) {
    if (error is SecurityException) {
      onSecurityException()
    }
    OperationResultPolicy.failedTarget(
      code = errorCodeForStaticApply(error),
      message = "Unable to apply the requested wallpaper target.",
      details = error.message,
    )
  }
}

/**
 * Applies a BOTH request. Android accepts a combined flag on supported devices. If that request
 * fails, retry the two targets in this same serialized operation. The result retains any partial
 * mutation instead of reporting a false all-or-nothing success.
 *
 * [wallpaperMutationLock] is held across the combined attempt and the two-target fallback so
 * another engine or a rotation pass cannot land a write between the home and lock set. Which
 * screens already show the request are read under that lock too: a check made before it can be
 * stale by the time the lock is taken, and skipping a screen on it would report a false success.
 */
internal fun applyBothScreens(
  isApplied: (flag: Int) -> Boolean,
  applyTarget: (flag: Int) -> TargetResultData,
  applyCombined: () -> Unit,
): OperationResultData {
  return wallpaperMutationLock.withLock {
    val homeApplied = isApplied(WallpaperManager.FLAG_SYSTEM)
    val lockApplied = isApplied(WallpaperManager.FLAG_LOCK)
    if (homeApplied && lockApplied) {
      return@withLock OperationResultPolicy.applied(WallpaperTargetData.BOTH)
    }
    if (homeApplied || lockApplied) {
      val missingFlag = if (homeApplied) WallpaperManager.FLAG_LOCK else WallpaperManager.FLAG_SYSTEM
      val missing = applyTarget(missingFlag)
      return@withLock if (missing.status == TargetStatusData.APPLIED) {
        OperationResultPolicy.applied(WallpaperTargetData.BOTH)
      } else {
        OperationResultPolicy.fromTargetResults(
          requestedTarget = WallpaperTargetData.BOTH,
          home = if (homeApplied) OperationResultPolicy.appliedTarget() else missing,
          lock = if (lockApplied) OperationResultPolicy.appliedTarget() else missing,
          fallbackUsed = false,
          fallbackStrategy = null,
        )
      }
    }
    try {
      applyCombined()
      OperationResultPolicy.applied(WallpaperTargetData.BOTH)
    } catch (combinedError: Exception) {
      OperationResultPolicy.fromTargetResults(
        requestedTarget = WallpaperTargetData.BOTH,
        home = applyTarget(WallpaperManager.FLAG_SYSTEM),
        lock = applyTarget(WallpaperManager.FLAG_LOCK),
        fallbackUsed = true,
        fallbackStrategy = WallpaperApplyStrategyData.DIRECT,
        combinedError = combinedError,
      )
    }
  }
}

/**
 * Centralized result construction so partial and unsupported outcomes are reported per target
 * instead of collapsed into one boolean. It is platform-independent so the contract is covered by
 * regular JVM unit tests.
 */
object OperationResultPolicy {
  const val ERROR_FOREGROUND_REQUIRED = "foreground-required"
  const val ERROR_PARTIAL_APPLY = "partial-apply"

  fun applied(target: WallpaperTargetData): OperationResultData {
    return OperationResultData(
      status = OperationStatusData.APPLIED,
      requestedTarget = target,
      home = if (target.requestsHome()) appliedTarget() else null,
      lock = if (target.requestsLock()) appliedTarget() else null,
      fallbackUsed = false,
    )
  }

  fun previewOpened(target: WallpaperTargetData): OperationResultData = pendingResult(
    status = OperationStatusData.PREVIEW_OPENED,
    target = target,
  )

  fun awaitingUserConfirmation(target: WallpaperTargetData): OperationResultData = pendingResult(
    status = OperationStatusData.AWAITING_USER_CONFIRMATION,
    target = target,
  )

  fun foregroundRequired(target: WallpaperTargetData): OperationResultData = OperationResultData(
    status = OperationStatusData.FOREGROUND_REQUIRED,
    requestedTarget = target,
    home = if (target.requestsHome()) notAttemptedTarget() else null,
    lock = if (target.requestsLock()) notAttemptedTarget() else null,
    errorCode = ERROR_FOREGROUND_REQUIRED,
    errorMessage = "A live foreground Activity is required to open system wallpaper UI.",
    fallbackUsed = false,
  )

  fun unsupported(
    target: WallpaperTargetData,
    code: String,
    message: String,
    details: String? = null,
  ): OperationResultData = OperationResultData(
    status = OperationStatusData.UNSUPPORTED,
    requestedTarget = target,
    home = if (target.requestsHome()) unsupportedTarget(code, message, details) else null,
    lock = if (target.requestsLock()) unsupportedTarget(code, message, details) else null,
    errorCode = code,
    errorMessage = message,
    errorDetails = details,
    fallbackUsed = false,
  )

  fun failed(
    target: WallpaperTargetData,
    code: String,
    message: String,
    details: String? = null,
  ): OperationResultData = OperationResultData(
    status = OperationStatusData.FAILED,
    requestedTarget = target,
    home = if (target.requestsHome()) failedTarget(code, message, details) else null,
    lock = if (target.requestsLock()) failedTarget(code, message, details) else null,
    errorCode = code,
    errorMessage = message,
    errorDetails = details,
    fallbackUsed = false,
  )

  /** Produces an all-applied result only when every requested target actually succeeded. */
  fun fromTargetResults(
    requestedTarget: WallpaperTargetData,
    home: TargetResultData?,
    lock: TargetResultData?,
    fallbackUsed: Boolean,
    fallbackStrategy: WallpaperApplyStrategyData?,
    combinedError: Exception? = null,
  ): OperationResultData {
    val allApplied = (!requestedTarget.requestsHome() || home?.status == TargetStatusData.APPLIED) &&
      (!requestedTarget.requestsLock() || lock?.status == TargetStatusData.APPLIED)
    if (allApplied) {
      return OperationResultData(
        status = OperationStatusData.APPLIED,
        requestedTarget = requestedTarget,
        home = home,
        lock = lock,
        fallbackUsed = fallbackUsed,
        fallbackStrategy = fallbackStrategy,
      )
    }

    val firstFailure = listOfNotNull(
      home?.takeIf { it.status != TargetStatusData.APPLIED },
      lock?.takeIf { it.status != TargetStatusData.APPLIED },
    ).firstOrNull()
    return OperationResultData(
      status = OperationStatusData.FAILED,
      requestedTarget = requestedTarget,
      home = home,
      lock = lock,
      errorCode = if (home?.status == TargetStatusData.APPLIED || lock?.status == TargetStatusData.APPLIED) {
        ERROR_PARTIAL_APPLY
      } else {
        firstFailure?.errorCode ?: ERROR_PARTIAL_APPLY
      },
      errorMessage = if (home?.status == TargetStatusData.APPLIED || lock?.status == TargetStatusData.APPLIED) {
        "Only some requested wallpaper targets were applied."
      } else {
        firstFailure?.errorMessage ?: "Unable to apply the requested wallpaper targets."
      },
      errorDetails = combinedError?.message ?: firstFailure?.errorDetails,
      fallbackUsed = fallbackUsed,
      fallbackStrategy = fallbackStrategy,
    )
  }

  fun appliedTarget(): TargetResultData = TargetResultData(status = TargetStatusData.APPLIED)

  fun failedTarget(
    code: String,
    message: String,
    details: String? = null,
  ): TargetResultData = TargetResultData(
    status = TargetStatusData.FAILED,
    errorCode = code,
    errorMessage = message,
    errorDetails = details,
  )

  fun unsupportedTarget(
    code: String,
    message: String,
    details: String? = null,
  ): TargetResultData = TargetResultData(
    status = TargetStatusData.UNSUPPORTED,
    errorCode = code,
    errorMessage = message,
    errorDetails = details,
  )

  fun notAttemptedTarget(): TargetResultData = TargetResultData(status = TargetStatusData.NOT_ATTEMPTED)

  private fun pendingResult(
    status: OperationStatusData,
    target: WallpaperTargetData,
  ): OperationResultData = OperationResultData(
    status = status,
    requestedTarget = target,
    home = if (target.requestsHome()) notAttemptedTarget() else null,
    lock = if (target.requestsLock()) notAttemptedTarget() else null,
    fallbackUsed = false,
  )

  private fun WallpaperTargetData.requestsHome(): Boolean {
    return this == WallpaperTargetData.HOME || this == WallpaperTargetData.BOTH
  }

  private fun WallpaperTargetData.requestsLock(): Boolean {
    return this == WallpaperTargetData.LOCK || this == WallpaperTargetData.BOTH
  }
}
