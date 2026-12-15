package com.example.mcstatus

import android.Manifest
import android.app.Activity
import android.widget.Toast
import android.content.Context
import android.net.Uri
import android.os.PowerManager
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import android.os.Build
import android.os.Bundle
import android.util.Base64
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.util.UUID

private val Black = Color(0xFF000000)
private val White = Color(0xFFFFFFFF)
internal val PanelColor = Color(0xFF111111)
private val LineColor = Color(0xFF2E2E2E)
private val Dim = Color(0xFF9A9A9A)
/** The one accent colour (picked in Settings): "someone is online", the header and the player cards. */
internal val OnlineGreen: Color get() = Accent.color

/**
 * One spacing scale for the whole app, so the same kind of gap is always the same size:
 * screens, cards and settings all line up.
 */
internal object Gap {
    /** Between cards, inside every card's edge, and around each screen. */
    val Card = 18.dp
    /** Between blocks inside a card: a heading and its content, content and its buttons. */
    val Block = 12.dp
    /** Between items of the same kind: setting rows (8 above and below), buttons, text fields. */
    val Item = 8.dp
    /** Between a line of text and the small line under it. */
    val Line = 4.dp
    /**
     * Every setting row is exactly this tall, with its text and switch centred, so rows with and
     * without a small line under the title sit the same distance apart.
     */
    val Row = 56.dp
}

private fun bwScheme(warning: Color) = darkColorScheme(
    primary = White, onPrimary = Black,
    secondary = White, onSecondary = Black,
    background = Black, onBackground = White,
    surface = Black, onSurface = White,
    surfaceVariant = Color(0xFF2A2A2A), onSurfaceVariant = Dim,
    outline = Color(0xFF5A5A5A), outlineVariant = LineColor,
    error = warning, onError = White,
)

internal val inForeground = mutableStateOf(false)
private val storeVersion = mutableIntStateOf(0)

sealed interface UiState {
    data class Ok(val s: ServerStatus) : UiState
    data class Err(val msg: String) : UiState
}

class MainActivity : ComponentActivity() {
    override fun onStart() { super.onStart(); inForeground.value = true }
    override fun onStop() { inForeground.value = false; super.onStop() }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleIntent(intent)
    }

    /** A tap on a join/leave alert carries the server id: turn alerts off for it. */
    private fun handleIntent(i: Intent?) {
        val id = i?.getStringExtra("mute_id") ?: return
        val nid = i.getLongExtra("nid", -1L)
        val prefs = getSharedPreferences("mc", 0)
        if (nid != -1L && prefs.getLong("last_nid", -1L) == nid) return // already handled
        prefs.edit().putLong("last_nid", nid).apply()
        val list = ServerStore.load(this)
        val sv = list.find { it.id == id } ?: return
        if (!sv.notify) return
        val updated = list.map { if (it.id == id) it.copy(notify = false) else it }
        ServerStore.save(this, updated)
        if (updated.none { it.notify || it.record }) stopService(Intent(this, MonitorService::class.java))
        storeVersion.intValue++
        Toast.makeText(this, "Alerts turned off for ${sv.name}", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        TimeFmt.init(this)
        Accent.init(this)
        if (savedInstanceState == null) {
            handleIntent(intent)
            // Auto backup: every app open by default; otherwise make sure the next timed one is planned.
            val app = applicationContext
            Thread {
                if (AutoBackup.mode(app) == AutoBackup.MODE_OPEN) AutoBackup.run(app)
                AutoBackup.schedule(app)
            }.start()
        }
        setContent {
            MaterialTheme(colorScheme = bwScheme(Accent.warning)) {
                Surface(Modifier.fillMaxSize(), color = Black) { App() }
            }
        }
    }
}

fun parseAddress(raw: String): Pair<String, Int> {
    val t = raw.trim().removePrefix("minecraft://")
    val i = t.lastIndexOf(':')
    return if (i > 0 && i < t.length - 1 && t.substring(i + 1).all { it.isDigit() })
        t.substring(0, i) to t.substring(i + 1).toInt()
    else t to 25565
}

@Composable
fun Panel(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(
        modifier.fillMaxWidth(),
        shape = RoundedCornerShape(12.dp),
        colors = CardDefaults.cardColors(containerColor = PanelColor),
        border = BorderStroke(1.dp, LineColor),
    ) { Column(Modifier.padding(Gap.Card), content = content) }
}

