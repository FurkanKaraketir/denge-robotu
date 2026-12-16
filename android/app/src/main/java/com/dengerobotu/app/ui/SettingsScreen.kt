package com.dengerobotu.app.ui

import android.content.Intent
import android.graphics.Bitmap
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dengerobotu.app.AppViewModel
import com.dengerobotu.app.ArucoDict
import com.dengerobotu.app.ForwardAxis
import com.dengerobotu.app.Settings
import org.opencv.android.Utils
import org.opencv.core.Core
import org.opencv.core.Mat
import org.opencv.core.Scalar
import org.opencv.imgproc.Imgproc
import org.opencv.objdetect.Objdetect
import java.io.File

@Composable
fun SettingsScreen(vm: AppViewModel, modifier: Modifier) {
    val s by vm.settings.collectAsStateWithLifecycle()
    var showMarker by remember { mutableStateOf<Int?>(null) }
    fun upd(f: (Settings) -> Settings) = vm.settingsRepo.update(f)

    ResponsivePage(modifier) { wide ->
        SplitColumns(wide, start = {
            Section("Robot bağlantısı") {
                TextSetting("Robot IP adresi", s.robotHost) { v -> upd { it.copy(robotHost = v.trim()) } }
                IntSetting("UDP portu", s.robotPort) { v -> upd { it.copy(robotPort = v) } }
                TextSetting("Wi‑Fi adı öneki", s.ssidPrefix) { v -> upd { it.copy(ssidPrefix = v.trim()) } }
                TextSetting("Wi‑Fi şifresi", s.wifiPassword) { v -> upd { it.copy(wifiPassword = v) } }
                FloatSetting("Telemetri hızı (Hz, şartname 1 Hz)", s.telemetryHz) { v -> upd { it.copy(telemetryHz = v.coerceIn(0.5f, 20f)) } }
            }

            Section("Ölçüm") {
                FloatSetting("Mesafe çarpanı (Test › kalibre et)", s.scale) { v -> upd { it.copy(scale = v) } }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Yanaşma testi başlarken robota “dock” gönder", Modifier.weight(1f).padding(end = Dims.itemGap), fontSize = 14.sp)
                    Switch(s.dockOnStart, { v -> upd { it.copy(dockOnStart = v) } })
                }
                Text("Kapalıyken yanaşmayı robottaki autoDock başlatır (eldivende DOCK komutu yok).",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }, end = {
            Section("ArUco işaretleri") {
                Text("Sözlük", fontSize = 13.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Dims.itemGap)) {
                    ArucoDict.entries.forEach { d ->
                        FilterChip(s.dict == d, { upd { it.copy(dict = d) } }, label = { Text(d.label, fontSize = 12.sp) })
                    }
                }
                IntSetting("Robot (kapak) işaret ID", s.robotMarkerId) { v -> upd { it.copy(robotMarkerId = v) } }
                IntSetting("İstasyon işaret ID (−1 = yok)", s.stationMarkerId) { v -> upd { it.copy(stationMarkerId = v) } }
                FloatSetting("İşaret kenarı (mm, siyah kare)", s.markerSizeMm) { v -> upd { it.copy(markerSizeMm = v) } }
                Text("Robotun önüne bakan kenar", fontSize = 13.sp)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Dims.itemGap)) {
                    ForwardAxis.entries.forEach { a -> FilterChip(s.forwardAxis == a, { upd { it.copy(forwardAxis = a) } }, label = { Text(a.label) }) }
                }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Dims.itemGap), verticalArrangement = Arrangement.spacedBy(Dims.itemGap)) {
                    OutlinedButton(onClick = { showMarker = s.robotMarkerId }) { Text("Robot işaretini göster") }
                    if (s.stationMarkerId >= 0) OutlinedButton(onClick = { showMarker = s.stationMarkerId }) { Text("İstasyon işareti") }
                }
            }
        })
    }

    showMarker?.let { id -> MarkerDialog(s.dict, id, s.markerSizeMm) { showMarker = null } }
}

