import Foundation

/// File encodings, named as in upstream's Encoding menu and status bar.
enum TextEncoding: Equatable {
    case utf8, utf8BOM, utf16LE, utf16BE
    /// "ANSI": Windows-1252 (upstream's ANSI is the system code page; 1252 is the Western one).
    case ansi
    /// A legacy code page from upstream's Character sets (e.g. 1255 Windows-1255 Hebrew),
    /// found by encoding detection (MAC-10). Always one listed in `codePageTable`.
    case codePage(Int)

    var statusName: String {
        switch self {
        case .utf8: "UTF-8"
        case .utf8BOM: "UTF-8-BOM"
        case .utf16LE: "UTF-16 LE BOM"
        case .utf16BE: "UTF-16 BE BOM"
        case .ansi: "ANSI"
        case .codePage(let cp): codePageTable.first { $0.codePage == cp }?.name ?? "Code page \(cp)"
        }
    }

    #if !os(Linux)
    /// Foundation's encoding for a Windows code page, if macOS can convert it. (Linux converts
    /// code pages with iconv: CodePageCoding.)
    static func stringEncoding(forCodePage cp: Int) -> String.Encoding? {
        let cf = CFStringConvertWindowsCodepageToEncoding(UInt32(cp))
        guard cf != kCFStringEncodingInvalidId, CFStringIsEncodingAvailable(cf) else { return nil }
        return String.Encoding(rawValue: CFStringConvertEncodingToNSStringEncoding(cf))
    }
    #endif
}

/// Line endings, as Scintilla's SC_EOL_* values.
enum LineEnding: Int {
    case crlf = 0, cr = 1, lf = 2

    var statusName: String {
        switch self {
        case .crlf: "Windows (CR LF)"
        case .cr: "Macintosh (CR)"
        case .lf: "Unix (LF)"
        }
    }

    /// The first line ending in the text decides, as in upstream.
    static func detect(utf8 data: Data) -> LineEnding? {
        var previousCR = false
        for byte in data {
            if previousCR { return byte == 0x0A ? .crlf : .cr }
            if byte == 0x0D { previousCR = true } else if byte == 0x0A { return .lf }
        }
        return previousCR ? .cr : nil
    }
}

/// Decodes file bytes into the UTF-8 buffer Scintilla edits, and encodes them back on save.
enum TextFile {
    struct Loaded {
        let utf8: Data
        let encoding: TextEncoding
        let lineEnding: LineEnding?
        /// The text describes the file's table (Parquet, #23) and isn't the file's own: it is read-only,
        /// and saving it into the file would destroy the file.
        var isTable = false
    }

    enum SaveError: LocalizedError, Equatable {
        case unrepresentable(TextEncoding)
        case tableOverItsFile
        var errorDescription: String? {
            switch self {
            case .unrepresentable(let e): "The text contains characters that cannot be saved as \(e.statusName)."
            case .tableOverItsFile: "This text only shows the file's table. Saving it over the file would destroy the file: choose another name."
            }
        }
    }

    /// MAC-63: upstream refuses files over 2 GB ("File is too big to be opened"); so does Inkpad++,
    /// before reading a byte (a whole-file read of more would exhaust memory).
    static var maximumOpenSize: Int64 = 2 * 1024 * 1024 * 1024

    struct TooLarge: LocalizedError, Equatable {
        let size: Int64
        var errorDescription: String? { "The file is too big to be opened by \(AppName.display) (\(ByteCountFormatter.string(fromByteCount: size, countStyle: .file)))." }
    }

    /// Reads a whole file, refusing one larger than `maximumOpenSize`.
    static func read(_ url: URL) throws -> Data {
        if let size = try? FileManager.default.attributesOfItem(atPath: url.path)[.size] as? NSNumber,
           size.int64Value > maximumOpenSize {
            throw TooLarge(size: size.int64Value)
        }
        return try Data(contentsOf: url)
    }

    /// What the editor shows of a file, and the bytes that tell its language: its text, or a table.
    static func load(_ url: URL) throws -> (data: Data, loaded: Loaded) {
        if let table = try ParquetTable.text(of: url) {
            return (table, Loaded(utf8: table, encoding: .utf8, lineEnding: .lf, isTable: true))
        }
        let data = try read(url)
        return (data, decode(data))
    }

    /// A table is plain text whatever its file is called.
    static func language(for url: URL, content: Data, isTable: Bool) -> LanguageInfo {
        isTable ? LanguageCatalog.shared.plainText : LanguageCatalog.shared.language(for: url, content: content)
    }

