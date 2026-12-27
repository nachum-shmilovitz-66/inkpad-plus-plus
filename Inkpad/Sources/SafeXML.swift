import Foundation

/// Loads XML that may come from anywhere — upstream themes downloaded from the internet, a user
/// stylers.xml (MAC-60). upstream's data files never declare a DTD or entities, so any that do
/// are refused before libxml2 sees them: no local file pulled in by an external entity (and saved
/// back into a theme), no entity expansion bomb, no FIFO to block on. External entities are off
/// besides, and a file larger than any real theme is not read at all. libxml2 converts other
/// encodings (UTF-7, EBCDIC, …) itself, where the same declarations don't look like ASCII, so only
/// files in ASCII's supersets and UTF-16 are parsed.
enum SafeXML {
    /// upstream's largest data file (langs.model.xml) is well under 1 MB.
    static let maximumSize = 5 * 1024 * 1024

    enum Failure: LocalizedError, Equatable {
        case tooLarge(Int)
        case declaresEntities
        case unsupportedEncoding

        var errorDescription: String? {
            switch self {
            case .tooLarge(let bytes): "The XML file is too large (\(bytes) bytes)."
            case .declaresEntities: "The XML file declares a DTD or entities, which Inkpad++ data files never do."
            case .unsupportedEncoding: "The XML file isn't in UTF-8, UTF-16, ASCII, ISO 8859 or a Windows code page."
            }
        }
    }

    static func document(contentsOf url: URL, options: XMLNode.Options = []) throws -> XMLDocument {
        let size = (try? url.resourceValues(forKeys: [.fileSizeKey]).fileSize) ?? 0
        guard size <= maximumSize else { throw Failure.tooLarge(size) }
        return try document(data: Data(contentsOf: url), options: options)
    }

    static func document(data: Data, options: XMLNode.Options = []) throws -> XMLDocument {
        guard data.count <= maximumSize else { throw Failure.tooLarge(data.count) }
        try check(data)
        return try XMLDocument(data: data, options: options.union(.nodeLoadExternalEntitiesNever))
    }

    /// Refuses every encoding in which the next check would miss a declaration, then `<!DOCTYPE` and
    /// `<!ENTITY` in any case and in UTF-16 too.
    static func check(_ data: Data) throws {
        guard let start = beginning(of: data), declaresAllowedEncoding(start) else { throw Failure.unsupportedEncoding }
        let ascii = String(decoding: data.filter { $0 != 0 }, as: UTF8.self).uppercased()
        if ascii.contains("<!DOCTYPE") || ascii.contains("<!ENTITY") { throw Failure.declaresEntities }
    }

    /// The file's first characters, without a byte order mark; nil unless it starts with a UTF-8 or
    /// UTF-16 mark, a `<` in UTF-16, or a `<` after optional whitespace.
    private static func beginning(of data: Data) -> String? {
        let bytes = [UInt8](data.prefix(1024))
        func utf16(from start: Int, bigEndian: Bool) -> String {
            let units = stride(from: start, to: bytes.count - 1, by: 2).map { i in
                bigEndian ? UInt16(bytes[i]) << 8 | UInt16(bytes[i + 1]) : UInt16(bytes[i + 1]) << 8 | UInt16(bytes[i])
            }
            return String(decoding: units, as: UTF16.self)
        }
        // UTF-32 starts like UTF-16 with two zero bytes more.
        if bytes.starts(with: [0xFF, 0xFE, 0, 0]) || bytes.starts(with: [0x3C, 0, 0, 0]) { return nil }
        if bytes.starts(with: [0xFF, 0xFE]) { return utf16(from: 2, bigEndian: false) }
        if bytes.starts(with: [0xFE, 0xFF]) { return utf16(from: 2, bigEndian: true) }
        if bytes.starts(with: [0x3C, 0]) { return utf16(from: 0, bigEndian: false) }
        if bytes.starts(with: [0, 0x3C]) { return utf16(from: 0, bigEndian: true) }
        if bytes.starts(with: [0xEF, 0xBB, 0xBF]) { return String(decoding: bytes[3...], as: UTF8.self) }
        guard bytes.first(where: { ![0x20, 0x09, 0x0A, 0x0D].contains($0) }) == 0x3C else { return nil }
        return String(decoding: bytes, as: UTF8.self)
    }

    /// Whether the XML declaration names no encoding or an allowed one. A declaration that isn't
    /// well formed is refused: libxml2 might read another encoding from it than this does.
    private static func declaresAllowedEncoding(_ start: String) -> Bool {
        func matches(_ pattern: String) -> Bool {
            start.range(of: "^[ \\t\\r\\n]*" + pattern, options: [.regularExpression, .caseInsensitive]) != nil
        }
        guard matches(#"<\?xml(?![A-Za-z0-9._:-])"#) else { return true }  // none: UTF-8, or the byte order mark's
        let space = #"[ \t\r\n]"#, equals = #"[ \t\r\n]*=[ \t\r\n]*"#
        func attribute(_ name: String, _ value: String) -> String { "\(name)\(equals)(\"(\(value))\"|'(\(value))')" }
        let encodings = "utf-8|utf-16(le|be)?|us-ascii|ascii|iso-8859-[0-9]{1,2}|windows-125[0-9]"
        return matches(#"<\?xml"# + "\(space)+" + attribute("version", "[0-9.]+")
            + "(\(space)+" + attribute("encoding", encodings) + ")?"
            + "(\(space)+" + attribute("standalone", "yes|no") + ")?\(space)*" + #"\?>"#)
    }
}
