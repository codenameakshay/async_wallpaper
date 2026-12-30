package com.codenameakshay.async_wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.ImageDecoder
import android.graphics.Matrix
import android.graphics.Rect
import android.media.ExifInterface
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLSurface
import android.opengl.GLES20
import android.opengl.GLES30
import android.opengl.GLUtils
import android.os.Build
import android.view.Surface
import androidx.core.graphics.scale
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.CRC32
import kotlin.math.max
import kotlin.math.min

/**
 * Owns one EGL display/context and the resources for an [OpenGlWallpaperConfiguration].
 *
 * Every public method must be called from one render thread. The wallpaper engine serializes
 * calls through its HandlerThread so EGL, shader, and texture ownership never crosses threads.
 */
class GlRenderer(
  context: Context,
  private val configuration: OpenGlWallpaperConfiguration,
) {
  data class FrameState(
    var elapsedSeconds: Float,
    var width: Int,
    var height: Int,
    /** Normalized, top-left-origin touch coordinates. */
    var touchX: Float,
    /** Normalized, top-left-origin touch coordinates. */
    var touchY: Float,
    /** Wallpaper-engine horizontal offset, normally in the inclusive 0..1 range. */
    var offsetX: Float,
    /** Wallpaper-engine vertical offset, normally in the inclusive 0..1 range. */
    var offsetY: Float,
    /** Smoothed phone tilt in the inclusive -1..1 range, (0, 0) without a tilt sensor. */
    var tiltX: Float = 0f,
    /** Smoothed phone tilt in the inclusive -1..1 range, (0, 0) without a tilt sensor. */
    var tiltY: Float = 0f,
  )

  sealed class Result {
    object Success : Result()

    /** EGL signalled that all resources must be recreated from a fresh context. */
    object ContextLost : Result()

    /** The wallpaper surface went away; wait for a later surface-created callback. */
    object SurfaceLost : Result()

    data class Failure(
      val code: String,
      val message: String,
      /** The driver's info log, when a shader failed to compile or link. */
      val details: String? = null,
    ) : Result()
  }

  private val appContext = context.applicationContext

  private var ownerThread: Thread? = null
  private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
  private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
  private var eglConfig: EGLConfig? = null
  private var windowSurface: EGLSurface = EGL14.EGL_NO_SURFACE
  private var cleanupSurface: EGLSurface = EGL14.EGL_NO_SURFACE
  private var currentEglSurface: EGLSurface = EGL14.EGL_NO_SURFACE
  private var attachedSurface: Surface? = null
  private var program = 0
  private var vboId = 0
  private var fallbackQuad: FloatBuffer? = null
  private var positionAttribute = -1
  private var textureIds = IntArray(0)
  private var uTimeLoc = -1
  private var uResolutionLoc = -1
  private var uTouchLoc = -1
  private var uOffsetLoc = -1
  private var uTiltLoc = -1
  private val uTextureLocs = IntArray(ShaderProgramValidator.MAX_TEXTURE_COUNT) { -1 }
  private var maxTextureSize = 0
  private var viewportWidth = 1
  private var viewportHeight = 1
  private var lastViewportWidth = -1
  private var lastViewportHeight = -1
  private var lastResolutionWidth = -1
  private var lastResolutionHeight = -1
  private var lastTouchX = Float.NaN
  private var lastTouchY = Float.NaN
  private var lastOffsetX = Float.NaN
  private var lastOffsetY = Float.NaN
  private var lastTiltX = Float.NaN
  private var lastTiltY = Float.NaN
  /**
   * Performance trade-off: `glGetError()` forces a synchronous CPU/GPU pipeline flush on mobile
   * tile-based GPUs, so it is checked on the first draw after GL resource setup or viewport/surface
   * changes rather than on every steady-state frame (EGL swap/context-loss errors are still checked
   * every frame via `eglSwapBuffers`).
   */
  private var verifyDrawErrors = true
  private var lastShaderLog: String? = null

  /** True when the linked program reads `u_tilt`, so the tilt sensor is worth running. */
  val usesTilt: Boolean
    get() = uTiltLoc >= 0

  /** True when the linked program reads `u_time`, requiring continuous animation frames. */
  val usesTime: Boolean
    get() = uTimeLoc >= 0

  /** True when the linked program reads `u_touch`. */
  val usesTouch: Boolean
    get() = uTouchLoc >= 0

  /** True when the linked program reads `u_offset`. */
  val usesOffset: Boolean
    get() = uOffsetLoc >= 0

  /** Attaches the renderer to the current WallpaperService surface without drawing a frame. */
  fun attachSurface(surface: Surface, width: Int, height: Int): Result {
    assertRenderThread()
    if (!surface.isValid) {
      return Result.SurfaceLost
    }

    initializeEglIfNeeded()?.let { return it }
    if (windowSurface != EGL14.EGL_NO_SURFACE && attachedSurface !== surface) {
      destroyWindowSurface()
    }
    if (windowSurface == EGL14.EGL_NO_SURFACE) {
      val config = eglConfig
        ?: return Result.Failure(ERROR_EGL_INITIALIZATION_FAILED, "No EGL configuration is available.")
      windowSurface = EGL14.eglCreateWindowSurface(
        eglDisplay,
        config,
        surface,
        intArrayOf(EGL14.EGL_NONE),
        0,
      )
      if (windowSurface == EGL14.EGL_NO_SURFACE) {
        return eglFailure("create window surface")
      }
      attachedSurface = surface
    }
    if (!makeCurrent(windowSurface)) {
      return eglFailure("make window surface current")
    }

    updateViewport(width, height)
    return ensureGlResources()
  }

  /** Updates the draw viewport after [android.service.wallpaper.WallpaperService.Engine.onSurfaceChanged]. */
  fun updateViewport(width: Int, height: Int) {
    assertRenderThread()
    viewportWidth = max(1, width)
    viewportHeight = max(1, height)
    verifyDrawErrors = true
    if (windowSurface != EGL14.EGL_NO_SURFACE && makeCurrent(windowSurface)) {
      GLES20.glViewport(0, 0, viewportWidth, viewportHeight)
      lastViewportWidth = viewportWidth
      lastViewportHeight = viewportHeight
    } else {
      lastViewportWidth = -1
      lastViewportHeight = -1
    }
  }

  /** Draws exactly one frame. Callers are responsible for FPS scheduling. */
  fun render(frame: FrameState): Result {
    assertRenderThread()
    if (windowSurface == EGL14.EGL_NO_SURFACE || attachedSurface?.isValid != true) {
      return Result.SurfaceLost
    }
    if (!makeCurrent(windowSurface)) {
      return eglFailure("make window surface current for draw")
    }

    if (program == 0) {
      ensureGlResources().let { resources ->
        if (resources !is Result.Success) {
          return resources
        }
      }
    }

    val width = max(1, frame.width)
    val height = max(1, frame.height)
    viewportWidth = width
    viewportHeight = height
    val checkErrors = verifyDrawErrors
    if (checkErrors) {
      clearGlErrors()
    }
    if (width != lastViewportWidth || height != lastViewportHeight) {
      GLES20.glViewport(0, 0, width, height)
      lastViewportWidth = width
      lastViewportHeight = height
    }
    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
    if (vboId == 0) {
      val quad = fallbackQuad ?: allocateQuadBuffer().also { fallbackQuad = it }
      quad.position(0)
      GLES20.glVertexAttribPointer(
        positionAttribute,
        POSITION_COMPONENTS,
        GLES20.GL_FLOAT,
        false,
        0,
        quad,
      )
    }

    if (uTimeLoc >= 0) {
      GLES20.glUniform1f(uTimeLoc, frame.elapsedSeconds)
    }
    if (uResolutionLoc >= 0 && (width != lastResolutionWidth || height != lastResolutionHeight)) {
      GLES20.glUniform2f(uResolutionLoc, width.toFloat(), height.toFloat())
      lastResolutionWidth = width
      lastResolutionHeight = height
    }
    if (uTouchLoc >= 0 && (frame.touchX != lastTouchX || frame.touchY != lastTouchY)) {
      GLES20.glUniform2f(uTouchLoc, frame.touchX, frame.touchY)
      lastTouchX = frame.touchX
      lastTouchY = frame.touchY
    }
    if (uOffsetLoc >= 0 && (frame.offsetX != lastOffsetX || frame.offsetY != lastOffsetY)) {
      GLES20.glUniform2f(uOffsetLoc, frame.offsetX, frame.offsetY)
      lastOffsetX = frame.offsetX
      lastOffsetY = frame.offsetY
    }
    if (uTiltLoc >= 0 && (frame.tiltX != lastTiltX || frame.tiltY != lastTiltY)) {
      GLES20.glUniform2f(uTiltLoc, frame.tiltX, frame.tiltY)
      lastTiltX = frame.tiltX
      lastTiltY = frame.tiltY
    }
    GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, VERTEX_COUNT)

    if (checkErrors) {
      takeGlError()?.let { error ->
        return Result.Failure(ERROR_GL_DRAW_FAILED, "OpenGL draw failed with error 0x${error.toString(16)}.")
      }
      verifyDrawErrors = false
    }
    if (!EGL14.eglSwapBuffers(eglDisplay, windowSurface)) {
      return eglFailure("swap buffers")
    }
    return Result.Success
  }

  /** Releases only the EGL window surface; programs and textures remain associated with the context. */
  fun detachSurface() {
    assertRenderThread()
    destroyWindowSurface()
  }

  /**
   * Releases GL objects, EGL surfaces, the EGL context, and the display. This must run on the
   * render thread; context destruction is the fallback cleanup path if no surface can be current.
   */
  fun release() {
    assertRenderThread()
    if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
      resetState()
      return
    }

    if (makeCleanupSurfaceCurrent()) {
      releaseGlResources()
    }
    destroyWindowSurface()
    if (cleanupSurface != EGL14.EGL_NO_SURFACE) {
      EGL14.eglDestroySurface(eglDisplay, cleanupSurface)
      cleanupSurface = EGL14.EGL_NO_SURFACE
    }
    if (eglContext != EGL14.EGL_NO_CONTEXT) {
      EGL14.eglDestroyContext(eglDisplay, eglContext)
    }
    EGL14.eglTerminate(eglDisplay)
    EGL14.eglReleaseThread()
    resetState()
  }

  /**
   * Compiles and links the fragment shader with the built-in vertex shader in the 1x1 pbuffer
   * context, then releases everything. Textures are not read. On window-only EGL configs there
   * is no surface to check against, so this returns an [ERROR_PBUFFER_UNAVAILABLE] failure.
   */
  fun checkProgram(): Result {
    assertRenderThread()
    try {
      initializeEglIfNeeded()?.let { return it }
      if (cleanupSurface == EGL14.EGL_NO_SURFACE) {
        return Result.Failure(ERROR_PBUFFER_UNAVAILABLE, "EGL exposes no pbuffer surface for a shader check.")
      }
      if (!makeCurrent(cleanupSurface)) {
        return eglFailure("make pbuffer current")
      }
      return linkProgram(allowBinaryCache = false)
    } finally {
      release()
    }
  }

  private fun initializeEglIfNeeded(): Result? {
    if (eglDisplay != EGL14.EGL_NO_DISPLAY) {
      return null
    }

    eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
      resetState()
      return Result.Failure(ERROR_EGL_UNAVAILABLE, "Unable to obtain an EGL display.")
    }
    val versions = IntArray(2)
    if (!EGL14.eglInitialize(eglDisplay, versions, 0, versions, 1)) {
      val failure = eglFailure("initialize EGL")
      release()
      return failure
    }

    val config = chooseEglConfig(EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT)
      ?: chooseEglConfig(EGL14.EGL_WINDOW_BIT)
    if (config == null) {
      val failure = eglFailure("choose EGL config")
      release()
      return failure
    }
    eglConfig = config
    eglContext = EGL14.eglCreateContext(
      eglDisplay,
      config,
      EGL14.EGL_NO_CONTEXT,
      intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
      0,
    )
    if (eglContext == EGL14.EGL_NO_CONTEXT) {
      val failure = eglFailure("create GLES2 context")
      release()
      return failure
    }

    // A tiny pbuffer lets us explicitly delete GL objects after the wallpaper surface disappears.
    // Some valid window-only EGL implementations do not expose one; context destruction remains
    // the safe fallback on those devices.
    cleanupSurface = EGL14.eglCreatePbufferSurface(
      eglDisplay,
      config,
      intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
      0,
    )
    return null
  }

  /** Prefer configs usable for both surfaces, then accept window-only configs. */
  private fun chooseEglConfig(surfaceType: Int): EGLConfig? {
    val configurations = arrayOfNulls<EGLConfig>(1)
    val count = IntArray(1)
    val attributes = intArrayOf(
      EGL14.EGL_RENDERABLE_TYPE,
      EGL14.EGL_OPENGL_ES2_BIT,
      EGL14.EGL_SURFACE_TYPE,
      surfaceType,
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
    if (!EGL14.eglChooseConfig(eglDisplay, attributes, 0, configurations, 0, 1, count, 0) || count[0] <= 0) {
      return null
    }
    return configurations[0]
  }

  private fun ensureGlResources(): Result {
    if (program != 0) {
      return Result.Success
    }
    val validation = ShaderProgramValidator.validate(
      fragmentShader = configuration.fragmentShader,
      textures = configuration.textures.map { it.validationInput() },
      frameRate = configuration.frameRate.toLong(),
    )
    if (validation is ShaderProgramValidator.Result.Invalid) {
      return Result.Failure(validation.error.wireCode, validation.error.message)
    }

    linkProgram().let { linked ->
      if (linked !is Result.Success) {
        return linked
      }
    }
    positionAttribute = GLES20.glGetAttribLocation(program, POSITION_ATTRIBUTE)
    if (positionAttribute < 0) {
      releaseGlResources()
      return Result.Failure(ERROR_PROGRAM_LINK_FAILED, "Built-in position attribute was optimized away.")
    }
    uTimeLoc = GLES20.glGetUniformLocation(program, "u_time")
    uResolutionLoc = GLES20.glGetUniformLocation(program, "u_resolution")
    uTouchLoc = GLES20.glGetUniformLocation(program, "u_touch")
    uOffsetLoc = GLES20.glGetUniformLocation(program, "u_offset")
    uTiltLoc = GLES20.glGetUniformLocation(program, "u_tilt")
    for (index in 0 until ShaderProgramValidator.MAX_TEXTURE_COUNT) {
      uTextureLocs[index] = GLES20.glGetUniformLocation(program, TEXTURE_UNIFORM_NAMES[index])
    }
    maxTextureSize = queryMaxTextureSize()
    if (maxTextureSize <= 0) {
      releaseGlResources()
      return Result.Failure(ERROR_TEXTURE_LIMIT_UNAVAILABLE, "The GLES2 context reported no texture capacity.")
    }

    val textureResult = uploadTextures()
    if (textureResult !is Result.Success) {
      releaseGlResources()
      return textureResult
    }

    val quadBuffer = allocateQuadBuffer()
    val buffers = IntArray(1)
    GLES20.glGenBuffers(1, buffers, 0)
    vboId = buffers[0]
    if (vboId != 0) {
      GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vboId)
      GLES20.glBufferData(
        GLES20.GL_ARRAY_BUFFER,
        FULL_SCREEN_QUAD.size * Float.SIZE_BYTES,
        quadBuffer,
        GLES20.GL_STATIC_DRAW,
      )
      fallbackQuad = null
    } else {
      fallbackQuad = quadBuffer
    }

    // Bind invariant GLES2 pipeline state once for this context/program.
    GLES20.glClearColor(0f, 0f, 0f, 1f)
    GLES20.glUseProgram(program)
    GLES20.glEnableVertexAttribArray(positionAttribute)
    if (vboId != 0) {
      GLES20.glVertexAttribPointer(positionAttribute, POSITION_COMPONENTS, GLES20.GL_FLOAT, false, 0, 0)
    } else {
      quadBuffer.position(0)
      GLES20.glVertexAttribPointer(positionAttribute, POSITION_COMPONENTS, GLES20.GL_FLOAT, false, 0, quadBuffer)
    }
    for (index in textureIds.indices) {
      GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + index)
      GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, textureIds[index])
      val loc = uTextureLocs[index]
      if (loc >= 0) {
        GLES20.glUniform1i(loc, index)
      }
    }
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    resetCachedDrawState()
    return Result.Success
  }

  /** Compiles both shaders and links them into [program] on the current context. */
  private fun linkProgram(allowBinaryCache: Boolean = true): Result {
    val binaryCacheFile = if (allowBinaryCache) resolveProgramBinaryCacheFile() else null
    if (binaryCacheFile != null) {
      tryLoadProgramBinary(binaryCacheFile)?.let { loaded ->
        program = loaded
        return Result.Success
      }
    }

    val vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, SAFE_VERTEX_SHADER)
      ?: return shaderCompileFailure(
        ERROR_VERTEX_SHADER_COMPILATION_FAILED,
        "The built-in vertex shader could not compile.",
        lastShaderLog,
      )
    val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, configuration.fragmentShader)
      ?: run {
        GLES20.glDeleteShader(vertexShader)
        return shaderCompileFailure(
          ERROR_FRAGMENT_SHADER_COMPILATION_FAILED,
          "The fragment shader failed to compile.",
          lastShaderLog,
        )
      }
    val linkedProgram = GLES20.glCreateProgram()
    if (linkedProgram == 0) {
      GLES20.glDeleteShader(vertexShader)
      GLES20.glDeleteShader(fragmentShader)
      return Result.Failure(ERROR_GL_OBJECT_ALLOCATION_FAILED, "Unable to allocate an OpenGL program.")
    }
    GLES20.glAttachShader(linkedProgram, vertexShader)
    GLES20.glAttachShader(linkedProgram, fragmentShader)
    GLES20.glBindAttribLocation(linkedProgram, 0, POSITION_ATTRIBUTE)
    GLES20.glLinkProgram(linkedProgram)
    val linkStatus = IntArray(1)
    GLES20.glGetProgramiv(linkedProgram, GLES20.GL_LINK_STATUS, linkStatus, 0)
    GLES20.glDeleteShader(vertexShader)
    GLES20.glDeleteShader(fragmentShader)
    if (linkStatus[0] != GLES20.GL_TRUE) {
      val log = GLES20.glGetProgramInfoLog(linkedProgram).take(MAX_GL_LOG_CHARS)
      GLES20.glDeleteProgram(linkedProgram)
      return Result.Failure(
        ERROR_PROGRAM_LINK_FAILED,
        "The fragment shader could not link with the built-in vertex shader.",
        log,
      )
    }
    if (binaryCacheFile != null) {
      saveProgramBinaryBestEffort(linkedProgram, binaryCacheFile)
    }
    program = linkedProgram
    return Result.Success
  }

  private fun supportsProgramBinary(): Boolean {
    return runCatching {
      val extensions = GLES20.glGetString(GLES20.GL_EXTENSIONS).orEmpty()
      val version = GLES20.glGetString(GLES20.GL_VERSION).orEmpty()
      val hasExtension = extensions.contains("GL_OES_get_program_binary") || version.contains("OpenGL ES 3.")
      if (!hasExtension) return@runCatching false
      val count = IntArray(1)
      GLES20.glGetIntegerv(GLES30.GL_NUM_PROGRAM_BINARY_FORMATS, count, 0)
      count[0] > 0
    }.getOrDefault(false)
  }

  private fun resolveProgramBinaryCacheFile(): File? {
    if (!supportsProgramBinary()) return null
    return runCatching {
      val cacheDir = File(appContext.cacheDir, PROGRAM_BINARY_CACHE_DIR)
      val vendor = GLES20.glGetString(GLES20.GL_VENDOR).orEmpty()
      val renderer = GLES20.glGetString(GLES20.GL_RENDERER).orEmpty()
      val version = GLES20.glGetString(GLES20.GL_VERSION).orEmpty()
      val key = sha256Hex(
        "$SAFE_VERTEX_SHADER\n|\n${configuration.fragmentShader}|$vendor|$renderer|$version|${Build.FINGERPRINT}",
      )
      File(cacheDir, "$key.bin")
    }.getOrNull()
  }

  private fun tryLoadProgramBinary(cacheFile: File): Int? {
    if (!cacheFile.isFile) return null
    val size = cacheFile.length()
    if (size <= PROGRAM_BINARY_HEADER_BYTES || size > MAX_PROGRAM_BINARY_BYTES + PROGRAM_BINARY_HEADER_BYTES) {
      cacheFile.delete()
      return null
    }
    var loadedProgram = 0
    return try {
      val envelope = FileInputStream(cacheFile).use { input ->
        decodeProgramBinaryEnvelope(input.readBytes())
      }
      if (envelope == null) {
        cacheFile.delete()
        return null
      }
      loadedProgram = GLES20.glCreateProgram()
      if (loadedProgram == 0) return null
      clearGlErrors()
      val direct = ByteBuffer.allocateDirect(envelope.binary.size).apply {
        put(envelope.binary)
        position(0)
      }
      GLES30.glProgramBinary(loadedProgram, envelope.format, direct, envelope.binary.size)
      val linkStatus = IntArray(1)
      GLES20.glGetProgramiv(loadedProgram, GLES20.GL_LINK_STATUS, linkStatus, 0)
      val glError = GLES20.glGetError()
      if (linkStatus[0] == GLES20.GL_TRUE && glError == GLES20.GL_NO_ERROR) {
        loadedProgram
      } else {
        GLES20.glDeleteProgram(loadedProgram)
        cacheFile.delete()
        null
      }
    } catch (_: Throwable) {
      if (loadedProgram != 0) {
        runCatching { GLES20.glDeleteProgram(loadedProgram) }
      }
      runCatching { cacheFile.delete() }
      null
    }
  }

  private fun saveProgramBinaryBestEffort(linkedProgram: Int, cacheFile: File) {
    runCatching {
      clearGlErrors()
      val lengthOut = IntArray(1)
      GLES20.glGetProgramiv(linkedProgram, GLES30.GL_PROGRAM_BINARY_LENGTH, lengthOut, 0)
      val binLen = lengthOut[0]
      if (binLen <= 0 || binLen.toLong() > MAX_PROGRAM_BINARY_BYTES || GLES20.glGetError() != GLES20.GL_NO_ERROR) {
        return
      }
      val formatOut = IntArray(1)
      val actualLength = IntArray(1)
      val direct = ByteBuffer.allocateDirect(binLen)
      GLES30.glGetProgramBinary(linkedProgram, binLen, actualLength, 0, formatOut, 0, direct)
      val writtenLen = actualLength[0]
      if (writtenLen <= 0 || writtenLen > binLen || GLES20.glGetError() != GLES20.GL_NO_ERROR) {
        return
      }
      val bytes = ByteArray(writtenLen)
      direct.position(0)
      direct.get(bytes, 0, writtenLen)
      val parent = cacheFile.parentFile ?: return
      if (!parent.isDirectory && !parent.mkdirs() && !parent.isDirectory) return
      // Use `.part` suffix so trimProgramBinaryCache (filtering `.bin`) never deletes in-flight temps.
      val temp = File(parent, ".tmp-${UUID.randomUUID()}.part")
      try {
        val encoded = encodeProgramBinaryEnvelope(formatOut[0], bytes)
        FileOutputStream(temp).use { fos ->
          fos.write(encoded)
          fos.flush()
          fos.channel.force(false)
        }
        if (!temp.renameTo(cacheFile)) {
          temp.delete()
        } else {
          trimProgramBinaryCache(parent)
        }
      } catch (_: Throwable) {
        temp.delete()
      }
    }
  }

  private fun trimProgramBinaryCache(cacheDir: File) {
    val entries = cacheDir.listFiles() ?: return
    val nowMs = System.currentTimeMillis()
    val bins = ArrayList<File>(entries.size)
    for (file in entries) {
      if (!file.isFile) continue
      val name = file.name
      if (name.startsWith(".tmp-") || name.endsWith(".part")) {
        if (nowMs - file.lastModified() > ABANDONED_TEMP_BINARY_AGE_MS) {
          file.delete()
        }
      } else if (name.endsWith(".bin")) {
        bins.add(file)
      }
    }
    if (bins.size <= MAX_PROGRAM_BINARY_CACHE_ENTRIES) return
    bins.sortBy { it.lastModified() }
    val excess = bins.size - MAX_PROGRAM_BINARY_CACHE_ENTRIES
    for (i in 0 until excess) {
      bins[i].delete()
    }
  }

  /** Returns the shader, or null with [lastShaderLog] set to the log, or to null if none was allocated. */
  private fun compileShader(type: Int, source: String): Int? {
    lastShaderLog = null
    val shader = GLES20.glCreateShader(type)
    if (shader == 0) {
      return null
    }
    GLES20.glShaderSource(shader, source)
    GLES20.glCompileShader(shader)
    val status = IntArray(1)
    GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
    if (status[0] == GLES20.GL_TRUE) {
      return shader
    }
    // Query the log before deleting the shader because several drivers discard it on delete.
    lastShaderLog = GLES20.glGetShaderInfoLog(shader).take(MAX_GL_LOG_CHARS)
    GLES20.glDeleteShader(shader)
    return null
  }

  private fun uploadTextures(): Result {
    if (configuration.textures.isEmpty()) {
      return Result.Success
    }
    val ids = IntArray(configuration.textures.size)
    clearGlErrors()
    GLES20.glGenTextures(ids.size, ids, 0)
    if (ids.any { it == 0 }) {
      GLES20.glDeleteTextures(ids.size, ids, 0)
      return Result.Failure(ERROR_TEXTURE_ALLOCATION_FAILED, "Unable to allocate OpenGL texture handles.")
    }

    try {
      configuration.textures.forEachIndexed { index, source ->
        val bitmap = decodeTexture(source)
        try {
          GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + index)
          GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, ids[index])
          GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_MIN_FILTER,
            GLES20.GL_LINEAR,
          )
          GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_MAG_FILTER,
            GLES20.GL_LINEAR,
          )
          GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_WRAP_S,
            GLES20.GL_CLAMP_TO_EDGE,
          )
          GLES20.glTexParameteri(
            GLES20.GL_TEXTURE_2D,
            GLES20.GL_TEXTURE_WRAP_T,
            GLES20.GL_CLAMP_TO_EDGE,
          )
          uploadUpright(bitmap)
          takeGlError()?.let { error ->
            throw TextureLoadException(
              ERROR_TEXTURE_UPLOAD_FAILED,
              "Texture $index upload failed with OpenGL error 0x${error.toString(16)}.",
            )
          }
        } finally {
          if (!bitmap.isRecycled) {
            bitmap.recycle()
          }
        }
      }
    } catch (error: TextureLoadException) {
      GLES20.glDeleteTextures(ids.size, ids, 0)
      return Result.Failure(error.code, error.message)
    } catch (error: IOException) {
      GLES20.glDeleteTextures(ids.size, ids, 0)
      return Result.Failure(ERROR_TEXTURE_SOURCE_UNAVAILABLE, error.message ?: "Unable to open a wallpaper texture.")
    } catch (error: SecurityException) {
      GLES20.glDeleteTextures(ids.size, ids, 0)
      return Result.Failure(ERROR_TEXTURE_SOURCE_UNAVAILABLE, "Permission to read a wallpaper texture was denied.")
    } catch (error: OutOfMemoryError) {
      // Decoding and the upright copy each hold an image-sized buffer; fail this frame, not the process.
      GLES20.glDeleteTextures(ids.size, ids, 0)
      return Result.Failure(ERROR_TEXTURE_ALLOCATION_FAILED, "Not enough memory to load a wallpaper texture.")
    }
    textureIds = ids
    GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
    return Result.Success
  }

  /**
   * Uploads [bitmap] bottom row first. Texture coordinates start at the bottom-left, as `v_uv`
   * does, so `texture2D(u_texture0, v_uv)` shows the image upright.
   *
   * Large bitmaps are flipped and uploaded in bounded [UPLOAD_STRIP_ROWS]-row strips via
   * `GLUtils.texSubImage2D` so peak extra RAM stays ~1 MiB instead of duplicating the full
   * 16 MiB texture bitmap.
   */
  @Throws(TextureLoadException::class)
  private fun uploadUpright(bitmap: Bitmap) {
    val rgba = if (bitmap.config == Bitmap.Config.ARGB_8888) {
      bitmap
    } else {
      bitmap.copy(Bitmap.Config.ARGB_8888, false)
        ?: throw TextureLoadException(ERROR_TEXTURE_DECODE_FAILED, "Texture image could not be converted to RGBA.")
    }
    try {
      val width = rgba.width
      val height = rgba.height
      if (height > UPLOAD_STRIP_ROWS * 2) {
        if (tryUploadUprightStripped(rgba, width, height)) {
          return
        }
      }
      val flipped = try {
        val flipMatrix = Matrix().apply { setScale(1f, -1f) }
        Bitmap.createBitmap(rgba, 0, 0, width, height, flipMatrix, false)
      } catch (_: Exception) {
        null
      }
      if (flipped != null) {
        try {
          GLUtils.texImage2D(GLES20.GL_TEXTURE_2D, 0, flipped, 0)
          return
        } catch (_: Exception) {
          // Fall back to explicit row-flip upload if GLUtils rejects the bitmap format.
        } finally {
          if (flipped !== rgba) {
            flipped.recycle()
          }
        }
      }
      uploadUprightFallback(rgba)
    } finally {
      if (rgba !== bitmap) {
        rgba.recycle()
      }
    }
  }

  private fun tryUploadUprightStripped(rgba: Bitmap, width: Int, height: Int): Boolean {
    var stripBitmap: Bitmap? = null
    return try {
      clearGlErrors()
      GLES20.glTexImage2D(
        GLES20.GL_TEXTURE_2D,
        0,
        GLES20.GL_RGBA,
        width,
        height,
        0,
        GLES20.GL_RGBA,
        GLES20.GL_UNSIGNED_BYTE,
        null,
      )
      if (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
        return false
      }
      val stripHeight = min(UPLOAD_STRIP_ROWS, height)
      stripBitmap = Bitmap.createBitmap(width, stripHeight, Bitmap.Config.ARGB_8888)
      val canvas = Canvas(stripBitmap)
      val srcRect = Rect(0, 0, width, 0)
      val dstRect = Rect(0, 0, width, 0)
      var srcTop = 0
      while (srcTop < height) {
        val rows = min(stripHeight, height - srcTop)
        val targetBitmap = if (rows == stripHeight) {
          stripBitmap
        } else {
          Bitmap.createBitmap(width, rows, Bitmap.Config.ARGB_8888)
        }
        try {
          val drawCanvas = if (targetBitmap === stripBitmap) canvas else Canvas(targetBitmap)
          targetBitmap.eraseColor(0)
          srcRect.top = srcTop
          srcRect.bottom = srcTop + rows
          dstRect.top = 0
          dstRect.bottom = rows
          drawCanvas.save()
          drawCanvas.scale(1f, -1f, 0f, rows / 2f)
          drawCanvas.drawBitmap(rgba, srcRect, dstRect, null)
          drawCanvas.restore()
          val destY = height - srcTop - rows
          GLUtils.texSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, destY, targetBitmap)
        } finally {
          if (targetBitmap !== stripBitmap) {
            targetBitmap.recycle()
          }
        }
        srcTop += rows
      }
      true
    } catch (_: Exception) {
      false
    } finally {
      stripBitmap?.recycle()
    }
  }

  private fun uploadUprightFallback(rgba: Bitmap) {
    val pixels = ByteArray(rgba.rowBytes * rgba.height)
    rgba.copyPixelsToBuffer(ByteBuffer.wrap(pixels))
    flipRowsInPlace(pixels, rgba.rowBytes)
    GLES20.glTexImage2D(
      GLES20.GL_TEXTURE_2D,
      0,
      GLES20.GL_RGBA,
      rgba.width,
      rgba.height,
      0,
      GLES20.GL_RGBA,
      GLES20.GL_UNSIGNED_BYTE,
      ByteBuffer.wrap(pixels),
    )
  }

  @Throws(IOException::class, TextureLoadException::class)
  private fun decodeTexture(source: GlTextureSource): Bitmap {
    if (source is GlTextureSource.FilePath) {
      return decodeTextureFile(source.path)
    }
    val bytes = readTextureBytes(source)
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      val decoded = runCatching {
        val maximumDimension = min(ShaderProgramValidator.MAX_TEXTURE_DIMENSION, maxTextureSize)
        val imageSource = ImageDecoder.createSource(ByteBuffer.wrap(bytes))
        ImageDecoder.decodeBitmap(imageSource) { decoder, info, _ ->
          decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
          decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
          val srcW = info.size.width
          val srcH = info.size.height
          if (srcW > 0 && srcH > 0) {
            val scale = BitmapTransformMath.scaleToFit(
              srcW,
              srcH,
              maximumDimension,
              ShaderProgramValidator.MAX_TEXTURE_PIXELS,
            )
            if (scale < 1.0) {
              decoder.setTargetSize(max(1, (srcW * scale).toInt()), max(1, (srcH * scale).toInt()))
            }
          }
        }
      }.getOrNull()
      if (decoded != null && decoded.width > 0 && decoded.height > 0) {
        return scaleToTextureLimit(decoded)
      }
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
      throw TextureLoadException(ERROR_TEXTURE_DECODE_FAILED, "Texture source is not a decodable image.")
    }
    val sampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight)
    val decoded = BitmapFactory.decodeByteArray(
      bytes,
      0,
      bytes.size,
      BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.ARGB_8888
      },
    ) ?: throw TextureLoadException(ERROR_TEXTURE_DECODE_FAILED, "Texture image could not be decoded.")
    if (decoded.width <= 0 || decoded.height <= 0) {
      decoded.recycle()
      throw TextureLoadException(ERROR_TEXTURE_DECODE_FAILED, "Texture image has invalid dimensions.")
    }
    val oriented = applyExifOrientation(decoded, readExifOrientation(bytes))
    return scaleToTextureLimit(oriented)
  }

  @Throws(TextureLoadException::class)
  private fun decodeTextureFile(path: String): Bitmap {
    val file = File(path)
    if (!file.isFile || !file.canRead()) {
      throw TextureLoadException(ERROR_TEXTURE_SOURCE_UNAVAILABLE, "Texture file is unavailable.")
    }
    val length = file.length()
    if (length > ShaderProgramValidator.MAX_TEXTURE_SOURCE_BYTES) {
      throw TextureLoadException(
        ShaderProgramValidator.ErrorCode.TEXTURE_SOURCE_TOO_LARGE.wireCode,
        "Texture file exceeds the configured byte limit.",
      )
    }
    if (length <= 0L) {
      throw TextureLoadException(ERROR_TEXTURE_DECODE_FAILED, "Texture source is not a decodable image.")
    }
    // Single-pass decode + exact resize + sRGB normalization via ImageDecoder on API 28+.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
      val decoded = runCatching {
        val maximumDimension = min(ShaderProgramValidator.MAX_TEXTURE_DIMENSION, maxTextureSize)
        val source = ImageDecoder.createSource(file)
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
          decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
          decoder.setTargetColorSpace(ColorSpace.get(ColorSpace.Named.SRGB))
          val srcW = info.size.width
          val srcH = info.size.height
          if (srcW > 0 && srcH > 0) {
            val scale = BitmapTransformMath.scaleToFit(
              srcW,
              srcH,
              maximumDimension,
              ShaderProgramValidator.MAX_TEXTURE_PIXELS,
            )
            if (scale < 1.0) {
              decoder.setTargetSize(max(1, (srcW * scale).toInt()), max(1, (srcH * scale).toInt()))
            }
          }
        }
      }.getOrNull()
      if (decoded != null && decoded.width > 0 && decoded.height > 0) {
        return scaleToTextureLimit(decoded)
      }
    }
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
      throw TextureLoadException(ERROR_TEXTURE_DECODE_FAILED, "Texture source is not a decodable image.")
    }
    val sampleSize = calculateSampleSize(bounds.outWidth, bounds.outHeight)
    val decoded = BitmapFactory.decodeFile(
      path,
      BitmapFactory.Options().apply {
        inSampleSize = sampleSize
        inPreferredConfig = Bitmap.Config.ARGB_8888
      },
    ) ?: throw TextureLoadException(ERROR_TEXTURE_DECODE_FAILED, "Texture image could not be decoded.")
    if (decoded.width <= 0 || decoded.height <= 0) {
      decoded.recycle()
      throw TextureLoadException(ERROR_TEXTURE_DECODE_FAILED, "Texture image has invalid dimensions.")
    }
    val oriented = applyExifOrientation(decoded, readExifOrientation(path))
    return scaleToTextureLimit(oriented)
  }

  private fun readExifOrientation(path: String): Int = runCatching {
    ExifInterface(path).getAttributeInt(
      ExifInterface.TAG_ORIENTATION,
      ExifInterface.ORIENTATION_NORMAL,
    )
  }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

  private fun readExifOrientation(bytes: ByteArray): Int = runCatching {
    ByteArrayInputStream(bytes).use { stream ->
      ExifInterface(stream).getAttributeInt(
        ExifInterface.TAG_ORIENTATION,
        ExifInterface.ORIENTATION_NORMAL,
      )
    }
  }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

  /** Matches API 28+ ImageDecoder EXIF orientation handling on API 24–27 BitmapFactory paths. */
  private fun applyExifOrientation(bitmap: Bitmap, orientation: Int): Bitmap {
    val matrix = Matrix()
    when (orientation) {
      ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.setScale(-1f, 1f)
      ExifInterface.ORIENTATION_ROTATE_180 -> matrix.setRotate(180f)
      ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.setScale(1f, -1f)
      ExifInterface.ORIENTATION_TRANSPOSE -> {
        matrix.setRotate(90f)
        matrix.postScale(-1f, 1f)
      }
      ExifInterface.ORIENTATION_ROTATE_90 -> matrix.setRotate(90f)
      ExifInterface.ORIENTATION_TRANSVERSE -> {
        matrix.setRotate(-90f)
        matrix.postScale(-1f, 1f)
      }
      ExifInterface.ORIENTATION_ROTATE_270 -> matrix.setRotate(270f)
      else -> return bitmap
    }
    val rotated = Bitmap.createBitmap(bitmap, 0, 0, bitmap.width, bitmap.height, matrix, true)
    if (rotated !== bitmap) {
      bitmap.recycle()
    }
    return rotated
  }

  @Throws(IOException::class, TextureLoadException::class)
  private fun readTextureBytes(source: GlTextureSource): ByteArray {
    return try {
      source.readBoundedBytes(appContext)
    } catch (error: TextureSourceTooLargeException) {
      throw TextureLoadException(
        ShaderProgramValidator.ErrorCode.TEXTURE_SOURCE_TOO_LARGE.wireCode,
        error.message ?: "Texture source exceeds the configured byte limit.",
      )
    } catch (error: IOException) {
      throw TextureLoadException(ERROR_TEXTURE_SOURCE_UNAVAILABLE, error.message ?: "Unable to open a wallpaper texture.")
    }
  }

  private fun calculateSampleSize(width: Int, height: Int): Int {
    val maximumDimension = min(ShaderProgramValidator.MAX_TEXTURE_DIMENSION, maxTextureSize)
    var sampleSize = 1
    while (true) {
      val sampledWidth = ceilDiv(width.toLong(), sampleSize.toLong())
      val sampledHeight = ceilDiv(height.toLong(), sampleSize.toLong())
      val sampledPixels = sampledWidth * sampledHeight
      if (sampledWidth <= maximumDimension &&
        sampledHeight <= maximumDimension &&
        sampledPixels <= ShaderProgramValidator.MAX_TEXTURE_PIXELS
      ) {
        return sampleSize
      }
      if (sampleSize >= MAX_SAMPLE_SIZE) {
        return sampleSize
      }
      sampleSize *= 2
    }
  }

  private fun scaleToTextureLimit(bitmap: Bitmap): Bitmap {
    val maximumDimension = min(ShaderProgramValidator.MAX_TEXTURE_DIMENSION, maxTextureSize)
    val scale = BitmapTransformMath.scaleToFit(
      bitmap.width,
      bitmap.height,
      maximumDimension,
      ShaderProgramValidator.MAX_TEXTURE_PIXELS,
    )
    if (scale >= 1.0) {
      return bitmap
    }
    val scaledWidth = max(1, (bitmap.width * scale).toInt())
    val scaledHeight = max(1, (bitmap.height * scale).toInt())
    val scaled = bitmap.scale(scaledWidth, scaledHeight)
    if (scaled !== bitmap) {
      bitmap.recycle()
    }
    return scaled
  }

  private fun queryMaxTextureSize(): Int {
    val value = IntArray(1)
    GLES20.glGetIntegerv(GLES20.GL_MAX_TEXTURE_SIZE, value, 0)
    return value[0]
  }

  private fun makeCurrent(surface: EGLSurface): Boolean {
    if (currentEglSurface == surface && surface != EGL14.EGL_NO_SURFACE) {
      return true
    }
    val ok = EGL14.eglMakeCurrent(eglDisplay, surface, surface, eglContext)
    currentEglSurface = if (ok) surface else EGL14.EGL_NO_SURFACE
    return ok
  }

  private fun makeCleanupSurfaceCurrent(): Boolean {
    val surface = when {
      cleanupSurface != EGL14.EGL_NO_SURFACE -> cleanupSurface
      windowSurface != EGL14.EGL_NO_SURFACE -> windowSurface
      else -> return false
    }
    return makeCurrent(surface)
  }

  private fun destroyWindowSurface() {
    if (eglDisplay == EGL14.EGL_NO_DISPLAY || windowSurface == EGL14.EGL_NO_SURFACE) {
      attachedSurface = null
      return
    }
    if (cleanupSurface != EGL14.EGL_NO_SURFACE) {
      makeCurrent(cleanupSurface)
    } else {
      EGL14.eglMakeCurrent(
        eglDisplay,
        EGL14.EGL_NO_SURFACE,
        EGL14.EGL_NO_SURFACE,
        EGL14.EGL_NO_CONTEXT,
      )
      currentEglSurface = EGL14.EGL_NO_SURFACE
    }
    EGL14.eglDestroySurface(eglDisplay, windowSurface)
    windowSurface = EGL14.EGL_NO_SURFACE
    attachedSurface = null
  }

  private fun releaseGlResources() {
    if (vboId != 0) {
      GLES20.glDeleteBuffers(1, intArrayOf(vboId), 0)
      vboId = 0
    }
    fallbackQuad = null
    if (textureIds.isNotEmpty()) {
      GLES20.glDeleteTextures(textureIds.size, textureIds, 0)
      textureIds = IntArray(0)
    }
    if (program != 0) {
      GLES20.glDeleteProgram(program)
      program = 0
    }
    positionAttribute = -1
    clearUniformLocations()
    resetCachedDrawState()
    maxTextureSize = 0
  }

  private fun clearUniformLocations() {
    uTimeLoc = -1
    uResolutionLoc = -1
    uTouchLoc = -1
    uOffsetLoc = -1
    uTiltLoc = -1
    uTextureLocs.fill(-1)
  }

  private fun resetCachedDrawState() {
    lastViewportWidth = -1
    lastViewportHeight = -1
    lastResolutionWidth = -1
    lastResolutionHeight = -1
    lastTouchX = Float.NaN
    lastTouchY = Float.NaN
    lastOffsetX = Float.NaN
    lastOffsetY = Float.NaN
    lastTiltX = Float.NaN
    lastTiltY = Float.NaN
    verifyDrawErrors = true
  }

  private fun eglFailure(operation: String): Result {
    return when (val error = EGL14.eglGetError()) {
      EGL14.EGL_CONTEXT_LOST -> {
        currentEglSurface = EGL14.EGL_NO_SURFACE
        Result.ContextLost
      }
      EGL14.EGL_BAD_SURFACE,
      EGL14.EGL_BAD_NATIVE_WINDOW,
      -> Result.SurfaceLost
      else -> Result.Failure(
        ERROR_EGL_OPERATION_FAILED,
        "$operation failed with EGL error 0x${error.toString(16)}.",
      )
    }
  }

  private fun clearGlErrors() {
    while (GLES20.glGetError() != GLES20.GL_NO_ERROR) {
      // Drain a stale driver error before attributing a later operation to this frame.
    }
  }

  private fun takeGlError(): Int? {
    val error = GLES20.glGetError()
    return error.takeUnless { it == GLES20.GL_NO_ERROR }
  }

  private fun assertRenderThread() {
    val currentThread = Thread.currentThread()
    val recordedOwner = ownerThread
    if (recordedOwner == null) {
      ownerThread = currentThread
    } else {
      check(recordedOwner === currentThread) { "GlRenderer must only be used from its render thread." }
    }
  }

  private fun resetState() {
    eglDisplay = EGL14.EGL_NO_DISPLAY
    eglContext = EGL14.EGL_NO_CONTEXT
    eglConfig = null
    windowSurface = EGL14.EGL_NO_SURFACE
    cleanupSurface = EGL14.EGL_NO_SURFACE
    currentEglSurface = EGL14.EGL_NO_SURFACE
    attachedSurface = null
    program = 0
    vboId = 0
    fallbackQuad = null
    positionAttribute = -1
    textureIds = IntArray(0)
    clearUniformLocations()
    resetCachedDrawState()
    maxTextureSize = 0
    lastShaderLog = null
  }

  private class TextureLoadException(
    val code: String,
    override val message: String,
  ) : IOException(message)

  internal companion object {
    internal const val POSITION_ATTRIBUTE = "a_position"
    internal data class ProgramBinaryEnvelope(val format: Int, val binary: ByteArray)

    private const val POSITION_COMPONENTS = 2
    private const val VERTEX_COUNT = 4
    private const val MAX_SAMPLE_SIZE = 1 shl 30
    private const val UPLOAD_STRIP_ROWS = 64
    private const val PROGRAM_BINARY_CACHE_DIR = "aw_gl_program_cache"
    private const val PROGRAM_BINARY_MAGIC = 0x41574732 // "AWG2" (with CRC32)
    private const val PROGRAM_BINARY_HEADER_BYTES = 16L
    private const val MAX_PROGRAM_BINARY_BYTES = 2L * 1024L * 1024L
    private const val MAX_PROGRAM_BINARY_CACHE_ENTRIES = 32
    private const val ABANDONED_TEMP_BINARY_AGE_MS = 10L * 60_000L
    internal const val MAX_GL_LOG_CHARS = 1024

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
    // API 24-compatible ThreadLocal (ThreadLocal.withInitial requires API 26).
    private val threadLocalSha256 = object : ThreadLocal<MessageDigest>() {
      override fun initialValue(): MessageDigest = MessageDigest.getInstance("SHA-256")
    }

    internal fun encodeProgramBinaryEnvelope(format: Int, binary: ByteArray): ByteArray {
      val crc = CRC32().apply { update(binary) }.value.toInt()
      val out = ByteArrayOutputStream(binary.size + 16)
      DataOutputStream(out).use { data ->
        data.writeInt(PROGRAM_BINARY_MAGIC)
        data.writeInt(format)
        data.writeInt(binary.size)
        data.writeInt(crc)
        data.write(binary)
      }
      return out.toByteArray()
    }

    internal fun decodeProgramBinaryEnvelope(raw: ByteArray): ProgramBinaryEnvelope? {
      if (raw.size <= PROGRAM_BINARY_HEADER_BYTES) return null
      return runCatching {
        DataInputStream(ByteArrayInputStream(raw)).use { input ->
          if (input.readInt() != PROGRAM_BINARY_MAGIC) return@runCatching null
          val format = input.readInt()
          val len = input.readInt()
          val expectedCrc = input.readInt()
          if (len <= 0 || len.toLong() > MAX_PROGRAM_BINARY_BYTES || len != raw.size - PROGRAM_BINARY_HEADER_BYTES.toInt()) {
            return@runCatching null
          }
          val binary = ByteArray(len)
          input.readFully(binary)
          val actualCrc = CRC32().apply { update(binary) }.value.toInt()
          if (actualCrc != expectedCrc) return@runCatching null
          ProgramBinaryEnvelope(format, binary)
        }
      }.getOrNull()
    }

    private fun sha256Hex(value: String): String {
      val md = threadLocalSha256.get()!!
      md.reset()
      val digest = md.digest(value.toByteArray(Charsets.UTF_8))
      val chars = CharArray(digest.size * 2)
      for (i in digest.indices) {
        val v = digest[i].toInt() and 0xFF
        chars[i * 2] = HEX_CHARS[v ushr 4]
        chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
      }
      return String(chars)
    }

    internal const val ERROR_EGL_UNAVAILABLE = "egl-unavailable"
    private const val ERROR_EGL_INITIALIZATION_FAILED = "egl-initialization-failed"
    internal const val ERROR_EGL_OPERATION_FAILED = "egl-operation-failed"
    internal const val ERROR_VERTEX_SHADER_COMPILATION_FAILED = "vertex-shader-compilation-failed"
    internal val ERROR_FRAGMENT_SHADER_COMPILATION_FAILED = ShaderProgramValidator.ErrorCode.SHADER_COMPILATION_FAILED.wireCode
    internal val ERROR_PROGRAM_LINK_FAILED = ShaderProgramValidator.ErrorCode.SHADER_LINK_FAILED.wireCode
    internal const val ERROR_PBUFFER_UNAVAILABLE = "egl-pbuffer-unavailable"
    private const val ERROR_TEXTURE_LIMIT_UNAVAILABLE = "texture-limit-unavailable"
    private const val ERROR_TEXTURE_ALLOCATION_FAILED = "texture-allocation-failed"
    private const val ERROR_TEXTURE_SOURCE_UNAVAILABLE = "texture-source-unavailable"
    private const val ERROR_TEXTURE_DECODE_FAILED = "texture-decode-failed"
    private const val ERROR_TEXTURE_UPLOAD_FAILED = "texture-upload-failed"
    private const val ERROR_GL_DRAW_FAILED = "gl-draw-failed"

    private val FULL_SCREEN_QUAD = floatArrayOf(
      -1f,
      -1f,
      1f,
      -1f,
      -1f,
      1f,
      1f,
      1f,
    )

    private val TEXTURE_UNIFORM_NAMES = arrayOf(
      "u_texture0",
      "u_texture1",
      "u_texture2",
      "u_texture3",
    )

    internal const val SAFE_VERTEX_SHADER = """
      attribute vec2 a_position;
      varying vec2 v_uv;

      void main() {
        v_uv = a_position * 0.5 + 0.5;
        gl_Position = vec4(a_position, 0.0, 1.0);
      }
    """

    private fun allocateQuadBuffer(): FloatBuffer = ByteBuffer
      .allocateDirect(FULL_SCREEN_QUAD.size * Float.SIZE_BYTES)
      .order(ByteOrder.nativeOrder())
      .asFloatBuffer()
      .apply {
        put(FULL_SCREEN_QUAD)
        position(0)
      }

    private fun ceilDiv(numerator: Long, denominator: Long): Long {
      return ((numerator - 1L) / denominator) + 1L
    }
  }
}

