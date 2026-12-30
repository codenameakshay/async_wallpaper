package com.codenameakshay.async_wallpaper

import android.app.WallpaperManager
import android.content.ComponentCallbacks2
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.util.Calendar
import java.util.GregorianCalendar
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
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

/**
 * High-intensity JVM chaos & torture test suite exercising concurrency, disk corruption recovery,
 * DST/leap-year schedule math across 20 timezones, corrupt SharedPreferences JSON recovery,
 * 16-thread singleflight URL coalescing, and silent WallpaperManager.setStream() == 0 failures.
 */
class ChaosReliabilityTortureTest {
  private lateinit var tempDir: File

  @Before
  fun setUp() {
    tempDir = Files.createTempDirectory("chaos-reliability-torture").toFile()
    WallpaperFastCache.clearAllInDir(tempDir)
  }

  @After
  fun tearDown() {
    WallpaperFastCache.clearAllInDir(tempDir)
    tempDir.deleteRecursively()
  }

  @Test
  fun `URL and prepared disk caches survive magic corruption, CRC32 flips, truncation, and trailing garbage`() {
    val nowMs = 1_760_000_000_000L
    val url = "https://cdn.example.com/chaos/photo.jpg"
    val urlPayload = ByteArray(8192) { ((it * 73 + 19) and 0xFF).toByte() }
    val urlEntry = WallpaperFastCache.CachedUrlEntry(
      bytes = urlPayload,
      contentType = "image/jpeg",
      expiresAtEpochMs = nowMs + 3_600_000L,
      etag = "\"chaos-v1\"",
      lastModified = "Wed, 21 Oct 2026 07:28:00 GMT",
      contentFingerprint = WallpaperFastCache.bytesFingerprint(urlPayload),
    )

    val urlDir = File(tempDir, "aw_url_cache")
    fun writeValidUrl(): File {
      WallpaperFastCache.writeUrlToDiskSync(tempDir, url, urlEntry)
      return urlDir.listFiles { f -> f.name.endsWith(".bin") }!!.single()
    }

    // 1. Corrupt magic header
    var urlBin = writeValidUrl()
    val badMagic = urlBin.readBytes()
    badMagic[0] = (badMagic[0].toInt() xor 0xFF).toByte()
    urlBin.writeBytes(badMagic)
    assertNull(WallpaperFastCache.readUrlFromDiskDir(tempDir, url, nowMs + 1_000L))
    assertFalse("Bad-magic URL cache file must be deleted", urlBin.exists())

    // 2. Corrupt CRC32 at multiple positions (header-adjacent payload byte, middle, CRC tail)
    for (offsetFromEnd in intArrayOf(1, 5, 20, 4096)) {
      urlBin = writeValidUrl()
      val bytes = urlBin.readBytes()
      val idx = (bytes.size - offsetFromEnd).coerceAtLeast(12)
      bytes[idx] = (bytes[idx].toInt() xor 0xAA).toByte()
      urlBin.writeBytes(bytes)
      assertNull(
        "Corrupted byte at offsetFromEnd=$offsetFromEnd must be rejected",
        WallpaperFastCache.readUrlFromDiskDir(tempDir, url, nowMs + 1_000L, allowStaleForRevalidation = true),
      )
      assertFalse(urlBin.exists())
    }

    // 3. Truncated files at multiple lengths
    val fullUrlBytes = writeValidUrl().readBytes()
    for (truncLen in intArrayOf(0, 2, 4, 10, fullUrlBytes.size / 2, fullUrlBytes.size - 1)) {
      urlBin = writeValidUrl()
      urlBin.writeBytes(fullUrlBytes.copyOf(truncLen))
      assertNull(
        "Truncated URL file (len=$truncLen) must return null cleanly",
        WallpaperFastCache.readUrlFromDiskDir(tempDir, url, nowMs + 1_000L, allowStaleForRevalidation = true),
      )
    }

    // 4. Trailing garbage bytes appended
    urlBin = writeValidUrl()
    urlBin.writeBytes(fullUrlBytes + byteArrayOf(0x01, 0x02, 0x03))
    assertNull(WallpaperFastCache.readUrlFromDiskDir(tempDir, url, nowMs + 1_000L))
    assertFalse(urlBin.exists())

    // 5. Subsequent valid write recovers cleanly
    writeValidUrl()
    val recoveredUrl = WallpaperFastCache.readUrlFromDiskDir(tempDir, url, nowMs + 1_000L)
    assertNotNull(recoveredUrl)
    assertArrayEquals(urlPayload, recoveredUrl!!.bytes)

    // Repeat full corruption matrix for prepared stream cache (AWP1)
    val prepKey = "file:/storage/chaos.jpg:10:20:30|1080x2400|CENTER_CROP"
    val prepPayload = ByteArray(16_384) { ((it * 131 + 7) and 0xFF).toByte() }
    val prepDir = File(tempDir, "aw_prepared_cache")
    fun writeValidPrep(): File {
      WallpaperFastCache.writePreparedStreamToDiskSync(tempDir, prepKey, prepPayload)
      return prepDir.listFiles { f -> f.name.endsWith(".bin") }!!.single()
    }

    val fullPrepBytes = writeValidPrep().readBytes()
    // Bad magic
    var prepBin = writeValidPrep()
    prepBin.writeBytes(fullPrepBytes.copyOf().apply { this[3] = (this[3].toInt() xor 0xFF).toByte() })
    assertNull(WallpaperFastCache.readPreparedStreamFromDiskDir(tempDir, prepKey))
    assertFalse(prepBin.exists())

    // Corrupt CRC32 and payload bytes
    for (idx in intArrayOf(8, fullPrepBytes.size / 2, fullPrepBytes.size - 9, fullPrepBytes.size - 1)) {
      prepBin = writeValidPrep()
      val mutated = fullPrepBytes.copyOf()
      mutated[idx] = (mutated[idx].toInt() xor 0x55).toByte()
      prepBin.writeBytes(mutated)
      assertNull(WallpaperFastCache.readPreparedStreamFromDiskDir(tempDir, prepKey))
      assertFalse(prepBin.exists())
    }

    // Truncated files
    for (truncLen in intArrayOf(0, 3, 7, 12, fullPrepBytes.size - 4)) {
      prepBin = writeValidPrep()
      prepBin.writeBytes(fullPrepBytes.copyOf(truncLen))
      assertNull(WallpaperFastCache.readPreparedStreamFromDiskDir(tempDir, prepKey))
    }

    // Trailing bytes
    prepBin = writeValidPrep()
    prepBin.writeBytes(fullPrepBytes + byteArrayOf(0x7F))
    assertNull(WallpaperFastCache.readPreparedStreamFromDiskDir(tempDir, prepKey))
    assertFalse(prepBin.exists())

    // Recovery after corruption
    writeValidPrep()
    assertArrayEquals(prepPayload, WallpaperFastCache.readPreparedStreamFromDiskDir(tempDir, prepKey))
  }

