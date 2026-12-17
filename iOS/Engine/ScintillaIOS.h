/**
 * ScintillaIOS (MAC-100): the UIKit subclass of ScintillaBase, the iOS counterpart of the Cocoa
 * backend's ScintillaCocoa. Private to iOS/Engine (Objective-C++).
 *
 * Copyright 2026 Shmilovitz. Derived from Scintilla's ScintillaCocoa (Mike Lischke, Sun Microsystems;
 * dual licensed under LGPL v2.1 and the Scintilla license).
 */
#ifndef SCINTILLA_IOS_H
#define SCINTILLA_IOS_H

#include <cstddef>
#include <cstdlib>
#include <cstdint>
#include <cstring>
#include <cmath>
#include <stdexcept>
#include <string>
#include <string_view>
#include <vector>
#include <map>
#include <set>
#include <optional>
#include <algorithm>
#include <memory>

#import "IOSCocoaShim.h"

#include "ScintillaTypes.h"
#include "ScintillaMessages.h"
#include "ScintillaStructures.h"
#include "ILoader.h"
#include "ILexer.h"
#include "Debugging.h"
#include "Geometry.h"
#include "Platform.h"
#include "CharacterCategoryMap.h"
#include "Position.h"
#include "UniqueString.h"
#include "SplitVector.h"
#include "Partitioning.h"
#include "RunStyles.h"
#include "ContractionState.h"
#include "CellBuffer.h"
#include "CallTip.h"
#include "KeyMap.h"
#include "Indicator.h"
#include "LineMarker.h"
#include "Style.h"
#include "ViewStyle.h"
#include "CharClassify.h"
#include "Decoration.h"
#include "CaseFolder.h"
#include "Document.h"
#include "CaseConvert.h"
#include "UniConversion.h"
#include "DBCS.h"
#include "Selection.h"
#include "PositionCache.h"
#include "EditModel.h"
#include "MarginView.h"
#include "EditView.h"
#include "Editor.h"
#include "AutoComplete.h"
#include "ScintillaBase.h"

#import "ScintillaView.h"

@class SCIContentView;
@class SCITimerTarget;

namespace Scintilla::Internal {

/// The graphics context UIKit set up for the current drawRect: call.
CGContextRef CGContextCurrent();

class ScintillaIOS : public ScintillaBase {
	__weak ScintillaView *sciView;
	SCITimerTarget *timerTarget;
	NSTimer *timers[static_cast<size_t>(TickReason::platform) + 1] = {};
	NSTimer *idleTimer = nil;
	bool capturedMouse = false;
	bool firstResponder = false;
	/// Set while this class moves the scroll view, so its scroll callback does not move Scintilla back.
	bool settingScroll = false;

	void Initialise() override {}
	Sci::Position TargetAsUTF8(char *text) const;
	Sci::Position EncodedFromUTF8(const char *utf8, char *encoded) const;

protected:
	PRectangle GetClientRectangle() const override;
	void Redraw() override;
	void RedrawRect(PRectangle rc) override;
	void ScrollText(Sci::Line linesToMove) override;
	std::unique_ptr<CaseFolder> CaseFolderForEncoding() override;
	std::string CaseMapString(const std::string &s, CaseMapping caseMapping) override;

public:
	ScintillaIOS(ScintillaView *view, SCIContentView *content);
	ScintillaIOS(const ScintillaIOS &) = delete;
	ScintillaIOS &operator=(const ScintillaIOS &) = delete;
	~ScintillaIOS() override;
	void Finalise() override;

	sptr_t WndProc(Scintilla::Message iMessage, uptr_t wParam, sptr_t lParam) override;
	sptr_t DefWndProc(Scintilla::Message iMessage, uptr_t wParam, sptr_t lParam) override;
	static sptr_t DirectFunction(sptr_t ptr, unsigned int iMessage, uptr_t wParam, sptr_t lParam);
	static sptr_t DirectStatusFunction(sptr_t ptr, unsigned int iMessage, uptr_t wParam, sptr_t lParam, int *pStatus);

	// Timers and idle work.
	void TickFor(TickReason reason) override;
	bool FineTickerRunning(TickReason reason) override;
	void FineTickerStart(TickReason reason, int millis, int tolerance) override;
	void FineTickerCancel(TickReason reason) override;
	bool SetIdle(bool on) override;
	void TimerFired(NSTimer *timer);
	void IdleTimerFired();

	// Scrolling: the scroll view mirrors topLine and xOffset.
	void SetVerticalScrollPos() override;
	void SetHorizontalScrollPos() override;
	bool ModifyScrollBars(Sci::Line nMax, Sci::Line nPage) override;
	void UpdateForScroll();
	void Resize();
	void PlaceContentView();

	// Painting.
	bool Draw(CGRect rect, CGContextRef gc);

	// Notifications.
	void NotifyChange() override;
	void NotifyParent(Scintilla::NotificationData scn) override;

	// Clipboard.
	void CopyToClipboard(const SelectionText &selectedText) override;
	void Copy() override;
	bool CanPaste() override;
	void Paste() override;
	void ClaimSelection() override {}
	bool HasSelection();

	// Call tips and the context menu (the edit menu is the view's).
	void CreateCallTipWindow(PRectangle rc) override;
	void AddToPopUp(const char *, int, bool) override {}

	void SetMouseCapture(bool on) override { capturedMouse = on; }
	bool HaveMouseCapture() override { return capturedMouse; }

	std::string UTF8FromEncoded(std::string_view encoded) const override;
	std::string EncodedFromUTF8(std::string_view utf8) const override;

	// Input from the view.
	ptrdiff_t InsertText(NSString *input, Scintilla::CharacterSource charSource);
	bool KeyDown(Scintilla::Keys key, Scintilla::KeyMod modifiers);
	void TouchDown(CGPoint pt, NSTimeInterval time, Scintilla::KeyMod modifiers);
	void TouchMove(CGPoint pt, NSTimeInterval time, Scintilla::KeyMod modifiers);
	void TouchUp(CGPoint pt, NSTimeInterval time, Scintilla::KeyMod modifiers);
	void DeleteBackward();
	void SelectAll() override { Editor::SelectAll(); }
	void Cut() override { ScintillaBase::Cut(); }
	void Undo() override { Editor::Undo(); }
	void Redo() override { Editor::Redo(); }
	bool CanUndo() { return pdoc->CanUndo(); }
	bool CanRedo() { return pdoc->CanRedo(); }
	bool IsReadOnly() { return pdoc->IsReadOnly(); }
	void SetFirstResponder(bool on);
	/// Where the main caret is, in the view's coordinates (for the edit menu).
	CGPoint CaretPoint();
	int LineHeight() const { return vs.lineHeight; }
};

}

#endif
