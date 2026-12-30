import 'dart:convert';

import 'package:async_wallpaper/async_wallpaper.dart';
import 'package:async_wallpaper/pigeon_impl_api.dart';
import 'package:async_wallpaper/src/wallpaper_client.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter_test/flutter_test.dart';

class _NoopWallpaperClient implements WallpaperClient {
  @override
  Future<WallpaperCapabilities> getCapabilities() async =>
      const WallpaperCapabilities(supportsStaticWallpaper: true);

  @override
  Future<WallpaperOperationResult> applyWallpaper(
    StaticWallpaperRequest request,
  ) async {
    wallpaperSourceToData(request.source);
    return const WallpaperOperationResult(
      status: WallpaperOperationStatus.applied,
      requestedTarget: WallpaperTarget.home,
      home: WallpaperTargetResult(status: WallpaperTargetStatus.applied),
    );
  }

  @override
  Future<WallpaperOperationResult> prepareVideoWallpaper(
    VideoWallpaperRequest request,
  ) async => const WallpaperOperationResult(
    status: WallpaperOperationStatus.awaitingUserConfirmation,
    requestedTarget: WallpaperTarget.both,
  );

  @override
  Future<WallpaperOperationResult> openLiveWallpaperPreview(
    VideoWallpaperRequest request,
  ) async => const WallpaperOperationResult(
    status: WallpaperOperationStatus.previewOpened,
    requestedTarget: WallpaperTarget.both,
  );

  @override
  Future<WallpaperOperationResult> applyOpenGlWallpaper(
    OpenGlLiveWallpaperRequest request,
  ) async => const WallpaperOperationResult(
    status: WallpaperOperationStatus.previewOpened,
    requestedTarget: WallpaperTarget.both,
  );

  @override
  Future<LiveWallpaperScreens> getLiveWallpaperScreens() async =>
      const LiveWallpaperScreens();
}

