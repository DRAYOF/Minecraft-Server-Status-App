package com.example.mcstatus

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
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

private val AvgOrange = Color(0xFFFF8A3D)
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
private fun DetailRow(k: String, v: String) = InfoRow(k, AnnotatedString(v), vertical = 3.dp)
private val UsualAmber = Color(0xFFFFB300)

/**
 * This week's playtime per day as white bars, with the member's weekday average as slim orange bars once
 * enough data exists. Tapping a day shows that day's total and the weekday average underneath.
 */
@Composable
fun WeekBars(w: WeekStats) {
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val empty = MaterialTheme.colorScheme.outlineVariant
    var sel by remember(w.dayStarts[0]) { mutableStateOf(w.today) }
    val avg = w.avgMs
    // Round the top of the scale up to a whole hour so the label is tidy.
    val peak = maxOf(w.dayMs.maxOrNull() ?: 0L, avg?.maxOrNull() ?: 0L)
    val topH = maxOf(1L, (peak + 3_599_999L) / 3_600_000L)
    val top = topH * 3_600_000f
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("This week", Modifier.weight(1f), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        LegendChip(Color.White.copy(alpha = 0.85f), 10.dp, "Played")
        if (avg != null) { Spacer(Modifier.width(6.dp)); LegendChip(AvgOrange, 6.dp, "Average") }
    }
    Spacer(Modifier.height(14.dp))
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
                    detectTapGestures { o -> sel = (o.x / (size.width / 7f)).toInt().coerceIn(0, 6) }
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
    // Usual time online per weekday: an amber bar from average start to average end, on a
    // midnight-to-midnight scale. Late sessions that run past midnight wrap to the top.
    Spacer(Modifier.height(14.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text("Usually online", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
        Box(Modifier.size(10.dp).background(UsualAmber))
        Text(" Typical time of day", fontSize = 11.sp, color = dim)
    }
    Spacer(Modifier.height(6.dp))
    Row {
        Box(Modifier.width(34.dp).height(150.dp)) {
            for (h in listOf(0, 6, 12, 18, 24)) Text(
                TimeFmt.axis(h % 24).let { if (h == 24) TimeFmt.axis(0) else it }, fontSize = 10.sp, color = dim,
                modifier = Modifier.offset(y = (150 * h / 24 - (if (h == 24) 12 else if (h == 0) 0 else 6)).dp),
            )
        }
        Column(Modifier.weight(1f)) {
            Canvas(
                Modifier.fillMaxWidth().height(150.dp).pointerInput(w) {
                    detectTapGestures { o -> sel = (o.x / (size.width / 7f)).toInt().coerceIn(0, 6) }
                }
            ) {
                val slot = size.width / 7f
                val barW = slot * 0.5f
                for (h in listOf(0, 6, 12, 18, 24)) {
                    val y = size.height * h / 24f
                    drawLine(empty, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
                }
                for (i in 0 until 7) {
                    val st = w.usualStart[i]
                    if (st < 0) continue
                    val x = i * slot + (slot - barW) / 2f
                    val c = UsualAmber.copy(alpha = if (i == sel) 1f else 0.65f)
                    val end = st + maxOf(w.usualLen[i], 10)
                    fun seg(a: Int, b: Int) = drawRect(
                        c, Offset(x, size.height * a / 1440f), Size(barW, maxOf(2f, size.height * (b - a) / 1440f)),
                    )
                    seg(st, minOf(end, 1440))
                    if (end > 1440) seg(0, end - 1440)
                }
            }
            Row(Modifier.fillMaxWidth().padding(top = 2.dp)) {
                for (i in 0 until 7) Text(
                    fmtWeekday(w.dayStarts[i]), Modifier.weight(1f), fontSize = 10.sp, textAlign = TextAlign.Center,
                    color = if (i == sel) MaterialTheme.colorScheme.onSurface else dim,
                    fontWeight = if (i == w.today) FontWeight.Bold else FontWeight.Normal,
                )
            }
        }
    }
    // Breakdown for the tapped day.
    Spacer(Modifier.height(14.dp))
    val dayName = fmtFullWeekday(w.dayStarts[sel])
    Column(
        Modifier.fillMaxWidth().background(DetailBg, RoundedCornerShape(10.dp))
            .border(1.dp, DetailLine, RoundedCornerShape(10.dp)).padding(horizontal = 12.dp, vertical = 10.dp)
    ) {
        Text(
            fmtLongDay(w.dayStarts[sel]) + (if (sel == w.today) " · today" else ""),
            style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.SemiBold,
        )
        Spacer(Modifier.height(4.dp))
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
                vertical = 3.dp,
            )
            // Played vs usual for this weekday.
            if (sel <= w.today && avg[sel] > 0) {
                val ratio = (w.dayMs[sel].toFloat() / avg[sel]).coerceIn(0f, 1f)
                Spacer(Modifier.height(6.dp))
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
                    style = MaterialTheme.typography.bodySmall, color = dim, modifier = Modifier.padding(top = 4.dp),
                )
            }
        } else {
            Text(
                "Weekday averages show after $AVG_MIN_DAYS days of data (${w.daysCollected} so far).",
                style = MaterialTheme.typography.bodySmall, color = dim,
            )
        }
        if (w.usualStart[sel] >= 0) {
            val n = w.usualCount[sel]
            Spacer(Modifier.height(4.dp))
            InfoRow(
                "Usually on ${dayName}s",
                buildAnnotatedString {
                    withStyle(SpanStyle(color = UsualAmber, fontWeight = FontWeight.SemiBold)) {
                        append(TimeFmt.clock(w.usualStart[sel]) + "–" + TimeFmt.clock(w.usualStart[sel] + w.usualLen[sel]))
                    }
                },
                vertical = 2.dp,
            )
            Text(
                "Based on $n $dayName ${if (n == 1) "session" else "sessions"}. Sessions under 10 minutes are left out.",
                style = MaterialTheme.typography.bodySmall, color = dim,
            )
        } else {
            Text("No $dayName sessions of 10 minutes or more yet.", style = MaterialTheme.typography.bodySmall, color = dim,
                modifier = Modifier.padding(top = 6.dp))
        }
    }
}