// The fields keep what is typed; they only take the stored value again when it changes elsewhere
// (e.g. the scale from the calibration dialog).

@Composable
private fun TextSetting(label: String, value: String, onDone: (String) -> Unit) {
    var text by remember { mutableStateOf(value) }
    LaunchedEffect(value) { if (text.trim() != value.trim()) text = value }
    OutlinedTextField(
        text, { text = it; onDone(it) }, Modifier.fillMaxWidth(), label = { Text(label) }, singleLine = true,
    )
}

@Composable
private fun IntSetting(label: String, value: Int, onDone: (Int) -> Unit) {
    var text by remember { mutableStateOf(value.toString()) }
    LaunchedEffect(value) { if (text.trim().toIntOrNull() != value) text = value.toString() }
    OutlinedTextField(
        text, { text = it; it.trim().toIntOrNull()?.let(onDone) }, Modifier.fillMaxWidth(), label = { Text(label) },
        singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        isError = text.trim().toIntOrNull() == null,
    )
}

@Composable
private fun FloatSetting(label: String, value: Float, onDone: (Float) -> Unit) {
    var text by remember { mutableStateOf(value.toString()) }
    LaunchedEffect(value) { if (text.trim().replace(',', '.').toFloatOrNull() != value) text = value.toString() }
    OutlinedTextField(
        text, { text = it; it.trim().replace(',', '.').toFloatOrNull()?.let(onDone) }, Modifier.fillMaxWidth(),
        label = { Text(label) }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
        isError = text.trim().replace(',', '.').toFloatOrNull() == null,
    )
}

/** The marker to print, with its white quiet zone; the black square must come out [sizeMm] wide. */
@Composable
private fun MarkerDialog(dict: ArucoDict, id: Int, sizeMm: Float, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val bmp = remember(dict, id) { markerBitmap(dict, id) }
    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("İşaret ${dict.label} #$id") },
        text = {
            Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (bmp != null) Image(bmp.asImageBitmap(), null, Modifier.size(240.dp), filterQuality = FilterQuality.None)
                else Text("İşaret üretilemedi (ID sözlükte yok?)")
                Text("Siyah kare ${fmt(sizeMm.toDouble(), 0)} mm olacak şekilde yazdırın, kapağın yuvasına yapıştırın.", fontSize = 13.sp)
            }
        },
        confirmButton = {
            TextButton(enabled = bmp != null, onClick = {
                val dir = File(ctx.cacheDir, "export").apply { mkdirs() }
                val f = File(dir, "aruco_${dict.label}_$id.png")
                f.outputStream().use { bmp!!.compress(Bitmap.CompressFormat.PNG, 100, it) }
                val uri = FileProvider.getUriForFile(ctx, "${ctx.packageName}.files", f)
                val send = Intent(Intent.ACTION_SEND).setType("image/png").putExtra(Intent.EXTRA_STREAM, uri)
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                ctx.startActivity(Intent.createChooser(send, "İşareti paylaş / yazdır"))
            }) { Text("Paylaş") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Kapat") } },
    )
}

private fun markerBitmap(dict: ArucoDict, id: Int): Bitmap? = try {
    val side = 600
    val m = Mat()
    Objdetect.generateImageMarker(Objdetect.getPredefinedDictionary(dict.cvId), id, side, m)
    val border = side / 6
    val framed = Mat()
    Core.copyMakeBorder(m, framed, border, border, border, border, Core.BORDER_CONSTANT, Scalar(255.0))
    val rgba = Mat()
    Imgproc.cvtColor(framed, rgba, Imgproc.COLOR_GRAY2RGBA)
    val bmp = Bitmap.createBitmap(rgba.cols(), rgba.rows(), Bitmap.Config.ARGB_8888)
    Utils.matToBitmap(rgba, bmp)
    m.release(); framed.release(); rgba.release()
    bmp
} catch (e: Exception) {
    null
}
