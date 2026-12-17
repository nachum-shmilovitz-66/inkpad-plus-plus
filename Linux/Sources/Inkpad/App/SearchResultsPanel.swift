/// upstream's Search results window on Linux (MAC-93), docked under the documents: the shared
/// SearchResultsPane with a title bar, keys and a context menu. Double-click or Return opens a hit,
/// Delete removes a line, Escape closes, right-click has the menu.
final class SearchResultsPanel: SearchResultsPane {
    let widget: Widget
    private let titleLabel = gtkLabel("Search results")
    var onClose: (() -> Void)?

    override init(defaults: UserDefaults = AppEnvironment.defaults) {
        let box = gtkBox(true, spacing: 0)
        let header = gtkBox(false, spacing: 4)
        gtk_container_set_border_width(gcast(raw(header)), 2)
        let close = gtk_button_new_from_icon_name("window-close-symbolic", GTK_ICON_SIZE_MENU)!
        gtk_button_set_relief(gcast(raw(close)), GTK_RELIEF_NONE)
        gtk_widget_set_tooltip_text(close, "Close")
        widget = box
        super.init(defaults: defaults)
        pack(header, titleLabel, expand: true)
        pack(header, close)
        pack(box, header)
        pack(box, pane.widget, expand: true)
        onSignal(raw(close), "clicked") { [weak self] in self?.onClose?() }
        onNothingToStep = { beep() }
        onTitleChange = { [weak self] title in
            guard let self else { return }
            gtk_label_set_text(gcast(raw(self.titleLabel)), title)
        }
        hookEvents()
    }

    private func hookEvents() {
        let p = pane
        p.onNotify = { [weak self] note in
            guard let self, Int32(note.nmhdr.code) == SCN_DOUBLECLICK else { return }
            self.activate(line: Int(note.line), position: Int(note.position))
        }
        onEventPointer(raw(p.widget), "key-press-event") { [weak self] event in
            guard let self, let event else { return false }
            switch Int32(event.assumingMemoryBound(to: GdkEventKey.self).pointee.keyval) {
            case GDK_KEY_Return, GDK_KEY_KP_Enter:
                let pos = self.pane.send(SCI_GETCURRENTPOS)
                self.activate(line: self.pane.send(SCI_LINEFROMPOSITION, pos), position: pos)
            case GDK_KEY_Delete, GDK_KEY_BackSpace: self.removeCurrent()
            case GDK_KEY_Escape: self.onClose?()
            default: return false
            }
            return true
        }
        onEventPointer(raw(p.widget), "button-press-event") { [weak self] event in
            guard let self, let event, event.assumingMemoryBound(to: GdkEventButton.self).pointee.button == 3 else { return false }
            self.popUpMenu()
            return true
        }
    }

    /// The menu as the Linux tests and the window see it: a ✓ marks an option that is on.
    func contextMenuItems() -> [(String, () -> Void)] {
        menuItems(copy: { Clipboard.copy($0) }).map { item in
            ((item.isOn == true ? "✓ " : "") + item.title, item.action)
        }
    }

    private func popUpMenu() {
        let menu = gtk_menu_new()!
        for (title, action) in contextMenuItems() {
            let item = title == "-" ? gtk_separator_menu_item_new()! : gtk_menu_item_new_with_label(title)!
            if title != "-" { onSignal(raw(item), "activate", action) }
            gtk_menu_shell_append(gcast(raw(menu)), item)
        }
        gtk_widget_show_all(menu)
        gtk_menu_popup_at_pointer(gcast(raw(menu)), nil)
    }
}
