package com.codenameakshay.async_wallpaper

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class WallpaperRotationWorker(
  appContext: Context,
  params: WorkerParameters,
) : CoroutineWorker(appContext, params) {
  override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
    val storedGeneration = inputData.getLong(
      WallpaperRotationScheduler.INPUT_GENERATION_KEY,
      NO_GENERATION,
    ).takeUnless { it == NO_GENERATION }
    val generation = expectedRotationGeneration(storedGeneration)
    val reason = inputData.getString(WallpaperRotationScheduler.INPUT_REASON_KEY)

    WallpaperRotationCoordinator.withLock {
      val store = WallpaperRotationStore(applicationContext)
      try {
        if (WallpaperRotationRunner.recoverPendingSchedulesLocked(applicationContext, store)) {
          return@withLock Result.success()
        }
      } catch (_: Exception) {
        // Keep the durable pending marker and retry recovery without advancing the playlist.
        return@withLock Result.retry()
      }

      val succeeded = if (reason == null) {
        WallpaperRotationRunner.runNextLocked(applicationContext, store, generation) { !isStopped }
      } else {
        WallpaperRotationRunner.reconcileLocked(
          applicationContext,
          store,
          reason,
          generation,
        ) { !isStopped }
      }
      if (succeeded) {
        Result.success()
      } else {
        // The configured interval, charging, and time-of-day triggers already own the retry cadence.
        // Returning retry() here would also spin for permanent failures such as a deleted or
        // unreadable playlist file, so fail the run and let the next scheduled trigger try again.
        Result.failure()
      }
    }
  }

  private companion object {
    private const val NO_GENERATION = Long.MIN_VALUE
  }
}

/** Jobs persisted by pre-generation versions belong to the store's legacy generation zero. */
internal fun expectedRotationGeneration(inputGeneration: Long?): Long {
  return inputGeneration ?: WallpaperRotationScheduler.LEGACY_ALARM_GENERATION
}
