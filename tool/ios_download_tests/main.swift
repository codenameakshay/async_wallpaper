import Foundation
import XCTest

#if canImport(ImageIO)
  import ImageIO
#endif

#if canImport(ObjectiveC)
  import Darwin
#endif

#if canImport(FoundationNetworking)
  import FoundationNetworking
#endif

#if canImport(ObjectiveC)
  @objcMembers
#endif
final class DownloadTransportTests: XCTestCase {
  #if canImport(ImageIO)
    // Photos validates a file resource by its extension, and the temporary download has none.
    func testPhotosFileIsNamedForTheDecodedImageType() throws {
      let url = FileManager.default.temporaryDirectory
        .appendingPathComponent("async-wallpaper-\(UUID().uuidString).download")
      let expected = url.deletingPathExtension().appendingPathExtension("png")
      defer {
        try? FileManager.default.removeItem(at: url)
        try? FileManager.default.removeItem(at: expected)
      }

      let onePixelPng = Data(
        base64Encoded:
          "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR42mOwD9wKAAIYAUbd/mmIAAAAAElFTkSuQmCC"
      )!
      try onePixelPng.write(to: url)

      XCTAssertEqual(WallpaperDownloadImage.prepareForPhotos(at: url), expected)
      XCTAssertTrue(FileManager.default.fileExists(atPath: expected.path))
      XCTAssertFalse(FileManager.default.fileExists(atPath: url.path))
    }

    func testUndecodableDownloadIsNotRenamedForPhotos() throws {
      let url = FileManager.default.temporaryDirectory
        .appendingPathComponent("async-wallpaper-\(UUID().uuidString).download")
      defer { try? FileManager.default.removeItem(at: url) }
      try Data("not an image".utf8).write(to: url)

      XCTAssertNil(WallpaperDownloadImage.prepareForPhotos(at: url))
      XCTAssertTrue(FileManager.default.fileExists(atPath: url.path))
    }

    func testTruncatedPngAndJpegAreRejectedByValidation() throws {
      let pngUrl = FileManager.default.temporaryDirectory
        .appendingPathComponent("async-wallpaper-\(UUID().uuidString).download")
      let jpegUrl = FileManager.default.temporaryDirectory
        .appendingPathComponent("async-wallpaper-\(UUID().uuidString).download")
      defer {
        try? FileManager.default.removeItem(at: pngUrl)
        try? FileManager.default.removeItem(at: jpegUrl)
      }

      let onePixelPng = Data(
        base64Encoded:
          "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR42mOwD9wKAAIYAUbd/mmIAAAAAElFTkSuQmCC"
      )!
      // Truncate inside IDAT so pixel data is genuinely incomplete.
      try onePixelPng.prefix(40).write(to: pngUrl)
      XCTAssertNil(WallpaperDownloadImage.prepareForPhotos(at: pngUrl))
      XCTAssertTrue(FileManager.default.fileExists(atPath: pngUrl.path))

      // Truncated JPEG missing EOI (FF D9).
      let truncatedJpeg = Data([
        0xFF, 0xD8, 0xFF, 0xC0, 0x00, 0x0B, 0x08, 0x00, 0x01, 0x00, 0x01, 0x01, 0x01, 0x11, 0x00,
        0xFF, 0xDA, 0x00, 0x08, 0x01, 0x01, 0x00, 0x00, 0x3F, 0x00, 0x7F,
      ])
      try truncatedJpeg.write(to: jpegUrl)
      XCTAssertNil(WallpaperDownloadImage.prepareForPhotos(at: jpegUrl))
      XCTAssertTrue(FileManager.default.fileExists(atPath: jpegUrl.path))
    }

    func testPngWithTrailingDataAfterIendFallsBackToImageIOAndSucceeds() throws {
      let url = FileManager.default.temporaryDirectory
        .appendingPathComponent("async-wallpaper-\(UUID().uuidString).download")
      let expected = url.deletingPathExtension().appendingPathExtension("png")
      defer {
        try? FileManager.default.removeItem(at: url)
        try? FileManager.default.removeItem(at: expected)
      }

      var pngWithTrailer = Data(
        base64Encoded:
          "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR42mOwD9wKAAIYAUbd/mmIAAAAAElFTkSuQmCC"
      )!
      pngWithTrailer.append(Data(repeating: 0x00, count: 128))
      try pngWithTrailer.write(to: url)

      XCTAssertEqual(WallpaperDownloadImage.prepareForPhotos(at: url), expected)
      XCTAssertTrue(FileManager.default.fileExists(atPath: expected.path))
    }

