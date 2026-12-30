package com.codenameakshay.async_wallpaper

import android.Manifest
import android.app.Activity
import android.app.WallpaperManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.lang.ref.WeakReference
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

internal fun liveWallpaperScreensSnapshot(
  perScreen: Boolean,
  readScreens: () -> LiveWallpaperScreensData,
): LiveWallpaperScreensData {
  if (!perScreen) {
    return LiveWallpaperScreensData(
      perScreen = false,
      home = LiveScreenStateData(showsThisWallpaper = false, contentTag = null),
      lock = LiveScreenStateData(showsThisWallpaper = false, contentTag = null),
    )
  }
  return readScreens().copy(perScreen = true)
}

/**
 * Android implementation of the Pigeon transport.
 *
 * All mutating work is submitted to [operationQueue] so an image write, video replacement, and
 * renderer configuration cannot race each other. A foreground Activity is retained weakly and is
 * consulted only immediately before launching system UI; direct work remains safe from a worker
 * or headless Flutter engine.
 */
class PigeonApiImpl(
  context: Context,
  private val operationQueue: OperationQueue = OperationQueue(),
  private val mainHandler: Handler = Handler(Looper.getMainLooper()),
  staticWallpaperEngine: StaticWallpaperEngine? = null,
  videoRepository: VideoWallpaperRepository? = null,
  videoSourceOpener: BoundedSourceOpener? = null,
  textureSourceOpener: BoundedSourceOpener? = null,
  downloadSourceOpener: BoundedSourceOpener? = null,
) : WallpaperApi {
  private val appContext = context.applicationContext
  private val staticWallpaperEngine: StaticWallpaperEngine by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    staticWallpaperEngine ?: StaticWallpaperEngine(appContext)
  }
  private val videoRepository: VideoWallpaperRepository by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    videoRepository ?: VideoWallpaperRepository(appContext.filesDir)
  }
  private val videoSourceOpener: BoundedSourceOpener by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    videoSourceOpener ?: BoundedSourceOpener(appContext, MAX_VIDEO_SOURCE_BYTES)
  }
  private val textureSourceOpener: BoundedSourceOpener by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    textureSourceOpener ?: BoundedSourceOpener(appContext, ShaderProgramValidator.MAX_TEXTURE_SOURCE_BYTES)
  }
  private val downloadSourceOpener: BoundedSourceOpener by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    downloadSourceOpener ?: BoundedSourceOpener(
      context = appContext,
      maxBytes = MAX_DOWNLOAD_SOURCE_BYTES,
      acceptHeader = "image/*",
    )
  }
  private val rotationStore: WallpaperRotationStore by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    WallpaperRotationStore(appContext)
  }
  private val rotationEngine: WallpaperRotationEngine by lazy(LazyThreadSafetyMode.SYNCHRONIZED) {
    WallpaperRotationEngine(appContext, rotationStore)
  }
  private val readExecutor: OperationQueue = OperationQueue.fixedPool(
    READ_EXECUTOR_THREADS,
    "AsyncWallpaper-Read",
  )
  private val downloadExecutor: OperationQueue = OperationQueue.fixedPool(
    DOWNLOAD_EXECUTOR_THREADS,
    "AsyncWallpaper-Download",
  )
  private val prewarmExecutor: OperationQueue = OperationQueue.fixedPool(
    PREWARM_EXECUTOR_THREADS,
    "AsyncWallpaper-Prewarm",
    Thread.NORM_PRIORITY,
  )
  private val recoveryExecutor: OperationQueue = OperationQueue.singleWorker(
    "AsyncWallpaper-Recovery",
    Thread.MIN_PRIORITY,
  )

  init {
    recoveryExecutor.submit(
      operation = { WallpaperRotationRunner.recoverPendingSchedules(appContext) },
      callback = { result ->
        result.exceptionOrNull()?.let { Log.e(TAG, "Rotation schedule recovery failed on plugin attach", it) }
      },
    )
  }

  @Volatile
  private var activityReference: WeakReference<Activity>? = null

  /** Called by [AsyncWallpaperPlugin] only while Flutter has an attached Activity. */
  fun attachActivity(activity: Activity) {
    activityReference = WeakReference(activity)
  }

  /** Clears the weak reference on normal and configuration-change detach paths. */
  fun detachActivity(activity: Activity? = null) {
    val current = activityReference?.get()
    if (activity == null || current == null || current === activity) {
      activityReference = null
    }
  }

  /** Ends the plugin-owned execution lanes and releases every Activity reference on engine detach. */
  fun shutdown() {
    activityReference = null
    operationQueue.shutdown()
    readExecutor.shutdown()
    downloadExecutor.shutdown()
    prewarmExecutor.shutdown()
    recoveryExecutor.shutdown()
  }

  override fun getPlatformVersion(callback: (Result<String>) -> Unit) {
    callback(Result.success("Android ${Build.VERSION.RELEASE}"))
  }

  override fun checkMaterialYouSupport(callback: (Result<MaterialYouSupportData>) -> Unit) {
    callback(
      Result.success(
        MaterialYouSupportData(
          isSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S,
          androidVersion = Build.VERSION.RELEASE,
          sdkInt = Build.VERSION.SDK_INT.toLong(),
        ),
      ),
    )
  }

  override fun getCapabilities(callback: (Result<WallpaperCapabilitiesData>) -> Unit) {
    AndroidCapabilities.cachedSnapshotIfFresh()?.let { cached ->
      callback(Result.success(cached))
      return
    }
    readExecutor.submit(
      operation = { AndroidCapabilities.snapshot(appContext) },
      callback = { result -> postCallback(callback, result) },
    )
  }

  override fun startWallpaperRotation(
    config: WallpaperRotationConfigData,
    callback: (Result<Boolean>) -> Unit,
  ) {
    enqueueBoolean(callback) {
      if (WallpaperRotationRequestValidator.validate(config) == null) {
        return@enqueueBoolean false
      }
      // Stage downloads/decodes outside WallpaperRotationCoordinator.withLock so concurrent
      // daily schedule alarms and status checks never stall behind multi-second network I/O.
      val staged = runCatching { rotationEngine.stageRotation(config) }.getOrElse {
        Log.e(TAG, "startWallpaperRotation staging failed", it)
        null
      } ?: return@enqueueBoolean false
      staged.use { prepared ->
        WallpaperRotationCoordinator.withLock {
          runCatching {
            val dailySnapshot = DailyScheduleRunner.snapshot(appContext)
            fun rollbackStart() {
              rollbackStartedRotation(
                rollbackRotation = { rollbackFailedRotationStart() },
                rotationIsRunning = { rotationStore.isRunning() },
                restoreDailySchedule = {
                  DailyScheduleRunner.restoreAfterFailedRotation(appContext, dailySnapshot)
                },
                ensureDailyStopped = { DailyScheduleRunner.stop(appContext) },
              )
            }
            when (rotationEngine.commitStagedRotation(prepared)) {
              RotationStartResult.STARTED -> {
                try {
                  reconcileRotationTriggers()
                  check(DailyScheduleRunner.suspendForRotation(appContext)) { "Unable to stop the daily schedule." }
                  DailyScheduleRunner.clearStoppedCache(appContext)
                  true
                } catch (error: Exception) {
                  // The wallpaper is already applied but the schedules are unknown; report failure and
                  // tear the rotation down rather than leaving a half-armed trigger set.
                  Log.e(TAG, "Rotation started but trigger reconciliation failed", error)
                  rollbackStart()
                  false
                }
              }
              // Only a start that already persisted a new configuration may roll back, so a rejected
              // request cannot stop a rotation that is still running.
              RotationStartResult.FAILED_AFTER_SAVE -> {
                rollbackStart()
                false
              }
              RotationStartResult.REJECTED -> false
            }
          }.getOrElse {
            Log.e(TAG, "startWallpaperRotation failed", it)
            false
          }
        }
      }
    }
  }

  override fun stopWallpaperRotation(callback: (Result<Boolean>) -> Unit) {
    enqueueBoolean(callback) {
      WallpaperRotationCoordinator.withLock {
        runCatching {
          WallpaperRotationRunner.stop(appContext)
        }.getOrElse {
          Log.e(TAG, "stopWallpaperRotation failed", it)
          false
        }
      }
    }
  }

  /**
   * Reconciles every background trigger with the configuration that was just saved. Each trigger
   * is scheduled or cancelled independently so changing one setting never leaves a stale schedule
   * for another.
   */
  private fun reconcileRotationTriggers() {
    completeScheduleReconciliation(
      awaitOperations = {
        WallpaperRotationScheduler.await(WallpaperRotationScheduler.reconcile(appContext, rotationStore))
      },
      clearPending = { rotationStore.clearSchedulesPending() },
    )
  }

  /**
   * A start that could not apply its first wallpaper must not leave schedules or a running flag
   * behind. The failure reason is preserved for [WallpaperRotationStatusData.lastError].
   */
  private fun rollbackFailedRotationStart() {
    val failureReason = rotationStore.getStatusData().lastError
    if (rotationStore.stopRotation()) {
      runCatching {
        completeScheduleReconciliation(
          awaitOperations = {
            WallpaperRotationScheduler.await(WallpaperRotationScheduler.reconcile(appContext, rotationStore))
          },
          clearPending = { rotationStore.clearSchedulesPending() },
        )
        rotationEngine.clearRotationCache()
      }.onFailure {
        Log.e(TAG, "Failed to finish rotation rollback", it)
      }
    }
    rotationStore.setLastError(failureReason)
  }

  override fun getWallpaperRotationStatus(
    callback: (Result<WallpaperRotationStatusData>) -> Unit,
  ) {
    readExecutor.submit(
      operation = { rotationStore.getStatusData() },
      callback = { result ->
        val status = result.getOrElse {
          Log.e(TAG, "getWallpaperRotationStatus failed", it)
          WallpaperRotationStatusData(
            isRunning = false,
            nextRunEpochMs = 0L,
            currentIndex = 0L,
            cachedCount = 0L,
            totalCount = 0L,
            lastError = it.message,
            effectiveIntervalMinutes = 0L,
          )
        }
        postCallback(callback, Result.success(status))
      },
    )
  }

  override fun rotateWallpaperNow(callback: (Result<Boolean>) -> Unit) {
    enqueueBoolean(callback) {
      WallpaperRotationCoordinator.withLock {
        runCatching {
          rotationEngine.applyNextWallpaper()
        }.getOrElse {
          Log.e(TAG, "rotateWallpaperNow failed", it)
          false
        }
      }
    }
  }

  override fun startDailySchedule(
    request: DailyScheduleRequestData,
    callback: (Result<Boolean>) -> Unit,
  ) {
    enqueueBoolean(callback) {
      runCatching { DailyScheduleRunner.start(appContext, request) }.getOrElse {
        Log.e(TAG, "startDailySchedule failed", it)
        false
      }
    }
  }

  override fun stopDailySchedule(callback: (Result<Boolean>) -> Unit) {
    enqueueBoolean(callback) {
      runCatching { DailyScheduleRunner.stop(appContext) }.getOrElse {
        Log.e(TAG, "stopDailySchedule failed", it)
        false
      }
    }
  }

  override fun applyCurrentScheduleEntry(callback: (Result<DailyScheduleApplyResultData>) -> Unit) {
    operationQueue.submit(
      operation = { DailyScheduleRunner.applyCurrent(appContext) },
      callback = { result ->
        postCallback(
          callback,
          Result.success(
            result.getOrElse {
              Log.e(TAG, "applyCurrentScheduleEntry failed", it)
              DailyScheduleApplyResultData(outcome = DailyScheduleApplyOutcomeData.FAILED)
            },
          ),
        )
      },
    )
  }

  override fun getDailyScheduleStatus(callback: (Result<DailyScheduleStatusData>) -> Unit) {
    readExecutor.submit(
      operation = { DailyScheduleRunner.status(appContext) },
      callback = { result ->
        val status = result.getOrElse {
          Log.e(TAG, "getDailyScheduleStatus failed", it)
          DailyScheduleStatusData(
            mode = WallpaperScheduleModeData.NONE,
            entryCount = 0L,
            nextSwitchEpochMs = 0L,
            lastError = it.message,
          )
        }
        postCallback(callback, Result.success(status))
      },
    )
  }

  override fun applyWallpaper(
    request: StaticWallpaperRequestData,
    callback: (Result<OperationResultData>) -> Unit,
  ) {
    enqueueOperation(request.target, callback) {
      when (request.strategy) {
        WallpaperApplyStrategyData.SYSTEM_CROPPER -> runOnMainBlocking {
          staticWallpaperEngine.openSystemCropper(request, currentActivity())
        }
        WallpaperApplyStrategyData.SYSTEM_PICKER -> runOnMainBlocking {
          staticWallpaperEngine.openSystemPicker(request, currentActivity())
        }
        WallpaperApplyStrategyData.DIRECT,
        WallpaperApplyStrategyData.AUTOMATIC,
        null,
        -> staticWallpaperEngine.applyDirect(request)
      }
    }
  }

  override fun prewarmWallpaper(
    request: StaticWallpaperRequestData,
    callback: (Result<Boolean>) -> Unit,
  ) {
    prewarmExecutor.submit(
      operation = { staticWallpaperEngine.prewarm(request) },
      callback = { result ->
        postCallback(callback, Result.success(result.getOrDefault(false)))
      },
    )
  }

  override fun prepareVideoWallpaper(
    request: VideoWallpaperRequestData,
    callback: (Result<OperationResultData>) -> Unit,
  ) {
    enqueueOperation(request.target, callback) {
      prepareVideoAsset(request)
    }
  }

  override fun openLiveWallpaperPreview(
    request: VideoWallpaperRequestData,
    callback: (Result<OperationResultData>) -> Unit,
  ) {
    enqueueOperation(request.target, callback) {
      val target = request.target ?: return@enqueueOperation OperationResultPolicy.failed(
        WallpaperTargetData.HOME,
        ERROR_INVALID_REQUEST,
        "A video wallpaper target is required.",
      )
      // Opening the preview is a UI operation. Do not replace the active asset in a headless
      // engine that has no way to show the user the system confirmation screen.
      if (activityReference?.get() == null || !runOnMainBlocking { currentActivity() != null }) {
        return@enqueueOperation OperationResultPolicy.foregroundRequired(target)
      }
      val prepared = prepareVideoAsset(request)
      if (prepared.status != OperationStatusData.AWAITING_USER_CONFIRMATION) {
        prepared
      } else {
        val scaleMode = request.scaleMode
        if (scaleMode == null) {
          OperationResultPolicy.failed(
            target,
            ERROR_INVALID_REQUEST,
            "A video wallpaper scale mode is required.",
          )
        } else {
          // Verify foreground Activity & live-wallpaper preview resolver on the main thread
          // before mutating/promoting the active video off the main thread.
          val uiCheckError = runOnMainBlocking {
            val activity = currentActivity() ?: return@runOnMainBlocking OperationResultPolicy.foregroundRequired(target)
            val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
              putExtra(
                WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
                ComponentName(appContext, VideoLiveWallpaper::class.java),
              )
            }
            if (AndroidCapabilities.resolveExplicit(activity.packageManager, intent) == null) {
              OperationResultPolicy.failed(
                target,
                ERROR_SYSTEM_UI_UNAVAILABLE,
                "This device has no system live wallpaper preview UI.",
              )
            } else {
              null
            }
          }
          if (uiCheckError != null) {
            uiCheckError
          } else {
            // Run promoteVideoAsset (disk fsyncs / metadata validation) on operationQueue —
            // strictly off the Android main thread!
            val promoteError = promoteVideoAsset(target, scaleMode)
            if (promoteError != null) {
              promoteError
            } else {
              runOnMainBlocking {
                openLiveWallpaperUi(target, VideoLiveWallpaper::class.java)
              }
            }
          }
        }
      }
    }
  }

  override fun applyOpenGlWallpaper(
    request: OpenGlWallpaperRequestData,
    callback: (Result<OperationResultData>) -> Unit,
  ) {
    enqueueOperation(request.target, callback) {
      val target = request.target ?: return@enqueueOperation OperationResultPolicy.failed(
        WallpaperTargetData.HOME,
        ERROR_INVALID_REQUEST,
        "An OpenGL wallpaper target is required.",
      )
      // Persisting a renderer configuration is a mutation. Avoid changing it when the requested
      // preview cannot be shown by this headless engine.
      if (activityReference?.get() == null || !runOnMainBlocking { currentActivity() != null }) {
        return@enqueueOperation OperationResultPolicy.foregroundRequired(target)
      }
      prepareAndOpenOpenGlWallpaper(request)
    }
  }

  override fun setMaterialYouWallpaper(url: String, callback: (Result<Boolean>) -> Unit) {
    // Material You effects remain a launcher/system concern; apply the supplied image to both
    // targets directly when Android permits it.
    enqueueBoolean(callback) {
      staticWallpaperEngine.applyDirect(
        StaticWallpaperRequestData(
          source = WallpaperSourceData(kind = WallpaperSourceKindData.URL, url = url),
          target = WallpaperTargetData.BOTH,
          scaleMode = WallpaperScaleModeData.CENTER_CROP,
          strategy = WallpaperApplyStrategyData.DIRECT,
        ),
      ).status == OperationStatusData.APPLIED
    }
  }

  override fun openWallpaperChooser(callback: (Result<Boolean>) -> Unit) {
    enqueueBoolean(callback) {
      if (activityReference?.get() == null) {
        return@enqueueBoolean false
      }
      runOnMainBlocking {
        val activity = currentActivity() ?: return@runOnMainBlocking false
        val intent = Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER)
        val resolvedIntent = AndroidCapabilities.resolveExplicit(activity.packageManager, intent)
        if (resolvedIntent == null) {
          false
        } else {
          runCatching { activity.startActivity(resolvedIntent) }.isSuccess
        }
      }
    }
  }

  override fun downloadWallpaper(url: String, callback: (Result<Boolean>) -> Unit) {
    downloadExecutor.submit(
      operation = { downloadToMediaStore(url) },
      callback = { result ->
        postCallback(callback, Result.success(result.getOrDefault(false)))
      },
    )
  }

  private fun prepareVideoAsset(request: VideoWallpaperRequestData): OperationResultData {
    val target = request.target
      ?: return OperationResultPolicy.failed(
        WallpaperTargetData.HOME,
        ERROR_INVALID_REQUEST,
        "A video wallpaper target is required.",
      )
    val source = request.source
      ?: return OperationResultPolicy.failed(
        target,
        ERROR_INVALID_REQUEST,
        "A video wallpaper source is required.",
      )
    val scaleMode = request.scaleMode
      ?: return OperationResultPolicy.failed(
        target,
        ERROR_INVALID_REQUEST,
        "A video wallpaper scale mode is required.",
      )
    if (scaleMode != WallpaperScaleModeData.CENTER_CROP &&
      scaleMode != WallpaperScaleModeData.FIT_CENTER
    ) {
      return OperationResultPolicy.unsupported(
        target,
        ERROR_VIDEO_SCALE_UNSUPPORTED,
        "Video live wallpapers support only centerCrop and fitCenter scaling.",
      )
    }
    if (!source.hasValueForKind()) {
      return OperationResultPolicy.failed(
        target,
        ERROR_INVALID_REQUEST,
        "The video wallpaper source is incomplete.",
      )
    }
    if (!AndroidCapabilities.hasVideoLiveWallpaper(appContext)) {
      return OperationResultPolicy.unsupported(
        target,
        ERROR_LIVE_WALLPAPER_UNSUPPORTED,
        "This device cannot open this app's live wallpaper flow.",
      )
    }

    return try {
      if (source.kind == WallpaperSourceKindData.FILE_PATH) {
        val path = source.filePath?.trim()?.takeIf { it.isNotEmpty() }
          ?: throw BoundedSourceException(
            BoundedSourceOpener.ERROR_INVALID_SOURCE,
            "A file path is required.",
          )
        val file = File(path)
        if (!file.isFile || !file.canRead()) {
          throw BoundedSourceException(
            BoundedSourceOpener.ERROR_SOURCE_UNAVAILABLE,
            "The source file is not readable.",
          )
        }
        if (file.length() > MAX_VIDEO_SOURCE_BYTES) {
          throw BoundedSourceException(
            BoundedSourceOpener.ERROR_SOURCE_TOO_LARGE,
            "The source exceeds the configured byte limit.",
          )
        }
        videoRepository.preparePending(file)
      } else {
        videoSourceOpener.open(source).use { input ->
          videoRepository.preparePending(input)
        }
      }
      // Preparing changes only an app-private candidate. The user has not selected it yet.
      OperationResultPolicy.awaitingUserConfirmation(target)
    } catch (error: BoundedSourceException) {
      OperationResultPolicy.failed(target, error.code, error.message ?: "Unable to read the video source.")
    } catch (error: VideoMetadataValidationException) {
      OperationResultPolicy.failed(
        target,
        videoValidationCode(error),
        error.message ?: "The video source is not playable.",
      )
    } catch (error: SecurityException) {
      OperationResultPolicy.failed(
        target,
        ERROR_PERMISSION_DENIED,
        "Permission to read or prepare the video source was denied.",
        error.message,
      )
    } catch (error: IOException) {
      OperationResultPolicy.failed(
        target,
        ERROR_VIDEO_PREPARATION_FAILED,
        "Unable to prepare the video wallpaper.",
        error.message,
      )
    } catch (error: Exception) {
      OperationResultPolicy.failed(
        target,
        ERROR_VIDEO_PREPARATION_FAILED,
        "Unable to prepare the video wallpaper.",
        error.message,
      )
    }
  }

  private fun openLiveWallpaperUi(
    target: WallpaperTargetData,
    serviceClass: Class<*>,
    beforeLaunch: (() -> OperationResultData?)? = null,
  ): OperationResultData {
    val activity = currentActivity() ?: return OperationResultPolicy.foregroundRequired(target)
    val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
      putExtra(
        WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
        ComponentName(appContext, serviceClass),
      )
    }
    return try {
      val resolvedIntent = AndroidCapabilities.resolveExplicit(activity.packageManager, intent)
      if (resolvedIntent == null) {
        OperationResultPolicy.failed(
          target,
          ERROR_SYSTEM_UI_UNAVAILABLE,
          "This device has no system live wallpaper preview UI.",
        )
      } else {
        beforeLaunch?.invoke()?.let { return it }
        activity.startActivity(resolvedIntent)
        // Android owns target selection in this UI. Do not claim home or lock was applied.
        OperationResultPolicy.previewOpened(target)
      }
    } catch (_: ActivityNotFoundException) {
      OperationResultPolicy.failed(
        target,
        ERROR_SYSTEM_UI_UNAVAILABLE,
        "This device has no system live wallpaper preview UI.",
      )
    } catch (error: SecurityException) {
      OperationResultPolicy.failed(
        target,
        ERROR_PERMISSION_DENIED,
        "Permission to open live wallpaper preview was denied.",
        error.message,
      )
    } catch (error: Exception) {
      OperationResultPolicy.failed(
        target,
        ERROR_SYSTEM_UI_FAILED,
        "Unable to open live wallpaper preview.",
        error.message,
      )
    }
  }

  private fun promoteVideoAsset(
    target: WallpaperTargetData,
    scaleMode: WallpaperScaleModeData,
  ): OperationResultData? {
    val videoScaleMode = when (scaleMode) {
      WallpaperScaleModeData.CENTER_CROP -> VideoWallpaperScaleMode.CENTER_CROP
      WallpaperScaleModeData.FIT_CENTER -> VideoWallpaperScaleMode.FIT_CENTER
      else -> return OperationResultPolicy.unsupported(
        target,
        ERROR_VIDEO_SCALE_UNSUPPORTED,
        "Video live wallpapers support only centerCrop and fitCenter scaling.",
      )
    }
    return try {
      videoRepository.promotePending(videoScaleMode)
      null
    } catch (error: VideoMetadataValidationException) {
      OperationResultPolicy.failed(
        target,
        videoValidationCode(error),
        error.message ?: "The video source is not playable.",
      )
    } catch (error: IOException) {
      OperationResultPolicy.failed(
        target,
        ERROR_VIDEO_PREPARATION_FAILED,
        "Unable to prepare the video wallpaper.",
        error.message,
      )
    } catch (error: Exception) {
      OperationResultPolicy.failed(
        target,
        ERROR_VIDEO_PREPARATION_FAILED,
        "Unable to prepare the video wallpaper.",
        error.message,
      )
    }
  }

  private fun prepareAndOpenOpenGlWallpaper(request: OpenGlWallpaperRequestData): OperationResultData {
    val target = request.target
      ?: return OperationResultPolicy.failed(
        WallpaperTargetData.HOME,
        ERROR_INVALID_REQUEST,
        "An OpenGL wallpaper target is required.",
      )
    val fragmentShader = request.fragmentShader
      ?: return OperationResultPolicy.failed(target, ERROR_INVALID_REQUEST, "A fragment shader is required.")
    val frameRate = request.frameRate
      ?: return OperationResultPolicy.failed(target, ERROR_INVALID_REQUEST, "A frame rate is required.")
    val textures = request.textures
      ?: return OperationResultPolicy.failed(target, ERROR_INVALID_REQUEST, "A texture list is required.")
    if (frameRate !in ShaderProgramValidator.MIN_FRAME_RATE..ShaderProgramValidator.MAX_FRAME_RATE) {
      return OperationResultPolicy.failed(
        target,
        ShaderProgramValidator.ErrorCode.FRAME_RATE_OUT_OF_RANGE.wireCode,
        "Frame rate must be between ${ShaderProgramValidator.MIN_FRAME_RATE} and " +
          "${ShaderProgramValidator.MAX_FRAME_RATE} FPS.",
      )
    }
    if (!AndroidCapabilities.hasOpenGlLiveWallpaper(appContext)) {
      return OperationResultPolicy.unsupported(
        target,
        ERROR_OPENGL_WALLPAPER_UNSUPPORTED,
        "This device cannot open this app's OpenGL live wallpaper flow.",
      )
    }

    val textureSources = try {
      resolveTextureSources(textures)
    } catch (error: BoundedSourceException) {
      return OperationResultPolicy.failed(
        target,
        error.code,
        error.message ?: "Unable to read an OpenGL texture source.",
      )
    } catch (error: Exception) {
      return OperationResultPolicy.failed(
        target,
        ERROR_OPENGL_CONFIGURATION_FAILED,
        "Unable to prepare OpenGL texture sources.",
        error.message,
      )
    }

    val contentTag = request.contentTag
    if (contentTag != null && contentTag.length > LiveScreenContent.MAX_CONTENT_TAG_LENGTH) {
      return OperationResultPolicy.failed(
        target,
        ERROR_INVALID_REQUEST,
        "A content tag must be at most ${LiveScreenContent.MAX_CONTENT_TAG_LENGTH} characters.",
      )
    }
    val configuration = OpenGlWallpaperConfiguration(
      fragmentShader = fragmentShader,
      textures = textureSources,
      frameRate = frameRate.toInt(),
      contentTag = contentTag,
    )
    val prepared = when (val staged = OpenGlLiveWallpaper.stageConfiguration(appContext, configuration)) {
      is OpenGlConfigurationStageResult.Prepared -> staged.configuration
      is OpenGlConfigurationStageResult.Rejected -> {
        return OperationResultPolicy.failed(
          target,
          staged.error.wireCode,
          staged.error.message,
          staged.error.details,
        )
      }
    }

    val effectiveTarget = PerScreenLiveSupport.effectiveTarget(
      target,
      AndroidCapabilities.supportsPerScreenLiveWallpaper(),
    )
    return prepared.use { stagedConfiguration ->
      runOnMainBlocking {
        openLiveWallpaperUi(target, OpenGlLiveWallpaper::class.java) {
          when (val activated = OpenGlLiveWallpaper.activatePreparedConfiguration(
            appContext,
            stagedConfiguration,
          )) {
            OpenGlConfigurationResult.Saved -> null
            is OpenGlConfigurationResult.Rejected -> OperationResultPolicy.failed(
              target,
              activated.error.wireCode,
              activated.error.message,
            )
          }
        }
      }
    }.let { result ->
      if (result.status == OperationStatusData.PREVIEW_OPENED) result.copy(effectiveTarget = effectiveTarget) else result
    }
  }

  override fun getLiveWallpaperScreens(callback: (Result<LiveWallpaperScreensData>) -> Unit) {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.BAKLAVA ||
      !AndroidCapabilities.supportsPerScreenLiveWallpaper()
    ) {
      callback(Result.success(EMPTY_LIVE_WALLPAPER_SCREENS))
      return
    }
    readExecutor.submit(
      operation = { liveWallpaperScreens() },
      callback = { result -> postCallback(callback, result) },
    )
  }

  private fun liveWallpaperScreens(): LiveWallpaperScreensData =
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA) {
      liveWallpaperScreensSnapshot(AndroidCapabilities.supportsPerScreenLiveWallpaper(), ::readLiveWallpaperScreens)
    } else {
      liveWallpaperScreensSnapshot(perScreen = false) { LiveWallpaperScreensData() }
    }

  @RequiresApi(Build.VERSION_CODES.BAKLAVA)
  private fun readLiveWallpaperScreens(): LiveWallpaperScreensData {
    val manager = WallpaperManager.getInstance(appContext)
    val ours = ComponentName(appContext, OpenGlLiveWallpaper::class.java)
    fun showsOurs(which: Int): Boolean =
      runCatching { manager.getWallpaperInfo(which)?.component == ours }.getOrDefault(false)
    fun wallpaperId(which: Int): Int = runCatching { manager.getWallpaperId(which) }.getOrDefault(-1)
    val homeWallpaperId = wallpaperId(WallpaperManager.FLAG_SYSTEM)
    val lockWallpaperId = wallpaperId(WallpaperManager.FLAG_LOCK)
    // A negative lock id means the lock screen shows the home wallpaper.
    val lockMirrorsHome = lockWallpaperId < 0
    val records = OpenGlWallpaperConfigurationStore.screenRecords(appContext)
    val screens = resolveLiveScreens(
      homeIsThisWallpaper = showsOurs(WallpaperManager.FLAG_SYSTEM),
      lockMirrorsHome = lockMirrorsHome,
      lockIsThisWallpaper = !lockMirrorsHome && showsOurs(WallpaperManager.FLAG_LOCK),
      homeWallpaperId = homeWallpaperId,
      lockWallpaperId = lockWallpaperId,
      homeRecord = records[LiveScreen.HOME],
      lockRecord = records[LiveScreen.LOCK],
    )
    fun data(state: LiveScreenState?) = LiveScreenStateData(state?.showsThisWallpaper ?: false, state?.contentTag)
    return LiveWallpaperScreensData(
      home = data(screens[LiveScreen.HOME]),
      lock = data(screens[LiveScreen.LOCK]),
    )
  }

  private fun resolveTextureSources(textures: List<WallpaperSourceData?>): List<GlTextureSource> {
    if (textures.isEmpty()) return emptyList()
    // Validate null slots first in exact index order.
    for (index in 0 until textures.size) {
      if (textures[index] == null) {
        throw BoundedSourceException(
          BoundedSourceOpener.ERROR_INVALID_SOURCE,
          "Texture $index is missing.",
        )
      }
    }
    var remoteCount = 0
    for (index in 0 until textures.size) {
      if (textures[index]?.kind == WallpaperSourceKindData.URL) {
        remoteCount++
      }
    }
    if (textures.size <= 1 || remoteCount <= 1) {
      return textures.map { source -> textureSourceFor(source!!) }
    }

    // Parallelize multi-texture remote fetching on downloadExecutor while preserving exact index
    // ordering and lowest-index error semantics.
    val futures = ArrayList<CompletableFuture<GlTextureSource>>(textures.size)
    for (index in 0 until textures.size) {
      val source = textures[index]!!
      val future = CompletableFuture<GlTextureSource>()
      downloadExecutor.submit(
        operation = { textureSourceFor(source) },
        callback = { result ->
          result.fold(
            onSuccess = { future.complete(it) },
            onFailure = { future.completeExceptionally(it) },
          )
        },
      )
      futures.add(future)
    }
    val results = ArrayList<GlTextureSource>(textures.size)
    for (index in 0 until futures.size) {
      try {
        results.add(futures[index].get())
      } catch (error: ExecutionException) {
        val cause = error.cause ?: error
        if (cause is BoundedSourceException) throw cause
        if (cause is Exception) throw cause
        if (cause is Error) throw cause
        throw IOException("Failed to fetch texture $index.", cause)
      } catch (error: InterruptedException) {
        Thread.currentThread().interrupt()
        throw BoundedSourceException(
          BoundedSourceOpener.ERROR_SOURCE_UNAVAILABLE,
          "Interrupted while loading texture sources.",
          error,
        )
      }
    }
    return results
  }

  private fun textureSourceFor(source: WallpaperSourceData): GlTextureSource {
    return when (source.kind ?: throw BoundedSourceException(
      BoundedSourceOpener.ERROR_INVALID_SOURCE,
      "A texture source kind is required.",
    )) {
      WallpaperSourceKindData.URL -> GlTextureSource.Bytes(textureSourceOpener.readBytes(source))
      WallpaperSourceKindData.FILE_PATH -> {
        val path = source.filePath?.trim()?.takeIf { it.isNotEmpty() }
          ?: throw BoundedSourceException(BoundedSourceOpener.ERROR_INVALID_SOURCE, "A texture file path is required.")
        GlTextureSource.FilePath(path)
      }
      WallpaperSourceKindData.CONTENT_URI -> {
        val uri = source.contentUri?.trim()?.takeIf { it.isNotEmpty() }
          ?: throw BoundedSourceException(BoundedSourceOpener.ERROR_INVALID_SOURCE, "A texture content URI is required.")
        val parsed = uri.toUri()
        if (!parsed.scheme.equals("content", ignoreCase = true) || parsed.authority.isNullOrBlank()) {
          throw BoundedSourceException(
            BoundedSourceOpener.ERROR_INVALID_SOURCE,
            "Texture content sources must use a content URI.",
          )
        }
        GlTextureSource.ContentUri(uri)
      }
      WallpaperSourceKindData.BYTES -> {
        val bytes = source.bytes
          ?: throw BoundedSourceException(BoundedSourceOpener.ERROR_INVALID_SOURCE, "Texture bytes are required.")
        if (bytes.isEmpty()) {
          throw BoundedSourceException(BoundedSourceOpener.ERROR_INVALID_SOURCE, "Texture bytes must not be empty.")
        }
        if (bytes.size.toLong() > ShaderProgramValidator.MAX_TEXTURE_SOURCE_BYTES) {
          throw BoundedSourceException(
            BoundedSourceOpener.ERROR_SOURCE_TOO_LARGE,
            "Texture bytes exceed the configured byte limit.",
          )
        }
        GlTextureSource.Bytes(bytes)
      }
    }
  }

  private fun downloadToMediaStore(url: String): Boolean {
    var uri: Uri? = null
    var temporaryFile: File? = null
    var completed = false
    return try {
      if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
        appContext.checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) !=
        PackageManager.PERMISSION_GRANTED
      ) {
        Log.e(
          TAG,
          "downloadWallpaper needs WRITE_EXTERNAL_STORAGE on Android 9 and older; " +
            "the host app must declare it with maxSdkVersion 28 and request it at runtime.",
        )
        return false
      }

      val resolver = appContext.contentResolver
      val normalizedCacheUrl = try {
        HttpsSourceUrlParser.parse(url.trim(), allowUserInfo = false).toString()
      } catch (_: Exception) {
        null
      }

      // Fast Path: reuse fresh decode-verified bytes from WallpaperFastCache (zero network,
      // zero FUSE read-back, zero pixel re-decode!).
      if (normalizedCacheUrl != null) {
        val cached = WallpaperFastCache.getUrl(appContext, normalizedCacheUrl)
        if (cached != null && cached.bytes.isNotEmpty() &&
          DownloadImageFormat.isAcceptableHttpContentType(cached.contentType)
        ) {
          val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
          BitmapFactory.decodeByteArray(cached.bytes, 0, cached.bytes.size, bounds)
          if (bounds.outWidth > 0 && bounds.outHeight > 0) {
            val imageFormat = DownloadImageFormat.choose(
              decodedMimeType = bounds.outMimeType,
              httpContentType = cached.contentType,
            )
            if (imageFormat != null) {
              val insertedUri = insertMediaStoreRow(
                resolver,
                imageFormat,
                pending = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
              ) ?: return false
              uri = insertedUri
              val written = resolver.openOutputStream(insertedUri)?.use { output ->
                output.write(cached.bytes)
                true
              } ?: false
              if (!written) {
                Log.e(TAG, "downloadWallpaper failed: MediaStore did not open an output stream for the new image row.")
                return false
              }
              if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !clearMediaStorePending(resolver, insertedUri)) {
                return false
              }
              completed = true
              return true
            }
          }
        }
      }

      val source = WallpaperSourceData(kind = WallpaperSourceKindData.URL, url = url)
      val openedSource = downloadSourceOpener.openWithMetadata(source)
      val contentType = openedSource.contentType
      if (!DownloadImageFormat.isAcceptableHttpContentType(contentType)) {
        openedSource.close()
        Log.w(
          TAG,
          "downloadWallpaper rejected the download before transfer: " +
            "${DownloadImageFormat.rejectionReason(null, contentType)}.",
        )
        return false
      }

      // Buffer payloads <= 8 MiB in RAM (zero FUSE read-back, zero wasted MediaStore row creation
      // on invalid/corrupt images, single write syscall to MediaStore); spill > 8 MiB to temp file.
      var inMemoryBytes: ByteArray? = null
      openedSource.use { opened ->
        val contentLength = opened.contentLength
        val buffer = IoBufferPool.acquire()
        try {
          if (contentLength > MAX_IN_MEMORY_DOWNLOAD_BYTES) {
            val file = File.createTempFile("async-wallpaper-", ".download", appContext.cacheDir)
            temporaryFile = file
            file.outputStream().use { output ->
              copyStreamWithBuffer(opened.input, output, buffer)
            }
          } else if (contentLength in 1L..MAX_IN_MEMORY_DOWNLOAD_BYTES) {
            var mem: DirectByteArrayOutputStream? = DirectByteArrayOutputStream(contentLength.toInt())
            var fileOut: java.io.FileOutputStream? = null
            try {
              while (true) {
                val read = opened.input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                val currentFileOut = fileOut
                if (currentFileOut != null) {
                  currentFileOut.write(buffer, 0, read)
                } else {
                  val activeMem = mem!!
                  if (activeMem.size() + read > MAX_IN_MEMORY_DOWNLOAD_BYTES) {
                    val file = File.createTempFile("async-wallpaper-", ".download", appContext.cacheDir)
                    temporaryFile = file
                    val out = java.io.FileOutputStream(file)
                    fileOut = out
                    out.write(activeMem.rawBuffer(), 0, activeMem.size())
                    out.write(buffer, 0, read)
                    mem = null
                  } else {
                    activeMem.write(buffer, 0, read)
                  }
                }
              }
            } finally {
              fileOut?.close()
            }
            if (temporaryFile == null) {
              inMemoryBytes = mem!!.toExactByteArray()
            }
          } else {
            var accumulator: SegmentedByteAccumulator? = SegmentedByteAccumulator()
            var fileOut: java.io.FileOutputStream? = null
            try {
              while (true) {
                val read = opened.input.read(buffer)
                if (read < 0) break
                if (read == 0) continue
                val currentFileOut = fileOut
                if (currentFileOut != null) {
                  currentFileOut.write(buffer, 0, read)
                } else {
                  val activeAcc = accumulator!!
                  if (activeAcc.size + read > MAX_IN_MEMORY_DOWNLOAD_BYTES) {
                    val file = File.createTempFile("async-wallpaper-", ".download", appContext.cacheDir)
                    temporaryFile = file
                    val out = java.io.FileOutputStream(file)
                    fileOut = out
                    activeAcc.writeTo(out)
                    out.write(buffer, 0, read)
                    activeAcc.release()
                    accumulator = null
                  } else {
                    activeAcc.write(buffer, 0, read)
                  }
                }
              }
              if (temporaryFile == null) {
                inMemoryBytes = accumulator!!.toByteArray()
              }
            } finally {
              fileOut?.close()
              accumulator?.release()
            }
          }
        } finally {
          IoBufferPool.release(buffer)
        }
      }

      val bytes = inMemoryBytes
      if (bytes != null) {
        if (bytes.isEmpty()) {
          Log.w(TAG, "downloadWallpaper rejected the download: the response body is empty.")
          return false
        }
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
        if (options.outWidth <= 0 || options.outHeight <= 0) {
          Log.w(TAG, "downloadWallpaper rejected the download: the image header has no decodable dimensions.")
          return false
        }
        val imageFormat = DownloadImageFormat.choose(
          decodedMimeType = options.outMimeType,
          httpContentType = contentType,
        ) ?: run {
          Log.w(
            TAG,
            "downloadWallpaper rejected the download: " +
              "${DownloadImageFormat.rejectionReason(options.outMimeType, contentType)}.",
          )
          return false
        }
        if (!validateDownloadedBytes(bytes, bytes.size, options.outWidth, options.outHeight)) {
          Log.w(
            TAG,
            "downloadWallpaper rejected the download: the ${imageFormat.mimeType} image could not be fully decoded.",
          )
          return false
        }
        // Populate WallpaperFastCache for fresh 200 direct responses so subsequent applyWallpaper
        // or repeat downloadWallpaper calls are instant cache hits.
        if (
          normalizedCacheUrl != null &&
          openedSource.statusCode == 200 &&
          openedSource.redirectCount == 0 &&
          !WallpaperFastCache.isNoStore(openedSource.cacheControl)
        ) {
          val expiry = WallpaperFastCache.parseFreshnessExpiryEpochMs(
            cacheControl = openedSource.cacheControl,
            expiresHeader = openedSource.expiresHeader,
            ageHeader = openedSource.ageHeader,
          )
          if (expiry > 0L || !openedSource.etag.isNullOrBlank() || !openedSource.lastModified.isNullOrBlank()) {
            WallpaperFastCache.putUrl(
              context = appContext,
              url = normalizedCacheUrl,
              bytes = bytes,
              contentType = contentType ?: imageFormat.mimeType,
              expiresAtEpochMs = expiry,
              etag = openedSource.etag,
              lastModified = openedSource.lastModified,
              noStore = false,
            )
          }
        }
        val insertedUri = insertMediaStoreRow(
          resolver,
          imageFormat,
          pending = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
        ) ?: return false
        uri = insertedUri
        val written = resolver.openOutputStream(insertedUri)?.use { output ->
          output.write(bytes)
          true
        } ?: false
        if (!written) {
          Log.e(TAG, "downloadWallpaper failed: MediaStore did not open an output stream for the new image row.")
          return false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !clearMediaStorePending(resolver, insertedUri)) {
          return false
        }
        completed = true
        return true
      }

      val downloadedFile = temporaryFile ?: return false
      val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
      BitmapFactory.decodeFile(downloadedFile.absolutePath, options)
      if (options.outWidth <= 0 || options.outHeight <= 0) {
        Log.w(TAG, "downloadWallpaper rejected the download: the image header has no decodable dimensions.")
        return false
      }
      val imageFormat = DownloadImageFormat.choose(
        decodedMimeType = options.outMimeType,
        httpContentType = contentType,
      ) ?: run {
        Log.w(
          TAG,
          "downloadWallpaper rejected the download: " +
            "${DownloadImageFormat.rejectionReason(options.outMimeType, contentType)}.",
        )
        return false
      }
      // A header can report valid dimensions for a truncated file, so decode once with a small
      // sample size to prove the payload is a complete image before publishing it.
      if (!validateDownloadedFile(downloadedFile, options.outWidth, options.outHeight)) {
        Log.w(
          TAG,
          "downloadWallpaper rejected the download: the ${imageFormat.mimeType} image could not be fully decoded.",
        )
        return false
      }
      val insertedUri = insertMediaStoreRow(
        resolver,
        imageFormat,
        pending = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
      ) ?: return false
      uri = insertedUri
      val written = downloadedFile.inputStream().use { input ->
        resolver.openOutputStream(insertedUri)?.use { output ->
          copyStream(input, output)
          true
        } ?: false
      }
      if (!written) {
        Log.e(TAG, "downloadWallpaper failed: MediaStore did not open an output stream for the new image row.")
        return false
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !clearMediaStorePending(resolver, insertedUri)) {
        return false
      }
      completed = true
      true
    } catch (_: OutOfMemoryError) {
      WallpaperFastCache.evictMemoryCaches()
      Log.e(TAG, "downloadWallpaper failed with OutOfMemoryError.")
      false
    } catch (error: Exception) {
      Log.e(TAG, downloadExceptionReason(error))
      false
    } finally {
      // Do not leave an abandoned, user-visible pending record if writing failed midway.
      val failedUri = uri
      if (!completed && failedUri != null) {
        runCatching { appContext.contentResolver.delete(failedUri, null, null) }
      }
      temporaryFile?.delete()
    }
  }

  private fun insertMediaStoreRow(
    resolver: android.content.ContentResolver,
    imageFormat: DownloadImageFormat.Selection,
    pending: Boolean,
  ): Uri? {
    val nowMs = System.currentTimeMillis()
    val nowSec = nowMs / 1_000L
    val values = ContentValues().apply {
      put(
        MediaStore.Images.Media.DISPLAY_NAME,
        "wallpaper_${nowMs}_${downloadSequence.incrementAndGet()}.${imageFormat.extension}",
      )
      put(MediaStore.Images.Media.MIME_TYPE, imageFormat.mimeType)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_PICTURES}/AsyncWallpaper")
        if (pending) {
          put(MediaStore.Images.Media.IS_PENDING, 1)
        }
      } else {
        // Populate DATE_ADDED/DATE_MODIFIED on API 24-28 so OEM Gallery apps don't sort the
        // saved wallpaper to epoch 0 (1970).
        put(MediaStore.Images.Media.DATE_ADDED, nowSec)
        put(MediaStore.Images.Media.DATE_MODIFIED, nowSec)
      }
    }
    val inserted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
      val primaryCollection = MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
      try {
        resolver.insert(primaryCollection, values)
      } catch (_: IllegalArgumentException) {
        null
      } ?: resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
    } else {
      resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
    }
    if (inserted == null) {
      Log.e(TAG, "downloadWallpaper failed: MediaStore did not create a ${imageFormat.mimeType} image row.")
    }
    return inserted
  }

  private fun clearMediaStorePending(
    resolver: android.content.ContentResolver,
    uri: Uri,
  ): Boolean {
    val updatedRows = resolver.update(
      uri,
      ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) },
      null,
      null,
    )
    if (updatedRows == 0) {
      Log.e(TAG, "downloadWallpaper failed: MediaStore updated 0 rows when clearing IS_PENDING.")
      return false
    }
    return true
  }

  private fun validationDecodeOptions(width: Int, height: Int): BitmapFactory.Options {
    return BitmapFactory.Options().apply {
      inSampleSize = WallpaperSourceLoader.calculateInSampleSize(
        width,
        height,
        MAX_DOWNLOAD_VALIDATION_PIXELS,
      )
      inPreferredConfig = Bitmap.Config.RGB_565
    }
  }

  private fun validateDownloadedBytes(bytes: ByteArray, length: Int, width: Int, height: Int): Boolean {
    val decoded = BitmapFactory.decodeByteArray(bytes, 0, length, validationDecodeOptions(width, height))
      ?: return false
    decoded.recycle()
    return true
  }

  private fun validateDownloadedFile(file: File, width: Int, height: Int): Boolean {
    val decoded = BitmapFactory.decodeFile(file.absolutePath, validationDecodeOptions(width, height))
      ?: return false
    decoded.recycle()
    return true
  }

  private fun copyStream(input: InputStream, output: OutputStream) {
    val buffer = IoBufferPool.acquire()
    try {
      copyStreamWithBuffer(input, output, buffer)
    } finally {
      IoBufferPool.release(buffer)
    }
  }

  private fun copyStreamWithBuffer(input: InputStream, output: OutputStream, buffer: ByteArray) {
    while (true) {
      val read = input.read(buffer)
      if (read < 0) {
        break
      }
      if (read > 0) {
        output.write(buffer, 0, read)
      }
    }
  }

  private fun enqueueOperation(
    requestedTarget: WallpaperTargetData?,
    callback: (Result<OperationResultData>) -> Unit,
    operation: () -> OperationResultData,
  ) {
    operationQueue.submit(operation) { result ->
      val data = result.getOrElse { error -> operationFailure(requestedTarget, error) }
      postCallback(callback, Result.success(data))
    }
  }

  private fun enqueueBoolean(
    callback: (Result<Boolean>) -> Unit,
    operation: () -> Boolean,
  ) {
    operationQueue.submit(operation) { result ->
      postCallback(callback, Result.success(result.getOrDefault(false)))
    }
  }


  private fun <T> postCallback(callback: (Result<T>) -> Unit, result: Result<T>) {
    // Flutter's BasicMessageChannel Reply.reply() is thread-safe on Android; invoking directly
    // removes an unnecessary Main-Looper hop per operation.
    callback(result)
  }

  private fun operationFailure(
    requestedTarget: WallpaperTargetData?,
    error: Throwable,
  ): OperationResultData {
    val target = requestedTarget ?: WallpaperTargetData.HOME
    return when (error) {
      is OperationQueueShutdownException -> OperationResultPolicy.failed(
        target,
        ERROR_QUEUE_SHUTDOWN,
        "The wallpaper operation queue is no longer available.",
      )
      is MainThreadUnavailableException -> OperationResultPolicy.foregroundRequired(target)
      is BoundedSourceException -> OperationResultPolicy.failed(target, error.code, error.message ?: "Unable to read the source.")
      is WallpaperSourceException -> OperationResultPolicy.failed(target, error.code, error.message ?: "Unable to read the source.")
      is SecurityException -> OperationResultPolicy.failed(target, ERROR_PERMISSION_DENIED, "Permission was denied.", error.message)
      is OutOfMemoryError -> OperationResultPolicy.failed(target, ERROR_OUT_OF_MEMORY, "The operation exceeded available memory.")
      else -> OperationResultPolicy.failed(target, ERROR_OPERATION_FAILED, "The wallpaper operation failed.", error.message)
    }
  }

  private fun <T> runOnMainBlocking(operation: () -> T): T {
    if (Looper.myLooper() == Looper.getMainLooper()) {
      return operation()
    }
    val latch = CountDownLatch(1)
    val gate = MainThreadOperationGate()
    var result: Result<T>? = null
    val runnable = Runnable {
      if (!gate.begin()) {
        return@Runnable
      }
      try {
        result = runCatching(operation)
      } finally {
        gate.complete()
        latch.countDown()
      }
    }
    if (!mainHandler.post(runnable)) {
      gate.cancelBeforeStart()
      throw MainThreadUnavailableException()
    }
    var interruptedWhileWaiting = false
    val completedWithinTimeout = try {
      latch.await(MAIN_THREAD_WAIT_MILLIS, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
      interruptedWhileWaiting = true
      false
    }
    if (!completedWithinTimeout) {
      mainHandler.removeCallbacks(runnable)
      if (gate.cancelBeforeStart()) {
        if (interruptedWhileWaiting) {
          Thread.currentThread().interrupt()
        }
        throw MainThreadUnavailableException()
      }
      // The main-thread action began before timeout. Wait for that action to finish rather than
      // replying first and allowing a delayed system UI launch or mutation afterward.
      awaitMainOperationCompletion(latch)
    }
    if (interruptedWhileWaiting) {
      Thread.currentThread().interrupt()
    }
    return result?.getOrThrow() ?: throw MainThreadUnavailableException()
  }

  private fun awaitMainOperationCompletion(latch: CountDownLatch) {
    var interrupted = false
    while (true) {
      try {
        latch.await()
        break
      } catch (_: InterruptedException) {
        interrupted = true
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt()
    }
  }

  private fun currentActivity(): Activity? {
    val reference = activityReference
    val activity = reference?.get()
    if (!activity.isUsable()) {
      // Do not erase a newer Activity attached during a configuration change while a queued
      // operation was checking an older weak reference.
      if (activityReference === reference) {
        activityReference = null
      }
      return null
    }
    return activity
  }

  private fun videoValidationCode(error: VideoMetadataValidationException): String {
    return when (error.failure) {
      VideoValidationFailure.MISSING_FILE -> BoundedSourceOpener.ERROR_SOURCE_UNAVAILABLE
      VideoValidationFailure.INVALID_MIME_TYPE -> WallpaperSourceLoader.ERROR_INVALID_CONTENT_TYPE
      VideoValidationFailure.NO_VIDEO_TRACK,
      VideoValidationFailure.INVALID_DIMENSIONS,
      VideoValidationFailure.INVALID_ROTATION,
      VideoValidationFailure.INVALID_DURATION,
      -> ERROR_INVALID_VIDEO
      VideoValidationFailure.RETRIEVER_FAILURE -> ERROR_VIDEO_PREPARATION_FAILED
    }
  }

  private class MainThreadUnavailableException : IllegalStateException()

  companion object {
    private const val TAG = "AsyncWallpaper"
    private const val READ_EXECUTOR_THREADS = 2
    private const val DOWNLOAD_EXECUTOR_THREADS = 3
    private const val PREWARM_EXECUTOR_THREADS = 2
    private const val MAX_VIDEO_SOURCE_BYTES = 256L * 1024L * 1024L
    /** Generous bound for one downloaded wallpaper. */
    private const val MAX_DOWNLOAD_SOURCE_BYTES = 64L * 1024L * 1024L
    private const val MAX_IN_MEMORY_DOWNLOAD_BYTES = 8 * 1024 * 1024
    private const val MAX_DOWNLOAD_VALIDATION_PIXELS = 128L * 128L
    private const val MAIN_THREAD_WAIT_MILLIS = 10_000L
    private val downloadSequence = AtomicLong(0L)

    private val EMPTY_LIVE_WALLPAPER_SCREENS = LiveWallpaperScreensData(
      perScreen = false,
      home = LiveScreenStateData(showsThisWallpaper = false, contentTag = null),
      lock = LiveScreenStateData(showsThisWallpaper = false, contentTag = null),
    )

    private const val ERROR_INVALID_REQUEST = "invalid-request"
    private const val ERROR_PERMISSION_DENIED = "permission-denied"
    private const val ERROR_OUT_OF_MEMORY = "out-of-memory"
    private const val ERROR_OPERATION_FAILED = "operation-failed"
    private const val ERROR_QUEUE_SHUTDOWN = "queue-shutdown"
    private const val ERROR_LIVE_WALLPAPER_UNSUPPORTED = "live-wallpaper-unsupported"
    private const val ERROR_OPENGL_WALLPAPER_UNSUPPORTED = "opengl-live-wallpaper-unsupported"
    private const val ERROR_VIDEO_PREPARATION_FAILED = "video-preparation-failed"
    private const val ERROR_INVALID_VIDEO = "invalid-video"
    private const val ERROR_VIDEO_SCALE_UNSUPPORTED = "video-scale-unsupported"
    private const val ERROR_OPENGL_CONFIGURATION_FAILED = "opengl-configuration-failed"
    private const val ERROR_SYSTEM_UI_UNAVAILABLE = "system-ui-unavailable"
    private const val ERROR_SYSTEM_UI_FAILED = "system-ui-failed"
  }
}