@Composable
fun App() {
    val ctx = LocalContext.current
    var servers by remember { mutableStateOf(ServerStore.load(ctx)) }
    var selectedId by remember { mutableStateOf<String?>(null) }
    val statuses = remember { mutableStateMapOf<String, UiState>() }
    var dialogOpen by remember { mutableStateOf(false) }
    var dialogServer by remember { mutableStateOf<Server?>(null) }
    var pendingId by remember { mutableStateOf<String?>(null) }
    val fg by inForeground
    var showSettings by remember { mutableStateOf(false) }
    var showChat by remember { mutableStateOf(false) }
    var boardFor by remember { mutableStateOf<String?>(null) } // server id whose secret leaderboard is open
    var refreshTick by remember { mutableIntStateOf(0) }
    var refreshing by remember { mutableStateOf(false) }
    var histTick by remember { mutableIntStateOf(0) }
    val storeVer by storeVersion

    // Pick up changes made outside the UI (e.g. alerts turned off by tapping a notification).
    LaunchedEffect(storeVer) { if (storeVer > 0) servers = ServerStore.load(ctx) }

    fun update(list: List<Server>) { servers = list; ServerStore.save(ctx, list) }

    // The background watcher runs whenever any server has alerts or history recording on.
    fun syncService() {
        val svc = Intent(ctx, MonitorService::class.java)
        if (servers.any { it.notify || it.record }) ContextCompat.startForegroundService(ctx, svc) else ctx.stopService(svc)
    }

    // Ask once, the first time watching starts, to let the watcher run in deep sleep.
    var askBattery by remember { mutableStateOf(false) }
    fun maybeAskBattery(on: Boolean) {
        if (!on) return
        val prefs = ctx.getSharedPreferences("mc", 0)
        if (prefs.getBoolean("asked_battery", false)) return
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(ctx.packageName)) return
        prefs.edit().putBoolean("asked_battery", true).apply()
        askBattery = true
    }

    fun setNotify(id: String, on: Boolean) {
        update(servers.map { if (it.id == id) it.copy(notify = on) else it })
        syncService()
        maybeAskBattery(on)
    }

    fun setRecord(id: String, on: Boolean) {
        update(servers.map { if (it.id == id) it.copy(record = on) else it })
        syncService()
        maybeAskBattery(on)
    }

    if (askBattery) {
        AlertDialog(
            onDismissRequest = { askBattery = false },
            containerColor = PanelColor, titleContentColor = White, textContentColor = White,
            title = { Text("Keep watching while the phone sleeps?") },
            text = {
                Text(
                    "Android pauses apps to save battery when the screen is off. Allow MC Status to run " +
                        "unrestricted so alerts and player history keep working. You can change this later in Settings."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    askBattery = false
                    runCatching {
                        ctx.startActivity(
                            Intent(
                                android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:${ctx.packageName}"),
                            )
                        )
                    }
                }) { Text("Allow") }
            },
            dismissButton = { TextButton(onClick = { askBattery = false }) { Text("Not now") } },
        )
    }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        val id = pendingId
        if (granted && id != null) setNotify(id, true)
    }

    fun requestNotify(id: String, on: Boolean) {
        if (on && Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) { pendingId = id; permLauncher.launch(Manifest.permission.POST_NOTIFICATIONS) }
        else setNotify(id, on)
    }

    // Make sure the watcher is running if any server has alerts on.
    LaunchedEffect(Unit) {
        if (servers.any { it.notify || it.record })
            ContextCompat.startForegroundService(ctx, Intent(ctx, MonitorService::class.java))
    }

    // Refresh every server every 10s; the open server also tries the full player list.
    LaunchedEffect(servers.map { Triple(it.id, it.address, it.record) }, selectedId, fg, refreshTick) {
        if (!fg) return@LaunchedEffect // no polling while the app is in the background
        var hadMiss = false
        while (true) {
            refreshing = true
            coroutineScope {
                servers.map { sv ->
                    async(Dispatchers.IO) {
                        val (h, p) = parseAddress(sv.address)
                        val r = runCatching { McPing.fetch(h, p, sv.id == selectedId) }
                        if (sv.record) Sessions.pingResult(ctx, sv.id, r.isSuccess)
                        r.getOrNull()?.let { res ->
                            if (sv.record) Sessions.seeUuids(ctx, sv.id, res.ids)
                            if (sv.record && (res.fullPlayerList || res.players.size >= res.online))
                                Sessions.observe(ctx, sv.id, res.players)
                        }
                        statuses[sv.id] = r.fold(
                            { UiState.Ok(it) },
                            { UiState.Err(it.message ?: it.javaClass.simpleName) },
                        )
                    }
                }.awaitAll()
            }
            // A recorded server didn't answer the phone (or just came back after a miss): confirm with
            // Cloudflare right away instead of trusting the phone's connection.
            val miss = servers.any { it.record && statuses[it.id] is UiState.Err }
            if ((miss || hadMiss) && Cloud.synced(ctx) &&
                withContext(Dispatchers.IO) { Cloud.syncIfDue(ctx, 30_000L) }) histTick++
            hadMiss = miss
            refreshing = false
            delay(SettingsStore.load(ctx).uiRefreshSec * 1000L)
        }
    }

    // Download sessions from the cloud tracker (if set up) while the app is open.
    LaunchedEffect(fg, selectedId) {
        if (!fg) return@LaunchedEffect
        while (true) {
            if (withContext(Dispatchers.IO) { Cloud.syncIfDue(ctx, 60_000L) }) histTick++
            delay(120_000L)
        }
    }

    val sel = servers.find { it.id == selectedId }
    BackHandler(enabled = showSettings || sel != null) {
        if (showSettings) showSettings = false else selectedId = null
    }

    Column(Modifier.fillMaxSize().statusBarsPadding().padding(Gap.Card)) {
        if (showSettings) {
            SettingsScreen { showSettings = false }
        } else if (showChat) {
            ChatScreen { showChat = false }
        } else if (sel != null && boardFor == sel.id) {
            LeaderboardScreen(sel, histTick) { boardFor = null }
        } else if (sel == null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("SERVERS", style = MaterialTheme.typography.titleMedium, letterSpacing = 3.sp)
                Spacer(Modifier.weight(1f))
                OutlinedButton(
                    onClick = { dialogServer = null; dialogOpen = true },
                    border = BorderStroke(1.dp, White),
                ) { Text("+ Add") }
            }
            Row(Modifier.fillMaxWidth().padding(bottom = Gap.Card), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { refreshTick++ }, enabled = !refreshing) {
                    Text(if (refreshing) "Refreshing…" else "↻ Refresh")
                }
                TextButton(onClick = { showSettings = true }) { Text("Settings") }
                if (Cloud.chatReady(ctx)) TextButton(onClick = { showChat = true }) { Text("Chat") }
            }
            if (servers.isEmpty()) Text("No servers yet.", color = Dim)
            LazyColumn(verticalArrangement = Arrangement.spacedBy(Gap.Card)) {
                items(servers, key = { it.id }) { sv ->
                    ServerRow(sv, statuses[sv.id], { selectedId = sv.id }, { requestNotify(sv.id, it) })
                }
            }
        } else {
            val st = statuses[sel.id]
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { selectedId = null }) { Text("‹ Back") }
                Spacer(Modifier.weight(1f))
                TextButton(onClick = { refreshTick++ }, enabled = !refreshing) {
                    Text(if (refreshing) "Refreshing…" else "↻ Refresh")
                }
                TextButton(onClick = { dialogServer = sel; dialogOpen = true }) { Text("Edit") }
            }
            Text(sel.name, style = MaterialTheme.typography.headlineMedium)
            Text(sel.address, color = Dim)
            Spacer(Modifier.height(Gap.Card))
            val scope = rememberCoroutineScope()
            val hist by produceState<History?>(null, sel.id, st, histTick) {
                value = withContext(Dispatchers.IO) { Sessions.history(ctx, sel.id) }
            }
            val storage by produceState<Long?>(null, hist) {
                value = withContext(Dispatchers.IO) { Sessions.storageBytes(ctx) }
            }
            var confirmClear by remember { mutableStateOf(false) }
            var confirmStop by remember(sel.id) { mutableStateOf(false) }
            var mergeBase by remember(sel.id) { mutableStateOf<MemberStats?>(null) }
            var mergeError by remember(sel.id) { mutableStateOf<String?>(null) }
            var splitTarget by remember(sel.id) { mutableStateOf<MemberStats?>(null) }
            var openCard by rememberSaveable(sel.id) { mutableStateOf<String?>(null) } // the one open player card
            var assigning by remember(sel.id) { mutableStateOf(false) }        // "Who is this?" for new UUIDs
            var uuidEdit by remember(sel.id) { mutableStateOf<MemberStats?>(null) }
            var refreshingName by remember(sel.id) { mutableStateOf<String?>(null) }
            val historyBlock: LazyListScope.() -> Unit = {
                historyItems(
                    // Turning recording on is instant; turning it off asks first, so a misclick can't stop it.
                    hist, sel.record, st, { on -> if (on) setRecord(sel.id, true) else confirmStop = true }, { confirmClear = true },
                    onMerge = { mergeError = null; mergeBase = it },
                    onSplit = { splitTarget = it },
                    openCard = openCard,
                    onOpenCard = { openCard = it },
                    storageBytes = storage,
                    onAssignUuid = { assigning = true },
                    onEditUuid = { uuidEdit = it },
                    onRefreshName = { m ->
                        val uuid = m.uuid
                        if (uuid != null && refreshingName == null) scope.launch {
                            refreshingName = m.name
                            // Only here does the app ask Mojang for a name: when the user taps Refresh name.
                            val r = withContext(Dispatchers.IO) { runCatching { Mojang.nameOf(uuid) } }
                            r.onSuccess { name ->
                                if (name != null) {
                                    withContext(Dispatchers.IO) { Sessions.saveAccountName(ctx, sel.id, uuid, name) }
                                    histTick++
                                } else Toast.makeText(ctx, "No Minecraft account with this UUID", Toast.LENGTH_SHORT).show()
                            }.onFailure { Toast.makeText(ctx, "Can't reach Mojang. Try again.", Toast.LENGTH_SHORT).show() }
                            refreshingName = null
                        }
                    },
                    refreshingName = refreshingName,
                )
            }
            when (st) {
                is UiState.Ok -> Result(st.s, hist, historyBlock, onMotdTap = { if (MotdTaps.tap()) boardFor = sel.id })
                is UiState.Err -> LazyColumn(verticalArrangement = Arrangement.spacedBy(Gap.Card)) {
                    item { Text("Can't reach server: ${st.msg}", color = Dim) }
                    historyBlock()
                }
                null -> CircularProgressIndicator()
            }
            mergeBase?.let { base ->
                MergeDialog(
                    base, hist?.members ?: emptyList(), mergeError,
                    onSave = { members, name ->
                        scope.launch {
                            val err = withContext(Dispatchers.IO) { Sessions.merge(ctx, sel.id, members, name) }
                            if (err == null) { mergeBase = null; histTick++ } else mergeError = err
                        }
                    },
                    onDismiss = { mergeBase = null },
                )
            }
            val fresh = hist?.newUuids.orEmpty()
            LaunchedEffect(fresh.isEmpty()) { if (fresh.isEmpty()) assigning = false }
            if (assigning) fresh.firstOrNull()?.let { seen ->
                fun answer(member: String) = scope.launch {
                    withContext(Dispatchers.IO) { Sessions.assignUuid(ctx, sel.id, seen.uuid, member) }
                    histTick++ // the next new UUID (if any) is asked right after
                }
                AssignUuidDialog(
                    seen, hist?.members.orEmpty(), fresh.size,
                    onSave = { answer(it) }, onSkip = { answer("") }, onDismiss = { assigning = false },
                )
            }
            uuidEdit?.let { m ->
                EditUuidDialog(
                    m, hist?.uuids.orEmpty(), hist?.members.orEmpty(),
                    onSave = { uuid ->
                        uuidEdit = null
                        scope.launch {
                            withContext(Dispatchers.IO) { Sessions.setMemberUuid(ctx, sel.id, m, uuid) }
                            histTick++
                        }
                    },
                    onDismiss = { uuidEdit = null },
                )
            }
            splitTarget?.let { m ->
                AlertDialog(
                    onDismissRequest = { splitTarget = null },
                    containerColor = PanelColor, titleContentColor = White, textContentColor = White,
                    title = { Text("Split ${m.shown}?") },
                    text = { Text("${m.usernames.joinToString(", ")} become separate members again.") },
                    confirmButton = {
                        Row {
                            TextButton(onClick = { splitTarget = null }) { Text("Cancel") }
                            TextButton(onClick = {
                                splitTarget = null
                                scope.launch {
                                    withContext(Dispatchers.IO) { Sessions.split(ctx, sel.id, m.name) }
                                    histTick++
                                }
                            }) { Text("Split") }
                        }
                    },
                )
            }
            if (confirmStop) AlertDialog(
                onDismissRequest = { confirmStop = false },
                containerColor = PanelColor, titleContentColor = White, textContentColor = White,
                title = { Text("Turn off player history?") },
                text = { Text("Stops recording for ${sel.name}. Saved history stays.") },
                confirmButton = {
                    Row {
                        TextButton(onClick = { confirmStop = false }) { Text("Cancel") }
                        TextButton(onClick = { confirmStop = false; setRecord(sel.id, false) }) { Text("Turn off") }
                    }
                },
            )
            if (confirmClear) AlertDialog(
                onDismissRequest = { confirmClear = false },
                containerColor = PanelColor, titleContentColor = White, textContentColor = White,
                title = { Text("Clear history?") },
                text = { Text("Deletes all sessions for ${sel.name}. Can't be undone.") },
                confirmButton = {
                    Row {
                        TextButton(onClick = { confirmClear = false }) { Text("Cancel") }
                        TextButton(onClick = {
                            confirmClear = false
                            scope.launch {
                                withContext(Dispatchers.IO) { Sessions.clear(ctx, sel.id, sel.address) }
                                histTick++
                            }
                        }) { Text("Clear") }
                    }
                },
            )
        }
    }

    if (dialogOpen) {
        val d = dialogServer
        ServerDialog(
            initial = d,
            onSave = { n, a ->
                val name = n.ifBlank { a }
                if (d == null) update(servers + Server(UUID.randomUUID().toString(), name, a))
                else update(servers.map { if (it.id == d.id) it.copy(name = name, address = a) else it })
                syncService()
                dialogOpen = false
            },
            onDelete = if (d == null) null else ({
                update(servers.filter { it.id != d.id })
                statuses.remove(d.id)
                Thread { Sessions.forget(ctx, d.id, d.address) }.start()
                syncService()
                if (selectedId == d.id) selectedId = null
                dialogOpen = false
            }),
            onDismiss = { dialogOpen = false },
        )
    }
}