    func testPrepareForPhotosIsIdempotentWhenExtensionAlreadyMatches() throws {
      let pngUrl = FileManager.default.temporaryDirectory
        .appendingPathComponent("async-wallpaper-\(UUID().uuidString).png")
      defer { try? FileManager.default.removeItem(at: pngUrl) }

      let onePixelPng = Data(
        base64Encoded:
          "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR42mOwD9wKAAIYAUbd/mmIAAAAAElFTkSuQmCC"
      )!
      try onePixelPng.write(to: pngUrl)

      XCTAssertEqual(WallpaperDownloadImage.prepareForPhotos(at: pngUrl), pngUrl)
      XCTAssertTrue(FileManager.default.fileExists(atPath: pngUrl.path))
    }

    func testPrepareForPhotosTranscodesOpaqueBmpToJpeg() throws {
      let bmpUrl = FileManager.default.temporaryDirectory
        .appendingPathComponent("async-wallpaper-\(UUID().uuidString).download")
      var convertedUrl: URL?
      defer {
        try? FileManager.default.removeItem(at: bmpUrl)
        if let convertedUrl { try? FileManager.default.removeItem(at: convertedUrl) }
      }

      // Minimal valid 1x1 24-bit opaque BMP (58 bytes).
      let onePixelBmp = Data([
        0x42, 0x4D, 0x3A, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x36, 0x00, 0x00, 0x00,
        0x28, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x00, 0x00, 0x00, 0x01, 0x00,
        0x18, 0x00, 0x00, 0x00, 0x00, 0x00, 0x04, 0x00, 0x00, 0x00, 0x13, 0x0B, 0x00, 0x00,
        0x13, 0x0B, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0xFF, 0x00,
        0x00, 0x00,
      ])
      try onePixelBmp.write(to: bmpUrl)

      convertedUrl = WallpaperDownloadImage.prepareForPhotos(at: bmpUrl)
      XCTAssertNotNil(convertedUrl)
      XCTAssertEqual(convertedUrl?.pathExtension, "jpg")
      XCTAssertEqual(
        convertedUrl.flatMap { WallpaperDownloadImage.typeIdentifier(at: $0) },
        "public.jpeg"
      )
      XCTAssertFalse(FileManager.default.fileExists(atPath: bmpUrl.path))
    }

    func testMotionPhotoWithAppendedMp4AfterEoiFallsBackToImageIOAndSucceeds() throws {
      let url = FileManager.default.temporaryDirectory
        .appendingPathComponent("async-wallpaper-\(UUID().uuidString).download")
      let expected = url.deletingPathExtension().appendingPathExtension("jpg")
      defer {
        try? FileManager.default.removeItem(at: url)
        try? FileManager.default.removeItem(at: expected)
      }

      // Generate a real 1x1 JPEG via ImageIO, then append 512 bytes of Motion Photo MP4 trailer
      // so the EOI (FF D9) is far outside the last 64 bytes.
      let onePixelPng = Data(
        base64Encoded:
          "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR42mOwD9wKAAIYAUbd/mmIAAAAAElFTkSuQmCC"
      )!
      guard let src = CGImageSourceCreateWithData(onePixelPng as CFData, nil),
        let img = CGImageSourceCreateImageAtIndex(src, 0, nil)
      else {
        XCTFail("Failed to decode seed PNG")
        return
      }
      let jpegData = NSMutableData()
      guard let dest = CGImageDestinationCreateWithData(jpegData, "public.jpeg" as CFString, 1, nil)
      else {
        XCTFail("Failed to create JPEG destination")
        return
      }
      CGImageDestinationAddImage(dest, img, nil)
      XCTAssertTrue(CGImageDestinationFinalize(dest))
      var motionPhoto = Data(jpegData as Data)
      motionPhoto.append(Data(repeating: 0x42, count: 512))
      try motionPhoto.write(to: url)

      XCTAssertEqual(WallpaperDownloadImage.prepareForPhotos(at: url), expected)
      XCTAssertTrue(FileManager.default.fileExists(atPath: expected.path))
      XCTAssertFalse(FileManager.default.fileExists(atPath: url.path))
    }
  #endif

