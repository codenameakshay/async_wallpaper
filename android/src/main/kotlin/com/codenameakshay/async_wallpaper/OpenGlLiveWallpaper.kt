package com.codenameakshay.async_wallpaper

import android.app.ActivityManager
import android.app.WallpaperManager
import android.app.wallpaper.WallpaperDescription
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.FileUtils
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.service.wallpaper.WallpaperService
import android.system.Os
import android.util.Log
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import androidx.annotation.RequiresApi
import androidx.core.net.toUri
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.math.max

/**
 * Texture sources accepted by the OpenGL wallpaper core.
 *
 * URL sources are deliberately absent: network work is not allowed on the EGL render thread.
 * Callers that accept URLs must download and validate them through their normal source-loading
 * path, then pass the resulting bounded bytes or private file path here.
 */
sealed interface GlTextureSource {
  data class FilePath(val path: String) : GlTextureSource

  data class ContentUri(val uri: String) : GlTextureSource

  class Bytes(bytes: ByteArray) : GlTextureSource {
    private val value = bytes.copyOf()

    val byteCount: Int
      get() = value.size

    fun copyBytes(): ByteArray = value.copyOf()

    internal fun writeTo(output: OutputStream) {
      output.write(value)
    }

    internal fun sha256Hex(): String = sha256HexOf(value)
  }
}

internal fun GlTextureSource.validationInput(): ShaderProgramValidator.TextureInput {
  return when (this) {
    is GlTextureSource.Bytes -> ShaderProgramValidator.TextureInput(sourceSizeBytes = byteCount.toLong())
    is GlTextureSource.FilePath -> ShaderProgramValidator.TextureInput(
      sourceSizeBytes = File(path).takeIf { it.isFile }?.length(),
    )
    is GlTextureSource.ContentUri -> ShaderProgramValidator.TextureInput()
  }
}

/** Signals that a [GlTextureSource] exceeded [ShaderProgramValidator.MAX_TEXTURE_SOURCE_BYTES]. */
internal class TextureSourceTooLargeException(message: String) : IOException(message)

/**
 * Reads [this] into memory, enforcing [ShaderProgramValidator.MAX_TEXTURE_SOURCE_BYTES]. Throws
 * [TextureSourceTooLargeException] when the source is too large, or a plain [IOException] for any
 * other read failure; callers map both to their own exception type and keep the message.
 */
@Throws(IOException::class, TextureSourceTooLargeException::class)
internal fun GlTextureSource.readBoundedBytes(context: Context): ByteArray {
  return when (this) {
    is GlTextureSource.Bytes -> copyBytes().also { bytes ->
      if (bytes.size.toLong() > ShaderProgramValidator.MAX_TEXTURE_SOURCE_BYTES) {
        throw TextureSourceTooLargeException("Texture source exceeds the configured byte limit.")
      }
    }
    is GlTextureSource.FilePath -> {
      val file = File(path)
      if (!file.isFile || !file.canRead()) {
        throw IOException("Texture file is unavailable.")
      }
      if (file.length() > ShaderProgramValidator.MAX_TEXTURE_SOURCE_BYTES) {
        throw TextureSourceTooLargeException("Texture file exceeds the configured byte limit.")
      }
      FileInputStream(file).use(::readBoundedTextureBytes)
    }
    is GlTextureSource.ContentUri -> {
      val parsedUri = uri.toUri()
      if (!parsedUri.scheme.equals("content", ignoreCase = true) || parsedUri.authority.isNullOrBlank()) {
        throw IOException("Texture URI must be a readable content URI.")
      }
      val input = context.contentResolver.openInputStream(parsedUri)
        ?: throw IOException("Texture content URI could not be opened.")
      input.use(::readBoundedTextureBytes)
    }
  }
}

@Throws(IOException::class, TextureSourceTooLargeException::class)
private fun readBoundedTextureBytes(input: InputStream): ByteArray {
  val output = ByteArrayOutputStream()
  val buffer = ByteArray(TEXTURE_READ_BUFFER_SIZE)
  var total = 0L
  while (true) {
    val read = input.read(buffer)
    if (read < 0) {
      break
    }
    total += read.toLong()
    if (total > ShaderProgramValidator.MAX_TEXTURE_SOURCE_BYTES) {
      throw TextureSourceTooLargeException("Texture source exceeds the configured byte limit.")
    }
    output.write(buffer, 0, read)
  }
  return output.toByteArray()
}

private const val TEXTURE_READ_BUFFER_SIZE = 128 * 1024

/**
 * Immutable runtime input for the GLES2 wallpaper renderer.
 *
 * Fragment shaders may declare these optional uniforms with their exact listed types:
 * `u_time` (`float`), `u_resolution` (`vec2`), `u_touch` (`vec2`, normalized), `u_offset`
 * (`vec2`), `u_tilt` (`vec2`, -1..1, (0, 0) without a tilt sensor), and `u_texture0` through
 * `u_texture3` (`sampler2D`). The tilt sensor runs only while the wallpaper is visible and its
 * shader reads `u_tilt`. The safe vertex shader supplies a `varying vec2 v_uv` in conventional
 * bottom-left-origin texture coordinates. Textures are
 * uploaded so that `texture2D(u_texture0, v_uv)` shows them upright.
 */
class OpenGlWallpaperConfiguration(
  val fragmentShader: String,
  textures: List<GlTextureSource> = emptyList(),
  val frameRate: Int = DEFAULT_FRAME_RATE,
  val contentTag: String? = null,
) {
  val textures: List<GlTextureSource> = textures.toList()

  init {
    require(contentTag == null || contentTag.length <= LiveScreenContent.MAX_CONTENT_TAG_LENGTH) {
      "contentTag exceeds its maximum length."
    }
  }

  companion object {
    const val DEFAULT_FRAME_RATE = 30
  }
}

/** Result of validating and persisting a configuration before the service is launched. */
sealed class OpenGlConfigurationResult {
  object Saved : OpenGlConfigurationResult()

  data class Rejected(val error: ShaderProgramValidator.ValidationError) : OpenGlConfigurationResult()
}

internal sealed class OpenGlConfigurationStageResult {
  data class Prepared(val configuration: OpenGlPreparedConfiguration) : OpenGlConfigurationStageResult()

  data class Rejected(val error: ShaderProgramValidator.ValidationError) : OpenGlConfigurationStageResult()
}

internal class OpenGlPreparedConfiguration internal constructor(
  internal val context: Context,
  internal val configuration: OpenGlWallpaperConfiguration,
  internal val rootDirectory: File?,
  internal val generationDirectory: File?,
  internal val texturePaths: List<String>,
) : AutoCloseable {
  internal val stateLock = Any()
  internal var activated = false
  internal var closed = false

  override fun close() {
    OpenGlWallpaperConfigurationStore.closePrepared(this)
  }
}

internal class LoadedOpenGlConfiguration internal constructor(
  val configuration: OpenGlWallpaperConfiguration,
  private val generationDirectory: File?,
) : AutoCloseable {
  private val closed = AtomicBoolean(false)

  /** The description payload that lets another engine render exactly this configuration. */
  fun toScreenContent(): LiveScreenContent = LiveScreenContent(
    fragmentShader = configuration.fragmentShader,
    frameRate = configuration.frameRate,
    textureDirectory = generationDirectory?.name,
    textureCount = configuration.textures.size,
    contentTag = configuration.contentTag,
  )

  override fun close() {
    if (closed.compareAndSet(false, true)) {
      generationDirectory?.let(OpenGlWallpaperConfigurationStore::releaseGeneration)
    }
  }
}

internal class OpenGlEngineContent(configuration: LoadedOpenGlConfiguration) {
  @Volatile
  var content: LiveScreenContent = configuration.toScreenContent()
    private set

  fun adopt(
    chosen: LiveScreenContent,
    load: (LiveScreenContent) -> LoadedOpenGlConfiguration,
  ): LoadedOpenGlConfiguration = replace(load(chosen))

  fun replace(loaded: LoadedOpenGlConfiguration): LoadedOpenGlConfiguration {
    content = loaded.toScreenContent()
    return loaded
  }
}

/**
 * A GLES2 WallpaperService whose EGL context, shader program, textures, and frame loop live on
 * one HandlerThread. It intentionally does not contact the network or invoke Flutter callbacks.
 */
class OpenGlLiveWallpaper : WallpaperService() {
  private val perScreen: Boolean by lazy { AndroidCapabilities.supportsPerScreenLiveWallpaper() }

  override fun onCreateEngine(): Engine {
    return OpenGlEngine(
      OpenGlWallpaperConfigurationStore.load(applicationContext),
      described = null,
    )
  }

  /**
   * Android 16 passes the description it saved for this screen. A description this plugin wrote
   * pins the engine to that content. Any other description, such as the component-only one the
   * stock live picker saves, starts from the staged configuration until the engine knows its
   * screen.
   */
  @RequiresApi(Build.VERSION_CODES.BAKLAVA)
  override fun onCreateEngine(description: WallpaperDescription): Engine {
    val content = LiveScreenDescriptions.read(description) ?: return onCreateEngine()
    return OpenGlEngine(
      OpenGlWallpaperConfigurationStore.loadScreenContent(applicationContext, content),
      described = content,
    )
  }

  private inner class OpenGlEngine(
    configuration: LoadedOpenGlConfiguration,
    private val described: LiveScreenContent?,
  ) : Engine() {
    private val engineContent = OpenGlEngineContent(configuration)
    private val screenContent: LiveScreenContent
      get() = engineContent.content
    private val renderThread = WallpaperRenderThread(applicationContext, configuration)

    init {
      setTouchEventsEnabled(true)
    }

    override fun onCreate(surfaceHolder: SurfaceHolder) {
      super.onCreate(surfaceHolder)
      renderThread.setPreview(isPreview)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && perScreen && !isPreview) {
        adoptScreenContent()
      }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    override fun onWallpaperFlagsChanged(which: Int) {
      super.onWallpaperFlagsChanged(which)
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && perScreen && !isPreview) {
        recordScreens(screenContent)
      }
    }