@Composable
fun ServerRow(sv: Server, st: UiState?, onOpen: () -> Unit, onNotify: (Boolean) -> Unit) {
    Panel(Modifier.clickable { onOpen() }) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(sv.name, style = MaterialTheme.typography.titleMedium)
                Text(sv.address, style = MaterialTheme.typography.bodySmall, color = Dim)
                Spacer(Modifier.height(Gap.Line))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    when (st) {
                        is UiState.Ok -> {
                            Text("● ", color = if (st.s.online > 0) OnlineGreen else Dim)
                            Text("${st.s.online}/${st.s.max} online")
                            st.s.latencyMs?.let { Text("  ·  $it ms", color = Dim) }
                        }
                        is UiState.Err -> Text("○ offline", color = Dim)
                        else -> Text("… checking", color = Dim)
                    }
                }
            }
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Text("Alerts", style = MaterialTheme.typography.bodySmall, color = Dim)
                Switch(checked = sv.notify, onCheckedChange = onNotify)
            }
        }
    }
}

@Composable
fun ServerDialog(initial: Server?, onSave: (String, String) -> Unit, onDelete: (() -> Unit)?, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var addr by remember { mutableStateOf(initial?.address ?: "") }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = PanelColor, titleContentColor = White, textContentColor = White,
        title = { Text(if (initial == null) "Add server" else "Edit server") },
        text = {
            Column {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                Spacer(Modifier.height(Gap.Item))
                OutlinedTextField(addr, { addr = it }, label = { Text("Address") }, singleLine = true)
            }
        },
        confirmButton = {
            Row {
                if (onDelete != null) TextButton(onClick = onDelete) { Text("Delete") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
                TextButton(onClick = { onSave(name.trim(), addr.trim()) }, enabled = addr.isNotBlank()) { Text("Save") }
            }
        },
    )
}

