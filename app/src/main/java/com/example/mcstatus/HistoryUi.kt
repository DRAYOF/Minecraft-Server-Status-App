package com.example.mcstatus

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.SizeTransform
import androidx.compose.animation.scaleIn
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.ui.composed
import androidx.compose.ui.platform.LocalContext
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.FastOutLinearInEasing
import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.clickable
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private fun fmtDur(ms: Long): String {
    val m = ms / 60_000
    return when {
        m < 1 -> "<1m"
        m < 60 -> "${m}m"
        else -> "${m / 60}h ${m % 60}m"
    }
}

private fun fmtWhen(ms: Long): String = TimeFmt.dateTime(ms)
private fun fmtDay(ms: Long): String = SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(Date(ms))
private fun fmtHour(h: Int): String = TimeFmt.hour(h)
private fun fmtWeekday(ms: Long): String = SimpleDateFormat("EEE", Locale.getDefault()).format(Date(ms))
private fun fmtFullWeekday(ms: Long): String = SimpleDateFormat("EEEE", Locale.getDefault()).format(Date(ms))
private fun fmtLongDay(ms: Long): String = SimpleDateFormat("EEEE d MMM", Locale.getDefault()).format(Date(ms))

private val AvgOrange: Color get() = Accent.color
private val GridColor = Color(0xFF2A2A2A)
private val AxisColor = Color(0xFF333333)
private val SelectBg = Color(0xFF1D1D1D)
private val DetailBg = Color(0xFF171717)
private val DetailLine = Color(0xFF262626)

@Composable
private fun LegendChip(color: Color, swatchW: androidx.compose.ui.unit.Dp, label: String) {
    Row(
        Modifier.background(Color(0xFF1A1A1A), RoundedCornerShape(10.dp))
            .border(1.dp, Color(0xFF2A2A2A), RoundedCornerShape(10.dp)).padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.width(swatchW).height(10.dp).background(color, RoundedCornerShape(2.dp)))
        Text(" $label", fontSize = 11.sp, color = Color(0xFFBDBDBD))
    }
}

@Composable
private fun DetailRow(k: String, v: String) = InfoRow(k, AnnotatedString(v), vertical = 5.dp)

/**
 * This week's playtime per day as white bars, with the member's weekday average as slim orange bars once
 * enough data exists. Tapping a day shows that day's total and the weekday average underneath.
 */
