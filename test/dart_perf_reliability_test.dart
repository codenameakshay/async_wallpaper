import 'dart:async';

import 'package:async_wallpaper/async_wallpaper.dart';
import 'package:async_wallpaper/pigeon_impl_api.dart';
import 'package:async_wallpaper/src/wallpaper_client.dart';
import 'package:flutter/foundation.dart';
import 'package:flutter/services.dart';
import 'package:flutter_test/flutter_test.dart';

const _codec = WallpaperApi.pigeonChannelCodec;

void _mockHostMethod(
  String method,
  Future<ByteData?> Function(ByteData? message) handler,
) {
  final messenger =
      TestDefaultBinaryMessengerBinding.instance.defaultBinaryMessenger;
  final channel = 'dev.flutter.pigeon.async_wallpaper.WallpaperApi.$method';
  messenger.setMockMessageHandler(channel, handler);
  addTearDown(() => messenger.setMockMessageHandler(channel, null));
}

class _CapturingApplyApi extends WallpaperApi {
  Uint8List? receivedBytes;

  @override
  Future<OperationResultData> applyWallpaper(
    StaticWallpaperRequestData request,
  ) async {
    receivedBytes = request.source?.bytes;
    return OperationResultData(
      status: OperationStatusData.applied,
      requestedTarget: request.target,
      home: TargetResultData(status: TargetStatusData.applied),
    );
  }
}