@Composable
fun Stat(k: String, v: String) = InfoRow(k, androidx.compose.ui.text.AnnotatedString(v))

/**
 * A label on the left and its value on the right, neat for any length: the value keeps its natural
 * width up to 60% of the row and wraps right-aligned beyond that; the label takes the rest and wraps
 * too, so the two never touch or overlap.
 */
@Composable
fun InfoRow(k: String, v: androidx.compose.ui.text.AnnotatedString, vertical: androidx.compose.ui.unit.Dp = 4.dp) =
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = vertical)) {
        val maxValue = maxWidth * 0.6f
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            Text(k, Modifier.weight(1f).padding(end = 12.dp), color = Dim)
            Text(v, Modifier.widthIn(max = maxValue), textAlign = androidx.compose.ui.text.style.TextAlign.End)
        }
    }

@Composable
fun Result(s: ServerStatus, hist: History? = null, history: LazyListScope.() -> Unit = {}, onMotdTap: () -> Unit = {}) {
    LazyColumn(verticalArrangement = Arrangement.spacedBy(Gap.Card)) {
        item {
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val bmp = remember(s.favicon) {
                        s.favicon?.substringAfter("base64,", "")?.takeIf { it.isNotEmpty() }?.let {
                            runCatching {
                                val b = Base64.decode(it, Base64.DEFAULT)
                                BitmapFactory.decodeByteArray(b, 0, b.size)?.asImageBitmap()
                            }.getOrNull()
                        }
                    }
                    if (bmp != null) { Image(bmp, null, Modifier.size(56.dp)); Spacer(Modifier.width(12.dp)) }
                    // No ripple: the secret leaderboard stays a secret.
                    Text(
                        s.motd.ifEmpty { "(no MOTD)" },
                        Modifier.clickable(
                            interactionSource = remember { androidx.compose.foundation.interaction.MutableInteractionSource() },
                            indication = null, onClick = onMotdTap,
                        ),
                    )
                }
            }
        }
        item {
            Panel {
                Text("Stats", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(Gap.Block))
                Stat("Players", "${s.online} / ${s.max}")
                LinearProgressIndicator(
                    progress = { if (s.max > 0) (s.online.toFloat() / s.max).coerceIn(0f, 1f) else 0f },
                    modifier = Modifier.fillMaxWidth().padding(vertical = Gap.Item),
                )
                Stat("Version", s.version)
                Stat("Protocol", s.protocol.toString())
                Stat("Latency", s.latencyMs?.let { "$it ms" } ?: "n/a")
                s.extras.forEach { (k, v) -> Stat(k.replaceFirstChar { it.uppercase() }, v) }
            }
        }
        item {
            Panel {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Online players", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    Text("${s.online}", color = if (s.online > 0) OnlineGreen else Dim)
                }
                Spacer(Modifier.height(Gap.Block))
                if (s.players.isEmpty()) Text(
                    if (s.online > 0) "${s.online} online, but the server doesn't share names."
                    else "Nobody online right now.",
                    color = Dim,
                )
                // Show the merged member name next to a username, the same name the player cards use.
                val memberOf = remember(hist) {
                    hist?.members.orEmpty().flatMap { m -> m.usernames.map { it.lowercase() to m.shown } }.toMap()
                }
                s.players.forEach { p ->
                    Row(Modifier.padding(vertical = 2.dp), verticalAlignment = Alignment.CenterVertically) {
                        Box(Modifier.size(7.dp).background(OnlineGreen, RoundedCornerShape(4.dp)))
                        Spacer(Modifier.width(8.dp))
                        Text(p)
                        memberOf[p.lowercase()]?.takeIf { !it.equals(p, ignoreCase = true) }?.let {
                            Text("  ($it)", color = Dim, style = MaterialTheme.typography.bodySmall)
                        }
                    }
                }
                if (!s.fullPlayerList && s.online > 0) {
                    Spacer(Modifier.height(Gap.Block))
                    Text(
                        if (s.queryWorks) "Sample only (query missed, retrying)" else "Sample only (enable-query is off)",
                        style = MaterialTheme.typography.bodySmall, color = Dim,
                    )
                }
            }
        }
        history()
    }
}


@Composable
fun ToggleRow(title: String, sub: String?, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = Gap.Row), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = Dim)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
fun HourStepper(label: String, hour: Int, onChange: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = Gap.Row), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f), color = Dim)
        TextButton(onClick = { onChange((hour + 23) % 24) }) { Text("–") }
        Text(TimeFmt.hour(hour))
        TextButton(onClick = { onChange((hour + 1) % 24) }) { Text("+") }
    }
}

