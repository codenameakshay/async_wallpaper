package com.codenameakshay.async_wallpaper

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.view.Surface
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Thrown when [VideoFitRenderer.create] does not finish within its bound and EGL may still touch the Surface. */
internal class RendererInitTimeoutException(
  message: String,
  cause: Throwable? = null,
) : IOException(message, cause)

/** Only fitCenter needs the renderer; centerCrop is handled by MediaPlayer itself. */
internal fun VideoWallpaperScaleMode.usesFitRenderer(): Boolean = this == VideoWallpaperScaleMode.FIT_CENTER

/**
 * The aspect-preserving video rectangle inside the surface, or null while either size is unknown.
 * It uses the same math as static fitCenter wallpapers.
 */
internal fun fitCenterViewport(videoWidth: Int, videoHeight: Int, surfaceWidth: Int, surfaceHeight: Int): RectSpec? {
  if (videoWidth <= 0 || videoHeight <= 0 || surfaceWidth <= 0 || surfaceHeight <= 0) {
    return null
  }
  return BitmapTransformMath.calculate(
    WallpaperScaleModeData.FIT_CENTER,
    videoWidth,
    videoHeight,
    surfaceWidth,
    surfaceHeight,
  ).destinationRect
}

/**
 * Draws MediaPlayer frames into the wallpaper surface with black bars. No MediaPlayer scaling mode
 * keeps the aspect ratio without cropping: `SCALE_TO_FIT` stretches to the surface.
 *
 * One instance serves one player. GL work runs on its own thread, which never takes the engine's
 * lifecycle lock, so the engine can block on [create] and [release] while holding it. [release]
 * waits until the wallpaper surface is disconnected, as `SurfaceHolder.Callback` requires.
 */