class _StubWallpaperApi extends WallpaperApi {
  @override
  Future<OperationResultData> applyWallpaper(
    StaticWallpaperRequestData request,
  ) async {
    return OperationResultData(
      status: OperationStatusData.applied,
      requestedTarget: WallpaperTargetData.home,
      home: TargetResultData(status: TargetStatusData.applied),
    );
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  test('Dart layer performance benchmark', () async {
    debugDefaultTargetPlatformOverride = TargetPlatform.android;
    // ignore: invalid_use_of_visible_for_testing_member
    AsyncWallpaper.debugSetClient(_NoopWallpaperClient());

    final codec = WallpaperApi.pigeonChannelCodec;
    final messenger =
        TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
    void mockChannel(String name, Object? value) {
      messenger.setMockMessageHandler(name, (ByteData? _) async {
        return codec.encodeMessage(<Object?>[value]);
      });
    }

    mockChannel(
      'dev.flutter.pigeon.async_wallpaper.WallpaperApi.startWallpaperRotation',
      true,
    );
    mockChannel(
      'dev.flutter.pigeon.async_wallpaper.WallpaperApi.startDailySchedule',
      true,
    );
    mockChannel(
      'dev.flutter.pigeon.async_wallpaper.WallpaperApi.checkMaterialYouSupport',
      MaterialYouSupportData(
        isSupported: true,
        androidVersion: '15',
        sdkInt: 35,
      ),
    );
    mockChannel(
      'dev.flutter.pigeon.async_wallpaper.WallpaperApi.getPlatformVersion',
      'Android 15',
    );
    mockChannel(
      'dev.flutter.pigeon.async_wallpaper.WallpaperApi.prewarmWallpaper',
      true,
    );

    final urls100 = List<WallpaperRotationSource>.generate(
      100,
      (i) => WallpaperRotationSource(
        sourceType: WallpaperSourceType.url,
        source:
            'https://cdn.example.com/wallpapers/collection-2026/ultra_hd_$i.jpg?w=3840&q=95#hero',
      ),
    );
    final dedupUrls100 = List<WallpaperRotationSource>.generate(
      100,
      (i) => WallpaperRotationSource(
        sourceType: WallpaperSourceType.url,
        source:
            'https://cdn.example.com/wallpapers/collection-2026/ultra_hd_${i % 10}.jpg?w=3840&q=95#hero',
      ),
    );
    final dailyEntries100 = List<DailyScheduleEntry>.generate(
      100,
      (i) => DailyScheduleEntry(minuteOfDay: i * 14, source: urls100[i]),
    );
    final shader60Kb =
        'precision mediump float;\n${'// padding line for shader benchmark 0123456789\n' * 1200}void main(){gl_FragColor=vec4(1.0);}\n';
    final payload16Mb = Uint8List(16 * 1024 * 1024);
    for (var i = 0; i < payload16Mb.length; i += 4096) {
      payload16Mb[i] = (i & 0xFF);
    }

    Future<double> benchUs(
      int iterations,
      int warmup,
      Future<void> Function() body,
    ) async {
      for (var i = 0; i < warmup; i++) {
        await body();
      }
      final sw = Stopwatch()..start();
      for (var i = 0; i < iterations; i++) {
        await body();
      }
      sw.stop();
      return sw.elapsedMicroseconds / iterations;
    }

    final results = <String, double>{};

    results['dart_rotation_100_urls_validate_us'] = await benchUs(
      50,
      5,
      () async {
        final r = await AsyncWallpaper.startWallpaperRotation(
          WallpaperRotationRequest(
            sources: urls100,
            target: WallpaperTarget.home,
            intervalMinutes: 60,
          ),
        );
        expect(r.isSuccess, isTrue);
      },
    );

    results['dart_daily_schedule_100_urls_validate_us'] = await benchUs(
      50,
      5,
      () async {
        final r = await AsyncWallpaper.startDailySchedule(
          DailyScheduleRequest(
            entries: dailyEntries100,
            target: WallpaperTarget.home,
          ),
        );
        expect(r.isSuccess, isTrue);
      },
    );

    results['dart_opengl_60kb_shader_validate_us'] = await benchUs(
      200,
      10,
      () async {
        final r = await AsyncWallpaper.setOpenGlLiveWallpaper(
          OpenGlLiveWallpaperRequest(fragmentShader: shader60Kb),
        );
        expect(r.status, WallpaperOperationStatus.previewOpened);
      },
    );

    final source16Mb = WallpaperSource.bytes(payload16Mb);
    results['dart_source_bytes_16mb_to_pigeon_us'] = await benchUs(
      30,
      3,
      () async {
        final r = await AsyncWallpaper.applyWallpaper(
          StaticWallpaperRequest(
            source: source16Mb,
            target: WallpaperTarget.home,
          ),
        );
        expect(r.status, WallpaperOperationStatus.applied);
      },
    );

    // Production PigeonWallpaperClient zero-copy wire path
    // ignore: invalid_use_of_visible_for_testing_member
    AsyncWallpaper.debugSetClient(
      PigeonWallpaperClient(api: _StubWallpaperApi()),
    );
    results['dart_pigeon_client_bytes_16mb_us'] = await benchUs(
      100,
      10,
      () async {
        final r = await AsyncWallpaper.applyWallpaper(
          StaticWallpaperRequest(
            source: source16Mb,
            target: WallpaperTarget.home,
          ),
        );
        expect(r.status, WallpaperOperationStatus.applied);
      },
    );
    // ignore: invalid_use_of_visible_for_testing_member
    AsyncWallpaper.debugSetClient(_NoopWallpaperClient());

    results['dart_material_you_support_warm_us'] = await benchUs(
      500,
      20,
      () async {
        final s = await AsyncWallpaper.checkMaterialYouSupport();
        expect(s.isSupported, isTrue);
      },
    );

    results['dart_source_bytes_16mb_construct_us'] = await benchUs(
      10,
      2,
      () async {
        final s = WallpaperSource.bytes(payload16Mb);
        expect(s.byteLength, payload16Mb.length);
      },
    );

    results['dart_platform_version_warm_us'] = await benchUs(500, 20, () async {
      final v = await AsyncWallpaper.platformVersion;
      expect(v, 'Android 15');
    });

    results['dart_rotation_100_dedup_urls_validate_us'] = await benchUs(
      50,
      5,
      () async {
        final r = await AsyncWallpaper.startWallpaperRotation(
          WallpaperRotationRequest(
            sources: dedupUrls100,
            target: WallpaperTarget.home,
            intervalMinutes: 60,
          ),
        );
        expect(r.isSuccess, isTrue);
      },
    );

    const contentUriReq = StaticWallpaperRequest(
      source: WallpaperSource.contentUri(
        'content://media/external/images/media/12345',
      ),
      target: WallpaperTarget.home,
    );
    results['dart_content_uri_100_validate_us'] = await benchUs(
      20,
      5,
      () async {
        for (var i = 0; i < 100; i++) {
          final r = await AsyncWallpaper.applyWallpaper(contentUriReq);
          expect(r.status, WallpaperOperationStatus.applied);
        }
      },
    );

    results['dart_opengl_60kb_shader_repeat_us'] = await benchUs(
      500,
      20,
      () async {
        final r = await AsyncWallpaper.setOpenGlLiveWallpaper(
          OpenGlLiveWallpaperRequest(fragmentShader: shader60Kb),
        );
        expect(r.status, WallpaperOperationStatus.previewOpened);
      },
    );

    results['dart_source_bytes_view_16mb_construct_us'] = await benchUs(
      500,
      20,
      () async {
        final s = WallpaperSource.bytesView(payload16Mb);
        expect(s.byteLength, payload16Mb.length);
      },
    );

    const prewarmReq = StaticWallpaperRequest(
      source: WallpaperSource.url(
        'https://cdn.example.com/wallpapers/collection-2026/prewarm_4k.jpg',
      ),
      target: WallpaperTarget.home,
    );
    results['dart_prewarm_wallpaper_us'] = await benchUs(200, 10, () async {
      final ok = await AsyncWallpaper.prewarmWallpaper(prewarmReq);
      expect(ok, isTrue);
    });

    // ignore: avoid_print
    print('DART_BENCHMARK_JSON=${jsonEncode(results)}');
    for (final entry in results.entries) {
      // ignore: avoid_print
      print('${entry.key.padRight(46)} ${entry.value.toStringAsFixed(2)} us');
    }

    // ignore: invalid_use_of_visible_for_testing_member
    AsyncWallpaper.debugResetClient();
    debugDefaultTargetPlatformOverride = null;
  });
}
