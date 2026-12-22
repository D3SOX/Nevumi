package me.d3sox.nevumi.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.drawscope.withTransform
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin

/** A year pressed into a record: each day is a ray as long as its listening, in the color of its month. */
internal class RecapDisc(days: List<Long>, monthStarts: List<Int>) {
    /** How far each day reaches, from 0 to 1. Short days are lifted a little, so they stay visible beside the longest. */
    val rays = (days.maxOrNull() ?: 0).coerceAtLeast(1).let { longest -> days.map { (it.toFloat() / longest).pow(.62f) } }
    val months = monthStarts.zipWithNext { start, end -> start until end }
    private val pressed = HashMap<Float, List<Path>>()

    /** The days of each month on a record of radius 1 with a hole of [hole], kept because a turning record draws them in every frame. */
    fun pressed(hole: Float): List<Path> = pressed.getOrPut(hole) { months.indices.map { month(it, Roll(Offset.Zero, hole, .95f - hole)) } }
}

/** The size of a round disc; [hole] is the share of its [radius] at which the rays start. */
internal class DiscShape(val center: Offset, val radius: Float, val hole: Float = .34f)

/** Draws the round [disc] turned by [turn] degrees; [drawn] is the share of the year already on it. */
internal fun DrawScope.disc(disc: RecapDisc, shape: DiscShape, turn: Float = 0f, drawn: Float = 1f, label: Boolean = true) {
    val center = shape.center
    drawCircle(RecapColors.ink, shape.radius, center)
    val hole = shape.radius * shape.hole
    val reach = shape.radius * .95f - hole
    // The first of January is at the top.
    if (drawn < 1f) roll(disc, Roll(center, hole, reach, turn), drawn)
    else withTransform({ translate(center.x, center.y); rotate(turn, Offset.Zero); scale(shape.radius, shape.radius, Offset.Zero) }) {
        disc.pressed(shape.hole).forEachIndexed { month, path -> drawPath(path, RecapColors.months[month]) }
    }
    val grooves = 11
    for (groove in 1..grooves) drawCircle(RecapColors.ink, hole + reach * groove / (grooves + 1), center, style = Stroke(shape.radius * .0075f))
    // Light falls on the record from the room, so the sheen stays put while the record turns.
    val sheen = Color.White.copy(alpha = .13f)
    drawCircle(Brush.sweepGradient(.02f to Color.Transparent, .1f to sheen, .19f to Color.Transparent, .52f to Color.Transparent,
        .6f to sheen, .69f to Color.Transparent, center = center), shape.radius, center)
    if (label) nevumiMark(center, hole * 1.05f, turn)
}

/** Nevumi's logo, which on the black record looks like the app's icon; [size] is the width of the icon it belongs to. */
internal fun DrawScope.nevumiMark(center: Offset, size: Float, turn: Float = 0f, letter: Color = RecapColors.lavender, dot: Color = RecapColors.mint) = rotate(turn, center) {
    fun at(x: Float, y: Float) = center + Offset(x - 256, y - 244) * (size / 512)
    val path = Path()
    listOf(at(160f, 352f), at(160f, 184f), at(352f, 352f), at(352f, 184f)).forEachIndexed { index, point ->
        if (index == 0) path.moveTo(point.x, point.y) else path.lineTo(point.x, point.y)
    }
    drawPath(path, letter, style = Stroke(48 * size / 512, cap = StrokeCap.Round, join = StrokeJoin.Round))
    drawCircle(dot, 20 * size / 512, at(256f, 116f))
}

/**
 * Where the days lie. At [flat] 0 they surround a hole of [hole] around [center]; toward 1 the ring opens at the bottom and rolls
 * out until the days stand side by side on the bottom edge of [bounds].
 */
internal class Roll(private val center: Offset, private val hole: Float, private val reach: Float, private val turn: Float = 0f,
    private val flat: Float = 0f, private val bounds: Rect = Rect.Zero) {
    private val length = mix(2 * PI.toFloat() * hole, bounds.width, flat)
    private val arc = 2 * PI.toFloat() * (1 - flat)
    private val anchor = Offset(mix(center.x, bounds.center.x, flat), mix(center.y - hole, bounds.bottom, flat))
    val height = mix(reach, bounds.height, flat)
    private val radians = turn * PI.toFloat() / 180

    /** The point [share] of the year along the ring and [out] of the full height above it. */
    fun point(share: Float, out: Float): Offset {
        val along = share - .5f
        val angle = along * arc
        val rise = out * height
        val opened = if (arc < .001f) Offset(along * length, -rise) else {
            val bend = length / arc
            Offset((bend + rise) * sin(angle), bend - (bend + rise) * cos(angle))
        }
        // A round ring lies the other way up, with the start of the year at the top.
        return if (flat > 0f) anchor + opened else {
            val whole = share * 2 * PI.toFloat() + radians
            center + Offset(sin(whole), -cos(whole)) * (hole + rise)
        }
    }
}

/**
 * The days of [month] along [roll], for the share of the year already [drawn]. [merged] turns them into one bar as high as [total]
 * says.
 */
private fun RecapDisc.month(month: Int, roll: Roll, drawn: Float = 1f, merged: Float = 0f, total: Float = 0f): Path {
    val path = Path()
    val days = months[month]
    for (day in days) {
        // The latest days are still growing while the year is drawn.
        val grown = spring(((drawn * (rays.size + 24) - day) / 24).coerceIn(0f, 1f))
        val out = mix(rays[day], total, merged) * grown
        if (out <= 0f) continue
        // Days stand apart, but overlap a little within a month's bar, so no gaps show between them.
        val left = (day + if (day == days.first || merged == 0f) .14f else -.02f) / rays.size
        val right = (day + 1 - if (day == days.last || merged == 0f) .14f else -.02f) / rays.size
        val start = roll.point(left, 0f)
        path.moveTo(start.x, start.y)
        for (corner in listOf(roll.point(left, out), roll.point(right, out), roll.point(right, 0f))) path.lineTo(corner.x, corner.y)
        path.close()
    }
    return path
}

/** Draws the days of [disc] along [roll]; [totals] has the height of each month's bar for when they are [merged]. */
internal fun DrawScope.roll(disc: RecapDisc, roll: Roll, drawn: Float = 1f, merged: Float = 0f, totals: List<Float> = emptyList()) =
    disc.months.indices.forEach { month -> drawPath(disc.month(month, roll, drawn, merged, totals.getOrElse(month) { 0f }), RecapColors.months[month]) }