    /** Keeps this screen's own content across restarts and takes the staged content after a new set. */
    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun adoptScreenContent() {
      val wallpaperIds = currentWallpaperIds()
      val primary = wallpaperIds.keys.firstOrNull() ?: return
      val records = OpenGlWallpaperConfigurationStore.screenRecords(applicationContext)
      val chosen = chooseScreenContent(described, records[primary], wallpaperIds.getValue(primary), screenContent)
      if (chosen != screenContent) {
        val loaded = engineContent.adopt(chosen) { content ->
          OpenGlWallpaperConfigurationStore.loadScreenContent(applicationContext, content)
        }
        renderThread.configurationChanged(loaded)
      }
      OpenGlWallpaperConfigurationStore.recordScreens(applicationContext, wallpaperIds, screenContent)
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun recordScreens(content: LiveScreenContent) {
      val wallpaperIds = currentWallpaperIds()
      if (wallpaperIds.isNotEmpty()) {
        OpenGlWallpaperConfigurationStore.recordScreens(applicationContext, wallpaperIds, content)
      }
    }

    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    private fun currentWallpaperIds(): Map<LiveScreen, Int> {
      val manager = WallpaperManager.getInstance(applicationContext)
      val wallpaperIds = LiveScreen.fromFlags(wallpaperFlags).associateWith { screen ->
        runCatching { manager.getWallpaperId(screen.flag) }.getOrDefault(-1)
      }
      return normalizeScreenWallpaperIds(wallpaperIds)
    }

    override fun onSurfaceCreated(holder: SurfaceHolder) {
      super.onSurfaceCreated(holder)
      renderThread.surfaceCreated(holder.surface)
    }

    override fun onSurfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
      super.onSurfaceChanged(holder, format, width, height)
      renderThread.surfaceChanged(width, height)
    }

    override fun onSurfaceDestroyed(holder: SurfaceHolder) {
      renderThread.surfaceDestroyed(holder.surface)
      super.onSurfaceDestroyed(holder)
    }

    override fun onVisibilityChanged(visible: Boolean) {
      renderThread.visibilityChanged(visible)
    }

    override fun onOffsetsChanged(
      xOffset: Float,
      yOffset: Float,
      xOffsetStep: Float,
      yOffsetStep: Float,
      xPixelOffset: Int,
      yPixelOffset: Int,
    ) {
      renderThread.offsetsChanged(xOffset, yOffset)
    }

    override fun onTouchEvent(event: MotionEvent) {
      renderThread.touchChanged(event.x, event.y)
      super.onTouchEvent(event)
    }