/**
 * Reusable 1x1 EGL pbuffer + pre-compiled built-in vertex shader session for driver shader
 * verification. Must be owned and used exclusively by one worker thread.
 */
internal class ShaderCheckSession {
  private var eglDisplay: EGLDisplay = EGL14.EGL_NO_DISPLAY
  private var eglContext: EGLContext = EGL14.EGL_NO_CONTEXT
  private var pbufferSurface: EGLSurface = EGL14.EGL_NO_SURFACE
  private var vertexShader = 0
  private var lastShaderLog: String? = null
  @Volatile
  var driverSignature: String? = null
    private set

  fun check(fragmentShaderSource: String): GlRenderer.Result {
    ensureReady()?.let { failure ->
      release()
      return failure
    }
    val fragmentShader = compileShader(GLES20.GL_FRAGMENT_SHADER, fragmentShaderSource)
      ?: return shaderCompileFailure(
        GlRenderer.ERROR_FRAGMENT_SHADER_COMPILATION_FAILED,
        "The fragment shader failed to compile.",
        lastShaderLog,
      )
    val linkedProgram = GLES20.glCreateProgram()
    if (linkedProgram == 0) {
      GLES20.glDeleteShader(fragmentShader)
      return GlRenderer.Result.Failure(ERROR_GL_OBJECT_ALLOCATION_FAILED, "Unable to allocate an OpenGL program.")
    }
    GLES20.glAttachShader(linkedProgram, vertexShader)
    GLES20.glAttachShader(linkedProgram, fragmentShader)
    GLES20.glBindAttribLocation(linkedProgram, 0, GlRenderer.POSITION_ATTRIBUTE)
    GLES20.glLinkProgram(linkedProgram)
    val linkStatus = IntArray(1)
    GLES20.glGetProgramiv(linkedProgram, GLES20.GL_LINK_STATUS, linkStatus, 0)
    val log = if (linkStatus[0] != GLES20.GL_TRUE) {
      GLES20.glGetProgramInfoLog(linkedProgram).take(GlRenderer.MAX_GL_LOG_CHARS)
    } else {
      null
    }
    GLES20.glDetachShader(linkedProgram, vertexShader)
    GLES20.glDetachShader(linkedProgram, fragmentShader)
    GLES20.glDeleteShader(fragmentShader)
    GLES20.glDeleteProgram(linkedProgram)
    if (linkStatus[0] != GLES20.GL_TRUE) {
      return GlRenderer.Result.Failure(
        GlRenderer.ERROR_PROGRAM_LINK_FAILED,
        "The fragment shader could not link with the built-in vertex shader.",
        log,
      )
    }
    return GlRenderer.Result.Success
  }

