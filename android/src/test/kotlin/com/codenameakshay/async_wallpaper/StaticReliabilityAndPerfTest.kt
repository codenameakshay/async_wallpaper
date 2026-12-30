package com.codenameakshay.async_wallpaper

import android.app.WallpaperManager
import android.content.ComponentCallbacks2
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.net.ConnectException
import java.net.SocketException
import java.net.SocketTimeoutException
import java.net.URI
import java.net.UnknownHostException
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLException
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class StaticReliabilityAndPerfTest {
  private lateinit var tempDir: File

  @Before
  fun setUp() {
    tempDir = Files.createTempDirectory("static-reliability-perf-test").toFile()
    WallpaperFastCache.clearAllInDir(tempDir)
  }

  @After
  fun tearDown() {
    WallpaperFastCache.clearAllInDir(tempDir)
    tempDir.deleteRecursively()
  }

  @Test
  fun `prepared stream disk cache survives RAM eviction, verifies CRC32, and blocks clearAll resurrection`() {
    val key = "file:/tmp/wall.jpg:1:2:3|1080x2400|CENTER_CROP"
    val payload = ByteArray(4096) { (it * 17 + 3).toByte() }

    WallpaperFastCache.writePreparedStreamToDiskSync(tempDir, key, payload)
    val loaded = WallpaperFastCache.readPreparedStreamFromDiskDir(tempDir, key)
    assertNotNull(loaded)
    assertArrayEquals(payload, loaded)

    // Corrupt one byte in the stored file -> CRC32 must reject and delete it.
    val cacheDir = File(tempDir, "aw_prepared_cache")
    val binFile = cacheDir.listFiles { f -> f.name.endsWith(".bin") }!!.single()
    val raw = binFile.readBytes()
    raw[20] = (raw[20].toInt() xor 0xFF).toByte()
    binFile.writeBytes(raw)
    assertNull(WallpaperFastCache.readPreparedStreamFromDiskDir(tempDir, key))
    assertFalse("Corrupt prepared cache file should be deleted on read", binFile.exists())

    // Stale generation write after clearAll must be dropped instead of resurrecting cleared entries.
    val staleGen = 0L
    WallpaperFastCache.clearAllInDir(tempDir)
    WallpaperFastCache.writePreparedStreamToDiskSync(tempDir, key, payload, expectedGeneration = staleGen)
    assertNull(WallpaperFastCache.readPreparedStreamFromDiskDir(tempDir, key))
  }

  @Test
  fun `URL disk cache AWU3 persists fingerprint and validators, rejects corruption, and respects conditional revalidation`() {
    val nowMs = 1_750_000_000_000L
    val url = "https://cdn.example.com/wall.jpg"
    val payload = ByteArray(2048) { (it * 31).toByte() }
    val fp = WallpaperFastCache.bytesFingerprint(payload)
    val entry = WallpaperFastCache.CachedUrlEntry(
      bytes = payload,
      contentType = "image/jpeg",
      expiresAtEpochMs = nowMs + 60_000L,
      etag = "\"v1-etag\"",
      lastModified = "Tue, 15 Jun 2027 12:00:00 GMT",
      contentFingerprint = fp,
    )

    WallpaperFastCache.writeUrlToDiskSync(tempDir, url, entry)

    val fresh = WallpaperFastCache.readUrlFromDiskDir(tempDir, url, nowMs + 1_000L, allowStaleForRevalidation = false)
    assertNotNull(fresh)
    assertArrayEquals(payload, fresh!!.bytes)
    assertEquals(fp, fresh.contentFingerprint)
    assertEquals("\"v1-etag\"", fresh.etag)
    assertEquals("Tue, 15 Jun 2027 12:00:00 GMT", fresh.lastModified)

    // After expiry, normal read returns null but file is preserved for conditional revalidation.
    assertNull(WallpaperFastCache.readUrlFromDiskDir(tempDir, url, nowMs + 120_000L, allowStaleForRevalidation = false))
    val reval = WallpaperFastCache.readUrlFromDiskDir(tempDir, url, nowMs + 120_000L, allowStaleForRevalidation = true)
    assertNotNull(reval)
    assertEquals("\"v1-etag\"", reval!!.etag)
    assertArrayEquals(payload, reval.bytes)

    // Corrupting a byte fails CRC32 check.
    val binFile = File(tempDir, "aw_url_cache").listFiles { f -> f.name.endsWith(".bin") }!!.single()
    val raw = binFile.readBytes()
    raw[raw.size - 16] = (raw[raw.size - 16].toInt() xor 0x5A).toByte()
    binFile.writeBytes(raw)
    assertNull(WallpaperFastCache.readUrlFromDiskDir(tempDir, url, nowMs + 1_000L, allowStaleForRevalidation = true))
  }

  @Suppress("DEPRECATION")
  @Test
  fun `TRIM_MEMORY_UI_HIDDEN retains recent prepared streams while TRIM_MEMORY_BACKGROUND evicts all`() {
    val payload = ByteArray(1024) { 1 }
    WallpaperFastCache.putPreparedStream("recent-ui-hidden", payload)

    WallpaperFastCache.applyMemoryTrimLevel(ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN)
    assertNotNull(
      "UI_HIDDEN must trim to half rather than wiping a small recent prepared stream",
      WallpaperFastCache.getPreparedStream("recent-ui-hidden"),
    )

    WallpaperFastCache.applyMemoryTrimLevel(ComponentCallbacks2.TRIM_MEMORY_BACKGROUND)
    assertNull(
      "TRIM_MEMORY_BACKGROUND must evict RAM caches",
      WallpaperFastCache.getPreparedStream("recent-ui-hidden"),
    )

    WallpaperFastCache.putPreparedStream("critical-key", payload)
    WallpaperFastCache.applyMemoryTrimLevel(ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL)
    assertNull(
      "TRIM_MEMORY_RUNNING_CRITICAL must evict RAM caches",
      WallpaperFastCache.getPreparedStream("critical-key"),
    )
  }

  @Test
  fun `dynamic RAM budget scales down for low-RAM devices and caps at 8 MiB`() {
    assertEquals(1 * 1024 * 1024, WallpaperFastCache.computeDynamicRamBudget(16L * 1024L * 1024L))
    assertEquals(4 * 1024 * 1024, WallpaperFastCache.computeDynamicRamBudget(96L * 1024L * 1024L))
    assertEquals(8 * 1024 * 1024, WallpaperFastCache.computeDynamicRamBudget(512L * 1024L * 1024L))
  }

  @Test
  fun `singleflight URL coalescer deduplicates concurrent fetches and allows retry after failure`() {
    val executions = AtomicInteger(0)
    val startGate = CountDownLatch(1)
    val workers = Executors.newFixedThreadPool(8)
    try {
      val futures = (0 until 8).map {
        workers.submit<String> {
          assertTrue(startGate.await(5, TimeUnit.SECONDS))
          WallpaperFastCache.coalesceUrlFetch("https://cdn.example.com/coalesce.jpg") {
            executions.incrementAndGet()
            Thread.sleep(60)
            "shared-payload"
          }
        }
      }
      startGate.countDown()
      futures.forEach { future ->
        assertEquals("shared-payload", future.get(5, TimeUnit.SECONDS))
      }
      assertEquals(1, executions.get())

      // Failure must propagate and release the singleflight slot so a subsequent attempt succeeds.
      assertThrows(IOException::class.java) {
        WallpaperFastCache.coalesceUrlFetch("https://cdn.example.com/fail-then-ok.jpg") {
          throw IOException("transient")
        }
      }
      val recovered = WallpaperFastCache.coalesceUrlFetch("https://cdn.example.com/fail-then-ok.jpg") {
        "recovered"
      }
      assertEquals("recovered", recovered)
    } finally {
      workers.shutdownNow()
    }
  }

  @Test
  fun `non-monotonic OEM wallpaper IDs automatically disable Fast Path 0`() {
    assertFalse(WallpaperFastCache.isNonMonotonicDetected())
    WallpaperFastCache.recordApplied(WallpaperManager.FLAG_SYSTEM, 7, "key-A")
    assertFalse(WallpaperFastCache.isNonMonotonicDetected())
    // Recording the same key with the same id is normal.
    WallpaperFastCache.recordApplied(WallpaperManager.FLAG_SYSTEM, 7, "key-A")
    assertFalse(WallpaperFastCache.isNonMonotonicDetected())
    // Different key producing the exact same wallpaper ID indicates a broken OEM.
    WallpaperFastCache.recordApplied(WallpaperManager.FLAG_SYSTEM, 7, "key-B")
    assertTrue(WallpaperFastCache.isNonMonotonicDetected())
  }

  @Test
  fun `verifyNonPositiveSetStreamResult rejects silent zero failures and accepts OEM ID changes`() {
    // Silent failure: returned 0 and wallpaper ID did not change.
    assertThrows(IOException::class.java) {
      StaticWallpaperEngine.verifyNonPositiveSetStreamResult(
        isCombined = false,
        beforePrimaryId = 42,
        beforeSecondaryId = -1,
        queryPrimaryId = { 42 },
        querySecondaryId = { -1 },
        returnedId = 0,
      )
    }
    // Silent failure on BOTH when neither screen changed.
    assertThrows(IOException::class.java) {
      StaticWallpaperEngine.verifyNonPositiveSetStreamResult(
        isCombined = true,
        beforePrimaryId = 10,
        beforeSecondaryId = 20,
        queryPrimaryId = { 10 },
        querySecondaryId = { 20 },
        returnedId = 0,
      )
    }
    // OEM quirk: returned 0, but OS actually incremented wallpaper ID.
    val resolvedSingle = StaticWallpaperEngine.verifyNonPositiveSetStreamResult(
      isCombined = false,
      beforePrimaryId = 42,
      beforeSecondaryId = -1,
      queryPrimaryId = { 43 },
      querySecondaryId = { -1 },
      returnedId = 0,
    )
    assertEquals(43, resolvedSingle)

    val resolvedBoth = StaticWallpaperEngine.verifyNonPositiveSetStreamResult(
      isCombined = true,
      beforePrimaryId = 10,
      beforeSecondaryId = -1,
      queryPrimaryId = { 11 },
      querySecondaryId = { -1 },
      returnedId = 0,
    )
    assertEquals(11, resolvedBoth)
  }

  @Test
  fun `opaque upright PNG container validator accepts opaque RGB and rejects alpha, tRNS, eXIf, or truncated PNGs`() {
    val validRgbPng = buildMinimalPng(colorType = 2)
    assertTrue(StaticWallpaperEngine.isOpaqueUprightPngContainer(validRgbPng))

    val validGrayPng = buildMinimalPng(colorType = 0)
    assertTrue(StaticWallpaperEngine.isOpaqueUprightPngContainer(validGrayPng))

    val rgbaPng = buildMinimalPng(colorType = 6)
    assertFalse(StaticWallpaperEngine.isOpaqueUprightPngContainer(rgbaPng))

    val grayAlphaPng = buildMinimalPng(colorType = 4)
    assertFalse(StaticWallpaperEngine.isOpaqueUprightPngContainer(grayAlphaPng))

    val indexedWithTrns = buildMinimalPng(colorType = 3, extraChunkType = "tRNS")
    assertFalse(StaticWallpaperEngine.isOpaqueUprightPngContainer(indexedWithTrns))

    val rgbWithExif = buildMinimalPng(colorType = 2, extraChunkType = "eXIf")
    assertFalse(StaticWallpaperEngine.isOpaqueUprightPngContainer(rgbWithExif))

    val truncated = validRgbPng.copyOf(validRgbPng.size - 4)
    assertFalse(StaticWallpaperEngine.isOpaqueUprightPngContainer(truncated))

    val trailingGarbage = validRgbPng + byteArrayOf(0x00)
    assertFalse(StaticWallpaperEngine.isOpaqueUprightPngContainer(trailingGarbage))
  }

  @Test
  fun `CMYK JPEG SOF marker detector distinguishes 4-component CMYK from 3-component RGB`() {
    val rgbJpeg = byteArrayOf(
      0xFF.toByte(), 0xD8.toByte(),
      0xFF.toByte(), 0xC0.toByte(), 0x00, 0x11, 0x08, 0x00, 0x10, 0x00, 0x10, 0x03,
      0x01, 0x11, 0x00, 0x02, 0x11, 0x01, 0x03, 0x11, 0x01,
      0xFF.toByte(), 0xD9.toByte(),
    )
    assertFalse(StaticWallpaperEngine.hasCmykSofMarker(rgbJpeg))

    val cmykJpeg = byteArrayOf(
      0xFF.toByte(), 0xD8.toByte(),
      0xFF.toByte(), 0xC0.toByte(), 0x00, 0x14, 0x08, 0x00, 0x10, 0x00, 0x10, 0x04,
      0x01, 0x11, 0x00, 0x02, 0x11, 0x01, 0x03, 0x11, 0x01, 0x04, 0x11, 0x01,
      0xFF.toByte(), 0xD9.toByte(),
    )
    assertTrue(StaticWallpaperEngine.hasCmykSofMarker(cmykJpeg))
  }

  @Test
  fun `HttpTransferPolicy enforces RFC redirect codes, transient retries, Retry-After cap, and safe redirect resolution`() {
    listOf(301, 302, 303, 307, 308).forEach { code ->
      assertTrue("Expected $code to be redirect", HttpTransferPolicy.isRedirectStatus(code))
    }
    listOf(200, 300, 304, 305, 404).forEach { code ->
      assertFalse("Expected $code NOT to be redirect", HttpTransferPolicy.isRedirectStatus(code))
    }

    listOf(408, 429, 502, 503, 504).forEach { code ->
      assertTrue("Expected $code to be retryable", HttpTransferPolicy.isRetryableHttpStatus(code))
    }
    listOf(400, 401, 403, 404, 500).forEach { code ->
      assertFalse("Expected $code NOT to be retryable", HttpTransferPolicy.isRetryableHttpStatus(code))
    }

    assertTrue(HttpTransferPolicy.isRetryableNetworkException(EOFException()))
    assertTrue(HttpTransferPolicy.isRetryableNetworkException(SocketException()))
    assertTrue(HttpTransferPolicy.isRetryableNetworkException(SocketTimeoutException()))
    assertTrue(HttpTransferPolicy.isRetryableNetworkException(ConnectException()))
    assertFalse(HttpTransferPolicy.isRetryableNetworkException(SSLException("bad cert")))
    assertFalse(HttpTransferPolicy.isRetryableNetworkException(UnknownHostException("nxdomain")))

    assertEquals(1_000L, HttpTransferPolicy.parseRetryAfterMillis("1"))
    assertEquals(2_000L, HttpTransferPolicy.parseRetryAfterMillis("60"))
    assertNull(HttpTransferPolicy.parseRetryAfterMillis("invalid"))

    val base = URI("https://cdn.example.com/start/img.jpg")
    val withSpaces = HttpTransferPolicy.resolveRedirectUri(base, "/wallpapers/my photo [4k].jpg")
    assertEquals("https://cdn.example.com/wallpapers/my%20photo%20%5B4k%5D.jpg", withSpaces.toString())

    val ipv6Redirect = HttpTransferPolicy.resolveRedirectUri(base, "https://[2001:db8::1]:8443/a b.jpg")
    assertEquals("https://[2001:db8::1]:8443/a%20b.jpg", ipv6Redirect.toString())
  }

  @Test
  fun `SegmentedByteAccumulator handles multi-chunk payloads without copying corruption`() {
    val expected = ByteArray(300_000) { ((it * 131 + 7) and 0xFF).toByte() }
    val acc = SegmentedByteAccumulator(chunkSize = 64 * 1024)
    try {
      var pos = 0
      while (pos < expected.size) {
        val len = minOf(19_321, expected.size - pos)
        acc.write(expected, pos, len)
        pos += len
      }
      assertEquals(expected.size, acc.size)
      assertArrayEquals(expected, acc.toByteArray())

      val streamed = ByteArrayOutputStream()
      acc.writeTo(streamed)
      assertArrayEquals(expected, streamed.toByteArray())
    } finally {
      acc.release()
    }
    assertEquals(0, acc.size)
  }

  @Test
  fun `DownloadImageFormat rejects unsupported image subtypes upfront`() {
    assertFalse(DownloadImageFormat.isAcceptableHttpContentType("image/svg+xml"))
    assertFalse(DownloadImageFormat.isAcceptableHttpContentType("image/x-icon"))
    assertFalse(DownloadImageFormat.isAcceptableHttpContentType("image/vnd.microsoft.icon"))
    assertFalse(DownloadImageFormat.isAcceptableHttpContentType("image/tiff"))
    assertTrue(DownloadImageFormat.isAcceptableHttpContentType("image/jpeg"))
    assertTrue(DownloadImageFormat.isAcceptableHttpContentType("image/png"))
    assertTrue(DownloadImageFormat.isAcceptableHttpContentType("image/avif"))
    assertTrue(DownloadImageFormat.isAcceptableHttpContentType(null))
  }

  @Test
  fun `SourceByteLimitInputStream disables mark and reset`() {
    val limited = SourceByteLimitInputStream(ByteArrayInputStream(byteArrayOf(1, 2, 3)), 2) {
      IOException("limit")
    }
    assertFalse(limited.markSupported())
    assertThrows(IOException::class.java) {
      limited.reset()
    }
  }

  @Test
  fun `HttpsSourceUrlParser rejects port zero`() {
    assertThrows(IllegalArgumentException::class.java) {
      HttpsSourceUrlParser.parse("https://example.com:0/image.jpg", allowUserInfo = false)
    }
    assertThrows(IllegalArgumentException::class.java) {
      HttpsSourceUrlParser.parse("https://bücher.example:0/image.jpg", allowUserInfo = false)
    }
  }

  private fun buildMinimalPng(colorType: Int, extraChunkType: String? = null): ByteArray {
    val out = ByteArrayOutputStream()
    out.write(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A))
    val ihdrData = byteArrayOf(
      0, 0, 0, 1, // width = 1
      0, 0, 0, 1, // height = 1
      8, // bit depth = 8
      colorType.toByte(),
      0, 0, 0,
    )
    writePngChunk(out, "IHDR", ihdrData)
    if (extraChunkType != null) {
      writePngChunk(out, extraChunkType, byteArrayOf(0x01, 0x02))
    }
    writePngChunk(out, "IDAT", byteArrayOf(0x78, 0x9C.toByte(), 0x63, 0x00, 0x00, 0x00, 0x02, 0x00, 0x01))
    writePngChunk(out, "IEND", ByteArray(0))
    return out.toByteArray()
  }

  private fun writePngChunk(out: ByteArrayOutputStream, type: String, data: ByteArray) {
    val len = data.size
    out.write((len ushr 24) and 0xFF)
    out.write((len ushr 16) and 0xFF)
    out.write((len ushr 8) and 0xFF)
    out.write(len and 0xFF)
    out.write(type.toByteArray(Charsets.US_ASCII))
    out.write(data)
    out.write(byteArrayOf(0, 0, 0, 0)) // dummy CRC (container check validates structure, BitmapFactory validates CRC)
  }
}
