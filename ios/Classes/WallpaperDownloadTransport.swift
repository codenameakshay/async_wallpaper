import Foundation

#if canImport(Darwin)
  import Darwin
#elseif canImport(Glibc)
  import Glibc
#elseif canImport(Musl)
  import Musl
#endif

#if canImport(FoundationNetworking)
  import FoundationNetworking
#endif

enum WallpaperDownloadTransportError: Error, Equatable {
  case invalidUrl
  case insecureRedirect
  case missingHttpResponse
  case httpStatus(Int)
  case tooLarge
  case emptyResponse
  case temporaryFileFailure
  case transportFailure
}

#if canImport(ImageIO)
  import ImageIO
  #if canImport(UniformTypeIdentifiers)
    import UniformTypeIdentifiers
  #endif
  #if os(iOS) && canImport(MobileCoreServices)
    import MobileCoreServices
  #endif

  enum WallpaperDownloadImage {
    /// Validates a downloaded image and renames it with the file extension of its decoded type.
    ///
    /// Photos validates a resource file by its extension, so it rejects the extension-less
    /// temporary download (PHPhotosErrorDomain 3302) even when a type identifier is supplied.
    /// Returns nil, leaving the file at [url], when the image cannot be decoded or renamed.
    static func prepareForPhotos(at url: URL, maxPixelSize: Int = 64) -> URL? {
      guard let type = typeIdentifier(at: url, maxPixelSize: maxPixelSize),
        let pathExtension = filenameExtension(for: type)
      else {
        return nil
      }
      let namedUrl = url.deletingPathExtension().appendingPathExtension(pathExtension)
      do {
        try FileManager.default.moveItem(at: url, to: namedUrl)
      } catch {
        return nil
      }
      return namedUrl
    }

    /// The image type ImageIO decodes from the bytes, or nil when it cannot create a thumbnail.
    static func typeIdentifier(at url: URL, maxPixelSize: Int = 64) -> String? {
      guard let source = CGImageSourceCreateWithURL(url as CFURL, nil),
        CGImageSourceGetCount(source) > 0,
        let type = CGImageSourceGetType(source)
      else {
        return nil
      }
      let thumbnailOptions =
        [
          kCGImageSourceCreateThumbnailFromImageAlways: true,
          kCGImageSourceThumbnailMaxPixelSize: maxPixelSize,
          kCGImageSourceShouldCacheImmediately: true,
        ] as CFDictionary
      guard CGImageSourceCreateThumbnailAtIndex(source, 0, thumbnailOptions) != nil else {
        return nil
      }
      return type as String
    }

    private static func filenameExtension(for type: String) -> String? {
      #if canImport(UniformTypeIdentifiers)
        if #available(iOS 14.0, macOS 11.0, *) {
          return UTType(type)?.preferredFilenameExtension
        }
      #endif
      #if os(iOS) && canImport(MobileCoreServices)
        return UTTypeCopyPreferredTagWithClass(type as CFString, kUTTagClassFilenameExtension)?
          .takeRetainedValue() as String?
      #else
        return nil
      #endif
    }
  }
#endif

enum WallpaperDownloadFileWriter {
  static func writeAll(
    _ data: Data,
    write: (UnsafePointer<UInt8>, Int) throws -> Int
  ) throws {
    for region in data.regions {
      try region.withUnsafeBytes { rawBuffer in
        guard let baseAddress = rawBuffer.bindMemory(to: UInt8.self).baseAddress,
          !rawBuffer.isEmpty
        else {
          return
        }
        try writeBuffer(baseAddress, count: rawBuffer.count, write: write)
      }
    }
  }

  @inline(__always)
  static func writeBuffer(
    _ baseAddress: UnsafePointer<UInt8>,
    count: Int,
    write: (UnsafePointer<UInt8>, Int) throws -> Int
  ) throws {
    var written = 0
    while written < count {
      let remaining = count - written
      let wrote = try write(baseAddress.advanced(by: written), remaining)
      guard wrote > 0, wrote <= remaining else {
        throw WallpaperDownloadTransportError.temporaryFileFailure
      }
      written += wrote
    }
  }
}

