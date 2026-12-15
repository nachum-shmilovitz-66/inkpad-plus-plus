#if canImport(AppKit)
import AppKit
#else
import Foundation
#endif

/// Margins, in upstream's order: line numbers, bookmarks/symbols, folding.
enum Margin {
    static let lineNumber = 0
    static let symbol = 1
    static let fold = 2
}

/// Applies upstream editor defaults, lexers and styler themes to a ScintillaView.
/// Mirrors the generic path of ScintillaEditView::defineDocType / setLexer; per-language special
/// cases beyond the cpp family (HTML-embedded scripts, etc.) arrive with milestone 4.
enum EditorStyler {
    /// upstream sizes are Windows points (96 dpi); macOS draws a point as one logical pixel.
    /// Scale so "Courier New 10" looks the size it does on Windows.
    /// Off in Preferences (MAC-12): the sizes are used as macOS points.
    /// On Linux GTK lays text out at 96 dpi like Windows, so the sizes are used as they are.
    static func macFontSize(_ windowsPoints: Int) -> Int {
        #if os(Linux)
        return windowsPoints
        #else
        return Preferences.current.scaleWindowsFontSizes ? Int((Double(windowsPoints) * 4 / 3).rounded()) : windowsPoints
        #endif
    }

    /// One-time setup that does not depend on the language.
    static func configureEditor(_ v: ScintillaView) {
        v.send(SCI_SETCODEPAGE, Int(SC_CP_UTF8))
        v.send(SCI_SETTABWIDTH, 4)
        v.send(SCI_SETUSETABS, 1)
        v.send(SCI_SETCARETLINEVISIBLE, 1)
        v.send(SCI_SETCARETLINEVISIBLEALWAYS, 1)
        v.send(SCI_SETINDENTATIONGUIDES, Int(SC_IV_LOOKBOTH))
        v.send(SCI_SETSCROLLWIDTH, 1)
        v.send(SCI_SETSCROLLWIDTHTRACKING, 1)
        v.send(SCI_SETENDATLASTLINE, 0)  // upstream lets you scroll past the last line

        // Multi-caret and column (rectangular) selection, as in upstream (Option-drag on macOS).
        v.send(SCI_SETMULTIPLESELECTION, 1)
        v.send(SCI_SETADDITIONALSELECTIONTYPING, 1)
        v.send(SCI_SETMULTIPASTE, Int(SC_MULTIPASTE_EACH))
        v.send(SCI_SETVIRTUALSPACEOPTIONS, Int(SCVS_RECTANGULARSELECTION))

        // Margins.
        v.send(SCI_SETMARGINTYPEN, Margin.lineNumber, Int(SC_MARGIN_NUMBER))
        v.send(SCI_SETMARGINTYPEN, Margin.symbol, Int(SC_MARGIN_COLOUR))
        v.send(SCI_SETMARGINWIDTHN, Margin.symbol, 16)
        v.send(SCI_SETMARGINSENSITIVEN, Margin.symbol, 1)
        v.send(SCI_SETMARGINMASKN, Margin.symbol, (1 << MarkIndicator.bookmark) | (1 << 19) | (1 << 18))
        defineBookmarkMarker(v)
        configureIndicators(v)
        v.send(SCI_SETMARGINTYPEN, Margin.fold, Int(SC_MARGIN_SYMBOL))
        v.send(SCI_SETMARGINMASKN, Margin.fold, Int(SC_MASK_FOLDERS))
        v.send(SCI_SETMARGINWIDTHN, Margin.fold, 14)
        v.send(SCI_SETMARGINSENSITIVEN, Margin.fold, 1)

        // Folding: upstream's default "box tree" markers.
        let markers: [(Int32, Int32)] = [
            (SC_MARKNUM_FOLDEROPEN, SC_MARK_BOXMINUS),
            (SC_MARKNUM_FOLDER, SC_MARK_BOXPLUS),
            (SC_MARKNUM_FOLDERSUB, SC_MARK_VLINE),
            (SC_MARKNUM_FOLDERTAIL, SC_MARK_LCORNER),
            (SC_MARKNUM_FOLDEREND, SC_MARK_BOXPLUSCONNECTED),
            (SC_MARKNUM_FOLDEROPENMID, SC_MARK_BOXMINUSCONNECTED),
            (SC_MARKNUM_FOLDERMIDTAIL, SC_MARK_TCORNER),
        ]
        for (num, symbol) in markers { v.send(SCI_MARKERDEFINE, Int(num), Int(symbol)) }
        v.send(SCI_MARKERENABLEHIGHLIGHT, 1)
        v.send(SCI_SETAUTOMATICFOLD, Int(SC_AUTOMATICFOLD_SHOW | SC_AUTOMATICFOLD_CLICK | SC_AUTOMATICFOLD_CHANGE))
        v.send(SCI_SETFOLDFLAGS, Int(SC_FOLDFLAG_LINEAFTER_CONTRACTED))
    }