  @Test
  fun `concurrent clearAllInDir vs disk writers never throws, leaves no temp files, and blocks resurrection`() {
    val nowMs = 1_760_000_000_000L
    val payload = ByteArray(4096) { (it and 0xFF).toByte() }
    val pool = Executors.newFixedThreadPool(12)
    val startGate = CountDownLatch(1)
    val failure = AtomicReference<Throwable?>()
    try {
      val futures = (0 until 12).map { workerId ->
        pool.submit {
          try {
            assertTrue(startGate.await(5, TimeUnit.SECONDS))
            if (workerId < 8) {
              for (round in 0 until 40) {
                val url = "https://cdn.example.com/race_${workerId}_$round.jpg"
                val entry = WallpaperFastCache.CachedUrlEntry(
                  bytes = payload,
                  contentType = "image/jpeg",
                  expiresAtEpochMs = nowMs + 60_000L,
                )
                WallpaperFastCache.writeUrlToDiskSync(tempDir, url, entry)
                WallpaperFastCache.readUrlFromDiskDir(tempDir, url, nowMs + 1_000L)?.let {
                  assertArrayEquals(payload, it.bytes)
                }
                val prepKey = "prep_${workerId}_$round"
                WallpaperFastCache.writePreparedStreamToDiskSync(tempDir, prepKey, payload)
                WallpaperFastCache.readPreparedStreamFromDiskDir(tempDir, prepKey)?.let {
                  assertArrayEquals(payload, it)
                }
              }
            } else {
              for (round in 0 until 25) {
                WallpaperFastCache.clearAllInDir(tempDir)
                Thread.yield()
              }
            }
          } catch (t: Throwable) {
            failure.compareAndSet(null, t)
          }
        }
      }
      startGate.countDown()
      futures.forEach { it.get(30, TimeUnit.SECONDS) }
      failure.get()?.let { throw AssertionError("Concurrent cache chaos failed", it) }

      // Final clear leaves zero .bin or .tmp files and stale-generation write cannot resurrect entries.
      WallpaperFastCache.clearAllInDir(tempDir)
      val staleUrl = "https://cdn.example.com/stale_resurrect.jpg"
      val staleEntry = WallpaperFastCache.CachedUrlEntry(
        bytes = payload,
        contentType = "image/jpeg",
        expiresAtEpochMs = nowMs + 60_000L,
      )
      WallpaperFastCache.writeUrlToDiskSync(tempDir, staleUrl, staleEntry, expectedGeneration = 0L)
      WallpaperFastCache.writePreparedStreamToDiskSync(tempDir, "stale-prep", payload, expectedGeneration = 0L)

      assertNull(WallpaperFastCache.readUrlFromDiskDir(tempDir, staleUrl, nowMs + 1_000L))
      assertNull(WallpaperFastCache.readPreparedStreamFromDiskDir(tempDir, "stale-prep"))

      val leftoverUrlFiles = File(tempDir, "aw_url_cache").listFiles().orEmpty()
      val leftoverPrepFiles = File(tempDir, "aw_prepared_cache").listFiles().orEmpty()
      assertEquals(0, leftoverUrlFiles.size)
      assertEquals(0, leftoverPrepFiles.size)
    } finally {
      pool.shutdownNow()
    }
  }

