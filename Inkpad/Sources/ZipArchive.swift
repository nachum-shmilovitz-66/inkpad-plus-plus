#if canImport(Compression)
import Compression
#endif
import Foundation

/// A zip writer for Send Feedback on Linux (MAC-97), where the Mac's ditto does not exist and
/// zip(1) is not always installed, and on iOS (MAC-100), which runs no tools at all. Every regular
/// file under a folder goes in, by its path relative to the folder, deflated (GLib's zlib on Linux,
/// Apple's Compression elsewhere) and stored when that would not be smaller. No ZIP64: the feedback
/// zip stays far under 4 GB (its logs are capped at 50 MB).
enum ZipArchive {
    struct Entry {
        var name: String
        var data: Data
    }

    enum ZipError: LocalizedError {
        case tooLarge
        case compression
        var errorDescription: String? {
            switch self {
            case .tooLarge: return "The archive would be too large."
            case .compression: return "The archive could not be compressed."
            }
        }
    }

    /// Every regular file under `folder` (sorted, so archives come out the same), into `zip`.
    static func write(folder: URL, to zip: URL) throws {
        let base = folder.standardizedFileURL.resolvingSymlinksInPath().path
        var entries: [Entry] = []
        let enumerator = FileManager.default.enumerator(at: folder, includingPropertiesForKeys: [.isRegularFileKey, .isSymbolicLinkKey])
        var files: [URL] = []
        while let url = enumerator?.nextObject() as? URL {
            let values = try url.resourceValues(forKeys: [.isRegularFileKey, .isSymbolicLinkKey])
            if values.isRegularFile == true && values.isSymbolicLink != true { files.append(url) }
        }
        for url in files {
            let path = url.standardizedFileURL.resolvingSymlinksInPath().path
            guard path.hasPrefix(base + "/") else { continue }  // never anything outside the folder
            entries.append(Entry(name: String(path.dropFirst(base.count + 1)), data: try Data(contentsOf: url)))
        }
        entries.sort { $0.name < $1.name }
        try archive(entries).write(to: zip, options: .atomic)
    }

    /// The archive's bytes: local headers and data, then the central directory.
    static func archive(_ entries: [Entry], date: Date = Date()) throws -> Data {
        var out = Data()
        var central = Data()
        let (dosTime, dosDate) = dosDateTime(date)
        for entry in entries {
            let name = Data(entry.name.utf8)
            let crc = crc32(entry.data)
            let deflated = try deflate(entry.data)
            let (method, body): (UInt16, Data) = deflated.count < entry.data.count ? (8, deflated) : (0, entry.data)
            guard out.count < Int(UInt32.max), body.count < Int(UInt32.max), entry.data.count < Int(UInt32.max) else { throw ZipError.tooLarge }
            let offset = UInt32(out.count)
            // Local file header. Flag bit 11: the name is UTF-8.
            out.append(le32(0x0403_4b50)); out.append(le16(20)); out.append(le16(0x0800)); out.append(le16(method))
            out.append(le16(dosTime)); out.append(le16(dosDate)); out.append(le32(crc))
            out.append(le32(UInt32(body.count))); out.append(le32(UInt32(entry.data.count)))
            out.append(le16(UInt16(name.count))); out.append(le16(0)); out.append(name)
            out.append(body)
            // Its central directory record.
            central.append(le32(0x0201_4b50)); central.append(le16(0x0314)); central.append(le16(20)); central.append(le16(0x0800))
            central.append(le16(method)); central.append(le16(dosTime)); central.append(le16(dosDate)); central.append(le32(crc))
            central.append(le32(UInt32(body.count))); central.append(le32(UInt32(entry.data.count)))
            central.append(le16(UInt16(name.count))); central.append(le16(0)); central.append(le16(0))
            central.append(le16(0)); central.append(le16(0)); central.append(le32(0o100644 << 16)); central.append(le32(offset))
            central.append(name)
        }
        guard entries.count < Int(UInt16.max), out.count + central.count < Int(UInt32.max) else { throw ZipError.tooLarge }
        let centralOffset = UInt32(out.count)
        out.append(central)
        out.append(le32(0x0605_4b50)); out.append(le16(0)); out.append(le16(0))
        out.append(le16(UInt16(entries.count))); out.append(le16(UInt16(entries.count)))
        out.append(le32(UInt32(central.count))); out.append(le32(centralOffset)); out.append(le16(0))
        return out
    }

