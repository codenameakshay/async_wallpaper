package com.codenameakshay.async_wallpaper

import java.io.ByteArrayInputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.TimeZone
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** Guards performance-critical invariants introduced by the performance overhaul. */
class PerformanceInvariantsTest {
  @Test
  fun `DisconnectingInputStream keeps socket alive after EOF and disconnects before close on abort`() {
    val events = mutableListOf<String>()
    val eofConn = RecordingHttpUrlConnection(events)
    val eofStream = RecordingInputStream(byteArrayOf(1, 2, 3), events)
    DisconnectingInputStream(eofStream, eofConn).use { input ->
      val buf = ByteArray(16)
      assertEquals(3, input.read(buf))
      assertEquals(-1, input.read(buf))
    }
    assertEquals(listOf("close"), events)

    events.clear()
    val abortConn = RecordingHttpUrlConnection(events)
    val abortStream = RecordingInputStream(byteArrayOf(1, 2, 3, 4), events)
    DisconnectingInputStream(abortStream, abortConn).use { input ->
      assertEquals(1, input.read())
      // Close before EOF: must disconnect BEFORE underlying stream close so OkHttp doesn't drain.
    }
    assertEquals(listOf("disconnect", "close"), events)
  }

  @Test
  fun `DownloadImageFormat isAcceptableHttpContentType rejects explicit non-images early`() {
    assertTrue(DownloadImageFormat.isAcceptableHttpContentType(null))
    assertTrue(DownloadImageFormat.isAcceptableHttpContentType(""))
    assertTrue(DownloadImageFormat.isAcceptableHttpContentType("image/jpeg"))
    assertTrue(DownloadImageFormat.isAcceptableHttpContentType("image/webp; charset=binary"))

    assertFalse(DownloadImageFormat.isAcceptableHttpContentType("application/octet-stream"))
    assertFalse(DownloadImageFormat.isAcceptableHttpContentType("binary/octet-stream"))
    assertFalse(DownloadImageFormat.isAcceptableHttpContentType("text/html; charset=utf-8"))
    assertFalse(DownloadImageFormat.isAcceptableHttpContentType("application/json"))
    assertFalse(DownloadImageFormat.isAcceptableHttpContentType("video/mp4"))
  }

  @Test
  fun `WallpaperFastCache prepared stream cache, HTTP freshness, and full-buffer bytes fingerprinting`() {
    WallpaperFastCache.clearAll()
    val out = DirectByteArrayOutputStream(8)
    val payload = ByteArray(1024) { (it * 31).toByte() }
    out.write(payload)
    assertArrayEquals(payload, out.toExactByteArray())
    assertArrayEquals(payload, out.toInputStream().readBytes())

    WallpaperFastCache.putPreparedStream("bench-key-1", payload)
    assertArrayEquals(payload, WallpaperFastCache.getPreparedStream("bench-key-1"))
    assertNull(WallpaperFastCache.getPreparedStream("bench-key-missing"))

    // URL sources must NOT derive a fingerprint from the bare URL string.
    assertNull(
      WallpaperFastCache.sourceFingerprint(
        WallpaperSourceData(kind = WallpaperSourceKindData.URL, url = "https://picsum.photos/1080/1920"),
      ),
    )

    // Large BYTES payloads that differ only at one interior byte must not collide.
    val largeA = ByteArray(512 * 1024) { (it and 0xFF).toByte() }
    val largeB = largeA.copyOf()
    largeB[100_000] = (largeB[100_000].toInt() xor 0xFF).toByte()
    val fpA = WallpaperFastCache.sourceFingerprint(
      WallpaperSourceData(kind = WallpaperSourceKindData.BYTES, bytes = largeA),
    )
    val fpB = WallpaperFastCache.sourceFingerprint(
      WallpaperSourceData(kind = WallpaperSourceKindData.BYTES, bytes = largeB),
    )
    assertNotEquals(fpA, fpB)

    // HTTP freshness rules: only explicit max-age > 0 or future Expires may cache.
    val nowMs = 1_750_000_000_000L
    assertEquals(0L, WallpaperFastCache.parseFreshnessExpiryEpochMs(null, null, nowMs))
    assertEquals(0L, WallpaperFastCache.parseFreshnessExpiryEpochMs("private, no-store, max-age=3600", null, nowMs))
    assertEquals(0L, WallpaperFastCache.parseFreshnessExpiryEpochMs("public, no-cache, max-age=3600", null, nowMs))
    assertEquals(0L, WallpaperFastCache.parseFreshnessExpiryEpochMs("public, max-age=0", null, nowMs))
    assertEquals(
      nowMs + 60_000L,
      WallpaperFastCache.parseFreshnessExpiryEpochMs("public, max-age=60", null, nowMs),
    )
    assertEquals(
      nowMs + 10_000L,
      WallpaperFastCache.parseFreshnessExpiryEpochMs("public, max-age=60", null, nowMs, ageHeader = "50"),
    )
    assertEquals(
      0L,
      WallpaperFastCache.parseFreshnessExpiryEpochMs("public, max-age=60", null, nowMs, ageHeader = "60"),
    )
    assertTrue(
      WallpaperFastCache.parseFreshnessExpiryEpochMs(null, "Tue, 15 Jun 2027 12:00:00 GMT", nowMs) > nowMs,
    )
    assertEquals(
      0L,
      WallpaperFastCache.parseFreshnessExpiryEpochMs(null, "Tue, 15 Jun 2020 12:00:00 GMT", nowMs),
    )

    // URL cache respects expiry and evicts expired entries.
    val url = "https://cdn.example.com/fresh.jpg"
    WallpaperFastCache.putUrl(null, url, payload, "image/jpeg", nowMs + 5_000L, nowMs)
    assertArrayEquals(payload, WallpaperFastCache.getUrl(url, nowMs + 1_000L)?.bytes)
    assertNull(WallpaperFastCache.getUrl(url, nowMs + 5_000L))

    // Memory eviction clears both RAM caches.
    WallpaperFastCache.putUrl(null, url, payload, "image/jpeg", nowMs + 60_000L, nowMs)
    WallpaperFastCache.putPreparedStream("bench-key-2", payload)
    WallpaperFastCache.evictMemoryCaches()
    assertNull(WallpaperFastCache.getUrl(url, nowMs + 1_000L))
    assertNull(WallpaperFastCache.getPreparedStream("bench-key-2"))

    assertTrue(WallpaperFastCache.isNoStore("private, no-store, max-age=0"))
    assertFalse(WallpaperFastCache.isNoStore("public, max-age=3600"))
    WallpaperFastCache.clearAll()
  }

