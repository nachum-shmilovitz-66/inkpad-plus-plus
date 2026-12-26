/**
 * ScintillaIOS and ScintillaView (MAC-100): Scintilla on UIKit.
 *
 * Copyright 2026 Shmilovitz. Derived from Scintilla's ScintillaCocoa.mm and ScintillaView.mm
 * (Mike Lischke, Sun Microsystems, Oracle; dual licensed under LGPL v2.1 and the Scintilla license).
 */
#import "ScintillaIOS.h"
#import "PlatCocoa.h"

using namespace Scintilla;
using namespace Scintilla::Internal;

#define SCI_CMD (SCI_CTRL)
#define SCI_SCMD (SCI_CMD | SCI_SHIFT)
#define SCI_SMETA (SCI_META | SCI_SHIFT)

namespace {

constexpr Keys Key(char ch) {
	return static_cast<Keys>(ch);
}

// The Cocoa backend's key bindings: an iPad with a keyboard should edit like the Mac app.
// Command is Scintilla's Ctrl, Option its Alt and Control its Meta, as on the Mac.
const KeyToCommand iosMapDefault[] = {
	{Keys::Down, SCI_CTRL, Message::DocumentEnd},
	{Keys::Down, SCI_CSHIFT, Message::DocumentEndExtend},
	{Keys::Up, SCI_CTRL, Message::DocumentStart},
	{Keys::Up, SCI_CSHIFT, Message::DocumentStartExtend},
	{Keys::Left, SCI_CTRL, Message::VCHome},
	{Keys::Left, SCI_CSHIFT, Message::VCHomeExtend},
	{Keys::Right, SCI_CTRL, Message::LineEnd},
	{Keys::Right, SCI_CSHIFT, Message::LineEndExtend},
	{Keys::Down, SCI_NORM, Message::LineDown},
	{Keys::Down, SCI_SHIFT, Message::LineDownExtend},
	{Keys::Down, SCI_META, Message::LineScrollDown},
	{Keys::Down, SCI_ASHIFT, Message::LineDownRectExtend},
	{Keys::Up, SCI_NORM, Message::LineUp},
	{Keys::Up, SCI_SHIFT, Message::LineUpExtend},
	{Keys::Up, SCI_META, Message::LineScrollUp},
	{Keys::Up, SCI_ASHIFT, Message::LineUpRectExtend},
	{Key('['), SCI_CTRL, Message::ParaUp},
	{Key('['), SCI_CSHIFT, Message::ParaUpExtend},
	{Key(']'), SCI_CTRL, Message::ParaDown},
	{Key(']'), SCI_CSHIFT, Message::ParaDownExtend},
	{Keys::Left, SCI_NORM, Message::CharLeft},
	{Keys::Left, SCI_SHIFT, Message::CharLeftExtend},
	{Keys::Left, SCI_ALT, Message::WordLeft},
	{Keys::Left, SCI_META, Message::WordLeft},
	{Keys::Left, SCI_SMETA, Message::WordLeftExtend},
	{Keys::Left, SCI_ASHIFT, Message::CharLeftRectExtend},
	{Keys::Right, SCI_NORM, Message::CharRight},
	{Keys::Right, SCI_SHIFT, Message::CharRightExtend},
	{Keys::Right, SCI_ALT, Message::WordRight},
	{Keys::Right, SCI_META, Message::WordRight},
	{Keys::Right, SCI_SMETA, Message::WordRightExtend},
	{Keys::Right, SCI_ASHIFT, Message::CharRightRectExtend},
	{Keys::Home, SCI_NORM, Message::VCHome},
	{Keys::Home, SCI_SHIFT, Message::VCHomeExtend},
	{Keys::Home, SCI_CTRL, Message::DocumentStart},
	{Keys::Home, SCI_CSHIFT, Message::DocumentStartExtend},
	{Keys::End, SCI_NORM, Message::LineEnd},
	{Keys::End, SCI_SHIFT, Message::LineEndExtend},
	{Keys::End, SCI_CTRL, Message::DocumentEnd},
	{Keys::End, SCI_CSHIFT, Message::DocumentEndExtend},
	{Keys::Prior, SCI_NORM, Message::PageUp},
	{Keys::Prior, SCI_SHIFT, Message::PageUpExtend},
	{Keys::Next, SCI_NORM, Message::PageDown},
	{Keys::Next, SCI_SHIFT, Message::PageDownExtend},
	{Keys::Delete, SCI_NORM, Message::Clear},
	{Keys::Delete, SCI_CTRL, Message::DelWordRight},
	{Keys::Delete, SCI_CSHIFT, Message::DelLineRight},
	{Keys::Escape, SCI_NORM, Message::Cancel},
	{Keys::Back, SCI_NORM, Message::DeleteBack},
	{Keys::Back, SCI_SHIFT, Message::DeleteBack},
	{Keys::Back, SCI_CTRL, Message::DelLineLeft},
	{Keys::Back, SCI_ALT, Message::DelWordLeft},
	{Keys::Tab, SCI_NORM, Message::Tab},
	{Keys::Tab, SCI_SHIFT, Message::BackTab},
	{Keys::Return, SCI_NORM, Message::NewLine},
	{Keys::Return, SCI_SHIFT, Message::NewLine},
	{Key(0), KeyMod::Norm, static_cast<Message>(0)},
};

std::string EncodedBytesString(CFStringRef cfsRef, CFStringEncoding encoding) {
	const CFRange rangeAll = {0, CFStringGetLength(cfsRef)};
	CFIndex usedLen = 0;
	CFStringGetBytes(cfsRef, rangeAll, encoding, '?', false, nullptr, 0, &usedLen);
	std::string buffer(usedLen, '\0');
	if (usedLen > 0) {
		CFStringGetBytes(cfsRef, rangeAll, encoding, '?', false,
				 reinterpret_cast<UInt8 *>(&buffer[0]), usedLen, nullptr);
	}
	return buffer;
}

CFStringRef CFStringFromString(const char *s, size_t len, CFStringEncoding encoding) {
	return CFStringCreateWithBytes(kCFAllocatorDefault, reinterpret_cast<const UInt8 *>(s), len, encoding, false);
}

}