@Composable
private fun WeekBars(w: WeekStats, title: String, onHold: () -> Unit) = Column {
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    var sel by remember(w.dayStarts[0]) { mutableStateOf(w.today.coerceIn(0, 6)) }
    val avg = w.avgMs
    // Round the top of the scale up to a whole hour so the label is tidy.
    val peak = maxOf(w.dayMs.maxOrNull() ?: 0L, avg?.maxOrNull() ?: 0L)
    val topH = maxOf(1L, (peak + 3_599_999L) / 3_600_000L)
    val top = topH * 3_600_000f
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        LegendChip(Color.White.copy(alpha = 0.85f), 10.dp, "Played")
        if (avg != null) { Spacer(Modifier.width(6.dp)); LegendChip(AvgOrange, 6.dp, "Average") }
    }
    Spacer(Modifier.height(Gap.Block))
    val measurer = rememberTextMeasurer()
    val valueStyle = TextStyle(color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.SemiBold)
    val chartH = 120.dp
    val headroom = 20.dp // clear space above the tallest bar so its time label never overlaps it
    Row {
        // Hour labels, one per gridline.
        Box(Modifier.width(26.dp).height(chartH + headroom)) {
            for (h in 0..topH.toInt()) Text(
                if (h == 0) "0" else "${h}h", fontSize = 10.sp, color = dim,
                modifier = Modifier.offset(y = headroom + chartH * (1f - h / topH.toFloat()) - 6.dp),
            )
        }
        Column(Modifier.weight(1f)) {
            Canvas(
                Modifier.fillMaxWidth().height(chartH + headroom).pointerInput(w) {
                    detectTapGestures(
                        onLongPress = { onHold() },
                        onTap = { o -> sel = (o.x / (size.width / 7f)).toInt().coerceIn(0, 6) },
                    )
                }
            ) {
                val slot = size.width / 7f
                val head = headroom.toPx()
                val plotH = size.height - head // bars and gridlines use only the area below the headroom
                val dash = PathEffect.dashPathEffect(floatArrayOf(6f, 6f))
                for (h in 1..topH.toInt()) {
                    val y = head + plotH * (1f - h / topH.toFloat())
                    drawLine(GridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f, pathEffect = dash)
                }
                drawLine(AxisColor, Offset(0f, size.height), Offset(size.width, size.height), strokeWidth = 1.5f)
                // Soft highlight behind the selected day.
                drawRoundRect(
                    SelectBg, Offset(sel * slot + slot * 0.06f, 0f), Size(slot * 0.88f, size.height),
                    CornerRadius(10.dp.toPx()),
                )
                for (i in 0 until 7) {
                    val selected = i == sel
                    val barW = slot * 0.6f
                    val x = i * slot + (slot - barW) / 2f
                    val h = plotH * (w.dayMs[i] / top)
                    if (w.dayMs[i] > 0)
                        drawRoundRect(
                            if (selected) Color.White else Color.White.copy(alpha = 0.42f),
                            Offset(x, size.height - h), Size(barW, h), CornerRadius(6.dp.toPx()),
                        )
                    else
                        drawRoundRect(AxisColor, Offset(i * slot + slot * 0.25f, size.height - 3f), Size(slot * 0.5f, 3f), CornerRadius(2f))
                    // Weekday average: a slim orange bar over the played bar, outlined so it stands apart.
                    var ah = 0f
                    if (avg != null && avg[i] > 0) {
                        val aw = slot * 0.18f
                        ah = plotH * (avg[i] / top)
                        val ax = i * slot + (slot - aw) / 2f
                        drawRoundRect(PanelColor, Offset(ax - 1.5f, size.height - ah - 1.5f), Size(aw + 3f, ah + 1.5f), CornerRadius(5.dp.toPx()))
                        drawRoundRect(
                            AvgOrange.copy(alpha = if (selected) 1f else 0.85f),
                            Offset(ax, size.height - ah), Size(aw, ah), CornerRadius(4.dp.toPx()),
                        )
                    }
                    // Played time above the selected bar.
                    if (selected && i <= w.today) {
                        val label = measurer.measure(fmtDur(w.dayMs[i]), valueStyle)
                        val y = (size.height - maxOf(h, ah) - label.size.height - 4.dp.toPx()).coerceAtLeast(0f)
                        // Centered on the bar, but kept inside the chart at the left and right edges.
                        val lx = (i * slot + (slot - label.size.width) / 2f)
                            .coerceIn(0f, maxOf(0f, size.width - label.size.width))
                        drawText(label, topLeft = Offset(lx, y))
                    }
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp)) {
                for (i in 0 until 7) Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                    val selected = i == sel
                    Text(
                        fmtWeekday(w.dayStarts[i]), fontSize = 11.sp,
                        color = if (selected) Color.Black else dim,
                        fontWeight = if (selected || i == w.today) FontWeight.Bold else FontWeight.Normal,
                        modifier = if (selected)
                            Modifier.background(Color.White, RoundedCornerShape(9.dp)).padding(horizontal = 7.dp, vertical = 1.dp)
                        else Modifier,
                    )
                }
            }
        }
    }
    // Breakdown for the tapped day.
    Spacer(Modifier.height(Gap.Block))
    val dayName = fmtFullWeekday(w.dayStarts[sel])
    Column(
        Modifier.fillMaxWidth().background(DetailBg, RoundedCornerShape(10.dp))
            .border(1.dp, DetailLine, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Text(
            fmtLongDay(w.dayStarts[sel]) + (if (sel == w.today) " · today" else ""),
            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(Gap.Line))
        if (sel > w.today) DetailRow("Played", "not yet")
        else {
            DetailRow("Played", fmtDur(w.dayMs[sel]))
            DetailRow("Sessions", w.daySessions[sel].toString())
        }
        if (avg != null) {
            val n = w.avgCounts[sel]
            InfoRow(
                "$dayName average",
                buildAnnotatedString {
                    withStyle(SpanStyle(color = AvgOrange, fontWeight = FontWeight.SemiBold)) { append(fmtDur(avg[sel])) }
                    withStyle(SpanStyle(color = dim)) { append(" · $n ${if (n == 1) "day" else "days"}") }
                },
                vertical = 5.dp,
            )
            // Played vs usual for this weekday.
            if (sel <= w.today && avg[sel] > 0) {
                val ratio = (w.dayMs[sel].toFloat() / avg[sel]).coerceIn(0f, 1f)
                Spacer(Modifier.height(Gap.Item))
                Box(Modifier.fillMaxWidth().height(12.dp)) {
                    Box(Modifier.fillMaxWidth().height(6.dp).align(Alignment.CenterStart).background(DetailLine, RoundedCornerShape(3.dp)))
                    Box(Modifier.fillMaxWidth(ratio).height(6.dp).align(Alignment.CenterStart).background(Color.White, RoundedCornerShape(3.dp)))
                    Box(Modifier.width(2.dp).height(12.dp).align(Alignment.CenterEnd).background(AvgOrange))
                }
                val diff = w.dayMs[sel] - avg[sel]
                Text(
                    when {
                        kotlin.math.abs(diff) < 60_000L -> "Right on a usual $dayName"
                        diff < 0 -> "${fmtDur(-diff)} below a usual $dayName"
                        else -> "${fmtDur(diff)} above a usual $dayName"
                    },
                    style = MaterialTheme.typography.bodySmall, color = dim, modifier = Modifier.padding(top = Gap.Line),
                )
            }
        } else {
            Text(
                (AVG_MIN_DAYS - w.daysCollected).let { "Averages in $it ${if (it == 1) "day" else "days"}" },
                style = MaterialTheme.typography.bodySmall, color = dim,
            )
        }
        // Every session started on this day, earliest first.
        val list = w.daySpans[sel]
        if (list.isNotEmpty()) {
            Spacer(Modifier.height(Gap.Item))
            Box(Modifier.fillMaxWidth().height(1.dp).background(DetailLine))
            Spacer(Modifier.height(Gap.Item))
            for (p in list) SessionRow(p)
        }
    }
}