internal class VideoFitRenderer private constructor(
  private val target: Surface,
  private val onUnhealthy: ((VideoFitRenderer) -> Unit)? = null,
) {
  private val thread = HandlerThread("AsyncWallpaperVideoFit").apply { start() }
  private val handler = Handler(thread.looper)

  // Everything below is owned by the render thread.
  private var display: EGLDisplay = EGL14.EGL_NO_DISPLAY
  private var displayInitialized = false
  private var context: EGLContext = EGL14.EGL_NO_CONTEXT
  private var windowSurface: EGLSurface = EGL14.EGL_NO_SURFACE
  private var program = 0
  private var vboId = 0
  private var uTextureLoc = -1
  private var uTexMatrixLoc = -1
  private var aPositionLoc = -1
  private var aTexCoordLoc = -1
  private var textureId = 0
  private var surfaceTexture: SurfaceTexture? = null
  private var decoderSurface: Surface? = null
  private val textureMatrix = FloatArray(16)
  private var videoWidth = 0
  private var videoHeight = 0
  private var surfaceWidth = 0
  private var surfaceHeight = 0
  private var cachedViewport: RectSpec? = null
  private var hasFrame = false
  private val releasing = AtomicBoolean(false)
  private val unhealthy = AtomicBoolean(false)
  @Volatile
  private var released = false

  /** The surface MediaPlayer decodes into. Valid until [release]. */
  lateinit var inputSurface: Surface
    private set

  fun isUsable(): Boolean =
    !released && !releasing.get() && !unhealthy.get() && ::inputSurface.isInitialized && inputSurface.isValid

  fun resetForNewVideo(width: Int, height: Int) {
    if (releasing.get() || unhealthy.get()) return
    handler.post {
      if (released || releasing.get() || unhealthy.get()) {
        return@post
      }
      if (width > 0 && height > 0) {
        surfaceWidth = width
        surfaceHeight = height
      }
      videoWidth = 0
      videoHeight = 0
      cachedViewport = null
      hasFrame = false
      drawFrame()
    }
  }

  fun setVideoSize(width: Int, height: Int) {
    if (releasing.get() || unhealthy.get()) return
    handler.post {
      if (released || releasing.get() || unhealthy.get()) return@post
      videoWidth = width
      videoHeight = height
      cachedViewport = fitCenterViewport(videoWidth, videoHeight, surfaceWidth, surfaceHeight)
      drawFrame()
    }
  }

  fun setSurfaceSize(width: Int, height: Int) {
    if (releasing.get() || unhealthy.get()) return
    handler.post {
      if (released || releasing.get() || unhealthy.get()) return@post
      surfaceWidth = width
      surfaceHeight = height
      cachedViewport = fitCenterViewport(videoWidth, videoHeight, surfaceWidth, surfaceHeight)
      drawFrame()
    }
  }

  /**
   * Releases every GL, EGL, and surface resource and waits until the wallpaper surface is free.
   * Returns `true` when the wallpaper surface was cleanly disconnected, or `false` if the render
   * thread did not finish within [TIMEOUT_MILLIS] (surface must be treated as tainted).
   */
  fun release(): Boolean {
    releasing.set(true)
    handler.removeCallbacksAndMessages(null)
    val done = CountDownLatch(1)
    val posted = handler.postAtFrontOfQueue {
      try {
        teardown()
      } finally {
        done.countDown()
      }
    }
    if (!posted) {
      return true
    }
    val finished = try {
      done.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
    } catch (_: InterruptedException) {
      Thread.currentThread().interrupt()
      false
    }
    if (!finished) {
      Log.w(TAG, "The video fit renderer did not release within $TIMEOUT_MILLIS ms")
    }
    return finished
  }

  /** Triggers non-blocking teardown after an initialization timeout or interruption. */
  private fun releaseAsync() {
    releasing.set(true)
    handler.removeCallbacksAndMessages(null)
    handler.postAtFrontOfQueue { teardown() }
  }

  private fun initialize(width: Int, height: Int): Boolean {
    surfaceWidth = width
    surfaceHeight = height
    display = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    if (display == EGL14.EGL_NO_DISPLAY) {
      return false
    }
    val version = IntArray(2)
    if (!EGL14.eglInitialize(display, version, 0, version, 1)) {
      display = EGL14.EGL_NO_DISPLAY
      return false
    }
    displayInitialized = true
    val config = chooseConfig() ?: return false
    context = EGL14.eglCreateContext(
      display,
      config,
      EGL14.EGL_NO_CONTEXT,
      intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
      0,
    )
    if (context == EGL14.EGL_NO_CONTEXT) {
      return false
    }
    windowSurface = EGL14.eglCreateWindowSurface(display, config, target, intArrayOf(EGL14.EGL_NONE), 0)
    if (windowSurface == EGL14.EGL_NO_SURFACE ||
      !EGL14.eglMakeCurrent(display, windowSurface, windowSurface, context)
    ) {
      return false
    }
    program = buildProgram()
    if (program == 0) {
      return false
    }
    uTextureLoc = GLES20.glGetUniformLocation(program, "uTexture")
    uTexMatrixLoc = GLES20.glGetUniformLocation(program, "uTexMatrix")
    aPositionLoc = GLES20.glGetAttribLocation(program, "aPosition")
    aTexCoordLoc = GLES20.glGetAttribLocation(program, "aTexCoord")
    if (aPositionLoc < 0 || aTexCoordLoc < 0) {
      return false
    }
    val buffers = IntArray(1)
    GLES20.glGenBuffers(1, buffers, 0)
    vboId = buffers[0]
    if (vboId != 0) {
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vboId)
      QUAD_INTERLEAVED.position(0)
      GLES20.glBufferData(
        GLES20.GL_ARRAY_BUFFER,
        QUAD_INTERLEAVED.capacity() * Float.SIZE_BYTES,
        QUAD_INTERLEAVED,
        GLES20.GL_STATIC_DRAW,
      )
    }
    val textures = IntArray(1)
    GLES20.glGenTextures(1, textures, 0)
    textureId = textures[0]
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
    GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)

    GLES20.glDisable(GLES20.GL_SCISSOR_TEST)
    GLES20.glClearColor(0f, 0f, 0f, 1f)
    GLES20.glUseProgram(program)
    if (uTextureLoc >= 0) {
      GLES20.glUniform1i(uTextureLoc, 0)
    }
    if (vboId != 0) {
      val strideBytes = VERTEX_STRIDE_FLOATS * Float.SIZE_BYTES
      GLES20.glEnableVertexAttribArray(aPositionLoc)
      GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, strideBytes, 0)
      GLES20.glEnableVertexAttribArray(aTexCoordLoc)
      GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, strideBytes, 2 * Float.SIZE_BYTES)
    }
    cachedViewport = fitCenterViewport(videoWidth, videoHeight, surfaceWidth, surfaceHeight)

    val texture = SurfaceTexture(textureId)
    surfaceTexture = texture
    texture.setOnFrameAvailableListener({ onFrameAvailable() }, handler)
    inputSurface = Surface(texture).also { decoderSurface = it }
    drawFrame()
    return true
  }

  private fun chooseConfig(): EGLConfig? {
    val configs = arrayOfNulls<EGLConfig>(1)
    val count = IntArray(1)
    val attributes = intArrayOf(
      EGL14.EGL_RENDERABLE_TYPE,
      EGL14.EGL_OPENGL_ES2_BIT,
      EGL14.EGL_SURFACE_TYPE,
      EGL14.EGL_WINDOW_BIT,
      EGL14.EGL_RED_SIZE,
      8,
      EGL14.EGL_GREEN_SIZE,
      8,
      EGL14.EGL_BLUE_SIZE,
      8,
      EGL14.EGL_ALPHA_SIZE,
      8,
      EGL14.EGL_NONE,
    )
    if (!EGL14.eglChooseConfig(display, attributes, 0, configs, 0, 1, count, 0) || count[0] <= 0) {
      return null
    }
    return configs[0]
  }

  private fun onFrameAvailable() {
    val texture = surfaceTexture ?: return
    if (released || releasing.get() || unhealthy.get()) {
      return
    }
    try {
      texture.updateTexImage()
      texture.getTransformMatrix(textureMatrix)
      hasFrame = true
    } catch (error: RuntimeException) {
      Log.w(TAG, "Unable to read a video frame", error)
      return
    }
    drawFrame()
  }

  /** Clears the whole surface to black, then draws the latest frame inside the fitted rectangle. */
  private fun drawFrame() {
    if (released || releasing.get() || unhealthy.get() || windowSurface == EGL14.EGL_NO_SURFACE) {
      return
    }
    GLES20.glViewport(0, 0, surfaceWidth, surfaceHeight)
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    val viewport = if (hasFrame) cachedViewport else null
    if (viewport != null) {
      // GL viewports start at the bottom-left corner.
      GLES20.glViewport(viewport.left, surfaceHeight - viewport.bottom, viewport.width, viewport.height)
      if (uTexMatrixLoc >= 0) {
        GLES20.glUniformMatrix4fv(uTexMatrixLoc, 1, false, textureMatrix, 0)
      }
      if (vboId == 0) {
        GLES20.glEnableVertexAttribArray(aPositionLoc)
        GLES20.glVertexAttribPointer(aPositionLoc, 2, GLES20.GL_FLOAT, false, 0, QUAD_POSITIONS)
        GLES20.glEnableVertexAttribArray(aTexCoordLoc)
        GLES20.glVertexAttribPointer(aTexCoordLoc, 2, GLES20.GL_FLOAT, false, 0, QUAD_TEX_COORDS)
      }
      GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }
    if (!EGL14.eglSwapBuffers(display, windowSurface)) {
      val error = EGL14.eglGetError()
      Log.w(TAG, "eglSwapBuffers failed: 0x${Integer.toHexString(error)}")
      if (isFatalSwapError(error) && unhealthy.compareAndSet(false, true)) {
        onUnhealthy?.invoke(this)
      }
    }
  }

  private fun buildProgram(): Int {
    val vertex = compileShader(GLES20.GL_VERTEX_SHADER, VERTEX_SHADER)
    val fragment = compileShader(GLES20.GL_FRAGMENT_SHADER, FRAGMENT_SHADER)
    if (vertex == 0 || fragment == 0) {
      GLES20.glDeleteShader(vertex)
      GLES20.glDeleteShader(fragment)
      return 0
    }
    val linked = GLES20.glCreateProgram()
    GLES20.glAttachShader(linked, vertex)
    GLES20.glAttachShader(linked, fragment)
    GLES20.glLinkProgram(linked)
    GLES20.glDeleteShader(vertex)
    GLES20.glDeleteShader(fragment)
    val status = IntArray(1)
    GLES20.glGetProgramiv(linked, GLES20.GL_LINK_STATUS, status, 0)
    if (status[0] == 0) {
      Log.w(TAG, "Video fit program link failed: ${GLES20.glGetProgramInfoLog(linked)}")
      GLES20.glDeleteProgram(linked)
      return 0
    }
    return linked
  }

  private fun compileShader(type: Int, source: String): Int {
    val shader = GLES20.glCreateShader(type)
    GLES20.glShaderSource(shader, source)
    GLES20.glCompileShader(shader)
    val status = IntArray(1)
    GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
    if (status[0] == 0) {
      Log.w(TAG, "Video fit shader compile failed: ${GLES20.glGetShaderInfoLog(shader)}")
      GLES20.glDeleteShader(shader)
      return 0
    }
    return shader
  }

  /** Runs once on the render thread, including after a failed [initialize]. */
  private fun teardown() {
    if (released) {
      return
    }
    released = true
    surfaceTexture?.setOnFrameAvailableListener(null)
    decoderSurface?.release()
    surfaceTexture?.release()
    surfaceTexture = null
    decoderSurface = null
    if (display != EGL14.EGL_NO_DISPLAY) {
      if (windowSurface != EGL14.EGL_NO_SURFACE &&
        EGL14.eglMakeCurrent(display, windowSurface, windowSurface, context)
      ) {
        if (vboId != 0) GLES20.glDeleteBuffers(1, intArrayOf(vboId), 0)
        if (program != 0) GLES20.glDeleteProgram(program)
        if (textureId != 0) GLES20.glDeleteTextures(1, intArrayOf(textureId), 0)
      }
      EGL14.eglMakeCurrent(display, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
      if (windowSurface != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(display, windowSurface)
      if (context != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(display, context)
      // Android reference-counts eglInitialize, so this releases only this renderer's reference.
      if (displayInitialized) EGL14.eglTerminate(display)
      EGL14.eglReleaseThread()
    }
    windowSurface = EGL14.EGL_NO_SURFACE
    context = EGL14.EGL_NO_CONTEXT
    display = EGL14.EGL_NO_DISPLAY
    thread.quitSafely()
  }

  companion object {
    private const val TAG = "VideoFitRenderer"
    private const val TIMEOUT_MILLIS = 1_000L

    internal fun isFatalSwapError(eglError: Int): Boolean =
      eglError == EGL14.EGL_CONTEXT_LOST ||
        eglError == EGL14.EGL_BAD_SURFACE ||
        eglError == EGL14.EGL_BAD_NATIVE_WINDOW

    /**
     * Creates the renderer for [target], or returns null when OpenGL ES 2 is unavailable and the
     * renderer has released [target]. The caller then plays to [target] directly.
     *
     * Throws when initialization does not finish in time: EGL may still connect to [target], so
     * the caller must not attach a second producer to it.
     */
    @Throws(IOException::class)
    fun create(
      target: Surface,
      surfaceWidth: Int,
      surfaceHeight: Int,
      onUnhealthy: ((VideoFitRenderer) -> Unit)? = null,
    ): VideoFitRenderer? {
      val renderer = VideoFitRenderer(target, onUnhealthy)
      val ready = CountDownLatch(1)
      var initialized = false
      val posted = renderer.handler.post {
        try {
          initialized = try {
            renderer.initialize(surfaceWidth, surfaceHeight)
          } catch (error: Throwable) {
            Log.w(TAG, "Unable to initialize the video fit renderer", error)
            false
          }
          if (!initialized) {
            renderer.teardown()
          }
        } finally {
          ready.countDown()
        }
      }
      if (!posted) {
        renderer.releaseAsync()
        throw IOException("Unable to schedule video fit renderer initialization")
      }
      val completed = try {
        ready.await(TIMEOUT_MILLIS, TimeUnit.MILLISECONDS)
      } catch (error: InterruptedException) {
        Thread.currentThread().interrupt()
        renderer.releaseAsync()
        throw RendererInitTimeoutException("Interrupted while initializing the video fit renderer", error)
      }
      if (!completed) {
        // Avoid blocking another TIMEOUT_MILLIS on the caller thread; trigger async teardown.
        renderer.releaseAsync()
        throw RendererInitTimeoutException("The video fit renderer did not initialize within $TIMEOUT_MILLIS ms")
      }
      return renderer.takeIf { initialized }
    }

    private const val VERTEX_SHADER = """
attribute vec4 aPosition;
attribute vec4 aTexCoord;
uniform mat4 uTexMatrix;
varying vec2 vTexCoord;
void main() {
  gl_Position = aPosition;
  vTexCoord = (uTexMatrix * aTexCoord).xy;
}
"""

    private const val FRAGMENT_SHADER = """
#extension GL_OES_EGL_image_external : require
precision mediump float;
varying vec2 vTexCoord;
uniform samplerExternalOES uTexture;
void main() {
  gl_FragColor = texture2D(uTexture, vTexCoord);
}
"""

    private const val VERTEX_STRIDE_FLOATS = 4
    private val QUAD_INTERLEAVED: FloatBuffer = floatBuffer(
      -1f, -1f, 0f, 0f,
      1f, -1f, 1f, 0f,
      -1f, 1f, 0f, 1f,
      1f, 1f, 1f, 1f,
    )
    private val QUAD_POSITIONS: FloatBuffer = floatBuffer(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)
    private val QUAD_TEX_COORDS: FloatBuffer = floatBuffer(0f, 0f, 1f, 0f, 0f, 1f, 1f, 1f)

    private fun floatBuffer(vararg values: Float): FloatBuffer {
      return ByteBuffer.allocateDirect(values.size * Float.SIZE_BYTES)
        .order(ByteOrder.nativeOrder())
        .asFloatBuffer()
        .apply {
          put(values)
          position(0)
        }
    }
  }
}
