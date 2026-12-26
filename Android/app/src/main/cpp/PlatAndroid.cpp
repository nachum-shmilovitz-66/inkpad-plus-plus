#include "PlatAndroid.h"

#include <android/log.h>
#include <unordered_map>

using namespace Scintilla;
using namespace Scintilla::Internal;
using inkpad::CanvasMethods;
using inkpad::ClearException;
using inkpad::Env;
using inkpad::Local;
using inkpad::Utf16Text;

namespace {

constexpr float F(XYPOSITION value) noexcept {
	return static_cast<float>(value);
}

/// Android's packed 0xAARRGGBB.
jint Argb(ColourRGBA colour) noexcept {
	return static_cast<jint>((static_cast<uint32_t>(colour.GetAlpha()) << 24) | (static_cast<uint32_t>(colour.GetRed()) << 16) |
				 (static_cast<uint32_t>(colour.GetGreen()) << 8) | colour.GetBlue());
}

/// Letters written from right to left: Hebrew, Arabic and their neighbours, in the BMP and beyond.
constexpr bool IsRightToLeft(jchar unit) noexcept {
	return (unit >= 0x0590 && unit <= 0x08FF) || (unit >= 0xFB1D && unit <= 0xFDFF) || (unit >= 0xFE70 && unit <= 0xFEFF) ||
	       unit == 0xD802 || unit == 0xD803 || unit == 0xD83A || unit == 0xD83B;
}

const FontAndroid *AsAndroid(const Font *font) noexcept {
	return static_cast<const FontAndroid *>(font);
}

AndroidWindow *AsWindow(WindowID wid) noexcept {
	return static_cast<AndroidWindow *>(wid);
}

/// Bitmaps of the RGBA images Scintilla draws again and again (fold marks, bookmarks), by content.
class ImageCache {
	std::unordered_map<uint64_t, jobject> bitmaps;
	static constexpr size_t maximum = 64;

public:
	jobject Bitmap(JNIEnv *env, int width, int height, const unsigned char *pixels) {
		const size_t count = static_cast<size_t>(width) * height;
		uint64_t key = 14695981039346656037ULL;   // FNV-1a
		const auto mix = [&key](uint64_t value) { key = (key ^ value) * 1099511628211ULL; };
		mix(width);
		mix(height);
		for (size_t i = 0; i < count * 4; i++)
			mix(pixels[i]);
		if (const auto found = bitmaps.find(key); found != bitmaps.end())
			return found->second;
		if (bitmaps.size() >= maximum) {
			for (const auto &entry : bitmaps)
				env->DeleteGlobalRef(entry.second);
			bitmaps.clear();
		}
		std::vector<jint> argb(count);
		for (size_t i = 0; i < count; i++) {
			const unsigned char *p = pixels + i * 4;
			argb[i] = Argb(ColourRGBA(p[0], p[1], p[2], p[3]));
		}
		Local<jintArray> array(env, env->NewIntArray(static_cast<jsize>(count)));
		if (!array)
			return nullptr;
		env->SetIntArrayRegion(array.get(), 0, static_cast<jsize>(count), argb.data());
		Local<jobject> bitmap(env, env->CallStaticObjectMethod(CanvasMethods().cls, CanvasMethods().newImage, array.get(), width, height));
		if (ClearException(env) || !bitmap)
			return nullptr;
		return bitmaps[key] = env->NewGlobalRef(bitmap.get());
	}
};

ImageCache imageCache;

constexpr Supports supportedFeatures[] = {
	Supports::LineDrawsFinal, Supports::PixelDivisions, Supports::FractionalStrokeWidth,
	Supports::TranslucentStroke, Supports::PixelModification,
};

class SurfaceAndroid : public Surface {
	SurfaceMode mode;
	/// The canvas being drawn on: the view's for a frame, or the pixmap's own.
	jobject canvas = nullptr;
	jobject bitmap = nullptr;
	bool ownsCanvas = false;
	int clips = 0;

	bool Unicode() const noexcept { return mode.codePage == CpUtf8; }