/** One session: start to end on the left, time played on the right. Green while still playing. */
@Composable
private fun SessionRow(p: PlaySession) {
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth().padding(vertical = Gap.Line), verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(6.dp).background(if (p.open) OnlineGreen else Color.White.copy(alpha = 0.42f), RoundedCornerShape(3.dp))
        )
        Text(
            TimeFmt.time(p.start) + " – " + (if (p.open) "now" else TimeFmt.time(p.end)),
            Modifier.weight(1f).padding(start = Gap.Item),
            style = MaterialTheme.typography.bodyMedium, color = if (p.open) OnlineGreen else dim,
        )
        Text(fmtDur(p.playedMs), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
    }
}

/** How far a finger must travel sideways to flip to the next or previous week / month. */
private val SwipeDistance = 56.dp

/** Swipe right = [onPrev] (older), swipe left = [onNext] (newer). Long-press anywhere = [onHold]. */
private fun Modifier.swipeAndHold(onPrev: () -> Unit, onNext: () -> Unit, onHold: () -> Unit) = composed {
    val prev by rememberUpdatedState(onPrev)
    val next by rememberUpdatedState(onNext)
    val hold by rememberUpdatedState(onHold)
    this
        .pointerInput(Unit) {
            var dx = 0f
            detectHorizontalDragGestures(
                onDragStart = { dx = 0f },
                onDragEnd = {
                    if (dx > SwipeDistance.toPx()) prev() else if (dx < -SwipeDistance.toPx()) next()
                },
            ) { change, d -> change.consume(); dx += d }
        }
        .pointerInput(Unit) { detectTapGestures(onLongPress = { hold() }) }
}

/** "This week", "Last week", or the dates, e.g. "1–7 Dec" / "29 Dec – 4 Jan". */
private fun weekTitle(offset: Int, w: WeekStats): String = when (offset) {
    0 -> "This week"
    -1 -> "Last week"
    else -> {
        val a = w.dayStarts[0]; val b = w.dayStarts[6]
        val sameMonth = SimpleDateFormat("MM", Locale.getDefault()).let { it.format(Date(a)) == it.format(Date(b)) }
        if (sameMonth) SimpleDateFormat("d", Locale.getDefault()).format(Date(a)) + "–" + fmtShortDay(b)
        else fmtShortDay(a) + " – " + fmtShortDay(b)
    }
}

private fun fmtShortDay(ms: Long): String = SimpleDateFormat("d MMM", Locale.getDefault()).format(Date(ms))
private fun fmtMonth(ms: Long): String = SimpleDateFormat("MMMM yyyy", Locale.getDefault()).format(Date(ms))

/**
 * The playtime chart on a player card. Week view: swipe left/right for newer/older weeks.
 * Long-press switches to the month view, which also swipes; tapping a week there opens that week.
 */
