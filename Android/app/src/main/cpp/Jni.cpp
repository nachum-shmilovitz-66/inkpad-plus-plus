/**
 * The entry points of app.inkpad.engine.Engine (MAC-107). Every call is on the main thread. Bytes
 * cross as byte arrays; an engine message that takes a string gets it NUL-terminated, since some of
 * Scintilla and the Boost regex engine read C strings.
 *
 * Copyright 2026 Shmilovitz.
 */
#include "ScintillaAndroid.h"

#include "Lexilla.h"
#include "uchardet.h"

using namespace Scintilla;
using namespace Scintilla::Internal;
using inkpad::BytesFrom;
using inkpad::NewBytes;

namespace {

/// Every call on an editor goes through here. A released editor (0) answers 0 or null. A C++ exception must not leave for
/// Java, which would end the app: it becomes Scintilla's error status, and the call answers 0 or null too.
template <typename Call>
std::invoke_result_t<Call, ScintillaAndroid &> With(jlong handle, Call call) {
	if (ScintillaAndroid *editor = reinterpret_cast<ScintillaAndroid *>(handle)) {
		try {
			return call(*editor);
		} catch (const std::bad_alloc &) {
			editor->SetError(Status::BadAlloc);
		} catch (const Failure &failure) {
			editor->SetError(failure.status);
		} catch (...) {
			editor->SetError(Status::Failure);
		}
	}
	return std::invoke_result_t<Call, ScintillaAndroid &>();
}

jlong Create(JNIEnv *env, jclass, jobject view) {
	try {
		return reinterpret_cast<jlong>(new ScintillaAndroid(view));
	} catch (...) {
		// Not 0: an editor that quietly holds no text could be saved over a file.
		env->ThrowNew(env->FindClass("java/lang/OutOfMemoryError"), "no memory for an editor");
		return 0;
	}
}

void Destroy(JNIEnv *, jclass, jlong handle) {
	With(handle, [](ScintillaAndroid &editor) { editor.Finalise(); });
	delete reinterpret_cast<ScintillaAndroid *>(handle);
}

jlong Send(JNIEnv *, jclass, jlong handle, jint message, jlong wParam, jlong lParam) {
	return With(handle, [=](ScintillaAndroid &editor) -> jlong {
		return editor.WndProc(static_cast<Message>(message), static_cast<uptr_t>(wParam), static_cast<sptr_t>(lParam));
	});
}

jlong SendBytes(JNIEnv *env, jclass, jlong handle, jint message, jlong wParam, jbyteArray lParam) {
	return With(handle, [=](ScintillaAndroid &editor) -> jlong {
		const std::string bytes = BytesFrom(env, lParam);
		return editor.WndProc(static_cast<Message>(message), static_cast<uptr_t>(wParam), reinterpret_cast<sptr_t>(bytes.c_str()));
	});
}

/// For the messages whose wParam is a string too (SCI_SETPROPERTY, SCI_SETREPRESENTATION ...).
jlong SendKeyed(JNIEnv *env, jclass, jlong handle, jint message, jbyteArray wParam, jbyteArray lParam, jlong number) {
	return With(handle, [=](ScintillaAndroid &editor) -> jlong {
		const std::string key = BytesFrom(env, wParam);
		const std::string value = BytesFrom(env, lParam);
		return editor.WndProc(static_cast<Message>(message), reinterpret_cast<uptr_t>(key.c_str()),
				      lParam ? reinterpret_cast<sptr_t>(value.c_str()) : static_cast<sptr_t>(number));
	});
}

/// Appends without a copy of the array on the C++ side: documents can be large.
void AppendText(JNIEnv *env, jclass, jlong handle, jbyteArray text) {
	const jsize length = env->GetArrayLength(text);
	if (length == 0)
		return;
	jbyte *bytes = env->GetByteArrayElements(text, nullptr);
	if (!bytes)
		return;
	With(handle, [=](ScintillaAndroid &editor) { editor.WndProc(Message::AppendText, length, reinterpret_cast<sptr_t>(bytes)); });
	env->ReleaseByteArrayElements(text, bytes, JNI_ABORT);
}

jbyteArray TextRange(JNIEnv *env, jclass, jlong handle, jlong start, jlong end) {
	return With(handle, [=](ScintillaAndroid &editor) -> jbyteArray {
		const sptr_t length = editor.WndProc(Message::GetLength, 0, 0);
		const sptr_t from = std::clamp<sptr_t>(start, 0, length);
		const sptr_t count = std::clamp<sptr_t>(end, from, length) - from;
		if (count == 0)
			return NewBytes(env, {});
		const sptr_t text = editor.WndProc(Message::GetRangePointer, from, count);
		return text ? NewBytes(env, std::string_view(reinterpret_cast<const char *>(text), count)) : nullptr;
	});
}

/// For the messages that fill a buffer and give its length when there is none (SCI_GETSELTEXT ...).
jbyteArray ReadBytes(JNIEnv *env, jclass, jlong handle, jint message, jlong wParam) {
	jbyteArray bytes = With(handle, [=](ScintillaAndroid &editor) {
		const sptr_t length = editor.WndProc(static_cast<Message>(message), static_cast<uptr_t>(wParam), 0);
		std::string buffer(std::max<sptr_t>(length, 0) + 1, '\0');
		editor.WndProc(static_cast<Message>(message), static_cast<uptr_t>(wParam), reinterpret_cast<sptr_t>(buffer.data()));
		return NewBytes(env, std::string_view(buffer.data(), buffer.size() - 1));
	});
	// Kotlin counts on an array, unless Java itself ran out of memory for it.
	return bytes || env->ExceptionCheck() ? bytes : NewBytes(env, {});
}

/// Null removes the lexer. False when Lexilla has none of that name.
jboolean SetLexer(JNIEnv *env, jclass, jlong handle, jbyteArray name) {
	return With(handle, [=](ScintillaAndroid &editor) -> jboolean {
		ILexer5 *lexer = nullptr;
		if (name) {
			lexer = CreateLexer(BytesFrom(env, name).c_str());
			if (!lexer)
				return false;
		}
		editor.WndProc(Message::SetILexer, 0, reinterpret_cast<sptr_t>(lexer));
		return true;
	});
}

/// RGBA bytes, twice as large as they are shown (the scale of 200 %).
void DefineMarkerImage(JNIEnv *env, jclass, jlong handle, jint marker, jint width, jint height, jbyteArray rgba) {
	With(handle, [=](ScintillaAndroid &editor) {
		const std::string pixels = BytesFrom(env, rgba);
		if (width <= 0 || height <= 0 || pixels.size() != static_cast<size_t>(width) * height * 4)
			return;
		editor.WndProc(Message::RGBAImageSetWidth, width, 0);
		editor.WndProc(Message::RGBAImageSetHeight, height, 0);
		editor.WndProc(Message::RGBAImageSetScale, 200, 0);
		editor.WndProc(Message::MarkerDefineRGBAImage, marker, reinterpret_cast<sptr_t>(pixels.data()));
	});
}

void Resize(JNIEnv *, jclass, jlong handle, jfloat width, jfloat height) {
	With(handle, [=](ScintillaAndroid &editor) { editor.Resize(width, height); });
}

void Draw(JNIEnv *, jclass, jlong handle, jobject canvas) {
	With(handle, [=](ScintillaAndroid &editor) { editor.Draw(canvas); });
}

void ScrollTo(JNIEnv *, jclass, jlong handle, jfloat x, jfloat y) {
	With(handle, [=](ScintillaAndroid &editor) { editor.ScrollTo(x, y); });
}

/// [x, y, greatest x, greatest y, width, height, part of the top line scrolled away]
void ScrollState(JNIEnv *env, jclass, jlong handle, jfloatArray state) {
	With(handle, [=](ScintillaAndroid &editor) {
		const ScintillaAndroid::ScrollState s = editor.Scroll();
		const jfloat values[] = {
			static_cast<jfloat>(s.x), static_cast<jfloat>(s.y), static_cast<jfloat>(s.maxX), static_cast<jfloat>(s.maxY),
			static_cast<jfloat>(s.width), static_cast<jfloat>(s.height), static_cast<jfloat>(editor.PartOfTopLine()),
		};
		env->SetFloatArrayRegion(state, 0, static_cast<jsize>(std::size(values)), values);
	});
}

void Touch(JNIEnv *, jclass, jlong handle, jint what, jfloat x, jfloat y, jlong millis, jint modifiers) {
	With(handle, [=](ScintillaAndroid &editor) {
		editor.TouchEvent(static_cast<ScintillaAndroid::Touch>(what), Point(x, y), static_cast<unsigned int>(millis), modifiers);
	});
}

jboolean Key(JNIEnv *, jclass, jlong handle, jint key, jint modifiers) {
	return With(handle, [=](ScintillaAndroid &editor) { return editor.KeyDown(key, modifiers); });
}

void InsertText(JNIEnv *env, jclass, jlong handle, jbyteArray text) {
	With(handle, [=](ScintillaAndroid &editor) { editor.InsertText(BytesFrom(env, text)); });
}

void PasteText(JNIEnv *env, jclass, jlong handle, jbyteArray text) {
	With(handle, [=](ScintillaAndroid &editor) { editor.PasteText(BytesFrom(env, text)); });
}

void Compose(JNIEnv *env, jclass, jlong handle, jbyteArray text) {
	With(handle, [=](ScintillaAndroid &editor) { editor.Compose(BytesFrom(env, text)); });
}

void Commit(JNIEnv *env, jclass, jlong handle, jbyteArray text) {
	With(handle, [=](ScintillaAndroid &editor) { editor.Commit(BytesFrom(env, text)); });
}

void FinishComposing(JNIEnv *, jclass, jlong handle) {
	With(handle, [](ScintillaAndroid &editor) { editor.FinishComposing(); });
}

void MarkForReplacement(JNIEnv *, jclass, jlong handle, jlong start, jlong end) {
	With(handle, [=](ScintillaAndroid &editor) { editor.MarkForReplacement(start, end); });
}

jint ComposingLength(JNIEnv *, jclass, jlong handle) {
	return With(handle, [](ScintillaAndroid &editor) { return static_cast<jint>(editor.ComposingLength()); });
}

void SetFocus(JNIEnv *, jclass, jlong handle, jboolean on) {
	With(handle, [=](ScintillaAndroid &editor) { editor.SetFocus(on); });
}

void Tick(JNIEnv *, jclass, jlong handle, jint reason) {
	With(handle, [=](ScintillaAndroid &editor) { editor.Tick(reason); });
}

jboolean Idle(JNIEnv *, jclass, jlong handle) {
	return With(handle, [](ScintillaAndroid &editor) { return editor.RunIdle(); });
}

/// uchardet's name for the bytes' charset; null when it has no guess.
jstring DetectCharset(JNIEnv *env, jclass, jbyteArray sample) {
	const std::string bytes = BytesFrom(env, sample);
	uchardet_t detector = uchardet_new();
	if (!detector)
		return nullptr;
	jstring name = nullptr;
	if (uchardet_handle_data(detector, bytes.data(), bytes.size()) == 0) {
		uchardet_data_end(detector);
		const char *charset = uchardet_get_charset(detector);
		if (charset && *charset)
			name = env->NewStringUTF(charset);
	}
	uchardet_delete(detector);
	return name;
}

const JNINativeMethod methods[] = {
	{"create", "(Lapp/inkpad/engine/ScintillaView;)J", reinterpret_cast<void *>(Create)},
	{"destroy", "(J)V", reinterpret_cast<void *>(Destroy)},
	{"send", "(JIJJ)J", reinterpret_cast<void *>(Send)},
	{"sendBytes", "(JIJ[B)J", reinterpret_cast<void *>(SendBytes)},
	{"sendKeyed", "(JI[B[BJ)J", reinterpret_cast<void *>(SendKeyed)},
	{"appendText", "(J[B)V", reinterpret_cast<void *>(AppendText)},
	{"textRange", "(JJJ)[B", reinterpret_cast<void *>(TextRange)},
	{"readBytes", "(JIJ)[B", reinterpret_cast<void *>(ReadBytes)},
	{"setLexer", "(J[B)Z", reinterpret_cast<void *>(SetLexer)},
	{"defineMarkerImage", "(JIII[B)V", reinterpret_cast<void *>(DefineMarkerImage)},
	{"resize", "(JFF)V", reinterpret_cast<void *>(Resize)},
	{"draw", "(JLandroid/graphics/Canvas;)V", reinterpret_cast<void *>(Draw)},
	{"scrollTo", "(JFF)V", reinterpret_cast<void *>(ScrollTo)},
	{"scrollState", "(J[F)V", reinterpret_cast<void *>(ScrollState)},
	{"touch", "(JIFFJI)V", reinterpret_cast<void *>(Touch)},
	{"key", "(JII)Z", reinterpret_cast<void *>(Key)},
	{"insertText", "(J[B)V", reinterpret_cast<void *>(InsertText)},
	{"pasteText", "(J[B)V", reinterpret_cast<void *>(PasteText)},
	{"compose", "(J[B)V", reinterpret_cast<void *>(Compose)},
	{"commit", "(J[B)V", reinterpret_cast<void *>(Commit)},
	{"finishComposing", "(J)V", reinterpret_cast<void *>(FinishComposing)},
	{"markForReplacement", "(JJJ)V", reinterpret_cast<void *>(MarkForReplacement)},
	{"composingLength", "(J)I", reinterpret_cast<void *>(ComposingLength)},
	{"setFocus", "(JZ)V", reinterpret_cast<void *>(SetFocus)},
	{"tick", "(JI)V", reinterpret_cast<void *>(Tick)},
	{"idle", "(J)Z", reinterpret_cast<void *>(Idle)},
	{"detectCharset", "([B)Ljava/lang/String;", reinterpret_cast<void *>(DetectCharset)},
};

}

extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *) {
	if (!inkpad::InitBridge(vm))
		return JNI_ERR;
	JNIEnv *env = inkpad::Env();
	inkpad::Local<jclass> engine(env, env->FindClass("app/inkpad/engine/Engine"));
	if (!engine || env->RegisterNatives(engine.get(), methods, static_cast<jint>(std::size(methods))) != JNI_OK)
		return JNI_ERR;
	return JNI_VERSION_1_6;
}
