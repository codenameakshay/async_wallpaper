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
  case tooManyRedirects
  case missingHttpResponse
  case httpStatus(Int)
  case invalidContentType
  case invalidImage
  case tooLarge
  case emptyResponse
  case temporaryFileFailure
  case transportFailure
}

#if canImport(ImageIO)
  import ImageIO

  enum WallpaperDownloadImage {
    /// Strict Photos-native allowlist: every other format ImageIO can decode (WebP, ICO,
    /// BMP, JPEG 2000, PSD, OpenEXR, etc.) is transcoded to JPEG/PNG so PHPhotoLibrary
    /// does not reject it with PHPhotosErrorDomain 3302.
    private static let photosNativeExtensions: [String: String] = [
      "public.jpeg": "jpg",
      "public.png": "png",
      "public.heic": "heic",
      "public.heif": "heif",
      "com.compuserve.gif": "gif",
      "public.tiff": "tif",
    ]

    /// Maximum pixel edge when transcoding non-Photos-native formats to prevent OOM/jetsam
    /// on hostile ultra-high-resolution images (e.g. 16k^2 WebP = ~1 GB RGBA).
    private static let maxTranscodePixelSize = 8192

    /// Maximum pixel count allowed before triggering an ImageIO pixel decode fallback
    /// (prevents jetsam on hostile 30000x30000 PNG/WebP bombs).
    private static let maxDecodePixels: Int64 = 200_000_000

    /// Validates a downloaded image and prepares it with a Photos-compatible file extension.
    ///
    /// Photos validates a resource file by its extension, so it rejects the extension-less
    /// temporary download (PHPhotosErrorDomain 3302) even when a type identifier is supplied.
    /// Native Photos formats (JPEG, PNG, HEIC, HEIF, GIF, TIFF, and AVIF on iOS 16+) are
    /// validated via a single-FD POSIX fast path (falling back to ImageIO on trailers like
    /// Motion Photos / SEFT / CgBI) and renamed with POSIX rename(2). Non-native decoded
    /// formats (e.g. WebP, ICO, BMP, JP2) are transcoded with an 8192 px memory cap and
    /// EXIF-preserving orientation transform to JPEG Q0.95 (or PNG when alpha is present).
    /// Returns nil, leaving the file at [url], when the image cannot be validated or prepared.
    static func prepareForPhotos(at url: URL, maxPixelSize: Int = 64) -> URL? {
      guard let type = typeIdentifier(at: url, maxPixelSize: maxPixelSize) else {
        return nil
      }

      if let nativeExtension = nativePhotosExtension(for: type) {
        let namedUrl = url.deletingPathExtension().appendingPathExtension(nativeExtension)
        if url == namedUrl {
          return url
        }
        guard moveFile(from: url, to: namedUrl) else {
          return nil
        }
        return namedUrl
      }

      return transcodeForPhotos(at: url, maxPixelSize: maxTranscodePixelSize)
    }

    /// Validates container headers, positive dimensions, and EOF integrity without
    /// decoding full pixel buffers on the 99.9% standard PNG/JPEG fast path. Falls back to
    /// ImageIO thumbnail decoding for non-standard trailers (Google Motion Photos, Samsung
    /// SEFT, Apple CgBI PNGs) and all other image formats (HEIC/HEIF/GIF/WebP/TIFF/BMP/etc.).
    static func typeIdentifier(at url: URL, maxPixelSize: Int = 64) -> String? {
      switch fastValidatePngOrJpeg(at: url) {
      case .matched(let type):
        return type
      case .definitelyInvalid:
        return nil
      case .fallbackToImageIO:
        break
      }

      let sourceOptions = [kCGImageSourceShouldCache: false] as CFDictionary
      guard let source = CGImageSourceCreateWithURL(url as CFURL, sourceOptions),
        CGImageSourceGetCount(source) > 0,
        let cfType = CGImageSourceGetType(source),
        CGImageSourceGetStatusAtIndex(source, 0) == .statusComplete
      else {
        return nil
      }
      let type = cfType as String
      guard
        let properties = CGImageSourceCopyPropertiesAtIndex(source, 0, sourceOptions)
          as? [CFString: Any],
        let width = (properties[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue,
        let height = (properties[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue,
        width > 0,
        height > 0,
        Int64(width) * Int64(height) <= maxDecodePixels
      else {
        return nil
      }
      let thumbnailOptions =
        [
          kCGImageSourceCreateThumbnailFromImageAlways: true,
          kCGImageSourceThumbnailMaxPixelSize: max(1, maxPixelSize),
          kCGImageSourceShouldCacheImmediately: true,
        ] as CFDictionary
      guard CGImageSourceCreateThumbnailAtIndex(source, 0, thumbnailOptions) != nil else {
        return nil
      }
      return type
    }

    private enum FastHeaderResult {
      case matched(String)
      case definitelyInvalid
      case fallbackToImageIO
    }

    private static func readExactBytes(
      fd: Int32,
      into buffer: UnsafeMutablePointer<UInt8>,
      maxCount: Int
    ) -> Int {
      var total = 0
      while total < maxCount {
        #if canImport(Darwin)
          let n = Darwin.read(fd, buffer.advanced(by: total), maxCount - total)
        #elseif canImport(Glibc)
          let n = Glibc.read(fd, buffer.advanced(by: total), maxCount - total)
        #elseif canImport(Musl)
          let n = Musl.read(fd, buffer.advanced(by: total), maxCount - total)
        #else
          let n = -1
        #endif
        if n < 0 {
          if errno == EINTR { continue }
          return -1
        }
        if n == 0 { break }
        total += n
      }
      return total
    }

    private static func seekFile(fd: Int32, offset: off_t, whence: Int32) -> off_t {
      #if canImport(Darwin)
        return Darwin.lseek(fd, offset, whence)
      #elseif canImport(Glibc)
        return Glibc.lseek(fd, offset, whence)
      #elseif canImport(Musl)
        return Musl.lseek(fd, offset, whence)
      #else
        return -1
      #endif
    }

    private static func isValidPngColorAndDepth(colorType: UInt8, bitDepth: UInt8) -> Bool {
      switch colorType {
      case 0:
        return bitDepth == 1 || bitDepth == 2 || bitDepth == 4 || bitDepth == 8 || bitDepth == 16
      case 2, 4, 6:
        return bitDepth == 8 || bitDepth == 16
      case 3:
        return bitDepth == 1 || bitDepth == 2 || bitDepth == 4 || bitDepth == 8
      default:
        return false
      }
    }

    private static func fastValidatePngOrJpeg(at url: URL) -> FastHeaderResult {
      let fd: Int32 = url.withUnsafeFileSystemRepresentation { path in
        guard let path else { return -1 }
        #if canImport(Darwin)
          return Darwin.open(path, O_RDONLY | O_CLOEXEC)
        #elseif canImport(Glibc)
          return Glibc.open(path, O_RDONLY | O_CLOEXEC)
        #elseif canImport(Musl)
          return Musl.open(path, O_RDONLY | O_CLOEXEC)
        #else
          return -1
        #endif
      }
      guard fd >= 0 else { return .definitelyInvalid }
      defer { _ = closeFileDescriptor(fd) }

      let fileSize = seekFile(fd: fd, offset: 0, whence: SEEK_END)
      guard fileSize > 0 else { return .definitelyInvalid }
      guard fileSize >= 12 else { return .fallbackToImageIO }
      guard seekFile(fd: fd, offset: 0, whence: SEEK_SET) == 0 else { return .fallbackToImageIO }

      var headBuf = (
        UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0),
        UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0),
        UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0),
        UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0)
      )
      let headCount: Int = withUnsafeMutableBytes(of: &headBuf) { raw in
        guard let base = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return -1 }
        return readExactBytes(fd: fd, into: base, maxCount: min(Int(fileSize), 32))
      }
      guard headCount >= 12 else { return .fallbackToImageIO }

      // Fast path 1: standard PNG (signature + IHDR + IEND trailer in last 64 bytes).
      // Any non-standard PNG (e.g. Apple CgBI, trailing metadata after IEND) falls back to ImageIO.
      let isPng = withUnsafeBytes(of: &headBuf) { raw -> Bool in
        let b = raw.bindMemory(to: UInt8.self)
        return b[0] == 0x89 && b[1] == 0x50 && b[2] == 0x4E && b[3] == 0x47
          && b[4] == 0x0D && b[5] == 0x0A && b[6] == 0x1A && b[7] == 0x0A
      }
      if isPng {
        guard fileSize >= 33, headCount >= 29 else { return .fallbackToImageIO }
        let ihdrValid = withUnsafeBytes(of: &headBuf) { raw -> Bool in
          let b = raw.bindMemory(to: UInt8.self)
          guard b[8] == 0x00 && b[9] == 0x00 && b[10] == 0x00 && b[11] == 0x0D,
            b[12] == 0x49 && b[13] == 0x48 && b[14] == 0x44 && b[15] == 0x52
          else {
            return false
          }
          let width =
            (UInt32(b[16]) << 24) | (UInt32(b[17]) << 16) | (UInt32(b[18]) << 8) | UInt32(b[19])
          let height =
            (UInt32(b[20]) << 24) | (UInt32(b[21]) << 16) | (UInt32(b[22]) << 8) | UInt32(b[23])
          let bitDepth = b[24]
          let colorType = b[25]
          let compression = b[26]
          let filter = b[27]
          let interlace = b[28]
          return width > 0 && height > 0
            && isValidPngColorAndDepth(colorType: colorType, bitDepth: bitDepth)
            && compression == 0 && filter == 0 && interlace <= 1
        }
        guard ihdrValid else { return .fallbackToImageIO }
        return hasTailMarker(fd: fd, fileSize: fileSize, isPng: true)
          ? .matched("public.png") : .fallbackToImageIO
      }

      // Fast path 2: standard JPEG (SOI + EOI trailer in last 64 bytes + SOF dimensions).
      // Motion Photos (appended MP4 after EOI), Samsung SEFT trailers, and padded JPEGs
      // fall back to ImageIO rather than failing hard.
      let isJpeg = withUnsafeBytes(of: &headBuf) { raw -> Bool in
        let b = raw.bindMemory(to: UInt8.self)
        return b[0] == 0xFF && b[1] == 0xD8 && b[2] == 0xFF
      }
      if isJpeg {
        guard fileSize >= 16 else { return .fallbackToImageIO }
        guard hasTailMarker(fd: fd, fileSize: fileSize, isPng: false) else {
          return .fallbackToImageIO
        }
        return validateJpegSofDimensions(fd: fd, fileSize: fileSize)
      }

      return .fallbackToImageIO
    }

    private static func hasTailMarker(fd: Int32, fileSize: off_t, isPng: Bool) -> Bool {
      let tailLen = Int(min(Int64(fileSize), 64))
      let startOffset = off_t(Int64(fileSize) - Int64(tailLen))
      guard seekFile(fd: fd, offset: startOffset, whence: SEEK_SET) == startOffset else {
        return false
      }
      var tailBuf = (
        UInt64(0), UInt64(0), UInt64(0), UInt64(0),
        UInt64(0), UInt64(0), UInt64(0), UInt64(0)
      )
      return withUnsafeMutableBytes(of: &tailBuf) { raw -> Bool in
        guard let base = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return false }
        let n = readExactBytes(fd: fd, into: base, maxCount: tailLen)
        guard n >= 4 else { return false }
        if !isPng {
          var idx = n - 1
          while idx > 0 {
            if base[idx - 1] == 0xFF && base[idx] == 0xD9 {
              return true
            }
            idx -= 1
          }
          return false
        }
        guard n >= 8 else { return false }
        var idx = n - 8
        while idx >= 0 {
          if base[idx] == 0x49 && base[idx + 1] == 0x45
            && base[idx + 2] == 0x4E && base[idx + 3] == 0x44
          {
            return true
          }
          idx -= 1
        }
        return false
      }
    }

    private static func validateJpegSofDimensions(fd: Int32, fileSize: off_t) -> FastHeaderResult {
      var pos: Int64 = 2
      let limit = Int64(fileSize)
      var headerBytes = (UInt8(0), UInt8(0), UInt8(0), UInt8(0))
      for _ in 0..<64 {
        if pos + 2 > limit { return .fallbackToImageIO }
        guard seekFile(fd: fd, offset: off_t(pos), whence: SEEK_SET) == off_t(pos) else {
          return .fallbackToImageIO
        }
        let readN: Int = withUnsafeMutableBytes(of: &headerBytes) { raw in
          guard let base = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return -1 }
          return readExactBytes(fd: fd, into: base, maxCount: Int(min(4, limit - pos)))
        }
        guard readN >= 2 else { return .fallbackToImageIO }

        let (m0, m1, m2, m3) = headerBytes
        guard m0 == 0xFF else { return .fallbackToImageIO }
        if m1 == 0xFF {
          pos += 1
          continue
        }
        if m1 == 0x00 || m1 == 0xD9 || m1 == 0xDA {
          return .fallbackToImageIO
        }
        if (m1 >= 0xD0 && m1 <= 0xD8) || m1 == 0x01 {
          pos += 2
          continue
        }
        guard readN >= 4 else { return .fallbackToImageIO }
        let segLen = (Int(m2) << 8) | Int(m3)
        guard segLen >= 2, pos + 2 + Int64(segLen) <= limit else {
          return .fallbackToImageIO
        }
        let isSof =
          (m1 >= 0xC0 && m1 <= 0xC3)
          || (m1 >= 0xC5 && m1 <= 0xC7)
          || (m1 >= 0xC9 && m1 <= 0xCB)
          || (m1 >= 0xCD && m1 <= 0xCF)
        if isSof {
          guard segLen >= 7 else { return .fallbackToImageIO }
          guard seekFile(fd: fd, offset: off_t(pos + 4), whence: SEEK_SET) == off_t(pos + 4) else {
            return .fallbackToImageIO
          }
          var sof = (UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0), UInt8(0))
          let sofRead: Int = withUnsafeMutableBytes(of: &sof) { raw in
            guard let base = raw.baseAddress?.assumingMemoryBound(to: UInt8.self) else { return -1 }
            return readExactBytes(fd: fd, into: base, maxCount: 6)
          }
          guard sofRead == 6 else { return .fallbackToImageIO }
          let precision = sof.0
          let height = (Int(sof.1) << 8) | Int(sof.2)
          let width = (Int(sof.3) << 8) | Int(sof.4)
          let components = sof.5
          if (precision == 8 || precision == 12 || precision == 16)
            && width > 0 && height > 0
            && (components == 1 || components == 3 || components == 4)
          {
            return .matched("public.jpeg")
          }
          return .fallbackToImageIO
        }
        pos += 2 + Int64(segLen)
      }
      return .fallbackToImageIO
    }

    private static func nativePhotosExtension(for type: String) -> String? {
      if let ext = photosNativeExtensions[type] {
        return ext
      }
      if type == "public.avif" {
        if #available(iOS 16.0, macOS 13.0, *) {
          return "avif"
        }
      }
      return nil
    }

    private static func transcodeForPhotos(at url: URL, maxPixelSize: Int) -> URL? {
      let sourceOptions = [kCGImageSourceShouldCache: false] as CFDictionary
      guard let source = CGImageSourceCreateWithURL(url as CFURL, sourceOptions) else {
        return nil
      }
      let rawProps =
        (CGImageSourceCopyPropertiesAtIndex(source, 0, sourceOptions) as? [CFString: Any]) ?? [:]
      if let width = (rawProps[kCGImagePropertyPixelWidth] as? NSNumber)?.intValue,
        let height = (rawProps[kCGImagePropertyPixelHeight] as? NSNumber)?.intValue,
        width <= 0 || height <= 0 || Int64(width) * Int64(height) > maxDecodePixels
      {
        return nil
      }
      let hasAlpha = (rawProps[kCGImagePropertyHasAlpha] as? NSNumber)?.boolValue ?? false

      // Use CreateThumbnailAtIndex with a pixel cap and orientation bake so huge WebPs
      // cannot trigger jetsam and EXIF orientation is preserved accurately.
      let decodeOptions =
        [
          kCGImageSourceCreateThumbnailFromImageAlways: true,
          kCGImageSourceCreateThumbnailWithTransform: true,
          kCGImageSourceThumbnailMaxPixelSize: max(1, maxPixelSize),
          kCGImageSourceShouldCacheImmediately: true,
        ] as CFDictionary
      guard let cgImage = CGImageSourceCreateThumbnailAtIndex(source, 0, decodeOptions) else {
        return nil
      }

      let targetType: CFString = hasAlpha ? ("public.png" as CFString) : ("public.jpeg" as CFString)
      let targetExt = hasAlpha ? "png" : "jpg"
      let destUrl = FileManager.default.temporaryDirectory
        .appendingPathComponent("async-wallpaper-\(UUID().uuidString).\(targetExt)")
      guard let destination = CGImageDestinationCreateWithURL(destUrl as CFURL, targetType, 1, nil)
      else {
        return nil
      }

      // Preserve non-orientation metadata (strip orientation since transform already baked it).
      var destProps = rawProps
      destProps.removeValue(forKey: kCGImagePropertyOrientation)
      destProps.removeValue(forKey: kCGImagePropertyPixelWidth)
      destProps.removeValue(forKey: kCGImagePropertyPixelHeight)
      if var tiff = destProps[kCGImagePropertyTIFFDictionary] as? [CFString: Any] {
        tiff.removeValue(forKey: kCGImagePropertyTIFFOrientation)
        destProps[kCGImagePropertyTIFFDictionary] = tiff
      }
      if !hasAlpha {
        destProps[kCGImageDestinationLossyCompressionQuality] = 0.95
      }

      CGImageDestinationAddImage(destination, cgImage, destProps as CFDictionary)
      guard CGImageDestinationFinalize(destination) else {
        unlinkFile(at: destUrl)
        return nil
      }
      unlinkFile(at: url)
      return destUrl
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

// Pure-Swift RFC 3492 Punycode encoder for IDN host labels so iOS 13–16 and Linux
// handle internationalized domain names consistently with iOS 17+ and Android IDN.toASCII.
private func punycodeEncodeLabel(_ label: String) -> String? {
  let scalars = Array(label.lowercased().unicodeScalars)
  if scalars.isEmpty { return nil }
  if scalars.allSatisfy({ $0.value < 0x80 }) {
    return String(String.UnicodeScalarView(scalars))
  }

  let base = 36
  let tMin = 1
  let tMax = 26
  let skew = 38
  let damp = 700
  let initialBias = 72
  let initialN = 128

  func encodeDigit(_ d: Int) -> UInt8 {
    return UInt8(d + (d < 26 ? 97 : 22))
  }

  func adapt(delta: Int, numPoints: Int, firstTime: Bool) -> Int {
    var d = firstTime ? delta / damp : delta / 2
    d += d / numPoints
    var k = 0
    while d > ((base - tMin) * tMax) / 2 {
      d /= base - tMin
      k += base
    }
    return k + ((base - tMin + 1) * d) / (d + skew)
  }

  var output: [UInt8] = [
    UInt8(ascii: "x"), UInt8(ascii: "n"), UInt8(ascii: "-"), UInt8(ascii: "-"),
  ]
  var basicCount = 0
  for scalar in scalars where scalar.value < 0x80 {
    output.append(UInt8(scalar.value))
    basicCount += 1
  }
  var handled = basicCount
  if basicCount > 0 {
    output.append(UInt8(ascii: "-"))
  }

  var n = initialN
  var delta = 0
  var bias = initialBias
  let total = scalars.count

  while handled < total {
    var m = Int.max
    for scalar in scalars {
      let code = Int(scalar.value)
      if code >= n && code < m {
        m = code
      }
    }
    let diff = m - n
    if diff > (Int.max - delta) / (handled + 1) {
      return nil
    }
    delta += diff * (handled + 1)
    n = m

    for scalar in scalars {
      let code = Int(scalar.value)
      if code < n {
        delta += 1
        if delta == Int.max { return nil }
      } else if code == n {
        var q = delta
        var k = base
        while true {
          let t: Int
          if k <= bias {
            t = tMin
          } else if k >= bias + tMax {
            t = tMax
          } else {
            t = k - bias
          }
          if q < t { break }
          let qMinusT = q - t
          let baseMinusT = base - t
          output.append(encodeDigit(t + (qMinusT % baseMinusT)))
          q = qMinusT / baseMinusT
          k += base
        }
        output.append(encodeDigit(q))
        bias = adapt(delta: delta, numPoints: handled + 1, firstTime: handled == basicCount)
        delta = 0
        handled += 1
      }
    }
    delta += 1
    n += 1
  }

  return String(bytes: output, encoding: .ascii)
}

private func isAsciiHexDigit(_ b: UInt8) -> Bool {
  return (b >= 0x30 && b <= 0x39)
    || (b >= 0x41 && b <= 0x46)
    || (b >= 0x61 && b <= 0x66)
}

private func shouldPercentEncodeSuffixByte(_ b: UInt8) -> Bool {
  if b >= 0x80 { return true }
  switch b {
  case 0x22,  // "
    0x3C,  // <
    0x3E,  // >
    0x5B,  // [
    0x5C,  // \
    0x5D,  // ]
    0x5E,  // ^
    0x60,  // `
    0x7B,  // {
    0x7C,  // |
    0x7D:  // }
    return true
  default:
    return false
  }
}

private func percentEncodeForFoundationUrl(_ input: String) -> String {
  let utf8 = Array(input.utf8)
  var needsEncoding = false
  var i = 0
  while i < utf8.count {
    let b = utf8[i]
    if shouldPercentEncodeSuffixByte(b) {
      needsEncoding = true
      break
    }
    if b == 0x25 {
      if i + 2 >= utf8.count || !isAsciiHexDigit(utf8[i + 1]) || !isAsciiHexDigit(utf8[i + 2]) {
        needsEncoding = true
        break
      }
      i += 3
      continue
    }
    i += 1
  }
  if !needsEncoding {
    return input
  }
  let hex: [UInt8] = Array("0123456789ABCDEF".utf8)
  var out: [UInt8] = []
  out.reserveCapacity(utf8.count + 16)
  i = 0
  while i < utf8.count {
    let b = utf8[i]
    if shouldPercentEncodeSuffixByte(b) {
      out.append(0x25)
      out.append(hex[Int(b >> 4)])
      out.append(hex[Int(b & 0x0F)])
      i += 1
    } else if b == 0x25 {
      if i + 2 < utf8.count && isAsciiHexDigit(utf8[i + 1]) && isAsciiHexDigit(utf8[i + 2]) {
        out.append(utf8[i])
        out.append(utf8[i + 1])
        out.append(utf8[i + 2])
        i += 3
      } else {
        out.append(0x25)
        out.append(0x32)  // '2'
        out.append(0x35)  // '5'
        i += 1
      }
    } else {
      out.append(b)
      i += 1
    }
  }
  return String(bytes: out, encoding: .ascii) ?? input
}

private func normalizeIdnDotSeparators(_ host: Substring) -> String {
  var result = ""
  result.reserveCapacity(host.count)
  for scalar in host.unicodeScalars {
    switch scalar.value {
    case 0x3002, 0xFF0E, 0xFF61:
      result.append(".")
    default:
      result.unicodeScalars.append(scalar)
    }
  }
  return result
}

private func hasEmptyPortOrUserInfoInAuthority(_ rawUrl: String) -> Bool {
  guard let schemeRange = rawUrl.range(of: "://") else { return true }
  let afterScheme = rawUrl[schemeRange.upperBound...]
  let authorityEnd =
    afterScheme.firstIndex(where: { $0 == "/" || $0 == "?" || $0 == "#" }) ?? afterScheme.endIndex
  let authority = afterScheme[..<authorityEnd]
  if authority.isEmpty || authority.contains("@") {
    return true
  }
  if authority.hasPrefix("[") {
    guard let closeBracket = authority.firstIndex(of: "]") else { return true }
    let afterBracket = authority[authority.index(after: closeBracket)...]
    if afterBracket.isEmpty { return false }
    guard afterBracket.hasPrefix(":") else { return true }
    let portPart = afterBracket.dropFirst()
    return portPart.isEmpty || portPart.count > 5 || !portPart.allSatisfy({ $0 >= "0" && $0 <= "9" })
  }
  if let colon = authority.firstIndex(of: ":") {
    let portPart = authority[authority.index(after: colon)...]
    return portPart.isEmpty || portPart.count > 5 || !portPart.allSatisfy({ $0 >= "0" && $0 <= "9" })
  }
  return false
}

private func isSecureHttpsUrl(_ url: URL?) -> Bool {
  guard let url,
    let components = URLComponents(url: url, resolvingAgainstBaseURL: false)
  else {
    return false
  }
  guard components.scheme?.lowercased() == "https",
    components.host?.isEmpty == false,
    components.user == nil,
    components.password == nil
  else {
    return false
  }
  if let port = components.port, !(1...65535).contains(port) {
    return false
  }
  if hasEmptyPortOrUserInfoInAuthority(url.absoluteString) {
    return false
  }
  return true
}

/// Rejects only unambiguous non-image Content-Type headers so mislabeled CDN binary
/// responses (e.g. `application/x-download`, `application/binary`, `application/force-download`,
/// `text/plain`) proceed to magic-byte inspection instead of failing falsely.
private func isAcceptableHttpContentType(_ headerValue: String?) -> Bool {
  guard let raw = headerValue?.trimmingCharacters(in: .whitespacesAndNewlines), !raw.isEmpty else {
    return true
  }
  let mediaType: String
  if let semi = raw.firstIndex(of: ";") {
    mediaType = raw[..<semi].trimmingCharacters(in: .whitespacesAndNewlines).lowercased()
  } else {
    mediaType = raw.lowercased()
  }
  if mediaType.isEmpty {
    return true
  }
  if mediaType.hasPrefix("video/") || mediaType.hasPrefix("audio/") {
    return false
  }
  switch mediaType {
  case "text/html",
    "text/xml",
    "text/css",
    "text/javascript",
    "application/json",
    "application/xml",
    "application/xhtml+xml",
    "application/javascript",
    "application/pdf",
    "image/svg+xml":
    return false
  default:
    return true
  }
}

private func isImageIsoBmffBrand(_ b0: UInt8, _ b1: UInt8, _ b2: UInt8, _ b3: UInt8) -> Bool {
  let code =
    (UInt32(b0) << 24) | (UInt32(b1) << 16) | (UInt32(b2) << 8) | UInt32(b3)
  switch code {
  case 0x68656963,  // "heic"
    0x68656978,  // "heix"
    0x68657663,  // "hevc"
    0x68657678,  // "hevx"
    0x6D696631,  // "mif1"
    0x6D736631,  // "msf1"
    0x61766966,  // "avif"
    0x61766973,  // "avis"
    0x6865696D,  // "heim"
    0x68656973,  // "heis"
    0x6865766D,  // "hevm"
    0x68657673,  // "hevs"
    0x6A786C20,  // "jxl "
    0x6A703220:  // "jp2 "
    return true
  default:
    return false
  }
}

private enum MagicSniffOutcome {
  case recognized
  case needMoreBytes(targetLength: Int)
  case rejected
}

private func hasRecognizedIsoBmffBrand(_ bytes: UnsafePointer<UInt8>, count: Int) -> Bool {
  guard count >= 12 else { return false }
  if isImageIsoBmffBrand(bytes[8], bytes[9], bytes[10], bytes[11]) {
    return true
  }
  let boxSize =
    (UInt64(bytes[0]) << 24) | (UInt64(bytes[1]) << 16) | (UInt64(bytes[2]) << 8)
    | UInt64(bytes[3])
  let scanLimit = Int(min(UInt64(count), max(UInt64(12), boxSize)))
  var offset = 16
  while offset + 4 <= scanLimit {
    if isImageIsoBmffBrand(
      bytes[offset],
      bytes[offset + 1],
      bytes[offset + 2],
      bytes[offset + 3]
    ) {
      return true
    }
    offset += 4
  }
  return false
}

private func sniffImageMagicBytes(_ bytes: UnsafePointer<UInt8>, count: Int, isFinal: Bool)
  -> MagicSniffOutcome
{
  guard count >= 12 else { return .recognized }
  // JPEG: FF D8 FF
  if bytes[0] == 0xFF && bytes[1] == 0xD8 && bytes[2] == 0xFF {
    return .recognized
  }
  // PNG: 89 50 4E 47 0D 0A 1A 0A
  if bytes[0] == 0x89 && bytes[1] == 0x50 && bytes[2] == 0x4E && bytes[3] == 0x47
    && bytes[4] == 0x0D && bytes[5] == 0x0A && bytes[6] == 0x1A && bytes[7] == 0x0A
  {
    return .recognized
  }
  // GIF: GIF87a / GIF89a
  if bytes[0] == 0x47 && bytes[1] == 0x49 && bytes[2] == 0x46 && bytes[3] == 0x38
    && (bytes[4] == 0x37 || bytes[4] == 0x39) && bytes[5] == 0x61
  {
    return .recognized
  }
  // WebP: RIFF....WEBP
  if bytes[0] == 0x52 && bytes[1] == 0x49 && bytes[2] == 0x46 && bytes[3] == 0x46
    && bytes[8] == 0x57 && bytes[9] == 0x45 && bytes[10] == 0x42 && bytes[11] == 0x50
  {
    return .recognized
  }
  // ISO BMFF (HEIC / HEIF / AVIF / JXL / JP2): ....ftyp + major OR compatible image brand
  // Accepts `isom` major brand with `avif`/`heic` compatible brand; rejects pure MP4/MOV early.
  if bytes[4] == 0x66 && bytes[5] == 0x74 && bytes[6] == 0x79 && bytes[7] == 0x70 {
    if hasRecognizedIsoBmffBrand(bytes, count: count) {
      return .recognized
    }
    let boxSize =
      (UInt64(bytes[0]) << 24) | (UInt64(bytes[1]) << 16) | (UInt64(bytes[2]) << 8)
      | UInt64(bytes[3])
    let targetLength = Int(min(UInt64(32), max(UInt64(12), boxSize)))
    if !isFinal && count < targetLength {
      return .needMoreBytes(targetLength: targetLength)
    }
    return .rejected
  }
  // JPEG XL bare codestream (FF 0A) or ISOBMFF JXL signature box
  if (bytes[0] == 0xFF && bytes[1] == 0x0A)
    || (bytes[0] == 0x00 && bytes[1] == 0x00 && bytes[2] == 0x00 && bytes[3] == 0x0C
      && bytes[4] == 0x4A && bytes[5] == 0x58 && bytes[6] == 0x4C && bytes[7] == 0x20
      && bytes[8] == 0x0D && bytes[9] == 0x0A && bytes[10] == 0x87 && bytes[11] == 0x0A)
  {
    return .recognized
  }
  // JPEG 2000: JP2 signature box or codestream
  if (bytes[0] == 0x00 && bytes[1] == 0x00 && bytes[2] == 0x00 && bytes[3] == 0x0C
    && bytes[4] == 0x6A && bytes[5] == 0x50 && bytes[6] == 0x20 && bytes[7] == 0x20)
    || (bytes[0] == 0xFF && bytes[1] == 0x4F && bytes[2] == 0xFF && bytes[3] == 0x51)
  {
    return .recognized
  }
  // BMP: "BM" with reserved header bytes 6..9 == 0
  if bytes[0] == 0x42 && bytes[1] == 0x4D
    && bytes[6] == 0x00 && bytes[7] == 0x00 && bytes[8] == 0x00 && bytes[9] == 0x00
  {
    return .recognized
  }
  // TIFF: II*\0 or MM\0*
  if (bytes[0] == 0x49 && bytes[1] == 0x49 && bytes[2] == 0x2A && bytes[3] == 0x00)
    || (bytes[0] == 0x4D && bytes[1] == 0x4D && bytes[2] == 0x00 && bytes[3] == 0x2A)
  {
    return .recognized
  }
  // ICO / CUR: 00 00 01 00 or 00 00 02 00
  if bytes[0] == 0x00 && bytes[1] == 0x00 && (bytes[2] == 0x01 || bytes[2] == 0x02)
    && bytes[3] == 0x00
  {
    return .recognized
  }
  // PSD: "8BPS"
  if bytes[0] == 0x38 && bytes[1] == 0x42 && bytes[2] == 0x50 && bytes[3] == 0x53 {
    return .recognized
  }
  // OpenEXR: 76 2F 31 01
  if bytes[0] == 0x76 && bytes[1] == 0x2F && bytes[2] == 0x31 && bytes[3] == 0x01 {
    return .recognized
  }
  // ICNS: "icns"
  if bytes[0] == 0x69 && bytes[1] == 0x63 && bytes[2] == 0x6E && bytes[3] == 0x73 {
    return .recognized
  }
  return .rejected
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

private func moveFile(from source: URL, to destination: URL) -> Bool {
  let renamed: Int32 = source.withUnsafeFileSystemRepresentation { srcPath in
    guard let srcPath else { return -1 }
    return destination.withUnsafeFileSystemRepresentation { dstPath in
      guard let dstPath else { return -1 }
      #if canImport(Darwin)
        return Darwin.rename(srcPath, dstPath)
      #elseif canImport(Glibc)
        return Glibc.rename(srcPath, dstPath)
      #elseif canImport(Musl)
        return Musl.rename(srcPath, dstPath)
      #else
        return -1
      #endif
    }
  }
  if renamed == 0 {
    return true
  }
  do {
    try FileManager.default.moveItem(at: source, to: destination)
    return true
  } catch {
    return false
  }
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

func unlinkFile(at url: URL) {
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
  static let maximumRedirects = 5
  private static let requestTimeoutSeconds: TimeInterval = 20
  private static let resourceTimeoutSeconds: TimeInterval = 120
  private static let acceptHeaderValue = "image/heic, image/jpeg, image/png, image/gif, image/*;q=0.8"

  static func isAllowedRedirect(to url: URL?) -> Bool {
    isSecureHttpsUrl(url)
  }

  /// Normalizes a raw HTTPS URL string for Foundation across iOS 13–27 and Linux:
  /// strips any `#fragment`, normalizes IDN label separators (U+3002/U+FF0E/U+FF61),
  /// Punycode-encodes IDN host labels, percent-encodes non-ASCII bytes and unsafe
  /// characters in path/query, and enforces strict HTTPS authority/port validation.
  static func normalizeHttpsUrl(from raw: String) -> URL? {
    guard !raw.isEmpty else { return nil }
    for byte in raw.utf8 where byte <= 0x20 || byte == 0x7F {
      return nil
    }
    let withoutFragment: Substring
    if let hashIdx = raw.firstIndex(of: "#") {
      withoutFragment = raw[..<hashIdx]
    } else {
      withoutFragment = raw[...]
    }
    guard withoutFragment.count > 8 else { return nil }
    let schemePrefix = withoutFragment.prefix(8)
    guard schemePrefix.lowercased() == "https://" else { return nil }

    let rest = withoutFragment.dropFirst(8)
    let authorityEnd = rest.firstIndex(where: { $0 == "/" || $0 == "?" }) ?? rest.endIndex
    let authority = rest[..<authorityEnd]
    let suffix = rest[authorityEnd...]
    guard !authority.isEmpty, !authority.contains("@") else { return nil }

    let normalizedAuthority: String
    if authority.hasPrefix("[") {
      guard let closeBracket = authority.firstIndex(of: "]") else { return nil }
      let hostPart = authority[...closeBracket]
      let portPart = authority[authority.index(after: closeBracket)...]
      if !portPart.isEmpty {
        guard portPart.hasPrefix(":") else { return nil }
        let digits = portPart.dropFirst()
        guard !digits.isEmpty, digits.count <= 5,
          digits.allSatisfy({ $0 >= "0" && $0 <= "9" }),
          let portNum = Int(digits), (1...65535).contains(portNum)
        else {
          return nil
        }
      }
      normalizedAuthority = String(hostPart) + String(portPart)
    } else {
      let hostSub: Substring
      let portSuffix: String
      if let colon = authority.firstIndex(of: ":") {
        hostSub = authority[..<colon]
        let digits = authority[authority.index(after: colon)...]
        guard !digits.isEmpty, digits.count <= 5,
          digits.allSatisfy({ $0 >= "0" && $0 <= "9" }),
          let portNum = Int(digits), (1...65535).contains(portNum)
        else {
          return nil
        }
        portSuffix = ":\(portNum)"
      } else {
        hostSub = authority
        portSuffix = ""
      }
      guard !hostSub.isEmpty else { return nil }
      let asciiHost: String
      if hostSub.utf8.allSatisfy({ $0 < 0x80 }) {
        asciiHost = String(hostSub)
      } else {
        let dotNormalized = normalizeIdnDotSeparators(hostSub)
        let hasTrailingDot = dotNormalized.hasSuffix(".")
        let trimmed = hasTrailingDot ? dotNormalized.dropLast() : dotNormalized[...]
        let rawLabels = trimmed.split(separator: ".", omittingEmptySubsequences: false)
        var encodedLabels: [String] = []
        encodedLabels.reserveCapacity(rawLabels.count)
        for label in rawLabels {
          guard !label.isEmpty, let encoded = punycodeEncodeLabel(String(label)) else {
            return nil
          }
          encodedLabels.append(encoded)
        }
        asciiHost = encodedLabels.joined(separator: ".") + (hasTrailingDot ? "." : "")
      }
      normalizedAuthority = asciiHost + portSuffix
    }

    let normalizedSuffix = percentEncodeForFoundationUrl(String(suffix))
    let normalizedString = "https://\(normalizedAuthority)\(normalizedSuffix)"
    guard let url = URL(string: normalizedString), isSecureHttpsUrl(url) else {
      return nil
    }
    return url
  }

  /// Removes orphaned `async-wallpaper-*` temporary files older than [maxAgeSeconds].
  static func sweepOrphanedTemporaryFiles(maxAgeSeconds: TimeInterval = 3600) {
    let fm = FileManager.default
    let tempDir = fm.temporaryDirectory
    guard
      let entries = try? fm.contentsOfDirectory(
        at: tempDir,
        includingPropertiesForKeys: [.contentModificationDateKey],
        options: [.skipsSubdirectoryDescendants]
      )
    else {
      return
    }
    let cutoff = Date().addingTimeInterval(-maxAgeSeconds)
    for fileUrl in entries {
      guard fileUrl.lastPathComponent.hasPrefix("async-wallpaper-") else { continue }
      if let values = try? fileUrl.resourceValues(forKeys: [.contentModificationDateKey]),
        let modified = values.contentModificationDate,
        modified < cutoff
      {
        unlinkFile(at: fileUrl)
      }
    }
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
    sessionConfig.urlCache = nil
    sessionConfig.requestCachePolicy = .reloadIgnoringLocalCacheData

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
    let delegate = self.delegate
    serialQueue.async {
      delegate.markInvalidated()
      session.finishTasksAndInvalidate()
    }
  }

  func cancelAllAndInvalidate() {
    let session = self.session
    let delegate = self.delegate
    serialQueue.async {
      delegate.markInvalidated()
      session.invalidateAndCancel()
    }
  }

  func download(from url: URL, completion: @escaping (Result<URL, Error>) -> Void) {
    guard isSecureHttpsUrl(url) else {
      completion(.failure(WallpaperDownloadTransportError.invalidUrl))
      return
    }

    var request = URLRequest(url: url)
    request.cachePolicy = .reloadIgnoringLocalCacheData
    request.setValue(Self.acceptHeaderValue, forHTTPHeaderField: "Accept")
    #if canImport(Darwin)
      if #available(iOS 15.0, macOS 12.0, *) {
        request.assumesHTTP3Capable = true
      }
    #endif

    let session = self.session
    let delegate = self.delegate
    let maximumBytes = self.maximumBytes
    serialQueue.async {
      guard !delegate.isInvalidated else {
        completion(.failure(WallpaperDownloadTransportError.transportFailure))
        return
      }
      let task = session.dataTask(with: request)
      delegate.register(
        task: task,
        request: request,
        maximumBytes: maximumBytes,
        retryCount: 0,
        completion: completion
      )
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
  private static let maxTransientRetries = 1
  private static let magicHeaderLength = 12
  private static let maxMagicHeaderLength = 32

  private final class TaskState {
    let task: URLSessionDataTask
    let request: URLRequest
    let maximumBytes: Int
    let retryCount: Int
    let completion: (Result<URL, Error>) -> Void
    var temporaryFile: URL?
    var fileDescriptor: Int32 = -1
    var writeBuffer: UnsafeMutablePointer<UInt8>?
    var bufferedCount = 0
    var receivedBytes = 0
    var redirectCount = 0
    var receivedHttpResponse = false
    var headerPrefix = (
      UInt64(0), UInt64(0), UInt64(0), UInt64(0)
    )
    var headerPrefixCount = 0
    var headerTargetLength = WallpaperDownloadSessionDelegate.magicHeaderLength
    var headerValidated = false

    init(
      task: URLSessionDataTask,
      request: URLRequest,
      maximumBytes: Int,
      retryCount: Int,
      completion: @escaping (Result<URL, Error>) -> Void
    ) {
      self.task = task
      self.request = request
      self.maximumBytes = maximumBytes
      self.retryCount = retryCount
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
  private(set) var isInvalidated = false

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

  func markInvalidated() {
    isInvalidated = true
  }

  func register(
    task: URLSessionDataTask,
    request: URLRequest,
    maximumBytes: Int,
    retryCount: Int,
    completion: @escaping (Result<URL, Error>) -> Void
  ) {
    tasks[task.taskIdentifier] = TaskState(
      task: task,
      request: request,
      maximumBytes: maximumBytes,
      retryCount: retryCount,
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
    let contentType = httpResponse.value(forHTTPHeaderField: "Content-Type")
    guard isAcceptableHttpContentType(contentType) else {
      finish(
        taskIdentifier: dataTask.taskIdentifier,
        result: .failure(WallpaperDownloadTransportError.invalidContentType)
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
    guard let state = tasks[task.taskIdentifier] else {
      completionHandler(nil)
      return
    }
    state.redirectCount += 1
    guard state.redirectCount <= WallpaperDownloadTransport.maximumRedirects else {
      finish(
        taskIdentifier: task.taskIdentifier,
        result: .failure(WallpaperDownloadTransportError.tooManyRedirects)
      )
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
    if !state.headerValidated {
      // Copy at most 32 bytes into the stack tuple without flattening multi-region Data.
      let needed = Self.maxMagicHeaderLength - state.headerPrefixCount
      let take = min(needed, data.count)
      if take > 0 {
        withUnsafeMutableBytes(of: &state.headerPrefix) { dstRaw in
          guard let dst = dstRaw.bindMemory(to: UInt8.self).baseAddress else { return }
          data.copyBytes(to: dst.advanced(by: state.headerPrefixCount), count: take)
        }
        state.headerPrefixCount += take
      }
      if state.headerPrefixCount >= state.headerTargetLength {
        let outcome: MagicSniffOutcome = withUnsafeBytes(of: &state.headerPrefix) { raw in
          guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return .rejected }
          return sniffImageMagicBytes(base, count: state.headerPrefixCount, isFinal: false)
        }
        switch outcome {
        case .recognized:
          state.headerValidated = true
        case .needMoreBytes(let targetLength):
          state.headerTargetLength = min(Self.maxMagicHeaderLength, targetLength)
        case .rejected:
          finish(
            taskIdentifier: dataTask.taskIdentifier,
            result: .failure(WallpaperDownloadTransportError.invalidImage),
            cancelTask: true
          )
          return
        }
      }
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
    if let error {
      if !isInvalidated && shouldRetryTransientError(error, state: state) {
        _ = tasks.removeValue(forKey: task.taskIdentifier)
        cleanupFailureResources(state)
        let retryTask = session.dataTask(with: state.request)
        register(
          task: retryTask,
          request: state.request,
          maximumBytes: state.maximumBytes,
          retryCount: state.retryCount + 1,
          completion: state.completion
        )
        retryTask.resume()
        return
      }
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
    } else if !state.headerValidated && state.headerPrefixCount >= Self.magicHeaderLength {
      let outcome: MagicSniffOutcome = withUnsafeBytes(of: &state.headerPrefix) { raw in
        guard let base = raw.bindMemory(to: UInt8.self).baseAddress else { return .rejected }
        return sniffImageMagicBytes(base, count: state.headerPrefixCount, isFinal: true)
      }
      if case .recognized = outcome, let temporaryFile = state.temporaryFile {
        finish(taskIdentifier: task.taskIdentifier, result: .success(temporaryFile))
      } else {
        finish(
          taskIdentifier: task.taskIdentifier,
          result: .failure(WallpaperDownloadTransportError.invalidImage)
        )
      }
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
    isInvalidated = true
    let remainingIds = Array(tasks.keys)
    for taskIdentifier in remainingIds {
      finish(
        taskIdentifier: taskIdentifier,
        result: .failure(WallpaperDownloadTransportError.transportFailure)
      )
    }
  }

  private func shouldRetryTransientError(_ error: Error, state: TaskState) -> Bool {
    guard state.retryCount < Self.maxTransientRetries, state.receivedBytes == 0 else {
      return false
    }
    let nsError = error as NSError
    guard nsError.domain == NSURLErrorDomain else { return false }
    return nsError.code == URLError.networkConnectionLost.rawValue
      || nsError.code == URLError.cannotConnectToHost.rawValue
  }

  private func cleanupFailureResources(_ state: TaskState) {
    if state.fileDescriptor >= 0 {
      _ = closeFileDescriptor(state.fileDescriptor)
      state.fileDescriptor = -1
    }
    state.bufferedCount = 0
    if let temporaryFile = state.temporaryFile {
      unlinkFile(at: temporaryFile)
      state.temporaryFile = nil
    }
    if let writeBuffer = state.writeBuffer {
      state.writeBuffer = nil
      returnBuffer(writeBuffer)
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
      cleanupFailureResources(state)
      if cancelTask {
        state.task.cancel()
      }
    } else if let writeBuffer = state.writeBuffer {
      state.writeBuffer = nil
      returnBuffer(writeBuffer)
    }

    state.completion(finalResult)
  }
}
