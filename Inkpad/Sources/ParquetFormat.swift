import Foundation

/// Turns the stored values of one column into text.
struct ParquetFormat {
    private let logical: ParquetLogicalType?, physical: ParquetPhysicalType?, limit: Int
    /// Inside lists and structs a text is in quotes, so that its commas and brackets are its own.
    private let quotes: Bool
    private let isRaw: Bool
    /// Of the bytes of a variant; a longer one isn't shown.
    static let maximumRaw = 64 << 10

    init(_ leaf: ParquetNode, limit: Int) {
        logical = leaf.logical
        physical = leaf.physical
        quotes = leaf.isNested
        isRaw = leaf.isRaw
        self.limit = limit
    }

    /// Numbers are aligned to the right.
    static func isNumber(_ node: ParquetNode) -> Bool {
        guard !node.isNested, let physical = node.physical else { return false }
        switch node.logical {
        case .integer, .decimal, .float16: return true
        case nil: return [.int32, .int64, .float, .double].contains(physical)
        default: return false
        }
    }

    func bool(_ value: Bool) -> String { value ? "true" : "false" }
    func float(_ value: Float) -> String { "\(value)" }
    func double(_ value: Double) -> String { "\(value)" }

    func int(_ value: Int64) -> String {
        switch logical {
        case .date: return Self.date(value)
        case .time(let unit): return Self.time(value, unit)
        case .timestamp(let unit, _): return Self.timestamp(value, unit)
        case .decimal(_, let scale): return Self.decimal("\(value.magnitude)", isNegative: value < 0, scale: scale)
        case .integer(let bits, signed: false):
            return physical == .int32 || bits <= 32 ? "\(UInt32(truncatingIfNeeded: value))" : "\(UInt64(bitPattern: value))"
        default: return "\(value)"
        }
    }

    /// The old 12-byte timestamp of Hive and Impala: nanoseconds of the day, then the Julian day.
    func int96(_ value: ArraySlice<UInt8>) -> String {
        guard value.count == 12 else { return Self.hex(value, limit: limit) }
        let nanos = value.prefix(8).reversed().reduce(UInt64(0)) { $0 << 8 | UInt64($1) }
        let day = value.suffix(4).reversed().reduce(UInt32(0)) { $0 << 8 | UInt32($1) }
        guard nanos < 86_400_000_000_000 else { return Self.hex(value, limit: limit) }
        return Self.date(Int64(day) - 2_440_588) + " " + Self.time(Int64(nanos), .nanos)
    }

    func bytes(_ value: ArraySlice<UInt8>) -> String {
        if isRaw { return value.count <= Self.maximumRaw ? Self.digits(value) : "" }
        switch logical {
        case .text, .json: return text(value)
        case .decimal(_, let scale) where value.count <= 64 && !value.isEmpty:
            let isNegative = value.first! >= 0x80
            return Self.decimal(Self.magnitude(value), isNegative: isNegative, scale: scale)
        case .uuid where value.count == 16: return Self.uuid(value)
        case .bson: return ParquetValues.bson(value, limit: limit) ?? Self.hex(value, limit: limit)
        case .geometry, .geography: return ParquetValues.geometry(value, limit: limit) ?? Self.hex(value, limit: limit)
        case .float16 where value.count == 2:
            return Self.half(UInt16(value.last!) << 8 | UInt16(value.first!))
        case .interval where value.count == 12:
            let parts = (0..<3).map { part in value.dropFirst(part * 4).prefix(4).reversed().reduce(UInt32(0)) { $0 << 8 | UInt32($1) } }
            return "\(parts[0]) months \(parts[1]) days \(parts[2]) ms"
        case nil where physical == .byteArray && Self.isText(value.prefix(limit * 4)):
            return text(value)  // older programs write texts without saying so
        default: return Self.hex(value, limit: limit)
        }
    }

