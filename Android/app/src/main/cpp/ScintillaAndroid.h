/**
 * ScintillaAndroid (MAC-107): the Android subclass of ScintillaBase, the counterpart of
 * ScintillaCocoa and iOS's ScintillaIOS. ScintillaView.kt owns one and calls it on the main thread.
 *
 * Copyright 2026 Shmilovitz. Derived from Scintilla's ScintillaCocoa and ScintillaGTK (dual licensed
 * under LGPL v2.1 and the Scintilla license).
 */
#ifndef INKPAD_SCINTILLA_ANDROID_H
#define INKPAD_SCINTILLA_ANDROID_H

#include "PlatAndroid.h"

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

namespace Scintilla::Internal {

class ScintillaAndroid final : public ScintillaBase, private Overlays {
	/// The Kotlin view, weakly: it owns this object.
	jweak kotlinView = nullptr;
	AndroidWindow mainWindow;
	AndroidWindow callTipWindow;
	ListBoxAndroid *listBox = nullptr;
	bool running[static_cast<size_t>(TickReason::platform) + 1] = {};
	bool capturedMouse = false;
	/// True while a frame is drawn: the canvas then reaches one line below the visible area (see Draw).
	bool drawing = false;
	/// How far the top line is scrolled off the canvas. Scintilla scrolls by whole lines only.
	XYPOSITION partOfTopLine = 0;
	/// What an input method is composing: tentative text in the document until it is committed.
	std::string composing;
	/// Text an input method marked for replacement by the next thing it composes or commits.
	std::optional<std::pair<Sci::Position, Sci::Position>> marked;

	template <typename... Args>
	void CallView(jmethodID method, Args... args) const;
	void Initialise() override {}
	void InvalidateOverlays() override;
	void SetListBox(ListBoxAndroid *list) override { listBox = list; }
	void InsertCharacters(std::string_view utf8, Scintilla::CharacterSource source);
	void DrawImeUnderline(size_t bytes);
	void SelectMarked();
	void RecordReplacedByNothing();
	void PaintCallTip(jobject canvas, Surface &surface);
	/// Shows the whole top line when the caret is on it.
	void SettleTopLine();

protected:
	PRectangle GetClientRectangle() const override;
	void ScrollText(Sci::Line) override { Redraw(); }
	std::unique_ptr<CaseFolder> CaseFolderForEncoding() override;
	std::string CaseMapString(const std::string &s, CaseMapping caseMapping) override;

public:
	explicit ScintillaAndroid(jobject view);
	~ScintillaAndroid() override;
	void Finalise() override;

	sptr_t WndProc(Scintilla::Message iMessage, uptr_t wParam, sptr_t lParam) override;
	/// What SCI_GETSTATUS answers after a call that failed.
	void SetError(Scintilla::Status status) noexcept { errorStatus = status; }
	sptr_t DefWndProc(Scintilla::Message, uptr_t, sptr_t) override { return 0; }

	// Timers and idle work, run by the view's Handler.
	void TickFor(TickReason reason) override;
	void Tick(int reason);
	bool FineTickerRunning(TickReason reason) override { return running[static_cast<size_t>(reason)]; }
	void FineTickerStart(TickReason reason, int millis, int tolerance) override;
	void FineTickerCancel(TickReason reason) override;
	bool SetIdle(bool on) override;
	/// One slice of idle work; false when there is none left.
	bool RunIdle();

	// Size and scrolling. The view scrolls smoothly and asks for a position in its own units.
	void Resize(XYPOSITION width, XYPOSITION height);
	void SetVerticalScrollPos() override;
	void SetHorizontalScrollPos() override;
	bool ModifyScrollBars(Sci::Line nMax, Sci::Line nPage) override;
	void ScrollTo(XYPOSITION x, XYPOSITION y);
	struct ScrollState { XYPOSITION x, y, maxX, maxY, width, height; };
	ScrollState Scroll();
	XYPOSITION PartOfTopLine() const noexcept { return partOfTopLine; }

	void Draw(jobject canvas);

	void NotifyChange() override {}
	void NotifyParent(Scintilla::NotificationData scn) override;

	void CopyToClipboard(const SelectionText &selectedText) override;
	void Copy() override;
	bool CanPaste() override;
	void Paste() override;
	void PasteText(const std::string &utf8);
	void ClaimSelection() override {}

	void CreateCallTipWindow(PRectangle rc) override;
	void AddToPopUp(const char *, int, bool) override {}
	void SetMouseCapture(bool on) override { capturedMouse = on; }
	bool HaveMouseCapture() override { return capturedMouse; }

	std::string UTF8FromEncoded(std::string_view encoded) const override;
	std::string EncodedFromUTF8(std::string_view utf8) const override;

	// Input from the view; points are in its units, from its top left corner.
	void InsertText(const std::string &utf8);
	bool KeyDown(int key, int modifiers);
	enum class Touch { down, move, up };
	void TouchEvent(Touch what, Point pt, unsigned int millis, int modifiers);
	void SetFocus(bool on);

	// The input method (composition in place, as ScintillaGTK's inline one).
	void Compose(const std::string &utf8);
	void Commit(const std::string &utf8);
	void FinishComposing();
	void MarkForReplacement(Sci::Position start, Sci::Position end);
	/// The composed text's length, before the caret; 0 when nothing is composed.
	size_t ComposingLength() const noexcept { return composing.size(); }
};

}

#endif
