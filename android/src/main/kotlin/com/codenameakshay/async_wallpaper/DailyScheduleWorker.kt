package com.codenameakshay.async_wallpaper

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.Operation
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal class DailyScheduleWorker(context: Context, parameters: WorkerParameters) :
  CoroutineWorker(context, parameters) {
  override suspend fun doWork(): Result = withContext(Dispatchers.IO) {
    val result = try {
      DailyScheduleRunner.applyCurrent(applicationContext, force = true)
    } catch (_: Exception) {
      return@withContext if (runAttemptCount < MAX_TRANSIENT_RETRIES) Result.retry() else Result.failure()
    }
    val lastError = DailyScheduleStore(applicationContext).getLastError()
    if (shouldRetryDailyScheduleResult(result, lastError, runAttemptCount)) {
      Result.retry()
    } else {
      Result.success()
    }
  }

  companion object {
    internal const val MAX_TRANSIENT_RETRIES = 3

    fun enqueue(context: Context): Operation = WorkManager.getInstance(context).enqueueUniqueWork(
      "async_wallpaper_daily_schedule_apply",
      ExistingWorkPolicy.REPLACE,
      OneTimeWorkRequestBuilder<DailyScheduleWorker>().build(),
    )
  }
}

internal fun recoverDailySchedule(applyCurrent: () -> DailyScheduleApplyResultData): Boolean = try {
  applyCurrent()
  true
} catch (_: Exception) {
  false
}

/**
 * Retries transient wallpaper apply failures (bounded by [DailyScheduleWorker.MAX_TRANSIENT_RETRIES])
 * while never spinning on permanent missing-cache or corrupt-preference failures.
 */
internal fun shouldRetryDailyScheduleResult(
  result: DailyScheduleApplyResultData,
  lastError: String?,
  runAttemptCount: Int,
): Boolean {
  if (result.outcome != DailyScheduleApplyOutcomeData.FAILED) return false
  if (runAttemptCount >= DailyScheduleWorker.MAX_TRANSIENT_RETRIES) return false
  if (lastError == MISSING_CACHE_ERROR || lastError == INVALID_SCHEDULE_ERROR) return false
  return true
}
