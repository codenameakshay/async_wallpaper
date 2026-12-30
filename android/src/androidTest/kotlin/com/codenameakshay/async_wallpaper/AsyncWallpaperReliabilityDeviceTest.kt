package com.codenameakshay.async_wallpaper

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.graphics.SurfaceTexture
import android.media.ExifInterface
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.Base64
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.security.KeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Comprehensive on-device Android reliability & torture test suite exercising every real Android
 * OS subsystem (`WallpaperManager`, `ImageDecoder`, `MediaStore`, `MediaMetadataRetriever`,
 * `EGL/GLES20`, `WorkManager`, `AlarmManager`) under hostile, corrupt, and concurrent workloads.
 */
@RunWith(AndroidJUnit4::class)
class AsyncWallpaperReliabilityDeviceTest {
  private lateinit var context: Context
  private lateinit var workDir: File
  private var displayW: Int = 1080
  private var displayH: Int = 1920

  private lateinit var exactJpegFile: File
  private lateinit var exactOpaquePngFile: File
  private lateinit var exactAlphaPngFile: File
  private lateinit var largePhotoFile: File
  private lateinit var texture512File: File
  private lateinit var validMp4File: File

  private val validTexturedShader = """
    precision mediump float;
    uniform float u_time;
    uniform vec2 u_resolution;
    uniform sampler2D u_texture0;
    varying vec2 v_uv;
    void main() {
      vec2 uv = v_uv + 0.005 * sin(u_time);
      gl_FragColor = texture2D(u_texture0, uv);
    }
  """.trimIndent()

  @Before
  fun setUp() {
    context = InstrumentationRegistry.getInstrumentation().targetContext
    workDir = File(context.cacheDir, "async_wallpaper_reliability_device").apply {
      deleteRecursively()
      mkdirs()
    }
    WallpaperFastCache.clearAll(context)
    WallpaperRotationRunner.stop(context)
    DailyScheduleRunner.stop(context)

    val (w, h) = BitmapTransformer.wallpaperCanvasSize(context)
    displayW = w
    displayH = h

    exactJpegFile = File(workDir, "exact.jpg")
    generateImage(exactJpegFile, displayW, displayH, seed = 11, format = Bitmap.CompressFormat.JPEG, quality = 90, withAlpha = false)

    exactOpaquePngFile = File(workDir, "exact_opaque.png")
    generateImage(exactOpaquePngFile, displayW, displayH, seed = 22, format = Bitmap.CompressFormat.PNG, quality = 100, withAlpha = false)

    exactAlphaPngFile = File(workDir, "exact_alpha.png")
    generateImage(exactAlphaPngFile, displayW, displayH, seed = 33, format = Bitmap.CompressFormat.PNG, quality = 100, withAlpha = true)

    largePhotoFile = File(workDir, "photo_4k.jpg")
    generateImage(largePhotoFile, 3840, 2160, seed = 44, format = Bitmap.CompressFormat.JPEG, quality = 88, withAlpha = false)

    texture512File = File(workDir, "tex_512.jpg")
    generateImage(texture512File, 512, 512, seed = 55, format = Bitmap.CompressFormat.JPEG, quality = 90, withAlpha = false)

    validMp4File = File(workDir, "valid_video.mp4")
    generateSyntheticMp4(validMp4File, width = 320, height = 240, frameCount = 12)
  }

  @After
  fun tearDown() {
    runCatching { WallpaperRotationRunner.stop(context) }
    runCatching { DailyScheduleRunner.stop(context) }
    runCatching { WallpaperFastCache.clearAll(context) }
    workDir.deleteRecursively()
  }

  @Test
  fun staticApplyMatrixAndFidelity() {
    val engine = StaticWallpaperEngine(context)

    // 1. All 5 scale modes x HOME, LOCK, BOTH
    val scaleModes = arrayOf(
      WallpaperScaleModeData.CENTER_CROP,
      WallpaperScaleModeData.FIT_CENTER,
      WallpaperScaleModeData.CENTER,
      WallpaperScaleModeData.FILL,
      WallpaperScaleModeData.STRETCH,
    )
    val targets = arrayOf(
      WallpaperTargetData.HOME,
      WallpaperTargetData.LOCK,
      WallpaperTargetData.BOTH,
    )
    for (mode in scaleModes) {
      for (target in targets) {
        val res = engine.applyDirect(
          StaticWallpaperRequestData(
            source = WallpaperSourceData(
              kind = WallpaperSourceKindData.FILE_PATH,
              filePath = largePhotoFile.absolutePath,
            ),
            target = target,
            scaleMode = mode,
            strategy = WallpaperApplyStrategyData.DIRECT,
          ),
        )
        assertEquals("Failed for mode=$mode target=$target: ${res.errorMessage}", OperationStatusData.APPLIED, res.status)
      }
    }

    // 2. 12MP EXIF orientations (ROTATE_90, ROTATE_180, ROTATE_270, FLIP_HORIZONTAL)
    val exifBase = File(workDir, "photo_12mp_base.jpg")
    generateImage(exifBase, 4000, 3000, seed = 77, format = Bitmap.CompressFormat.JPEG, quality = 85, withAlpha = false)
    val orientations = intArrayOf(
      ExifInterface.ORIENTATION_ROTATE_90,
      ExifInterface.ORIENTATION_ROTATE_180,
      ExifInterface.ORIENTATION_ROTATE_270,
      ExifInterface.ORIENTATION_FLIP_HORIZONTAL,
    )
    for (orientation in orientations) {
      val orientedFile = File(workDir, "photo_12mp_orient_$orientation.jpg")
      exifBase.copyTo(orientedFile, overwrite = true)
      ExifInterface(orientedFile.absolutePath).apply {
        setAttribute(ExifInterface.TAG_ORIENTATION, orientation.toString())
        saveAttributes()
      }
      val res = engine.applyDirect(
        StaticWallpaperRequestData(
          source = WallpaperSourceData(
            kind = WallpaperSourceKindData.FILE_PATH,
            filePath = orientedFile.absolutePath,
          ),
          target = WallpaperTargetData.HOME,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        ),
      )
      assertEquals("EXIF orientation=$orientation failed: ${res.errorMessage}", OperationStatusData.APPLIED, res.status)
    }

    // 3. Exact-size JPEG passthrough, opaque PNG passthrough, and transparent (alpha) PNG
    for (file in listOf(exactJpegFile, exactOpaquePngFile, exactAlphaPngFile)) {
      val res = engine.applyDirect(
        StaticWallpaperRequestData(
          source = WallpaperSourceData(kind = WallpaperSourceKindData.FILE_PATH, filePath = file.absolutePath),
          target = WallpaperTargetData.HOME,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        ),
      )
      assertEquals("File ${file.name} failed: ${res.errorMessage}", OperationStatusData.APPLIED, res.status)
    }

    // 4. BYTES source apply
    val bytesRes = engine.applyDirect(
      StaticWallpaperRequestData(
        source = WallpaperSourceData(
          kind = WallpaperSourceKindData.BYTES,
          bytes = exactJpegFile.readBytes(),
        ),
        target = WallpaperTargetData.LOCK,
        scaleMode = WallpaperScaleModeData.CENTER_CROP,
        strategy = WallpaperApplyStrategyData.DIRECT,
      ),
    )
    assertEquals(OperationStatusData.APPLIED, bytesRes.status)

    // 5. Real CONTENT_URI via MediaStore
    val insertedUri = insertIntoMediaStore(exactJpegFile.readBytes(), "reliability_content_uri.jpg")
    try {
      assertNotNull("Failed to insert MediaStore test image", insertedUri)
      val contentRes = engine.applyDirect(
        StaticWallpaperRequestData(
          source = WallpaperSourceData(
            kind = WallpaperSourceKindData.CONTENT_URI,
            contentUri = insertedUri.toString(),
          ),
          target = WallpaperTargetData.HOME,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        ),
      )
      assertEquals("CONTENT_URI apply failed: ${contentRes.errorMessage}", OperationStatusData.APPLIED, contentRes.status)
    } finally {
      if (insertedUri != null) {
        runCatching { context.contentResolver.delete(insertedUri, null, null) }
      }
    }

    // 6. URL source apply over real HTTPS
    val jpegBytes = exactJpegFile.readBytes()
    HostileHttpsServer { req ->
      if (req.path == "/valid.jpg") {
        ServerAction.Response(
          status = 200,
          reason = "OK",
          contentType = "image/jpeg",
          body = jpegBytes,
          headers = mapOf("Cache-Control" to "public, max-age=60"),
        )
      } else {
        ServerAction.Response(404, "Not Found", "text/plain", ByteArray(0))
      }
    }.use { server ->
      val urlRes = engine.applyDirect(
        StaticWallpaperRequestData(
          source = WallpaperSourceData(
            kind = WallpaperSourceKindData.URL,
            url = "${server.baseUrl}/valid.jpg",
          ),
          target = WallpaperTargetData.HOME,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        ),
      )
      assertEquals("URL apply failed: ${urlRes.errorMessage}", OperationStatusData.APPLIED, urlRes.status)
    }
  }

