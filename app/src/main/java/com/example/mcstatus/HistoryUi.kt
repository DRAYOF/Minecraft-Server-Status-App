package com.example.mcstatus

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.geometry.Offset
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

private val AvgBlue = Color(0xFF42A5F5)
private val UsualAmber = Color(0xFFFFB300)

/**
 * This week's playtime per day as white bars, with the member's weekday average as blue marks once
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
        Text("This week", Modifier.weight(1f), style = MaterialTheme.typography.labelLarge)
        Box(Modifier.size(10.dp).background(Color.White))
        Text(" Played", fontSize = 11.sp, color = dim)
        if (avg != null) {
            Spacer(Modifier.width(10.dp))
            Box(Modifier.width(12.dp).height(3.dp).background(AvgBlue))
            Text(" Average", fontSize = 11.sp, color = dim)
        }
    }
    Spacer(Modifier.height(6.dp))
    Row {
        Column(Modifier.height(96.dp).padding(end = 4.dp), verticalArrangement = Arrangement.SpaceBetween) {
            Text("${topH}h", fontSize = 10.sp, color = dim)
            Text("0", fontSize = 10.sp, color = dim)
        }
        Column(Modifier.weight(1f)) {
            Canvas(
                Modifier.fillMaxWidth().height(96.dp).pointerInput(w) {
                    detectTapGestures { o -> sel = (o.x / (size.width / 7f)).toInt().coerceIn(0, 6) }
                }
            ) {
                val slot = size.width / 7f
                val barW = slot * 0.6f
                for (i in 0 until 7) {
                    val x = i * slot + (slot - barW) / 2f
                    val faded = i != sel
                    val h = size.height * (w.dayMs[i] / top)
                    if (w.dayMs[i] > 0)
                        drawRect(Color.White.copy(alpha = if (faded) 0.6f else 1f), Offset(x, size.height - h), Size(barW, h))
                    else
                        drawRect(empty, Offset(x, size.height - 2f), Size(barW, 2f))
                    if (avg != null && avg[i] > 0) {
                        val y = size.height - size.height * (avg[i] / top)
                        drawLine(AvgBlue, Offset(x - slot * 0.1f, y), Offset(x + barW + slot * 0.1f, y), strokeWidth = 3.dp.toPx())
                    }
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
    Spacer(Modifier.height(6.dp))
    Text(
        fmtLongDay(w.dayStarts[sel]) + (if (sel == w.today) " (today)" else ""),
        style = MaterialTheme.typography.bodyMedium,
    )
    if (sel > w.today) Stat("Played", "not yet")
    else {
        Stat("Played that day", fmtDur(w.dayMs[sel]))
        Stat("Sessions that day", w.daySessions[sel].toString())
    }
    val dayName = fmtFullWeekday(w.dayStarts[sel])
    if (w.usualStart[sel] >= 0) {
        val n = w.usualCount[sel]
        Row(Modifier.fillMaxWidth().padding(vertical = 2.dp), Arrangement.SpaceBetween) {
            Text("Usually on ${dayName}s")
            Text(
                TimeFmt.clock(w.usualStart[sel]) + "–" + TimeFmt.clock(w.usualStart[sel] + w.usualLen[sel]),
                color = UsualAmber,
            )
        }
        Text(
            "Based on $n $dayName ${if (n == 1) "session" else "sessions"}. Sessions under 10 minutes are left out.",
            style = MaterialTheme.typography.bodySmall, color = dim,
        )
    } else {
        Text("No $dayName sessions of 10 minutes or more yet.", style = MaterialTheme.typography.bodySmall, color = dim)
    }
    if (avg != null) {
        val n = w.avgCounts[sel]
        Stat("Average on a $dayName", fmtDur(avg[sel]) + " (${n} ${if (n == 1) "day" else "days"})")
    } else {
        Text(
            "Weekday averages show after $AVG_MIN_DAYS days of data (${w.daysCollected} so far).",
            style = MaterialTheme.typography.bodySmall, color = dim,
        )
    }
}

@Composable
fun MemberCard(m: MemberStats, onMerge: () -> Unit, onSplit: () -> Unit) {
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Panel {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(m.name, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (m.online) Text("● online now", style = MaterialTheme.typography.bodySmall)
        }
        if (m.usernames.size > 1 || m.usernames.firstOrNull() != m.name)
            Text("Usernames: " + m.usernames.joinToString(", "), style = MaterialTheme.typography.bodySmall, color = dim)
        Text(
            if (m.online) "Here since ${fmtWhen(m.lastStart)} (${fmtDur(m.lastEnd - m.lastStart)} so far)"
            else "Last seen ${fmtWhen(m.lastEnd)} · stayed ${fmtDur(m.lastEnd - m.lastStart)}",
            style = MaterialTheme.typography.bodySmall, color = dim,
        )
        Spacer(Modifier.height(8.dp))
        // Shown from the first session: what happened per day comes first, then the overall numbers.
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
    status: ServerStatus?,
    onRecord: (Boolean) -> Unit,
    onClear: () -> Unit,
    onMerge: (MemberStats) -> Unit,
    onSplit: (MemberStats) -> Unit,
) {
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
                                "Since ${fmtDay(since)} · ${hist.members.size} members · ${hist.sessionCount} sessions"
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
                    "Stats show from the first session. " +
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
    if (hist != null) items(hist.members, key = { "m:" + it.name }) { MemberCard(it, { onMerge(it) }, { onSplit(it) }) }
}