  fun release() {
    if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
      reset()
      return
    }
    if (pbufferSurface != EGL14.EGL_NO_SURFACE &&
      eglContext != EGL14.EGL_NO_CONTEXT &&
      EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)
    ) {
      if (vertexShader != 0) {
        GLES20.glDeleteShader(vertexShader)
      }
    }
    EGL14.eglMakeCurrent(eglDisplay, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
    if (pbufferSurface != EGL14.EGL_NO_SURFACE) {
      EGL14.eglDestroySurface(eglDisplay, pbufferSurface)
    }
    if (eglContext != EGL14.EGL_NO_CONTEXT) {
      EGL14.eglDestroyContext(eglDisplay, eglContext)
    }
    EGL14.eglTerminate(eglDisplay)
    EGL14.eglReleaseThread()
    reset()
  }

  private fun ensureReady(): GlRenderer.Result? {
    if (eglDisplay != EGL14.EGL_NO_DISPLAY &&
      eglContext != EGL14.EGL_NO_CONTEXT &&
      pbufferSurface != EGL14.EGL_NO_SURFACE &&
      vertexShader != 0
    ) {
      if (EGL14.eglGetCurrentContext() == eglContext && EGL14.eglGetCurrentSurface(EGL14.EGL_DRAW) == pbufferSurface) {
        return null
      }
      if (EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
        return null
      }
      release()
    }

    eglDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
    if (eglDisplay == EGL14.EGL_NO_DISPLAY) {
      return GlRenderer.Result.Failure(GlRenderer.ERROR_EGL_UNAVAILABLE, "Unable to obtain an EGL display.")
    }
    val versions = IntArray(2)
    if (!EGL14.eglInitialize(eglDisplay, versions, 0, versions, 1)) {
      return eglFailure("initialize EGL")
    }
    val config = chooseEglConfig(EGL14.EGL_WINDOW_BIT or EGL14.EGL_PBUFFER_BIT)
      ?: chooseEglConfig(EGL14.EGL_PBUFFER_BIT)
      ?: return GlRenderer.Result.Failure(
        GlRenderer.ERROR_PBUFFER_UNAVAILABLE,
        "EGL exposes no pbuffer surface for a shader check.",
      )
    eglContext = EGL14.eglCreateContext(
      eglDisplay,
      config,
      EGL14.EGL_NO_CONTEXT,
      intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE),
      0,
    )
    if (eglContext == EGL14.EGL_NO_CONTEXT) {
      return eglFailure("create GLES2 context")
    }
    pbufferSurface = EGL14.eglCreatePbufferSurface(
      eglDisplay,
      config,
      intArrayOf(EGL14.EGL_WIDTH, 1, EGL14.EGL_HEIGHT, 1, EGL14.EGL_NONE),
      0,
    )
    if (pbufferSurface == EGL14.EGL_NO_SURFACE) {
      return GlRenderer.Result.Failure(
        GlRenderer.ERROR_PBUFFER_UNAVAILABLE,
        "EGL exposes no pbuffer surface for a shader check.",
      )
    }
    if (!EGL14.eglMakeCurrent(eglDisplay, pbufferSurface, pbufferSurface, eglContext)) {
      return eglFailure("make pbuffer current")
    }
    vertexShader = compileShader(GLES20.GL_VERTEX_SHADER, GlRenderer.SAFE_VERTEX_SHADER)
      ?: return shaderCompileFailure(
        GlRenderer.ERROR_VERTEX_SHADER_COMPILATION_FAILED,
        "The built-in vertex shader could not compile.",
        lastShaderLog,
      )
    val vendor = GLES20.glGetString(GLES20.GL_VENDOR).orEmpty()
    val renderer = GLES20.glGetString(GLES20.GL_RENDERER).orEmpty()
    val version = GLES20.glGetString(GLES20.GL_VERSION).orEmpty()
    driverSignature = "$vendor|$renderer|$version"
    return null
  }

  private fun chooseEglConfig(surfaceType: Int): EGLConfig? {
    val configurations = arrayOfNulls<EGLConfig>(1)
    val count = IntArray(1)
    val attributes = intArrayOf(
      EGL14.EGL_RENDERABLE_TYPE,
      EGL14.EGL_OPENGL_ES2_BIT,
      EGL14.EGL_SURFACE_TYPE,
      surfaceType,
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
    if (!EGL14.eglChooseConfig(eglDisplay, attributes, 0, configurations, 0, 1, count, 0) || count[0] <= 0) {
      return null
    }
    return configurations[0]
  }

  private fun compileShader(type: Int, source: String): Int? {
    lastShaderLog = null
    val shader = GLES20.glCreateShader(type)
    if (shader == 0) {
      return null
    }
    GLES20.glShaderSource(shader, source)
    GLES20.glCompileShader(shader)
    val status = IntArray(1)
    GLES20.glGetShaderiv(shader, GLES20.GL_COMPILE_STATUS, status, 0)
    if (status[0] == GLES20.GL_TRUE) {
      return shader
    }
    lastShaderLog = GLES20.glGetShaderInfoLog(shader).take(GlRenderer.MAX_GL_LOG_CHARS)
    GLES20.glDeleteShader(shader)
    return null
  }

  private fun eglFailure(operation: String): GlRenderer.Result {
    return when (val error = EGL14.eglGetError()) {
      EGL14.EGL_CONTEXT_LOST -> GlRenderer.Result.ContextLost
      else -> GlRenderer.Result.Failure(
        GlRenderer.ERROR_EGL_OPERATION_FAILED,
        "$operation failed with EGL error 0x${error.toString(16)}.",
      )
    }
  }

  private fun reset() {
    eglDisplay = EGL14.EGL_NO_DISPLAY
    eglContext = EGL14.EGL_NO_CONTEXT
    pbufferSurface = EGL14.EGL_NO_SURFACE
    vertexShader = 0
    lastShaderLog = null
  }
}

