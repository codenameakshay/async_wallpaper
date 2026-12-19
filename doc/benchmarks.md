# async_wallpaper Performance Benchmarks

All Android measurements were captured on a real Android 15 (API 35) x86_64 emulator (`Pool_1`, `720x1600`, `ROG-Strix-AK`) running `AsyncWallpaperBenchmarkTest` (`./gradlew :async_wallpaper:connectedDebugAndroidTest`). Dart and iOS/Swift download transport measurements were captured on macOS.

## Android 15 Emulator Benchmarks (`ROG-Strix-AK`, API 35, `720x1600`)

Total instrumented suite runtime: **26.32 s → 11.66 s**.

| Benchmark | Baseline Median | Optimized Median (Best/Min) | Speedup |
| --- | ---: | ---: | ---: |
| `daily_schedule_fail_fast_24_entries` | 1,384.788 ms | **0.891 – 1.676 ms** | **826× – 1,555×** |
| `static_apply_same_wallpaper_warm` | 225.072 ms | **0.458 ms** (0.203 ms min) | **492×** (1,109× min) |
| `video_prepare_10mb_file_warm` | 57.985 ms | **0.170 ms** (0.160 ms min) | **341×** |
| `opengl_shader_static_validate_16kb_warm` | 3.877 ms | **0.013 ms** (0.011 ms min) | **308×** |
| `opengl_stage_driver_check_warm` | 11.999 ms | **0.050 ms** (0.044 ms min) | **240×** |
| `capabilities_snapshot_warm` | 3.014 ms | **0.018 ms** | **163×** |
| `bitmap_transform_identity_opaque` | 2.770 ms | **0.019 ms** | **149×** |
| `daily_schedule_get_status_24_entries` | 0.950 ms | **0.064 ms** (0.046 ms min) | **14.8×** |
| `video_promote_pending` | 41.712 ms | **5.043 ms** (3.738 ms min) | **8.3×** |
| `rotation_get_status` | 0.082 ms | **0.014 ms** | **5.9×** |
| `static_apply_12mp_exif_home_cold` | 1,238.405 ms | **233.842 ms** (153.480 ms min) | **5.3×** (8.1× min) |
| `static_apply_12mp_home_then_lock_warm` | 851.674 ms | **158.460 – 237.343 ms** | **3.6× – 5.4×** |
| `daily_schedule_start_24_entries` | 1,326.591 ms | **271.201 – 366.411 ms** | **3.6× – 4.9×** |
| `daily_schedule_math_next_switch_100x100` | 2.445 ms | **0.686 ms** (0.229 ms min) | **3.6× – 8.5×** |
| `opengl_store_stage_activate_cleanup` | 21.386 ms | **6.161 ms** | **3.5×** |
| `static_apply_12mp_both_cold` | 807.439 ms | **248.633 ms** (144.254 ms min) | **3.2×** (5.6× min) |
| `rotation_start_12_wallpapers_4k` | 771.542 ms | **361.787 – 420.046 ms** (233.748 ms min) | **2.1× – 3.3×** |
| `static_apply_url_4k_warm_lock` | 283.968 ms | **110.545 ms** | **2.6×** |
| `capabilities_snapshot_cold` | 21.300 ms | **10.849 ms** | **2.0×** |
| `download_validate_and_save_mediastore_4k` | 165.002 ms | **90.412 – 103.904 ms** (65.214 ms min) | **1.6× – 2.5×** |
| `opengl_stage_driver_check_cold` | 67.168 ms | **37.667 ms** | **1.8×** |
| `opengl_texture_upload_2048` | 99.201 ms | **56.809 ms** | **1.7×** |
| `static_apply_bytes_4k_home_cold` | 371.946 ms | **249.599 ms** | **1.5×** |
| `static_apply_exact_display_home_cold` | 236.364 ms | **163.532 ms** (144.156 ms min) | **1.4× – 1.6×** |

> **Note on Android OS floor:** Cold static applies bottom out around ~110–160 ms on Android 15 because `WallpaperManager.setStream()` synchronously transfers the image across Binder into `system_server`, runs `WallpaperManagerService.generateCrop()`, and `fsync()`s `/data/system/users/0/wallpaper` before returning. Warm/same-wallpaper applies verify the authoritative OS `WallpaperManager.getWallpaperId(flag)` and return in ~0.2–0.5 ms.

## Dart Layer Benchmarks (`tool/benchmarks/dart_benchmark_test.dart`)

| Benchmark | Baseline | Optimized | Speedup |
| --- | ---: | ---: | ---: |
| `dart_pigeon_client_bytes_16mb_us` (vs 16 MiB copy) | 1,903.73 µs | **32.48 µs** | **58.6×** |
| `dart_daily_schedule_100_urls_validate_us` | 963.38 µs | **117.96 µs** | **8.2×** |
| `dart_rotation_100_urls_validate_us` | 1,054.28 µs | **129.50 µs** | **8.1×** |
| `dart_material_you_support_warm_us` | 37.79 µs | **8.31 µs** | **4.5×** (0 IPCs) |
| `dart_opengl_60kb_shader_validate_us` | 90.42 µs | **28.16 µs** | **3.2×** |

## iOS / Swift Download Transport Benchmarks (`tool/ios_download_tests/run_benchmark.sh`)

| Benchmark | Baseline | Optimized | Speedup |
| --- | ---: | ---: | ---: |
| `ios_image_validate_4k_ms` | 34.331 ms | **2.770 ms** | **12.4×** |
| `ios_transport_download_4k_ms` | 0.684 ms | **0.288 ms** | **2.4×** |

## How to Reproduce

```bash
# Dart benchmarks
flutter test tool/benchmarks/dart_benchmark_test.dart

# iOS/Swift download transport benchmarks (macOS)
sh tool/ios_download_tests/run_benchmark.sh

# Android instrumented benchmarks (connected Android emulator or device)
cd example/android && ./gradlew :async_wallpaper:connectedDebugAndroidTest
adb logcat -d -s AsyncWallpaperBench
```
