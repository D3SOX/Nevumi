package me.d3sox.nevumi.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.TextAutoSize
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.layout.layout
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.coerceAtLeast
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.flow.map
import me.d3sox.nevumi.app.LyricsState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.lyrics.LyricLine
import me.d3sox.nevumi.lyrics.Lyrics
import me.d3sox.nevumi.lyrics.LyricsPlace
import me.d3sox.nevumi.lyrics.lyricsPlace
import me.d3sox.nevumi.lyrics.placeAt
import me.d3sox.nevumi.resources.*
import org.jetbrains.compose.resources.stringResource

private val CoverMax = 420.dp
/** Two lines under the cover must leave it this much, and a single one [CoverMinOneLine], or it keeps all the room. */
private val CoverMinTwoLines = 160.dp
private val CoverMinOneLine = 120.dp
// The cover grows by up to a tenth with the beat, which this gap leaves room for.
private val LinesGap = 20.dp
private val LinesPadding = 6.dp
private val LineSize = 18.sp
/** Lines that are too long get smaller down to this, which fits one row more than [LineSize]. Not in sp, so that large system fonts fit too. */
private val LineSizeMin = 12.dp
private const val LINE_HEIGHT = 4 / 3f

/** The [cover] with the line of synced [lyrics] that is sung now below it, and the next one when both fit. */
@Composable
internal fun CoverWithLyrics(lyrics: LyricsState?, controller: MusicController, onLyrics: () -> Unit, modifier: Modifier,
    cover: @Composable (size: Dp) -> Unit) {
    // While the next song's lyrics load, their place stays, so the cover doesn't grow and shrink between two songs that both have some.
    val shown = remember { mutableStateOf(false) }
    if (lyrics != LyricsState.Loading) shown.value = lyrics is LyricsState.Available && lyrics.lyrics.synced
    BoxWithConstraints(modifier) {
        val (oneLine, twoLines) = LocalDensity.current.run { lyricsRoom(1) to lyricsRoom(2) }
        fun coverWith(lines: Dp) = minOf(maxWidth, maxHeight - LinesGap - lines, CoverMax)
        val lines = when {
            coverWith(twoLines) >= CoverMinTwoLines -> twoLines
            coverWith(oneLine) >= CoverMinOneLine -> oneLine
            else -> null
        }
        val room by animateDpAsState(if (shown.value && lines != null) LinesGap + lines else 0.dp, tween(320), label = "Lyrics below the cover")
        val size = minOf(maxWidth, maxHeight - room, CoverMax).coerceAtLeast(0.dp)
        Column(Modifier.fillMaxSize(), Arrangement.Center, Alignment.CenterHorizontally) {
            cover(size)
            if (room > 0.dp && lines != null) Box(Modifier.fillMaxWidth().height(room).clipToBounds()) {
                CurrentLyrics((lyrics as? LyricsState.Available)?.lyrics?.takeIf { it.synced }, controller, lines == twoLines, onLyrics,
                    Modifier.padding(top = LinesGap).fillMaxWidth().requiredHeight(lines))
            }
        }
    }
}

/** The height [rows] of lyrics need. The last 4 dp are for line heights that round up to whole pixels, which would otherwise cost a whole row. */
private fun Density.lyricsRoom(rows: Int) = maxOf(LineSize.toDp() * rows, LineSizeMin * (rows + 1)) * LINE_HEIGHT + LinesPadding * 2 + 4.dp

/** The line of synced [lyrics] that is sung now and the next one, at the lower edge of a cover that is drawn elsewhere. */
@Composable
internal fun LyricsOverCover(lyrics: LyricsState?, controller: MusicController, onLyrics: () -> Unit, modifier: Modifier) {
    val synced = (lyrics as? LyricsState.Available)?.lyrics?.takeIf { it.synced } ?: return
    Box(modifier, contentAlignment = Alignment.BottomCenter) {
        CurrentLyrics(synced, controller, twoLines = true, onLyrics, Modifier.fillMaxWidth().height(lyricsOverCoverHeight(lyrics)))
    }
}