    /// Raw deflate (no zlib header), as a zip entry stores it.
    #if os(Linux)
    static func deflate(_ data: Data) throws -> Data {
        guard let compressor = g_zlib_compressor_new(G_ZLIB_COMPRESSOR_FORMAT_RAW, -1) else { throw ZipError.compression }
        defer { g_object_unref(UnsafeMutableRawPointer(compressor)) }
        let converter = compressor  // a GZlibCompressor is a GConverter
        var out = Data()
        var buffer = [UInt8](repeating: 0, count: 64 * 1024)
        var offset = 0
        let input = [UInt8](data)
        while true {
            var read: gsize = 0, written: gsize = 0
            var error: UnsafeMutablePointer<GError>?
            let result = input.withUnsafeBytes { bytes in
                buffer.withUnsafeMutableBytes { target in
                    g_converter_convert(converter, bytes.baseAddress.map { $0 + offset }, gsize(input.count - offset),
                                        target.baseAddress, gsize(target.count), GConverterFlags(rawValue: 1),  // G_CONVERTER_INPUT_AT_END
                                        &read, &written, &error)
                }
            }
            if let error { g_error_free(error) }
            guard result != G_CONVERTER_ERROR else { throw ZipError.compression }
            offset += Int(read)
            out.append(contentsOf: buffer[0..<Int(written)])
            if result == G_CONVERTER_FINISHED { return out }
        }
    }
    #else
    static func deflate(_ data: Data) throws -> Data {
        // COMPRESSION_ZLIB is raw deflate (RFC 1951), which is what a zip entry stores.
        guard !data.isEmpty else { return Data([0x03, 0x00]) }  // an empty final block
        let capacity = data.count + data.count / 10 + 64
        var out = Data(count: capacity)
        let written = out.withUnsafeMutableBytes { target in
            data.withUnsafeBytes { source in
                compression_encode_buffer(target.bindMemory(to: UInt8.self).baseAddress!, capacity,
                                          source.bindMemory(to: UInt8.self).baseAddress!, data.count, nil, COMPRESSION_ZLIB)
            }
        }
        // 0 means it did not fit: storing is never larger, so say "not smaller" with the input.
        guard written > 0 else { return data }
        return out.prefix(written)
    }
    #endif

    private static let crcTable: [UInt32] = (0..<256).map { n -> UInt32 in
        var c = UInt32(n)
        for _ in 0..<8 { c = c & 1 != 0 ? 0xEDB8_8320 ^ (c >> 1) : c >> 1 }
        return c
    }

    static func crc32(_ data: Data) -> UInt32 {
        var c: UInt32 = 0xFFFF_FFFF
        for byte in data { c = crcTable[Int((c ^ UInt32(byte)) & 0xFF)] ^ (c >> 8) }
        return c ^ 0xFFFF_FFFF
    }

    /// MS-DOS time and date, local time, as zip readers show them.
    static func dosDateTime(_ date: Date) -> (time: UInt16, date: UInt16) {
        // Always the Gregorian year: the device's own calendar (Buddhist, Hebrew) may have one that does
        // not fit the format's seven bits (1980 to 2107), and that stopped the app (#17).
        let c = Calendar(identifier: .gregorian).dateComponents([.year, .month, .day, .hour, .minute, .second], from: date)
        let year = min(max((c.year ?? 1980) - 1980, 0), 127)
        let time = UInt16(((c.hour ?? 0) << 11) | ((c.minute ?? 0) << 5) | ((c.second ?? 0) / 2))
        return (time, UInt16((year << 9) | ((c.month ?? 1) << 5) | (c.day ?? 1)))
    }

    private static func le16(_ v: UInt16) -> Data { Data([UInt8(v & 0xFF), UInt8(v >> 8)]) }
    private static func le32(_ v: UInt32) -> Data { Data((0..<4).map { UInt8((v >> (8 * UInt32($0))) & 0xFF) }) }
}