    /// MAC-64: lexers compiled in but not offered — upstream's user-defined-language lexer needs
    /// the UDL feature, which is not ported, and keeps process-wide state keyed by pointers.
    static let disabledLexers: Set<String> = ["user"]

    /// The Lexilla lexer a language uses ("null" for none).
    static func lexerName(for language: LanguageInfo) -> String {
        let name = LexerRecipe.recipe(for: language.name).lexer ?? language.lexer
        return disabledLexers.contains(name) ? "null" : name
    }

    /// Selects the lexer for `language`, loads its keywords, and paints `theme`.
    static func apply(language: LanguageInfo, theme: StyleTheme, to v: ScintillaView) {
        let recipe = LexerRecipe.recipe(for: language.name)
        let lexerName = lexerName(for: language)

        // 1. Lexer (substyles belong to the previous lexer and go with it).
        v.send(SCI_FREESUBSTYLES)
        if lexerName == "null" {
            v.send(SCI_SETILEXER, 0, 0)
        } else if let lexer = CreateLexer(lexerName) {
            v.send(SCI_SETILEXER, 0, Int(bitPattern: lexer))
        } else {
            NSLog("Inkpad++: Lexilla has no lexer named \(lexerName)")
            v.send(SCI_SETILEXER, 0, 0)
        }

        // 2. Keywords, per defineDocType's set*Lexer: each set from a keyword class of this or another
        //    language, the stylers' user words first, then langs.model.xml's (ScintillaEditView::setKeywords).
        func words(_ source: LexerRecipe.Words) -> String {
            let name = source.language ?? language.name
            let user = (theme.lexerStyles[name] ?? [])
                .filter { $0.keywordClass.flatMap(keywordClassIndex) == source.keywordClass && !$0.userWords.isEmpty }
                .map(\.userWords)
            let model = LanguageCatalog.shared.languages[name]?.keywords[source.keywordClass]
            return (user + [model].compactMap { $0 }).joined(separator: " ")
        }
        for set in 0...8 { v.send(SCI_SETKEYWORDS, set, string: "") }
        let sets = recipe.keywordSets
            ?? Dictionary(uniqueKeysWithValues: (0...8).map { ($0, LexerRecipe.Words(language: nil, keywordClass: $0)) })
        for (set, source) in sets.sorted(by: { $0.key < $1.key }) {
            let list = words(source)
            if !list.isEmpty { v.send(SCI_SETKEYWORDS, set, string: list) }
        }

        // 3. Lexer properties, then substyles (identifiers listed by substyle1…8).
        for (key, value) in recipe.allProperties {
            _ = key.withCString { k in value.withCString { val in
                v.send(SCI_SETPROPERTY, Int(bitPattern: k), Int(bitPattern: val))
            } }
        }
        for sub in recipe.substyles {
            let first = v.send(SCI_ALLOCATESUBSTYLES, sub.base, sub.count)
            guard first >= 0 else { continue }
            for i in 0..<sub.count {
                v.send(SCI_SETIDENTIFIERS, first + i,
                       string: words(LexerRecipe.Words(language: sub.language, keywordClass: sub.firstClass + i)))
            }
        }

        // Per-language editor settings: tabs (Preferences › Indentation, else langs.model.xml
        // tabSettings, else the default), indent guides, the SQL backslash option, fold margin.
        let prefs = Preferences.current
        let tabs = prefs.tabs(for: language.name)
        v.send(SCI_SETTABWIDTH, max(tabs.size, 1))
        v.send(SCI_SETUSETABS, tabs.useSpaces ? 0 : 1)
        v.send(SCI_SETBACKSPACEUNINDENTS, tabs.backspaceUnindent ? 1 : 0)
        let lookForward = LexerRecipe.lookForwardIndentGuides.contains(language.name)
        v.send(SCI_SETINDENTATIONGUIDES, Int(lookForward ? SC_IV_LOOKFORWARD : SC_IV_LOOKBOTH))
        if language.name == "sql" || language.name == "mssql" {
            "sql.backslash.escapes".withCString { k in (prefs.sqlBackslashEscapes ? "1" : "0").withCString { val in
                _ = v.send(SCI_SETPROPERTY, Int(bitPattern: k), Int(bitPattern: val))
            } }
        }
        let foldMargin = !LexerRecipe.noFoldMargin.contains(language.name) && prefs.foldMarkStyle != .none
        v.send(SCI_SETMARGINWIDTHN, Margin.fold, foldMargin ? 14 : 0)

        // 4. Styles: default → clear all → globals → lexer styles, each through the Global override.
        let globalOverride = GlobalOverride.load()
        let overrideStyle = theme.global("Global override")
        func paint(_ id: Int, _ style: StyleEntry) {
            setStyle(id, globalOverride.apply(to: style, styleID: id, override: overrideStyle), on: v)
        }
        let defaultStyle = theme.global("Default Style")
        if let d = defaultStyle {
            paint(Int(STYLE_DEFAULT), d)
        } else {
            v.send(SCI_STYLESETFONT, Int(STYLE_DEFAULT), string: "Menlo")
            v.send(SCI_STYLESETSIZE, Int(STYLE_DEFAULT), 13)
        }
        v.send(SCI_STYLECLEARALL)

        for g in theme.globalStyles where g.styleID != 0 && g.styleID != Int(STYLE_DEFAULT) {
            // 33 line numbers, 34/35 braces, 37 indent guides …; 21–31 are indicator colours (milestone 3).
            if g.styleID >= 32 { paint(g.styleID, g) }
        }
        // HTML-family documents paint html, then the embedded javascript / php / asp styles.
        let painted = recipe.embeddedStyles.isEmpty ? [language.name] : recipe.embeddedStyles
        for name in painted {
            for s in theme.lexerStyles[name] ?? [] { paint(s.styleID, s) }
        }
        for style in recipe.eolFilled { v.send(SCI_STYLESETEOLFILLED, style, 1) }

        applyWidgetColours(theme, to: v)
        applyViewPreferences(Preferences.current, theme: theme, to: v)
        v.send(SCI_COLOURISE, 0, -1)
        updateLineNumberWidth(v)
    }

