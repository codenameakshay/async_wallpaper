package com.codenameakshay.async_wallpaper

import android.app.WallpaperManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.media.MediaPlayer
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.util.Log
import android.view.SurfaceHolder
import java.io.IOException

/**
 * `WallpaperManager.COMMAND_REAPPLY` (hidden API). On API 30+ Android does not rebind a live
 * wallpaper when the user sets the same component again; it sends this command to the running
 * engine instead, so the engine must reload its content itself.
 */
internal const val WALLPAPER_COMMAND_REAPPLY = "android.wallpaper.reapply"

/** The two video scaling modes. MediaPlayer crops for centerCrop; [VideoFitRenderer] letterboxes fitCenter. */
enum class VideoWallpaperScaleMode {
  CENTER_CROP,
  FIT_CENTER,
}

/**
 * Live wallpaper backed by the active file managed by [VideoWallpaperRepository].
 * Player work is deliberately contained in the engine: surface and visibility
 * callbacks only transition the pure [VideoPlaybackStateMachine], then the
 * resulting action is applied while holding a single lifecycle lock.
 */
class VideoLiveWallpaper : WallpaperService() {
  override fun onCreateEngine(): Engine = VideoEngine()

  inner class VideoEngine : Engine() {
    private val lifecycleLock = Any()
    private val stateMachine = VideoPlaybackStateMachine()
    private val mainHandler = Handler(Looper.getMainLooper())

    private var mediaPlayer: MediaPlayer? = null
    private var fitRenderer: VideoFitRenderer? = null
    private var playerGeneration = 0L
    private var surfaceTainted = false
    private var serverDiedRetryCount = 0
    private var rendererRecoveryCount = 0
    private var lastPreparedElapsedMs = 0L
    private var pendingRetryRunnable: Runnable? = null

    override fun onSurfaceCreated(holder: SurfaceHolder) {
      super.onSurfaceCreated(holder)
      synchronized(lifecycleLock) {
        surfaceTainted = false
        serverDiedRetryCount = 0
        rendererRecoveryCount = 0
        lastPreparedElapsedMs = 0L
        cancelPendingRetryLocked()
        if (stateMachine.onSurfaceCreated() == VideoPlaybackAction.PREPARE) {
          preparePlayerLocked(holder)
        }
      }
    }

    override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
      super.onSurfaceChanged(holder, format, width, height)
      synchronized(lifecycleLock) {
        fitRenderer?.setSurfaceSize(width, height)
      }
    }

    override fun onVisibilityChanged(visible: Boolean) {
      synchronized(lifecycleLock) {
        applyActionLocked(stateMachine.onVisibilityChanged(visible))
      }
    }

    override fun onSurfaceDestroyed(holder: SurfaceHolder) {
      synchronized(lifecycleLock) {
        cancelPendingRetryLocked()
        applyActionLocked(stateMachine.onSurfaceDestroyed())
      }
      super.onSurfaceDestroyed(holder)
    }

    override fun onDestroy() {
      synchronized(lifecycleLock) {
        cancelPendingRetryLocked()
        applyActionLocked(stateMachine.onEngineDestroyed())
      }
      super.onDestroy()
    }

    /** Reloads the active video when the user confirms this same component again. */
    override fun onCommand(
      action: String?,
      x: Int,
      y: Int,
      z: Int,
      extras: Bundle?,
      resultRequested: Boolean,
    ): Bundle? {
      if (action == WALLPAPER_COMMAND_REAPPLY) {
        synchronized(lifecycleLock) {
          cancelPendingRetryLocked()
          serverDiedRetryCount = 0
          if (stateMachine.onAssetReapplied() == VideoPlaybackAction.PREPARE) {
            releasePlayerLocked(keepFitRenderer = true)
            preparePlayerLocked(surfaceHolder)
          }
        }
      }
      return super.onCommand(action, x, y, z, extras, resultRequested)
    }