	void Path(const std::vector<float> &points, bool closed, std::optional<ColourRGBA> fill, Stroke stroke) {
		if (!canvas || points.size() < 4)
			return;
		JNIEnv *env = Env();
		Local<jfloatArray> array(env, env->NewFloatArray(static_cast<jsize>(points.size())));
		if (!array)
			return;
		env->SetFloatArrayRegion(array.get(), 0, static_cast<jsize>(points.size()), points.data());
		env->CallStaticVoidMethod(CanvasMethods().cls, CanvasMethods().path, canvas, array.get(), static_cast<jint>(points.size()),
					  static_cast<jboolean>(closed), fill ? Argb(*fill) : 0, Argb(stroke.colour), F(stroke.width));
		ClearException(env);
	}

	void Text(const Font *font, XYPOSITION x, XYPOSITION ybase, std::string_view text, ColourRGBA fore, bool utf8) {
		if (!canvas || text.empty() || !AsAndroid(font)->paint)
			return;
		Utf16Text converted(text, utf8, false);
		// Android takes a text's direction from its first letter: "// שלום" would put the slashes at the
		// right. Code reads from the left, so an invisible left-to-right mark comes first.
		if (std::any_of(converted.units.begin(), converted.units.end(), IsRightToLeft))
			converted.units.insert(converted.units.begin(), 0x200E);
		JNIEnv *env = Env();
		const jsize count = static_cast<jsize>(converted.units.size());
		Local<jcharArray> chars(env, env->NewCharArray(count));
		if (!chars)
			return;
		env->SetCharArrayRegion(chars.get(), 0, count, converted.units.data());
		env->CallStaticVoidMethod(CanvasMethods().cls, CanvasMethods().text, canvas, AsAndroid(font)->paint, chars.get(), count,
					  F(x), F(ybase), Argb(fore));
		ClearException(env);
	}

	void Measure(const Font *font, std::string_view text, XYPOSITION *positions, bool utf8) {
		if (text.empty())
			return;
		const Utf16Text converted(text, utf8, true);
		const jsize count = static_cast<jsize>(converted.units.size());
		std::vector<jfloat> widths(count, 0.0f);
		JNIEnv *env = Env();
		if (AsAndroid(font)->paint) {
			Local<jcharArray> chars(env, env->NewCharArray(count));
			Local<jfloatArray> array(env, env->NewFloatArray(count));
			if (chars && array) {
				env->SetCharArrayRegion(chars.get(), 0, count, converted.units.data());
				env->CallStaticVoidMethod(CanvasMethods().cls, CanvasMethods().measure, AsAndroid(font)->paint, chars.get(), count, array.get());
				if (!ClearException(env))
					env->GetFloatArrayRegion(array.get(), 0, count, widths.data());
			}
		}
		// Every byte of a character ends where the character does.
		XYPOSITION end = 0;
		int unit = 0;
		for (size_t i = 0; i < text.size(); i++) {
			for (; unit < converted.unitsThroughByte[i]; unit++)
				end += widths[unit];
			positions[i] = end;
		}
	}

public:
	SurfaceAndroid() noexcept = default;
	~SurfaceAndroid() noexcept override { Release(); }

	void Init(WindowID) override { Release(); }

	void Init(SurfaceID sid, WindowID) override {
		Release();
		canvas = static_cast<jobject>(sid);
	}

	std::unique_ptr<Surface> AllocatePixMap(int width, int height) override {
		auto pixmap = std::make_unique<SurfaceAndroid>();
		pixmap->mode = mode;
		JNIEnv *env = Env();
		Local<jobject> image(env, env->CallStaticObjectMethod(CanvasMethods().cls, CanvasMethods().newPixmap, std::max(width, 1), std::max(height, 1)));
		if (ClearException(env) || !image)
			return pixmap;
		Local<jobject> on(env, env->CallStaticObjectMethod(CanvasMethods().cls, CanvasMethods().canvasFor, image.get()));
		if (ClearException(env) || !on)
			return pixmap;
		pixmap->bitmap = env->NewGlobalRef(image.get());
		pixmap->canvas = env->NewGlobalRef(on.get());
		pixmap->ownsCanvas = true;
		return pixmap;
	}

	void SetMode(SurfaceMode mode_) override { mode = mode_; }

	void Release() noexcept override {
		if (ownsCanvas) {
			Env()->DeleteGlobalRef(canvas);
			Env()->DeleteGlobalRef(bitmap);
		}
		canvas = nullptr;
		bitmap = nullptr;
		ownsCanvas = false;
		clips = 0;
	}

	int SupportsFeature(Supports feature) noexcept override {
		return std::find(std::begin(supportedFeatures), std::end(supportedFeatures), feature) != std::end(supportedFeatures);
	}