@Composable
fun SettingsScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var cfg by remember { mutableStateOf(SettingsStore.load(ctx)) }
    fun set(n: AppSettings) { cfg = n; SettingsStore.save(ctx, n) }
    // Cloudflare-only options (Game chat, Cloud only in Battery Saver) show only once the tracker has synced.
    var cloudOn by remember { mutableStateOf(Cloud.synced(ctx)) }
    fun ignoring() = (ctx.getSystemService(Context.POWER_SERVICE) as PowerManager)
        .isIgnoringBatteryOptimizations(ctx.packageName)
    var unrestricted by remember { mutableStateOf(ignoring()) }
    var exact by remember { mutableStateOf(Keepalive.canExact(ctx)) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        unrestricted = ignoring()
        exact = Keepalive.canExact(ctx)
        Keepalive.startIfNeeded(ctx) // re-plan the next wake-up with the new permission
    }
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    fun toast(msg: String) = Toast.makeText(ctx, msg, Toast.LENGTH_LONG).show()
    var pendingImport by remember { mutableStateOf<Uri?>(null) }
    val showLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        r.data?.data?.let { pendingImport = it }
    }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) pendingImport = uri
    }
    pendingImport?.let { uri ->
        AlertDialog(
            onDismissRequest = { pendingImport = null },
            containerColor = PanelColor, titleContentColor = White, textContentColor = White,
            title = { Text("Restore backup?") },
            text = { Text("Replaces your servers, settings and history.") },
            confirmButton = {
                Row {
                    TextButton(onClick = { pendingImport = null }) { Text("Cancel") }
                    TextButton(onClick = {
                        pendingImport = null
                        busy = true
                        scope.launch {
                            val r = withContext(Dispatchers.IO) {
                                runCatching {
                                    val text = ctx.contentResolver.openInputStream(uri)!!.use { it.readBytes().decodeToString() }
                                    Backup.import(ctx, text)
                                }
                            }
                            busy = false
                            r.onSuccess {
                                toast("Backup restored")
                                val svc = Intent(ctx, MonitorService::class.java)
                                if (ServerStore.load(ctx).any { it.notify || it.record })
                                    ContextCompat.startForegroundService(ctx, svc)
                                else ctx.stopService(svc)
                                (ctx as? Activity)?.recreate() // reload every screen from the restored data
                            }.onFailure { toast("Restore failed: ${it.message}") }
                        }
                    }) { Text("Restore") }
                }
            },
        )
    }

    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Gap.Card)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Back") }
        }
        Text("SETTINGS", style = MaterialTheme.typography.titleMedium, letterSpacing = 3.sp)

        if (cloudOn) {
            val usage by produceState<Pair<Boolean, CloudUsage?>>(false to null, cloudOn) {
                value = true to withContext(Dispatchers.IO) { Cloud.usage(ctx) }
            }
            UsagePanel(usage.second, loaded = usage.first)
        }

        Panel {
            Text("Notifications", style = MaterialTheme.typography.titleMedium)
            ToggleRow("Player joined", null, cfg.notifyJoin) {
                set(cfg.copy(notifyJoin = it))
            }
            ToggleRow("Player left", null, cfg.notifyLeave) {
                set(cfg.copy(notifyLeave = it))
            }
            ToggleRow(
                "Player count changed",
                "For servers that hide names",
                cfg.notifyCount,
            ) { set(cfg.copy(notifyCount = it)) }
            ToggleRow(
                "Server offline / back online",
                null,
                cfg.notifyServer,
            ) { set(cfg.copy(notifyServer = it)) }
            ToggleRow(
                "Quiet hours",
                "Silences alerts only",
                cfg.quietOn,
            ) { set(cfg.copy(quietOn = it)) }
            if (cfg.quietOn) {
                HourStepper("From", cfg.quietStart) { set(cfg.copy(quietStart = it)) }
                HourStepper("To", cfg.quietEnd) { set(cfg.copy(quietEnd = it)) }
            }
            if (!cfg.notifyJoin && !cfg.notifyLeave && !cfg.notifyCount && !cfg.notifyServer)
                Text("All alerts off", Modifier.padding(bottom = Gap.Block), style = MaterialTheme.typography.bodySmall, color = Dim)
            OutlinedButton(onClick = {
                runCatching {
                    ctx.startActivity(
                        Intent(android.provider.Settings.ACTION_CHANNEL_NOTIFICATION_SETTINGS)
                            .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                            .putExtra(android.provider.Settings.EXTRA_CHANNEL_ID, "monitor_min")
                    )
                }
            }, modifier = Modifier.fillMaxWidth(), border = BorderStroke(1.dp, LineColor)) {
                Text("Hide persistent notification")
            }
        }

        Panel {
            Text("Colour", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(Gap.Block))
            AccentPicker()
        }

        Panel {
            Text("Time format", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(Gap.Block))
            ChoiceRow(listOf(1 to "24-hour (14:00)", 0 to "12-hour (2 PM)"), if (cfg.use24h) 1 else 0) {
                set(cfg.copy(use24h = it == 1))
            }
        }

        // Game chat always runs on your own tracker. Dev build: the one set below. Public build: add it here.
        var chatTick by remember { mutableIntStateOf(0) }
        val chatOn = remember(cloudOn, chatTick) { Cloud.chatReady(ctx) }
        if (chatOn || !BuildConfig.DEV) Panel {
            Text("Game chat", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(Gap.Block))
            if (!BuildConfig.DEV) {
                ChatConnect(chatOn) { chatTick++ }
                if (chatOn) Spacer(Modifier.height(Gap.Block))
            }
            if (chatOn) {
                Text("Speed")
                Spacer(Modifier.height(Gap.Item))
                ChoiceRow(listOf(1 to "1s", 2 to "2s", 3 to "3s", 5 to "5s"), cfg.chatPollSec) {
                    set(cfg.copy(chatPollSec = it))
                }
                Text(chatSpeedNote(cfg.chatPollSec), Modifier.padding(top = Gap.Item),
                    style = MaterialTheme.typography.bodySmall, color = Dim)
                Spacer(Modifier.height(Gap.Block))
                Text("Slow down after")
                Spacer(Modifier.height(Gap.Item))
                ChoiceRow(listOf(5 to "5m", 10 to "10m", 30 to "30m", 0 to "Never"), cfg.chatIdleMin) {
                    set(cfg.copy(chatIdleMin = it))
                }
            }
        }

        Panel {
            Text("App refresh", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(Gap.Block))
            ChoiceRow(listOf(5 to "5s", 10 to "10s", 30 to "30s", 60 to "1m"), cfg.uiRefreshSec) {
                set(cfg.copy(uiRefreshSec = it))
            }
        }

        Panel {
            Text("Background checks", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(Gap.Block))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap.Item)) {
                listOf(15 to "15s", 30 to "30s", 60 to "1m", 300 to "5m", 900 to "15m").forEach { (sec, label) ->
                    val m = Modifier.weight(1f)
                    if (cfg.intervalSec == sec) {
                        Button(onClick = { set(cfg.copy(intervalSec = sec)) }, modifier = m,
                            contentPadding = PaddingValues(0.dp)) { Text(label) }
                    } else {
                        OutlinedButton(onClick = { set(cfg.copy(intervalSec = sec)) }, modifier = m,
                            contentPadding = PaddingValues(0.dp),
                            border = BorderStroke(1.dp, LineColor)) { Text(label) }
                    }
                }
            }
        }

        Panel {
            Text("Save battery", style = MaterialTheme.typography.titleMedium)
            ToggleRow("Wi-Fi only", null, cfg.wifiOnly) {
                set(cfg.copy(wifiOnly = it))
            }
            if (cloudOn) ToggleRow(
                "Cloud only in Battery Saver",
                "Tracker records instead",
                cfg.slowOnSaver,
            ) { set(cfg.copy(slowOnSaver = it)) }
        }

        if (BuildConfig.DEV) {
            Panel {
                Text("Playtime tracker", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(Gap.Block))
                var cUrl by remember { mutableStateOf(Cloud.url(ctx)) }
                var cToken by remember { mutableStateOf(Cloud.token(ctx)) }
                var cStatus by remember { mutableStateOf(Cloud.status(ctx)) }
                var cBusy by remember { mutableStateOf(false) }
                OutlinedTextField(
                    cUrl, { cUrl = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Tracker address") },
                    placeholder = { Text("mc-status-tracker.NAME.workers.dev") },
                )
                Spacer(Modifier.height(Gap.Item))
                OutlinedTextField(
                    cToken, { cToken = it }, Modifier.fillMaxWidth(), singleLine = true,
                    label = { Text("Token") },
                    visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
                )
                Spacer(Modifier.height(Gap.Block))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap.Item)) {
                    Button(
                        onClick = {
                            Cloud.save(ctx, cUrl, cToken)
                            cUrl = Cloud.url(ctx)
                            cBusy = true
                            scope.launch {
                                withContext(Dispatchers.IO) { runCatching { Cloud.sync(ctx) } }
                                cStatus = Cloud.status(ctx)
                                cloudOn = Cloud.synced(ctx)
                                cBusy = false
                            }
                        },
                        enabled = !cBusy && cUrl.isNotBlank() && cToken.isNotBlank(), modifier = Modifier.weight(1f),
                    ) { Text(if (cBusy) "Syncing…" else "Save & sync") }
                    if (Cloud.enabled(ctx)) OutlinedButton(
                        onClick = { Cloud.save(ctx, "", ""); cUrl = ""; cToken = ""; cStatus = "Tracker off."; cloudOn = false },
                        enabled = !cBusy, modifier = Modifier.weight(1f), border = BorderStroke(1.dp, LineColor),
                    ) { Text("Turn off") }
                }
                if (cStatus.isNotBlank()) {
                    Spacer(Modifier.height(Gap.Item))
                    Text(cStatus, style = MaterialTheme.typography.bodySmall, color = Dim)
                }
            }
            if (cloudOn) InvitesPanel()
        } else {
            JoinPanel(cloudOn) { cloudOn = Cloud.synced(ctx); chatTick++ }
        }

        Panel {
            Text("Backup", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(Gap.Block))
            var bMode by remember { mutableIntStateOf(AutoBackup.mode(ctx)) }
            var bHour by remember { mutableIntStateOf(AutoBackup.hour(ctx)) }
            var bEvery by remember { mutableIntStateOf(AutoBackup.everyHours(ctx)) }
            fun plan(m: Int = bMode, h: Int = bHour, e: Int = bEvery) {
                bMode = m; bHour = h; bEvery = e; AutoBackup.setPlan(ctx, m, h, e)
            }
            Text("Auto backup", color = Dim)
            Spacer(Modifier.height(Gap.Item))
            ChoiceRow(listOf(AutoBackup.MODE_OPEN to "App open", AutoBackup.MODE_DAILY to "Daily", AutoBackup.MODE_EVERY to "Interval"), bMode) { plan(m = it) }
            when (bMode) {
                AutoBackup.MODE_DAILY -> HourStepper("Time", bHour) { plan(h = it) }
                AutoBackup.MODE_EVERY -> {
                    Spacer(Modifier.height(Gap.Item))
                    ChoiceRow(listOf(1 to "1h", 6 to "6h", 12 to "12h", 24 to "24h"), bEvery) { plan(e = it) }
                }
            }
            val last = AutoBackup.last(ctx)
            Text(
                (if (last > 0) "Last " + TimeFmt.dateTime(last) else "No backup yet") + " · " + AutoBackup.folderLabel(ctx),
                Modifier.padding(top = Gap.Item), style = MaterialTheme.typography.bodySmall, color = Dim,
            )
            Spacer(Modifier.height(Gap.Block))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap.Item)) {
                Button(
                    onClick = {
                        // Opens the phone's file browser in the backup folder. Picking a file there offers to restore it.
                        val open = Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*")
                        if (Build.VERSION.SDK_INT >= 26) open.putExtra(android.provider.DocumentsContract.EXTRA_INITIAL_URI, AutoBackup.folderUri())
                        runCatching { showLauncher.launch(open) }.onFailure {
                            runCatching { ctx.startActivity(Intent(android.app.DownloadManager.ACTION_VIEW_DOWNLOADS)) }
                        }
                    },
                    enabled = !busy, modifier = Modifier.weight(1f),
                ) { Text("Show backup") }
                OutlinedButton(
                    onClick = { importLauncher.launch(arrayOf("application/json", "application/octet-stream", "text/plain")) },
                    enabled = !busy, modifier = Modifier.weight(1f), border = BorderStroke(1.dp, LineColor),
                ) { Text("Restore") }
            }
        }

        Panel {
            Text("Background restrictions", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(Gap.Block))
            Text(
                if (unrestricted) "Unrestricted" else "Android may pause alerts while the phone sleeps",
                style = MaterialTheme.typography.bodySmall, color = Dim,
            )
            Spacer(Modifier.height(Gap.Block))
            if (!unrestricted) {
                Button(onClick = {
                    val i = Intent(
                        android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:${ctx.packageName}"),
                    )
                    runCatching { launcher.launch(i) }.onFailure {
                        runCatching {
                            launcher.launch(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                        }
                    }
                }, modifier = Modifier.fillMaxWidth()) { Text("Allow unrestricted use") }
                Spacer(Modifier.height(Gap.Item))
            }
            if (Build.VERSION.SDK_INT >= 31) {
                Spacer(Modifier.height(Gap.Line))
                Text(
                    if (exact) "On-time checks: on" else "On-time checks: off",
                    style = MaterialTheme.typography.bodySmall, color = Dim,
                )
                if (!exact) {
                    Spacer(Modifier.height(Gap.Item))
                    Button(onClick = {
                        runCatching {
                            launcher.launch(
                                Intent(
                                    android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM,
                                    Uri.parse("package:${ctx.packageName}"),
                                )
                            )
                        }
                    }, modifier = Modifier.fillMaxWidth()) { Text("Allow alarms & reminders") }
                }
                Spacer(Modifier.height(Gap.Item))
            }
            OutlinedButton(onClick = {
                runCatching {
                    ctx.startActivity(
                        Intent(
                            android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:${ctx.packageName}"),
                        )
                    )
                }
            }, modifier = Modifier.fillMaxWidth(), border = BorderStroke(1.dp, LineColor)) { Text("Open app settings") }
            oemBatteryTip()?.let {
                Spacer(Modifier.height(Gap.Item))
                Text(it, style = MaterialTheme.typography.bodySmall, color = Dim)
            }
        }
    }
}


