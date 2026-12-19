import 'package:async_wallpaper/pigeon_impl_api.dart';
import 'package:flutter/foundation.dart';

import 'src/models.dart';
import 'src/wallpaper_client.dart';

export 'src/models.dart' hide internalWallpaperSourceBytesView;

/// Public facade for Android wallpaper operations.
class AsyncWallpaper {
  AsyncWallpaper._();

  // Mirror the Android-side limits so both sides change together: see
  // WallpaperSourceLoader.DEFAULT_MAX_ENCODED_BYTES and
  // ShaderProgramValidator.MAX_FRAGMENT_SHADER_BYTES /
  // MAX_TEXTURE_COUNT / MAX_TEXTURE_SOURCE_BYTES.
  static const int _maxSourceBytes = 32 * 1024 * 1024;
  static const int _maxVideoSourceBytes = 256 * 1024 * 1024;
  static const int _maxOpenGlTextureBytes = 8 * 1024 * 1024;
  static const int _maxOpenGlTextures = 4;
  static const int _maxContentTagLength = 256;
  static const int _maxFragmentShaderBytes = 64 * 1024;

  static const int _minRotationIntervalMinutes = 15;
  static const int _maxRotationIntervalMinutes = 0x7fffffff;
  static const int _maxRotationSources = 100;

  static const int _flagForbidden = 1;
  static const int _flagHex = 2;
  static const int _flagHost = 4;
  static final Uint8List _asciiFlags = _buildAsciiFlags();

  static Uint8List _buildAsciiFlags() {
    final table = Uint8List(128);
    // ASCII controls (0x00..0x1F), space (0x20), and DEL (0x7F).
    for (var i = 0; i <= 0x20; i++) {
      table[i] = _flagForbidden;
    }
    table[0x7f] = _flagForbidden;
    // Characters that java.net.URI rejects anywhere in the URL plus '\'.
    const forbidden = <int>[
      0x22, // "
      0x3c, // <
      0x3e, // >
      0x5c, // \
      0x5e, // ^
      0x60, // `
      0x7b, // {
      0x7c, // |
      0x7d, // }
    ];
    for (final c in forbidden) {
      table[c] = _flagForbidden;
    }
    for (var c = 0x30; c <= 0x39; c++) {
      table[c] |= _flagHex | _flagHost;
    }
    for (var c = 0x41; c <= 0x46; c++) {
      table[c] |= _flagHex;
    }
    for (var c = 0x61; c <= 0x66; c++) {
      table[c] |= _flagHex;
    }
    for (var c = 0x41; c <= 0x5a; c++) {
      table[c] |= _flagHost;
    }
    for (var c = 0x61; c <= 0x7a; c++) {
      table[c] |= _flagHost;
    }
    table[0x2d] |= _flagHost; // '-'
    table[0x2e] |= _flagHost; // '.'
    return table;
  }

  static final WallpaperApi _api = WallpaperApi();
  static final WallpaperClient _defaultClient = PigeonWallpaperClient(
    api: _api,
  );
  static WallpaperClient _client = _defaultClient;
  static Future<MaterialYouSupport>? _cachedMaterialYouSupportFuture;

  static bool get _isAndroid =>
      !kIsWeb && defaultTargetPlatform == TargetPlatform.android;
  static bool get _isIOS =>
      !kIsWeb && defaultTargetPlatform == TargetPlatform.iOS;

  static const WallpaperResult _unsupportedResult = WallpaperResult.failure(
    WallpaperError(
      code: WallpaperErrorCode.unsupported,
      message: 'This operation is not supported on this platform.',
    ),
  );

  static const WallpaperCapabilities _unsupportedCapabilities =
      WallpaperCapabilities(manufacturer: 'Unsupported on this platform');

  static WallpaperRotationStatus _notRunningRotationStatus({
    String? lastError,
  }) => WallpaperRotationStatus(
    isRunning: false,
    nextRunEpochMs: 0,
    currentIndex: 0,
    cachedCount: 0,
    totalCount: 0,
    effectiveIntervalMinutes: 0,
    lastError: lastError,
  );

  /// The host platform version.
  ///
  /// This retains the legacy channel behavior and can throw a platform error.
  static Future<String> get platformVersion => _api.getPlatformVersion();

  /// Overrides the platform client for tests.
  @visibleForTesting
  static void debugSetClient(WallpaperClient client) {
    _client = client;
    _cachedMaterialYouSupportFuture = null;
  }

  /// Restores the default platform client after a test override.
  @visibleForTesting
  static void debugResetClient() {
    _client = _defaultClient;
    _cachedMaterialYouSupportFuture = null;
  }

  /// Returns Material You availability on Android.
  static Future<MaterialYouSupport> checkMaterialYouSupport() {
    if (!_isAndroid) {
      return Future<MaterialYouSupport>.value(
        const MaterialYouSupport(
          isSupported: false,
          androidVersion: 'Unsupported on this platform',
          sdkInt: 0,
        ),
      );
    }
    final cached = _cachedMaterialYouSupportFuture;
    if (cached != null) {
      return cached;
    }
    return _fetchMaterialYouSupport();
  }

  static Future<MaterialYouSupport> _fetchMaterialYouSupport() async {
    try {
      final data = await _api.checkMaterialYouSupport();
      final result = MaterialYouSupport(
        isSupported: data.isSupported == true,
        androidVersion: data.androidVersion ?? 'Unknown',
        sdkInt: data.sdkInt ?? 0,
      );
      _cachedMaterialYouSupportFuture = Future<MaterialYouSupport>.value(
        result,
      );
      return result;
    } catch (_) {
      return const MaterialYouSupport(
        isSupported: false,
        androidVersion: 'Unknown',
        sdkInt: 0,
      );
    }
  }