  @Test
  fun `DailyScheduleMath O(1) fast path matches minute-by-minute reference across DST transitions`() {
    val zones = listOf(
      TimeZone.getTimeZone("UTC"),
      TimeZone.getTimeZone("Asia/Kolkata"),
      TimeZone.getTimeZone("America/New_York"),
      TimeZone.getTimeZone("Europe/London"),
      TimeZone.getTimeZone("Australia/Sydney"),
    )
    val schedules = listOf(
      listOf(0, 720),
      listOf(120, 180, 1439),
      listOf(90, 150, 210, 600, 1380),
      (0 until 48).map { it * 30 },
    )
    // Cover March US/EU spring-forward, April AU fall-back, Oct/Nov fall-back, and mid-year dates.
    val sampleEpochs = listOf(
      1_741_489_200_000L, // 2025-03-09 ~03:00 UTC (US spring forward)
      1_743_296_400_000L, // 2025-03-30 ~01:00 UTC (EU spring forward)
      1_743_868_800_000L, // 2025-04-05 ~16:00 UTC (AU fall back)
      1_750_000_000_000L, // 2025-06-15 (mid-year)
      1_761_436_800_000L, // 2025-10-26 ~00:00 UTC (EU fall back)
      1_762_056_000_000L, // 2025-11-02 ~04:00 UTC (US fall back)
    )

    for (tz in zones) {
      for (minutes in schedules) {
        for (base in sampleEpochs) {
          for (offsetStep in 0 until 6) {
            val nowMs = base + offsetStep * 27L * 60_000L + 13_456L
            val actual = DailyScheduleMath.nextSwitchMs(minutes, nowMs, tz)
            val expected = referenceNextSwitchMs(minutes, nowMs, tz)
            assertEquals("Mismatch for tz=${tz.id}, nowMs=$nowMs, minutes=$minutes", expected, actual)
          }
        }
      }
    }
  }

  @Test
  fun `ShaderProgramValidator cache isolates texture counts and ES2 availability`() {
    val shader = """
      precision mediump float;
      uniform sampler2D u_texture0;
      varying vec2 v_uv;
      void main() { gl_FragColor = texture2D(u_texture0, v_uv); }
    """.trimIndent()
    val validWithTex = ShaderProgramValidator.validate(
      shader,
      listOf(ShaderProgramValidator.TextureInput(sourceSizeBytes = 100L)),
      30L,
      true,
    )
    assertTrue(validWithTex is ShaderProgramValidator.Result.Valid)

    val invalidNoTex = ShaderProgramValidator.validate(shader, emptyList(), 30L, true)
    assertTrue(invalidNoTex is ShaderProgramValidator.Result.Invalid)

    val invalidNoEs2 = ShaderProgramValidator.validate(
      shader,
      listOf(ShaderProgramValidator.TextureInput(sourceSizeBytes = 100L)),
      30L,
      false,
    )
    assertTrue(invalidNoEs2 is ShaderProgramValidator.Result.Invalid)
  }

  private fun referenceNextSwitchMs(minutes: List<Int>, nowMs: Long, timeZone: TimeZone): Long? {
    val owner = DailyScheduleMath.ownerIndexAt(minutes, nowMs, timeZone)
    var candidate = Math.floorDiv(nowMs, 60_000L) * 60_000L + 60_000L
    repeat(3 * 1440) {
      if (DailyScheduleMath.ownerIndexAt(minutes, candidate, timeZone) != owner) return candidate
      candidate += 60_000L
    }
    return null
  }

  private class RecordingInputStream(
    bytes: ByteArray,
    private val events: MutableList<String>,
  ) : InputStream() {
    private val delegate = ByteArrayInputStream(bytes)
    override fun read(): Int = delegate.read()
    override fun read(b: ByteArray, off: Int, len: Int): Int = delegate.read(b, off, len)
    override fun close() {
      events.add("close")
      delegate.close()
    }
  }

  private class RecordingHttpUrlConnection(
    private val events: MutableList<String>,
  ) : HttpURLConnection(URL("https://example.com")) {
    override fun disconnect() {
      events.add("disconnect")
    }
    override fun usingProxy(): Boolean = false
    override fun connect() {}
  }
}
