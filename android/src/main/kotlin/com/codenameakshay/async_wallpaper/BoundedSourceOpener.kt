package com.codenameakshay.async_wallpaper

import android.content.Context
import androidx.core.net.toUri
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.util.Locale
import javax.net.ssl.HttpsURLConnection

/** Stable failures for non-image sources used by video and OpenGL preparation. */
class BoundedSourceException(
  val code: String,
  message: String,
  cause: Throwable? = null,
) : IOException(message, cause)

/**
 * Opens a Pigeon source with a fixed byte limit without routing video or textures through the
 * bitmap image decoder. URL sources are HTTPS-only, redirect only to HTTPS, and are disconnected
 * when their returned stream is closed.
 */
class BoundedSourceOpener(
  context: Context,
  private val maxBytes: Long,
  private val connectTimeoutMillis: Int = DEFAULT_CONNECT_TIMEOUT_MILLIS,
  private val readTimeoutMillis: Int = DEFAULT_READ_TIMEOUT_MILLIS,
  private val maxRedirects: Int = DEFAULT_MAX_REDIRECTS,
) {
  private val appContext = context.applicationContext

  init {
    require(maxBytes > 0L) { "maxBytes must be positive." }
  }

  /** The caller owns and must close the returned stream. */
  fun open(source: WallpaperSourceData): InputStream {
    return openWithMetadata(source).input
  }

  /** Opens a source and exposes the response MIME type and length when the source provides them. */
  internal fun openWithMetadata(source: WallpaperSourceData): OpenedSource {
    return when (source.kind ?: throw invalidSource("A source kind is required.")) {
      WallpaperSourceKindData.URL -> openHttps(requiredText(source.url, "URL"))
      WallpaperSourceKindData.FILE_PATH -> {
        val file = validateFile(requiredText(source.filePath, "file path"))
        OpenedSource(
          input = bounded(FileInputStream(file)),
          contentType = null,
          contentLength = file.length(),
        )
      }
      WallpaperSourceKindData.CONTENT_URI -> OpenedSource(
        input = openContentUri(requiredText(source.contentUri, "content URI")),
        contentType = null,
        contentLength = -1L,
      )
      WallpaperSourceKindData.BYTES -> {
        val bytes = validateBytes(source.bytes ?: throw invalidSource("Source bytes are required."))
        OpenedSource(
          input = bounded(ByteArrayInputStream(bytes)),
          contentType = null,
          contentLength = bytes.size.toLong(),
        )
      }
    }
  }

  /** Reads a bounded source into private memory for OpenGL's URL-only materialization step. */
  fun readBytes(source: WallpaperSourceData): ByteArray {
    if (source.kind == WallpaperSourceKindData.BYTES) {
      val bytes = validateBytes(source.bytes ?: throw invalidSource("Source bytes are required."))
      return bytes.copyOf()
    }
    openWithMetadata(source).use { opened ->
      return opened.input.readFullyBounded(maxBytes, opened.contentLength)
    }
  }

  private fun validateFile(path: String): File {
    val file = File(path)
    if (!file.isFile || !file.canRead()) {
      throw BoundedSourceException(ERROR_SOURCE_UNAVAILABLE, "The source file is not readable.")
    }
    if (file.length() > maxBytes) {
      throw tooLarge()
    }
    return file
  }

  private fun openContentUri(value: String): InputStream {
    val uri = value.toUri()
    if (!uri.scheme.equals(CONTENT_SCHEME, ignoreCase = true) || uri.authority.isNullOrBlank()) {
      throw invalidSource("Sources of this kind must use a content URI.")
    }
    val stream = try {
      appContext.contentResolver.openInputStream(uri)
    } catch (error: SecurityException) {
      throw BoundedSourceException(
        ERROR_SOURCE_UNAVAILABLE,
        "Permission to read the content URI was denied.",
        error,
      )
    } ?: throw BoundedSourceException(
      ERROR_SOURCE_UNAVAILABLE,
      "The content URI could not be opened.",
    )
    return bounded(stream)
  }

  private fun validateBytes(bytes: ByteArray): ByteArray {
    if (bytes.isEmpty()) {
      throw invalidSource("Source bytes must not be empty.")
    }
    if (bytes.size.toLong() > maxBytes) {
      throw tooLarge()
    }
    return bytes
  }

  private fun openHttps(value: String): OpenedSource {
    val initialUri = parseHttpsUri(value)
    val cacheKey = initialUri.toString()
    WallpaperFastCache.getUrl(appContext, cacheKey)?.let { cached ->
      if (cached.bytes.size.toLong() > maxBytes) {
        throw tooLarge()
      }
      return OpenedSource(
        input = bounded(ByteArrayInputStream(cached.bytes)),
        contentType = cached.contentType,
        contentLength = cached.bytes.size.toLong(),
      )
    }

    var currentUri = initialUri
    var redirects = 0
    while (true) {
      val connection = try {
        currentUri.toURL().openConnection() as? HttpsURLConnection
      } catch (error: IOException) {
        throw BoundedSourceException(ERROR_INVALID_URL, "The source URL is invalid.", error)
      } ?: throw BoundedSourceException(ERROR_INVALID_URL, "The source URL must use HTTPS.")
      connection.instanceFollowRedirects = false
      connection.connectTimeout = connectTimeoutMillis
      connection.readTimeout = readTimeoutMillis
      connection.requestMethod = HTTP_GET
      connection.doInput = true
      try {
        val status = connection.responseCode
        if (status in HTTP_REDIRECT_START..HTTP_REDIRECT_END) {
          if (redirects >= maxRedirects) {
            throw BoundedSourceException(ERROR_HTTP_STATUS, "The source URL redirected too many times.")
          }
          val location = connection.getHeaderField(HTTP_LOCATION_HEADER)
            ?: throw BoundedSourceException(ERROR_HTTP_STATUS, "The source URL redirected without a location.")
          val redirectedUri = try {
            parseHttpsUri(currentUri.resolve(location).toString())
          } catch (error: IllegalArgumentException) {
            throw BoundedSourceException(ERROR_INVALID_URL, "The source URL redirected to an invalid URL.", error)
          }
          drainAndCloseForKeepAlive(connection)
          currentUri = redirectedUri
          redirects += 1
          continue
        }
        if (status !in HTTP_SUCCESS_START..HTTP_SUCCESS_END) {
          throw BoundedSourceException(ERROR_HTTP_STATUS, "The source server returned HTTP $status.")
        }
        val contentLength = connection.contentLengthLong
        if (contentLength > maxBytes) {
          throw tooLarge()
        }
        val contentType = connection.contentType
        val cacheControl = connection.getHeaderField(HTTP_CACHE_CONTROL_HEADER)
        val rawStream: InputStream = bounded(
          DisconnectingInputStream(connection.inputStream, connection),
        )
        val shouldCache = status == HTTP_OK &&
          isImageMimeType(contentType) &&
          !WallpaperFastCache.isNoStore(cacheControl) &&
          contentLength <= MAX_CACHEABLE_URL_BYTES
        val finalStream = if (shouldCache) {
          UrlCachingInputStream(
            input = rawStream,
            context = appContext,
            cacheKey = cacheKey,
            contentType = contentType,
            cacheControl = cacheControl,
            contentLengthHint = contentLength,
            maxCacheBytes = MAX_CACHEABLE_URL_BYTES,
          )
        } else {
          rawStream
        }
        return OpenedSource(
          input = finalStream,
          contentType = contentType,
          contentLength = contentLength,
        )
      } catch (error: IOException) {
        connection.disconnect()
        throw error
      } catch (error: RuntimeException) {
        connection.disconnect()
        throw BoundedSourceException(ERROR_SOURCE_UNAVAILABLE, "Unable to open the HTTPS source.", error)
      }
    }
  }

  private fun parseHttpsUri(value: String): URI {
    return try {
      HttpsSourceUrlParser.parse(value.trim(), allowUserInfo = true)
    } catch (error: Exception) {
      throw BoundedSourceException(ERROR_INVALID_URL, "The source URL is invalid.", error)
    }
  }

  private fun requiredText(value: String?, name: String): String {
    return value?.trim()?.takeIf { it.isNotEmpty() }
      ?: throw invalidSource("A $name is required.")
  }

  private fun invalidSource(message: String): BoundedSourceException {
    return BoundedSourceException(ERROR_INVALID_SOURCE, message)
  }

  private fun tooLarge(): BoundedSourceException {
    return BoundedSourceException(ERROR_SOURCE_TOO_LARGE, "The source exceeds the configured byte limit.")
  }

  private fun bounded(input: InputStream) = SourceByteLimitInputStream(input, maxBytes) {
    BoundedSourceException(ERROR_SOURCE_TOO_LARGE, "The source exceeds the configured byte limit.")
  }

  private fun InputStream.readFullyBounded(limit: Long, contentLengthHint: Long = -1L): ByteArray {
    val initialCapacity = if (contentLengthHint in 1L..limit && contentLengthHint <= Int.MAX_VALUE) {
      contentLengthHint.toInt()
    } else {
      DEFAULT_INITIAL_BUFFER_SIZE
    }
    val output = DirectByteArrayOutputStream(initialCapacity)
    val buffer = ByteArray(BUFFER_SIZE)
    var total = 0L
    while (true) {
      val count = read(buffer)
      if (count < 0) {
        return output.toExactByteArray()
      }
      total += count.toLong()
      if (total > limit) {
        throw tooLarge()
      }
      output.write(buffer, 0, count)
    }
  }

  private fun isImageMimeType(contentType: String?): Boolean {
    val normalized = contentType
      ?.substringBefore(';')
      ?.trim()
      ?.lowercase(Locale.ROOT)
    return normalized?.startsWith("image/") == true
  }

  private class UrlCachingInputStream(
    input: InputStream,
    private val context: Context,
    private val cacheKey: String,
    private val contentType: String?,
    private val cacheControl: String?,
    contentLengthHint: Long,
    private val maxCacheBytes: Int,
  ) : FilterInputStream(input) {
    private var buffer: DirectByteArrayOutputStream? = DirectByteArrayOutputStream(
      if (contentLengthHint in 1L..maxCacheBytes) contentLengthHint.toInt() else DEFAULT_INITIAL_BUFFER_SIZE,
    )
    private var committed = false

    override fun read(): Int {
      val value = super.read()
      val out = buffer
      if (value < 0) {
        commitIfReady()
      } else if (out != null) {
        if (out.size() + 1 > maxCacheBytes) {
          buffer = null
        } else {
          out.write(value)
        }
      }
      return value
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int {
      val count = super.read(b, off, len)
      val out = buffer
      if (count < 0) {
        commitIfReady()
      } else if (count > 0 && out != null) {
        if (out.size() + count > maxCacheBytes) {
          buffer = null
        } else {
          out.write(b, off, count)
        }
      }
      return count
    }

    override fun skip(n: Long): Long {
      buffer = null
      return super.skip(n)
    }

    private fun commitIfReady() {
      if (committed) return
      committed = true
      val out = buffer ?: return
      buffer = null
      if (out.size() > 0) {
        WallpaperFastCache.putUrl(
          context = context,
          url = cacheKey,
          bytes = out.toExactByteArray(),
          contentType = contentType,
          cacheControl = cacheControl,
        )
      }
    }
  }

  companion object {
    const val ERROR_INVALID_SOURCE = "invalid-source"
    const val ERROR_INVALID_URL = "invalid-url"
    const val ERROR_SOURCE_UNAVAILABLE = "source-unavailable"
    const val ERROR_SOURCE_TOO_LARGE = "source-too-large"
    const val ERROR_HTTP_STATUS = "http-status"

    const val DEFAULT_CONNECT_TIMEOUT_MILLIS = 15_000
    const val DEFAULT_READ_TIMEOUT_MILLIS = 20_000
    const val DEFAULT_MAX_REDIRECTS = 3

    private const val CONTENT_SCHEME = "content"
    private const val HTTP_GET = "GET"
    private const val HTTP_LOCATION_HEADER = "Location"
    private const val HTTP_CACHE_CONTROL_HEADER = "Cache-Control"
    private const val HTTP_OK = 200
    private const val HTTP_SUCCESS_START = 200
    private const val HTTP_SUCCESS_END = 299
    private const val HTTP_REDIRECT_START = 300
    private const val HTTP_REDIRECT_END = 399
    private const val BUFFER_SIZE = 128 * 1024
    private const val DEFAULT_INITIAL_BUFFER_SIZE = 64 * 1024
    private const val MAX_CACHEABLE_URL_BYTES = 12 * 1024 * 1024
  }

  internal class OpenedSource(
    val input: InputStream,
    val contentType: String? = null,
    val contentLength: Long = -1L,
  ) : Closeable {
    val httpContentType: String?
      get() = contentType

    override fun close() = input.close()
  }
}