  /// Returns the host's current wallpaper capabilities.
  ///
  /// Unsupported platforms and unavailable transports return a conservative
  /// all-false snapshot instead of surfacing a channel exception.
  static Future<WallpaperCapabilities> getCapabilities() async {
    if (!_isAndroid) {
      return _unsupportedCapabilities;
    }

    try {
      return await _client.getCapabilities();
    } catch (_) {
      return _unsupportedCapabilities;
    }
  }

  /// Applies a static wallpaper and reports the per-target outcome Android
  /// confirmed.
  static Future<WallpaperOperationResult> applyWallpaper(
    StaticWallpaperRequest request,
  ) async {
    if (!_isAndroid) {
      return _unsupportedOperation(request.target);
    }

    final validationError = _validateSource(request.source, label: 'Wallpaper');
    if (validationError != null) {
      return _invalidOperation(request.target, validationError);
    }

    return _runOperation(
      target: request.target,
      operation: 'applying wallpaper',
      call: () => _client.applyWallpaper(request),
    );
  }

  /// Prepares a video live wallpaper without claiming that it has been set.
  ///
  /// A successful result normally has [WallpaperOperationStatus
  /// .awaitingUserConfirmation]; call [openLiveWallpaperPreview] to open the
  /// Android confirmation UI.
  static Future<WallpaperOperationResult> setVideoWallpaper(
    VideoWallpaperRequest request,
  ) async {
    if (!_isAndroid) {
      return _unsupportedOperation(request.target);
    }

    final unsupportedScale = _unsupportedVideoScale(request);
    if (unsupportedScale != null) {
      return unsupportedScale;
    }
    final validationError = _validateVideoWallpaperRequest(request);
    if (validationError != null) {
      return _invalidOperation(request.target, validationError);
    }

    return _runOperation(
      target: request.target,
      operation: 'preparing video wallpaper',
      call: () => _client.prepareVideoWallpaper(request),
    );
  }

  /// Opens Android's live-wallpaper preview flow for a video request.
  static Future<WallpaperOperationResult> openLiveWallpaperPreview(
    VideoWallpaperRequest request,
  ) async {
    if (!_isAndroid) {
      return _unsupportedOperation(request.target);
    }

    final unsupportedScale = _unsupportedVideoScale(request);
    if (unsupportedScale != null) {
      return unsupportedScale;
    }
    final validationError = _validateVideoWallpaperRequest(request);
    if (validationError != null) {
      return _invalidOperation(request.target, validationError);
    }

    return _runOperation(
      target: request.target,
      operation: 'opening live wallpaper preview',
      call: () => _client.openLiveWallpaperPreview(request),
    );
  }

  /// Applies a shader-based OpenGL live wallpaper.
  ///
  /// Android compiles and links the shader on the device's driver before it
  /// opens the preview. If the driver rejects the shader, the result is
  /// `failed` with `shader-compilation-failed` or `shader-link-failed`, and
  /// [WallpaperOperationResult.errorDetails] contains the driver's info log.
  /// If the check cannot run, Android skips it and opens the preview.
  static Future<WallpaperOperationResult> setOpenGlLiveWallpaper(
    OpenGlLiveWallpaperRequest request,
  ) async {
    if (!_isAndroid) {
      return _unsupportedOperation(request.target);
    }

    final validationError = _validateOpenGlWallpaperRequest(request);
    if (validationError != null) {
      return _invalidOperation(request.target, validationError);
    }

    return _runOperation(
      target: request.target,
      operation: 'setting OpenGL live wallpaper',
      call: () => _client.applyOpenGlWallpaper(request),
    );
  }

  /// Reports which screens show this app's OpenGL live wallpaper, and the
  /// [OpenGlLiveWallpaperRequest.contentTag] each one received.
  ///
  /// Call it after the system preview closes. The user picks Home, Lock, or
  /// both in that preview, so the apply result cannot say which screen changed.
  /// Unsupported platforms and unavailable transports return an empty snapshot.
  static Future<LiveWallpaperScreens> getLiveWallpaperScreens() async {
    if (!_isAndroid) {
      return const LiveWallpaperScreens();
    }
    try {
      return await _client.getLiveWallpaperScreens();
    } catch (_) {
      return const LiveWallpaperScreens();
    }
  }

  /// Applies a legacy static wallpaper request through [applyWallpaper].
  static Future<WallpaperResult> setWallpaper(WallpaperRequest request) async {
    if (!_isAndroid) {
      return _unsupportedResult;
    }

    final structuredRequest = _legacyStaticWallpaperRequest(request);
    final validationError = _validateSource(
      structuredRequest.source,
      label: 'Wallpaper',
    );
    if (validationError != null) {
      return _legacyInvalidInput(validationError);
    }

    final operation = await _runOperation(
      target: request.target,
      operation: 'setting wallpaper',
      call: () => _client.applyWallpaper(structuredRequest),
    );
    return _legacyResultFromOperation(
      operation,
      fallbackMessage: 'Failed to set wallpaper on Android.',
    );
  }

  /// Sets a Material You wallpaper through the legacy Android endpoint.
  static Future<WallpaperResult> setMaterialYouWallpaper(
    MaterialYouWallpaperRequest request,
  ) async {
    if (!_isAndroid) {
      return _unsupportedResult;
    }
    if (!_isHttpsUrl(request.url)) {
      return _legacyInvalidInput(
        'Material You wallpaper URL must be a valid HTTPS URL.',
      );
    }

    return _runLegacyBooleanOperation(
      call: () => _api.setMaterialYouWallpaper(request.url),
      failureMessage: 'Failed to set Material You wallpaper.',
      exceptionMessage:
          'Unexpected exception while setting Material You wallpaper.',
    );
  }

