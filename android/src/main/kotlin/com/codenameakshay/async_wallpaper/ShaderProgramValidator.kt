package com.codenameakshay.async_wallpaper

import java.security.MessageDigest

/**
 * Bounded, deterministic validation for the small GLSL ES 1.00 contract used by the live
 * wallpaper renderer.
 *
 * This intentionally is not a GLSL compiler. It catches request-shape problems and constructs
 * that the ES2 renderer cannot safely provide, while the driver remains the authority for shader
 * compilation and linking on a real device. Staging also compiles and links the shader on the
 * driver when EGL offers a pbuffer; see [OpenGlLiveWallpaper.stageConfiguration].
 */
object ShaderProgramValidator {
  const val MAX_FRAGMENT_SHADER_BYTES = 64 * 1024
  const val MAX_TEXTURE_COUNT = 4
  const val MAX_TEXTURE_SOURCE_BYTES = 8L * 1024L * 1024L
  const val MAX_TEXTURE_DIMENSION = 4096
  const val MAX_TEXTURE_PIXELS = 4L * 1024L * 1024L
  const val MIN_FRAME_RATE = 1L
  const val MAX_FRAME_RATE = 60L
  const val MAX_UNIFORM_DECLARATIONS = 32
  const val MAX_UNIFORM_ARRAY_LENGTH = 16
  const val MAX_UNIFORM_COMPONENTS = 64L
  const val MAX_STATIC_LOOP_ITERATIONS = 128L
  const val MAX_NESTED_LOOP_ITERATIONS = 1024L

  /** Stable transport-facing error identifiers. Do not change [wireCode] once released. */
  enum class ErrorCode(val wireCode: String) {
    OPENGL_ES2_UNAVAILABLE("opengl-es2-unavailable"),
    SHADER_MAIN_MISSING("shader-main-missing"),
    SHADER_SOURCE_TOO_LARGE("shader-source-too-large"),
    SHADER_INVALID_COMMENT("shader-invalid-comment"),
    SHADER_VERSION_UNSUPPORTED("shader-version-unsupported"),
    SHADER_DIRECTIVE_UNSUPPORTED("shader-directive-unsupported"),
    SHADER_FORBIDDEN_CONSTRUCT("shader-forbidden-construct"),
    SHADER_DYNAMIC_LOOP("shader-dynamic-loop"),
    SHADER_LOOP_LIMIT_EXCEEDED("shader-loop-limit-exceeded"),
    SHADER_UNIFORM_INVALID("shader-uniform-invalid"),
    SHADER_UNIFORM_TYPE_UNSUPPORTED("shader-uniform-type-unsupported"),
    SHADER_UNIFORM_TYPE_MISMATCH("shader-uniform-type-mismatch"),
    SHADER_UNIFORM_LIMIT_EXCEEDED("shader-uniform-limit-exceeded"),
    SHADER_UNIFORM_ARRAY_TOO_LARGE("shader-uniform-array-too-large"),
    SHADER_SAMPLER_UNSUPPORTED("shader-sampler-unsupported"),
    SHADER_COMPILATION_FAILED("shader-compilation-failed"),
    SHADER_LINK_FAILED("shader-link-failed"),
    TEXTURE_COUNT_EXCEEDED("texture-count-exceeded"),
    TEXTURE_SOURCE_TOO_LARGE("texture-source-too-large"),
    TEXTURE_SIZE_INVALID("texture-size-invalid"),
    TEXTURE_DIMENSIONS_EXCEEDED("texture-dimensions-exceeded"),
    TEXTURE_SOURCE_UNAVAILABLE("texture-source-unavailable"),
    FRAME_RATE_OUT_OF_RANGE("frame-rate-out-of-range"),
    CONFIGURATION_STORE_FAILED("opengl-configuration-store-failed"),
  }

  /**
   * Size metadata available before an image is decoded. Unknown source sizes are allowed here;
   * [GlRenderer] enforces the same limits while opening the source on its render thread.
   */
  data class TextureInput(
    val sourceSizeBytes: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
  )

  data class Request(
    val fragmentShader: String?,
    val textures: List<TextureInput> = emptyList(),
    val frameRate: Long?,
    val openGlEs2Available: Boolean = true,
  )

  data class ValidationError(
    val code: ErrorCode,
    val message: String,
    /** The driver's info log for [ErrorCode.SHADER_COMPILATION_FAILED] and [ErrorCode.SHADER_LINK_FAILED]. */
    val details: String? = null,
  ) {
    val wireCode: String
      get() = code.wireCode
  }

  sealed class Result {
    object Valid : Result()

    data class Invalid(val error: ValidationError) : Result()

