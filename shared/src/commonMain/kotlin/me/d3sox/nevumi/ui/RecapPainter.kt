package me.d3sox.nevumi.ui

import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageShader
import androidx.compose.ui.graphics.ShaderBrush
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineHeightStyle
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/** What pages draw with; the text styles and covers are loaded before a page is drawn. */
internal class RecapPainter(val type: ElasticType, val measurer: TextMeasurer, val family: FontFamily, val images: Map<String, ImageBitmap>) {
    fun withImages(images: Map<String, ImageBitmap>) = RecapPainter(type, measurer, family, images)
}

/**
 * One recap page at a moment in [time], in seconds since it opened. Pages draw in units of which a phone is 360 wide, so the
 * screen, a desktop window and a shared image all show the same page. [top] and [bottom] stay free for the player's controls.
 */
internal class RecapCanvas(private val scope: DrawScope, val painter: RecapPainter, page: Size,
    val time: Float, val top: Float, val bottom: Float) : DrawScope by scope {
    val width = page.width
    val height = page.height
    val wide = width > height
    val type get() = painter.type
    val margin = 24f

    /** Draws [line] with the top left of its letters at [at]; [squash] shrinks it toward its bottom edge. */
    fun headline(line: ElasticLine, at: Offset, color: Color, squash: Float = 1f) = line.drawOn(this, at, color, squash)

    /** Draws the lines of [block] below [at]; [reveal] gives each line's height from 0 to 1, for lines that rise one after another. */
    fun headline(block: ElasticBlock, at: Offset, color: Color, reveal: (Int) -> Float = { 1f }) {
        var y = at.y
        block.lines.forEachIndexed { index, line ->
            headline(line, Offset(at.x, y), color, reveal(index))
            y += line.height + block.gap
        }
    }

    // Without a scope of their own for the block, which would hide this page's functions in it.
    fun clipped(bounds: Rect, block: () -> Unit) = scope.clipRect(bounds.left, bounds.top, bounds.right, bounds.bottom) { block() }
    fun turned(degrees: Float, center: Offset, block: () -> Unit) = scope.rotate(degrees, center) { block() }

    fun textWidth(text: String, size: Float): Float =
        painter.measurer.measure(text, TextStyle(fontFamily = painter.family, fontWeight = FontWeight.SemiBold, fontSize = (size * DETAIL).sp)).size.width / DETAIL

    /** Draws [text] below [at] and returns its height. */
    fun text(text: String, at: Offset, width: Float, size: Float, color: Color, align: TextAlign = TextAlign.Start, maxLines: Int = 4,
        alpha: Float = 1f): Float {
        // Measured larger than drawn, so rounded letter positions do not show once the page is scaled up.
        val layout = painter.measurer.measure(text, TextStyle(fontFamily = painter.family, fontWeight = FontWeight.SemiBold,
            fontSize = (size * DETAIL).sp, lineHeight = (size * DETAIL * LINE).sp, lineHeightStyle = LineHeightStyle(LineHeightStyle.Alignment.Center, LineHeightStyle.Trim.None), textAlign = align), TextOverflow.Ellipsis, maxLines = maxLines,
            constraints = Constraints.fixedWidth((width * DETAIL).roundToInt().coerceAtLeast(1)))
        if (alpha > 0f) withTransform({ translate(at.x, at.y); scale(1 / DETAIL, 1 / DETAIL, Offset.Zero) }) { drawText(layout, color, alpha = alpha) }
        return layout.size.height / DETAIL
    }

    /** Draws the cover at [path] into [bounds], or a sleeve with the initial of [name] for a song without one. */
    fun cover(path: String?, name: String, bounds: Rect, radius: Float, rotation: Float = 0f) {
        val image = path?.let { painter.images[it] }
        if (image == null) return sleeve(name, bounds, radius, rotation)
        val side = minOf(image.width, image.height).toFloat()
        // Painted rather than clipped, so round covers get smooth edges on every canvas.
        withTransform({
            rotate(rotation, bounds.center)
            translate(bounds.left, bounds.top)
            scale(bounds.width / side, bounds.height / side, Offset.Zero)
            translate((side - image.width) / 2, (side - image.height) / 2)
        }) {
            drawRoundRect(ShaderBrush(ImageShader(image)), Offset((image.width - side) / 2, (image.height - side) / 2), Size(side, side),
                CornerRadius(radius * side / bounds.width))
        }
    }

    private fun sleeve(name: String, bounds: Rect, radius: Float, rotation: Float) = turned(rotation, bounds.center) {
        val color = RecapColors.months[(name.fold(7) { hash, char -> hash * 31 + char.code } and 0x7fffffff) % 12]
        drawRoundRect(color, bounds.topLeft, bounds.size, CornerRadius(radius))
        for (ring in 1..4) drawCircle(RecapColors.ink.copy(alpha = .16f), bounds.minDimension * .115f * ring, bounds.center, style = Stroke(bounds.minDimension * .012f))
        val initial = name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: return@turned
        val line = type.fit(initial, bounds.width * .4f, bounds.height * .4f)
        headline(line, bounds.center - Offset(line.width / 2, line.height / 2), RecapColors.ink)
    }

    companion object {
        private const val DETAIL = 4f
        /** The height of a line of text, as a share of its size. */
        const val LINE = 1.25f
    }
}

/** Keeps what a page computes from its layout alone, so frames that only move on in time reuse it. */
internal class LayoutCache<T : Any> {
    private var kept: Pair<List<Float>, T>? = null
    fun get(canvas: RecapCanvas, compute: () -> T): T {
        val layout = listOf(canvas.width, canvas.height, canvas.top, canvas.bottom)
        return kept?.takeIf { it.first == layout }?.second ?: compute().also { kept = layout to it }
    }
}
