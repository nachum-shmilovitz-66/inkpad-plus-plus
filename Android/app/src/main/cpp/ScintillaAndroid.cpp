#include "ScintillaAndroid.h"

using namespace Scintilla;
using namespace Scintilla::Internal;
using inkpad::ClearException;
using inkpad::Env;
using inkpad::Local;
using inkpad::ViewMethods;

ScintillaAndroid::ScintillaAndroid(jobject view_) {
	kotlinView = Env()->NewWeakGlobalRef(view_);
	mainWindow.owner = this;
	mainWindow.visible = true;
	callTipWindow.owner = this;
	wMain = static_cast<WindowID>(&mainWindow);
	vs.marginInside = true;   // margins are drawn by Scintilla in the same canvas, as on GTK
	imeInteraction = IMEInteraction::Inline;
	view.bufferedDraw = false;   // the canvas buffers
	WndProc(Message::SetCodePage, CpUtf8, 0);
}

ScintillaAndroid::~ScintillaAndroid() {
	Env()->DeleteWeakGlobalRef(kotlinView);
}

void ScintillaAndroid::Finalise() {
	AutoCompleteCancel();
	ct.CallTipCancel();
	for (size_t reason = 0; reason < std::size(running); reason++)
		FineTickerCancel(static_cast<TickReason>(reason));
	SetIdle(false);
	ScintillaBase::Finalise();
}

template <typename... Args>
void ScintillaAndroid::CallView(jmethodID method, Args... args) const {
	JNIEnv *env = Env();
	Local<jobject> strong(env, env->NewLocalRef(kotlinView));
	if (!strong)
		return;
	env->CallVoidMethod(strong.get(), method, args...);
	ClearException(env);
}

void ScintillaAndroid::InvalidateOverlays() {
	CallView(ViewMethods().invalidate);
}

