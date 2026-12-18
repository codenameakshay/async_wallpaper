package com.codenameakshay.async_wallpaper

import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection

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
 * Drains a small response body (such as a 3xx redirect) up to [maxDrainBytes] and closes the
 * stream so the underlying TLS socket stays eligible for HTTP keep-alive reuse. Falls back to
 * [HttpURLConnection.disconnect] if the body is larger than [maxDrainBytes] or reading fails.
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
