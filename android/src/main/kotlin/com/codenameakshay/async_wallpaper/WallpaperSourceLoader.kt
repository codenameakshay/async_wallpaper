package com.codenameakshay.async_wallpaper

import android.content.Context
import android.content.res.AssetFileDescriptor
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.system.Os
import android.system.OsConstants
import androidx.annotation.RequiresApi
import androidx.core.graphics.createBitmap
import androidx.core.net.toUri
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.HttpsURLConnection
import kotlin.math.roundToInt

/**
 * A recoverable error while opening or decoding a [WallpaperSourceData].
 *
 * Callers can map [code] to their transport error without having to infer a
 * failure category from an exception message.
 */
class WallpaperSourceException(
  val code: String,
  message: String,
  cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Opens and decodes static wallpaper sources within strict encoded-byte and decoded-pixel bounds.
 *
 * On API 28+, uses [ImageDecoder] directly against files, byte buffers, single-open content URIs,
 * and cached/in-memory HTTPS responses to perform single-pass EXIF normalization, scaling, and
 * cropping without copying sources to temporary files. On API 24-27, falls back to single-FD
 * [BitmapFactory] decoding with fused EXIF + transform matrix scaling.
 */
class WallpaperSourceLoader(
  context: Context,
  private val limits: Limits = Limits(),
) {
  /** Limits that protect the host process from oversized encoded and decoded images. */
  data class Limits(
    val connectTimeoutMillis: Int = DEFAULT_CONNECT_TIMEOUT_MILLIS,
    val readTimeoutMillis: Int = DEFAULT_READ_TIMEOUT_MILLIS,
    val maxEncodedBytes: Long = DEFAULT_MAX_ENCODED_BYTES,
    val maxDecodedPixels: Long = DEFAULT_MAX_DECODED_PIXELS,
    val maxRedirects: Int = DEFAULT_MAX_REDIRECTS,
  ) {
    init {
      require(connectTimeoutMillis > 0) { "connectTimeoutMillis must be positive." }
      require(readTimeoutMillis > 0) { "readTimeoutMillis must be positive." }
      require(maxEncodedBytes > 0) { "maxEncodedBytes must be positive." }
      require(maxDecodedPixels > 0) { "maxDecodedPixels must be positive." }
      require(maxRedirects >= 0) { "maxRedirects must not be negative." }
    }
  }

  private val appContext = context.applicationContext

  internal val maxEncodedBytes: Long
    get() = limits.maxEncodedBytes

  internal val maxDecodedPixels: Long
    get() = limits.maxDecodedPixels

  internal data class LoadedImage(
    val bitmap: Bitmap,
    val sourceMimeType: String? = null,
    val contentFingerprint: String? = null,
  )

  internal sealed class ResolvedUrlPayload {
    class InMemory(
      val cacheKey: String,
      val bytes: ByteArray,
      val contentType: String?,
      val contentFingerprint: String,
      val expiresAtEpochMs: Long,
      val etag: String?,
      val lastModified: String?,
      val noStore: Boolean,
      val fromCache: Boolean,
    ) : ResolvedUrlPayload()

    class TempFile(val file: File) : ResolvedUrlPayload() {
      private val refCount = AtomicInteger(1)

      internal fun addFollowers(count: Int) {
        if (count > 0) {
          refCount.addAndGet(count)
        }
      }

      internal fun release() {
        if (refCount.decrementAndGet() <= 0) {
          file.delete()
        }
      }
    }
  }

  /**
   * Decodes [source] with a bounded sample size and applies supported EXIF orientation values.
   * The caller owns the returned bitmap and must recycle it when it is no longer needed.
   */
  @Throws(WallpaperSourceException::class)
  fun load(source: WallpaperSourceData): Bitmap = load(source, 0, 0, null)

  /**
   * Decodes [source], optionally targeting [targetWidth] x [targetHeight] under [scaleMode] so
   * scaling, cropping, and EXIF orientation are fused into the decode pass whenever possible.
   */
  @Throws(WallpaperSourceException::class)
  fun load(
    source: WallpaperSourceData,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData? = null,
  ): Bitmap = loadWithMetadata(source, targetWidth, targetHeight, scaleMode).bitmap

  /**
   * Like [load], additionally returning the decoded source MIME type and (when loaded from an
   * in-memory URL payload) a full SHA-256 content fingerprint so callers can preserve lossless
   * encoding and cache prepared streams by content digest instead of by bare URL.
   */
  @Throws(WallpaperSourceException::class)
  internal fun loadWithMetadata(
    source: WallpaperSourceData,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData? = null,
  ): LoadedImage {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      loadWithImageDecoder(source, targetWidth, targetHeight, scaleMode)
    } else {
      loadLegacy(source, targetWidth, targetHeight, scaleMode)
    }
  }

  /**
   * Fetches or resolves a URL wallpaper payload without decoding pixels yet, enabling callers to
   * run idempotent short-circuits, prepared-stream lookups, and exact-match passthrough on the
   * content fingerprint before spending CPU/RAM decoding.
   */
  @Throws(WallpaperSourceException::class)
  internal fun resolveUrlPayload(rawUrl: String): ResolvedUrlPayload {
    val uri = parseHttpsUri(rawUrl)
    val cacheKey = uri.toString()
    WallpaperFastCache.getUrl(appContext, cacheKey)?.let { cached ->
      if (cached.bytes.size.toLong() <= limits.maxEncodedBytes &&
        (cached.contentType == null || isImageContentType(cached.contentType))
      ) {
        return ResolvedUrlPayload.InMemory(
          cacheKey = cacheKey,
          bytes = cached.bytes,
          contentType = cached.contentType,
          contentFingerprint = cached.contentFingerprint,
          expiresAtEpochMs = cached.expiresAtEpochMs,
          etag = cached.etag,
          lastModified = cached.lastModified,
          noStore = false,
          fromCache = true,
        )
      }
    }
    return WallpaperFastCache.coalesceUrlFetch(
      key = cacheKey,
      onShare = { payload, followerCount ->
        if (payload is ResolvedUrlPayload.TempFile) {
          payload.addFollowers(followerCount)
        }
      },
      onRelease = { payload ->
        if (payload is ResolvedUrlPayload.TempFile) {
          payload.release()
        }
      },
    ) {
      // Re-check cache in case an earlier coalesced fetch just populated it.
      WallpaperFastCache.getUrl(appContext, cacheKey)?.let { cached ->
        if (cached.bytes.size.toLong() <= limits.maxEncodedBytes &&
          (cached.contentType == null || isImageContentType(cached.contentType))
        ) {
          return@coalesceUrlFetch ResolvedUrlPayload.InMemory(
            cacheKey = cacheKey,
            bytes = cached.bytes,
            contentType = cached.contentType,
            contentFingerprint = cached.contentFingerprint,
            expiresAtEpochMs = cached.expiresAtEpochMs,
            etag = cached.etag,
            lastModified = cached.lastModified,
            noStore = false,
            fromCache = true,
          )
        }
      }
      // Header-only metadata read avoids loading/CRCing up to 32 MiB from disk before knowing
      // whether the server will return 304 Not Modified.
      val staleMeta = WallpaperFastCache.getUrlMetadataForRevalidation(appContext, cacheKey)
      when (val payload = fetchNetworkPayload(uri, staleMeta)) {
        is NetworkPayload.InMemory -> {
          val fp = payload.precomputedFingerprint ?: WallpaperFastCache.bytesFingerprint(payload.bytes)
          ResolvedUrlPayload.InMemory(
            cacheKey = cacheKey,
            bytes = payload.bytes,
            contentType = payload.contentType,
            contentFingerprint = fp,
            expiresAtEpochMs = payload.expiresAtEpochMs,
            etag = payload.etag,
            lastModified = payload.lastModified,
            noStore = payload.noStore,
            fromCache = payload.revalidatedFromCache,
          )
        }
        is NetworkPayload.TempFile -> ResolvedUrlPayload.TempFile(payload.file)
      }
    }
  }

  /** Decodes a previously fetched [ResolvedUrlPayload] and caches it only after decode succeeds. */
  @Throws(WallpaperSourceException::class)
  internal fun decodeResolvedUrlPayload(
    payload: ResolvedUrlPayload,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData?,
  ): LoadedImage {
    return when (payload) {
      is ResolvedUrlPayload.InMemory -> {
        val decoded = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
          decodeWithImageDecoder(
            ImageDecoder.createSource(ByteBuffer.wrap(payload.bytes)),
            targetWidth,
            targetHeight,
            scaleMode,
          )
        } else {
          decodeBytesLegacy(payload.bytes, targetWidth, targetHeight, scaleMode)
        }
        cacheVerifiedUrlPayload(payload)
        decoded.copy(contentFingerprint = payload.contentFingerprint)
      }
      is ResolvedUrlPayload.TempFile -> try {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
          decodeWithImageDecoder(
            ImageDecoder.createSource(payload.file),
            targetWidth,
            targetHeight,
            scaleMode,
          )
        } else {
          decodeFileLegacy(payload.file, targetWidth, targetHeight, scaleMode)
        }
      } finally {
        payload.release()
      }
    }
  }

  /** Persists a URL payload into [WallpaperFastCache] after verification/decode has succeeded. */
  internal fun cacheVerifiedUrlPayload(payload: ResolvedUrlPayload.InMemory) {
    if (payload.fromCache || payload.noStore) return
    val hasValidators = !payload.etag.isNullOrBlank() || !payload.lastModified.isNullOrBlank()
    if (payload.expiresAtEpochMs > 0L || hasValidators) {
      WallpaperFastCache.putUrl(
        context = appContext,
        url = payload.cacheKey,
        bytes = payload.bytes,
        contentType = payload.contentType,
        expiresAtEpochMs = payload.expiresAtEpochMs,
        etag = payload.etag,
        lastModified = payload.lastModified,
        contentFingerprint = payload.contentFingerprint,
        noStore = payload.noStore,
      )
    }
  }

  @RequiresApi(Build.VERSION_CODES.P)
  private fun loadWithImageDecoder(
    source: WallpaperSourceData,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData?,
  ): LoadedImage {
    return when (source.kind ?: throw invalidSource("A wallpaper source kind is required.")) {
      WallpaperSourceKindData.FILE_PATH -> {
        val file = validateFile(requiredValue(source.filePath, "file path"))
        if (file.length() == 0L) {
          throw WallpaperSourceException(
            code = ERROR_INVALID_IMAGE,
            message = "The source does not contain a decodable image.",
          )
        }
        decodeWithImageDecoder(ImageDecoder.createSource(file), targetWidth, targetHeight, scaleMode)
      }
      WallpaperSourceKindData.BYTES -> {
        val bytes = validateBytes(source.bytes ?: throw invalidSource("Wallpaper bytes are required."))
        decodeWithImageDecoder(
          ImageDecoder.createSource(ByteBuffer.wrap(bytes)),
          targetWidth,
          targetHeight,
          scaleMode,
        )
      }
      WallpaperSourceKindData.URL -> {
        val urlValue = requiredValue(source.url, "URL")
        val payload = resolveUrlPayload(urlValue)
        decodeResolvedUrlPayload(payload, targetWidth, targetHeight, scaleMode)
      }
      WallpaperSourceKindData.CONTENT_URI -> {
        val value = requiredValue(source.contentUri, "content URI")
        val uri = validateContentUri(value)
        decodeContentUriWithImageDecoder(uri, null, targetWidth, targetHeight, scaleMode)
      }
    }
  }

  /**
   * Decodes a `CONTENT_URI` reusing an already-opened [afd] (ownership transfers to this method,
   * which always closes [afd] unless [ImageDecoder] takes ownership on API 29+).
   */
  @Throws(WallpaperSourceException::class)
  internal fun decodeContentUriFromDescriptor(
    uri: Uri,
    afd: AssetFileDescriptor,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData?,
  ): LoadedImage {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      return decodeContentUriWithImageDecoder(uri, afd, targetWidth, targetHeight, scaleMode)
    }
    runCatching { afd.close() }
    val snapshotFile = materializeSnapshot(contentUriInputSource(uri))
    return try {
      decodeFileLegacy(snapshotFile, targetWidth, targetHeight, scaleMode)
    } finally {
      snapshotFile.delete()
    }
  }

  @RequiresApi(Build.VERSION_CODES.P)
  private fun decodeContentUriWithImageDecoder(
    uri: Uri,
    existingAfd: AssetFileDescriptor?,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData?,
  ): LoadedImage {
    val afd = existingAfd ?: openContentUriDescriptorOrNull(uri)
    if (afd != null) {
      val knownLength = descriptorLength(afd)
      if (knownLength > limits.maxEncodedBytes) {
        runCatching { afd.close() }
        throw encodedImageTooLarge()
      }
      if (knownLength in 1L..limits.maxEncodedBytes) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          // Single-open fast path on API 29+: rewind if needed and hand the already-opened
          // AssetFileDescriptor to ImageDecoder without opening the ContentProvider a second time.
          val rewound = runCatching {
            Os.lseek(afd.fileDescriptor, afd.startOffset, OsConstants.SEEK_SET)
            true
          }.getOrDefault(false)
          if (rewound) {
            var consumedByDecoder = false
            try {
              return decodeWithImageDecoder(
                ImageDecoder.createSource {
                  consumedByDecoder = true
                  afd
                },
                targetWidth,
                targetHeight,
                scaleMode,
              )
            } catch (error: WallpaperSourceException) {
              if (!consumedByDecoder) {
                runCatching { afd.close() }
              }
              if (error.code != ERROR_SOURCE_UNAVAILABLE) {
                throw error
              }
            } catch (error: Throwable) {
              if (!consumedByDecoder) {
                runCatching { afd.close() }
              }
              throw error
            }
          } else {
            runCatching { afd.close() }
          }
        } else {
          runCatching { afd.close() }
          try {
            return decodeWithImageDecoder(
              ImageDecoder.createSource(appContext.contentResolver, uri),
              targetWidth,
              targetHeight,
              scaleMode,
            )
          } catch (error: WallpaperSourceException) {
            if (error.code != ERROR_SOURCE_UNAVAILABLE) {
              throw error
            }
          }
        }
      } else {
        runCatching { afd.close() }
      }
    }

    val snapshotFile = materializeSnapshot(contentUriInputSource(uri))
    return try {
      decodeWithImageDecoder(
        ImageDecoder.createSource(snapshotFile),
        targetWidth,
        targetHeight,
        scaleMode,
      )
    } finally {
      snapshotFile.delete()
    }
  }

  @RequiresApi(Build.VERSION_CODES.P)
  private fun decodeWithImageDecoder(
    imageSource: ImageDecoder.Source,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData?,
  ): LoadedImage {
    var detectedMimeType: String? = null
    val decoded = try {
      ImageDecoder.decodeBitmap(imageSource) { decoder, info, _ ->
        val srcWidth = info.size.width
        val srcHeight = info.size.height
        if (srcWidth <= 0 || srcHeight <= 0) {
          throw WallpaperSourceException(
            code = ERROR_INVALID_IMAGE,
            message = "The source does not contain a decodable image.",
          )
        }
        val mimeType = info.mimeType
        if (mimeType.isNotEmpty() && !isImageContentType(mimeType)) {
          throw WallpaperSourceException(
            code = ERROR_INVALID_CONTENT_TYPE,
            message = "The source does not contain an image MIME type.",
          )
        }
        detectedMimeType = mimeType.takeIf { it.isNotEmpty() }?.lowercase(Locale.ROOT)
        decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
        decoder.isMutableRequired = false
        // Preserve Display-P3 and other RGB color spaces for vivid camera photos, while converting
        // non-RGB spaces (such as CMYK) cleanly to sRGB.
        val sourceColorSpace = info.colorSpace
        if (sourceColorSpace != null && sourceColorSpace.model != ColorSpace.Model.RGB) {
          decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
        }
        configureImageDecoderTarget(decoder, srcWidth, srcHeight, targetWidth, targetHeight, scaleMode)
      }
    } catch (error: WallpaperSourceException) {
      throw error
    } catch (error: ImageDecoder.DecodeException) {
      val cause = error.cause
      if (cause is WallpaperSourceException) {
        throw cause
      }
      if (error.error == ImageDecoder.DecodeException.SOURCE_EXCEPTION) {
        throw sourceUnavailable(error)
      }
      throw WallpaperSourceException(
        code = ERROR_INVALID_IMAGE,
        message = "The source could not be decoded as an image.",
        cause = error,
      )
    } catch (error: IOException) {
      throw sourceUnavailable(error)
    } catch (error: SecurityException) {
      throw sourceUnavailable(error)
    }

    if (decoded.width <= 0 || decoded.height <= 0) {
      decoded.recycle()
      throw WallpaperSourceException(
        code = ERROR_INVALID_IMAGE,
        message = "The decoded image has invalid dimensions.",
      )
    }
    if (pixelCount(decoded.width, decoded.height) > limits.maxDecodedPixels) {
      decoded.recycle()
      throw WallpaperSourceException(
        code = ERROR_IMAGE_TOO_LARGE,
        message = "The decoded image exceeds the configured pixel limit.",
      )
    }
    return LoadedImage(bitmap = decoded, sourceMimeType = detectedMimeType)
  }

  @RequiresApi(Build.VERSION_CODES.P)
  private fun configureImageDecoderTarget(
    decoder: ImageDecoder,
    srcWidth: Int,
    srcHeight: Int,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData?,
  ) {
    if (targetWidth <= 0 || targetHeight <= 0 || scaleMode == null) {
      val sampleSize = calculateInSampleSize(srcWidth, srcHeight, limits.maxDecodedPixels)
      if (sampleSize > 1) {
        decoder.setTargetSampleSize(sampleSize)
      }
      return
    }

    val spec = BitmapTransformMath.calculate(
      mode = scaleMode,
      sourceWidth = srcWidth,
      sourceHeight = srcHeight,
      targetWidth = targetWidth,
      targetHeight = targetHeight,
    )

    when (scaleMode) {
      WallpaperScaleModeData.CENTER_CROP -> {
        val cropWidth = spec.sourceRect.width
        val cropHeight = spec.sourceRect.height
        val scaledW = (srcWidth.toDouble() * targetWidth / cropWidth)
          .roundToInt()
          .coerceAtLeast(targetWidth)
        val scaledH = (srcHeight.toDouble() * targetHeight / cropHeight)
          .roundToInt()
          .coerceAtLeast(targetHeight)
        if (
          pixelCount(scaledW, scaledH) <= limits.maxDecodedPixels &&
          scaledW <= MAX_DECODER_DIMENSION &&
          scaledH <= MAX_DECODER_DIMENSION
        ) {
          if (scaledW != srcWidth || scaledH != srcHeight) {
            decoder.setTargetSize(scaledW, scaledH)
          }
          val cropLeft = (spec.sourceRect.left.toDouble() * scaledW / srcWidth)
            .roundToInt()
            .coerceIn(0, scaledW - targetWidth)
          val cropTop = (spec.sourceRect.top.toDouble() * scaledH / srcHeight)
            .roundToInt()
            .coerceIn(0, scaledH - targetHeight)
          if (cropLeft != 0 || cropTop != 0 || targetWidth != scaledW || targetHeight != scaledH) {
            decoder.setCrop(Rect(cropLeft, cropTop, cropLeft + targetWidth, cropTop + targetHeight))
          }
        } else {
          applyFallbackSampleSize(decoder, srcWidth, srcHeight)
        }
      }
      WallpaperScaleModeData.FILL -> {
        val scaledW = spec.destinationRect.width
        val scaledH = spec.destinationRect.height
        if (
          scaledW >= targetWidth &&
          scaledH >= targetHeight &&
          pixelCount(scaledW, scaledH) <= limits.maxDecodedPixels &&
          scaledW <= MAX_DECODER_DIMENSION &&
          scaledH <= MAX_DECODER_DIMENSION
        ) {
          if (scaledW != srcWidth || scaledH != srcHeight) {
            decoder.setTargetSize(scaledW, scaledH)
          }
          val cropLeft = (-spec.destinationRect.left).coerceIn(0, scaledW - targetWidth)
          val cropTop = (-spec.destinationRect.top).coerceIn(0, scaledH - targetHeight)
          if (cropLeft != 0 || cropTop != 0 || targetWidth != scaledW || targetHeight != scaledH) {
            decoder.setCrop(Rect(cropLeft, cropTop, cropLeft + targetWidth, cropTop + targetHeight))
          }
        } else {
          applyFallbackSampleSize(decoder, srcWidth, srcHeight)
        }
      }
      WallpaperScaleModeData.FIT_CENTER,
      WallpaperScaleModeData.STRETCH,
      -> {
        val dstW = spec.destinationRect.width
        val dstH = spec.destinationRect.height
        if (
          dstW > 0 &&
          dstH > 0 &&
          pixelCount(dstW, dstH) <= limits.maxDecodedPixels &&
          dstW <= MAX_DECODER_DIMENSION &&
          dstH <= MAX_DECODER_DIMENSION
        ) {
          if (dstW != srcWidth || dstH != srcHeight) {
            decoder.setTargetSize(dstW, dstH)
          }
        } else {
          applyFallbackSampleSize(decoder, srcWidth, srcHeight)
        }
      }
      WallpaperScaleModeData.CENTER -> {
        if (srcWidth > targetWidth || srcHeight > targetHeight) {
          val crop = spec.sourceRect
          if (pixelCount(crop.width, crop.height) <= limits.maxDecodedPixels) {
            decoder.setCrop(Rect(crop.left, crop.top, crop.right, crop.bottom))
          } else {
            applyFallbackSampleSize(decoder, srcWidth, srcHeight)
          }
        } else {
          applyFallbackSampleSize(decoder, srcWidth, srcHeight)
        }
      }
    }
  }

  @RequiresApi(Build.VERSION_CODES.P)
  private fun applyFallbackSampleSize(decoder: ImageDecoder, srcWidth: Int, srcHeight: Int) {
    val sampleSize = calculateInSampleSize(srcWidth, srcHeight, limits.maxDecodedPixels)
    if (sampleSize > 1) {
      decoder.setTargetSampleSize(sampleSize)
    }
  }

  private fun loadLegacy(
    source: WallpaperSourceData,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData?,
  ): LoadedImage {
    return when (source.kind ?: throw invalidSource("A wallpaper source kind is required.")) {
      WallpaperSourceKindData.FILE_PATH -> {
        val file = validateFile(requiredValue(source.filePath, "file path"))
        decodeFileLegacy(file, targetWidth, targetHeight, scaleMode)
      }
      WallpaperSourceKindData.BYTES -> {
        val bytes = validateBytes(source.bytes ?: throw invalidSource("Wallpaper bytes are required."))
        decodeBytesLegacy(bytes, targetWidth, targetHeight, scaleMode)
      }
      WallpaperSourceKindData.URL -> {
        val urlValue = requiredValue(source.url, "URL")
        val payload = resolveUrlPayload(urlValue)
        decodeResolvedUrlPayload(payload, targetWidth, targetHeight, scaleMode)
      }
      WallpaperSourceKindData.CONTENT_URI -> {
        val uri = validateContentUri(requiredValue(source.contentUri, "content URI"))
        val snapshotFile = materializeSnapshot(contentUriInputSource(uri))
        try {
          decodeFileLegacy(snapshotFile, targetWidth, targetHeight, scaleMode)
        } finally {
          snapshotFile.delete()
        }
      }
    }
  }

  private fun decodeFileLegacy(
    file: File,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData?,
  ): LoadedImage {
    val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    val exifOrientation: Int
    val decoded: Bitmap
    try {
      // Single-FD reuse across bounds, EXIF, and pixel decode (1 open instead of 3).
      FileInputStream(file).use { fis ->
        BitmapFactory.decodeFileDescriptor(fis.fd, null, boundsOptions)
        validateBoundsOptions(boundsOptions)

        exifOrientation = try {
          fis.channel.position(0L)
          ExifInterface(fis.fd).getAttributeInt(
            ExifInterface.TAG_ORIENTATION,
            ExifInterface.ORIENTATION_NORMAL,
          )
        } catch (_: Exception) {
          ExifInterface.ORIENTATION_NORMAL
        }

        val sampleSize = calculateTargetAwareSampleSize(
          rawWidth = boundsOptions.outWidth,
          rawHeight = boundsOptions.outHeight,
          exifOrientation = exifOrientation,
          targetWidth = targetWidth,
          targetHeight = targetHeight,
          scaleMode = scaleMode,
        )
        val decodeOptions = BitmapFactory.Options().apply {
          inSampleSize = sampleSize
          inScaled = false
          inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        fis.channel.position(0L)
        decoded = BitmapFactory.decodeFileDescriptor(fis.fd, null, decodeOptions)
          ?: throw WallpaperSourceException(
            code = ERROR_INVALID_IMAGE,
            message = "The source could not be decoded as an image.",
          )
      }
    } catch (error: WallpaperSourceException) {
      throw error
    } catch (error: IOException) {
      throw sourceUnavailable(error)
    } catch (error: SecurityException) {
      throw sourceUnavailable(error)
    }
    return LoadedImage(
      bitmap = finalizeLegacyBitmap(decoded, exifOrientation, targetWidth, targetHeight, scaleMode),
      sourceMimeType = boundsOptions.outMimeType?.lowercase(Locale.ROOT),
    )
  }

  private fun decodeBytesLegacy(
    bytes: ByteArray,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData?,
  ): LoadedImage {
    val boundsOptions = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, boundsOptions)
    validateBoundsOptions(boundsOptions)

    // Catch all Exceptions (not only IOException): Android 7-8 ExifInterface can throw
    // RuntimeException / ArrayIndexOutOfBoundsException on malformed EXIF blocks.
    val exifOrientation = try {
      ByteArrayInputStream(bytes).use { input ->
        ExifInterface(input).getAttributeInt(
          ExifInterface.TAG_ORIENTATION,
          ExifInterface.ORIENTATION_NORMAL,
        )
      }
    } catch (_: Exception) {
      ExifInterface.ORIENTATION_NORMAL
    }

    val sampleSize = calculateTargetAwareSampleSize(
      rawWidth = boundsOptions.outWidth,
      rawHeight = boundsOptions.outHeight,
      exifOrientation = exifOrientation,
      targetWidth = targetWidth,
      targetHeight = targetHeight,
      scaleMode = scaleMode,
    )
    val decodeOptions = BitmapFactory.Options().apply {
      inSampleSize = sampleSize
      inScaled = false
      inPreferredConfig = Bitmap.Config.ARGB_8888
    }
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOptions)
      ?: throw WallpaperSourceException(
        code = ERROR_INVALID_IMAGE,
        message = "The source could not be decoded as an image.",
      )
    return LoadedImage(
      bitmap = finalizeLegacyBitmap(decoded, exifOrientation, targetWidth, targetHeight, scaleMode),
      sourceMimeType = boundsOptions.outMimeType?.lowercase(Locale.ROOT),
    )
  }

  private fun validateBoundsOptions(options: BitmapFactory.Options) {
    if (options.outWidth <= 0 || options.outHeight <= 0) {
      throw WallpaperSourceException(
        code = ERROR_INVALID_IMAGE,
        message = "The source does not contain a decodable image.",
      )
    }
    if (options.outMimeType != null && !isImageContentType(options.outMimeType)) {
      throw WallpaperSourceException(
        code = ERROR_INVALID_CONTENT_TYPE,
        message = "The source does not contain an image MIME type.",
      )
    }
  }

  private fun finalizeLegacyBitmap(
    decoded: Bitmap,
    exifOrientation: Int,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData?,
  ): Bitmap {
    if (decoded.width <= 0 || decoded.height <= 0) {
      decoded.recycle()
      throw WallpaperSourceException(
        code = ERROR_INVALID_IMAGE,
        message = "The decoded image has invalid dimensions.",
      )
    }
    if (pixelCount(decoded.width, decoded.height) > limits.maxDecodedPixels) {
      decoded.recycle()
      throw WallpaperSourceException(
        code = ERROR_IMAGE_TOO_LARGE,
        message = "The decoded image exceeds the configured pixel limit.",
      )
    }
    // When both a non-identity EXIF transform and a target canvas are requested on API 24-27,
    // fuse EXIF orientation + scale + crop into a single target-sized bitmap draw instead of
    // allocating a full-size intermediate rotated bitmap (up to 64 MB saved).
    if (
      needsExifTransform(exifOrientation) &&
      targetWidth > 0 &&
      targetHeight > 0 &&
      scaleMode != null &&
      pixelCount(targetWidth, targetHeight) <= limits.maxDecodedPixels
    ) {
      val fused = fuseExifAndTransformLegacy(decoded, exifOrientation, targetWidth, targetHeight, scaleMode)
      decoded.recycle()
      return fused
    }
    val normalized = applyExifOrientation(decoded, exifOrientation)
    if (pixelCount(normalized.width, normalized.height) > limits.maxDecodedPixels) {
      if (!normalized.isRecycled) {
        normalized.recycle()
      }
      throw WallpaperSourceException(
        code = ERROR_IMAGE_TOO_LARGE,
        message = "The decoded image exceeds the configured pixel limit.",
      )
    }
    return normalized
  }

  private fun needsExifTransform(orientation: Int): Boolean {
    return when (orientation) {
      ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
      ExifInterface.ORIENTATION_ROTATE_180,
      ExifInterface.ORIENTATION_FLIP_VERTICAL,
      ExifInterface.ORIENTATION_TRANSPOSE,
      ExifInterface.ORIENTATION_ROTATE_90,
      ExifInterface.ORIENTATION_TRANSVERSE,
      ExifInterface.ORIENTATION_ROTATE_270,
      -> true
      else -> false
    }
  }

  private fun fuseExifAndTransformLegacy(
    decoded: Bitmap,
    exifOrientation: Int,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData,
  ): Bitmap {
    val rawW = decoded.width
    val rawH = decoded.height
    val swapsAxes = exifOrientation == ExifInterface.ORIENTATION_ROTATE_90 ||
      exifOrientation == ExifInterface.ORIENTATION_ROTATE_270 ||
      exifOrientation == ExifInterface.ORIENTATION_TRANSPOSE ||
      exifOrientation == ExifInterface.ORIENTATION_TRANSVERSE
    val orientedW = if (swapsAxes) rawH else rawW
    val orientedH = if (swapsAxes) rawW else rawH
    val spec = BitmapTransformMath.calculate(
      mode = scaleMode,
      sourceWidth = orientedW,
      sourceHeight = orientedH,
      targetWidth = targetWidth,
      targetHeight = targetHeight,
    )

    val matrix = Matrix()
    when (exifOrientation) {
      ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> {
        matrix.postScale(-1f, 1f)
        matrix.postTranslate(rawW.toFloat(), 0f)
      }
      ExifInterface.ORIENTATION_ROTATE_180 -> {
        matrix.postRotate(180f)
        matrix.postTranslate(rawW.toFloat(), rawH.toFloat())
      }
      ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
        matrix.postScale(1f, -1f)
        matrix.postTranslate(0f, rawH.toFloat())
      }
      ExifInterface.ORIENTATION_TRANSPOSE -> {
        matrix.postRotate(90f)
        matrix.postScale(-1f, 1f)
      }
      ExifInterface.ORIENTATION_ROTATE_90 -> {
        matrix.postRotate(90f)
        matrix.postTranslate(rawH.toFloat(), 0f)
      }
      ExifInterface.ORIENTATION_TRANSVERSE -> {
        matrix.postRotate(-90f)
        matrix.postScale(-1f, 1f)
        matrix.postTranslate(rawH.toFloat(), rawW.toFloat())
      }
      ExifInterface.ORIENTATION_ROTATE_270 -> {
        matrix.postRotate(-90f)
        matrix.postTranslate(0f, rawW.toFloat())
      }
    }

    val scaleX = spec.destinationRect.width.toFloat() / spec.sourceRect.width.toFloat()
    val scaleY = spec.destinationRect.height.toFloat() / spec.sourceRect.height.toFloat()
    matrix.postTranslate(-spec.sourceRect.left.toFloat(), -spec.sourceRect.top.toFloat())
    matrix.postScale(scaleX, scaleY)
    matrix.postTranslate(spec.destinationRect.left.toFloat(), spec.destinationRect.top.toFloat())

    val hasAlpha = decoded.hasAlpha()
    val output = createBitmap(targetWidth, targetHeight, Bitmap.Config.ARGB_8888)
    output.setHasAlpha(hasAlpha)
    val canvas = Canvas(output)
    val coversOutput = !hasAlpha &&
      spec.destinationRect.left <= 0 &&
      spec.destinationRect.top <= 0 &&
      spec.destinationRect.right >= targetWidth &&
      spec.destinationRect.bottom >= targetHeight
    if (!hasAlpha && !coversOutput) {
      canvas.drawColor(Color.BLACK)
    }
    canvas.clipRect(
      spec.destinationRect.left.coerceAtLeast(0),
      spec.destinationRect.top.coerceAtLeast(0),
      spec.destinationRect.right.coerceAtMost(targetWidth),
      spec.destinationRect.bottom.coerceAtMost(targetHeight),
    )
    canvas.drawBitmap(decoded, matrix, Paint(Paint.FILTER_BITMAP_FLAG))
    return output
  }

  private fun calculateTargetAwareSampleSize(
    rawWidth: Int,
    rawHeight: Int,
    exifOrientation: Int,
    targetWidth: Int,
    targetHeight: Int,
    scaleMode: WallpaperScaleModeData?,
  ): Int {
    var sampleSize = calculateInSampleSize(rawWidth, rawHeight, limits.maxDecodedPixels)
    if (targetWidth <= 0 || targetHeight <= 0 || scaleMode == null || scaleMode == WallpaperScaleModeData.CENTER) {
      return sampleSize
    }
    val swapsAxes = exifOrientation == ExifInterface.ORIENTATION_ROTATE_90 ||
      exifOrientation == ExifInterface.ORIENTATION_ROTATE_270 ||
      exifOrientation == ExifInterface.ORIENTATION_TRANSPOSE ||
      exifOrientation == ExifInterface.ORIENTATION_TRANSVERSE
    val orientedW = if (swapsAxes) rawHeight else rawWidth
    val orientedH = if (swapsAxes) rawWidth else rawHeight
    val (reqW, reqH) = if (scaleMode == WallpaperScaleModeData.FIT_CENTER) {
      val dest = BitmapTransformMath.calculate(scaleMode, orientedW, orientedH, targetWidth, targetHeight).destinationRect
      dest.width to dest.height
    } else {
      targetWidth to targetHeight
    }
    while (sampleSize <= Int.MAX_VALUE / 2) {
      val next = sampleSize * 2
      if (orientedW / next >= reqW && orientedH / next >= reqH) {
        sampleSize = next
      } else {
        break
      }
    }
    return sampleSize
  }

  private fun validateFile(value: String): File {
    val file = File(value)
    if (!file.isFile || !file.canRead()) {
      throw WallpaperSourceException(
        code = ERROR_SOURCE_UNAVAILABLE,
        message = "The wallpaper file is not readable.",
      )
    }
    if (file.length() > limits.maxEncodedBytes) {
      throw encodedImageTooLarge()
    }
    return file
  }

  private fun validateBytes(value: ByteArray): ByteArray {
    if (value.isEmpty()) {
      throw invalidSource("Wallpaper bytes must not be empty.")
    }
    if (value.size.toLong() > limits.maxEncodedBytes) {
      throw encodedImageTooLarge()
    }
    return value
  }

  internal fun validateContentUri(value: String): Uri {
    val uri = value.toUri()
    if (!uri.scheme.equals(CONTENT_SCHEME, ignoreCase = true) || uri.authority.isNullOrBlank()) {
      throw invalidSource("Wallpaper content sources must use a content URI.")
    }
    val contentType = try {
      appContext.contentResolver.getType(uri)
    } catch (error: Exception) {
      throw sourceUnavailable(error)
    }
    if (contentType != null && !isImageContentType(contentType)) {
      throw WallpaperSourceException(
        code = ERROR_INVALID_CONTENT_TYPE,
        message = "The content URI does not identify an image.",
      )
    }
    return uri
  }

  internal fun openContentUriDescriptorOrNull(uri: Uri): AssetFileDescriptor? {
    return try {
      appContext.contentResolver.openAssetFileDescriptor(uri, "r")
    } catch (_: FileNotFoundException) {
      // Cloud DocumentsProviders (e.g. Google Drive) expose virtual files only through typed descriptors.
      try {
        appContext.contentResolver.openTypedAssetFileDescriptor(uri, "image/*", null)
      } catch (_: IOException) {
        null
      } catch (error: SecurityException) {
        throw sourceUnavailable(error)
      } catch (_: RuntimeException) {
        null
      }
    } catch (_: IOException) {
      null
    } catch (error: SecurityException) {
      throw sourceUnavailable(error)
    } catch (_: RuntimeException) {
      null
    }
  }

  internal fun descriptorLength(afd: AssetFileDescriptor): Long {
    val declared = afd.length
    if (declared > 0L) return declared
    return try {
      val st = Os.fstat(afd.fileDescriptor)
      if (st.st_size > 0L) st.st_size else -1L
    } catch (_: Throwable) {
      -1L
    }
  }

  private fun contentUriInputSource(uri: Uri): () -> InputStream = {
    val stream = try {
      appContext.contentResolver.openInputStream(uri)
    } catch (_: FileNotFoundException) {
      try {
        appContext.contentResolver.openTypedAssetFileDescriptor(uri, "image/*", null)?.createInputStream()
      } catch (error: SecurityException) {
        throw sourceUnavailable(error)
      } catch (error: IOException) {
        throw sourceUnavailable(error)
      } catch (error: RuntimeException) {
        throw sourceUnavailable(error)
      }
    } catch (error: SecurityException) {
      throw sourceUnavailable(error)
    } catch (error: RuntimeException) {
      throw sourceUnavailable(error)
    } ?: throw WallpaperSourceException(
      code = ERROR_SOURCE_UNAVAILABLE,
      message = "The content URI could not be opened.",
    )
    bounded(stream)
  }

  private fun materializeSnapshot(openSource: () -> InputStream): File {
    return try {
      BoundedSourceSnapshot.materialize(
        openSource = openSource,
        cacheDirectory = appContext.cacheDir,
        maxBytes = limits.maxEncodedBytes,
      )
    } catch (error: WallpaperSourceException) {
      throw error
    } catch (error: IOException) {
      throw sourceUnavailable(error)
    } catch (error: SecurityException) {
      throw sourceUnavailable(error)
    }
  }

  private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
    val matrix = Matrix()
    val needsTransform = when (orientation) {
      ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> {
        matrix.setScale(-1f, 1f)
        true
      }
      ExifInterface.ORIENTATION_ROTATE_180 -> {
        matrix.setRotate(180f)
        true
      }
      ExifInterface.ORIENTATION_FLIP_VERTICAL -> {
        matrix.setScale(1f, -1f)
        true
      }
      ExifInterface.ORIENTATION_TRANSPOSE -> {
        matrix.setRotate(90f)
        matrix.postScale(-1f, 1f)
        true
      }
      ExifInterface.ORIENTATION_ROTATE_90 -> {
        matrix.setRotate(90f)
        true
      }
      ExifInterface.ORIENTATION_TRANSVERSE -> {
        matrix.setRotate(-90f)
        matrix.postScale(-1f, 1f)
        true
      }
      ExifInterface.ORIENTATION_ROTATE_270 -> {
        matrix.setRotate(-90f)
        true
      }
      else -> false
    }
    if (!needsTransform) {
      return bitmap
    }

    val normalized = Bitmap.createBitmap(
      bitmap,
      0,
      0,
      bitmap.width,
      bitmap.height,
      matrix,
      true,
    )
    if (normalized !== bitmap) {
      bitmap.recycle()
    }
    return normalized
  }

  private fun fetchNetworkPayload(
    initialUri: URI,
    initialRevalidation: WallpaperFastCache.UrlRevalidationMetadata? = null,
  ): NetworkPayload {
    var currentUri = initialUri
    var revalidation = initialRevalidation
    var redirectCount = 0
    var retryCount = 0
    while (true) {
      val connection = createHttpsConnection(
        uri = currentUri,
        revalidation = if (redirectCount == 0) revalidation else null,
      )
      try {
        val status = connection.responseCode
        if (status == HTTP_NOT_MODIFIED && redirectCount == 0 && revalidation != null) {
          val cacheControl = connection.getHeaderField(HTTP_CACHE_CONTROL_HEADER)
          val expiresHeader = connection.getHeaderField(HTTP_EXPIRES_HEADER)
          val ageHeader = connection.getHeaderField(HTTP_AGE_HEADER)
          val newEtag = connection.getHeaderField(HttpTransferPolicy.HEADER_ETAG) ?: revalidation.etag
          val newLastModified = connection.getHeaderField(HttpTransferPolicy.HEADER_LAST_MODIFIED)
            ?: revalidation.lastModified
          val noStore = WallpaperFastCache.isNoStore(cacheControl)
          val newExpiry = WallpaperFastCache.parseFreshnessExpiryEpochMs(
            cacheControl = cacheControl,
            expiresHeader = expiresHeader,
            ageHeader = ageHeader,
          )
          drainAndCloseForKeepAlive(connection)

          val cacheKey = initialUri.toString()
          val cachedEntry = WallpaperFastCache.getUrlForRevalidation(appContext, cacheKey)
          val fingerprintMatches = cachedEntry != null &&
            (revalidation.contentFingerprint == null || cachedEntry.contentFingerprint == revalidation.contentFingerprint)
          if (cachedEntry == null || !fingerprintMatches) {
            // Entry was evicted or replaced concurrently before 304 arrived; re-issue unconditional GET once.
            revalidation = null
            continue
          }
          val verifiedEntry = cachedEntry
          if (noStore) {
            // Server explicitly forbade caching on 304: evict stale validator entry from RAM + disk.
            WallpaperFastCache.removeUrl(appContext, cacheKey)
          } else if (newExpiry > 0L || !newEtag.isNullOrBlank() || !newLastModified.isNullOrBlank()) {
            WallpaperFastCache.refreshUrlAfter304(
              context = appContext,
              url = cacheKey,
              existing = verifiedEntry,
              newExpiresAtEpochMs = newExpiry,
              newEtag = newEtag,
              newLastModified = newLastModified,
            )
          }
          return NetworkPayload.InMemory(
            bytes = verifiedEntry.bytes,
            contentType = verifiedEntry.contentType,
            expiresAtEpochMs = newExpiry,
            etag = newEtag,
            lastModified = newLastModified,
            noStore = noStore,
            precomputedFingerprint = verifiedEntry.contentFingerprint,
            revalidatedFromCache = true,
          )
        }

        if (HttpTransferPolicy.isRedirectStatus(status)) {
          if (redirectCount >= limits.maxRedirects) {
            drainAndCloseForKeepAlive(connection)
            throw WallpaperSourceException(
              code = ERROR_HTTP_STATUS,
              message = "The image URL redirected too many times.",
            )
          }
          val location = connection.getHeaderField(HTTP_LOCATION_HEADER)
            ?: run {
              drainAndCloseForKeepAlive(connection)
              throw WallpaperSourceException(
                code = ERROR_HTTP_STATUS,
                message = "The image URL redirected without a location.",
              )
            }
          drainAndCloseForKeepAlive(connection)
          val redirectUri = try {
            HttpTransferPolicy.resolveRedirectUri(currentUri, location)
          } catch (error: IllegalArgumentException) {
            throw WallpaperSourceException(
              code = ERROR_INVALID_URL,
              message = "The image server returned an invalid redirect URL.",
              cause = error,
            )
          }
          currentUri = parseHttpsUri(redirectUri.toString())
          redirectCount += 1
          continue
        }

        if (HttpTransferPolicy.isRetryableHttpStatus(status) && retryCount < HttpTransferPolicy.MAX_TRANSIENT_RETRIES) {
          val retryAfter = connection.getHeaderField(HttpTransferPolicy.HEADER_RETRY_AFTER)
          drainAndCloseForKeepAlive(connection)
          val delayMs = HttpTransferPolicy.computeBackoffMillis(retryCount, retryAfter)
          retryCount += 1
          if (HttpTransferPolicy.sleepBackoff(delayMs)) {
            continue
          }
          throw WallpaperSourceException(
            code = ERROR_HTTP_STATUS,
            message = "The image server returned HTTP $status.",
          )
        }

        if (status !in HTTP_SUCCESS_START..HTTP_SUCCESS_END) {
          drainAndCloseForKeepAlive(connection)
          throw WallpaperSourceException(
            code = ERROR_HTTP_STATUS,
            message = "The image server returned HTTP $status.",
          )
        }
        val contentType = connection.contentType
        if (!isImageContentType(contentType)) {
          drainAndCloseForKeepAlive(connection)
          throw WallpaperSourceException(
            code = ERROR_INVALID_CONTENT_TYPE,
            message = "The image server did not return an image content type.",
          )
        }
        val contentLength = connection.contentLengthLong
        if (contentLength > limits.maxEncodedBytes) {
          connection.disconnect()
          throw encodedImageTooLarge()
        }

        val cacheControl = connection.getHeaderField(HTTP_CACHE_CONTROL_HEADER)
        val expiresHeader = connection.getHeaderField(HTTP_EXPIRES_HEADER)
        val ageHeader = connection.getHeaderField(HTTP_AGE_HEADER)
        val noStore = WallpaperFastCache.isNoStore(cacheControl)
        val etag = if (status == HTTP_OK && redirectCount == 0 && !noStore) {
          connection.getHeaderField(HttpTransferPolicy.HEADER_ETAG)
        } else {
          null
        }
        val lastModified = if (status == HTTP_OK && redirectCount == 0 && !noStore) {
          connection.getHeaderField(HttpTransferPolicy.HEADER_LAST_MODIFIED)
        } else {
          null
        }
        // Only cache direct 200 responses with explicit HTTP freshness. Redirecting endpoints
        // (such as random image services that 302 to a cacheable CDN asset) must never be cached
        // under the initial URL.
        val expiresAtEpochMs = if (status == HTTP_OK && redirectCount == 0) {
          WallpaperFastCache.parseFreshnessExpiryEpochMs(
            cacheControl = cacheControl,
            expiresHeader = expiresHeader,
            ageHeader = ageHeader,
          )
        } else {
          0L
        }
        val stream = bounded(DisconnectingInputStream(connection.inputStream, connection))
        return readNetworkStream(
          input = stream,
          contentLength = contentLength,
          contentType = contentType,
          expiresAtEpochMs = expiresAtEpochMs,
          etag = etag,
          lastModified = lastModified,
          noStore = noStore,
        )
      } catch (error: WallpaperSourceException) {
        throw error
      } catch (error: IOException) {
        connection.disconnect()
        if (
          HttpTransferPolicy.isRetryableNetworkException(error) &&
          retryCount < HttpTransferPolicy.MAX_TRANSIENT_RETRIES
        ) {
          val delayMs = HttpTransferPolicy.computeBackoffMillis(retryCount)
          retryCount += 1
          if (HttpTransferPolicy.sleepBackoff(delayMs)) {
            continue
          }
        }
        throw sourceUnavailable(error)
      } catch (error: SecurityException) {
        connection.disconnect()
        throw sourceUnavailable(error)
      } catch (error: RuntimeException) {
        connection.disconnect()
        throw sourceUnavailable(error)
      }
    }
  }

  private fun readNetworkStream(
    input: InputStream,
    contentLength: Long,
    contentType: String?,
    expiresAtEpochMs: Long,
    etag: String?,
    lastModified: String?,
    noStore: Boolean,
  ): NetworkPayload {
    var spillFile: File? = null
    val buffer = IoBufferPool.acquire()
    try {
      input.use { stream ->
        if (contentLength > IN_MEMORY_URL_MAX_BYTES) {
          val file = File.createTempFile("async-wallpaper-source-", ".image", appContext.cacheDir)
          spillFile = file
          FileOutputStream(file).use { out ->
            while (true) {
              val count = stream.read(buffer)
              if (count < 0) break
              if (count > 0) out.write(buffer, 0, count)
            }
          }
          return NetworkPayload.TempFile(file)
        }

        if (contentLength in 1L..IN_MEMORY_URL_MAX_BYTES) {
          val exactCapacity = contentLength.toInt()
          var mem: DirectByteArrayOutputStream? = DirectByteArrayOutputStream(exactCapacity)
          var fileOut: FileOutputStream? = null
          try {
            while (true) {
              val count = stream.read(buffer)
              if (count < 0) break
              if (count == 0) continue
              val currentFileOut = fileOut
              if (currentFileOut != null) {
                currentFileOut.write(buffer, 0, count)
              } else {
                val activeMem = mem!!
                if (activeMem.size() + count > IN_MEMORY_URL_MAX_BYTES) {
                  val file = File.createTempFile("async-wallpaper-source-", ".image", appContext.cacheDir)
                  spillFile = file
                  val out = FileOutputStream(file)
                  fileOut = out
                  out.write(activeMem.rawBuffer(), 0, activeMem.size())
                  out.write(buffer, 0, count)
                  // Drop reference to the 8 MiB RAM buffer immediately after spilling to disk.
                  mem = null
                } else {
                  activeMem.write(buffer, 0, count)
                }
              }
            }
          } finally {
            fileOut?.close()
          }
          val spilled = spillFile
          if (spilled != null) {
            return NetworkPayload.TempFile(spilled)
          }
          val bytes = mem!!.toExactByteArray()
          return NetworkPayload.InMemory(
            bytes = bytes,
            contentType = contentType,
            expiresAtEpochMs = expiresAtEpochMs,
            etag = etag,
            lastModified = lastModified,
            noStore = noStore,
          )
        }

        // Unknown Content-Length: use SegmentedByteAccumulator to avoid geometric doubling copies.
        var accumulator: SegmentedByteAccumulator? = SegmentedByteAccumulator()
        var fileOut: FileOutputStream? = null
        try {
          while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            val currentFileOut = fileOut
            if (currentFileOut != null) {
              currentFileOut.write(buffer, 0, count)
            } else {
              val activeAcc = accumulator!!
              if (activeAcc.size + count > IN_MEMORY_URL_MAX_BYTES) {
                val file = File.createTempFile("async-wallpaper-source-", ".image", appContext.cacheDir)
                spillFile = file
                val out = FileOutputStream(file)
                fileOut = out
                activeAcc.writeTo(out)
                out.write(buffer, 0, count)
                activeAcc.release()
                accumulator = null
              } else {
                activeAcc.write(buffer, 0, count)
              }
            }
          }
          val spilled = spillFile
          if (spilled != null) {
            return NetworkPayload.TempFile(spilled)
          }
          val bytes = accumulator!!.toByteArray()
          return NetworkPayload.InMemory(
            bytes = bytes,
            contentType = contentType,
            expiresAtEpochMs = expiresAtEpochMs,
            etag = etag,
            lastModified = lastModified,
            noStore = noStore,
          )
        } finally {
          fileOut?.close()
          accumulator?.release()
        }
      }
    } catch (error: Throwable) {
      spillFile?.delete()
      throw error
    } finally {
      IoBufferPool.release(buffer)
    }
  }

  private fun createHttpsConnection(
    uri: URI,
    revalidation: WallpaperFastCache.UrlRevalidationMetadata? = null,
  ): HttpsURLConnection {
    val connection = try {
      uri.toURL().openConnection()
    } catch (error: IOException) {
      throw sourceUnavailable(error)
    }
    if (connection !is HttpsURLConnection) {
      throw WallpaperSourceException(
        code = ERROR_INVALID_URL,
        message = "Wallpaper network sources must use HTTPS.",
      )
    }
    return connection.apply {
      requestMethod = HTTP_GET
      connectTimeout = limits.connectTimeoutMillis
      readTimeout = limits.readTimeoutMillis
      instanceFollowRedirects = false
      useCaches = false
      doInput = true
      setRequestProperty(HttpTransferPolicy.HEADER_USER_AGENT, HttpTransferPolicy.DEFAULT_USER_AGENT)
      setRequestProperty(HTTP_ACCEPT_HEADER, IMAGE_ACCEPT_HEADER)
      setRequestProperty(
        HttpTransferPolicy.HEADER_ACCEPT_ENCODING,
        HttpTransferPolicy.ACCEPT_ENCODING_IDENTITY,
      )
      if (revalidation != null) {
        if (!revalidation.etag.isNullOrBlank()) {
          setRequestProperty(HttpTransferPolicy.HEADER_IF_NONE_MATCH, revalidation.etag)
        }
        if (!revalidation.lastModified.isNullOrBlank()) {
          setRequestProperty(HttpTransferPolicy.HEADER_IF_MODIFIED_SINCE, revalidation.lastModified)
        }
      }
    }
  }

  private fun parseHttpsUri(value: String): URI {
    return try {
      HttpsSourceUrlParser.parse(value, allowUserInfo = false)
    } catch (error: Exception) {
      throw WallpaperSourceException(
        code = ERROR_INVALID_URL,
        message = "The wallpaper URL is invalid.",
        cause = error,
      )
    }
  }

  private fun requiredValue(value: String?, name: String): String {
    return value?.takeIf { it.isNotBlank() }
      ?: throw invalidSource("A wallpaper $name is required.")
  }

  private fun invalidSource(message: String): WallpaperSourceException {
    return WallpaperSourceException(ERROR_INVALID_SOURCE, message)
  }

  private fun encodedImageTooLarge(): WallpaperSourceException {
    return WallpaperSourceException(
      code = ERROR_IMAGE_TOO_LARGE,
      message = "The encoded image exceeds the configured size limit.",
    )
  }

  private fun sourceUnavailable(cause: Throwable): WallpaperSourceException {
    return WallpaperSourceException(
      code = ERROR_SOURCE_UNAVAILABLE,
      message = "The wallpaper source could not be read.",
      cause = cause,
    )
  }

  private sealed interface NetworkPayload {
    class InMemory(
      val bytes: ByteArray,
      val contentType: String?,
      val expiresAtEpochMs: Long,
      val etag: String?,
      val lastModified: String?,
      val noStore: Boolean,
      val precomputedFingerprint: String? = null,
      val revalidatedFromCache: Boolean = false,
    ) : NetworkPayload

    class TempFile(val file: File) : NetworkPayload
  }

  private fun bounded(input: InputStream) = SourceByteLimitInputStream(
    input,
    limits.maxEncodedBytes,
  ) {
    WallpaperSourceException(
      code = ERROR_IMAGE_TOO_LARGE,
      message = "The encoded image exceeds the configured size limit.",
    )
  }

  companion object {
    const val ERROR_INVALID_SOURCE = "invalid-source"
    const val ERROR_INVALID_URL = "invalid-url"
    const val ERROR_INVALID_CONTENT_TYPE = "invalid-content-type"
    const val ERROR_HTTP_STATUS = "http-status"
    const val ERROR_IMAGE_TOO_LARGE = "image-too-large"
    const val ERROR_INVALID_IMAGE = "invalid-image"
    const val ERROR_SOURCE_UNAVAILABLE = "source-unavailable"

    const val DEFAULT_CONNECT_TIMEOUT_MILLIS = 15_000
    const val DEFAULT_READ_TIMEOUT_MILLIS = 20_000
    const val DEFAULT_MAX_ENCODED_BYTES = 32L * 1024L * 1024L
    const val DEFAULT_MAX_DECODED_PIXELS = 16L * 1024L * 1024L
    const val DEFAULT_MAX_REDIRECTS = 3

    /** Returns a power-of-two sample size that keeps the expected decoded pixel count bounded. */
    fun calculateInSampleSize(width: Int, height: Int, maxPixels: Long): Int {
      require(width > 0 && height > 0) { "Image dimensions must be positive." }
      require(maxPixels > 0) { "maxPixels must be positive." }

      var sampleSize = 1
      while (sampledPixelCount(width, height, sampleSize) > maxPixels) {
        if (sampleSize > Int.MAX_VALUE / 2) {
          return Int.MAX_VALUE
        }
        sampleSize *= 2
      }
      return sampleSize
    }

    private fun sampledPixelCount(width: Int, height: Int, sampleSize: Int): Long {
      val sampledWidth = (width.toLong() + sampleSize - 1L) / sampleSize
      val sampledHeight = (height.toLong() + sampleSize - 1L) / sampleSize
      return sampledWidth * sampledHeight
    }

    private fun pixelCount(width: Int, height: Int): Long {
      return width.toLong() * height.toLong()
    }

    private fun isImageContentType(value: String?): Boolean {
      val mimeType = value
        ?.substringBefore(';')
        ?.trim()
        ?.lowercase(Locale.ROOT)
      return mimeType?.startsWith("image/") == true
    }

    private const val CONTENT_SCHEME = "content"
    private const val HTTP_GET = "GET"
    private const val HTTP_ACCEPT_HEADER = "Accept"
    private const val IMAGE_ACCEPT_HEADER = "image/*"
    private const val HTTP_LOCATION_HEADER = "Location"
    private const val HTTP_CACHE_CONTROL_HEADER = "Cache-Control"
    private const val HTTP_EXPIRES_HEADER = "Expires"
    private const val HTTP_AGE_HEADER = "Age"
    private const val HTTP_OK = 200
    private const val HTTP_NOT_MODIFIED = 304
    private const val HTTP_SUCCESS_START = 200
    private const val HTTP_SUCCESS_END = 299
    private const val IN_MEMORY_URL_MAX_BYTES = 8 * 1024 * 1024
    private const val MAX_DECODER_DIMENSION = 8_192
  }
}