    val isValid: Boolean
      get() = this is Valid
  }

  fun validate(
    fragmentShader: String?,
    textures: List<TextureInput> = emptyList(),
    frameRate: Long?,
    openGlEs2Available: Boolean = true,
  ): Result {
    return validate(
      Request(
        fragmentShader = fragmentShader,
        textures = textures,
        frameRate = frameRate,
        openGlEs2Available = openGlEs2Available,
      ),
    )
  }

  fun validate(request: Request): Result {
    if (!request.openGlEs2Available) {
      return invalid(
        ErrorCode.OPENGL_ES2_UNAVAILABLE,
        "This device does not advertise OpenGL ES 2.0 support.",
      )
    }

    val frameRate = request.frameRate
    if (frameRate == null || frameRate !in MIN_FRAME_RATE..MAX_FRAME_RATE) {
      return invalid(
        ErrorCode.FRAME_RATE_OUT_OF_RANGE,
        "Frame rate must be between $MIN_FRAME_RATE and $MAX_FRAME_RATE FPS.",
      )
    }

    val textureError = validateTextures(request.textures)
    if (textureError != null) {
      return Result.Invalid(textureError)
    }

    val shader = request.fragmentShader
    if (shader == null) {
      return invalid(ErrorCode.SHADER_MAIN_MISSING, "A fragment shader with void main() is required.")
    }
    if (exceedsUtf8ByteLimit(shader, MAX_FRAGMENT_SHADER_BYTES)) {
      return invalid(
        ErrorCode.SHADER_SOURCE_TOO_LARGE,
        "Fragment shader source exceeds $MAX_FRAGMENT_SHADER_BYTES UTF-8 bytes.",
      )
    }

    val textureCount = request.textures.size
    // Fast L1 cache (bounded by count and total char budget) avoids SHA-256 on hot repeat validates.
    synchronized(shaderL1CacheLock) {
      val l1Entries = shaderL1Cache
      for (i in 0 until l1Entries.size) {
        val entry = l1Entries[i]
        if (entry.textureCount == textureCount &&
          (entry.shader === shader || (entry.shader.length == shader.length && entry.shader == shader))
        ) {
          return entry.result
        }
      }
    }

    val cacheKey = ShaderBodyCacheKey(sha256Hex(shader), shader.length, textureCount)
    synchronized(shaderBodyCacheLock) {
      shaderBodyCache[cacheKey]
    }?.let { cached ->
      putShaderL1(shader, textureCount, cached)
      return cached
    }

    val result = validateShaderBody(shader, textureCount)
    synchronized(shaderBodyCacheLock) {
      shaderBodyCache[cacheKey] = result
    }
    putShaderL1(shader, textureCount, result)
    return result
  }

  private fun putShaderL1(shader: String, textureCount: Int, result: Result) {
    if (shader.length > SHADER_L1_MAX_TOTAL_CHARS) return
    synchronized(shaderL1CacheLock) {
      var i = 0
      while (i < shaderL1Cache.size) {
        val existing = shaderL1Cache[i]
        if (existing.textureCount == textureCount && existing.shader == shader) {
          shaderL1TotalChars -= existing.shader.length
          shaderL1Cache.removeAt(i)
          break
        }
        i += 1
      }
      while (shaderL1Cache.isNotEmpty() &&
        (shaderL1Cache.size >= SHADER_L1_MAX_ENTRIES || shaderL1TotalChars + shader.length > SHADER_L1_MAX_TOTAL_CHARS)
      ) {
        val evicted = shaderL1Cache.removeAt(0)
        shaderL1TotalChars -= evicted.shader.length
      }
      shaderL1Cache.add(ShaderL1Entry(shader, textureCount, result))
      shaderL1TotalChars += shader.length
    }
  }

  private fun validateShaderBody(shader: String, suppliedTextureCount: Int): Result {
    val uncommented = stripComments(shader)
      ?: return invalid(ErrorCode.SHADER_INVALID_COMMENT, "Fragment shader contains an unterminated block comment.")
    if (!MAIN_ENTRY_POINT.containsMatchIn(uncommented)) {
      return invalid(ErrorCode.SHADER_MAIN_MISSING, "Fragment shader must declare void main().")
    }

    // Single zero-allocation scan detects forbidden constructs, unbounded loops, and presence of
    // directives, for-loops, and uniforms so unused regex passes are skipped completely.
    val scan = scanIdentifiersAndSyntax(uncommented)
    if (scan.sawHash) {
      validateDirectives(uncommented)?.let { return Result.Invalid(it) }
    }
    if (scan.forbiddenConstruct) {
      return invalid(
        ErrorCode.SHADER_FORBIDDEN_CONSTRUCT,
        "Shader uses a construct unavailable to the OpenGL ES 2.0 renderer.",
      )
    }
    if (scan.unboundedLoop) {
      return invalid(
        ErrorCode.SHADER_FORBIDDEN_CONSTRUCT,
        "while and do-while loops are not allowed in wallpaper shaders.",
      )
    }
    if (scan.forTokenCount > 0) {
      validateLoops(uncommented, scan.forTokenCount)?.let { return Result.Invalid(it) }
    }
    if (scan.sawUniform) {
      validateUniforms(uncommented, suppliedTextureCount)?.let { return Result.Invalid(it) }
    }

    return Result.Valid
  }

