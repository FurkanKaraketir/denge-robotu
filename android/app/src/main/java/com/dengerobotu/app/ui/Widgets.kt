package com.dengerobotu.app.ui

import android.os.SystemClock
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.dengerobotu.app.net.RobotLink
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.abs

fun fmt(v: Double?, digits: Int = 2): String =
    if (v == null || v.isNaN()) "—" else String.format(Locale.US, "%.${digits}f", v)

/** One set of sizes for every screen, so the menus look alike. */
object Dims {
    val screenPad = 16.dp          // page edge
    val gap = 12.dp                // between sections
    val itemGap = 8.dp             // between buttons / rows inside a section
    val sectionPad = 16.dp         // inside a section card
    val button = 48.dp             // minimum touch height
    val bigButton = 56.dp          // the main action of a screen
    val wide = 600.dp              // from this width: two columns, navigation rail
    val maxContent = 1040.dp       // pages stop growing here on tablets
}

/**
 * A scrolling page: the same padding on every menu, centred and width-capped on large screens.
 * [content] gets wide = true when there is room for two columns (see [SplitColumns]).
 */
@Composable
fun ResponsivePage(modifier: Modifier, content: @Composable ColumnScope.(wide: Boolean) -> Unit) {
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val wide = maxWidth >= Dims.wide
        Column(
            Modifier.widthIn(max = Dims.maxContent).fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Dims.screenPad, vertical = Dims.gap),
            verticalArrangement = Arrangement.spacedBy(Dims.gap),
        ) { content(wide) }
    }
}

/** Two columns side by side when [wide], otherwise one under the other. */
@Composable
fun ColumnScope.SplitColumns(
    wide: Boolean,
    start: @Composable ColumnScope.() -> Unit,
    end: @Composable ColumnScope.() -> Unit,
) {
    if (wide) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dims.gap)) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Dims.gap)) { start() }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Dims.gap)) { end() }
        }
    } else {
        start()
        end()
    }
}

@Composable
fun Section(title: String, modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Card(modifier.fillMaxWidth()) {
        Column(Modifier.padding(Dims.sectionPad), verticalArrangement = Arrangement.spacedBy(Dims.itemGap)) {
            Text(title, style = MaterialTheme.typography.titleSmall, color = MaterialTheme.colorScheme.primary)
            content()
        }
    }
}