  @Test
  fun corruptAndAdversarialInputsDoNotPoisonCache() {
    val engine = StaticWallpaperEngine(context)

    val zeroByteFile = File(workDir, "zero.jpg").apply { writeBytes(ByteArray(0)) }
    val garbageFile = File(workDir, "garbage.jpg").apply {
      writeBytes(ByteArray(16 * 1024) { ((it * 29 + 17) and 0xFF).toByte() })
    }
    // Valid SOI + corrupt scan payload + valid EOI!
    val corruptJpegWithEoi = File(workDir, "corrupt_soi_eoi.jpg").apply {
      val bytes = ByteArray(1024) { 0x3C }
      bytes[0] = 0xFF.toByte()
      bytes[1] = 0xD8.toByte()
      bytes[bytes.size - 2] = 0xFF.toByte()
      bytes[bytes.size - 1] = 0xD9.toByte()
      writeBytes(bytes)
    }
    // Truncated PNG (missing IEND chunk)
    val truncatedPng = File(workDir, "truncated.png").apply {
      val full = exactOpaquePngFile.readBytes()
      writeBytes(full.copyOf(maxOf(64, full.size / 2)))
    }
    val missingFile = File(workDir, "does_not_exist.jpg")
    val dirPath = File(workDir, "a_directory").apply { mkdirs() }

    val badFiles = listOf(zeroByteFile, garbageFile, corruptJpegWithEoi, truncatedPng, missingFile, dirPath)
    for (badFile in badFiles) {
      val res = engine.applyDirect(
        StaticWallpaperRequestData(
          source = WallpaperSourceData(kind = WallpaperSourceKindData.FILE_PATH, filePath = badFile.absolutePath),
          target = WallpaperTargetData.HOME,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        ),
      )
      assertEquals(
        "Corrupt file ${badFile.name} must return FAILED, got ${res.status}",
        OperationStatusData.FAILED,
        res.status,
      )
    }

    // Corrupt BYTES payloads
    for (badBytes in listOf(ByteArray(0), corruptJpegWithEoi.readBytes(), truncatedPng.readBytes())) {
      val res = engine.applyDirect(
        StaticWallpaperRequestData(
          source = WallpaperSourceData(kind = WallpaperSourceKindData.BYTES, bytes = badBytes),
          target = WallpaperTargetData.HOME,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        ),
      )
      assertEquals(OperationStatusData.FAILED, res.status)
    }

    // Deceptive HTTPS payloads (HTML/JSON claiming image/jpeg) + unsupported image subtypes
    val htmlBody = "<html><body><h1>Not an image</h1></body></html>".toByteArray(Charsets.UTF_8)
    val jsonBody = "{\"error\":\"forbidden\"}".toByteArray(Charsets.UTF_8)
    val svgBody = "<svg xmlns=\"http://www.w3.org/2000/svg\" width=\"10\" height=\"10\"/>".toByteArray(Charsets.UTF_8)
    val icoBody = ByteArray(64) { 0 }

    HostileHttpsServer { req ->
      when (req.path) {
        "/html-as-jpg" -> ServerAction.Response(200, "OK", "image/jpeg", htmlBody)
        "/json-as-jpg" -> ServerAction.Response(200, "OK", "image/jpeg", jsonBody)
        "/vector.svg" -> ServerAction.Response(200, "OK", "image/svg+xml", svgBody)
        "/favicon.ico" -> ServerAction.Response(200, "OK", "image/x-icon", icoBody)
        else -> ServerAction.Response(404, "Not Found", "text/plain", ByteArray(0))
      }
    }.use { server ->
      for (path in listOf("/html-as-jpg", "/json-as-jpg", "/vector.svg", "/favicon.ico")) {
        val applyRes = engine.applyDirect(
          StaticWallpaperRequestData(
            source = WallpaperSourceData(
              kind = WallpaperSourceKindData.URL,
              url = "${server.baseUrl}$path",
            ),
            target = WallpaperTargetData.HOME,
            scaleMode = WallpaperScaleModeData.CENTER_CROP,
            strategy = WallpaperApplyStrategyData.DIRECT,
          ),
        )
        assertEquals("Adversarial URL $path must fail applyDirect", OperationStatusData.FAILED, applyRes.status)
      }

      val pigeon = PigeonApiImpl(context)
      try {
        for (path in listOf("/html-as-jpg", "/json-as-jpg", "/vector.svg", "/favicon.ico")) {
          val ok = awaitPigeon<Boolean> { cb ->
            pigeon.downloadWallpaper("${server.baseUrl}$path", cb)
          }
          assertFalse("Adversarial URL $path must be rejected by downloadWallpaper", ok)
        }
      } finally {
        pigeon.shutdown()
      }
    }

    // Verify zero cache poisoning: valid apply immediately after all corrupt inputs succeeds!
    val recoveryRes = engine.applyDirect(
      StaticWallpaperRequestData(
        source = WallpaperSourceData(kind = WallpaperSourceKindData.FILE_PATH, filePath = exactJpegFile.absolutePath),
        target = WallpaperTargetData.BOTH,
        scaleMode = WallpaperScaleModeData.CENTER_CROP,
        strategy = WallpaperApplyStrategyData.DIRECT,
      ),
    )
    assertEquals("Valid apply after corrupt inputs must succeed", OperationStatusData.APPLIED, recoveryRes.status)
  }