  private class SyntaxScanResult(
    val sawHash: Boolean,
    val forTokenCount: Int,
    val sawUniform: Boolean,
    val forbiddenConstruct: Boolean,
    val unboundedLoop: Boolean,
  )

  private fun scanIdentifiersAndSyntax(source: String): SyntaxScanResult {
    val length = source.length
    var sawHash = false
    var forTokenCount = 0
    var sawUniform = false
    var forbidden = false
    var unboundedLoop = false
    var i = 0
    while (i < length) {
      val ch = source[i]
      if (ch == '#') {
        sawHash = true
        i += 1
        continue
      }
      if (!isWordChar(ch)) {
        i += 1
        continue
      }
      val start = i
      i += 1
      while (i < length && isWordChar(source[i])) {
        i += 1
      }
      val tokenLen = i - start
      when (ch) {
        's' -> {
          if (matchesToken(source, start, tokenLen, "shared") ||
            matchesToken(source, start, tokenLen, "sampler3D") ||
            matchesToken(source, start, tokenLen, "samplerCube") ||
            matchesToken(source, start, tokenLen, "sampler2DArray") ||
            matchesToken(source, start, tokenLen, "samplerExternalOES")
          ) {
            forbidden = true
          }
        }
        'i' -> {
          if (tokenLen >= 5 && source.regionMatches(start, "image", 0, 5)) {
            forbidden = true
          }
        }
        'a' -> {
          if (tokenLen >= 6 && source.regionMatches(start, "atomic", 0, 6)) {
            forbidden = true
          }
        }
        'l' -> {
          if (matchesToken(source, start, tokenLen, "layout")) forbidden = true
        }
        'b' -> {
          if (matchesToken(source, start, tokenLen, "buffer")) forbidden = true
        }
        'c' -> {
          if (matchesToken(source, start, tokenLen, "coherent")) forbidden = true
        }
        'r' -> {
          if (matchesToken(source, start, tokenLen, "readonly")) forbidden = true
        }
        'w' -> {
          if (matchesToken(source, start, tokenLen, "writeonly")) {
            forbidden = true
          } else if (matchesToken(source, start, tokenLen, "while")) {
            unboundedLoop = true
          }
        }
        'g' -> {
          if (matchesToken(source, start, tokenLen, "gl_FragData") ||
            matchesToken(source, start, tokenLen, "gl_FragDepth") ||
            matchesToken(source, start, tokenLen, "gl_InstanceID") ||
            matchesToken(source, start, tokenLen, "gl_VertexID")
          ) {
            forbidden = true
          }
        }
        't' -> {
          if (matchesToken(source, start, tokenLen, "texelFetch") ||
            matchesToken(source, start, tokenLen, "textureLod") ||
            matchesToken(source, start, tokenLen, "textureGrad") ||
            matchesToken(source, start, tokenLen, "textureOffset")
          ) {
            forbidden = true
          }
        }
        'd' -> {
          if (matchesToken(source, start, tokenLen, "dFdx") ||
            matchesToken(source, start, tokenLen, "dFdy")
          ) {
            forbidden = true
          } else if (matchesToken(source, start, tokenLen, "do")) {
            unboundedLoop = true
          }
        }
        'f' -> {
          if (matchesToken(source, start, tokenLen, "fwidth")) {
            forbidden = true
          } else if (matchesToken(source, start, tokenLen, "for")) {
            forTokenCount += 1
          }
        }
        'u' -> {
          if (matchesToken(source, start, tokenLen, "uniform")) {
            sawUniform = true
          }
        }
      }
    }
    return SyntaxScanResult(sawHash, forTokenCount, sawUniform, forbidden, unboundedLoop)
  }

