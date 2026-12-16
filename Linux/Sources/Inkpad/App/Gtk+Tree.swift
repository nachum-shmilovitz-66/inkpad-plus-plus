/// A one-column tree (GtkTreeView over a GtkTreeStore) for the Linux panels (MAC-96): rows carry a
/// title and an integer id; the owner maps ids to its own items.
final class TreeList {
    let view: Widget
    let scroller: Widget
    private let store: UnsafeMutablePointer<GtkTreeStore>
    /// Each row's path ("0:2:1") by id, for selecting and expanding.
    private(set) var paths: [Int: String] = [:]
    var onActivate: ((Int) -> Void)?
    var onExpand: ((Int) -> Void)?
    var onSelect: ((Int) -> Void)?
    private var isFilling = false

    static let stringType = GType(16 << 2)  // G_TYPE_STRING
    static let intType = GType(6 << 2)  // G_TYPE_INT

    init() {
        var types = [Self.stringType, Self.intType]
        store = gtk_tree_store_newv(2, &types)
        view = gtk_tree_view_new_with_model(OpaquePointer(store))!
        g_object_unref(raw(store))
        gtk_tree_view_set_headers_visible(gcast(raw(view)), 0)
        let renderer = gtk_cell_renderer_text_new()!
        var ellipsize = GValue()
        g_value_init(&ellipsize, Self.intType)  // GObject turns an int into the enum
        g_value_set_int(&ellipsize, Int32(PANGO_ELLIPSIZE_MIDDLE.rawValue))
        g_object_set_property(gcast(raw(renderer)), "ellipsize", &ellipsize)
        g_value_unset(&ellipsize)
        let column = gtk_tree_view_column_new()!
        gtk_tree_view_column_pack_start(column, renderer, 1)
        gtk_tree_view_column_add_attribute(column, renderer, "text", 0)
        gtk_tree_view_append_column(gcast(raw(view)), column)
        scroller = gtk_scrolled_window_new(nil, nil)!
        gtk_scrolled_window_set_policy(gcast(raw(scroller)), GTK_POLICY_AUTOMATIC, GTK_POLICY_AUTOMATIC)
        gtk_container_add(gcast(raw(scroller)), view)
        onSignal(raw(view), "row-activated") { [weak self] in
            guard let self, let id = self.selectedID else { return }
            self.onActivate?(id)
        }
        onSignal(raw(gtk_tree_view_get_selection(gcast(raw(view)))!), "changed") { [weak self] in
            guard let self, !self.isFilling, let id = self.selectedID else { return }
            self.onSelect?(id)
        }
        onRowExpanded(raw(view)) { [weak self] iter in
            guard let self, let id = self.id(at: iter) else { return }
            self.onExpand?(id)
        }
    }

    func clear() {
        isFilling = true
        gtk_tree_store_clear(store)
        paths = [:]
        isFilling = false
    }

    /// Adds a row under `parent` (an id), or at the top.
    func append(_ title: String, id: Int, parent: Int? = nil) {
        isFilling = true
        defer { isFilling = false }
        var iter = GtkTreeIter()
        var parentIter = GtkTreeIter()
        let hasParent = parent.flatMap { iterFor($0, into: &parentIter) } ?? false
        var values = [GValue(), GValue()]
        g_value_init(&values[0], Self.stringType)
        g_value_set_string(&values[0], title)
        g_value_init(&values[1], Self.intType)
        g_value_set_int(&values[1], Int32(id))
        var columns: [Int32] = [0, 1]
        if hasParent {
            gtk_tree_store_insert_with_valuesv(store, &iter, &parentIter, -1, &columns, &values, 2)
        } else {
            gtk_tree_store_insert_with_valuesv(store, &iter, nil, -1, &columns, &values, 2)
        }
        g_value_unset(&values[0])
        g_value_unset(&values[1])
        if let path = gtk_tree_model_get_path(model, &iter) {
            paths[id] = takeString(gtk_tree_path_to_string(path))
            gtk_tree_path_free(path)
        }
    }

    /// Removes the children of `id` (a folder about to be listed again).
    func removeChildren(of id: Int) {
        var parent = GtkTreeIter(), child = GtkTreeIter()
        guard iterFor(id, into: &parent) else { return }
        isFilling = true
        while gtk_tree_model_iter_children(model, &child, &parent) != 0 {
            if let childID = self.id(at: &child) { forget(childID) }
            gtk_tree_store_remove(store, &child)
        }
        isFilling = false
    }

    private func forget(_ id: Int) {
        guard let prefix = paths[id] else { return }
        paths = paths.filter { $0.value != prefix && !$0.value.hasPrefix(prefix + ":") }
    }

    var model: OpaquePointer { OpaquePointer(store) }

    private func iterFor(_ id: Int, into iter: inout GtkTreeIter) -> Bool {
        guard let path = paths[id] else { return false }
        return gtk_tree_model_get_iter_from_string(model, &iter, path) != 0
    }

    private func id(at iter: UnsafeMutablePointer<GtkTreeIter>) -> Int? {
        var value = GValue()
        gtk_tree_model_get_value(model, iter, 1, &value)
        defer { g_value_unset(&value) }
        return Int(g_value_get_int(&value))
    }

    var selectedID: Int? {
        var iter = GtkTreeIter()
        var modelPointer: OpaquePointer?
        guard gtk_tree_selection_get_selected(gtk_tree_view_get_selection(gcast(raw(view))), &modelPointer, &iter) != 0 else { return nil }
        return id(at: &iter)
    }

