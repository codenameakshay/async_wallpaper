import Foundation
import ImageIO
import CoreGraphics

private func generateTestJpeg4K() throws -> URL {
  let width = 3840
  let height = 2160
  let colorSpace = CGColorSpaceCreateDeviceRGB()
  let bitmapInfo = CGImageAlphaInfo.noneSkipLast.rawValue
  guard let ctx = CGContext(
    data: nil,
    width: width,
    height: height,
    bitsPerComponent: 8,
    bytesPerRow: width * 4,
    space: colorSpace,
    bitmapInfo: bitmapInfo
  ) else {
    fatalError("Failed to create CGContext")
  }
  ctx.setFillColor(red: 0.15, green: 0.45, blue: 0.85, alpha: 1.0)
  ctx.fill(CGRect(x: 0, y: 0, width: width, height: height))
  ctx.setFillColor(red: 0.9, green: 0.3, blue: 0.2, alpha: 1.0)
  for i in 0..<40 {
    let x = CGFloat((i * 197) % width)
    let y = CGFloat((i * 131) % height)
    ctx.fillEllipse(in: CGRect(x: x, y: y, width: 220, height: 220))
  }
  guard let image = ctx.makeImage() else { fatalError("makeImage failed") }
  let url = FileManager.default.temporaryDirectory
    .appendingPathComponent("async_wallpaper_ios_bench_4k_\(UUID().uuidString).jpg")
  guard let dest = CGImageDestinationCreateWithURL(url as CFURL, "public.jpeg" as CFString, 1, nil) else {
    fatalError("CGImageDestinationCreateWithURL failed")
  }
  CGImageDestinationAddImage(dest, image, [kCGImageDestinationLossyCompressionQuality: 0.9] as CFDictionary)
  guard CGImageDestinationFinalize(dest) else { fatalError("finalize failed") }
  return url
}

private func benchMs(iterations: Int, warmup: Int, _ body: () throws -> Void) rethrows -> Double {
  for _ in 0..<warmup { try body() }
  var samples: [Double] = []
  samples.reserveCapacity(iterations)
  for _ in 0..<iterations {
    let start = DispatchTime.now().uptimeNanoseconds
    try body()
    let elapsedMs = Double(DispatchTime.now().uptimeNanoseconds - start) / 1_000_000.0
    samples.append(elapsedMs)
  }
  samples.sort()
  return samples[samples.count / 2]
}

final class StubBenchProtocol: URLProtocol {
  static var payload = Data()
  override class func canInit(with request: URLRequest) -> Bool { true }
  override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
  override func startLoading() {
    let resp = HTTPURLResponse(
      url: request.url!,
      statusCode: 200,
      httpVersion: "HTTP/1.1",
      headerFields: ["Content-Type": "image/jpeg", "Content-Length": "\(Self.payload.count)"]
    )!
    client?.urlProtocol(self, didReceive: resp, cacheStoragePolicy: .notAllowed)
    let chunkSize = 32 * 1024
    var offset = 0
    while offset < Self.payload.count {
      let end = min(offset + chunkSize, Self.payload.count)
      client?.urlProtocol(self, didLoad: Self.payload.subdata(in: offset..<end))
      offset = end
    }
    client?.urlProtocolDidFinishLoading(self)
  }
  override func stopLoading() {}
}

@main
enum IosDownloadBenchmark {
  static func main() throws {
    let jpegUrl = try generateTestJpeg4K()
    defer { try? FileManager.default.removeItem(at: jpegUrl) }
    let jpegData = try Data(contentsOf: jpegUrl)

    // 1. WallpaperDownloadImage.prepareForPhotos on a 4K JPEG
    let validate4kMs = try benchMs(iterations: 15, warmup: 2) {
      let copyUrl = FileManager.default.temporaryDirectory
        .appendingPathComponent("bench_copy_\(UUID().uuidString).tmp")
      try FileManager.default.copyItem(at: jpegUrl, to: copyUrl)
      guard let prepared = WallpaperDownloadImage.prepareForPhotos(at: copyUrl) else {
        fatalError("prepareForPhotos returned nil")
      }
      try? FileManager.default.removeItem(at: prepared)
    }

    // 2. WallpaperDownloadFileWriter.writeAll on 16 MiB in 16 KiB chunks
    let chunk16Kb = Data(repeating: 0xAB, count: 16 * 1024)
    let write16MbMs = try benchMs(iterations: 10, warmup: 2) {
      let outUrl = FileManager.default.temporaryDirectory
        .appendingPathComponent("bench_write_\(UUID().uuidString).tmp")
      guard let stream = OutputStream(url: outUrl, append: false) else { fatalError() }
      stream.open()
      defer {
        stream.close()
        try? FileManager.default.removeItem(at: outUrl)
      }
      for _ in 0..<1024 {
        try WallpaperDownloadFileWriter.writeAll(chunk16Kb) { ptr, len in
          stream.write(ptr, maxLength: len)
        }
      }
    }

    // 3. WallpaperDownloadTransport repeated downloads (session creation/reuse)
    StubBenchProtocol.payload = jpegData
    let config = URLSessionConfiguration.ephemeral
    config.protocolClasses = [StubBenchProtocol.self]
    let transport = WallpaperDownloadTransport(configuration: config)
    let download4kMs = benchMs(iterations: 15, warmup: 2) {
      let sem = DispatchSemaphore(value: 0)
      transport.download(from: URL(string: "https://bench.example/wallpaper.jpg")!) { result in
        if case let .success(url) = result {
          try? FileManager.default.removeItem(at: url)
        } else {
          fatalError("Download failed")
        }
        sem.signal()
      }
      sem.wait()
    }

    let json: [String: Double] = [
      "ios_image_validate_4k_ms": validate4kMs,
      "ios_file_writer_16mb_ms": write16MbMs,
      "ios_transport_download_4k_ms": download4kMs,
    ]
    let jsonData = try JSONSerialization.data(withJSONObject: json, options: [.sortedKeys])
    print("IOS_BENCHMARK_JSON=\(String(data: jsonData, encoding: .utf8)!)")
    print(String(format: "ios_image_validate_4k_ms      %.3f ms", validate4kMs))
    print(String(format: "ios_file_writer_16mb_ms       %.3f ms", write16MbMs))
    print(String(format: "ios_transport_download_4k_ms  %.3f ms", download4kMs))
  }
}