    /**
     * Android sends this when the user sets this same component on this engine's screen again, so
     * it loads the staged configuration. Only this engine's screen changes. An engine pinned by
     * its description keeps that content.
     */
    override fun onCommand(
      action: String?,
      x: Int,
      y: Int,
      z: Int,
      extras: Bundle?,
      resultRequested: Boolean,
    ): Bundle? {
      if (action == WALLPAPER_COMMAND_REAPPLY && described == null) {
        val reloaded = OpenGlWallpaperConfigurationStore.load(applicationContext)
        renderThread.configurationChanged(engineContent.replace(reloaded))
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.BAKLAVA && perScreen && !isPreview) {
          recordScreens(screenContent)
        }
      }
      return super.onCommand(action, x, y, z, extras, resultRequested)
    }

    /**
     * A picker that supports descriptions calls this on the preview engine after the user picks
     * Home, Lock, or both. The system saves the returned description for those screens and hands
     * it back to [onCreateEngine].
     */
    @RequiresApi(Build.VERSION_CODES.BAKLAVA)
    override fun onApplyWallpaper(which: Int): WallpaperDescription? {
      val content = screenContent
      OpenGlWallpaperConfigurationStore.recordScreens(applicationContext, describedScreenIds(which), content)
      return LiveScreenDescriptions.build(content)
    }

    override fun onDestroy() {
      renderThread.shutdown()
      super.onDestroy()
    }
  }

  private class WallpaperRenderThread(
    context: Context,
    initialLoadedConfiguration: LoadedOpenGlConfiguration,
  ) {
    private val appContext = context.applicationContext
    private val thread = HandlerThread("AsyncWallpaper-OpenGL").apply { start() }
    private val handler = Handler(thread.looper)
    private val createdAtNanos = SystemClock.elapsedRealtimeNanos()

    // Everything below is accessed only from [handler].
    private var loadedConfiguration = initialLoadedConfiguration
    private val configuration: OpenGlWallpaperConfiguration
      get() = loadedConfiguration.configuration
    private var frameIntervalNanos = frameIntervalNanosFor(initialLoadedConfiguration.configuration)
    private var nextFrameTargetNanos = 0L
    private val destroyed: Boolean
      get() = tiltLifecycle.destroyed
    private val visible: Boolean
      get() = tiltLifecycle.visible
    private var surface: Surface? = null
    private var surfaceGeneration = 0L
    private var attachedGeneration = -1L
    private var frameGeneration = 0L
    private var scheduledFrameGeneration: Long = NO_SCHEDULED_FRAME
    private var scheduledFrameImmediate = false
    private var fatalSurfaceGeneration: Long? = null
    private var renderer: GlRenderer? = null
    private var width = 1
    private var height = 1
    private var touchX = 0.5f
    private var touchY = 0.5f
    private var offsetX = 0f
    private var offsetY = 0f
    private val pendingTouchRaw = AtomicLong(0L)
    private val touchDispatchQueued = AtomicBoolean(false)
    private val pendingOffset = AtomicLong(0L)
    private val offsetDispatchQueued = AtomicBoolean(false)
    private val surfaceDetaching = AtomicBoolean(false)
    @Volatile
    private var isPreviewEngine = true
    private var consecutiveContextLosses = 0
    private var fellBackToDefaultShader = false
    private val frameState = GlRenderer.FrameState(0f, 1, 1, 0.5f, 0.5f, 0f, 0f)
    @Volatile
    private var tiltSensor: TiltSensor? = null
    private val tiltLifecycle = TiltLifecycle { active ->
      if (active) {
        val sensor = tiltSensor ?: TiltSensor(appContext, handler).also { tiltSensor = it }
        sensor.setActive(true)
      } else {
        tiltSensor?.setActive(false)
        tiltSensor?.tracker?.reset()
      }
    }
    private val touchDispatchRunnable = Runnable {
      touchDispatchQueued.set(false)
      if (destroyed) {
        return@Runnable
      }
      val packed = pendingTouchRaw.get()
      touchX = (unpackFirst(packed) / width.toFloat()).coerceIn(0f, 1f)
      touchY = (unpackSecond(packed) / height.toFloat()).coerceIn(0f, 1f)
      // Do not let touch events bypass context-loss backoff or wake a paused recovery loop.
      if (consecutiveContextLosses == 0 && renderer?.usesTouch != false) {
        scheduleFrame(immediate = true)
      }
    }
    private val offsetDispatchRunnable = Runnable {
      offsetDispatchQueued.set(false)
      if (destroyed) {
        return@Runnable
      }
      val packed = pendingOffset.get()
      offsetX = unpackFirst(packed).coerceIn(0f, 1f)
      offsetY = unpackSecond(packed).coerceIn(0f, 1f)
      if (consecutiveContextLosses == 0 && renderer?.usesOffset != false) {
        scheduleFrame(immediate = true)
      }
    }
    private val frameRunnable = Runnable {
      val generation = scheduledFrameGeneration
      if (scheduledFrameGeneration == generation) {
        scheduledFrameGeneration = NO_SCHEDULED_FRAME
        scheduledFrameImmediate = false
      }
      if (destroyed || surfaceDetaching.get() || generation == NO_SCHEDULED_FRAME || generation != frameGeneration || !canRender()) {
        return@Runnable
      }
      drawFrame()
      val activeRenderer = renderer
      if (activeRenderer != null && (activeRenderer.usesTime || activeRenderer.usesTilt)) {
        scheduleFrame(immediate = false)
      }
    }

    fun setPreview(preview: Boolean) {
      isPreviewEngine = preview
    }

    fun surfaceCreated(newSurface: Surface) {
      surfaceDetaching.set(false)
      handler.post {
        if (destroyed) {
          return@post
        }
        tiltLifecycle.rendererUnavailable()
        surface = newSurface
        surfaceGeneration += 1L
        attachedGeneration = -1L
        fatalSurfaceGeneration = null
        consecutiveContextLosses = 0
        invalidateScheduledFrame()
        scheduleFrame(immediate = true)
      }
    }

    fun surfaceChanged(newWidth: Int, newHeight: Int) {
      handler.post {
        if (destroyed) {
          return@post
        }
        width = max(1, newWidth)
        height = max(1, newHeight)
        renderer?.updateViewport(width, height)
        scheduleFrame(immediate = true)
      }
    }

    /**
     * Detaches EGL from [destroyedSurface] and waits for it, because SurfaceHolder.Callback
     * requires that nothing draws to the surface after onSurfaceDestroyed returns. Setting
     * [surfaceDetaching] and posting at front of queue preempts any queued frames immediately.
     */
    fun surfaceDestroyed(destroyedSurface: Surface) {
      surfaceDetaching.set(true)
      val detached = postAndAwait(handler::postAtFrontOfQueue, SURFACE_DESTROYED_WAIT_MILLIS) {
        if (destroyed) {
          return@postAndAwait
        }
        if (surface === destroyedSurface || surface?.isValid != true) {
          tiltLifecycle.rendererUnavailable()
          surface = null
          attachedGeneration = -1L
          renderer?.detachSurface()
        }
        invalidateScheduledFrame()
      }
      if (!detached) {
        Log.w(TAG, "The OpenGL render thread did not detach the surface within $SURFACE_DESTROYED_WAIT_MILLIS ms.")
      }
    }

    fun visibilityChanged(isVisible: Boolean) {
      handler.post {
        if (destroyed) {
          return@post
        }
        tiltLifecycle.visibilityChanged(isVisible)
        invalidateScheduledFrame()
        if (visible) {
          consecutiveContextLosses = 0
          scheduleFrame(immediate = true)
        }
      }
    }

    fun offsetsChanged(newOffsetX: Float, newOffsetY: Float) {
      pendingOffset.set(packFloats(newOffsetX, newOffsetY))
      if (offsetDispatchQueued.compareAndSet(false, true)) {
        if (!handler.post(offsetDispatchRunnable)) {
          offsetDispatchQueued.set(false)
        }
      }
    }

    fun touchChanged(x: Float, y: Float) {
      pendingTouchRaw.set(packFloats(x, y))
      if (touchDispatchQueued.compareAndSet(false, true)) {
        if (!handler.post(touchDispatchRunnable)) {
          touchDispatchQueued.set(false)
        }
      }
    }

    /** Swaps in a newly confirmed configuration; the next frame builds a renderer for it. */
    fun configurationChanged(newConfiguration: LoadedOpenGlConfiguration) {
      val accepted = handler.post {
        if (destroyed) {
          newConfiguration.close()
          return@post
        }
        tiltLifecycle.rendererUnavailable()
        runCatching { renderer?.release() }
        renderer = null
        val previousConfiguration = loadedConfiguration
        loadedConfiguration = newConfiguration
        frameIntervalNanos = frameIntervalNanosFor(newConfiguration.configuration)
        previousConfiguration.close()
        attachedGeneration = -1L
        fatalSurfaceGeneration = null
        consecutiveContextLosses = 0
        fellBackToDefaultShader = false
        invalidateScheduledFrame()
        scheduleFrame(immediate = true)
      }
      if (!accepted) {
        newConfiguration.close()
      }
    }

    fun shutdown() {
      surfaceDetaching.set(true)
      if (Thread.currentThread() === thread) {
        releaseOnRenderThread()
        thread.quitSafely()
        return
      }
      val released = CountDownLatch(1)
      val accepted = handler.postAtFrontOfQueue {
        releaseOnRenderThread()
        released.countDown()
        thread.quitSafely()
      }
      if (accepted) {
        // Do not perform EGL cleanup from the service/UI thread. A bounded wait gives the queued
        // render task a chance to release resources without risking an indefinite lifecycle stall.
        val finished = runCatching { released.await(SHUTDOWN_WAIT_MILLIS, TimeUnit.MILLISECONDS) }.getOrDefault(false)
        if (!finished) {
          // Ensure hardware sensor listener cannot leak if the render thread is hung in EGL.
          tiltSensor?.setActive(false)
        }
      } else {
        tiltSensor?.setActive(false)
        loadedConfiguration.close()
      }
    }

    private fun scheduleFrame(immediate: Boolean = false, overrideDelayMillis: Long? = null) {
      if (!canRender()) {
        return
      }
      val generation = frameGeneration
      if (scheduledFrameGeneration == generation) {
        if (!immediate || scheduledFrameImmediate) {
          return
        }
        handler.removeCallbacks(frameRunnable)
      }
      scheduledFrameGeneration = generation
      scheduledFrameImmediate = immediate
      val nowNanos = SystemClock.elapsedRealtimeNanos()
      if (overrideDelayMillis != null) {
        nextFrameTargetNanos = nowNanos + overrideDelayMillis * 1_000_000L
        handler.postDelayed(frameRunnable, overrideDelayMillis)
        return
      }
      if (immediate) {
        nextFrameTargetNanos = nowNanos
        handler.post(frameRunnable)
        return
      }
      val candidateTarget = nextFrameTargetNanos + frameIntervalNanos
      nextFrameTargetNanos = if (candidateTarget <= nowNanos) nowNanos else candidateTarget
      val delayMillis = ((nextFrameTargetNanos - nowNanos) + 500_000L) / 1_000_000L
      if (delayMillis <= 0L) {
        handler.post(frameRunnable)
      } else {
        handler.postDelayed(frameRunnable, delayMillis)
      }
    }

    private fun drawFrame() {
      if (surfaceDetaching.get()) return
      val currentSurface = surface ?: return
      if (!currentSurface.isValid) {
        handleSurfaceLost()
        return
      }

      var currentRenderer = renderer
      if (currentRenderer == null) {
        currentRenderer = GlRenderer(appContext, configuration)
        renderer = currentRenderer
      }
      if (attachedGeneration != surfaceGeneration) {
        when (val result = currentRenderer.attachSurface(currentSurface, width, height)) {
          is GlRenderer.Result.Success -> {
            attachedGeneration = surfaceGeneration
            tiltLifecycle.rendererReady(currentRenderer.usesTilt)
          }
          else -> {
            handleRendererResult(result)
            return
          }
        }
      }

      frameState.elapsedSeconds = ((SystemClock.elapsedRealtimeNanos() - createdAtNanos)
        .coerceAtLeast(0L) / NANOS_PER_SECOND).toFloat()
      frameState.width = width
      frameState.height = height
      frameState.touchX = touchX
      frameState.touchY = touchY
      frameState.offsetX = offsetX
      frameState.offsetY = offsetY
      if (tiltLifecycle.active) {
        val tracker = tiltSensor?.tracker
        tiltLifecycle.sample(tracker?.x ?: 0f, tracker?.y ?: 0f)
      }
      frameState.tiltX = tiltLifecycle.x
      frameState.tiltY = tiltLifecycle.y
      val result = currentRenderer.render(frameState)
      handleRendererResult(result)
    }

    private fun handleRendererResult(result: GlRenderer.Result) {
      when (result) {
        is GlRenderer.Result.Success -> {
          consecutiveContextLosses = 0
        }
        is GlRenderer.Result.ContextLost -> {
          tiltLifecycle.rendererUnavailable()
          renderer?.release()
          renderer = null
          attachedGeneration = -1L
          val backoffMs = contextLossBackoffMillis(consecutiveContextLosses)
          consecutiveContextLosses += 1
          if (backoffMs != null) {
            scheduleFrame(immediate = false, overrideDelayMillis = backoffMs)
          } else {
            Log.w(TAG, "Pausing OpenGL context-loss recovery after $consecutiveContextLosses consecutive losses")
            invalidateScheduledFrame()
          }
        }
        is GlRenderer.Result.SurfaceLost -> handleSurfaceLost()
        is GlRenderer.Result.Failure -> {
          tiltLifecycle.rendererUnavailable()
          Log.e(
            TAG,
            "OpenGL wallpaper render failure [${result.code}]: ${result.message}" +
              result.details?.let { details -> " $details" }.orEmpty(),
          )
          renderer?.release()
          renderer = null
          attachedGeneration = -1L
          // On a live (non-preview) engine, if a shader fails driver compile/link (e.g. on a
          // window-only EGL device or after a driver OTA), fall back to the built-in default
          // shader once instead of leaving the user's home/lock screen permanently black.
          val isShaderCompileFailure =
            result.code == GlRenderer.ERROR_FRAGMENT_SHADER_COMPILATION_FAILED ||
              result.code == GlRenderer.ERROR_PROGRAM_LINK_FAILED
          if (!isPreviewEngine && isShaderCompileFailure && !fellBackToDefaultShader) {
            fellBackToDefaultShader = true
            val previous = loadedConfiguration
            loadedConfiguration = LoadedOpenGlConfiguration(
              OpenGlWallpaperConfigurationStore.defaultConfiguration(),
              null,
            )
            frameIntervalNanos = frameIntervalNanosFor(loadedConfiguration.configuration)
            previous.close()
            invalidateScheduledFrame()
            scheduleFrame(immediate = true)
            return
          }
          // Compilation/linking and texture-source failures need a new configuration or surface;
          // do not spin at the requested FPS while a persistent failure remains.
          fatalSurfaceGeneration = surfaceGeneration
          invalidateScheduledFrame()
        }
      }
    }

    private fun handleSurfaceLost() {
      tiltLifecycle.rendererUnavailable()
      renderer?.detachSurface()
      surface = null
      attachedGeneration = -1L
      invalidateScheduledFrame()
    }

    private fun canRender(): Boolean {
      return !destroyed && !surfaceDetaching.get() && visible && surface != null &&
        fatalSurfaceGeneration != surfaceGeneration
    }

    private fun invalidateScheduledFrame() {
      frameGeneration += 1L
      scheduledFrameGeneration = NO_SCHEDULED_FRAME
      scheduledFrameImmediate = false
      nextFrameTargetNanos = 0L
      handler.removeCallbacks(frameRunnable)
    }

    private fun releaseOnRenderThread() {
      if (destroyed) {
        return
      }
      tiltLifecycle.destroy()
      invalidateScheduledFrame()
      handler.removeCallbacks(touchDispatchRunnable)
      handler.removeCallbacks(offsetDispatchRunnable)
      runCatching { renderer?.release() }
      renderer = null
      loadedConfiguration.close()
      surface = null
      attachedGeneration = -1L
    }

    private companion object {
      private const val NO_SCHEDULED_FRAME = -1L
      private const val NANOS_PER_SECOND = 1_000_000_000.0
      private const val NANOS_PER_SECOND_LONG = 1_000_000_000L
      private const val SHUTDOWN_WAIT_MILLIS = 1_000L
      private const val SURFACE_DESTROYED_WAIT_MILLIS = 1_000L

      private fun frameIntervalNanosFor(configuration: OpenGlWallpaperConfiguration): Long = max(
        1_000_000L,
        NANOS_PER_SECOND_LONG / configuration.frameRate.coerceIn(
          ShaderProgramValidator.MIN_FRAME_RATE.toInt(),
          ShaderProgramValidator.MAX_FRAME_RATE.toInt(),
        ),
      )

      private fun packFloats(first: Float, second: Float): Long {
        return (first.toRawBits().toLong() shl 32) or (second.toRawBits().toLong() and 0xFFFFFFFFL)
      }

      private fun unpackFirst(packed: Long): Float = Float.fromBits((packed ushr 32).toInt())

      private fun unpackSecond(packed: Long): Float = Float.fromBits(packed.toInt())
    }
  }

  internal sealed class CachedDriverCheckResult {
    object Passed : CachedDriverCheckResult()
    data class Rejected(val error: ShaderProgramValidator.ValidationError) : CachedDriverCheckResult()
  }

  companion object {
    private const val TAG = "OpenGlLiveWallpaper"

    @Volatile
    private var cachedOpenGlEs2Supported: Boolean? = null

    /** Returns whether the platform advertises the ES2 context required by [GlRenderer]. */
    fun isOpenGlEs2Supported(context: Context): Boolean {
      cachedOpenGlEs2Supported?.let { return it }
      val manager = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
      val supported = manager?.deviceConfigurationInfo?.reqGlEsVersion?.let { version ->
        version >= OPENGL_ES2_VERSION
      } ?: false
      cachedOpenGlEs2Supported = supported
      return supported
    }

    /**
     * Validates the shader, compiles it on this device's driver, and stages bounded texture files
     * without changing the active configuration. Call it off the main thread.
     */
    internal fun stageConfiguration(
      context: Context,
      configuration: OpenGlWallpaperConfiguration,
    ): OpenGlConfigurationStageResult {
      val validation = ShaderProgramValidator.validate(
        fragmentShader = configuration.fragmentShader,
        textures = configuration.textures.map { source -> source.validationInput() },
        frameRate = configuration.frameRate.toLong(),
        openGlEs2Available = isOpenGlEs2Supported(context),
      )
      if (validation is ShaderProgramValidator.Result.Invalid) {
        return OpenGlConfigurationStageResult.Rejected(validation.error)
      }
      checkShaderOnDriver(context.applicationContext, configuration.fragmentShader)?.let { error ->
        return OpenGlConfigurationStageResult.Rejected(error)
      }
      return try {
        OpenGlConfigurationStageResult.Prepared(
          OpenGlWallpaperConfigurationStore.stage(context.applicationContext, configuration),
        )
      } catch (error: TextureStorageException) {
        OpenGlConfigurationStageResult.Rejected(
          ShaderProgramValidator.ValidationError(
            ShaderProgramValidator.ErrorCode.TEXTURE_SOURCE_UNAVAILABLE,
            error.message ?: "Unable to read a texture source.",
          ),
        )
      } catch (error: IOException) {
        OpenGlConfigurationStageResult.Rejected(
          ShaderProgramValidator.ValidationError(
            ShaderProgramValidator.ErrorCode.CONFIGURATION_STORE_FAILED,
            error.message ?: "Unable to persist the OpenGL wallpaper configuration.",
          ),
        )
      } catch (error: SecurityException) {
        OpenGlConfigurationStageResult.Rejected(
          ShaderProgramValidator.ValidationError(
            ShaderProgramValidator.ErrorCode.TEXTURE_SOURCE_UNAVAILABLE,
            "Permission to read a texture source was denied.",
          ),
        )
      }
    }

    /**
     * Compiles and links [fragmentShader] in a warm pbuffer context on an idle-evicted worker
     * thread. Definitive compile/link outcomes are cached in a fast L1 string cache (avoiding
     * SHA-256 on hot repeats), an L2 SHA-256 RAM cache, and persisted across restarts keyed by
     * `Build.FINGERPRINT` + GPU driver signature (`GL_VENDOR|GL_RENDERER|GL_VERSION`).
     */
    private fun checkShaderOnDriver(
      appContext: Context,
      fragmentShader: String,
    ): ShaderProgramValidator.ValidationError? {
      // Fast L1 cache checked before SHA-256 for sub-15us warm staging.
      synchronized(shaderCheckL1Lock) {
        for (i in 0 until shaderCheckL1.size) {
          val entry = shaderCheckL1[i]
          if (entry.shader === fragmentShader ||
            (entry.shader.length == fragmentShader.length && entry.shader == fragmentShader)
          ) {
            return when (val r = entry.result) {
              CachedDriverCheckResult.Passed -> null
              is CachedDriverCheckResult.Rejected -> r.error
            }
          }
        }
      }

      val shaderHash = sha256HexOf(fragmentShader)
      synchronized(shaderCheckCacheLock) {
        shaderCheckCache[shaderHash]
      }?.let { cached ->
        putDriverCheckL1(fragmentShader, cached)
        return when (cached) {
          CachedDriverCheckResult.Passed -> null
          is CachedDriverCheckResult.Rejected -> cached.error
        }
      }

      val currentDriverKey = currentDriverFingerprintKey()
      readPersistedDriverCheck(appContext, shaderHash, currentDriverKey)?.let { persisted ->
        synchronized(shaderCheckCacheLock) {
          shaderCheckCache[shaderHash] = persisted
        }
        putDriverCheckL1(fragmentShader, persisted)
        return when (persisted) {
          CachedDriverCheckResult.Passed -> null
          is CachedDriverCheckResult.Rejected -> persisted.error
        }
      }

      val checked = warmShaderCheckWorker.check(fragmentShader, SHADER_CHECK_TIMEOUT_MILLIS)
      val rejection = shaderCheckRejection(checked)
      val resolvedDriverKey = currentDriverFingerprintKey()
      if (checked is GlRenderer.Result.Success) {
        synchronized(shaderCheckCacheLock) {
          shaderCheckCache[shaderHash] = CachedDriverCheckResult.Passed
        }
        putDriverCheckL1(fragmentShader, CachedDriverCheckResult.Passed)
        persistDriverCheck(appContext, shaderHash, CachedDriverCheckResult.Passed, resolvedDriverKey)
      } else if (rejection != null) {
        val rejected = CachedDriverCheckResult.Rejected(rejection)
        synchronized(shaderCheckCacheLock) {
          shaderCheckCache[shaderHash] = rejected
        }
        putDriverCheckL1(fragmentShader, rejected)
        persistDriverCheck(appContext, shaderHash, rejected, resolvedDriverKey)
      } else {
        Log.w(TAG, "Skipped the driver shader check: $checked")
      }
      return rejection
    }

    private fun putDriverCheckL1(shader: String, result: CachedDriverCheckResult) {
      if (shader.length > SHADER_CHECK_L1_MAX_TOTAL_CHARS) return
      synchronized(shaderCheckL1Lock) {
        var i = 0
        while (i < shaderCheckL1.size) {
          if (shaderCheckL1[i].shader == shader) {
            shaderCheckL1TotalChars -= shaderCheckL1[i].shader.length
            shaderCheckL1.removeAt(i)
            break
          }
          i += 1
        }
        while (shaderCheckL1.isNotEmpty() &&
          (shaderCheckL1.size >= SHADER_CHECK_L1_MAX_ENTRIES ||
            shaderCheckL1TotalChars + shader.length > SHADER_CHECK_L1_MAX_TOTAL_CHARS)
        ) {
          val evicted = shaderCheckL1.removeAt(0)
          shaderCheckL1TotalChars -= evicted.shader.length
        }
        shaderCheckL1.add(DriverCheckL1Entry(shader, result))
        shaderCheckL1TotalChars += shader.length
      }
    }

    private fun currentDriverFingerprintKey(): String {
      val fp = Build.FINGERPRINT.orEmpty()
      val gpuSig = warmShaderCheckWorker.driverSignature()
      return if (gpuSig.isNullOrEmpty()) fp else "$fp|$gpuSig"
    }

    private fun driverCheckPrefs(appContext: Context) =
      appContext.getSharedPreferences(DRIVER_CHECK_CACHE_PREFS, Context.MODE_PRIVATE)

    private fun readPersistedDriverCheck(
      appContext: Context,
      shaderHash: String,
      expectedDriverKey: String,
    ): CachedDriverCheckResult? = runCatching {
      val prefs = driverCheckPrefs(appContext)
      val storedKey = prefs.getString(DRIVER_CHECK_FINGERPRINT_KEY, null) ?: return@runCatching null
      val exactMatch = storedKey == expectedDriverKey
      val fpPrefix = "${Build.FINGERPRINT.orEmpty()}|"
      val prefixMatch = !exactMatch && !expectedDriverKey.contains('|') && storedKey.startsWith(fpPrefix)
      if (!exactMatch && !prefixMatch) {
        return@runCatching null
      }
      val raw = prefs.getString("$DRIVER_CHECK_ENTRY_PREFIX$shaderHash", null) ?: return@runCatching null
      val decoded = decodePersistedDriverCheck(raw) ?: return@runCatching null
      // On cold start before the GPU signature is known, never serve a persisted Rejected entry
      // from a prefix match so Play GPU driver updates re-verify previously rejected shaders.
      if (prefixMatch && decoded is CachedDriverCheckResult.Rejected) {
        return@runCatching null
      }
      decoded
    }.getOrNull()

    private fun persistDriverCheck(
      appContext: Context,
      shaderHash: String,
      outcome: CachedDriverCheckResult,
      driverKey: String,
    ) {
      runCatching {
        val prefs = driverCheckPrefs(appContext)
        val editor = prefs.edit()
        val storedKey = prefs.getString(DRIVER_CHECK_FINGERPRINT_KEY, null)
        if (storedKey != driverKey) {
          editor.clear().putString(DRIVER_CHECK_FINGERPRINT_KEY, driverKey)
        } else if (prefs.all.size >= SHADER_CHECK_CACHE_MAX_ENTRIES + 2) {
          editor.clear().putString(DRIVER_CHECK_FINGERPRINT_KEY, driverKey)
        }
        editor.putString("$DRIVER_CHECK_ENTRY_PREFIX$shaderHash", encodePersistedDriverCheck(outcome))
        editor.apply()
      }
    }

    internal fun encodePersistedDriverCheck(outcome: CachedDriverCheckResult): String {
      return when (outcome) {
        CachedDriverCheckResult.Passed -> "PASS"
        is CachedDriverCheckResult.Rejected -> {
          val err = outcome.error
          "FAIL|${err.code.name}|${err.message.replace('\n', ' ')}|${err.details.orEmpty()}"
        }
      }
    }

    internal fun decodePersistedDriverCheck(raw: String): CachedDriverCheckResult? {
      if (raw == "PASS") return CachedDriverCheckResult.Passed
      if (!raw.startsWith("FAIL|")) return null
      val firstSep = raw.indexOf('|', 5)
      if (firstSep < 0) return null
      val secondSep = raw.indexOf('|', firstSep + 1)
      if (secondSep < 0) return null
      val codeName = raw.substring(5, firstSep)
      val code = runCatching { ShaderProgramValidator.ErrorCode.valueOf(codeName) }.getOrNull() ?: return null
      val message = raw.substring(firstSep + 1, secondSep)
      val details = raw.substring(secondSep + 1).takeIf { it.isNotEmpty() }
      return CachedDriverCheckResult.Rejected(ShaderProgramValidator.ValidationError(code, message, details))
    }

    internal fun contextLossBackoffMillis(consecutiveLosses: Int): Long? =
      CONTEXT_LOSS_BACKOFF_MS.getOrNull(consecutiveLosses)

    /** Commits a staged configuration after its caller has passed the foreground/activity check. */
    internal fun activatePreparedConfiguration(
      context: Context,
      prepared: OpenGlPreparedConfiguration,
    ): OpenGlConfigurationResult {
      return try {
        OpenGlWallpaperConfigurationStore.activate(context.applicationContext, prepared)
        OpenGlConfigurationResult.Saved
      } catch (error: IOException) {
        OpenGlConfigurationResult.Rejected(
          ShaderProgramValidator.ValidationError(
            ShaderProgramValidator.ErrorCode.CONFIGURATION_STORE_FAILED,
            error.message ?: "Unable to persist the OpenGL wallpaper configuration.",
          ),
        )
      } catch (error: SecurityException) {
        OpenGlConfigurationResult.Rejected(
          ShaderProgramValidator.ValidationError(
            ShaderProgramValidator.ErrorCode.CONFIGURATION_STORE_FAILED,
            "Permission to persist the OpenGL wallpaper configuration was denied.",
          ),
        )
      }
    }

    /**
     * Compatibility entry point for callers that do not need a separate Activity recheck. The
     * driver shader check can take up to 2 seconds, so call it off the main thread.
     */
    fun saveConfiguration(
      context: Context,
      configuration: OpenGlWallpaperConfiguration,
    ): OpenGlConfigurationResult {
      return when (val staged = stageConfiguration(context, configuration)) {
        is OpenGlConfigurationStageResult.Rejected -> OpenGlConfigurationResult.Rejected(staged.error)
        is OpenGlConfigurationStageResult.Prepared -> staged.configuration.use { prepared ->
          activatePreparedConfiguration(context, prepared)
        }
      }
    }

    /** Opens the system live-wallpaper flow for this service. */
    fun setToWallpaper(context: Context) {
      val intent = Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER).apply {
        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        putExtra(
          WallpaperManager.EXTRA_LIVE_WALLPAPER_COMPONENT,
          ComponentName(context, OpenGlLiveWallpaper::class.java),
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

    private class DriverCheckL1Entry(
      val shader: String,
      val result: CachedDriverCheckResult,
    )

    private const val OPENGL_ES2_VERSION = 0x0002_0000
    private const val SHADER_CHECK_TIMEOUT_MILLIS = 2_000L
    private const val SHADER_CHECK_IDLE_TIMEOUT_MILLIS = 15_000L
    private const val SHADER_CHECK_CACHE_MAX_ENTRIES = 64
    private const val SHADER_CHECK_L1_MAX_ENTRIES = 8
    private const val SHADER_CHECK_L1_MAX_TOTAL_CHARS = 128 * 1024
    private const val DRIVER_CHECK_CACHE_PREFS = "async_wallpaper.opengl_driver_cache"
    private const val DRIVER_CHECK_FINGERPRINT_KEY = "build_fingerprint"
    private const val DRIVER_CHECK_ENTRY_PREFIX = "s_"
    private val CONTEXT_LOSS_BACKOFF_MS = longArrayOf(100L, 200L, 500L, 1_000L, 2_000L)
    private val shaderCheckRunning = AtomicBoolean(false)
    private val warmShaderCheckWorker = WarmShaderCheckWorker(
      running = shaderCheckRunning,
      idleTimeoutMillis = SHADER_CHECK_IDLE_TIMEOUT_MILLIS,
    )
    private val shaderCheckL1Lock = Any()
    private val shaderCheckL1 = ArrayList<DriverCheckL1Entry>(SHADER_CHECK_L1_MAX_ENTRIES)
    private var shaderCheckL1TotalChars = 0
    private val shaderCheckCacheLock = Any()
    private val shaderCheckCache = object : LinkedHashMap<String, CachedDriverCheckResult>(
      SHADER_CHECK_CACHE_MAX_ENTRIES + 1,
      0.75f,
      true,
    ) {
      override fun removeEldestEntry(
        eldest: MutableMap.MutableEntry<String, CachedDriverCheckResult>,
      ): Boolean = size > SHADER_CHECK_CACHE_MAX_ENTRIES
    }
  }
}

/**
 * Keeps a single 1x1 EGL pbuffer + compiled vertex shader warm on a dedicated daemon HandlerThread
 * for [idleTimeoutMillis], releasing all EGL resources when idle. Uses [running] as the same
 * hung-driver guard as [runShaderCheck]: a timed-out call blocks new driver checks until it returns.
 */
private class WarmShaderCheckWorker(
  private val running: AtomicBoolean,
  private val idleTimeoutMillis: Long,
) {
  private val workerLock = Any()
  private var workerThread: HandlerThread? = null
  private var workerHandler: Handler? = null
  private var session: ShaderCheckSession? = null
  @Volatile
  private var lastKnownDriverSignature: String? = null

  fun driverSignature(): String? = lastKnownDriverSignature ?: synchronized(workerLock) {
    session?.driverSignature
  }

  private val idleReleaseRunnable = Runnable {
    val activeSession: ShaderCheckSession?
    val threadToQuit: HandlerThread?
    synchronized(workerLock) {
      if (running.get()) {
        return@Runnable
      }
      activeSession = session
      threadToQuit = workerThread
      session = null
      workerHandler = null
      workerThread = null
    }
    runCatching { activeSession?.release() }
    threadToQuit?.quitSafely()
  }

  fun check(fragmentShader: String, timeoutMillis: Long): GlRenderer.Result {
    if (!running.compareAndSet(false, true)) {
      return GlRenderer.Result.Failure(SHADER_CHECK_SKIPPED, "An earlier shader check is still running.")
    }
    val result = AtomicReference<GlRenderer.Result>()
    val done = CountDownLatch(1)
    val posted = try {
      postToWorker(fragmentShader, result, done) || run {
        // Dying thread may report isAlive == true briefly during quitSafely(); reset and retry once.
        resetWorker()
        postToWorker(fragmentShader, result, done)
      }
    } catch (error: Throwable) {
      running.set(false)
      return GlRenderer.Result.Failure(SHADER_CHECK_SKIPPED, "The shader check could not start: $error")
    }
    if (!posted) {
      running.set(false)
      return GlRenderer.Result.Failure(SHADER_CHECK_SKIPPED, "The shader check could not be scheduled.")
    }
    val finished = try {
      done.await(timeoutMillis, TimeUnit.MILLISECONDS)
    } catch (error: InterruptedException) {
      Thread.currentThread().interrupt()
      false
    }
    return if (finished) {
      result.get()
        ?: GlRenderer.Result.Failure(SHADER_CHECK_SKIPPED, "The shader check returned no result.")
    } else {
      GlRenderer.Result.Failure(SHADER_CHECK_SKIPPED, "The shader check gave no result within $timeoutMillis ms.")
    }
  }

  private fun postToWorker(
    fragmentShader: String,
    result: AtomicReference<GlRenderer.Result>,
    done: CountDownLatch,
  ): Boolean {
    val (currentHandler, currentSession) = ensureWorker()
    return currentHandler.post {
      try {
        val checked = currentSession.check(fragmentShader)
        currentSession.driverSignature?.let { sig -> lastKnownDriverSignature = sig }
        result.set(checked)
      } catch (error: Throwable) {
        runCatching { currentSession.release() }
        result.set(GlRenderer.Result.Failure(SHADER_CHECK_SKIPPED, "The shader check failed: $error"))
      } finally {
        synchronized(workerLock) {
          if (workerHandler === currentHandler) {
            currentHandler.removeCallbacks(idleReleaseRunnable)
            currentHandler.postDelayed(idleReleaseRunnable, idleTimeoutMillis)
          }
        }
        running.set(false)
        done.countDown()
      }
    }
  }

  private fun resetWorker() = synchronized(workerLock) {
    workerThread = null
    workerHandler = null
    session = null
  }

  private fun ensureWorker(): Pair<Handler, ShaderCheckSession> = synchronized(workerLock) {
    val existingThread = workerThread
    val existingHandler = workerHandler
    val existingSession = session
    if (existingThread != null && existingThread.isAlive && existingHandler != null && existingSession != null) {
      existingHandler.removeCallbacks(idleReleaseRunnable)
      return@synchronized existingHandler to existingSession
    }
    val newThread = HandlerThread("AsyncWallpaper-ShaderCheck").apply {
      isDaemon = true
      start()
    }
    val newHandler = Handler(newThread.looper)
    val newSession = ShaderCheckSession()
    workerThread = newThread
    workerHandler = newHandler
    session = newSession
    newHandler to newSession
  }
}

/**
 * Posts [block] and waits up to [timeoutMillis] for it to finish. Returns false when [post]
 * accepted the block and it did not finish in time, or when the caller was interrupted; a rejected
 * post has nothing to wait for.
 */
internal fun postAndAwait(post: (Runnable) -> Boolean, timeoutMillis: Long, block: () -> Unit): Boolean {
  val done = CountDownLatch(1)
  val accepted = post(
    Runnable {
      try {
        block()
      } finally {
        done.countDown()
      }
    },
  )
  if (!accepted) {
    return true
  }
  return try {
    done.await(timeoutMillis, TimeUnit.MILLISECONDS)
  } catch (error: InterruptedException) {
    Thread.currentThread().interrupt()
    false
  }
}

/**
 * Maps a driver shader check to a staging rejection. Only a fragment shader that fails to compile
 * or link is rejected; a check that could not run (null, EGL failures, window-only configs) is not.
 */
internal fun shaderCheckRejection(result: GlRenderer.Result): ShaderProgramValidator.ValidationError? {
  val failure = result as? GlRenderer.Result.Failure ?: return null
  val code = when (failure.code) {
    ShaderProgramValidator.ErrorCode.SHADER_COMPILATION_FAILED.wireCode ->
      ShaderProgramValidator.ErrorCode.SHADER_COMPILATION_FAILED
    ShaderProgramValidator.ErrorCode.SHADER_LINK_FAILED.wireCode -> ShaderProgramValidator.ErrorCode.SHADER_LINK_FAILED
    else -> return null
  }
  return ShaderProgramValidator.ValidationError(code, failure.message, failure.details)
}

/**
 * Runs [check] on a daemon thread and waits up to [timeoutMillis]. While [running] is set, later
 * calls do not start another thread, so a hung driver cannot collect threads and EGL contexts.
 * A busy, crashed, or late check returns a failure that [shaderCheckRejection] does not reject.
 */
internal fun runShaderCheck(
  running: AtomicBoolean,
  timeoutMillis: Long,
  check: () -> GlRenderer.Result,
): GlRenderer.Result {
  if (!running.compareAndSet(false, true)) {
    return GlRenderer.Result.Failure(SHADER_CHECK_SKIPPED, "An earlier shader check is still running.")
  }
  val result = AtomicReference<GlRenderer.Result>()
  val done = CountDownLatch(1)
  try {
    thread(name = "AsyncWallpaper-ShaderCheck", isDaemon = true) {
      try {
        result.set(check())
      } catch (error: Throwable) {
        result.set(GlRenderer.Result.Failure(SHADER_CHECK_SKIPPED, "The shader check failed: $error"))
      } finally {
        running.set(false)
        done.countDown()
      }
    }
  } catch (error: Throwable) {
    running.set(false)
    return GlRenderer.Result.Failure(SHADER_CHECK_SKIPPED, "The shader check could not start: $error")
  }
  val finished = try {
    done.await(timeoutMillis, TimeUnit.MILLISECONDS)
  } catch (error: InterruptedException) {
    Thread.currentThread().interrupt()
    false
  }
  return if (finished) {
    result.get()
  } else {
    GlRenderer.Result.Failure(SHADER_CHECK_SKIPPED, "The shader check gave no result within $timeoutMillis ms.")
  }
}

private const val SHADER_CHECK_SKIPPED = "shader-check-skipped"

/** Persists a renderable configuration in the application-private files directory. */
internal object OpenGlWallpaperConfigurationStore {
  private const val PREFERENCES_NAME = "async_wallpaper.opengl"
  private const val KEY_SHADER = "fragment_shader"
  private const val KEY_FRAME_RATE = "frame_rate"
  private const val KEY_TEXTURE_COUNT = "texture_count"
  private const val KEY_TEXTURE_PATH_PREFIX = "texture_path_"
  private const val KEY_CONTENT_TAG = "content_tag"
  private const val KEY_SCREEN_WALLPAPER_ID = "wallpaper_id"
  private const val TEXTURE_DIRECTORY = "async_wallpaper_opengl"
  private const val TEXTURE_BLOBS_DIRECTORY = "blobs"
  private const val TEXTURE_FILE_SUFFIX = ".texture"
  private const val KEY_SCREEN_TEXTURE_DIRECTORY = "async_wallpaper.texture_directory"
  private const val MAX_CACHED_UNREFERENCED_BLOBS = 32
  // Texture byte I/O stays outside this lock; preferences and generation membership share it.
  private val configurationLock = ReentrantLock()
  // Serializes blob installation, hardlinking, and unreferenced blob pruning inside blobs/.
  private val blobLock = Any()
  // Active temp filenames currently being written outside blobLock so the reaper never deletes them.
  private val activeStagingTempNames = HashSet<String>()
  private val textureFileHashCacheLock = Any()
  private val textureFileHashCache = object : LinkedHashMap<String, String>(64, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?): Boolean = size > 64
  }

  fun load(context: Context): LoadedOpenGlConfiguration = load(
    context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE),
    File(context.filesDir, TEXTURE_DIRECTORY),
  )

  internal fun load(
    preferences: android.content.SharedPreferences,
    rootDirectory: File,
  ): LoadedOpenGlConfiguration = configurationLock.withLock {
    val shader = preferences.getString(KEY_SHADER, null)
      ?: return@withLock LoadedOpenGlConfiguration(defaultConfiguration(), null)
    val frameRate = preferences.getInt(KEY_FRAME_RATE, OpenGlWallpaperConfiguration.DEFAULT_FRAME_RATE)
    val count = preferences.getInt(KEY_TEXTURE_COUNT, 0)
    if (count !in 0..ShaderProgramValidator.MAX_TEXTURE_COUNT) {
      return@withLock LoadedOpenGlConfiguration(defaultConfiguration(), null)
    }
    val textures = ArrayList<GlTextureSource>(count)
    repeat(count) { index ->
      val path = preferences.getString("$KEY_TEXTURE_PATH_PREFIX$index", null)
        ?: return@withLock LoadedOpenGlConfiguration(defaultConfiguration(), null)
      textures += GlTextureSource.FilePath(path)
    }
    val generationDirectory = generationDirectoryFor(rootDirectory, textures, count)
      ?: if (count == 0) null else return@withLock LoadedOpenGlConfiguration(defaultConfiguration(), null)
    val tag = preferences.getString(KEY_CONTENT_TAG, null)
    if (tag != null && tag.length > LiveScreenContent.MAX_CONTENT_TAG_LENGTH) {
      return@withLock LoadedOpenGlConfiguration(defaultConfiguration(), null)
    }
    leaseIfValid(OpenGlWallpaperConfiguration(shader, textures, frameRate, tag), generationDirectory)
  }

  /**
   * Loads the content one screen's description names. A missing or tampered texture directory
   * falls back to the default shader, never to the staged slot, so one screen cannot pick up
   * the content meant for the other.
   */
  fun loadScreenContent(context: Context, content: LiveScreenContent): LoadedOpenGlConfiguration =
    loadScreenContent(File(context.filesDir, TEXTURE_DIRECTORY), content)

  internal fun loadScreenContent(rootDirectory: File, content: LiveScreenContent): LoadedOpenGlConfiguration =
    configurationLock.withLock {
      val directory = content.textureDirectory?.let { name ->
        File(rootDirectory, name)
      }
      val textures = List(content.textureCount) { index ->
        GlTextureSource.FilePath(File(directory, "$index$TEXTURE_FILE_SUFFIX").path)
      }
      val generationDirectory = if (content.textureCount == 0) {
        null
      } else {
        generationDirectoryFor(rootDirectory, textures, content.textureCount)
          ?: return@withLock LoadedOpenGlConfiguration(defaultConfiguration(), null)
      }
      leaseIfValid(
        OpenGlWallpaperConfiguration(content.fragmentShader, textures, content.frameRate, content.contentTag),
        generationDirectory,
      )
    }

  private fun leaseIfValid(
    configuration: OpenGlWallpaperConfiguration,
    generationDirectory: File?,
  ): LoadedOpenGlConfiguration {
    val validation = ShaderProgramValidator.validate(
      fragmentShader = configuration.fragmentShader,
      textures = configuration.textures.map { source -> source.validationInput() },
      frameRate = configuration.frameRate.toLong(),
      openGlEs2Available = true,
    )
    return if (validation.isValid) {
      generationDirectory?.let(OpenGlGenerationLeases::acquire)
      LoadedOpenGlConfiguration(configuration, generationDirectory)
    } else {
      LoadedOpenGlConfiguration(defaultConfiguration(), null)
    }
  }

  private class RecordedScreenMirror(
    val prefsRef: java.lang.ref.WeakReference<android.content.SharedPreferences>,
    val directories: MutableMap<LiveScreen, String?>,
  )

  private val recordedScreensMemoryLock = Any()
  // Identity-matched list (never calls hashCode/equals on SharedPreferences proxies).
  private val recordedScreensMemory = ArrayList<RecordedScreenMirror>()
  private val screenPersistExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { runnable ->
    Thread(runnable, "AsyncWallpaper-OpenGlPrefs").apply { isDaemon = true }
  }

  private fun recordedScreenMirrorForLocked(
    preferences: android.content.SharedPreferences,
    create: Boolean,
  ): MutableMap<LiveScreen, String?>? {
    var i = recordedScreensMemory.size - 1
    var found: MutableMap<LiveScreen, String?>? = null
    while (i >= 0) {
      val entry = recordedScreensMemory[i]
      val target = entry.prefsRef.get()
      if (target == null) {
        recordedScreensMemory.removeAt(i)
      } else if (target === preferences) {
        found = entry.directories
      }
      i -= 1
    }
    if (found == null && create) {
      found = HashMap()
      recordedScreensMemory.add(RecordedScreenMirror(java.lang.ref.WeakReference(preferences), found))
    }
    return found
  }

  /** Remembers what each screen's engine draws, so its textures survive cleanup and callers can ask. */
  fun recordScreens(context: Context, wallpaperIds: Map<LiveScreen, Int>, content: LiveScreenContent) =
    recordScreens(context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE), wallpaperIds, content)

  internal fun recordScreens(
    preferences: android.content.SharedPreferences,
    wallpaperIds: Map<LiveScreen, Int>,
    content: LiveScreenContent,
  ) =
    configurationLock.withLock {
      if (wallpaperIds.isEmpty()) {
        return@withLock
      }
      synchronized(recordedScreensMemoryLock) {
        val map = recordedScreenMirrorForLocked(preferences, create = true)!!
        wallpaperIds.keys.forEach { screen -> map[screen] = content.textureDirectory }
      }
      val existing = screenRecords(preferences)
      val unchanged = wallpaperIds.all { (screen, wallpaperId) ->
        val record = existing[screen]
        record != null && record.wallpaperId == wallpaperId && record.content == content
      }
      if (unchanged) {
        return@withLock
      }
      val editor = preferences.edit()
      wallpaperIds.forEach { (screen, wallpaperId) ->
        val prefix = screenPrefix(screen)
        LiveScreenContent.keys.forEach { key -> editor.remove("$prefix$key") }
        editor.putInt("$prefix$KEY_SCREEN_WALLPAPER_ID", wallpaperId)
        content.toEntries().forEach { (key, value) ->
          when (value) {
            is String -> editor.putString("$prefix$key", value)
            is Int -> editor.putInt("$prefix$key", value)
          }
        }
      }
      editor.apply()
      // Follow up with a durable background commit so process death cannot drop recorded screens.
      runCatching {
        screenPersistExecutor.execute {
          runCatching { preferences.edit().commit() }
        }
      }
    }

  fun screenRecords(context: Context): Map<LiveScreen, LiveScreenRecord> = configurationLock.withLock {
    screenRecords(context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE))
  }

  private fun screenRecords(preferences: android.content.SharedPreferences): Map<LiveScreen, LiveScreenRecord> {
    val values = preferences.all
    return LiveScreen.ALL.mapNotNull { screen ->
      val prefix = screenPrefix(screen)
      val wallpaperId = values["$prefix$KEY_SCREEN_WALLPAPER_ID"] as? Int ?: return@mapNotNull null
      val content = LiveScreenContent.fromEntries(
        LiveScreenContent.keys.associateWith { key -> values["$prefix$key"] },
      ) ?: return@mapNotNull null
      screen to LiveScreenRecord(wallpaperId, content)
    }.toMap()
  }

  private fun screenPrefix(screen: LiveScreen) = "screen.${screen.name.lowercase()}."

  private fun recordedScreenDirectories(
    preferences: android.content.SharedPreferences,
    rootDirectory: File,
  ): Set<File> {
    val directories = HashSet<File>(LiveScreen.ALL.size * 2)
    for (screen in LiveScreen.ALL) {
      val name = preferences.getString("${screenPrefix(screen)}$KEY_SCREEN_TEXTURE_DIRECTORY", null)
      if (name != null && LiveScreenContent.isGenerationDirectoryName(name)) {
        directories += File(rootDirectory, name)
      }
    }
    synchronized(recordedScreensMemoryLock) {
      recordedScreenMirrorForLocked(preferences, create = false)?.values?.forEach { name ->
        if (name != null && LiveScreenContent.isGenerationDirectoryName(name)) {
          directories += File(rootDirectory, name)
        }
      }
    }
    return directories
  }

  private fun putOrRemove(editor: android.content.SharedPreferences.Editor, key: String, value: String?) {
    if (value == null) editor.remove(key) else editor.putString(key, value)
  }

  internal fun createStagedGeneration(generationDirectory: File) {
    configurationLock.withLock {
      OpenGlGenerationLeases.registerStaged(generationDirectory)
      if (!generationDirectory.mkdir()) {
        throw IOException("Unable to allocate OpenGL texture storage.")
      }
    }
  }

  @Throws(IOException::class, TextureStorageException::class)
  fun stage(context: Context, configuration: OpenGlWallpaperConfiguration): OpenGlPreparedConfiguration {
    if (configuration.textures.isEmpty()) {
      return OpenGlPreparedConfiguration(
        context,
        configuration,
        File(context.filesDir, TEXTURE_DIRECTORY),
        null,
        emptyList(),
      )
    }
    val rootDirectory = File(context.filesDir, TEXTURE_DIRECTORY)
    if (!rootDirectory.isDirectory && !rootDirectory.mkdirs() && !rootDirectory.isDirectory) {
      throw IOException("Unable to create the OpenGL texture directory.")
    }
    if (!rootDirectory.isDirectory) {
      throw IOException("OpenGL texture storage is not a directory.")
    }
    val blobsDirectory = File(rootDirectory, TEXTURE_BLOBS_DIRECTORY)
    if (!blobsDirectory.isDirectory && !blobsDirectory.mkdirs() && !blobsDirectory.isDirectory) {
      throw IOException("Unable to create the OpenGL texture blob cache.")
    }
    val generationDirectory = File(
      rootDirectory,
      "$OPEN_GL_CONFIGURATION_DIRECTORY_PREFIX${UUID.randomUUID()}",
    )
    try {
      createStagedGeneration(generationDirectory)
      val persistedTextures = configuration.textures.mapIndexed { index, source ->
        val destination = File(generationDirectory, "$index$TEXTURE_FILE_SUFFIX")
        stageTextureSource(context, source, blobsDirectory, destination)
        destination.absolutePath
      }
      return OpenGlPreparedConfiguration(
        context = context,
        configuration = OpenGlWallpaperConfiguration(
          configuration.fragmentShader,
          persistedTextures.map(GlTextureSource::FilePath),
          configuration.frameRate,
          configuration.contentTag,
        ),
        rootDirectory = rootDirectory,
        generationDirectory = generationDirectory,
        texturePaths = persistedTextures,
      )
    } catch (error: Exception) {
      OpenGlGenerationLeases.abandonStaged(generationDirectory)
      deleteOpenGlGenerationDirectory(rootDirectory, generationDirectory)
      throw error
    }
  }

  @Throws(IOException::class)
  fun activate(context: Context, prepared: OpenGlPreparedConfiguration) {
    synchronized(prepared.stateLock) {
      if (prepared.closed || prepared.activated) {
        throw IOException("The staged OpenGL configuration is no longer available.")
      }
      if (context !== prepared.context &&
        context.filesDir != prepared.context.filesDir &&
        context.filesDir.canonicalFile != prepared.context.filesDir.canonicalFile
      ) {
        throw IOException("The staged OpenGL configuration belongs to another application.")
      }
      configurationLock.withLock {
        val preferences = context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE)
        val previousPreferences = preferences.all
        val editor = preferences.edit()
          .putString(KEY_SHADER, prepared.configuration.fragmentShader)
          .putInt(KEY_FRAME_RATE, prepared.configuration.frameRate)
          .putInt(KEY_TEXTURE_COUNT, prepared.texturePaths.size)
        putOrRemove(editor, KEY_CONTENT_TAG, prepared.configuration.contentTag)
        repeat(ShaderProgramValidator.MAX_TEXTURE_COUNT) { index ->
          val path = prepared.texturePaths.getOrNull(index)
          if (path == null) {
            editor.remove("$KEY_TEXTURE_PATH_PREFIX$index")
          } else {
            editor.putString("$KEY_TEXTURE_PATH_PREFIX$index", path)
          }
        }
        // Durable commit is required before closePrepared deletes obsolete generation directories,
        // so a crash or disk-full failure cannot leave persisted prefs pointing at deleted textures.
        if (!editor.commit()) {
          restoreConfigurationPreferences(preferences, previousPreferences)
          throw IOException("Unable to persist the OpenGL wallpaper configuration.")
        }
        prepared.activated = true
      }
    }
  }

  fun closePrepared(prepared: OpenGlPreparedConfiguration) {
    val shouldCleanup = synchronized(prepared.stateLock) {
      if (prepared.closed) {
        return
      }
      prepared.closed = true
      prepared.generationDirectory?.let(OpenGlGenerationLeases::abandonStaged)
      prepared.activated
    }
    val root = prepared.rootDirectory ?: return
    if (shouldCleanup) {
      cleanupObsoleteGenerations(prepared.context, root)
    } else {
      prepared.generationDirectory?.let { directory -> deleteOpenGlGenerationDirectory(root, directory) }
    }
  }

  fun releaseGeneration(directory: File) {
    OpenGlGenerationLeases.release(directory)
  }

  private fun cleanupObsoleteGenerations(context: Context, rootDirectory: File) {
    cleanupObsoleteGenerations(context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE), rootDirectory)
  }

  internal fun cleanupObsoleteGenerations(preferences: android.content.SharedPreferences, rootDirectory: File) {
    configurationLock.withLock {
      val count = preferences.getInt(KEY_TEXTURE_COUNT, 0)
      val activeDirectory = if (count in 1..ShaderProgramValidator.MAX_TEXTURE_COUNT) {
        preferences.getString("${KEY_TEXTURE_PATH_PREFIX}0", null)?.let { File(it).parentFile?.canonicalFile }
      } else {
        null
      }
      val protected = OpenGlGenerationLeases.protectedDirectories() +
        recordedScreenDirectories(preferences, rootDirectory)
      val candidates = obsoleteOpenGlGenerationDirectories(rootDirectory, activeDirectory, protected)
      candidates.forEach { directory -> deleteOpenGlGenerationDirectory(rootDirectory, directory) }
    }
  }

  private fun generationDirectoryFor(
    rootDirectory: File,
    textures: List<GlTextureSource>,
    count: Int,
  ): File? {
    if (count == 0) {
      return null
    }
    val root = rootDirectory.canonicalFile
    val paths = textures.map { source -> (source as? GlTextureSource.FilePath)?.path ?: return null }
    val directory = File(paths.first()).parentFile?.canonicalFile ?: return null
    if (directory.parentFile != root || !directory.name.startsWith(OPEN_GL_CONFIGURATION_DIRECTORY_PREFIX)) {
      return null
    }
    if (paths.withIndex().any { (index, path) -> File(path).canonicalFile != File(directory, "$index$TEXTURE_FILE_SUFFIX").canonicalFile }) {
      return null
    }
    if (paths.any { path -> !File(path).isFile || !File(path).canRead() }) {
      return null
    }
    return directory
  }

  private fun restoreConfigurationPreferences(
    preferences: android.content.SharedPreferences,
    previousValues: Map<String, *>,
  ) {
    val editor = preferences.edit()
    configurationPreferenceKeys().forEach { key ->
      when (val value = previousValues[key]) {
        is String -> editor.putString(key, value)
        is Int -> editor.putInt(key, value)
        else -> editor.remove(key)
      }
    }
    // A failed write cannot always be recovered (for example, exhausted storage), but this keeps
    // the in-process view consistent whenever the platform allows the old values to be restored.
    editor.commit()
  }

  private fun configurationPreferenceKeys(): List<String> {
    return buildList {
      add(KEY_SHADER)
      add(KEY_FRAME_RATE)
      add(KEY_TEXTURE_COUNT)
      add(KEY_CONTENT_TAG)
      repeat(ShaderProgramValidator.MAX_TEXTURE_COUNT) { index ->
        add("$KEY_TEXTURE_PATH_PREFIX$index")
      }
    }
  }

  internal fun defaultConfiguration(): OpenGlWallpaperConfiguration {
    return OpenGlWallpaperConfiguration(
      fragmentShader = DEFAULT_FRAGMENT_SHADER,
      frameRate = OpenGlWallpaperConfiguration.DEFAULT_FRAME_RATE,
    )
  }

  @Throws(IOException::class, TextureStorageException::class)
  private fun stageTextureSource(
    context: Context,
    source: GlTextureSource,
    blobsDirectory: File,
    destination: File,
  ) {
    when (source) {
      is GlTextureSource.Bytes -> stageBytesTexture(source, blobsDirectory, destination)
      is GlTextureSource.FilePath -> stageFileTexture(source, blobsDirectory, destination)
      is GlTextureSource.ContentUri -> stageContentUriTexture(context, source, blobsDirectory, destination)
    }
  }

  @Throws(IOException::class, TextureStorageException::class)
  private fun stageBytesTexture(
    source: GlTextureSource.Bytes,
    blobsDirectory: File,
    destination: File,
  ) {
    val size = source.byteCount.toLong()
    if (size > ShaderProgramValidator.MAX_TEXTURE_SOURCE_BYTES) {
      throw TextureStorageException("Texture source exceeds the configured byte limit.")
    }
    val hashHex = source.sha256Hex()
    val blobFile = File(blobsDirectory, "$hashHex$TEXTURE_FILE_SUFFIX")
    if (tryLinkExistingBlob(blobFile, size, destination)) {
      return
    }
    val tempFile = File(blobsDirectory, ".tmp-${UUID.randomUUID()}")
    synchronized(blobLock) { activeStagingTempNames.add(tempFile.name) }
    try {
      FileOutputStream(tempFile).use { output ->
        source.writeTo(output)
        output.flush()
        output.channel.force(false)
      }
      installBlobAndLink(tempFile, blobFile, size, destination, blobsDirectory)
    } finally {
      synchronized(blobLock) { activeStagingTempNames.remove(tempFile.name) }
      if (tempFile.exists()) {
        tempFile.delete()
      }
    }
  }

  @Throws(IOException::class, TextureStorageException::class)
  private fun stageFileTexture(
    source: GlTextureSource.FilePath,
    blobsDirectory: File,
    destination: File,
  ) {
    val sourceFile = File(source.path)
    val statKeyAndSize = statTextureFile(sourceFile)
      ?: throw TextureStorageException("Texture file is unavailable.")
    val statCacheKey = statKeyAndSize.first
    val fileLength = statKeyAndSize.second
    if (fileLength > ShaderProgramValidator.MAX_TEXTURE_SOURCE_BYTES) {
      throw TextureStorageException("Texture file exceeds the configured byte limit.")
    }
    val cachedHashHex = synchronized(textureFileHashCacheLock) {
      textureFileHashCache[statCacheKey]
    }
    if (cachedHashHex != null) {
      val cachedBlob = File(blobsDirectory, "$cachedHashHex$TEXTURE_FILE_SUFFIX")
      if (tryLinkExistingBlob(cachedBlob, fileLength, destination)) {
        return
      }
    }
    // Single-pass stream + SHA-256 directly to temp file (avoids double-reading on blob miss).
    val tempFile = File(blobsDirectory, ".tmp-${UUID.randomUUID()}")
    synchronized(blobLock) { activeStagingTempNames.add(tempFile.name) }
    try {
      val (copiedHash, copiedSize) = streamBoundedToFile(
        openInput = { FileInputStream(sourceFile) },
        destination = tempFile,
        blobsDirectory = blobsDirectory,
      )
      if (copiedSize == fileLength) {
        synchronized(textureFileHashCacheLock) {
          textureFileHashCache[statCacheKey] = copiedHash
        }
      }
      val finalBlob = File(blobsDirectory, "$copiedHash$TEXTURE_FILE_SUFFIX")
      installBlobAndLink(tempFile, finalBlob, copiedSize, destination, blobsDirectory)
    } finally {
      synchronized(blobLock) { activeStagingTempNames.remove(tempFile.name) }
      if (tempFile.exists()) {
        tempFile.delete()
      }
    }
  }

  private fun statTextureFile(sourceFile: File): Pair<String, Long>? {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
      try {
        val st = Os.stat(sourceFile.path)
        if ((st.st_mode and 0xF000) != 0x8000) return null
        val mt = st.st_mtim
        val ct = st.st_ctim
        val key = if (mt.tv_nsec != 0L || ct.tv_nsec != 0L) {
          "S:${st.st_dev}:${st.st_ino}:${st.st_size}:${mt.tv_sec}:${mt.tv_nsec}:${ct.tv_sec}:${ct.tv_nsec}"
        } else {
          "P:${sourceFile.absolutePath}:${st.st_size}:${mt.tv_sec}:${ct.tv_sec}"
        }
        return key to st.st_size
      } catch (_: android.system.ErrnoException) {
        return null
      } catch (_: Throwable) {
        // Fallback for JVM unit tests.
      }
    }
    if (!sourceFile.isFile || !sourceFile.canRead()) return null
    val len = sourceFile.length()
    return "F:${sourceFile.absolutePath}|$len|${sourceFile.lastModified()}" to len
  }

  @Throws(IOException::class, TextureStorageException::class)
  private fun stageContentUriTexture(
    context: Context,
    source: GlTextureSource.ContentUri,
    blobsDirectory: File,
    destination: File,
  ) {
    val parsedUri = source.uri.toUri()
    if (!parsedUri.scheme.equals("content", ignoreCase = true) || parsedUri.authority.isNullOrBlank()) {
      throw TextureStorageException("Texture URI must be a readable content URI.")
    }
    val tempFile = File(blobsDirectory, ".tmp-${UUID.randomUUID()}")
    synchronized(blobLock) { activeStagingTempNames.add(tempFile.name) }
    try {
      val (hashHex, size) = streamBoundedToFile(
        openInput = {
          context.contentResolver.openInputStream(parsedUri)
            ?: throw TextureStorageException("Texture content URI could not be opened.")
        },
        destination = tempFile,
        blobsDirectory = blobsDirectory,
      )
      val blobFile = File(blobsDirectory, "$hashHex$TEXTURE_FILE_SUFFIX")
      installBlobAndLink(tempFile, blobFile, size, destination, blobsDirectory)
    } finally {
      synchronized(blobLock) { activeStagingTempNames.remove(tempFile.name) }
      if (tempFile.exists()) {
        tempFile.delete()
      }
    }
  }

  @Throws(IOException::class, TextureStorageException::class)
  private fun streamBoundedToFile(
    openInput: () -> InputStream,
    destination: File,
    blobsDirectory: File,
  ): Pair<String, Long> {
    val digest = MessageDigest.getInstance("SHA-256")
    val buffer = ByteArray(TEXTURE_READ_BUFFER_SIZE)
    var total = 0L
    val input = try {
      openInput()
    } catch (error: TextureStorageException) {
      throw error
    } catch (error: IOException) {
      throw TextureStorageException(error.message ?: "Unable to read a texture source.")
    }
    input.use { stream ->
      FileOutputStream(destination).use { output ->
        while (true) {
          val read = try {
            stream.read(buffer)
          } catch (error: IOException) {
            throw TextureStorageException(error.message ?: "Unable to read a texture source.")
          }
          if (read < 0) break
          total += read.toLong()
          if (total > ShaderProgramValidator.MAX_TEXTURE_SOURCE_BYTES) {
            throw TextureStorageException("Texture source exceeds the configured byte limit.")
          }
          digest.update(buffer, 0, read)
          output.write(buffer, 0, read)
        }
        val hashHex = bytesToHex(digest.digest())
        val existingBlob = File(blobsDirectory, "$hashHex$TEXTURE_FILE_SUFFIX")
        if (!existingBlob.isFile || existingBlob.length() != total) {
          output.flush()
          output.channel.force(false)
        }
        return hashHex to total
      }
    }
  }

  private fun tryLinkExistingBlob(blobFile: File, expectedSize: Long, destination: File): Boolean {
    synchronized(blobLock) {
      if (!blobFile.isFile || blobFile.length() != expectedSize) {
        return false
      }
      linkOrCopyTexture(blobFile, destination)
      return true
    }
  }

  private fun installBlobAndLink(
    tempFile: File,
    blobFile: File,
    expectedSize: Long,
    destination: File,
    blobsDirectory: File,
  ) {
    synchronized(blobLock) {
      if (!blobFile.isFile || blobFile.length() != expectedSize) {
        try {
          Os.rename(tempFile.absolutePath, blobFile.absolutePath)
        } catch (_: Throwable) {
          if (!tempFile.renameTo(blobFile) && (!blobFile.isFile || blobFile.length() != expectedSize)) {
            throw IOException("Unable to store the OpenGL texture blob.")
          }
        }
      }
      linkOrCopyTexture(blobFile, destination)
      pruneUnreferencedBlobsLocked(blobsDirectory, keep = blobFile)
    }
  }

  private fun linkOrCopyTexture(blobFile: File, destination: File) {
    if (HardlinkSupport.tryLink(blobFile, destination)) {
      return
    }
    FileInputStream(blobFile).use { input ->
      FileOutputStream(destination).use { output ->
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          FileUtils.copy(input.fd, output.fd)
        } else {
          input.copyTo(output, bufferSize = TEXTURE_READ_BUFFER_SIZE)
        }
        output.channel.force(false)
      }
    }
  }

  internal fun pruneUnreferencedBlobsLocked(blobsDirectory: File, keep: File) {
    val entries = blobsDirectory.listFiles() ?: return
    val nowMs = System.currentTimeMillis()
    val blobs = ArrayList<File>(entries.size)
    for (file in entries) {
      if (!file.isFile) continue
      if (file.name.startsWith(".tmp-")) {
        if (file.name !in activeStagingTempNames && nowMs - file.lastModified() > ABANDONED_TEMP_BLOB_AGE_MS) {
          file.delete()
        }
      } else if (file.name.endsWith(TEXTURE_FILE_SUFFIX)) {
        blobs.add(file)
      }
    }
    if (blobs.size <= MAX_CACHED_UNREFERENCED_BLOBS) {
      return
    }
    val unreferenced = blobs.filter { file ->
      file != keep && runCatching { Os.stat(file.absolutePath).st_nlink <= 1L }.getOrDefault(false)
    }
    if (unreferenced.size <= MAX_CACHED_UNREFERENCED_BLOBS) {
      return
    }
    unreferenced.sortedBy { it.lastModified() }
      .take(unreferenced.size - MAX_CACHED_UNREFERENCED_BLOBS)
      .forEach { it.delete() }
  }

  private const val ABANDONED_TEMP_BLOB_AGE_MS = 60_000L

  private const val DEFAULT_FRAGMENT_SHADER = """
    precision mediump float;
    varying vec2 v_uv;
    uniform float u_time;
    uniform vec2 u_resolution;
    uniform vec2 u_touch;
    uniform vec2 u_offset;

    void main() {
      vec2 uv = v_uv + (u_offset - 0.5) * 0.02;
      float wave = 0.5 + 0.5 * sin(u_time * 0.25 + uv.x * 6.2831853);
      gl_FragColor = vec4(0.03 + wave * 0.05, 0.05 + wave * 0.08, 0.10 + wave * 0.12, 1.0);
    }
  """
}