/** The height [LyricsOverCover] takes, which is none without synced lyrics. */
@Composable
internal fun lyricsOverCoverHeight(lyrics: LyricsState?): Dp =
    if ((lyrics as? LyricsState.Available)?.lyrics?.synced == true) LocalDensity.current.lyricsRoom(2) else 0.dp

private data class ShownLines(val current: LyricLine, val next: LyricLine?)

@Composable
private fun CurrentLyrics(lyrics: Lyrics?, controller: MusicController, twoLines: Boolean, onLyrics: () -> Unit, modifier: Modifier) {
    val place = lyrics?.let { rememberLyricsPlace(it, controller) } ?: LyricsPlace(-1, -1)
    val shown = lyrics?.let { ShownLines(it.lines.getOrNull(place.line) ?: LyricLine(0, ""), it.lines.getOrNull(place.line + 1)) }
    AnimatedContent(shown, modifier.clip(RoundedCornerShape(16.dp)).testTag("current-lyrics")
        .clickable(enabled = lyrics != null, onClickLabel = stringResource(Res.string.lyrics_open), onClick = onLyrics), transitionSpec = {
        // The next line moves up into the place of the current one.
        (slideInVertically(tween(320)) { it / 2 } + fadeIn(tween(320))) togetherWith
            (slideOutVertically(tween(320)) { -it / 2 } + fadeOut(tween(160))) using SizeTransform(clip = true)
    }, label = "Current lyrics") { lines ->
        Column(Modifier.fillMaxSize().padding(horizontal = 4.dp, vertical = LinesPadding).clipToBounds(),
            if (twoLines) Arrangement.Top else Arrangement.Center, Alignment.CenterHorizontally) {
            if (lines == null) return@Column
            val color = MaterialTheme.colorScheme.onSurface
            val smallest = with(LocalDensity.current) { LineSizeMin.toSp() }
            // A long line takes the place of the next one too, and gets smaller when that isn't enough.
            Text(lyricText(lines.current, place.word.takeIf { lines == shown }, color), textAlign = TextAlign.Center, color = color,
                style = MaterialTheme.typography.titleMedium.copy(fontSize = LineSize, lineHeight = LINE_HEIGHT.em, fontWeight = FontWeight.SemiBold,
                    lineBreak = LineBreak.Heading),
                autoSize = TextAutoSize.StepBased(smallest, LineSize, 1.sp), overflow = TextOverflow.Ellipsis)
            if (twoLines && lines.next != null) Text(lyricText(lines.next, null, color), Modifier.hiddenUnlessItFits(), textAlign = TextAlign.Center,
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodyMedium.copy(lineHeight = 24.sp),
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Leaves the content out instead of cutting it off when there is less height left than it needs. */
private fun Modifier.hiddenUnlessItFits() = layout { measurable, constraints ->
    val content = measurable.measure(constraints.copy(maxHeight = Constraints.Infinity))
    if (content.height > constraints.maxHeight) layout(0, 0) {} else layout(content.width, content.height) { content.place(0, 0) }
}

@Composable
internal fun rememberLyricsPlace(lyrics: Lyrics, controller: MusicController): LyricsPlace {
    val places = remember(lyrics, controller) { controller.state.map { it.playback }.lyricsPlace(lyrics) }
    val initial = remember(lyrics, controller) { lyrics.placeAt(controller.state.value.playback.positionMs) }
    return key(lyrics) { places.collectWhileVisible(initial).value }
}

/** How much of the text color lines and words that aren't sung now keep. */
internal const val LYRICS_DIMMED = .5f

/** The [line], with the words after the [sung] one dimmed until they light up. Null shows the whole line alike, like lines without timed words. */
@Composable
internal fun lyricText(line: LyricLine, sung: Int?, color: Color): AnnotatedString {
    if (sung == null || line.words.isEmpty()) return AnnotatedString(line.text.ifBlank { "♪" })
    val reached by animateFloatAsState(sung + 1f, tween(200), label = "Sung words")
    return buildAnnotatedString {
        line.words.forEachIndexed { index, word ->
            val lit = (reached - index).coerceIn(0f, 1f)
            if (lit == 1f) append(word.text)
            else withStyle(SpanStyle(color = lerp(color.copy(alpha = LYRICS_DIMMED), color, lit))) { append(word.text) }
        }
    }
}