	bool Initialised() override { return canvas != nullptr; }
	int LogPixelsY() override { return 72; }
	/// Rectangles snap to device pixels in the canvas (NativeCanvas.fillRect), whatever the density.
	int PixelDivisions() override { return 1; }
	int DeviceHeightFont(int points) override { return points; }

	void LineDraw(Point start, Point end, Stroke stroke) override {
		Path({F(start.x), F(start.y), F(end.x), F(end.y)}, false, {}, stroke);
	}

	void PolyLine(const Point *pts, size_t npts, Stroke stroke) override {
		Path(Flatten(pts, npts), false, {}, stroke);
	}

	void Polygon(const Point *pts, size_t npts, FillStroke fillStroke) override {
		Path(Flatten(pts, npts), true, fillStroke.fill.colour, fillStroke.stroke);
	}

	static std::vector<float> Flatten(const Point *pts, size_t npts) {
		std::vector<float> points;
		points.reserve(npts * 2);
		for (size_t i = 0; i < npts; i++) {
			points.push_back(F(pts[i].x));
			points.push_back(F(pts[i].y));
		}
		return points;
	}

	void RectangleDraw(PRectangle rc, FillStroke fillStroke) override {
		FillRectangle(rc.Inset(fillStroke.stroke.width), fillStroke.fill);
		RectangleFrame(rc, fillStroke.stroke);
	}

	void RectangleFrame(PRectangle rc, Stroke stroke) override {
		const PRectangle middle = rc.Inset(stroke.width / 2);
		Path({F(middle.left), F(middle.top), F(middle.right), F(middle.top), F(middle.right), F(middle.bottom), F(middle.left), F(middle.bottom)},
		     true, {}, stroke);
	}

	void FillRectangle(PRectangle rc, Fill fill) override {
		if (!canvas)
			return;
		Env()->CallStaticVoidMethod(CanvasMethods().cls, CanvasMethods().fillRect, canvas, F(rc.left), F(rc.top), F(rc.right), F(rc.bottom), Argb(fill.colour));
		ClearException(Env());
	}

	void FillRectangleAligned(PRectangle rc, Fill fill) override { FillRectangle(rc, fill); }

	void FillRectangle(PRectangle rc, Surface &surfacePattern) override {
		const SurfaceAndroid &source = static_cast<SurfaceAndroid &>(surfacePattern);
		if (!canvas || !source.bitmap)
			return;
		Env()->CallStaticVoidMethod(CanvasMethods().cls, CanvasMethods().pattern, canvas, source.bitmap, F(rc.left), F(rc.top), F(rc.right), F(rc.bottom));
		ClearException(Env());
	}

	void RoundedRectangle(PRectangle rc, FillStroke fillStroke) override { AlphaRectangle(rc, 4, fillStroke); }

	void AlphaRectangle(PRectangle rc, XYPOSITION cornerSize, FillStroke fillStroke) override {
		if (!canvas)
			return;
		if (cornerSize == 0 && fillStroke.fill.colour == fillStroke.stroke.colour) {
			FillRectangle(rc, fillStroke.fill);
			return;
		}
		Env()->CallStaticVoidMethod(CanvasMethods().cls, CanvasMethods().roundRect, canvas, F(rc.left), F(rc.top), F(rc.right), F(rc.bottom),
					    F(cornerSize), Argb(fillStroke.fill.colour), Argb(fillStroke.stroke.colour), F(fillStroke.stroke.width));
		ClearException(Env());
	}

	void GradientRectangle(PRectangle rc, const std::vector<ColourStop> &stops, GradientOptions gradientOptions) override {
		if (!canvas || stops.size() < 2)
			return;
		JNIEnv *env = Env();
		const jsize count = static_cast<jsize>(stops.size());
		std::vector<jint> colours;
		std::vector<jfloat> places;
		for (const ColourStop &stop : stops) {
			colours.push_back(Argb(stop.colour));
			places.push_back(F(stop.position));
		}
		Local<jintArray> colourArray(env, env->NewIntArray(count));
		Local<jfloatArray> placeArray(env, env->NewFloatArray(count));
		if (!colourArray || !placeArray)
			return;
		env->SetIntArrayRegion(colourArray.get(), 0, count, colours.data());
		env->SetFloatArrayRegion(placeArray.get(), 0, count, places.data());
		env->CallStaticVoidMethod(CanvasMethods().cls, CanvasMethods().gradient, canvas, F(rc.left), F(rc.top), F(rc.right), F(rc.bottom),
					  colourArray.get(), placeArray.get(), static_cast<jboolean>(gradientOptions == GradientOptions::topToBottom));
		ClearException(env);
	}