  /// Opens the video live-wallpaper UI for a legacy file-path request.
  ///
  /// The old boolean result meant that Android accepted opening its UI, not
  /// that the user had confirmed a wallpaper. New callers should use
  /// [setVideoWallpaper] and [openLiveWallpaperPreview] to keep those states
  /// distinct.
  @Deprecated(
    'Use setVideoWallpaper and openLiveWallpaperPreview for per-target results.',
  )
  static Future<WallpaperResult> setLiveWallpaper(
    LiveWallpaperRequest request,
  ) async {
    if (!_isAndroid) {
      return _unsupportedResult;
    }

    final structuredRequest = VideoWallpaperRequest(
      source: WallpaperSource.filePath(request.filePath),
      goToHome: request.goToHome,
    );
    final validationError = _validateSource(
      structuredRequest.source,
      label: 'Video wallpaper',
    );
    if (validationError != null) {
      return _legacyInvalidInput(validationError);
    }

    final operation = await _runOperation(
      target: structuredRequest.target,
      operation: 'opening live wallpaper preview',
      call: () => _client.openLiveWallpaperPreview(structuredRequest),
    );
    return _legacyResultFromOperation(
      operation,
      fallbackMessage: 'Failed to open live wallpaper preview.',
      uiOpeningOperation: true,
    );
  }

  /// Opens Android's system wallpaper chooser.
  static Future<WallpaperResult> openWallpaperChooser() async {
    if (!_isAndroid) {
      return _unsupportedResult;
    }
    return _runLegacyBooleanOperation(
      call: _api.openWallpaperChooser,
      failureMessage: 'Failed to open wallpaper chooser.',
      exceptionMessage: 'Unexpected exception while opening wallpaper chooser.',
    );
  }

  /// Downloads a wallpaper to the device's supported media library.
  static Future<WallpaperResult> downloadWallpaper(
    DownloadWallpaperRequest request,
  ) async {
    if (!_isAndroid && !_isIOS) {
      return _unsupportedResult;
    }
    if (!_isHttpsUrl(request.url)) {
      return _legacyInvalidInput('Wallpaper URL must be a valid HTTPS URL.');
    }

    return _runLegacyBooleanOperation(
      call: () => _api.downloadWallpaper(request.url),
      failureMessage: 'Failed to download wallpaper.',
      exceptionMessage: 'Unexpected exception while downloading wallpaper.',
    );
  }

  /// Starts wallpaper rotation with the provided playlist and trigger settings.
  ///
  /// A successful start stops a running daily schedule.
  static Future<WallpaperResult> startWallpaperRotation(
    WallpaperRotationRequest request,
  ) async {
    if (!_isAndroid) {
      return _unsupportedResult;
    }
    final sources = request.sources;
    final count = sources.length;
    if (count == 0) {
      return const WallpaperResult.failure(
        WallpaperError(
          code: WallpaperErrorCode.invalidInput,
          message: 'Rotation sources cannot be empty.',
        ),
      );
    }
    if (count > _maxRotationSources) {
      return const WallpaperResult.failure(
        WallpaperError(
          code: WallpaperErrorCode.invalidInput,
          message:
              'Rotation sources must not exceed $_maxRotationSources entries.',
        ),
      );
    }

    var hasInvalidUrl = false;
    final sourceDataList = List<RotationSourceData?>.filled(count, null);
    for (var i = 0; i < count; i++) {
      final entry = sources[i];
      final raw = entry.source;
      if (_isBlank(raw)) {
        return const WallpaperResult.failure(
          WallpaperError(
            code: WallpaperErrorCode.invalidInput,
            message: 'Rotation source entries cannot be empty.',
          ),
        );
      }
      if (!hasInvalidUrl &&
          entry.sourceType == WallpaperSourceType.url &&
          !_isHttpsUrl(raw)) {
        hasInvalidUrl = true;
      }
      if (!hasInvalidUrl) {
        sourceDataList[i] = RotationSourceData(
          source: raw,
          sourceType: rotationSourceTypeToData(entry.sourceType),
        );
      }
    }
    if (hasInvalidUrl) {
      return const WallpaperResult.failure(
        WallpaperError(
          code: WallpaperErrorCode.invalidInput,
          message: 'Rotation URL sources must be valid HTTPS URLs.',
        ),
      );
    }
    if (request.intervalMinutes < _minRotationIntervalMinutes ||
        request.intervalMinutes > _maxRotationIntervalMinutes) {
      return const WallpaperResult.failure(
        WallpaperError(
          code: WallpaperErrorCode.invalidInput,
          message:
              'Rotation interval must be between $_minRotationIntervalMinutes and $_maxRotationIntervalMinutes minutes.',
        ),
      );
    }
    if (request.triggers.isEmpty) {
      return const WallpaperResult.failure(
        WallpaperError(
          code: WallpaperErrorCode.invalidInput,
          message: 'At least one rotation trigger is required.',
        ),
      );
    }
    // Overnight windows and equal start/end full-day windows are allowed.
    if (request.activeHoursStart < 0 ||
        request.activeHoursStart > 23 ||
        request.activeHoursEnd < 0 ||
        request.activeHoursEnd > 23) {
      return const WallpaperResult.failure(
        WallpaperError(
          code: WallpaperErrorCode.invalidInput,
          message: 'Rotation active hours must be between 0 and 23.',
        ),
      );
    }

    final config = WallpaperRotationConfigData(
      sources: sourceDataList,
      target: wallpaperTargetToData(request.target),
      intervalMinutes: request.intervalMinutes,
      enableIntervalTrigger: request.triggers.contains(
        WallpaperRotationTrigger.interval,
      ),
      enableChargingTrigger: request.triggers.contains(
        WallpaperRotationTrigger.charging,
      ),
      enableTimeOfDayTrigger: request.triggers.contains(
        WallpaperRotationTrigger.timeOfDay,
      ),
      activeHoursStart: request.activeHoursStart,
      activeHoursEnd: request.activeHoursEnd,
      orderType: rotationOrderToData(request.order),
    );
    return _runLegacyBooleanOperation(
      call: () => _api.startWallpaperRotation(config),
      failureMessage: 'Failed to start wallpaper rotation.',
      exceptionMessage:
          'Unexpected exception while starting wallpaper rotation.',
    );
  }