@Composable
fun PlaytimeChart(key: String, log: PlayLog) {
    var monthMode by rememberSaveable(key) { mutableStateOf(false) }
    var weekOff by rememberSaveable(key) { mutableIntStateOf(0) }
    var monthOff by rememberSaveable(key) { mutableIntStateOf(0) }
    // Which view and page to show; the slide direction follows the change in page.
    val page = if (monthMode) Page(true, monthOff) else Page(false, weekOff)
    AnimatedContent(
        targetState = page,
        transitionSpec = {
            val spec = if (initialState.month != targetState.month) {
                // Switching between week and month: a quick cross-fade with a slight zoom.
                (fadeIn(tween(CARD_ANIM_MS, easing = CardEasing)) + scaleIn(tween(CARD_ANIM_MS, easing = CardEasing), initialScale = 0.96f))
                    .togetherWith(fadeOut(tween(CARD_ANIM_MS / 2)))
            } else {
                val older = targetState.offset < initialState.offset
                (slideInHorizontally(tween(CARD_ANIM_MS, easing = CardEasing)) { w -> if (older) -w else w } +
                    fadeIn(tween(CARD_ANIM_MS)))
                    .togetherWith(
                        slideOutHorizontally(tween(CARD_ANIM_MS, easing = CardEasing)) { w -> if (older) w else -w } +
                            fadeOut(tween(CARD_ANIM_MS / 2))
                    )
            }
            spec.using(SizeTransform(clip = true) { _, _ -> tween(CARD_ANIM_MS, easing = CardEasing) })
        },
        label = "playtime",
    ) { p ->
        if (!p.month) {
            val w = remember(log, p.offset) { log.week(p.offset) }
            Box(
                Modifier.swipeAndHold(
                    onPrev = { if (weekOff > log.firstWeek) weekOff-- },
                    onNext = { if (weekOff < 0) weekOff++ },
                    onHold = { monthOff = monthOffsetOf(w.dayStarts[3]); monthMode = true },
                )
            ) { WeekBars(w, weekTitle(p.offset, w)) { monthOff = monthOffsetOf(w.dayStarts[3]); monthMode = true } }
        } else {
            val ms = remember(log, p.offset) { log.month(p.offset) }
            Box(
                Modifier.swipeAndHold(
                    onPrev = { if (monthOff > log.firstMonth) monthOff-- },
                    onNext = { if (monthOff < 0) monthOff++ },
                    onHold = { monthMode = false },
                )
            ) {
                MonthGrid(ms, focused = weekOff) { off ->
                    weekOff = off.coerceIn(log.firstWeek, 0)
                    monthMode = false
                }
            }
        }
    }
}

private data class Page(val month: Boolean, val offset: Int)

/** Month offset (0 = this month) of the month holding [t]. A week belongs to the month of its Thursday. */
private fun monthOffsetOf(t: Long): Int {
    val a = java.util.Calendar.getInstance().apply { timeInMillis = t }
    val b = java.util.Calendar.getInstance()
    return (a.get(java.util.Calendar.YEAR) - b.get(java.util.Calendar.YEAR)) * 12 +
        a.get(java.util.Calendar.MONTH) - b.get(java.util.Calendar.MONTH)
}

/**
 * A month as a calendar: one row per week, each day shaded by how long they played, the week's total
 * on the right. Tapping a row opens that week. The week last looked at is outlined.
 */