//----------------- Timer target -------------------------------------------------------------------

/// NSTimer's target: forwards to the editor while it lives (timers keep their target alive).
@interface SCITimerTarget : NSObject
- (instancetype) initWithOwner: (ScintillaIOS *) owner;
- (void) ownerDestroyed;
- (void) timerFired: (NSTimer *) timer;
- (void) idleTimerFired: (NSTimer *) timer;
@end

@implementation SCITimerTarget {
	ScintillaIOS *owner;
}
- (instancetype) initWithOwner: (ScintillaIOS *) owner_ {
	if ((self = [super init]))
		owner = owner_;
	return self;
}
- (void) ownerDestroyed {
	owner = nullptr;
}
- (void) timerFired: (NSTimer *) timer {
	if (owner)
		owner->TimerFired(timer);
}
- (void) idleTimerFired: (NSTimer *) timer {
	if (owner)
		owner->IdleTimerFired();
}
@end

//----------------- Content view -------------------------------------------------------------------

/// The canvas: as big as the visible area (plus a line), kept over it while the scroll view moves.
@interface SCIContentView : UIView
@property(nonatomic, assign) ScintillaIOS *owner;
@end

@implementation SCIContentView
- (instancetype) initWithFrame: (CGRect) frame {
	if ((self = [super initWithFrame: frame])) {
		self.opaque = YES;
		self.contentMode = UIViewContentModeRedraw;
		self.userInteractionEnabled = NO;   // touches go to the scroll view and the editor's recognizers
	}
	return self;
}
- (void) drawRect: (CGRect) rect {
	if (_owner)
		_owner->Draw(rect, UIGraphicsGetCurrentContext());
}
@end

/// A call tip's window: Scintilla paints the tip into it.
@interface SCICallTipView : UIView
@property(nonatomic, assign) ScintillaIOS *owner;
@property(nonatomic, assign) CallTip *callTip;
@end

@implementation SCICallTipView
- (void) drawRect: (CGRect) rect {
	if (!_callTip)
		return;
	std::unique_ptr<Surface> surface(Surface::Allocate(Technology::Default));
	surface->Init(UIGraphicsGetCurrentContext(), (__bridge WindowID)self);
	_callTip->PaintCT(surface.get());
	surface->Release();
}
@end

//----------------- ScintillaIOS -------------------------------------------------------------------

CGContextRef Scintilla::Internal::CGContextCurrent() {
	return UIGraphicsGetCurrentContext();
}

ScintillaIOS::ScintillaIOS(ScintillaView *view, SCIContentView *content) {
	vs.marginInside = true;   // margins are drawn by Scintilla in the same canvas, as on GTK
	sciView = view;
	wMain = (__bridge WindowID)content;
	timerTarget = [[SCITimerTarget alloc] initWithOwner: this];
	imeInteraction = IMEInteraction::Inline;
	// Quartz buffers drawing itself.
	WndProc(Message::SetBufferedDraw, 0, 0);
	WndProc(Message::SetCodePage, SC_CP_UTF8, 0);
	for (int i = 0; static_cast<int>(iosMapDefault[i].key); i++)
		kmap.AssignCmdKey(iosMapDefault[i].key, iosMapDefault[i].modifiers, iosMapDefault[i].msg);
}

ScintillaIOS::~ScintillaIOS() {
	[timerTarget ownerDestroyed];
}

void ScintillaIOS::Finalise() {
	for (size_t tr = 0; tr <= static_cast<size_t>(TickReason::platform); tr++)
		FineTickerCancel(static_cast<TickReason>(tr));
	SetIdle(false);
	ScintillaBase::Finalise();
}

sptr_t ScintillaIOS::DirectFunction(sptr_t ptr, unsigned int iMessage, uptr_t wParam, sptr_t lParam) {
	return reinterpret_cast<ScintillaIOS *>(ptr)->WndProc(static_cast<Message>(iMessage), wParam, lParam);
}

sptr_t ScintillaIOS::DirectStatusFunction(sptr_t ptr, unsigned int iMessage, uptr_t wParam, sptr_t lParam, int *pStatus) {
	ScintillaIOS *sci = reinterpret_cast<ScintillaIOS *>(ptr);
	const sptr_t returnValue = sci->WndProc(static_cast<Message>(iMessage), wParam, lParam);
	*pStatus = static_cast<int>(sci->errorStatus);
	return returnValue;
}