    private fun preparePlayerLocked(holder: SurfaceHolder) {
      if (surfaceTainted || !holder.surface.isValid) {
        Log.w(TAG, "Skipping live wallpaper player setup: surface is unavailable or tainted")
        releaseFitRendererLocked()
        stateMachine.onPlayerError()
        return
      }
      val snapshot = try {
        VideoWallpaperRepository(filesDir).openActiveSnapshot().also { opened ->
          try {
            if (opened.input.channel.size() <= 0L) {
              throw IOException("The active wallpaper video is empty.")
            }
          } catch (error: Exception) {
            opened.close()
            throw error
          }
        }
      } catch (error: Exception) {
        Log.w(TAG, "No readable live wallpaper video at ${VideoWallpaperRepository(filesDir).activeFile}", error)
        releaseFitRendererLocked()
        stateMachine.onPlayerError()
        return
      }

      val player = try {
        MediaPlayer()
      } catch (error: Exception) {
        snapshot.close()
        Log.e(TAG, "Unable to create live wallpaper player", error)
        releaseFitRendererLocked()
        stateMachine.onPlayerError()
        return
      }

      val generation = ++playerGeneration
      mediaPlayer = player
      try {
        player.setOnPreparedListener { preparedPlayer ->
          synchronized(lifecycleLock) {
            if (!isCurrentPlayer(preparedPlayer, generation)) {
              return@synchronized
            }
            lastPreparedElapsedMs = SystemClock.elapsedRealtime()
            // Re-assert looping after prepareAsync for OEM MediaPlayers that reset it.
            runCatching { preparedPlayer.isLooping = true }
            applyActionLocked(stateMachine.onPrepared())
          }
        }
        player.setOnCompletionListener { completedPlayer ->
          synchronized(lifecycleLock) {
            if (!isCurrentPlayer(completedPlayer, generation)) {
              return@synchronized
            }
            if (stateMachine.state == VideoPlaybackState.PLAYING) {
              runCatching {
                completedPlayer.seekTo(0)
                completedPlayer.start()
              }.onFailure { error ->
                Log.w(TAG, "Fallback loop restart failed", error)
              }
            }
          }
        }
        player.setOnErrorListener { failedPlayer, what, extra ->
          synchronized(lifecycleLock) {
            if (isCurrentPlayer(failedPlayer, generation)) {
              Log.e(TAG, "Live wallpaper player error: what=$what extra=$extra")
              if (what == MediaPlayer.MEDIA_ERROR_SERVER_DIED &&
                lastPreparedElapsedMs > 0L &&
                SystemClock.elapsedRealtime() - lastPreparedElapsedMs >= SUSTAINED_PLAYBACK_RESET_MS
              ) {
                serverDiedRetryCount = 0
              }
              lastPreparedElapsedMs = 0L
              handlePlayerFailureLocked()
              if (what == MediaPlayer.MEDIA_ERROR_SERVER_DIED) {
                scheduleServerDiedRetryLocked()
              }
            }
          }
          true
        }
        player.setOnVideoSizeChangedListener { sizedPlayer, width, height ->
          synchronized(lifecycleLock) {
            if (isCurrentPlayer(sizedPlayer, generation)) {
              fitRenderer?.setVideoSize(width, height)
            }
          }
        }
        if (snapshot.scaleMode.usesFitRenderer()) {
          val frame = holder.surfaceFrame
          val existingRenderer = fitRenderer
          if (existingRenderer != null && existingRenderer.isUsable()) {
            existingRenderer.resetForNewVideo(frame.width(), frame.height())
          } else {
            if (!releaseFitRendererLocked()) {
              throw IOException("Previous video fit renderer did not release the wallpaper surface in time.")
            }
            fitRenderer = VideoFitRenderer.create(
              holder.surface,
              frame.width(),
              frame.height(),
              onUnhealthy = { failedRenderer -> scheduleRendererRecovery(failedRenderer) },
            )
            if (fitRenderer == null) {
              Log.e(TAG, "fitCenter needs OpenGL ES 2; the video fills the screen without letterboxing")
            }
          }
        } else {
          if (!releaseFitRendererLocked()) {
            throw IOException("Previous video fit renderer did not release the wallpaper surface in time.")
          }
        }
        player.setSurface(fitRenderer?.inputSurface ?: holder.surface)
        player.setDataSource(snapshot.input.fd)
        snapshot.close()
        player.isLooping = true
        // Live wallpaper should never take over the user's audio by default.
        player.setVolume(0f, 0f)
        player.setVideoScalingMode(snapshot.scaleMode.mediaPlayerMode())
        player.prepareAsync()
      } catch (error: RendererInitTimeoutException) {
        runCatching { snapshot.close() }
        // EGL may still connect to holder.surface after an init timeout; taint the surface.
        surfaceTainted = true
        Log.e(TAG, "Timed out initializing live wallpaper fit renderer", error)
        handlePlayerFailureLocked()
      } catch (error: Exception) {
        runCatching { snapshot.close() }
        Log.e(TAG, "Failed to prepare live wallpaper player", error)
        handlePlayerFailureLocked()
      }
    }

