package com.example.mcstatus

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Game chat, with a reply box: messages and /commands typed here are sent in game as you by the mod
 * (only if "allow_send" is on in its config). The "MC Status Chat Bridge" Fabric mod (see /mod in the repo) copies the
 * chat you see in game to the playtime tracker; this screen reads it back from there.
 * Only works while Minecraft is open on the PC and joined to a server.
 */
data class ChatLine(val id: Long, val t: Long, val from: String?, val text: String)
data class GameState(val seen: Long, val server: String?, val player: String?)
/** A message typed in the app. status: pending, sent, failed or expired. */
data class OutMsg(val id: Long, val text: String, val status: String, val note: String?)
data class ChatPage(val now: Long, val lines: List<ChatLine>, val game: GameState?, val outbox: List<OutMsg>)

object ChatApi {
    const val KEEP = 500
    /** No heartbeat for this long: the game is closed (the mod checks in every 30 s). */
    const val STALE_MS = 75_000L
    const val MAX_TEXT = 256
    const val SLOW_POLL_MS = 5_000L

    /** Lines newer than [after]. Throws with a plain-English message on failure. */
    /** [everyMs] > 0: the Chat screen is open and active; the mod then checks in this often too. */
    fun fetch(ctx: android.content.Context, after: Long, everyMs: Long): ChatPage {
        val base = Cloud.url(ctx)
        val token = Cloud.token(ctx)
        val r = JSONObject(Cloud.call("GET", "$base/api/chat?after=$after" + (if (everyMs > 0) "&fast=1&every=$everyMs" else ""), token, null))
        val arr = r.optJSONArray("lines")
        val lines = (0 until (arr?.length() ?: 0)).map { i ->
            val o = arr!!.getJSONObject(i)
            ChatLine(o.getLong("id"), o.optLong("t"), o.optString("from").takeIf { !o.isNull("from") && it.isNotBlank() }, o.optString("text"))
        }
        val g = r.optJSONObject("game")?.let {
            GameState(it.optLong("seen"), it.optString("server").takeIf { s -> !it.isNull("server") && s.isNotBlank() },
                it.optString("player").takeIf { s -> !it.isNull("player") && s.isNotBlank() })
        }
        val ob = r.optJSONArray("outbox")
        val outbox = (0 until (ob?.length() ?: 0)).map { i ->
            val o = ob!!.getJSONObject(i)
            OutMsg(o.getLong("id"), o.optString("text"), o.optString("status"),
                o.optString("note").takeIf { !o.isNull("note") && it.isNotBlank() })
        }
        return ChatPage(r.optLong("now", System.currentTimeMillis()), lines, g, outbox)
    }

    /** Queues a chat line or /command for the game. Returns the message id. Throws with a plain-English message. */
    fun send(ctx: android.content.Context, text: String, server: String): Long {
        val body = JSONObject().put("text", text).put("server", server).toString()
        return JSONObject(Cloud.call("POST", "${Cloud.url(ctx)}/api/chat/send", Cloud.token(ctx), body)).optLong("id")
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
    var draft by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var lastSentId by remember { mutableLongStateOf(0L) }
    var sendNote by remember { mutableStateOf<String?>(null) }
    var outbox by remember { mutableStateOf<List<OutMsg>>(emptyList()) }
    val scope = rememberCoroutineScope()

    // Poll every second while this screen is open and the app is on screen (and only then).
    // The tracker tells the mod the screen is open, so the mod also checks in every second.
    // After 10 minutes with no new chat and no typing, slow down to every 5 s to save Cloudflare requests.
    val fg by inForeground
    var lastActivity by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(draft) { lastActivity = System.currentTimeMillis() }
    LaunchedEffect(setUp, fg) {
        if (!setUp || !fg) return@LaunchedEffect
        while (true) {
            val after = lines.lastOrNull()?.id ?: 0L
            val cfg = SettingsStore.load(ctx)   // read each round, so a change in Settings applies at once
            val everyMs = cfg.chatPollSec.coerceIn(1, 10) * 1000L
            val fast = cfg.chatIdleMin == 0 || System.currentTimeMillis() - lastActivity <= cfg.chatIdleMin * 60_000L
            val page = withContext(Dispatchers.IO) { runCatching { ChatApi.fetch(ctx, after, if (fast) everyMs else 0L) } }
            page.onSuccess { p ->
                error = null
                game = p.game
                serverNow = p.now
                outbox = p.outbox
                if (p.lines.isNotEmpty()) {
                    // Stick to the bottom only if the user was already looking at the newest lines.
                    val atEnd = lines.isEmpty() ||
                        (list.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) >= lines.size - 2
                    lines.addAll(p.lines)
                    lastActivity = System.currentTimeMillis()
                    if (lines.size > ChatApi.KEEP) lines.removeRange(0, lines.size - ChatApi.KEEP)
                    if (atEnd) list.scrollToItem(lines.size - 1)
                }
            }.onFailure { e -> error = if (e is Exception) Cloud.explain(e) else e.toString() }
            loaded = true
            delay(if (fast) everyMs else maxOf(everyMs, ChatApi.SLOW_POLL_MS))
        }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth()) {
            TextButton(onClick = onBack) { Text("‹ Back") }
        }
        Text("Game chat", style = MaterialTheme.typography.headlineMedium)
        game?.server?.let { Text(it, color = ChatDim) }
        Spacer(Modifier.height(Gap.Card))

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
            val hint = when {
                    !setUp -> "Set up the tracker in Settings."
                    error != null -> error!!
                    g == null -> "Install the chat mod on your PC."
                    else -> null
                }
            if (hint != null) Text(hint, color = ChatDim, fontSize = 13.sp, modifier = Modifier.padding(top = Gap.Line))
        }
        Spacer(Modifier.height(Gap.Card))

