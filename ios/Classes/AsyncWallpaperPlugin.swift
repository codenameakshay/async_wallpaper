import Flutter
import Foundation
import Photos
import UIKit

public class AsyncWallpaperPlugin: NSObject, FlutterPlugin, WallpaperApi {
  private let transportLock = NSLock()
  private var downloadTransport: WallpaperDownloadTransport?
  private var isDetached = false
  private var didScheduleSweep = false

  public static func register(with registrar: FlutterPluginRegistrar) {
    let instance = AsyncWallpaperPlugin()
    WallpaperApiSetup.setUp(binaryMessenger: registrar.messenger(), api: instance)
  }

  public func detachFromEngine(for registrar: FlutterPluginRegistrar) {
    WallpaperApiSetup.setUp(binaryMessenger: registrar.messenger(), api: nil)
    let transportToInvalidate: WallpaperDownloadTransport?
    transportLock.lock()
    isDetached = true
    transportToInvalidate = downloadTransport
    downloadTransport = nil
    transportLock.unlock()
    transportToInvalidate?.cancelAllAndInvalidate()
  }

  private func getOrCreateDownloadTransport() -> WallpaperDownloadTransport? {
    let shouldSweep: Bool
    let transport: WallpaperDownloadTransport?
    transportLock.lock()
    if isDetached {
      transport = nil
      shouldSweep = false
    } else {
      if let existing = downloadTransport {
        transport = existing
      } else {
        let created = WallpaperDownloadTransport()
        downloadTransport = created
        transport = created
      }
      if !didScheduleSweep {
        didScheduleSweep = true
        shouldSweep = true
      } else {
        shouldSweep = false
      }
    }
    transportLock.unlock()

    if shouldSweep {
      DispatchQueue.global(qos: .utility).async {
        WallpaperDownloadTransport.sweepOrphanedTemporaryFiles()
      }
    }
    return transport
  }

  func getPlatformVersion(completion: @escaping (Result<String, Error>) -> Void) {
    completion(.success("iOS \(UIDevice.current.systemVersion)"))
  }

  func checkMaterialYouSupport(
    completion: @escaping (Result<MaterialYouSupportData, Error>) -> Void
  ) {
    completion(
      .success(
        MaterialYouSupportData(
          isSupported: false,
          androidVersion: "Unsupported on iOS",
          sdkInt: 0
        )
      )
    )
  }

  func getCapabilities(
    completion: @escaping (Result<WallpaperCapabilitiesData, Error>) -> Void
  ) {
    completion(
      .success(
        WallpaperCapabilitiesData(
          supportsStaticWallpaper: false,
          supportsLiveWallpaper: false,
          supportsOpenGlLiveWallpaper: false,
          supportsHomeWallpaper: false,
          supportsLockWallpaper: false,
          supportsBothWallpapers: false,
          canSetWallpaper: false,
          hasSystemWallpaperPicker: false,
          requiresForeground: false,
          manufacturer: "Apple",
          sdkInt: 0
        )
      )
    )
  }

  func applyWallpaper(
    request: StaticWallpaperRequestData,
    completion: @escaping (Result<OperationResultData, Error>) -> Void
  ) {
    completion(.success(unsupportedResult(target: request.target, operation: "static wallpaper")))
  }

  func prewarmWallpaper(
    request: StaticWallpaperRequestData,
    completion: @escaping (Result<Bool, Error>) -> Void
  ) {
    completion(.success(false))
  }

  func prepareVideoWallpaper(
    request: VideoWallpaperRequestData,
    completion: @escaping (Result<OperationResultData, Error>) -> Void
  ) {
    completion(.success(unsupportedResult(target: request.target, operation: "video wallpaper")))
  }

  func openLiveWallpaperPreview(
    request: VideoWallpaperRequestData,
    completion: @escaping (Result<OperationResultData, Error>) -> Void
  ) {
    completion(.success(unsupportedResult(target: request.target, operation: "live wallpaper preview")))
  }

  func applyOpenGlWallpaper(
    request: OpenGlWallpaperRequestData,
    completion: @escaping (Result<OperationResultData, Error>) -> Void
  ) {
    completion(.success(unsupportedResult(target: request.target, operation: "OpenGL wallpaper")))
  }

  func getLiveWallpaperScreens(
    completion: @escaping (Result<LiveWallpaperScreensData, Error>) -> Void
  ) {
    let none = LiveScreenStateData(showsThisWallpaper: false, contentTag: nil)
    completion(.success(LiveWallpaperScreensData(perScreen: false, home: none, lock: none)))
  }

  func setMaterialYouWallpaper(
    url: String,
    completion: @escaping (Result<Bool, Error>) -> Void
  ) {
    completion(.success(false))
  }

  func openWallpaperChooser(completion: @escaping (Result<Bool, Error>) -> Void) {
    completion(.success(false))
  }

