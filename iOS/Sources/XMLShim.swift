import Foundation
import libxml2

// iOS has no XMLDocument (Foundation's tree XML is macOS-only; Linux has FoundationXML). The shared
// code reads upstream's data files (langs.model.xml, stylers.model.xml, themes, functionList) and
// writes the Style Configurator's changes back through a small part of that API, so this file
// provides exactly that part, on libxml2 (MAC-100):
//   XMLDocument(data:options:), rootElement(), xmlData(options:), nodes(forXPath:) for child paths
//   ("/NotepadPlus/Languages/Language", "pkg-ref/bundle-version/bundle"), XMLElement(name:),
//   attribute(forName:), addAttribute(_:), elements(forName:), name and stringValue.
// libxml2 parses (no network, no entity substitution; SafeXML refuses DTDs before this); the tree
// is plain Swift objects, so nodes need no manual memory management.

class XMLNode {
    enum Kind { case document, element, attribute, text, comment, cdata, processingInstruction }

    struct Options: OptionSet {
        let rawValue: UInt
        init(rawValue: UInt) { self.rawValue = rawValue }
        static let nodeLoadExternalEntitiesNever = Options(rawValue: 1 << 0)
        static let nodePreserveWhitespace = Options(rawValue: 1 << 1)
        static let nodeCompactEmptyElement = Options(rawValue: 1 << 2)
        static let nodePrettyPrint = Options(rawValue: 1 << 3)
    }

    enum XPathError: Error { case unsupported(String) }

    let kind: Kind
    var name: String?
    /// Text of a text, comment, CDATA, attribute or processing-instruction node.
    fileprivate var content: String
    fileprivate(set) weak var parent: XMLNode?
    fileprivate(set) var childNodes: [XMLNode] = []

    fileprivate init(kind: Kind, name: String? = nil, content: String = "") {
        self.kind = kind
        self.name = name
        self.content = content
    }

    var children: [XMLNode]? { kind == .element || kind == .document ? childNodes : nil }

    /// An element's text is all its descendant text; setting it replaces its children with that text.
    var stringValue: String? {
        get {
            switch kind {
            case .element, .document: childNodes.map { $0.kind == .comment || $0.kind == .processingInstruction ? "" : ($0.stringValue ?? "") }.joined()
            default: content
            }
        }
        set {
            switch kind {
            case .element, .document:
                childNodes.forEach { $0.parent = nil }
                childNodes = []
                if let newValue, !newValue.isEmpty { append(XMLNode(kind: .text, content: newValue)) }
            default: content = newValue ?? ""
            }
        }
    }

    fileprivate func append(_ child: XMLNode) {
        child.parent = self
        childNodes.append(child)
    }

    /// Every node under this one, depth first in document order.
    var descendants: [XMLNode] { childNodes.flatMap { [$0] + $0.descendants } }

    /// A detached attribute node, for `XMLElement.addAttribute`.
    class func attribute(withName name: String, stringValue: String) -> Any {
        XMLNode(kind: .attribute, name: name, content: stringValue)
    }

    /// Child paths: "/a/b/c" from the document, "a/b/c" from this node, and "//a/b" for every
    /// "a" in the document, in document order. Anything else throws.
    func nodes(forXPath xpath: String) throws -> [XMLNode] {
        let anywhere = xpath.hasPrefix("//")
        let path = anywhere ? String(xpath.dropFirst(2)) : xpath
        guard !path.isEmpty, !path.contains("//"), !path.contains("["), !path.contains("@"), !path.contains("::") else {
            throw XPathError.unsupported(xpath)
        }
        var current: [XMLNode]
        var steps = path.split(separator: "/").map(String.init)
        if anywhere {
            var root: XMLNode = self
            while let up = root.parent { root = up }
            let first = steps.removeFirst()
            current = root.descendants.filter { $0.kind == .element && (first == "*" || $0.name == first) }
        } else if xpath.hasPrefix("/") {
            var root: XMLNode = self
            while let up = root.parent { root = up }
            guard let first = steps.first else { return [root] }
            current = root.childNodes.filter { $0.kind == .element && $0.name == first }
            steps.removeFirst()
        } else {
            current = [self]
        }
        for step in steps where step != "." {
            current = current.flatMap { node in node.childNodes.filter { $0.kind == .element && (step == "*" || $0.name == step) } }
        }
        return current
    }
}

final class XMLElement: XMLNode {
    private(set) var attributes: [XMLNode]? = []

    init(name: String) {
        super.init(kind: .element, name: name)
    }

    func attribute(forName name: String) -> XMLNode? {
        attributes?.first { $0.name == name }
    }

    /// Adds an attribute, or replaces the one of the same name where it stands (keeping the order).
    func addAttribute(_ attribute: XMLNode) {
        attribute.parent = self
        if let index = attributes?.firstIndex(where: { $0.name == attribute.name }) {
            attributes?[index] = attribute
        } else {
            attributes?.append(attribute)
        }
    }

    func removeAttribute(forName name: String) {
        attributes?.removeAll { $0.name == name }
    }

    func elements(forName name: String) -> [XMLElement] {
        childNodes.compactMap { $0 as? XMLElement }.filter { $0.name == name }
    }

    func addChild(_ child: XMLNode) { append(child) }
}

final class XMLDocument: XMLNode {
    enum ParseError: LocalizedError {
        case malformed(String)
        var errorDescription: String? {
            switch self { case .malformed(let detail): "The XML file is not well formed\(detail.isEmpty ? "" : ": \(detail)")." }
        }
    }

