package com.codenameakshay.async_wallpaper

import android.app.ActivityManager
import android.app.WallpaperManager
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicBoolean

/** Android-only capability probes shared by the structured wallpaper endpoints. */
object AndroidCapabilities {
  data class StaticWallpaperSupport(
    val wallpaperSupported: Boolean,
    val settingAllowed: Boolean,
  ) {
    val canApplyDirectly: Boolean
      get() = wallpaperSupported && settingAllowed
  }

  private data class CachedSnapshot(
    val timestampMs: Long,
    val data: WallpaperCapabilitiesData,
  )

  private const val SNAPSHOT_TTL_MS = 2_000L
  private const val STATIC_SUPPORT_TTL_MS = 30_000L
  private const val ACTION_USER_RESTRICTIONS_CHANGED = "android.os.action.USER_RESTRICTIONS_CHANGED"
  private const val OPENGL_ES2_VERSION = 0x20000

  private val restrictionReceiverRegistered = AtomicBoolean(false)

  @Volatile
  private var cachedSnapshot: CachedSnapshot? = null

  @Volatile
  private var cachedWallpaperSupported: Boolean? = null

  @Volatile
  private var cachedSettingAllowed: Boolean? = null

  @Volatile
  private var cachedSettingAllowedAtMs: Long = 0L

  @Volatile
  private var cachedHasLiveWallpaperFeature: Boolean? = null

  @Volatile
  private var cachedReqGlEsVersion: Int? = null

  @Volatile
  private var cachedHasVideoService: Boolean? = null

  @Volatile
  private var cachedHasOpenGlService: Boolean? = null

  @Volatile
  private var cachedSupportsTilt: Boolean? = null

  @Volatile
  private var cachedPerScreenSupport: Boolean? = null

  /** Clears all cached capability probes and the short-lived capability snapshot. */
  fun clearCache() {
    cachedSnapshot = null
    cachedWallpaperSupported = null
    cachedSettingAllowed = null
    cachedSettingAllowedAtMs = 0L
    cachedHasLiveWallpaperFeature = null
    cachedReqGlEsVersion = null
    cachedHasVideoService = null
    cachedHasOpenGlService = null
    cachedSupportsTilt = null
    cachedPerScreenSupport = null
  }

  /** Invalidates cached wallpaper-allowed policy (e.g. after a SecurityException). */
  internal fun invalidateSetWallpaperAllowed() {
    cachedSettingAllowed = null
    cachedSettingAllowedAtMs = 0L
    cachedSnapshot = null
  }

  /** Returns the cached snapshot when still within its short TTL, without performing any IPC. */
  internal fun cachedSnapshotIfFresh(): WallpaperCapabilitiesData? {
    val existing = cachedSnapshot ?: return null
    val now = SystemClock.elapsedRealtime()
    return if (now - existing.timestampMs < SNAPSHOT_TTL_MS) existing.data else null
  }

  fun snapshot(context: Context): WallpaperCapabilitiesData {
    val now = SystemClock.elapsedRealtime()
    val existing = cachedSnapshot
    if (existing != null && now - existing.timestampMs < SNAPSHOT_TTL_MS) {
      return existing.data
    }

    val appContext = context.applicationContext
    val staticSupport = staticWallpaperSupport(appContext)
    val packageManager = appContext.packageManager
    val hasLiveFeature = hasLiveWallpaperFeature(packageManager)
    val canOpenLiveWallpaperFlow = resolves(
      packageManager,
      Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER),
    )
    val hasVideo = hasVideoService(appContext)
    val hasOpenGl = hasOpenGlService(appContext)
    val glEsVersion = reqGlEsVersion(appContext)
    val supportsLive = hasLiveFeature && canOpenLiveWallpaperFlow && hasVideo
    val supportsOpenGl = hasLiveFeature && canOpenLiveWallpaperFlow && hasOpenGl &&
      glEsVersion >= OPENGL_ES2_VERSION
    val hasPicker = resolves(packageManager, Intent(Intent.ACTION_SET_WALLPAPER)) ||
      resolves(packageManager, Intent(WallpaperManager.ACTION_LIVE_WALLPAPER_CHOOSER))
    val glVersion = formatGlVersion(glEsVersion)

