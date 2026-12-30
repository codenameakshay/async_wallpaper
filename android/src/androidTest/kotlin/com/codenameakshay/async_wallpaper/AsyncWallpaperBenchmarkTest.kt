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
import android.util.Log
import android.view.Surface
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.InetAddress
import java.nio.ByteBuffer
import java.security.KeyStore
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManagerFactory
import kotlin.math.roundToInt
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Comprehensive on-device Android benchmark suite for async_wallpaper.
 *
 * Exercises every real subsystem (WallpaperManager, ImageDecoder/BitmapFactory, ExifInterface,
 * BitmapTransformer, MediaStore/Download validation, MediaMetadataRetriever/VideoWallpaperRepository,
 * EGL/GLES20 shader check & render loop, OpenGL texture upload & store, WallpaperRotationEngine,
 * DailyScheduleRunner, DailyScheduleMath, AndroidCapabilities, and PigeonApiImpl).
 */
@RunWith(AndroidJUnit4::class)
class AsyncWallpaperBenchmarkTest {
  private lateinit var context: Context
  private lateinit var benchDir: File

  private lateinit var jpeg12MpExif90Files: List<File>
  private lateinit var jpeg4kFiles: List<File>
  private lateinit var jpegExactDisplayFiles: List<File>
  private lateinit var pngExactDisplayFiles: List<File>
  private lateinit var jpeg4kBytes: ByteArray
  private lateinit var texture2048File: File
  private lateinit var sampleMp4File: File
  private lateinit var largeMp4File: File

  private val simpleShader = """
    precision mediump float;
    uniform float u_time;
    uniform vec2 u_resolution;
    varying vec2 v_uv;
    void main() {
      vec3 col = 0.5 + 0.5 * cos(u_time + v_uv.xyx + vec3(0.0, 2.0, 4.0));
      gl_FragColor = vec4(col, 1.0);
    }
  """.trimIndent()

  private val texturedShader = """
    precision mediump float;
    uniform float u_time;
    uniform vec2 u_resolution;
    uniform vec2 u_touch;
    uniform vec2 u_offset;
    uniform vec2 u_tilt;
    uniform sampler2D u_texture0;
    varying vec2 v_uv;
    void main() {
      vec2 uv = v_uv + 0.01 * sin(u_time + u_touch + u_offset + u_tilt);
      gl_FragColor = texture2D(u_texture0, uv);
    }
  """.trimIndent()

  private val largeShader16Kb: String by lazy {
    buildLargeShader16Kb(variant = null)
  }

  private val uniqueShaders16Kb: List<String> by lazy {
    (0 until 10).map { idx -> buildLargeShader16Kb(variant = idx) }
  }

  private fun buildLargeShader16Kb(variant: Int?): String {
    val prefix = if (variant == null) "helper" else "helper_u${variant}"
    val headerTag = if (variant == null) "shader benchmark" else "unique shader benchmark variant $variant"
    val sb = StringBuilder(17000)
    sb.append("precision mediump float;\n")
    sb.append("uniform float u_time;\nuniform vec2 u_resolution;\nvarying vec2 v_uv;\n")
    sb.append("// Header comment block for $headerTag\n")
    for (i in 0 until 240) {
      sb.append("/* block comment $i */ float ${prefix}_$i(float x) { return sin(x * ${(i % 7) + 1}.0) * 0.001; }\n")
    }
    sb.append("void main() {\n  float acc = 0.0;\n")
    for (i in 0 until 40) {
      sb.append("  acc += ${prefix}_$i(u_time + v_uv.x);\n")
    }
    sb.append("  gl_FragColor = vec4(v_uv.x + acc, v_uv.y, 0.5, 1.0);\n}\n")
    return sb.toString()
  }

  @Before
  fun setUp() {
    context = InstrumentationRegistry.getInstrumentation().targetContext
    benchDir = File(context.cacheDir, "async_wallpaper_benchmarks").apply {
      deleteRecursively()
      mkdirs()
    }

    val (displayW, displayH) = BitmapTransformer.wallpaperCanvasSize(context)
    Log.i(TAG, "Device display canvas: ${displayW}x${displayH}, SDK=${android.os.Build.VERSION.SDK_INT}")

    // Create deterministic realistic photographic-like gradient+noise images
    jpeg12MpExif90Files = (0 until 6).map { idx ->
      val file = File(benchDir, "photo_12mp_exif90_$idx.jpg")
      generateJpeg(file, 4000, 3000, seed = idx + 1, quality = 90)
      ExifInterface(file.absolutePath).apply {
        setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString())
        saveAttributes()
      }
      file
    }

    jpeg4kFiles = (0 until 24).map { idx ->
      val file = File(benchDir, "wallpaper_4k_$idx.jpg")
      generateJpeg(file, 3840, 2160, seed = 100 + idx, quality = 88)
      file
    }

    jpegExactDisplayFiles = (0 until 12).map { idx ->
      val file = File(benchDir, "wallpaper_exact_$idx.jpg")
      generateJpeg(file, displayW, displayH, seed = 200 + idx, quality = 92)
      file
    }

    pngExactDisplayFiles = (0 until 3).map { idx ->
      val file = File(benchDir, "wallpaper_exact_$idx.png")
      generatePng(file, displayW, displayH, seed = 250 + idx)
      file
    }

    jpeg4kBytes = jpeg4kFiles[0].readBytes()

