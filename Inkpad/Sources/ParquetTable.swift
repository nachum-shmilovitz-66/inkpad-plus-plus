import Foundation

/// #23: a Parquet file as the text the editor shows: what the file is, its columns, its first rows.
enum ParquetTable {
    /// Nil when the file isn't Parquet; throws when it is, but can't be shown.
    static func text(of url: URL, limits: ParquetLimits = ParquetLimits()) throws -> Data? {
        guard let source = ParquetSource(url: url), ParquetMetadata.isParquet(source) else { return nil }
        do {
            return Data(try text(of: source, name: url.lastPathComponent, limits: limits).utf8)
        } catch {
            // A text that happens to begin and end with Parquet's mark is still a text.
            if source.size <= 1 << 20, let bytes = try? source.read(0, source.size), ParquetFormat.isText(bytes[...]) { return nil }
            throw error
        }
    }

    static func text(of source: ParquetSource, name: String, limits: ParquetLimits = ParquetLimits()) throws -> String {
        let file = try ParquetMetadata(source, firstRows: limits.rows)
        // Whole fields, as many as the limit allows; at least one.
        let fields = file.fields.enumerated().prefix { $0.offset == 0 || $0.element.leaves.upperBound <= limits.columns }.map(\.element)
        let leafCount = fields.last?.leaves.upperBound ?? 0
        let available = min(file.rows, file.rowGroups.reduce(0) { $0 + $1.rows })
        let wanted = min(available, limits.rows, max(limits.cells / max(leafCount, 1), 100))

        let columns = read(file, source, leaves: file.leaves.prefix(leafCount), rows: wanted, limits: limits)
        // A column with very many values per row may have fewer rows: then all of them show as many.
        var rows = columns.reduce(wanted) { shown, column in min(shown, (try? column.get())?.rows ?? shown) }

        var cells: [[String]] = [], problems: [String?] = []
        for field in fields {
            let builder = ParquetCells(field: field, limit: limits.cell)
            do {
                cells.append(try builder.cells(field.leaves.map { try columns[$0].get() }, rows: rows))
                problems.append(nil)
            } catch {
                cells.append([])
                problems.append((error as? ParquetError ?? .damaged("its values")).reason)
            }
        }

        let titles = fields.map { ParquetFormat.clean($0.name, limit: limits.cell) }
        let widths = zip(titles, cells).map { title, cells in cells.reduce(max(width(title), 1)) { max($0, width($1)) } }
        // Padding can make a small file's text very long.
        let line = widths.reduce(1) { $0 + $1 + 2 }
        rows = min(rows, max(limits.text / line, 1))

        var lines = summary(file, name: name, shownRows: rows, shownFields: fields.count, limit: limits.cell)
        lines += columnList(fields, titles: titles, problems: problems, limit: limits.cell)
        if !fields.isEmpty {
            let right = fields.map(ParquetFormat.isNumber)
            lines += ["", row(titles, widths, right), widths.map { String(repeating: "-", count: $0) }.joined(separator: "  ")]
            for i in 0..<rows { lines.append(row(cells.map { i < $0.count ? $0[i] : "?" }, widths, right)) }
        }
        return lines.joined(separator: "\n") + "\n"
    }

    /// Reads the columns on a few processor cores. A column that can't be read fails alone.
    private static func read(_ file: ParquetMetadata, _ source: ParquetSource, leaves: ArraySlice<ParquetNode>, rows: Int,
                             limits: ParquetLimits) -> [Result<ParquetColumn, Error>] {
        let deadline = Date().addingTimeInterval(limits.seconds)
        let leaves = Array(leaves), lock = NSLock()
        var results = [Result<ParquetColumn, Error>](repeating: .success(ParquetColumn()), count: leaves.count), next = 0
        DispatchQueue.concurrentPerform(iterations: min(4, leaves.count)) { _ in
            while true {
                lock.lock()
                let i = next
                next += 1
                lock.unlock()
                guard i < leaves.count else { return }
                let result = Result {
                    let column = try ParquetColumnReader(source: source, metadata: file, leaf: leaves[i], limits: limits, deadline: deadline).read(rows: rows)
                    guard column.rows > 0 || rows == 0 else { throw ParquetError.tooLarge("its first row is") }
                    return column
                }
                lock.lock()
                results[i] = result
                lock.unlock()
            }
        }
        return results
    }