  @Test
  fun hostileHttpsServerResilience() {
    val engine = StaticWallpaperEngine(context)
    val validJpeg = exactJpegFile.readBytes()
    val maxHops = WallpaperSourceLoader.DEFAULT_MAX_REDIRECTS

    val retry503Hits = AtomicInteger(0)
    val resetEofHits = AtomicInteger(0)
    val reval200Hits = AtomicInteger(0)
    val reval304Hits = AtomicInteger(0)

    HostileHttpsServer { req ->
      when {
        // 503 -> 503 -> 200
        req.path == "/flaky-503.jpg" -> {
          val hit = retry503Hits.incrementAndGet()
          if (hit <= 2) {
            ServerAction.Response(
              status = 503,
              reason = "Service Unavailable",
              contentType = "text/plain",
              body = "retry later".toByteArray(Charsets.UTF_8),
              headers = mapOf("Retry-After" to "0"),
            )
          } else {
            ServerAction.Response(200, "OK", "image/jpeg", validJpeg)
          }
        }
        // Stale socket EOF before headers -> 200
        req.path == "/stale-eof.jpg" -> {
          val hit = resetEofHits.incrementAndGet()
          if (hit == 1) {
            ServerAction.CloseAbruptly
          } else {
            ServerAction.Response(200, "OK", "image/jpeg", validJpeg)
          }
        }
        // 304 Not Modified conditional revalidation
        req.path == "/reval-etag.jpg" -> {
          val ifNoneMatch = req.headers["if-none-match"]
          if (ifNoneMatch == "\"etag-device-v1\"") {
            reval304Hits.incrementAndGet()
            ServerAction.Response(
              status = 304,
              reason = "Not Modified",
              contentType = null,
              body = ByteArray(0),
              headers = mapOf(
                "ETag" to "\"etag-device-v1\"",
                "Cache-Control" to "public, max-age=60",
              ),
            )
          } else {
            reval200Hits.incrementAndGet()
            ServerAction.Response(
              status = 200,
              reason = "OK",
              contentType = "image/jpeg",
              body = validJpeg,
              headers = mapOf(
                "ETag" to "\"etag-device-v1\"",
                "Cache-Control" to "no-cache",
              ),
            )
          }
        }
        // Exact max-hops redirect chain succeeds
        req.path.startsWith("/hop-ok/") -> {
          val hop = req.path.removePrefix("/hop-ok/").toInt()
          if (hop < maxHops) {
            ServerAction.Response(
              status = 302,
              reason = "Found",
              contentType = "text/plain",
              body = ByteArray(0),
              headers = mapOf("Location" to "/hop-ok/${hop + 1}"),
            )
          } else {
            ServerAction.Response(200, "OK", "image/jpeg", validJpeg)
          }
        }
        // maxHops + 1 redirect chain fails
        req.path.startsWith("/hop-too-many/") -> {
          val hop = req.path.removePrefix("/hop-too-many/").toInt()
          if (hop <= maxHops) {
            ServerAction.Response(
              status = 302,
              reason = "Found",
              contentType = "text/plain",
              body = ByteArray(0),
              headers = mapOf("Location" to "/hop-too-many/${hop + 1}"),
            )
          } else {
            ServerAction.Response(200, "OK", "image/jpeg", validJpeg)
          }
        }
        // HTTPS -> HTTP downgrade fails
        req.path == "/downgrade.jpg" -> {
          ServerAction.Response(
            status = 302,
            reason = "Found",
            contentType = "text/plain",
            body = ByteArray(0),
            headers = mapOf("Location" to "http://127.0.0.1:80/insecure.jpg"),
          )
        }
        else -> ServerAction.Response(404, "Not Found", "text/plain", ByteArray(0))
      }
    }.use { server ->
      // 1. Transient 503 -> 503 -> 200 recovered automatically
      val res503 = engine.applyDirect(urlRequest("${server.baseUrl}/flaky-503.jpg", WallpaperTargetData.HOME))
      assertEquals("503 retry recovery failed: ${res503.errorMessage}", OperationStatusData.APPLIED, res503.status)
      assertEquals(3, retry503Hits.get())

      // 2. Stale connection reset (EOF before headers) -> 200 recovered automatically
      val resEof = engine.applyDirect(urlRequest("${server.baseUrl}/stale-eof.jpg", WallpaperTargetData.LOCK))
      assertEquals("EOF retry recovery failed: ${resEof.errorMessage}", OperationStatusData.APPLIED, resEof.status)
      assertTrue("Expected retry after EOF", resetEofHits.get() >= 2)

      // 3. 304 Not Modified conditional revalidation
      val resReval1 = engine.applyDirect(urlRequest("${server.baseUrl}/reval-etag.jpg", WallpaperTargetData.HOME))
      assertEquals("Initial ETag fetch failed: ${resReval1.errorMessage}", OperationStatusData.APPLIED, resReval1.status)
      assertEquals(1, reval200Hits.get())

      val resReval2 = engine.applyDirect(urlRequest("${server.baseUrl}/reval-etag.jpg", WallpaperTargetData.LOCK))
      assertEquals("304 revalidation apply failed: ${resReval2.errorMessage}", OperationStatusData.APPLIED, resReval2.status)
      assertTrue("Expected server to receive conditional 304 request", reval304Hits.get() >= 1)

      // 4. Max allowed HTTPS redirect hops succeed
      val resHopOk = engine.applyDirect(urlRequest("${server.baseUrl}/hop-ok/0", WallpaperTargetData.HOME))
      assertEquals("$maxHops-hop redirect should succeed: ${resHopOk.errorMessage}", OperationStatusData.APPLIED, resHopOk.status)

      // 5. Exceeding max redirect hops fails
      val resHopFail = engine.applyDirect(urlRequest("${server.baseUrl}/hop-too-many/0", WallpaperTargetData.HOME))
      assertEquals("${maxHops + 1}-hop redirect must fail", OperationStatusData.FAILED, resHopFail.status)

      // 6. HTTPS -> HTTP downgrade redirect fails
      val resDowngrade = engine.applyDirect(urlRequest("${server.baseUrl}/downgrade.jpg", WallpaperTargetData.HOME))
      assertEquals("HTTPS->HTTP downgrade must fail", OperationStatusData.FAILED, resDowngrade.status)
    }
  }