  func testNormalizeHttpsUrlHandlesFragmentsIdnUnicodeAndRejectsInvalidPorts() {
    XCTAssertEqual(
      WallpaperDownloadTransport.normalizeHttpsUrl(from: "https://example.com/a.jpg#🚀")?.absoluteString,
      "https://example.com/a.jpg"
    )
    XCTAssertEqual(
      WallpaperDownloadTransport.normalizeHttpsUrl(from: "https://bücher.example/a.jpg")?.absoluteString,
      "https://xn--bcher-kva.example/a.jpg"
    )
    XCTAssertEqual(
      WallpaperDownloadTransport.normalizeHttpsUrl(from: "https://i❤.ws/favicon.ico#frag")?.absoluteString,
      "https://xn--i-7iq.ws/favicon.ico"
    )
    XCTAssertEqual(
      WallpaperDownloadTransport.normalizeHttpsUrl(from: "https://example.com/é.jpg?x=[1]")?.absoluteString,
      "https://example.com/%C3%A9.jpg?x=%5B1%5D"
    )
    XCTAssertEqual(
      WallpaperDownloadTransport.normalizeHttpsUrl(from: "https://bücher\u{3002}example/a.jpg?q=a|b&p=100%")?.absoluteString,
      "https://xn--bcher-kva.example/a.jpg?q=a%7Cb&p=100%25"
    )
    XCTAssertEqual(
      WallpaperDownloadTransport.normalizeHttpsUrl(from: "https://[2001:db8::1]:8443/a.jpg")?.absoluteString,
      "https://[2001:db8::1]:8443/a.jpg"
    )

    for invalid in [
      "http://example.com/a.jpg",
      "https://example.com:0/a.jpg",
      "https://example.com:65536/a.jpg",
      "https://example.com:/a.jpg",
      "https://example.com:000001/a.jpg",
      "https://@example.com/a.jpg",
      "https://user:pass@example.com/a.jpg",
      "https://example.com/a b.jpg",
    ] {
      XCTAssertNil(WallpaperDownloadTransport.normalizeHttpsUrl(from: invalid), invalid)
    }

    XCTAssertFalse(
      WallpaperDownloadTransport.isAllowedRedirect(to: URL(string: "https://example.com:0/a.jpg"))
    )
    XCTAssertFalse(
      WallpaperDownloadTransport.isAllowedRedirect(to: URL(string: "https://example.com:/a.jpg"))
    )
  }

  func testRejectsNonImageContentTypeBeforeCreatingTemporaryFile() throws {
    for contentType in ["text/html; charset=utf-8", "application/json", "image/svg+xml"] {
      StubURLProtocol.handler = { request in
        let response = HTTPURLResponse(
          url: request.url!, statusCode: 200, httpVersion: nil,
          headerFields: ["Content-Type": contentType]
        )!
        return (response, Data("<html>not an image</html>".utf8))
      }

      let filesBefore = temporaryDownloadFiles()
      let result = waitForDownload()

      XCTAssertThrowsError(try result.get(), contentType) { error in
        XCTAssertEqual(error as? WallpaperDownloadTransportError, .invalidContentType)
      }
      XCTAssertEqual(temporaryDownloadFiles(), filesBefore)
    }
  }

  func testRejectsUnrecognizedMagicBytesInLargeMislabeledBody() throws {
    StubURLProtocol.handler = { request in
      let response = HTTPURLResponse(
        url: request.url!, statusCode: 200, httpVersion: nil,
        headerFields: ["Content-Type": "image/jpeg"]
      )!
      return (response, Data("<html>this is definitely not a jpeg</html>".utf8))
    }

    let filesBefore = temporaryDownloadFiles()
    let result = waitForDownload()

    XCTAssertThrowsError(try result.get()) { error in
      XCTAssertEqual(error as? WallpaperDownloadTransportError, .invalidImage)
    }
    XCTAssertEqual(temporaryDownloadFiles(), filesBefore)
  }

  func testRetriesOnceOnTransientConnectionLostBeforeResponseAndSendsAcceptHeader() throws {
    let onePixelPng = Data(
      base64Encoded:
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR42mOwD9wKAAIYAUbd/mmIAAAAAElFTkSuQmCC"
    )!
    var attempts = 0
    var observedAccept: String?
    StubURLProtocol.errorBeforeResponseOnce = URLError(.networkConnectionLost)
    StubURLProtocol.handler = { request in
      attempts += 1
      observedAccept = request.value(forHTTPHeaderField: "Accept")
      let response = HTTPURLResponse(
        url: request.url!, statusCode: 200, httpVersion: nil,
        headerFields: ["Content-Type": "image/png"]
      )!
      return (response, onePixelPng)
    }
    defer { StubURLProtocol.errorBeforeResponseOnce = nil }

    let fileUrl = try waitForDownload().get()
    defer { try? FileManager.default.removeItem(at: fileUrl) }

    XCTAssertEqual(attempts, 1)
    XCTAssertEqual(try Data(contentsOf: fileUrl), onePixelPng)
    XCTAssertTrue(observedAccept?.contains("image/jpeg") == true)
  }

  func testRejectsMp4FtypBrandEarlyWhileAllowingMislabeledCdnBinaryDownloads() throws {
    // MP4 ftyp header ("....ftypisom") must be rejected as .invalidImage.
    let mp4Header = Data([
      0x00, 0x00, 0x00, 0x18, 0x66, 0x74, 0x79, 0x70, 0x69, 0x73, 0x6F, 0x6D,
      0x00, 0x00, 0x02, 0x00,
    ])
    StubURLProtocol.handler = { request in
      let response = HTTPURLResponse(
        url: request.url!, statusCode: 200, httpVersion: nil,
        headerFields: ["Content-Type": "application/octet-stream"]
      )!
      return (response, mp4Header)
    }
    let mp4Result = waitForDownload()
    XCTAssertThrowsError(try mp4Result.get()) { error in
      XCTAssertEqual(error as? WallpaperDownloadTransportError, .invalidImage)
    }

    // Mislabeled CDN binary Content-Type with valid PNG payload must succeed.
    let onePixelPng = Data(
      base64Encoded:
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAIAAACQd1PeAAAADElEQVR42mOwD9wKAAIYAUbd/mmIAAAAAElFTkSuQmCC"
    )!
    for contentType in ["application/x-download", "application/force-download", "text/plain"] {
      StubURLProtocol.handler = { request in
        let response = HTTPURLResponse(
          url: request.url!, statusCode: 200, httpVersion: nil,
          headerFields: ["Content-Type": contentType]
        )!
        return (response, onePixelPng)
      }
      let fileUrl = try waitForDownload().get()
      defer { try? FileManager.default.removeItem(at: fileUrl) }
      XCTAssertEqual(try Data(contentsOf: fileUrl), onePixelPng, contentType)
    }
  }