sptr_t ScintillaIOS::WndProc(Message iMessage, uptr_t wParam, sptr_t lParam) {
	try {
		switch (iMessage) {
		case Message::GetDirectFunction:
			return reinterpret_cast<sptr_t>(DirectFunction);
		case Message::GetDirectStatusFunction:
			return reinterpret_cast<sptr_t>(DirectStatusFunction);
		case Message::GetDirectPointer:
			return reinterpret_cast<sptr_t>(this);
		case Message::TargetAsUTF8:
			return TargetAsUTF8(CharPtrFromSPtr(lParam));
		case Message::EncodedFromUTF8:
			return EncodedFromUTF8(ConstCharPtrFromUPtr(wParam), CharPtrFromSPtr(lParam));
		case Message::SetIMEInteraction:
			break;   // only inline IME, as on the Mac
		case Message::GrabFocus:
			[sciView focus];
			break;
		case Message::SetBufferedDraw:
			view.bufferedDraw = false;   // Quartz buffers
			break;
		case Message::FindIndicatorShow:
		case Message::FindIndicatorFlash:
		case Message::FindIndicatorHide:
			return 0;   // the Mac's animated find bubble has no iOS counterpart
		case Message::GetAccessibility:
			return static_cast<sptr_t>(Accessibility::Disabled);
		default:
			return ScintillaBase::WndProc(iMessage, wParam, lParam);
		}
	} catch (std::bad_alloc &) {
		errorStatus = Status::BadAlloc;
	} catch (Failure &failure) {
		errorStatus = failure.status;
	} catch (...) {
		errorStatus = Status::Failure;
	}
	return 0;
}

sptr_t ScintillaIOS::DefWndProc(Message, uptr_t, sptr_t) {
	return 0;
}

//----------------- Timers -------------------------------------------------------------------------

void ScintillaIOS::TickFor(TickReason reason) {
	if (reason != TickReason::platform)
		Editor::TickFor(reason);
}

bool ScintillaIOS::FineTickerRunning(TickReason reason) {
	return timers[static_cast<size_t>(reason)] != nil;
}

void ScintillaIOS::FineTickerStart(TickReason reason, int millis, int tolerance) {
	FineTickerCancel(reason);
	NSTimer *fineTimer = [NSTimer timerWithTimeInterval: millis / 1000.0
						     target: timerTarget
						   selector: @selector(timerFired:)
						   userInfo: nil
						    repeats: YES];
	if (tolerance)
		fineTimer.tolerance = tolerance / 1000.0;
	timers[static_cast<size_t>(reason)] = fineTimer;
	// Common modes: the caret keeps blinking and styling keeps going while the user scrolls.
	[NSRunLoop.currentRunLoop addTimer: fineTimer forMode: NSRunLoopCommonModes];
}

void ScintillaIOS::FineTickerCancel(TickReason reason) {
	const size_t index = static_cast<size_t>(reason);
	if (timers[index]) {
		[timers[index] invalidate];
		timers[index] = nil;
	}
}

void ScintillaIOS::TimerFired(NSTimer *timer) {
	for (size_t tr = static_cast<size_t>(TickReason::caret); tr <= static_cast<size_t>(TickReason::platform); tr++) {
		if (timers[tr] == timer)
			TickFor(static_cast<TickReason>(tr));
	}
}

bool ScintillaIOS::SetIdle(bool on) {
	if (idler.state != on) {
		idler.state = on;
		if (on) {
			idleTimer = [NSTimer timerWithTimeInterval: timer.tickSize / 1000.0
							    target: timerTarget
							  selector: @selector(idleTimerFired:)
							  userInfo: nil
							   repeats: YES];
			[NSRunLoop.currentRunLoop addTimer: idleTimer forMode: NSRunLoopCommonModes];
			idler.idlerID = (__bridge IdlerID)idleTimer;
		} else {
			[idleTimer invalidate];
			idleTimer = nil;
			idler.idlerID = nullptr;
		}
	}
	return true;
}

void ScintillaIOS::IdleTimerFired() {
	if (!Idle())
		SetIdle(false);
}

//----------------- Geometry, scrolling and painting -----------------------------------------------

PRectangle ScintillaIOS::GetClientRectangle() const {
	// The canvas is the visible area plus one line, so that a partly scrolled top line still leaves
	// the bottom covered (see PlaceContentView).
	SCIContentView *content = (__bridge SCIContentView *)wMain.GetID();
	const CGSize size = content.bounds.size;
	return PRectangle(0, 0, size.width, size.height);
}

void ScintillaIOS::Redraw() {
	wMain.InvalidateAll();
}

void ScintillaIOS::RedrawRect(PRectangle rc) {
	if (!rc.Empty())
		wMain.InvalidateRectangle(rc);
}

void ScintillaIOS::ScrollText(Sci::Line) {
	PlaceContentView();
	Redraw();
}

void ScintillaIOS::PlaceContentView() {
	UIScrollView *scroller = sciView.scrollView;
	SCIContentView *content = (__bridge SCIContentView *)wMain.GetID();
	const CGSize visible = scroller.bounds.size;
	const int lineHeight = std::max(vs.lineHeight, 1);
	// Horizontally Scintilla scrolls by xOffset, so the canvas stays put. Vertically it scrolls by whole
	// lines: the canvas sits at the top line and the scroll view moves it by the remainder.
	const CGRect frame = CGRectMake(scroller.contentOffset.x, static_cast<CGFloat>(topLine) * lineHeight,
					visible.width, visible.height + lineHeight);
	if (!CGRectEqualToRect(frame, content.frame)) {
		const bool resized = !CGSizeEqualToSize(frame.size, content.frame.size);
		content.frame = frame;
		if (resized)
			ChangeSize();
	}
}