    private fun scheduleRendererRecovery(failedRenderer: VideoFitRenderer) {
      mainHandler.post {
        synchronized(lifecycleLock) {
          if (fitRenderer !== failedRenderer ||
            !stateMachine.hasSurface ||
            stateMachine.state == VideoPlaybackState.RELEASED ||
            surfaceTainted
          ) {
            return@synchronized
          }
          if (rendererRecoveryCount >= MAX_RENDERER_RECOVERIES) {
            Log.w(TAG, "Stopping video fit renderer recovery after $rendererRecoveryCount attempts")
            handlePlayerFailureLocked()
            return@synchronized
          }
          rendererRecoveryCount += 1
          Log.w(TAG, "Recovering live wallpaper video fit renderer after EGL error (attempt $rendererRecoveryCount)")
          if (stateMachine.onAssetReapplied() == VideoPlaybackAction.PREPARE) {
            releasePlayerLocked(keepFitRenderer = false)
            preparePlayerLocked(surfaceHolder)
          }
        }
      }
    }

    private fun scheduleServerDiedRetryLocked() {
      val delayMs = serverDiedBackoffMillis(serverDiedRetryCount) ?: return
      if (!stateMachine.hasSurface || stateMachine.state == VideoPlaybackState.RELEASED || surfaceTainted) {
        return
      }
      serverDiedRetryCount += 1
      cancelPendingRetryLocked()
      val retryTask = Runnable {
        synchronized(lifecycleLock) {
          pendingRetryRunnable = null
          if (!stateMachine.hasSurface || stateMachine.state == VideoPlaybackState.RELEASED || surfaceTainted) {
            return@synchronized
          }
          if (stateMachine.onAssetReapplied() == VideoPlaybackAction.PREPARE) {
            preparePlayerLocked(surfaceHolder)
          }
        }
      }
      pendingRetryRunnable = retryTask
      mainHandler.postDelayed(retryTask, delayMs)
    }

    private fun cancelPendingRetryLocked() {
      pendingRetryRunnable?.let(mainHandler::removeCallbacks)
      pendingRetryRunnable = null
    }

    private fun applyActionLocked(action: VideoPlaybackAction) {
      when (action) {
        VideoPlaybackAction.NONE -> Unit
        VideoPlaybackAction.PREPARE -> Unit // Only onSurfaceCreated owns the SurfaceHolder.
        VideoPlaybackAction.START -> startPlayerLocked()
        VideoPlaybackAction.PAUSE -> pausePlayerLocked()
        VideoPlaybackAction.RELEASE -> releasePlayerLocked()
      }
    }

    private fun startPlayerLocked() {
      val player = mediaPlayer ?: return
      try {
        player.start()
      } catch (error: Exception) {
        Log.e(TAG, "Failed to start live wallpaper player", error)
        handlePlayerFailureLocked()
      }
    }

    private fun pausePlayerLocked() {
      val player = mediaPlayer ?: return
      try {
        player.pause()
      } catch (error: Exception) {
        Log.e(TAG, "Failed to pause live wallpaper player", error)
        handlePlayerFailureLocked()
      }
    }

    private fun handlePlayerFailureLocked() {
      stateMachine.onPlayerError()
      releasePlayerLocked()
    }

    /**
     * The only release path. Clearing the references first makes it idempotent. The player stops
     * producing frames before the fit renderer frees its surface.
     */
    private fun releasePlayerLocked(keepFitRenderer: Boolean = false) {
      val player = mediaPlayer
      val renderer = if (keepFitRenderer) null else fitRenderer
      mediaPlayer = null
      if (!keepFitRenderer) {
        fitRenderer = null
      }
      playerGeneration += 1L
      if (player != null) {
        runCatching { player.release() }
          .onFailure { error -> Log.w(TAG, "Failed to release live wallpaper player", error) }
      }
      if (renderer != null && !renderer.release()) {
        surfaceTainted = true
      }
    }

    private fun releaseFitRendererLocked(): Boolean {
      val renderer = fitRenderer ?: return true
      fitRenderer = null
      val cleanlyReleased = renderer.release()
      if (!cleanlyReleased) {
        surfaceTainted = true
      }
      return cleanlyReleased
    }

    private fun isCurrentPlayer(candidate: MediaPlayer, generation: Long): Boolean {
      return mediaPlayer === candidate && playerGeneration == generation
    }
  }

  companion object {
    private const val TAG = "VideoLiveWallpaper"
    private const val SUSTAINED_PLAYBACK_RESET_MS = 10_000L
    private const val MAX_RENDERER_RECOVERIES = 3
    private val SERVER_DIED_BACKOFF_MS = longArrayOf(500L, 1_500L, 3_000L)

    internal fun serverDiedBackoffMillis(retryIndex: Int): Long? =
      SERVER_DIED_BACKOFF_MS.getOrNull(retryIndex)

    fun setToWallpaper(context: Context) {
      val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        putExtra(
          WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
          ComponentName(context, VideoLiveWallpaper::class.java),
        )
      }
      context.startActivity(intent)
    }

    fun openWallpaperChooser(context: Context) {
      val intent = Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      }
      context.startActivity(intent)
    }
  }
}