/** Today's Cloudflare requests against the free daily limit (counted by the tracker itself). */
@Composable
fun UsagePanel(u: CloudUsage?, loaded: Boolean) {
    Panel {
        val pct = if (u == null || u.limit <= 0) 0 else (u.today * 100L / u.limit).toInt()
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Cloudflare today", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (u != null) Text("$pct%", color = Dim)
        }
        Spacer(Modifier.height(Gap.Block))
        if (u != null) UsageBody(u, pct)
        else Text(if (loaded) "Not available. Re-run Deploy playtime tracker." else "Loading…", color = Dim)
    }
}

@Composable
private fun UsageBody(u: CloudUsage, pct: Int) {
    Column {
        Text("${"%,d".format(u.today)} / ${"%,d".format(u.limit)}")
        Spacer(Modifier.height(Gap.Item))
        Box(Modifier.fillMaxWidth().height(8.dp).background(Color(0xFF262626), RoundedCornerShape(4.dp))) {
            Box(
                Modifier.fillMaxWidth((u.today.toFloat() / u.limit).coerceIn(0f, 1f)).height(8.dp)
                    .background(if (pct >= 80) Accent.warning else White, RoundedCornerShape(4.dp))
            )
        }
        val c = java.util.Calendar.getInstance().apply { timeInMillis = u.resetsAt }
        val reset = TimeFmt.clock(c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE))
        Text("Resets $reset · Yesterday ${"%,d".format(u.yesterday)}", Modifier.padding(top = Gap.Item),
            style = MaterialTheme.typography.bodySmall, color = Dim)
    }
}