private func isSecureHttpsUrl(_ url: URL?) -> Bool {
  guard let url,
    let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
  else {
    return false
  }
  return components.scheme?.lowercased() == "https"
    && components.host?.isEmpty == false
    && components.user == nil
    && components.password == nil
}

private func openTemporaryDownloadFile() throws -> (URL, Int32) {
  let url = FileManager.default.temporaryDirectory
    .appendingPathComponent("async-wallpaper-\(UUID().uuidString).download")
  let fd: Int32 = url.withUnsafeFileSystemRepresentation { path in
    guard let path else { return -1 }
    #if canImport(Darwin)
      return Darwin.open(path, O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC, mode_t(0o600))
    #elseif canImport(Glibc)
      return Glibc.open(path, O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC, mode_t(0o600))
    #elseif canImport(Musl)
      return Musl.open(path, O_CREAT | O_EXCL | O_WRONLY | O_CLOEXEC, mode_t(0o600))
    #else
      return -1
    #endif
  }
  guard fd >= 0 else {
    throw WallpaperDownloadTransportError.temporaryFileFailure
  }
  return (url, fd)
}

private func posixWriteAll(fd: Int32, pointer: UnsafePointer<UInt8>, count: Int) throws {
  try WallpaperDownloadFileWriter.writeBuffer(pointer, count: count) { ptr, remaining in
    while true {
      #if canImport(Darwin)
        let wrote = Darwin.write(fd, ptr, remaining)
      #elseif canImport(Glibc)
        let wrote = Glibc.write(fd, ptr, remaining)
      #elseif canImport(Musl)
        let wrote = Musl.write(fd, ptr, remaining)
      #else
        let wrote = -1
      #endif
      if wrote < 0 {
        if errno == EINTR { continue }
        throw WallpaperDownloadTransportError.temporaryFileFailure
      }
      return wrote
    }
  }
}

@discardableResult
private func closeFileDescriptor(_ fd: Int32) -> Bool {
  #if canImport(Darwin)
    return Darwin.close(fd) == 0
  #elseif canImport(Glibc)
    return Glibc.close(fd) == 0
  #elseif canImport(Musl)
    return Musl.close(fd) == 0
  #else
    return false
  #endif
}

private func unlinkFile(at url: URL) {
  _ = url.withUnsafeFileSystemRepresentation { path in
    guard let path else { return Int32(-1) }
    #if canImport(Darwin)
      return Darwin.unlink(path)
    #elseif canImport(Glibc)
      return Glibc.unlink(path)
    #elseif canImport(Musl)
      return Musl.unlink(path)
    #else
      return -1
    #endif
  }
}

/// Streams HTTPS responses to bounded temporary files over a shared reusable URLSession.
final class WallpaperDownloadTransport: @unchecked Sendable {
  static let maximumDownloadBytes = 64 * 1024 * 1024
  private static let requestTimeoutSeconds: TimeInterval = 20
  private static let resourceTimeoutSeconds: TimeInterval = 120

  static func isAllowedRedirect(to url: URL?) -> Bool {
    isSecureHttpsUrl(url)
  }

  private let maximumBytes: Int
  private let serialQueue: DispatchQueue
  private let delegate: WallpaperDownloadSessionDelegate
  private let session: URLSession

