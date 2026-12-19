package com.codenameakshay.async_wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.ByteBuffer
import java.util.Locale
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
 * On API 28+, uses [ImageDecoder] directly against files, byte buffers, bounded content URIs, and
 * cached/in-memory HTTPS responses to perform single-pass EXIF normalization, scaling, and cropping
 * without copying sources to temporary files. On API 24-27, falls back to direct [BitmapFactory]
 * decoding with EXIF-aware subsampling.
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
   * PNG encoding and cache prepared streams by content digest instead of by bare URL.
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
        val uri = parseHttpsUri(urlValue)
        val cacheKey = uri.toString()
        WallpaperFastCache.getUrl(appContext, cacheKey)?.let { cached ->
          if (cached.bytes.size.toLong() <= limits.maxEncodedBytes &&
            (cached.contentType == null || isImageContentType(cached.contentType))
          ) {
            val decoded = decodeWithImageDecoder(
              ImageDecoder.createSource(ByteBuffer.wrap(cached.bytes)),
              targetWidth,
              targetHeight,
              scaleMode,
            )
            return decoded.copy(
              contentFingerprint = WallpaperFastCache.bytesFingerprint(cached.bytes),
            )
          }
        }
        when (val payload = fetchNetworkPayload(uri)) {
          is NetworkPayload.InMemory -> {
            val decoded = decodeWithImageDecoder(
              ImageDecoder.createSource(ByteBuffer.wrap(payload.bytes)),
              targetWidth,
              targetHeight,
              scaleMode,
            )
            // Cache ONLY after decode succeeds AND only when the server declared explicit freshness.
            if (payload.expiresAtEpochMs > 0L) {
              WallpaperFastCache.putUrl(
                context = appContext,
                url = cacheKey,
                bytes = payload.bytes,
                contentType = payload.contentType,
                expiresAtEpochMs = payload.expiresAtEpochMs,
              )
            }
            decoded.copy(
              contentFingerprint = WallpaperFastCache.bytesFingerprint(payload.bytes),
            )
          }
          is NetworkPayload.TempFile -> try {
            decodeWithImageDecoder(
              ImageDecoder.createSource(payload.file),
              targetWidth,
              targetHeight,
              scaleMode,
            )
          } finally {
            payload.file.delete()
          }
        }
      }
      WallpaperSourceKindData.CONTENT_URI -> {
        val value = requiredValue(source.contentUri, "content URI")
        val uri = validateContentUri(value)
        val knownLength = queryContentUriLength(uri)
        if (knownLength > limits.maxEncodedBytes) {
          throw encodedImageTooLarge()
        }
        if (knownLength in 1L..limits.maxEncodedBytes) {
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
            // Fall through to bounded snapshot when the provider rejects direct ImageDecoder reads.
          }
        }
        val snapshotFile = materializeSnapshot(contentUriInputSource(uri))
        try {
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
        val uri = parseHttpsUri(urlValue)
        val cacheKey = uri.toString()
        WallpaperFastCache.getUrl(appContext, cacheKey)?.let { cached ->
          if (cached.bytes.size.toLong() <= limits.maxEncodedBytes &&
            (cached.contentType == null || isImageContentType(cached.contentType))
          ) {
            val decoded = decodeBytesLegacy(cached.bytes, targetWidth, targetHeight, scaleMode)
            return decoded.copy(
              contentFingerprint = WallpaperFastCache.bytesFingerprint(cached.bytes),
            )
          }
        }
        when (val payload = fetchNetworkPayload(uri)) {
          is NetworkPayload.InMemory -> {
            val decoded = decodeBytesLegacy(payload.bytes, targetWidth, targetHeight, scaleMode)
            if (payload.expiresAtEpochMs > 0L) {
              WallpaperFastCache.putUrl(
                context = appContext,
                url = cacheKey,
                bytes = payload.bytes,
                contentType = payload.contentType,
                expiresAtEpochMs = payload.expiresAtEpochMs,
              )
            }
            decoded.copy(
              contentFingerprint = WallpaperFastCache.bytesFingerprint(payload.bytes),
            )
          }
          is NetworkPayload.TempFile -> try {
            decodeFileLegacy(payload.file, targetWidth, targetHeight, scaleMode)
          } finally {
            payload.file.delete()
          }
        }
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
    try {
      FileInputStream(file).use { fis ->
        BitmapFactory.decodeFileDescriptor(fis.fd, null, boundsOptions)
      }
    } catch (error: IOException) {
      throw sourceUnavailable(error)
    } catch (error: SecurityException) {
      throw sourceUnavailable(error)
    }
    validateBoundsOptions(boundsOptions)

    val exifOrientation = try {
      ExifInterface(file.absolutePath).getAttributeInt(
        ExifInterface.TAG_ORIENTATION,
        ExifInterface.ORIENTATION_NORMAL,
      )
    } catch (_: IOException) {
      ExifInterface.ORIENTATION_NORMAL
    } catch (_: SecurityException) {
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
    val decoded = try {
      FileInputStream(file).use { fis ->
        BitmapFactory.decodeFileDescriptor(fis.fd, null, decodeOptions)
      }
    } catch (error: IOException) {
      throw sourceUnavailable(error)
    } catch (error: SecurityException) {
      throw sourceUnavailable(error)
    } ?: throw WallpaperSourceException(
      code = ERROR_INVALID_IMAGE,
      message = "The source could not be decoded as an image.",
    )
    return LoadedImage(
      bitmap = finalizeLegacyBitmap(decoded, exifOrientation),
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

    val exifOrientation = try {
      ByteArrayInputStream(bytes).use { input ->
        ExifInterface(input).getAttributeInt(
          ExifInterface.TAG_ORIENTATION,
          ExifInterface.ORIENTATION_NORMAL,
        )
      }
    } catch (_: IOException) {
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
      bitmap = finalizeLegacyBitmap(decoded, exifOrientation),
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

  private fun finalizeLegacyBitmap(decoded: Bitmap, exifOrientation: Int): Bitmap {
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

  private fun validateContentUri(value: String): Uri {
    val uri = value.toUri()
    if (!uri.scheme.equals(CONTENT_SCHEME, ignoreCase = true) || uri.authority.isNullOrBlank()) {
      throw invalidSource("Wallpaper content sources must use a content URI.")
    }
    val contentType = try {
      appContext.contentResolver.getType(uri)
    } catch (error: SecurityException) {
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

  private fun queryContentUriLength(uri: Uri): Long {
    return try {
      appContext.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
        afd.length
      } ?: -1L
    } catch (_: IOException) {
      -1L
    } catch (error: SecurityException) {
      throw sourceUnavailable(error)
    }
  }

  private fun contentUriInputSource(uri: Uri): () -> InputStream = {
    val stream = try {
      appContext.contentResolver.openInputStream(uri)
    } catch (error: SecurityException) {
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

  private fun fetchNetworkPayload(initialUri: URI): NetworkPayload {
    var currentUri = initialUri
    var redirectCount = 0
    while (true) {
      val connection = createHttpsConnection(currentUri)
      try {
        val status = connection.responseCode
        if (status in HTTP_REDIRECT_START..HTTP_REDIRECT_END) {
          if (redirectCount >= limits.maxRedirects) {
            connection.disconnect()
            throw WallpaperSourceException(
              code = ERROR_HTTP_STATUS,
              message = "The image URL redirected too many times.",
            )
          }
          val location = connection.getHeaderField(HTTP_LOCATION_HEADER)
            ?: run {
              connection.disconnect()
              throw WallpaperSourceException(
                code = ERROR_HTTP_STATUS,
                message = "The image URL redirected without a location.",
              )
            }
          drainAndCloseForKeepAlive(connection)
          val redirectUri = try {
            currentUri.resolve(location)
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

        if (status !in HTTP_SUCCESS_START..HTTP_SUCCESS_END) {
          connection.disconnect()
          throw WallpaperSourceException(
            code = ERROR_HTTP_STATUS,
            message = "The image server returned HTTP $status.",
          )
        }
        val contentType = connection.contentType
        if (!isImageContentType(contentType)) {
          connection.disconnect()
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
        return readNetworkStream(stream, contentLength, contentType, expiresAtEpochMs)
      } catch (error: WallpaperSourceException) {
        throw error
      } catch (error: IOException) {
        connection.disconnect()
        throw sourceUnavailable(error)
      } catch (error: SecurityException) {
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
  ): NetworkPayload {
    var spillFile: File? = null
    try {
      input.use { stream ->
        val buffer = ByteArray(STREAM_BUFFER_SIZE)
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

        val initialCapacity = if (contentLength in 1L..IN_MEMORY_URL_MAX_BYTES) {
          contentLength.toInt()
        } else {
          64 * 1024
        }
        val mem = DirectByteArrayOutputStream(initialCapacity)
        var fileOut: FileOutputStream? = null
        try {
          while (true) {
            val count = stream.read(buffer)
            if (count < 0) break
            if (count == 0) continue
            val currentFileOut = fileOut
            if (currentFileOut != null) {
              currentFileOut.write(buffer, 0, count)
            } else if (mem.size() + count > IN_MEMORY_URL_MAX_BYTES) {
              val file = File.createTempFile("async-wallpaper-source-", ".image", appContext.cacheDir)
              spillFile = file
              val out = FileOutputStream(file)
              fileOut = out
              out.write(mem.rawBuffer(), 0, mem.size())
              out.write(buffer, 0, count)
            } else {
              mem.write(buffer, 0, count)
            }
          }
        } finally {
          fileOut?.close()
        }

        val spilled = spillFile
        if (spilled != null) {
          return NetworkPayload.TempFile(spilled)
        }
        val bytes = mem.toExactByteArray()
        return NetworkPayload.InMemory(
          bytes = bytes,
          contentType = contentType,
          expiresAtEpochMs = expiresAtEpochMs,
        )
      }
    } catch (error: Throwable) {
      spillFile?.delete()
      throw error
    }
  }

  private fun createHttpsConnection(uri: URI): HttpsURLConnection {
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
      setRequestProperty(HTTP_ACCEPT_HEADER, IMAGE_ACCEPT_HEADER)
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
    private const val HTTP_SUCCESS_START = 200
    private const val HTTP_SUCCESS_END = 299
    private const val HTTP_REDIRECT_START = 300
    private const val HTTP_REDIRECT_END = 399
    private const val STREAM_BUFFER_SIZE = 128 * 1024
    private const val IN_MEMORY_URL_MAX_BYTES = 8 * 1024 * 1024
    private const val MAX_DECODER_DIMENSION = 8_192
  }
}
