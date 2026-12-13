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
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.background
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
/** The one accent for "someone is online", used by the server list, the header and the player cards. */
internal val OnlineGreen = Color(0xFF3DDC84)

private val BwScheme = darkColorScheme(
    primary = White, onPrimary = Black,
    secondary = White, onSecondary = Black,
    background = Black, onBackground = White,
    surface = Black, onSurface = White,
    surfaceVariant = Color(0xFF2A2A2A), onSurfaceVariant = Dim,
    outline = Color(0xFF5A5A5A), outlineVariant = LineColor,
)

private val inForeground = mutableStateOf(false)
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
        if (savedInstanceState == null) handleIntent(intent)
        setContent {
            MaterialTheme(colorScheme = BwScheme) {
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
    ) { Column(Modifier.padding(16.dp), content = content) }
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
        while (true) {
            refreshing = true
            coroutineScope {
                servers.map { sv ->
                    async(Dispatchers.IO) {
                        val (h, p) = parseAddress(sv.address)
                        val r = runCatching { McPing.fetch(h, p, sv.id == selectedId) }
                        if (sv.record) Sessions.pingResult(ctx, sv.id, r.isSuccess)
                        r.getOrNull()?.let { res ->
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

    Column(Modifier.fillMaxSize().statusBarsPadding().padding(16.dp)) {
        if (showSettings) {
            SettingsScreen { showSettings = false }
        } else if (showChat) {
            ChatScreen { showChat = false }
        } else if (sel == null) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("SERVERS", style = MaterialTheme.typography.titleMedium, letterSpacing = 3.sp)
                Spacer(Modifier.weight(1f))
                OutlinedButton(
                    onClick = { dialogServer = null; dialogOpen = true },
                    border = BorderStroke(1.dp, White),
                ) { Text("+ Add") }
            }
            Row(Modifier.fillMaxWidth().padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { refreshTick++ }, enabled = !refreshing) {
                    Text(if (refreshing) "Refreshing…" else "↻ Refresh")
                }
                TextButton(onClick = { showSettings = true }) { Text("Settings") }
                TextButton(onClick = { showChat = true }) { Text("Chat") }
            }
            if (servers.isEmpty()) Text("No servers yet. Tap + Add to add one.", color = Dim)
            LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp)) {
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
            Spacer(Modifier.height(16.dp))
            val scope = rememberCoroutineScope()
            val hist by produceState<History?>(null, sel.id, st, histTick) {
                value = withContext(Dispatchers.IO) { Sessions.history(ctx, sel.id) }
            }
            var confirmClear by remember { mutableStateOf(false) }
            var mergeBase by remember(sel.id) { mutableStateOf<MemberStats?>(null) }
            var mergeError by remember(sel.id) { mutableStateOf<String?>(null) }
            var splitTarget by remember(sel.id) { mutableStateOf<MemberStats?>(null) }
            val historyBlock: LazyListScope.() -> Unit = {
                historyItems(
                    hist, sel.record, st, { on -> setRecord(sel.id, on) }, { confirmClear = true },
                    onMerge = { mergeError = null; mergeBase = it },
                    onSplit = { splitTarget = it },
                )
            }
            when (st) {
                is UiState.Ok -> Result(st.s, hist, historyBlock)
                is UiState.Err -> LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
            splitTarget?.let { m ->
                AlertDialog(
                    onDismissRequest = { splitTarget = null },
                    containerColor = PanelColor, titleContentColor = White, textContentColor = White,
                    title = { Text("Split ${m.name}?") },
                    text = { Text("Shows ${m.usernames.joinToString(", ")} as separate members again. No sessions are deleted.") },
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
            if (confirmClear) AlertDialog(
                onDismissRequest = { confirmClear = false },
                containerColor = PanelColor, titleContentColor = White, textContentColor = White,
                title = { Text("Clear history?") },
                text = { Text("Deletes every recorded session for ${sel.name}. Merged members are kept. This can't be undone.") },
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
                Spacer(Modifier.height(6.dp))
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
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(addr, { addr = it }, label = { Text("Address (host or host:port)") }, singleLine = true)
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
fun InfoRow(k: String, v: androidx.compose.ui.text.AnnotatedString, vertical: androidx.compose.ui.unit.Dp = 2.dp) =
    BoxWithConstraints(Modifier.fillMaxWidth().padding(vertical = vertical)) {
        val maxValue = maxWidth * 0.6f
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
            Text(k, Modifier.weight(1f).padding(end = 12.dp), color = Dim)
            Text(v, Modifier.widthIn(max = maxValue), textAlign = androidx.compose.ui.text.style.TextAlign.End)
        }
    }

@Composable
fun Result(s: ServerStatus, hist: History? = null, history: LazyListScope.() -> Unit = {}) {
    LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp)) {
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
                    Text(s.motd.ifEmpty { "(no MOTD)" })
                }
            }
        }
        item {
            Panel {
                Text("Stats", style = MaterialTheme.typography.titleMedium)
                Spacer(Modifier.height(8.dp))
                Stat("Players", "${s.online} / ${s.max}")
                LinearProgressIndicator(
                    progress = { if (s.max > 0) (s.online.toFloat() / s.max).coerceIn(0f, 1f) else 0f },
                    modifier = Modifier.fillMaxWidth().padding(vertical = 6.dp),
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
                Spacer(Modifier.height(8.dp))
                if (s.players.isEmpty()) Text(
                    if (s.online > 0) "${s.online} online, but the server doesn't share names."
                    else "Nobody online right now.",
                    color = Dim,
                )
                // Show the merged member name next to a username, the same name the player cards use.
                val memberOf = remember(hist) {
                    hist?.members.orEmpty().flatMap { m -> m.usernames.map { it.lowercase() to m.name } }.toMap()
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
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Only a sample is shown. Set enable-query=true in server.properties for the full list.",
                        style = MaterialTheme.typography.bodySmall, color = Dim,
                    )
                }
            }
        }
        history()
    }
}


@Composable
fun ToggleRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title)
            Text(sub, style = MaterialTheme.typography.bodySmall, color = Dim)
        }
        Spacer(Modifier.width(12.dp))
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
fun HourStepper(label: String, hour: Int, onChange: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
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
    val exportLauncher = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        busy = true
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val text = Backup.export(ctx)
                    ctx.contentResolver.openOutputStream(uri, "wt")!!.use { it.write(text.toByteArray()) }
                }
            }
            busy = false
            toast(r.fold({ "Backup saved" }, { "Backup failed: ${it.message}" }))
        }
    }
    var pendingImport by remember { mutableStateOf<Uri?>(null) }
    val importLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) pendingImport = uri
    }
    pendingImport?.let { uri ->
        AlertDialog(
            onDismissRequest = { pendingImport = null },
            containerColor = PanelColor, titleContentColor = White, textContentColor = White,
            title = { Text("Restore backup?") },
            text = { Text("This replaces your current servers, settings and player history with the backup.") },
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

    Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = onBack) { Text("‹ Back") }
        }
        Text("SETTINGS", style = MaterialTheme.typography.titleMedium, letterSpacing = 3.sp)

        Panel {
            Text("Notifications", style = MaterialTheme.typography.titleMedium)
            Text(
                "Choose which alerts the app sends for servers with Alerts on.",
                style = MaterialTheme.typography.bodySmall, color = Dim,
            )
            Spacer(Modifier.height(8.dp))
            ToggleRow("Player joined", "When someone joins a server", cfg.notifyJoin) {
                set(cfg.copy(notifyJoin = it))
            }
            ToggleRow("Player left", "When someone leaves a server", cfg.notifyLeave) {
                set(cfg.copy(notifyLeave = it))
            }
            ToggleRow(
                "Player count changed",
                "For servers that hide player names, alert when the number online changes",
                cfg.notifyCount,
            ) { set(cfg.copy(notifyCount = it)) }
            ToggleRow(
                "Server offline / back online",
                "When a server stops answering twice in a row (shut down or restarting), and when it answers again",
                cfg.notifyServer,
            ) { set(cfg.copy(notifyServer = it)) }
            ToggleRow(
                "Quiet hours",
                "Silence alerts during these hours. The app keeps checking servers and recording player history.",
                cfg.quietOn,
            ) { set(cfg.copy(quietOn = it)) }
            if (cfg.quietOn) {
                HourStepper("From", cfg.quietStart) { set(cfg.copy(quietStart = it)) }
                HourStepper("To", cfg.quietEnd) { set(cfg.copy(quietEnd = it)) }
            }
            if (!cfg.notifyJoin && !cfg.notifyLeave && !cfg.notifyCount && !cfg.notifyServer) {
                Spacer(Modifier.height(4.dp))
                Text(
                    "All alert types are off, so no alerts will be sent. Player history still records.",
                    style = MaterialTheme.typography.bodySmall, color = Dim,
                )
            }
            Spacer(Modifier.height(12.dp))
            Text("Persistent notification")
            Text(
                "Android requires a small notification while the app watches in the background. It is silent, minimized and shows no server count. You can hide it completely below; the watcher keeps running.",
                style = MaterialTheme.typography.bodySmall, color = Dim,
            )
            Spacer(Modifier.height(8.dp))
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
            Text("UI", style = MaterialTheme.typography.titleMedium)
            Text(
                "Units used across the app.",
                style = MaterialTheme.typography.bodySmall, color = Dim,
            )
            Spacer(Modifier.height(12.dp))
            Text("Time format")
            Spacer(Modifier.height(6.dp))
            ChoiceRow(listOf(1 to "24-hour (14:00)", 0 to "12-hour (2 PM)"), if (cfg.use24h) 1 else 0) {
                set(cfg.copy(use24h = it == 1))
            }
        }

        Panel {
            Text("App refresh", style = MaterialTheme.typography.titleMedium)
            Text(
                "How often the server list and details update while the app is open.",
                style = MaterialTheme.typography.bodySmall, color = Dim,
            )
            Spacer(Modifier.height(12.dp))
            ChoiceRow(listOf(5 to "5s", 10 to "10s", 30 to "30s", 60 to "1m"), cfg.uiRefreshSec) {
                set(cfg.copy(uiRefreshSec = it))
            }
        }

        Panel {
            Text("Background check interval", style = MaterialTheme.typography.titleMedium)
            Text(
                "How often the background watcher checks your servers. Longer means less battery use.",
                style = MaterialTheme.typography.bodySmall, color = Dim,
            )
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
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
            Spacer(Modifier.height(8.dp))
            ToggleRow("Unmetered networks only", "Skip checks on mobile data", cfg.wifiOnly) {
                set(cfg.copy(wifiOnly = it))
            }
            ToggleRow(
                "Cloud only in Battery Saver",
                if (Cloud.enabled(ctx))
                    "While Battery Saver is on, the phone stops checking in the background and the Cloudflare tracker " +
                        "records playtime instead. Join and leave alerts are paused until Battery Saver turns off. " +
                        "Servers the tracker can't see (hidden names, more than ${Cloud.MAX_SERVERS}) aren't recorded meanwhile."
                else
                    "Set up the Playtime tracker below to use this. Until then, Battery Saver makes background checks 4× less often.",
                cfg.slowOnSaver,
            ) { set(cfg.copy(slowOnSaver = it)) }
        }

        Panel {
            Text("Playtime tracker (Cloudflare)", style = MaterialTheme.typography.titleMedium)
            Text(
                "Optional. A free Cloudflare Worker checks your servers every minute, even when this phone is off " +
                    "or the app was closed, so playtime stays complete. Set it up with the steps in the README, " +
                    "then paste its address and token here. It watches servers that have history turned on (up to ${Cloud.MAX_SERVERS}).",
                style = MaterialTheme.typography.bodySmall, color = Dim,
            )
            Spacer(Modifier.height(12.dp))
            var cUrl by remember { mutableStateOf(Cloud.url(ctx)) }
            var cToken by remember { mutableStateOf(Cloud.token(ctx)) }
            var cStatus by remember { mutableStateOf(Cloud.status(ctx)) }
            var cBusy by remember { mutableStateOf(false) }
            OutlinedTextField(
                cUrl, { cUrl = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("Tracker address") },
                placeholder = { Text("mc-status-tracker.NAME.workers.dev") },
            )
            Spacer(Modifier.height(8.dp))
            OutlinedTextField(
                cToken, { cToken = it }, Modifier.fillMaxWidth(), singleLine = true,
                label = { Text("Token") },
                visualTransformation = androidx.compose.ui.text.input.PasswordVisualTransformation(),
            )
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        Cloud.save(ctx, cUrl, cToken)
                        cUrl = Cloud.url(ctx)
                        cBusy = true
                        scope.launch {
                            withContext(Dispatchers.IO) { runCatching { Cloud.sync(ctx) } }
                            cStatus = Cloud.status(ctx)
                            cBusy = false
                        }
                    },
                    enabled = !cBusy && cUrl.isNotBlank() && cToken.isNotBlank(), modifier = Modifier.weight(1f),
                ) { Text(if (cBusy) "Syncing…" else "Save & sync") }
                if (Cloud.enabled(ctx)) OutlinedButton(
                    onClick = { Cloud.save(ctx, "", ""); cUrl = ""; cToken = ""; cStatus = "Tracker off." },
                    enabled = !cBusy, modifier = Modifier.weight(1f), border = BorderStroke(1.dp, LineColor),
                ) { Text("Turn off") }
            }
            if (cStatus.isNotBlank()) {
                Spacer(Modifier.height(8.dp))
                Text(cStatus, style = MaterialTheme.typography.bodySmall, color = Dim)
            }
        }

        Panel {
            Text("Backup", style = MaterialTheme.typography.titleMedium)
            Text(
                "Save your servers, settings and player history to a file, or restore them. " +
                    "Updates keep your data on their own; this is a safety net in case you ever need to reinstall.",
                style = MaterialTheme.typography.bodySmall, color = Dim,
            )
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        val day = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US).format(java.util.Date())
                        exportLauncher.launch("mc-status-backup-$day.json")
                    },
                    enabled = !busy, modifier = Modifier.weight(1f),
                ) { Text("Save backup") }
                OutlinedButton(
                    onClick = { importLauncher.launch(arrayOf("application/json", "application/octet-stream", "text/plain")) },
                    enabled = !busy, modifier = Modifier.weight(1f), border = BorderStroke(1.dp, LineColor),
                ) { Text("Restore") }
            }
        }

        Panel {
            Text("Background restrictions", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(4.dp))
            Text(
                if (unrestricted) "Unrestricted: Android won't pause the watcher to save battery."
                else "Android may pause the watcher to save battery, which can delay or stop alerts while the phone sleeps.",
                style = MaterialTheme.typography.bodySmall, color = Dim,
            )
            Spacer(Modifier.height(12.dp))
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
                Spacer(Modifier.height(8.dp))
            }
            if (Build.VERSION.SDK_INT >= 31) {
                Spacer(Modifier.height(4.dp))
                Text(
                    if (exact) "On-time checks: allowed. The phone wakes for each check during deep sleep."
                    else "On-time checks: off. During deep sleep, checks may be spaced 10 to 15 minutes apart.",
                    style = MaterialTheme.typography.bodySmall, color = Dim,
                )
                if (!exact) {
                    Spacer(Modifier.height(8.dp))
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
                Spacer(Modifier.height(8.dp))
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
            Spacer(Modifier.height(8.dp))
            Text(
                oemBatteryTip()
                    ?: "On Samsung, Xiaomi, OnePlus and similar phones, also set this app's battery option to Unrestricted in app settings.",
                style = MaterialTheme.typography.bodySmall, color = Dim,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "Don't swipe MC Status away in Recents. More phone-specific steps: dontkillmyapp.com",
                style = MaterialTheme.typography.bodySmall, color = Dim,
            )
        }
    }
}


@Composable
fun ChoiceRow(options: List<Pair<Int, String>>, selected: Int, onPick: (Int) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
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