/** Five preset accent colours as round swatches; the chosen one has a white ring. */
@Composable
fun AccentPicker() {
    val ctx = LocalContext.current
    val sel = Accent.index.intValue
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Accent.presets.forEachIndexed { i, (name, c) ->
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier.size(44.dp).clip(RoundedCornerShape(22.dp))
                        .border(2.dp, if (i == sel) White else Color.Transparent, RoundedCornerShape(22.dp))
                        .clickable { Accent.set(ctx, i) }
                        .padding(5.dp).background(c, RoundedCornerShape(17.dp))
                )
                Text(name, Modifier.padding(top = Gap.Line), fontSize = 11.sp, color = if (i == sel) White else Dim)
            }
        }
    }
}

@Composable
fun ChoiceRow(options: List<Pair<Int, String>>, selected: Int, onPick: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap.Item)) {
        options.forEach { (value, label) ->
            val m = Modifier.weight(1f)
            if (selected == value) {
                Button(onClick = { onPick(value) }, modifier = m, contentPadding = PaddingValues(0.dp)) { Text(label) }
            } else {
                OutlinedButton(onClick = { onPick(value) }, modifier = m, contentPadding = PaddingValues(0.dp),
                    border = BorderStroke(1.dp, LineColor)) { Text(label) }
            }
        }
    }
}


/** Public build: join the shared playtime tracker with a one-time invite code from its owner. */
@Composable
fun JoinPanel(joined: Boolean, onChange: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var code by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var status by remember { mutableStateOf(if (Cloud.enabled(ctx)) Cloud.status(ctx) else "") }
    var confirmLeave by remember { mutableStateOf(false) }
    Panel {
        Text("Playtime tracker", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(Gap.Block))
        if (Cloud.enabled(ctx)) {
            Text(if (joined) "Joined" else "Joined, not synced yet")
            Text("Up to ${Cloud.MAX_SERVERS} servers", Modifier.padding(top = Gap.Line),
                style = MaterialTheme.typography.bodySmall, color = Dim)
            Spacer(Modifier.height(Gap.Block))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap.Item)) {
                Button(onClick = {
                    busy = true
                    scope.launch {
                        withContext(Dispatchers.IO) { runCatching { Cloud.sync(ctx) } }
                        status = Cloud.status(ctx); busy = false; onChange()
                    }
                }, enabled = !busy, modifier = Modifier.weight(1f)) { Text(if (busy) "Syncing…" else "Sync") }
                OutlinedButton(onClick = { confirmLeave = true }, enabled = !busy, modifier = Modifier.weight(1f),
                    border = BorderStroke(1.dp, LineColor)) { Text("Leave") }
            }
        } else {
            OutlinedTextField(
                code, { code = it.uppercase().take(20) }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("Invite code") }, placeholder = { Text("XXXX-XXXX-XXXX") },
            )
            Spacer(Modifier.height(Gap.Block))
            Button(onClick = {
                busy = true
                scope.launch {
                    val r = withContext(Dispatchers.IO) { runCatching { Cloud.redeem(ctx, code) } }
                    status = r.exceptionOrNull()?.let { e -> if (e is Exception) Cloud.explain(e) else e.toString() }
                        ?: Cloud.status(ctx)
                    if (r.isSuccess) code = ""
                    busy = false; onChange()
                }
            }, enabled = !busy && code.count { it.isLetterOrDigit() } >= 12, modifier = Modifier.fillMaxWidth()) {
                Text(if (busy) "Joining…" else "Join")
            }
        }
        if (status.isNotBlank()) {
            Spacer(Modifier.height(Gap.Item))
            Text(status, style = MaterialTheme.typography.bodySmall, color = Dim)
        }
    }
    if (confirmLeave) AlertDialog(
        onDismissRequest = { confirmLeave = false },
        containerColor = PanelColor, titleContentColor = White, textContentColor = White,
        title = { Text("Leave the tracker?") },
        text = { Text("You'll need a new invite code to join again. Saved history stays.") },
        confirmButton = {
            Row {
                TextButton(onClick = { confirmLeave = false }) { Text("Cancel") }
                TextButton(onClick = {
                    confirmLeave = false
                    Cloud.save(ctx, "", ""); status = ""; onChange()
                }) { Text("Leave") }
            }
        },
    )
}

