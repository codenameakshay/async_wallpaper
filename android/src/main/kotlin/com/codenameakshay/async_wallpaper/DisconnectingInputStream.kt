package com.codenameakshay.async_wallpaper

import java.io.EOFException
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.ConnectException
import java.net.HttpURLConnection
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.util.Collections
import java.util.IdentityHashMap
import java.util.Locale
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ThreadLocalRandom
import javax.net.ssl.SSLException

/**
 * Closes the response stream and disconnects its HTTP connection only when the stream was not
 * consumed to EOF, allowing Android's HTTP/1.1 connection pool to reuse keep-alive sockets after
 * clean reads while still tearing down aborted or oversized transfers immediately.
 *
 * Shared by [BoundedSourceOpener] and [WallpaperSourceLoader], whose HTTPS-fetch paths otherwise
 * diverge in header handling, content-type validation, and error codes.
 */
internal class DisconnectingInputStream(
  input: InputStream,
  private val connection: HttpURLConnection,
) : FilterInputStream(input) {
  private var eofReached = false

  override fun read(): Int {
    val value = super.read()
    if (value < 0) {
      eofReached = true
    }
    return value
  }

  override fun read(b: ByteArray, off: Int, len: Int): Int {
    val count = super.read(b, off, len)
    if (count < 0) {
      eofReached = true
    }
    return count
  }

  override fun close() {
    if (!eofReached) {
      // Abort the connection BEFORE closing the underlying stream so Android's OkHttp-backed
      // FixedLengthSource.close() does not spend up to 100 ms draining a rejected/aborted body.
      try {
        connection.disconnect()
      } finally {
        try {
          super.close()
        } catch (_: IOException) {
          // Socket was already aborted above; ignore close error on aborted stream.
        }
      }
      return
    }
    super.close()
  }
}

/**
 * Drains a small response body (such as a 3xx redirect or small 4xx/5xx error) up to [maxDrainBytes]
 * and closes the stream so the underlying TLS socket stays eligible for HTTP keep-alive reuse.
 * Falls back to [HttpURLConnection.disconnect] if the body is larger than [maxDrainBytes] or reading fails.
 */
internal fun drainAndCloseForKeepAlive(
  connection: HttpURLConnection,
  maxDrainBytes: Int = 8 * 1024,
) {
  val stream = try {
    connection.inputStream
  } catch (_: IOException) {
    connection.errorStream
  }
  if (stream == null) {
    connection.disconnect()
    return
  }
  try {
    val buffer = ByteArray(minOf(maxDrainBytes, 4 * 1024))
    var drained = 0
    while (drained < maxDrainBytes) {
      val count = stream.read(buffer, 0, minOf(buffer.size, maxDrainBytes - drained))
      if (count < 0) {
        stream.close()
        return
      }
      drained += count
    }
    // Check if the stream is already at EOF right at maxDrainBytes.
    if (stream.read() < 0) {
      stream.close()
      return
    }
    stream.close()
    connection.disconnect()
  } catch (_: IOException) {
    runCatching { stream.close() }
    connection.disconnect()
  }
}

/** Shared HTTP transfer helpers for [WallpaperSourceLoader] and [BoundedSourceOpener]. */
internal object HttpTransferPolicy {
  const val DEFAULT_USER_AGENT = "AsyncWallpaper/3.9 (Android)"
  const val HEADER_USER_AGENT = "User-Agent"
  const val HEADER_ACCEPT = "Accept"
  const val HEADER_ACCEPT_ENCODING = "Accept-Encoding"
  const val ACCEPT_ENCODING_IDENTITY = "identity"
  const val HEADER_RETRY_AFTER = "Retry-After"
  const val HEADER_ETAG = "ETag"
  const val HEADER_LAST_MODIFIED = "Last-Modified"
  const val HEADER_IF_NONE_MATCH = "If-None-Match"
  const val HEADER_IF_MODIFIED_SINCE = "If-Modified-Since"

  const val MAX_TRANSIENT_RETRIES = 2
  const val MAX_RETRY_AFTER_MS = 2_000L