  func testIsomWithAvifCompatibleBrandIsAcceptedBySniff() throws {
    // ISO BMFF box (28 bytes): major="isom", minor=0, compatible=["isom", "avif", "mif1"].
    let avifWithIsomMajor = Data([
      0x00, 0x00, 0x00, 0x1C, 0x66, 0x74, 0x79, 0x70,  // size=28, "ftyp"
      0x69, 0x73, 0x6F, 0x6D,                          // major "isom"
      0x00, 0x00, 0x00, 0x00,                          // minor 0
      0x69, 0x73, 0x6F, 0x6D,                          // compat "isom"
      0x61, 0x76, 0x69, 0x66,                          // compat "avif"
      0x6D, 0x69, 0x66, 0x31,                          // compat "mif1"
    ])
    StubURLProtocol.handler = { request in
      let response = HTTPURLResponse(
        url: request.url!, statusCode: 200, httpVersion: nil,
        headerFields: ["Content-Type": "application/octet-stream"]
      )!
      return (response, avifWithIsomMajor)
    }
    let fileUrl = try waitForDownload().get()
    defer { try? FileManager.default.removeItem(at: fileUrl) }
    XCTAssertEqual(try Data(contentsOf: fileUrl), avifWithIsomMajor)

    // Pure MP4 box (32 bytes): major="isom", compatible=["isom", "iso2", "mp41", "mp42"] -> rejected.
    let pureMp4 = Data([
      0x00, 0x00, 0x00, 0x20, 0x66, 0x74, 0x79, 0x70,  // size=32, "ftyp"
      0x69, 0x73, 0x6F, 0x6D,                          // major "isom"
      0x00, 0x00, 0x02, 0x00,                          // minor
      0x69, 0x73, 0x6F, 0x6D,                          // compat "isom"
      0x69, 0x73, 0x6F, 0x32,                          // compat "iso2"
      0x6D, 0x70, 0x34, 0x31,                          // compat "mp41"
      0x6D, 0x70, 0x34, 0x32,                          // compat "mp42"
    ])
    StubURLProtocol.handler = { request in
      let response = HTTPURLResponse(
        url: request.url!, statusCode: 200, httpVersion: nil,
        headerFields: ["Content-Type": "application/octet-stream"]
      )!
      return (response, pureMp4)
    }
    let mp4Result = waitForDownload()
    XCTAssertThrowsError(try mp4Result.get()) { error in
      XCTAssertEqual(error as? WallpaperDownloadTransportError, .invalidImage)
    }
  }

  func testRetryAfterCancelAllAndInvalidateFailsCleanlyWithoutCrashing() {
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [StubURLProtocol.self]
    let transport = WallpaperDownloadTransport(configuration: configuration)
    StubURLProtocol.beforeStartHook = {
      transport.cancelAllAndInvalidate()
    }
    StubURLProtocol.errorBeforeResponseOnce = URLError(.networkConnectionLost)
    defer {
      StubURLProtocol.beforeStartHook = nil
      StubURLProtocol.errorBeforeResponseOnce = nil
    }

    let finished = expectation(description: "retry after invalidate completes cleanly")
    var result: Result<URL, Error>!
    transport.download(from: URL(string: "https://example.test/image.png")!) { downloadResult in
      result = downloadResult
      finished.fulfill()
    }
    wait(for: [finished], timeout: 5)
    XCTAssertThrowsError(try result.get()) { error in
      XCTAssertEqual(error as? WallpaperDownloadTransportError, .transportFailure)
    }
  }

  func testDownloadAfterCancelAllAndInvalidateFailsCleanlyWithoutCrashing() {
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [StubURLProtocol.self]
    let transport = WallpaperDownloadTransport(configuration: configuration)
    transport.cancelAllAndInvalidate()

    let finished = expectation(description: "invalidated download completes")
    var result: Result<URL, Error>!
    transport.download(from: URL(string: "https://example.test/image.png")!) { downloadResult in
      result = downloadResult
      finished.fulfill()
    }
    wait(for: [finished], timeout: 5)
    XCTAssertThrowsError(try result.get()) { error in
      XCTAssertEqual(error as? WallpaperDownloadTransportError, .transportFailure)
    }
  }

