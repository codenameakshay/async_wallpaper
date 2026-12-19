package com.codenameakshay.async_wallpaper

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log

internal class WallpaperBootReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    val action = intent?.action ?: return
    val refreshDaily = DailyScheduleRunner.isRefreshAction(action)
    val rotationReason = when {
      action == Intent.ACTION_BOOT_COMPLETED -> WallpaperRotationScheduler.REASON_BOOT
      WallpaperRotationScheduleMath.isClockChangeAction(action) ->
        WallpaperRotationScheduler.REASON_CLOCK_CHANGE
      else -> null
    }
    if (!refreshDaily && rotationReason == null) return

    val appContext = context.applicationContext
    DailyScheduleRunner.dispatchReceiverWork(
      receiver = this,
      context = appContext,
      runDailyRefresh = refreshDaily,
      beforeDailyRefresh = rotationReason?.let { reason ->
        {
          runCatching {
            val rotationStore = WallpaperRotationStore(appContext)
            if (rotationStore.isRunning() || rotationStore.areSchedulesPending()) {
              WallpaperRotationScheduler.enqueueReconciliation(
                appContext,
                reason,
                rotationStore.getGeneration(),
              )
            }
          }.onFailure { Log.e(TAG, "Unable to reconcile wallpaper rotation on $action", it) }
        }
      },
    )
  }

  private companion object {
    private const val TAG = "WallpaperBootReceiver"
  }
}