    // MARK: - Text

    private static func summary(_ file: ParquetMetadata, name: String, shownRows: Int, shownFields: Int, limit: Int) -> [String] {
        let codecs = ["none", "Snappy", "gzip", "LZO", "Brotli", "LZ4", "Zstandard", "LZ4"]
        let used = Set(file.rowGroups.flatMap { $0.chunks.map(\.codec) }).sorted().map { codecs.indices.contains($0) ? codecs[$0] : "unknown" }
        var lines = ["\(ParquetFormat.clean(name, limit: limit)): a Parquet file, shown as text. It can't be edited here.", ""]
        lines.append("Rows:         \(grouped(file.rows))" + (shownRows < file.rows ? ", the first \(grouped(shownRows)) are shown" : ""))
        lines.append("Columns:      \(grouped(file.fields.count))" + (shownFields < file.fields.count ? ", the first \(grouped(shownFields)) are shown" : ""))
        lines.append("Row groups:   \(grouped(file.rowGroupCount))")
        if !used.isEmpty { lines.append("Compression:  \(used.joined(separator: ", "))") }
        if !file.createdBy.isEmpty { lines.append("Written by:   \(ParquetFormat.clean(file.createdBy, limit: limit))") }
        return lines
    }

    private static func columnList(_ fields: [ParquetNode], titles: [String], problems: [String?], limit: Int) -> [String] {
        guard !fields.isEmpty else { return [] }
        let width = min(titles.reduce(6) { max($0, self.width($1)) }, 40)
        return ["", pad("Column", width) + "  Type", String(repeating: "-", count: width) + "  ----"]
            + zip(zip(fields, titles), problems).map { field, problem in
                pad(field.1, width) + "  " + ParquetFormat.clean(typeName(field.0), limit: limit) + (problem.map { "  (can't be shown: \($0))" } ?? "")
            }
    }

    static func typeName(_ node: ParquetNode) -> String {
        node.repetition == .repeated ? "list<\(contentName(node))>" : contentName(node)
    }

    private static func contentName(_ node: ParquetNode) -> String {
        if let element = node.listElement { return "list<\(element.isWrapped ? typeName(element.node) : contentName(element.node))>" }
        if let entry = node.mapEntry { return "map<\(entry.children.map(typeName).joined(separator: ", "))>" }
        if node.logical == .variant { return "variant" }
        guard let physical = node.physical else {
            return "struct<\(node.children.map { "\($0.name): \(typeName($0))" }.joined(separator: ", "))>"
        }
        switch node.logical {
        case .text: return "text"
        case .json: return "json"
        case .bson: return "bson"
        case .date: return "date"
        case .uuid: return "uuid"
        case .float16: return "float16"
        case .interval: return "interval"
        case .empty: return "always null"
        case .decimal(let precision, let scale): return "decimal(\(precision), \(scale))"
        case .time: return "time"
        case .timestamp(_, let utc): return utc ? "timestamp (UTC)" : "timestamp"
        case .integer(let bits, let signed): return "\(signed ? "" : "u")int\(bits)"
        case .geometry: return "geometry"
        case .geography: return "geography"
        case .list, .map, .variant, nil: break
        }
        switch physical {
        case .boolean: return "boolean"
        case .int32: return "int32"
        case .int64: return "int64"
        case .int96: return "timestamp"
        case .float: return "float"
        case .double: return "double"
        case .byteArray: return "binary"
        case .fixedByteArray: return "binary(\(node.typeLength))"
        }
    }