    private(set) var version = "1.0"
    private(set) var characterEncoding: String? = "UTF-8"

    init(rootElement: XMLElement?) {
        super.init(kind: .document)
        if let rootElement { append(rootElement) }
    }

    init(data: Data, options: XMLNode.Options = []) throws {
        super.init(kind: .document)
        // No network, no entity substitution, no DTD loading; keep blank text only when asked.
        var parseOptions = Int32(XML_PARSE_NONET.rawValue) | Int32(XML_PARSE_NOERROR.rawValue) | Int32(XML_PARSE_NOWARNING.rawValue)
        if !options.contains(.nodePreserveWhitespace) { parseOptions |= Int32(XML_PARSE_NOBLANKS.rawValue) }
        let parsed: xmlDocPtr? = data.withUnsafeBytes { raw in
            guard let base = raw.baseAddress?.assumingMemoryBound(to: CChar.self) else { return nil }
            return xmlReadMemory(base, Int32(raw.count), nil, nil, parseOptions)
        }
        guard let doc = parsed else {
            let detail = xmlGetLastError().flatMap { $0.pointee.message.map { String(cString: $0).trimmingCharacters(in: .whitespacesAndNewlines) } } ?? ""
            throw ParseError.malformed(detail)
        }
        defer { xmlFreeDoc(doc) }
        if let v = doc.pointee.version { version = String(cString: v) }
        characterEncoding = doc.pointee.encoding.map { String(cString: $0) } ?? "UTF-8"
        var child = doc.pointee.children
        while let node = child {
            if let converted = Self.convert(node, doc: doc, keepBlank: options.contains(.nodePreserveWhitespace)) {
                append(converted)
            }
            child = node.pointee.next
        }
    }

    func rootElement() -> XMLElement? {
        childNodes.first { $0 is XMLElement } as? XMLElement
    }

    private static func string(_ chars: UnsafePointer<xmlChar>?) -> String {
        chars.map { String(cString: $0) } ?? ""
    }

    private static func convert(_ node: xmlNodePtr, doc: xmlDocPtr, keepBlank: Bool) -> XMLNode? {
        switch node.pointee.type {
        case XML_ELEMENT_NODE:
            let element = XMLElement(name: string(node.pointee.name))
            var attr = node.pointee.properties
            while let a = attr {
                let value: String
                if let raw = xmlNodeListGetString(doc, a.pointee.children, 1) {
                    value = String(cString: raw)
                    xmlFree(raw)
                } else {
                    value = ""
                }
                element.addAttribute(XMLNode(kind: .attribute, name: string(a.pointee.name), content: value))
                attr = a.pointee.next
            }
            var child = node.pointee.children
            while let c = child {
                if let converted = convert(c, doc: doc, keepBlank: keepBlank) { element.append(converted) }
                child = c.pointee.next
            }
            return element
        case XML_TEXT_NODE:
            let text = string(node.pointee.content)
            if !keepBlank, text.allSatisfy(\.isWhitespace) { return nil }
            return XMLNode(kind: .text, content: text)
        case XML_CDATA_SECTION_NODE:
            return XMLNode(kind: .cdata, content: string(node.pointee.content))
        case XML_COMMENT_NODE:
            return XMLNode(kind: .comment, content: string(node.pointee.content))
        case XML_PI_NODE:
            return XMLNode(kind: .processingInstruction, name: string(node.pointee.name), content: string(node.pointee.content))
        default:
            return nil
        }
    }

    // MARK: - Writing

    func xmlData(options: XMLNode.Options = []) -> Data {
        var out = "<?xml version=\"\(version)\" encoding=\"UTF-8\"?>\n"
        for child in childNodes {
            Self.write(child, to: &out, compact: options.contains(.nodeCompactEmptyElement))
            if child.kind != .text { out += "\n" }
        }
        return Data(out.utf8)
    }

    var xmlString: String { String(decoding: xmlData(), as: UTF8.self) }

    private static func write(_ node: XMLNode, to out: inout String, compact: Bool) {
        switch node.kind {
        case .element:
            guard let element = node as? XMLElement else { return }
            out += "<\(element.name ?? "")"
            for attribute in element.attributes ?? [] {
                out += " \(attribute.name ?? "")=\"\(escape(attribute.content, attribute: true))\""
            }
            if element.childNodes.isEmpty {
                out += compact ? " />" : "></\(element.name ?? "")>"
            } else {
                out += ">"
                for child in element.childNodes { write(child, to: &out, compact: compact) }
                out += "</\(element.name ?? "")>"
            }
        case .text: out += escape(node.content, attribute: false)
        case .cdata: out += "<![CDATA[\(node.content)]]>"
        case .comment: out += "<!--\(node.content)-->"
        case .processingInstruction: out += "<?\(node.name ?? "") \(node.content)?>"
        case .attribute, .document: break
        }
    }

    private static func escape(_ text: String, attribute: Bool) -> String {
        var result = ""
        result.reserveCapacity(text.utf8.count)
        for ch in text {
            switch ch {
            case "&": result += "&amp;"
            case "<": result += "&lt;"
            case ">": result += "&gt;"
            case "\"" where attribute: result += "&quot;"
            case "\r\n" where attribute: result += "&#13;&#10;"
            case "\n" where attribute: result += "&#10;"
            case "\r" where attribute: result += "&#13;"
            case "\t" where attribute: result += "&#9;"
            default: result.append(ch)
            }
        }
        return result
    }
}