        if (lines.isEmpty()) {
            if (setUp && loaded && error == null) Text("No chat yet.", color = ChatDim)
            Spacer(Modifier.weight(1f))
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

        // ---------- reply box ----------
        val g = game
        val inServer = setUp && error == null && g != null && g.server != null && serverNow - g.seen <= ChatApi.STALE_MS
        Spacer(Modifier.height(Gap.Block))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                draft, { if (it.length <= ChatApi.MAX_TEXT) draft = it.replace("\n", " ") },
                Modifier.weight(1f), singleLine = true, enabled = inServer,
                placeholder = { Text(if (inServer) "Message or /command" else "Game not running") },
            )
            Spacer(Modifier.width(Gap.Item))
            Button(
                onClick = {
                    val text = draft.trim()
                    val sv = g?.server ?: return@Button
                    sending = true
                    sendNote = null
                    scope.launch {
                        val r = withContext(Dispatchers.IO) { runCatching { ChatApi.send(ctx, text, sv) } }
                        sending = false
                        r.onSuccess { lastSentId = it; draft = "" }
                            .onFailure { e -> sendNote = if (e is Exception) Cloud.explain(e) else e.toString() }
                    }
                },
                enabled = inServer && !sending && draft.isNotBlank(),
                shape = androidx.compose.foundation.shape.RoundedCornerShape(10.dp),
            ) { Text("Send") }
        }
        val last = outbox.firstOrNull { it.id == lastSentId }
        val status = sendNote ?: when {
            last == null && lastSentId != 0L -> "Sending…"
            last == null -> null
            last.status == "pending" -> "Sending “${short(last.text)}”…"
            last.status == "sent" -> "Sent “${short(last.text)}”"
            last.status == "expired" -> "Not sent: the game didn't pick it up within a minute."
            else -> "Not sent: ${last.note ?: "unknown reason"}"
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp, vertical = Gap.Line)) {
            Text(status ?: "", color = ChatDim, fontSize = 13.sp, modifier = Modifier.weight(1f))
            if (draft.isNotEmpty()) Text("${draft.length}/${ChatApi.MAX_TEXT}", color = ChatDim, fontSize = 13.sp)
        }
    }
}

/** Settings hint: delay and Cloudflare cost for a chat update speed (app + mod both check this often). */
fun chatSpeedNote(sec: Int): String {
    val perHour = 2 * 3600 / sec
    val budget = 97_000                       // free plan 100,000 a day, minus the tracker's own checks
    val fits = if (perHour * 24 <= budget) "so open chat all day fits the free plan."
        else "so roughly ${budget / perHour} hours of open chat a day on the free plan."
    return "Messages arrive in about $sec–${sec * 2} s. About ${"%,d".format(perHour)} Cloudflare requests an hour, $fits"
}

private fun short(s: String) = if (s.length <= 40) s else s.take(39) + "…"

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