    private static func row(_ cells: [String], _ widths: [Int], _ right: [Bool]) -> String {
        var line = ""
        for (i, cell) in cells.enumerated() {
            let space = String(repeating: " ", count: max(widths[i] - width(cell), 0))
            line += right[i] ? space + cell : cell + (i == cells.count - 1 ? "" : space)
            if i < cells.count - 1 { line += "  " }
        }
        return line
    }

    private static func pad(_ text: String, _ width: Int) -> String { text + String(repeating: " ", count: max(width - self.width(text), 0)) }

    static func grouped(_ number: Int) -> String {
        let digits = Array("\(number)")
        return String(digits.enumerated().flatMap { i, digit in i > 0 && (digits.count - i) % 3 == 0 ? [",", digit] : [digit] })
    }

    /// The columns a text takes in a font of fixed width: East Asian characters and emoji take two,
    /// combining marks none.
    static func width(_ text: String) -> Int {
        var count = 0
        for scalar in text.unicodeScalars {
            switch scalar.value {
            case 0..<0x300: count += 1
            case 0x1100...0x115F, 0x2E80...0x303E, 0x3041...0xA4CF, 0xAC00...0xD7A3, 0xF900...0xFAFF, 0xFE30...0xFE6F, 0xFF00...0xFF60,
                 0xFFE0...0xFFE6, 0x1F300...0x1F64F, 0x1F900...0x1F9FF, 0x20000...0x3FFFD: count += 2
            default:
                switch scalar.properties.generalCategory {
                case .nonspacingMark, .enclosingMark, .format: break
                default: count += 1
                }
            }
        }
        return count
    }
}

extension ParquetNode {
    /// What a list holds. Lists are written in several ways: normally list > (repeated) list > element,
    /// where the middle group only wraps the element; older files repeat the element itself.
    var listElement: (node: ParquetNode, isWrapped: Bool)? {
        guard logical == .list, children.count == 1, let middle = children.first, middle.repetition == .repeated else { return nil }
        if middle.children.count == 1, middle.name != "array", middle.name != name + "_tuple" { return (middle.children[0], true) }
        return (middle, false)
    }

    /// The repeated key and value of a map.
    var mapEntry: ParquetNode? {
        guard logical == .map, children.count == 1, let entry = children.first, entry.repetition == .repeated,
              1...2 ~= entry.children.count else { return nil }
        return entry
    }
}

/// Puts the values of one field's columns together again, row by row.
struct ParquetCells {
    let field: ParquetNode, limit: Int
    private static let wrong = ParquetError.damaged("the levels of the column")

    func cells(_ columns: [ParquetColumn], rows: Int) throws -> [String] {
        if field.physical != nil, field.repetition != .repeated {
            guard let column = columns.first else { throw Self.wrong }
            if column.definitions.isEmpty {
                guard column.values.count >= rows else { throw Self.wrong }
                return Array(column.values.prefix(rows))
            }
            var next = 0
            return try column.definitions.prefix(rows).map {
                guard Int($0) == field.definition else { return "null" }
                guard next < column.values.count else { throw Self.wrong }
                defer { next += 1 }
                return column.values[next]
            }
        }
        var assembly = try Assembly(field: field, columns: columns, limit: limit)
        return try (0..<rows).map { try assembly.row($0) }
    }

    /// A field with columns inside it. For each column, a row is a run of entries; the levels say where
    /// lists begin and what is null (Google's Dremel paper).
    private struct Assembly {
        let field: ParquetNode, columns: [ParquetColumn], limit: Int
        /// Per column: where each row starts, and which value an entry has.
        let starts: [[Int]], valueIndex: [[Int32]]
        var text = "", length = 0

