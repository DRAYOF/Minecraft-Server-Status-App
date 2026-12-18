package com.example.mcstatus

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch

/**
 * A short, skippable tour shown once, the first time the app opens (pref "tutorial_done").
 * People updating from an older version already have servers, so they never see it unless they ask
 * for it again in Settings.
 */
object Tutorial {
    private const val KEY = "tutorial_done"
    val showing = mutableStateOf(false)

    fun init(ctx: Context) {
        val p = ctx.getSharedPreferences("mc", 0)
        if (p.getBoolean(KEY, false)) return
        if (ServerStore.load(ctx).isNotEmpty()) { p.edit().putBoolean(KEY, true).apply(); return }
        showing.value = true
    }

    fun replay() { showing.value = true }

    fun done(ctx: Context) {
        showing.value = false
        ctx.getSharedPreferences("mc", 0).edit().putBoolean(KEY, true).apply()
    }
}

private class Step(val title: String, val body: String, val art: @Composable () -> Unit)

private val Dim = Color(0xFF9A9A9A)

@Composable
fun TutorialOverlay() {
    if (!Tutorial.showing.value) return
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val steps = remember {
        listOf(
            Step("Welcome", "See who's on your Minecraft servers, at a glance.") { ArtWelcome() },
            Step("Add a server", "Tap + and type the address. Players show up right away.") { ArtServer() },
            Step("Get alerts", "Switch on Alerts to hear when friends join or leave.") { ArtAlerts() },
            Step("Track playtime", "Open a server and turn on Player history to see who plays and for how long.") { ArtHistory() },
        )
    }
    val pager = rememberPagerState { steps.size }
    val scope = rememberCoroutineScope()
    val last = pager.currentPage == steps.lastIndex
    BackHandler { Tutorial.done(ctx) }

    Surface(Modifier.fillMaxSize(), color = Color.Black) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().padding(Gap.Card)) {
            Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
                Spacer(Modifier.weight(1f))
                if (!last) TextButton(onClick = { Tutorial.done(ctx) }) { Text("Skip", color = Dim) }
            }
            HorizontalPager(pager, Modifier.weight(1f).fillMaxWidth()) { i ->
                val s = steps[i]
                Column(
                    Modifier.fillMaxSize().padding(horizontal = Gap.Block),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Box(Modifier.height(200.dp).fillMaxWidth(), contentAlignment = Alignment.Center) { s.art() }
                    Spacer(Modifier.height(Gap.Card * 2))
                    Text(s.title, fontSize = 26.sp, fontWeight = FontWeight.SemiBold, color = HeadingColor, textAlign = TextAlign.Center)
                    Spacer(Modifier.height(Gap.Block))
                    Text(s.body, color = Dim, fontSize = 16.sp, textAlign = TextAlign.Center, lineHeight = 22.sp)
                }
            }
            Row(Modifier.fillMaxWidth().padding(vertical = Gap.Card), horizontalArrangement = Arrangement.Center) {
                repeat(steps.size) { i ->
                    val on = i == pager.currentPage
                    val w by animateDpAsState(if (on) 22.dp else 8.dp, label = "dot")
                    val c by animateColorAsState(if (on) Accent.color else Color(0xFF3A3A3A), label = "dotc")
                    Box(Modifier.padding(horizontal = 4.dp).size(width = w, height = 8.dp).background(c, RoundedCornerShape(4.dp)))
                }
            }
            Button(
                onClick = { if (last) Tutorial.done(ctx) else scope.launch { pager.animateScrollToPage(pager.currentPage + 1) } },
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) { Text(if (last) "Get started" else "Next", fontSize = 16.sp) }
        }
    }
}

// Small drawings of the real app parts, so the tour shows what to look for.

@Composable
private fun MiniCard(content: @Composable ColumnScope.() -> Unit) {
    Column(
        Modifier.widthIn(max = 280.dp).fillMaxWidth()
            .background(PanelColor, RoundedCornerShape(12.dp))
            .border(1.dp, Color(0xFF2E2E2E), RoundedCornerShape(12.dp))
            .padding(Gap.Card),
        content = content,
    )
}

@Composable
private fun ArtWelcome() {
    Box(Modifier.size(150.dp).border(2.dp, Accent.color, RoundedCornerShape(75.dp)), contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("3", fontSize = 54.sp, fontWeight = FontWeight.Bold, color = Accent.color)
            Text("online", color = Dim)
        }
    }
}

@Composable
private fun ArtServer() {
    MiniCard {
        Text("My server", fontWeight = FontWeight.SemiBold)
        Text("play.example.net", fontSize = 12.sp, color = Dim)
        Spacer(Modifier.height(Gap.Line))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(8.dp).background(Accent.color, RoundedCornerShape(4.dp)))
            Spacer(Modifier.width(6.dp))
            Text("3/20 online", fontSize = 14.sp)
            Text("  ·  42 ms", fontSize = 14.sp, color = Dim)
        }
    }
}

@Composable
private fun ArtAlerts() {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(Gap.Block)) {
        MiniCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Alerts", Modifier.weight(1f))
                Switch(checked = true, onCheckedChange = null)
            }
        }
        Surface(
            Modifier.widthIn(max = 280.dp).fillMaxWidth(), shape = RoundedCornerShape(12.dp),
            color = Color(0xFF1C1C1C), border = BorderStroke(1.dp, Color(0xFF2E2E2E)),
        ) {
            Column(Modifier.padding(horizontal = Gap.Card, vertical = Gap.Block)) {
                Text("BlockPulse", fontSize = 11.sp, color = Dim)
                Text("Alex joined My server", fontSize = 14.sp)
            }
        }
    }
}

@Composable
private fun ArtHistory() {
    MiniCard {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("Alex", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
            Text("12h 30m", fontSize = 12.sp, color = Dim)
        }
        Spacer(Modifier.height(Gap.Block))
        Row(Modifier.fillMaxWidth().height(70.dp), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.Bottom) {
            listOf(0.3f, 0.6f, 0.2f, 0.8f, 0.5f, 1f, 0.7f).forEachIndexed { i, h ->
                Box(Modifier.weight(1f).fillMaxHeight(h).background(if (i == 5) Accent.color else Color.White, RoundedCornerShape(3.dp)))
            }
        }
        Spacer(Modifier.height(Gap.Line))
        Row(Modifier.fillMaxWidth()) {
            listOf("M", "T", "W", "T", "F", "S", "S").forEach {
                Text(it, Modifier.weight(1f), fontSize = 10.sp, color = Dim, textAlign = TextAlign.Center)
            }
        }
    }
}
