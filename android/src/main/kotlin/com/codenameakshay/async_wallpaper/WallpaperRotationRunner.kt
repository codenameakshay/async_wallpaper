package com.codenameakshay.async_wallpaper

import android.content.Context
import java.io.File
import java.util.Calendar

internal object WallpaperRotationRunner {
  fun reconcile(
    context: Context,
    reason: String,
    expectedGeneration: Long?,
    isStillRequested: () -> Boolean = { true },
  ): Boolean = WallpaperRotationCoordinator.withLock {
    reconcileLocked(context, WallpaperRotationStore(context), reason, expectedGeneration, isStillRequested)
  }

  internal fun reconcileLocked(
    context: Context,
    store: WallpaperRotationStore,
    reason: String,
    expectedGeneration: Long?,
    isStillRequested: () -> Boolean = { true },
  ): Boolean {
    val currentGeneration = store.getGeneration()
    if (!shouldApply(
        isRunning = store.isRunning(),
        expectedGeneration = expectedGeneration,
        currentGeneration = currentGeneration,
        isStillRequested = isStillRequested(),
        schedulesPending = store.areSchedulesPending(),
      )
    ) {
      return true
    }
    val config = store.getConfig() ?: return true
    when (reason) {
      WallpaperRotationScheduler.REASON_BOOT -> {
        val operations = ArrayList<androidx.work.Operation>(2)
        if (config.enableIntervalTrigger) {
          operations += WallpaperRotationScheduler.schedulePeriodic(context, config.intervalMinutes, currentGeneration)
          store.setNextRunEpochMs(
            System.currentTimeMillis() + config.intervalMinutes.toLong() * 60_000L,
          )
        } else {
          operations += WallpaperRotationScheduler.cancelPeriodic(context)
          store.setNextRunEpochMs(0L)
        }
        if (config.enableChargingTrigger) {
          operations += WallpaperRotationScheduler.scheduleCharging(context, config.intervalMinutes, currentGeneration)
        } else {
          operations += WallpaperRotationScheduler.cancelCharging(context)
        }
        reconcileTimeOfDay(context, config, currentGeneration)
        WallpaperRotationScheduler.await(operations, timeoutMillis = 4_000L)
      }
      WallpaperRotationScheduler.REASON_CLOCK_CHANGE -> {
        reconcileTimeOfDay(context, config, currentGeneration)
        if (config.enableIntervalTrigger) {
          val nowMs = System.currentTimeMillis()
          val intervalMs = config.intervalMinutes.toLong() * 60_000L
          val existingNext = store.getNextRunEpochMs()
          if (existingNext <= nowMs || existingNext > nowMs + intervalMs) {
            store.setNextRunEpochMs(nowMs + intervalMs)
          }
        }
      }
      WallpaperRotationScheduler.REASON_TIME_OF_DAY -> {
        if (!config.enableTimeOfDayTrigger) {
          WallpaperRotationScheduler.cancelTimeOfDay(context)
          return true
        }
        WallpaperRotationScheduler.scheduleTimeOfDay(
          context,
          config.activeHoursStart,
          strictlyAfterNow = true,
          generation = currentGeneration,
        )
        val currentHour = Calendar.getInstance().get(Calendar.HOUR_OF_DAY)
        if (WallpaperRotationScheduleMath.isWithinActiveHours(
            currentHour,
            config.activeHoursStart,
            config.activeHoursEnd,
          )
        ) {
          return runNextLocked(context, store, expectedGeneration, isStillRequested)
        }
      }
      else -> return false
    }
    return true
  }

  private fun reconcileTimeOfDay(
    context: Context,
    config: StoredWallpaperRotationConfig,
    generation: Long,
  ) {
    if (config.enableTimeOfDayTrigger) {
      WallpaperRotationScheduler.scheduleTimeOfDay(context, config.activeHoursStart, generation = generation)
    } else {
      WallpaperRotationScheduler.cancelTimeOfDay(context)
    }
  }