    val snapshot = WallpaperCapabilitiesData(
      supportsStaticWallpaper = staticSupport.canApplyDirectly,
      supportsLiveWallpaper = supportsLive,
      supportsOpenGlLiveWallpaper = supportsOpenGl,
      supportsTilt = supportsOpenGl && supportsTilt(appContext),
      supportsPerScreenLiveWallpaper = supportsOpenGl && supportsPerScreenLiveWallpaper(),
      supportsHomeWallpaper = staticSupport.canApplyDirectly,
      supportsLockWallpaper = staticSupport.canApplyDirectly,
      supportsBothWallpapers = staticSupport.canApplyDirectly,
      canSetWallpaper = staticSupport.canApplyDirectly,
      hasSystemWallpaperPicker = hasPicker,
      // Direct bitmap and preparation work do not require an Activity. Any system UI path does.
      requiresForeground = hasPicker || canOpenLiveWallpaperFlow,
      manufacturer = Build.MANUFACTURER ?: "Unknown",
      sdkInt = Build.VERSION.SDK_INT.toLong(),
      openGlVersion = glVersion,
      // Android exposes the requested GLES version without creating an EGL context. Do not
      // manufacture a renderer string that would be misleading on devices with multiple GPUs.
      openGlRenderer = null,
    )
    cachedSnapshot = CachedSnapshot(now, snapshot)
    return snapshot
  }

  fun staticWallpaperSupport(context: Context): StaticWallpaperSupport {
    val appContext = context.applicationContext
    registerRestrictionReceiver(appContext)
    val supported = cachedWallpaperSupported
    val allowedCached = cachedSettingAllowed
    val now = SystemClock.elapsedRealtime()
    if (supported != null && allowedCached != null && now - cachedSettingAllowedAtMs < STATIC_SUPPORT_TTL_MS) {
      return StaticWallpaperSupport(supported, allowedCached)
    }
    val manager = WallpaperManager.getInstance(appContext)
    val resolvedSupported = supported ?: runCatching {
      manager.isWallpaperSupported
    }.getOrDefault(false).also { cachedWallpaperSupported = it }
    val resolvedAllowed = runCatching { manager.isSetWallpaperAllowed }.getOrDefault(false)
    cachedSettingAllowed = resolvedAllowed
    cachedSettingAllowedAtMs = now
    return StaticWallpaperSupport(resolvedSupported, resolvedAllowed)
  }

  private fun registerRestrictionReceiver(appContext: Context) {
    if (!restrictionReceiverRegistered.compareAndSet(false, true)) return
    runCatching {
      val filter = IntentFilter(ACTION_USER_RESTRICTIONS_CHANGED)
      val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
          invalidateSetWallpaperAllowed()
        }
      }
      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        appContext.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
      } else {
        @Suppress("UnspecifiedRegisterReceiverFlag")
        appContext.registerReceiver(receiver, filter)
      }
    }.onFailure {
      restrictionReceiverRegistered.set(false)
    }
  }

  fun hasVideoLiveWallpaper(context: Context): Boolean {
    val appContext = context.applicationContext
    val packageManager = appContext.packageManager
    return hasLiveWallpaperFeature(packageManager) &&
      hasVideoService(appContext) &&
      resolves(packageManager, Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER))
  }

  fun hasOpenGlLiveWallpaper(context: Context): Boolean {
    val appContext = context.applicationContext
    val packageManager = appContext.packageManager
    return hasLiveWallpaperFeature(packageManager) &&
      hasOpenGlService(appContext) &&
      reqGlEsVersion(appContext) >= OPENGL_ES2_VERSION &&
      resolves(packageManager, Intent(WallpaperManager.ACTION_CHANGE_LIVE_WALLPAPER))
  }

  /**
   * Android 16 ships wallpaper descriptions behind `android.app.Flags.liveWallpaperContentHandling`.
   * A build that turns the flag off never hands descriptions to engines. The flag class is not
   * public, so an unreadable flag counts as on: the public API 36 SDK only ships enabled flags.
   */
  fun supportsPerScreenLiveWallpaper(): Boolean {
    cachedPerScreenSupport?.let { return it }
    val supported = if (Build.VERSION.SDK_INT < PerScreenLiveSupport.MIN_SDK) {
      false
    } else {
      val contentHandling = runCatching {
        Class.forName("android.app.Flags").getMethod("liveWallpaperContentHandling").invoke(null) as Boolean
      }.getOrDefault(true)
      PerScreenLiveSupport.isSupported(Build.VERSION.SDK_INT, contentHandling)
    }
    cachedPerScreenSupport = supported
    return supported
  }

  fun resolves(packageManager: PackageManager, intent: Intent): Boolean {
    return runCatching {
      packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY) != null
    }.getOrDefault(false)
  }

  /**
   * Resolves [intent] once and returns it pinned to the component that answered.
   *
   * Launching the original implicit intent re-resolves at start time, so a different handler could
   * receive the flow (and, for the cropper, the content URI) than the one that was checked. Returns
   * null when nothing handles the intent.
   */
  fun resolveExplicit(packageManager: PackageManager, intent: Intent): Intent? {
    return runCatching {
      packageManager.resolveActivity(intent, PackageManager.MATCH_DEFAULT_ONLY)
        ?.activityInfo
        ?.let { info -> Intent(intent).setComponent(ComponentName(info.packageName, info.name)) }
    }.getOrNull()
  }

  private fun hasLiveWallpaperFeature(packageManager: PackageManager): Boolean {
    return cachedHasLiveWallpaperFeature ?: runCatching {
      packageManager.hasSystemFeature(PackageManager.FEATURE_LIVE_WALLPAPER)
    }.getOrDefault(false).also { cachedHasLiveWallpaperFeature = it }
  }

  private fun hasVideoService(context: Context): Boolean {
    return cachedHasVideoService ?: hasWallpaperService(context, VideoLiveWallpaper::class.java)
      .also { cachedHasVideoService = it }
  }

  private fun hasOpenGlService(context: Context): Boolean {
    return cachedHasOpenGlService ?: hasWallpaperService(context, OpenGlLiveWallpaper::class.java)
      .also { cachedHasOpenGlService = it }
  }

  private fun supportsTilt(context: Context): Boolean {
    return cachedSupportsTilt ?: runCatching {
      TiltSensor.isAvailable(context)
    }.getOrDefault(false).also { cachedSupportsTilt = it }
  }

  private fun reqGlEsVersion(context: Context): Int {
    return cachedReqGlEsVersion ?: run {
      val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
      manager?.deviceConfigurationInfo?.reqGlEsVersion ?: 0
    }.also { cachedReqGlEsVersion = it }
  }

  private fun hasWallpaperService(context: Context, serviceClass: Class<*>): Boolean {
    return runCatching {
      context.packageManager.getServiceInfo(
        ComponentName(context, serviceClass),
        0,
      )
      true
    }.getOrDefault(false)
  }

  private fun formatGlVersion(version: Int): String? {
    if (version == 0) {
      return null
    }
    val major = version shr 16
    val minor = version and 0xffff
    return "$major.$minor"
  }
}
