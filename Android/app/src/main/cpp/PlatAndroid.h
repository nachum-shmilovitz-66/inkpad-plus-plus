/**
 * PlatAndroid (MAC-107): Scintilla's platform layer on Android. Text and shapes go to an
 * android.graphics.Canvas through NativeCanvas.kt, in density-independent units (the view scales its
 * canvas), so sizes mean what they mean on the Mac and on iOS.
 *
 * Call tips and completion lists are not windows of their own: they are drawn over the text in the
 * same canvas (see Overlays), which keeps them inside the editor and needs no pop-up windows.
 *
 * Copyright 2026 Shmilovitz. Derived from Scintilla's PlatCocoa (Sun Microsystems; dual licensed
 * under LGPL v2.1 and the Scintilla license).
 */
#ifndef INKPAD_PLAT_ANDROID_H
#define INKPAD_PLAT_ANDROID_H

#include "Bridge.h"

#include <algorithm>
#include <cassert>
#include <cmath>
#include <cstddef>
#include <cstring>
#include <map>
#include <memory>
#include <optional>
#include <set>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>

#include "ScintillaTypes.h"
#include "ScintillaMessages.h"
#include "ScintillaStructures.h"
#include "ILoader.h"
#include "ILexer.h"
#include "Debugging.h"
#include "Geometry.h"
#include "Platform.h"
#include "XPM.h"

namespace Scintilla::Internal {

class ListBoxAndroid;

/// The editor's side of the windows Scintilla thinks it has.
class Overlays {
public:
	virtual ~Overlays() = default;
	virtual void InvalidateOverlays() = 0;
	virtual void SetListBox(ListBoxAndroid *list) = 0;
};

/// What a WindowID points at: a rectangle of the editor's canvas.
struct AndroidWindow {
	Overlays *owner = nullptr;
	PRectangle rc;
	bool visible = false;
};

/// A Paint with its measurements.
class FontAndroid : public Font {
public:
	jobject paint = nullptr;
	XYPOSITION ascent = 1;
	XYPOSITION descent = 1;
	XYPOSITION averageWidth = 1;
	explicit FontAndroid(const FontParameters &fp);
	FontAndroid(const FontAndroid &other);
	~FontAndroid() noexcept override;
};

/// The completion list: rows in the editor's canvas, picked with a tap.
class ListBoxAndroid : public ListBox {
	struct Item { std::string text; int type; };
	std::vector<Item> items;
	std::map<int, RGBAImage> images;
	std::unique_ptr<FontAndroid> font;
	AndroidWindow window;
	IListBoxDelegate *delegate = nullptr;
	ListOptions options;
	int rowHeight = 32;
	int averageCharWidth = 8;
	int visibleRows = 6;
	int selection = -1;
	int top = 0;
	size_t longest = 0;
	bool unicode = true;

	void Notify(ListBoxEvent::EventType type);

public:
	ListBoxAndroid() noexcept = default;

	void SetFont(const Font *font_) override;
	void Create(Window &parent, int ctrlID, Point location, int lineHeight, bool unicodeMode, Technology technology) override;
	void SetAverageCharWidth(int width) override { averageCharWidth = width; }
	void SetVisibleRows(int rows) override { visibleRows = std::max(rows, 1); }
	int GetVisibleRows() const override { return visibleRows; }
	PRectangle GetDesiredRect() override;
	int CaretFromEdge() override { return 8; }
	void Clear() noexcept override;
	void Append(char *s, int type) override;
	int Length() override { return static_cast<int>(items.size()); }
	void Select(int n) override;
	int GetSelection() override { return selection; }
	int Find(const char *prefix) override;
	std::string GetValue(int n) override;
	void RegisterImage(int type, const char *xpmData) override;
	void RegisterRGBAImage(int type, int width, int height, const unsigned char *pixels) override;
	void ClearRegisteredImages() override { images.clear(); }
	void SetDelegate(IListBoxDelegate *lbDelegate) override { delegate = lbDelegate; }
	void SetList(const char *list, char separator, char typesep) override;
	void SetOptions(ListOptions options_) override { options = options_; }

	void Paint(Surface &surface);
	bool Showing() const noexcept { return window.visible; }
	bool Contains(Point pt) const noexcept { return window.visible && window.rc.Contains(pt); }
	/// Picks the row under the point, as a double click does on the desktop.
	void Tap(Point pt);
	/// Scrolls by whole rows (a drag over the list).
	void ScrollRows(int rows);
};

}

#endif