@Composable
fun MemberCard(m: MemberStats, onlineNow: Boolean, onMerge: () -> Unit, onSplit: () -> Unit) {
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    // Collapsed by default: tap the header to show the full stats. Remembered per member.
    var expanded by rememberSaveable(m.name) { mutableStateOf(false) }
    val chevron by animateFloatAsState(if (expanded) 180f else 0f, tween(CARD_ANIM_MS), label = "chevron")
    Panel {
        Column(
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(8.dp))
                .clickable { expanded = !expanded },
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    m.name, Modifier.weight(1f).padding(end = 8.dp), style = MaterialTheme.typography.titleMedium,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                if (onlineNow) OnlinePill()
                Text(
                    "▾", Modifier.padding(start = 10.dp).rotate(chevron),
                    color = dim, fontSize = 16.sp,
                )
            }
            Text(
                when {
                    // The live check and the recorded session agree: show how long they've been on.
                    onlineNow && m.online -> "Here since ${fmtWhen(m.lastStart)} (${fmtDur(m.lastEnd - m.lastStart)} so far)"
                    // Seen by the live check but not recorded yet (recording off, or the next check will add it).
                    onlineNow -> "Online now · previous visit ended ${fmtWhen(m.lastEnd)}"
                    else -> "Last seen ${fmtWhen(m.lastEnd)} · stayed ${fmtDur(m.lastEnd - m.lastStart)}"
                },
                style = MaterialTheme.typography.bodySmall, color = dim,
            )
        }
        AnimatedVisibility(
            visible = expanded,
            enter = expandVertically(tween(CARD_ANIM_MS, easing = FastOutSlowInEasing), expandFrom = Alignment.Top) +
                fadeIn(tween(CARD_ANIM_MS)),
            exit = shrinkVertically(tween(CARD_ANIM_MS - 40, easing = FastOutSlowInEasing), shrinkTowards = Alignment.Top) +
                fadeOut(tween(CARD_ANIM_MS - 80)),
        ) {
            Column {
                if (m.usernames.size > 1 || m.usernames.firstOrNull() != m.name)
                    Text("Usernames: " + m.usernames.joinToString(", "), style = MaterialTheme.typography.bodySmall, color = dim)
                Spacer(Modifier.height(8.dp))
                // What happened per day comes first, then the overall numbers.
                val w = m.week
                val todaySessions = w.daySessions[w.today]
                Stat("Today", "${fmtDur(w.dayMs[w.today])} · $todaySessions ${if (todaySessions == 1) "session" else "sessions"}")
                val weekMs = w.dayMs.sum()
                val weekSessions = w.daySessions.sum()
                Stat("This week", "${fmtDur(weekMs)} · $weekSessions ${if (weekSessions == 1) "session" else "sessions"}")
                Spacer(Modifier.height(10.dp))
                WeekBars(w)
                Spacer(Modifier.height(10.dp))
                Text("All time", style = MaterialTheme.typography.labelLarge)
                Stat("Total time", fmtDur(m.totalMs))
                Stat("Sessions", m.sessions.toString())
                Stat("Days played", m.activeDays.toString())
                Stat("Per day played", "${fmtDur(m.totalMs / m.activeDays)} · " +
                    "%.1f sessions".format(m.sessions.toDouble() / m.activeDays))
                Stat("Average session", fmtDur(m.totalMs / maxOf(m.sessions, 1)))
                Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) {
                    if (m.usernames.size > 1 || m.usernames.firstOrNull() != m.name)
                        TextButton(onClick = onSplit) { Text("Split") }
                    TextButton(onClick = onMerge) { Text("Merge") }
                }
            }
        }
    }
}

