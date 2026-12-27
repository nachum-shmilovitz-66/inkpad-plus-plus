#include "Bridge.h"

#include <android/log.h>

namespace inkpad {

namespace {
JavaVM *javaVM = nullptr;
CanvasClass canvasClass;
ViewClass viewClass;

jclass GlobalClass(JNIEnv *env, const char *name) {
	Local<jclass> local(env, env->FindClass(name));
	return local ? static_cast<jclass>(env->NewGlobalRef(local.get())) : nullptr;
}
}

JNIEnv *Env() {
	JNIEnv *env = nullptr;
	javaVM->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6);
	return env;
}

const CanvasClass &CanvasMethods() { return canvasClass; }
const ViewClass &ViewMethods() { return viewClass; }

bool InitBridge(JavaVM *vm) {
	JNIEnv *env = nullptr;
	if (vm->GetEnv(reinterpret_cast<void **>(&env), JNI_VERSION_1_6) != JNI_OK)
		return false;
	javaVM = vm;

	CanvasClass &c = canvasClass;
	c.cls = GlobalClass(env, "app/inkpad/engine/NativeCanvas");
	if (!c.cls)
		return false;
	const auto canvas = [&](const char *name, const char *signature) { return env->ExceptionCheck() ? nullptr : env->GetStaticMethodID(c.cls, name, signature); };
#define CANVAS "Landroid/graphics/Canvas;"
#define PAINT "Landroid/graphics/Paint;"
#define BITMAP "Landroid/graphics/Bitmap;"
	c.newFont = canvas("newFont", "(Ljava/lang/String;FIZ)" PAINT);
	c.metrics = canvas("metrics", "(" PAINT "[F)V");
	c.measure = canvas("measure", "(" PAINT "[CI[F)V");
	c.text = canvas("text", "(" CANVAS PAINT "[CIFFI)V");
	c.fillRect = canvas("fillRect", "(" CANVAS "FFFFI)V");
	c.path = canvas("path", "(" CANVAS "[FIZIIF)V");
	c.ellipse = canvas("ellipse", "(" CANVAS "FFFFIIF)V");
	c.roundRect = canvas("roundRect", "(" CANVAS "FFFFFIIF)V");
	c.gradient = canvas("gradient", "(" CANVAS "FFFF[I[FZ)V");
	c.newImage = canvas("newImage", "([III)" BITMAP);
	c.image = canvas("image", "(" CANVAS BITMAP "FFFF)V");
	c.newPixmap = canvas("newPixmap", "(II)" BITMAP);
	c.canvasFor = canvas("canvasFor", "(" BITMAP ")" CANVAS);
	c.pattern = canvas("pattern", "(" CANVAS BITMAP "FFFF)V");
	c.copy = canvas("copy", "(" CANVAS BITMAP "FFFFFF)V");
	c.clip = canvas("clip", "(" CANVAS "FFFF)V");
	c.window = canvas("window", "(" CANVAS "FFFF)V");
	c.restore = canvas("restore", "(" CANVAS ")V");
#undef CANVAS
#undef PAINT
#undef BITMAP

	ViewClass &v = viewClass;
	v.cls = env->ExceptionCheck() ? nullptr : GlobalClass(env, "app/inkpad/engine/ScintillaView");
	if (!v.cls)
		return false;
	const auto view = [&](const char *name, const char *signature) { return env->ExceptionCheck() ? nullptr : env->GetMethodID(v.cls, name, signature); };
	v.invalidate = view("fromEngineInvalidate", "()V");
	v.notify = view("fromEngineNotify", "(IJIIIJJJIIIJJ[B)V");
	v.startTimer = view("fromEngineStartTimer", "(II)V");
	v.cancelTimer = view("fromEngineCancelTimer", "(I)V");
	v.setIdle = view("fromEngineSetIdle", "(Z)V");
	v.setClipboard = view("fromEngineSetClipboard", "([B)V");
	v.clipboardText = view("fromEngineClipboardText", "()[B");
	v.hasClipboardText = view("fromEngineHasClipboardText", "()Z");
	v.focus = view("fromEngineFocus", "()V");
	return !env->ExceptionCheck();
}

bool ClearException(JNIEnv *env) {
	if (!env->ExceptionCheck())
		return false;
	env->ExceptionDescribe();
	env->ExceptionClear();
	return true;
}

std::string BytesFrom(JNIEnv *env, jbyteArray array) {
	if (!array)
		return {};
	std::string bytes(env->GetArrayLength(array), '\0');
	env->GetByteArrayRegion(array, 0, static_cast<jsize>(bytes.size()), reinterpret_cast<jbyte *>(bytes.data()));
	return bytes;
}

jbyteArray NewBytes(JNIEnv *env, std::string_view bytes) {
	jbyteArray array = env->NewByteArray(static_cast<jsize>(bytes.size()));
	if (array)
		env->SetByteArrayRegion(array, 0, static_cast<jsize>(bytes.size()), reinterpret_cast<const jbyte *>(bytes.data()));
	return array;
}

Utf16Text::Utf16Text(std::string_view text, bool utf8, bool mapBytes) {
	units.reserve(text.size());
	if (mapBytes)
		unitsThroughByte.reserve(text.size());
	size_t i = 0;
	while (i < text.size()) {
		const auto byte = [&](size_t at) { return static_cast<unsigned char>(text[at]); };
		const auto trail = [&](size_t at) { return at < text.size() && (byte(at) & 0xC0) == 0x80; };
		const unsigned char lead = byte(i);
		char32_t character = lead;
		size_t length = 1;
		if (utf8 && lead >= 0x80) {
			if (lead >= 0xC2 && lead < 0xE0 && trail(i + 1)) {
				length = 2;
				character = ((lead & 0x1F) << 6) | (byte(i + 1) & 0x3F);
			} else if (lead >= 0xE0 && lead < 0xF0 && trail(i + 1) && trail(i + 2)) {
				length = 3;
				character = ((lead & 0x0F) << 12) | ((byte(i + 1) & 0x3F) << 6) | (byte(i + 2) & 0x3F);
			} else if (lead >= 0xF0 && lead < 0xF5 && trail(i + 1) && trail(i + 2) && trail(i + 3)) {
				length = 4;
				character = ((lead & 0x07) << 18) | ((byte(i + 1) & 0x3F) << 12) | ((byte(i + 2) & 0x3F) << 6) | (byte(i + 3) & 0x3F);
			} else {
				character = 0xFFFD;   // Scintilla shows invalid bytes itself; this is only a guard
			}
		}
		if (character >= 0x10000) {
			units.push_back(static_cast<jchar>(0xD800 + ((character - 0x10000) >> 10)));
			units.push_back(static_cast<jchar>(0xDC00 + ((character - 0x10000) & 0x3FF)));
		} else {
			units.push_back(static_cast<jchar>(character));
		}
		if (mapBytes)
			unitsThroughByte.insert(unitsThroughByte.end(), length, static_cast<int>(units.size()));
		i += length;
	}
}

}