	void DrawRGBAImage(PRectangle rc, int width, int height, const unsigned char *pixelsImage) override {
		if (!canvas || width <= 0 || height <= 0)
			return;
		if (jobject image = imageCache.Bitmap(Env(), width, height, pixelsImage)) {
			Env()->CallStaticVoidMethod(CanvasMethods().cls, CanvasMethods().image, canvas, image, F(rc.left), F(rc.top), F(rc.right), F(rc.bottom));
			ClearException(Env());
		}
	}

	void Ellipse(PRectangle rc, FillStroke fillStroke) override {
		if (!canvas)
			return;
		const PRectangle middle = rc.Inset(fillStroke.stroke.width / 2);
		Env()->CallStaticVoidMethod(CanvasMethods().cls, CanvasMethods().ellipse, canvas, F(middle.left), F(middle.top), F(middle.right), F(middle.bottom),
					    Argb(fillStroke.fill.colour), Argb(fillStroke.stroke.colour), F(fillStroke.stroke.width));
		ClearException(Env());
	}

	void Stadium(PRectangle rc, FillStroke fillStroke, Ends ends) override {
		const XYPOSITION half = fillStroke.stroke.width / 2;
		const PRectangle box = rc.Inset(half);
		const XYPOSITION radius = box.Height() / 2;
		const XYPOSITION middle = box.Centre().y;
		std::vector<float> points;
		const auto add = [&points](XYPOSITION x, XYPOSITION y) {
			points.push_back(F(x));
			points.push_back(F(y));
		};
		constexpr int steps = 10;
		constexpr double pi = 3.14159265358979323846;
		// Clockwise: up the left end, then down the right one.
		switch (static_cast<Ends>(static_cast<int>(ends) & 0xf)) {
		case Ends::leftFlat:
			add(box.left, box.bottom);
			add(box.left, box.top);
			break;
		case Ends::leftAngle:
			add(box.left + radius, box.bottom);
			add(box.left, middle);
			add(box.left + radius, box.top);
			break;
		default:
			for (int i = 0; i <= steps; i++) {
				const double angle = pi / 2 + pi * i / steps;
				add(box.left + radius + radius * std::cos(angle), middle + radius * std::sin(angle));
			}
			break;
		}
		switch (static_cast<Ends>(static_cast<int>(ends) & 0xf0)) {
		case Ends::rightFlat:
			add(box.right, box.top);
			add(box.right, box.bottom);
			break;
		case Ends::rightAngle:
			add(box.right - radius, box.top);
			add(box.right, middle);
			add(box.right - radius, box.bottom);
			break;
		default:
			for (int i = 0; i <= steps; i++) {
				const double angle = -pi / 2 + pi * i / steps;
				add(box.right - radius + radius * std::cos(angle), middle + radius * std::sin(angle));
			}
			break;
		}
		Path(points, true, fillStroke.fill.colour, fillStroke.stroke);
	}

	void Copy(PRectangle rc, Point from, Surface &surfaceSource) override {
		const SurfaceAndroid &source = static_cast<SurfaceAndroid &>(surfaceSource);
		if (!canvas || !source.bitmap)
			return;
		Env()->CallStaticVoidMethod(CanvasMethods().cls, CanvasMethods().copy, canvas, source.bitmap, F(rc.left), F(rc.top), F(rc.right), F(rc.bottom),
					    F(from.x), F(from.y));
		ClearException(Env());
	}

	std::unique_ptr<IScreenLineLayout> Layout(const IScreenLine *) override { return {}; }