  @Test
  fun prewarmAndDiskCacheSurviveMemoryTrim() {
    val engine = StaticWallpaperEngine(context)
    val pigeon = PigeonApiImpl(context)
    try {
      val req = StaticWallpaperRequestData(
        source = WallpaperSourceData(kind = WallpaperSourceKindData.FILE_PATH, filePath = largePhotoFile.absolutePath),
        target = WallpaperTargetData.HOME,
        scaleMode = WallpaperScaleModeData.CENTER_CROP,
        strategy = WallpaperApplyStrategyData.DIRECT,
      )
      val prewarmed = awaitPigeon<Boolean> { cb -> pigeon.prewarmWallpaper(req, cb) }
      assertTrue("prewarmWallpaper must return true for valid local image", prewarmed)

      // Wait briefly for the async prepared-stream disk writer to flush to aw_prepared_cache
      val prepDir = File(context.applicationContext.cacheDir, "aw_prepared_cache")
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
      while (System.nanoTime() < deadline) {
        val bins = prepDir.listFiles { f -> f.isFile && f.name.endsWith(".bin") }
        if (bins != null && bins.isNotEmpty()) break
        Thread.sleep(25)
      }
      val persistedBins = prepDir.listFiles { f -> f.isFile && f.name.endsWith(".bin") }.orEmpty()
      assertTrue("Expected prepared stream to persist on disk", persistedBins.isNotEmpty())

      // Evict all RAM caches (simulating extreme trim / cold RAM) and verify disk cache serves apply cleanly
      WallpaperFastCache.evictMemoryCaches()
      val fp = WallpaperFastCache.sourceFingerprint(context, req.source!!)
      assertNotNull(fp)
      val prepKey = "$fp|${displayW}x${displayH}|${WallpaperScaleModeData.CENTER_CROP.name}"
      val reloadedFromDisk = WallpaperFastCache.getPreparedStream(context, prepKey)
      assertNotNull("Prepared stream must reload cleanly from disk after RAM eviction", reloadedFromDisk)

      val applyRes = engine.applyDirect(req)
      assertEquals(OperationStatusData.APPLIED, applyRes.status)
    } finally {
      pigeon.shutdown()
    }
  }

  @Test
  fun concurrentTwelveThreadTortureHammer() {
    val jpegBytes = exactJpegFile.readBytes()
    HostileHttpsServer { req ->
      if (req.path == "/hammer.jpg") {
        ServerAction.Response(
          status = 200,
          reason = "OK",
          contentType = "image/jpeg",
          body = jpegBytes,
          headers = mapOf("Cache-Control" to "public, max-age=300"),
        )
      } else {
        ServerAction.Response(404, "Not Found", "text/plain", ByteArray(0))
      }
    }.use { server ->
      val pigeon = PigeonApiImpl(context)
      val pool = Executors.newFixedThreadPool(12)
      val startGate = CountDownLatch(1)
      val failure = AtomicReference<Throwable?>()
      try {
        val futures = (0 until 12).map { threadId ->
          pool.submit {
            try {
              assertTrue(startGate.await(10, TimeUnit.SECONDS))
              for (round in 0 until 3) {
                when (threadId % 6) {
                  0 -> {
                    val req = StaticWallpaperRequestData(
                      source = WallpaperSourceData(
                        kind = WallpaperSourceKindData.FILE_PATH,
                        filePath = if (round % 2 == 0) exactJpegFile.absolutePath else exactOpaquePngFile.absolutePath,
                      ),
                      target = WallpaperTargetData.HOME,
                      scaleMode = WallpaperScaleModeData.CENTER_CROP,
                      strategy = WallpaperApplyStrategyData.DIRECT,
                    )
                    val res = awaitPigeon<OperationResultData> { cb -> pigeon.applyWallpaper(req, cb) }
                    assertEquals(OperationStatusData.APPLIED, res.status)
                  }
                  1 -> {
                    val req = urlRequest("${server.baseUrl}/hammer.jpg", WallpaperTargetData.HOME)
                    val ok = awaitPigeon<Boolean> { cb -> pigeon.prewarmWallpaper(req, cb) }
                    assertTrue(ok)
                  }
                  2 -> {
                    val ok = awaitPigeon<Boolean> { cb ->
                      pigeon.downloadWallpaper("${server.baseUrl}/hammer.jpg", cb)
                    }
                    assertTrue(ok)
                  }
                  3 -> {
                    val caps = awaitPigeon<WallpaperCapabilitiesData> { cb -> pigeon.getCapabilities(cb) }
                    assertEquals(true, caps.supportsStaticWallpaper)
                  }
                  4 -> {
                    val rotStatus = awaitPigeon<WallpaperRotationStatusData> { cb ->
                      pigeon.getWallpaperRotationStatus(cb)
                    }
                    assertNotNull(rotStatus)
                  }
                  else -> {
                    val dailyStatus = awaitPigeon<DailyScheduleStatusData> { cb ->
                      pigeon.getDailyScheduleStatus(cb)
                    }
                    assertNotNull(dailyStatus)
                  }
                }
              }
            } catch (t: Throwable) {
              failure.compareAndSet(null, t)
            }
          }
        }
        startGate.countDown()
        futures.forEach { it.get(90, TimeUnit.SECONDS) }
        failure.get()?.let { throw AssertionError("12-thread torture hammer failed", it) }

        // Final sanity apply confirms healthy post-hammer state
        val finalRes = awaitPigeon<OperationResultData> { cb ->
          pigeon.applyWallpaper(
            StaticWallpaperRequestData(
              source = WallpaperSourceData(kind = WallpaperSourceKindData.FILE_PATH, filePath = exactJpegFile.absolutePath),
              target = WallpaperTargetData.HOME,
              scaleMode = WallpaperScaleModeData.CENTER_CROP,
              strategy = WallpaperApplyStrategyData.DIRECT,
            ),
            cb,
          )
        }
        assertEquals(OperationStatusData.APPLIED, finalRes.status)
      } finally {
        pool.shutdownNow()
        pigeon.shutdown()
      }
    }
  }