  func downloadWallpaper(url: String, completion: @escaping (Result<Bool, Error>) -> Void) {
    guard let remoteUrl = WallpaperDownloadTransport.normalizeHttpsUrl(from: url) else {
      NSLog("AsyncWallpaper: rejected invalid HTTPS download URL.")
      completeOnMain(.success(false), completion)
      return
    }
    guard hasPhotoLibraryUsageDescription() else {
      NSLog(
        "AsyncWallpaper: missing NSPhotoLibraryAddUsageDescription in Info.plist; refusing to access Photos."
      )
      completeOnMain(.success(false), completion)
      return
    }

    requestPhotoLibraryPermission { granted in
      guard granted else {
        NSLog("AsyncWallpaper: Photos add-only permission not granted.")
        self.completeOnMain(.success(false), completion)
        return
      }
      guard let transport = self.getOrCreateDownloadTransport() else {
        NSLog("AsyncWallpaper: plugin detached before download could start.")
        self.completeOnMain(.success(false), completion)
        return
      }

      transport.download(from: remoteUrl) { result in
        switch result {
        case .failure(let error):
          NSLog("AsyncWallpaper: download failed with error: %@", String(describing: error))
          self.completeOnMain(.success(false), completion)
          return
        case .success(let imageUrl):
          DispatchQueue.global(qos: .userInitiated).async {
            guard let photoUrl = WallpaperDownloadImage.prepareForPhotos(at: imageUrl) else {
              NSLog("AsyncWallpaper: downloaded file failed image validation or preparation.")
              unlinkFile(at: imageUrl)
              self.completeOnMain(.success(false), completion)
              return
            }

            PHPhotoLibrary.shared().performChanges({
              let options = PHAssetResourceCreationOptions()
              options.shouldMoveFile = true
              let creationRequest = PHAssetCreationRequest.forAsset()
              creationRequest.addResource(with: .photo, fileURL: photoUrl, options: options)
            }) { saved, error in
              if !saved {
                unlinkFile(at: photoUrl)
                if let error {
                  NSLog(
                    "AsyncWallpaper: failed to save wallpaper to Photos: %@",
                    error.localizedDescription
                  )
                }
              }
              self.completeOnMain(.success(saved), completion)
            }
          }
        }
      }
    }
  }

  func startWallpaperRotation(
    config: WallpaperRotationConfigData,
    completion: @escaping (Result<Bool, Error>) -> Void
  ) {
    completion(.success(false))
  }

  func stopWallpaperRotation(completion: @escaping (Result<Bool, Error>) -> Void) {
    completion(.success(false))
  }

  func getWallpaperRotationStatus(
    completion: @escaping (Result<WallpaperRotationStatusData, Error>) -> Void
  ) {
    completion(
      .success(
        WallpaperRotationStatusData(
          isRunning: false,
          nextRunEpochMs: 0,
          currentIndex: 0,
          cachedCount: 0,
          totalCount: 0,
          lastError: nil,
          effectiveIntervalMinutes: 0
        )
      )
    )
  }

  func rotateWallpaperNow(completion: @escaping (Result<Bool, Error>) -> Void) {
    completion(.success(false))
  }

  func startDailySchedule(
    request: DailyScheduleRequestData,
    completion: @escaping (Result<Bool, Error>) -> Void
  ) {
    completion(.success(false))
  }

  func stopDailySchedule(completion: @escaping (Result<Bool, Error>) -> Void) {
    completion(.success(false))
  }

  func applyCurrentScheduleEntry(
    completion: @escaping (Result<DailyScheduleApplyResultData, Error>) -> Void
  ) {
    completion(.success(DailyScheduleApplyResultData(outcome: .notRunning, entryIndex: nil)))
  }

  func getDailyScheduleStatus(
    completion: @escaping (Result<DailyScheduleStatusData, Error>) -> Void
  ) {
    completion(
      .success(
        DailyScheduleStatusData(
          mode: WallpaperScheduleModeData.none,
          entryCount: 0,
          currentEntryIndex: nil,
          lastAppliedEntryIndex: nil,
          nextSwitchEpochMs: 0,
          lastError: nil
        )
      )
    )
  }

  private func completeOnMain<T>(
    _ result: Result<T, Error>,
    _ completion: @escaping (Result<T, Error>) -> Void
  ) {
    if Thread.isMainThread {
      completion(result)
    } else {
      DispatchQueue.main.async {
        completion(result)
      }
    }
  }

  private func hasPhotoLibraryUsageDescription() -> Bool {
    if Bundle.main.object(forInfoDictionaryKey: "NSPhotoLibraryAddUsageDescription") != nil {
      return true
    }
    if #available(iOS 14, *) {
      return false
    }
    return Bundle.main.object(forInfoDictionaryKey: "NSPhotoLibraryUsageDescription") != nil
  }

  private func requestPhotoLibraryPermission(_ completion: @escaping (Bool) -> Void) {
    if #available(iOS 14, *) {
      let status = PHPhotoLibrary.authorizationStatus(for: .addOnly)
      switch status {
      case .authorized, .limited:
        completion(true)
      case .notDetermined:
        PHPhotoLibrary.requestAuthorization(for: .addOnly) { newStatus in
          completion(newStatus == .authorized || newStatus == .limited)
        }
      default:
        completion(false)
      }
    } else {
      // The legacy authorization API requests read/write access and requires
      // NSPhotoLibraryUsageDescription. This plugin only adds assets, so let
      // performChanges trigger the add-only prompt described by
      // NSPhotoLibraryAddUsageDescription on iOS 13.
      completion(true)
    }
  }

  private func unsupportedResult(
    target: WallpaperTargetData?,
    operation: String
  ) -> OperationResultData {
    OperationResultData(
      status: .unsupported,
      requestedTarget: target ?? .home,
      errorCode: "not-implemented",
      errorMessage: "The structured \(operation) endpoint is not available on iOS."
    )
  }
}