	void DrawTextNoClip(PRectangle rc, const Font *font, XYPOSITION ybase, std::string_view text, ColourRGBA fore, ColourRGBA back) override {
		FillRectangle(rc, back);
		Text(font, rc.left, ybase, text, fore, Unicode());
	}
	void DrawTextClipped(PRectangle rc, const Font *font, XYPOSITION ybase, std::string_view text, ColourRGBA fore, ColourRGBA back) override {
		SetClip(rc);
		DrawTextNoClip(rc, font, ybase, text, fore, back);
		PopClip();
	}
	void DrawTextTransparent(PRectangle rc, const Font *font, XYPOSITION ybase, std::string_view text, ColourRGBA fore) override {
		Text(font, rc.left, ybase, text, fore, Unicode());
	}
	void MeasureWidths(const Font *font, std::string_view text, XYPOSITION *positions) override { Measure(font, text, positions, Unicode()); }
	XYPOSITION WidthText(const Font *font, std::string_view text) override { return Width(font, text, Unicode()); }

	void DrawTextNoClipUTF8(PRectangle rc, const Font *font, XYPOSITION ybase, std::string_view text, ColourRGBA fore, ColourRGBA back) override {
		FillRectangle(rc, back);
		Text(font, rc.left, ybase, text, fore, true);
	}
	void DrawTextClippedUTF8(PRectangle rc, const Font *font, XYPOSITION ybase, std::string_view text, ColourRGBA fore, ColourRGBA back) override {
		SetClip(rc);
		DrawTextNoClipUTF8(rc, font, ybase, text, fore, back);
		PopClip();
	}
	void DrawTextTransparentUTF8(PRectangle rc, const Font *font, XYPOSITION ybase, std::string_view text, ColourRGBA fore) override {
		Text(font, rc.left, ybase, text, fore, true);
	}
	void MeasureWidthsUTF8(const Font *font, std::string_view text, XYPOSITION *positions) override { Measure(font, text, positions, true); }
	XYPOSITION WidthTextUTF8(const Font *font, std::string_view text) override { return Width(font, text, true); }

	XYPOSITION Width(const Font *font, std::string_view text, bool utf8) {
		if (text.empty())
			return 0;
		std::vector<XYPOSITION> positions(text.size());
		Measure(font, text, positions.data(), utf8);
		return positions.back();
	}

	XYPOSITION Ascent(const Font *font) override { return AsAndroid(font)->ascent; }
	XYPOSITION Descent(const Font *font) override { return AsAndroid(font)->descent; }
	XYPOSITION InternalLeading(const Font *) override { return 0; }
	XYPOSITION Height(const Font *font) override { return AsAndroid(font)->ascent + AsAndroid(font)->descent; }
	XYPOSITION AverageCharWidth(const Font *font) override { return AsAndroid(font)->averageWidth; }

	void SetClip(PRectangle rc) override {
		if (!canvas)
			return;
		Env()->CallStaticVoidMethod(CanvasMethods().cls, CanvasMethods().clip, canvas, F(rc.left), F(rc.top), F(rc.right), F(rc.bottom));
		if (!ClearException(Env()))
			clips++;
	}
	void PopClip() override {
		if (!canvas || clips == 0)
			return;
		clips--;
		Env()->CallStaticVoidMethod(CanvasMethods().cls, CanvasMethods().restore, canvas);
		ClearException(Env());
	}
	void FlushCachedState() override {}
	void FlushDrawing() override {}
};

}

std::unique_ptr<Surface> Surface::Allocate(Technology) {
	return std::make_unique<SurfaceAndroid>();
}

//----------------- Font ---------------------------------------------------------------------------

FontAndroid::FontAndroid(const FontParameters &fp) {
	JNIEnv *env = Env();
	const Utf16Text name(fp.faceName ? fp.faceName : "", true, false);
	Local<jstring> face(env, env->NewString(name.units.data(), static_cast<jsize>(name.units.size())));
	Local<jobject> made(env, env->CallStaticObjectMethod(CanvasMethods().cls, CanvasMethods().newFont, face.get(), F(fp.size),
							     static_cast<jint>(fp.weight), static_cast<jboolean>(fp.italic)));
	if (ClearException(env) || !made)
		return;
	Local<jfloatArray> array(env, env->NewFloatArray(3));
	if (!array)
		return;
	env->CallStaticVoidMethod(CanvasMethods().cls, CanvasMethods().metrics, made.get(), array.get());
	if (ClearException(env))
		return;
	jfloat values[3] = {};
	env->GetFloatArrayRegion(array.get(), 0, 3, values);
	ascent = std::ceil(values[0]);
	descent = std::ceil(values[1]);
	averageWidth = values[2];
	paint = env->NewGlobalRef(made.get());
}

