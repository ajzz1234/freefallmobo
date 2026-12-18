package dev.freefall.android.agent

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Region
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.os.Handler
import android.os.HandlerThread
import java.io.ByteArrayOutputStream

/** One frame ready to send: JPEG bytes, its size, and the screen it shows. */
class Frame(val jpeg: ByteArray, val width: Int, val height: Int, val screenW: Int, val screenH: Int, val front: String?)

/**
 * Screen frames for the brain. MediaProjection mirrors the screen into a
 * small virtual display (the system scales it: no full-size copies); without
 * it, the accessibility service's screenshot (slower, at most about 2 a
 * second). Password fields are painted over, and in Private mode everything
 * outside the bound app's windows (app/Sources/FreefallClient/Capture.swift
 * and SecureFieldMask.swift).
 */
class Capture(private val projection: MediaProjection?, private val agent: () -> AgentService?) {
    private val thread = HandlerThread("freefall-capture").apply { start() }
    private val handler = Handler(thread.looper)
    private var reader: ImageReader? = null
    private var display: VirtualDisplay? = null
    private var size: Pair<Int, Int>? = null
    @Volatile var stoppedBySystem = false
        private set
    @Volatile var lastError: String? = null
        private set
    private val black = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }

    val usesProjection: Boolean get() = projection != null && !stoppedBySystem

    init {
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stoppedBySystem = true
                lastError = "Screen capture was stopped (by you or Android). Freefall now uses slower accessibility screenshots."
            }
        }, handler)
    }

    private fun ensureDisplay(frameW: Int, screenW: Int, screenH: Int, dpi: Int) {
        val p = projection ?: return
        val w = frameW.coerceAtMost(screenW)
        val h = (w.toLong() * screenH / screenW).toInt()
        if (size == w to h && display != null) return
        val r = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
        val old = reader
        if (display == null) {
            display = p.createVirtualDisplay(
                "freefall", w, h, (dpi * w / screenW).coerceAtLeast(80),
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, handler,
            )
        } else {
            display!!.resize(w, h, (dpi * w / screenW).coerceAtLeast(80))
            display!!.surface = r.surface
        }
        reader = r
        size = w to h
        old?.close()
    }

    /**
     * Take one frame `frameW` pixels wide. Blocks briefly; call off the main
     * thread. `privatePackage`: only that app's windows show.
     */
    fun grab(frameW: Int, privatePackage: String?): Frame? {
        val a = agent()
        val (sw, sh) = a?.screenSize() ?: return null
        val front = a.frontPackage()
        if (privatePackage != null && front != privatePackage) return null
        val dpi = a.resources.displayMetrics.densityDpi
        val bmp: Bitmap = if (usesProjection) {
            try {
                ensureDisplay(frameW, sw, sh, dpi)
            } catch (e: Exception) {
                lastError = "Screen capture failed: ${e.message}"
                stoppedBySystem = true
                return null
            }
            fromReader() ?: return null
        } else {
            val full = a.screenshot() ?: run {
                lastError = "Android gave no screenshot (a secure app is in front, or too many screenshots)."
                return null
            }
            val w = frameW.coerceAtMost(full.width)
            val h = (w.toLong() * full.height / full.width).toInt()
            Bitmap.createScaledBitmap(full, w, h, true).also { if (it !== full) full.recycle() }
        }
        val out = if (bmp.isMutable) bmp else bmp.copy(Bitmap.Config.ARGB_8888, true).also { bmp.recycle() }
        mask(out, sw, sh, a, privatePackage)
        val jpeg = ByteArrayOutputStream(64 * 1024).use { s ->
            out.compress(Bitmap.CompressFormat.JPEG, 70, s)
            s.toByteArray()
        }
        val w = out.width
        val h = out.height
        out.recycle()
        lastError = null
        return Frame(jpeg, w, h, sw, sh, front)
    }

    private fun fromReader(): Bitmap? {
        val img = reader?.acquireLatestImage() ?: return lastBitmap?.copy(Bitmap.Config.ARGB_8888, true)
        try {
            val plane = img.planes[0]
            val pixelStride = plane.pixelStride
            val rowPadding = plane.rowStride - pixelStride * img.width
            val padded = Bitmap.createBitmap(img.width + rowPadding / pixelStride, img.height, Bitmap.Config.ARGB_8888)
            padded.copyPixelsFromBuffer(plane.buffer)
            val bmp = if (rowPadding == 0) padded else Bitmap.createBitmap(padded, 0, 0, img.width, img.height).also { padded.recycle() }
            lastBitmap?.recycle()
            lastBitmap = bmp.copy(Bitmap.Config.ARGB_8888, false)
            return if (bmp.isMutable) bmp else bmp.copy(Bitmap.Config.ARGB_8888, true)
        } finally {
            img.close()
        }
    }

    /** The screen did not change: the reader has no new image, so the last one is reused. */
    private var lastBitmap: Bitmap? = null

    private fun mask(b: Bitmap, sw: Int, sh: Int, a: AgentService, privatePackage: String?) {
        val sx = b.width.toFloat() / sw
        val sy = b.height.toFloat() / sh
        val c = Canvas(b)
        if (privatePackage != null) {
            val keep = Region()
            for (r in a.windowRects(privatePackage)) {
                keep.op(Rect((r.left * sx).toInt(), (r.top * sy).toInt(), (r.right * sx).toInt() + 1, (r.bottom * sy).toInt() + 1), Region.Op.UNION)
            }
            val outside = Region(0, 0, b.width, b.height)
            outside.op(keep, Region.Op.DIFFERENCE)
            val it = android.graphics.RegionIterator(outside)
            val r = Rect()
            while (it.next(r)) c.drawRect(r, black)
        }
        for (r in a.secureRects()) {
            c.drawRect(RectF(r.left * sx, r.top * sy, r.right * sx, r.bottom * sy), black)
        }
    }

    fun close() {
        handler.post {
            display?.release(); display = null
            reader?.close(); reader = null
            lastBitmap?.recycle(); lastBitmap = null
        }
        try {
            projection?.stop()
        } catch (_: Exception) {
        }
        thread.quitSafely()
    }
}
