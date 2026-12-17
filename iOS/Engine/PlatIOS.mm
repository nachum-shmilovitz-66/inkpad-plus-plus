/**
 * PlatIOS (MAC-100): the UIKit half of Scintilla's platform layer — Window, ListBox (the
 * auto-completion list), Menu and Platform. The drawing half (SurfaceImpl, fonts) is Scintilla's own
 * Cocoa code, compiled for iOS by scripts/build-deps-ios.sh.
 *
 * Copyright 2026 Shmilovitz. Derived from Scintilla's PlatCocoa.mm (Sun Microsystems; dual licensed
 * under LGPL v2.1 and the Scintilla license).
 */
#import "ScintillaIOS.h"
#import "PlatCocoa.h"
#include "XPM.h"

#include <cstdarg>

using namespace Scintilla;
using namespace Scintilla::Internal;

namespace {

UIView *ViewOf(WindowID wid) {
	return (__bridge UIView *)wid;
}

/// The rectangle of a view in its window's coordinates (Scintilla's "screen").
CGRect FrameInWindow(UIView *view) {
	return view.superview ? [view.superview convertRect: view.frame toView: nil] : view.frame;
}

}

//----------------- Window -------------------------------------------------------------------------

Window::~Window() noexcept {
}

void Window::Destroy() noexcept {
	if (wid) {
		// Windows Scintilla creates itself (call tips, lists) are retained by their Window.
		UIView *view = (__bridge_transfer UIView *)wid;
		[view removeFromSuperview];
	}
	wid = nullptr;
}

PRectangle Window::GetPosition() const {
	if (!wid)
		return PRectangle();
	return NSRectToPRectangle(FrameInWindow(ViewOf(wid)));
}

void Window::SetPosition(PRectangle rc) {
	if (!wid)
		return;
	UIView *view = ViewOf(wid);
	const CGRect inWindow = PRectangleToNSRect(rc);
	view.frame = view.superview ? [view.superview convertRect: inWindow fromView: nil] : inWindow;
}

void Window::SetPositionRelative(PRectangle rc, const Window *relativeTo) {
	PRectangle rcOther = relativeTo->GetPosition();
	rc.left += rcOther.left;
	rc.right += rcOther.left;
	rc.top += rcOther.top;
	rc.bottom += rcOther.top;
	SetPosition(rc);
}

PRectangle Window::GetClientPosition() const {
	if (!wid)
		return PRectangle();
	const CGSize size = ViewOf(wid).bounds.size;
	return PRectangle(0, 0, size.width, size.height);
}

void Window::Show(bool show) {
	if (wid)
		ViewOf(wid).hidden = !show;
}

void Window::InvalidateAll() {
	if (wid)
		[ViewOf(wid) setNeedsDisplay];
}

void Window::InvalidateRectangle(PRectangle rc) {
	if (wid)
		[ViewOf(wid) setNeedsDisplayInRect: PRectangleToNSRect(rc)];
}

void Window::SetCursor(Cursor) {
	// Touch has no cursor; an iPad pointer gets its shape from UIKit.
}

PRectangle Window::GetMonitorRect(Point) {
	if (!wid)
		return PRectangle();
	UIView *view = ViewOf(wid);
	const CGRect screen = view.window ? view.window.bounds : view.bounds;
	return NSRectToPRectangle(screen);
}

//----------------- ListBox ------------------------------------------------------------------------

namespace Scintilla::Internal {
class ListBoxIOS;
}

/// The auto-completion list's table.
@interface SCIListTable : UITableView <UITableViewDataSource, UITableViewDelegate>
@property(nonatomic, assign) Scintilla::Internal::ListBoxIOS *owner;
@end

namespace Scintilla::Internal {

class ListBoxIOS : public ListBox {
	std::vector<std::string> items;
	std::map<int, UIImage *> images;
	std::vector<int> types;
	int visibleRows = 9;
	int lineHeight = 14;
	int averageCharWidth = 8;
	int maxItemLength = 0;
	bool unicodeMode = true;
	IListBoxDelegate *delegate = nullptr;
	UIFont *font = nil;
	SCIListTable *table = nil;

public:
	ListBoxIOS() noexcept = default;
	~ListBoxIOS() noexcept override {
		table.owner = nullptr;
	}