  @Test
  fun `singleflight URL coalescer deduplicates 16 threads, isolates distinct keys, and recovers after failures`() {
    val pool = Executors.newFixedThreadPool(16)
    try {
      // 1. 16 threads on the same URL execute exactly 1 leader fetch
      val singleKeyExecutions = AtomicInteger(0)
      val ready1 = CountDownLatch(16)
      val gate1 = CountDownLatch(1)
      val sameKeyFutures = (0 until 16).map {
        pool.submit<ByteArray> {
          ready1.countDown()
          assertTrue(gate1.await(5, TimeUnit.SECONDS))
          WallpaperFastCache.coalesceUrlFetch("https://cdn.example.com/16way.jpg") {
            singleKeyExecutions.incrementAndGet()
            Thread.sleep(150)
            byteArrayOf(1, 2, 3, 4)
          }
        }
      }
      assertTrue(ready1.await(5, TimeUnit.SECONDS))
      gate1.countDown()
      sameKeyFutures.forEach { future ->
        assertArrayEquals(byteArrayOf(1, 2, 3, 4), future.get(10, TimeUnit.SECONDS))
      }
      assertEquals(1, singleKeyExecutions.get())

      // 2. 16 threads on a failing URL execute 1 leader, all 16 fail cleanly, and next 16-thread wave succeeds
      val failExecutions = AtomicInteger(0)
      val ready2 = CountDownLatch(16)
      val gate2 = CountDownLatch(1)
      val failFutures = (0 until 16).map {
        pool.submit<Boolean> {
          ready2.countDown()
          assertTrue(gate2.await(5, TimeUnit.SECONDS))
          val thrown = runCatching {
            WallpaperFastCache.coalesceUrlFetch<String>("https://cdn.example.com/16way-fail.jpg") {
              failExecutions.incrementAndGet()
              Thread.sleep(150)
              throw IOException("upstream 503")
            }
          }.exceptionOrNull()
          thrown is IOException
        }
      }
      assertTrue(ready2.await(5, TimeUnit.SECONDS))
      gate2.countDown()
      failFutures.forEach { future ->
        assertTrue("Every waiter must observe leader IOException", future.get(10, TimeUnit.SECONDS))
      }
      assertEquals(1, failExecutions.get())

      val recoverExecutions = AtomicInteger(0)
      val ready3 = CountDownLatch(16)
      val gate3 = CountDownLatch(1)
      val recoverFutures = (0 until 16).map {
        pool.submit<String> {
          ready3.countDown()
          assertTrue(gate3.await(5, TimeUnit.SECONDS))
          WallpaperFastCache.coalesceUrlFetch("https://cdn.example.com/16way-fail.jpg") {
            recoverExecutions.incrementAndGet()
            Thread.sleep(150)
            "recovered-ok"
          }
        }
      }
      assertTrue(ready3.await(5, TimeUnit.SECONDS))
      gate3.countDown()
      recoverFutures.forEach { future ->
        assertEquals("recovered-ok", future.get(10, TimeUnit.SECONDS))
      }
      assertEquals(1, recoverExecutions.get())

      // 3. 16 threads across 4 distinct keys execute 4 leaders concurrently (no global lock)
      val multiKeyExecutions = AtomicInteger(0)
      val allFourStarted = CountDownLatch(4)
      val allThreadsAtGate = CountDownLatch(16)
      val gate4 = CountDownLatch(1)
      val multiFutures = (0 until 16).map { idx ->
        val key = "https://cdn.example.com/multi_${idx % 4}.jpg"
        pool.submit<String> {
          allThreadsAtGate.countDown()
          assertTrue(gate4.await(5, TimeUnit.SECONDS))
          WallpaperFastCache.coalesceUrlFetch(key) {
            multiKeyExecutions.incrementAndGet()
            allFourStarted.countDown()
            assertTrue("Distinct keys must run concurrently", allFourStarted.await(5, TimeUnit.SECONDS))
            Thread.sleep(80)
            key
          }
        }
      }
      assertTrue(allThreadsAtGate.await(5, TimeUnit.SECONDS))
      gate4.countDown()
      for (i in 0 until 16) {
        assertEquals("https://cdn.example.com/multi_${i % 4}.jpg", multiFutures[i].get(10, TimeUnit.SECONDS))
      }
      assertEquals(4, multiKeyExecutions.get())
    } finally {
      pool.shutdownNow()
    }
  }

