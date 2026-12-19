package com.codenameakshay.async_wallpaper

import android.app.WallpaperManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.withLock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class BothApplyRecheckTest {
  @Test
  fun `a rotation that changes home before the lock is taken cannot yield a false BOTH success`() {
    val homeShowsRequest = AtomicBoolean(true)
    val rotationHoldsLock = CountDownLatch(1)
    val releaseRotation = CountDownLatch(1)
    val executor = Executors.newFixedThreadPool(2)

    try {
      val rotation = executor.submit {
        wallpaperMutationLock.withLock {
          rotationHoldsLock.countDown()
          check(releaseRotation.await(2, TimeUnit.SECONDS))
          homeShowsRequest.set(false)
        }
      }
      check(rotationHoldsLock.await(2, TimeUnit.SECONDS))

      val apply = executor.submit<OperationResultData> {
        applyBothScreens(
          isApplied = { flag -> flag == WallpaperManager.FLAG_SYSTEM && homeShowsRequest.get() },
          applyTarget = { flag ->
            if (flag == WallpaperManager.FLAG_SYSTEM) homeShowsRequest.set(true)
            OperationResultPolicy.appliedTarget()
          },
          applyCombined = { homeShowsRequest.set(true) },
        )
      }
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
      while (!wallpaperMutationLock.hasQueuedThreads()) {
        check(System.nanoTime() < deadline) { "the BOTH apply never waited on the mutation lock" }
        Thread.sleep(1)
      }
      releaseRotation.countDown()
      rotation.get(2, TimeUnit.SECONDS)
      val result = apply.get(2, TimeUnit.SECONDS)

      assertEquals(OperationStatusData.APPLIED, result.status)
      assertTrue("BOTH reported applied while home shows the rotation wallpaper", homeShowsRequest.get())
    } finally {
      releaseRotation.countDown()
      executor.shutdownNow()
    }
  }
}
