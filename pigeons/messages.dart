import 'package:pigeon/pigeon.dart';

/// The location and representation of a wallpaper asset.
enum WallpaperSourceKindData { url, filePath, contentUri, bytes }

/// The display target requested for a wallpaper operation.
enum WallpaperTargetData { home, lock, both }

/// The way an image or video should be scaled to fit its target display.
enum WallpaperScaleModeData { centerCrop, fitCenter, center, fill, stretch }

/// The Android application strategy requested by the caller.
enum WallpaperApplyStrategyData {
  direct,
  systemCropper,
  systemPicker,
  automatic,
}

/// The outcome of a complete platform wallpaper operation.
enum OperationStatusData {
  applied,
  previewOpened,
  awaitingUserConfirmation,
  cancelled,
  failed,
  unsupported,
  foregroundRequired,
}

/// The outcome for one wallpaper target within an operation.
enum TargetStatusData { applied, failed, unsupported, notAttempted }

/// The location and representation of a rotation playlist entry.
enum RotationSourceTypeData { url, file }

/// The order in which rotation playlist entries are applied.
enum RotationOrderData { sequential, shuffle }

/// The background wallpaper schedule that currently runs.
enum WallpaperScheduleModeData { none, rotation, dailySchedule }

/// What one apply of the current daily schedule entry did.
enum DailyScheduleApplyOutcomeData {
  applied,
  alreadyCurrent,
  notRunning,
  failed,
}

/// A static, content-provider, or in-memory wallpaper source.
class WallpaperSourceData {
  WallpaperSourceKindData? kind;
  String? url;
  String? filePath;
  String? contentUri;
  Uint8List? bytes;
}

/// Result details for one target display.
class TargetResultData {
  TargetStatusData? status;
  String? errorCode;
  String? errorMessage;
  String? errorDetails;
}

/// Structured result, including per-target outcomes, reported by the host platform.
class OperationResultData {
  OperationStatusData? status;
  WallpaperTargetData? requestedTarget;
  TargetResultData? home;
  TargetResultData? lock;
  String? errorCode;
  String? errorMessage;
  String? errorDetails;
  bool? fallbackUsed;
  WallpaperApplyStrategyData? fallbackStrategy;

  /// The screens this content can reach. Without per-screen live support it is [both].
  WallpaperTargetData? effectiveTarget;
}

/// Capability snapshot reported by the host platform.
class WallpaperCapabilitiesData {
  bool? supportsStaticWallpaper;
  bool? supportsLiveWallpaper;
  bool? supportsOpenGlLiveWallpaper;
  bool? supportsHomeWallpaper;
  bool? supportsLockWallpaper;
  bool? supportsBothWallpapers;
  bool? canSetWallpaper;
  bool? hasSystemWallpaperPicker;
  bool? requiresForeground;
  String? manufacturer;
  int? sdkInt;
  String? openGlVersion;
  String? openGlRenderer;
  bool? supportsTilt;

  /// True when the OpenGL live wallpaper can show different content on Home and Lock.
  bool? supportsPerScreenLiveWallpaper;
}

/// Parameters for an image wallpaper operation.
class StaticWallpaperRequestData {
  WallpaperSourceData? source;
  WallpaperTargetData? target;
  WallpaperScaleModeData? scaleMode;
  WallpaperApplyStrategyData? strategy;
}

/// Parameters for preparing or previewing a video live wallpaper.
class VideoWallpaperRequestData {
  WallpaperSourceData? source;
  WallpaperTargetData? target;
  WallpaperScaleModeData? scaleMode;
}

/// Parameters for applying a shader-based OpenGL live wallpaper.
class OpenGlWallpaperRequestData {
  String? fragmentShader;
  List<WallpaperSourceData?>? textures;
  WallpaperTargetData? target;
  int? frameRate;

  /// An opaque caller label that [WallpaperApi.getLiveWallpaperScreens] reports per screen.
  String? contentTag;
}

/// What one screen shows, as far as this app's OpenGL live wallpaper is concerned.
class LiveScreenStateData {
  bool? showsThisWallpaper;
  String? contentTag;
}

/// The OpenGL live wallpaper content on each screen.
class LiveWallpaperScreensData {
  bool? perScreen;
  LiveScreenStateData? home;
  LiveScreenStateData? lock;
}

