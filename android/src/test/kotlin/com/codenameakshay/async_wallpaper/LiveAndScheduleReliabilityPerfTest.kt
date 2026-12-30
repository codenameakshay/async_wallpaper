package com.codenameakshay.async_wallpaper

import android.content.Intent
import android.content.SharedPreferences
import android.opengl.EGL14
import java.io.File
import java.nio.file.Files
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** Regression and invariant coverage for Rotation, Daily Schedule, Video, and OpenGL perf & reliability fixes. */
class LiveAndScheduleReliabilityPerfTest {
  @get:Rule val temporary = TemporaryFolder()

  // --- Rotation ---

  @Test
  fun `RotationStagingLeases protects active staging and in-flight generation directories from cleanup`() {
    val cacheRoot = temporary.newFolder("rot-lease")
    val active = File(cacheRoot, "generation-active").apply { mkdirs() }
    val inFlight = File(cacheRoot, "generation-inflight").apply { mkdirs() }
    val staging = File(cacheRoot, ".staging-inflight").apply { mkdirs() }
    val obsolete = File(cacheRoot, "generation-obsolete").apply { mkdirs() }
    val blobs = File(cacheRoot, ".blobs").apply { mkdirs() }
    val blobFile = File(blobs, "abc.jpg").apply { writeText("blob") }

    RotationStagingLeases.acquire(inFlight)
    RotationStagingLeases.acquire(staging)
    try {
      cleanupUnusedRotationGenerations(cacheRoot, active)
      assertTrue(active.isDirectory)
      assertTrue(inFlight.isDirectory)
      assertTrue(staging.isDirectory)
      assertTrue(blobFile.isFile)
      assertFalse(obsolete.exists())
    } finally {
      RotationStagingLeases.release(inFlight)
      RotationStagingLeases.release(staging)
    }

    cleanupUnusedRotationGenerations(cacheRoot, active)
    assertFalse(inFlight.exists())
    assertFalse(staging.exists())
    assertTrue(blobFile.isFile)
  }

  @Test
  fun `WallpaperRotationStore recovers cleanly from corrupt JSON and commits progress durably`() {
    val prefs = MemorySharedPreferences()
    val store = WallpaperRotationStore(prefs)
    val config = StoredWallpaperRotationConfig(
      localSources = listOf("/a.jpg", "/b.jpg"),
      requestedSourceCount = 2,
      target = 0,
      intervalMinutes = 30,
      enableIntervalTrigger = true,
      enableChargingTrigger = false,
      enableTimeOfDayTrigger = false,
      activeHoursStart = 6,
      activeHoursEnd = 22,
      orderType = WallpaperRotationStore.ORDER_TYPE_SHUFFLE,
    )
    assertTrue(store.saveConfig(config))
    store.recordApplied(index = 1, order = listOf(1, 0), nextRunEpochMs = 9_999L)

    // Verify durable commit survived reopen.
    val reopened = WallpaperRotationStore(prefs.reopen())
    assertEquals(1, reopened.getCurrentIndex())
    assertEquals(listOf(1, 0), reopened.getShuffleOrder())
    assertEquals(9_999L, reopened.getNextRunEpochMs())

    // Corrupt both JSON fields: must never throw JSONException.
    assertTrue(
      prefs.edit()
        .putString("local_sources", "{corrupt")
        .putString("shuffle_order", "[not-valid")
        .commit(),
    )
    assertNull(store.getConfig())
    assertEquals(emptyList<Int>(), store.getShuffleOrder())
    assertNotNull(store.getStatusData())
  }