internal fun VideoWallpaperScaleMode.mediaPlayerMode(): Int {
  return when (this) {
    VideoWallpaperScaleMode.CENTER_CROP -> {
      MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT_WITH_CROPPING
    }
    VideoWallpaperScaleMode.FIT_CENTER -> MediaPlayer.VIDEO_SCALING_MODE_SCALE_TO_FIT
  }
}

/** Pure lifecycle policy exercised by [VideoStateMachineTest] on the JVM. */
enum class VideoPlaybackState {
  IDLE,
  PREPARING,
  PAUSED,
  PLAYING,
  RELEASED,
}

enum class VideoPlaybackAction {
  NONE,
  PREPARE,
  START,
  PAUSE,
  RELEASE,
}

class VideoPlaybackStateMachine {
  var state: VideoPlaybackState = VideoPlaybackState.IDLE
    private set

  var hasSurface: Boolean = false
    private set

  var isVisible: Boolean = false
    private set

  fun onSurfaceCreated(): VideoPlaybackAction {
    if (state == VideoPlaybackState.RELEASED) {
      return VideoPlaybackAction.NONE
    }
    hasSurface = true
    if (state != VideoPlaybackState.IDLE) {
      return VideoPlaybackAction.NONE
    }
    state = VideoPlaybackState.PREPARING
    return VideoPlaybackAction.PREPARE
  }

  fun onVisibilityChanged(visible: Boolean): VideoPlaybackAction {
    if (state == VideoPlaybackState.RELEASED) {
      return VideoPlaybackAction.NONE
    }
    isVisible = visible
    return when {
      state == VideoPlaybackState.PAUSED && visible -> {
        state = VideoPlaybackState.PLAYING
        VideoPlaybackAction.START
      }
      state == VideoPlaybackState.PLAYING && !visible -> {
        state = VideoPlaybackState.PAUSED
        VideoPlaybackAction.PAUSE
      }
      else -> VideoPlaybackAction.NONE
    }
  }

  fun onPrepared(): VideoPlaybackAction {
    if (state == VideoPlaybackState.RELEASED) {
      return VideoPlaybackAction.NONE
    }
    if (!hasSurface) {
      state = VideoPlaybackState.IDLE
      return VideoPlaybackAction.RELEASE
    }
    if (state != VideoPlaybackState.PREPARING) {
      return VideoPlaybackAction.NONE
    }
    return if (isVisible) {
      state = VideoPlaybackState.PLAYING
      VideoPlaybackAction.START
    } else {
      state = VideoPlaybackState.PAUSED
      VideoPlaybackAction.NONE
    }
  }

  /** A new active asset was confirmed; replace the player if a surface can show it now. */
  fun onAssetReapplied(): VideoPlaybackAction {
    if (state == VideoPlaybackState.RELEASED || !hasSurface) {
      return VideoPlaybackAction.NONE
    }
    state = VideoPlaybackState.PREPARING
    return VideoPlaybackAction.PREPARE
  }

  fun onPlayerError(): VideoPlaybackAction {
    if (state == VideoPlaybackState.RELEASED) {
      return VideoPlaybackAction.NONE
    }
    val hadPlayer = state != VideoPlaybackState.IDLE
    state = VideoPlaybackState.IDLE
    return if (hadPlayer) VideoPlaybackAction.RELEASE else VideoPlaybackAction.NONE
  }

  fun onSurfaceDestroyed(): VideoPlaybackAction {
    hasSurface = false
    if (state == VideoPlaybackState.RELEASED || state == VideoPlaybackState.IDLE) {
      return VideoPlaybackAction.NONE
    }
    state = VideoPlaybackState.IDLE
    return VideoPlaybackAction.RELEASE
  }

  fun onEngineDestroyed(): VideoPlaybackAction {
    if (state == VideoPlaybackState.RELEASED) {
      return VideoPlaybackAction.NONE
    }
    val hadPlayer = state != VideoPlaybackState.IDLE
    hasSurface = false
    state = VideoPlaybackState.RELEASED
    return if (hadPlayer) VideoPlaybackAction.RELEASE else VideoPlaybackAction.NONE
  }
}
