## 3.9.1

- Android: video live wallpapers open the system preview again. In 3.9.0, `openLiveWallpaperPreview` always returned `foregroundRequired` and never opened the preview, even with the app on screen. The Dart API is unchanged.

## 3.9.0

Performance and reliability release across Android, iOS, and Dart. The Dart API gains one method and one constructor, and existing calls compile unchanged. See [doc/benchmarks.md](doc/benchmarks.md) for measured Android 15 emulator, Dart VM, and iOS results, and the [migration guide](doc/migration.md#from-38-to-39) for behavior changes.

### New APIs

- **`AsyncWallpaper.prewarmWallpaper(StaticWallpaperRequest)`**: Pre-fetches, decodes, EXIF-orients, transforms, and caches display-sized streams in RAM and persistent disk cache (`aw_prepared_cache`) so a later `applyWallpaper` call can skip decoding and encoding. URL sources also skip the download while the response is fresh. Android only; other platforms return `false`.
- **`WallpaperSource.bytesView(Uint8List)`**: Zero-copy opt-in constructor for callers handing off owned or immutable byte buffers (eliminates multi-megabyte defensive copies on construction and wire serialization; `WallpaperSource.bytes` keeps its defensive copy).

### Performance

- **Android static apply, caching & downloads**: Single-syscall `Os.stat`/`Os.fstat` + `st_ctime` fingerprinting (including single-open `CONTENT_URI` reuse), persistent CRC32-verified disk prepared-stream cache (`aw_prepared_cache`), `TRIM_MEMORY_UI_HIDDEN` 50% trim instead of full eviction, upright exact-size opaque PNG/URL/CONTENT_URI passthrough, singleflight URL fetch coalescing, HTTP `ETag`/`Last-Modified` 304 conditional revalidation with 20-byte `EXP2` expiry sidecars, RAM-buffered MediaStore validation reusing `WallpaperFastCache` (no FUSE read-back), and parallel OpenGL multi-texture fetching.
- **Android rotation, daily schedule, video & OpenGL**: Process-wide `HardlinkSupport` one-shot probe (eliminates Android 10–15 SELinux `link(2)` audit spam), crash-consistent `file.mp4.pending_reuse` marker avoiding multi-megabyte active-video re-copies, off-main-thread `promoteVideoAsset`, lock-free rotation generation staging (`stageRotation`/`commitStagedRotation`) outside `WallpaperRotationCoordinator`, persistent `filesDir/async_wallpaper_blobs` surviving `stop()`, `DailyScheduleMath` cloned-`TimeZone` offset caching + O(log N) immutable binary search, `WallpaperRotationScheduleMath` epoch math without `Calendar` allocations, L1 + persistent driver shader-check caching, CRC32-verified GLES program binary caching (`AWG2`), and 64-row stripped upright GL texture uploads cutting peak texture RAM ~16×.
- **iOS & Dart**: Single-FD POSIX PNG/JPEG header/EOF fast-path validation (with ImageIO fallback for Motion Photos/SEFT/trailing data) cutting 4K PNG validation from `55.8 ms` to `0.011 ms` (**5,035×**) and isolated 4K JPEG validation to `0.016 ms` (**2,151×** vs pre-3.8 baseline), upfront `Content-Type` + 32-byte `ftyp` compatible-brand magic-byte sniff, lazy `URLSession` initialization, fused 128-byte LUT Dart URL/ContentURI validation, playlist URL deduplication, memoized `platformVersion`, and deduplicated `checkMaterialYouSupport`.

### Reliability and behavior notes

- **Android static & network resilience**: Detects silent `WallpaperManager.setStream() <= 0` failures (with `beforeId`/`afterId` verification), guards Fast Path 0 against live wallpapers and non-monotonic OEM wallpaper IDs, retries transient network errors (including Android 15 libcore OkHttp wrapped `EOFException` and HTTP `408`/`429`/`502`/`503`/`504`) with bounded backoff, preserves lossless PNG encoding for PNG sources and Display-P3 RGB color spaces, adds MediaStore `DATE_ADDED`/`DATE_MODIFIED` on API 24–28, adds `FLAG_GRANT_READ_URI_PERMISSION` + `ClipData` on `openSystemCropper`, and supports Google Drive/virtual document `openTypedAssetFileDescriptor` fallback.
- **Android rotation, daily schedule, video & OpenGL**: Moves `WallpaperTimeOfDayReceiver` off the main thread under `goAsync()`, preserves rotation intervals across `ACTION_MY_PACKAGE_REPLACED` while re-arming Time-of-Day alarms, catches corrupt `SharedPreferences` JSON/types, retries transient `DailyScheduleWorker` failures, verifies target file size against in-place `O_TRUNC`, recovers from `VideoLiveWallpaper` `MEDIA_ERROR_SERVER_DIED` and `VideoFitRenderer` `EGL_CONTEXT_LOST`/`EGL_BAD_SURFACE` with bounded backoff and tainted-surface protection, and protects `OpenGlLiveWallpaper` against `EGL_CONTEXT_LOST` spin loops and `TiltSensor` leaks.
- **OpenGL behavior notes**:
  - OpenGL textures now apply EXIF orientation consistently on API 24–36. Earlier versions ignored it.
  - `ShaderProgramValidator` now closes `#define`-hidden `for` loops, rejects loop-counter mutations inside loop bodies (preserving `.x`/`.y` swizzle assignments), and enforces a combined nested-loop iteration cap of `1024` (preserving per-loop cap `128`, including `16×16` and `32×32` kernels).
- **iOS & Dart**: Prevents `NSGenericException` on invalidated `URLSession` download/retry/detach races, handles Motion Photos / trailing-data PNGs via ImageIO fallback with a 200 MP decode cap, transcodes non-Photos-native formats (WebP/ICO/BMP) with EXIF transform and an 8192 px cap, checks `NSPhotoLibraryAddUsageDescription` before Photos calls, sweeps orphaned temp files, caps redirects at 5 hops, retries transient `-1005` connection drops, normalizes IDN/Unicode/fragments on iOS 13+, and aligns Dart/Android/iOS URL & port validation.

## 3.8.2

- Android: the plugin compiles again in apps that use Kotlin 1.8.10 to 2.1. Since 3.2.0 its source needed Kotlin 2.2, although the package supports Flutter 3.41.4, which accepts Kotlin 1.8.10. CI now compiles the plugin on Kotlin 1.8.10. Behavior and the Dart API are unchanged.
- Android: the build script sets the JVM target through `compilerOptions` instead of the deprecated `kotlinOptions`.
- Development, CI, and the example app moved to Flutter 3.50.4. The package still supports Flutter 3.41.4 and later.

## 3.8.1

- Android static wallpaper applies now keep BOTH rechecks, BOTH early-return checks, and single-screen cache recording inside the wallpaper lock, so concurrent rotations or multi-engine writes cannot produce a false success.
- Android BOTH applies now invalidate cached wallpaper-permission state after a `SecurityException`, matching single-screen applies.

## 3.8.0

End-to-end performance release across Android, iOS, and Dart. The public Dart API is unchanged. See [doc/benchmarks.md](doc/benchmarks.md) for measured Android 15 emulator, Dart VM, and iOS results.

### Android static wallpapers & downloads

- **Target-aware decode and zero-copy transforms.** `WallpaperSourceLoader` decodes at the exact target display size (`ImageDecoder.setTargetSize` / `setCrop` on API 28+, target-aware `inSampleSize` on API 24–27), and `BitmapTransformer` returns identity opaque bitmaps directly without allocating a copy.
- **Display-sized stream apply and passthrough.** `StaticWallpaperEngine` streams display-sized JPEG Q95 payloads via `WallpaperManager.setStream` for opaque non-PNG sources (preserving lossless PNG for PNG sources and bitmaps with alpha), passes through upright exact-size JPEGs without decoding, and keeps decode/transform/encode work outside `wallpaperMutationLock`.
- **Content-addressed caches and idempotent re-apply.** `WallpaperFastCache` adds bounded memory-pressure-aware RAM caches (`ComponentCallbacks2`) and disk caching for direct HTTP 200 image responses with explicit HTTP freshness (`max-age` minus `Age`, or future `Expires`), keyed by full SHA-256 content digests, plus `WallpaperManager.getWallpaperId` short-circuiting for already-applied wallpapers (including API 24–33 mirrored lock screens).
- **Direct MediaStore streaming downloads.** `downloadWallpaper` runs on a dedicated concurrent download executor, rejects non-image `Content-Type` headers early, disconnects aborted streams before close to avoid draining sockets, and streams directly into `IS_PENDING` MediaStore rows on Android 10+ with bounded header sniffing and monotonic filenames.

### Android live wallpapers, rotation, schedules & bridge

- **Video live wallpapers.** `VideoWallpaperRepository` validates metadata directly on source files, uses zero-copy hard links (`Os.link`) and `FileChannel.transferTo`, skips redundant copies via inode/mtime/size fingerprints, and uses atomic `rename` during candidate promotion.
- **OpenGL live wallpapers.** `ShaderProgramValidator` caches static shader validation results with precompiled regexes, `OpenGlShaderDriverCheck` reuses an idle-timed warm EGL/pbuffer worker thread and caches compiled shader verdicts, `OpenGlLiveWallpaper` content-addresses texture blobs with `Os.link` deduplication, and `GlRenderer` optimizes texture upload (`GLUtils.texImage2D`) and per-frame uniform submission.
- **Rotation and daily schedules.** `WallpaperRotationEngine` prefetches sources in parallel with `FILE`-source deduplication and fail-fast cancellation for daily schedules, `DailyScheduleMath` computes next switches in O(1) for non-DST intervals, and status stores cache snapshots in memory.
- **Non-blocking bridge and capability snapshots.** `PigeonApiImpl` runs read-only queries (`getCapabilities`, status queries) on a dedicated read pool instead of blocking behind mutating wallpaper operations, caches immutable device capabilities, and avoids unnecessary main-looper hops for replies.

### iOS downloads & Dart bridge

- **iOS download transport.** `WallpaperDownloadTransport` reuses a shared keep-alive `URLSession` multiplexer across downloads, streams directly via POSIX `write` with larger buffers, validates image completeness using 64px ImageIO thumbnails, and hands off files to Photos with `shouldMoveFile = true`.
- **Dart fast paths.** Faster single-pass HTTPS URL validation and UTF-8 byte counting, zero-copy internal byte views for `WallpaperSource.bytes`, and cached platform checks.

## 3.7.0

Android release with per-screen OpenGL live wallpapers and a daily wallpaper schedule. The Dart API gains fields and methods. Existing callers are unaffected.

### Per-screen OpenGL live wallpapers

- Android 16 (API 36): the OpenGL live wallpaper can show different content on the Home Screen and the Lock Screen. Each screen keeps its own shader, textures, and frame rate.
- The user still picks Home, Lock, or both in the system preview. Android has no public API to set a live wallpaper on one screen. Each engine reads its screen (`getWallpaperFlags`) and that screen's wallpaper id. A new id means the user just set that screen, so the engine takes the staged content. A known id means a restart, so the engine keeps that screen's content. This works with the stock AOSP live picker, which never calls `onApplyWallpaper`. A picker that calls `onApplyWallpaper` gets a `WallpaperDescription` that carries the content.
- New `OpenGlLiveWallpaperRequest.contentTag` (opaque, at most 256 characters) and `WallpaperOperationResult.effectiveTarget`. Applying new content to one screen does not change the other screen.
- New `WallpaperCapabilities.supportsPerScreenLiveWallpaper` and `AsyncWallpaper.getLiveWallpaperScreens()`, which returns `LiveWallpaperScreens` with the Home and Lock `LiveScreenState`. Call it after the preview closes.
- Android 15 (API 35) and older, or a build with the description flag off, is unchanged: all OpenGL engines share the latest content, and `effectiveTarget` is `both`. Video live wallpapers are unchanged. On iOS, `supportsPerScreenLiveWallpaper` is false, and `getLiveWallpaperScreens()` returns an empty snapshot.

### Daily schedule

A daily schedule applies one wallpaper for each time of day.

- New `startDailySchedule`, `stopDailySchedule`, `applyCurrentScheduleEntry`, and `getDailyScheduleStatus`. A schedule has 2 to 100 entries, each at a different minute of the day. Each entry owns the local time up to the next entry, and the last entry wraps past midnight.
- Every source is cached when the schedule starts. If one source fails, the request fails and the running schedule or rotation stays as it was.
- One inexact alarm drives the switches. No exact-alarm permission is needed, so Doze can deliver a switch some minutes late.
- Boot, clock changes, time zone changes, and app updates apply the current entry and arm the alarm again. The manifest now also listens for `MY_PACKAGE_REPLACED`.
- Only one schedule runs. `startDailySchedule` stops rotation, and a successful `startWallpaperRotation` stops the daily schedule.
- `applyCurrentScheduleEntry` re-arms an alarm that a force stop removed. `getDailyScheduleStatus` reports the mode, entry indexes, next switch time, and last error.
- Alarm, boot, clock and app-update broadcasts apply the current entry at once, inside the alarm's idle allowance. When another wallpaper change holds the lock for more than 3 seconds, or the apply fails, a durable background job applies it later. The broadcast always finishes within its time limit. These applies run even when the entry has not changed.
- Missing cached sources appear in status immediately. Applying fails and cancels the unusable alarm. `nextSwitchEpochMs` is 0 while the cache is incomplete.
- Android only. iOS and other platforms return `unsupported`.

## 3.6.0

Android OpenGL tilt release. The Dart API gains `WallpaperCapabilities.supportsTilt`. Existing shaders are unaffected.

- OpenGL live wallpapers: new optional renderer uniform `u_tilt` (`vec2`, -1 to 1 per axis). `x` grows as the right edge dips, and `y` grows as the top edge leans away from you. `(0, 0)` at rest and on devices without a sensor. It comes from the game rotation vector, or from the accelerometer when that is missing, at about 15 Hz, smoothed per frame. It is measured from a rest pose that follows how you hold the phone over about 7 seconds. The sensor is registered only while the wallpaper is visible and its shader reads `u_tilt`. It is unregistered when the wallpaper goes invisible, loses its surface, fails, or is destroyed.
- New `WallpaperCapabilities.supportsTilt`: true on Android when OpenGL live wallpapers are supported and the device has one of those sensors; false on iOS.
- Shaders that declare `u_tilt` and must also run on 3.5.0 keep working. 3.5.0 accepts the declaration and leaves `u_tilt` at (0, 0). Check `supportsTilt` to decide whether to use it.

## 3.5.0

OpenGL and URL-handling release. The Dart API is unchanged, but OpenGL textures are now upright and some HTTPS URLs are now rejected. See [doc/migration.md](doc/migration.md#from-34-to-35).

- Accept HTTPS URLs that have a `#fragment`. Since 3.3.0 the Dart layer rejected them with `invalid-input`, because `Uri.isAbsolute` is false for any URI with a fragment. Android and iOS accept them and do not send the fragment. Fragment characters that Android rejects stay rejected.
- Android `downloadWallpaper` logs why a download failed under the `AsyncWallpaper` logcat tag: an unsupported image type such as ICO, an image that does not decode, a MediaStore error, or a source error code. Dart still receives a generic failure, because the method returns a Boolean. The log names MIME types, error codes, or the exception class, and never the URL. Exception logs no longer print exception messages, which could include the URL.
- Reject HTTPS URLs that Android cannot parse with `invalid-input`: `` "<>^`{|} ``, U+0080–U+009F, or a Unicode space separator anywhere in the URL, `[` or `]` in the path, and any `@` in the authority, such as `https://@example.com/a.jpg`. Some Android entry points previously returned `invalid-url`. Behavior change: on iOS 17+, `downloadWallpaper` accepted some of them, because `URL(string:)` percent-encodes them. Percent-encode prohibited characters in path, query, or fragment data. Remove user information from the authority instead of percent-encoding its `@`.
- OpenGL live wallpapers: compile and link the fragment shader on the device's driver before activating it or opening the preview. A shader that the driver rejects now returns `failed` with `shader-compilation-failed` or `shader-link-failed` and the driver log in `errorDetails`, and the active wallpaper does not change. Before, the preview opened, the wallpaper rendered black, and the result was `previewOpened`. The check is skipped and logged when it cannot run, for example without a pbuffer EGL config or without a result within 2 seconds.
- OpenGL live wallpapers: wait, for up to 1 second, until the render thread stops using the wallpaper surface before `onSurfaceDestroyed` returns, as `SurfaceHolder.Callback` requires.
- OpenGL live wallpapers: textures are now upright. `texture2D(u_texture0, v_uv)` showed them upside down. Remove any `1.0 - v_uv.y` flip that compensated; see [doc/migration.md](doc/migration.md#from-34-to-35).

## 3.4.0

- Keep rotation playlists and settings coherent across interrupted or failed saves. Recover unfinished schedule changes, and commit stop before deleting cached images.
- Keep each active video paired with its scale mode during concurrent promotion and after process interruption.
- Letterbox `fitCenter` video live wallpapers instead of stretching them to the screen. Android's `MediaPlayer` has no aspect-preserving fit mode, so the plugin now draws the video between black bars with OpenGL ES 2. `centerCrop` is unchanged.
- Keep the video live wallpaper and the app responsive while a new video is prepared. The engine started on the main thread and waited for the same lock as the copy, so a large or slow video source blocked the main thread until the copy finished.
- Accept internationalized HTTPS hostnames in Android source loaders while retaining authority validation.
- Reject shader loop counters that can stagnate or overflow. Static loops now require integer counters with initial values, bounds, steps, and final updates in `-255..255`; the existing 128-iteration limit remains.
- Allow OpenGL wallpaper initialization when EGL provides window surfaces without pbuffer support.
- Use add-only Photos authorization on iOS 13, matching the documented usage key.
- iOS downloads stream into a bounded temporary file (64 MiB) and are saved to Photos under the extension of the image type that ImageIO decodes. Photos validates a file resource by its extension and rejected the extension-less temporary file, so every save failed with `PHPhotosErrorDomain` 3302.
- Example (Android 12+): the example now destroys its retained `FlutterEngine` when the Activity finishes, so the next launch after Back starts cold. The Android compatibility guide shows the same override.
- Record the audit coverage, regression tests, and platform limits in [the October reliability audit](doc/reliability-audit-2026-10.md).

## 3.3.0

Android reliability release. The public API is unchanged, but rotation now needs HTTPS URLs and no longer uses a foreground service. See [doc/migration.md](doc/migration.md#from-32-to-33).

- Android 11+: the plugin manifest now declares `<queries>` for the live-wallpaper, chooser, set-wallpaper, and crop-and-set intents. Without them package visibility hid the system wallpaper apps, so `getCapabilities()` reported live, OpenGL, and picker support as unavailable, and the video, OpenGL, picker, cropper, and chooser flows failed with `unsupported` or `system-ui-unavailable` on devices that had them.
- Wallpaper rotation no longer runs a foreground service. The interval and charging triggers use `WorkManager` and the time-of-day trigger uses one inexact alarm re-armed after each delivery, which removes the `FOREGROUND_SERVICE`, `POST_NOTIFICATIONS`, and `SCHEDULE_EXACT_ALARM` permissions and keeps charging/time-of-day rotation working on Android 14+ and Android 15+.
- `downloadWallpaper` on Android 9 and older: saving to the gallery there needs `WRITE_EXTERNAL_STORAGE`, which the plugin does not declare, so the call always failed with a `SecurityException` after downloading the image. It now fails before downloading, logs the reason, and the README and Android guide explain what the host app must declare and request.
- Rotation sources now load through the same bounded loader as static wallpapers, so rotation URLs must be HTTPS and inherit the redirect, content-type, encoded-size, and decoded-pixel limits. This removes the Picasso dependency, which otherwise pulled OkHttp 3 into consumer release builds and broke R8 minification.
- `systemCropper` now reports an unreadable content URI as `source-unavailable` and a non-image one as `invalid-content-type`, the same codes the direct path uses. Before, Android's crop-intent lookup failed on the missing image type and the result was a generic `system-ui-failed`.
- Video live wallpapers keep an unconfirmed candidate separate from the active asset. A prepared candidate is promoted only when the plugin opens the live-wallpaper preview, so a candidate that is never previewed no longer replaces the active video. Once the system preview is open, Android owns the outcome; the plugin cannot detect that the user cancelled.
- The video scale mode is persisted with the active asset instead of being held in a process-global field, so `fitCenter` survives process death and cannot be applied to a different video.
- Static wallpapers and rotation now draw onto the display size instead of the launcher's desired size. That size is a wide virtual canvas (for example 4800x2400 on a 1080x2400 phone), and Android shows its left edge, so `fitCenter` and `center` produced an all-black screen and the other modes showed only a zoomed-in left strip of the image.
- Charging rotation now applies at most once per configured interval while the device is charging instead of once per plug-in event. Overnight active-hour windows (for example `22` to `6`) are supported, equal start/end hours mean a full-day window, and alarm scheduling no longer drifts by the window length.
- Starting a rotation no longer applies twice. WorkManager ran the new periodic request at once, right after start had applied the first wallpaper, so the playlist skipped ahead. The first scheduled run now waits one interval.
- A rejected rotation start (for example every source failing to load) no longer deletes the cache of the rotation that is still running. Before, that rotation kept reporting "running" but every later rotation failed.
- `WallpaperRotationStatus.totalCount` now counts the requested sources and `cachedCount` the ones that loaded, so a source that failed to load is visible instead of both numbers matching.
- `startWallpaperRotation`, `stopWallpaperRotation`, `rotateWallpaperNow`, and `getWallpaperRotationStatus` now return an `unsupported` result / a not-running status off Android instead of falling through to a platform call.
- `getWallpaperRotationStatus()` no longer throws when the platform call fails; it returns a not-running status with `lastError` set instead.
- Results decided in Dart (unsupported platform, invalid input, transport exception) now fill `home`/`lock` for each requested target, the same way Android does, instead of leaving them null.
- An unsupported video scale mode (`center`, `fill`, `stretch`) now returns `unsupported` with `video-scale-unsupported`, as documented and as Android reports it. The Dart pre-check returned `failed` with `invalid-input`.
- OpenGL live wallpaper: an unexpected I/O error while reading a texture source during configuration is now reported as `texture-source-unavailable` instead of `configuration-store-failed`, matching what the renderer reports for the same failure.
- Video and OpenGL live wallpapers now reload when the user sets the plugin's wallpaper again over itself. Android keeps the running engine for the same component and only sends it a reapply command, which the engines ignored, so the home screen kept the previous video or shader until the process restarted. On Android 10 and older the running engine picks up the new content only when its surface is recreated.
- Internal: removed unused legacy platform-channel endpoints and dead pre-Android 7 code paths.
- Example (Android 12+): the example keeps one `FlutterEngine` for the process. A new wallpaper changes the dynamic colors, Android relaunches the Activity, and the default `FlutterActivity` destroyed its engine, so the example restarted and never showed the `applyWallpaper` result. The Android compatibility guide now explains this relaunch and how a host app can keep its result.
- Example: the example exposes every public API (download, chooser, legacy set, Material You, platform version, rotation) and its default inputs work out of the box.
- Docs: the README is shorter and shows current screenshots. Migration notes moved to [doc/migration.md](doc/migration.md).

## 3.2.0

- Add structured Android static-wallpaper requests with URL, file-path, content-URI, and byte sources.
- Add explicit image scale modes and direct/system-cropper/system-picker/automatic apply strategies.
- Add truthful `WallpaperOperationResult` and per-target home/lock outcomes instead of treating a UI launch as an applied wallpaper.
- Add `getCapabilities()` for static, live, OpenGL, target, picker, foreground, OEM, and GLES availability checks.
- Add typed video preparation and live-preview APIs; preparation and Android user confirmation are now distinct statuses.
- Add bounded OpenGL ES 2.0 live-wallpaper support with shader validation and typed OpenGL requests.
- Serialize native wallpaper operations, preserve partial both-target results, and make direct static application safe for headless/background execution.
- Retain `goToHome` request fields for source compatibility while removing package-side automatic navigation.
- Make the live-wallpaper manifest feature optional, remove broad media/storage permissions, and expose overrideable live-wallpaper branding resources.
- Keep 3.1 APIs source-compatible; mark the legacy live-wallpaper shortcut deprecated in favor of structured results.
- Refresh the example, migration/API docs, Android compatibility notes, and the 3.2 issue-resolution ledger.
- OpenGL/video live-wallpaper flows are syntax- and state-machine-tested; GPU compile/link and OEM preview target selection still require physical device verification (see doc/android-compatibility.md).

## 3.1.0

- Add Android wallpaper rotation APIs: start, stop, status, and rotate now.
- Add mixed rotation playlist support for URL and file sources with local caching.
- Add rotation order modes: sequential and shuffle.
- Add rotation triggers for interval, charging connected, and time-of-day windows.
- Enforce minimum rotation interval of 15 minutes.
- Add active hours configuration for time-of-day trigger.
- Add basic iOS support with download-only capability (save wallpaper to Photos).
- Add cross-platform `downloadWallpaper(...)` API (iOS + Android).
- Add iOS plugin implementation using Swift + Pigeon host bindings.
- Existing apply/live/chooser operations now return typed `unsupported` on iOS.
- Add iOS example runner and Photos permission usage description for demo app.
- Update example app and docs with rotation controls.

## 3.0.0

- Upgrade baseline to Flutter 3.41.4 via FVM.
- Migrate Android host implementation from Java to Kotlin.
- Upgrade Android build stack to AGP 8.11.1, Gradle 8.14, Kotlin plugin 2.2.20, Java 17.
- Raise Android minimum SDK to 24.
- Regenerate platform channel bindings using Pigeon Kotlin host output.
- Breaking API redesign:
  - Replace integer location constants with enums.
  - Replace bool-focused APIs with typed request/result models.
  - Remove package-owned toast behavior and `fluttertoast` dependency.
- Refresh example app to use the v3 typed API.

## 2.1.0

- Fix Android 14 crash in apply methods
- Add method to open native wallpaper chooser
- Update to Flutter v3.22.1
- Update dependencies

## 2.0.3

- Fix native external apply methods not working
- Update dependencies

## 2.0.2

- Add fluttertoast package to show success/failure toasts
- Add timeout of 2 seconds in goToHome method to prevent it looking like a crash

## 2.0.1

- Add support for Flutter 3.3.3
- Update dependencies

## 2.0.0

- Add support for Android 13
- Add a new bool parameter `goToHome` to all methods
- Breaking change - All methods now return a bool instead of String, to make error handling easier
- Breaking change - All methods now accept named parameters instead of positional parameters
- Fixed documentation

## 1.0.1

- Add support for Android 12
- Fixed documentation

## 1.0.0+1

- Fixed documentation
- Add example gif, and screenshot

## 1.0.0

- Initial release
- Supports setting wallpaper from file/url
- Supports video live wallpapers (.mp4)
