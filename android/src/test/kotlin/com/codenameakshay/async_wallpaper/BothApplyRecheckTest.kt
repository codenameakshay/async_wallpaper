package com.codenameakshay.async_wallpaper

import android.app.WallpaperManager
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.Future
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.withLock
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class BothApplyRecheckTest {
  @Before
  fun verifyMutationLockUnlockedBeforeTest() {
    assertFalse(
      "wallpaperMutationLock must be unlocked before test starts",
      wallpaperMutationLock.isLocked,
    )
  }

  @After
  fun verifyMutationLockUnlockedAfterTest() {
    val stillLocked = wallpaperMutationLock.isLocked
    while (wallpaperMutationLock.isHeldByCurrentThread) {
      wallpaperMutationLock.unlock()
    }
    assertFalse(
      "wallpaperMutationLock remained locked after test finished",
      stillLocked,
    )
  }

  @Test
  fun `a rotation that changes home before the lock is taken cannot yield a false BOTH success`() {
    assertMidFlightRotationRechecksUnderLock(
      namePrefix = "both-recheck-home",
      initialHome = true,
      initialLock = false,
      mutateUnderLock = { home, _ -> home.set(false) },
    )
  }

  @Test
  fun `a rotation that changes lock before the lock is taken cannot yield a false BOTH success`() {
    assertMidFlightRotationRechecksUnderLock(
      namePrefix = "both-recheck-lock",
      initialHome = false,
      initialLock = true,
      mutateUnderLock = { _, lock -> lock.set(false) },
    )
  }

  @Test
  fun `bothScreensAlreadyApplied returns false without probing while mutation lock is held`() {
    runConcurrent(threads = 1, namePrefix = "both-already-applied-busy") {
      val writerHoldsLock = latch()
      val releaseWriter = latch()
      val isAppliedCalls = AtomicInteger(0)

      val writer = executor.submit {
        wallpaperMutationLock.withLock {
          writerHoldsLock.countDown()
          check(releaseWriter.await(WORKER_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            "Timed out waiting to release writer lock"
          }
        }
      }
      assertTrue(
        "Timed out waiting for writer to acquire wallpaperMutationLock",
        writerHoldsLock.await(MAIN_TIMEOUT_SECONDS, TimeUnit.SECONDS),
      )

      val alreadyApplied = bothScreensAlreadyApplied {
        isAppliedCalls.incrementAndGet()
        true
      }

      assertFalse(
        "bothScreensAlreadyApplied must return false when wallpaperMutationLock is held",
        alreadyApplied,
      )
      assertEquals(
        "bothScreensAlreadyApplied must not invoke isApplied while lock is held",
        0,
        isAppliedCalls.get(),
      )
      assertTrue(
        "writer must keep holding wallpaperMutationLock after busy check",
        wallpaperMutationLock.isLocked,
      )
      assertFalse(
        "caller must not hold wallpaperMutationLock after busy check",
        wallpaperMutationLock.isHeldByCurrentThread,
      )

      releaseWriter.countDown()
      writer.get(MAIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    }
  }

  @Test
  fun `bothScreensAlreadyApplied prevents a torn read when a writer swaps screens`() {
    runConcurrent(threads = 1, namePrefix = "both-already-applied-atomicity") {
      val homeShowsRequest = AtomicBoolean(true)
      val lockShowsRequest = AtomicBoolean(false)
      val writerThread = AtomicReference<Thread>()
      val writerFutureRef = AtomicReference<Future<*>>()
      val writerQueued = AtomicBoolean(false)
      val checkedFlags = mutableListOf<Int>()

      val alreadyApplied = bothScreensAlreadyApplied { flag ->
        checkedFlags += flag
        when (flag) {
          WallpaperManager.FLAG_SYSTEM -> {
            val home = homeShowsRequest.get()
            val future = executor.submit {
              writerThread.set(Thread.currentThread())
              wallpaperMutationLock.withLock {
                homeShowsRequest.set(false)
                lockShowsRequest.set(true)
              }
            }
            writerFutureRef.set(future)
            writerQueued.set(
              awaitQueuedOnMutationLock(writerThread, future, "screen-swapping writer"),
            )
            home
          }
          WallpaperManager.FLAG_LOCK -> lockShowsRequest.get()
          else -> false
        }
      }

      assertFalse(
        "bothScreensAlreadyApplied must not observe a torn read across home and lock",
        alreadyApplied,
      )
      assertEquals(
        listOf(WallpaperManager.FLAG_SYSTEM, WallpaperManager.FLAG_LOCK),
        checkedFlags,
      )
      assertTrue(
        "writer must wait on wallpaperMutationLock until bothScreensAlreadyApplied finishes",
        writerQueued.get(),
      )

      val writerFuture = checkNotNull(writerFutureRef.get()) {
        "screen-swapping writer was never launched"
      }
      writerFuture.get(MAIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)

      assertFalse("writer should have cleared home after acquiring lock", homeShowsRequest.get())
      assertTrue("writer should have updated lock after acquiring lock", lockShowsRequest.get())
      assertFalse(
        "wallpaperMutationLock must be unlocked after writer completes",
        wallpaperMutationLock.isLocked,
      )
    }
  }

  @Test
  fun `bothScreensAlreadyApplied returns true under lock when both screens match`() {
    val queriedFlags = mutableListOf<Int>()
    val lockHeld = mutableListOf<Boolean>()

    val alreadyApplied = bothScreensAlreadyApplied { flag ->
      queriedFlags += flag
      lockHeld += wallpaperMutationLock.isHeldByCurrentThread
      true
    }

    assertTrue("bothScreensAlreadyApplied should return true when both screens match", alreadyApplied)
    assertEquals(
      listOf(WallpaperManager.FLAG_SYSTEM, WallpaperManager.FLAG_LOCK),
      queriedFlags,
    )
    assertEquals(listOf(true, true), lockHeld)
    assertFalse(
      "bothScreensAlreadyApplied must release wallpaperMutationLock on return",
      wallpaperMutationLock.isLocked,
    )
  }

  @Test
  fun `bothScreensAlreadyApplied releases lock when isApplied throws`() {
    val lockHeldBeforeThrow = AtomicBoolean(false)
    val failure = try {
      bothScreensAlreadyApplied {
        lockHeldBeforeThrow.set(wallpaperMutationLock.isHeldByCurrentThread)
        throw IllegalStateException("cache probe failed")
      }
      null
    } catch (expected: IllegalStateException) {
      expected
    }

    assertEquals("cache probe failed", failure?.message)
    assertTrue(
      "bothScreensAlreadyApplied must hold wallpaperMutationLock while probing",
      lockHeldBeforeThrow.get(),
    )
    assertFalse(
      "bothScreensAlreadyApplied must release wallpaperMutationLock when isApplied throws",
      wallpaperMutationLock.isLocked,
    )
  }

  @Test
  fun `applySingleScreen holds mutation lock across setStream and recordApplied`() {
    runConcurrent(threads = 1, namePrefix = "single-screen-record") {
      val osWallpaperId = AtomicInteger(0)
      val lockHeldDuringApply = AtomicBoolean(false)
      val lockHeldDuringRecordApplied = AtomicBoolean(false)
      val rotationQueued = AtomicBoolean(false)
      val rotationThread = AtomicReference<Thread>()
      val rotationFutureRef = AtomicReference<Future<*>>()
      val recordedId = AtomicInteger(-1)

      applySingleScreen(
        apply = {
          lockHeldDuringApply.set(wallpaperMutationLock.isHeldByCurrentThread)
          osWallpaperId.set(10)
          0
        },
        recordApplied = { returnedId ->
          lockHeldDuringRecordApplied.set(wallpaperMutationLock.isHeldByCurrentThread)
          val future = executor.submit {
            rotationThread.set(Thread.currentThread())
            wallpaperMutationLock.withLock {
              osWallpaperId.set(11)
            }
          }
          rotationFutureRef.set(future)
          rotationQueued.set(
            awaitQueuedOnMutationLock(rotationThread, future, "concurrent rotation"),
          )
          val effectiveId = if (returnedId > 0) returnedId else osWallpaperId.get()
          recordedId.set(effectiveId)
        },
      )

      val rotationFuture = checkNotNull(rotationFutureRef.get()) {
        "concurrent rotation task was never launched"
      }
      rotationFuture.get(MAIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)

      assertTrue(
        "applySingleScreen must hold wallpaperMutationLock during apply",
        lockHeldDuringApply.get(),
      )
      assertTrue(
        "applySingleScreen must hold wallpaperMutationLock during recordApplied",
        lockHeldDuringRecordApplied.get(),
      )
      assertTrue(
        "rotation must wait on wallpaperMutationLock until recordApplied finishes",
        rotationQueued.get(),
      )
      assertEquals(10, recordedId.get())
      assertEquals(11, osWallpaperId.get())
      assertNotEquals(
        "recordedId must not falsely match the concurrent rotation wallpaper id",
        osWallpaperId.get(),
        recordedId.get(),
      )
    }
  }

  @Test
  fun `applySingleScreen forwards positive id under lock and skips recording on failure`() {
    val recordedIds = mutableListOf<Int>()

    applySingleScreen(
      apply = {
        assertTrue(
          "applySingleScreen must hold wallpaperMutationLock during apply",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        42
      },
      recordApplied = { returnedId ->
        assertTrue(
          "applySingleScreen must hold wallpaperMutationLock during recordApplied",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        recordedIds += returnedId
      },
    )

    assertEquals(listOf(42), recordedIds)
    assertFalse(
      "wallpaperMutationLock must be unlocked after applySingleScreen succeeds",
      wallpaperMutationLock.isLocked,
    )

    val failure = try {
      applySingleScreen(
        apply = { throw IOException("stream write failed") },
        recordApplied = { recordedIds += it },
      )
      null
    } catch (expected: IOException) {
      expected
    }

    assertEquals("stream write failed", failure?.message)
    assertEquals(listOf(42), recordedIds)
    assertFalse(
      "wallpaperMutationLock must be unlocked after applySingleScreen throws",
      wallpaperMutationLock.isLocked,
    )
  }

  @Test
  fun `applyTargetStreamResult invalidates permission cache only on SecurityException`() {
    val securityInvalidations = AtomicInteger(0)
    val securityResult = applyTargetStreamResult(
      apply = { throw SecurityException("SET_WALLPAPER denied") },
      onSecurityException = { securityInvalidations.incrementAndGet() },
    )
    assertEquals(TargetStatusData.FAILED, securityResult.status)
    assertEquals(StaticWallpaperEngine.ERROR_PERMISSION_DENIED, securityResult.errorCode)
    assertEquals("SET_WALLPAPER denied", securityResult.errorDetails)
    assertEquals(1, securityInvalidations.get())

    val illegalArgInvalidations = AtomicInteger(0)
    val illegalArgResult = applyTargetStreamResult(
      apply = { throw IllegalArgumentException("invalid crop rect") },
      onSecurityException = { illegalArgInvalidations.incrementAndGet() },
    )
    assertEquals(TargetStatusData.FAILED, illegalArgResult.status)
    assertEquals(StaticWallpaperEngine.ERROR_INVALID_REQUEST, illegalArgResult.errorCode)
    assertEquals("invalid crop rect", illegalArgResult.errorDetails)
    assertEquals(0, illegalArgInvalidations.get())

    val ioInvalidations = AtomicInteger(0)
    val ioResult = applyTargetStreamResult(
      apply = { throw IOException("binder stream failed") },
      onSecurityException = { ioInvalidations.incrementAndGet() },
    )
    assertEquals(TargetStatusData.FAILED, ioResult.status)
    assertEquals(StaticWallpaperEngine.ERROR_WALLPAPER_APPLY_FAILED, ioResult.errorCode)
    assertEquals("binder stream failed", ioResult.errorDetails)
    assertEquals(0, ioInvalidations.get())

    val appliedInvalidations = AtomicInteger(0)
    val appliedResult = applyTargetStreamResult(
      apply = {},
      onSecurityException = { appliedInvalidations.incrementAndGet() },
    )
    assertEquals(TargetStatusData.APPLIED, appliedResult.status)
    assertNull(appliedResult.errorCode)
    assertNull(appliedResult.errorDetails)
    assertEquals(0, appliedInvalidations.get())

    assertEquals(
      StaticWallpaperEngine.ERROR_PERMISSION_DENIED,
      errorCodeForStaticApply(SecurityException("denied")),
    )
    assertEquals(
      StaticWallpaperEngine.ERROR_INVALID_REQUEST,
      errorCodeForStaticApply(IllegalArgumentException("bad")),
    )
    assertEquals(
      StaticWallpaperEngine.ERROR_WALLPAPER_APPLY_FAILED,
      errorCodeForStaticApply(IOException("io")),
    )
  }

  @Test
  fun `applyBothScreens fallback through applyTargetStreamResult invalidates permission cache on SecurityException`() {
    val invalidations = AtomicInteger(0)
    val appliedFlags = mutableListOf<Int>()

    val result = applyBothScreens(
      isApplied = { false },
      applyTarget = { flag ->
        assertTrue(
          "applyTarget must hold wallpaperMutationLock during fallback",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        appliedFlags += flag
        applyTargetStreamResult(
          apply = { throw SecurityException("target $flag denied") },
          onSecurityException = { invalidations.incrementAndGet() },
        )
      },
      applyCombined = {
        assertTrue(
          "applyCombined must hold wallpaperMutationLock",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        throw SecurityException("combined denied")
      },
    )

    assertEquals(OperationStatusData.FAILED, result.status)
    assertEquals(WallpaperTargetData.BOTH, result.requestedTarget)
    assertEquals(StaticWallpaperEngine.ERROR_PERMISSION_DENIED, result.errorCode)
    assertEquals("combined denied", result.errorDetails)
    assertEquals(TargetStatusData.FAILED, result.home?.status)
    assertEquals(StaticWallpaperEngine.ERROR_PERMISSION_DENIED, result.home?.errorCode)
    assertEquals(TargetStatusData.FAILED, result.lock?.status)
    assertEquals(StaticWallpaperEngine.ERROR_PERMISSION_DENIED, result.lock?.errorCode)
    assertEquals(true, result.fallbackUsed)
    assertEquals(WallpaperApplyStrategyData.DIRECT, result.fallbackStrategy)
    assertEquals(
      listOf(WallpaperManager.FLAG_SYSTEM, WallpaperManager.FLAG_LOCK),
      appliedFlags,
    )
    assertEquals(2, invalidations.get())
  }

  @Test
  fun `applyBothScreens skips apply when both screens are already applied under lock`() {
    val checkedFlags = mutableListOf<Int>()
    val appliedFlags = mutableListOf<Int>()
    var combinedCalls = 0

    val result = applyBothScreens(
      isApplied = { flag ->
        assertTrue(
          "isApplied must hold wallpaperMutationLock",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        checkedFlags += flag
        true
      },
      applyTarget = { flag ->
        appliedFlags += flag
        OperationResultPolicy.appliedTarget()
      },
      applyCombined = { combinedCalls++ },
    )

    assertEquals(OperationStatusData.APPLIED, result.status)
    assertEquals(WallpaperTargetData.BOTH, result.requestedTarget)
    assertEquals(TargetStatusData.APPLIED, result.home?.status)
    assertEquals(TargetStatusData.APPLIED, result.lock?.status)
    assertEquals(false, result.fallbackUsed)
    assertNull(result.fallbackStrategy)
    assertEquals(
      listOf(WallpaperManager.FLAG_SYSTEM, WallpaperManager.FLAG_LOCK),
      checkedFlags,
    )
    assertTrue("applyTarget must not run when both screens are applied", appliedFlags.isEmpty())
    assertEquals(0, combinedCalls)
  }

  @Test
  fun `applyBothScreens applies only lock when home is already applied and lock succeeds`() {
    val appliedFlags = mutableListOf<Int>()
    var combinedCalls = 0

    val result = applyBothScreens(
      isApplied = { flag ->
        assertTrue(
          "isApplied must hold wallpaperMutationLock",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        flag == WallpaperManager.FLAG_SYSTEM
      },
      applyTarget = { flag ->
        assertTrue(
          "applyTarget must hold wallpaperMutationLock",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        appliedFlags += flag
        OperationResultPolicy.appliedTarget()
      },
      applyCombined = { combinedCalls++ },
    )

    assertEquals(OperationStatusData.APPLIED, result.status)
    assertEquals(WallpaperTargetData.BOTH, result.requestedTarget)
    assertEquals(TargetStatusData.APPLIED, result.home?.status)
    assertEquals(TargetStatusData.APPLIED, result.lock?.status)
    assertEquals(false, result.fallbackUsed)
    assertNull(result.fallbackStrategy)
    assertEquals(listOf(WallpaperManager.FLAG_LOCK), appliedFlags)
    assertEquals(0, combinedCalls)
  }

  @Test
  fun `applyBothScreens reports partial failure when home is already applied and lock fails`() {
    val appliedFlags = mutableListOf<Int>()
    var combinedCalls = 0

    val result = applyBothScreens(
      isApplied = { flag ->
        assertTrue(
          "isApplied must hold wallpaperMutationLock",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        flag == WallpaperManager.FLAG_SYSTEM
      },
      applyTarget = { flag ->
        assertTrue(
          "applyTarget must hold wallpaperMutationLock",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        appliedFlags += flag
        OperationResultPolicy.failedTarget(
          code = StaticWallpaperEngine.ERROR_WALLPAPER_APPLY_FAILED,
          message = "Unable to apply lock screen.",
          details = "lock stream rejected",
        )
      },
      applyCombined = { combinedCalls++ },
    )

    assertEquals(OperationStatusData.FAILED, result.status)
    assertEquals(WallpaperTargetData.BOTH, result.requestedTarget)
    assertEquals(OperationResultPolicy.ERROR_PARTIAL_APPLY, result.errorCode)
    assertEquals("lock stream rejected", result.errorDetails)
    assertEquals(TargetStatusData.APPLIED, result.home?.status)
    assertEquals(TargetStatusData.FAILED, result.lock?.status)
    assertEquals(StaticWallpaperEngine.ERROR_WALLPAPER_APPLY_FAILED, result.lock?.errorCode)
    assertEquals(false, result.fallbackUsed)
    assertNull(result.fallbackStrategy)
    assertEquals(listOf(WallpaperManager.FLAG_LOCK), appliedFlags)
    assertEquals(0, combinedCalls)
  }

  @Test
  fun `applyBothScreens applies only home when lock is already applied and home succeeds`() {
    val appliedFlags = mutableListOf<Int>()
    var combinedCalls = 0

    val result = applyBothScreens(
      isApplied = { flag ->
        assertTrue(
          "isApplied must hold wallpaperMutationLock",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        flag == WallpaperManager.FLAG_LOCK
      },
      applyTarget = { flag ->
        assertTrue(
          "applyTarget must hold wallpaperMutationLock",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        appliedFlags += flag
        OperationResultPolicy.appliedTarget()
      },
      applyCombined = { combinedCalls++ },
    )

    assertEquals(OperationStatusData.APPLIED, result.status)
    assertEquals(WallpaperTargetData.BOTH, result.requestedTarget)
    assertEquals(TargetStatusData.APPLIED, result.home?.status)
    assertEquals(TargetStatusData.APPLIED, result.lock?.status)
    assertEquals(false, result.fallbackUsed)
    assertNull(result.fallbackStrategy)
    assertEquals(listOf(WallpaperManager.FLAG_SYSTEM), appliedFlags)
    assertEquals(0, combinedCalls)
  }

  @Test
  fun `applyBothScreens reports partial failure when lock is already applied and home fails`() {
    val appliedFlags = mutableListOf<Int>()
    var combinedCalls = 0

    val result = applyBothScreens(
      isApplied = { flag ->
        assertTrue(
          "isApplied must hold wallpaperMutationLock",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        flag == WallpaperManager.FLAG_LOCK
      },
      applyTarget = { flag ->
        assertTrue(
          "applyTarget must hold wallpaperMutationLock",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        appliedFlags += flag
        OperationResultPolicy.failedTarget(
          code = StaticWallpaperEngine.ERROR_PERMISSION_DENIED,
          message = "Unable to apply home screen.",
          details = "home permission denied",
        )
      },
      applyCombined = { combinedCalls++ },
    )

    assertEquals(OperationStatusData.FAILED, result.status)
    assertEquals(WallpaperTargetData.BOTH, result.requestedTarget)
    assertEquals(OperationResultPolicy.ERROR_PARTIAL_APPLY, result.errorCode)
    assertEquals("home permission denied", result.errorDetails)
    assertEquals(TargetStatusData.FAILED, result.home?.status)
    assertEquals(StaticWallpaperEngine.ERROR_PERMISSION_DENIED, result.home?.errorCode)
    assertEquals(TargetStatusData.APPLIED, result.lock?.status)
    assertEquals(false, result.fallbackUsed)
    assertNull(result.fallbackStrategy)
    assertEquals(listOf(WallpaperManager.FLAG_SYSTEM), appliedFlags)
    assertEquals(0, combinedCalls)
  }

  @Test
  fun `applyBothScreens uses combined apply under lock when neither screen is applied`() {
    val appliedFlags = mutableListOf<Int>()
    var combinedCalls = 0

    val result = applyBothScreens(
      isApplied = { false },
      applyTarget = { flag ->
        appliedFlags += flag
        OperationResultPolicy.appliedTarget()
      },
      applyCombined = {
        assertTrue(
          "applyCombined must hold wallpaperMutationLock",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        combinedCalls++
      },
    )

    assertEquals(OperationStatusData.APPLIED, result.status)
    assertEquals(WallpaperTargetData.BOTH, result.requestedTarget)
    assertEquals(TargetStatusData.APPLIED, result.home?.status)
    assertEquals(TargetStatusData.APPLIED, result.lock?.status)
    assertEquals(false, result.fallbackUsed)
    assertNull(result.fallbackStrategy)
    assertEquals(1, combinedCalls)
    assertTrue("applyTarget must not run when combined apply succeeds", appliedFlags.isEmpty())
  }

  @Test
  fun `applyBothScreens falls back to home then lock under lock when combined apply fails and both succeed`() {
    val appliedFlags = mutableListOf<Int>()

    val result = applyBothScreens(
      isApplied = { false },
      applyTarget = { flag ->
        assertTrue(
          "applyTarget must hold wallpaperMutationLock during fallback",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        appliedFlags += flag
        OperationResultPolicy.appliedTarget()
      },
      applyCombined = {
        assertTrue(
          "applyCombined must hold wallpaperMutationLock",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        throw IOException("combined flag rejected")
      },
    )

    assertEquals(OperationStatusData.APPLIED, result.status)
    assertEquals(WallpaperTargetData.BOTH, result.requestedTarget)
    assertEquals(TargetStatusData.APPLIED, result.home?.status)
    assertEquals(TargetStatusData.APPLIED, result.lock?.status)
    assertEquals(true, result.fallbackUsed)
    assertEquals(WallpaperApplyStrategyData.DIRECT, result.fallbackStrategy)
    assertEquals(
      listOf(WallpaperManager.FLAG_SYSTEM, WallpaperManager.FLAG_LOCK),
      appliedFlags,
    )
  }

  @Test
  fun `applyBothScreens reports partial fallback failure when combined fails and only home succeeds`() {
    val appliedFlags = mutableListOf<Int>()

    val result = applyBothScreens(
      isApplied = { false },
      applyTarget = { flag ->
        assertTrue(
          "applyTarget must hold wallpaperMutationLock during fallback",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        appliedFlags += flag
        if (flag == WallpaperManager.FLAG_SYSTEM) {
          OperationResultPolicy.appliedTarget()
        } else {
          OperationResultPolicy.failedTarget(
            code = StaticWallpaperEngine.ERROR_WALLPAPER_APPLY_FAILED,
            message = "lock failed",
            details = "lock failure detail",
          )
        }
      },
      applyCombined = { throw IOException("combined unsupported") },
    )

    assertEquals(OperationStatusData.FAILED, result.status)
    assertEquals(WallpaperTargetData.BOTH, result.requestedTarget)
    assertEquals(OperationResultPolicy.ERROR_PARTIAL_APPLY, result.errorCode)
    assertEquals("combined unsupported", result.errorDetails)
    assertEquals(TargetStatusData.APPLIED, result.home?.status)
    assertEquals(TargetStatusData.FAILED, result.lock?.status)
    assertEquals(StaticWallpaperEngine.ERROR_WALLPAPER_APPLY_FAILED, result.lock?.errorCode)
    assertEquals(true, result.fallbackUsed)
    assertEquals(WallpaperApplyStrategyData.DIRECT, result.fallbackStrategy)
    assertEquals(
      listOf(WallpaperManager.FLAG_SYSTEM, WallpaperManager.FLAG_LOCK),
      appliedFlags,
    )
  }

  @Test
  fun `applyBothScreens reports first fallback error when combined and both screens fail`() {
    val appliedFlags = mutableListOf<Int>()

    val result = applyBothScreens(
      isApplied = { false },
      applyTarget = { flag ->
        assertTrue(
          "applyTarget must hold wallpaperMutationLock during fallback",
          wallpaperMutationLock.isHeldByCurrentThread,
        )
        appliedFlags += flag
        if (flag == WallpaperManager.FLAG_SYSTEM) {
          OperationResultPolicy.failedTarget(
            code = StaticWallpaperEngine.ERROR_INVALID_REQUEST,
            message = "home invalid",
            details = "home detail",
          )
        } else {
          OperationResultPolicy.failedTarget(
            code = StaticWallpaperEngine.ERROR_WALLPAPER_APPLY_FAILED,
            message = "lock failed",
            details = "lock detail",
          )
        }
      },
      applyCombined = { throw IOException("combined failed") },
    )

    assertEquals(OperationStatusData.FAILED, result.status)
    assertEquals(WallpaperTargetData.BOTH, result.requestedTarget)
    assertEquals(StaticWallpaperEngine.ERROR_INVALID_REQUEST, result.errorCode)
    assertEquals("combined failed", result.errorDetails)
    assertEquals(TargetStatusData.FAILED, result.home?.status)
    assertEquals(StaticWallpaperEngine.ERROR_INVALID_REQUEST, result.home?.errorCode)
    assertEquals(TargetStatusData.FAILED, result.lock?.status)
    assertEquals(StaticWallpaperEngine.ERROR_WALLPAPER_APPLY_FAILED, result.lock?.errorCode)
    assertEquals(true, result.fallbackUsed)
    assertEquals(WallpaperApplyStrategyData.DIRECT, result.fallbackStrategy)
    assertEquals(
      listOf(WallpaperManager.FLAG_SYSTEM, WallpaperManager.FLAG_LOCK),
      appliedFlags,
    )
  }

  private fun assertMidFlightRotationRechecksUnderLock(
    namePrefix: String,
    initialHome: Boolean,
    initialLock: Boolean,
    mutateUnderLock: (homeShowsRequest: AtomicBoolean, lockShowsRequest: AtomicBoolean) -> Unit,
  ) {
    runConcurrent(threads = 2, namePrefix = namePrefix) {
      val homeShowsRequest = AtomicBoolean(initialHome)
      val lockShowsRequest = AtomicBoolean(initialLock)
      val rotationHoldsLock = latch()
      val releaseRotation = latch()
      val applyThread = AtomicReference<Thread>()
      val combinedCalls = AtomicInteger(0)

      val rotation = executor.submit {
        wallpaperMutationLock.withLock {
          rotationHoldsLock.countDown()
          check(releaseRotation.await(WORKER_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
            "Timed out waiting to release rotation lock"
          }
          mutateUnderLock(homeShowsRequest, lockShowsRequest)
        }
      }
      assertTrue(
        "Timed out waiting for rotation to acquire wallpaperMutationLock",
        rotationHoldsLock.await(MAIN_TIMEOUT_SECONDS, TimeUnit.SECONDS),
      )

      val apply = executor.submit<OperationResultData> {
        applyThread.set(Thread.currentThread())
        applyBothScreens(
          isApplied = { flag ->
            check(wallpaperMutationLock.isHeldByCurrentThread) {
              "isApplied must hold wallpaperMutationLock"
            }
            when (flag) {
              WallpaperManager.FLAG_SYSTEM -> homeShowsRequest.get()
              WallpaperManager.FLAG_LOCK -> lockShowsRequest.get()
              else -> false
            }
          },
          applyTarget = { flag ->
            check(wallpaperMutationLock.isHeldByCurrentThread) {
              "applyTarget must hold wallpaperMutationLock"
            }
            when (flag) {
              WallpaperManager.FLAG_SYSTEM -> homeShowsRequest.set(true)
              WallpaperManager.FLAG_LOCK -> lockShowsRequest.set(true)
              else -> error("Unexpected wallpaper flag: $flag")
            }
            OperationResultPolicy.appliedTarget()
          },
          applyCombined = {
            check(wallpaperMutationLock.isHeldByCurrentThread) {
              "applyCombined must hold wallpaperMutationLock"
            }
            combinedCalls.incrementAndGet()
            homeShowsRequest.set(true)
            lockShowsRequest.set(true)
          },
        )
      }

      requireQueuedOnMutationLock(applyThread, apply, "applyBothScreens")
      releaseRotation.countDown()
      rotation.get(MAIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      val result = apply.get(MAIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)

      assertEquals(OperationStatusData.APPLIED, result.status)
      assertEquals(WallpaperTargetData.BOTH, result.requestedTarget)
      assertEquals(TargetStatusData.APPLIED, result.home?.status)
      assertEquals(TargetStatusData.APPLIED, result.lock?.status)
      assertEquals(false, result.fallbackUsed)
      assertNull(result.fallbackStrategy)
      assertEquals(1, combinedCalls.get())
      assertTrue(
        "BOTH reported applied while home shows the rotation wallpaper",
        homeShowsRequest.get(),
      )
      assertTrue(
        "BOTH reported applied while lock shows the rotation wallpaper",
        lockShowsRequest.get(),
      )
    }
  }

  private class ConcurrentHarness(
    threads: Int,
    namePrefix: String,
  ) {
    val executor: ExecutorService = newDaemonExecutor(threads, namePrefix)
    private val latchesToRelease = CopyOnWriteArrayList<CountDownLatch>()

    fun latch(count: Int = 1): CountDownLatch =
      CountDownLatch(count).also { latchesToRelease.add(it) }

    fun releaseAllLatches() {
      for (latch in latchesToRelease) {
        while (latch.count > 0) {
          latch.countDown()
        }
      }
    }
  }

  private fun runConcurrent(
    threads: Int,
    namePrefix: String,
    block: ConcurrentHarness.() -> Unit,
  ) {
    val harness = ConcurrentHarness(threads, namePrefix)
    var testFailure: Throwable? = null
    try {
      harness.block()
    } catch (failure: Throwable) {
      testFailure = failure
      throw failure
    } finally {
      harness.releaseAllLatches()
      harness.executor.shutdownNow()
      val terminated = try {
        harness.executor.awaitTermination(MAIN_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      } catch (_: InterruptedException) {
        Thread.currentThread().interrupt()
        false
      }
      val lockReleased = !wallpaperMutationLock.isLocked
      val cleanupErrors = buildList {
        if (!terminated) {
          add("$namePrefix executor did not terminate within ${MAIN_TIMEOUT_SECONDS}s")
        }
        if (!lockReleased) {
          add("wallpaperMutationLock remained locked after $namePrefix")
        }
      }
      if (cleanupErrors.isNotEmpty()) {
        val cleanupFailure = AssertionError(cleanupErrors.joinToString("; "))
        if (testFailure != null) {
          testFailure.addSuppressed(cleanupFailure)
        } else {
          throw cleanupFailure
        }
      }
    }
  }

  private fun awaitQueuedOnMutationLock(
    threadRef: AtomicReference<Thread>,
    future: Future<*>,
    description: String,
  ): Boolean {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(MAIN_TIMEOUT_SECONDS)
    while (true) {
      val thread = threadRef.get()
      if (thread != null && wallpaperMutationLock.hasQueuedThread(thread)) {
        return true
      }
      if (future.isDone) {
        return false
      }
      check(System.nanoTime() < deadline) {
        "Timed out after ${MAIN_TIMEOUT_SECONDS}s waiting for $description to queue on wallpaperMutationLock"
      }
      Thread.sleep(1)
    }
  }

  private fun requireQueuedOnMutationLock(
    threadRef: AtomicReference<Thread>,
    future: Future<*>,
    description: String,
  ) {
    if (awaitQueuedOnMutationLock(threadRef, future, description)) {
      return
    }
    val failure = runCatching { future.get(0, TimeUnit.MILLISECONDS) }.exceptionOrNull()
    if (failure != null) {
      throw AssertionError("$description failed before queuing on wallpaperMutationLock", failure)
    }
    fail("$description finished without queuing on wallpaperMutationLock")
  }

  companion object {
    private const val WORKER_TIMEOUT_SECONDS = 10L
    private const val MAIN_TIMEOUT_SECONDS = 5L

    private fun newDaemonExecutor(threads: Int, namePrefix: String): ExecutorService {
      val counter = AtomicInteger(0)
      return Executors.newFixedThreadPool(threads) { runnable ->
        Thread(runnable, "$namePrefix-${counter.incrementAndGet()}").apply {
          isDaemon = true
        }
      }
    }
  }
}