        init(field: ParquetNode, columns: [ParquetColumn], limit: Int) throws {
            self.field = field
            self.columns = columns
            self.limit = limit
            var starts: [[Int]] = [], indexes: [[Int32]] = []
            func leaves(_ node: ParquetNode) -> [ParquetNode] { node.physical != nil ? [node] : node.children.flatMap(leaves) }
            for (leaf, column) in zip(leaves(field), columns) {
                let count = column.definitions.isEmpty ? column.values.count : column.definitions.count
                guard column.repetitions.isEmpty || column.repetitions.count == count else { throw ParquetCells.wrong }
                starts.append((column.repetitions.isEmpty ? Array(0..<count) : column.repetitions.indices.filter { column.repetitions[$0] == 0 }) + [count])
                var next: Int32 = 0
                indexes.append(try (0..<count).map { entry in
                    guard column.definitions.isEmpty || Int(column.definitions[entry]) == leaf.definition else { return -1 }
                    guard Int(next) < column.values.count else { throw ParquetCells.wrong }
                    defer { next += 1 }
                    return next
                })
            }
            self.starts = starts
            self.valueIndex = indexes
        }

        mutating func row(_ row: Int) throws -> String {
            text = ""
            length = 0
            let entries = try starts.map { starts -> Range<Int> in
                guard row + 1 < starts.count else { throw ParquetCells.wrong }
                return starts[row]..<starts[row + 1]
            }
            try node(field, entries[...])
            return isFull ? String(text.unicodeScalars.prefix(limit)) + "…" : text
        }

        /// The cell can't show more: the rest of the row is left out.
        private var isFull: Bool { length > limit }

        private mutating func add(_ part: String) {
            text += part
            length += part.unicodeScalars.count
        }

        private func level(_ node: ParquetNode, _ entries: ArraySlice<Range<Int>>) throws -> Int {
            guard let range = entries.first, let column = columns.indices.contains(entries.startIndex) ? columns[entries.startIndex] : nil,
                  !range.isEmpty else { throw ParquetCells.wrong }
            return column.definitions.isEmpty ? node.definition : Int(column.definitions[range.lowerBound])
        }

        /// `entries`: the runs of the columns inside `node`; their indexes are those of `columns`.
        private mutating func node(_ node: ParquetNode, _ entries: ArraySlice<Range<Int>>) throws {
            guard !isFull else { return }
            switch node.repetition {
            case .required: try content(node, entries)
            case .optional: try level(node, entries) < node.definition ? add("null") : content(node, entries)
            case .repeated: try elements(of: node, entries, open: "[", close: "]") { try $0.content(node, $1) }
            }
        }

        private mutating func content(_ node: ParquetNode, _ entries: ArraySlice<Range<Int>>) throws {
            guard !isFull else { return }
            if node.physical != nil {
                guard let range = entries.first, !range.isEmpty else { throw ParquetCells.wrong }
                let value = valueIndex[entries.startIndex][range.lowerBound]
                return add(value < 0 ? "null" : columns[entries.startIndex].values[Int(value)])
            }
            if node.logical == .variant, let metadata = node.children.first(where: { $0.name == "metadata" && $0.isRaw }) {
                let names = try raw(metadata, part(metadata, of: node, entries)).flatMap { ParquetValues.Names($0[...]) }
                if try !variant(node, entries, names) { add("null") }
            } else if let element = node.listElement {
                try elements(of: node.children[0], entries, open: "[", close: "]") {
                    try element.isWrapped ? $0.node(element.node, $1) : $0.content(element.node, $1)
                }
            } else if let entry = node.mapEntry {
                try elements(of: entry, entries, open: "{", close: "}") { assembly, entries in
                    for (i, child) in entry.children.enumerated() {
                        if i > 0 { assembly.add(": ") }
                        try assembly.node(child, assembly.part(child, of: entry, entries))
                    }
                }
            } else {
                add("{")
                for (i, child) in node.children.enumerated() where !isFull {
                    add((i > 0 ? ", " : "") + ParquetFormat.clean(child.name, limit: limit) + ": ")
                    try self.node(child, part(child, of: node, entries))
                }
                add("}")
            }
        }

