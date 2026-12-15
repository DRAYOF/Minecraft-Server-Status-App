package com.example.mcstatus

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Secret per-server leaderboard: most time played. Opened by tapping the server's MOTD
 * [MotdTaps.NEEDED] times within [MotdTaps.WINDOW_MS] on the server page. Ranks by time, sessions over 10 minutes, longest
 * session or days played, for all time or this week.
 */
object MotdTaps {
    const val NEEDED = 5
    const val WINDOW_MS = 6_000L
    private val taps = ArrayDeque<Long>()

    /** Records one tap; true when this tap completes the sequence (the count then starts over). */
    fun tap(now: Long = System.currentTimeMillis()): Boolean {
        taps.addLast(now)
        while (taps.isNotEmpty() && now - taps.first() > WINDOW_MS) taps.removeFirst()
        if (taps.size >= NEEDED) { taps.clear(); return true }
        return false
    }
}

/** A session counts toward "Sessions" only if it lasted longer than this. */
const val BOARD_MIN_SESSION_MS = 10 * 60_000L

private val Gold = androidx.compose.ui.graphics.Color(0xFFF5C542)
private val Silver = androidx.compose.ui.graphics.Color(0xFFC9D1DA)
private val Bronze = androidx.compose.ui.graphics.Color(0xFFCD8A4B)

/** What the board ranks by. */
private enum class Metric(val label: String) { TIME("Time"), SESSIONS("Sessions"), LONGEST("Longest"), DAYS("Days") }

/** A member's score for [metric] in the period: all time, or only this week. Units: ms or a count. */
private fun score(m: MemberStats, metric: Metric, weekOnly: Boolean): Long {
    val from = if (weekOnly) m.week.dayStarts[0] else Long.MIN_VALUE
    val spans = m.log.spans.filter { it.start >= from }
    return when (metric) {
        Metric.TIME -> if (weekOnly) m.week.dayMs.sum() else m.totalMs
        Metric.SESSIONS -> spans.count { it.playedMs > BOARD_MIN_SESSION_MS }.toLong()
        Metric.LONGEST -> spans.maxOfOrNull { it.playedMs } ?: 0L
        Metric.DAYS -> if (weekOnly) m.week.dayMs.count { it > 0 }.toLong() else m.activeDays.toLong()
    }
}

private fun boardDur(ms: Long): String {
    val m = ms / 60_000
    return if (m >= 60) "${m / 60}h ${m % 60}m" else "${m}m"
}

@Composable
fun LeaderboardScreen(server: Server, refresh: Int, onBack: () -> Unit) {
    BackHandler(onBack = onBack)
    val ctx = LocalContext.current
    val hist by produceState<History?>(null, server.id, refresh) {
        value = withContext(Dispatchers.IO) { Sessions.history(ctx, server.id) }
    }
    var period by remember { mutableIntStateOf(0) } // 0 all time, 1 this week
    var metric by remember { mutableIntStateOf(0) }  // Metric ordinal
    val by = Metric.entries[metric]
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val ranked = hist?.members.orEmpty()
        .map { it to score(it, by, period == 1) }
        .filter { it.second > 0 }
        .sortedWith(compareByDescending<Pair<MemberStats, Long>> { it.second }.thenByDescending { it.first.totalMs })
    fun show(v: Long) = when (by) {
        Metric.TIME, Metric.LONGEST -> boardDur(v)
        Metric.SESSIONS -> "$v"
        Metric.DAYS -> "$v day" + if (v == 1L) "" else "s"
    }
    val top = ranked.firstOrNull()?.second ?: 1L

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Back") }
        }
        Text("Leaderboard", style = MaterialTheme.typography.headlineMedium)
        Text(server.name, color = dim)
        Spacer(Modifier.height(Gap.Card))
        ChoiceRow(Metric.entries.map { it.ordinal to it.label }, metric) { metric = it }
        Spacer(Modifier.height(Gap.Item))
        ChoiceRow(listOf(0 to "All time", 1 to "This week"), period) { period = it }
        if (by == Metric.SESSIONS) {
            Spacer(Modifier.height(Gap.Item))
            Text("Over 10 min", style = MaterialTheme.typography.bodySmall, color = dim)
        }
        Spacer(Modifier.height(Gap.Card))
        when {
            hist == null -> CircularProgressIndicator()
            ranked.isEmpty() -> Text("No playtime yet", color = dim)
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(Gap.Item)) {
                itemsIndexed(ranked, key = { _, it -> it.first.name }) { i, (m, ms) ->
                    Panel {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                "${i + 1}", Modifier.width(32.dp),
                                style = MaterialTheme.typography.titleMedium,
                                fontWeight = FontWeight.Bold,
                                color = when (i) { 0 -> Gold; 1 -> Silver; 2 -> Bronze; else -> dim },
                            )
                            Text(
                                m.shown, Modifier.weight(1f).padding(end = Gap.Block),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            Text(show(ms), textAlign = TextAlign.End)
                        }
                        Spacer(Modifier.height(Gap.Item))
                        // Bar against the leader's time.
                        Box(
                            Modifier.fillMaxWidth().height(6.dp)
                                .background(MaterialTheme.colorScheme.surfaceVariant, RoundedCornerShape(3.dp))
                        ) {
                            Box(
                                Modifier.fillMaxWidth((ms.toFloat() / top).coerceIn(0.02f, 1f)).fillMaxHeight()
                                    .background(if (i == 0) OnlineGreen else MaterialTheme.colorScheme.onSurface, RoundedCornerShape(3.dp))
                            )
                        }
                    }
                }
            }
        }
    }
}