  @Test
  fun `WallpaperRotationStore isolates caches across separate SharedPreferences instances`() {
    val prefsA = MemorySharedPreferences()
    val prefsB = MemorySharedPreferences()
    val storeA = WallpaperRotationStore(prefsA)
    val storeB = WallpaperRotationStore(prefsB)
    val cfgA = StoredWallpaperRotationConfig(
      localSources = listOf("/a1.jpg", "/a2.jpg"),
      requestedSourceCount = 2,
      target = 0,
      intervalMinutes = 30,
      enableIntervalTrigger = true,
      enableChargingTrigger = false,
      enableTimeOfDayTrigger = false,
      activeHoursStart = 6,
      activeHoursEnd = 23,
      orderType = WallpaperRotationStore.ORDER_TYPE_SEQUENTIAL,
    )
    val cfgB = cfgA.copy(localSources = listOf("/b1.jpg"), requestedSourceCount = 1, target = 1)
    assertTrue(storeA.saveConfig(cfgA))
    assertTrue(storeB.saveConfig(cfgB))

    assertEquals(listOf("/a1.jpg", "/a2.jpg"), storeA.getConfig()!!.localSources)
    assertEquals(0, storeA.getConfig()!!.target)
    assertEquals(listOf("/b1.jpg"), storeB.getConfig()!!.localSources)
    assertEquals(1, storeB.getConfig()!!.target)
  }

  @Test
  fun `WallpaperBootReceiver maps package replacement to clock-change rearm without resetting interval`() {
    assertEquals(
      WallpaperRotationScheduler.REASON_BOOT,
      WallpaperBootReceiver.rotationReasonForAction(Intent.ACTION_BOOT_COMPLETED),
    )
    assertEquals(
      WallpaperRotationScheduler.REASON_CLOCK_CHANGE,
      WallpaperBootReceiver.rotationReasonForAction(Intent.ACTION_MY_PACKAGE_REPLACED),
    )
    assertEquals(
      WallpaperRotationScheduler.REASON_CLOCK_CHANGE,
      WallpaperBootReceiver.rotationReasonForAction(Intent.ACTION_TIME_CHANGED),
    )
    assertEquals(
      WallpaperRotationScheduler.REASON_CLOCK_CHANGE,
      WallpaperBootReceiver.rotationReasonForAction(Intent.ACTION_TIMEZONE_CHANGED),
    )
    assertNull(WallpaperBootReceiver.rotationReasonForAction("com.example.UNRELATED"))
  }

  @Test
  fun `prepareLeasedRotationGeneration holds lease across rename with zero gap and releases on close`() {
    val cacheRoot = temporary.newFolder("rot-leased-gen")
    val active = File(cacheRoot, "generation-active").apply { mkdirs() }
    val leased = prepareLeasedRotationGeneration(cacheRoot, "leased-new") { staging ->
      File(staging, "wallpaper_0.jpg").writeText("new")
      listOf("wallpaper_0.jpg")
    }!!

    // While leased is open, cleanup must NOT delete the newly renamed generation directory.
    cleanupUnusedRotationGenerations(cacheRoot, active)
    assertTrue(leased.prepared.directory.isDirectory)

    leased.close()
    cleanupUnusedRotationGenerations(cacheRoot, active)
    assertFalse(leased.prepared.directory.exists())
  }

  @Test
  fun `WallpaperRotationStore getConfig recovers cleanly from wrong-type preference keys`() {
    val prefs = MemorySharedPreferences()
    val strict = StrictSchedulePreferences(prefs)
    val store = WallpaperRotationStore(strict)
    assertTrue(
      prefs.edit()
        .putBoolean("is_running", true)
        .putString("local_sources", "[\"/a.jpg\"]")
        .putString("target", "wrong-type")
        .commit(),
    )
    assertNull(store.getConfig())
  }

  @Test
  fun `WallpaperRotationScheduleMath fast path matches Calendar across DST and non-DST zones`() {
    val zones = listOf(
      TimeZone.getTimeZone("UTC"),
      TimeZone.getTimeZone("Asia/Kolkata"),
      TimeZone.getTimeZone("America/New_York"),
      TimeZone.getTimeZone("Europe/London"),
      TimeZone.getTimeZone("Australia/Lord_Howe"),
    )
    val timestamps = listOf(
      1_741_489_200_000L, // US spring forward
      1_743_296_400_000L, // EU spring forward
      1_750_000_000_000L, // Mid-year
      1_762_056_000_000L, // US fall back
    )
    for (tz in zones) {
      for (ts in timestamps) {
        for (hour in listOf(0, 1, 2, 6, 12, 23)) {
          for (strict in listOf(false, true)) {
            val actual = WallpaperRotationScheduleMath.nextStartOfWindowMillis(
              startHour = hour,
              nowMillis = ts,
              timeZone = tz,
              locale = Locale.US,
              strictlyAfterNow = strict,
            )
            val expected = referenceNextStartOfWindowMillis(hour, ts, tz, strict)
            assertEquals("Mismatch for tz=${tz.id} ts=$ts hour=$hour strict=$strict", expected, actual)
          }
        }
      }
    }
  }