@Composable
private fun MonthGrid(ms: MonthStats, focused: Int, onWeek: (Int) -> Unit) = Column {
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val peak = maxOf(1L, ms.weeks.maxOf { it.dayMs.max() })
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(fmtMonth(ms.monthStart), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        Text(fmtDur(ms.totalMs), style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold)
        Text(" · ${ms.sessions} ${if (ms.sessions == 1) "session" else "sessions"}", style = MaterialTheme.typography.bodyMedium, color = dim)
    }
    Spacer(Modifier.height(Gap.Block))
    Row(Modifier.padding(horizontal = 6.dp)) {
        for (d in listOf("M", "T", "W", "T", "F", "S", "S"))
            Text(d, Modifier.weight(1f), fontSize = 11.sp, color = dim, textAlign = TextAlign.Center)
        Spacer(Modifier.width(MonthTotalW))
    }
    Spacer(Modifier.height(Gap.Line))
    for (wk in ms.weeks) {
        val future = wk.weekOffset > 0
        val isFocused = wk.weekOffset == focused
        Row(
            Modifier.fillMaxWidth().padding(vertical = 2.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(if (isFocused) SelectBg else Color.Transparent)
                .border(1.dp, if (isFocused) DetailLine else Color.Transparent, RoundedCornerShape(10.dp))
                .clickable(enabled = !future) { onWeek(wk.weekOffset) }
                .padding(horizontal = 6.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            for (i in 0 until 7) Box(Modifier.weight(1f).padding(2.dp).aspectRatio(1f), contentAlignment = Alignment.Center) {
                val f = (wk.dayMs[i].toFloat() / peak).coerceIn(0f, 1f)
                Box(
                    Modifier.fillMaxSize().background(
                        if (wk.dayMs[i] > 0) Color.White.copy(alpha = 0.12f + 0.78f * f) else Color(0xFF1C1C1C),
                        RoundedCornerShape(6.dp),
                    )
                )
                Text(
                    SimpleDateFormat("d", Locale.getDefault()).format(Date(wk.dayStarts[i])), fontSize = 11.sp,
                    color = when {
                        !wk.inMonth[i] -> dim.copy(alpha = 0.35f)
                        f > 0.55f -> Color.Black
                        else -> MaterialTheme.colorScheme.onSurface
                    },
                    fontWeight = if (f > 0.55f) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
            Text(
                if (future) "" else fmtDur(wk.totalMs), Modifier.width(MonthTotalW), fontSize = 12.sp,
                textAlign = TextAlign.End, fontWeight = FontWeight.SemiBold,
                color = if (wk.totalMs > 0) MaterialTheme.colorScheme.onSurface else dim,
            )
        }
    }
}

private val MonthTotalW = 64.dp

@Composable
fun MemberCard(
    m: MemberStats, onlineNow: Boolean, expanded: Boolean, onToggle: () -> Unit,
    onMerge: () -> Unit, onSplit: () -> Unit,
    onEditUuid: () -> Unit, onRefreshName: () -> Unit, refreshingName: Boolean,
) {
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    // Collapsed by default: tap the header to show the full stats. Only one card is open at a time.
    val chevron by animateFloatAsState(if (expanded) 180f else 0f, tween(CARD_ANIM_MS, easing = CardEasing), label = "chevron")
    Panel {
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onToggle),
        ) {
            // Header: name, Online now tag and arrow only, with room around the tag.
            Row(Modifier.heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    m.shown, Modifier.weight(1f).padding(end = Gap.Block), style = MaterialTheme.typography.titleMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                // Total playtime while collapsed; it fades out as the card opens (the full stats show it).
                AnimatedVisibility(
                    visible = !expanded,
                    enter = fadeIn(tween(CARD_ANIM_MS, easing = CardEasing)),
                    exit = fadeOut(tween(CARD_ANIM_MS / 2, easing = FastOutLinearInEasing)),
                ) {
                    Text(
                        fmtDur(m.totalMs), Modifier.padding(end = if (onlineNow) Gap.Block else 0.dp),
                        style = MaterialTheme.typography.bodyMedium, color = dim, maxLines = 1,
                    )
                }
                if (onlineNow) OnlinePill()
                Text(
                    "▾", Modifier.padding(start = Gap.Block).rotate(chevron),
                    color = dim, fontSize = 16.sp,
                )
            }
        }
        AnimatedVisibility(
            visible = expanded,
            // Height and fade share one smooth ease-in-out curve; the fade runs a little shorter so the
            // content is fully visible while the card is still settling (and gone before it closes).
            enter = expandVertically(tween(CARD_ANIM_MS, easing = CardEasing), expandFrom = Alignment.Top) +
                fadeIn(tween(CARD_ANIM_MS * 2 / 3, delayMillis = CARD_ANIM_MS / 6, easing = LinearOutSlowInEasing)),
            exit = shrinkVertically(tween(CARD_ANIM_MS, easing = CardEasing), shrinkTowards = Alignment.Top) +
                fadeOut(tween(CARD_ANIM_MS / 2, easing = FastOutLinearInEasing)),
        ) {
            Column(Modifier.padding(top = Gap.Block)) {
                Text(
                    when {
                        // The live check and the recorded session agree: show how long they've been on.
                        onlineNow && m.online -> "Here since ${fmtWhen(m.lastStart)} (${fmtDur(m.lastEnd - m.lastStart)} so far)"
                        // Seen by the live check but not recorded yet (recording off, or the next check will add it).
                        onlineNow -> "Previous visit ended ${fmtWhen(m.lastEnd)}"
                        else -> "Last seen ${fmtWhen(m.lastEnd)} · stayed ${fmtDur(m.lastEnd - m.lastStart)}"
                    },
                    style = MaterialTheme.typography.bodySmall, color = dim,
                )
                if (m.usernames.size > 1 || m.usernames.firstOrNull() != m.shown)
                    Text("Usernames: " + m.usernames.joinToString(", "), Modifier.padding(top = Gap.Line),
                        style = MaterialTheme.typography.bodySmall, color = dim)
                // The UUID the user assigned (Edit fixes a misclick); the name check only runs on Refresh name.
                Row(Modifier.fillMaxWidth().padding(top = Gap.Line), verticalAlignment = Alignment.CenterVertically) {
                    Text("UUID", Modifier.padding(end = Gap.Block), style = MaterialTheme.typography.bodySmall, color = dim)
                    Text(
                        m.uuid?.let(::shortUuid) ?: "Not set", Modifier.weight(1f),
                        style = MaterialTheme.typography.bodySmall, color = if (m.uuid == null) dim else MaterialTheme.colorScheme.onSurface,
                        fontFamily = if (m.uuid == null) null else FontFamily.Monospace, maxLines = 1,
                    )
                    TextButton(onClick = onEditUuid) { Text(if (m.uuid == null) "Set" else "Edit") }
                }
                m.nameCheckedAt?.let {
                    Text("Name checked ${fmtWhen(it)}", style = MaterialTheme.typography.bodySmall, color = dim)
                }
                Spacer(Modifier.height(Gap.Block))
                // What happened per day comes first, then the overall numbers.
                val w = m.week
                val todaySessions = w.daySessions[w.today]
                Stat("Today", "${fmtDur(w.dayMs[w.today])} · $todaySessions ${if (todaySessions == 1) "session" else "sessions"}")
                val weekMs = w.dayMs.sum()
                val weekSessions = w.daySessions.sum()
                Stat("This week", "${fmtDur(weekMs)} · $weekSessions ${if (weekSessions == 1) "session" else "sessions"}")
                Spacer(Modifier.height(Gap.Block))
                PlaytimeChart(m.name, m.log)
                Spacer(Modifier.height(Gap.Block))
                Text("All time", style = MaterialTheme.typography.labelLarge)
                Stat("Total time", fmtDur(m.totalMs))
                Stat("Sessions", m.sessions.toString())
                Stat("Days played", m.activeDays.toString())
                Stat("Per day played", "${fmtDur(m.totalMs / m.activeDays)} · " +
                    "%.1f sessions".format(m.sessions.toDouble() / m.activeDays))
                Stat("Average session", fmtDur(m.totalMs / maxOf(m.sessions, 1)))
                Row(Modifier.fillMaxWidth().padding(top = Gap.Line), horizontalArrangement = Arrangement.End) {
                    if (m.uuid != null) TextButton(onClick = onRefreshName, enabled = !refreshingName) {
                        Text(if (refreshingName) "Refreshing…" else "Refresh name")
                    }
                    if (m.manual) TextButton(onClick = onSplit) { Text("Split") }
                    TextButton(onClick = onMerge) { Text("Merge") }
                }
            }
        }
    }
}

/** Open/close time for a player card: smooth to follow, not sluggish. */
private const val CARD_ANIM_MS = 320

/** Gentle start and gentle stop (cubic ease-in-out), so the motion never looks like it jumps. */
private val CardEasing = CubicBezierEasing(0.65f, 0f, 0.35f, 1f)

/**
 * Picks which other members belong to the same person as [base], and the name to show for them.
 * [onSave] gets the chosen member names (including [base]) and the display name.
 */
@Composable
fun MergeDialog(
    base: MemberStats,
    all: List<MemberStats>,
    error: String?,
    onSave: (Set<String>, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    var name by remember(base.name) { mutableStateOf(base.name) }
    var picked by remember(base.name) { mutableStateOf(setOf<String>()) }
    val others = all.filter { it.name != base.name }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = PanelColor,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurface,
        title = { Text("Merge with ${base.shown}") },
        text = {
            Column {
                OutlinedTextField(name, { name = it }, label = { Text("Member name") }, singleLine = true)
                if (error != null) Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                Spacer(Modifier.height(Gap.Item))
                if (others.isEmpty()) Text("No other members.", color = dim)
                Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState())) {
                    for (o in others) {
                        val on = o.name in picked
                        Row(
                            Modifier.fillMaxWidth().clickable { picked = if (on) picked - o.name else picked + o.name },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = on, onCheckedChange = { picked = if (it) picked + o.name else picked - o.name })
                            Column {
                                Text(o.shown)
                                if (o.usernames.size > 1 || o.usernames.firstOrNull() != o.shown)
                                    Text(o.usernames.joinToString(", "), style = MaterialTheme.typography.bodySmall, color = dim)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = onDismiss) { Text("Cancel") }
                TextButton(
                    onClick = { onSave(picked + base.name, name.trim()) },
                    enabled = name.isNotBlank() && (picked.isNotEmpty() || name.trim() != base.name),
                ) { Text("Save") }
            }
        },
    )
}

/** One choice in a pick-one list: radio, title and an optional dim line under it. */
@Composable
private fun PickRow(on: Boolean, title: String, sub: String?, mono: Boolean = false, onPick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onPick), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = on, onClick = onPick)
        Column(Modifier.padding(vertical = Gap.Line)) {
            Text(title, fontFamily = if (mono) FontFamily.Monospace else null, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** Card names (and their usernames) whose player owns the in-game name [owner]. */
private fun ownerCard(owner: String?, all: List<MemberStats>): MemberStats? =
    owner?.let { o -> all.firstOrNull { m -> m.usernames.any { it.equals(o, ignoreCase = true) } } }

/**
 * Asks which player a newly seen UUID belongs to. [onSave] gets the in-game name to tie it to
 * (one of the chosen card's names, or the name it was seen with for a new player).
 * Skip = don't ask again (it can still be set from a card's UUID Edit).
 */
@Composable
fun AssignUuidDialog(
    seen: SeenUuid, all: List<MemberStats>, left: Int,
    onSave: (String) -> Unit, onSkip: () -> Unit, onDismiss: () -> Unit,
) {
    val seenAs = seen.names.firstOrNull() ?: ""
    val cards = all.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.shown })
    // Start on the card that already has this name; otherwise on "New player".
    val guess = cards.firstOrNull { m -> m.usernames.any { u -> seen.names.any { it.equals(u, ignoreCase = true) } } }
    var pick by remember(seen.uuid) { mutableStateOf(guess?.name) } // null = new player
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = PanelColor,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurface,
        title = { Text("Who is this?") },
        text = {
            Column {
                Text(seen.names.joinToString(", "), style = MaterialTheme.typography.titleMedium)
                Text(shortUuid(seen.uuid) + if (left > 1) "  ·  1 of $left" else "",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontFamily = FontFamily.Monospace)
                Spacer(Modifier.height(Gap.Item))
                Column(Modifier.heightIn(max = 300.dp).verticalScroll(rememberScrollState())) {
                    for (m in cards) {
                        val sub = m.usernames.takeIf { it.size > 1 || it.firstOrNull() != m.shown }?.joinToString(", ")
                        PickRow(pick == m.name, m.shown, sub) { pick = m.name }
                    }
                    PickRow(pick == null, "New player", seenAs) { pick = null }
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = onSkip) { Text("Skip") }
                TextButton(onClick = {
                    val card = cards.firstOrNull { it.name == pick }
                    onSave(if (card == null) seenAs else Sessions.ownerName(card))
                }) { Text("Save") }
            }
        },
    )
}

