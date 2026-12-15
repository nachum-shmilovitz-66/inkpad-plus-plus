import Foundation

/// Converting text to and from upstream's legacy code pages (MAC-10's Character sets): Core
/// Foundation's converters on the Mac, glibc's iconv on Linux (MAC-91), which has no Windows code
/// page table in Foundation. Both refuse what they cannot represent, so a save never loses text.
enum CodePageCoding {
    /// The code page's text, or nil if this system cannot convert it or the bytes are invalid.
    static func decode(_ data: Data, codePage cp: Int) -> String? {
        #if os(Linux)
        guard let name = iconvName(cp), let utf8 = iconv(data, from: name, to: "UTF-8") else { return nil }
        return String(data: utf8, encoding: .utf8)
        #else
        guard let e = TextEncoding.stringEncoding(forCodePage: cp) else { return nil }
        return String(data: data, encoding: e)
        #endif
    }

    /// The text in the code page, or nil if a character cannot be represented (or the code page
    /// cannot be converted here).
    static func encode(_ text: String, codePage cp: Int) -> Data? {
        #if os(Linux)
        guard let name = iconvName(cp) else { return nil }
        return iconv(Data(text.utf8), from: "UTF-8", to: name)
        #else
        guard let e = TextEncoding.stringEncoding(forCodePage: cp) else { return nil }
        return text.data(using: e, allowLossyConversion: false)
        #endif
    }

    static func isAvailable(_ cp: Int) -> Bool {
        #if os(Linux)
        guard let name = iconvName(cp) else { return false }
        let cd = iconv_open("UTF-8", name)
        guard cd != invalidDescriptor else { return false }
        iconv_close(cd)
        return true
        #else
        return TextEncoding.stringEncoding(forCodePage: cp) != nil
        #endif
    }

    #if os(Linux)
    /// glibc's name for a code page of `codePageTable`.
    static func iconvName(_ cp: Int) -> String? {
        switch cp {
        case 1250...1258, 437, 720, 737, 775, 850, 852, 855, 857, 858, 860...863, 865, 866, 869, 932, 936, 949, 874:
            return "CP\(cp)"
        case 950: return "BIG5"
        case 51949: return "EUC-KR"
        case 20866: return "KOI8-R"
        case 21866: return "KOI8-U"
        case 10007: return "MAC-CYRILLIC"
        case 28591...28599: return "ISO-8859-\(cp - 28590)"
        case 28603...28605: return "ISO-8859-\(cp - 28590)"
        default: return nil
        }
    }

    private static let invalidDescriptor = UnsafeMutableRawPointer(bitPattern: -1)

    /// Converts all of `input`; nil on an invalid or unrepresentable sequence.
    static func iconv(_ input: Data, from source: String, to target: String) -> Data? {
        let cd = iconv_open(target, source)
        guard cd != invalidDescriptor else { return nil }
        defer { iconv_close(cd) }
        var bytes = [CChar](unsafeUninitializedCapacity: input.count) { buffer, count in
            for (i, b) in input.enumerated() { buffer[i] = CChar(bitPattern: b) }
            count = input.count
        }
        var output = Data()
        var chunk = [CChar](repeating: 0, count: max(256, input.count * 4))
        let ok = bytes.withUnsafeMutableBufferPointer { inBuffer -> Bool in
            var inPointer = inBuffer.baseAddress
            var inLeft = inBuffer.count
            var flushing = false
            while true {
                let (result, written, error) = chunk.withUnsafeMutableBufferPointer { outBuffer -> (Int, Int, Int32) in
                    var outPointer = outBuffer.baseAddress
                    var outLeft = outBuffer.count
                    let r = flushing
                        ? Glibc.iconv(cd, nil, nil, &outPointer, &outLeft)
                        : Glibc.iconv(cd, &inPointer, &inLeft, &outPointer, &outLeft)
                    return (r == -1 ? -1 : 0, outBuffer.count - outLeft, errno)
                }
                output.append(contentsOf: chunk.prefix(written).map { UInt8(bitPattern: $0) })
                if result == -1 {
                    if error == E2BIG { continue }  // the output chunk is full: go on
                    return false                    // EILSEQ / EINVAL: invalid or unrepresentable
                }
                if flushing { return true }
                if inLeft == 0 { flushing = true }   // write any closing shift sequence
            }
        }
        return ok ? output : nil
    }
    #endif
}