  private val RETRY_BASE_DELAYS_MS = longArrayOf(150L, 450L)

  /** RFC 9110 redirect status codes (excludes 300, 304 Not Modified, 305). */
  fun isRedirectStatus(status: Int): Boolean {
    return status == 301 || status == 302 || status == 303 || status == 307 || status == 308
  }

  /** Transient HTTP status codes safe to retry for idempotent GET requests. */
  fun isRetryableHttpStatus(status: Int): Boolean {
    return status == 408 || status == 429 || status == 502 || status == 503 || status == 504
  }

  /**
   * Transient socket/connection errors safe to retry for idempotent GET requests.
   *
   * Walks the full [Throwable.cause] chain (cycle-safe, max depth 8) because Android 15 libcore
   * OkHttp can wrap [EOFException] inside a plain [IOException] ("unexpected end of stream").
   * Never retries when [SSLException] or [UnknownHostException] appears anywhere in the chain.
   */
  fun isRetryableNetworkException(error: Throwable): Boolean {
    val visited = Collections.newSetFromMap(IdentityHashMap<Throwable, Boolean>())
    var current: Throwable? = error
    var depth = 0
    var sawRetryable = false
    while (current != null && depth < MAX_CAUSE_DEPTH && visited.add(current)) {
      if (current is SSLException || current is UnknownHostException) {
        return false
      }
      if (
        current is EOFException ||
        current is SocketException ||
        current is SocketTimeoutException ||
        current is ConnectException
      ) {
        sawRetryable = true
      } else if (current is IOException) {
        val msg = current.message?.lowercase(Locale.ROOT)
        if (
          msg != null &&
          (
            msg.contains("unexpected end of stream") ||
              msg.contains("stream was reset") ||
              msg.contains("connection reset")
            )
        ) {
          sawRetryable = true
        }
      }
      current = current.cause
      depth++
    }
    return sawRetryable
  }

  private const val MAX_CAUSE_DEPTH = 8

  fun parseRetryAfterMillis(headerValue: String?): Long? {
    val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    val seconds = trimmed.toLongOrNull()
    if (seconds != null) {
      return (seconds.coerceAtLeast(0L) * 1_000L).coerceAtMost(MAX_RETRY_AFTER_MS)
    }
    return null
  }

  fun computeBackoffMillis(retryIndex: Int, retryAfterHeader: String? = null): Long {
    val retryAfter = parseRetryAfterMillis(retryAfterHeader)
    if (retryAfter != null && retryAfter > 0L) {
      return retryAfter
    }
    val base = RETRY_BASE_DELAYS_MS[retryIndex.coerceIn(0, RETRY_BASE_DELAYS_MS.lastIndex)]
    val jitter = ThreadLocalRandom.current().nextLong(0L, (base / 3L).coerceAtLeast(1L))
    return (base + jitter).coerceAtMost(MAX_RETRY_AFTER_MS)
  }

  fun sleepBackoff(delayMillis: Long): Boolean {
    if (delayMillis <= 0L) return true
    return try {
      Thread.sleep(delayMillis)
      true
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      false
    }
  }

  /**
   * Resolves a redirect [location] against [baseUri], percent-encoding raw spaces in the header
   * value when servers emit unescaped paths.
   */
  fun resolveRedirectUri(baseUri: URI, location: String): URI {
    val trimmed = location.trim()
    return try {
      baseUri.resolve(trimmed)
    } catch (firstError: IllegalArgumentException) {
      val sanitized = sanitizeRedirectLocation(trimmed)
      if (sanitized == trimmed) {
        throw firstError
      }
      baseUri.resolve(sanitized)
    }
  }