  /// Stops wallpaper rotation and cancels configured background triggers.
  static Future<WallpaperResult> stopWallpaperRotation() async {
    if (!_isAndroid) {
      return _unsupportedResult;
    }
    return _runLegacyBooleanOperation(
      call: _api.stopWallpaperRotation,
      failureMessage: 'Failed to stop wallpaper rotation.',
      exceptionMessage:
          'Unexpected exception while stopping wallpaper rotation.',
    );
  }

  /// Returns the current wallpaper rotation status.
  ///
  /// Off Android this returns a not-running snapshot. If the platform call
  /// throws, it returns the same snapshot with
  /// [WallpaperRotationStatus.lastError] set instead of surfacing the
  /// exception.
  static Future<WallpaperRotationStatus> getWallpaperRotationStatus() async {
    if (!_isAndroid) {
      return _notRunningRotationStatus();
    }

    try {
      final data = await _api.getWallpaperRotationStatus();
      return WallpaperRotationStatus(
        isRunning: data.isRunning == true,
        nextRunEpochMs: data.nextRunEpochMs ?? 0,
        currentIndex: data.currentIndex ?? 0,
        cachedCount: data.cachedCount ?? 0,
        totalCount: data.totalCount ?? 0,
        effectiveIntervalMinutes: data.effectiveIntervalMinutes ?? 0,
        lastError: data.lastError,
      );
    } catch (_) {
      return _notRunningRotationStatus(
        lastError: 'Failed to get wallpaper rotation status.',
      );
    }
  }

  /// Immediately rotates to the next wallpaper in the current playlist.
  static Future<WallpaperResult> rotateWallpaperNow() async {
    if (!_isAndroid) {
      return _unsupportedResult;
    }
    return _runLegacyBooleanOperation(
      call: _api.rotateWallpaperNow,
      failureMessage: 'Failed to rotate wallpaper now.',
      exceptionMessage: 'Unexpected exception while rotating wallpaper now.',
    );
  }

  /// Starts a daily schedule: each entry's wallpaper applies from its minute
  /// of the day up to the next entry's minute, on the local clock.
  ///
  /// Android caches every source first and refuses the request when one
  /// fails, so a running schedule or rotation stays as it was. Then it applies
  /// the entry that owns the current time, stops any rotation, and arms one
  /// inexact alarm for the next entry. The alarm can arrive some minutes late
  /// under Doze. A reboot, a clock change, a time zone change, and an app
  /// update apply the current entry and arm the alarm again.
  ///
  /// Starting rotation with [startWallpaperRotation] stops a daily schedule.
  static Future<WallpaperResult> startDailySchedule(
    DailyScheduleRequest request,
  ) async {
    if (!_isAndroid) {
      return _unsupportedResult;
    }
    final entries = request.entries;
    final count = entries.length;
    if (count < 2 || count > _maxRotationSources) {
      return const WallpaperResult.failure(
        WallpaperError(
          code: WallpaperErrorCode.invalidInput,
          message: 'A daily schedule needs 2 to $_maxRotationSources entries.',
        ),
      );
    }

    // Single pass: validate minute range, O(1) duplicate minute bitset (1440 bits),
    // blank source, and HTTPS URL while building the Pigeon entry list.
    final seenMinutes = Uint8List(180); // 180 * 8 = 1440 minutes
    final entryDataList = List<DailyScheduleEntryData?>.filled(count, null);
    // Preserves error precedence: 2=duplicate, 3=blank, 4=invalidUrl (range returns immediately).
    var errorPriority = 0;
    for (var i = 0; i < count; i++) {
      final entry = entries[i];
      final minute = entry.minuteOfDay;
      if (minute < 0 || minute > 1439) {
        return const WallpaperResult.failure(
          WallpaperError(
            code: WallpaperErrorCode.invalidInput,
            message: 'Daily schedule minutes must be between 0 and 1439.',
          ),
        );
      }
      final byteIndex = minute >> 3;
      final bitMask = 1 << (minute & 7);
      if ((seenMinutes[byteIndex] & bitMask) != 0) {
        if (errorPriority == 0 || errorPriority > 2) {
          errorPriority = 2;
        }
      } else {
        seenMinutes[byteIndex] |= bitMask;
      }
      final raw = entry.source.source;
      if (errorPriority == 0 || errorPriority > 3) {
        if (_isBlank(raw)) {
          errorPriority = 3;
        } else if (errorPriority == 0 &&
            entry.source.sourceType == WallpaperSourceType.url &&
            !_isHttpsUrl(raw)) {
          errorPriority = 4;
        }
      }
      if (errorPriority == 0) {
        entryDataList[i] = DailyScheduleEntryData(
          minuteOfDay: minute,
          source: RotationSourceData(
            source: raw,
            sourceType: rotationSourceTypeToData(entry.source.sourceType),
          ),
        );
      }
    }
    if (errorPriority != 0) {
      final message = switch (errorPriority) {
        2 => 'Each daily schedule entry needs a different minute.',
        3 => 'Daily schedule sources cannot be empty.',
        _ => 'Daily schedule URL sources must be valid HTTPS URLs.',
      };
      return WallpaperResult.failure(
        WallpaperError(code: WallpaperErrorCode.invalidInput, message: message),
      );
    }

    final data = DailyScheduleRequestData(
      entries: entryDataList,
      target: wallpaperTargetToData(request.target),
    );
    return _runLegacyBooleanOperation(
      call: () => _api.startDailySchedule(data),
      failureMessage: 'Failed to start the daily schedule.',
      exceptionMessage:
          'Unexpected exception while starting the daily schedule.',
    );
  }