    private func text(_ value: ArraySlice<UInt8>) -> String {
        // No character takes more than 4 bytes: what is behind them can't be shown anyway.
        let head = value.prefix((limit + 1) * 4)
        let shown = Self.clean(String(decoding: head, as: UTF8.self), limit: limit, isCut: head.count < value.count)
        return quotes ? Self.quoted(shown) : shown
    }

    private static func quoted(_ text: String) -> String { "\"" + text.replacingOccurrences(of: "\"", with: "\\\"", options: .literal) + "\"" }

    static func quoted(_ value: ArraySlice<UInt8>, limit: Int) -> String {
        let head = value.prefix((limit + 1) * 4)
        return quoted(clean(String(decoding: head, as: UTF8.self), limit: limit, isCut: head.count < value.count))
    }

    // MARK: - Texts

    /// One line of at most `limit` characters: line breaks, tabs and characters that would disturb the
    /// table (control characters, changes of the writing direction) are written as escapes.
    static func clean(_ text: String, limit: Int, isCut: Bool = false) -> String {
        var result = "", count = 0
        for scalar in text.unicodeScalars {
            guard count < limit else { return result + "…" }
            count += 1
            switch scalar.value {
            case 0x0A: result += "\\n"
            case 0x0D: result += "\\r"
            case 0x09: result += "\\t"
            case 0..<0x20, 0x7F..<0xA0, 0x2028, 0x2029, 0x200E, 0x200F, 0x061C, 0x202A...0x202E, 0x2066...0x2069, 0xFEFF:
                result += "\\u{" + String(scalar.value, radix: 16) + "}"
            default: result.unicodeScalars.append(scalar)
            }
        }
        return isCut ? result + "…" : result
    }

    /// Whether bytes without a type are readable text (their end may be cut inside a character).
    static func isText(_ bytes: ArraySlice<UInt8>) -> Bool {
        guard !bytes.contains(where: { $0 < 0x20 && $0 != 0x09 && $0 != 0x0A && $0 != 0x0D || $0 == 0x7F }) else { return false }
        return (0...min(3, bytes.count)).contains { String(bytes: bytes.dropLast($0), encoding: .utf8) != nil }
    }

    static func uuid(_ value: ArraySlice<UInt8>) -> String {
        let digits = Array(digits(value))
        return [digits[0..<8], digits[8..<12], digits[12..<16], digits[16..<20], digits[20..<32]].map { String($0) }.joined(separator: "-")
    }

    /// What `digits` wrote.
    static func bytes(ofDigits text: String) -> [UInt8] {
        func digit(_ c: UInt8) -> UInt8 { c < 0x3A ? c &- 0x30 : c &- 0x57 }
        let digits = Array(text.utf8)
        return (0..<digits.count / 2).map { digit(digits[$0 * 2]) << 4 | digit(digits[$0 * 2 + 1]) }
    }

    private static func digits(_ bytes: ArraySlice<UInt8>) -> String {
        let hex = Array("0123456789abcdef".utf8)
        return String(decoding: bytes.flatMap { [hex[Int($0 >> 4)], hex[Int($0 & 15)]] }, as: UTF8.self)
    }

    static func hex(_ bytes: ArraySlice<UInt8>, limit: Int) -> String {
        let shown = bytes.prefix(max(limit / 2 - 1, 1))
        return "0x" + digits(shown) + (shown.count < bytes.count ? "…" : "")
    }

    // MARK: - Numbers

    /// Without the ".0" of a whole number, as maps write them.
    static func coordinate(_ value: Double) -> String {
        let text = "\(value)"
        return text.hasSuffix(".0") ? String(text.dropLast(2)) : text
    }