  @Test
  fun `DST, timezone, and leap-year schedule math matches reference oracles across 20 timezones`() {
    val timeZones = listOf(
      "UTC",
      "America/New_York",
      "America/Los_Angeles",
      "America/Phoenix",
      "America/St_Johns",
      "America/Santiago",
      "America/Sao_Paulo",
      "Europe/London",
      "Europe/Berlin",
      "Europe/Dublin",
      "Africa/Cairo",
      "Asia/Tehran",
      "Asia/Kolkata",
      "Asia/Kathmandu",
      "Asia/Tokyo",
      "Australia/Sydney",
      "Australia/Lord_Howe",
      "Pacific/Auckland",
      "Pacific/Chatham",
      "Pacific/Honolulu",
    ).map { TimeZone.getTimeZone(it) }

    // Key UTC instants covering leap years (2024-02-28/29, 2028-02-29), non-leap Feb 28 (2026),
    // Northern & Southern Hemisphere spring-forward and fall-back DST windows.
    val sampleInstants = listOf(
      utcEpochMs(2024, Calendar.FEBRUARY, 28, 23, 30),
      utcEpochMs(2024, Calendar.FEBRUARY, 29, 0, 15),
      utcEpochMs(2024, Calendar.FEBRUARY, 29, 23, 45),
      utcEpochMs(2024, Calendar.MARCH, 10, 6, 30),   // US spring-forward
      utcEpochMs(2024, Calendar.MARCH, 31, 0, 30),   // EU spring-forward
      utcEpochMs(2024, Calendar.APRIL, 6, 15, 30),   // AU/NZ fall-back
      utcEpochMs(2024, Calendar.OCTOBER, 5, 15, 30), // AU spring-forward
      utcEpochMs(2024, Calendar.OCTOBER, 27, 0, 30), // EU fall-back
      utcEpochMs(2024, Calendar.NOVEMBER, 3, 5, 30), // US fall-back
      utcEpochMs(2026, Calendar.FEBRUARY, 28, 23, 59),
      utcEpochMs(2026, Calendar.MARCH, 8, 6, 59),
      utcEpochMs(2028, Calendar.FEBRUARY, 29, 12, 0),
    )

    // Schedule hitting midnight, 01:30, 02:15 (spring-forward gap hour), 02:45, 03:00, noon, 23:45
    val plainMinutes = listOf(0, 90, 135, 165, 180, 720, 1425)
    val scheduleMinutes = DailyScheduleMath.asImmutableMinutes(
      plainMinutes.map { DailyScheduleEntry(it, "/entry_$it.jpg") },
    )

    for (tz in timeZones) {
      for (nowMs in sampleInstants) {
        // 1. Verify DailyScheduleMath.ownerIndexAt and nextSwitchMs against independent Calendar oracle
        val expectedOwnerNow = referenceOwnerIndexAt(plainMinutes, nowMs, tz)
        val ownerNow = DailyScheduleMath.ownerIndexAt(scheduleMinutes, nowMs, tz)
        assertEquals(
          "DailyScheduleMath.ownerIndexAt mismatch for tz=${tz.id} now=$nowMs",
          expectedOwnerNow,
          ownerNow,
        )

        val expectedNext = referenceNextSwitchMs(plainMinutes, nowMs, tz)
        val actualNext = DailyScheduleMath.nextSwitchMs(scheduleMinutes, nowMs, tz)
        assertEquals(
          "DailyScheduleMath.nextSwitchMs mismatch for tz=${tz.id} now=$nowMs",
          expectedNext,
          actualNext,
        )
        assertNotNull(actualNext)
        val next = actualNext!!
        assertTrue("nextSwitch must be strictly after nowMs", next > nowMs)
        assertEquals("nextSwitch must align to whole minute", 0L, Math.floorMod(next, 60_000L))
        val expectedOwnerNext = referenceOwnerIndexAt(plainMinutes, next, tz)
        val ownerNext = DailyScheduleMath.ownerIndexAt(scheduleMinutes, next, tz)
        assertEquals(
          "DailyScheduleMath.ownerIndexAt(next) mismatch for tz=${tz.id} next=$next",
          expectedOwnerNext,
          ownerNext,
        )
        assertTrue("Owner must change at nextSwitch for tz=${tz.id}", ownerNow != ownerNext)

        // 2. Verify WallpaperRotationScheduleMath.nextStartOfWindowMillis against Calendar oracle
        for (startHour in intArrayOf(0, 2, 3, 23)) {
          for (strictlyAfter in booleanArrayOf(false, true)) {
            val expectedWindow = referenceNextStartOfWindowMillis(startHour, nowMs, tz, strictlyAfter)
            val actualWindow = WallpaperRotationScheduleMath.nextStartOfWindowMillis(
              startHour = startHour,
              nowMillis = nowMs,
              timeZone = tz,
              locale = Locale.US,
              strictlyAfterNow = strictlyAfter,
            )
            assertEquals(
              "Rotation nextStartOfWindowMillis mismatch for tz=${tz.id} now=$nowMs hour=$startHour strict=$strictlyAfter",
              expectedWindow,
              actualWindow,
            )
          }
        }
      }
    }
  }