class MaterialYouSupportData {
  bool? isSupported;
  String? androidVersion;
  int? sdkInt;
}

class RotationSourceData {
  String? source;
  RotationSourceTypeData? sourceType;
}

class WallpaperRotationConfigData {
  List<RotationSourceData?>? sources;
  WallpaperTargetData? target;
  int? intervalMinutes;
  bool? enableIntervalTrigger;
  bool? enableChargingTrigger;
  bool? enableTimeOfDayTrigger;
  int? activeHoursStart;
  int? activeHoursEnd;
  RotationOrderData? orderType;
}

class WallpaperRotationStatusData {
  bool? isRunning;
  int? nextRunEpochMs;
  int? currentIndex;
  int? cachedCount;
  int? totalCount;
  String? lastError;
  int? effectiveIntervalMinutes;
}

class DailyScheduleEntryData {
  int? minuteOfDay;
  RotationSourceData? source;
}

class DailyScheduleRequestData {
  List<DailyScheduleEntryData?>? entries;
  WallpaperTargetData? target;
}

class DailyScheduleStatusData {
  WallpaperScheduleModeData? mode;
  int? entryCount;
  int? currentEntryIndex;
  int? lastAppliedEntryIndex;
  int? nextSwitchEpochMs;
  String? lastError;
}

class DailyScheduleApplyResultData {
  DailyScheduleApplyOutcomeData? outcome;
  int? entryIndex;
}

@ConfigurePigeon(
  PigeonOptions(
    dartOut: 'lib/pigeon_impl_api.dart',
    dartOptions: DartOptions(),
    kotlinOut:
        'android/src/main/kotlin/com/codenameakshay/async_wallpaper/PigeonApi.kt',
    kotlinOptions: KotlinOptions(package: 'com.codenameakshay.async_wallpaper'),
    swiftOut: 'ios/Classes/PigeonApi.g.swift',
    swiftOptions: SwiftOptions(),
  ),
)
@HostApi()
abstract class WallpaperApi {
  @async
  String getPlatformVersion();

  @async
  MaterialYouSupportData checkMaterialYouSupport();

  /// Returns the platform's structured wallpaper capabilities.
  @async
  WallpaperCapabilitiesData getCapabilities();

  /// Applies a static wallpaper using the structured 3.2 transport contract.
  @async
  OperationResultData applyWallpaper(StaticWallpaperRequestData request);

  /// Pre-fetches, decodes, transforms, and caches a static wallpaper stream so a subsequent
  /// [applyWallpaper] call can skip source loading and encoding.
  @async
  bool prewarmWallpaper(StaticWallpaperRequestData request);

  /// Prepares a video live wallpaper without claiming that it was applied.
  @async
  OperationResultData prepareVideoWallpaper(VideoWallpaperRequestData request);

  /// Opens the live-wallpaper UI and reports that distinct outcome.
  @async
  OperationResultData openLiveWallpaperPreview(
    VideoWallpaperRequestData request,
  );

  /// Applies a shader-based OpenGL live wallpaper.
  @async
  OperationResultData applyOpenGlWallpaper(OpenGlWallpaperRequestData request);

  /// Reports which screens show this app's OpenGL live wallpaper, and with which content tag.
  @async
  LiveWallpaperScreensData getLiveWallpaperScreens();

  @async
  bool setMaterialYouWallpaper(String url);

  @async
  bool openWallpaperChooser();

  @async
  bool downloadWallpaper(String url);

  @async
  bool startWallpaperRotation(WallpaperRotationConfigData config);

  @async
  bool stopWallpaperRotation();

  @async
  WallpaperRotationStatusData getWallpaperRotationStatus();

  @async
  bool rotateWallpaperNow();

  /// Caches every entry, applies the one that owns the current local time,
  /// stops rotation, and arms one alarm for the next entry.
  @async
  bool startDailySchedule(DailyScheduleRequestData request);

  @async
  bool stopDailySchedule();

  /// Applies the entry that owns the current local time when it is not the
  /// last one applied, then arms the alarm again.
  @async
  DailyScheduleApplyResultData applyCurrentScheduleEntry();

  @async
  DailyScheduleStatusData getDailyScheduleStatus();
}
