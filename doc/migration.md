# Migration guide

## From 3.8 to 3.9

The public Dart API only gains one method and one constructor. Existing calls compile unchanged. Update the version and check these points.

- **New `AsyncWallpaper.prewarmWallpaper(StaticWallpaperRequest)`.** It loads, decodes, and encodes a static wallpaper into the plugin's cache on Android without changing the current wallpaper. A later `applyWallpaper` with the same source and scale mode can then reuse the prepared image. It returns `true` when the image was prepared. It returns `false` for an invalid source, a failed load, the `systemCropper` and `systemPicker` strategies, and every platform other than Android. You can ignore a `false` and call `applyWallpaper` as usual. A URL is requested again on apply unless its response is still fresh (`Cache-Control: max-age` or `Expires`).
- **New `WallpaperSource.bytesView(Uint8List)`.** It keeps a reference to your buffer instead of copying it. Do not change the buffer while the source, or a request that contains it, is in use. `WallpaperSource.bytes` still makes a defensive copy.
- **OpenGL textures follow EXIF orientation on API 24–36.** Before, the renderer ignored the EXIF orientation tag, so a rotated camera photo was drawn sideways. If your app or shader rotates such textures to compensate, remove that rotation.
- **Nested shader loops are capped at 1024 combined iterations.** Each `for` loop still allows at most 128 iterations, and now the product of nested loops must not exceed 1024. `16×16` and `32×32` kernels pass. `64×32` fails with `shader-loop-limit-exceeded`. A shader that changes a loop counter inside the loop body fails with `shader-dynamic-loop`. A `#define` whose body contains a loop keyword fails with `shader-forbidden-construct`.
- **URL wallpapers with an `ETag` or `Last-Modified` header are stored for revalidation.** When the stored image is no longer fresh, the plugin asks the server and reuses the image only after a `304 Not Modified` response. `no-store` responses and redirecting URLs are still never stored.
- **Android image requests send their own `User-Agent`.** It is `AsyncWallpaper/3.9 (Android)` instead of the system default. If your image server or CDN filters by `User-Agent`, allow it.

## From 3.7 to 3.8

The public Dart API is unchanged. Update the version and check these behavior notes.

- **Static wallpaper stream encoding.** Opaque non-PNG static wallpapers (such as JPEG, WebP, and HEIF photos) are encoded as display-sized JPEG Q95 streams instead of lossless PNG before calling `WallpaperManager.setStream`. PNG sources and bitmaps with alpha continue to encode as lossless PNG.
- **HTTP freshness caching for URL wallpapers.** Direct HTTP 200 image responses that explicitly declare freshness (`Cache-Control: max-age > 0` or a future `Expires` header, without `no-store` or `no-cache`) are cached in memory and on disk until they expire. Redirecting endpoints and responses without freshness headers are never cached.

## From 3.6 to 3.7

The public Dart API only gains fields and methods. Update the version and check these points.

- **Daily schedule and rotation exclude each other.** `startDailySchedule` stops a running rotation, and a successful `startWallpaperRotation` stops the daily schedule.
- **The Android manifest also listens for `MY_PACKAGE_REPLACED`.** After an app update, the plugin applies the current schedule entry and arms its alarm again.
- **Per-screen OpenGL content needs Android 16 (API 36).** Check `WallpaperCapabilities.supportsPerScreenLiveWallpaper`. On older Android, `WallpaperOperationResult.effectiveTarget` is `both`, and all screens share one live content as before.
- **Test fakes that implement `WallpaperClient` need a new method.** `WallpaperClient` is in `lib/src` and is not exported, but a test that implements it must add `getLiveWallpaperScreens()`.

## From 3.4 to 3.5

The Dart API is unchanged. Update the version and check these behavior changes.

- **OpenGL textures are upright.** Before, `texture2D(u_texture0, v_uv)` showed each texture upside down. If your shader flips `v_uv.y` (for example with `1.0 - v_uv.y`) to compensate, remove the flip.
- **HTTPS URLs that Android cannot parse are rejected on every platform** with `invalid-input`. On iOS 17+, `downloadWallpaper` used to accept some of them. Percent-encode prohibited characters in the path, query, or fragment, and remove user information (`user@`) from the authority. See the [changelog](../CHANGELOG.md#350) for the exact character list.

## From 3.2 to 3.3

The Dart API is unchanged. Update the version and check these Android behavior changes.

- **Rotation URLs must be HTTPS.** Rotation now loads sources through the same bounded loader as `applyWallpaper`. HTTP URLs, redirects to HTTP, non-image responses, and images over the size limits fail to load.
- **Rotation runs without a foreground service.** The plugin no longer declares `FOREGROUND_SERVICE`, `POST_NOTIFICATIONS`, or `SCHEDULE_EXACT_ALARM`. If your app declared these only for rotation, you can remove them. The interval and charging triggers use `WorkManager`. The time-of-day trigger uses one inexact alarm.
- **Charging rotation** applies at most once per interval while the device charges, not once per plug-in.
- **The first scheduled rotation** runs one interval after start. `startWallpaperRotation` still applies the first wallpaper immediately.
- **`WallpaperRotationStatus.totalCount`** is the number of requested sources. `cachedCount` is the number that loaded.
- **Static and rotation wallpapers** are drawn at the display size. Launchers no longer pan the wallpaper.
- **Picasso was removed.** If your app used the plugin's transitive Picasso or OkHttp 3 dependency, add it to your own app.
- **Downloads on Android 9 and older** need `WRITE_EXTERNAL_STORAGE`. See [Downloads on Android 9 and older](android-compatibility.md#downloads-on-android-9-and-older).
- **Results decided in Dart** (unsupported platform, invalid input, transport errors) now fill `home` and `lock` for each requested target. An unsupported video scale mode returns `unsupported` with `video-scale-unsupported`.
- **Off Android**, the rotation APIs return `unsupported` or a not-running status instead of calling the platform.
- **`AsyncWallpaper.debugHasClientOverride`** was removed. Tests can still call `debugSetClient`.

## From 3.1 to 3.2

3.1 calls still compile. Move to the structured API to get per-target results.

| 3.1 | 3.2 and later |
|---|---|
| `setWallpaper(WallpaperRequest(sourceType: ..., source: ...))` | `applyWallpaper(StaticWallpaperRequest(source: WallpaperSource.url(...)))` |
| `setLiveWallpaper(...)` | `setVideoWallpaper(...)`, then `openLiveWallpaperPreview(...)` |
| `WallpaperResult.isSuccess` | `WallpaperOperationResult` with `status`, `home`, and `lock` |
| `goToHome: true` | Ignored. Navigate in your app after a result. |

- `previewOpened` and `awaitingUserConfirmation` do not mean the wallpaper was applied.
- Call `getCapabilities()` before you show optional flows such as live, OpenGL, or the system picker.
- The plugin no longer declares broad media or storage permissions. Declare what your own sources need.
- `setLiveWallpaper` is deprecated.

See [doc/issues-3.2.0.md](issues-3.2.0.md) for the issues that 3.2 resolved.

## From 2.x to 3.x

- Flutter `>=3.41.4`, Android `minSdk 24`, Java 17.
- Integer constants such as `AsyncWallpaper.HOME_SCREEN` became the `WallpaperTarget` enum.
- Boolean setters became typed request objects and result objects.
- The plugin no longer shows toasts. Show your own UI from the result.