void ScintillaIOS::Resize() {
	PlaceContentView();
	ChangeSize();
	SetScrollBars();
}

void ScintillaIOS::UpdateForScroll() {
	if (settingScroll)
		return;
	UIScrollView *scroller = sciView.scrollView;
	const int lineHeight = std::max(vs.lineHeight, 1);
	const CGPoint offset = scroller.contentOffset;
	const Sci::Line newTop = std::clamp(static_cast<Sci::Line>(std::max<CGFloat>(offset.y, 0) / lineHeight),
					    Sci::Line(0), MaxScrollPos());
	const int newX = std::max(0, static_cast<int>(offset.x));
	const bool moved = newTop != topLine || newX != xOffset;
	xOffset = newX;
	if (newTop != topLine)
		SetTopLine(newTop);
	PlaceContentView();
	if (moved) {
		Redraw();
		NotifyUpdateUI();
	}
}

void ScintillaIOS::SetVerticalScrollPos() {
	UIScrollView *scroller = sciView.scrollView;
	const CGFloat y = static_cast<CGFloat>(topLine) * std::max(vs.lineHeight, 1);
	if (std::abs(scroller.contentOffset.y - y) >= 1) {
		settingScroll = true;
		scroller.contentOffset = CGPointMake(scroller.contentOffset.x, y);
		settingScroll = false;
	}
	PlaceContentView();
}

void ScintillaIOS::SetHorizontalScrollPos() {
	const PRectangle textRect = GetTextRectangle();
	const int maxXOffset = std::max(0, scrollWidth - static_cast<int>(textRect.Width()));
	if (xOffset > maxXOffset)
		xOffset = maxXOffset;
	UIScrollView *scroller = sciView.scrollView;
	if (std::abs(scroller.contentOffset.x - xOffset) >= 1) {
		settingScroll = true;
		scroller.contentOffset = CGPointMake(xOffset, scroller.contentOffset.y);
		settingScroll = false;
	}
	PlaceContentView();
}

bool ScintillaIOS::ModifyScrollBars(Sci::Line nMax, Sci::Line nPage) {
	UIScrollView *scroller = sciView.scrollView;
	const CGSize visible = scroller.bounds.size;
	const int lineHeight = std::max(vs.lineHeight, 1);
	// One extra page lets the last line scroll to the top unless "end at last line" is set.
	CGFloat height = static_cast<CGFloat>(nMax + 1) * lineHeight;
	if (!endAtLastLine)
		height += std::max<CGFloat>(0, (static_cast<int>(visible.height / lineHeight) - 3) * lineHeight);
	else
		height += static_cast<int>(visible.height) % lineHeight;
	height = std::max(height, visible.height);
	const PRectangle textRect = GetTextRectangle();
	const CGFloat width = Wrapping() ? visible.width
		: std::max<CGFloat>(visible.width, scrollWidth + vs.fixedColumnWidth + (visible.width - textRect.Width() - vs.fixedColumnWidth));
	const CGSize size = CGSizeMake(width, height);
	(void)nPage;
	if (CGSizeEqualToSize(size, scroller.contentSize))
		return false;
	settingScroll = true;
	scroller.contentSize = size;
	settingScroll = false;
	PlaceContentView();
	return true;
}

bool ScintillaIOS::Draw(CGRect rect, CGContextRef gc) {
	// As ScintillaCocoa::WillDraw + SyncPaint: style what will show, then paint.
	RefreshStyleData();
	const PRectangle rcWillDraw = NSRectToPRectangle(rect);
	const Sci::Position posAfterArea = PositionAfterArea(rcWillDraw);
	const Sci::Position posAfterMax = PositionAfterMaxStyling(posAfterArea, true);
	pdoc->StyleToAdjustingLineDuration(posAfterMax);
	StartIdleStyling(posAfterMax < posAfterArea);

	paintState = PaintState::painting;
	rcPaint = rcWillDraw;
	paintingAllText = rcPaint.Contains(GetTextRectangle());
	std::unique_ptr<Surface> surface(Surface::Allocate(Technology::Default));
	CGContextSetAllowsAntialiasing(gc, vs.extraFontFlag != FontQuality::QualityNonAntialiased);
	CGContextSetAllowsFontSubpixelPositioning(gc, vs.extraFontFlag == FontQuality::QualityDefault ||
						  vs.extraFontFlag == FontQuality::QualityLcdOptimized);
	surface->Init(gc, wMain.GetID());
	Paint(surface.get(), rcWillDraw);
	const bool succeeded = paintState != PaintState::abandoned;
	surface->Release();
	paintState = PaintState::notPainting;
	if (!succeeded) {
		// Styling changed what is visible (a lexer folded or wrapped): paint again.
		// The tab may be closed before that, and this object with it, so only the view is asked.
		__weak SCIContentView *content = (__bridge SCIContentView *)wMain.GetID();
		dispatch_async(dispatch_get_main_queue(), ^{
			[content setNeedsDisplay];
		});
	}
	return succeeded;
}

//----------------- Notifications ------------------------------------------------------------------

void ScintillaIOS::NotifyChange() {
}

void ScintillaIOS::NotifyParent(NotificationData scn) {
	scn.nmhdr.hwndFrom = (void *)this;
	scn.nmhdr.idFrom = GetCtrlID();
	id<ScintillaNotificationProtocol> delegate = sciView.delegate;
	if (delegate)
		[delegate notification: reinterpret_cast<SCNotification *>(&scn)];
}