void main() {
  TestWidgetsFlutterBinding.ensureInitialized();

  tearDown(() {
    AsyncWallpaper.debugResetClient();
    debugDefaultTargetPlatformOverride = null;
  });

  group('WallpaperSource.bytesView', () {
    test('constructs without copying while preserving defensive getter', () {
      final raw = Uint8List.fromList(<int>[10, 20, 30, 40]);
      final source = WallpaperSource.bytesView(raw);

      expect(source.byteLength, 4);
      final readCopy = source.bytes!;
      expect(readCopy, raw);
      readCopy[0] = 99;
      expect(raw[0], 10);
      expect(source.bytes, Uint8List.fromList(<int>[10, 20, 30, 40]));
    });

    test('forwards an unmodifiable zero-copy view over Pigeon wire', () async {
      debugDefaultTargetPlatformOverride = TargetPlatform.android;
      final api = _CapturingApplyApi();
      AsyncWallpaper.debugSetClient(PigeonWallpaperClient(api: api));
      final raw = Uint8List.fromList(<int>[1, 2, 3, 4]);

      final result = await AsyncWallpaper.applyWallpaper(
        StaticWallpaperRequest(
          source: WallpaperSource.bytesView(raw),
          target: WallpaperTarget.home,
        ),
      );

      expect(result.status, WallpaperOperationStatus.applied);
      expect(api.receivedBytes, raw);
      expect(() => api.receivedBytes![0] = 7, throwsUnsupportedError);
    });
  });

  group('AsyncWallpaper.prewarmWallpaper', () {
    test(
      'returns false off Android without invoking the host channel',
      () async {
        debugDefaultTargetPlatformOverride = TargetPlatform.iOS;
        var calls = 0;
        _mockHostMethod('prewarmWallpaper', (_) async {
          calls += 1;
          return _codec.encodeMessage(<Object?>[true]);
        });

        final ok = await AsyncWallpaper.prewarmWallpaper(
          const StaticWallpaperRequest(
            source: WallpaperSource.url('https://example.com/wall.jpg'),
            target: WallpaperTarget.home,
          ),
        );

        expect(ok, isFalse);
        expect(calls, 0);
      },
    );

    test('rejects invalid sources without invoking the host channel', () async {
      debugDefaultTargetPlatformOverride = TargetPlatform.android;
      var calls = 0;
      _mockHostMethod('prewarmWallpaper', (_) async {
        calls += 1;
        return _codec.encodeMessage(<Object?>[true]);
      });

      for (final source in <WallpaperSource>[
        const WallpaperSource.url('http://example.com/wall.jpg'),
        const WallpaperSource.filePath('   '),
        const WallpaperSource.contentUri('content://'),
        WallpaperSource.bytesView(Uint8List(0)),
        WallpaperSource.bytesView(Uint8List(32 * 1024 * 1024 + 1)),
      ]) {
        final ok = await AsyncWallpaper.prewarmWallpaper(
          StaticWallpaperRequest(source: source, target: WallpaperTarget.home),
        );
        expect(ok, isFalse);
      }
      expect(calls, 0);
    });

    test('forwards valid request and returns false on host error', () async {
      debugDefaultTargetPlatformOverride = TargetPlatform.android;
      StaticWallpaperRequestData? captured;
      var shouldThrow = false;
      _mockHostMethod('prewarmWallpaper', (message) async {
        if (shouldThrow) {
          return _codec.encodeMessage(<Object?>['boom', 'failed', null]);
        }
        captured =
            (_codec.decodeMessage(message)! as List).single
                as StaticWallpaperRequestData;
        return _codec.encodeMessage(<Object?>[true]);
      });

      final ok = await AsyncWallpaper.prewarmWallpaper(
        const StaticWallpaperRequest(
          source: WallpaperSource.url('https://example.com/wall.jpg'),
          target: WallpaperTarget.lock,
          scaleMode: WallpaperScaleMode.fitCenter,
        ),
      );

      expect(ok, isTrue);
      expect(captured?.source?.url, 'https://example.com/wall.jpg');
      expect(captured?.target, WallpaperTargetData.lock);
      expect(captured?.scaleMode, WallpaperScaleModeData.fitCenter);

      shouldThrow = true;
      final failed = await AsyncWallpaper.prewarmWallpaper(
        const StaticWallpaperRequest(
          source: WallpaperSource.url('https://example.com/wall.jpg'),
          target: WallpaperTarget.home,
        ),
      );
      expect(failed, isFalse);
    });

    test('can be intercepted via debugSetPrewarmHandler', () async {
      debugDefaultTargetPlatformOverride = TargetPlatform.android;
      StaticWallpaperRequest? intercepted;
      AsyncWallpaper.debugSetPrewarmHandler((request) async {
        intercepted = request;
        return true;
      });

      const req = StaticWallpaperRequest(
        source: WallpaperSource.url('https://example.com/hook.jpg'),
        target: WallpaperTarget.both,
      );
      expect(await AsyncWallpaper.prewarmWallpaper(req), isTrue);
      expect(intercepted, same(req));
    });
  });

  group('Query memoization & in-flight deduplication', () {
    test(
      'platformVersion memoizes on Android and retries after error',
      () async {
        debugDefaultTargetPlatformOverride = TargetPlatform.android;
        var calls = 0;
        var failOnce = true;
        _mockHostMethod('getPlatformVersion', (_) async {
          calls += 1;
          if (failOnce) {
            failOnce = false;
            return _codec.encodeMessage(<Object?>['err', 'transient', null]);
          }
          return _codec.encodeMessage(<Object?>['Android 15']);
        });

        await expectLater(
          AsyncWallpaper.platformVersion,
          throwsA(isA<PlatformException>()),
        );
        expect(calls, 1);

        final v1 = await AsyncWallpaper.platformVersion;
        final v2 = await AsyncWallpaper.platformVersion;
        expect(v1, 'Android 15');
        expect(v2, 'Android 15');
        expect(calls, 2);

        AsyncWallpaper.debugResetClient();
        final v3 = await AsyncWallpaper.platformVersion;
        expect(v3, 'Android 15');
        expect(calls, 3);
      },
    );

    test(
      'checkMaterialYouSupport deduplicates concurrent cold calls',
      () async {
        debugDefaultTargetPlatformOverride = TargetPlatform.android;
        var calls = 0;
        final completer = Completer<ByteData?>();
        _mockHostMethod('checkMaterialYouSupport', (_) {
          calls += 1;
          return completer.future;
        });

        final f1 = AsyncWallpaper.checkMaterialYouSupport();
        final f2 = AsyncWallpaper.checkMaterialYouSupport();
        final f3 = AsyncWallpaper.checkMaterialYouSupport();
        expect(calls, 1);

        completer.complete(
          _codec.encodeMessage(<Object?>[
            MaterialYouSupportData(
              isSupported: true,
              androidVersion: '15',
              sdkInt: 35,
            ),
          ]),
        );

        final results = await Future.wait<MaterialYouSupport>(
          <Future<MaterialYouSupport>>[f1, f2, f3],
        );
        for (final r in results) {
          expect(r.isSupported, isTrue);
          expect(r.sdkInt, 35);
        }
        expect(calls, 1);
      },
    );
  });

  group('URL & ContentURI parity hardening', () {
    test(
      'rejects malformed ASCII hostnames, empty/oversized ports, and stray surrogates',
      () async {
        debugDefaultTargetPlatformOverride = TargetPlatform.android;
        final badUrls = <String>[
          'https://./a.jpg',
          'https://../a.jpg',
          'https://-/a.jpg',
          'https://-example.com/a.jpg',
          'https://example-.com/a.jpg',
          'https://example-/a.jpg',
          'https://a..b/a.jpg',
          'https://.example.com/a.jpg',
          'https://example.com:/a.jpg',
          'https://[::1]:/a.jpg',
          'https://example.com:000000000000000000001/a.jpg',
          'https://example.com/\uD800.jpg',
          'https://example.com/\uDC00.jpg',
          'https://example.com/a.jpg?q=\uD800',
          'https://example.com/a.jpg#\uD800',
        ];

        for (final url in badUrls) {
          final result = await AsyncWallpaper.applyWallpaper(
            StaticWallpaperRequest(
              source: WallpaperSource.url(url),
              target: WallpaperTarget.home,
            ),
          );
          expect(result.errorCode, 'invalid-input', reason: url);
        }
      },
    );

    test(
      'accepts FQDN trailing dot and valid UTF-16 surrogate pairs',
      () async {
        debugDefaultTargetPlatformOverride = TargetPlatform.android;
        final api = _CapturingApplyApi();
        AsyncWallpaper.debugSetClient(PigeonWallpaperClient(api: api));

        for (final url in <String>[
          'https://example.com./a.jpg',
          'https://BÜCHER.Example.:8443/a.jpg',
          'https://example.com/a.jpg#🚀',
        ]) {
          final result = await AsyncWallpaper.applyWallpaper(
            StaticWallpaperRequest(
              source: WallpaperSource.url(url),
              target: WallpaperTarget.home,
            ),
          );
          expect(result.status, WallpaperOperationStatus.applied, reason: url);
        }
      },
    );

    test(
      'validates content:// URIs strictly without accepting control chars',
      () async {
        debugDefaultTargetPlatformOverride = TargetPlatform.android;
        final api = _CapturingApplyApi();
        AsyncWallpaper.debugSetClient(PigeonWallpaperClient(api: api));

        for (final valid in <String>[
          'content://media/external/images/media/42',
          'CONTENT://0@media/images/1',
          'content://com.example.provider:80/a/b?x=1#y',
        ]) {
          final r = await AsyncWallpaper.applyWallpaper(
            StaticWallpaperRequest(
              source: WallpaperSource.contentUri(valid),
              target: WallpaperTarget.home,
            ),
          );
          expect(r.status, WallpaperOperationStatus.applied, reason: valid);
        }

        for (final invalid in <String>[
          'content://',
          'content:///no-host',
          'content://@/',
          'content://[x]/',
          'content://media:/a',
          'content://media/a b',
          'content://media/a\nb',
          'content://media/\u0000',
          'content://media/a\uD800',
          ' content://media/a',
          'content://media/a ',
        ]) {
          final r = await AsyncWallpaper.applyWallpaper(
            StaticWallpaperRequest(
              source: WallpaperSource.contentUri(invalid),
              target: WallpaperTarget.home,
            ),
          );
          expect(r.errorCode, 'invalid-input', reason: invalid);
        }
      },
    );

    test(
      'deduplicated playlists preserve exact order and error precedence',
      () async {
        debugDefaultTargetPlatformOverride = TargetPlatform.android;
        WallpaperRotationConfigData? received;
        _mockHostMethod('startWallpaperRotation', (message) async {
          received =
              (_codec.decodeMessage(message)! as List).single
                  as WallpaperRotationConfigData;
          return _codec.encodeMessage(<Object?>[true]);
        });

        final urls = List<WallpaperRotationSource>.generate(
          12,
          (i) => WallpaperRotationSource(
            sourceType: WallpaperSourceType.url,
            source: 'https://example.com/${i % 3}.jpg',
          ),
        );
        final ok = await AsyncWallpaper.startWallpaperRotation(
          WallpaperRotationRequest(
            sources: urls,
            target: WallpaperTarget.home,
            intervalMinutes: 60,
          ),
        );
        expect(ok.isSuccess, isTrue);
        expect(received?.sources?.length, 12);
        expect(received?.sources?[0]?.source, 'https://example.com/0.jpg');
        expect(received?.sources?[5]?.source, 'https://example.com/2.jpg');

        // Blank entry after invalid URL still produces empty-entry error.
        final blankBeatsBadUrl = await AsyncWallpaper.startWallpaperRotation(
          const WallpaperRotationRequest(
            sources: <WallpaperRotationSource>[
              WallpaperRotationSource(
                sourceType: WallpaperSourceType.url,
                source: 'http://insecure.example/a.jpg',
              ),
              WallpaperRotationSource(
                sourceType: WallpaperSourceType.file,
                source: '   ',
              ),
            ],
            target: WallpaperTarget.home,
            intervalMinutes: 60,
          ),
        );
        expect(blankBeatsBadUrl.error?.message, contains('cannot be empty'));
      },
    );
  });
}
