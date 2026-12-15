package com.example.mcstatus

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import androidx.compose.ui.graphics.luminance

/** A colour the owner added in the dashboard, credited to a person who helped make the app. */
data class Credit(val argb: Long, val name: String, val role: String?, val note: String?) {
    val color get() = Color(argb)
    /** Black text on light colours, white on dark ones. */
    val ink get() = if (color.luminance() > 0.4f) Color.Black else Color.White
}

/**
 * Hidden credits page. Opened by picking the accent colours Yellow, Blue, Purple, Green, Red in a row
 * (within [WINDOW_MS]). Nothing on screen hints at it. It starts empty; the owner adds colours (hex) with a
 * name, role and note in the dashboard, and they arrive with the tracker sync.
 */
object Credits {
    /** Accent preset indexes: Yellow, Blue, Purple, Green, Red. */
    private val SEQUENCE = listOf(3, 1, 4, 0, 2)
    private const val WINDOW_MS = 15_000L
    private val taps = ArrayDeque<Pair<Int, Long>>()

    /** Call on every colour tap. True when the secret order was just completed. */
    fun tap(index: Int, now: Long = System.currentTimeMillis()): Boolean {
        taps.addLast(index to now)
        while (taps.size > SEQUENCE.size) taps.removeFirst()
        val hit = taps.size == SEQUENCE.size && taps.map { it.first } == SEQUENCE && now - taps.first().second <= WINDOW_MS
        if (hit) taps.clear()
        return hit
    }

    /** The colours the owner sent, in page order. */
    fun load(ctx: Context): List<Credit> {
        val raw = ctx.getSharedPreferences("cloud", 0).getString("credits", "[]") ?: "[]"
        val a = runCatching { JSONArray(raw) }.getOrNull() ?: return emptyList()
        fun JSONObject.text(k: String) = if (isNull(k)) null else optString(k).ifBlank { null }
        return (0 until a.length()).mapNotNull { i ->
            val o = a.optJSONObject(i) ?: return@mapNotNull null
            val hex = o.optString("color").removePrefix("#")
            val rgb = hex.takeIf { it.length == 6 }?.toLongOrNull(16) ?: return@mapNotNull null
            val name = o.text("name") ?: return@mapNotNull null
            Credit(0xFF000000L or rgb, name, o.text("role"), o.text("note"))
        }
    }
}

@Composable
fun CreditsScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    BackHandler { onClose() }
    val credits = remember { Credits.load(ctx) }
    val scope = rememberCoroutineScope()
    var playing by remember { mutableStateOf<Credit?>(null) }
    val show = remember { Animatable(0f) }    // name + role: 0 hidden, 1 shown
    val fill = remember { Animatable(0f) }    // colour wash behind them

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Gap.Card)) {
            TextButton(onClick = onClose, contentPadding = PaddingValues(0.dp)) { Text("‹ Back") }
            Spacer(Modifier.height(Gap.Block))
            Text("THANK YOU", fontSize = 14.sp, letterSpacing = 4.sp, fontWeight = FontWeight.SemiBold)
            Spacer(Modifier.height(Gap.Card))
            credits.forEach { cr ->
                Box(
                    Modifier.fillMaxWidth().padding(bottom = Gap.Block).height(84.dp)
                        .background(cr.color, RoundedCornerShape(16.dp))
                        .clickable(enabled = playing == null) {
                            playing = cr
                            scope.launch {
                                fill.snapTo(0f); show.snapTo(0f)
                                fill.animateTo(1f, tween(450, easing = FastOutSlowInEasing))
                                show.animateTo(1f, tween(500, easing = FastOutSlowInEasing))
                                delay(if (cr.note != null) 2_600 else 1_600)
                                Accent.setCustom(ctx, cr.argb)   // the app takes this colour
                                show.animateTo(0f, tween(450))
                                fill.animateTo(0f, tween(550))
                                playing = null
                                onClose()
                            }
                        }
                        .padding(horizontal = 20.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    Text(cr.name, color = cr.ink, fontSize = 22.sp, fontWeight = FontWeight.Bold)
                }
            }
        }
        // The animation: the colour washes over the screen, then the name and role grow in, hold, and fade away.
        playing?.let { cr ->
            Box(Modifier.fillMaxSize().alpha(fill.value).background(cr.color), contentAlignment = Alignment.Center) {
                Column(
                    Modifier.alpha(show.value).scale(0.85f + 0.15f * show.value).padding(Gap.Card),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(cr.name, color = cr.ink, fontSize = 40.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
                    cr.role?.let {
                        Spacer(Modifier.height(Gap.Block))
                        Text(it, color = cr.ink.copy(alpha = 0.75f), fontSize = 18.sp, textAlign = TextAlign.Center)
                    }
                    cr.note?.let {
                        Spacer(Modifier.height(Gap.Card))
                        Text(it, color = cr.ink.copy(alpha = 0.65f), fontSize = 15.sp, textAlign = TextAlign.Center)
                    }
                }
            }
        }
    }
}