  private fun isWordChar(ch: Char): Boolean {
    return (ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '_'
  }

  private fun matchesToken(source: String, start: Int, tokenLen: Int, expected: String): Boolean {
    return tokenLen == expected.length && source.regionMatches(start, expected, 0, tokenLen)
  }

  private fun sha256Hex(source: String): String {
    val md = threadLocalSha256.get()!!
    md.reset()
    val digest = md.digest(source.toByteArray(Charsets.UTF_8))
    val chars = CharArray(digest.size * 2)
    for (i in digest.indices) {
      val v = digest[i].toInt() and 0xFF
      chars[i * 2] = HEX_CHARS[v ushr 4]
      chars[i * 2 + 1] = HEX_CHARS[v and 0x0F]
    }
    return String(chars)
  }

  private fun exceedsUtf8ByteLimit(source: String, limit: Int): Boolean {
    val length = source.length
    if (length <= limit / 3) {
      return false
    }
    if (length > limit) {
      return true
    }
    var bytes = 0
    var index = 0
    while (index < length) {
      val code = source[index].code
      bytes += when {
        code < 0x80 -> 1
        code < 0x800 -> 2
        code in 0xD800..0xDBFF && index + 1 < length && source[index + 1].code in 0xDC00..0xDFFF -> {
          index += 1
          4
        }
        code in 0xD800..0xDFFF -> 1
        else -> 3
      }
      if (bytes > limit) {
        return true
      }
      index += 1
    }
    return false
  }

  private fun validateTextures(textures: List<TextureInput>): ValidationError? {
    if (textures.size > MAX_TEXTURE_COUNT) {
      return error(
        ErrorCode.TEXTURE_COUNT_EXCEEDED,
        "At most $MAX_TEXTURE_COUNT textures may be supplied.",
      )
    }

    textures.forEachIndexed { index, texture ->
      val sourceSize = texture.sourceSizeBytes
      if (sourceSize != null) {
        if (sourceSize <= 0L) {
          return error(
            ErrorCode.TEXTURE_SIZE_INVALID,
            "Texture $index must have a positive encoded source size.",
          )
        }
        if (sourceSize > MAX_TEXTURE_SOURCE_BYTES) {
          return error(
            ErrorCode.TEXTURE_SOURCE_TOO_LARGE,
            "Texture $index exceeds the $MAX_TEXTURE_SOURCE_BYTES-byte source limit.",
          )
        }
      }

      val width = texture.width
      val height = texture.height
      if ((width == null) != (height == null)) {
        return error(
          ErrorCode.TEXTURE_SIZE_INVALID,
          "Texture $index must provide both dimensions or neither dimension.",
        )
      }
      if (width != null && height != null) {
        if (width <= 0 || height <= 0) {
          return error(
            ErrorCode.TEXTURE_SIZE_INVALID,
            "Texture $index dimensions must be positive.",
          )
        }
        val pixels = width.toLong() * height.toLong()
        if (width > MAX_TEXTURE_DIMENSION ||
          height > MAX_TEXTURE_DIMENSION ||
          pixels > MAX_TEXTURE_PIXELS
        ) {
          return error(
            ErrorCode.TEXTURE_DIMENSIONS_EXCEEDED,
            "Texture $index exceeds the configured decoded-size limit.",
          )
        }
      }
    }
    return null
  }

  private fun validateDirectives(source: String): ValidationError? {
    DIRECTIVE.findAll(source).forEach { directive ->
      val name = directive.groupValues[1].lowercase()
      val arguments = directive.groupValues[2].trim()
      when (name) {
        "version" -> {
          if (arguments != "100") {
            return error(
              ErrorCode.SHADER_VERSION_UNSUPPORTED,
              "Only GLSL ES 1.00 (#version 100) is supported by this renderer.",
            )
          }
        }
        "define" -> {
          val body = extractDefineBody(arguments)
          if (body.isNotEmpty() && containsForbiddenDefineToken(body)) {
            return error(
              ErrorCode.SHADER_FORBIDDEN_CONSTRUCT,
              "Preprocessor #define macros cannot introduce loops or forbidden control-flow tokens.",
            )
          }
        }
        "if", "ifdef", "ifndef", "elif", "else", "endif" -> Unit
        else -> {
          return error(
            ErrorCode.SHADER_DIRECTIVE_UNSUPPORTED,
            "The #$name directive is not available in the ES2 wallpaper shader contract.",
          )
        }
      }
    }
    return null
  }

  /** Extracts the replacement body after `#define NAME` or `#define NAME(args...)`. */
  private fun extractDefineBody(arguments: String): String {
    var i = 0
    val len = arguments.length
    while (i < len && isWordChar(arguments[i])) {
      i += 1
    }
    if (i < len && arguments[i] == '(') {
      val close = findMatchingParenthesis(arguments, i) ?: return arguments
      i = close + 1
    }
    return arguments.substring(i).trim()
  }

  private fun containsForbiddenDefineToken(body: String): Boolean {
    val len = body.length
    var i = 0
    while (i < len) {
      val ch = body[i]
      if (!isWordChar(ch)) {
        i += 1
        continue
      }
      val start = i
      i += 1
      while (i < len && isWordChar(body[i])) {
        i += 1
      }
      val tokenLen = i - start
      if (matchesToken(body, start, tokenLen, "for") ||
        matchesToken(body, start, tokenLen, "while") ||
        matchesToken(body, start, tokenLen, "do") ||
        matchesToken(body, start, tokenLen, "goto")
      ) {
        return true
      }
    }
    return false
  }

  private fun validateLoops(source: String, expectedForTokenCount: Int): ValidationError? {
    // Active enclosing loops (endIndexExclusive, cumulativeIterationProduct) for nested product bounds.
    val activeLoops = ArrayList<Pair<Int, Long>>()
    var matchedForCount = 0

    FOR_LOOP_START.findAll(source).forEach { start ->
      matchedForCount += 1
      val loopStartPos = start.range.first
      var pruneIdx = activeLoops.size - 1
      while (pruneIdx >= 0) {
        if (activeLoops[pruneIdx].first <= loopStartPos) {
          activeLoops.removeAt(pruneIdx)
        }
        pruneIdx -= 1
      }

      val openingParenthesis = source.indexOf('(', loopStartPos)
      val closingParenthesis = findMatchingParenthesis(source, openingParenthesis)
        ?: return error(
          ErrorCode.SHADER_DYNAMIC_LOOP,
          "A for loop has an incomplete header.",
        )
      val header = source.substring(openingParenthesis + 1, closingParenthesis).trim()
      val parsed = STATIC_FOR_LOOP.matchEntire(header)
        ?: return error(
          ErrorCode.SHADER_DYNAMIC_LOOP,
          "Only simple integer for loops with static bounds are supported.",
        )

      val counterName = parsed.groupValues[1]
      val initial = parsed.groupValues[2].toLongOrNull()
        ?: return error(ErrorCode.SHADER_DYNAMIC_LOOP, "For-loop initial value must be an integer literal.")
      val comparison = parsed.groupValues[3]
      val bound = parsed.groupValues[4].toLongOrNull()
        ?: return error(ErrorCode.SHADER_DYNAMIC_LOOP, "For-loop bound must be an integer literal.")
      val update = parsed.groupValues[5]
      val step = loopStep(update)
        ?: return error(ErrorCode.SHADER_DYNAMIC_LOOP, "For-loop update is not statically bounded.")
      if (initial !in PORTABLE_LOOP_INT_MIN..PORTABLE_LOOP_INT_MAX ||
        bound !in PORTABLE_LOOP_INT_MIN..PORTABLE_LOOP_INT_MAX ||
        step !in PORTABLE_LOOP_INT_MIN..PORTABLE_LOOP_INT_MAX
      ) {
        return error(
          ErrorCode.SHADER_DYNAMIC_LOOP,
          "For-loop values and step operands must stay within -255..255 for portable integer precision.",
        )
      }
      val iterations = loopIterations(initial, comparison, bound, step)
        ?: return error(ErrorCode.SHADER_DYNAMIC_LOOP, "For-loop does not make progress toward its bound.")
      if (iterations > MAX_STATIC_LOOP_ITERATIONS) {
        return error(
          ErrorCode.SHADER_LOOP_LIMIT_EXCEEDED,
          "For loops may execute at most $MAX_STATIC_LOOP_ITERATIONS iterations.",
        )
      }
      val enclosingProduct = if (activeLoops.isEmpty()) 1L else activeLoops[activeLoops.size - 1].second
      val combinedIterations = enclosingProduct * iterations
      if (combinedIterations > MAX_NESTED_LOOP_ITERATIONS) {
        return error(
          ErrorCode.SHADER_LOOP_LIMIT_EXCEEDED,
          "Nested for loops may execute at most $MAX_NESTED_LOOP_ITERATIONS total iterations.",
        )
      }
      if (iterations > 0L) {
        val lastValue = initial + (iterations - 1L) * step
        val valueAfterUpdate = lastValue + step
        if (lastValue !in PORTABLE_LOOP_INT_MIN..PORTABLE_LOOP_INT_MAX ||
          valueAfterUpdate !in PORTABLE_LOOP_INT_MIN..PORTABLE_LOOP_INT_MAX
        ) {
          return error(
            ErrorCode.SHADER_DYNAMIC_LOOP,
            "For-loop updates must stay within -255..255 for portable integer precision.",
          )
        }
      }

      val bodyRange = findLoopBodyRange(source, closingParenthesis + 1)
      if (bodyRange != null) {
        if (bodyMutatesCounter(source, bodyRange.first, bodyRange.second, counterName)) {
          return error(
            ErrorCode.SHADER_DYNAMIC_LOOP,
            "For-loop counter $counterName must not be reassigned inside the loop body.",
          )
        }
        activeLoops.add(bodyRange.second to combinedIterations)
      }
    }
    // Reject any `for` keyword not directly followed by `(` (blocks `#define HDR ...; for HDR{}` and `L(for)`).
    if (matchedForCount != expectedForTokenCount) {
      return error(
        ErrorCode.SHADER_DYNAMIC_LOOP,
        "Every for keyword must be followed directly by a static loop header.",
      )
    }
    return null
  }

  private fun findLoopBodyRange(source: String, startFrom: Int): Pair<Int, Int>? {
    val len = source.length
    var i = startFrom
    while (i < len && source[i].isWhitespace()) {
      i += 1
    }
    if (i >= len) return null
    if (source[i] == '{') {
      var depth = 0
      var j = i
      while (j < len) {
        when (source[j]) {
          '{' -> depth += 1
          '}' -> {
            depth -= 1
            if (depth == 0) {
              return (i + 1) to j
            }
          }
        }
        j += 1
      }
      return null
    }
    // Single-statement loop body terminated by ';'.
    val semi = source.indexOf(';', i)
    return if (semi >= i) i to (semi + 1) else null
  }

  private fun bodyMutatesCounter(source: String, start: Int, end: Int, counterName: String): Boolean {
    val nameLen = counterName.length
    var i = start
    while (i < end) {
      val ch = source[i]
      if (!isWordChar(ch)) {
        i += 1
        continue
      }
      val tokenStart = i
      i += 1
      while (i < end && isWordChar(source[i])) {
        i += 1
      }
      val tokenLen = i - tokenStart
      if (tokenLen != nameLen || !source.regionMatches(tokenStart, counterName, 0, nameLen)) {
        continue
      }
      // Check previous non-whitespace char: skip field/swizzle accesses like `p.x = ...`.
      var prev = tokenStart - 1
      while (prev >= start && source[prev].isWhitespace()) {
        prev -= 1
      }
      if (prev >= start && source[prev] == '.') {
        continue
      }
      if (prev >= start + 1 &&
        ((source[prev] == '+' && source[prev - 1] == '+') || (source[prev] == '-' && source[prev - 1] == '-'))
      ) {
        return true
      }
      // Check postfix ++, --, =, +=, -=, *=, /=, %= after token end (skipping whitespace).
      var next = i
      while (next < end && source[next].isWhitespace()) {
        next += 1
      }
      if (next >= end) continue
      val op = source[next]
      if (op == '=') {
        // Distinguish assignment `=` from comparison `==`.
        if (next + 1 >= end || source[next + 1] != '=') {
          return true
        }
      } else if ((op == '+' || op == '-') && next + 1 < end && (source[next + 1] == op || source[next + 1] == '=')) {
        return true
      } else if ((op == '*' || op == '/' || op == '%') && next + 1 < end && source[next + 1] == '=') {
        return true
      }
    }
    return false
  }

  private fun validateUniforms(source: String, suppliedTextureCount: Int): ValidationError? {
    var declarations = 0
    var components = 0L
    val suppliedTextureIndexes = HashSet<Int>()

    UNIFORM_STATEMENT.findAll(source).forEach { statement ->
      val declaration = UNIFORM_DECLARATION.matchEntire(statement.groupValues[1].trim())
        ?: return error(
          ErrorCode.SHADER_UNIFORM_INVALID,
          "Uniform declarations must contain one simple ES2 uniform per statement.",
        )
      declarations += 1
      if (declarations > MAX_UNIFORM_DECLARATIONS) {
        return error(
          ErrorCode.SHADER_UNIFORM_LIMIT_EXCEEDED,
          "At most $MAX_UNIFORM_DECLARATIONS uniform declarations are allowed.",
        )
      }

      val type = declaration.groupValues[1]
      val name = declaration.groupValues[2]
      val arrayDeclaration = declaration.groupValues[3].isNotEmpty()
      val arrayLength = declaration.groupValues[3].ifEmpty { "1" }.toIntOrNull()
        ?: return error(ErrorCode.SHADER_UNIFORM_INVALID, "Uniform array length must be an integer.")
      if (arrayLength !in 1..MAX_UNIFORM_ARRAY_LENGTH) {
        return error(
          ErrorCode.SHADER_UNIFORM_ARRAY_TOO_LARGE,
          "Uniform arrays may contain at most $MAX_UNIFORM_ARRAY_LENGTH elements.",
        )
      }

      val componentCost = UNIFORM_COMPONENT_COST[type]
        ?: return error(
          ErrorCode.SHADER_UNIFORM_TYPE_UNSUPPORTED,
          "Uniform type $type is not supported by the ES2 wallpaper shader contract.",
        )
      components += componentCost * arrayLength.toLong()
      if (components > MAX_UNIFORM_COMPONENTS) {
        return error(
          ErrorCode.SHADER_UNIFORM_LIMIT_EXCEEDED,
          "Uniforms exceed the $MAX_UNIFORM_COMPONENTS-component request limit.",
        )
      }

      val expectedType = RENDERER_UNIFORM_TYPES[name]
      if (expectedType != null &&
        (type != expectedType || arrayLength != 1 || (name == "u_tilt" && arrayDeclaration))
      ) {
        return error(
          ErrorCode.SHADER_UNIFORM_TYPE_MISMATCH,
          "Renderer uniform $name must be declared as $expectedType.",
        )
      }

      if (TEXTURE_UNIFORM_NAME.matches(name) && (type != "sampler2D" || arrayLength != 1)) {
        return error(
          ErrorCode.SHADER_UNIFORM_TYPE_MISMATCH,
          "Texture uniform $name must be a non-array sampler2D.",
        )
      }

      if (type.startsWith("sampler")) {
        val textureMatch = TEXTURE_UNIFORM_NAME.matchEntire(name)
          ?: return error(
            ErrorCode.SHADER_SAMPLER_UNSUPPORTED,
            "Only sampler2D uniforms named u_texture0 through u_texture3 are supported.",
          )
        if (type != "sampler2D" || arrayLength != 1) {
          return error(
            ErrorCode.SHADER_UNIFORM_TYPE_MISMATCH,
            "Texture uniform $name must be a non-array sampler2D.",
          )
        }
        val index = textureMatch.groupValues[1].toInt()
        if (index >= suppliedTextureCount) {
          return error(
            ErrorCode.TEXTURE_SOURCE_UNAVAILABLE,
            "Shader declares $name but no texture was supplied for that slot.",
          )
        }
        suppliedTextureIndexes += index
      }
    }

    if (suppliedTextureIndexes.size > MAX_TEXTURE_COUNT) {
      return error(
        ErrorCode.TEXTURE_COUNT_EXCEEDED,
        "Shader declares more texture uniforms than the renderer supports.",
      )
    }
    return null
  }

  private fun loopStep(update: String): Long? {
    return when {
      "++" in update -> 1L
      "--" in update -> -1L
      "+=" in update -> update.substringAfter("+=").trim().toLongOrNull()?.takeIf { it > 0L }
      "-=" in update -> update.substringAfter("-=").trim().toLongOrNull()?.takeIf { it > 0L }?.unaryMinus()
      else -> null
    }
  }

  private fun loopIterations(initial: Long, comparison: String, bound: Long, step: Long): Long? {
    return when (comparison) {
      "<" -> {
        if (step <= 0L) null else if (initial >= bound) 0L else ceilDiv(bound - initial, step)
      }
      "<=" -> {
        if (step <= 0L) null else if (initial > bound) 0L else ((bound - initial) / step) + 1L
      }
      ">" -> {
        if (step >= 0L) null else if (initial <= bound) 0L else ceilDiv(initial - bound, -step)
      }
      ">=" -> {
        if (step >= 0L) null else if (initial < bound) 0L else ((initial - bound) / -step) + 1L
      }
      else -> null
    }
  }

  private fun ceilDiv(numerator: Long, denominator: Long): Long {
    return ((numerator - 1L) / denominator) + 1L
  }

  private fun findMatchingParenthesis(source: String, openingParenthesis: Int): Int? {
    if (openingParenthesis < 0) {
      return null
    }
    var depth = 0
    for (index in openingParenthesis until source.length) {
      when (source[index]) {
        '(' -> depth += 1
        ')' -> {
          depth -= 1
          if (depth == 0) {
            return index
          }
        }
      }
    }
    return null
  }

  private fun stripComments(source: String): String? {
    var slashIndex = source.indexOf('/')
    if (slashIndex < 0) {
      return source
    }
    val length = source.length
    var hasComment = false
    while (slashIndex >= 0 && slashIndex + 1 < length) {
      val next = source[slashIndex + 1]
      if (next == '/' || next == '*') {
        hasComment = true
        break
      }
      slashIndex = source.indexOf('/', slashIndex + 1)
    }
    if (!hasComment) {
      return source
    }

    val result = StringBuilder(length)
    result.append(source, 0, slashIndex)
    var index = slashIndex
    while (index < length) {
      if (source[index] == '/' && index + 1 < length) {
        when (source[index + 1]) {
          '/' -> {
            result.append(' ').append(' ')
            index += 2
            while (index < length && source[index] != '\n') {
              result.append(' ')
              index += 1
            }
            continue
          }
          '*' -> {
            result.append(' ').append(' ')
            index += 2
            var closed = false
            while (index < length) {
              if (source[index] == '*' && index + 1 < length && source[index + 1] == '/') {
                result.append(' ').append(' ')
                index += 2
                closed = true
                break
              }
              result.append(if (source[index] == '\n') '\n' else ' ')
              index += 1
            }
            if (!closed) {
              return null
            }
            continue
          }
        }
      }
      result.append(source[index])
      index += 1
    }
    return result.toString()
  }

  private fun invalid(code: ErrorCode, message: String): Result.Invalid = Result.Invalid(error(code, message))

  private fun error(code: ErrorCode, message: String): ValidationError = ValidationError(code, message)

  private val MAIN_ENTRY_POINT = Regex("""\bvoid\s+main\s*\(\s*\)""")
  private val DIRECTIVE = Regex("""(?m)^[\t ]*#\s*([A-Za-z_][A-Za-z0-9_]*)\b(.*)$""")
  private val FOR_LOOP_START = Regex("""\bfor\s*\(""")
  private val STATIC_FOR_LOOP = Regex(
    """int\s+([A-Za-z_][A-Za-z0-9_]*)\s*=\s*(-?\d+)\s*;\s*\1\s*(<=|<|>=|>)\s*(-?\d+)\s*;\s*((?:\1\s*(?:\+\+|--|\+=\s*\d+|-=\s*\d+))|(?:(?:\+\+|--)\s*\1))""",
  )
  private val UNIFORM_STATEMENT = Regex("""\buniform\b([^;]*);""")
  private val UNIFORM_DECLARATION = Regex(
    """(?:(?:lowp|mediump|highp)\s+)?([A-Za-z_][A-Za-z0-9_]*)\s+([A-Za-z_][A-Za-z0-9_]*)(?:\s*\[\s*(\d+)\s*])?""",
  )
  private val TEXTURE_UNIFORM_NAME = Regex("""u_texture([0-3])""")

  private val UNIFORM_COMPONENT_COST = mapOf(
    "bool" to 1L,
    "int" to 1L,
    "float" to 1L,
    "vec2" to 2L,
    "vec3" to 3L,
    "vec4" to 4L,
    "bvec2" to 2L,
    "bvec3" to 3L,
    "bvec4" to 4L,
    "ivec2" to 2L,
    "ivec3" to 3L,
    "ivec4" to 4L,
    "mat2" to 4L,
    "mat3" to 9L,
    "mat4" to 16L,
    "sampler2D" to 1L,
  )

  private val RENDERER_UNIFORM_TYPES = mapOf(
    "u_time" to "float",
    "u_resolution" to "vec2",
    "u_touch" to "vec2",
    "u_offset" to "vec2",
    "u_tilt" to "vec2",
  )

  private class ShaderL1Entry(
    val shader: String,
    val textureCount: Int,
    val result: Result,
  )

  private data class ShaderBodyCacheKey(
    val shaderSha256: String,
    val shaderLength: Int,
    val textureCount: Int,
  )

  private const val SHADER_L1_MAX_ENTRIES = 8
  private const val SHADER_L1_MAX_TOTAL_CHARS = 128 * 1024
  private val shaderL1CacheLock = Any()
  private val shaderL1Cache = ArrayList<ShaderL1Entry>(SHADER_L1_MAX_ENTRIES)
  private var shaderL1TotalChars = 0

  private val HEX_CHARS = "0123456789abcdef".toCharArray()
  // API 24-compatible ThreadLocal (ThreadLocal.withInitial requires API 26).
  private val threadLocalSha256 = object : ThreadLocal<MessageDigest>() {
    override fun initialValue(): MessageDigest = MessageDigest.getInstance("SHA-256")
  }

  private const val SHADER_BODY_CACHE_MAX_ENTRIES = 64
  private val shaderBodyCacheLock = Any()
  private val shaderBodyCache = object : LinkedHashMap<ShaderBodyCacheKey, Result>(
    SHADER_BODY_CACHE_MAX_ENTRIES + 1,
    0.75f,
    true,
  ) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<ShaderBodyCacheKey, Result>): Boolean {
      return size > SHADER_BODY_CACHE_MAX_ENTRIES
    }
  }

  private const val PORTABLE_LOOP_INT_MIN = -255L
  private const val PORTABLE_LOOP_INT_MAX = 255L
}