  init(
    maximumBytes: Int = WallpaperDownloadTransport.maximumDownloadBytes,
    configuration: URLSessionConfiguration = .ephemeral
  ) {
    self.maximumBytes = max(0, maximumBytes)
    let sessionConfig = (configuration.copy() as? URLSessionConfiguration) ?? configuration
    sessionConfig.timeoutIntervalForRequest = Self.requestTimeoutSeconds
    sessionConfig.timeoutIntervalForResource = Self.resourceTimeoutSeconds

    let serialQueue = DispatchQueue(
      label: "com.asyncwallpaper.download.transport",
      qos: .userInitiated
    )
    let delegateQueue = OperationQueue()
    delegateQueue.maxConcurrentOperationCount = 1
    delegateQueue.underlyingQueue = serialQueue

    // Ownership is a DAG: WallpaperDownloadTransport -> session -> delegate.
    // The delegate holds no reference back to transport or session, so releasing
    // WallpaperDownloadTransport runs deinit and invalidates the session cleanly.
    let delegate = WallpaperDownloadSessionDelegate()
    self.serialQueue = serialQueue
    self.delegate = delegate
    self.session = URLSession(
      configuration: sessionConfig,
      delegate: delegate,
      delegateQueue: delegateQueue
    )
  }

  deinit {
    let session = self.session
    serialQueue.async {
      session.finishTasksAndInvalidate()
    }
  }

  func download(from url: URL, completion: @escaping (Result<URL, Error>) -> Void) {
    guard isSecureHttpsUrl(url) else {
      completion(.failure(WallpaperDownloadTransportError.invalidUrl))
      return
    }

    let session = self.session
    let delegate = self.delegate
    let maximumBytes = self.maximumBytes
    serialQueue.async {
      let task = session.dataTask(with: url)
      delegate.register(task: task, maximumBytes: maximumBytes, completion: completion)
      task.resume()
    }
  }
}