  @Test
  fun `corrupt SharedPreferences JSON and wrong-type keys recover cleanly in Rotation and DailySchedule stores`() {
    val rotPrefs = MemorySharedPreferences()
    val rotStore = WallpaperRotationStore(rotPrefs)

    val corruptJsonCases = listOf("", "   ", "{}", "[]", "[not-json", "{\"a\":1}")
    for (badJson in corruptJsonCases) {
      assertTrue(
        rotPrefs.edit()
          .putBoolean("is_running", true)
          .putString("local_sources", badJson)
          .putString("shuffle_order", badJson)
          .commit(),
      )
      assertNull("Corrupt rotation sources '$badJson' must not produce config", rotStore.getConfig())
      assertEquals(emptyList<Int>(), rotStore.getShuffleOrder())
      assertNotNull(rotStore.getStatusData())
    }
    // Array of blank/null entries also degrades safely without throwing
    assertTrue(
      rotPrefs.edit()
        .putBoolean("is_running", true)
        .putString("local_sources", "[null, \"\"]")
        .putString("shuffle_order", "[null, \"\"]")
        .commit(),
    )
    assertNull(rotStore.getConfig())
    assertNotNull(rotStore.getStatusData())

    // Wrong value types stored under boolean/int/long keys must not throw ClassCastException
    assertTrue(
      rotPrefs.edit()
        .putString("is_running", "corrupted-bool")
        .putString("current_index", "corrupted-int")
        .putString("next_run_epoch_ms", "corrupted-long")
        .putString("schedules_pending", "corrupted-bool")
        .commit(),
    )
    assertFalse(rotStore.isRunning())
    assertEquals(0, rotStore.getCurrentIndex())
    assertEquals(0L, rotStore.getNextRunEpochMs())
    assertFalse(rotStore.areSchedulesPending())
    assertNotNull(rotStore.getStatusData())

    // Subsequent valid save recovers rotation store cleanly
    val validRotConfig = StoredWallpaperRotationConfig(
      localSources = listOf("/valid/a.jpg", "/valid/b.jpg"),
      requestedSourceCount = 2,
      target = 0,
      intervalMinutes = 30,
      enableIntervalTrigger = true,
      enableChargingTrigger = false,
      enableTimeOfDayTrigger = false,
      activeHoursStart = 0,
      activeHoursEnd = 23,
      orderType = WallpaperRotationStore.ORDER_TYPE_SEQUENTIAL,
    )
    assertTrue(rotStore.saveConfig(validRotConfig))
    assertEquals(validRotConfig.localSources, rotStore.getConfig()!!.localSources)

    // DailyScheduleStore corruption matrix
    val dailyPrefs = MemorySharedPreferences()
    val dailyStore = DailyScheduleStore(dailyPrefs)
    val corruptDailyCases = listOf(
      "",
      "not-json",
      "{}",
      "[]",
      "[{\"minute\":\"bad\",\"path\":\"/a.jpg\"}]",
      "[{\"minute\":-1,\"path\":\"/a.jpg\"},{\"minute\":60,\"path\":\"/b.jpg\"}]",
      "[{\"minute\":1440,\"path\":\"/a.jpg\"},{\"minute\":60,\"path\":\"/b.jpg\"}]",
      "[{\"minute\":60,\"path\":\"/a.jpg\"},{\"minute\":60,\"path\":\"/b.jpg\"}]",
      "[{\"minute\":60,\"path\":\"   \"},{\"minute\":120,\"path\":\"/b.jpg\"}]",
      "[{\"minute\":60,\"path\":\"/only_one.jpg\"}]",
    )
    for (badJson in corruptDailyCases) {
      assertTrue(
        dailyPrefs.edit()
          .putBoolean("is_running", true)
          .putString("entries", badJson)
          .putInt("target", 0)
          .commit(),
      )
      assertNull("Corrupt daily entries '$badJson' must return null", dailyStore.getSchedule())
    }

    // Wrong-type values under DailyScheduleStore keys
    assertTrue(
      dailyPrefs.edit()
        .putString("is_running", "bad-bool")
        .putString("last_applied_index", "bad-int")
        .putString("next_switch_epoch_ms", "bad-long")
        .commit(),
    )
    assertFalse(dailyStore.isRunning())
    assertNull(dailyStore.getLastAppliedIndex(4))
    assertEquals(0L, dailyStore.getNextSwitchEpochMs())

    // Subsequent valid save recovers daily schedule store cleanly
    val validDaily = StoredDailySchedule(
      entries = listOf(
        DailyScheduleEntry(0, "/daily/morning.jpg"),
        DailyScheduleEntry(720, "/daily/night.jpg"),
      ),
      target = 0,
    )
    assertTrue(dailyStore.save(validDaily, appliedIndex = 0))
    assertEquals(2, dailyStore.getSchedule()!!.entries.size)
  }