//----------------- Clipboard ----------------------------------------------------------------------

void ScintillaIOS::CopyToClipboard(const SelectionText &selectedText) {
	if (selectedText.LengthWithTerminator() == 0)
		return;
	const std::string text = selectedText.rectangular
		? std::string(selectedText.Data(), selectedText.Length())
		: std::string(selectedText.Data(), selectedText.Length());
	NSString *string = [[NSString alloc] initWithBytes: text.data() length: text.size()
						  encoding: selectedText.codePage == SC_CP_UTF8 ? NSUTF8StringEncoding : NSWindowsCP1252StringEncoding];
	if (string)
		UIPasteboard.generalPasteboard.string = string;
}

void ScintillaIOS::Copy() {
	if (!sel.Empty()) {
		SelectionText selectedText;
		CopySelectionRange(&selectedText);
		CopyToClipboard(selectedText);
	}
}

bool ScintillaIOS::CanPaste() {
	return Editor::CanPaste() && UIPasteboard.generalPasteboard.hasStrings;
}

void ScintillaIOS::Paste() {
	NSString *string = UIPasteboard.generalPasteboard.string;
	if (!string.length)
		return;
	const std::string utf8 = string.UTF8String ?: "";
	const std::string text = IsUnicodeMode() ? utf8 : EncodedFromUTF8(utf8);
	if (text.empty())
		return;	// nothing that can be pasted: the selection stays
	UndoGroup ug(pdoc);
	ClearSelection(multiPasteMode == MultiPaste::Each);
	InsertPasteShape(text.c_str(), text.length(), PasteShape::stream);
	EnsureCaretVisible();
	Redraw();
}

bool ScintillaIOS::HasSelection() {
	return !sel.Empty();
}

//----------------- Call tips ----------------------------------------------------------------------

void ScintillaIOS::CreateCallTipWindow(PRectangle rc) {
	SCICallTipView *tip = (__bridge SCICallTipView *)ct.wCallTip.GetID();
	if (!tip) {
		tip = [[SCICallTipView alloc] initWithFrame: PRectangleToNSRect(rc)];
		tip.owner = this;
		tip.callTip = &ct;
		tip.opaque = NO;
		SCIContentView *content = (__bridge SCIContentView *)wMain.GetID();
		[content.superview addSubview: tip];
		ct.wCallTip = (__bridge_retained WindowID)tip;
	} else {
		tip.frame = PRectangleToNSRect(rc);
	}
	[tip setNeedsDisplay];
}

//----------------- Encodings ----------------------------------------------------------------------

std::unique_ptr<CaseFolder> ScintillaIOS::CaseFolderForEncoding() {
	if (pdoc->dbcsCodePage == SC_CP_UTF8)
		return std::make_unique<CaseFolderUnicode>();
	const CFStringEncoding encoding = EncodingFromCharacterSet(IsUnicodeMode(), vs.styles[StyleDefault].characterSet);
	std::unique_ptr<CaseFolderTable> folder = std::make_unique<CaseFolderTable>();
	if (pdoc->dbcsCodePage == 0) {
		for (int i = 0x80; i < 0x100; i++) {
			char character[2] = "A";
			character[0] = static_cast<char>(i);
			CFStringRef cfs = CFStringFromString(character, 1, encoding);
			if (!cfs)
				continue;
			NSString *mapped = [(__bridge NSString *)cfs stringByFoldingWithOptions: NSCaseInsensitiveSearch
											   locale: NSLocale.currentLocale];
			const std::string encoded = EncodedBytesString((__bridge CFStringRef)mapped, encoding);
			if (encoded.length() == 1)
				folder->SetTranslation(character[0], encoded[0]);
			CFRelease(cfs);
		}
	}
	return folder;
}

std::string ScintillaIOS::CaseMapString(const std::string &s, CaseMapping caseMapping) {
	if (s.empty() || caseMapping == CaseMapping::same)
		return s;
	if (IsUnicodeMode()) {
		std::string mapped(s.length() * maxExpansionCaseConversion, 0);
		const size_t length = CaseConvertString(&mapped[0], mapped.length(), s.c_str(), s.length(),
							(caseMapping == CaseMapping::upper) ? CaseConversion::upper : CaseConversion::lower);
		mapped.resize(length);
		return mapped;
	}
	const CFStringEncoding encoding = EncodingFromCharacterSet(IsUnicodeMode(), vs.styles[StyleDefault].characterSet);
	CFStringRef cfs = CFStringFromString(s.c_str(), s.length(), encoding);
	if (!cfs)
		return s;
	NSString *mapped = caseMapping == CaseMapping::upper ? ((__bridge NSString *)cfs).uppercaseString
							     : ((__bridge NSString *)cfs).lowercaseString;
	std::string result = EncodedBytesString((__bridge CFStringRef)mapped, encoding);
	CFRelease(cfs);
	return result;
}

std::string ScintillaIOS::UTF8FromEncoded(std::string_view encoded) const {
	if (IsUnicodeMode())
		return std::string(encoded);
	const CFStringEncoding encoding = EncodingFromCharacterSet(IsUnicodeMode(), vs.styles[StyleDefault].characterSet);
	CFStringRef cfs = CFStringFromString(encoded.data(), encoded.length(), encoding);
	if (!cfs)
		return std::string();
	std::string utf8 = EncodedBytesString(cfs, kCFStringEncodingUTF8);
	CFRelease(cfs);
	return utf8;
}

