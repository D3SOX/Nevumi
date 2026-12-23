package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.withTransform
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontVariation
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.anybody
import org.jetbrains.compose.resources.Font
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

// Anybody by Tyler Finck, SIL Open Font License: composeResources/files/LICENSE-ANYBODY.
@Composable
private fun anybody(weight: Int, width: Float) = FontFamily(Font(Res.font.anybody, FontWeight(weight),
    variationSettings = FontVariation.Settings(FontVariation.weight(weight), FontVariation.width(width))))

/** The recap's running text: the same typeface as its headlines, at its normal width. */
@Composable
internal fun recapTextFamily(): FontFamily = anybody(600, 92f)

/**
 * Sets headlines that fill the space they are given. The typeface has a width axis, so a short name grows wide and a long one
 * narrows before anything is scaled.
 */
@Composable
internal fun rememberElasticType(measurer: TextMeasurer): ElasticType {
    val families = (50..150 step 10).map { anybody(900, it.toFloat()) }
    return remember(measurer) { ElasticType(families, measurer) }
}

internal class ElasticType(private val families: List<FontFamily>, private val measurer: TextMeasurer) {
    /** The ways to break a text into lines, which a page asks for in every frame. */
    private val breaks = HashMap<Pair<String, Int>, List<List<String>>>()

    private fun cut(text: String, index: Int): ElasticText {
        val layout = measurer.measure(text, TextStyle(fontFamily = families[index], fontWeight = FontWeight.Black, fontSize = SIZE.sp,
            // The narrow cuts are drawn so tight that their letters touch once they are stretched.
            letterSpacing = (mix(.028f, -.02f, index / families.lastIndex.toFloat()) * SIZE).sp), softWrap = false, maxLines = 1)
        val em = SIZE * layout.layoutInput.density.density
        return ElasticText(layout, em, text.maxOfOrNull(::ascent) ?: 0f, text.maxOfOrNull(::descent) ?: 0f)
    }

    /** The cut of [text] whose own proportions come closest to [aspect], width divided by height. */
    private fun closest(text: String, aspect: Float): ElasticText {
        // Wider cuts are always wider, so the closest is next to where the aspect falls between two of them.
        var low = 0
        var high = families.lastIndex
        while (high - low > 1) {
            val middle = (low + high) / 2
            if (cut(text, middle).aspect < aspect) low = middle else high = middle
        }
        return listOf(cut(text, low), cut(text, high)).minBy { abs(ln(it.aspect / aspect)) }
    }

    /** [text] stretched to [width] by [height]; only a text too short even for the widest cut ends before [width]. */
    fun fill(text: String, width: Float, height: Float): ElasticLine {
        val cut = closest(text, width / height)
        val scale = height / cut.height
        return ElasticLine(cut, minOf(width / cut.width, scale * 1.5f), scale)
    }

    /** [text] as wide as [width] and at most [height] high, without distorting the letters noticeably. */
    fun fit(text: String, width: Float, height: Float): ElasticLine {
        val cut = closest(text, width / height)
        val narrow = width / cut.width
        val tall = height / cut.height
        return if (narrow > tall) ElasticLine(cut, minOf(narrow, tall * DISTORTION), tall)
            else ElasticLine(cut, narrow, minOf(tall, narrow * DISTORTION))
    }

    /** Breaks [text] into up to [maxLines] lines that together cover as much of [width] by [height] as they can. */
    fun poster(text: String, width: Float, height: Float, maxLines: Int = 4, gap: Float = height * .035f): ElasticBlock {
        val breaks = breaks.getOrPut(text to maxLines) {
            val words = text.split(' ').filter { it.isNotEmpty() }.ifEmpty { listOf(text) }
            (1..minOf(maxLines, words.size)).map { balanced(words, it) }
        }
        return breaks.map { lines ->
            val row = (height - gap * (lines.size - 1)) / lines.size
            ElasticBlock(lines.map { fit(it, width, row) }, gap)
        }.maxBy { block -> block.lines.sumOf { (it.width * it.height).toDouble() } }
    }

    private companion object {
        const val SIZE = 100f
        /** How much taller or wider than drawn a letter may get before it looks stretched. */
        const val DISTORTION = 1.3f

        // The typeface's own heights, as shares of the font size; other scripts come from a system font with taller letters.
        fun ascent(char: Char) = when (char) {
            in "acegmnopqrsuvwxyz.,-:" -> .605f
            in 'A'..'Z', in '0'..'9' -> .682f
            in ' '..'~' -> .787f
            else -> .92f
        }
        fun descent(char: Char) = when (char) {
            in "()" -> .28f
            in "gjpqy[]{}" -> .24f
            in ",;Q" -> .2f
            in ' '..'~' -> .01f
            else -> .14f
        }
    }
}

/** Splits [words] into [count] lines whose longest is as short as possible. */
private fun balanced(words: List<String>, count: Int): List<String> {
    val ends = words.runningFold(0) { end, word -> end + word.length + 1 }
    // How long the longest line gets and where the first one ends, for the words from an index on in a number of lines.
    // Trying every combination of breaks instead would hold up the first frame of a long title.
    val splits = HashMap<Pair<Int, Int>, Pair<Int, Int>>()
    fun split(from: Int, lines: Int): Pair<Int, Int> = splits.getOrPut(from to lines) {
        if (lines == 1) ends.last() - ends[from] to words.size
        else (from + 1..words.size - lines + 1).map { maxOf(ends[it] - ends[from], split(it, lines - 1).first) to it }.minBy { it.first }
    }
    var from = 0
    return (count downTo 1).map { lines ->
        val end = split(from, lines).second
        words.subList(from, end).joinToString(" ").also { from = end }
    }
}

/** One cut of a text at the size it was measured in; [height] covers only what its letters reach. */
internal class ElasticText(val layout: TextLayoutResult, private val em: Float, private val ascent: Float, descent: Float) {
    val width = layout.size.width.toFloat().coerceAtLeast(1f)
    val height = (ascent + descent) * em
    val aspect get() = width / height
    val top get() = layout.firstBaseline - ascent * em
}

internal class ElasticLine(private val text: ElasticText, private val scaleX: Float, private val scaleY: Float) {
    val width = text.width * scaleX
    val height = text.height * scaleY

    /** Draws the line with the top left of its letters at [at]; [squash] shrinks it toward its bottom edge. */
    fun drawOn(scope: DrawScope, at: Offset, color: Color, squash: Float) {
        if (squash > .01f) scope.withTransform({
            translate(at.x, at.y + height * (1 - squash))
            scale(scaleX, scaleY * squash, Offset.Zero)
        }) { drawText(text.layout, color, Offset(0f, -text.top)) }
    }
}

internal class ElasticBlock(val lines: List<ElasticLine>, val gap: Float) {
    val height = lines.sumOf { it.height.toDouble() }.toFloat() + gap * (lines.size - 1)
}

/** 0 before [start], 1 after [start] + [duration], both in seconds. */
internal fun progress(time: Float, start: Float, duration: Float) = ((time - start) / duration).coerceIn(0f, 1f)
/** Fast in, slow out. */
internal fun settle(value: Float) = 1 - (1 - value).pow(4)
/** Settles after overshooting by about a tenth. */
internal fun spring(value: Float): Float { val rest = value - 1; return 1 + 2.7f * rest * rest * rest + 1.7f * rest * rest }
internal fun smooth(value: Float) = value * value * (3 - 2 * value)
internal fun mix(from: Float, to: Float, share: Float) = from + (to - from) * share