    /// The absolute value of a big-endian two's complement number, in decimal digits.
    static func magnitude(_ bytes: ArraySlice<UInt8>) -> String {
        var number = Array(bytes)
        if let first = number.first, first >= 0x80 {
            var carry = true
            for i in number.indices.reversed() {
                number[i] = ~number[i]
                if carry { (number[i], carry) = number[i].addingReportingOverflow(1) }
            }
        }
        var groups: [UInt32] = []  // of 9 digits, the lowest first
        for byte in number {
            var carry = UInt64(byte)
            for i in groups.indices {
                carry += UInt64(groups[i]) << 8
                groups[i] = UInt32(carry % 1_000_000_000)
                carry /= 1_000_000_000
            }
            if carry > 0 { groups.append(UInt32(carry)) }
        }
        guard let top = groups.last else { return "0" }
        return groups.dropLast().reversed().reduce("\(top)") { $0 + pad(Int64($1), 9) }
    }

    static func decimal(_ digits: String, isNegative: Bool, scale: Int) -> String {
        let sign = isNegative ? "-" : ""
        guard 1...200 ~= scale else { return sign + digits }
        let padded = String(repeating: "0", count: max(scale + 1 - digits.count, 0)) + digits
        return sign + padded.dropLast(scale) + "." + padded.suffix(scale)
    }

    private static func half(_ bits: UInt16) -> String {
        let exponent = Int(bits >> 10 & 31), fraction = Float(bits & 1023), sign: Float = bits >= 0x8000 ? -1 : 1
        switch exponent {
        case 0: return "\(sign * fraction / 16_777_216)"
        case 31: return fraction == 0 ? "\(sign * .infinity)" : "nan"
        default: return "\(sign * Float(sign: .plus, exponent: exponent - 15, significand: 1 + fraction / 1024))"
        }
    }

    private static func pad(_ value: Int64, _ width: Int) -> String {
        let text = "\(value)"
        return String(repeating: "0", count: max(width - text.count, 0)) + text
    }

    // MARK: - Dates and times

    /// Days since 1970-01-01, in the Gregorian calendar without a gap (as Parquet defines it).
    static func date(_ days: Int64) -> String {
        guard days.magnitude < 1 << 50 else { return "\(days) days" }
        // Eras of 400 years that begin on 1 March, so that leap days are the last of a year.
        let shifted = days + 719_468
        let era = (shifted >= 0 ? shifted : shifted - 146_096) / 146_097
        let day = shifted - era * 146_097
        let year = (day - day / 1460 + day / 36_524 - day / 146_096) / 365
        let dayOfYear = day - (365 * year + year / 4 - year / 100)
        let month = (5 * dayOfYear + 2) / 153
        let y = year + era * 400 + (month >= 10 ? 1 : 0)
        return (y < 0 ? "-" + pad(-y, 4) : pad(y, 4)) + "-" + pad(month < 10 ? month + 3 : month - 9, 2)
            + "-" + pad(dayOfYear - (153 * month + 2) / 5 + 1, 2)
    }

    private static func perSecond(_ unit: ParquetLogicalType.Unit) -> (Int64, digits: Int) {
        switch unit {
        case .millis: (1_000, 3)
        case .micros: (1_000_000, 6)
        case .nanos: (1_000_000_000, 9)
        }
    }

    /// "13:51:00", with the fraction of a second only when there is one.
    static func time(_ value: Int64, _ unit: ParquetLogicalType.Unit) -> String {
        let (scale, digits) = perSecond(unit)
        guard value >= 0 else { return "\(value)" }
        let seconds = value / scale, fraction = value % scale
        var text = pad(seconds / 3600, 2) + ":" + pad(seconds / 60 % 60, 2) + ":" + pad(seconds % 60, 2)
        if fraction != 0 {
            var tail = pad(fraction, digits)
            while tail.hasSuffix("000") { tail.removeLast(3) }
            text += "." + tail
        }
        return text
    }

    static func timestamp(_ value: Int64, _ unit: ParquetLogicalType.Unit) -> String {
        let perDay = perSecond(unit).0 * 86_400
        var day = value / perDay, rest = value % perDay
        if rest < 0 { rest += perDay; day -= 1 }
        return date(day) + " " + time(rest, unit)
    }
}
