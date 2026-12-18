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
import androidx.activity.SystemBarStyle
import androidx.activity.enableEdgeToEdge
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.*
import java.util.UUID

private val Black = Color(0xFF000000)
private val White = Color(0xFFFFFFFF)
/** Panels and lines pick up a faint tint of the colour when a credits-page colour is in use. */
internal val PanelColor: Color get() = if (Accent.tribute) lerp(Color(0xFF111111), Accent.color, 0.07f) else Color(0xFF111111)
private val LineColor: Color get() = if (Accent.tribute) lerp(Color(0xFF2E2E2E), Accent.color, 0.4f) else Color(0xFF2E2E2E)
/** Screen headings: the colour when a credits-page colour is in use, else plain white. */
internal val HeadingColor: Color get() = if (Accent.tribute) Accent.color else White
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

/**
 * Black and white with one accent. With a credits-page colour, the "white" controls (filled buttons, picked
 * choices, switches, text buttons, sliders, text cursor) take that colour too.
 */
private fun bwScheme(warning: Color) = darkColorScheme(
    primary = if (Accent.tribute) Accent.color else White, onPrimary = if (Accent.tribute) Accent.ink else Black,
    secondary = if (Accent.tribute) Accent.color else White, onSecondary = if (Accent.tribute) Accent.ink else Black,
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
        // Android 15+ always draws apps under the status and navigation bars. Keep the bars see-through with
        // light icons (the app is black), and pad the app below so nothing sits under a bar or the keyboard.
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
        )
        TimeFmt.init(this)
        Billing.start(applicationContext)
        Accent.init(this)
        Cloud.scrubOld(this)
        Tutorial.init(this)
        AccessRequest.init(this)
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
                Surface(Modifier.fillMaxSize(), color = Black) {
                    Box(Modifier.fillMaxSize()) {
                        Box(Modifier.fillMaxSize().safeDrawingPadding()) { App() }
                        TutorialOverlay() // first-run tour, shown once
                        CreditReveal() // the credits animation, drawn over everything (whole screen, bars too)
                    }
                }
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
                    "Android pauses apps to save battery when the screen is off. On the next screen, set BlockPulse to " +
                        "not optimised (unrestricted) so alerts and player history keep working. You can change this later in Settings."
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    askBattery = false
                    runCatching { ctx.startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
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
                        val r = runCatching { McPing.fetchServer(sv, sv.id == selectedId) }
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

    // No access yet: ask the owner once by itself, then check for the answer every minute while the app is open.
    val reqState by AccessRequest.state
    LaunchedEffect(fg, reqState) {
        if (!fg) return@LaunchedEffect
        withContext(Dispatchers.IO) { AccessRequest.askOnce(ctx) }
        while (AccessRequest.state.value == AccessRequest.PENDING) {
            if (withContext(Dispatchers.IO) { runCatching { AccessRequest.check(ctx) }.getOrDefault(false) }) histTick++
            delay(60_000L)
        }
    }

    // First-run notice: says exactly what the access request sends, before anything is sent. It stays until the
    // user picks (tapping outside doesn't count as a yes). Shown after the tutorial.
    if (AccessRequest.askConsent.value && !Tutorial.showing.value) {
        AlertDialog(
            onDismissRequest = {},
            properties = androidx.compose.ui.window.DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
            containerColor = PanelColor, titleContentColor = White, textContentColor = White,
            title = { Text("Ask for cloud access?") },
            text = {
                Text(
                    "BlockPulse will send the developer this phone's App ID (${AppId.get(ctx)}), its maker and model, " +
                        "and the app version. It is used only to show your request in the developer's dashboard, so they " +
                        "can give you free access. Nothing else leaves the phone. You can delete it any time in " +
                        "Settings > Playtime tracker. Subscribing doesn't need this."
                )
            },
            confirmButton = { TextButton(onClick = { AccessRequest.consent(ctx, true) }) { Text("Allow") } },
            dismissButton = { TextButton(onClick = { AccessRequest.consent(ctx, false) }) { Text("Not now") } },
        )
    }

    // Download sessions from the cloud tracker (if set up) while the app is open.
    LaunchedEffect(fg, selectedId) {
        if (!fg) return@LaunchedEffect
        while (true) {
            val every = Cloud.syncEveryMs(ctx)
            if (withContext(Dispatchers.IO) { Cloud.syncIfDue(ctx, every - 5_000L) }) histTick++
            delay(every)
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
            // One clean top bar: title on the left, small icons on the right, Add as the one main button.
            TopBar(Modifier.padding(bottom = Gap.Card)) {
                Text("SERVERS", style = MaterialTheme.typography.titleMedium, letterSpacing = 3.sp, color = HeadingColor)
                Spacer(Modifier.weight(1f))
                if (Cloud.chatAllowed(ctx)) TextButton(onClick = { showChat = true }) { Text("Chat") }
                RefreshIcon(refreshing) { refreshTick++ }
                IconButton(onClick = { showSettings = true }) { Icon(Icons.Filled.Settings, "Settings") }
                if (servers.isNotEmpty()) FilledIconButton(onClick = { dialogServer = null; dialogOpen = true }) {
                    Icon(Icons.Filled.Add, "Add server")
                }
            }
            if (servers.isEmpty()) Panel {
                Text("No servers yet", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(Gap.Line))
                Text("Add one to see who's online.", color = Dim)
                Spacer(Modifier.height(Gap.Block))
                Button(onClick = { dialogServer = null; dialogOpen = true }, modifier = Modifier.fillMaxWidth()) {
                    Text("+ Add server")
                }
            }
            LazyColumn(verticalArrangement = Arrangement.spacedBy(Gap.Card)) {
                items(servers, key = { it.id }) { sv ->
                    ServerRow(sv, statuses[sv.id], { selectedId = sv.id }, { requestNotify(sv.id, it) })
                }
            }
        } else {
            val st = statuses[sel.id]
            TopBar {
                BackIcon { selectedId = null }
                Column(Modifier.weight(1f).padding(horizontal = Gap.Line)) {
                    Text(sel.name, style = MaterialTheme.typography.titleLarge, maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    Text(sel.address, style = MaterialTheme.typography.bodySmall, color = Dim, maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                }
                RefreshIcon(refreshing) { refreshTick++ }
                IconButton(onClick = { dialogServer = sel; dialogOpen = true }) { Icon(Icons.Filled.Edit, "Edit server") }
            }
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
            onSave = { n, a, ed ->
                val name = n.ifBlank { a }
                if (d == null) update(servers + Server(UUID.randomUUID().toString(), name, a, edition = ed))
                else update(servers.map { if (it.id == d.id) it.copy(name = name, address = a, edition = ed) else it })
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
                Text(sv.address + if (sv.isBedrock) "  ·  Bedrock" else "", style = MaterialTheme.typography.bodySmall, color = Dim)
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
fun ServerDialog(initial: Server?, onSave: (String, String, String) -> Unit, onDelete: (() -> Unit)?, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var addr by remember { mutableStateOf(initial?.address ?: "") }
    var edition by remember { mutableStateOf(initial?.edition ?: Edition.AUTO) }
    var checking by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    fun save() {
        if (edition != Edition.AUTO) { onSave(name.trim(), addr.trim(), edition); return }
        // Auto: find out which edition answers, so later checks go straight to it.
        checking = true
        scope.launch {
            val found = withContext(Dispatchers.IO) { McPing.detect(addr.trim()) }
            checking = false
            onSave(name.trim(), addr.trim(), found ?: Edition.AUTO) // no answer yet: keep trying both
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = PanelColor, titleContentColor = White, textContentColor = White,
        title = { Text(if (initial == null) "Add server" else "Edit server") },
        text = {
            Column {
                OutlinedTextField(name, { name = it }, label = { Text("Name") }, singleLine = true)
                Spacer(Modifier.height(Gap.Item))
                OutlinedTextField(addr, { addr = it }, label = { Text("Address") }, singleLine = true)
                Spacer(Modifier.height(Gap.Block))
                ChoiceRow(listOf(0 to "Auto", 1 to "Java", 2 to "Bedrock"),
                    when (edition) { Edition.JAVA -> 1; Edition.BEDROCK -> 2; else -> 0 }) {
                    edition = when (it) { 1 -> Edition.JAVA; 2 -> Edition.BEDROCK; else -> Edition.AUTO }
                }
                if (checking) {
                    Spacer(Modifier.height(Gap.Item))
                    Text("Checking…", style = MaterialTheme.typography.bodySmall, color = Dim)
                }
            }
        },
        confirmButton = {
            Row {
                if (onDelete != null) TextButton(onClick = onDelete) { Text("Delete") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
                TextButton(onClick = { save() }, enabled = addr.isNotBlank() && !checking) { Text("Save") }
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
                Spacer(Modifier.height(Gap.Block))
                // The numbers people look at most, big; the rest folds away under "Details".
                Row(verticalAlignment = Alignment.Bottom) {
                    Text("${s.online}", fontSize = 34.sp, color = if (s.online > 0) OnlineGreen else White)
                    Text(" / ${s.max} online", Modifier.padding(bottom = 6.dp), color = Dim)
                    Spacer(Modifier.weight(1f))
                    s.latencyMs?.let { Text("$it ms", Modifier.padding(bottom = 6.dp), color = Dim) }
                }
                LinearProgressIndicator(
                    progress = { if (s.max > 0) (s.online.toFloat() / s.max).coerceIn(0f, 1f) else 0f },
                    modifier = Modifier.fillMaxWidth().padding(vertical = Gap.Item),
                    color = OnlineGreen,
                )
                var details by rememberSaveable { mutableStateOf(false) }
                Row(
                    Modifier.fillMaxWidth().clickable { details = !details }.padding(vertical = Gap.Line),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Details", Modifier.weight(1f), color = Dim)
                    Text(if (details) "▲" else "▼", color = Dim, fontSize = 11.sp)
                }
                AnimatedVisibility(details) {
                    Column {
                        Stat("Version", s.version)
                        Stat("Protocol", s.protocol.toString())
                        Stat("Latency", s.latencyMs?.let { "$it ms" } ?: "n/a")
                        s.extras.forEach { (k, v) -> Stat(k.replaceFirstChar { it.uppercase() }, v) }
                    }
                }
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
                    if (s.online > 0 && s.bedrock) "${s.online} online. Bedrock servers don't share names."
                    else if (s.online > 0) "${s.online} online, but the server doesn't share names."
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
                if (!s.fullPlayerList && s.online > 0 && !s.bedrock) {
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
    var showCredits by remember { mutableStateOf(false) }
    var page by rememberSaveable { mutableStateOf<String?>(null) } // null = the settings menu
    if (showCredits) { CreditsScreen { showCredits = false }; return }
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

    // Settings open on a short menu; each group has its own page, so there's never a wall of options.
    BackHandler(enabled = page != null) { page = null }
    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(Gap.Card)) {
        TopBar {
            BackIcon { if (page != null) page = null else onBack() }
            Text(
                (SettingsPages.find { it.first == page }?.second ?: "Settings").uppercase(),
                style = MaterialTheme.typography.titleMedium, letterSpacing = 3.sp, color = HeadingColor,
            )
        }

        if (page == null) Panel {
            SettingsPages.forEachIndexed { i, (id, title) ->
                if (i > 0) HorizontalDivider(color = LineColor)
                MenuRow(title, null) { page = id }
            }
        }
        if (page == null) Panel {
            MenuRow("Show tutorial again", null) { Tutorial.replay() }
            HorizontalDivider(color = LineColor)
            MenuRow("Privacy policy", null) {
                runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("${Cloud.URL}/privacy"))) }
            }
        }
        if (page == null || page == "tracker") AppIdRow()

        if (page == "alerts") {
            Panel {
                ToggleRow("Player joined", null, cfg.notifyJoin) {
                    set(cfg.copy(notifyJoin = it))
                }
                ToggleRow("Player left", null, cfg.notifyLeave) {
                    set(cfg.copy(notifyLeave = it))
                }
                ToggleRow(
                    "Player count changed",
                    null,
                    cfg.notifyCount,
                ) { set(cfg.copy(notifyCount = it)) }
                ToggleRow(
                    "Server offline / back online",
                    null,
                    cfg.notifyServer,
                ) { set(cfg.copy(notifyServer = it)) }
                ToggleRow(
                    "Quiet hours",
                    null,
                    cfg.quietOn,
                ) { set(cfg.copy(quietOn = it)) }
                if (cfg.quietOn) {
                    HourStepper("From", cfg.quietStart) { set(cfg.copy(quietStart = it)) }
                    HourStepper("To", cfg.quietEnd) { set(cfg.copy(quietEnd = it)) }
                }
                Spacer(Modifier.height(Gap.Item))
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
        }

        if (page == "look") {
            Panel {
                PanelTitle("Colour")
                AccentPicker { showCredits = true }
            }

            Panel {
                PanelTitle("Time format")
                ChoiceRow(listOf(1 to "24-hour", 0 to "12-hour"), if (cfg.use24h) 1 else 0) {
                    set(cfg.copy(use24h = it == 1))
                }
            }
        }

        if (page == "tracker") {
            if (cloudOn) {
                val usage by produceState<Pair<Boolean, CloudUsage?>>(false to null, cloudOn) {
                    value = true to withContext(Dispatchers.IO) { Cloud.usage(ctx) }
                }
                UsagePanel(usage.second, loaded = usage.first)
            }

            Panel {
                var joined by remember { mutableStateOf(Cloud.enabled(ctx)) }
                var access by remember { mutableStateOf(Cloud.access(ctx)) }
                    var cStatus by remember { mutableStateOf(Cloud.status(ctx)) }
                var cError by remember { mutableStateOf<String?>(null) }
                var cBusy by remember { mutableStateOf(false) }
                fun refresh() {
                    joined = Cloud.enabled(ctx); access = Cloud.access(ctx); cStatus = Cloud.status(ctx); cloudOn = Cloud.synced(ctx)
                }
                // Two ways in: subscribe (Google Play), or the owner gives free access in the Access Dashboard.
                // Every install sends its request by itself, so it's already waiting there.
                val req by AccessRequest.state
                val bBusy by Billing.busy
                val bError by Billing.error
                val price by Billing.price
                val bJoined by Billing.joined
                val activity = ctx as? Activity
                LaunchedEffect(req, bJoined) { refresh() } // the key arrived (or the answer changed)
                val ended = joined && Cloud.subEnded(ctx)
                var confirmDelete by remember { mutableStateOf(false) }
                val open by produceState(true, joined) { value = withContext(Dispatchers.IO) { Cloud.openForSubscribers() } }
                @Composable
                fun SubscribeButton() {
                    Button(
                        onClick = { activity?.let { Billing.subscribe(it) } },
                        enabled = !bBusy && open && activity != null, modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(when {
                            bBusy -> "Connecting…"
                            !open -> "Full right now"
                            price != null -> "Subscribe · $price"
                            else -> "Subscribe"
                        })
                    }
                    if (Billing.pending.value) {
                        Spacer(Modifier.height(Gap.Line))
                        Text("Payment pending", style = MaterialTheme.typography.bodySmall, color = Dim)
                    }
                    bError?.let {
                        Spacer(Modifier.height(Gap.Line))
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
                if (!joined) {
                    SubscribeButton()
                    Spacer(Modifier.height(Gap.Block))
                    when (req) {
                        AccessRequest.PENDING -> Row(Modifier.fillMaxWidth().height(Gap.Row), verticalAlignment = Alignment.CenterVertically) {
                            Text("Free access requested", Modifier.weight(1f).padding(end = Gap.Block), color = Dim)
                            CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Accent.color)
                        }
                        else -> {
                            OutlinedButton(
                                onClick = {
                                    cBusy = true; cError = null
                                    scope.launch {
                                        val r = withContext(Dispatchers.IO) { runCatching { AccessRequest.ask(ctx) } }
                                        r.onFailure { e -> cError = if (e is Exception) Cloud.explain(e) else e.toString() }
                                        cBusy = false
                                    }
                                },
                                enabled = !cBusy, modifier = Modifier.fillMaxWidth(), border = BorderStroke(1.dp, LineColor),
                            ) { Text(if (cBusy) "Sending…" else "Request free access") }
                            cError?.let {
                                Spacer(Modifier.height(Gap.Line))
                                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }
                        }
                    }
                } else {
                    val a = access
                    Row(Modifier.fillMaxWidth().height(Gap.Row), verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            when { ended -> "Subscription ended"; a?.paused == true -> "Paused"; else -> "Connected" },
                            Modifier.weight(1f).padding(end = Gap.Block),
                        )
                        if (a != null) Text(
                            a.label, color = Accent.color, style = MaterialTheme.typography.bodySmall,
                            modifier = Modifier.border(1.dp, Accent.color, RoundedCornerShape(50)).padding(horizontal = 10.dp, vertical = 3.dp),
                        )
                    }
                    if (a != null) {
                        Row(Modifier.fillMaxWidth().height(Gap.Row), verticalAlignment = Alignment.CenterVertically) {
                            Text("Plan", Modifier.weight(1f))
                            Text(if (a.plan == "sub") "Subscription" else "Free", color = Dim)
                        }
                        val used = ServerStore.load(ctx).filter { it.record && !it.isBedrock }.map { Cloud.key(it.address) }.distinct().size
                        Row(Modifier.fillMaxWidth().height(Gap.Row), verticalAlignment = Alignment.CenterVertically) {
                            Text("Servers", Modifier.weight(1f))
                            Text("$used of ${a.maxServers}", color = Dim)
                        }
                        Cloud.forced(ctx, "sync")?.let { m ->
                            Row(Modifier.fillMaxWidth().height(Gap.Row), verticalAlignment = Alignment.CenterVertically) {
                                Text("Sync every", Modifier.weight(1f).padding(end = Gap.Block))
                                Text("$m min", color = Dim)
                            }
                        }
                    }
                    Spacer(Modifier.height(Gap.Item))
                    if (ended) { SubscribeButton(); Spacer(Modifier.height(Gap.Item)) }
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap.Item)) {
                        Button(
                            onClick = {
                                cBusy = true
                                scope.launch {
                                    withContext(Dispatchers.IO) { runCatching { Cloud.sync(ctx) } }
                                    refresh()
                                    cBusy = false
                                }
                            },
                            enabled = !cBusy, modifier = Modifier.weight(1f),
                        ) { Text(if (cBusy) "Syncing…" else "Sync now") }
                        if (a?.plan == "sub") OutlinedButton(
                            onClick = { runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(Billing.manageUrl(ctx)))) } },
                            modifier = Modifier.weight(1f), border = BorderStroke(1.dp, LineColor),
                        ) { Text("Manage plan") }
                    }
                }
                // Play requires a way to delete the data kept online. History saved on the phone stays.
                if (joined || req == AccessRequest.PENDING) {
                    Spacer(Modifier.height(Gap.Item))
                    OutlinedButton(
                        onClick = { confirmDelete = true }, enabled = !cBusy, modifier = Modifier.fillMaxWidth(),
                        border = BorderStroke(1.dp, LineColor),
                    ) { Text("Delete my cloud data") }
                    if (joined) cError?.let {
                        Spacer(Modifier.height(Gap.Line))
                        Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
                if (confirmDelete) AlertDialog(
                    onDismissRequest = { confirmDelete = false },
                    containerColor = PanelColor, titleContentColor = White, textContentColor = White,
                    title = { Text("Delete cloud data?") },
                    text = {
                        Text(
                            "Removes this phone's access and everything the tracker keeps for it. History on this phone stays." +
                                if (access?.plan == "sub") " Cancel the subscription in Google Play too." else ""
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmDelete = false; cBusy = true
                            scope.launch {
                                val r = withContext(Dispatchers.IO) { runCatching { Cloud.deleteCloudData(ctx) } }
                                cBusy = false
                                r.onSuccess { toast("Cloud data deleted") }
                                    .onFailure { e -> cError = if (e is Exception) Cloud.explain(e) else e.toString() }
                                refresh()
                            }
                        }) { Text("Delete") }
                    },
                    dismissButton = { TextButton(onClick = { confirmDelete = false }) { Text("Cancel") } },
                )
                if (cStatus.isNotBlank()) {
                    Spacer(Modifier.height(Gap.Item))
                    Text(cStatus, style = MaterialTheme.typography.bodySmall, color = Dim)
                }
            }

            if (cloudOn && Cloud.chatAllowed(ctx)) Panel {
                PanelTitle("Game chat")
                val speedSet = Cloud.forced(ctx, "chatSpeed") != null
                val idleSet = Cloud.forced(ctx, "chatIdle") != null
                OwnerLabel("Speed", speedSet)
                Spacer(Modifier.height(Gap.Item))
                ChoiceRow(listOf(1 to "1s", 2 to "2s", 3 to "3s", 5 to "5s"), cfg.chatPollSec, locked = speedSet) {
                    set(cfg.copy(chatPollSec = it))
                }
                Spacer(Modifier.height(Gap.Block))
                OwnerLabel("Slow down after", idleSet)
                Spacer(Modifier.height(Gap.Item))
                ChoiceRow(listOf(5 to "5m", 10 to "10m", 30 to "30m", 0 to "Never"), cfg.chatIdleMin, locked = idleSet) {
                    set(cfg.copy(chatIdleMin = it))
                }
                // The chat mod joins with a one-time code this phone makes (no code from the owner needed).
                var modCode by remember { mutableStateOf<String?>(null) }
                var modBusy by remember { mutableStateOf(false) }
                Spacer(Modifier.height(Gap.Block))
                OutlinedButton(
                    onClick = {
                        modBusy = true
                        scope.launch {
                            val r = withContext(Dispatchers.IO) { runCatching { Cloud.modCode(ctx) } }
                            r.onSuccess { modCode = it }.onFailure { toast(if (it is Exception) Cloud.explain(it) else it.toString()) }
                            modBusy = false
                        }
                    },
                    enabled = !modBusy, modifier = Modifier.fillMaxWidth(), border = BorderStroke(1.dp, LineColor),
                ) { Text(if (modBusy) "…" else "Link chat mod") }
                modCode?.let { c ->
                    AlertDialog(
                        onDismissRequest = { modCode = null },
                        containerColor = PanelColor, titleContentColor = White, textContentColor = White,
                        title = { Text("Link chat mod") },
                        text = {
                            Column {
                                Text("Type in game:", color = Dim)
                                Spacer(Modifier.height(Gap.Item))
                                androidx.compose.foundation.text.selection.SelectionContainer {
                                    Text("/mcserverstatus key $c", style = MaterialTheme.typography.titleMedium)
                                }
                            }
                        },
                        confirmButton = { TextButton(onClick = { modCode = null }) { Text("Done") } },
                    )
                }
            }
        }

        if (page == "battery") {
            Panel {
                PanelTitle("App refresh")
                ChoiceRow(listOf(5 to "5s", 10 to "10s", 30 to "30s", 60 to "1m"), cfg.uiRefreshSec) {
                    set(cfg.copy(uiRefreshSec = it))
                }
            }

            Panel {
                PanelTitle("Background checks")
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
                PanelTitle("Save battery")
                ToggleRow("Wi-Fi only", null, cfg.wifiOnly) {
                    set(cfg.copy(wifiOnly = it))
                }
                if (cloudOn) ToggleRow(
                    "Cloud only in Battery Saver",
                    null,
                    cfg.slowOnSaver,
                ) { set(cfg.copy(slowOnSaver = it)) }
            }

            Panel {
                PanelTitle("Background restrictions")
                StatusRow("Unrestricted use", unrestricted) {
                    // The system list of apps (Play only allows the one-tap "Allow" prompt for a few kinds of app).
                    runCatching { launcher.launch(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }.onFailure {
                        runCatching { launcher.launch(Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:${ctx.packageName}"))) }
                    }
                }
                if (Build.VERSION.SDK_INT >= 31) StatusRow("On-time checks", exact) {
                    runCatching {
                        launcher.launch(Intent(android.provider.Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, Uri.parse("package:${ctx.packageName}")))
                    }
                }
                Spacer(Modifier.height(Gap.Item))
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
            }
        }

        if (page == "backup") {
            Panel {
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
                    if (last > 0) "Last " + TimeFmt.dateTime(last) else "No backup yet",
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
        Text("Resets $reset", Modifier.padding(top = Gap.Item),
            style = MaterialTheme.typography.bodySmall, color = Dim)
    }
}

/** Five preset accent colours as round swatches; the chosen one has a white ring. */
@Composable
fun AccentPicker(onSecret: () -> Unit = {}) {
    val ctx = LocalContext.current
    val sel = if (Accent.custom.value != null) -1 else Accent.index.intValue // credits colour: no preset ringed
    // A credits-page colour in use shows as a sixth, ringed swatch with the person's name.
    val tribute = Accent.custom.value?.let { argb -> Credits.load(ctx).firstOrNull { it.argb == argb } ?: Credit(argb, "Tribute", null, null) }
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Accent.presets.forEachIndexed { i, (name, c) ->
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier.size(44.dp).clip(RoundedCornerShape(22.dp))
                        .border(2.dp, if (i == sel) White else Color.Transparent, RoundedCornerShape(22.dp))
                        .clickable { Accent.set(ctx, i); if (Credits.tap(i)) onSecret() }
                        .padding(5.dp).background(c, RoundedCornerShape(17.dp))
                )
                Text(name, Modifier.padding(top = Gap.Line), fontSize = 11.sp, color = if (i == sel) White else Dim)
            }
        }
        tribute?.let { t ->
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Box(
                    Modifier.size(44.dp).clip(RoundedCornerShape(22.dp))
                        .border(2.dp, White, RoundedCornerShape(22.dp))
                        .padding(5.dp).background(t.color, RoundedCornerShape(17.dp))
                )
                Text(t.name, Modifier.padding(top = Gap.Line).widthIn(max = 56.dp), fontSize = 11.sp, color = White,
                    maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
fun ChoiceRow(options: List<Pair<Int, String>>, selected: Int, locked: Boolean = false, onPick: (Int) -> Unit) {
    // locked: the tracker's owner set this value; the phone can't change it.
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Gap.Item)) {
        options.forEach { (value, label) ->
            val m = Modifier.weight(1f)
            if (selected == value) {
                Button(onClick = { if (!locked) onPick(value) }, modifier = m, contentPadding = PaddingValues(0.dp)) { Text(label) }
            } else {
                OutlinedButton(onClick = { onPick(value) }, modifier = m, contentPadding = PaddingValues(0.dp),
                    enabled = !locked, border = BorderStroke(1.dp, LineColor)) { Text(label) }
            }
        }
    }
}

/** A setting's label, with "Set by owner" on the right when the tracker's owner chose it for this phone. */
@Composable
fun OwnerLabel(label: String, set: Boolean) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.weight(1f).padding(end = Gap.Block))
        if (set) Text("Set by owner", style = MaterialTheme.typography.bodySmall, color = Dim)
    }
}


/** The row at the top of every screen: same height everywhere, so screens line up when switching. */
@Composable
fun TopBar(modifier: Modifier = Modifier, content: @Composable RowScope.() -> Unit) =
    Row(modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically, content = content)

@Composable
fun BackIcon(onBack: () -> Unit) = IconButton(onClick = onBack) {
    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
}

/** Refresh as an icon; a small spinner takes its place while a check is running. */
@Composable
fun RefreshIcon(busy: Boolean, onClick: () -> Unit) = IconButton(onClick = onClick, enabled = !busy) {
    if (busy) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp, color = Dim)
    else Icon(Icons.Filled.Refresh, "Refresh")
}

/** The settings groups, in menu order: id to title. */
private val SettingsPages = listOf(
    "alerts" to "Alerts",
    "look" to "Look",
    "tracker" to "Playtime tracker",
    "battery" to "Battery & background",
    "backup" to "Backup",
)

/** A menu entry: title, optional small line, and an arrow. Same height as every setting row. */
@Composable
fun MenuRow(title: String, sub: String?, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = Gap.Row).clickable(onClick = onClick),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(end = Gap.Block)) {
            Text(title)
            if (sub != null) Text(sub, style = MaterialTheme.typography.bodySmall, color = Dim)
        }
        Text("›", color = Dim, fontSize = 22.sp)
    }
}

/** This app's ID (the owner sees the same one in the dashboard). Tap to copy. */
@Composable
fun AppIdRow() {
    val ctx = LocalContext.current
    val id = remember { AppId.get(ctx) }
    Row(
        Modifier.fillMaxWidth().clickable {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as android.content.ClipboardManager
            cm.setPrimaryClip(android.content.ClipData.newPlainText("App ID", id))
            Toast.makeText(ctx, "App ID copied", Toast.LENGTH_SHORT).show()
        }.padding(horizontal = Gap.Card, vertical = Gap.Item),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text("App ID", Modifier.weight(1f), color = Dim)
        Text(id, fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace, letterSpacing = 1.sp)
    }
}

/** A panel's heading, always followed by the same gap, so every panel starts the same way. */
@Composable
fun PanelTitle(text: String) {
    Text(text, style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(Gap.Block))
}

/** A permission row: "On" when granted, otherwise an Allow button. Same height as every setting row. */
@Composable
fun StatusRow(title: String, on: Boolean, onAllow: () -> Unit) {
    Row(Modifier.fillMaxWidth().height(Gap.Row), verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f).padding(end = Gap.Block))
        if (on) Text("On", color = Dim) else TextButton(onClick = onAllow) { Text("Allow") }
    }
}