/** Changes (or removes) the UUID of a player card, e.g. after picking the wrong player. */
@Composable
fun EditUuidDialog(
    m: MemberStats, seen: List<SeenUuid>, all: List<MemberStats>,
    onSave: (String?) -> Unit, onDismiss: () -> Unit,
) {
    // UUIDs seen with this player's names first, then the rest, newest first.
    val mine = seen.filter { s -> s.names.any { n -> m.usernames.any { it.equals(n, ignoreCase = true) } } }
    val list = mine + (seen - mine.toSet())
    var pick by remember(m.name) { mutableStateOf(m.uuid) }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = PanelColor,
        titleContentColor = MaterialTheme.colorScheme.onSurface,
        textContentColor = MaterialTheme.colorScheme.onSurface,
        title = { Text("UUID for ${m.shown}") },
        text = {
            Column(Modifier.heightIn(max = 340.dp).verticalScroll(rememberScrollState())) {
                PickRow(pick == null, "None", null) { pick = null }
                for (s in list) {
                    val owner = ownerCard(s.owner, all)?.takeIf { it.name != m.name }
                    val sub = s.names.joinToString(", ") + (owner?.let { " · now ${it.shown}" } ?: "")
                    PickRow(pick == s.uuid, shortUuid(s.uuid), sub, mono = true) { pick = s.uuid }
                }
            }
        },
        confirmButton = {
            Row {
                TextButton(onClick = onDismiss) { Text("Cancel") }
                TextButton(onClick = { onSave(pick) }, enabled = pick != m.uuid) { Text("Save") }
            }
        },
    )
}

