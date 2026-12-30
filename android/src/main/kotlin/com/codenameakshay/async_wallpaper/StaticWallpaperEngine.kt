package com.codenameakshay.async_wallpaper

import android.app.Activity
import android.app.WallpaperManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.ExifInterface
import android.net.Uri
import android.system.Os
import android.system.OsConstants
import androidx.core.net.toUri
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
  private val cachedWallpaperManager: WallpaperManager by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    wallpaperManagerProvider()
  }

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
   * Pre-fetches, decodes, transforms, and encodes [request] into RAM + persistent disk prepared
   * stream cache without modifying the active wallpaper or acquiring [wallpaperMutationLock].
   * Subsequent [applyDirect] calls skip network, decode, EXIF, crop, and encode completely.
   */
  fun prewarm(request: StaticWallpaperRequestData): Boolean {
    val validated = validate(request) ?: return false
    if (
      validated.strategy == WallpaperApplyStrategyData.SYSTEM_CROPPER ||
      validated.strategy == WallpaperApplyStrategyData.SYSTEM_PICKER
    ) {
      return false
    }
    val capability = AndroidCapabilities.staticWallpaperSupport(appContext)
    if (!capability.canApplyDirectly) {
      return false
    }
    val (targetWidth, targetHeight) = BitmapTransformer.wallpaperCanvasSize(appContext)
    val initialFingerprint = resolveInitialFingerprint(validated.source)
    var preparedKey = initialFingerprint?.let {
      preparedCacheKey(it, targetWidth, targetHeight, validated.scaleMode)
    }
    if (preparedKey != null && WallpaperFastCache.getPreparedStream(appContext, preparedKey) != null) {
      return true
    }

    var sourceBitmap: Bitmap? = null
    var transformedBitmap: Bitmap? = null
    var resolvedUrl: WallpaperSourceLoader.ResolvedUrlPayload? = null
    var urlConsumed = false
    return try {
      if (validated.source.kind == WallpaperSourceKindData.URL) {
        val rawUrl = validated.source.url?.takeIf { it.isNotBlank() } ?: return false
        resolvedUrl = sourceLoader.resolveUrlPayload(rawUrl)
        if (resolvedUrl is WallpaperSourceLoader.ResolvedUrlPayload.InMemory) {
          val urlKey = preparedCacheKey(resolvedUrl.contentFingerprint, targetWidth, targetHeight, validated.scaleMode)
          preparedKey = urlKey
          if (WallpaperFastCache.getPreparedStream(appContext, urlKey) != null) {
            sourceLoader.cacheVerifiedUrlPayload(resolvedUrl)
            return true
          }
          val passthrough = tryExactMatchPassthroughBytes(
            bytes = resolvedUrl.bytes,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            fingerprint = resolvedUrl.contentFingerprint,
            copyForCache = false,
          )
          if (passthrough != null) {
            sourceLoader.cacheVerifiedUrlPayload(resolvedUrl)
            WallpaperFastCache.putPreparedStream(urlKey, passthrough, appContext)
            return true
          }
        }
      } else {
        val passthrough = tryExactMatchPassthrough(
          source = validated.source,
          targetWidth = targetWidth,
          targetHeight = targetHeight,
          scaleMode = validated.scaleMode,
          initialFingerprint = initialFingerprint,
        )
        if (passthrough != null) {
          val keyToCache = passthrough.preparedKey ?: preparedKey
          if (keyToCache != null) {
            WallpaperFastCache.putPreparedStream(keyToCache, passthrough.cacheableBytes(), appContext)
          }
          return true
        }
      }

      val loaded = if (resolvedUrl != null) {
        urlConsumed = true
        sourceLoader.decodeResolvedUrlPayload(resolvedUrl, targetWidth, targetHeight, validated.scaleMode)
      } else {
        sourceLoader.loadWithMetadata(
          source = validated.source,
          targetWidth = targetWidth,
          targetHeight = targetHeight,
          scaleMode = validated.scaleMode,
        )
      }
      sourceBitmap = loaded.bitmap
      if (preparedKey == null && loaded.contentFingerprint != null) {
        preparedKey = preparedCacheKey(loaded.contentFingerprint, targetWidth, targetHeight, validated.scaleMode)
      }
      transformedBitmap = BitmapTransformer.transform(
        bitmap = sourceBitmap,
        mode = validated.scaleMode,
        targetWidth = targetWidth,
        targetHeight = targetHeight,
      )
      val useLosslessPng = shouldEncodeLosslessPng(loaded.sourceMimeType, transformedBitmap.hasAlpha())
      val compressFormat = if (useLosslessPng) Bitmap.CompressFormat.PNG else Bitmap.CompressFormat.JPEG
      val compressQuality = if (useLosslessPng) 100 else JPEG_ENCODE_QUALITY
      val encodedStream = DirectByteArrayOutputStream(ENCODED_STREAM_INITIAL_BYTES)
      val compressed = transformedBitmap.compress(compressFormat, compressQuality, encodedStream)
      transformedBitmap.recycleOwned(except = sourceBitmap)
      transformedBitmap = null
      sourceBitmap.recycleOwned()
      sourceBitmap = null
      if (!compressed || encodedStream.size() == 0) {
        return false
      }
      val keyToCache = preparedKey ?: return true
      val encodedBytes = encodedStream.toExactByteArray()
      WallpaperFastCache.putPreparedStream(keyToCache, encodedBytes, appContext)
      true
    } catch (_: OutOfMemoryError) {
      WallpaperFastCache.evictMemoryCaches()
      false
    } catch (_: Exception) {
      false
    } finally {
      if (!urlConsumed && resolvedUrl is WallpaperSourceLoader.ResolvedUrlPayload.TempFile) {
        resolvedUrl.release()
      }
      transformedBitmap.recycleOwned(except = sourceBitmap)
      sourceBitmap.recycleOwned()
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
    } catch (_: Exception) {
      null
    }
    cropperSourceError(mimeType)?.let { (code, message) ->
      return OperationResultPolicy.failed(validated.target, code = code, message = message)
    }

    return try {
      val intent = cachedWallpaperManager.getCropAndSetWallpaperIntent(uri)
      val resolvedIntent = AndroidCapabilities.resolveExplicit(liveActivity.packageManager, intent)
      if (resolvedIntent == null) {
        OperationResultPolicy.failed(
          validated.target,
          code = ERROR_SYSTEM_UI_UNAVAILABLE,
          message = "This device has no app that can crop and set wallpapers.",
        )
      } else {
        resolvedIntent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        if (resolvedIntent.clipData == null) {
          resolvedIntent.clipData = ClipData.newRawUri(null, uri)
        }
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
    WallpaperFastCache.registerWallpaperChangeObserver(appContext)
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

    // Single-open CONTENT_URI lifecycle: reuse ONE AssetFileDescriptor across fingerprint,
    // Fast Path 0/1, exact-match passthrough, and ImageDecoder decode (1 provider open instead of 3).
    var openedContentUri: Uri? = null
    var openedContentAfd: AssetFileDescriptor? = null
    var sourceFingerprint: String? = null
    try {
      if (request.source.kind == WallpaperSourceKindData.CONTENT_URI) {
        val rawUri = request.source.contentUri?.takeIf { it.isNotBlank() }
        if (rawUri != null) {
          val validatedUri = try {
            sourceLoader.validateContentUri(rawUri)
          } catch (error: WallpaperSourceException) {
            return OperationResultPolicy.failed(
              request.target,
              code = error.code,
              message = error.message ?: "Unable to load the wallpaper source.",
            )
          }
          openedContentUri = validatedUri
          val afd = try {
            sourceLoader.openContentUriDescriptorOrNull(validatedUri)
          } catch (error: WallpaperSourceException) {
            return OperationResultPolicy.failed(
              request.target,
              code = error.code,
              message = error.message ?: "Unable to load the wallpaper source.",
            )
          }
          openedContentAfd = afd
          if (afd != null) {
            sourceFingerprint = WallpaperFastCache.fstatFingerprint("content:$rawUri", afd.fileDescriptor)
          }
        }
      } else {
        sourceFingerprint = resolveInitialFingerprint(request.source)
      }

      var preparedKey = sourceFingerprint?.let {
        preparedCacheKey(it, targetWidth, targetHeight, request.scaleMode)
      }

      // Fast Path 0: authoritative OS WallpaperManager.getWallpaperId short-circuit.
      val initialKey = preparedKey
      if (initialKey != null && isTargetAlreadyApplied(request.target, initialKey)) {
        return OperationResultPolicy.applied(request.target)
      }

      // Fast Path 1: reuse pre-encoded display-sized stream from RAM or persistent disk cache.
      if (preparedKey != null) {
        val cachedBytes = WallpaperFastCache.getPreparedStream(appContext, preparedKey)
        if (cachedBytes != null) {
          return applyPreparedStream(
            target = request.target,
            encodedBytes = cachedBytes,
            length = cachedBytes.size,
            preparedKey = preparedKey,
          )
        }
      }

      // Fast Path 2 (non-URL): zero-decode passthrough for upright exact-display-size JPEG/PNG
      // from FILE_PATH, BYTES, or single-open CONTENT_URI.
      if (request.source.kind == WallpaperSourceKindData.CONTENT_URI) {
        val afd = openedContentAfd
        if (afd != null) {
          val passthrough = tryExactMatchPassthroughDescriptor(
            afd = afd,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            scaleMode = request.scaleMode,
            fdFingerprint = sourceFingerprint,
          )
          if (passthrough != null) {
            val effectiveKey = passthrough.preparedKey ?: preparedKey
            if (effectiveKey != null) {
              WallpaperFastCache.putPreparedStream(effectiveKey, passthrough.cacheableBytes(), appContext)
            }
            return applyPreparedStream(
              target = request.target,
              encodedBytes = passthrough.bytes,
              length = passthrough.bytes.size,
              preparedKey = effectiveKey,
            )
          }
        }
      } else if (request.source.kind != WallpaperSourceKindData.URL) {
        val passthrough = tryExactMatchPassthrough(
          source = request.source,
          targetWidth = targetWidth,
          targetHeight = targetHeight,
          scaleMode = request.scaleMode,
          initialFingerprint = sourceFingerprint,
        )
        if (passthrough != null) {
          val effectiveKey = passthrough.preparedKey ?: preparedKey
          if (effectiveKey != null) {
            WallpaperFastCache.putPreparedStream(effectiveKey, passthrough.cacheableBytes(), appContext)
          }
          return applyPreparedStream(
            target = request.target,
            encodedBytes = passthrough.bytes,
            length = passthrough.bytes.size,
            preparedKey = effectiveKey,
          )
        }
      }

      // Fast Path 3: fetch URL (if URL) and re-check Fast Paths 0, 1, 2 BEFORE decoding pixels;
      // otherwise target-aware decode + transform + encode once outside wallpaperMutationLock.
      var sourceBitmap: Bitmap? = null
      var transformedBitmap: Bitmap? = null
      return try {
        val loaded = if (request.source.kind == WallpaperSourceKindData.URL) {
          val rawUrl = request.source.url?.takeIf { it.isNotBlank() }
            ?: throw WallpaperSourceException(WallpaperSourceLoader.ERROR_INVALID_SOURCE, "A wallpaper URL is required.")
          val urlPayload = sourceLoader.resolveUrlPayload(rawUrl)
          if (urlPayload is WallpaperSourceLoader.ResolvedUrlPayload.InMemory) {
            val urlKey = preparedCacheKey(urlPayload.contentFingerprint, targetWidth, targetHeight, request.scaleMode)
            preparedKey = urlKey
            if (isTargetAlreadyApplied(request.target, urlKey)) {
              sourceLoader.cacheVerifiedUrlPayload(urlPayload)
              return OperationResultPolicy.applied(request.target)
            }
            val cachedPrepared = WallpaperFastCache.getPreparedStream(appContext, urlKey)
            if (cachedPrepared != null) {
              sourceLoader.cacheVerifiedUrlPayload(urlPayload)
              return applyPreparedStream(
                target = request.target,
                encodedBytes = cachedPrepared,
                length = cachedPrepared.size,
                preparedKey = urlKey,
              )
            }
            val urlPassthrough = tryExactMatchPassthroughBytes(
              bytes = urlPayload.bytes,
              targetWidth = targetWidth,
              targetHeight = targetHeight,
              fingerprint = urlPayload.contentFingerprint,
              copyForCache = false,
            )
            if (urlPassthrough != null) {
              sourceLoader.cacheVerifiedUrlPayload(urlPayload)
              WallpaperFastCache.putPreparedStream(urlKey, urlPassthrough, appContext)
              return applyPreparedStream(
                target = request.target,
                encodedBytes = urlPassthrough,
                length = urlPassthrough.size,
                preparedKey = urlKey,
              )
            }
          }
          sourceLoader.decodeResolvedUrlPayload(urlPayload, targetWidth, targetHeight, request.scaleMode)
        } else if (openedContentUri != null && openedContentAfd != null) {
          val handoffAfd = openedContentAfd
          openedContentAfd = null
          sourceLoader.decodeContentUriFromDescriptor(
            uri = openedContentUri,
            afd = handoffAfd,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            scaleMode = request.scaleMode,
          )
        } else {
          sourceLoader.loadWithMetadata(
            source = request.source,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            scaleMode = request.scaleMode,
          )
        }

        sourceBitmap = loaded.bitmap
        if (preparedKey == null && loaded.contentFingerprint != null) {
          val loadedKey = preparedCacheKey(loaded.contentFingerprint, targetWidth, targetHeight, request.scaleMode)
          preparedKey = loadedKey
          if (isTargetAlreadyApplied(request.target, loadedKey)) {
            sourceBitmap.recycleOwned()
            sourceBitmap = null
            return OperationResultPolicy.applied(request.target)
          }
          val cachedPrepared = WallpaperFastCache.getPreparedStream(appContext, loadedKey)
          if (cachedPrepared != null) {
            sourceBitmap.recycleOwned()
            sourceBitmap = null
            return applyPreparedStream(
              target = request.target,
              encodedBytes = cachedPrepared,
              length = cachedPrepared.size,
              preparedKey = loadedKey,
            )
          }
        }

        transformedBitmap = BitmapTransformer.transform(
          bitmap = sourceBitmap,
          mode = request.scaleMode,
          targetWidth = targetWidth,
          targetHeight = targetHeight,
        )
        // Preserve lossless PNG encoding for PNG sources or bitmaps with alpha, and use fast NEON
        // JPEG Q95 encoding for opaque photographic sources (JPEG/WebP/HEIF).
        val useLosslessPng = shouldEncodeLosslessPng(loaded.sourceMimeType, transformedBitmap.hasAlpha())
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
      } catch (_: OutOfMemoryError) {
        WallpaperFastCache.evictMemoryCaches()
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
    } finally {
      openedContentAfd?.let { afd -> runCatching { afd.close() } }
    }
  }

  private fun preparedCacheKey(
    sourceFingerprint: String,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData,
  ): String = "$sourceFingerprint|${targetWidth}x${targetHeight}|${scaleMode.name}"

  private fun isTargetAlreadyApplied(target: WallpaperTargetData, key: String): Boolean {
    val manager = cachedWallpaperManager
    return when (target) {
      WallpaperTargetData.HOME ->
        WallpaperFastCache.isAlreadyApplied(manager, WallpaperManager.FLAG_SYSTEM, key)
      WallpaperTargetData.LOCK ->
        WallpaperFastCache.isAlreadyApplied(manager, WallpaperManager.FLAG_LOCK, key)
      WallpaperTargetData.BOTH -> bothScreensAlreadyAppliedShared(manager, key)
    }
  }

  private fun bothScreensAlreadyAppliedShared(manager: WallpaperManager, key: String): Boolean {
    if (!wallpaperMutationLock.tryLock()) {
      return false
    }
    return try {
      WallpaperFastCache.isBothAlreadyApplied(manager, key)
    } finally {
      wallpaperMutationLock.unlock()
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
      // O(1) cached contentFingerprint stored in CachedUrlEntry (no SHA-256 recomputation!).
      val freshCached = WallpaperFastCache.getUrl(appContext, normalizedUrl) ?: return null
      return freshCached.contentFingerprint
    }
    return WallpaperFastCache.sourceFingerprint(appContext, source)
  }

  private class PassthroughResult(
    val bytes: ByteArray,
    val preparedKey: String?,
    private val needsDefensiveCopyForCache: Boolean,
  ) {
    fun cacheableBytes(): ByteArray = if (needsDefensiveCopyForCache) bytes.copyOf() else bytes
  }

  private fun tryExactMatchPassthrough(
    source: WallpaperSourceData,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData,
    initialFingerprint: String?,
  ): PassthroughResult? {
    if (targetWidth.toLong() * targetHeight.toLong() > sourceLoader.maxDecodedPixels) {
      return null
    }
    return when (source.kind) {
      WallpaperSourceKindData.FILE_PATH -> {
        val path = source.filePath?.takeIf { it.isNotBlank() } ?: return null
        val file = File(path)
        if (!file.isFile || !file.canRead()) return null
        tryExactMatchPassthroughFile(file, targetWidth, targetHeight, scaleMode)
      }
      WallpaperSourceKindData.BYTES -> {
        val bytes = source.bytes ?: return null
        val verified = tryExactMatchPassthroughBytes(
          bytes = bytes,
          targetWidth = targetWidth,
          targetHeight = targetHeight,
          fingerprint = initialFingerprint,
          copyForCache = false,
        ) ?: return null
        PassthroughResult(
          bytes = verified,
          preparedKey = initialFingerprint?.let { preparedCacheKey(it, targetWidth, targetHeight, scaleMode) },
          needsDefensiveCopyForCache = true,
        )
      }
      WallpaperSourceKindData.CONTENT_URI -> {
        val rawUri = source.contentUri?.takeIf { it.isNotBlank() } ?: return null
        tryExactMatchPassthroughContentUri(rawUri, targetWidth, targetHeight, scaleMode)
      }
      else -> null
    }
  }

  private fun tryExactMatchPassthroughFile(
    file: File,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData,
  ): PassthroughResult? {
    return try {
      FileInputStream(file).use { fis ->
        // Use the open FD's channel size and fstat to eliminate file-growth TOCTOU and cache poisoning.
        val exactLength = fis.channel.size()
        if (exactLength !in 1L..sourceLoader.maxEncodedBytes || exactLength > Int.MAX_VALUE) {
          return null
        }
        val fdFingerprint = WallpaperFastCache.fstatFingerprint("file:${file.absolutePath}", fis.fd)
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFileDescriptor(fis.fd, null, opts)
        val mime = opts.outMimeType
        if (
          (mime != MIME_JPEG && mime != MIME_PNG) ||
          opts.outWidth != targetWidth ||
          opts.outHeight != targetHeight
        ) {
          return null
        }
        if (mime == MIME_JPEG) {
          fis.channel.position(0L)
          val orientation = try {
            ExifInterface(fis.fd).getAttributeInt(
              ExifInterface.TAG_ORIENTATION,
              ExifInterface.ORIENTATION_NORMAL,
            )
          } catch (_: Exception) {
            return null
          }
          if (
            orientation != ExifInterface.ORIENTATION_NORMAL &&
            orientation != ExifInterface.ORIENTATION_UNDEFINED
          ) {
            return null
          }
        }
        fis.channel.position(0L)
        val result = ByteArray(exactLength.toInt())
        var offset = 0
        while (offset < result.size) {
          val read = fis.read(result, offset, result.size - offset)
          if (read < 0) break
          offset += read
        }
        // Verify exact size AND EOF (rejects concurrent file shrink or growth!).
        if (offset != result.size || fis.read() != -1) {
          return null
        }
        val valid = if (mime == MIME_JPEG) {
          verifyJpegIntegrity(result, fdFingerprint)
        } else {
          verifyOpaqueUprightPngIntegrity(result, fdFingerprint)
        }
        if (!valid) return null
        val preparedKey = fdFingerprint?.let { preparedCacheKey(it, targetWidth, targetHeight, scaleMode) }
        PassthroughResult(
          bytes = result,
          preparedKey = preparedKey,
          needsDefensiveCopyForCache = false,
        )
      }
    } catch (_: Exception) {
      null
    }
  }

  private fun tryExactMatchPassthroughDescriptor(
    afd: AssetFileDescriptor,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData,
    fdFingerprint: String?,
  ): PassthroughResult? {
    if (targetWidth.toLong() * targetHeight.toLong() > sourceLoader.maxDecodedPixels) {
      return null
    }
    return try {
      val length = sourceLoader.descriptorLength(afd)
      if (length !in 1L..sourceLoader.maxEncodedBytes || length > MAX_PASSTHROUGH_CONTENT_URI_BYTES) {
        return null
      }
      val fd = afd.fileDescriptor
      // Seek to startOffset and check bounds on the FD without closing afd so callers can still
      // hand the same AssetFileDescriptor to ImageDecoder on passthrough miss.
      Os.lseek(fd, afd.startOffset, OsConstants.SEEK_SET)
      val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFileDescriptor(fd, null, opts)
      val mime = opts.outMimeType
      if (
        (mime != MIME_JPEG && mime != MIME_PNG) ||
        opts.outWidth != targetWidth ||
        opts.outHeight != targetHeight
      ) {
        return null
      }
      Os.lseek(fd, afd.startOffset, OsConstants.SEEK_SET)
      val exactLen = length.toInt()
      val bytes = ByteArray(exactLen)
      var offset = 0
      while (offset < exactLen) {
        val read = Os.read(fd, bytes, offset, exactLen - offset)
        if (read <= 0) break
        offset += read
      }
      if (offset != exactLen) {
        return null
      }
      // On the fstat-length fallback path (declaredLength == UNKNOWN_LENGTH), verify trailing EOF
      // so a concurrently growing file cannot pass through truncated.
      if (afd.declaredLength == AssetFileDescriptor.UNKNOWN_LENGTH) {
        val eofProbe = ByteArray(1)
        if (Os.read(fd, eofProbe, 0, 1) > 0) {
          return null
        }
      }
      val verified = tryExactMatchPassthroughBytes(
        bytes = bytes,
        targetWidth = targetWidth,
        targetHeight = targetHeight,
        fingerprint = fdFingerprint,
        copyForCache = false,
      ) ?: return null
      PassthroughResult(
        bytes = verified,
        preparedKey = fdFingerprint?.let { preparedCacheKey(it, targetWidth, targetHeight, scaleMode) },
        needsDefensiveCopyForCache = false,
      )
    } catch (_: Throwable) {
      null
    }
  }

  private fun tryExactMatchPassthroughContentUri(
    rawUri: String,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData,
  ): PassthroughResult? {
    val uri = try {
      rawUri.toUri()
    } catch (_: Exception) {
      return null
    }
    if (!uri.scheme.equals(CONTENT_SCHEME, ignoreCase = true) || uri.authority.isNullOrBlank()) {
      return null
    }
    val afd = try {
      sourceLoader.openContentUriDescriptorOrNull(uri)
    } catch (_: Exception) {
      return null
    } ?: return null
    return try {
      afd.use { descriptor ->
        val length = sourceLoader.descriptorLength(descriptor)
        if (length !in 1L..sourceLoader.maxEncodedBytes || length > MAX_PASSTHROUGH_CONTENT_URI_BYTES) {
          return null
        }
        val fdFingerprint = WallpaperFastCache.fstatFingerprint("content:$rawUri", descriptor.fileDescriptor)
        descriptor.createInputStream().use { fis ->
          val exactLen = length.toInt()
          val bytes = ByteArray(exactLen)
          var offset = 0
          while (offset < exactLen) {
            val read = fis.read(bytes, offset, exactLen - offset)
            if (read < 0) break
            offset += read
          }
          if (offset != exactLen || fis.read() != -1) {
            return null
          }
          val verified = tryExactMatchPassthroughBytes(
            bytes = bytes,
            targetWidth = targetWidth,
            targetHeight = targetHeight,
            fingerprint = fdFingerprint,
            copyForCache = false,
          ) ?: return null
          PassthroughResult(
            bytes = verified,
            preparedKey = fdFingerprint?.let { preparedCacheKey(it, targetWidth, targetHeight, scaleMode) },
            needsDefensiveCopyForCache = false,
          )
        }
      }
    } catch (_: Exception) {
      null
    }
  }

  private fun tryExactMatchPassthroughBytes(
    bytes: ByteArray,
    targetWidth: Int,
    targetHeight: Int,
    fingerprint: String?,
    copyForCache: Boolean,
  ): ByteArray? {
    if (bytes.isEmpty() || bytes.size.toLong() > sourceLoader.maxEncodedBytes) {
      return null
    }
    val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    val mime = opts.outMimeType
    if (
      (mime != MIME_JPEG && mime != MIME_PNG) ||
      opts.outWidth != targetWidth ||
      opts.outHeight != targetHeight
    ) {
      return null
    }
    if (mime == MIME_JPEG) {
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
      if (!verifyJpegIntegrity(bytes, fingerprint)) {
        return null
      }
    } else {
      if (!verifyOpaqueUprightPngIntegrity(bytes, fingerprint)) {
        return null
      }
    }
    return if (copyForCache) bytes.copyOf() else bytes
  }

  private fun verifyJpegIntegrity(bytes: ByteArray, fingerprint: String?): Boolean {
    if (bytes.size < 4) return false
    if (bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return false
    val scanStart = (bytes.size - JPEG_EOI_TAIL_SCAN_BYTES).coerceAtLeast(2)
    var hasEoi = false
    var index = bytes.size - 2
    while (index >= scanStart) {
      if (bytes[index] == 0xFF.toByte() && bytes[index + 1] == 0xD9.toByte()) {
        hasEoi = true
        break
      }
      index--
    }
    if (!hasEoi) return false
    if (fingerprint != null && WallpaperFastCache.isPassthroughVerified(fingerprint)) {
      return true
    }
    // Reject CMYK/YCCK JPEGs (4 components in SOF0/SOF2) on older APIs and run a fast 1/8 IDCT
    // decode probe so corrupt entropy scan data never passes through or poisons the cache.
    if (hasCmykSofMarker(bytes)) {
      return false
    }
    val probeOpts = BitmapFactory.Options().apply {
      inSampleSize = 8
      inPreferredConfig = Bitmap.Config.RGB_565
    }
    val probe = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, probeOpts) ?: return false
    probe.recycle()
    if (fingerprint != null) {
      WallpaperFastCache.markPassthroughVerified(fingerprint)
    }
    return true
  }

  /**
   * Verifies that [bytes] is a complete, opaque, upright PNG (signature + valid IHDR colorType
   * without alpha/tRNS + valid IEND + no non-normal eXIf orientation + fast decode probe).
   */
  internal fun verifyOpaqueUprightPngIntegrity(bytes: ByteArray, fingerprint: String?): Boolean {
    if (!isOpaqueUprightPngContainer(bytes)) {
      return false
    }
    if (fingerprint != null && WallpaperFastCache.isPassthroughVerified(fingerprint)) {
      return true
    }
    val probeOpts = BitmapFactory.Options().apply {
      inSampleSize = 8
      inPreferredConfig = Bitmap.Config.RGB_565
    }
    val probe = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, probeOpts) ?: return false
    probe.recycle()
    if (fingerprint != null) {
      WallpaperFastCache.markPassthroughVerified(fingerprint)
    }
    return true
  }

  private fun applyPreparedStream(
    target: WallpaperTargetData,
    encodedBytes: ByteArray,
    length: Int,
    preparedKey: String?,
  ): OperationResultData {
    val manager = cachedWallpaperManager
    return when (target) {
      WallpaperTargetData.HOME -> applyOneStream(
        manager = manager,
        target = target,
        encodedBytes = encodedBytes,
        length = length,
        flag = WallpaperManager.FLAG_SYSTEM,
        preparedKey = preparedKey,
      )
      WallpaperTargetData.LOCK -> applyOneStream(
        manager = manager,
        target = target,
        encodedBytes = encodedBytes,
        length = length,
        flag = WallpaperManager.FLAG_LOCK,
        preparedKey = preparedKey,
      )
      WallpaperTargetData.BOTH -> applyBothStream(
        manager = manager,
        encodedBytes = encodedBytes,
        length = length,
        preparedKey = preparedKey,
      )
    }
  }

  private fun applyOneStream(
    manager: WallpaperManager,
    target: WallpaperTargetData,
    encodedBytes: ByteArray,
    length: Int,
    flag: Int,
    preparedKey: String?,
  ): OperationResultData {
    return try {
      applySingleScreen(
        apply = { setStreamLocked(manager, encodedBytes, length, flag) },
        recordApplied = { returnedId -> recordAppliedFlag(manager, flag, returnedId, preparedKey) },
      )
      OperationResultPolicy.applied(target)
    } catch (error: Exception) {
      WallpaperFastCache.invalidateApplied(flag)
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
        flag = flag,
        preparedKey = preparedKey,
      )
    },
    applyCombined = {
      val combinedId = setStreamLocked(
        manager = manager,
        encodedBytes = encodedBytes,
        length = length,
        flag = WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK,
      )
      recordAppliedBoth(manager, combinedId, preparedKey)
    },
  )

  private fun applyTargetStreamResultLocked(
    manager: WallpaperManager,
    encodedBytes: ByteArray,
    length: Int,
    flag: Int,
    preparedKey: String?,
  ): TargetResultData = applyTargetStreamResult(
    apply = {
      try {
        val returnedId = setStreamLocked(
          manager = manager,
          encodedBytes = encodedBytes,
          length = length,
          flag = flag,
        )
        recordAppliedFlag(manager, flag, returnedId, preparedKey)
      } catch (error: Exception) {
        WallpaperFastCache.invalidateApplied(flag)
        throw error
      }
    },
  )

  private fun setStreamLocked(
    manager: WallpaperManager,
    encodedBytes: ByteArray,
    length: Int,
    flag: Int,
  ): Int {
    val isCombined = flag == (WallpaperManager.FLAG_SYSTEM or WallpaperManager.FLAG_LOCK)
    val beforeHomeId = if (isCombined) {
      WallpaperFastCache.queryWallpaperId(manager, WallpaperManager.FLAG_SYSTEM)
    } else {
      WallpaperFastCache.queryWallpaperId(manager, flag)
    }
    val beforeLockId = if (isCombined) {
      WallpaperFastCache.queryWallpaperId(manager, WallpaperManager.FLAG_LOCK)
    } else {
      -1
    }

    // The stream is already cropped and sized to the exact display canvas (targetWidth x targetHeight).
    // Passing null for visibleCropHint matches WallpaperRotationEngine and avoids forcing an extra
    // explicit crop hint pass in WallpaperManagerService.
    val returnedId = ByteArrayInputStream(encodedBytes, 0, length).use { stream ->
      manager.setStream(
        stream,
        null,
        true,
        flag,
      )
    }
    if (returnedId > 0) {
      return returnedId
    }

    // Per WallpaperManager.setStream contract, returning 0 indicates silent failure (e.g. null FD
    // from restricted profile, storage full, or unsupported lock target). Verify whether the OS
    // actually updated the wallpaper ID (for OEMs that apply without populating EXTRA_NEW_WALLPAPER_ID).
    return verifyNonPositiveSetStreamResult(
      isCombined = isCombined,
      beforePrimaryId = beforeHomeId,
      beforeSecondaryId = beforeLockId,
      queryPrimaryId = {
        WallpaperFastCache.queryWallpaperId(
          manager,
          if (isCombined) WallpaperManager.FLAG_SYSTEM else flag,
        )
      },
      querySecondaryId = {
        WallpaperFastCache.queryWallpaperId(manager, WallpaperManager.FLAG_LOCK)
      },
      returnedId = returnedId,
    )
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
     * Preserves lossless PNG encoding for PNG sources or any bitmap with alpha transparency,
     * while encoding opaque photographic sources (JPEG/WebP/HEIF) via fast NEON JPEG Q95.
     */
    internal fun shouldEncodeLosslessPng(sourceMimeType: String?, hasAlpha: Boolean): Boolean =
      sourceMimeType.equals(MIME_PNG, ignoreCase = true) || hasAlpha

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

    /**
     * Pure helper verifying whether a non-positive `WallpaperManager.setStream()` return value
     * represents an OEM that applied without populating `EXTRA_NEW_WALLPAPER_ID`, or a genuine
     * silent failure.
     */
    internal fun verifyNonPositiveSetStreamResult(
      isCombined: Boolean,
      beforePrimaryId: Int,
      beforeSecondaryId: Int,
      queryPrimaryId: () -> Int,
      querySecondaryId: () -> Int,
      returnedId: Int,
    ): Int {
      val afterPrimaryId = queryPrimaryId()
      if (!isCombined) {
        if (afterPrimaryId > 0 && afterPrimaryId != beforePrimaryId) {
          return afterPrimaryId
        }
        throw IOException("WallpaperManager.setStream returned $returnedId without updating wallpaper ID.")
      }
      val afterSecondaryId = querySecondaryId()
      val primaryChanged = afterPrimaryId > 0 && afterPrimaryId != beforePrimaryId
      val secondaryChanged = afterSecondaryId > 0 && afterSecondaryId != beforeSecondaryId
      if (primaryChanged || secondaryChanged) {
        return afterPrimaryId.takeIf { it > 0 } ?: afterSecondaryId
      }
      throw IOException("WallpaperManager.setStream returned $returnedId without updating wallpaper IDs.")
    }

    /**
     * Scans JPEG markers past arbitrarily large APP0–APP15/ICC/XMP/MPF/COM segments for a
     * Start-Of-Frame segment declaring 4 color components (CMYK/YCCK), which older Android
     * `WallpaperManagerService` builds misrender.
     */
    internal fun hasCmykSofMarker(bytes: ByteArray): Boolean {
      if (bytes.size < 4 || bytes[0] != 0xFF.toByte() || bytes[1] != 0xD8.toByte()) return false
      var pos = 2
      val limit = bytes.size
      while (pos + 3 < limit) {
        if (bytes[pos] != 0xFF.toByte()) return false
        while (pos < limit && bytes[pos] == 0xFF.toByte()) pos++
        if (pos >= limit) return false
        val marker = bytes[pos].toInt() and 0xFF
        pos++
        if (marker == 0xD9 || marker == 0xDA) {
          // EOI or SOS (entropy data follows).
          return false
        }
        if (marker == 0x01 || (marker in 0xD0..0xD7)) {
          continue
        }
        if (pos + 1 >= limit) return false
        val segLen = ((bytes[pos].toInt() and 0xFF) shl 8) or (bytes[pos + 1].toInt() and 0xFF)
        if (segLen < 2 || pos + segLen > limit) return false
        val isSof = (marker in 0xC0..0xC3) ||
          (marker in 0xC5..0xC7) ||
          (marker in 0xC9..0xCB) ||
          (marker in 0xCD..0xCF)
        if (isSof && segLen >= 8) {
          val components = bytes[pos + 7].toInt() and 0xFF
          return components == 4
        }
        pos += segLen
      }
      return false
    }

    /**
     * Pure container check for exact-size PNG passthrough: requires PNG signature, valid `IHDR`
     * with an opaque color type (grayscale 0, RGB 2, or indexed 3 with no `tRNS`), no `eXIf`
     * chunk (falls back to ImageDecoder when EXIF orientation metadata exists), and a complete
     * `IEND` trailer.
     */
    internal fun isOpaqueUprightPngContainer(bytes: ByteArray): Boolean {
      if (bytes.size < 45) return false
      if (
        bytes[0] != 0x89.toByte() ||
        bytes[1] != 0x50.toByte() ||
        bytes[2] != 0x4E.toByte() ||
        bytes[3] != 0x47.toByte() ||
        bytes[4] != 0x0D.toByte() ||
        bytes[5] != 0x0A.toByte() ||
        bytes[6] != 0x1A.toByte() ||
        bytes[7] != 0x0A.toByte()
      ) {
        return false
      }
      var pos = 8
      var sawIhdr = false
      while (pos + 12 <= bytes.size) {
        val chunkLen = readIntBE(bytes, pos)
        if (chunkLen < 0) return false
        val type = readIntBE(bytes, pos + 4)
        val dataStart = pos + 8
        val nextPos = dataStart.toLong() + chunkLen.toLong() + 4L
        if (nextPos > bytes.size.toLong()) return false
        when (type) {
          PNG_CHUNK_IHDR -> {
            if (sawIhdr || chunkLen != 13) return false
            val colorType = bytes[dataStart + 9].toInt() and 0xFF
            // 0 = grayscale, 2 = truecolor RGB, 3 = indexed palette (opaque if no tRNS chunk).
            // 4 (gray+alpha) and 6 (RGBA) carry an alpha channel -> require BitmapTransformer.
            if (colorType != 0 && colorType != 2 && colorType != 3) return false
            sawIhdr = true
          }
          PNG_CHUNK_TRNS -> return false // Transparent palette/color key -> require BitmapTransformer.
          PNG_CHUNK_EXIF -> return false // EXIF chunk present -> let ImageDecoder normalize orientation.
          PNG_CHUNK_IEND -> {
            if (chunkLen != 0 || !sawIhdr) return false
            return nextPos == bytes.size.toLong()
          }
        }
        pos = nextPos.toInt()
      }
      return false
    }

    private fun readIntBE(bytes: ByteArray, offset: Int): Int {
      return ((bytes[offset].toInt() and 0xFF) shl 24) or
        ((bytes[offset + 1].toInt() and 0xFF) shl 16) or
        ((bytes[offset + 2].toInt() and 0xFF) shl 8) or
        (bytes[offset + 3].toInt() and 0xFF)
    }

    private const val PNG_CHUNK_IHDR = 0x49484452
    private const val PNG_CHUNK_TRNS = 0x74524E53
    private const val PNG_CHUNK_EXIF = 0x65584966
    private const val PNG_CHUNK_IEND = 0x49454E44

    private const val CONTENT_SCHEME = "content"
    private const val MIME_JPEG = "image/jpeg"
    private const val MIME_PNG = "image/png"
    private const val JPEG_ENCODE_QUALITY = 95
    private const val ENCODED_STREAM_INITIAL_BYTES = 256 * 1024
    private const val JPEG_EOI_TAIL_SCAN_BYTES = 64
    private const val MAX_PASSTHROUGH_CONTENT_URI_BYTES = 8L * 1024L * 1024L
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
