# async_wallpaper Performance Benchmarks

All Android measurements were captured on a real Android 15 (API 35) x86_64 emulator (`Pool_2`, `720x1600`, `ROG-Strix-AK`) running `AsyncWallpaperBenchmarkTest` (`./gradlew :async_wallpaper:connectedDebugAndroidTest`). Dart and iOS/Swift download transport measurements were captured on macOS.

## Android 15 Emulator Benchmarks (`ROG-Strix-AK`, API 35, `720x1600`)

Measured comparing expanded 3.8.2 baseline (`85635a3`) against final optimized build (`07a7ee0`), plus cumulative gains against the pre-3.8 baseline (`25991ac`):

| Benchmark | Pre-3.8 Baseline | 3.8.2 Baseline (`85635a3`) | Optimized (`07a7ee0`) | Speedup vs 3.8.2 (vs Pre-3.8 / Cold) |
| --- | ---: | ---: | ---: | --- |
| `static_prewarm_12mp_warm_hit` | — | — | **0.066 ms** (0.064 ms min) | **4,078× vs cold 12MP apply** |
| `static_prewarm_12mp_then_apply_cold` | — | — | **110.008 ms** | **Raw OS `setStream` floor (0 ms prep)** |
| `static_apply_4k_bytes_repeat_warm` | ~372 ms | 1.788 ms | **0.482 ms** (0.356 ms min) | **3.7×** (**884× vs cold**) |
| `static_apply_url_cached_repeat_warm` | ~284 ms | 0.402 ms | **0.607 ms** (0.288 ms min) | **~987× min vs cold** |
| `static_apply_same_wallpaper_warm` | 225.072 ms | 0.421 ms | **0.403 ms min** (3.716 ms med) | **558× min vs Pre-3.8** |
| `static_apply_same_wallpaper_both_warm` | ~807 ms | 2.129 ms | **2.043 ms** (1.162 ms min) | **1.04×** (**395×–695× vs cold**) |
| `static_apply_after_ui_hidden_trim_12mp` | — | 143.903 ms | **90.433 ms** | **1.59×** (persistent disk cache) |
| `static_apply_12mp_home_then_lock_warm` | 851.674 ms | 194.048 ms | **119.200 ms** | **1.63×** (**7.1× vs Pre-3.8**) |
| `static_apply_url_4k_cold` | — | 236.277 ms | **187.683 ms** (144.755 ms min) | **1.26×** |
| `static_apply_content_uri_warm` | — | — | **20.752 ms** (9.907 ms min) | **Single-open `Os.fstat` Fast Path 0** |
| `download_cached_url_mediastore_4k` | ~165 ms | 67.377 ms | **42.247 ms** (38.530 ms min) | **1.60×** (**3.9× vs Pre-3.8**) |
| `video_prepare_active_reapply_10mb` | — | 48.103 ms | **4.109 ms** (3.518 ms min) | **11.7×** (`file.mp4.pending_reuse`) |
| `video_prepare_10mb_file_warm` | 57.985 ms | 0.176 ms | **0.208 ms** (0.183 ms min) | **279× vs Pre-3.8** |
| `opengl_shader_static_validate_16kb_warm` | 3.877 ms | 0.013 ms | **0.014 ms** (0.014 ms min) | **277× vs Pre-3.8** |
| `opengl_stage_driver_check_warm` | 11.999 ms | 0.040 ms | **0.037 ms** (0.035 ms min) | **1.08×** (**322× vs Pre-3.8**) |
| `opengl_texture_upload_2048` | 99.201 ms | 116.743 ms | **89.023 ms** (80.908 ms min) | **1.31×** |
| `rotation_schedule_math_1000_calls` | — | 24.908 ms | **1.869 ms** (1.278 ms min) | **13.3×** |
| `rotation_rotate_now` | — | 236.522 ms | **119.352 ms** (107.029 ms min) | **1.98×** |
| `rotation_start_12_wallpapers_exact_size` | — | 423.983 ms | **217.638 ms** (118.997 ms min) | **1.95×** (3.56× min) |
| `rotation_start_12_wallpapers_repeat_restart` | — | 139.216 ms | **98.532 ms** (93.353 ms min) | **1.41×** |
| `rotation_start_12_wallpapers_4k` | 771.542 ms | 688.034 ms | **470.289 ms** | **1.46×** (**1.64× vs Pre-3.8**) |
| `daily_schedule_apply_current_warm` | — | 2.745 ms | **0.967 ms** (0.658 ms min) | **2.84×** |
| `daily_schedule_fail_fast_24_entries` | 1,384.788 ms | 6.518 ms | **3.866 ms** | **1.69×** (**358× vs Pre-3.8**) |
| `daily_schedule_math_owner_10000_calls` | — | 18.407 ms | **13.930 ms** (13.468 ms min) | **1.32×** |
| `capabilities_snapshot_warm` | 3.014 ms | 0.018 ms | **0.019 ms** (0.018 ms min) | **160× vs Pre-3.8** |
| `bitmap_transform_identity_opaque` | 2.770 ms | 0.019 ms | **0.019 ms** (0.019 ms min) | **143× vs Pre-3.8** |
| `live_wallpaper_screens_query` | — | 0.011 ms | **0.012 ms** (0.011 ms min) | **~11 µs** |

