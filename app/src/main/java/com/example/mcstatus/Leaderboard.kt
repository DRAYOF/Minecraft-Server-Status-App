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
 * [MotdTaps.NEEDED] times within [MotdTaps.WINDOW_MS] on the server page.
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
    val dim = MaterialTheme.colorScheme.onSurfaceVariant
    val ranked = hist?.members.orEmpty()
        .map { it to if (period == 0) it.totalMs else it.week.dayMs.sum() }
        .filter { it.second > 0 }
        .sortedByDescending { it.second }
    val top = ranked.firstOrNull()?.second ?: 1L

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Back") }
        }
        Text("Leaderboard", style = MaterialTheme.typography.headlineMedium)
        Text(server.name, color = dim)
        Spacer(Modifier.height(Gap.Card))
        ChoiceRow(listOf(0 to "All time", 1 to "This week"), period) { period = it }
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
                                color = if (i < 3) OnlineGreen else dim,
                            )
                            Text(
                                m.name, Modifier.weight(1f).padding(end = Gap.Block),
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            Text(boardDur(ms), textAlign = TextAlign.End)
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