    private static func setStyle(_ id: Int, _ s: StyleEntry, on v: ScintillaView) {
        if let fg = s.foreground { v.send(SCI_STYLESETFORE, id, fg) }
        if let bg = s.background { v.send(SCI_STYLESETBACK, id, bg) }
        if let font = s.fontName { v.send(SCI_STYLESETFONT, id, string: font) }
        if let size = s.fontSize { v.send(SCI_STYLESETSIZE, id, macFontSize(size)) }
        if s.fontStyle != nil {
            v.send(SCI_STYLESETBOLD, id, s.isBold ? 1 : 0)
            v.send(SCI_STYLESETITALIC, id, s.isItalic ? 1 : 0)
            v.send(SCI_STYLESETUNDERLINE, id, s.isUnderline ? 1 : 0)
        }
    }

    /// Global "WidgetStyle" entries with styleID 0 are colours, not text styles.
    private static func applyWidgetColours(_ theme: StyleTheme, to v: ScintillaView) {
        let opaque = 0xFF00_0000
        if let c = theme.global("Current line background colour")?.background {
            v.send(SCI_SETELEMENTCOLOUR, Int(SC_ELEMENT_CARET_LINE_BACK), c | opaque)
        }
        if let c = theme.global("Selected text colour")?.background {
            v.send(SCI_SETELEMENTCOLOUR, Int(SC_ELEMENT_SELECTION_BACK), c | opaque)
            v.send(SCI_SETELEMENTCOLOUR, Int(SC_ELEMENT_SELECTION_INACTIVE_BACK), c | opaque)
        }
        if let c = theme.global("Multi-selected text color")?.background {
            v.send(SCI_SETELEMENTCOLOUR, Int(SC_ELEMENT_SELECTION_ADDITIONAL_BACK), c | opaque)
        }
        if let c = theme.global("Caret colour")?.foreground {
            v.send(SCI_SETELEMENTCOLOUR, Int(SC_ELEMENT_CARET), c | opaque)
        }
        if let c = theme.global("Multi-edit carets color")?.foreground {
            v.send(SCI_SETELEMENTCOLOUR, Int(SC_ELEMENT_CARET_ADDITIONAL), c | opaque)
        }
        if let c = theme.global("Edge colour")?.foreground { v.send(SCI_SETEDGECOLOUR, c) }
        if let c = theme.global("Bookmark margin")?.background { v.send(SCI_SETMARGINBACKN, Margin.symbol, c) }
        // ScintillaEditView::setSpecialIndicator: an indicator's colour is its styler's bgColor.
        for entry in MarkIndicator.themeEntries {
            if let c = theme.global(entry.name)?.background ?? scintillaColour(fromHex: entry.fallback) {
                v.send(SCI_INDICSETFORE, entry.indicator, c)
            }
        }
        if let fold = theme.global("Fold") {
            for num in Int(SC_MARKNUM_FOLDEREND)...Int(SC_MARKNUM_FOLDEROPEN) {
                // ScintillaEditView::defineMarker: fore = fgColor, back = bgColor.
                if let fg = fold.foreground { v.send(SCI_MARKERSETFORE, num, fg) }
                if let bg = fold.background { v.send(SCI_MARKERSETBACK, num, bg) }
                if let active = theme.global("Fold active")?.foreground { v.send(SCI_MARKERSETBACKSELECTED, num, active) }
            }
        }
        if let margin = theme.global("Fold margin") {
            if let bg = margin.background { v.send(SCI_SETFOLDMARGINCOLOUR, 1, bg) }
            if let fg = margin.foreground { v.send(SCI_SETFOLDMARGINHICOLOUR, 1, fg) }
        }
    }