  @Test
  fun `WallpaperManager setStream zero silent-failure detection and non-monotonic OEM ID latch`() {
    // 1. Single target silent failures across non-positive returns
    for (ret in intArrayOf(0, -1, -42)) {
      assertThrows(IOException::class.java) {
        StaticWallpaperEngine.verifyNonPositiveSetStreamResult(
          isCombined = false,
          beforePrimaryId = 100,
          beforeSecondaryId = -1,
          queryPrimaryId = { 100 },
          querySecondaryId = { -1 },
          returnedId = ret,
        )
      }
      // Also fail when beforePrimaryId <= 0 and afterPrimaryId <= 0
      assertThrows(IOException::class.java) {
        StaticWallpaperEngine.verifyNonPositiveSetStreamResult(
          isCombined = false,
          beforePrimaryId = -1,
          beforeSecondaryId = -1,
          queryPrimaryId = { -1 },
          querySecondaryId = { -1 },
          returnedId = ret,
        )
      }
    }

    // 2. Combined BOTH silent failure when neither home nor lock ID changed
    assertThrows(IOException::class.java) {
      StaticWallpaperEngine.verifyNonPositiveSetStreamResult(
        isCombined = true,
        beforePrimaryId = 50,
        beforeSecondaryId = 60,
        queryPrimaryId = { 50 },
        querySecondaryId = { 60 },
        returnedId = 0,
      )
    }

    // 3. Combined BOTH succeeds when either home OR lock ID changed despite 0 return
    assertEquals(
      51,
      StaticWallpaperEngine.verifyNonPositiveSetStreamResult(
        isCombined = true,
        beforePrimaryId = 50,
        beforeSecondaryId = 60,
        queryPrimaryId = { 51 },
        querySecondaryId = { 60 },
        returnedId = 0,
      ),
    )
    assertEquals(
      50,
      StaticWallpaperEngine.verifyNonPositiveSetStreamResult(
        isCombined = true,
        beforePrimaryId = 50,
        beforeSecondaryId = 60,
        queryPrimaryId = { 50 },
        querySecondaryId = { 61 },
        returnedId = 0,
      ),
    )

    // 4. Non-monotonic OEM IDs on FLAG_LOCK also trigger session latch and clearAll resets it
    WallpaperFastCache.clearAllInDir(tempDir)
    assertFalse(WallpaperFastCache.isNonMonotonicDetected())
    WallpaperFastCache.recordApplied(WallpaperManager.FLAG_LOCK, 99, "lock-key-1")
    assertFalse(WallpaperFastCache.isNonMonotonicDetected())
    WallpaperFastCache.recordApplied(WallpaperManager.FLAG_LOCK, 99, "lock-key-2")
    assertTrue(WallpaperFastCache.isNonMonotonicDetected())
    WallpaperFastCache.clearAllInDir(tempDir)
    assertFalse(WallpaperFastCache.isNonMonotonicDetected())
  }