  #if canImport(ObjectiveC)
    func testRejectsExcessiveRedirectsBeyondMaximumHops() throws {
      var hops = 0
      StubURLProtocol.redirectHandler = { request in
        hops += 1
        let nextUrl = URL(string: "https://example.test/hop-\(hops).jpg")!
        let response = HTTPURLResponse(
          url: request.url!, statusCode: 302, httpVersion: nil,
          headerFields: ["Location": nextUrl.absoluteString]
        )!
        return (response, URLRequest(url: nextUrl))
      }
      defer { StubURLProtocol.redirectHandler = nil }

      let result = waitForDownload()

      XCTAssertThrowsError(try result.get()) { error in
        XCTAssertEqual(error as? WallpaperDownloadTransportError, .tooManyRedirects)
      }
      XCTAssertEqual(hops, WallpaperDownloadTransport.maximumRedirects + 1)
    }
  #endif

  func testSweepOrphanedTemporaryFilesRemovesOnlyStalePluginFiles() throws {
    let tempDir = FileManager.default.temporaryDirectory
    let stalePlugin = tempDir.appendingPathComponent("async-wallpaper-stale-\(UUID().uuidString).download")
    let freshPlugin = tempDir.appendingPathComponent("async-wallpaper-fresh-\(UUID().uuidString).download")
    let staleOther = tempDir.appendingPathComponent("other-stale-\(UUID().uuidString).tmp")
    defer {
      try? FileManager.default.removeItem(at: stalePlugin)
      try? FileManager.default.removeItem(at: freshPlugin)
      try? FileManager.default.removeItem(at: staleOther)
    }

    try Data([1, 2, 3]).write(to: stalePlugin)
    try Data([1, 2, 3]).write(to: freshPlugin)
    try Data([1, 2, 3]).write(to: staleOther)

    let twoHoursAgo = Date().addingTimeInterval(-7200)
    try FileManager.default.setAttributes([.modificationDate: twoHoursAgo], ofItemAtPath: stalePlugin.path)
    try FileManager.default.setAttributes([.modificationDate: twoHoursAgo], ofItemAtPath: staleOther.path)

    WallpaperDownloadTransport.sweepOrphanedTemporaryFiles(maxAgeSeconds: 3600)

    XCTAssertFalse(FileManager.default.fileExists(atPath: stalePlugin.path))
    XCTAssertTrue(FileManager.default.fileExists(atPath: freshPlugin.path))
    XCTAssertTrue(FileManager.default.fileExists(atPath: staleOther.path))
  }

  func testFileWriterRetriesPartialWrites() throws {
    let expected = Data([1, 2, 3, 4, 5])
    var actual = Data()
    var writeCalls = 0

    try WallpaperDownloadFileWriter.writeAll(expected) { buffer, length in
      writeCalls += 1
      let count = min(2, length)
      actual.append(contentsOf: UnsafeBufferPointer(start: buffer, count: count))
      return count
    }

    XCTAssertEqual(actual, expected)
    XCTAssertEqual(writeCalls, 3)
  }

  func testFileWriterRejectsNonpositiveWriteCount() {
    for count in [0, -1] {
      XCTAssertThrowsError(
        try WallpaperDownloadFileWriter.writeAll(Data([1])) { _, _ in count }
      ) { error in
        XCTAssertEqual(error as? WallpaperDownloadTransportError, .temporaryFileFailure)
      }
    }
  }

  func testFileWriterStopsAfterPartialWriteFailure() {
    let expected = Data([1, 2, 3, 4])
    var actual = Data()
    var writeCalls = 0

    XCTAssertThrowsError(
      try WallpaperDownloadFileWriter.writeAll(expected) { buffer, length in
        writeCalls += 1
        if writeCalls == 1 {
          actual.append(contentsOf: UnsafeBufferPointer(start: buffer, count: 2))
          return 2
        }
        return -1
      }
    ) { error in
      XCTAssertEqual(error as? WallpaperDownloadTransportError, .temporaryFileFailure)
    }

    XCTAssertEqual(actual, Data([1, 2]))
    XCTAssertEqual(writeCalls, 2)
  }

  func testFileWriterPropagatesWriteErrors() {
    let expected = NSError(domain: "test-output-stream", code: 7)
    var actual = Data()
    var writeCalls = 0

    XCTAssertThrowsError(
      try WallpaperDownloadFileWriter.writeAll(Data([1, 2, 3])) { buffer, length in
        writeCalls += 1
        if writeCalls == 1 {
          actual.append(contentsOf: UnsafeBufferPointer(start: buffer, count: min(2, length)))
          return min(2, length)
        }
        throw expected
      }
    ) { error in
      let actual = error as NSError
      XCTAssertEqual(actual.domain, expected.domain)
      XCTAssertEqual(actual.code, expected.code)
    }

    XCTAssertEqual(actual, Data([1, 2]))
    XCTAssertEqual(writeCalls, 2)
  }