    /// upstream's mark indicators: a translucent rounded box under the text.
    private static func configureIndicators(_ v: ScintillaView) {
        for entry in MarkIndicator.themeEntries {
            v.send(SCI_INDICSETSTYLE, entry.indicator, Int(INDIC_ROUNDBOX))
            v.send(SCI_INDICSETALPHA, entry.indicator, 100)
            v.send(SCI_INDICSETUNDER, entry.indicator, 1)
            if let c = scintillaColour(fromHex: entry.fallback) { v.send(SCI_INDICSETFORE, entry.indicator, c) }
        }
    }

    /// The bookmark: a blue ball like upstream's bookmark14 image, drawn at 2x for Retina.
    private static func defineBookmarkMarker(_ v: ScintillaView) {
        let pixels = bookmarkImage(points: 14, scale: 2)
        v.send(SCI_RGBAIMAGESETWIDTH, 28)
        v.send(SCI_RGBAIMAGESETHEIGHT, 28)
        v.send(SCI_RGBAIMAGESETSCALE, 200)
        pixels.withUnsafeBytes { v.send(SCI_MARKERDEFINERGBAIMAGE, MarkIndicator.bookmark, pointer: $0.baseAddress) }
    }

    #if canImport(CoreGraphics)
    /// RGBA (not premultiplied) pixels of the bookmark ball, as SCI_MARKERDEFINERGBAIMAGE expects.
    static func bookmarkImage(points: Int, scale: Int) -> [UInt8] {
        let size = points * scale
        var pixels = [UInt8](repeating: 0, count: size * size * 4)
        pixels.withUnsafeMutableBytes { raw in
            guard let context = CGContext(data: raw.baseAddress, width: size, height: size, bitsPerComponent: 8,
                                          bytesPerRow: size * 4, space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                          bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return }
            let s = CGFloat(scale)
            let ball = CGRect(x: 1.5 * s, y: 1.5 * s, width: (CGFloat(points) - 3) * s, height: (CGFloat(points) - 3) * s)
            context.addEllipse(in: ball)
            context.clip()
            let colours = [CGColor(srgbRed: 0.53, green: 0.60, blue: 0.89, alpha: 1), CGColor(srgbRed: 0.19, green: 0.33, blue: 0.80, alpha: 1)]
            if let gradient = CGGradient(colorsSpace: CGColorSpace(name: CGColorSpace.sRGB), colors: colours as CFArray, locations: [0, 1]) {
                context.drawRadialGradient(gradient, startCenter: CGPoint(x: ball.midX - ball.width * 0.18, y: ball.midY + ball.height * 0.18),
                                           startRadius: 0, endCenter: CGPoint(x: ball.midX, y: ball.midY), endRadius: ball.width / 2,
                                           options: [.drawsAfterEndLocation])
            }
            context.resetClip()
            context.setStrokeColor(CGColor(srgbRed: 0.12, green: 0.22, blue: 0.62, alpha: 1))
            context.setLineWidth(s * 0.75)
            context.strokeEllipse(in: ball)
        }
        unpremultiply(&pixels)
        return pixels
    }