  @Test
  fun rotationAndDailyScheduleReliability() {
    val rotFiles = (0 until 4).map { idx ->
      File(workDir, "rot_$idx.jpg").also { file ->
        generateImage(file, displayW, displayH, seed = 300 + idx, format = Bitmap.CompressFormat.JPEG, quality = 88, withAlpha = false)
      }
    }
    val rotConfig = WallpaperRotationConfigData(
      sources = rotFiles.map { RotationSourceData(source = it.absolutePath, sourceType = RotationSourceTypeData.FILE) },
      target = WallpaperTargetData.HOME,
      intervalMinutes = 60,
      enableIntervalTrigger = true,
      enableChargingTrigger = false,
      enableTimeOfDayTrigger = false,
      activeHoursStart = 0,
      activeHoursEnd = 23,
      orderType = RotationOrderData.SEQUENTIAL,
    )
    val rotStore = WallpaperRotationStore(context)
    val rotEngine = WallpaperRotationEngine(context, rotStore)

    // Start -> rotateNow -> status -> stop -> restart
    assertEquals(RotationStartResult.STARTED, rotEngine.startRotation(rotConfig))
    assertTrue(rotEngine.applyNextWallpaper())
    val statusRunning = rotStore.getStatusData()
    assertEquals(true, statusRunning.isRunning)
    assertEquals(4L, statusRunning.cachedCount)

    assertTrue(WallpaperRotationRunner.stop(context))
    assertEquals(false, rotStore.getStatusData().isRunning)

    assertEquals(RotationStartResult.STARTED, rotEngine.startRotation(rotConfig))
    assertEquals(4L, rotStore.getStatusData().cachedCount)
    assertTrue(WallpaperRotationRunner.stop(context))

    // Daily schedule: start -> fail-fast preserves running state -> 0-byte cache file detection
    val dailyEntries = (0 until 4).map { idx ->
      DailyScheduleEntryData(
        minuteOfDay = (idx * 360).toLong(),
        source = RotationSourceData(source = rotFiles[idx].absolutePath, sourceType = RotationSourceTypeData.FILE),
      )
    }
    assertTrue(
      DailyScheduleRunner.start(
        context,
        DailyScheduleRequestData(entries = dailyEntries, target = WallpaperTargetData.HOME),
      ),
    )
    assertEquals(WallpaperScheduleModeData.DAILY_SCHEDULE, DailyScheduleRunner.status(context).mode)
    assertEquals(4L, DailyScheduleRunner.status(context).entryCount)

    // Fail-fast on missing file must return false AND preserve the running schedule!
    val badEntries = listOf(
      DailyScheduleEntryData(
        minuteOfDay = 0L,
        source = RotationSourceData(
          source = File(workDir, "missing_daily.jpg").absolutePath,
          sourceType = RotationSourceTypeData.FILE,
        ),
      ),
    ) + dailyEntries.drop(1)
    assertFalse(
      DailyScheduleRunner.start(
        context,
        DailyScheduleRequestData(entries = badEntries, target = WallpaperTargetData.HOME),
      ),
    )
    val preserved = DailyScheduleRunner.status(context)
    assertEquals(WallpaperScheduleModeData.DAILY_SCHEDULE, preserved.mode)
    assertEquals(4L, preserved.entryCount)

    // Corrupt a cached daily schedule file to 0 bytes (recreate so dir mtime updates) and verify detection
    val storedSchedule = DailyScheduleStore(context).getSchedule()
    assertNotNull(storedSchedule)
    val victim = File(storedSchedule!!.entries[0].path)
    assertTrue(victim.delete())
    assertTrue(victim.createNewFile())
    assertEquals(0L, victim.length())

    val corruptApply = DailyScheduleRunner.applyCurrent(context)
    assertEquals(
      "0-byte corrupt cache file must be detected as FAILED",
      DailyScheduleApplyOutcomeData.FAILED,
      corruptApply.outcome,
    )
    assertTrue(DailyScheduleRunner.stop(context))
  }

  @Test
  fun videoAndOpenGlReliability() {
    // 1. Video: active->pending re-apply across CENTER_CROP / FIT_CENTER + corrupt MP4 preserves active
    val videoDir = File(workDir, "video_reliability").apply { mkdirs() }
    val videoRepo = VideoWallpaperRepository(videoDir)

    videoRepo.preparePending(validMp4File)
    videoRepo.promotePending(VideoWallpaperScaleMode.CENTER_CROP)
    assertEquals(VideoWallpaperScaleMode.CENTER_CROP, videoRepo.activeScaleMode())
    val activeLen = videoRepo.activeFile.length()
    assertTrue(activeLen > 0L)

    // Re-prepare active video (exercises active->pending hardlink fast path) and switch scale mode
    videoRepo.preparePending(validMp4File)
    videoRepo.promotePending(VideoWallpaperScaleMode.FIT_CENTER)
    assertEquals(VideoWallpaperScaleMode.FIT_CENTER, videoRepo.activeScaleMode())
    assertEquals(activeLen, videoRepo.activeFile.length())

    // Corrupt MP4 must fail validation and leave active video + scale mode untouched
    val corruptMp4 = File(workDir, "corrupt_video.mp4").apply {
      writeBytes(ByteArray(4096) { (it * 13).toByte() })
    }
    var threwValidation = false
    try {
      videoRepo.preparePending(corruptMp4)
    } catch (_: VideoMetadataValidationException) {
      threwValidation = true
    }
    assertTrue("Corrupt MP4 must throw VideoMetadataValidationException", threwValidation)
    assertTrue(videoRepo.activeFile.isFile)
    assertEquals(activeLen, videoRepo.activeFile.length())
    assertEquals(VideoWallpaperScaleMode.FIT_CENTER, videoRepo.activeScaleMode())

    // 2. OpenGL: invalid shader rejected cleanly
    val invalidShader = "precision mediump float; void not_main() { gl_FragColor = vec4(1.0); }"
    val invalidValidation = ShaderProgramValidator.validate(invalidShader, emptyList(), 30L, true)
    assertFalse(invalidValidation.isValid)
    val invalidStage = OpenGlLiveWallpaper.stageConfiguration(
      context,
      OpenGlWallpaperConfiguration(fragmentShader = invalidShader, frameRate = 30),
    )
    assertTrue(invalidStage is OpenGlConfigurationStageResult.Rejected)

    // 3. OpenGL: valid textured shader stages and survives 20 rapid attach/render/detach cycles
    val glConfig = OpenGlWallpaperConfiguration(
      fragmentShader = validTexturedShader,
      textures = listOf(GlTextureSource.FilePath(texture512File.absolutePath)),
      frameRate = 60,
      contentTag = "reliability-gl",
    )
    val staged = OpenGlLiveWallpaper.stageConfiguration(context, glConfig)
    assertTrue("Valid textured shader should stage cleanly", staged is OpenGlConfigurationStageResult.Prepared)
    (staged as OpenGlConfigurationStageResult.Prepared).configuration.close()

    for (cycle in 0 until 20) {
      val st = SurfaceTexture(cycle).apply { setDefaultBufferSize(128, 128) }
      val surface = Surface(st)
      val renderer = GlRenderer(context, glConfig)
      try {
        assertEquals(GlRenderer.Result.Success, renderer.attachSurface(surface, 128, 128))
        val frameState = GlRenderer.FrameState(cycle * 0.05f, 128, 128, 0.5f, 0.5f, 0.5f, 0.5f, 0f, 0f)
        assertEquals(GlRenderer.Result.Success, renderer.render(frameState))
      } finally {
        renderer.release()
        surface.release()
        st.release()
      }
    }
  }