  func testDefaultLimitMatchesAndroidDownloadLimit() {
    XCTAssertEqual(WallpaperDownloadTransport.maximumDownloadBytes, 64 * 1024 * 1024)
  }

  func testRejectsHttpErrorEvenWhenBodyIsAnImage() throws {
    StubURLProtocol.handler = { request in
      let response = HTTPURLResponse(
        url: request.url!, statusCode: 404, httpVersion: nil,
        headerFields: ["Content-Type": "image/png"]
      )!
      let png = Data(
        base64Encoded:
          "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mP8/x8AAwMCAO+/lS8AAAAASUVORK5CYII="
      )!
      return (response, png)
    }

    let result = waitForDownload()

    XCTAssertThrowsError(try result.get()) { error in
      XCTAssertEqual(error as? WallpaperDownloadTransportError, .httpStatus(404))
    }
  }

  func testRedirectPolicyRejectsHttpAndAllowsHttps() throws {
    XCTAssertFalse(
      WallpaperDownloadTransport.isAllowedRedirect(
        to: URL(string: "http://insecure.example/image.png")
      )
    )
    XCTAssertTrue(
      WallpaperDownloadTransport.isAllowedRedirect(
        to: URL(string: "https://secure.example/image.png")
      )
    )
  }

  func testRejectsPayloadLargerThanConfiguredLimitAndRemovesTempFile() throws {
    StubURLProtocol.handler = { request in
      let response = HTTPURLResponse(
        url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil
      )!
      return (response, Data([1, 2, 3, 4, 5]))
    }

    let filesBefore = temporaryDownloadFiles()
    let result = waitForDownload(maximumBytes: 4)

    XCTAssertThrowsError(try result.get()) { error in
      XCTAssertEqual(error as? WallpaperDownloadTransportError, .tooLarge)
    }
    XCTAssertEqual(temporaryDownloadFiles(), filesBefore)
  }

  func testRejectsStreamThatCrossesLimitAcrossChunks() throws {
    StubURLProtocol.handler = { request in
      let response = HTTPURLResponse(
        url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil
      )!
      return (response, Data())
    }
    StubURLProtocol.dataChunks = [Data([1, 2, 3]), Data([4, 5])]

    let filesBefore = temporaryDownloadFiles()
    let result = waitForDownload(maximumBytes: 4)

    XCTAssertThrowsError(try result.get()) { error in
      XCTAssertEqual(error as? WallpaperDownloadTransportError, .tooLarge)
    }
    XCTAssertEqual(temporaryDownloadFiles(), filesBefore)
  }

  func testRejectsContentLengthOverLimitBeforeCreatingTemporaryFile() throws {
    StubURLProtocol.handler = { request in
      let response = HTTPURLResponse(
        url: request.url!, statusCode: 200, httpVersion: nil,
        headerFields: ["Content-Length": "5"]
      )!
      return (response, Data())
    }

    let filesBefore = temporaryDownloadFiles()
    let result = waitForDownload(maximumBytes: 4)

    XCTAssertThrowsError(try result.get()) { error in
      XCTAssertEqual(error as? WallpaperDownloadTransportError, .tooLarge)
    }
    XCTAssertEqual(temporaryDownloadFiles(), filesBefore)
  }

  func testAcceptsResponseAtExactConfiguredLimit() throws {
    let expected = Data([1, 2, 3, 4])
    StubURLProtocol.handler = { request in
      let response = HTTPURLResponse(
        url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil
      )!
      return (response, expected)
    }

    let fileUrl = try waitForDownload(maximumBytes: expected.count).get()
    defer { try? FileManager.default.removeItem(at: fileUrl) }
    XCTAssertEqual(try Data(contentsOf: fileUrl), expected)
  }

  func testRejectsAResponseWhoseFinalUrlIsNotHttps() throws {
    StubURLProtocol.handler = { request in
      let response = HTTPURLResponse(
        url: URL(string: "http://insecure.example/image.png")!,
        statusCode: 200,
        httpVersion: nil,
        headerFields: nil
      )!
      return (response, Data([1]))
    }

    let result = waitForDownload()

    XCTAssertThrowsError(try result.get()) { error in
      XCTAssertEqual(error as? WallpaperDownloadTransportError, .insecureRedirect)
    }
  }

  func testRemovesTemporaryFileAndCompletesOnlyOnceAfterTransportFailure() throws {
    StubURLProtocol.handler = { request in
      let response = HTTPURLResponse(
        url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil
      )!
      return (response, Data([1, 2, 3]))
    }
    StubURLProtocol.errorAfterBody = URLError(.networkConnectionLost)

    let filesBefore = temporaryDownloadFiles()
    var completionCount = 0
    let result = waitForDownload { _ in completionCount += 1 }

    XCTAssertThrowsError(try result.get()) { error in
      XCTAssertEqual(error as? WallpaperDownloadTransportError, .transportFailure)
    }
    XCTAssertEqual(completionCount, 1)
    XCTAssertEqual(temporaryDownloadFiles(), filesBefore)
    StubURLProtocol.errorAfterBody = nil
  }

