package com.codenameakshay.async_wallpaper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import java.util.concurrent.TimeUnit

internal class WallpaperBootReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    val action = intent?.action ?: return
    val refreshDaily = DailyScheduleRunner.isRefreshAction(action)
    val rotationReason = rotationReasonForAction(action)
    if (!refreshDaily && rotationReason == null) return
    val forceDailyApply = !WallpaperRotationScheduleMath.isClockChangeAction(action)

    val appContext = context.applicationContext
    DailyScheduleRunner.dispatchReceiverWork(
      receiver = this,
      context = appContext,
      runDailyRefresh = refreshDaily,
      forceDailyApply = forceDailyApply,
      beforeDailyRefresh = rotationReason?.let { reason ->
        {
          runCatching {
            val rotationStore = WallpaperRotationStore(appContext)
            if (rotationStore.isRunning() || rotationStore.areSchedulesPending()) {
              WallpaperRotationScheduler.enqueueReconciliation(
                appContext,
                reason,
                rotationStore.getGeneration(),
              ).result.get(ENQUEUE_WAIT_SECONDS, TimeUnit.SECONDS)
            }
          }.onFailure { Log.e(TAG, "Unable to reconcile wallpaper rotation on $action", it) }
        }
      },
    )
  }

  internal companion object {
    private const val TAG = "WallpaperBootReceiver"
    private const val ENQUEUE_WAIT_SECONDS = 4L

    /**
     * Maps a system broadcast action to its rotation reconciliation reason, or null if unrelated.
     *
     * `MY_PACKAGE_REPLACED` maps to `REASON_CLOCK_CHANGE` rather than `REASON_BOOT`: WorkManager
     * already preserves periodic/charging jobs across app updates without resetting their interval,
     * while AlarmManager alarms are cancelled and must be re-armed.
     */
    fun rotationReasonForAction(action: String?): String? = when {
      action == Intent.ACTION_BOOT_COMPLETED ->
        WallpaperRotationScheduler.REASON_BOOT
      action == Intent.ACTION_MY_PACKAGE_REPLACED || WallpaperRotationScheduleMath.isClockChangeAction(action) ->
        WallpaperRotationScheduler.REASON_CLOCK_CHANGE
      else -> null
    }
  }
}