    var rowCount: Int { paths.count }

    func select(_ id: Int) {
        guard let string = paths[id], let path = gtk_tree_path_new_from_string(string) else { return }
        isFilling = true
        gtk_tree_view_expand_to_path(gcast(raw(view)), path)
        gtk_tree_selection_select_path(gtk_tree_view_get_selection(gcast(raw(view))), path)
        gtk_tree_view_scroll_to_cell(gcast(raw(view)), path, nil, 0, 0, 0)
        isFilling = false
        gtk_tree_path_free(path)
    }

    func expand(_ id: Int, all: Bool = false) {
        guard let string = paths[id], let path = gtk_tree_path_new_from_string(string) else { return }
        gtk_tree_view_expand_row(gcast(raw(view)), path, all ? 1 : 0)
        gtk_tree_path_free(path)
    }

    func collapse(_ id: Int) {
        guard let string = paths[id], let path = gtk_tree_path_new_from_string(string) else { return }
        gtk_tree_view_collapse_row(gcast(raw(view)), path)
        gtk_tree_path_free(path)
    }

    func isExpanded(_ id: Int) -> Bool {
        guard let string = paths[id], let path = gtk_tree_path_new_from_string(string) else { return false }
        defer { gtk_tree_path_free(path) }
        return gtk_tree_view_row_expanded(gcast(raw(view)), path) != 0
    }

    func expandAll() { gtk_tree_view_expand_all(gcast(raw(view))) }
    func collapseAll() { gtk_tree_view_collapse_all(gcast(raw(view))) }

    /// The titles in display order with their depth, for the tests ("  name").
    var outline: [String] {
        var lines: [String] = []
        func walk(_ parent: UnsafeMutablePointer<GtkTreeIter>?, depth: Int) {
            var iter = GtkTreeIter()
            guard gtk_tree_model_iter_children(model, &iter, parent) != 0 else { return }
            repeat {
                var value = GValue()
                gtk_tree_model_get_value(model, &iter, 0, &value)
                lines.append(String(repeating: "  ", count: depth) + (g_value_get_string(&value).map { String(cString: $0) } ?? ""))
                g_value_unset(&value)
                var copy = iter
                walk(&copy, depth: depth + 1)
            } while gtk_tree_model_iter_next(model, &iter) != 0
        }
        walk(nil, depth: 0)
        return lines
    }
}

/// A docked panel: a title bar with tool buttons and a close button over its content, as the
/// Mac's DockPanel (MAC-96).
final class DockPanelBox {
    let widget = gtkBox(true, spacing: 2)
    private let bar = gtkBox(false, spacing: 2)
    let titleLabel: Widget
    var onClose: (() -> Void)?

    init(title: String, content: Widget) {
        titleLabel = gtkLabel(title)
        gtk_widget_set_hexpand(titleLabel, 1)
        gtk_label_set_xalign(gcast(raw(titleLabel)), 0)
        pack(bar, titleLabel, expand: true)
        let close = gtk_button_new_from_icon_name("window-close-symbolic", GTK_ICON_SIZE_MENU)!
        gtk_button_set_relief(gcast(raw(close)), GTK_RELIEF_NONE)
        gtk_widget_set_tooltip_text(close, "Close")
        onSignal(raw(close), "clicked") { [weak self] in self?.onClose?() }
        gtk_box_pack_end(gcast(raw(bar)), close, 0, 0, 0)
        pack(widget, bar)
        pack(widget, content, expand: true)
        g_object_ref_sink(UnsafeMutableRawPointer(widget))  // kept while out of a dock
    }

    @discardableResult
    func addTool(icon: String, tip: String, _ action: @escaping () -> Void) -> Widget {
        let button = gtk_button_new_from_icon_name(icon, GTK_ICON_SIZE_MENU)!
        gtk_button_set_relief(gcast(raw(button)), GTK_RELIEF_NONE)
        gtk_widget_set_tooltip_text(button, tip)
        onSignal(raw(button), "clicked", action)
        gtk_box_pack_end(gcast(raw(bar)), button, 0, 0, 0)
        return button
    }
}

/// "row-expanded": (tree view, iter, path, user data), no result.
private final class RowAction {
    let action: (UnsafeMutablePointer<GtkTreeIter>) -> Void
    init(_ action: @escaping (UnsafeMutablePointer<GtkTreeIter>) -> Void) { self.action = action }
}

private let releaseRowAction: @convention(c) (gpointer?, UnsafeMutablePointer<GClosure>?) -> Void = { data, _ in
    if let data { Unmanaged<RowAction>.fromOpaque(data).release() }
}

private func onRowExpanded(_ view: UnsafeMutableRawPointer, _ action: @escaping (UnsafeMutablePointer<GtkTreeIter>) -> Void) {
    let handler: @convention(c) (gpointer?, gpointer?, gpointer?, gpointer?) -> Void = { _, iter, _, data in
        guard let iter, let data else { return }
        Unmanaged<RowAction>.fromOpaque(data).takeUnretainedValue().action(iter.assumingMemoryBound(to: GtkTreeIter.self))
    }
    let box = Unmanaged.passRetained(RowAction(action)).toOpaque()
    g_signal_connect_data(view, "row-expanded", unsafeBitCast(handler, to: GCallback.self), box, releaseRowAction, GConnectFlags(rawValue: 0))
}