  func testRejectsEmptySuccessfulResponse() throws {
    StubURLProtocol.handler = { request in
      let response = HTTPURLResponse(
        url: request.url!, statusCode: 200, httpVersion: nil, headerFields: nil
      )!
      return (response, Data())
    }

    let filesBefore = temporaryDownloadFiles()
    let result = waitForDownload()

    XCTAssertThrowsError(try result.get()) { error in
      XCTAssertEqual(error as? WallpaperDownloadTransportError, .emptyResponse)
    }
    XCTAssertEqual(temporaryDownloadFiles(), filesBefore)
  }

  func testStreamsSuccessfulHttpsBodyIntoTemporaryFile() throws {
    let expected = Data([1, 2, 3, 4])
    StubURLProtocol.handler = { request in
      let response = HTTPURLResponse(
        url: request.url!, statusCode: 200, httpVersion: nil,
        headerFields: ["Content-Length": "4"]
      )!
      return (response, expected)
    }

    let fileURL = try waitForDownload().get()
    defer { try? FileManager.default.removeItem(at: fileURL) }

    XCTAssertEqual(try Data(contentsOf: fileURL), expected)
  }

  private func waitForDownload(
    onCompletion: ((Result<URL, Error>) -> Void)? = nil,
    maximumBytes: Int = WallpaperDownloadTransport.maximumDownloadBytes
  ) -> Result<URL, Error> {
    let finished = expectation(description: "download completes")
    var result: Result<URL, Error>!
    let configuration = URLSessionConfiguration.ephemeral
    configuration.protocolClasses = [StubURLProtocol.self]
    let transport = WallpaperDownloadTransport(
      maximumBytes: maximumBytes,
      configuration: configuration
    )
    transport.download(
      from: URL(string: "https://example.test/image.png")!
    ) { downloadResult in
      onCompletion?(downloadResult)
      result = downloadResult
      finished.fulfill()
    }
    wait(for: [finished], timeout: 5)
    withExtendedLifetime(transport) {}
    return result
  }

  private func temporaryDownloadFiles() -> Set<String> {
    let directory = FileManager.default.temporaryDirectory
    return Set(
      (try? FileManager.default.contentsOfDirectory(atPath: directory.path))?
        .filter { $0.hasPrefix("async-wallpaper-") && $0.hasSuffix(".download") } ?? []
    )
  }
}

final class StubURLProtocol: URLProtocol {
  static var handler: ((URLRequest) -> (HTTPURLResponse, Data))?
  static var dataChunks: [Data]?
  static var errorAfterBody: Error?
  static var errorBeforeResponseOnce: Error?
  static var beforeStartHook: (() -> Void)?
  static var redirectHandler: ((URLRequest) -> (HTTPURLResponse, URLRequest))?

  override class func canInit(with request: URLRequest) -> Bool { true }
  override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }

  override func startLoading() {
    if let hook = Self.beforeStartHook {
      Self.beforeStartHook = nil
      hook()
    }
    if let transient = Self.errorBeforeResponseOnce {
      Self.errorBeforeResponseOnce = nil
      client?.urlProtocol(self, didFailWithError: transient)
      return
    }
    if let (redirectResponse, nextRequest) = Self.redirectHandler?(request) {
      client?.urlProtocol(self, wasRedirectedTo: nextRequest, redirectResponse: redirectResponse)
      return
    }
    guard let (response, data) = Self.handler?(request) else {
      client?.urlProtocol(self, didFailWithError: URLError(.badServerResponse))
      return
    }
    client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
    let chunks = Self.dataChunks ?? [data]
    Self.dataChunks = nil
    for chunk in chunks where !chunk.isEmpty {
      client?.urlProtocol(self, didLoad: chunk)
    }
    if let error = Self.errorAfterBody {
      client?.urlProtocol(self, didFailWithError: error)
    } else {
      client?.urlProtocolDidFinishLoading(self)
    }
  }

  override func stopLoading() {}
}

#if canImport(ObjectiveC)
let testSuite = DownloadTransportTests.defaultTestSuite
let expectedExecutionCount = testSuite.testCaseCount
guard expectedExecutionCount > 0 else {
  fputs("XCTest discovered no download transport tests.\n", stderr)
  exit(EXIT_FAILURE)
}
testSuite.run()
guard let testRun = testSuite.testRun else {
  fputs("XCTest did not produce a test run.\n", stderr)
  exit(EXIT_FAILURE)
}
print("Executed \(testRun.executionCount) of \(expectedExecutionCount) XCTest cases.")
let testsPassed = testRun.totalFailureCount == 0
  && testRun.executionCount == expectedExecutionCount
