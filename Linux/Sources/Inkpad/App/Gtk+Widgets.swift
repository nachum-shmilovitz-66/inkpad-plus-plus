/// Widget helpers for the Linux dialogs and panels (MAC-93): building labels, check boxes,
/// combo boxes with an entry, and reading or writing their values in one call, plus the clipboard.

func gtkBox(_ vertical: Bool, spacing: Int32 = 6) -> Widget {
    gtk_box_new(vertical ? GTK_ORIENTATION_VERTICAL : GTK_ORIENTATION_HORIZONTAL, spacing)!
}

func pack(_ box: Widget, _ child: Widget, expand: Bool = false, padding: UInt32 = 0) {
    gtk_box_pack_start(gcast(raw(box)), child, expand ? 1 : 0, expand ? 1 : 0, padding)
}

func gtkLabel(_ text: String, xalign: Float = 0) -> Widget {
    let label = gtk_label_new(text)!
    gtk_label_set_xalign(gcast(raw(label)), xalign)
    return label
}

func labelText(_ label: Widget) -> String {
    gtk_label_get_text(gcast(raw(label))).map { String(cString: $0) } ?? ""
}

func gtkButton(_ title: String, _ action: @escaping () -> Void) -> Widget {
    let button = gtk_button_new_with_mnemonic(title)!
    onSignal(raw(button), "clicked", action)
    return button
}

/// Presses a button as a click would ("clicked" runs its action).
func click(_ button: Widget) { gtk_button_clicked(gcast(raw(button))) }

func gtkCheck(_ title: String, _ toggled: @escaping () -> Void) -> Widget {
    let check = gtk_check_button_new_with_mnemonic(title)!
    onSignal(raw(check), "toggled", toggled)
    return check
}

func isOn(_ toggle: Widget) -> Bool { gtk_toggle_button_get_active(gcast(raw(toggle))) != 0 }

func setOn(_ toggle: Widget, _ on: Bool) {
    if isOn(toggle) != on { gtk_toggle_button_set_active(gcast(raw(toggle)), on ? 1 : 0) }
}

func setEnabled(_ widget: Widget, _ enabled: Bool) { gtk_widget_set_sensitive(widget, enabled ? 1 : 0) }
func isEnabled(_ widget: Widget) -> Bool { gtk_widget_get_sensitive(widget) != 0 }
func setVisible(_ widget: Widget, _ visible: Bool) { gtk_widget_set_visible(widget, visible ? 1 : 0) }
func isVisible(_ widget: Widget) -> Bool { gtk_widget_get_visible(widget) != 0 }

/// A combo box with an entry: the history drops down, the entry is typed in.
func gtkComboEntry() -> Widget {
    let combo = gtk_combo_box_text_new_with_entry()!
    gtk_widget_set_hexpand(combo, 1)
    return combo
}

/// The entry of a combo box with an entry (or the entry itself).
func entryOf(_ widget: Widget) -> Widget {
    if g_type_check_instance_is_a(UnsafeMutableRawPointer(widget).assumingMemoryBound(to: GTypeInstance.self), gtk_entry_get_type()) != 0 {
        return widget
    }
    return gtk_bin_get_child(gcast(raw(widget)))!
}

func entryText(_ widget: Widget) -> String {
    gtk_entry_get_text(gcast(raw(entryOf(widget)))).map { String(cString: $0) } ?? ""
}

func setEntryText(_ widget: Widget, _ text: String) {
    gtk_entry_set_text(gcast(raw(entryOf(widget))), text)
}

/// Replaces a combo box's drop-down list, keeping what is typed.
func setComboItems(_ combo: Widget, _ items: [String]) {
    let text = entryText(combo)
    gtk_combo_box_text_remove_all(gcast(raw(combo)))
    for item in items { gtk_combo_box_text_append_text(gcast(raw(combo)), item) }
    setEntryText(combo, text)
}

/// A spin button for whole numbers.
func gtkSpin(min: Double, max: Double, value: Double, _ changed: @escaping () -> Void) -> Widget {
    let spin = gtk_spin_button_new_with_range(min, max, 1)!
    gtk_spin_button_set_value(gcast(raw(spin)), value)
    onSignal(raw(spin), "value-changed", changed)
    return spin
}

func spinValue(_ spin: Widget) -> Int { Int(gtk_spin_button_get_value_as_int(gcast(raw(spin)))) }
func setSpinValue(_ spin: Widget, _ value: Int) { gtk_spin_button_set_value(gcast(raw(spin)), Double(value)) }

/// A GtkComboBoxText without an entry: a pop-up choice.
func gtkChoice(_ items: [String], selected: Int, _ changed: @escaping () -> Void) -> Widget {
    let combo = gtk_combo_box_text_new()!
    for item in items { gtk_combo_box_text_append_text(gcast(raw(combo)), item) }
    gtk_combo_box_set_active(gcast(raw(combo)), Int32(selected))
    onSignal(raw(combo), "changed", changed)
    return combo
}

func choiceIndex(_ combo: Widget) -> Int { Int(gtk_combo_box_get_active(gcast(raw(combo)))) }
func setChoiceIndex(_ combo: Widget, _ index: Int) { gtk_combo_box_set_active(gcast(raw(combo)), Int32(index)) }

/// What closing a tool window does, set once its owner exists.
final class CloseHook { var action: () -> Void = {} }

/// A small top-level window owned by `parent` (the dialogs are modeless, as upstream's): closing
/// hides it, Escape too.
func gtkToolWindow(_ title: String, parent: Widget?, onClose: @escaping () -> Void = {}) -> Widget {
    let window = gtk_window_new(GTK_WINDOW_TOPLEVEL)!
    gtk_window_set_title(gcast(raw(window)), title)
    if let parent { gtk_window_set_transient_for(gcast(raw(window)), gcast(raw(parent))) }
    gtk_window_set_type_hint(gcast(raw(window)), GDK_WINDOW_TYPE_HINT_DIALOG)
    gtk_window_set_resizable(gcast(raw(window)), 0)
    gtk_container_set_border_width(gcast(raw(window)), 10)
    onEvent(raw(window), "delete-event") {
        gtk_widget_hide(window)
        onClose()
        return true
    }
    onEventPointer(raw(window), "key-press-event") { event in
        guard let event, Int32(event.assumingMemoryBound(to: GdkEventKey.self).pointee.keyval) == GDK_KEY_Escape else { return false }
        gtk_widget_hide(window)
        onClose()
        return true
    }
    return window
}

// MARK: - Clipboard and bell

enum Clipboard {
    private static var clipboard: OpaquePointer { gtk_clipboard_get(gdk_atom_intern("CLIPBOARD", 0))! }

    static func copy(_ text: String) { gtk_clipboard_set_text(clipboard, text, -1) }

    static var text: String? { takeString(gtk_clipboard_wait_for_text(clipboard)) }
}

func beep() {
    if let display = gdk_display_get_default() { gdk_display_beep(display) }
}