    /// A bitmap context's memory is already top row first; only the premultiplication goes.
    private static func unpremultiply(_ pixels: inout [UInt8]) {
        for i in stride(from: 0, to: pixels.count, by: 4) {
            let a = Int(pixels[i + 3])
            for c in 0..<3 { pixels[i + c] = a == 0 ? 0 : UInt8(min(255, Int(pixels[i + c]) * 255 / a)) }
        }
    }

    #endif

    /// The Arrow fold marks (MAC-82): Scintilla's own arrows fill the margin, BBEdit's are small.
    enum FoldMarkShape { case open, closed, end }

    static let foldMarkPoints = 12

    private static func defineFoldMarkImage(_ v: ScintillaView, _ num: Int32, _ shape: FoldMarkShape, colour: Int) {
        let pixels = foldMarkImage(shape, points: foldMarkPoints, scale: 2, colour: colour)
        v.send(SCI_RGBAIMAGESETWIDTH, foldMarkPoints * 2)
        v.send(SCI_RGBAIMAGESETHEIGHT, foldMarkPoints * 2)
        v.send(SCI_RGBAIMAGESETSCALE, 200)
        pixels.withUnsafeBytes { v.send(SCI_MARKERDEFINERGBAIMAGE, Int(num), pointer: $0.baseAddress) }
    }

