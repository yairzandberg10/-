package app.dot

import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsFocusedAsState
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

/* ---------------------------------------------------------------- tokens: ink & paper, one vermilion dot */

object C {
    val bg = Color(0xFF11100E)
    val rail = Color(0xFF161512)
    val surface = Color(0xFF1D1B18)
    val surface2 = Color(0xFF26231F)
    val line = Color(0xFF2B2824)
    val line2 = Color(0xFF3A3631)
    val ink = Color(0xFFECE5D8)
    val muted = Color(0xFF8F877B)
    val faint = Color(0xFF5C564E)
    val dot = Color(0xFFFF5A36)
    val dotSoft = Color(0x24FF5A36)
    val warn = Color(0xFFE8B860)
}

object F {
    val serif = FontFamily(Font(R.font.frank_regular, FontWeight.Normal), Font(R.font.frank_medium, FontWeight.Medium))
    val sans = FontFamily(Font(R.font.assistant_regular, FontWeight.Normal), Font(R.font.assistant_semibold, FontWeight.SemiBold))
    val mono = FontFamily(Font(R.font.plex_mono, FontWeight.Normal))
}

object T {
    val display = TextStyle(fontFamily = F.serif, fontSize = 30.sp, lineHeight = 34.sp, color = C.ink)
    val title = TextStyle(fontFamily = F.serif, fontSize = 21.sp, lineHeight = 27.sp, color = C.ink)
    val read = TextStyle(fontFamily = F.serif, fontSize = 17.sp, lineHeight = 26.sp, color = C.ink)
    val body = TextStyle(fontFamily = F.sans, fontSize = 15.sp, lineHeight = 21.sp, color = C.ink)
    val small = TextStyle(fontFamily = F.sans, fontSize = 13.sp, lineHeight = 18.sp, color = C.muted)
    val label = TextStyle(fontFamily = F.sans, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, color = C.muted)
    val mono = TextStyle(fontFamily = F.mono, fontSize = 12.sp, lineHeight = 17.sp, color = C.faint)
}

val moodWord = mapOf(
    "idle" to "פנוי.", "thinking" to "חושב…", "waiting" to "מחכה לך.",
    "resting" to "נח.", "offline" to "לא מחובר."
)
val statusWord = mapOf(
    "pending" to "בתור", "running" to "בעבודה", "waiting_approval" to "מחכה לך",
    "done" to "הושלם", "failed" to "נכשל", "paused" to "מושהה"
)

fun hhmm(ts: Double): String = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date((ts * 1000).toLong()))

/* ---------------------------------------------------------------- the dot */

@Composable
fun Orb(mood: String, size: Dp = 22.dp) {
    val inf = rememberInfiniteTransition(label = "orb")
    val breathe by inf.animateFloat(
        0.72f, 1f, infiniteRepeatable(tween(2100), RepeatMode.Reverse), label = "breathe"
    )
    val spin by inf.animateFloat(
        0f, 360f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "spin"
    )
    Canvas(Modifier.size(size)) {
        val c = center
        val r = this.size.minDimension / 2
        when (mood) {
            "thinking" -> {
                drawCircle(C.dot.copy(alpha = 0.25f), r * 0.95f, c, style = Stroke(1.dp.toPx()))
                val a = Math.toRadians(spin.toDouble())
                val p = Offset(c.x + (r * 0.62f * cos(a)).toFloat(), c.y + (r * 0.62f * sin(a)).toFloat())
                drawCircle(C.dot, r * 0.26f, p)
            }
            "waiting" -> drawCircle(C.dot, r * 0.5f * (0.9f + 0.1f * breathe), c, style = Stroke(2.dp.toPx()))
            "resting" -> drawCircle(C.faint, r * 0.32f, c)
            "offline" -> drawCircle(C.faint, r * 0.4f, c, style = Stroke(1.5.dp.toPx()))
            else -> drawCircle(C.dot.copy(alpha = 0.75f + 0.25f * breathe), r * 0.42f * breathe, c)
        }
    }
}