  @Suppress("DEPRECATION")
  @Test
  fun `16-thread concurrent hammer on RAM caches, IoBufferPool, fingerprints, and shader validator`() {
    val pool = Executors.newFixedThreadPool(16)
    val startGate = CountDownLatch(1)
    val failure = AtomicReference<Throwable?>()
    val validShader = """
      precision mediump float;
      uniform float u_time;
      uniform vec2 u_resolution;
      varying vec2 v_uv;
      void main() {
        gl_FragColor = vec4(v_uv.x, v_uv.y, 0.5 + 0.5 * sin(u_time), 1.0);
      }
    """.trimIndent()
    try {
      val futures = (0 until 16).map { workerId ->
        pool.submit {
          try {
            assertTrue(startGate.await(5, TimeUnit.SECONDS))
            val payload = ByteArray(16 * 1024) { ((it + workerId * 37) and 0xFF).toByte() }
            val expectedFp = WallpaperFastCache.bytesFingerprint(payload)
            for (iter in 0 until 60) {
              val key = "hammer_${workerId}_${iter % 4}"
              WallpaperFastCache.putPreparedStream(key, payload)
              WallpaperFastCache.getPreparedStream(key)?.let { cached ->
                assertEquals(payload.size, cached.size)
              }

              val buf = IoBufferPool.acquire()
              try {
                buf[0] = workerId.toByte()
                buf[buf.size - 1] = iter.toByte()
              } finally {
                IoBufferPool.release(buf)
              }

              assertEquals(expectedFp, WallpaperFastCache.bytesFingerprint(payload))

              val shaderRes = ShaderProgramValidator.validate(
                "$validShader\n// worker $workerId iter ${iter % 5}",
                emptyList(),
                30L,
                true,
              )
              assertTrue(shaderRes.isValid)

              if (iter % 15 == 0) {
                val level = when (workerId % 3) {
                  0 -> ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
                  1 -> ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE
                  else -> ComponentCallbacks2.TRIM_MEMORY_BACKGROUND
                }
                WallpaperFastCache.applyMemoryTrimLevel(level)
              }
            }
          } catch (t: Throwable) {
            failure.compareAndSet(null, t)
          }
        }
      }
      startGate.countDown()
      futures.forEach { it.get(30, TimeUnit.SECONDS) }
      failure.get()?.let { throw AssertionError("16-thread RAM chaos hammer failed", it) }
    } finally {
      pool.shutdownNow()
    }
  }