private class TextureStorageException(message: String) : IOException(message)

private fun sha256HexOf(text: String): String = sha256HexOf(text.toByteArray(Charsets.UTF_8))

private fun sha256HexOf(bytes: ByteArray): String {
  val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
  return bytesToHex(digest)
}

private fun bytesToHex(bytes: ByteArray): String {
  val chars = CharArray(bytes.size * 2)
  for (index in bytes.indices) {
    val value = bytes[index].toInt() and 0xFF
    chars[index * 2] = SHA_HEX_DIGITS[value ushr 4]
    chars[index * 2 + 1] = SHA_HEX_DIGITS[value and 0x0F]
  }
  return String(chars)
}

private val SHA_HEX_DIGITS = charArrayOf(
  '0', '1', '2', '3', '4', '5', '6', '7', '8', '9', 'a', 'b', 'c', 'd', 'e', 'f',
)

internal const val OPEN_GL_CONFIGURATION_DIRECTORY_PREFIX = "configuration-"

internal fun obsoleteOpenGlGenerationDirectories(
  rootDirectory: File,
  activeDirectory: File?,
  protectedDirectories: Set<File>,
): List<File> {
  val active = activeDirectory?.canonicalFile
  val protected = protectedDirectories.mapTo(HashSet()) { directory -> directory.canonicalFile }
  return rootDirectory.listFiles()
    ?.filter { directory ->
      directory.isDirectory &&
        directory.name.startsWith(OPEN_GL_CONFIGURATION_DIRECTORY_PREFIX) &&
        directory.canonicalFile != active &&
        directory.canonicalFile !in protected
    }
    .orEmpty()
}

