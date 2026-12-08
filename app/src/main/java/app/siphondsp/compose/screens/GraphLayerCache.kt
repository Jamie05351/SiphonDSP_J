package app.siphondsp.compose.screens

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color

/**
 * A response graph's static drawing kept as two bitmaps, so a live-spectrum tick (about 30 a
 * second) copies them instead of drawing the grid, curves and overlays again:
 * - **behind:** what sits under the spectrum (keys, grid, markers)
 * - **front:** what sits over it (band areas, curves, overlays)
 *
 * [invalidate] whenever a static input changes. A recomposition does it, since those inputs are
 * read while composing. The draw also passes a [key] of the inputs read only in the draw phase
 * (size, dB range, morph position): a different key redraws the layers. The PEQ graph does the
 * same with its own cache (see renderPeqGraph).
 */
internal class GraphLayerCache {
    private var behind: Bitmap? = null
    private var front: Bitmap? = null
    private val behindCanvas = Canvas()
    private val frontCanvas = Canvas()
    private var drawnKey: Long? = null
    private var version = 0L

    /** Something the layers show has changed: redraw them on the next frame. */
    fun invalidate() {
        version++
    }

    /**
     * Draws the layers onto [nc] with [live] (the spectrum) between them, first redrawing them with
     * [drawBehind] and [drawFront] if [key] or [invalidate] says they're stale. False, having drawn
     * nothing, when the bitmaps can't be made (out of memory): then draw directly instead.
     */
    fun draw(
        nc: Canvas,
        width: Int,
        height: Int,
        key: Long,
        drawBehind: (Canvas) -> Unit,
        drawFront: (Canvas) -> Unit,
        live: (Canvas) -> Unit,
    ): Boolean {
        val w = width.coerceAtLeast(1)
        val h = height.coerceAtLeast(1)
        val b = ensure(behind, w, h)?.also { behind = it } ?: return false
        val f = ensure(front, w, h)?.also { front = it } ?: return false
        val fullKey = key * 31 + version
        if (fullKey != drawnKey) {
            b.eraseColor(Color.TRANSPARENT)
            f.eraseColor(Color.TRANSPARENT)
            behindCanvas.setBitmap(b)
            frontCanvas.setBitmap(f)
            drawBehind(behindCanvas)
            drawFront(frontCanvas)
            behindCanvas.setBitmap(null)
            frontCanvas.setBitmap(null)
            drawnKey = fullKey
        }
        nc.drawBitmap(b, 0f, 0f, null)
        live(nc)
        nc.drawBitmap(f, 0f, 0f, null)
        return true
    }

    /** Frees the bitmaps (the graph has left the screen, or no longer needs them). */
    fun recycle() {
        behind?.recycle()
        behind = null
        front?.recycle()
        front = null
        drawnKey = null
    }

    private fun ensure(existing: Bitmap?, w: Int, h: Int): Bitmap? {
        if (existing != null && !existing.isRecycled && existing.width == w && existing.height == h) return existing
        existing?.recycle()
        return runCatching { Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888) }.getOrNull()
    }
}