  private fun urlRequest(url: String, target: WallpaperTargetData): StaticWallpaperRequestData =
    StaticWallpaperRequestData(
      source = WallpaperSourceData(kind = WallpaperSourceKindData.URL, url = url),
      target = target,
      scaleMode = WallpaperScaleModeData.CENTER_CROP,
      strategy = WallpaperApplyStrategyData.DIRECT,
    )

  private fun insertIntoMediaStore(jpegBytes: ByteArray, displayName: String): Uri? {
    val values = ContentValues().apply {
      put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
      put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        put(MediaStore.Images.Media.IS_PENDING, 1)
      }
    }
    val resolver = context.contentResolver
    val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return null
    return try {
      resolver.openOutputStream(uri)?.use { out ->
        out.write(jpegBytes)
        out.flush()
      } ?: fail("Unable to open MediaStore output stream")
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        val ready = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
        resolver.update(uri, ready, null, null)
      }
      uri
    } catch (t: Throwable) {
      runCatching { resolver.delete(uri, null, null) }
      throw t
    }
  }

  private fun <T> awaitPigeon(invoke: ((Result<T>) -> Unit) -> Unit): T {
    val latch = CountDownLatch(1)
    val ref = AtomicReference<Result<T>>()
    invoke { res ->
      ref.set(res)
      latch.countDown()
    }
    assertTrue("Pigeon callback timed out", latch.await(60, TimeUnit.SECONDS))
    return ref.get().getOrThrow()
  }

  private fun generateImage(
    file: File,
    width: Int,
    height: Int,
    seed: Int,
    format: Bitmap.CompressFormat,
    quality: Int,
    withAlpha: Boolean,
  ) {
    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
      val canvas = Canvas(bmp)
      if (withAlpha) {
        canvas.drawColor(Color.TRANSPARENT)
        val semi = Paint().apply { color = Color.argb(140, (seed * 67) % 255, 160, 220) }
        canvas.drawRect(0f, 0f, width.toFloat(), height * 0.75f, semi)
      } else {
        val c1 = Color.rgb((seed * 53) % 255, (seed * 97) % 255, (seed * 193) % 255)
        val c2 = Color.rgb((seed * 131) % 255, (seed * 41) % 255, (seed * 73) % 255)
        val paint = Paint().apply {
          shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(), c1, c2, Shader.TileMode.CLAMP)
        }
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
        bmp.setHasAlpha(false)
      }
      FileOutputStream(file).buffered(64 * 1024).use { out ->
        assertTrue(bmp.compress(format, quality, out))
      }
    } finally {
      bmp.recycle()
    }
  }

  private fun generateSyntheticMp4(outFile: File, width: Int, height: Int, frameCount: Int) {
    val mime = MediaFormat.MIMETYPE_VIDEO_AVC
    val format = MediaFormat.createVideoFormat(mime, width, height).apply {
      setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
      setInteger(MediaFormat.KEY_BIT_RATE, 400_000)
      setInteger(MediaFormat.KEY_FRAME_RATE, 15)
      setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
    }
    val codec = MediaCodec.createEncoderByType(mime)
    val muxer = MediaMuxer(outFile.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    var trackIndex = -1
    var muxerStarted = false
    val frameSize = width * height * 3 / 2
    val yuv = ByteArray(frameSize) { ((it * 7) and 0xFF).toByte() }
    val info = MediaCodec.BufferInfo()
    try {
      codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
      codec.start()
      var inputDone = false
      var sentFrames = 0
      var outputDone = false
      while (!outputDone) {
        if (!inputDone) {
          val inIdx = codec.dequeueInputBuffer(10_000L)
          if (inIdx >= 0) {
            val buf = codec.getInputBuffer(inIdx)!!
            buf.clear()
            if (sentFrames < frameCount) {
              yuv[0] = (sentFrames * 13).toByte()
              buf.put(yuv, 0, minOf(yuv.size, buf.remaining()))
              val pts = sentFrames * 1_000_000L / 15L
              codec.queueInputBuffer(inIdx, 0, minOf(yuv.size, buf.capacity()), pts, 0)
              sentFrames++
            } else {
              codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
              inputDone = true
            }
          }
        }
        val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
        when {
          outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
            trackIndex = muxer.addTrack(codec.outputFormat)
            muxer.start()
            muxerStarted = true
          }
          outIdx >= 0 -> {
            val outBuf = codec.getOutputBuffer(outIdx)!!
            if (info.size > 0 && (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) == 0 && muxerStarted) {
              outBuf.position(info.offset)
              outBuf.limit(info.offset + info.size)
              muxer.writeSampleData(trackIndex, outBuf, info)
            }
            codec.releaseOutputBuffer(outIdx, false)
            if ((info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) {
              outputDone = true
            }
          }
        }
      }
    } finally {
      runCatching { codec.stop() }
      runCatching { codec.release() }
      if (muxerStarted) runCatching { muxer.stop() }
      runCatching { muxer.release() }
    }
  }

  private class IncomingRequest(
    val path: String,
    val headers: Map<String, String>,
  )

  private sealed class ServerAction {
    class Response(
      val status: Int,
      val reason: String,
      val contentType: String?,
      val body: ByteArray,
      val headers: Map<String, String> = emptyMap(),
    ) : ServerAction()

    object CloseAbruptly : ServerAction()
  }

  private class HostileHttpsServer(
    private val handler: (IncomingRequest) -> ServerAction,
  ) : AutoCloseable {
    private val prevFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
    private val prevVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
    private val running = AtomicBoolean(true)
    private val pool = Executors.newCachedThreadPool()
    private val serverSocket: SSLServerSocket
    val baseUrl: String

    init {
      val p12Bytes = Base64.decode(TEST_P12_BASE64, Base64.DEFAULT)
      val pass = "benchpass".toCharArray()
      val ks = KeyStore.getInstance("PKCS12").apply {
        load(ByteArrayInputStream(p12Bytes), pass)
      }
      val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
        init(ks, pass)
      }
      val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply {
        init(ks)
      }
      val sslContext = SSLContext.getInstance("TLS").apply {
        init(kmf.keyManagers, tmf.trustManagers, null)
      }
      HttpsURLConnection.setDefaultSSLSocketFactory(sslContext.socketFactory)
      HttpsURLConnection.setDefaultHostnameVerifier { host, _ -> host == "127.0.0.1" || host == "localhost" }

      serverSocket = sslContext.serverSocketFactory
        .createServerSocket(0, 32, InetAddress.getByName("127.0.0.1")) as SSLServerSocket
      baseUrl = "https://127.0.0.1:${serverSocket.localPort}"

      pool.execute {
        while (running.get()) {
          val client = try {
            serverSocket.accept() as SSLSocket
          } catch (_: Exception) {
            break
          }
          pool.execute { handleClient(client) }
        }
      }
    }

    private fun handleClient(socket: SSLSocket) {
      socket.use { s ->
        s.soTimeout = 5_000
        val input = BufferedInputStream(s.inputStream, 8192)
        val output = BufferedOutputStream(s.outputStream, 65536)
        while (running.get()) {
          val requestLine = readAsciiLine(input) ?: break
          if (requestLine.isEmpty()) continue
          val parts = requestLine.split(' ')
          val path = if (parts.size >= 2) parts[1] else "/"
          val reqHeaders = HashMap<String, String>()
          while (true) {
            val line = readAsciiLine(input) ?: return
            if (line.isEmpty()) break
            val colon = line.indexOf(':')
            if (colon > 0) {
              reqHeaders[line.substring(0, colon).trim().lowercase()] = line.substring(colon + 1).trim()
            }
          }
          when (val action = handler(IncomingRequest(path, reqHeaders))) {
            is ServerAction.CloseAbruptly -> {
              // Close immediately without writing any response headers -> triggers EOFException
              return
            }
            is ServerAction.Response -> {
              val headerBuf = ByteArrayOutputStream()
              val sb = StringBuilder()
              sb.append("HTTP/1.1 ").append(action.status).append(' ').append(action.reason).append("\r\n")
              if (action.contentType != null) {
                sb.append("Content-Type: ").append(action.contentType).append("\r\n")
              }
              if (action.status != 304) {
                sb.append("Content-Length: ").append(action.body.size).append("\r\n")
              }
              for ((k, v) in action.headers) {
                sb.append(k).append(": ").append(v).append("\r\n")
              }
              sb.append("Connection: close\r\n\r\n")
              headerBuf.write(sb.toString().toByteArray(Charsets.US_ASCII))
              try {
                output.write(headerBuf.toByteArray())
                if (action.status != 304 && action.body.isNotEmpty()) {
                  output.write(action.body)
                }
                output.flush()
              } catch (_: Exception) {
                return
              }
              return
            }
          }
        }
      }
    }

    private fun readAsciiLine(input: BufferedInputStream): String? {
      val sb = StringBuilder()
      while (true) {
        val b = try {
          input.read()
        } catch (_: Exception) {
          return null
        }
        if (b < 0) return if (sb.isEmpty()) null else sb.toString()
        if (b == '\n'.code) break
        if (b != '\r'.code) sb.append(b.toChar())
      }
      return sb.toString()
    }

    override fun close() {
      running.set(false)
      runCatching { serverSocket.close() }
      pool.shutdownNow()
      HttpsURLConnection.setDefaultSSLSocketFactory(prevFactory)
      HttpsURLConnection.setDefaultHostnameVerifier(prevVerifier)
    }
  }

  companion object {
    private const val TEST_P12_BASE64 =
      "MIIKEgIBAzCCCbwGCSqGSIb3DQEHAaCCCa0EggmpMIIJpTCCBawGCSqGSIb3DQEHAaCCBZ0EggWZMIIFlTCCBZEGCyqGSIb3DQEMCgECoIIFQDCCBTwwZgYJKoZIhvcNAQUNMFkwOAYJKoZIhvcNAQUMMCsEFNeMCKxxgeOWi7KVFGVNcLz4poZjAgInEAIBIDAMBggqhkiG9w0CCQUAMB0GCWCGSAFlAwQBKgQQBPg+Qp3h14SRYfF7pcsbpASCBNBu6W8WCdKmQboJ5o6/k9m012eTwpQuvgeiG1yOgnSoKZtv12Wqpl04CQin0AOZ2VSOz/ud7KbrKlGr0kLR3nvRMEuwFgJl9J+VVibJXwyp2ePZUpQjYPtN93V16aa36qGpOYkjhIwlZ0j4wKMvMExM90tT6zp5dUfqQWixZQpKjbKbCBuWTr7+zeCPKwpd88yh4S5QZ0gAjff8m9Oe+zU7JMKCC14N26Bae8jZR8nze5rpyMBSu9Ydbld0zR2vPBRdMBvTZQ2Ntdvq6FDifksV1JP0bSKVfMHkhJuGCLWBDu5z3wkx3ewU8KBmige38qVm8lH3Nj9HWGXDo3ZwnbsrBTytFKFZ51uzlx0mHMI2zNI1vOAckYxCF2gEwkEjDKursR3kAqcMipiRsr4R1A+DBPR8+UgyIRaN63ICG72iPi0OAB07SETQyutrXYXoYZd9ReqBGuPs4+G1SJN1pj2tqTzvMigOfqIv9xu8smgY86Wa5tIgbIAMl+IJRZop2lzpupkqRD3c9ZpkRH/3w32kCpevQI4nf80uLpdG0s4H6sDcMEkExpwiPKyFNnf/ulAj2vXwFwE3gEkyhnGHgz5a2l9IQPgCFDu2WE6fzQKb+nqWqmfyrfSjYJWfivm4rdLwkJTZqlseeV0ZpWe/AKIHI51zFyYUs82MDM/7SHBYlO+eovkR4q57axTNHY3FpRKRHF9WZIMNS8ABJAHwwN0gtmpxKimmIiHNNkImTFP1IlDeTuD1HtBVhIoAnMiNiyvIQB3UykR4ss6kHnCE/s3PwKxWWsAodnOfaVJc7ZceVjfc0vUoQE/Fo89BVgZQ9RovPuzwy/8GDJVo05mjxrlMgFbXBcAFItpxFthE9NdXFTxWuCke5n1VA/Fm564MPkYy6vOnuitZsh4okZctbZQcsAH0lcIcxbHILTGS+syTqtAhGBQ37yyzjrg7C03xIoTM2y5huKReHXcCA89ZjSpvINvlgWZTYRut5ycevOFhUq4jBKlB1eqzqEsam9aFQrAY4SPs+oLViwUKEV5DEbiGXbvN29VjW6+BdcY67T0+TEVZG0PWHpl0abKprYEybJCp2RhVyPamqgTPvGvMO8sT8vjOTW7NJZSb62T77mR53dYwV0C/5S3Pc0+0xl019JGN+EdqOXo4W+zSzNQWo2fKBW/NcE2Gu79wlCwUL0UisfypE8zH5dIz/chgBVWu8IwxvBD7MA02gtC83vjFIo1GVqbdpIhrbHj26Xg/Pm1WDc+VPcnUyc6cnEvrjxE06q6HlebQhkXjKGiv6/Md50qtGULuWzHBLSaW0LgZj1KwZ9aqNDCtVrFJQXA7OztgYYQbAN0jB9+6TXP3v70Wj1+kAU787EbinsFfH2wYjg7ddncA4HtwCNNx602WTd4tlLCZtoBXr2ntOEg5iePld+C2j0q1yebBjAFpMLfheDgtGLRYDchrckr0aKMPwtjh8laqTQhQsICKaqJe+jXz3yV74mNyz3kFlN02W6qdSTs9QQADfyyla5tRJR9afOo4041Z+DI8GxNwwzOKA7NOBSfEEi2pgG5rhOMk+z6E2xOvufoJlG1TOVvRoe5bsJjpefbHDh5PpGLTRk/Xa+AnjtV2wO1/1I0a2q1W4gmydLjtJjE+MBkGCSqGSIb3DQEJFDEMHgoAYgBlAG4AYwBoMCEGCSqGSIb3DQEJFTEUBBJUaW1lIDE3OTc2MDk0NjUwNDUwggPxBgkqhkiG9w0BBwagggPiMIID3gIBADCCA9cGCSqGSIb3DQEHATBmBgkqhkiG9w0BBQ0wWTA4BgkqhkiG9w0BBQwwKwQUG9JZC8+s/tOtURqqEEYKbplchlwCAicQAgEgMAwGCCqGSIb3DQIJBQAwHQYJYIZIAWUDBAEqBBCuKNDYl7ylX50jpJ6mEJoxgIIDYDztJS6vGgOBIWlzOo5pQJbhlNllCF6umTLXlnepqcwXLrl2Aie8Yu9PKH4wYSm2qdOlzKpu3uWjKb2KQJbNC/EbczHbl5/yt3LRoB100M7Q8PL7GUYtST0XZ2Cu3o+VLKxKzNZhatYraCsRTUAOgt8SC78l2e/eM+lh7SzF6Unetk5zbWCORJMhI4kjBHxEUfoYD9NHUYJmHSCmBGzgCjq26NLVddYcZZYB6tHYsUleQ53o8RGasFUtfQbzphyLdxYxZKmNIptCz6Db94DjuluYxO4WQTRzPI07kePCIIWR5Xx+IHuQMsLZb8CRJ7fCiZjqO/FPYQrMdfWHXbiZ3PsaCT1j9Irj94CEopvnnvoTH4moTyWc5xOMMcXyWDk7rtWYv9kZ5EC0mzP56bucZ8Ujs47XMP0jgJk92DjPnPXGe0+538cP6gf3cpf7HMvc+pG220sdoWMH4kj2JCOVnI/x6ovdRURrJygmEybZJnpNyKx5W1b6fLVw4M4svYKgqOwzsuvPsmO2BhfNqeoQID2sD7LaR54jrf64S7nDgdj8gXqbauLsQEBj8hlVBByUr5HuJbaAeV6QMORRpZZb4nwebLHdngyBp1hobetjLtMSBQyiBe4copDeKWvBkynAQ3r+PVgndOgtYtGVe9F+Z2fNPiw5QvapAm3xg9jx8iGlL1CPKTXG5m6Zt4dc/ijJYv/bOEML7pyYjCmNQ8A9CtWDVXDjqJt6LECs6+1rz+1EdO4he1S9IH9PZaC5DBwjrcyTvtMCDPZYZklol3nTu87+wlD3pLWp0oCyD0GtnYUMcZHB1h1CHqSx0HJpfX77HMFf3Vj+95Z8jbcIquvmUibAmX//JL1pW/JMtEVwvlvXCtr2d9KzyeSl0EOY+Jd3RDaNrL9VLC2un62Bg6r34RgyrL5DJ+9pPyRHnxl1esuX3ZBs3rJkIxCj+BaqocJag4QTC0+iVlU7J0Phz9QmwImtAT4OYjeFTI2vxG3vKgyPE8SJfOqExGkDZvmNI9kfqaTNIN3mXcyhS9FWL7uGEEe8SH4wmQuoAMquOn8seAfn1+EkeaRK5TWgg0t1cd9ru7kh4sK7mOjAFSEBjhM66YurfGq+qM88oqWYoSTVv6XIFA5GcLf7inSOXJlW/kfekjBNMDEwDQYJYIZIAWUDBAIBBQAEIKYa9xeqhOWgSI3cjpacv5jxKEb0/65RL6buDNi2e+fmBBRrPrBnjOEcF3vUVjE6OIU7W98FTAICJxA="
  }
}