std::string ScintillaIOS::EncodedFromUTF8(std::string_view utf8) const {
	if (IsUnicodeMode())
		return std::string(utf8);
	const CFStringEncoding encoding = EncodingFromCharacterSet(IsUnicodeMode(), vs.styles[StyleDefault].characterSet);
	CFStringRef cfs = CFStringFromString(utf8.data(), utf8.length(), kCFStringEncodingUTF8);
	if (!cfs)
		return std::string();
	std::string encoded = EncodedBytesString(cfs, encoding);
	CFRelease(cfs);
	return encoded;
}

Sci::Position ScintillaIOS::TargetAsUTF8(char *text) const {
	const std::string s = UTF8FromEncoded(RangeText(targetRange.start.Position(), targetRange.end.Position()));
	if (text)
		memcpy(text, s.data(), s.length());
	return s.length();
}

Sci::Position ScintillaIOS::EncodedFromUTF8(const char *utf8, char *encoded) const {
	const std::string s = EncodedFromUTF8(std::string_view(utf8, strlen(utf8)));
	if (encoded)
		memcpy(encoded, s.data(), s.length());
	return s.length();
}

//----------------- Input --------------------------------------------------------------------------

ptrdiff_t ScintillaIOS::InsertText(NSString *input, CharacterSource charSource) {
	if (input.length == 0)
		return 0;
	if (IsUnicodeMode()) {
		// Characters outside the BMP are two NSString elements: go through UTF-8 and its lead bytes.
		const std::string encoded = EncodedBytesString((__bridge CFStringRef)input, kCFStringEncodingUTF8);
		std::string_view sv = encoded;
		while (!sv.empty()) {
			const unsigned int bytesInCharacter = UTF8BytesOfLead[static_cast<unsigned char>(sv[0])];
			InsertCharacter(sv.substr(0, bytesInCharacter), charSource);
			sv.remove_prefix(bytesInCharacter);
		}
		return encoded.length();
	}
	const CFStringEncoding encoding = EncodingFromCharacterSet(IsUnicodeMode(), vs.styles[StyleDefault].characterSet);
	ptrdiff_t inserted = 0;
	for (NSUInteger i = 0; i < input.length; i++) {
		NSString *character = [input substringWithRange: NSMakeRange(i, 1)];
		const std::string encoded = EncodedBytesString((__bridge CFStringRef)character, encoding);
		inserted += encoded.length();
		InsertCharacter(encoded, charSource);
	}
	return inserted;
}

bool ScintillaIOS::KeyDown(Keys key, KeyMod modifiers) {
	bool consumed = false;
	const bool handled = KeyDownWithModifiers(key, modifiers, &consumed);
	return handled || consumed;
}

void ScintillaIOS::DeleteBackward() {
	KeyDownWithModifiers(Keys::Back, KeyMod::Norm, nullptr);
}

void ScintillaIOS::TouchDown(CGPoint pt, NSTimeInterval time, KeyMod modifiers) {
	ButtonDownWithModifiers(Point(pt.x, pt.y), static_cast<unsigned int>(time * 1000), modifiers);
}

void ScintillaIOS::TouchMove(CGPoint pt, NSTimeInterval time, KeyMod modifiers) {
	ButtonMoveWithModifiers(Point(pt.x, pt.y), static_cast<unsigned int>(time * 1000), modifiers);
}

void ScintillaIOS::TouchUp(CGPoint pt, NSTimeInterval time, KeyMod modifiers) {
	ButtonUpWithModifiers(Point(pt.x, pt.y), static_cast<unsigned int>(time * 1000), modifiers);
}

void ScintillaIOS::SetFirstResponder(bool on) {
	firstResponder = on;
	SetFocusState(on);
}

CGPoint ScintillaIOS::CaretPoint() {
	const Point pt = LocationFromPosition(sel.MainCaret());
	return CGPointMake(pt.x, pt.y + vs.lineHeight);
}

//----------------- ScintillaView ------------------------------------------------------------------

@implementation ScintillaView {
	ScintillaIOS *sci;
	SCIContentView *content;
	UIScrollView *scroller;
	UIEditMenuInteraction *editMenu;
}

- (instancetype) initWithFrame: (CGRect) frame {
	if ((self = [super initWithFrame: frame])) {
		scroller = [[UIScrollView alloc] initWithFrame: self.bounds];
		scroller.autoresizingMask = UIViewAutoresizingFlexibleWidth | UIViewAutoresizingFlexibleHeight;
		scroller.delegate = self;
		scroller.alwaysBounceVertical = YES;
		scroller.directionalLockEnabled = YES;
		scroller.contentInsetAdjustmentBehavior = UIScrollViewContentInsetAdjustmentNever;
		scroller.keyboardDismissMode = UIScrollViewKeyboardDismissModeNone;
		[self addSubview: scroller];

		content = [[SCIContentView alloc] initWithFrame: self.bounds];
		[scroller addSubview: content];

		sci = new ScintillaIOS(self, content);
		content.owner = sci;

		UITapGestureRecognizer *tap = [[UITapGestureRecognizer alloc] initWithTarget: self action: @selector(tapped:)];
		[scroller addGestureRecognizer: tap];
		UILongPressGestureRecognizer *press = [[UILongPressGestureRecognizer alloc] initWithTarget: self action: @selector(pressed:)];
		press.minimumPressDuration = 0.35;
		[scroller addGestureRecognizer: press];
		editMenu = [[UIEditMenuInteraction alloc] initWithDelegate: self];
		[self addInteraction: editMenu];
		_editable = YES;
		_showsKeyboard = YES;
	}
	return self;
}