  /// Stops the daily schedule, cancels its alarm, and deletes its cache.
  static Future<WallpaperResult> stopDailySchedule() async {
    if (!_isAndroid) {
      return _unsupportedResult;
    }
    return _runLegacyBooleanOperation(
      call: _api.stopDailySchedule,
      failureMessage: 'Failed to stop the daily schedule.',
      exceptionMessage:
          'Unexpected exception while stopping the daily schedule.',
    );
  }

  /// Applies the entry that owns the current local time, unless it is
  /// already the last entry applied, and arms the alarm again.
  ///
  /// Call it when the app opens. It also re-arms an alarm that a force stop
  /// removed.
  static Future<DailyScheduleApplyResult> applyCurrentScheduleEntry() async {
    if (!_isAndroid) {
      return const DailyScheduleApplyResult(
        outcome: DailyScheduleApplyOutcome.unsupported,
      );
    }
    try {
      final data = await _api.applyCurrentScheduleEntry();
      return DailyScheduleApplyResult(
        outcome: switch (data.outcome) {
          DailyScheduleApplyOutcomeData.applied =>
            DailyScheduleApplyOutcome.applied,
          DailyScheduleApplyOutcomeData.alreadyCurrent =>
            DailyScheduleApplyOutcome.alreadyCurrent,
          DailyScheduleApplyOutcomeData.notRunning =>
            DailyScheduleApplyOutcome.notRunning,
          DailyScheduleApplyOutcomeData.failed ||
          null => DailyScheduleApplyOutcome.failed,
        },
        entryIndex: data.entryIndex,
      );
    } catch (_) {
      return const DailyScheduleApplyResult(
        outcome: DailyScheduleApplyOutcome.failed,
      );
    }
  }

  /// Returns which schedule runs, the entry that owns the current time, and
  /// when the next switch is due.
  ///
  /// Off Android this returns [WallpaperScheduleMode.none]. If the platform
  /// call throws, it returns the same snapshot with
  /// [DailyScheduleStatus.lastError] set.
  static Future<DailyScheduleStatus> getDailyScheduleStatus() async {
    const none = DailyScheduleStatus(
      mode: WallpaperScheduleMode.none,
      entryCount: 0,
      nextSwitchEpochMs: 0,
    );
    if (!_isAndroid) {
      return none;
    }
    try {
      final data = await _api.getDailyScheduleStatus();
      return DailyScheduleStatus(
        mode: switch (data.mode) {
          WallpaperScheduleModeData.rotation => WallpaperScheduleMode.rotation,
          WallpaperScheduleModeData.dailySchedule =>
            WallpaperScheduleMode.dailySchedule,
          WallpaperScheduleModeData.none || null => WallpaperScheduleMode.none,
        },
        entryCount: data.entryCount ?? 0,
        nextSwitchEpochMs: data.nextSwitchEpochMs ?? 0,
        currentEntryIndex: data.currentEntryIndex,
        lastAppliedEntryIndex: data.lastAppliedEntryIndex,
        lastError: data.lastError,
      );
    } catch (_) {
      return const DailyScheduleStatus(
        mode: WallpaperScheduleMode.none,
        entryCount: 0,
        nextSwitchEpochMs: 0,
        lastError: 'Failed to get the daily schedule status.',
      );
    }
  }

  static Future<WallpaperOperationResult> _runOperation({
    required WallpaperTarget target,
    required String operation,
    required Future<WallpaperOperationResult> Function() call,
  }) async {
    try {
      return await call();
    } catch (error) {
      return _localResult(
        target,
        status: WallpaperOperationStatus.failed,
        targetStatus: WallpaperTargetStatus.failed,
        errorCode: 'unknown',
        errorMessage: 'Unexpected exception while $operation.',
        errorDetails: error.toString(),
      );
    }
  }

  /// Runs a legacy boolean host call, mapping its outcome to [WallpaperResult].
  static Future<WallpaperResult> _runLegacyBooleanOperation({
    required Future<bool> Function() call,
    required String failureMessage,
    required String exceptionMessage,
  }) async {
    try {
      final success = await call();
      return success
          ? const WallpaperResult.success()
          : WallpaperResult.failure(
              WallpaperError(
                code: WallpaperErrorCode.platformFailure,
                message: failureMessage,
              ),
            );
    } catch (error) {
      return WallpaperResult.failure(
        WallpaperError(
          code: WallpaperErrorCode.unknown,
          message: exceptionMessage,
          details: error,
        ),
      );
    }
  }

