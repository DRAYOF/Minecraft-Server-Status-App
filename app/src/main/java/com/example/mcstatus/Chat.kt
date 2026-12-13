package com.example.mcstatus

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Read-only game chat. The "MC Status Chat Bridge" Fabric mod (see /mod in the repo) copies the
 * chat you see in game to the playtime tracker; this screen reads it back from there.
 * Only works while Minecraft is open on the PC and joined to a server.
 */
data class ChatLine(val id: Long, val t: Long, val from: String?, val text: String)
data class GameState(val seen: Long, val server: String?, val player: String?)
data class ChatPage(val now: Long, val lines: List<ChatLine>, val game: GameState?)

object ChatApi {
    const val KEEP = 500
    /** No heartbeat for this long: the game is closed (the mod checks in every 30 s). */
    const val STALE_MS = 75_000L

    /** Lines newer than [after]. Throws with a plain-English message on failure. */
    fun fetch(ctx: android.content.Context, after: Long): ChatPage {
        val base = Cloud.url(ctx)
        val token = Cloud.token(ctx)
        val r = JSONObject(Cloud.call("GET", "$base/api/chat?after=$after", token, null))
        val arr = r.optJSONArray("lines")
        val lines = (0 until (arr?.length() ?: 0)).map { i ->
            val o = arr!!.getJSONObject(i)
            ChatLine(o.getLong("id"), o.optLong("t"), o.optString("from").takeIf { !o.isNull("from") && it.isNotBlank() }, o.optString("text"))
        }
        val g = r.optJSONObject("game")?.let {
            GameState(it.optLong("seen"), it.optString("server").takeIf { s -> !it.isNull("server") && s.isNotBlank() },
                it.optString("player").takeIf { s -> !it.isNull("player") && s.isNotBlank() })
        }
        return ChatPage(r.optLong("now", System.currentTimeMillis()), lines, g)
    }
}

private val ChatDim = Color(0xFF9A9A9A)
private val ChatFaint = Color(0xFF6A6A6A)
private val ChatRule = Color(0xFF1E1E1E)

@Composable
fun ChatScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    BackHandler { onBack() }
    val lines = remember { mutableStateListOf<ChatLine>() }
    var game by remember { mutableStateOf<GameState?>(null) }
    var serverNow by remember { mutableLongStateOf(0L) }   // tracker clock, so phone clock drift doesn't matter
    var loaded by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val list = rememberLazyListState()
    val setUp = Cloud.enabled(ctx)

    // Poll every 3 s while this screen is open (and only then).
    LaunchedEffect(setUp) {
        if (!setUp) return@LaunchedEffect
        while (true) {
            val after = lines.lastOrNull()?.id ?: 0L
            val page = withContext(Dispatchers.IO) { runCatching { ChatApi.fetch(ctx, after) } }
            page.onSuccess { p ->
                error = null
                game = p.game
                serverNow = p.now
                if (p.lines.isNotEmpty()) {
                    // Stick to the bottom only if the user was already looking at the newest lines.
                    val atEnd = lines.isEmpty() ||
                        (list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= lines.size - 2
                    lines.addAll(p.lines)
                    if (lines.size > ChatApi.KEEP) lines.removeRange(0, lines.size - ChatApi.KEEP)
                    if (atEnd) list.scrollToItem(lines.size - 1)
                }
            }.onFailure { e -> error = if (e is Exception) Cloud.explain(e) else e.toString() }
            loaded = true
            delay(3_000L)
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth()) {
            TextButton(onClick = onBack) { Text("‹ Back") }
        }
        Text("Game chat", style = MaterialTheme.typography.headlineMedium)
        game?.server?.let { Text(it, color = ChatDim) }
        Spacer(Modifier.height(12.dp))

        Panel {
            val g = game
            val age = if (g == null) Long.MAX_VALUE else serverNow - g.seen
            val (title, right) = when {
                !setUp -> "Tracker not set up" to ""
                error != null -> "Can't reach the tracker" to ""
                !loaded -> "Connecting…" to ""
                g == null -> "Waiting for the game" to ""
                age > ChatApi.STALE_MS -> "Game not running" to "last seen ${TimeFmt.dateTime(g.seen)}"
                g.server == null -> "Minecraft open, not in a server" to ago(age)
                else -> "● Game connected" to ago(age)
            }
            Row(Modifier.fillMaxWidth()) {
                Text(title, Modifier.weight(1f))
                if (right.isNotEmpty()) Text(right, color = ChatDim, fontSize = 13.sp)
            }
            Text(
                when {
                    !setUp -> "Set up the Playtime tracker in Settings first. The chat mod uses the same address and token."
                    error != null -> error!!
                    g == null -> "Install the MC Status Chat Bridge mod in Minecraft and put the tracker address and token in config/mcstatus-chat.json."
                    else -> "Chat only arrives while Minecraft is open on your PC and you are in the server."
                },
                color = ChatDim, fontSize = 13.sp, modifier = Modifier.padding(top = 4.dp),
            )
        }
        Spacer(Modifier.height(12.dp))

        if (lines.isEmpty()) {
            if (setUp && loaded && error == null) Text("No chat yet.", color = ChatDim)
        } else {
            Panel(Modifier.weight(1f)) {
                LazyColumn(state = list) {
                    itemsIndexed(lines, key = { _, l -> l.id }) { i, l ->
                        val prev = lines.getOrNull(i - 1)
                        if (prev != null && dayOf(prev.t) != dayOf(l.t))
                            Text(TimeFmt.dateTime(l.t).substringBefore(","), color = ChatFaint, fontSize = 12.sp,
                                modifier = Modifier.padding(top = 8.dp, bottom = 2.dp))
                        ChatRow(l)
                    }
                }
            }
        }
        Spacer(Modifier.height(10.dp))
        Text("Read-only for now. Replying from the app comes later.", color = ChatFaint, fontSize = 13.sp)
    }
}

@Composable
private fun ChatRow(l: ChatLine) {
    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Text(clockOf(l.t), color = ChatFaint, fontSize = 13.sp, modifier = Modifier.widthIn(min = 44.dp).padding(end = 8.dp, top = 1.dp))
        val from = l.from.orEmpty()
        val at = if (from.isEmpty()) -1 else l.text.indexOf(from)
        if (at < 0) {
            // System lines (joins, deaths, plugin messages) are grey; player chat is white.
            Text(l.text, color = if (l.from == null) ChatDim else Color.White, fontSize = 15.sp)
        } else {
            Text(buildAnnotatedString {
                append(l.text.substring(0, at))
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(from) }
                append(l.text.substring(at + from.length))
            }, fontSize = 15.sp)
        }
    }
    HorizontalDivider(color = ChatRule)
}

private fun clockOf(ms: Long): String {
    val c = java.util.Calendar.getInstance().apply { timeInMillis = ms }
    return TimeFmt.clock(c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE))
}

private fun dayOf(ms: Long): String = SimpleDateFormat("yyyyMMdd", Locale.US).format(Date(ms))

private fun ago(ms: Long): String = when {
    ms < 0 -> "just now"
    ms < 60_000 -> "updated ${ms / 1000}s ago"
    else -> "updated ${ms / 60_000}m ago"
}