  // --- Daily Schedule ---

  @Test
  fun `DailyScheduleMath 1440-byte LUT matches linear ownerIndex for every minute of day`() {
    val schedules = listOf(
      listOf(0, 720),
      listOf(1320, 360),
      listOf(900, 15, 1439, 420, 600),
      (0 until 100).map { it * 14 },
    )
    for (raw in schedules) {
      val entries = raw.mapIndexed { idx, min -> DailyScheduleEntry(min, "/img_$idx.jpg") }
      val immutable = DailyScheduleMath.asImmutableMinutes(entries)
      assertNotNull(immutable.ownerLut)
      for (minute in 0 until DailyScheduleMath.MINUTES_PER_DAY) {
        assertEquals(
          "Mismatch at minute=$minute for $raw",
          DailyScheduleMath.ownerIndex(raw, minute),
          DailyScheduleMath.ownerIndex(immutable, minute),
        )
      }
    }
  }

  @Test
  fun `applyDailyScheduleCurrent coalesces commits on force apply and does zero commits on warm already-current`() {
    val backing = MemorySharedPreferences()
    val counting = CountingSharedPreferences(backing)
    val store = DailyScheduleStore(counting)
    val dir = temporary.newFolder("daily-coalesce")
    val schedule = StoredDailySchedule(
      listOf(
        DailyScheduleEntry(7 * 60, File(dir, "day.jpg").apply { writeText("day-bytes") }.absolutePath),
        DailyScheduleEntry(19 * 60, File(dir, "night.jpg").apply { writeText("night-bytes") }.absolutePath),
      ),
      2,
    )
    assertTrue(store.save(schedule, appliedIndex = 0))
    val utc = TimeZone.getTimeZone("UTC")
    val noonMs = 12 * 60 * 60_000L
    val expectedNext = 19 * 60 * 60_000L

    // Force apply: should coalesce nextSwitchEpochMs + lastAppliedIndex + clearError into 1 commit.
    counting.commits.set(0)
    val forced = applyDailyScheduleCurrent(
      store = store,
      nowMs = noonMs,
      timeZone = utc,
      force = true,
      arm = { _, _, _ -> },
      cancelAlarm = {},
      apply = { _, _ -> true },
      pendingNextSwitchMs = { expectedNext },
    )
    assertEquals(DailyScheduleApplyOutcomeData.APPLIED, forced.outcome)
    assertEquals(1, counting.commits.get())
    assertEquals(expectedNext, store.getNextSwitchEpochMs())

    // Warm ALREADY_CURRENT with unchanged nextSwitchEpochMs: 0 commits!
    counting.commits.set(0)
    val warm = applyDailyScheduleCurrent(
      store = store,
      nowMs = noonMs + 60_000L,
      timeZone = utc,
      force = false,
      arm = { _, _, _ -> },
      cancelAlarm = {},
      apply = { _, _ -> error("Already current must not apply") },
      pendingNextSwitchMs = { expectedNext },
    )
    assertEquals(DailyScheduleApplyOutcomeData.ALREADY_CURRENT, warm.outcome)
    assertEquals(0, counting.commits.get())
  }

  @Test
  fun `daily schedule detects zero-byte truncated cache file as missing`() {
    val store = DailyScheduleStore(MemorySharedPreferences())
    val dir = temporary.newFolder("daily-trunc")
    val day = File(dir, "day.jpg").apply { writeText("ok") }
    val night = File(dir, "night.jpg").apply { writeBytes(ByteArray(0)) }
    val schedule = StoredDailySchedule(
      listOf(DailyScheduleEntry(420, day.absolutePath), DailyScheduleEntry(1140, night.absolutePath)),
      2,
    )
    assertTrue(store.save(schedule, 0))
    val status = dailyScheduleStatus(store, false, 12 * 60 * 60_000L, TimeZone.getTimeZone("UTC"))
    assertEquals(MISSING_CACHE_ERROR, status.lastError)
  }