/** Open/close time for a player card: quick, but long enough to follow. */
private const val CARD_ANIM_MS = 220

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
        title = { Text("Merge with ${base.name}") },
        text = {
            Column {
                Text(
                    "Tick the usernames that belong to the same person. Their playtime is combined, " +
                        "and time when two of them were online together counts once.",
                    style = MaterialTheme.typography.bodySmall, color = dim,
                )
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(name, { name = it }, label = { Text("Member name") }, singleLine = true)
                if (error != null) Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                Spacer(Modifier.height(8.dp))
                if (others.isEmpty()) Text("No other members recorded yet.", color = dim)
                Column(Modifier.heightIn(max = 280.dp).verticalScroll(rememberScrollState())) {
                    for (o in others) {
                        val on = o.name in picked
                        Row(
                            Modifier.fillMaxWidth().clickable { picked = if (on) picked - o.name else picked + o.name },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = on, onCheckedChange = { picked = if (it) picked + o.name else picked - o.name })
                            Column {
                                Text(o.name)
                                if (o.usernames.size > 1 || o.usernames.firstOrNull() != o.name)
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

fun LazyListScope.historyItems(
    hist: History?,
    recording: Boolean,
    live: UiState?,
    onRecord: (Boolean) -> Unit,
    onClear: () -> Unit,
    onMerge: (MemberStats) -> Unit,
    onSplit: (MemberStats) -> Unit,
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
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Player history", style = MaterialTheme.typography.titleMedium)
                    val since = hist?.since
                    Text(
                        (if (!recording) "Recording is off. " else "") +
                            if (since != null && hist != null)
                                "Since ${fmtDay(since)} · ${hist.members.size} members · ${hist.sessionCount} sessions" +
                                    (if (onlineCount > 0) " · $onlineCount online now" else "")
                            else if (recording) "Waiting for the first player to be seen…"
                            else "",
                        style = MaterialTheme.typography.bodySmall, color = dim,
                    )
                }
                Switch(checked = recording, onCheckedChange = onRecord)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Times are measured at each check, so lengths are accurate to about your check interval. " +
                    "Tap a player to see their stats. " +
                    "Use Merge to combine usernames that belong to the same person; switching between them counts as one session.",
                style = MaterialTheme.typography.bodySmall, color = dim,
            )
            if (recording && status != null && !status.fullPlayerList && status.online > status.players.size) {
                Spacer(Modifier.height(6.dp))
                Text(
                    "This server only shares a sample of player names, so history will be incomplete. " +
                        "Set enable-query=true in server.properties for full tracking.",
                    style = MaterialTheme.typography.bodySmall, color = dim,
                )
            }
            if (hist != null && hist.sessionCount > 0) {
                Spacer(Modifier.height(10.dp))
                OutlinedButton(
                    onClick = onClear,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) { Text("Clear history") }
            }
        }
    }
    items(members, key = { "m:" + it.first.name }) { (m, on) -> MemberCard(m, on, { onMerge(m) }, { onSplit(m) }) }
}

/**
 * Whether a member is online right now, decided by the latest live check of the server (the same one
 * the header shows), so the header and the player cards can never disagree. Recorded sessions (phone
 * or cloud tracker) can lag by a few minutes after someone leaves, so they are only used when the
 * live check can't tell: before the first check, or when the server hides some player names.
 */
fun isOnlineNow(m: MemberStats, live: UiState?): Boolean = when (live) {
    null -> m.online
    is UiState.Err -> false // server not answering: nobody is shown as online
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