  fun runNext(
    context: Context,
    expectedGeneration: Long? = null,
    isStillRequested: () -> Boolean = { true },
  ): Boolean = WallpaperRotationCoordinator.withLock {
    runNextLocked(context, WallpaperRotationStore(context), expectedGeneration, isStillRequested)
  }

  internal fun runNextLocked(
    context: Context,
    store: WallpaperRotationStore,
    expectedGeneration: Long? = null,
    isStillRequested: () -> Boolean = { true },
  ): Boolean {
    if (!shouldApply(
        isRunning = store.isRunning(),
        expectedGeneration = expectedGeneration,
        currentGeneration = store.getGeneration(),
        isStillRequested = isStillRequested(),
        schedulesPending = store.areSchedulesPending(),
      )
    ) {
      return true
    }
    val engine = WallpaperRotationEngine(context, store)
    return engine.applyNextWallpaper(updateIntervalNextRun = true)
  }

  /** Stops rotation, cancels every rotation trigger, and deletes the rotation cache. */
  fun stop(context: Context): Boolean = WallpaperRotationCoordinator.withLock {
    val store = WallpaperRotationStore(context)
    if (!store.isRunning() && !store.areSchedulesPending()) {
      val cacheDir = File(context.applicationContext.filesDir, WallpaperRotationEngine.CACHE_DIR_NAME)
      if (cacheDir.exists()) {
        cacheDir.deleteRecursively()
      }
      return@withLock true
    }
    if (!store.stopRotation()) {
      return@withLock false
    }
    completeScheduleReconciliation(
      awaitOperations = {
        WallpaperRotationScheduler.await(WallpaperRotationScheduler.reconcile(context, store))
      },
      clearPending = { store.clearSchedulesPending() },
    )
    WallpaperRotationEngine(context, store).clearRotationCache()
    true
  }

  /**
   * Completes schedule changes that were interrupted after their preference commit. This always
   * uses the latest stored config and returns without applying a wallpaper.
   */
  fun recoverPendingSchedules(context: Context): Boolean = WallpaperRotationCoordinator.withLock {
    recoverPendingSchedulesLocked(context, WallpaperRotationStore(context))
  }

  internal fun recoverPendingSchedulesLocked(
    context: Context,
    store: WallpaperRotationStore,
  ): Boolean = recoverPendingRotationSchedules(store) { config ->
    WallpaperRotationScheduler.await(WallpaperRotationScheduler.reconcile(context, store, config))
  }

  internal fun shouldApply(
    isRunning: Boolean,
    expectedGeneration: Long?,
    currentGeneration: Long,
    isStillRequested: Boolean,
    schedulesPending: Boolean = false,
  ): Boolean {
    return !schedulesPending && isRunning && isStillRequested &&
      (expectedGeneration == null || expectedGeneration == currentGeneration)
  }
}

/** The durable marker is cleared only after all schedule operations have completed successfully. */
internal fun completeScheduleReconciliation(awaitOperations: () -> Unit, clearPending: () -> Boolean) {
  awaitOperations()
  check(clearPending()) { "Unable to save completed rotation schedule reconciliation." }
}

internal fun rollbackStartedRotation(
  rollbackRotation: () -> Unit,
  rotationIsRunning: () -> Boolean,
  restoreDailySchedule: () -> Unit,
  ensureDailyStopped: () -> Unit = {},
) {
  try {
    rollbackRotation()
  } finally {
    if (!rotationIsRunning()) restoreDailySchedule() else ensureDailyStopped()
  }
}

/** Reconciles from current persisted state, ignoring any generation carried by the triggering worker. */
internal fun recoverPendingRotationSchedules(
  store: WallpaperRotationStore,
  reconcileCurrentConfig: (StoredWallpaperRotationConfig?) -> Unit,
): Boolean {
  if (!store.areSchedulesPending()) {
    return false
  }
  val currentConfig = if (store.isRunning()) store.getConfig() else null
  completeScheduleReconciliation(
    awaitOperations = { reconcileCurrentConfig(currentConfig) },
    clearPending = { store.clearSchedulesPending() },
  )
  return true
}