sptr_t ScintillaAndroid::WndProc(Message iMessage, uptr_t wParam, sptr_t lParam) {
	try {
		switch (iMessage) {
		case Message::GetDirectFunction:
		case Message::GetDirectStatusFunction:
		case Message::GetDirectPointer:
			return 0;   // the view is the only way in
		case Message::SetIMEInteraction:
			return 0;   // only inline IME, as on the Mac
		case Message::GrabFocus:
			CallView(ViewMethods().focus);
			return 0;
		case Message::SetBufferedDraw:
			return 0;
		case Message::GetAccessibility:
			return static_cast<sptr_t>(Accessibility::Disabled);
		case Message::InsertText:
			// Scintilla does not check the position, which a hand-edited macro can carry; -1 is the caret's.
			if (static_cast<Sci::Position>(wParam) < -1 || static_cast<Sci::Position>(wParam) > pdoc->Length())
				return 0;
			return ScintillaBase::WndProc(iMessage, wParam, lParam);
		case Message::TargetAsUTF8: {
			const std::string s = UTF8FromEncoded(RangeText(targetRange.start.Position(), targetRange.end.Position()));
			if (lParam)
				memcpy(CharPtrFromSPtr(lParam), s.data(), s.length());
			return s.length();
		}
		case Message::EncodedFromUTF8: {
			const char *utf8 = ConstCharPtrFromUPtr(wParam);
			const std::string s = EncodedFromUTF8(lengthForEncode >= 0 ? std::string_view(utf8, lengthForEncode) : std::string_view(utf8));
			if (lParam)
				memcpy(CharPtrFromSPtr(lParam), s.data(), s.length());
			return s.length();
		}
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

//----------------- Timers -------------------------------------------------------------------------

void ScintillaAndroid::TickFor(TickReason reason) {
	if (reason != TickReason::platform && running[static_cast<size_t>(reason)])
		Editor::TickFor(reason);
}

void ScintillaAndroid::Tick(int reason) {
	if (reason >= 0 && reason < static_cast<int>(TickReason::platform))
		TickFor(static_cast<TickReason>(reason));
}

void ScintillaAndroid::FineTickerStart(TickReason reason, int millis, int) {
	running[static_cast<size_t>(reason)] = true;
	CallView(ViewMethods().startTimer, static_cast<jint>(reason), static_cast<jint>(millis));
}

void ScintillaAndroid::FineTickerCancel(TickReason reason) {
	if (!running[static_cast<size_t>(reason)])
		return;
	running[static_cast<size_t>(reason)] = false;
	CallView(ViewMethods().cancelTimer, static_cast<jint>(reason));
}

bool ScintillaAndroid::SetIdle(bool on) {
	if (idler.state != on) {
		idler.state = on;
		CallView(ViewMethods().setIdle, static_cast<jboolean>(on));
	}
	return true;
}

bool ScintillaAndroid::RunIdle() {
	if (!idler.state)
		return false;
	if (!Idle())
		SetIdle(false);
	return idler.state;
}

//----------------- Size, scrolling and painting ----------------------------------------------------

PRectangle ScintillaAndroid::GetClientRectangle() const {
	PRectangle rc = mainWindow.rc;
	if (drawing)
		rc.bottom += vs.lineHeight;
	return rc;
}

void ScintillaAndroid::Resize(XYPOSITION width, XYPOSITION height) {
	mainWindow.rc = PRectangle(0, 0, width, height);
	ChangeSize();
	SetScrollBars();
	Redraw();
}

void ScintillaAndroid::SetVerticalScrollPos() {
	// Scintilla moved the top line itself: it starts at the top edge again.
	partOfTopLine = 0;
	Redraw();
}

void ScintillaAndroid::SetHorizontalScrollPos() {
	xOffset = std::clamp(xOffset, 0, std::max(0, scrollWidth - static_cast<int>(GetTextRectangle().Width())));
	Redraw();
}

bool ScintillaAndroid::ModifyScrollBars(Sci::Line, Sci::Line) {
	return false;   // the view asks for the ranges when it needs them (Scroll)
}

ScintillaAndroid::ScrollState ScintillaAndroid::Scroll() {
	const XYPOSITION lineHeight = std::max(vs.lineHeight, 1);
	const PRectangle rc = mainWindow.rc;
	const XYPOSITION lines = static_cast<XYPOSITION>(std::max<Sci::Line>(pcs->LinesDisplayed(), 1));
	// Past the end the last line may reach the top, unless "end at last line" is set.
	const XYPOSITION maxY = endAtLastLine ? std::max<XYPOSITION>(0, lines * lineHeight - rc.Height()) : (lines - 1) * lineHeight;
	const XYPOSITION maxX = Wrapping() ? 0 : std::max<XYPOSITION>(0, scrollWidth - GetTextRectangle().Width());
	return {static_cast<XYPOSITION>(xOffset), topLine * lineHeight + partOfTopLine, maxX, maxY, rc.Width(), rc.Height()};
}

void ScintillaAndroid::ScrollTo(XYPOSITION x, XYPOSITION y) {
	const ScrollState now = Scroll();
	const XYPOSITION lineHeight = std::max(vs.lineHeight, 1);
	const XYPOSITION newY = std::clamp<XYPOSITION>(y, 0, now.maxY);
	const int newX = static_cast<int>(std::clamp<XYPOSITION>(x, 0, now.maxX));
	const Sci::Line newTop = static_cast<Sci::Line>(newY / lineHeight);
	const bool moved = newX != xOffset || newTop != topLine;
	xOffset = newX;
	if (newTop != topLine) {
		SetTopLine(newTop);
		ContainerNeedsUpdate(Update::VScroll);
	}
	partOfTopLine = newY - static_cast<XYPOSITION>(newTop) * lineHeight;
	Redraw();
	if (moved)
		NotifyUpdateUI();
}

void ScintillaAndroid::SettleTopLine() {
	if (partOfTopLine > 0 && pcs->DisplayFromDoc(pdoc->SciLineFromPosition(sel.MainCaret())) <= topLine) {
		partOfTopLine = 0;
		Redraw();
	}
}

void ScintillaAndroid::Draw(jobject canvas) {
	// The canvas is already moved up by partOfTopLine, so one line more than the visible area is
	// painted to cover the bottom. Everything is painted each time: with the layouts cached that is
	// cheap, and Android's hardware canvas keeps nothing from the last frame.
	drawing = true;
	const PRectangle rc = GetClientRectangle();
	try {
		RefreshStyleData();
		const Sci::Position posAfterArea = PositionAfterArea(rc);
		const Sci::Position posAfterMax = PositionAfterMaxStyling(posAfterArea, true);
		pdoc->StyleToAdjustingLineDuration(posAfterMax);
		StartIdleStyling(posAfterMax < posAfterArea);

		paintState = PaintState::painting;
		rcPaint = rc;
		paintingAllText = true;
		std::unique_ptr<Surface> surface(Surface::Allocate(Technology::Default));
		surface->Init(canvas, wMain.GetID());
		Paint(surface.get(), rc);

		if (ct.inCallTipMode && callTipWindow.visible)
			PaintCallTip(canvas, *surface);
		if (listBox && listBox->Showing())
			listBox->Paint(*surface);
		surface->Release();
	} catch (std::bad_alloc &) {
		errorStatus = Status::BadAlloc;
	} catch (...) {
		errorStatus = Status::Failure;
	}
	paintState = PaintState::notPainting;
	drawing = false;
}

void ScintillaAndroid::PaintCallTip(jobject canvas, Surface &surface) {
	// The tip paints itself from (0, 0) of what it takes for its own window.
	const PRectangle rc = callTipWindow.rc;
	JNIEnv *env = Env();
	env->CallStaticVoidMethod(inkpad::CanvasMethods().cls, inkpad::CanvasMethods().window, canvas, static_cast<jfloat>(rc.left),
				  static_cast<jfloat>(rc.top), static_cast<jfloat>(rc.right), static_cast<jfloat>(rc.bottom));
	if (ClearException(env))
		return;
	ct.PaintCT(&surface);
	env->CallStaticVoidMethod(inkpad::CanvasMethods().cls, inkpad::CanvasMethods().restore, canvas);
	ClearException(env);
}

//----------------- Notifications ------------------------------------------------------------------

void ScintillaAndroid::NotifyParent(NotificationData scn) {
	switch (scn.nmhdr.code) {
	case Notification::Painted:
	case Notification::StyleNeeded:
		return;   // every frame, and nobody listens
	default:
		break;
	}
	// The macro recorder needs the text of the messages that carry one: the pointer is gone when it looks.
	JNIEnv *env = Env();
	jbyteArray recordedText = nullptr;
	if (scn.nmhdr.code == Notification::MacroRecord && scn.lParam) {
		const char *recorded = reinterpret_cast<const char *>(scn.lParam);
		switch (scn.message) {
		case Message::AddText:
		case Message::AppendText:
			recordedText = inkpad::NewBytes(env, std::string_view(recorded, scn.wParam));
			break;
		case Message::SetText:
		case Message::ReplaceSel:
		case Message::ReplaceTarget:
		case Message::ReplaceTargetRE:
		case Message::SearchInTarget:
		case Message::InsertText:
		case Message::SearchNext:
		case Message::SearchPrev:
			recordedText = inkpad::NewBytes(env, std::string_view(recorded));
			break;
		default:
			break;
		}
	}
	const Local<jbyteArray> text(env, recordedText);
	CallView(ViewMethods().notify, static_cast<jint>(scn.nmhdr.code), static_cast<jlong>(scn.position), static_cast<jint>(scn.ch),
		 static_cast<jint>(scn.modifiers), static_cast<jint>(scn.modificationType), static_cast<jlong>(scn.length),
		 static_cast<jlong>(scn.linesAdded), static_cast<jlong>(scn.line), static_cast<jint>(scn.margin),
		 static_cast<jint>(scn.updated), static_cast<jint>(scn.message), static_cast<jlong>(scn.wParam), static_cast<jlong>(scn.lParam),
		 text.get());
	ClearException(env);
}

//----------------- Clipboard ----------------------------------------------------------------------

void ScintillaAndroid::CopyToClipboard(const SelectionText &selectedText) {
	if (selectedText.Empty())
		return;
	const std::string_view text(selectedText.Data(), selectedText.Length());
	JNIEnv *env = Env();
	Local<jbyteArray> bytes(env, inkpad::NewBytes(env, selectedText.codePage == CpUtf8 ? std::string(text) : UTF8FromEncoded(text)));
	if (bytes)
		CallView(ViewMethods().setClipboard, bytes.get());
	ClearException(env);
}

void ScintillaAndroid::Copy() {
	if (!sel.Empty()) {
		SelectionText selectedText;
		CopySelectionRange(&selectedText);
		CopyToClipboard(selectedText);
	}
}

bool ScintillaAndroid::CanPaste() {
	if (!Editor::CanPaste())
		return false;
	JNIEnv *env = Env();
	Local<jobject> strong(env, env->NewLocalRef(kotlinView));
	const bool has = strong && env->CallBooleanMethod(strong.get(), ViewMethods().hasClipboardText);
	return !ClearException(env) && has;
}

void ScintillaAndroid::Paste() {
	JNIEnv *env = Env();
	Local<jobject> strong(env, env->NewLocalRef(kotlinView));
	if (!strong)
		return;
	Local<jbyteArray> bytes(env, static_cast<jbyteArray>(env->CallObjectMethod(strong.get(), ViewMethods().clipboardText)));
	if (!ClearException(env) && bytes) {
		const bool recording = recordingMacro;
		recordingMacro = false;
		PasteText(inkpad::BytesFrom(env, bytes.get()));
		recordingMacro = recording;
	}
}

void ScintillaAndroid::PasteText(const std::string &utf8) {
	const std::string text = EncodedFromUTF8(utf8);
	if (text.empty() || pdoc->IsReadOnly())
		return;   // nothing that can be pasted: the selection stays
	{
		UndoGroup ug(pdoc);
		ClearSelection(multiPasteMode == MultiPaste::Each);
		InsertPasteShape(text, PasteShape::stream);
		// A keyboard's clipboard or dictation: recorded as the text itself. SCI_PASTE records itself (see Paste).
		if (recordingMacro)
			NotifyMacroRecord(Message::ReplaceSel, 0, reinterpret_cast<sptr_t>(text.c_str()));
	}
	EnsureCaretVisible();
	SettleTopLine();
	Redraw();
}

//----------------- Call tips ----------------------------------------------------------------------

void ScintillaAndroid::CreateCallTipWindow(PRectangle rc) {
	callTipWindow.rc = rc;
	ct.wCallTip = static_cast<WindowID>(&callTipWindow);
	ct.wDraw = static_cast<WindowID>(&callTipWindow);
}

//----------------- Encodings ----------------------------------------------------------------------

// Documents are always UTF-8 (files are converted when they are read and written). Anything else is
// treated as Latin-1, as Scintilla does without a character set.

std::unique_ptr<CaseFolder> ScintillaAndroid::CaseFolderForEncoding() {
	if (pdoc->dbcsCodePage == CpUtf8)
		return std::make_unique<CaseFolderUnicode>();
	return std::make_unique<CaseFolderTable>();
}

std::string ScintillaAndroid::CaseMapString(const std::string &s, CaseMapping caseMapping) {
	if (s.empty() || caseMapping == CaseMapping::same || !IsUnicodeMode())
		return Editor::CaseMapString(s, caseMapping);
	std::string mapped(s.length() * maxExpansionCaseConversion, 0);
	mapped.resize(CaseConvertString(mapped.data(), mapped.length(), s.c_str(), s.length(),
					caseMapping == CaseMapping::upper ? CaseConversion::upper : CaseConversion::lower));
	return mapped;
}

std::string ScintillaAndroid::UTF8FromEncoded(std::string_view encoded) const {
	if (IsUnicodeMode())
		return std::string(encoded);
	std::string utf8;
	for (const char c : encoded) {
		const unsigned char uch = c;
		if (uch < 0x80) {
			utf8 += c;
		} else {
			utf8 += static_cast<char>(0xC0 | (uch >> 6));
			utf8 += static_cast<char>(0x80 | (uch & 0x3F));
		}
	}
	return utf8;
}

std::string ScintillaAndroid::EncodedFromUTF8(std::string_view utf8) const {
	if (IsUnicodeMode())
		return std::string(utf8);
	std::string encoded;
	for (const jchar unit : inkpad::Utf16Text(utf8, true, false).units)
		encoded += unit < 0x100 ? static_cast<char>(unit) : '?';
	return encoded;
}

//----------------- Input --------------------------------------------------------------------------

void ScintillaAndroid::InsertCharacters(std::string_view utf8, CharacterSource source) {
	while (!utf8.empty()) {
		const size_t bytes = std::min<size_t>(UTF8BytesOfLead[static_cast<unsigned char>(utf8[0])], utf8.size());
		InsertCharacter(EncodedFromUTF8(utf8.substr(0, bytes)), source);
		if (source == CharacterSource::TentativeInput)
			DrawImeUnderline(bytes);
		utf8.remove_prefix(bytes);
	}
}

void ScintillaAndroid::InsertText(const std::string &utf8) {
	if (pdoc->IsReadOnly())
		return;
	InsertCharacters(utf8, CharacterSource::DirectInput);
	SettleTopLine();
}

bool ScintillaAndroid::KeyDown(int key, int modifiers) {
	bool consumed = false;
	const bool handled = KeyDownWithModifiers(static_cast<Keys>(key), static_cast<KeyMod>(modifiers), &consumed) != 0;
	SettleTopLine();
	return handled || consumed;
}

void ScintillaAndroid::TouchEvent(Touch what, Point pt, unsigned int millis, int modifiers) {
	pt.y += partOfTopLine;
	if (what == Touch::down && listBox && listBox->Contains(pt)) {
		listBox->Tap(pt);
		return;
	}
	if (what == Touch::down && ct.inCallTipMode && callTipWindow.visible && callTipWindow.rc.Contains(pt)) {
		ct.MouseClick(Point(pt.x - callTipWindow.rc.left, pt.y - callTipWindow.rc.top));
		CallTipClick();
		return;
	}
	const KeyMod mods = static_cast<KeyMod>(modifiers);
	switch (what) {
	case Touch::down:
		ButtonDownWithModifiers(pt, millis, mods);
		break;
	case Touch::move:
		ButtonMoveWithModifiers(pt, millis, mods);
		break;
	case Touch::up:
		ButtonUpWithModifiers(pt, millis, mods);
		break;
	}
}

void ScintillaAndroid::SetFocus(bool on) {
	if (!on)
		FinishComposing();
	SetFocusState(on);
}

//----------------- Input method -------------------------------------------------------------------

void ScintillaAndroid::DrawImeUnderline(size_t bytes) {
	// As ScintillaGTK's DrawImeIndicator, for the character just inserted at every caret.
	pdoc->DecorationSetCurrentIndicator(IndicatorInput);
	for (size_t r = 0; r < sel.Count(); r++) {
		const Sci::Position end = sel.Range(r).Start().Position();
		pdoc->DecorationFillRange(end - static_cast<Sci::Position>(bytes), 1, static_cast<Sci::Position>(bytes));
	}
}

void ScintillaAndroid::SelectMarked() {
	if (!marked)
		return;
	const Sci::Position length = pdoc->Length();
	const Sci::Position start = std::clamp<Sci::Position>(marked->first, 0, length);
	const Sci::Position end = std::clamp<Sci::Position>(marked->second, start, length);
	marked.reset();
	// The keyboard replaces text that is typed already: a recording selects it the same way, or a playback types it twice.
	const Sci::Position caret = sel.MainCaret();
	if (recordingMacro && sel.Empty()) {
		for (Sci::Position i = pdoc->CountCharacters(caret, end); i > 0; i--)
			NotifyMacroRecord(Message::CharRight, 0, 0);
		for (Sci::Position i = pdoc->CountCharacters(end, caret); i > 0; i--)
			NotifyMacroRecord(Message::CharLeft, 0, 0);
		for (Sci::Position i = pdoc->CountCharacters(start, end); i > 0; i--)
			NotifyMacroRecord(Message::CharLeftExtend, 0, 0);
	}
	SetSelection(end, start);
}

/// The input method deletes the selection when it composes or commits over it; a recording has to hear of it.
void ScintillaAndroid::RecordReplacedByNothing() {
	if (recordingMacro && !sel.Empty())
		NotifyMacroRecord(Message::ReplaceSel, 0, reinterpret_cast<sptr_t>(""));
}

void ScintillaAndroid::Compose(const std::string &utf8) {
	if (pdoc->IsReadOnly() || SelectionContainsProtected())
		return;
	const bool first = !pdoc->TentativeActive();
	if (!first)
		pdoc->TentativeUndo();
	composing.clear();
	if (first) {
		SelectMarked();
		// Composing nothing over a selection or marked text deletes it.
		RecordReplacedByNothing();
		ClearBeforeTentativeStart();
	}
	if (!utf8.empty()) {
		pdoc->TentativeStart();
		InsertCharacters(utf8, CharacterSource::TentativeInput);
		composing = utf8;
	}
	EnsureCaretVisible();
	SettleTopLine();
}

void ScintillaAndroid::Commit(const std::string &utf8) {
	if (pdoc->TentativeActive())
		pdoc->TentativeUndo();
	composing.clear();
	SelectMarked();
	if (utf8.empty()) {
		RecordReplacedByNothing();
		if (!sel.Empty())
			ClearSelection();
	} else {
		InsertText(utf8);
	}
	EnsureCaretVisible();
}

void ScintillaAndroid::FinishComposing() {
	marked.reset();
	if (pdoc->TentativeActive()) {
		// Typed again for good, so that undo and the document's listeners see ordinary text.
		const std::string text = composing;
		Commit(text);
	}
}

void ScintillaAndroid::MarkForReplacement(Sci::Position start, Sci::Position end) {
	FinishComposing();
	if (start != end)
		marked = std::pair(std::min(start, end), std::max(start, end));
}