  private fun sanitizeRedirectLocation(location: String): String {
    var needsEncode = false
    for (i in 0 until location.length) {
      val ch = location[i]
      if (ch == ' ' || ch == '[' || ch == ']' || ch == '|' || ch == '\\' || ch == '^' || ch == '`') {
        needsEncode = true
        break
      }
    }
    if (!needsEncode) return location
    val sb = StringBuilder(location.length + 16)
    val queryStart = location.indexOf('?')
    val authorityEnd = if (location.contains("://")) {
      val afterScheme = location.indexOf("://") + 3
      location.indexOfAny(charArrayOf('/', '?', '#'), afterScheme).let { if (it < 0) location.length else it }
    } else {
      -1
    }
    for (i in 0 until location.length) {
      val ch = location[i]
      // Preserve IPv6 brackets inside the authority section.
      val inAuthority = authorityEnd > 0 && i < authorityEnd
      when {
        ch == ' ' -> sb.append("%20")
        !inAuthority && ch == '[' -> sb.append("%5B")
        !inAuthority && ch == ']' -> sb.append("%5D")
        ch == '|' -> sb.append("%7C")
        ch == '\\' -> sb.append("%5C")
        ch == '^' -> sb.append("%5E")
        ch == '`' -> sb.append("%60")
        queryStart >= 0 && ch == '{' -> sb.append("%7B")
        queryStart >= 0 && ch == '}' -> sb.append("%7D")
        else -> sb.append(ch)
      }
    }
    return sb.toString()
  }
}

/**
 * Small bounded pool of 128 KiB I/O copy buffers to avoid repeated large allocations and GC churn
 * during downloads, snapshot materialization, and stream copies.
 */
internal object IoBufferPool {
  const val BUFFER_SIZE = 128 * 1024
  private const val MAX_POOLED = 4
  private val pool = ArrayBlockingQueue<ByteArray>(MAX_POOLED)

  fun acquire(): ByteArray = pool.poll() ?: ByteArray(BUFFER_SIZE)

  fun release(buffer: ByteArray) {
    if (buffer.size == BUFFER_SIZE) {
      pool.offer(buffer)
    }
  }

  fun clear() {
    pool.clear()
  }
}

/**
 * Chunked byte accumulator that avoids [java.io.ByteArrayOutputStream]'s geometric doubling copies
 * when `Content-Length` is unknown, doing a single exact allocation + copy on [toByteArray].
 */
internal class SegmentedByteAccumulator(
  private val chunkSize: Int = IoBufferPool.BUFFER_SIZE,
) {
  private val chunks = ArrayList<ByteArray>(8)
  private var currentChunk: ByteArray? = null
  private var currentOffset = 0
  private var totalBytes = 0

  val size: Int
    get() = totalBytes

  fun write(data: ByteArray, offset: Int, length: Int) {
    var srcPos = offset
    var remaining = length
    while (remaining > 0) {
      var chunk = currentChunk
      if (chunk == null || currentOffset == chunk.size) {
        chunk = if (chunkSize == IoBufferPool.BUFFER_SIZE) IoBufferPool.acquire() else ByteArray(chunkSize)
        chunks.add(chunk)
        currentChunk = chunk
        currentOffset = 0
      }
      val toCopy = minOf(remaining, chunk.size - currentOffset)
      System.arraycopy(data, srcPos, chunk, currentOffset, toCopy)
      currentOffset += toCopy
      srcPos += toCopy
      remaining -= toCopy
      totalBytes += toCopy
    }
  }

  fun writeTo(output: OutputStream) {
    val chunkCount = chunks.size
    for (i in 0 until chunkCount) {
      val chunk = chunks[i]
      val len = if (i == chunkCount - 1) currentOffset else chunk.size
      if (len > 0) {
        output.write(chunk, 0, len)
      }
    }
  }

  fun toByteArray(): ByteArray {
    if (totalBytes == 0) return ByteArray(0)
    val result = ByteArray(totalBytes)
    var destPos = 0
    val chunkCount = chunks.size
    for (i in 0 until chunkCount) {
      val chunk = chunks[i]
      val len = if (i == chunkCount - 1) currentOffset else chunk.size
      if (len > 0) {
        System.arraycopy(chunk, 0, result, destPos, len)
        destPos += len
      }
    }
    return result
  }

  fun release() {
    for (i in 0 until chunks.size) {
      IoBufferPool.release(chunks[i])
    }
    chunks.clear()
    currentChunk = null
    currentOffset = 0
    totalBytes = 0
  }
}