  static WallpaperOperationResult _unsupportedOperation(
    WallpaperTarget target,
  ) {
    return _localResult(
      target,
      status: WallpaperOperationStatus.unsupported,
      targetStatus: WallpaperTargetStatus.unsupported,
      errorCode: 'unsupported',
      errorMessage: 'This operation is not supported on this platform.',
    );
  }

  static WallpaperOperationResult _invalidOperation(
    WallpaperTarget target,
    String message,
  ) {
    return _localResult(
      target,
      status: WallpaperOperationStatus.failed,
      targetStatus: WallpaperTargetStatus.failed,
      errorCode: 'invalid-input',
      errorMessage: message,
    );
  }

  /// Builds a result decided in Dart with the same per-target shape Android
  /// reports: every requested target carries the outcome.
  static WallpaperOperationResult _localResult(
    WallpaperTarget target, {
    required WallpaperOperationStatus status,
    required WallpaperTargetStatus targetStatus,
    required String errorCode,
    required String errorMessage,
    String? errorDetails,
  }) {
    final targetResult = WallpaperTargetResult(
      status: targetStatus,
      errorCode: errorCode,
      errorMessage: errorMessage,
      errorDetails: errorDetails,
    );
    return WallpaperOperationResult(
      status: status,
      requestedTarget: target,
      home: target == WallpaperTarget.lock ? null : targetResult,
      lock: target == WallpaperTarget.home ? null : targetResult,
      errorCode: errorCode,
      errorMessage: errorMessage,
      errorDetails: errorDetails,
    );
  }

  static WallpaperResult _legacyInvalidInput(String message) {
    return WallpaperResult.failure(
      WallpaperError(code: WallpaperErrorCode.invalidInput, message: message),
    );
  }

  static StaticWallpaperRequest _legacyStaticWallpaperRequest(
    WallpaperRequest request,
  ) {
    final source = switch (request.sourceType) {
      WallpaperSourceType.url => WallpaperSource.url(request.source),
      WallpaperSourceType.file => WallpaperSource.filePath(request.source),
    };
    return StaticWallpaperRequest(
      source: source,
      target: request.target,
      goToHome: request.goToHome,
    );
  }

  static String? _validateOpenGlWallpaperRequest(
    OpenGlLiveWallpaperRequest request,
  ) {
    final shader = request.fragmentShader;
    if (_isBlank(shader)) {
      return 'Fragment shader cannot be empty.';
    }
    if (_exceedsUtf8Bytes(shader, _maxFragmentShaderBytes)) {
      return 'Fragment shader must not exceed $_maxFragmentShaderBytes UTF-8 bytes.';
    }
    if (request.frameRate < 1 || request.frameRate > 60) {
      return 'Frame rate must be between 1 and 60.';
    }
    final contentTag = request.contentTag;
    if (contentTag != null && contentTag.length > _maxContentTagLength) {
      return 'A content tag must be at most $_maxContentTagLength characters.';
    }
    if (request.textures.length > _maxOpenGlTextures) {
      return 'At most $_maxOpenGlTextures textures may be supplied.';
    }

    for (var index = 0; index < request.textures.length; index++) {
      final validationError = _validateSource(
        request.textures[index],
        label: 'Texture $index',
        maxBytes: _maxOpenGlTextureBytes,
      );
      if (validationError != null) {
        return validationError;
      }
    }
    return null;
  }

  static bool _exceedsUtf8Bytes(String value, int maxBytes) {
    final len = value.length;
    if (len > maxBytes) {
      return true;
    }
    if (len * 3 <= maxBytes) {
      return false;
    }
    final maxExtra = maxBytes - len;
    var extra = 0;
    var i = 0;
    final fastLimit = len - 3;
    while (i < fastLimit) {
      if ((value.codeUnitAt(i) |
              value.codeUnitAt(i + 1) |
              value.codeUnitAt(i + 2) |
              value.codeUnitAt(i + 3)) <=
          0x7f) {
        i += 4;
        continue;
      }
      final unit = value.codeUnitAt(i);
      if (unit <= 0x7f) {
        i += 1;
        continue;
      }
      if (unit <= 0x7ff) {
        extra += 1;
      } else if (unit >= 0xd800 &&
          unit <= 0xdbff &&
          (value.codeUnitAt(i + 1) & 0xfc00) == 0xdc00) {
        // Surrogate pair: 2 UTF-16 code units -> 4 UTF-8 bytes (+2 over len).
        extra += 2;
        i += 1;
      } else {
        extra += 2;
      }
      if (extra > maxExtra) {
        return true;
      }
      i += 1;
    }
    while (i < len) {
      final unit = value.codeUnitAt(i);
      if (unit > 0x7f) {
        if (unit <= 0x7ff) {
          extra += 1;
        } else if (unit >= 0xd800 &&
            unit <= 0xdbff &&
            i + 1 < len &&
            (value.codeUnitAt(i + 1) & 0xfc00) == 0xdc00) {
          extra += 2;
          i += 1;
        } else {
          extra += 2;
        }
        if (extra > maxExtra) {
          return true;
        }
      }
      i += 1;
    }
    return false;
  }

  /// Mirrors Android's `video-scale-unsupported` result without a platform call.
  static WallpaperOperationResult? _unsupportedVideoScale(
    VideoWallpaperRequest request,
  ) {
    if (request.scaleMode == WallpaperScaleMode.centerCrop ||
        request.scaleMode == WallpaperScaleMode.fitCenter) {
      return null;
    }
    return _localResult(
      request.target,
      status: WallpaperOperationStatus.unsupported,
      targetStatus: WallpaperTargetStatus.unsupported,
      errorCode: 'video-scale-unsupported',
      errorMessage:
          'Video live wallpapers support only centerCrop and fitCenter scaling.',
    );
  }

