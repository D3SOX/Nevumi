package me.d3sox.nevumi.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import me.d3sox.nevumi.app.AppState
import me.d3sox.nevumi.app.MusicController
import me.d3sox.nevumi.history.Listen
import me.d3sox.nevumi.history.deviceCalendar
import me.d3sox.nevumi.history.inRecapSeason
import me.d3sox.nevumi.history.listenedByDay
import me.d3sox.nevumi.history.monthStarts
import me.d3sox.nevumi.history.recapEvents
import me.d3sox.nevumi.history.recapYears
import me.d3sox.nevumi.history.suggestedRecapYear
import me.d3sox.nevumi.resources.Res
import me.d3sox.nevumi.resources.recap_hide
import me.d3sox.nevumi.resources.recap_open
import me.d3sox.nevumi.resources.recap_open_description
import org.jetbrains.compose.resources.stringResource

/** The year to offer with the record its card shows, and whether it holds enough to be offered on Home. */
private class RecapOffer(val year: Int, val disc: RecapDisc, val season: Boolean, val plays: Int)

@Composable
private fun rememberRecapOffer(listens: List<Listen>): RecapOffer? {
    // A running listen is saved every minute, which does not change the card noticeably.
    val latest = listens.firstOrNull()?.id
    return rememberDerived("recap-offer", emptyList(), listOf(listens.size, latest), initial = { null }) {
        val calendar = deviceCalendar()
        val now = kotlin.time.Clock.System.now().toEpochMilliseconds()
        val years = recapYears(listens, calendar)
        val year = suggestedRecapYear(years, now, calendar)
        val events = recapEvents(listens, year, now, calendar)
        if (events.isEmpty()) null else RecapOffer(year, RecapDisc(listenedByDay(events, year, calendar), monthStarts(year)),
            inRecapSeason(year, now, calendar), events.count { it.qualified })
    }
}

/** Opens the year in review from Statistics, at any time of the year. */
@Composable
internal fun StatisticsRecapCard(state: AppState) {
    rememberRecapOffer(state.listens)?.let { RecapCard(it) }
}

/** Offers the year in review on Home in December and January, until the user hides it. */
@Composable
internal fun HomeRecapCard(state: AppState, controller: MusicController) {
    val offer = rememberRecapOffer(state.listens) ?: return
    if (!offer.season || offer.plays < HOME_PLAYS || state.preferences.hiddenRecapYear >= offer.year) return
    Box(Modifier.padding(horizontal = 16.dp)) { RecapCard(offer) { controller.updatePreferences { it.copy(hiddenRecapYear = offer.year) } } }
}

@Composable
private fun RecapCard(offer: RecapOffer, hide: (() -> Unit)? = null) {
    val open = LocalOpenRecap.current
    val family = recapTextFamily()
    val shape = RoundedCornerShape(20.dp)
    Surface(Modifier.fillMaxWidth().heightIn(min = 116.dp).testTag("recap-card").clip(shape).clickable { open(offer.year) }, shape, RecapColors.lavender, RecapColors.ink) {
        Box(Modifier.heightIn(min = 116.dp)) {
            val disc = remember(offer) { offer.disc }
            Canvas(Modifier.matchParentSize()) {
                val radius = size.height * .78f
                disc(disc, DiscShape(Offset(size.width - radius * .72f, size.height * .62f), radius), turn = -40f)
            }
            Column(Modifier.align(Alignment.CenterStart).padding(start = 20.dp, top = 12.dp, bottom = 12.dp).fillMaxWidth(.56f), Arrangement.spacedBy(4.dp)) {
                Text(stringResource(Res.string.recap_open, offer.year.toString()), fontFamily = family, fontSize = 20.sp, lineHeight = 23.sp)
                Text(stringResource(Res.string.recap_open_description), style = MaterialTheme.typography.bodySmall)
            }
            if (hide != null) IconButton(hide, Modifier.align(Alignment.TopEnd), colors = IconButtonDefaults.iconButtonColors(contentColor = RecapColors.paper)) {
                Icon(AppIcon.CLOSE.vector, stringResource(Res.string.recap_hide))
            }
        }
    }
}

/** Fewer plays make a review too thin to advertise. */
private const val HOME_PLAYS = 25
