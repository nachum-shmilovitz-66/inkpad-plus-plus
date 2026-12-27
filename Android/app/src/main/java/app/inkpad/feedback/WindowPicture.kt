package app.inkpad.feedback

import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Handler
import android.os.Looper
import android.view.PixelCopy
import android.view.Window
import java.io.ByteArrayOutputStream

class BitmapPicture(override val preview: Bitmap) : WindowPicture {
    override fun png(): ByteArray = ByteArrayOutputStream().also { preview.compress(Bitmap.CompressFormat.PNG, 100, it) }.toByteArray()
}

/** The window as it is on the screen now, or null. Answers on the main thread, some milliseconds later. */
fun takePicture(window: Window?, done: (WindowPicture?) -> Unit) {
    val view = window?.peekDecorView()
    if (view == null || view.width <= 0 || view.height <= 0) return done(null)
    val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
    try {
        PixelCopy.request(window, bitmap, { result ->
            // Without a surface to copy from, the window draws itself once more.
            if (result != PixelCopy.SUCCESS) view.draw(Canvas(bitmap))
            done(BitmapPicture(bitmap))
        }, Handler(Looper.getMainLooper()))
    } catch (_: IllegalArgumentException) { // no surface yet
        done(null)
    }
}