fun LazyListScope.historyItems(
    hist: History?,
    recording: Boolean,
    live: UiState?,
    onRecord: (Boolean) -> Unit,
    onClear: () -> Unit,
    onMerge: (MemberStats) -> Unit,
    onSplit: (MemberStats) -> Unit,
    openCard: String?,
    onOpenCard: (String?) -> Unit,
    storageBytes: Long?,
    onAssignUuid: () -> Unit,
    onEditUuid: (MemberStats) -> Unit,
    onRefreshName: (MemberStats) -> Unit,
    refreshingName: String?,
) {
    val status = (live as? UiState.Ok)?.s
    // One source of truth for "online now": the same live check the header uses. Online members first.
    val members = hist?.members.orEmpty()
        .map { it to isOnlineNow(it, live) }
        .sortedWith(compareByDescending<Pair<MemberStats, Boolean>> { it.second }.thenByDescending { it.first.lastEnd })
    val onlineCount = members.count { it.second }
    item {
        Panel {
            val dim = MaterialTheme.colorScheme.onSurfaceVariant
            // Title and switch share one row; the details sit underneath at full width, so no
            // text can ever run into the switch, however long the numbers get.
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Player history", Modifier.weight(1f).padding(end = Gap.Block),
                    style = MaterialTheme.typography.titleMedium,
                )
                Switch(checked = recording, onCheckedChange = onRecord)
            }
            val since = hist?.since
            val small = MaterialTheme.typography.bodySmall
            // One fact per line, evenly spaced.
            val lines = buildList {
                if (!recording) add("Recording is off")
                if (since != null && hist != null) {
                    add("Since ${fmtDay(since)}")
                    add("${hist.members.size} members · ${hist.sessionCount} sessions")
                } else if (recording) add("No players seen yet")
                // Everything is stored on this phone; show how much room it takes.
                if (storageBytes != null)
                    add("Storage " + android.text.format.Formatter.formatShortFileSize(LocalContext.current, storageBytes))
            }
            if (lines.isNotEmpty() || onlineCount > 0) Spacer(Modifier.height(Gap.Item))
            lines.forEachIndexed { i, line ->
                Text(line, Modifier.padding(top = if (i == 0) 0.dp else Gap.Line), style = small, color = dim)
            }
            if (onlineCount > 0) Text(
                "$onlineCount online now",
                Modifier.padding(top = if (lines.isEmpty()) 0.dp else Gap.Line), style = small, color = OnlineGreen,
            )
            // UUIDs seen in the server list that nobody has been asked about yet.
            val fresh = hist?.newUuids.orEmpty()
            if (fresh.isNotEmpty()) {
                Spacer(Modifier.height(Gap.Item))
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "New UUID · " + (fresh.first().names.firstOrNull() ?: "") + if (fresh.size > 1) " +${fresh.size - 1}" else "",
                        Modifier.weight(1f).padding(end = Gap.Block), style = small, color = OnlineGreen,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    TextButton(onClick = onAssignUuid) { Text("Assign") }
                }
            }
            if (recording && status != null && !status.fullPlayerList && status.online > status.players.size) {
                Spacer(Modifier.height(Gap.Block))
                Text(
                    "Incomplete: server shares only some names",
                    style = MaterialTheme.typography.bodySmall, color = dim,
                )
            }
            if (hist != null && hist.sessionCount > 0) {
                Spacer(Modifier.height(Gap.Block))
                OutlinedButton(
                    onClick = onClear,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) { Text("Clear history") }
            }
        }
    }
    items(members, key = { "m:" + it.first.name }) { (m, on) ->
        // animateItem slides the cards below smoothly when one opens or closes, instead of jumping.
        Box(Modifier.animateItem(fadeInSpec = null, fadeOutSpec = null, placementSpec = tween(CARD_ANIM_MS, easing = CardEasing))) {
            MemberCard(
                m, on, expanded = openCard == m.name,
                onToggle = { onOpenCard(if (openCard == m.name) null else m.name) },
                onMerge = { onMerge(m) }, onSplit = { onSplit(m) },
                onEditUuid = { onEditUuid(m) }, onRefreshName = { onRefreshName(m) },
                refreshingName = refreshingName == m.name,
            )
        }
    }
}