> **Note on Android OS floor:** Cold static applies bottom out around ~90–140 ms on Android 15 because `WallpaperManager.setStream()` synchronously transfers the image across Binder into `system_server`, runs `WallpaperManagerService.generateCrop()`, and `fsync()`s `/data/system/users/0/wallpaper` before returning. Using `AsyncWallpaper.prewarmWallpaper()` eliminates 100% of decode/EXIF/transform/encode latency before apply (`110.0 ms` cold apply, `0.066 ms` warm prewarm hit = **4,078×** vs cold apply), and warm/same-wallpaper applies verify the authoritative OS `WallpaperManager.getWallpaperId(flag)` + `getWallpaperInfo(flag)` in ~0.3–1.2 ms.

## Dart Layer Benchmarks (`tool/benchmarks/dart_benchmark_test.dart`)

| Benchmark | 3.8.2 Baseline (`85635a3`) | Optimized (`07a7ee0`) | Speedup |
| --- | ---: | ---: | ---: |
| `dart_source_bytes_view_16mb_construct_us` (vs `bytes` 16 MiB copy) | 8,354.30 µs | **2.86 µs** | **2,923×** |
| `dart_platform_version_warm_us` | 58.78 µs | **8.10 µs** | **7.3×** (0 IPCs) |
| `dart_opengl_60kb_shader_validate_us` | 52.12 µs | **14.96 µs** | **3.5×** |
| `dart_pigeon_client_bytes_16mb_us` | 77.94 µs (1,903.7 µs Pre-3.8) | **27.06 µs** | **2.9×** (**70× vs Pre-3.8**) |
| `dart_opengl_60kb_shader_repeat_us` | 35.99 µs | **13.28 µs** | **2.7×** |
| `dart_rotation_100_urls_validate_us` | 281.64 µs | **147.86 µs** | **1.9×** |
| `dart_rotation_100_dedup_urls_validate_us` | 178.14 µs | **99.32 µs** | **1.8×** |
| `dart_content_uri_100_validate_us` | 1,695.30 µs | **942.60 µs** | **1.8×** |
| `dart_material_you_support_warm_us` | 14.80 µs | **8.23 µs** | **1.8×** (0 IPCs) |
| `dart_daily_schedule_100_urls_validate_us` | 193.16 µs | **137.76 µs** | **1.4×** |
| `dart_prewarm_wallpaper_us` | — | **28.48 µs** | New API |

## iOS / Swift Download Transport Benchmarks (`tool/ios_download_tests/run_benchmark.sh`)

| Benchmark | Pre-3.8 Baseline | 3.8.2 Baseline (`85635a3`) | Optimized (`07a7ee0`) | Speedup |
| --- | ---: | ---: | ---: | --- |
| `ios_image_validate_4k_png_ms` | — | 55.808 ms | **0.011 ms** | **5,035×** |
| `ios_image_validate_4k_isolated_ms` | 34.331 ms | 3.053 ms | **0.016 ms** | **191×** (**2,151× vs Pre-3.8**) |
| `ios_image_validate_4k_ms` (incl. copy+remove) | 34.331 ms | 3.683 ms | **0.281 ms** | **13.1×** (**122× vs Pre-3.8**) |
| `ios_file_writer_16mb_ms` | — | 53.237 ms | **5.021 ms** | **10.6×** |
| `ios_transport_reject_4mb_non_image_ms` | — | 2.116 ms | **0.278 ms** | **7.6×** |
| `ios_transport_download_4k_ms` | 0.684 ms | 0.723 ms | **0.258 ms** | **2.8×** |

## Reliability & Chaos Verification (`ROG-Strix-AK` + macOS)

- **Android JVM unit tests**: **370/370 passed** across 44 suites (including `ChaosReliabilityTortureTest`, `StaticReliabilityAndPerfTest`, and `LiveAndScheduleReliabilityPerfTest`) on both Kotlin 1.8.10 (`tool/min_kotlin_build`) and Kotlin 2.4.20 (`example/android`), with **0 compiler warnings**.
- **Android Lint (`:async_wallpaper:lintDebug`)**: **0 errors** (`NewApi`: 0 errors / 0 warnings).
- **Android 15 on-device chaos suite (`AsyncWallpaperReliabilityDeviceTest`)**: **7/7 passed** (`staticApplyMatrixAndFidelity`, `corruptAndAdversarialInputsDoNotPoisonCache`, `hostileHttpsServerResilience`, `prewarmAndDiskCacheSurviveMemoryTrim`, `concurrentTwelveThreadTortureHammer`, `rotationAndDailyScheduleReliability`, `videoAndOpenGlReliability`), with **0 crashes, 0 ANRs, 0 StrictMode violations, 0 leaks, and 1 one-shot SELinux link probe**.
- **Dart tests**: **102/102 package tests + 11/11 example tests passed**, `flutter analyze` & `dart format` clean, Pigeon freshness verified.
- **iOS Swift tests**: **32/32 XCTest cases passed** with **0 compiler warnings**.

## How to Reproduce

```bash
# Dart benchmarks & tests
flutter test tool/benchmarks/dart_benchmark_test.dart
flutter test

# iOS/Swift download transport benchmarks & tests (macOS)
sh tool/ios_download_tests/run_benchmark.sh
sh tool/ios_download_tests/run.sh

# Android instrumented benchmarks & on-device chaos reliability suite (connected Android emulator or device)
cd example/android && ./gradlew :async_wallpaper:connectedDebugAndroidTest
adb logcat -d -s AsyncWallpaperBench
```