- (void) dealloc {
	if (sci) {
		content.owner = nullptr;
		sci->Finalise();
		delete sci;
		sci = nullptr;
	}
}

- (UIView *) contentView {
	return content;
}

- (UIScrollView *) scrollView {
	return scroller;
}

- (void) layoutSubviews {
	[super layoutSubviews];
	sci->Resize();
}

- (void) scrollViewDidScroll: (UIScrollView *) scrollView {
	sci->UpdateForScroll();
}

- (sptr_t) message: (unsigned int) message wParam: (uptr_t) wParam lParam: (sptr_t) lParam {
	// Theme fonts iOS does not have (DejaVu Sans Mono, Consolas, Courier New's Windows
	// cousins…) would fall back to a proportional font: code fonts become Menlo instead.
	if (message == SCI_STYLESETFONT && lParam) {
		NSString *name = [ScintillaView availableFontFamily: @(reinterpret_cast<const char *>(lParam))];
		return sci->WndProc(Message::StyleSetFont, wParam, reinterpret_cast<sptr_t>(name.UTF8String));
	}
	return sci->WndProc(static_cast<Message>(message), wParam, lParam);
}

+ (NSString *) availableFontFamily: (NSString *) name {
	if (name.length == 0 || [UIFont fontNamesForFamilyName: name].count > 0 || [UIFont fontWithName: name size: 12])
		return name;
	return @"Menlo";
}


- (NSString *) string {
	const sptr_t length = [self message: SCI_GETLENGTH wParam: 0 lParam: 0];
	std::string buffer(length + 1, '\0');
	[self message: SCI_GETTEXT wParam: length + 1 lParam: reinterpret_cast<sptr_t>(buffer.data())];
	buffer.resize(length);
	return [[NSString alloc] initWithBytes: buffer.data() length: buffer.size() encoding: NSUTF8StringEncoding] ?: @"";
}

- (void) setString: (NSString *) string {
	[self message: SCI_SETTEXT wParam: 0 lParam: reinterpret_cast<sptr_t>(string.UTF8String)];
}

- (void) setEditable: (BOOL) editable {
	_editable = editable;
	[self message: SCI_SETREADONLY wParam: editable ? 0 : 1 lParam: 0];
}

- (void) focus {
	[self becomeFirstResponder];
}

//----------------- Responder and text input -------------------------------------------------------

- (BOOL) canBecomeFirstResponder {
	return YES;
}

// An empty input view keeps the software keyboard away when showsKeyboard is NO.
- (UIView *) inputView {
	if (_showsKeyboard)
		return nil;
	static UIView *none;
	if (!none)
		none = [[UIView alloc] initWithFrame: CGRectZero];
	return none;
}

- (BOOL) becomeFirstResponder {
	const BOOL became = [super becomeFirstResponder];
	if (became)
		sci->SetFirstResponder(true);
	return became;
}

- (BOOL) resignFirstResponder {
	const BOOL resigned = [super resignFirstResponder];
	if (resigned)
		sci->SetFirstResponder(false);
	return resigned;
}

- (BOOL) hasText {
	return [self message: SCI_GETLENGTH wParam: 0 lParam: 0] > 0;
}

- (void) insertText: (NSString *) text {
	// Return and Tab are commands (the document's line ending; indenting a selection), not characters.
	if ([text isEqualToString: @"\n"] || [text isEqualToString: @"\r"])
		sci->KeyDown(Keys::Return, KeyMod::Norm);
	else if ([text isEqualToString: @"\t"])
		sci->KeyDown(Keys::Tab, KeyMod::Norm);
	else
		sci->InsertText(text, CharacterSource::DirectInput);
}

- (void) deleteBackward {
	sci->DeleteBackward();
}

// A code editor: no autocorrection, capitals, smart quotes or dashes.
- (UITextAutocorrectionType) autocorrectionType { return UITextAutocorrectionTypeNo; }
- (UITextAutocapitalizationType) autocapitalizationType { return UITextAutocapitalizationTypeNone; }
- (UITextSpellCheckingType) spellCheckingType { return UITextSpellCheckingTypeNo; }
- (UITextSmartQuotesType) smartQuotesType { return UITextSmartQuotesTypeNo; }
- (UITextSmartDashesType) smartDashesType { return UITextSmartDashesTypeNo; }
- (UITextSmartInsertDeleteType) smartInsertDeleteType { return UITextSmartInsertDeleteTypeNo; }
- (UIKeyboardType) keyboardType { return UIKeyboardTypeDefault; }
- (UITextInlinePredictionType) inlinePredictionType { return UITextInlinePredictionTypeNo; }

static KeyMod ModifiersFrom(UIKeyModifierFlags flags) {
	return ((flags & UIKeyModifierShift) ? KeyMod::Shift : KeyMod::Norm) |
	       ((flags & UIKeyModifierCommand) ? KeyMod::Ctrl : KeyMod::Norm) |
	       ((flags & UIKeyModifierAlternate) ? KeyMod::Alt : KeyMod::Norm) |
	       ((flags & UIKeyModifierControl) ? KeyMod::Meta : KeyMod::Norm);
}

