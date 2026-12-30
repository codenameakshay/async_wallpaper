package com.codenameakshay.async_wallpaper

import android.content.Context
import androidx.core.net.toUri
import java.io.ByteArrayInputStream
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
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
  private val acceptHeader: String? = null,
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

    var currentUri = initialUri
    var redirects = 0
    var retries = 0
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
      connection.setRequestProperty(HttpTransferPolicy.HEADER_USER_AGENT, HttpTransferPolicy.DEFAULT_USER_AGENT)
      connection.setRequestProperty(
        HttpTransferPolicy.HEADER_ACCEPT_ENCODING,
        HttpTransferPolicy.ACCEPT_ENCODING_IDENTITY,
      )
      if (!acceptHeader.isNullOrBlank()) {
        connection.setRequestProperty(HttpTransferPolicy.HEADER_ACCEPT, acceptHeader)
      }
      try {
        val status = connection.responseCode
        if (HttpTransferPolicy.isRedirectStatus(status)) {
          if (redirects >= maxRedirects) {
            drainAndCloseForKeepAlive(connection)
            throw BoundedSourceException(ERROR_HTTP_STATUS, "The source URL redirected too many times.")
          }
          val location = connection.getHeaderField(HTTP_LOCATION_HEADER)
          if (location == null) {
            drainAndCloseForKeepAlive(connection)
            throw BoundedSourceException(ERROR_HTTP_STATUS, "The source URL redirected without a location.")
          }
          val redirectedUri = try {
            parseHttpsUri(HttpTransferPolicy.resolveRedirectUri(currentUri, location).toString())
          } catch (error: IllegalArgumentException) {
            drainAndCloseForKeepAlive(connection)
            throw BoundedSourceException(ERROR_INVALID_URL, "The source URL redirected to an invalid URL.", error)
          } catch (error: BoundedSourceException) {
            drainAndCloseForKeepAlive(connection)
            throw error
          }
          drainAndCloseForKeepAlive(connection)
          currentUri = redirectedUri
          redirects += 1
          continue
        }
        if (HttpTransferPolicy.isRetryableHttpStatus(status) && retries < HttpTransferPolicy.MAX_TRANSIENT_RETRIES) {
          val retryAfter = connection.getHeaderField(HttpTransferPolicy.HEADER_RETRY_AFTER)
          drainAndCloseForKeepAlive(connection)
          val delayMs = HttpTransferPolicy.computeBackoffMillis(retries, retryAfter)
          retries += 1
          if (HttpTransferPolicy.sleepBackoff(delayMs)) {
            continue
          }
          throw BoundedSourceException(ERROR_HTTP_STATUS, "The source server returned HTTP $status.")
        }
        if (status !in HTTP_SUCCESS_START..HTTP_SUCCESS_END) {
          drainAndCloseForKeepAlive(connection)
          throw BoundedSourceException(ERROR_HTTP_STATUS, "The source server returned HTTP $status.")
        }
        val contentLength = connection.contentLengthLong
        if (contentLength > maxBytes) {
          connection.disconnect()
          throw tooLarge()
        }
        val contentType = connection.contentType
        val cacheControl = connection.getHeaderField(HTTP_CACHE_CONTROL_HEADER)
        val expiresHeader = connection.getHeaderField(HTTP_EXPIRES_HEADER)
        val ageHeader = connection.getHeaderField(HTTP_AGE_HEADER)
        val etag = connection.getHeaderField(HttpTransferPolicy.HEADER_ETAG)
        val lastModified = connection.getHeaderField(HttpTransferPolicy.HEADER_LAST_MODIFIED)
        val rawStream: InputStream = bounded(
          DisconnectingInputStream(connection.inputStream, connection),
        )
        return OpenedSource(
          input = rawStream,
          contentType = contentType,
          contentLength = contentLength,
          statusCode = status,
          redirectCount = redirects,
          cacheControl = cacheControl,
          expiresHeader = expiresHeader,
          ageHeader = ageHeader,
          etag = etag,
          lastModified = lastModified,
        )
      } catch (error: BoundedSourceException) {
        throw error
      } catch (error: IOException) {
        connection.disconnect()
        if (HttpTransferPolicy.isRetryableNetworkException(error) && retries < HttpTransferPolicy.MAX_TRANSIENT_RETRIES) {
          val delayMs = HttpTransferPolicy.computeBackoffMillis(retries)
          retries += 1
          if (HttpTransferPolicy.sleepBackoff(delayMs)) {
            continue
          }
        }
        throw BoundedSourceException(
          ERROR_SOURCE_UNAVAILABLE,
          "Unable to open the HTTPS source.",
          error,
        )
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
    val buffer = IoBufferPool.acquire()
    try {
      if (contentLengthHint in 1L..limit && contentLengthHint <= Int.MAX_VALUE) {
        val output = DirectByteArrayOutputStream(contentLengthHint.toInt())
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
          if (count > 0) {
            output.write(buffer, 0, count)
          }
        }
      }
      val accumulator = SegmentedByteAccumulator()
      try {
        var total = 0L
        while (true) {
          val count = read(buffer)
          if (count < 0) {
            return accumulator.toByteArray()
          }
          total += count.toLong()
          if (total > limit) {
            throw tooLarge()
          }
          if (count > 0) {
            accumulator.write(buffer, 0, count)
          }
        }
      } finally {
        accumulator.release()
      }
    } finally {
      IoBufferPool.release(buffer)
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
    private const val HTTP_EXPIRES_HEADER = "Expires"
    private const val HTTP_AGE_HEADER = "Age"
    private const val HTTP_SUCCESS_START = 200
    private const val HTTP_SUCCESS_END = 299
  }

  internal class OpenedSource(
    val input: InputStream,
    val contentType: String? = null,
    val contentLength: Long = -1L,
    val statusCode: Int = 200,
    val redirectCount: Int = 0,
    val cacheControl: String? = null,
    val expiresHeader: String? = null,
    val ageHeader: String? = null,
    val etag: String? = null,
    val lastModified: String? = null,
  ) : Closeable {
    val httpContentType: String?
      get() = contentType

    override fun close() = input.close()
  }
}
