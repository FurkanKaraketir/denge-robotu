package com.dengerobotu.app.ui

import android.content.Intent
import android.provider.Settings as SysSettings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dengerobotu.app.AppViewModel
import com.dengerobotu.app.net.Labels
import com.dengerobotu.app.net.RobotLink
import com.dengerobotu.app.vision.CamState

/** Spec 5.2 / C4-1: connection, charging status and tilt, live at the telemetry rate. */
@Composable
fun LiveScreen(vm: AppViewModel, modifier: Modifier) {
    val st by vm.link.state.collectAsStateWithLifecycle()
    val cam by vm.motion.snapshot.collectAsStateWithLifecycle()
    val settings by vm.settings.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    val t = st.telemetry
    val now = nowMs(500)

    ResponsivePage(modifier) { wide ->
        SplitColumns(wide, start = {
            Section("Bağlantı") {
                ConnectionLine(st)
                if (st.status != RobotLink.Status.CONNECTED) {
                    Text(
                        "Robotun ağı: ${settings.ssidPrefix}-XXXX, şifre ${settings.wifiPassword}. " +
                            "“Robota bağlan” bu ağı uygulama için açar; ya da telefonun Wi‑Fi ayarlarından bağlanın.",
                        fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Dims.itemGap),
                    verticalArrangement = Arrangement.spacedBy(Dims.itemGap),
                ) {
                    Button(onClick = { vm.link.connectToRobotAp() }, enabled = !st.requesting) {
                        Text(if (st.appNetwork) "Yeniden bağlan" else "Robota bağlan")
                    }
                    OutlinedButton(onClick = { ctx.startActivity(Intent(SysSettings.ACTION_WIFI_SETTINGS)) }) { Text("Wi‑Fi ayarları") }
                }
                st.message?.let { Text(it, fontSize = 13.sp) }
                ValueRow("Ağ", if (st.appNetwork) "uygulamanın açtığı robot ağı" else "telefonun Wi‑Fi ağı")
                ValueRow("Alınan paket", st.telemetryPackets.toString())
            }

            Section("Eğim açısı") {
                TiltGauge(t?.tilt)
                ValueRow("Eğim hızı", if (t == null) "—" else "${fmt(t.tiltRate, 1)} °/s")
                ValueRow("Hedef eğim", if (t == null) "—" else "${fmt(t.tiltRef, 1)}°")
            }
        }, end = {
            Section("Şarj durumu") {
                BatteryIndicator(t?.batt, t?.charging == true)
                ValueRow("Batarya gerilimi", if (t == null || t.vbat <= 0) "—" else "${fmt(t.vbat)} V")
                ValueRow("Kontak gerilimi", if (t == null) "—" else "${fmt(t.vdock)} V")
                ValueRow("İstasyonda", if (t == null) "—" else if (t.docked || t.state == "docked") "evet" else "hayır")
                ValueRow("Yanaşma", Labels.dock(t?.dock))
            }

            Section("Hareket") {
                val stateColor = when (t?.state) {
                    "fallen", "fault" -> badColor()
                    null -> MaterialTheme.colorScheme.onSurfaceVariant
                    else -> okColor()
                }
                Text(Labels.state(t?.state), fontSize = 22.sp, fontWeight = FontWeight.Bold, color = stateColor)
                ValueRow("Robotun bildirdiği hareket", Labels.motion(t?.motion))
                val camFresh = now - cam.updatedMs < 1500
                ValueRow("Kamerada görülen", if (camFresh) cam.state.label else "kamera kapalı (Test sekmesi)",
                    if (camFresh && cam.state != CamState.LOST) okColor() else MaterialTheme.colorScheme.onSurfaceVariant)
                ValueRow("Hız", if (t == null) "—" else "${fmt(t.speed)} m/s")
                ValueRow("Gidilen yol (odometre)", if (t == null) "—" else "${fmt(t.dist)} m")
                ValueRow("Yön (jiroskop)", if (t == null) "—" else "${fmt(t.yaw, 1)}°")
            }

            Section("Ayrıntılar") {
                ValueRow("Son komut", if (t == null) "—" else "${t.cmd} · ${Labels.source(t.cmdSrc)} · #${t.cmdN}")
                ValueRow("Eldiven", when {
                    t == null -> "—"
                    t.gloveAgeMs < 0 -> "hiç paket gelmedi"
                    else -> "son paket ${fmt(t.gloveAgeMs / 1000.0, 1)} s önce"
                })
                ValueRow("IR alıcılar sol / sağ", if (t == null) "—" else "${t.irL} / ${t.irR}")
                ValueRow("Kalibrasyon", Labels.cal(t?.cal))
            }
        })
    }
}