/// The hardware keys that are commands rather than text; nullopt for the rest.
static std::optional<Keys> CommandKey(UIKey *key) {
	switch (key.keyCode) {
	case UIKeyboardHIDUsageKeyboardDownArrow: return Keys::Down;
	case UIKeyboardHIDUsageKeyboardUpArrow: return Keys::Up;
	case UIKeyboardHIDUsageKeyboardLeftArrow: return Keys::Left;
	case UIKeyboardHIDUsageKeyboardRightArrow: return Keys::Right;
	case UIKeyboardHIDUsageKeyboardHome: return Keys::Home;
	case UIKeyboardHIDUsageKeyboardEnd: return Keys::End;
	case UIKeyboardHIDUsageKeyboardPageUp: return Keys::Prior;
	case UIKeyboardHIDUsageKeyboardPageDown: return Keys::Next;
	case UIKeyboardHIDUsageKeyboardDeleteForward: return Keys::Delete;
	case UIKeyboardHIDUsageKeyboardEscape: return Keys::Escape;
	case UIKeyboardHIDUsageKeyboardTab:
		// Plain Tab arrives as text; Shift-Tab (back tab) only here.
		return (key.modifierFlags & UIKeyModifierShift) ? std::optional<Keys>(Keys::Tab) : std::nullopt;
	case UIKeyboardHIDUsageKeyboardDeleteOrBackspace:
		// Option/Command-Backspace delete a word or the line start; plain Backspace is deleteBackward.
		return (key.modifierFlags & (UIKeyModifierAlternate | UIKeyModifierCommand)) ? std::optional<Keys>(Keys::Back) : std::nullopt;
	default: return std::nullopt;
	}
}

- (void) pressesBegan: (NSSet<UIPress *> *) presses withEvent: (UIPressesEvent *) event {
	bool handledAll = true;
	for (UIPress *press in presses) {
		const std::optional<Keys> key = press.key ? CommandKey(press.key) : std::nullopt;
		if (key && [self isFirstResponder])
			sci->KeyDown(*key, ModifiersFrom(press.key.modifierFlags));
		else
			handledAll = false;
	}
	if (!handledAll)
		[super pressesBegan: presses withEvent: event];
}

//----------------- Touch --------------------------------------------------------------------------

- (CGPoint) pointInContent: (UIGestureRecognizer *) recognizer {
	return [recognizer locationInView: content];
}

- (void) tapped: (UITapGestureRecognizer *) recognizer {
	if (recognizer.state != UIGestureRecognizerStateEnded)
		return;
	const CGPoint pt = [self pointInContent: recognizer];
	const NSTimeInterval time = NSProcessInfo.processInfo.systemUptime;
	const KeyMod modifiers = ModifiersFrom(recognizer.modifierFlags);
	sci->TouchDown(pt, time, modifiers);
	sci->TouchUp(pt, time, modifiers);
	if (![self isFirstResponder])
		[self becomeFirstResponder];
}

- (void) pressed: (UILongPressGestureRecognizer *) recognizer {
	const CGPoint pt = [self pointInContent: recognizer];
	const NSTimeInterval time = NSProcessInfo.processInfo.systemUptime;
	switch (recognizer.state) {
	case UIGestureRecognizerStateBegan:
		// A long press selects the word under the finger; dragging then extends by words.
		sci->TouchDown(pt, time, KeyMod::Norm);
		sci->TouchUp(pt, time, KeyMod::Norm);
		sci->TouchDown(pt, time, KeyMod::Norm);
		break;
	case UIGestureRecognizerStateChanged:
		sci->TouchMove(pt, time, KeyMod::Norm);
		break;
	case UIGestureRecognizerStateEnded:
		sci->TouchUp(pt, time, KeyMod::Norm);
		if (![self isFirstResponder])
			[self becomeFirstResponder];
		[self showEditMenuAt: [recognizer locationInView: self]];
		break;
	case UIGestureRecognizerStateCancelled:
	case UIGestureRecognizerStateFailed:
		sci->TouchUp(pt, time, KeyMod::Norm);
		break;
	default:
		break;
	}
}

//----------------- Edit menu ----------------------------------------------------------------------

- (void) showEditMenuAt: (CGPoint) point {
	UIEditMenuConfiguration *configuration = [UIEditMenuConfiguration configurationWithIdentifier: nil sourcePoint: point];
	[editMenu presentEditMenuWithConfiguration: configuration];
}

- (BOOL) canPerformAction: (SEL) action withSender: (id) sender {
	if (action == @selector(copy:))
		return sci->HasSelection();
	if (action == @selector(cut:))
		return sci->HasSelection() && !sci->IsReadOnly();
	if (action == @selector(paste:))
		return !sci->IsReadOnly() && UIPasteboard.generalPasteboard.hasStrings;
	if (action == @selector(selectAll:))
		return [self hasText];
	if (action == @selector(undo:))
		return sci->CanUndo();
	if (action == @selector(redo:))
		return sci->CanRedo();
	return [super canPerformAction: action withSender: sender];
}

- (void) copy: (id) sender { sci->Copy(); }
- (void) cut: (id) sender { sci->Cut(); }
- (void) paste: (id) sender { sci->Paste(); }
- (void) selectAll: (id) sender { sci->SelectAll(); }
- (void) undo: (id) sender { sci->Undo(); }
- (void) redo: (id) sender { sci->Redo(); }

@end