    /// The name Save As proposes for a table: "orders.parquet" becomes "orders.txt".
    static func tableName(for url: URL) -> String { url.deletingPathExtension().lastPathComponent + ".txt" }

    /// Throws when a table would be written into the file it was read from, under whatever name.
    static func checkTable(from source: URL?, to target: URL) throws {
        guard let source else { return }
        let isSame = source.resolvingSymlinksInPath().standardizedFileURL == target.resolvingSymlinksInPath().standardizedFileURL
        var a = stat(), b = stat()
        let isLinked = stat(source.path, &a) == 0 && stat(target.path, &b) == 0 && a.st_ino == b.st_ino && a.st_dev == b.st_dev
        if isSame || isLinked { throw SaveError.tableOverItsFile }
    }

    static func decode(_ data: Data) -> Loaded {
        let bytes = [UInt8](data.prefix(3))
        let utf8: Data
        let encoding: TextEncoding
        if bytes.starts(with: [0xEF, 0xBB, 0xBF]) {
            utf8 = data.dropFirst(3)
            encoding = .utf8BOM
        } else if bytes.starts(with: [0xFF, 0xFE]) {
            utf8 = convert(data.dropFirst(2), from: .utf16LittleEndian)
            encoding = .utf16LE
        } else if bytes.starts(with: [0xFE, 0xFF]) {
            utf8 = convert(data.dropFirst(2), from: .utf16BigEndian)
            encoding = .utf16BE
        } else if String(data: data, encoding: .utf8) != nil {
            // Valid UTF-8 first: multi-byte UTF-8 sequences almost never occur by chance in a
            // legacy code page, while uchardet can misread short UTF-8 text (upstream itself
            // has to ignore its TIS-620 answers for that reason).
            utf8 = data
            encoding = .utf8
        } else if let cp = EncodingDetector.detectCodePage(data),
                  let decoded = decodeCodePage(data, cp) {
            utf8 = decoded.utf8
            encoding = decoded.encoding
        } else {
            utf8 = convert(data, from: .windowsCP1252)
            encoding = .ansi
        }
        return Loaded(utf8: Data(utf8), encoding: encoding, lineEnding: LineEnding.detect(utf8: utf8))
    }

    static func encode(_ utf8: Data, as encoding: TextEncoding) throws -> Data {
        switch encoding {
        case .utf8:
            return utf8
        case .utf8BOM:
            return Data([0xEF, 0xBB, 0xBF]) + utf8
        case .codePage(let cp):
            guard let text = String(data: utf8, encoding: .utf8),
                  let body = CodePageCoding.encode(text, codePage: cp) else { throw SaveError.unrepresentable(encoding) }
            return body
        case .utf16LE, .utf16BE, .ansi:
            guard let text = String(data: utf8, encoding: .utf8) else { throw SaveError.unrepresentable(encoding) }
            let target: String.Encoding
            switch encoding {
            case .utf16LE: target = .utf16LittleEndian
            case .utf16BE: target = .utf16BigEndian
            default: target = .windowsCP1252
            }
            guard let body = text.data(using: target, allowLossyConversion: false) else {
                throw SaveError.unrepresentable(encoding)
            }
            let bom: [UInt8] = encoding == .utf16LE ? [0xFF, 0xFE] : encoding == .utf16BE ? [0xFE, 0xFF] : []
            return Data(bom) + body
        }
    }

    /// Decodes with a detected code page. 1252 and ISO 8859-1 are reported as ANSI (that is what
    /// ANSI means here); a code page macOS cannot convert, or bytes it rejects, give nil.
    static func decodeCodePage(_ data: Data, _ cp: Int) -> (utf8: Data, encoding: TextEncoding)? {
        if cp == 1252 || cp == 28591 { return (convert(data, from: .windowsCP1252), .ansi) }
        guard codePageTable.contains(where: { $0.codePage == cp }),
              let text = CodePageCoding.decode(data, codePage: cp) else { return nil }
        return (Data(text.utf8), .codePage(cp))
    }

    private static func convert(_ data: Data, from encoding: String.Encoding) -> Data {
        // Windows-1252 leaves five bytes undefined; fall back to Latin-1, which maps every byte.
        let text = String(data: data, encoding: encoding)
            ?? String(data: data, encoding: .isoLatin1) ?? ""
        return Data(text.utf8)
    }
}
