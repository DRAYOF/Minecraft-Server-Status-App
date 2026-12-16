package com.example.mcstatus

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.core.view.WindowCompat
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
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
    /** The colour being played full screen by [CreditReveal], or null. */
    val playing = mutableStateOf<Credit?>(null)
    /** Raised once the reveal covers the screen: the credits page closes underneath. */
    val closePage = mutableIntStateOf(0)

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
    // The reveal (drawn over the whole app by CreditReveal) closes this page once the colour covers the screen,
    // so the page underneath is already in the new colour when the colour clears.
    val closes by Credits.closePage
    val opened = remember { closes }
    LaunchedEffect(closes) { if (closes != opened) onClose() }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        TextButton(onClick = onClose, contentPadding = PaddingValues(0.dp)) { Text("‹ Back") }
        Spacer(Modifier.height(Gap.Block))
        Text("THANK YOU", fontSize = 14.sp, letterSpacing = 4.sp, fontWeight = FontWeight.SemiBold)
        Spacer(Modifier.height(Gap.Card))
        credits.forEach { cr ->
            Box(
                Modifier.fillMaxWidth().padding(bottom = Gap.Block).height(84.dp)
                    .clip(RoundedCornerShape(16.dp)).background(cr.color)
                    .clickable { if (Credits.playing.value == null) Credits.playing.value = cr }
                    .padding(horizontal = 20.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(cr.name, color = cr.ink, fontSize = 22.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

/** Smooth in-out curve used by the whole reveal. */
private val Smooth = CubicBezierEasing(0.45f, 0f, 0.2f, 1f)

/**
 * The credits animation, drawn above the whole app (and colouring the status and navigation bars), so the
 * colour fills the entire screen: the colour grows out from the middle with a soft edge, the name, role and
 * note rise in, hold, and fade; the app switches to the colour; then the colour clears from the middle
 * outwards, showing the app already in its new colour.
 */
@Composable
fun CreditReveal() {
    val cr = Credits.playing.value ?: return
    val ctx = LocalContext.current
    val window = remember(ctx) { ctx.findActivity()?.window }
    val view = LocalView.current
    val grow = remember(cr) { Animatable(0f) }   // colour circle from the middle: 0 none, 1 whole screen
    val text = remember(cr) { Animatable(0f) }   // name and details
    val clear = remember(cr) { Animatable(0f) }  // clear circle from the middle: 0 none, 1 whole screen

    LaunchedEffect(cr) {
        grow.animateTo(1f, tween(750, easing = Smooth))
        text.animateTo(1f, tween(600, easing = Smooth))
        delay(if (cr.note != null) 2_600 else 1_700)
        text.animateTo(0f, tween(450, easing = Smooth))
        Accent.setCustom(ctx, cr.argb)          // the app takes this colour...
        Credits.closePage.intValue++            // ...and the credits page closes underneath
        delay(120)
        clear.animateTo(1f, tween(1_100, easing = Smooth))
        Credits.playing.value = null
    }

    // Status and navigation bars follow the colour, so there is no black band at the top or bottom.
    val bars = if (clear.value > 0f) 1f - ((clear.value - 0.5f) / 0.5f).coerceIn(0f, 1f) else grow.value
    SideEffect {
        window?.let { w ->
            val c = androidx.compose.ui.graphics.lerp(Color.Black, cr.color, bars).toArgb()
            @Suppress("DEPRECATION") run { w.statusBarColor = c; w.navigationBarColor = c }
            WindowCompat.getInsetsController(w, view).apply {
                val light = bars > 0.5f && cr.ink == Color.Black
                isAppearanceLightStatusBars = light
                isAppearanceLightNavigationBars = light
            }
        }
    }
    DisposableEffect(cr) {
        onDispose {
            window?.let { w ->
                @Suppress("DEPRECATION") run { w.statusBarColor = android.graphics.Color.BLACK; w.navigationBarColor = android.graphics.Color.BLACK }
                WindowCompat.getInsetsController(w, view).apply { isAppearanceLightStatusBars = false; isAppearanceLightNavigationBars = false }
            }
        }
    }

    Box(
        Modifier.fillMaxSize()
            .pointerInput(cr) { detectTapGestures { } } // nothing underneath can be tapped while it plays
            .drawBehind {
                val far = kotlin.math.hypot(size.width / 2f, size.height / 2f)  // middle to a corner
                val soft = far * 0.22f                                          // width of the soft edge
                val col = cr.color
                if (clear.value == 0f) {
                    // Colour grows from the middle: solid inside, fading out over the soft edge.
                    val r = ((far + soft) * grow.value).coerceAtLeast(1f)
                    val solid = ((r - soft) / r).coerceIn(0f, 0.999f)
                    drawCircle(Brush.radialGradient(0f to col, solid to col, 1f to col.copy(alpha = 0f), center = center, radius = r),
                        radius = r, center = center)
                } else {
                    // Colour clears from the middle: a growing see-through circle with a soft edge.
                    val big = far + soft * 2f
                    val r = (far + soft) * clear.value
                    val inner = ((r - soft).coerceAtLeast(0f) / big).coerceIn(0f, 0.998f)
                    val outer = (r / big).coerceIn(inner + 0.001f, 0.999f)
                    drawRect(Brush.radialGradient(0f to Color.Transparent, inner to Color.Transparent, outer to col, 1f to col,
                        center = center, radius = big))
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.alpha(text.value).graphicsLayer { translationY = (1f - text.value) * 18.dp.toPx() }.padding(Gap.Card),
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

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) { if (c is Activity) return c; c = c.baseContext }
    return null
}