/** Quota as a line with the dot riding along it. The tick at 60% marks where background work stops. */
@Composable
fun QuotaLine(pressure: Double, modifier: Modifier = Modifier) {
    val p by animateFloatAsState(pressure.coerceIn(0.0, 1.0).toFloat(), tween(800), label = "q")
    Canvas(modifier.fillMaxWidth().height(9.dp)) {
        val y = size.height / 2
        val rtl = layoutDirection == androidx.compose.ui.unit.LayoutDirection.Rtl
        fun x(f: Float) = if (rtl) size.width * (1 - f) else size.width * f
        drawLine(C.line2, Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
        drawLine(if (p > 0.6f) C.warn else C.ink, Offset(x(0f), y), Offset(x(p), y), 1.dp.toPx())
        drawLine(C.faint, Offset(x(0.6f), y - 3.dp.toPx()), Offset(x(0.6f), y + 3.dp.toPx()), 1.dp.toPx())
        drawCircle(C.dot, 3.5.dp.toPx(), Offset(x(p), y))
    }
}

/* ---------------------------------------------------------------- focus: every touch target is also reachable by D-pad */

@Composable
fun Modifier.dotClick(
    shape: Shape = RoundedCornerShape(10.dp),
    enabled: Boolean = true,
    onClick: () -> Unit,
): Modifier {
    val src = remember { MutableInteractionSource() }
    val focused by src.collectIsFocusedAsState()
    val pressed by src.collectIsPressedAsState()
    val bgc = when {
        pressed -> C.surface2
        focused -> C.surface
        else -> Color.Transparent
    }
    return this
        .clip(shape)
        .background(bgc, shape)
        .then(if (focused) Modifier.border(1.5.dp, C.dot, shape) else Modifier)
        .clickable(interactionSource = src, indication = null, enabled = enabled, onClick = onClick)
}

/** A tile that mirrors a physical key on the phone: a large digit and a word. */
@Composable
fun KeyTile(
    key: String, label: String, modifier: Modifier = Modifier, badge: Int = 0, hot: Boolean = false,
    onClick: () -> Unit,
) {
    Box(
        modifier
            .height(54.dp)
            .dotClick(RoundedCornerShape(12.dp), onClick = onClick)
            .border(1.dp, if (hot) C.dot else C.line, RoundedCornerShape(12.dp))
            .padding(horizontal = 10.dp, vertical = 6.dp)
    ) {
        BasicText(key, Modifier.align(Alignment.TopStart), style = T.mono.copy(fontSize = 15.sp, color = if (hot) C.dot else C.muted))
        BasicText(label, Modifier.align(Alignment.BottomStart), style = T.body.copy(fontSize = 14.sp), maxLines = 1,
            overflow = TextOverflow.Ellipsis)
        if (badge > 0) {
            Box(
                Modifier.align(Alignment.TopEnd).size(18.dp).clip(CircleShape).background(C.dot),
                contentAlignment = Alignment.Center
            ) { BasicText("$badge", style = T.mono.copy(color = Color.White, fontSize = 10.sp)) }
        }
    }
}

@Composable
fun Header(state: DotState, where: String) {
    Column(Modifier.fillMaxWidth().background(C.rail).padding(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Orb(state.mood, 20.dp)
            Spacer(Modifier.width(8.dp))
            BasicText("דוט", style = T.title.copy(fontSize = 18.sp, fontWeight = FontWeight.Medium))
            Spacer(Modifier.width(8.dp))
            BasicText(moodWord[state.mood] ?: "", style = T.small.copy(fontSize = 12.sp))
            Spacer(Modifier.weight(1f))
            BasicText(where, style = T.label)
        }
        Spacer(Modifier.height(6.dp))
        QuotaLine(state.pressure)
    }
}

@Composable
fun Rule() = Box(Modifier.fillMaxWidth().height(1.dp).background(C.line))

/** Light markdown: **bold** gets a soft highlight, `code` is monospaced. Enough for a small screen. */
fun mdLite(src: String): AnnotatedString = buildAnnotatedString {
    val re = Regex("\\*\\*(.+?)\\*\\*|`([^`]+)`")
    var i = 0
    val clean = src.replace(Regex("^#{1,4}\\s+", RegexOption.MULTILINE), "")
        .replace(Regex("^\\s*[-*]\\s+", RegexOption.MULTILINE), "•  ")
        .replace("```", "")
    for (m in re.findAll(clean)) {
        append(clean.substring(i, m.range.first))
        if (m.groups[1] != null) {
            pushStyle(SpanStyle(fontWeight = FontWeight.Medium, background = C.dotSoft))
            append(m.groupValues[1]); pop()
        } else {
            pushStyle(SpanStyle(fontFamily = F.mono, fontSize = 13.sp, background = C.surface))
            append(m.groupValues[2]); pop()
        }
        i = m.range.last + 1
    }
    append(clean.substring(i))
}