    #if canImport(CoreGraphics)
    /// RGBA pixels of a fold mark in a Scintilla colour (BGR): a flat triangle pointing down
    /// (open) or right (folded), or BBEdit's small corner that marks a block's last line.
    static func foldMarkImage(_ shape: FoldMarkShape, points: Int, scale: Int, colour: Int) -> [UInt8] {
        let size = points * scale
        var pixels = [UInt8](repeating: 0, count: size * size * 4)
        pixels.withUnsafeMutableBytes { raw in
            guard let context = CGContext(data: raw.baseAddress, width: size, height: size, bitsPerComponent: 8,
                                          bytesPerRow: size * 4, space: CGColorSpace(name: CGColorSpace.sRGB)!,
                                          bitmapInfo: CGImageAlphaInfo.premultipliedLast.rawValue) else { return }
            context.scaleBy(x: CGFloat(scale), y: CGFloat(scale))
            context.setFillColor(CGColor(srgbRed: CGFloat(colour & 0xFF) / 255, green: CGFloat((colour >> 8) & 0xFF) / 255,
                                         blue: CGFloat((colour >> 16) & 0xFF) / 255, alpha: 1))
            // Quartz's y axis points up; the mark sits in the middle of the line, 8 x 4.5 points.
            let m = CGFloat(points) / 2
            switch shape {
            case .open:
                context.addLines(between: [CGPoint(x: m - 4, y: m + 2.25), CGPoint(x: m + 4, y: m + 2.25), CGPoint(x: m, y: m - 2.25)])
            case .closed:
                context.addLines(between: [CGPoint(x: m - 2.25, y: m + 4), CGPoint(x: m - 2.25, y: m - 4), CGPoint(x: m + 2.25, y: m)])
            case .end:
                context.addRect(CGRect(x: m - 3, y: m - 2.25, width: 2, height: 4.5))
                context.addRect(CGRect(x: m - 3, y: m - 2.25, width: 6.25, height: 2))
            }
            context.fillPath()
        }
        unpremultiply(&pixels)
        return pixels
    }
    #endif
    // On Linux bookmarkImage and foldMarkImage are drawn in Swift: Linux/Sources/Inkpad/App/EditorStyler+Images.swift.