FontAndroid::FontAndroid(const FontAndroid &other) :
	paint(other.paint ? Env()->NewGlobalRef(other.paint) : nullptr),
	ascent(other.ascent), descent(other.descent), averageWidth(other.averageWidth) {
}

FontAndroid::~FontAndroid() noexcept {
	if (paint)
		Env()->DeleteGlobalRef(paint);
}

std::shared_ptr<Font> Font::Allocate(const FontParameters &fp) {
	return std::make_shared<FontAndroid>(fp);
}

//----------------- Window -------------------------------------------------------------------------

Window::~Window() noexcept = default;

void Window::Destroy() noexcept {
	if (AndroidWindow *window = AsWindow(wid)) {
		window->visible = false;
		if (window->owner)
			window->owner->InvalidateOverlays();
	}
	wid = nullptr;
}

PRectangle Window::GetPosition() const {
	return wid ? AsWindow(wid)->rc : PRectangle();
}

void Window::SetPosition(PRectangle rc) {
	if (wid) {
		AsWindow(wid)->rc = rc;
		InvalidateAll();
	}
}

void Window::SetPositionRelative(PRectangle rc, const Window *relativeTo) {
	const PRectangle other = relativeTo->GetPosition();
	rc.Move(other.left, other.top);
	SetPosition(rc);
}

PRectangle Window::GetClientPosition() const {
	const PRectangle rc = GetPosition();
	return PRectangle(0, 0, rc.Width(), rc.Height());
}

void Window::Show(bool show) {
	if (wid) {
		AsWindow(wid)->visible = show;
		InvalidateAll();
	}
}

void Window::InvalidateAll() {
	if (wid && AsWindow(wid)->owner)
		AsWindow(wid)->owner->InvalidateOverlays();
}

void Window::InvalidateRectangle(PRectangle) {
	// Android's hardware canvas redraws the whole view; the engine caches its line layouts.
	InvalidateAll();
}

void Window::SetCursor(Cursor) {
	// The view picks a mouse's pointer icon.
}

PRectangle Window::GetMonitorRect(Point) {
	// Call tips and lists stay inside the editor, which is the main window's own rectangle.
	return wid ? AsWindow(wid)->rc : PRectangle();
}

//----------------- ListBox ------------------------------------------------------------------------

ListBox::ListBox() noexcept = default;
ListBox::~ListBox() noexcept = default;

std::unique_ptr<ListBox> ListBox::Allocate() {
	return std::make_unique<ListBoxAndroid>();
}

void ListBoxAndroid::SetFont(const Font *font_) {
	font = std::make_unique<FontAndroid>(*AsAndroid(font_));
}

void ListBoxAndroid::Create(Window &parent, int, Point, int lineHeight, bool unicodeMode, Technology) {
	rowHeight = std::max(lineHeight + 8, 40);   // a touch target, not the text's line
	unicode = unicodeMode;
	const AndroidWindow *main = AsWindow(parent.GetID());
	window.owner = main ? main->owner : nullptr;
	window.rc = PRectangle();
	window.visible = false;
	wid = &window;
	if (window.owner)
		window.owner->SetListBox(this);
}

PRectangle ListBoxAndroid::GetDesiredRect() {
	const int rows = std::clamp(Length(), 1, visibleRows);
	const int width = std::max(160, static_cast<int>(longest + 4) * averageCharWidth + (images.empty() ? 0 : rowHeight));
	return PRectangle(0, 0, width, rows * rowHeight);
}

void ListBoxAndroid::Clear() noexcept {
	items.clear();
	longest = 0;
	selection = -1;
	top = 0;
}

void ListBoxAndroid::Append(char *s, int type) {
	items.push_back({s, type});
	longest = std::max(longest, items.back().text.size());
}

void ListBoxAndroid::Select(int n) {
	selection = n >= 0 && n < Length() ? n : -1;
	if (selection >= 0) {
		const int rows = std::max(1, static_cast<int>(window.rc.Height()) / rowHeight);
		top = std::clamp(top, std::max(0, selection - rows + 1), selection);
	}
	InvalidateAll();
	Notify(ListBoxEvent::EventType::selectionChange);
}

void ListBoxAndroid::Notify(ListBoxEvent::EventType type) {
	if (delegate) {
		ListBoxEvent event(type);
		delegate->ListNotify(&event);
	}
}

int ListBoxAndroid::Find(const char *prefix) {
	const size_t length = strlen(prefix);
	for (size_t i = 0; i < items.size(); i++) {
		if (items[i].text.compare(0, length, prefix) == 0)
			return static_cast<int>(i);
	}
	return -1;
}