        /// The bytes of a column of a variant; nil when it has none here.
        private func raw(_ node: ParquetNode, _ entries: ArraySlice<Range<Int>>) throws -> [UInt8]? {
            guard let range = entries.first, !range.isEmpty else { throw ParquetCells.wrong }
            let value = valueIndex[entries.startIndex][range.lowerBound]
            return value < 0 ? nil : ParquetFormat.bytes(ofDigits: columns[entries.startIndex].values[Int(value)])
        }

        /// A variant, or a part of one. Its value is in `value`, or "shredded": in a column of its own type
        /// (`typed_value`), where an object has a column for each of some fields, and keeps the others in `value`.
        /// False when there is none.
        private mutating func variant(_ node: ParquetNode, _ entries: ArraySlice<Range<Int>>, _ names: ParquetValues.Names?) throws -> Bool {
            let rest = try node.children.first { $0.name == "value" && $0.isRaw }.flatMap { try raw($0, part($0, of: node, entries)) }
            guard let typed = node.children.first(where: { $0.name == "typed_value" }),
                  case let inside = part(typed, of: node, entries), try level(typed, inside) >= typed.definition else {
                guard let rest else { return false }
                guard !rest.isEmpty else { add("…"); return true }  // longer than ParquetFormat.maximumRaw
                let text = names.flatMap { ParquetValues.variant(rest[...], $0, limit: limit) }
                add(text ?? ParquetFormat.hex(rest[...], limit: limit))
                return true
            }
            if let element = typed.listElement, element.isWrapped {
                try elements(of: typed.children[0], inside, open: "[", close: "]") {
                    if try !$0.variant(element.node, $1, names) { $0.add("null") }
                }
            } else if typed.physical == nil {
                add("{")
                var isFirst = true
                for child in typed.children where !isFull {
                    let (before, count) = (text, length)
                    add((isFirst ? "" : ", ") + "\"" + ParquetFormat.clean(child.name, limit: limit).replacingOccurrences(of: "\"", with: "\\\"", options: .literal) + "\": ")
                    if try variant(child, part(child, of: typed, inside), names) { isFirst = false } else { (text, length) = (before, count) }
                }
                if let rest, let names, let others = ParquetValues.variantFields(rest[...], names, limit: limit), !others.isEmpty {
                    add((isFirst ? "" : ", ") + others)
                }
                add("}")
            } else {
                try content(typed, inside)
            }
            return true
        }

        private func part(_ child: ParquetNode, of parent: ParquetNode, _ entries: ArraySlice<Range<Int>>) -> ArraySlice<Range<Int>> {
            let start = entries.startIndex + child.firstLeaf - parent.firstLeaf
            return entries[start..<start + child.leafCount]
        }

        private mutating func elements(of node: ParquetNode, _ entries: ArraySlice<Range<Int>>, open: String, close: String,
                                       _ body: (inout Assembly, ArraySlice<Range<Int>>) throws -> Void) throws {
            add(open)
            if try level(node, entries) >= node.definition {
                var rest = entries, isFirst = true
                while !isFull {
                    // An element ends where an entry repeats at this list's level (or a level further out).
                    var element = rest
                    for i in rest.indices {
                        guard !rest[i].isEmpty else { throw ParquetCells.wrong }
                        let repetitions = columns[i].repetitions
                        let end = rest[i].dropFirst().first { Int(repetitions[$0]) <= node.repeating } ?? rest[i].upperBound
                        element[i] = rest[i].lowerBound..<end
                        rest[i] = end..<rest[i].upperBound
                    }
                    if !isFirst { add(", ") }
                    isFirst = false
                    try body(&self, element)
                    let ended = rest.allSatisfy(\.isEmpty)
                    guard ended || !rest.contains(where: \.isEmpty) else { throw ParquetCells.wrong }
                    if ended { break }
                }
            }
            add(close)
        }
    }
}