  static String? _validateVideoWallpaperRequest(VideoWallpaperRequest request) {
    return _validateSource(
      request.source,
      label: 'Video wallpaper',
      maxBytes: _maxVideoSourceBytes,
    );
  }

  static String? _validateSource(
    WallpaperSource source, {
    required String label,
    int maxBytes = _maxSourceBytes,
  }) {
    final url = source.url;
    final filePath = source.filePath;
    final contentUri = source.contentUri;
    final byteLength = source.byteLength;
    final valueCount =
        (url != null ? 1 : 0) +
        (filePath != null ? 1 : 0) +
        (contentUri != null ? 1 : 0) +
        (byteLength != null ? 1 : 0);
    if (valueCount != 1) {
      return '$label source must contain exactly one value.';
    }

    if (url != null) {
      return _isHttpsUrl(url) ? null : '$label URL must be a valid HTTPS URL.';
    }
    if (filePath != null) {
      return !_isBlank(filePath) ? null : '$label file path cannot be empty.';
    }
    if (contentUri != null) {
      return _isContentUri(contentUri)
          ? null
          : '$label content URI must be a valid content:// URI.';
    }
    if (byteLength == null || byteLength == 0) {
      return '$label bytes cannot be empty.';
    }
    if (byteLength > maxBytes) {
      return '$label bytes must not exceed $maxBytes bytes.';
    }
    return null;
  }

  static bool _isDartWhitespace(int c) {
    if (c <= 0x20) {
      return c == 0x20 || (c >= 0x09 && c <= 0x0d);
    }
    if (c < 0x85) {
      return false;
    }
    return c == 0x85 ||
        c == 0xa0 ||
        c == 0x1680 ||
        (c >= 0x2000 && c <= 0x200a) ||
        c == 0x2028 ||
        c == 0x2029 ||
        c == 0x202f ||
        c == 0x205f ||
        c == 0x3000 ||
        c == 0xfeff;
  }

  static bool _isBlank(String value) {
    final len = value.length;
    for (var i = 0; i < len; i++) {
      if (!_isDartWhitespace(value.codeUnitAt(i))) {
        return false;
      }
    }
    return true;
  }

  // Matches Unicode C1 controls (\u0080-\u009F) and all Unicode General
  // Category Z separators (\p{Z}).
  static bool _isInvalidNonAsciiCodeUnit(int c) {
    if (c <= 0x9f) {
      return true;
    }
    if (c == 0xa0 || c == 0x1680 || c == 0x3000) {
      return true;
    }
    if (c >= 0x2000 && c <= 0x205f) {
      return c <= 0x200a ||
          c == 0x2028 ||
          c == 0x2029 ||
          c == 0x202f ||
          c == 0x205f;
    }
    return false;
  }

