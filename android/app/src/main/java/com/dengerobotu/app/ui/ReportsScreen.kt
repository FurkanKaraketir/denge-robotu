package com.dengerobotu.app.ui

import android.content.Intent
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dengerobotu.app.AppViewModel
import com.dengerobotu.app.report.ReportStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

@Composable
fun ReportsScreen(vm: AppViewModel, modifier: Modifier) {
    var open by rememberSaveable { mutableStateOf<String?>(null) }
    val version by vm.reportsVersion.collectAsStateWithLifecycle()
    val list by produceState(emptyList<ReportStore.Summary>(), version) {
        value = withContext(Dispatchers.IO) { vm.reports.list() }
    }
    val id = open
    if (id != null) {
        BackHandler { open = null }
        ReportDetail(vm, id, modifier) { open = null }
        return
    }
    if (list.isEmpty()) {
        Column(modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.Center,
            horizontalAlignment = Alignment.CenterHorizontally) {
            Text("Henüz test kaydı yok. Test sekmesinden bir test başlatın.", textAlign = TextAlign.Center)
        }
        return
    }
    // one column on phones, more on tablets and in landscape
    LazyVerticalGrid(
        columns = GridCells.Adaptive(minSize = 320.dp),
        modifier = modifier.fillMaxSize(),
        contentPadding = PaddingValues(horizontal = Dims.screenPad, vertical = Dims.gap),
        horizontalArrangement = Arrangement.spacedBy(Dims.gap),
        verticalArrangement = Arrangement.spacedBy(Dims.itemGap),
    ) {
        items(list, key = { it.id }) { s ->
            Card(Modifier.fillMaxWidth().clickable { open = s.id }) {
                Row(Modifier.padding(Dims.sectionPad), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = Dims.itemGap)) {
                        Text("${s.taskCode} · ${s.taskTitle}", fontWeight = FontWeight.SemiBold)
                        Text("${s.startedAt.take(19).replace('T', ' ')} · ${fmt(s.durationS, 1)} s",
                            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Pill(if (s.pass) "PASS" else "FAIL", if (s.pass) okColor() else badColor())
                }
            }
        }
    }
}

@Composable
private fun ReportDetail(vm: AppViewModel, id: String, modifier: Modifier, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val data by produceState<Pair<JSONObject?, ReportStore.Verification?>>(null to null, id) {
        value = withContext(Dispatchers.IO) { vm.reports.body(id) to vm.reports.verify(id) }
    }
    var busy by remember { mutableStateOf(false) }
    val (body, ver) = data

    ResponsivePage(modifier) { wide ->
        TextButton(onClick = onBack, contentPadding = PaddingValues(0.dp)) { Text("← Kayıtlar") }
        if (body == null || ver == null) { Text("Yükleniyor…"); return@ResponsivePage }
        val pass = body.optString("verdict") == "PASS"
        val task = body.optJSONObject("task")
        Text("${task?.optString("code")} · ${task?.optString("title")}", fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text(id, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Pill(if (pass) "BAŞARILI" else "BAŞARISIZ", if (pass) okColor() else badColor())
            Spacer(Modifier.width(8.dp))
            Text("${fmt(body.optDouble("duration_ms") / 1000, 1)} s · ${body.optString("end_reason")}", fontSize = 13.sp)
        }

        SplitColumns(wide, start = {
            Section("Bütünlük") {
                Text(if (ver.ok) "✔ Kayıt değiştirilmemiş" else "✘ KAYIT GÜVENİLMEZ", color = if (ver.ok) okColor() else badColor(), fontWeight = FontWeight.Bold)
                ValueRow("SHA-256", if (ver.hashOk) "uyuşuyor" else "UYUŞMUYOR")
                ValueRow("İmza (Keystore, ECDSA)", if (ver.signatureOk && ver.ownKey) "geçerli" else "GEÇERSİZ")
                ValueRow("Kayıt zinciri", if (ver.chainOk) "sağlam" else "KOPUK")
                ValueRow("Video", when (ver.videoOk) { null -> "yok"; true -> "uyuşuyor"; false -> "DEĞİŞMİŞ" })
                ver.notes.forEach { Text(it, color = badColor(), fontSize = 13.sp) }
            }

            Section("Ölçütler") {
                val crit = body.optJSONArray("criteria")
                for (i in 0 until (crit?.length() ?: 0)) {
                    val c = crit!!.getJSONObject(i)
                    val ok = c.optBoolean("pass")
                    Row {
                        Text(if (ok) "✔" else "✘", color = if (ok) okColor() else badColor(), modifier = Modifier.width(22.dp))
                        Column {
                            Text(c.optString("title") + if (c.optBoolean("required", true)) "" else " (bilgi)", fontSize = 14.sp)
                            Text("${c.optString("measured")}  ·  sınır ${c.optString("limit")}", fontSize = 12.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }

        }, end = {
            Section("Ölçümler") {
                val m = body.optJSONObject("measurements")
                m?.keys()?.forEach { k -> ValueRow(k, m.opt(k)?.toString() ?: "null") }
            }
        })

        FlowRow(horizontalArrangement = Arrangement.spacedBy(Dims.itemGap), verticalArrangement = Arrangement.spacedBy(Dims.itemGap)) {
            Button(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    val uris = withContext(Dispatchers.IO) { vm.reports.exportUris(id) }
                    busy = false
                    val send = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                        type = "*/*"
                        putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                        putExtra(Intent.EXTRA_SUBJECT, "Denge Robotu test raporu $id")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    ctx.startActivity(Intent.createChooser(send, "Raporu paylaş"))
                }
            }) { Text("Raporu paylaş") }
            val video = remember(id) { vm.reports.videoUri(id) }
            if (video != null) OutlinedButton(onClick = {
                ctx.startActivity(Intent(Intent.ACTION_VIEW).setDataAndType(video, "video/mp4").addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION))
            }) { Text("Videoyu aç") }
        }
        Text("Kayıtlar silinemez ve düzenlenemez: her biri bir öncekinin özetini taşır, telefonun Keystore anahtarıyla imzalanır.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