/**
 * Whether a member is online right now, decided by the latest live check of the server (the same one
 * the header shows), so the header and the player cards can never disagree. Recorded sessions (phone
 * or cloud tracker) can lag by a few minutes after someone leaves, so they are only used when the
 * live check can't tell: before the first check, or when the server hides some player names.
 */
fun isOnlineNow(m: MemberStats, live: UiState?): Boolean = when (live) {
    null -> m.online
    // The phone can't reach the server (often just a weak signal): ask Cloudflare instead.
    // Without the tracker, nobody is shown as online.
    is UiState.Err -> m.cloudOnline ?: false
    is UiState.Ok -> {
        val s = live.s
        when {
            m.usernames.any { u -> s.players.any { it.equals(u, ignoreCase = true) } } -> true
            s.online == 0 -> false
            s.fullPlayerList || s.players.size >= s.online -> false // full list and they're not on it
            else -> m.online // only a sample of names: trust the recorded session
        }
    }
}

/** Small green "Online now" tag. */
@Composable
fun OnlinePill() {
    Row(
        Modifier.background(OnlineGreen.copy(alpha = 0.14f), RoundedCornerShape(10.dp))
            .border(1.dp, OnlineGreen.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
            .padding(horizontal = 8.dp, vertical = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(6.dp).background(OnlineGreen, RoundedCornerShape(3.dp)))
        Text(" Online now", fontSize = 11.sp, color = OnlineGreen, maxLines = 1)
    }
}