exit(testsPassed ? EXIT_SUCCESS : EXIT_FAILURE)
#else
XCTMain([
  testCase([
    (
      "testFileWriterRetriesPartialWrites",
      DownloadTransportTests.testFileWriterRetriesPartialWrites
    ),
    (
      "testFileWriterRejectsNonpositiveWriteCount",
      DownloadTransportTests.testFileWriterRejectsNonpositiveWriteCount
    ),
    (
      "testFileWriterStopsAfterPartialWriteFailure",
      DownloadTransportTests.testFileWriterStopsAfterPartialWriteFailure
    ),
    (
      "testFileWriterPropagatesWriteErrors",
      DownloadTransportTests.testFileWriterPropagatesWriteErrors
    ),
    (
      "testDefaultLimitMatchesAndroidDownloadLimit",
      DownloadTransportTests.testDefaultLimitMatchesAndroidDownloadLimit
    ),
    (
      "testRejectsHttpErrorEvenWhenBodyIsAnImage",
      DownloadTransportTests.testRejectsHttpErrorEvenWhenBodyIsAnImage
    ),
    (
      "testRedirectPolicyRejectsHttpAndAllowsHttps",
      DownloadTransportTests.testRedirectPolicyRejectsHttpAndAllowsHttps
    ),
    (
      "testRejectsPayloadLargerThanConfiguredLimitAndRemovesTempFile",
      DownloadTransportTests.testRejectsPayloadLargerThanConfiguredLimitAndRemovesTempFile
    ),
    (
      "testRejectsStreamThatCrossesLimitAcrossChunks",
      DownloadTransportTests.testRejectsStreamThatCrossesLimitAcrossChunks
    ),
    (
      "testRejectsContentLengthOverLimitBeforeCreatingTemporaryFile",
      DownloadTransportTests.testRejectsContentLengthOverLimitBeforeCreatingTemporaryFile
    ),
    (
      "testAcceptsResponseAtExactConfiguredLimit",
      DownloadTransportTests.testAcceptsResponseAtExactConfiguredLimit
    ),
    (
      "testRejectsAResponseWhoseFinalUrlIsNotHttps",
      DownloadTransportTests.testRejectsAResponseWhoseFinalUrlIsNotHttps
    ),
    (
      "testRemovesTemporaryFileAndCompletesOnlyOnceAfterTransportFailure",
      DownloadTransportTests.testRemovesTemporaryFileAndCompletesOnlyOnceAfterTransportFailure
    ),
    (
      "testRejectsEmptySuccessfulResponse",
      DownloadTransportTests.testRejectsEmptySuccessfulResponse
    ),
    (
      "testStreamsSuccessfulHttpsBodyIntoTemporaryFile",
      DownloadTransportTests.testStreamsSuccessfulHttpsBodyIntoTemporaryFile
    ),
    (
      "testNormalizeHttpsUrlHandlesFragmentsIdnUnicodeAndRejectsInvalidPorts",
      DownloadTransportTests.testNormalizeHttpsUrlHandlesFragmentsIdnUnicodeAndRejectsInvalidPorts
    ),
    (
      "testRejectsNonImageContentTypeBeforeCreatingTemporaryFile",
      DownloadTransportTests.testRejectsNonImageContentTypeBeforeCreatingTemporaryFile
    ),
    (
      "testRejectsUnrecognizedMagicBytesInLargeMislabeledBody",
      DownloadTransportTests.testRejectsUnrecognizedMagicBytesInLargeMislabeledBody
    ),
    (
      "testRetriesOnceOnTransientConnectionLostBeforeResponseAndSendsAcceptHeader",
      DownloadTransportTests.testRetriesOnceOnTransientConnectionLostBeforeResponseAndSendsAcceptHeader
    ),
    (
      "testRejectsMp4FtypBrandEarlyWhileAllowingMislabeledCdnBinaryDownloads",
      DownloadTransportTests.testRejectsMp4FtypBrandEarlyWhileAllowingMislabeledCdnBinaryDownloads
    ),
    (
      "testIsomWithAvifCompatibleBrandIsAcceptedBySniff",
      DownloadTransportTests.testIsomWithAvifCompatibleBrandIsAcceptedBySniff
    ),
    (
      "testRetryAfterCancelAllAndInvalidateFailsCleanlyWithoutCrashing",
      DownloadTransportTests.testRetryAfterCancelAllAndInvalidateFailsCleanlyWithoutCrashing
    ),
    (
      "testDownloadAfterCancelAllAndInvalidateFailsCleanlyWithoutCrashing",
      DownloadTransportTests.testDownloadAfterCancelAllAndInvalidateFailsCleanlyWithoutCrashing
    ),
    (
      "testSweepOrphanedTemporaryFilesRemovesOnlyStalePluginFiles",
      DownloadTransportTests.testSweepOrphanedTemporaryFilesRemovesOnlyStalePluginFiles
    ),
  ])
])
#endif