  private fun utcEpochMs(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long {
    val cal = GregorianCalendar(TimeZone.getTimeZone("UTC"), Locale.US)
    cal.clear()
    cal.set(year, month, day, hour, minute, 0)
    return cal.timeInMillis
  }

  private fun referenceOwnerIndexAt(plainMinutes: List<Int>, epochMs: Long, tz: TimeZone): Int {
    val cal = Calendar.getInstance(tz, Locale.US)
    cal.timeInMillis = epochMs
    val minuteOfDay = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
    var bestIdx = -1
    var bestMin = Int.MIN_VALUE
    var maxIdx = 0
    var maxMin = Int.MIN_VALUE
    for (i in 0 until plainMinutes.size) {
      val m = plainMinutes[i]
      if (m > maxMin) {
        maxMin = m
        maxIdx = i
      }
      if (m <= minuteOfDay && (bestIdx == -1 || m > bestMin)) {
        bestIdx = i
        bestMin = m
      }
    }
    return if (bestIdx != -1) bestIdx else maxIdx
  }

  private fun referenceNextSwitchMs(plainMinutes: List<Int>, nowMs: Long, tz: TimeZone): Long? {
    val floorMin = Math.floorDiv(nowMs, 60_000L) * 60_000L
    val ownerNow = referenceOwnerIndexAt(plainMinutes, floorMin, tz)
    var candidate = floorMin + 60_000L
    for (step in 0 until 3 * 1440) {
      if (referenceOwnerIndexAt(plainMinutes, candidate, tz) != ownerNow) {
        return candidate
      }
      candidate += 60_000L
    }
    return null
  }

  private fun referenceNextStartOfWindowMillis(
    startHour: Int,
    nowMillis: Long,
    timeZone: TimeZone,
    strictlyAfterNow: Boolean,
  ): Long {
    val cal = Calendar.getInstance(timeZone, Locale.US).apply {
      timeInMillis = nowMillis
      set(Calendar.HOUR_OF_DAY, startHour)
      set(Calendar.MINUTE, 0)
      set(Calendar.SECOND, 0)
      set(Calendar.MILLISECOND, 0)
      if (timeInMillis < nowMillis || (strictlyAfterNow && timeInMillis == nowMillis)) {
        add(Calendar.DAY_OF_YEAR, 1)
        set(Calendar.HOUR_OF_DAY, startHour)
        set(Calendar.MINUTE, 0)
        set(Calendar.SECOND, 0)
        set(Calendar.MILLISECOND, 0)
      }
    }
    return cal.timeInMillis
  }
}