std::string ListBoxAndroid::GetValue(int n) {
	return n >= 0 && n < Length() ? items[n].text : std::string();
}

void ListBoxAndroid::RegisterImage(int type, const char *xpmData) {
	images.insert_or_assign(type, RGBAImage(XPM(xpmData)));
}

void ListBoxAndroid::RegisterRGBAImage(int type, int width, int height, const unsigned char *pixels) {
	images.insert_or_assign(type, RGBAImage(width, height, 1.0f, pixels));
}

void ListBoxAndroid::SetList(const char *list, char separator, char typesep) {
	Clear();
	std::string_view rest(list);
	while (!rest.empty()) {
		const size_t end = rest.find(separator);
		std::string entry(rest.substr(0, end));
		int type = -1;
		if (const size_t at = typesep ? entry.find(typesep) : std::string::npos; at != std::string::npos) {
			type = atoi(entry.c_str() + at + 1);
			entry.resize(at);
		}
		Append(entry.data(), type);
		if (end == std::string_view::npos)
			break;
		rest.remove_prefix(end + 1);
	}
	InvalidateAll();
}

void ListBoxAndroid::Paint(Surface &surface) {
	const PRectangle rc = window.rc;
	const ColourRGBA back = options.back.value_or(ColourRGBA(0xFF, 0xFF, 0xFF));
	const ColourRGBA fore = options.fore.value_or(ColourRGBA(0, 0, 0));
	surface.FillRectangle(rc, back);
	surface.SetClip(rc);
	XYPOSITION y = rc.top;
	for (int row = top; row < Length() && y < rc.bottom; row++, y += rowHeight) {
		const PRectangle line(rc.left, y, rc.right, y + rowHeight);
		const bool selected = row == selection;
		if (selected)
			surface.FillRectangle(line, options.backSelected.value_or(ColourRGBA(0xD0, 0xE2, 0xFF)));
		PRectangle text = line;
		text.left += 8;
		if (const auto image = images.find(items[row].type); image != images.end()) {
			const XYPOSITION side = rowHeight * 0.5;
			const XYPOSITION inset = (rowHeight - side) / 2;
			surface.DrawRGBAImage(PRectangle(text.left, y + inset, text.left + side, y + inset + side),
					      image->second.GetWidth(), image->second.GetHeight(), image->second.Pixels());
			text.left += side + 8;
		}
		if (font) {
			const XYPOSITION base = y + (rowHeight - surface.Height(font.get())) / 2 + surface.Ascent(font.get());
			const ColourRGBA colour = selected ? options.foreSelected.value_or(fore) : fore;
			if (unicode)
				surface.DrawTextTransparentUTF8(text, font.get(), base, items[row].text, colour);
			else
				surface.DrawTextTransparent(text, font.get(), base, items[row].text, colour);
		}
	}
	surface.PopClip();
	surface.RectangleFrame(rc, Stroke(ColourRGBA(0xA0, 0xA0, 0xA0)));
}

void ListBoxAndroid::Tap(Point pt) {
	const int row = top + static_cast<int>((pt.y - window.rc.top) / rowHeight);
	if (row < 0 || row >= Length())
		return;
	Select(row);
	Notify(ListBoxEvent::EventType::doubleClick);
}

void ListBoxAndroid::ScrollRows(int rows) {
	const int shown = std::max(1, static_cast<int>(window.rc.Height()) / rowHeight);
	top = std::clamp(top + rows, 0, std::max(0, Length() - shown));
	InvalidateAll();
}

//----------------- Menu ---------------------------------------------------------------------------

// Scintilla's own context menu is not used: the view shows Android's floating toolbar.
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
	return "monospace";
}

int Platform::DefaultFontSize() {
	return 12;
}

unsigned int Platform::DoubleClickTime() {
	return 400;
}

void Platform::DebugDisplay(const char *) noexcept {
}

void Platform::DebugPrintf(const char *, ...) noexcept {
}

bool Platform::ShowAssertionPopUps(bool) noexcept {
	return false;
}

void Platform::Assert(const char *c, const char *file, int line) noexcept {
	__android_log_print(ANDROID_LOG_ERROR, "Inkpad", "Scintilla assertion [%s] failed at %s %d", c, file, line);
}