  @Test
  fun `DailyScheduleWorker retries bounded transient failures but never permanent errors`() {
    val failed = DailyScheduleApplyResultData(outcome = DailyScheduleApplyOutcomeData.FAILED)
    val applied = DailyScheduleApplyResultData(outcome = DailyScheduleApplyOutcomeData.APPLIED)
    val notRunning = DailyScheduleApplyResultData(outcome = DailyScheduleApplyOutcomeData.NOT_RUNNING)

    assertTrue(shouldRetryDailyScheduleResult(failed, "Unable to apply the daily schedule wallpaper.", 0))
    assertTrue(shouldRetryDailyScheduleResult(failed, "Unable to apply the daily schedule wallpaper.", 2))
    assertFalse(shouldRetryDailyScheduleResult(failed, "Unable to apply the daily schedule wallpaper.", 3))
    assertFalse(shouldRetryDailyScheduleResult(failed, MISSING_CACHE_ERROR, 0))
    assertFalse(shouldRetryDailyScheduleResult(failed, INVALID_SCHEDULE_ERROR, 0))
    assertFalse(shouldRetryDailyScheduleResult(applied, null, 0))
    assertFalse(shouldRetryDailyScheduleResult(notRunning, null, 0))
  }

  // --- Video ---

  @Test
  fun `VideoWallpaperRepository sampled SHA-256 detects middle-byte mutation in large files`() {
    val dir = Files.createTempDirectory("vid-mid-hash").toFile()
    try {
      val file = File(dir, "sample.mp4")
      val bytes = ByteArray(256 * 1024) { (it and 0xFF).toByte() }
      file.writeBytes(bytes)
      val hashBefore = VideoWallpaperRepository.computeSampledSha256(file)
      assertNotNull(hashBefore)

      // Flip a single byte in the middle (outside the first and last 64 KiB windows).
      bytes[128 * 1024] = (bytes[128 * 1024].toInt() xor 0xFF).toByte()
      file.writeBytes(bytes)
      val hashAfter = VideoWallpaperRepository.computeSampledSha256(file)
      assertNotEquals(hashBefore, hashAfter)
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun `VideoFitRenderer classifies fatal EGL swap errors and VideoLiveWallpaper bounds server-died retries`() {
    assertTrue(VideoFitRenderer.isFatalSwapError(EGL14.EGL_CONTEXT_LOST))
    assertTrue(VideoFitRenderer.isFatalSwapError(EGL14.EGL_BAD_SURFACE))
    assertTrue(VideoFitRenderer.isFatalSwapError(EGL14.EGL_BAD_NATIVE_WINDOW))
    assertFalse(VideoFitRenderer.isFatalSwapError(EGL14.EGL_SUCCESS))

    assertEquals(500L, VideoLiveWallpaper.serverDiedBackoffMillis(0))
    assertEquals(1_500L, VideoLiveWallpaper.serverDiedBackoffMillis(1))
    assertEquals(3_000L, VideoLiveWallpaper.serverDiedBackoffMillis(2))
    assertNull(VideoLiveWallpaper.serverDiedBackoffMillis(3))
  }

  // --- OpenGL & Tilt ---

  @Test
  fun `ShaderProgramValidator single-pass scanner enforces forbidden constructs and precedence`() {
    val forbiddenBeforeWhile = """
      precision mediump float;
      void main() {
        while (true) {}
        float x = dFdx(1.0);
        gl_FragColor = vec4(x);
      }
    """.trimIndent()
    val res = ShaderProgramValidator.validate(forbiddenBeforeWhile, emptyList(), 30L)
    assertTrue(res is ShaderProgramValidator.Result.Invalid)
    assertEquals(
      ShaderProgramValidator.ErrorCode.SHADER_FORBIDDEN_CONSTRUCT,
      (res as ShaderProgramValidator.Result.Invalid).error.code,
    )
    assertTrue(res.error.message.contains("OpenGL ES 2.0"))

    val onlyWhile = """
      precision mediump float;
      void main() {
        while (true) {}
        gl_FragColor = vec4(1.0);
      }
    """.trimIndent()
    val whileRes = ShaderProgramValidator.validate(onlyWhile, emptyList(), 30L)
    assertTrue(whileRes is ShaderProgramValidator.Result.Invalid)
    assertTrue((whileRes as ShaderProgramValidator.Result.Invalid).error.message.contains("while"))

    // Identifier starting with "image" or "atomic" is forbidden, while "my_image" is allowed.
    val allowedCustomName = """
      precision mediump float;
      void main() {
        float my_image = 0.5;
        float my_atomic = 0.5;
        gl_FragColor = vec4(my_image, my_atomic, 0.0, 1.0);
      }
    """.trimIndent()
    assertTrue(ShaderProgramValidator.validate(allowedCustomName, emptyList(), 30L).isValid)
  }

  @Test
  fun `OpenGL persisted driver check encoding and context-loss backoff behave deterministically`() {
    val encodedPass = OpenGlLiveWallpaper.encodePersistedDriverCheck(
      OpenGlLiveWallpaper.CachedDriverCheckResult.Passed,
    )
    assertEquals(
      OpenGlLiveWallpaper.CachedDriverCheckResult.Passed,
      OpenGlLiveWallpaper.decodePersistedDriverCheck(encodedPass),
    )

    val err = ShaderProgramValidator.ValidationError(
      ShaderProgramValidator.ErrorCode.SHADER_COMPILATION_FAILED,
      "Compile failed.",
      "ERROR: 0:3: undeclared identifier",
    )
    val encodedFail = OpenGlLiveWallpaper.encodePersistedDriverCheck(
      OpenGlLiveWallpaper.CachedDriverCheckResult.Rejected(err),
    )
    assertEquals(
      OpenGlLiveWallpaper.CachedDriverCheckResult.Rejected(err),
      OpenGlLiveWallpaper.decodePersistedDriverCheck(encodedFail),
    )
    assertNull(OpenGlLiveWallpaper.decodePersistedDriverCheck("CORRUPT"))

    assertEquals(100L, OpenGlLiveWallpaper.contextLossBackoffMillis(0))
    assertEquals(200L, OpenGlLiveWallpaper.contextLossBackoffMillis(1))
    assertEquals(500L, OpenGlLiveWallpaper.contextLossBackoffMillis(2))
    assertEquals(1_000L, OpenGlLiveWallpaper.contextLossBackoffMillis(3))
    assertEquals(2_000L, OpenGlLiveWallpaper.contextLossBackoffMillis(4))
    assertNull(OpenGlLiveWallpaper.contextLossBackoffMillis(5))
  }

  @Test
  fun `OpenGL blob pruner sweeps abandoned tmp files older than 60s and keeps fresh ones`() {
    val blobsDir = temporary.newFolder("gl-blobs")
    val keep = File(blobsDir, "keep.texture").apply { writeText("ok") }
    val staleTmp = File(blobsDir, ".tmp-old").apply {
      writeText("partial")
      setLastModified(System.currentTimeMillis() - 120_000L)
    }
    val freshTmp = File(blobsDir, ".tmp-fresh").apply {
      writeText("in-progress")
      setLastModified(System.currentTimeMillis())
    }

    OpenGlWallpaperConfigurationStore.pruneUnreferencedBlobsLocked(blobsDir, keep)

    assertFalse(staleTmp.exists())
    assertTrue(freshTmp.exists())
    assertTrue(keep.exists())
  }

  @Test
  fun `TiltTracker recovers cleanly from 180-degree flip without collapsing base vector`() {
    val tracker = TiltTracker()
    tracker.onUp(0f, 1f, 0f)
    // Repeatedly feed exact opposite up vector (phone inverted 180 degrees).
    repeat(300) {
      tracker.onUp(0f, -1f, 0f)
    }
    // Slight tilt away from inverted pose must produce finite, responsive tilt output.
    tracker.onUp(0.15f, -0.988f, 0f)
    assertTrue(tracker.x.isFinite() && tracker.y.isFinite())
    assertTrue("Expected responsive tilt after inversion, got x=${tracker.x}", abs(tracker.x) > 0.1f)
  }

  // --- Wave 2 Regression & Performance Tests ---

  @Test
  fun `VideoWallpaperRepository pending_reuse skips copy on active reapply and preserves crash recovery`() {
    val dir = Files.createTempDirectory("vid-pending-reuse").toFile()
    try {
      val source = File(dir, "source.mp4").apply { writeText("video-payload-10mb") }
      var copies = 0
      val fs = object : VideoFileSystem {
        override fun createTempFile(directory: File, prefix: String, suffix: String) =
          File.createTempFile(prefix, suffix, directory)
        override fun copyAndSync(source: java.io.InputStream, destination: File) {
          java.io.FileOutputStream(destination).use { out -> source.copyTo(out) }
        }
        override fun copyFileAndSync(source: File, destination: File) {
          copies += 1
          source.inputStream().use { input -> copyAndSync(input, destination) }
        }
        override fun replaceAtomically(source: File, destination: File) {
          if (!source.renameTo(destination)) throw java.io.IOException("rename failed")
        }
        override fun delete(file: File): Boolean = !file.exists() || file.delete()
      }
      val validator = VideoFileValidator {
        VideoMetadata("video/mp4", 1920, 1080, 0, 5_000L)
      }
      val repo = VideoWallpaperRepository(dir, validator, fs)

      // Initial prepare + promote copies once.
      repo.preparePending(source)
      assertEquals(1, copies)
      repo.promotePending(VideoWallpaperScaleMode.CENTER_CROP)
      assertEquals(VideoWallpaperScaleMode.CENTER_CROP, repo.activeScaleMode())

      // Re-prepare the exact same active source: must use pending_reuse with 0 file copies!
      repo.preparePending(source)
      assertEquals(1, copies)
      assertTrue(repo.pendingReuseFile.isFile)
      assertFalse(repo.pendingFile.exists())

      // Promote with a scale mode change updates scale mode without touching active video or copying.
      repo.promotePending(VideoWallpaperScaleMode.FIT_CENTER)
      assertEquals(1, copies)
      assertEquals(VideoWallpaperScaleMode.FIT_CENTER, repo.activeScaleMode())
      assertFalse(repo.pendingReuseFile.exists())
      assertEquals("video-payload-10mb", repo.activeFile.readText())

      // Crash recovery: journal + pending_reuse still present => rolls back uncommitted scale mode!
      File(dir, "file.mp4.scale-mode").writeText(VideoWallpaperScaleMode.CENTER_CROP.name)
      File(dir, "file.mp4.promotion-journal").writeText(VideoWallpaperScaleMode.FIT_CENTER.name)
      repo.pendingReuseFile.writeText("REUSE|stale")
      val restarted = VideoWallpaperRepository(dir, validator, fs)
      assertEquals(VideoWallpaperScaleMode.FIT_CENTER, restarted.activeScaleMode())
      assertFalse(File(dir, "file.mp4.promotion-journal").exists())
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun `ShaderProgramValidator rejects define loop bypass, counter mutation, and excessive nested loops`() {
    val defineFor = """
      #define L for
      precision mediump float;
      void main() {
        L (int i = 0; i < 4; i++) { gl_FragColor = vec4(1.0); }
      }
    """.trimIndent()
    val defineRes = ShaderProgramValidator.validate(defineFor, emptyList(), 30L)
    assertTrue(defineRes is ShaderProgramValidator.Result.Invalid)
    assertEquals(
      ShaderProgramValidator.ErrorCode.SHADER_FORBIDDEN_CONSTRUCT,
      (defineRes as ShaderProgramValidator.Result.Invalid).error.code,
    )

    val mutatedCounter = """
      precision mediump float;
      void main() {
        for (int i = 0; i < 4; i++) {
          i = 0;
          gl_FragColor = vec4(float(i));
        }
      }
    """.trimIndent()
    val mutRes = ShaderProgramValidator.validate(mutatedCounter, emptyList(), 30L)
    assertTrue(mutRes is ShaderProgramValidator.Result.Invalid)
    assertEquals(
      ShaderProgramValidator.ErrorCode.SHADER_DYNAMIC_LOOP,
      (mutRes as ShaderProgramValidator.Result.Invalid).error.code,
    )

    // Nested 33 x 33 = 1089 > 1024 must be rejected.
    val excessiveNested = """
      precision mediump float;
      void main() {
        float acc = 0.0;
        for (int i = 0; i < 33; i++) {
          for (int j = 0; j < 33; j++) {
            acc += 0.001;
          }
        }
        gl_FragColor = vec4(acc);
      }
    """.trimIndent()
    val nestedFail = ShaderProgramValidator.validate(excessiveNested, emptyList(), 30L)
    assertTrue(nestedFail is ShaderProgramValidator.Result.Invalid)
    assertEquals(
      ShaderProgramValidator.ErrorCode.SHADER_LOOP_LIMIT_EXCEEDED,
      (nestedFail as ShaderProgramValidator.Result.Invalid).error.code,
    )

    // Nested 16 x 16 = 256 <= 1024 (common 2D blur kernel) must remain valid across upgrades.
    val kernelNested = """
      precision mediump float;
      void main() {
        float acc = 0.0;
        for (int i = 0; i < 16; i++) {
          for (int j = 0; j < 16; j++) {
            acc += 0.001;
          }
        }
        gl_FragColor = vec4(acc);
      }
    """.trimIndent()
    assertTrue(ShaderProgramValidator.validate(kernelNested, emptyList(), 30L).isValid)

    // Swizzle-named loop counters (e.g. `p.x = float(x)`) must NOT be treated as mutating counter `x`.
    val swizzleCounter = """
      precision mediump float;
      void main() {
        vec2 p = vec2(0.0);
        for (int x = 0; x < 3; x++) {
          p.x = float(x);
          p.y = float(x);
        }
        gl_FragColor = vec4(p, 0.0, 1.0);
      }
    """.trimIndent()
    assertTrue(ShaderProgramValidator.validate(swizzleCounter, emptyList(), 30L).isValid)

    // `#define HDR (int i=0;;i++)` + `for HDR{}` and `#define L(x) x` + `L(for)` must BOTH be rejected.
    val macroHeaderBypass = """
      #define HDR (int i=0;;i++)
      precision mediump float;
      void main() {
        for HDR { gl_FragColor = vec4(1.0); }
      }
    """.trimIndent()
    val macroHeaderRes = ShaderProgramValidator.validate(macroHeaderBypass, emptyList(), 30L)
    assertTrue(macroHeaderRes is ShaderProgramValidator.Result.Invalid)
    assertEquals(
      ShaderProgramValidator.ErrorCode.SHADER_DYNAMIC_LOOP,
      (macroHeaderRes as ShaderProgramValidator.Result.Invalid).error.code,
    )

    val macroArgBypass = """
      #define L(x) x
      precision mediump float;
      void main() {
        L(for) (int i = 0; ; i++) { gl_FragColor = vec4(1.0); }
      }
    """.trimIndent()
    val macroArgRes = ShaderProgramValidator.validate(macroArgBypass, emptyList(), 30L)
    assertTrue(macroArgRes is ShaderProgramValidator.Result.Invalid)
    assertEquals(
      ShaderProgramValidator.ErrorCode.SHADER_DYNAMIC_LOOP,
      (macroArgRes as ShaderProgramValidator.Result.Invalid).error.code,
    )

    // `#define KILL discard` is valid ES2 GLSL.
    val defineDiscard = """
      #define KILL discard
      precision mediump float;
      void main() {
        if (false) KILL;
        gl_FragColor = vec4(1.0);
      }
    """.trimIndent()
    assertTrue(ShaderProgramValidator.validate(defineDiscard, emptyList(), 30L).isValid)

    // Nested 8 x 8 = 64 <= 1024 (with comparison `i == 2`, not assignment!) must be accepted.
    val boundedNested = """
      precision mediump float;
      void main() {
        float acc = 0.0;
        for (int i = 0; i < 8; i++) {
          if (i == 2) acc += 0.1;
          for (int j = 0; j < 8; j++) {
            acc += 0.001;
          }
        }
        gl_FragColor = vec4(acc);
      }
    """.trimIndent()
    assertTrue(ShaderProgramValidator.validate(boundedNested, emptyList(), 30L).isValid)
    // Repeat call hits L1 string cache.
    assertTrue(ShaderProgramValidator.validate(boundedNested, emptyList(), 30L).isValid)
  }

  @Test
  fun `GlRenderer program binary envelope verifies CRC32 and rejects corrupted payloads`() {
    val payload = byteArrayOf(10, 20, 30, 40, 50, 60, 70, 80)
    val encoded = GlRenderer.encodeProgramBinaryEnvelope(format = 0x8741, binary = payload)
    val decoded = GlRenderer.decodeProgramBinaryEnvelope(encoded)
    assertNotNull(decoded)
    assertEquals(0x8741, decoded!!.format)
    org.junit.Assert.assertArrayEquals(payload, decoded.binary)

    // Single-bit corruption in payload must fail CRC32 check.
    val corrupted = encoded.copyOf()
    corrupted[corrupted.size - 1] = (corrupted[corrupted.size - 1].toInt() xor 0x01).toByte()
    assertNull(GlRenderer.decodeProgramBinaryEnvelope(corrupted))

    // Truncated payload must be rejected cleanly.
    assertNull(GlRenderer.decodeProgramBinaryEnvelope(encoded.copyOf(encoded.size - 2)))
  }

  @Test
  fun `DailyScheduleMath fastOffset works across fresh cloned TimeZone instances and O(log N) immutable nextSwitch`() {
    val epoch = 1_750_000_000_000L
    val ny1 = TimeZone.getTimeZone("America/New_York")
    val ny2 = TimeZone.getTimeZone("America/New_York")
    assertFalse("Expected distinct cloned TimeZone instances", ny1 === ny2)
    assertEquals(ny1.getOffset(epoch), DailyScheduleMath.fastOffset(ny1, epoch))
    assertEquals(ny2.getOffset(epoch), DailyScheduleMath.fastOffset(ny2, epoch))

    val raw = (0 until 100).map { it * 14 }
    val immutable = DailyScheduleMath.asImmutableMinutes(
      raw.mapIndexed { idx, m -> DailyScheduleEntry(m, "/f_$idx.jpg") },
    )
    assertEquals(
      DailyScheduleMath.nextSwitchMs(raw, epoch, ny1),
      DailyScheduleMath.nextSwitchMs(immutable, epoch, ny2),
    )
  }

  private fun referenceNextStartOfWindowMillis(
    startHour: Int,
    nowMillis: Long,
    timeZone: TimeZone,
    strictlyAfterNow: Boolean,
  ): Long {
    val hour = WallpaperRotationScheduleMath.normalizeHour(startHour)
    val calendar = Calendar.getInstance(timeZone, Locale.US).apply {
      timeInMillis = nowMillis
      set(Calendar.HOUR_OF_DAY, hour)
      set(Calendar.MINUTE, 0)
      set(Calendar.SECOND, 0)
      set(Calendar.MILLISECOND, 0)
      if (timeInMillis < nowMillis || (strictlyAfterNow && timeInMillis == nowMillis)) {
        add(Calendar.DAY_OF_YEAR, 1)
        set(Calendar.HOUR_OF_DAY, hour)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
      }
    }
    return calendar.timeInMillis
  }

  private class CountingSharedPreferences(
    private val delegate: SharedPreferences,
  ) : SharedPreferences by delegate {
    val commits = AtomicInteger(0)

    override fun edit(): SharedPreferences.Editor {
      val inner = delegate.edit()
      return object : SharedPreferences.Editor {
        override fun putString(key: String?, value: String?) = apply { inner.putString(key, value) }
        override fun putStringSet(key: String?, values: MutableSet<String>?) = apply { inner.putStringSet(key, values) }
        override fun putInt(key: String?, value: Int) = apply { inner.putInt(key, value) }
        override fun putLong(key: String?, value: Long) = apply { inner.putLong(key, value) }
        override fun putFloat(key: String?, value: Float) = apply { inner.putFloat(key, value) }
        override fun putBoolean(key: String?, value: Boolean) = apply { inner.putBoolean(key, value) }
        override fun remove(key: String?) = apply { inner.remove(key) }
        override fun clear() = apply { inner.clear() }
        override fun apply() = inner.apply()
        override fun commit(): Boolean {
          commits.incrementAndGet()
          return inner.commit()
        }
      }
    }
  }
}