    texture2048File = File(benchDir, "texture_2048.jpg")
    generateJpeg(texture2048File, 2048, 2048, seed = 300, quality = 90)

    sampleMp4File = File(benchDir, "sample_video.mp4")
    generateSyntheticMp4(sampleMp4File, width = 320, height = 240, frameCount = 15)

    // Create a ~10 MiB valid MP4 by padding a free-space box ('free') at the end of a valid MP4
    // so MediaMetadataRetriever validates it cleanly while exercising multi-megabyte file I/O.
    largeMp4File = File(benchDir, "large_10mb_video.mp4")
    createPaddedValidMp4(sampleMp4File, largeMp4File, targetBytes = 10 * 1024 * 1024)
  }

  @Test
  fun runAllBenchmarks() {
    val results = linkedMapOf<String, BenchStats>()

    // 1. Capabilities (cold vs warm)
    results["capabilities_snapshot_cold"] = measureOnce {
      val cap = AndroidCapabilities.snapshot(context)
      assertTrue(cap.supportsStaticWallpaper == true)
    }
    results["capabilities_snapshot_warm"] = measure(iterations = 50, warmup = 5) {
      val cap = AndroidCapabilities.snapshot(context)
      assertTrue(cap.supportsStaticWallpaper == true)
    }

    // 2. Source Load + Transform (12MP EXIF-90 portrait camera photo)
    val loader = WallpaperSourceLoader(context)
    val (canvasW, canvasH) = BitmapTransformer.wallpaperCanvasSize(context)
    results["source_load_and_transform_12mp_exif"] = measure(iterations = 3, warmup = 0) { i ->
      val file = jpeg12MpExif90Files[i % jpeg12MpExif90Files.size]
      val bmp = loader.load(
        WallpaperSourceData(kind = WallpaperSourceKindData.FILE_PATH, filePath = file.absolutePath),
      )
      val out = BitmapTransformer.transform(bmp, WallpaperScaleModeData.CENTER_CROP, canvasW, canvasH)
      if (out !== bmp) bmp.recycle()
      out.recycle()
    }

    // 3. BitmapTransformer identity opaque fast path
    val exactBmp = android.graphics.BitmapFactory.decodeFile(jpegExactDisplayFiles[0].absolutePath)!!
    results["bitmap_transform_identity_opaque"] = measure(iterations = 20, warmup = 2) {
      val out = BitmapTransformer.transform(exactBmp, WallpaperScaleModeData.CENTER_CROP, canvasW, canvasH)
      if (out !== exactBmp) out.recycle()
    }
    exactBmp.recycle()

    // 4. Static Wallpaper Apply (real WallpaperManager!)
    val engine = StaticWallpaperEngine(context)

    // 4a. Cold unique 12MP EXIF-90 HOME
    results["static_apply_12mp_exif_home_cold"] = measure(iterations = 3, warmup = 0) { i ->
      val res = engine.applyDirect(
        StaticWallpaperRequestData(
          source = WallpaperSourceData(
            kind = WallpaperSourceKindData.FILE_PATH,
            filePath = jpeg12MpExif90Files[i].absolutePath,
          ),
          target = WallpaperTargetData.HOME,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        ),
      )
      assertEquals(OperationStatusData.APPLIED, res.status)
    }

    // 4b. Cold unique 12MP BOTH (Home + Lock)
    results["static_apply_12mp_both_cold"] = measure(iterations = 2, warmup = 0) { i ->
      val res = engine.applyDirect(
        StaticWallpaperRequestData(
          source = WallpaperSourceData(
            kind = WallpaperSourceKindData.FILE_PATH,
            filePath = jpeg12MpExif90Files[i + 1].absolutePath,
          ),
          target = WallpaperTargetData.BOTH,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        ),
      )
      assertEquals(OperationStatusData.APPLIED, res.status)
    }

    // 4c. Cold unique exact display size HOME
    results["static_apply_exact_display_home_cold"] = measure(iterations = 3, warmup = 0) { i ->
      val res = engine.applyDirect(
        StaticWallpaperRequestData(
          source = WallpaperSourceData(
            kind = WallpaperSourceKindData.FILE_PATH,
            filePath = jpegExactDisplayFiles[i].absolutePath,
          ),
          target = WallpaperTargetData.HOME,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        ),
      )
      assertEquals(OperationStatusData.APPLIED, res.status)
    }

    // 4d. Cold 4K BYTES HOME
    results["static_apply_bytes_4k_home_cold"] = measure(iterations = 2, warmup = 0) { i ->
      val uniqueBytes = jpeg4kFiles[i].readBytes()
      val res = engine.applyDirect(
        StaticWallpaperRequestData(
          source = WallpaperSourceData(
            kind = WallpaperSourceKindData.BYTES,
            bytes = uniqueBytes,
          ),
          target = WallpaperTargetData.HOME,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        ),
      )
      assertEquals(OperationStatusData.APPLIED, res.status)
    }

    // 4e. Warm / repeat apply of the exact same wallpaper (e.g. re-apply / already active)
    val warmReq = StaticWallpaperRequestData(
      source = WallpaperSourceData(
        kind = WallpaperSourceKindData.FILE_PATH,
        filePath = jpegExactDisplayFiles[3].absolutePath,
      ),
      target = WallpaperTargetData.HOME,
      scaleMode = WallpaperScaleModeData.CENTER_CROP,
      strategy = WallpaperApplyStrategyData.DIRECT,
    )
    assertEquals(OperationStatusData.APPLIED, engine.applyDirect(warmReq).status)
    results["static_apply_same_wallpaper_warm"] = measure(iterations = 10, warmup = 1) {
      val res = engine.applyDirect(warmReq)
      assertEquals(OperationStatusData.APPLIED, res.status)
    }

    // 4e2. Warm / repeat apply of the exact same wallpaper with target = BOTH
    val warmBothReq = StaticWallpaperRequestData(
      source = WallpaperSourceData(
        kind = WallpaperSourceKindData.FILE_PATH,
        filePath = jpegExactDisplayFiles[3].absolutePath,
      ),
      target = WallpaperTargetData.BOTH,
      scaleMode = WallpaperScaleModeData.CENTER_CROP,
      strategy = WallpaperApplyStrategyData.DIRECT,
    )
    assertEquals(OperationStatusData.APPLIED, engine.applyDirect(warmBothReq).status)
    results["static_apply_same_wallpaper_both_warm"] = measure(iterations = 10, warmup = 1) {
      val res = engine.applyDirect(warmBothReq)
      assertEquals(OperationStatusData.APPLIED, res.status)
    }

    // 4e3. Cold unique opaque exact-display-size PNGs to HOME
    results["static_apply_exact_png_home_cold"] = measure(iterations = 3, warmup = 0) { i ->
      val res = engine.applyDirect(
        StaticWallpaperRequestData(
          source = WallpaperSourceData(
            kind = WallpaperSourceKindData.FILE_PATH,
            filePath = pngExactDisplayFiles[i].absolutePath,
          ),
          target = WallpaperTargetData.HOME,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        ),
      )
      assertEquals(OperationStatusData.APPLIED, res.status)
    }

    // 4e4. Warm / repeat apply of the exact same 4K BYTES payload to HOME
    val warmBytesReq = StaticWallpaperRequestData(
      source = WallpaperSourceData(
        kind = WallpaperSourceKindData.BYTES,
        bytes = jpeg4kBytes,
      ),
      target = WallpaperTargetData.HOME,
      scaleMode = WallpaperScaleModeData.CENTER_CROP,
      strategy = WallpaperApplyStrategyData.DIRECT,
    )
    assertEquals(OperationStatusData.APPLIED, engine.applyDirect(warmBytesReq).status)
    results["static_apply_4k_bytes_repeat_warm"] = measure(iterations = 10, warmup = 1) {
      val res = engine.applyDirect(warmBytesReq)
      assertEquals(OperationStatusData.APPLIED, res.status)
    }

    // 4f. Warm Home -> Lock apply of same 12MP wallpaper (second target for same source)
    val homeThenLockFile = jpeg12MpExif90Files[3].absolutePath
    assertEquals(
      OperationStatusData.APPLIED,
      engine.applyDirect(
        StaticWallpaperRequestData(
          source = WallpaperSourceData(kind = WallpaperSourceKindData.FILE_PATH, filePath = homeThenLockFile),
          target = WallpaperTargetData.HOME,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        ),
      ).status,
    )
    results["static_apply_12mp_home_then_lock_warm"] = measureOnce {
      val res = engine.applyDirect(
        StaticWallpaperRequestData(
          source = WallpaperSourceData(kind = WallpaperSourceKindData.FILE_PATH, filePath = homeThenLockFile),
          target = WallpaperTargetData.LOCK,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        ),
      )
      assertEquals(OperationStatusData.APPLIED, res.status)
    }

    // 4g. Apply 12MP EXIF-90 to HOME, evict RAM caches (TRIM_MEMORY_UI_HIDDEN), then apply to LOCK
    val trimHomeToLockFile = jpeg12MpExif90Files[4].absolutePath
    assertEquals(
      OperationStatusData.APPLIED,
      engine.applyDirect(
        StaticWallpaperRequestData(
          source = WallpaperSourceData(kind = WallpaperSourceKindData.FILE_PATH, filePath = trimHomeToLockFile),
          target = WallpaperTargetData.HOME,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        ),
      ).status,
    )
    WallpaperFastCache.evictMemoryCaches()
    results["static_apply_after_ui_hidden_trim_12mp"] = measureOnce {
      val res = engine.applyDirect(
        StaticWallpaperRequestData(
          source = WallpaperSourceData(kind = WallpaperSourceKindData.FILE_PATH, filePath = trimHomeToLockFile),
          target = WallpaperTargetData.LOCK,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        ),
      )
      assertEquals(OperationStatusData.APPLIED, res.status)
    }

    // 4h. Prewarm a fresh 12MP EXIF-90 file, then measure cold tap-to-apply + idempotent warm prewarm hit
    val prewarm12MpReq = StaticWallpaperRequestData(
      source = WallpaperSourceData(
        kind = WallpaperSourceKindData.FILE_PATH,
        filePath = jpeg12MpExif90Files[5].absolutePath,
      ),
      target = WallpaperTargetData.HOME,
      scaleMode = WallpaperScaleModeData.CENTER_CROP,
      strategy = WallpaperApplyStrategyData.DIRECT,
    )
    assertTrue(engine.prewarm(prewarm12MpReq))
    results["static_prewarm_12mp_then_apply_cold"] = measureOnce {
      val res = engine.applyDirect(prewarm12MpReq)
      assertEquals(OperationStatusData.APPLIED, res.status)
    }
    results["static_prewarm_12mp_warm_hit"] = measure(iterations = 20, warmup = 2) {
      assertTrue(engine.prewarm(prewarm12MpReq))
    }

    // 4i. Warm / repeat apply of a real MediaStore CONTENT_URI (exercises Os.fstat Fast Path 0)
    val contentUri = insertBenchMediaStoreImage(
      jpegExactDisplayFiles[0].readBytes(),
      "bench_content_uri_warm.jpg",
    )
    try {
      val uri = requireNotNull(contentUri) { "Failed to insert MediaStore benchmark image" }
      val contentUriReq = StaticWallpaperRequestData(
        source = WallpaperSourceData(
          kind = WallpaperSourceKindData.CONTENT_URI,
          contentUri = uri.toString(),
        ),
        target = WallpaperTargetData.HOME,
        scaleMode = WallpaperScaleModeData.CENTER_CROP,
        strategy = WallpaperApplyStrategyData.DIRECT,
      )
      assertEquals(OperationStatusData.APPLIED, engine.applyDirect(contentUriReq).status)
      results["static_apply_content_uri_warm"] = measure(iterations = 10, warmup = 1) {
        val res = engine.applyDirect(contentUriReq)
        assertEquals(OperationStatusData.APPLIED, res.status)
      }
    } finally {
      if (contentUri != null) {
        runCatching { context.contentResolver.delete(contentUri, null, null) }
      }
    }

    // 5. Real local HTTPS server benchmarks (download + MediaStore, early non-image reject, URL apply cold/warm)
    val htmlBytes = ByteArray(4 * 1024 * 1024) { 'A'.code.toByte() }
    val routes = mapOf(
      "/wallpaper.jpg" to BenchRoute("image/jpeg", jpeg4kBytes),
      "/not-an-image.html" to BenchRoute("text/html", htmlBytes),
      "/url-apply-0.jpg" to BenchRoute(
        "image/jpeg",
        jpeg4kFiles[0].readBytes(),
        mapOf("Cache-Control" to "public, max-age=60"),
      ),
      "/url-apply-1.jpg" to BenchRoute(
        "image/jpeg",
        jpeg4kFiles[1].readBytes(),
        mapOf("Cache-Control" to "public, max-age=60"),
      ),
      "/url-apply-2.jpg" to BenchRoute(
        "image/jpeg",
        jpeg4kFiles[2].readBytes(),
        mapOf("Cache-Control" to "public, max-age=60"),
      ),
      "/cached-4k.jpg" to BenchRoute(
        "image/jpeg",
        jpeg4kFiles[3].readBytes(),
        mapOf("Cache-Control" to "public, max-age=3600"),
      ),
    )
    LocalHttpsBenchServer(routes).use { server ->
      val pigeonNet = PigeonApiImpl(context)
      try {
        results["download_validate_and_save_mediastore_4k"] = measure(iterations = 3, warmup = 0) {
          val ok = awaitPigeon<Boolean> { cb ->
            pigeonNet.downloadWallpaper("${server.baseUrl}/wallpaper.jpg", cb)
          }
          assertTrue(ok)
        }

        results["download_reject_4mb_non_image"] = measure(iterations = 5, warmup = 1) {
          val ok = awaitPigeon<Boolean> { cb ->
            pigeonNet.downloadWallpaper("${server.baseUrl}/not-an-image.html", cb)
          }
          assertEquals(false, ok)
        }

        results["static_apply_url_4k_cold"] = measure(iterations = 3, warmup = 0) { i ->
          val res = engine.applyDirect(
            StaticWallpaperRequestData(
              source = WallpaperSourceData(
                kind = WallpaperSourceKindData.URL,
                url = "${server.baseUrl}/url-apply-$i.jpg",
              ),
              target = WallpaperTargetData.HOME,
              scaleMode = WallpaperScaleModeData.CENTER_CROP,
              strategy = WallpaperApplyStrategyData.DIRECT,
            ),
          )
          assertEquals(OperationStatusData.APPLIED, res.status)
        }

        results["static_apply_url_4k_warm_lock"] = measureOnce {
          val res = engine.applyDirect(
            StaticWallpaperRequestData(
              source = WallpaperSourceData(
                kind = WallpaperSourceKindData.URL,
                url = "${server.baseUrl}/url-apply-0.jpg",
              ),
              target = WallpaperTargetData.LOCK,
              scaleMode = WallpaperScaleModeData.CENTER_CROP,
              strategy = WallpaperApplyStrategyData.DIRECT,
            ),
          )
          assertEquals(OperationStatusData.APPLIED, res.status)
        }

        val cachedUrlHomeReq = StaticWallpaperRequestData(
          source = WallpaperSourceData(
            kind = WallpaperSourceKindData.URL,
            url = "${server.baseUrl}/cached-4k.jpg",
          ),
          target = WallpaperTargetData.HOME,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        )
        assertEquals(OperationStatusData.APPLIED, engine.applyDirect(cachedUrlHomeReq).status)
        results["static_apply_url_cached_repeat_warm"] = measure(iterations = 10, warmup = 1) {
          val res = engine.applyDirect(cachedUrlHomeReq)
          assertEquals(OperationStatusData.APPLIED, res.status)
        }

        results["static_apply_url_cached_home_to_lock_warm"] = measureOnce {
          val res = engine.applyDirect(
            StaticWallpaperRequestData(
              source = WallpaperSourceData(
                kind = WallpaperSourceKindData.URL,
                url = "${server.baseUrl}/cached-4k.jpg",
              ),
              target = WallpaperTargetData.LOCK,
              scaleMode = WallpaperScaleModeData.CENTER_CROP,
              strategy = WallpaperApplyStrategyData.DIRECT,
            ),
          )
          assertEquals(OperationStatusData.APPLIED, res.status)
        }

        results["download_cached_url_mediastore_4k"] = measure(iterations = 3, warmup = 0) {
          val ok = awaitPigeon<Boolean> { cb ->
            pigeonNet.downloadWallpaper("${server.baseUrl}/cached-4k.jpg", cb)
          }
          assertTrue(ok)
        }
      } finally {
        pigeonNet.shutdown()
      }
    }

    // 6. Video Live Wallpaper: preparePending cold/warm + promotePending
    val videoDir = File(benchDir, "video_repo").apply { mkdirs() }
    val videoRepo = VideoWallpaperRepository(videoDir)
    results["video_prepare_10mb_cold"] = measure(iterations = 3, warmup = 0) {
      videoDir.listFiles()?.forEach { it.delete() }
      largeMp4File.inputStream().use { input ->
        videoRepo.preparePending(input)
      }
    }
    results["video_prepare_10mb_file_warm"] = measure(iterations = 5, warmup = 1) {
      videoRepo.prepare(largeMp4File)
    }
    results["video_promote_pending"] = measure(iterations = 5, warmup = 1) {
      sampleMp4File.inputStream().use { input -> videoRepo.preparePending(input) }
      videoRepo.promotePending(VideoWallpaperScaleMode.CENTER_CROP)
    }
    videoDir.listFiles()?.forEach { it.delete() }
    videoRepo.preparePending(largeMp4File)
    results["video_prepare_active_reapply_10mb"] = measureWithSetup(
      iterations = 3,
      warmup = 0,
      setup = { videoRepo.promotePending(VideoWallpaperScaleMode.CENTER_CROP) },
      block = { videoRepo.preparePending(largeMp4File) },
    )

    // 7. OpenGL Live Wallpaper: static validation, driver check, texture upload, 100-frame render, store
    results["opengl_shader_static_validate_16kb_cold"] = measureOnce {
      val r = ShaderProgramValidator.validate(largeShader16Kb, emptyList(), 30L, true)
      assertTrue(r is ShaderProgramValidator.Result.Valid)
    }
    results["opengl_shader_static_validate_16kb_cold_unique"] = measure(iterations = 10, warmup = 0) { i ->
      val r = ShaderProgramValidator.validate(uniqueShaders16Kb[i], emptyList(), 30L, true)
      assertTrue(r is ShaderProgramValidator.Result.Valid)
    }
    results["opengl_shader_static_validate_16kb_warm"] = measure(iterations = 100, warmup = 5) {
      val r = ShaderProgramValidator.validate(largeShader16Kb, emptyList(), 30L, true)
      assertTrue(r is ShaderProgramValidator.Result.Valid)
    }

    results["opengl_stage_driver_check_cold"] = measureOnce {
      val staged = OpenGlLiveWallpaper.stageConfiguration(
        context,
        OpenGlWallpaperConfiguration(fragmentShader = simpleShader, frameRate = 30),
      )
      assertTrue(staged is OpenGlConfigurationStageResult.Prepared)
      (staged as OpenGlConfigurationStageResult.Prepared).configuration.close()
    }
    results["opengl_stage_driver_check_warm"] = measure(iterations = 10, warmup = 1) {
      val staged = OpenGlLiveWallpaper.stageConfiguration(
        context,
        OpenGlWallpaperConfiguration(fragmentShader = simpleShader, frameRate = 30),
      )
      assertTrue(staged is OpenGlConfigurationStageResult.Prepared)
      (staged as OpenGlConfigurationStageResult.Prepared).configuration.close()
    }

    // 7b. OpenGL texture upload + 100 frames render on real SurfaceTexture EGL window
    val glConfig = OpenGlWallpaperConfiguration(
      fragmentShader = texturedShader,
      textures = listOf(GlTextureSource.FilePath(texture2048File.absolutePath)),
      frameRate = 60,
    )
    results["opengl_texture_upload_2048"] = measure(iterations = 3, warmup = 0) {
      val st = SurfaceTexture(0).apply { setDefaultBufferSize(256, 256) }
      val surface = Surface(st)
      val renderer = GlRenderer(context, glConfig)
      try {
        val attach = renderer.attachSurface(surface, 256, 256)
        assertEquals(GlRenderer.Result.Success, attach)
      } finally {
        renderer.release()
        surface.release()
        st.release()
      }
    }

    val renderSt = SurfaceTexture(0).apply { setDefaultBufferSize(256, 256) }
    val renderSurface = Surface(renderSt)
    val frameRenderer = GlRenderer(context, glConfig)
    try {
      assertEquals(GlRenderer.Result.Success, frameRenderer.attachSurface(renderSurface, 256, 256))
      val state = GlRenderer.FrameState(0f, 256, 256, 0.5f, 0.5f, 0.5f, 0.5f, 0.1f, -0.1f)
      // Warmup 5 frames
      repeat(5) {
        state.elapsedSeconds += 0.016f
        assertEquals(GlRenderer.Result.Success, frameRenderer.render(state))
      }
      results["opengl_render_100_frames"] = measure(iterations = 5, warmup = 0) {
        repeat(100) {
          state.elapsedSeconds += 0.016f
          assertEquals(GlRenderer.Result.Success, frameRenderer.render(state))
        }
      }
    } finally {
      frameRenderer.release()
      renderSurface.release()
      renderSt.release()
    }

    // 7c. OpenGL store stage + activate + recordScreens + cleanup
    val glTexConfig = OpenGlWallpaperConfiguration(
      fragmentShader = simpleShader,
      textures = listOf(GlTextureSource.FilePath(texture2048File.absolutePath)),
      frameRate = 30,
      contentTag = "bench-tag",
    )
    results["opengl_store_stage_activate_cleanup"] = measure(iterations = 5, warmup = 1) {
      val staged = OpenGlLiveWallpaper.stageConfiguration(context, glTexConfig)
      assertTrue(staged is OpenGlConfigurationStageResult.Prepared)
      (staged as OpenGlConfigurationStageResult.Prepared).configuration.use { prepared ->
        val activated = OpenGlLiveWallpaper.activatePreparedConfiguration(context, prepared)
        assertEquals(OpenGlConfigurationResult.Saved, activated)
      }
    }

    // 8. Wallpaper Rotation: 12x 4K wallpapers (including 2 duplicates) + rotateNow + getStatus
    val rotationSources = (0 until 12).map { idx ->
      val file = jpeg4kFiles[if (idx >= 10) idx - 10 else idx]
      RotationSourceData(source = file.absolutePath, sourceType = RotationSourceTypeData.FILE)
    }
    val rotationConfig = WallpaperRotationConfigData(
      sources = rotationSources,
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
    results["rotation_start_12_wallpapers_4k"] = measure(iterations = 2, warmup = 0) {
      val res = rotEngine.startRotation(rotationConfig)
      assertEquals(RotationStartResult.STARTED, res)
    }
    results["rotation_start_12_wallpapers_repeat_restart"] = measure(iterations = 3, warmup = 1) {
      val res = rotEngine.startRotation(rotationConfig)
      assertEquals(RotationStartResult.STARTED, res)
    }
    results["rotation_rotate_now"] = measure(iterations = 5, warmup = 1) {
      assertTrue(rotEngine.applyNextWallpaper())
    }
    results["rotation_get_status"] = measure(iterations = 100, warmup = 10) {
      val s = rotStore.getStatusData()
      assertEquals(12L, s.cachedCount)
    }
    WallpaperRotationRunner.stop(context)

    val exactSizeRotationSources = (0 until 12).map { idx ->
      RotationSourceData(
        source = jpegExactDisplayFiles[idx].absolutePath,
        sourceType = RotationSourceTypeData.FILE,
      )
    }
    val exactSizeRotationConfig = WallpaperRotationConfigData(
      sources = exactSizeRotationSources,
      target = WallpaperTargetData.HOME,
      intervalMinutes = 60,
      enableIntervalTrigger = true,
      enableChargingTrigger = false,
      enableTimeOfDayTrigger = false,
      activeHoursStart = 0,
      activeHoursEnd = 23,
      orderType = RotationOrderData.SEQUENTIAL,
    )
    results["rotation_start_12_wallpapers_exact_size"] = measure(iterations = 2, warmup = 0) {
      val res = rotEngine.startRotation(exactSizeRotationConfig)
      assertEquals(RotationStartResult.STARTED, res)
    }
    WallpaperRotationRunner.stop(context)

    val scheduleTimeZones = arrayOf(
      TimeZone.getTimeZone("Asia/Kolkata"),
      TimeZone.getTimeZone("America/New_York"),
      TimeZone.getTimeZone("UTC"),
      TimeZone.getTimeZone("Europe/London"),
    )
    val scheduleBaseMs = 1_760_000_000_000L
    results["rotation_schedule_math_1000_calls"] = measure(iterations = 10, warmup = 2) {
      var acc = 0L
      for (i in 0 until 1000) {
        val tz = scheduleTimeZones[i % scheduleTimeZones.size]
        acc += WallpaperRotationScheduleMath.nextStartOfWindowMillis(
          startHour = i % 24,
          nowMillis = scheduleBaseMs + i * 900_000L,
          timeZone = tz,
          strictlyAfterNow = (i and 1) == 0,
        )
      }
      assertTrue(acc > 0L)
    }

    // 9. Daily Schedule: 24 entries + applyCurrent warm + fail-fast + nextSwitchMs (100 entries) + ownerIndexAt + status
    val dailyEntries = (0 until 24).map { hour ->
      DailyScheduleEntryData(
        minuteOfDay = (hour * 60).toLong(),
        source = RotationSourceData(
          source = jpeg4kFiles[hour % 12].absolutePath,
          sourceType = RotationSourceTypeData.FILE,
        ),
      )
    }
    results["daily_schedule_start_24_entries"] = measureOnce {
      assertTrue(
        DailyScheduleRunner.start(
          context,
          DailyScheduleRequestData(entries = dailyEntries, target = WallpaperTargetData.HOME),
        ),
      )
    }
    results["daily_schedule_get_status_24_entries"] = measure(iterations = 50, warmup = 5) {
      val st = DailyScheduleRunner.status(context)
      assertEquals(WallpaperScheduleModeData.DAILY_SCHEDULE, st.mode)
    }
    results["daily_schedule_apply_current_warm"] = measure(iterations = 20, warmup = 2) {
      val res = DailyScheduleRunner.applyCurrent(context)
      assertTrue(
        res.outcome == DailyScheduleApplyOutcomeData.ALREADY_CURRENT ||
          res.outcome == DailyScheduleApplyOutcomeData.APPLIED,
      )
    }
    // Fail-fast: entry #0 missing, entries #1..23 are valid 4K files
    val failingDailyEntries = listOf(
      DailyScheduleEntryData(
        minuteOfDay = 0L,
        source = RotationSourceData(
          source = File(benchDir, "does_not_exist.jpg").absolutePath,
          sourceType = RotationSourceTypeData.FILE,
        ),
      ),
    ) + dailyEntries.drop(1)
    results["daily_schedule_fail_fast_24_entries"] = measureOnce {
      assertEquals(
        false,
        DailyScheduleRunner.start(
          context,
          DailyScheduleRequestData(entries = failingDailyEntries, target = WallpaperTargetData.HOME),
        ),
      )
    }
    DailyScheduleRunner.stop(context)

    // 9b. DailyScheduleMath.nextSwitchMs with 100 entries x 100 calls + ownerIndexAt x 10,000 calls
    val hundredMinutes = (0 until 100).map { it * 14 }
    val utcPlus530 = TimeZone.getTimeZone("Asia/Kolkata")
    val nyTz = TimeZone.getTimeZone("America/New_York")
    val baseEpochMs = 1_760_000_000_000L
    results["daily_schedule_math_next_switch_100x100"] = measure(iterations = 10, warmup = 2) {
      var acc = 0L
      for (i in 0 until 100) {
        val tz = if (i % 2 == 0) utcPlus530 else nyTz
        acc += DailyScheduleMath.nextSwitchMs(hundredMinutes, baseEpochMs + i * 37_000L, tz) ?: 0L
      }
      assertTrue(acc > 0L)
    }
    results["daily_schedule_math_owner_10000_calls"] = measure(iterations = 10, warmup = 2) {
      var acc = 0L
      for (i in 0 until 10_000) {
        val tz = if ((i and 1) == 0) utcPlus530 else nyTz
        acc += DailyScheduleMath.ownerIndexAt(hundredMinutes, baseEpochMs + i * 37_000L, tz)
      }
      assertTrue(acc >= 0L)
    }

    // 10. PigeonApiImpl.getLiveWallpaperScreens
    val pigeonForScreens = PigeonApiImpl(context)
    results["live_wallpaper_screens_query"] = measure(iterations = 50, warmup = 5) {
      awaitPigeon<LiveWallpaperScreensData> { cb -> pigeonForScreens.getLiveWallpaperScreens(cb) }
    }
    pigeonForScreens.shutdown()

    // Output structured report
    val json = JSONObject()
    val sb = StringBuilder("\n================ ASYNC_WALLPAPER ANDROID BENCHMARKS ================\n")
    sb.append(String.format("%-44s %10s %10s %10s\n", "Benchmark", "Median(ms)", "Min(ms)", "Mean(ms)"))
    sb.append("-".repeat(78)).append('\n')
    for ((name, stats) in results) {
      sb.append(
        String.format(
          "%-44s %10.3f %10.3f %10.3f\n",
          name,
          stats.medianUs / 1000.0,
          stats.minUs / 1000.0,
          stats.meanUs / 1000.0,
        ),
      )
      json.put(
        name,
        JSONObject()
          .put("median_ms", stats.medianUs / 1000.0)
          .put("min_ms", stats.minUs / 1000.0)
          .put("mean_ms", stats.meanUs / 1000.0)
          .put("median_us", stats.medianUs),
      )
    }
    sb.append("====================================================================\n")
    Log.i(TAG, sb.toString())
    println(sb.toString())
    val jsonStr = json.toString()
    val chunkSize = 2800
    val chunkCount = (jsonStr.length + chunkSize - 1) / chunkSize
    Log.i(TAG, "BENCHMARK_SUMMARY_JSON_CHUNKS=$chunkCount")
    println("BENCHMARK_SUMMARY_JSON_CHUNKS=$chunkCount")
    for (idx in 0 until chunkCount) {
      val start = idx * chunkSize
      val end = minOf(start + chunkSize, jsonStr.length)
      val chunk = jsonStr.substring(start, end)
      Log.i(TAG, "BENCHMARK_SUMMARY_JSON_CHUNK_$idx=$chunk")
      println("BENCHMARK_SUMMARY_JSON_CHUNK_$idx=$chunk")
    }
    Log.i(TAG, "BENCHMARK_SUMMARY_JSON=$jsonStr")
    println("BENCHMARK_SUMMARY_JSON=$jsonStr")
  }

  private fun insertBenchMediaStoreImage(jpegBytes: ByteArray, displayName: String): Uri? {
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
      } ?: throw IllegalStateException("Unable to open MediaStore output stream")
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

  private data class BenchStats(val minUs: Double, val medianUs: Double, val meanUs: Double)

  private fun measureOnce(block: () -> Unit): BenchStats {
    val start = System.nanoTime()
    block()
    val us = (System.nanoTime() - start) / 1000.0
    return BenchStats(us, us, us)
  }

  private fun measure(iterations: Int, warmup: Int, block: (Int) -> Unit): BenchStats {
    repeat(warmup) { block(it) }
    val samples = DoubleArray(iterations)
    for (i in 0 until iterations) {
      val start = System.nanoTime()
      block(i)
      samples[i] = (System.nanoTime() - start) / 1000.0
    }
    samples.sort()
    val median = samples[samples.size / 2]
    val mean = samples.average()
    return BenchStats(samples.first(), median, mean)
  }

  private fun measureWithSetup(
    iterations: Int,
    warmup: Int,
    setup: (Int) -> Unit,
    block: (Int) -> Unit,
  ): BenchStats {
    repeat(warmup) {
      setup(it)
      block(it)
    }
    val samples = DoubleArray(iterations)
    for (i in 0 until iterations) {
      setup(i)
      val start = System.nanoTime()
      block(i)
      samples[i] = (System.nanoTime() - start) / 1000.0
    }
    samples.sort()
    val median = samples[samples.size / 2]
    val mean = samples.average()
    return BenchStats(samples.first(), median, mean)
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

  private fun generateJpeg(file: File, width: Int, height: Int, seed: Int, quality: Int) {
    generateImage(file, width, height, seed, Bitmap.CompressFormat.JPEG, quality)
  }

  private fun generatePng(file: File, width: Int, height: Int, seed: Int) {
    generateImage(file, width, height, seed, Bitmap.CompressFormat.PNG, 100)
  }

  private fun generateImage(
    file: File,
    width: Int,
    height: Int,
    seed: Int,
    format: Bitmap.CompressFormat,
    quality: Int,
  ) {
    val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
      val canvas = Canvas(bmp)
      val c1 = Color.rgb((seed * 53) % 255, (seed * 97) % 255, (seed * 193) % 255)
      val c2 = Color.rgb((seed * 131) % 255, (seed * 41) % 255, (seed * 73) % 255)
      val paint = Paint().apply {
        shader = LinearGradient(0f, 0f, width.toFloat(), height.toFloat(), c1, c2, Shader.TileMode.CLAMP)
      }
      canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
      // Draw geometric bands so compression does realistic work
      val accent = Paint().apply { color = Color.argb(180, (seed * 29) % 255, 220, 140) }
      for (i in 0 until 24) {
        val x = ((i * 173 + seed * 31) % width).toFloat()
        val y = ((i * 251 + seed * 17) % height).toFloat()
        canvas.drawCircle(x, y, (width * 0.08f), accent)
      }
      bmp.setHasAlpha(false)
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

  private fun createPaddedValidMp4(baseMp4: File, targetMp4: File, targetBytes: Int) {
    val baseBytes = baseMp4.readBytes()
    val padTotal = (targetBytes - baseBytes.size).coerceAtLeast(16)
    FileOutputStream(targetMp4).buffered(64 * 1024).use { out ->
      out.write(baseBytes)
      // Append valid ISO-BMFF 'free' box
      val header = ByteBuffer.allocate(8)
        .putInt(padTotal)
        .put('f'.code.toByte())
        .put('r'.code.toByte())
        .put('e'.code.toByte())
        .put('e'.code.toByte())
        .array()
      out.write(header)
      val zeros = ByteArray(64 * 1024)
      var remaining = padTotal - 8
      while (remaining > 0) {
        val chunk = minOf(remaining, zeros.size)
        out.write(zeros, 0, chunk)
        remaining -= chunk
      }
    }
  }

  private class BenchRoute(
    val contentType: String,
    val body: ByteArray,
    val headers: Map<String, String> = emptyMap(),
  )

  private class LocalHttpsBenchServer(
    private val routes: Map<String, BenchRoute>,
  ) : AutoCloseable {
    private val prevFactory = HttpsURLConnection.getDefaultSSLSocketFactory()
    private val prevVerifier = HttpsURLConnection.getDefaultHostnameVerifier()
    private val running = AtomicBoolean(true)
    private val pool = Executors.newCachedThreadPool()
    private val serverSocket: SSLServerSocket
    val baseUrl: String

    init {
      val p12Bytes = Base64.decode(BENCH_P12_BASE64, Base64.DEFAULT)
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
          var closeRequested = false
          while (true) {
            val header = readAsciiLine(input) ?: return
            if (header.isEmpty()) break
            if (header.startsWith("Connection:", ignoreCase = true) &&
              header.contains("close", ignoreCase = true)
            ) {
              closeRequested = true
            }
          }
          val entry = routes[path]
          if (entry == null) {
            val resp = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
            output.write(resp.toByteArray(Charsets.US_ASCII))
            output.flush()
            break
          }
          val connHeader = if (closeRequested) "close" else "keep-alive"
          val extraHeaders = buildString {
            for ((headerName, headerValue) in entry.headers) {
              append(headerName).append(": ").append(headerValue).append("\r\n")
            }
          }
          val headers = "HTTP/1.1 200 OK\r\nContent-Type: ${entry.contentType}\r\nContent-Length: ${entry.body.size}\r\n${extraHeaders}Connection: $connHeader\r\n\r\n"
          try {
            output.write(headers.toByteArray(Charsets.US_ASCII))
            output.write(entry.body)
            output.flush()
          } catch (_: Exception) {
            break
          }
          if (closeRequested) break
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
    private const val TAG = "AsyncWallpaperBench"
    private const val BENCH_P12_BASE64 =
      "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"
  }
}
