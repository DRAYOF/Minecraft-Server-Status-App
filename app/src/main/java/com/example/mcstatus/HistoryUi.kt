package com.example.mcstatus

import androidx.compose.foundation.BorderStroke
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** A member's averages are shown once they have this many recorded sessions. */
private const val MIN_SESSIONS = 3

private fun fmtDur(ms: Long): String {
    val m = ms / 60_000
    return when {
        m < 1 -> "<1m"
        m < 60 -> "${m}m"
        else -> "${m / 60}h ${m % 60}m"
    }
}

private fun fmtWhen(ms: Long): String = SimpleDateFormat("EEE d MMM, HH:mm", Locale.getDefault()).format(Date(ms))
private fun fmtDay(ms: Long): String = SimpleDateFormat("d MMM yyyy", Locale.getDefault()).format(Date(ms))
private fun fmtHour(h: Int): String = "%02d:00".format(h % 24)

@Composable
fun HourBars(hours: LongArray) {
    val mx = maxOf(hours.maxOrNull() ?: 0L, 1L)
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        Modifier.fillMaxWidth().height(32.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.Bottom,
    ) {
        for (i in 0 until 24) {
            val f = hours[i].toFloat() / mx
            Box(
                Modifier.weight(1f).fillMaxHeight(maxOf(f, 0.05f))
                    .background(if (hours[i] > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant)
            )
        }
    }
    Row(Modifier.fillMaxWidth().padding(top = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
        for (l in listOf("00", "06", "12", "18", "24")) Text(l, fontSize = 10.sp, color = dim)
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
        if (m.sessions >= MIN_SESSIONS) {
            Stat("Sessions", m.sessions.toString())
            Stat("Average session", fmtDur(m.totalMs / m.sessions))
            Stat("Total time", fmtDur(m.totalMs))
            Stat("Average per active day", fmtDur(m.totalMs / m.activeDays))
            m.windowStart?.let { Stat("Usually on", "${fmtHour(it)}–${fmtHour(it + 3)}") }
            Spacer(Modifier.height(8.dp))
            HourBars(m.hours)
        } else {
            Text("Collecting data… ${m.sessions} of $MIN_SESSIONS sessions so far", color = dim)
        }
        Row(Modifier.fillMaxWidth().padding(top = 4.dp), horizontalArrangement = Arrangement.End) {
            if (m.usernames.size > 1 || m.usernames.firstOrNull() != m.name)
                TextButton(onClick = onSplit) { Text("Split") }
            TextButton(onClick = onMerge) { Text("Merge…") }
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
                    "Averages appear after $MIN_SESSIONS sessions per member. " +
                    "Use Merge… to combine usernames that belong to the same person.",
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
