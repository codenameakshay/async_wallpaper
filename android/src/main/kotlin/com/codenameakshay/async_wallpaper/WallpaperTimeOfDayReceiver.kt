package com.codenameakshay.async_wallpaper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.concurrent.TimeUnit

/**
 * Hands an alarm delivery to WorkManager off the main thread under [BroadcastReceiver.goAsync],
 * awaiting the durable enqueue operation so Android cannot freeze the process before the work
 * hits WorkManager's database.
 */
internal class WallpaperTimeOfDayReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    val generation = if (intent?.hasExtra(WallpaperRotationScheduler.INPUT_GENERATION_KEY) == true) {
      intent.getLongExtra(WallpaperRotationScheduler.INPUT_GENERATION_KEY, Long.MIN_VALUE)
    } else {
      // Alarms created by older app versions have no generation extra; the store also defaults to
      // generation zero, so one can still fire after upgrade until the user saves new config.
      WallpaperRotationScheduler.LEGACY_ALARM_GENERATION
    }
    val appContext = context.applicationContext
    DailyScheduleRunner.dispatchReceiverWork(
      receiver = this,
      context = appContext,
      runDailyRefresh = false,
      beforeDailyRefresh = {
        runCatching {
          WallpaperRotationScheduler.enqueueReconciliation(
            appContext,
            WallpaperRotationScheduler.REASON_TIME_OF_DAY,
            generation,
          ).result.get(ENQUEUE_WAIT_SECONDS, TimeUnit.SECONDS)
        }.onFailure { error ->
          Log.e(TAG, "Unable to enqueue time-of-day rotation reconciliation", error)
        }
      },
    )
  }

  private companion object {
    private const val TAG = "WallpaperTimeOfDay"
    private const val ENQUEUE_WAIT_SECONDS = 4L
  }
}