@Composable
fun ValueRow(label: String, value: String, valueColor: Color = Color.Unspecified) {
    Row(Modifier.fillMaxWidth()) {
        Text(label, Modifier.weight(1f).padding(end = Dims.itemGap), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
        Text(value, Modifier.weight(1f, fill = false), color = valueColor, fontSize = 14.sp, fontWeight = FontWeight.Medium,
            textAlign = TextAlign.End)
    }
}

@Composable
fun Dot(color: Color, size: Int = 10) {
    Box(Modifier.size(size.dp).clip(CircleShape).background(color))
}

/** A clock that ticks every [periodMs], for "x s ago" texts. */
@Composable
fun nowMs(periodMs: Long = 250): Long {
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(Unit) { while (true) { delay(periodMs); now = SystemClock.elapsedRealtime() } }
    return now
}

@Composable
fun ConnectionLine(st: RobotLink.State) {
    val now = nowMs()
    val (color, text) = when (st.status) {
        RobotLink.Status.CONNECTED -> okColor() to "Robota bağlı"
        RobotLink.Status.LOST -> badColor() to "Bağlantı koptu"
        RobotLink.Status.WAITING -> Amber to "Wi‑Fi var, robot yanıt vermiyor"
        RobotLink.Status.NO_WIFI -> badColor() to "Wi‑Fi yok"
    }
    val age = if (st.lastTelemetryMs > 0) (now - st.lastTelemetryMs) / 1000.0 else null
    Row(verticalAlignment = Alignment.CenterVertically) {
        Dot(color, 12)
        Spacer(Modifier.width(8.dp))
        Text(text, Modifier.weight(1f).padding(end = Dims.itemGap), fontWeight = FontWeight.SemiBold)
        Text(
            if (age == null) "telemetri yok" else "${fmt(st.measuredHz.toDouble(), 1)} Hz · son ${fmt(age, 1)} s",
            color = if (age != null && age > 2.0) badColor() else MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 13.sp,
        )
    }
}

/** Robot body leaning by [tilt] degrees (+ = forward = to the right), with a scale of +-30 deg. */
@Composable
fun TiltGauge(tilt: Double?, modifier: Modifier = Modifier) {
    val ok = okColor()
    val bad = badColor()
    val line = MaterialTheme.colorScheme.outline
    val body = MaterialTheme.colorScheme.primary
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Canvas(Modifier.fillMaxWidth().height(150.dp)) {
            val cx = size.width / 2
            val base = size.height - 14f
            val r = size.height - 30f
            // scale
            for (deg in -30..30 step 10) {
                rotate(deg.toFloat(), Offset(cx, base)) {
                    drawLine(line, Offset(cx, base - r), Offset(cx, base - r + if (deg == 0) 18f else 10f), strokeWidth = 3f)
                }
            }
            drawArc(line, 240f, 60f, false, Offset(cx - r, base - r), Size(2 * r, 2 * r), style = Stroke(2f))
            val a = (tilt ?: 0.0).coerceIn(-45.0, 45.0).toFloat()
            val col = if (tilt == null || tilt.isNaN()) line else if (abs(a) > 20) bad else if (abs(a) > 8) Amber else ok
            rotate(a, Offset(cx, base)) {
                val w = r * 0.28f
                val h = r * 0.78f
                drawRoundRect(col, Offset(cx - w / 2, base - h), Size(w, h), CornerRadius(10f, 10f))
                drawRect(body, Offset(cx - w * 0.6f, base - h - 12f), Size(w * 1.2f, 12f))
            }
            drawCircle(col, 14f, Offset(cx, base))
            drawLine(line, Offset(cx - r, base + 12f), Offset(cx + r, base + 12f), strokeWidth = 3f)
        }
        Text(
            if (tilt == null || tilt.isNaN()) "—" else "${fmt(tilt, 1)}°",
            fontSize = 34.sp, fontWeight = FontWeight.Bold,
        )
        Text("eğim (+ = öne)", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
fun BatteryIndicator(pct: Int?, charging: Boolean, modifier: Modifier = Modifier) {
    val ok = okColor()
    val outline = MaterialTheme.colorScheme.onSurface
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        Canvas(Modifier.width(64.dp).height(30.dp)) {
            val w = size.width - 6f
            drawRoundRect(outline, Offset.Zero, Size(w, size.height), CornerRadius(6f, 6f), style = Stroke(3f))
            drawRect(outline, Offset(w, size.height * 0.3f), Size(6f, size.height * 0.4f))
            val p = ((pct ?: 0).coerceIn(0, 100)) / 100f
            val fill = when { charging -> ok; p < 0.2f -> Red; p < 0.4f -> Amber; else -> ok }
            if (pct != null && pct >= 0) drawRoundRect(fill, Offset(5f, 5f), Size((w - 10f) * p, size.height - 10f), CornerRadius(3f, 3f))
        }
        Spacer(Modifier.width(10.dp))
        Column {
            Text(
                if (charging) "ŞARJ OLUYOR" else "Şarj yok",
                fontWeight = FontWeight.Bold, fontSize = 18.sp,
                color = if (charging) ok else MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(if (pct == null || pct < 0) "batarya ölçülmüyor" else "batarya %$pct", fontSize = 13.sp)
        }
    }
}

@Composable
fun Pill(text: String, color: Color) {
    Box(
        Modifier.clip(RoundedCornerShape(50)).background(color.copy(alpha = 0.18f)).padding(horizontal = 10.dp, vertical = 4.dp)
    ) { Text(text, color = color, fontWeight = FontWeight.SemiBold, fontSize = 14.sp) }
}