  static bool _isHttpsUrl(String value) {
    final len = value.length;
    if (len <= 8) {
      return false;
    }
    // Scheme must be case-insensitive "https://" with no leading whitespace.
    if ((value.codeUnitAt(0) | 0x20) != 0x68 || // h
        (value.codeUnitAt(1) | 0x20) != 0x74 || // t
        (value.codeUnitAt(2) | 0x20) != 0x74 || // t
        (value.codeUnitAt(3) | 0x20) != 0x70 || // p
        (value.codeUnitAt(4) | 0x20) != 0x73 || // s
        value.codeUnitAt(5) != 0x3a || // :
        value.codeUnitAt(6) != 0x2f || // /
        value.codeUnitAt(7) != 0x2f) {
      // /
      return false;
    }
    // Reject trailing BOM (String.trim() trims \uFEFF even though it's not \p{Z}).
    if (value.codeUnitAt(len - 1) == 0xfeff) {
      return false;
    }

    final flags = _asciiFlags;
    var i = 8;
    var section = 0; // 0=authority, 1=path, 2=query, 3=fragment
    var needsUriParse = false;
    var inPort = false;
    var port = 0;
    var portDigits = 0;
    var hostLen = 0;

    if (value.codeUnitAt(i) == 0x5b) {
      // IPv6 literal authority: delegate exact syntax check to Uri.parse after
      // enforcing our raw host/path/character rules in this single pass.
      needsUriParse = true;
      i += 1;
      var closed = false;
      while (i < len) {
        final c = value.codeUnitAt(i);
        if (c == 0x5d) {
          closed = true;
          i += 1;
          break;
        }
        if (c < 128) {
          if ((flags[c] & _flagForbidden) != 0 ||
              c == 0x2f || // /
              c == 0x3f || // ?
              c == 0x23 || // #
              c == 0x40 || // @
              c == 0x25 || // %
              c == 0x5b) {
            // [
            return false;
          }
        } else if (_isInvalidNonAsciiCodeUnit(c)) {
          return false;
        }
        hostLen += 1;
        i += 1;
      }
      if (!closed || hostLen == 0) {
        return false;
      }
      if (i < len) {
        final next = value.codeUnitAt(i);
        if (next == 0x3a) {
          inPort = true;
          i += 1;
        } else if (next == 0x2f) {
          section = 1;
          i += 1;
        } else if (next == 0x3f) {
          section = 2;
          i += 1;
        } else if (next == 0x23) {
          section = 3;
          i += 1;
        } else {
          return false;
        }
      }
    }

    // Remaining authority (hostname + optional port, or IPv6 optional port).
    if (section == 0) {
      while (i < len) {
        final c = value.codeUnitAt(i);
        if (c == 0x2f) {
          section = 1;
          i += 1;
          break;
        }
        if (c == 0x3f) {
          section = 2;
          i += 1;
          break;
        }
        if (c == 0x23) {
          section = 3;
          i += 1;
          break;
        }
        if (c < 128) {
          final f = flags[c];
          if ((f & _flagForbidden) != 0 ||
              c == 0x40 || // @
              c == 0x5b || // [
              c == 0x5d) {
            // ]
            return false;
          }
          if (inPort) {
            if (c < 0x30 || c > 0x39) {
              return false;
            }
            portDigits += 1;
            port = port * 10 + (c - 0x30);
            if (port > 65535) {
              return false;
            }
          } else if (c == 0x3a) {
            inPort = true;
          } else if (c == 0x25) {
            return false;
          } else {
            hostLen += 1;
            if ((f & _flagHost) == 0) {
              needsUriParse = true;
            }
          }
        } else {
          if (_isInvalidNonAsciiCodeUnit(c) || inPort) {
            return false;
          }
          hostLen += 1;
          needsUriParse = true;
        }
        i += 1;
      }
      if (hostLen == 0) {
        return false;
      }
      if (inPort) {
        if (portDigits > 0) {
          if (port == 0 || port > 65535) {
            return false;
          }
        } else {
          needsUriParse = true;
        }
      }
    }

    // Path (section 1), query (section 2), and fragment (section 3).
    while (i < len) {
      final c = value.codeUnitAt(i);
      if (c < 128) {
        if ((flags[c] & _flagForbidden) != 0) {
          return false;
        }
        if (c == 0x25) {
          if (i + 2 >= len) {
            return false;
          }
          final h1 = value.codeUnitAt(i + 1);
          final h2 = value.codeUnitAt(i + 2);
          if (h1 >= 128 ||
              h2 >= 128 ||
              (flags[h1] & _flagHex) == 0 ||
              (flags[h2] & _flagHex) == 0) {
            return false;
          }
          i += 3;
          continue;
        }
        if (section == 1) {
          if (c == 0x5b || c == 0x5d) {
            return false;
          }
          if (c == 0x3f) {
            section = 2;
          } else if (c == 0x23) {
            section = 3;
          }
        } else if (section == 2) {
          if (c == 0x23) {
            section = 3;
          }
        } else if (c == 0x23) {
          // A second '#' is rejected by java.net.URI.
          return false;
        }
      } else if (_isInvalidNonAsciiCodeUnit(c)) {
        return false;
      }
      i += 1;
    }

    if (!needsUriParse) {
      return true;
    }

    try {
      final uri = Uri.parse(value);
      // Not Uri.isAbsolute: it is false for any URI with a fragment, which
      // HTTP clients never send.
      return uri.isScheme('https') &&
          uri.hasAuthority &&
          uri.host.isNotEmpty &&
          (!uri.hasPort || (uri.port > 0 && uri.port <= 65535));
    } on FormatException {
      return false;
    }
  }

  static bool _isContentUri(String value) {
    final trimmed = value.trim();
    if (trimmed.isEmpty || trimmed != value) {
      return false;
    }
    final uri = Uri.tryParse(value);
    return uri != null &&
        uri.scheme.toLowerCase() == 'content' &&
        uri.host.isNotEmpty;
  }

  static WallpaperResult _legacyResultFromOperation(
    WallpaperOperationResult operation, {
    required String fallbackMessage,
    bool uiOpeningOperation = false,
  }) {
    if (_isLegacySuccess(operation, uiOpeningOperation: uiOpeningOperation)) {
      return const WallpaperResult.success();
    }

    return WallpaperResult.failure(
      WallpaperError(
        code: _legacyErrorCodeFor(operation),
        message: operation.errorMessage ?? fallbackMessage,
        details: operation.errorDetails ?? operation.errorCode,
      ),
    );
  }

  /// Maps a native error code to a legacy [WallpaperErrorCode]: `unsupported`
  /// and `not-implemented` become [WallpaperErrorCode.unsupported]; any
  /// `invalid-*` code becomes [WallpaperErrorCode.invalidInput]; anything
  /// else defaults to [WallpaperErrorCode.platformFailure].
  static WallpaperErrorCode _legacyErrorCodeFor(
    WallpaperOperationResult operation,
  ) {
    final errorCode = operation.errorCode?.toLowerCase();
    if (operation.status == WallpaperOperationStatus.unsupported ||
        errorCode == 'unsupported' ||
        errorCode == 'not-implemented') {
      return WallpaperErrorCode.unsupported;
    }
    if (errorCode == 'unknown') {
      return WallpaperErrorCode.unknown;
    }
    if (errorCode?.startsWith('invalid-') == true) {
      return WallpaperErrorCode.invalidInput;
    }
    return WallpaperErrorCode.platformFailure;
  }

  /// Only `applied` (with every requested target applied), `previewOpened`,
  /// and `awaitingUserConfirmation` (for UI-opening operations) count as
  /// success under the legacy boolean contract.
  static bool _isLegacySuccess(
    WallpaperOperationResult operation, {
    required bool uiOpeningOperation,
  }) {
    switch (operation.status) {
      case WallpaperOperationStatus.applied:
        return hasAppliedEveryRequestedTarget(
          operation.requestedTarget,
          operation.home,
          operation.lock,
        );
      case WallpaperOperationStatus.previewOpened:
      case WallpaperOperationStatus.awaitingUserConfirmation:
        return uiOpeningOperation;
      case WallpaperOperationStatus.cancelled:
      case WallpaperOperationStatus.failed:
      case WallpaperOperationStatus.unsupported:
      case WallpaperOperationStatus.foregroundRequired:
        return false;
    }
  }
}