    /// The Preferences that are view settings in upstream (Editing, Margins/Border/Edge), applied
    /// to every editor when they change.
    static func applyViewPreferences(_ p: Preferences, theme: StyleTheme, to v: ScintillaView) {
        // MAC-80: extra space between lines, the odd pixel above.
        let spacing = max(0, min(p.lineSpacing, 12))
        v.send(SCI_SETEXTRAASCENT, (spacing + 1) / 2)
        v.send(SCI_SETEXTRADESCENT, spacing / 2)
        // MAC-83: with a trackpad macOS hides scroll bars until you scroll; legacy ones always show.
        #if canImport(AppKit)
        v.scrollView.scrollerStyle = p.alwaysShowScrollBars ? .legacy : NSScroller.preferredScrollerStyle
        #endif
        // Current line: none, highlighted background (the theme's colour), or a frame.
        v.send(SCI_SETCARETLINEVISIBLE, p.currentLineIndicator == .none ? 0 : 1)
        v.send(SCI_SETCARETLINEFRAME, p.currentLineIndicator == .frame ? max(p.currentLineFrameWidth, 1) : 0)
        // Caret: 0–3 px line, Block, Block After; blink period (0 = steady).
        switch p.caretWidth {
        case 4: v.send(SCI_SETCARETSTYLE, Int(CARETSTYLE_BLOCK))
        case 5: v.send(SCI_SETCARETSTYLE, Int(CARETSTYLE_BLOCK | CARETSTYLE_BLOCK_AFTER))
        default:
            v.send(SCI_SETCARETSTYLE, Int(CARETSTYLE_LINE))
            v.send(SCI_SETCARETWIDTH, min(max(p.caretWidth, 0), 3))
        }
        v.send(SCI_SETCARETPERIOD, p.caretBlinkRate)
        let wrapIndent: Int32 = p.lineWrap == .default ? SC_WRAPINDENT_FIXED : p.lineWrap == .aligned ? SC_WRAPINDENT_SAME : SC_WRAPINDENT_INDENT
        v.send(SCI_SETWRAPINDENTMODE, Int(wrapIndent))
        v.send(SCI_SETVIRTUALSPACEOPTIONS, Int(SCVS_RECTANGULARSELECTION) | (p.virtualSpace ? Int(SCVS_USERACCESSIBLE | SCVS_NOWRAPLINESTART) : 0))
        v.send(SCI_SETENDATLASTLINE, p.scrollBeyondLastLine ? 0 : 1)
        v.send(SCI_SETDRAGDROPENABLED, p.dragAndDrop ? 1 : 0)
        v.send(SCI_SETMULTIPLESELECTION, p.multiEditing ? 1 : 0)
        for eol in ["\r", "\n", "\r\n"] {
            _ = eol.withCString { v.send(SCI_SETREPRESENTATIONAPPEARANCE, Int(bitPattern: $0),
                                         Int(p.eolRounded ? SC_REPRESENTATION_BLOB : SC_REPRESENTATION_PLAIN)) }
        }

        // Fold markers: Simple, Arrow, Circle tree, Box tree (None hides the margin, in apply()).
        let markers: [(Int32, Int32)]
        switch p.foldMarkStyle {
        case .simple:
            markers = [(SC_MARKNUM_FOLDEROPEN, SC_MARK_MINUS), (SC_MARKNUM_FOLDER, SC_MARK_PLUS), (SC_MARKNUM_FOLDERSUB, SC_MARK_EMPTY),
                       (SC_MARKNUM_FOLDERTAIL, SC_MARK_EMPTY), (SC_MARKNUM_FOLDEREND, SC_MARK_EMPTY),
                       (SC_MARKNUM_FOLDEROPENMID, SC_MARK_EMPTY), (SC_MARKNUM_FOLDERMIDTAIL, SC_MARK_EMPTY)]
        case .arrow:
            // MAC-82: BBEdit's small triangles, and a corner on the line that closes each block.
            let colour = theme.global("Fold")?.foreground ?? 0x8E8E8E
            let images: [(Int32, FoldMarkShape)] = [
                (SC_MARKNUM_FOLDEROPEN, .open), (SC_MARKNUM_FOLDEROPENMID, .open),
                (SC_MARKNUM_FOLDER, .closed), (SC_MARKNUM_FOLDEREND, .closed),
                (SC_MARKNUM_FOLDERTAIL, .end), (SC_MARKNUM_FOLDERMIDTAIL, .end)]
            for (num, shape) in images { defineFoldMarkImage(v, num, shape, colour: colour) }
            markers = [(SC_MARKNUM_FOLDERSUB, SC_MARK_EMPTY)]
        case .circle:
            markers = [(SC_MARKNUM_FOLDEROPEN, SC_MARK_CIRCLEMINUS), (SC_MARKNUM_FOLDER, SC_MARK_CIRCLEPLUS),
                       (SC_MARKNUM_FOLDERSUB, SC_MARK_VLINE), (SC_MARKNUM_FOLDERTAIL, SC_MARK_LCORNERCURVE),
                       (SC_MARKNUM_FOLDEREND, SC_MARK_CIRCLEPLUSCONNECTED), (SC_MARKNUM_FOLDEROPENMID, SC_MARK_CIRCLEMINUSCONNECTED),
                       (SC_MARKNUM_FOLDERMIDTAIL, SC_MARK_TCORNERCURVE)]
        case .box, .none:
            markers = [(SC_MARKNUM_FOLDEROPEN, SC_MARK_BOXMINUS), (SC_MARKNUM_FOLDER, SC_MARK_BOXPLUS),
                       (SC_MARKNUM_FOLDERSUB, SC_MARK_VLINE), (SC_MARKNUM_FOLDERTAIL, SC_MARK_LCORNER),
                       (SC_MARKNUM_FOLDEREND, SC_MARK_BOXPLUSCONNECTED), (SC_MARKNUM_FOLDEROPENMID, SC_MARK_BOXMINUSCONNECTED),
                       (SC_MARKNUM_FOLDERMIDTAIL, SC_MARK_TCORNER)]
        }
        for (num, symbol) in markers { v.send(SCI_MARKERDEFINE, Int(num), Int(symbol)) }

        // Margins, edge, padding.
        v.send(SCI_SETMARGINWIDTHN, Margin.symbol, p.showBookmarkMargin ? 16 : 0)
        updateLineNumberWidth(v)
        v.send(SCI_MULTIEDGECLEARALL)
        let edgeColour = theme.global("Edge colour")?.foreground ?? 0xC0C0C0
        let columns = p.edgeColumns.filter { (1...8192).contains($0) }
        if columns.isEmpty {
            v.send(SCI_SETEDGEMODE, Int(EDGE_NONE))
        } else if columns.count == 1 && p.edgeBackgroundMode {
            v.send(SCI_SETEDGEMODE, Int(EDGE_BACKGROUND))
            v.send(SCI_SETEDGECOLUMN, columns[0])
            v.send(SCI_SETEDGECOLOUR, edgeColour)
        } else {
            v.send(SCI_SETEDGEMODE, Int(EDGE_MULTILINE))
            for column in columns { v.send(SCI_MULTIEDGEADDLINE, column, edgeColour) }
        }
        v.send(SCI_SETMARGINLEFT, 0, max(p.paddingLeft, 0))
        v.send(SCI_SETMARGINRIGHT, 0, max(p.paddingRight, 0))
    }

