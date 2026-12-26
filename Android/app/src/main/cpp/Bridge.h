/**
 * Bridge (MAC-107): what the Android half of Scintilla needs of JNI. The engine lives on the main
 * thread; only the charset detector may be asked from another one.
 *
 * Copyright 2026 Shmilovitz.
 */
#ifndef INKPAD_BRIDGE_H
#define INKPAD_BRIDGE_H

#include <jni.h>

#include <string>
#include <string_view>
#include <vector>

namespace inkpad {

/// The calling thread's environment; the thread must be one of Java's.
JNIEnv *Env();
bool InitBridge(JavaVM *vm);
/// Reports and clears an exception a Kotlin callback left, so the engine carries on.
bool ClearException(JNIEnv *env);

std::string BytesFrom(JNIEnv *env, jbyteArray array);
jbyteArray NewBytes(JNIEnv *env, std::string_view bytes);

/// Text as Java wants it, with the way back to the UTF-8 it came from.
struct Utf16Text {
	std::vector<jchar> units;
	/// For every byte, the number of units up to the end of the character it belongs to.
	std::vector<int> unitsThroughByte;
	Utf16Text(std::string_view text, bool utf8, bool mapBytes);
};

/// A local reference that goes at the end of its scope: a frame draws thousands of them.
template <typename T>
class Local {
	JNIEnv *env;
	T object;
public:
	Local(JNIEnv *env_, T object_) noexcept : env(env_), object(object_) {}
	Local(const Local &) = delete;
	Local &operator=(const Local &) = delete;
	~Local() { if (object) env->DeleteLocalRef(object); }
	T get() const noexcept { return object; }
	explicit operator bool() const noexcept { return object != nullptr; }
};

/// app.inkpad.engine.NativeCanvas: the drawing calls, all static.
struct CanvasClass {
	jclass cls = nullptr;
	jmethodID newFont, metrics, measure, text, fillRect, path, ellipse, roundRect, gradient;
	jmethodID newImage, image, newPixmap, canvasFor, pattern, copy, clip, window, restore;
};
/// app.inkpad.engine.ScintillaView: what the engine asks of its view.
struct ViewClass {
	jclass cls = nullptr;
	jmethodID invalidate, notify, startTimer, cancelTimer, setIdle, setClipboard, clipboardText, hasClipboardText, focus;
};
const CanvasClass &CanvasMethods();
const ViewClass &ViewMethods();

}

#endif