/**
 * A failed compile always has a driver log, possibly empty. Without one, GL could not allocate the
 * shader at all, which says nothing about the source, so staging must not reject it.
 */
internal fun shaderCompileFailure(code: String, message: String, log: String?): GlRenderer.Result.Failure {
  return if (log == null) {
    GlRenderer.Result.Failure(ERROR_GL_OBJECT_ALLOCATION_FAILED, "Unable to allocate an OpenGL shader.")
  } else {
    GlRenderer.Result.Failure(code, message, log)
  }
}

private const val ERROR_GL_OBJECT_ALLOCATION_FAILED = "gl-object-allocation-failed"

/** Reverses the row order of packed pixels in place, so the last row is uploaded first. */
internal fun flipRowsInPlace(pixels: ByteArray, rowBytes: Int) {
  val rows = pixels.size / rowBytes
  val swap = ByteArray(rowBytes)
  for (top in 0 until rows / 2) {
    val topStart = top * rowBytes
    val bottomStart = (rows - 1 - top) * rowBytes
    System.arraycopy(pixels, topStart, swap, 0, rowBytes)
    System.arraycopy(pixels, bottomStart, pixels, topStart, rowBytes)
    System.arraycopy(swap, 0, pixels, bottomStart, rowBytes)
  }
}