    /// Line-number margin: hidden, or wide enough for the line count (Constant, at least 4 digits)
    /// or for the last line on screen (Dynamic, at least 3), as upstream does.
    static func updateLineNumberWidth(_ v: ScintillaView) {
        let p = Preferences.current
        guard p.showLineNumbers else { v.send(SCI_SETMARGINWIDTHN, Margin.lineNumber, 0); return }
        let lastLine: Int
        if p.lineNumberDynamicWidth {
            let lastVisible = v.send(SCI_GETFIRSTVISIBLELINE) + v.send(SCI_LINESONSCREEN)
            lastLine = min(v.send(SCI_DOCLINEFROMVISIBLE, lastVisible) + 1, v.send(SCI_GETLINECOUNT))
        } else {
            lastLine = v.send(SCI_GETLINECOUNT)
        }
        let digits = max(p.lineNumberDynamicWidth ? 3 : 4, String(lastLine).count)
        let width = v.send(SCI_TEXTWIDTH, Int(STYLE_LINENUMBER), string: String(repeating: "8", count: digits))
        v.send(SCI_SETMARGINWIDTHN, Margin.lineNumber, width + 8)
    }

    /// upstream brace matching: highlight the pair around the caret, or mark an unmatched brace.
    static func updateBraceMatch(_ v: ScintillaView) {
        let caret = v.send(SCI_GETCURRENTPOS)
        func isBrace(_ pos: Int) -> Bool {
            guard pos >= 0, pos < v.send(SCI_GETLENGTH) else { return false }
            return "()[]{}".unicodeScalars.contains { Int($0.value) == v.send(SCI_GETCHARAT, pos) }
        }
        let pos = isBrace(caret - 1) ? caret - 1 : (isBrace(caret) ? caret : -1)
        if pos < 0 {
            v.send(SCI_BRACEHIGHLIGHT, -1, -1)
            return
        }
        let match = v.send(SCI_BRACEMATCH, pos, 0)
        if match < 0 { v.send(SCI_BRACEBADLIGHT, pos) } else { v.send(SCI_BRACEHIGHLIGHT, pos, match) }
    }
}