	void SetFont(const Font *) override {
		// Scintilla's Quartz font class is private to the surface code; the list uses a monospaced
		// system font at a touch-friendly size instead.
		font = [UIFont monospacedSystemFontOfSize: 15 weight: UIFontWeightRegular];
		[table reloadData];
	}

	void Create(Window &parent, int, Point, int lineHeight_, bool unicodeMode_, Technology) override {
		lineHeight = std::max(lineHeight_, 22);   // a touch target, not the text's line
		unicodeMode = unicodeMode_;
		table = [[SCIListTable alloc] initWithFrame: CGRectZero style: UITableViewStylePlain];
		table.owner = this;
		table.dataSource = table;
		table.delegate = table;
		table.rowHeight = lineHeight;
		table.layer.borderWidth = 1;
		table.layer.borderColor = UIColor.separatorColor.CGColor;
		table.layer.cornerRadius = 6;
		UIView *parentView = ViewOf(parent.GetID());
		[parentView.superview addSubview: table];
		wid = (__bridge_retained WindowID)table;
	}

	void SetAverageCharWidth(int width) override { averageCharWidth = width; }
	void SetVisibleRows(int rows) override { visibleRows = rows; }
	int GetVisibleRows() const override { return visibleRows; }

	PRectangle GetDesiredRect() override {
		const int rows = std::min(Length(), visibleRows);
		const int width = std::max(160, (maxItemLength + 4) * averageCharWidth);
		return PRectangle(0, 0, width, std::max(rows, 1) * lineHeight);
	}

	int CaretFromEdge() override { return 0; }

	void Clear() noexcept override {
		items.clear();
		types.clear();
		maxItemLength = 0;
		[table reloadData];
	}

	void Append(char *s, int type) override {
		items.emplace_back(s);
		types.push_back(type);
		maxItemLength = std::max(maxItemLength, static_cast<int>(strlen(s)));
		[table reloadData];
	}

	int Length() override { return static_cast<int>(items.size()); }

	void Select(int n) override {
		if (n < 0 || n >= Length())
			return;
		NSIndexPath *path = [NSIndexPath indexPathForRow: n inSection: 0];
		[table selectRowAtIndexPath: path animated: NO scrollPosition: UITableViewScrollPositionMiddle];
	}

	int GetSelection() override {
		NSIndexPath *path = table.indexPathForSelectedRow;
		return path ? static_cast<int>(path.row) : -1;
	}

	int Find(const char *prefix) override {
		const size_t length = strlen(prefix);
		for (size_t i = 0; i < items.size(); i++) {
			if (items[i].compare(0, length, prefix) == 0)
				return static_cast<int>(i);
		}
		return -1;
	}

	std::string GetValue(int n) override {
		return n >= 0 && n < Length() ? items[n] : std::string();
	}

	void RegisterImage(int type, const char *xpmData) override {
		XPM xpm(xpmData);
		RGBAImage image(xpm);
		RegisterRGBAImage(type, image.GetWidth(), image.GetHeight(), image.Pixels());
	}

	void RegisterRGBAImage(int type, int width, int height, const unsigned char *pixels) override {
		// RGBAImage pixels are RGBA, not premultiplied.
		CGColorSpaceRef space = CGColorSpaceCreateDeviceRGB();
		CFDataRef data = CFDataCreate(nullptr, pixels, static_cast<CFIndex>(width) * height * 4);
		CGDataProviderRef provider = CGDataProviderCreateWithCFData(data);
		CGImageRef cgImage = CGImageCreate(width, height, 8, 32, width * 4, space,
						   kCGImageAlphaLast, provider, nullptr, false, kCGRenderingIntentDefault);
		if (cgImage) {
			images[type] = [UIImage imageWithCGImage: cgImage];
			CGImageRelease(cgImage);
		}
		CGDataProviderRelease(provider);
		CFRelease(data);
		CGColorSpaceRelease(space);
	}

	void ClearRegisteredImages() override { images.clear(); }
	void SetDelegate(IListBoxDelegate *lbDelegate) override { delegate = lbDelegate; }

	void SetList(const char *list, char separator, char typesep) override {
		Clear();
		std::string_view rest(list);
		while (!rest.empty()) {
			const size_t end = rest.find(separator);
			std::string entry(rest.substr(0, end));
			int type = -1;
			const size_t typePos = entry.find(typesep);
			if (typesep && typePos != std::string::npos) {
				type = atoi(entry.c_str() + typePos + 1);
				entry.resize(typePos);
			}
			items.push_back(entry);
			types.push_back(type);
			maxItemLength = std::max(maxItemLength, static_cast<int>(entry.size()));
			if (end == std::string_view::npos)
				break;
			rest.remove_prefix(end + 1);
		}
		[table reloadData];
	}