/** Public build: your own tracker for game chat (an invite shares playtime only). */
@Composable
fun ChatConnect(connected: Boolean, onChange: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf(Cloud.chatUrl(ctx)) }
    var token by remember { mutableStateOf(Cloud.chatToken(ctx)) }
    var busy by remember { mutableStateOf(false) }
    var note by remember { mutableStateOf(if (connected) "Connected" else "Needs your own tracker") }
    OutlinedTextField(
        url, { url = it }, Modifier.fillMaxWidth(), singleLine = true,
        label = { Text("Your tracker address") }, placeholder = { Text("mc-status-tracker.NAME.workers.dev") },
    )
    Spacer(Modifier.height(Gap.Item))
    OutlinedTextField(
        token, { token = it }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("Your token") },
        visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
    )
    Spacer(Modifier.height(Gap.Block))
    Button(onClick = {
        busy = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching { Cloud.connectChat(ctx, url, token) } }
            note = r.exceptionOrNull()?.let { e -> if (e is Exception) Cloud.explain(e) else e.toString() } ?: "Connected"
            url = Cloud.chatUrl(ctx)
            busy = false; onChange()
        }
    }, enabled = !busy && url.isNotBlank() && token.isNotBlank(), modifier = Modifier.fillMaxWidth()) {
        Text(if (busy) "Connecting…" else "Connect")
    }
    Text(note, Modifier.padding(top = Gap.Item), style = MaterialTheme.typography.bodySmall, color = Dim)
}

/** Dev build, owner only: make one-time invite codes and see or remove the phones that joined. */
@Composable
fun InvitesPanel() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableIntStateOf(0) }
    val info by produceState<Pair<Boolean, SharedInfo?>>(false to null, tick) {
        value = true to withContext(Dispatchers.IO) { Cloud.shared(ctx) }
    }
    var note by remember { mutableStateOf("") }
    var newCode by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<InvitedPhone?>(null) }
    fun act(block: () -> Unit, after: () -> Unit = {}) {
        busy = true
        scope.launch {
            val r = withContext(Dispatchers.IO) { runCatching(block) }
            error = r.exceptionOrNull()?.let { e -> if (e is Exception) Cloud.explain(e) else e.toString() }
            if (r.isSuccess) after()
            busy = false; tick++
        }
    }
    Panel {
        val i = info.second
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text("Invites", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
            if (i != null) Text("${i.servers} / ${i.maxServers} servers", color = Dim)
        }
        Spacer(Modifier.height(Gap.Block))
        if (i == null) {
            Text(if (info.first) "Not available. Re-run Deploy playtime tracker." else "Loading…", color = Dim)
        } else {
        OutlinedTextField(note, { note = it.take(40) }, Modifier.fillMaxWidth(), singleLine = true, label = { Text("For") })
        Spacer(Modifier.height(Gap.Block))
        Button(onClick = { var c = ""; act({ c = Cloud.newInvite(ctx, note) }) { newCode = c; note = "" } },
            enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("New code") }
        newCode?.let { c ->
            Spacer(Modifier.height(Gap.Block))
            Text(c, style = MaterialTheme.typography.headlineSmall, letterSpacing = 2.sp)
            Text("Works once · 7 days", Modifier.padding(top = Gap.Line), style = MaterialTheme.typography.bodySmall, color = Dim)
            Spacer(Modifier.height(Gap.Item))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap.Item)) {
                OutlinedButton(onClick = {
                    val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("Invite code", c))
                    Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show()
                }, modifier = Modifier.weight(1f), border = BorderStroke(1.dp, LineColor)) { Text("Copy") }
                OutlinedButton(onClick = {
                    val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                        .putExtra(Intent.EXTRA_TEXT, "MC Status invite code: $c")
                    runCatching { ctx.startActivity(Intent.createChooser(send, null)) }
                }, modifier = Modifier.weight(1f), border = BorderStroke(1.dp, LineColor)) { Text("Share") }
            }
        }
        error?.let {
            Text(it, Modifier.padding(top = Gap.Item), style = MaterialTheme.typography.bodySmall, color = Accent.warning)
        }
        if (i.invites.isNotEmpty()) {
            Spacer(Modifier.height(Gap.Block))
            Text("Unused codes", color = Dim)
            i.invites.forEach { inv ->
                Row(Modifier.fillMaxWidth().heightIn(min = Gap.Row), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = Gap.Block)) {
                        Text(inv.code)
                        Text(listOfNotNull(inv.note, "until " + TimeFmt.dateTime(inv.expires)).joinToString(" · "),
                            style = MaterialTheme.typography.bodySmall, color = Dim)
                    }
                    TextButton(onClick = { act({ Cloud.cancelInvite(ctx, inv.code) }) }, enabled = !busy) { Text("Cancel") }
                }
            }
        }
        Spacer(Modifier.height(Gap.Block))
        Text(if (i.phones.isEmpty()) "No phones joined" else "Phones", color = Dim)
        i.phones.forEach { ph ->
            Row(Modifier.fillMaxWidth().heightIn(min = Gap.Row), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f).padding(end = Gap.Block)) {
                    Text(listOfNotNull(ph.note, ph.name).joinToString(" · ").ifBlank { "Phone" })
                    Text(listOf("Seen " + TimeFmt.dateTime(ph.seen), ph.servers.size.toString() + " server(s)").joinToString(" · "),
                        style = MaterialTheme.typography.bodySmall, color = Dim)
                }
                TextButton(onClick = { removing = ph }, enabled = !busy) { Text("Remove") }
            }
        }
        }
    }
    removing?.let { ph ->
        AlertDialog(
            onDismissRequest = { removing = null },
            containerColor = PanelColor, titleContentColor = White, textContentColor = White,
            title = { Text("Remove this phone?") },
            text = { Text("It stops syncing at once, and its servers are no longer tracked.") },
            confirmButton = {
                Row {
                    TextButton(onClick = { removing = null }) { Text("Cancel") }
                    TextButton(onClick = { removing = null; act({ Cloud.removePhone(ctx, ph.id) }) }) { Text("Remove") }
                }
            },
        )
    }
}