/**
 * Deletes one generated configuration directory only when it is a direct child of [rootDirectory].
 * Canonical-path checks keep a malformed path or a symlink from reaching arbitrary filesystem data.
 */
internal fun deleteOpenGlGenerationDirectory(rootDirectory: File, generationDirectory: File): Boolean {
  val canonicalRoot = runCatching { rootDirectory.canonicalFile }.getOrElse { return false }
  val canonicalGeneration = runCatching { generationDirectory.canonicalFile }.getOrElse { return false }
  val directChild = File(canonicalRoot, generationDirectory.name)
  if (canonicalGeneration != directChild ||
    canonicalGeneration.parentFile != canonicalRoot ||
    !canonicalGeneration.name.startsWith(OPEN_GL_CONFIGURATION_DIRECTORY_PREFIX) ||
    (generationDirectory.exists() && !generationDirectory.isDirectory)
  ) {
    return false
  }
  return deleteInsideOpenGlRoot(canonicalRoot, canonicalGeneration)
}

private fun deleteInsideOpenGlRoot(rootDirectory: File, target: File): Boolean {
  val absoluteTarget = target.absoluteFile
  val canonicalTarget = runCatching { target.canonicalFile }.getOrElse { return false }
  if (absoluteTarget != canonicalTarget) {
    // Do not traverse a symlink. Deleting the link itself is safe and never deletes its target.
    return target.delete()
  }
  if (!isWithinOpenGlRoot(rootDirectory, canonicalTarget)) {
    return false
  }
  if (canonicalTarget.isDirectory) {
    val children = canonicalTarget.listFiles() ?: return false
    if (children.any { child -> !deleteInsideOpenGlRoot(rootDirectory, child) }) {
      return false
    }
  }
  return canonicalTarget.delete()
}

private fun isWithinOpenGlRoot(rootDirectory: File, candidate: File): Boolean {
  var current: File? = candidate
  while (current != null) {
    if (current == rootDirectory) {
      return true
    }
    current = current.parentFile
  }
  return false
}