	void SetOptions(ListOptions) override {}

	// For the table.
	NSString *TextForRow(NSInteger row) {
		const std::string &s = items[row];
		NSString *text = [[NSString alloc] initWithBytes: s.data() length: s.size()
							encoding: unicodeMode ? NSUTF8StringEncoding : NSWindowsCP1252StringEncoding];
		return text ?: @"";
	}
	UIImage *ImageForRow(NSInteger row) {
		auto found = images.find(types[row]);
		return found == images.end() ? nil : found->second;
	}
	UIFont *TableFont() { return font; }
	void Chosen() {
		if (delegate) {
			ListBoxEvent event(ListBoxEvent::EventType::doubleClick);
			delegate->ListNotify(&event);
		}
	}
	void SelectionChanged() {
		if (delegate) {
			ListBoxEvent event(ListBoxEvent::EventType::selectionChange);
			delegate->ListNotify(&event);
		}
	}
};

}

@implementation SCIListTable
- (NSInteger) tableView: (UITableView *) tableView numberOfRowsInSection: (NSInteger) section {
	return _owner ? _owner->Length() : 0;
}
- (UITableViewCell *) tableView: (UITableView *) tableView cellForRowAtIndexPath: (NSIndexPath *) indexPath {
	UITableViewCell *cell = [tableView dequeueReusableCellWithIdentifier: @"item"];
	if (!cell)
		cell = [[UITableViewCell alloc] initWithStyle: UITableViewCellStyleDefault reuseIdentifier: @"item"];
	if (_owner) {
		UIListContentConfiguration *configuration = cell.defaultContentConfiguration;
		configuration.text = _owner->TextForRow(indexPath.row);
		configuration.image = _owner->ImageForRow(indexPath.row);
		if (UIFont *font = _owner->TableFont())
			configuration.textProperties.font = font;
		cell.contentConfiguration = configuration;
	}
	return cell;
}
- (void) tableView: (UITableView *) tableView didSelectRowAtIndexPath: (NSIndexPath *) indexPath {
	// A tap picks the item, as a double click does on the desktop.
	if (_owner) {
		_owner->SelectionChanged();
		_owner->Chosen();
	}
}
@end

ListBox::ListBox() noexcept {
}

ListBox::~ListBox() noexcept {
}

std::unique_ptr<ListBox> ListBox::Allocate() {
	return std::make_unique<ListBoxIOS>();
}

//----------------- Menu ---------------------------------------------------------------------------

// Scintilla's own context menu is not used on iOS: the editor shows UIKit's edit menu.
Menu::Menu() noexcept : mid(nullptr) {
}

void Menu::CreatePopUp() {
}

void Menu::Destroy() noexcept {
	mid = nullptr;
}

void Menu::Show(Point, const Window &) {
}

//----------------- Platform -----------------------------------------------------------------------

ColourRGBA Platform::Chrome() {
	return ColourRGBA(0xE0, 0xE0, 0xE0);
}

ColourRGBA Platform::ChromeHighlight() {
	return ColourRGBA(0xFF, 0xFF, 0xFF);
}

const char *Platform::DefaultFont() {
	return "Menlo-Regular";
}

int Platform::DefaultFontSize() {
	return 12;
}

unsigned int Platform::DoubleClickTime() {
	return 400;   // UIKit's double-tap window
}

void Platform::DebugDisplay(const char *) noexcept {
}

void Platform::DebugPrintf(const char *, ...) noexcept {
}

static bool assertionPopUps = true;

bool Platform::ShowAssertionPopUps(bool assertionPopUps_) noexcept {
	const bool previous = assertionPopUps;
	assertionPopUps = assertionPopUps_;
	return previous;
}

void Platform::Assert(const char *c, const char *file, int line) noexcept {
	NSLog(@"Scintilla assertion [%s] failed at %s %d", c, file, line);
}

/// Called by Scintilla's portable code to send a message to an editor (as on the Mac).
sptr_t scintilla_send_message(void *sci, unsigned int iMessage, uptr_t wParam, sptr_t lParam) {
	ScintillaView *view = (__bridge ScintillaView *)sci;
	return [view message: iMessage wParam: wParam lParam: lParam];
}