// All mutable state is accessed strictly on the serial queue backing URLSession's delegateQueue.
private final class WallpaperDownloadSessionDelegate: NSObject, URLSessionDataDelegate,
  @unchecked Sendable
{
  private static let writeBufferCapacity = 128 * 1024
  private static let maxPooledBuffers = 2

  private final class TaskState {
    let task: URLSessionDataTask
    let maximumBytes: Int
    let completion: (Result<URL, Error>) -> Void
    var temporaryFile: URL?
    var fileDescriptor: Int32 = -1
    var writeBuffer: UnsafeMutablePointer<UInt8>?
    var bufferedCount = 0
    var receivedBytes = 0
    var receivedHttpResponse = false

    init(
      task: URLSessionDataTask,
      maximumBytes: Int,
      completion: @escaping (Result<URL, Error>) -> Void
    ) {
      self.task = task
      self.maximumBytes = maximumBytes
      self.completion = completion
    }

    func flushBuffer() throws {
      guard bufferedCount > 0, fileDescriptor >= 0, let writeBuffer else { return }
      let count = bufferedCount
      bufferedCount = 0
      try posixWriteAll(fd: fileDescriptor, pointer: writeBuffer, count: count)
    }

    func append(_ data: Data, capacity: Int) throws {
      guard fileDescriptor >= 0, let writeBuffer else {
        throw WallpaperDownloadTransportError.temporaryFileFailure
      }
      for region in data.regions {
        try region.withUnsafeBytes { rawBuffer in
          guard let src = rawBuffer.bindMemory(to: UInt8.self).baseAddress,
            !rawBuffer.isEmpty
          else {
            return
          }
          let len = rawBuffer.count
          if len <= capacity - bufferedCount {
            memcpy(writeBuffer.advanced(by: bufferedCount), src, len)
            bufferedCount += len
            if bufferedCount == capacity {
              try flushBuffer()
            }
            return
          }

          if bufferedCount == 0 {
            try posixWriteAll(fd: fileDescriptor, pointer: src, count: len)
            return
          }

          let head = capacity - bufferedCount
          memcpy(writeBuffer.advanced(by: bufferedCount), src, head)
          bufferedCount = capacity
          try flushBuffer()

          let tailPtr = src.advanced(by: head)
          let tailLen = len - head
          if tailLen >= capacity {
            try posixWriteAll(fd: fileDescriptor, pointer: tailPtr, count: tailLen)
          } else if tailLen > 0 {
            memcpy(writeBuffer, tailPtr, tailLen)
            bufferedCount = tailLen
          }
        }
      }
    }

    func discardResources() {
      if fileDescriptor >= 0 {
        _ = closeFileDescriptor(fileDescriptor)
        fileDescriptor = -1
      }
      bufferedCount = 0
      if let temporaryFile {
        unlinkFile(at: temporaryFile)
        self.temporaryFile = nil
      }
      if let writeBuffer {
        writeBuffer.deallocate()
        self.writeBuffer = nil
      }
    }
  }

  private var tasks: [Int: TaskState] = [:]
  private var bufferPool: [UnsafeMutablePointer<UInt8>] = []

  deinit {
    for (_, state) in tasks {
      state.discardResources()
    }
    tasks.removeAll()
    for buffer in bufferPool {
      buffer.deallocate()
    }
    bufferPool.removeAll()
  }

  func register(
    task: URLSessionDataTask,
    maximumBytes: Int,
    completion: @escaping (Result<URL, Error>) -> Void
  ) {
    tasks[task.taskIdentifier] = TaskState(
      task: task,
      maximumBytes: maximumBytes,
      completion: completion
    )
  }

  func urlSession(
    _ session: URLSession,
    dataTask: URLSessionDataTask,
    didReceive response: URLResponse,
    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void
  ) {
    guard let state = tasks[dataTask.taskIdentifier] else {
      completionHandler(.cancel)
      return
    }
    guard let httpResponse = response as? HTTPURLResponse else {
      finish(
        taskIdentifier: dataTask.taskIdentifier,
        result: .failure(WallpaperDownloadTransportError.missingHttpResponse)
      )
      completionHandler(.cancel)
      return
    }
    guard isSecureHttpsUrl(response.url) else {
      finish(
        taskIdentifier: dataTask.taskIdentifier,
        result: .failure(WallpaperDownloadTransportError.insecureRedirect)
      )
      completionHandler(.cancel)
      return
    }
    if (300..<400).contains(httpResponse.statusCode),
      let location = httpResponse.value(forHTTPHeaderField: "Location"),
      let redirectUrl = URL(string: location, relativeTo: response.url)?.absoluteURL,
      !isSecureHttpsUrl(redirectUrl)
    {
      finish(
        taskIdentifier: dataTask.taskIdentifier,
        result: .failure(WallpaperDownloadTransportError.insecureRedirect)
      )
      completionHandler(.cancel)
      return
    }
    guard (200..<300).contains(httpResponse.statusCode) else {
      finish(
        taskIdentifier: dataTask.taskIdentifier,
        result: .failure(WallpaperDownloadTransportError.httpStatus(httpResponse.statusCode))
      )
      completionHandler(.cancel)
      return
    }
    if httpResponse.expectedContentLength > Int64(state.maximumBytes) {
      finish(
        taskIdentifier: dataTask.taskIdentifier,
        result: .failure(WallpaperDownloadTransportError.tooLarge)
      )
      completionHandler(.cancel)
      return
    }
    state.receivedHttpResponse = true
    completionHandler(.allow)
  }

  func urlSession(
    _ session: URLSession,
    task: URLSessionTask,
    willPerformHTTPRedirection response: HTTPURLResponse,
    newRequest request: URLRequest,
    completionHandler: @escaping (URLRequest?) -> Void
  ) {
    guard tasks[task.taskIdentifier] != nil else {
      completionHandler(nil)
      return
    }
    guard WallpaperDownloadTransport.isAllowedRedirect(to: request.url) else {
      finish(
        taskIdentifier: task.taskIdentifier,
        result: .failure(WallpaperDownloadTransportError.insecureRedirect)
      )
      completionHandler(nil)
      return
    }
    completionHandler(request)
  }

  func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
    guard let state = tasks[dataTask.taskIdentifier] else { return }
    guard state.receivedHttpResponse else {
      finish(
        taskIdentifier: dataTask.taskIdentifier,
        result: .failure(WallpaperDownloadTransportError.missingHttpResponse),
        cancelTask: true
      )
      return
    }
    guard !data.isEmpty else { return }
    guard data.count <= state.maximumBytes - state.receivedBytes else {
      finish(
        taskIdentifier: dataTask.taskIdentifier,
        result: .failure(WallpaperDownloadTransportError.tooLarge),
        cancelTask: true
      )
      return
    }
    do {
      if state.fileDescriptor < 0 {
        let (url, fd) = try openTemporaryDownloadFile()
        state.temporaryFile = url
        state.fileDescriptor = fd
        state.writeBuffer = borrowBuffer()
      }
      try state.append(data, capacity: Self.writeBufferCapacity)
      state.receivedBytes += data.count
    } catch {
      finish(taskIdentifier: dataTask.taskIdentifier, result: .failure(error), cancelTask: true)
    }
  }

  func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
    guard let state = tasks[task.taskIdentifier] else { return }
    if error != nil {
      finish(
        taskIdentifier: task.taskIdentifier,
        result: .failure(WallpaperDownloadTransportError.transportFailure)
      )
    } else if !state.receivedHttpResponse {
      finish(
        taskIdentifier: task.taskIdentifier,
        result: .failure(WallpaperDownloadTransportError.missingHttpResponse)
      )
    } else if state.receivedBytes == 0 {
      finish(
        taskIdentifier: task.taskIdentifier,
        result: .failure(WallpaperDownloadTransportError.emptyResponse)
      )
    } else if let temporaryFile = state.temporaryFile {
      finish(taskIdentifier: task.taskIdentifier, result: .success(temporaryFile))
    } else {
      finish(
        taskIdentifier: task.taskIdentifier,
        result: .failure(WallpaperDownloadTransportError.temporaryFileFailure)
      )
    }
  }

  func urlSession(_ session: URLSession, didBecomeInvalidWithError error: Error?) {
    let remainingIds = Array(tasks.keys)
    for taskIdentifier in remainingIds {
      finish(
        taskIdentifier: taskIdentifier,
        result: .failure(WallpaperDownloadTransportError.transportFailure)
      )
    }
  }

  private func borrowBuffer() -> UnsafeMutablePointer<UInt8> {
    if let buffer = bufferPool.popLast() {
      return buffer
    }
    return UnsafeMutablePointer<UInt8>.allocate(capacity: Self.writeBufferCapacity)
  }

  private func returnBuffer(_ buffer: UnsafeMutablePointer<UInt8>) {
    if bufferPool.count < Self.maxPooledBuffers {
      bufferPool.append(buffer)
    } else {
      buffer.deallocate()
    }
  }

  private func finish(
    taskIdentifier: Int,
    result: Result<URL, Error>,
    cancelTask: Bool = false
  ) {
    guard let state = tasks.removeValue(forKey: taskIdentifier) else { return }

    var finalResult = result
    if case .success = result {
      do {
        try state.flushBuffer()
        if state.fileDescriptor >= 0 {
          let closed = closeFileDescriptor(state.fileDescriptor)
          state.fileDescriptor = -1
          if !closed {
            throw WallpaperDownloadTransportError.temporaryFileFailure
          }
        }
      } catch {
        finalResult = .failure(error)
      }
    }

    if case .failure = finalResult {
      if state.fileDescriptor >= 0 {
        _ = closeFileDescriptor(state.fileDescriptor)
        state.fileDescriptor = -1
      }
      state.bufferedCount = 0
      if let temporaryFile = state.temporaryFile {
        unlinkFile(at: temporaryFile)
        state.temporaryFile = nil
      }
      if cancelTask {
        state.task.cancel()
      }
    }

    if let writeBuffer = state.writeBuffer {
      state.writeBuffer = nil
      returnBuffer(writeBuffer)
    }

    state.completion(finalResult)
  }
}
