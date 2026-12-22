package me.d3sox.nevumi.ui

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Canvas
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.drawscope.CanvasDrawScope
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.scale
import androidx.compose.ui.platform.LocalFontFamilyResolver
import androidx.compose.ui.platform.LocalLocaleList
import androidx.compose.ui.text.TextMeasurer
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.LayoutDirection

/** The pages [content] has something to show on, in the order they play. */
@Composable
internal fun recapPages(content: RecapContent): List<RecapPage> = listOfNotNull(
    coverPage(content), timePage(content),
    // A year can consist of a listen that has only just started.
    if (content.recap.report.listenedMs > 0) monthsPage(content) else null,
    if (content.genres.isNotEmpty()) genresPage(content) else null,
    if (content.songs.isNotEmpty()) songPage(content) else null,
    if (content.songs.size > 1) songsPage(content) else null,
    if (content.artists.isNotEmpty()) artistPage(content) else null,
    if (content.artists.size > 1) artistsPage(content) else null,
    if (content.albums.isNotEmpty()) albumsPage(content) else null,
    summaryPage(content))

/** Loads the covers of [content] and the fonts. Text is measured with the fonts of the app, so pages are painted on its thread only. */
@Composable
internal fun rememberRecapPainter(content: RecapContent): RecapPainter {
    val images by produceState(emptyMap<String, ImageBitmap>(), content) { value = content.loadCovers() }
    val resolver = LocalFontFamilyResolver.current
    // Pages have their own units, so text is measured for them rather than for the screen.
    val locales = LocalLocaleList.current
    val measurer = remember(resolver, locales) { TextMeasurer(resolver, locales, Density(1f), LayoutDirection.Ltr, cacheSize = 512) }
    val family = recapTextFamily()
    val type = rememberElasticType(measurer)
    return remember(images, measurer) { RecapPainter(type, measurer, family, images) }
}

/** Draws [page] over the whole canvas, however large it is; [top] and [bottom] are the pixels its controls cover. */
internal fun DrawScope.paintRecapPage(page: RecapPage, painter: RecapPainter, time: Float, top: Float, bottom: Float) {
    val whole = size
    val unit = recapUnit(whole)
    drawRect(page.field)
    scale(unit, unit, Offset.Zero) { page.paint(RecapCanvas(this, painter, whole / unit, time, top / unit, bottom / unit)) }
}

/** How many pixels a page's unit takes: a phone is 360 units wide, and a window at least 480 units high. */
internal fun recapUnit(size: Size): Float = if (size.width > size.height) minOf(size.height / 480f, size.width / 760f)
    else minOf(size.width / 360f, size.height / 620f)

/** The part of a shared image above the page, in its units, where Nevumi signs it. */
private const val SIGNATURE = 60f

/** Draws [page] as it is shared: settled, and signed with Nevumi's icon where the player has its controls. Pages that do not name the [year] get it there too. */
internal fun DrawScope.paintRecapImage(page: RecapPage, painter: RecapPainter, year: Int) {
    val unit = recapUnit(size)
    paintRecapPage(page, painter, RECAP_SETTLED, SIGNATURE * unit, 0f)
    val whole = size
    scale(unit, unit, Offset.Zero) {
        drawRoundRect(if (page.field == RecapColors.ink) RecapColors.lavender else RecapColors.ink, Offset(24f, 20f), Size(30f, 30f), CornerRadius(8.5f))
        if (page.field == RecapColors.ink) nevumiMark(Offset(39f, 35f), 30f, letter = RecapColors.ink, dot = RecapColors.ink) else nevumiMark(Offset(39f, 35f), 30f)
        RecapCanvas(this, painter, whole / unit, RECAP_SETTLED, 0f, 0f).apply {
            text("Nevumi", Offset(62f, 24f), 160f, 17f, page.ink)
            if (page.id != "cover" && page.id != "summary") text(year.toString(), Offset(width - 24f - 100f, 24f), 100f, 17f, page.ink, TextAlign.End)
        }
    }
}

/** A square cover for the recap playlist: the year's record above its number. */
internal fun renderRecapCover(content: RecapContent, painter: RecapPainter): ImageBitmap {
    val image = ImageBitmap(720, 720)
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(image), Size(720f, 720f)) {
        drawRect(RecapColors.lavender)
        disc(content.disc, DiscShape(Offset(420f, 300f), 380f))
        val year = painter.type.fill(content.recap.year.toString(), 640f, 190f)
        // The number stands on a strip of the background, so the record does not swallow it.
        drawRect(RecapColors.lavender, Offset(0f, 470f), Size(720f, 250f))
        year.drawOn(this, Offset(40f, 495f), RecapColors.ink, 1f)
    }
    return image
}

/** [page] as an image of 1080 by 1920 pixels, the size of a phone story. */
internal fun renderRecapImage(page: RecapPage, painter: RecapPainter, year: Int): ImageBitmap {
    val image = ImageBitmap(1080, 1920)
    CanvasDrawScope().draw(Density(1f), LayoutDirection.Ltr, Canvas(image), Size(1080f, 1920f)) { paintRecapImage(page, painter, year) }
    return image
}
