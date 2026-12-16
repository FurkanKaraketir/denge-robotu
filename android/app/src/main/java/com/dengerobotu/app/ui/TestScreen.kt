package com.dengerobotu.app.ui

import android.Manifest
import android.content.pm.PackageManager
import android.view.Surface
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dengerobotu.app.AppViewModel
import com.dengerobotu.app.net.Labels
import com.dengerobotu.app.test.TaskType
import com.dengerobotu.app.test.TestController
import com.dengerobotu.app.vision.CamState
import com.dengerobotu.app.vision.Frame
import kotlin.math.hypot
import kotlin.math.min

@Composable
fun TestScreen(vm: AppViewModel, modifier: Modifier) {
    val ctx = LocalContext.current
    var granted by remember {
        mutableStateOf(ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(Manifest.permission.CAMERA) }
    if (!granted) {
        Column(modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center) {
            Text("Robotu kamerayla izlemek için kamera izni gerekli.")
            Spacer(Modifier.height(12.dp))
            Button(onClick = { launcher.launch(Manifest.permission.CAMERA) }) { Text("İzin ver") }
        }
        return
    }

    BoxWithConstraints(modifier.fillMaxSize()) {
        val short = maxHeight < 640.dp
        if (maxWidth > maxHeight) {
            Row(Modifier.fillMaxSize()) {
                CameraBox(vm, Modifier.weight(1.5f).fillMaxSize())
                // the panel keeps a readable width even on wide tablets
                TestPanel(vm, Modifier.weight(1f).widthIn(min = 320.dp, max = 480.dp).fillMaxSize())
            }
        } else {
            Column(Modifier.fillMaxSize()) {
                // short phones: the panel needs its buttons visible, so the camera gets less
                val camWeight = if (short) 0.8f else 1f
                CameraBox(vm, Modifier.fillMaxWidth().weight(camWeight))
                TestPanel(vm, Modifier.fillMaxWidth().weight(1.1f))
            }
        }
    }
}

@Composable
private fun CameraBox(vm: AppViewModel, modifier: Modifier) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val view = LocalView.current
    val config = LocalConfiguration.current
    val previewView = remember {
        PreviewView(ctx).apply {
            scaleType = PreviewView.ScaleType.FIT_CENTER
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }
    DisposableEffect(owner) {
        vm.camera.bind(owner, previewView, view.display?.rotation ?: Surface.ROTATION_0)
        onDispose { vm.camera.unbind() }
    }
    LaunchedEffect(config.orientation) { vm.camera.setRotation(view.display?.rotation ?: Surface.ROTATION_0) }
    val frame by vm.tracker.frames.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val err by vm.camera.error.collectAsStateWithLifecycle()

    Box(modifier.background(Color.Black), contentAlignment = Alignment.Center) {
        AndroidView({ previewView }, Modifier.fillMaxSize())
        Canvas(Modifier.fillMaxSize()) {
            val f = frame ?: return@Canvas
            val rot = f.rotation
            val rw = if (rot % 180 == 0) f.width else f.height
            val rh = if (rot % 180 == 0) f.height else f.width
            val s = min(size.width / rw, size.height / rh)
            val ox = (size.width - rw * s) / 2
            val oy = (size.height - rh * s) / 2
            fun map(x: Float, y: Float): Offset {
                val (px, py) = when (rot) {
                    90 -> (f.height - y) to x
                    180 -> (f.width - x) to (f.height - y)
                    270 -> y to (f.width - x)
                    else -> x to y
                }
                return Offset(ox + px * s, oy + py * s)
            }
            for (m in f.markers) {
                val color = when (m.id) {
                    settings.robotMarkerId -> Color(0xFF4CC38A)
                    settings.stationMarkerId -> Color(0xFF5EA2FF)
                    else -> Color(0xFFAAAAAA)
                }
                val pts = (0..3).map { map(m.corners[2 * it], m.corners[2 * it + 1]) }
                val path = Path().apply { moveTo(pts[0].x, pts[0].y); pts.drop(1).forEach { lineTo(it.x, it.y) }; close() }
                drawPath(path, color, style = Stroke(5f))
                if (m.id == settings.robotMarkerId) {
                    // arrow from the centre to the edge that faces the robot's front
                    val c = Offset(pts.sumOf { it.x.toDouble() }.toFloat() / 4, pts.sumOf { it.y.toDouble() }.toFloat() / 4)
                    val (a, b) = when (settings.forwardAxis.name) {
                        "PLUS_Y" -> 0 to 1; "PLUS_X" -> 1 to 2; "MINUS_Y" -> 2 to 3; else -> 3 to 0
                    }
                    val edge = Offset((pts[a].x + pts[b].x) / 2, (pts[a].y + pts[b].y) / 2)
                    val tip = c + (edge - c) * 2.2f
                    drawLine(Color(0xFFFFC84A), c, tip, strokeWidth = 7f)
                    drawCircle(Color(0xFFFFC84A), 9f, tip)
                }
            }
        }
        err?.let { Text(it, color = Color.White, modifier = Modifier.padding(16.dp)) }
        frame?.let { CameraBadge(it, Modifier.align(Alignment.TopStart).padding(8.dp)) }
    }
}

@Composable
private fun CameraBadge(f: Frame, modifier: Modifier) {
    Text(
        "${f.width}×${f.height} · ${fmt(f.fps.toDouble(), 0)} fps · ${f.markers.size} işaret" +
            if (f.intrinsicsFromLens) "" else " · lens bilgisi yok",
        color = Color.White, fontSize = 12.sp,
        modifier = modifier.background(Color(0x88000000)).padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

@Composable
private fun TestPanel(vm: AppViewModel, modifier: Modifier) {
    val ui by vm.test.ui.collectAsStateWithLifecycle()
    val link by vm.link.state.collectAsStateWithLifecycle()
    val cam by vm.motion.snapshot.collectAsStateWithLifecycle()
    val videoOk by vm.camera.videoAvailable.collectAsStateWithLifecycle()
    var task by rememberSaveable { mutableStateOf(TaskType.STATIC_BALANCE) }
    var menu by remember { mutableStateOf(false) }
    var calib by remember { mutableStateOf(false) }
    val running = ui.phase == TestController.Phase.RUNNING
    val t = link.telemetry

    Column(
        modifier.verticalScroll(rememberScrollState()).padding(horizontal = Dims.screenPad, vertical = Dims.gap),
        verticalArrangement = Arrangement.spacedBy(Dims.gap),
    ) {
        ConnectionLine(link)

        // task
        Box {
            OutlinedButton(onClick = { menu = true }, enabled = ui.phase == TestController.Phase.IDLE, modifier = Modifier.fillMaxWidth()) {
                Text("${(ui.task ?: task).code} · ${(ui.task ?: task).title}", Modifier.weight(1f), maxLines = 2)
                Text("▾")
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                TaskType.entries.forEach { tt ->
                    DropdownMenuItem(text = { Text("${tt.code} · ${tt.title}") }, onClick = { task = tt; menu = false })
                }
            }
        }
        Text((ui.task ?: task).hint, fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        // timer + start / end
        Row(verticalAlignment = Alignment.CenterVertically) {
            val secs = ui.elapsedMs / 1000.0
            Text(
                "%d:%04.1f".format(java.util.Locale.US, (secs / 60).toInt(), secs % 60),
                fontSize = 40.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f),
            )
            if (ui.recording && running) Pill("● KAYIT", badColor())
        }
        when (ui.phase) {
            TestController.Phase.IDLE -> {
                Button(
                    onClick = { vm.test.start(task) },
                    modifier = Modifier.fillMaxWidth().height(Dims.bigButton),
                ) { Text("TESTİ BAŞLAT", fontSize = 18.sp) }
                val warn = buildList {
                    if (link.status != com.dengerobotu.app.net.RobotLink.Status.CONNECTED) add("Robot bağlı değil")
                    if (!cam.visible) add("Robotun işareti kamerada görünmüyor")
                    if (!videoOk) add("Bu telefonda video kaydı açılamadı: yalnız zaman damgalı kayıt tutulur")
                }
                warn.forEach { Text("⚠ $it", color = Amber, fontSize = 13.sp) }
            }
            TestController.Phase.RUNNING -> Button(
                onClick = { vm.test.stop() },
                colors = ButtonDefaults.buttonColors(containerColor = badColor()),
                modifier = Modifier.fillMaxWidth().height(Dims.bigButton),
            ) { Text("TESTİ BİTİR", fontSize = 18.sp) }
            TestController.Phase.SAVING -> Text("Değerlendiriliyor ve mühürleniyor…", fontWeight = FontWeight.SemiBold)
            TestController.Phase.DONE -> Button(onClick = { vm.test.dismiss() }, modifier = Modifier.fillMaxWidth().height(Dims.bigButton)) { Text("Yeni test") }
        }

        // live: camera
        Section("Kamera") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Pill(cam.state.label, if (cam.state == CamState.LOST) badColor() else okColor())
                Spacer(Modifier.width(8.dp))
                Text(directionArrow(cam.state), fontSize = 26.sp)
            }
            ValueRow("İleri / yan", "${fmt(cam.fwd)} / ${fmt(cam.lat)} m")
            ValueRow("Gidilen yol", "${fmt(cam.path)} m")
            ValueRow("Dönüş", "${fmt(cam.yaw, 1)}°")
            ValueRow("Hız", "${fmt(cam.speed)} m/s")
            cam.stationDist?.let { ValueRow("İstasyona uzaklık", "${fmt(it)} m") }
        }
        // live: robot
        Section("Robot") {
            BatteryIndicator(t?.batt, t?.charging == true)
            ValueRow("Eğim", if (t == null) "—" else "${fmt(t.tilt, 1)}°")
            ValueRow("Durum", Labels.state(t?.state))
            ValueRow("Hareket (robot)", Labels.motion(t?.motion))
            ValueRow("Son komut", if (t == null) "—" else "${t.cmd} · ${Labels.source(t.cmdSrc)}")
        }
        if (ui.phase == TestController.Phase.IDLE) {
            OutlinedButton(onClick = { calib = true }, modifier = Modifier.fillMaxWidth()) { Text("Mesafe ölçeğini kalibre et") }
            OutlinedButton(onClick = { vm.motion.resetReference() }, modifier = Modifier.fillMaxWidth()) {
                Text("Kamera başlangıç noktasını sıfırla")
            }
        }
    }

    if (calib) ScaleCalibrationDialog(vm) { calib = false }
    if (ui.phase == TestController.Phase.DONE) ResultDialog(ui) { vm.test.dismiss() }
}

private fun directionArrow(s: CamState) = when (s) {
    CamState.FORWARD -> "↑ ileri"
    CamState.BACKWARD -> "↓ geri"
    CamState.TURN_LEFT -> "↺ sol"
    CamState.TURN_RIGHT -> "↻ sağ"
    CamState.RECOVERING -> "↕"
    CamState.STATIC -> "■"
    CamState.LOST -> ""
}

@Composable
private fun ResultDialog(ui: TestController.Ui, onClose: () -> Unit) {
    val r = ui.result
    AlertDialog(
        onDismissRequest = {},
        confirmButton = { TextButton(onClick = onClose) { Text("Tamam") } },
        title = {
            if (r == null) Text("Kayıt hatası")
            else Text(
                if (r.evaluation.pass) "BAŞARILI" else "BAŞARISIZ",
                color = if (r.evaluation.pass) okColor() else badColor(), fontWeight = FontWeight.Bold,
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (r == null) { Text(ui.error ?: "Bilinmeyen hata"); return@Column }
                Text("${ui.task?.code} · ${ui.task?.title}", fontWeight = FontWeight.SemiBold)
                Text("Bitiş: ${r.endReason}", fontSize = 13.sp)
                r.evaluation.criteria.forEach { c ->
                    Row {
                        Text(if (c.pass) "✔" else "✘", color = if (c.pass) okColor() else badColor(), modifier = Modifier.width(22.dp))
                        Column {
                            Text(c.title + if (c.required) "" else " (bilgi)", fontSize = 14.sp)
                            Text("${c.measured}  ·  sınır ${c.limit}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                Text("Kayıt ${r.id} mühürlendi (SHA-256 ${r.hash.take(16)}…). Raporlar sekmesinden paylaşabilirsiniz.",
                    fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                r.videoNote?.let { Text("Video: $it", fontSize = 12.sp, color = Amber) }
            }
        },
    )
}

/**
 * Scale check: put the robot at point A, then move it by a known distance (tape measure) to B.
 * The camera's distance A-B against the true distance gives the correction factor.
 */
@Composable
private fun ScaleCalibrationDialog(vm: AppViewModel, onClose: () -> Unit) {
    val frame by vm.tracker.frames.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    var a by remember { mutableStateOf<DoubleArray?>(null) }
    var b by remember { mutableStateOf<DoubleArray?>(null) }
    var known by remember { mutableStateOf("1.00") }
    val robot = frame?.markers?.firstOrNull { it.id == settings.robotMarkerId }
    val raw = if (a != null && b != null) hypot(hypot(b!![0] - a!![0], b!![1] - a!![1]), b!![2] - a!![2]) else null
    val k = known.replace(',', '.').toDoubleOrNull()
    val factor = if (raw != null && k != null && raw > 0.05) k / raw else null

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text("Mesafe ölçeği") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Robotu A noktasına koyup kaydedin, şeritmetreyle bilinen bir mesafe kadar (ör. 1,00 m) B noktasına taşıyıp kaydedin.", fontSize = 13.sp)
                Text(if (robot != null) "İşaret görünüyor" else "İşaret görünmüyor", color = if (robot != null) okColor() else badColor())
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(onClick = { a = robot?.t?.copyOf() }, enabled = robot != null) { Text(if (a == null) "A kaydet" else "A ✔") }
                    OutlinedButton(onClick = { b = robot?.t?.copyOf() }, enabled = robot != null) { Text(if (b == null) "B kaydet" else "B ✔") }
                }
                OutlinedTextField(known, { known = it }, label = { Text("Gerçek mesafe (m)") }, singleLine = true)
                ValueRow("Kamerada (ölçeksiz)", fmt(raw, 3) + " m")
                ValueRow("Şimdiki çarpan", fmt(settings.scale.toDouble(), 3))
                ValueRow("Yeni çarpan", fmt(factor, 3))
            }
        },
        confirmButton = {
            TextButton(onClick = { factor?.let { f -> vm.settingsRepo.update { it.copy(scale = f.toFloat()) } }; onClose() },
                enabled = factor != null) { Text("Uygula") }
        },
        dismissButton = { TextButton(onClick = onClose) { Text("Vazgeç") } },
    )
}
