package com.dengerobotu.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dengerobotu.app.AppViewModel

/**
 * Manual commands and the firmware console, for setup and tuning. Not for the acceptance tests:
 * there the robot may be commanded only by the glove, so this screen is locked while a test runs.
 *
 * Narrow screens: the controls on top (scrolling if the screen is short), the console below.
 * Wide screens (landscape, tablets): controls on the left, console on the right.
 */
@Composable
fun ControlScreen(vm: AppViewModel, modifier: Modifier) {
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        val wide = maxWidth >= Dims.wide
        val controlsMax = maxHeight * 0.6f
        val page = Modifier.widthIn(max = Dims.maxContent).fillMaxSize()
            .padding(horizontal = Dims.screenPad, vertical = Dims.gap)
        if (wide) {
            Row(page, horizontalArrangement = Arrangement.spacedBy(Dims.gap)) {
                Controls(vm, Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()))
                Console(vm, Modifier.weight(1f).fillMaxHeight())
            }
        } else {
            Column(page, verticalArrangement = Arrangement.spacedBy(Dims.gap)) {
                // the controls take what they need, up to 60 % of the height; the console gets the rest
                Controls(vm, Modifier.fillMaxWidth().heightIn(max = controlsMax).verticalScroll(rememberScrollState()))
                Console(vm, Modifier.fillMaxWidth().weight(1f))
            }
        }
    }
}

@Composable
private fun Controls(vm: AppViewModel, modifier: Modifier) {
    var dist by rememberSaveable { mutableStateOf("1.0") }
    var angle by rememberSaveable { mutableStateOf("90") }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(Dims.itemGap)) {
        Text("Elle komutlar yalnız kurulum ve ayar içindir; kabul testlerinde komutlar eldivenden gelmelidir.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

        // drive pad: same as the glove (0.5 m, 90 deg), a 3x3 grid capped so it stays thumb-sized on tablets
        Column(
            Modifier.fillMaxWidth().widthIn(max = 420.dp).align(Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(Dims.itemGap),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dims.itemGap)) {
                Spacer(Modifier.weight(1f))
                PadButton("▲ 0,5 m", Modifier.weight(1f)) { vm.send("FORWARD") }
                Spacer(Modifier.weight(1f))
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dims.itemGap)) {
                PadButton("◀ 90°", Modifier.weight(1f)) { vm.send("LEFT") }
                Button(
                    onClick = { vm.send("STOP") }, modifier = Modifier.weight(1f).height(Dims.bigButton),
                    colors = ButtonDefaults.buttonColors(containerColor = badColor()),
                    contentPadding = PaddingValues(horizontal = 4.dp),
                ) { Text("DUR", fontWeight = FontWeight.Bold) }
                PadButton("90° ▶", Modifier.weight(1f)) { vm.send("RIGHT") }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dims.itemGap)) {
                Spacer(Modifier.weight(1f))
                PadButton("▼ 0,5 m", Modifier.weight(1f)) { vm.send("BACKWARD") }
                Spacer(Modifier.weight(1f))
            }
        }

        // move / turn by a typed amount: side by side when there is room, else one per line
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val move: @Composable (Modifier) -> Unit = { m ->
                AmountField(dist, { dist = it }, "Git (m)", "Git", m) { vm.send("move ${dist.replace(',', '.')}") }
            }
            val turn: @Composable (Modifier) -> Unit = { m ->
                AmountField(angle, { angle = it }, "Dön (°, + sol)", "Dön", m) { vm.send("turn ${angle.replace(',', '.')}") }
            }
            if (maxWidth >= 460.dp) {
                Row(horizontalArrangement = Arrangement.spacedBy(Dims.itemGap)) { move(Modifier.weight(1f)); turn(Modifier.weight(1f)) }
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(Dims.itemGap)) { move(Modifier.fillMaxWidth()); turn(Modifier.fillMaxWidth()) }
            }
        }

        // quick commands: equal widths, 4 per row (2 on very narrow screens)
        BoxWithConstraints(Modifier.fillMaxWidth()) {
            val perRow = if (maxWidth >= 300.dp) 4 else 2
            Column(verticalArrangement = Arrangement.spacedBy(Dims.itemGap)) {
                QUICK.chunked(perRow).forEach { row ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Dims.itemGap)) {
                        row.forEach { c ->
                            OutlinedButton(
                                onClick = { vm.send(c) }, modifier = Modifier.weight(1f).height(Dims.button),
                                contentPadding = PaddingValues(horizontal = 2.dp),
                            ) { Text(c, fontSize = 13.sp, maxLines = 1, softWrap = false) }
                        }
                        repeat(perRow - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

private val QUICK = listOf("DOCK", "UNDOCK", "reset", "status", "cal", "dirtest", "params", "help")

@Composable
private fun AmountField(
    value: String, onValue: (String) -> Unit, label: String, action: String, modifier: Modifier, onGo: () -> Unit,
) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dims.itemGap)) {
        OutlinedTextField(value, onValue, Modifier.weight(1f), label = { Text(label, maxLines = 1) }, singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Go),
            keyboardActions = KeyboardActions(onGo = { onGo() }))
        FilledTonalButton(onClick = onGo, modifier = Modifier.height(Dims.bigButton)) { Text(action) }
    }
}

@Composable
private fun Console(vm: AppViewModel, modifier: Modifier) {
    val console by vm.console.collectAsStateWithLifecycle()
    var line by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    LaunchedEffect(console.size) { if (console.isNotEmpty()) listState.scrollToItem(console.size - 1) }

    Column(modifier, verticalArrangement = Arrangement.spacedBy(Dims.itemGap)) {
        Card(Modifier.fillMaxWidth().weight(1f).heightIn(min = 96.dp)) {
            Box(Modifier.fillMaxSize()) {
                if (console.isEmpty()) {
                    Text("Konsol boş: robotun yanıtları burada görünür.", Modifier.padding(12.dp),
                        fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                LazyColumn(Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 8.dp), state = listState) {
                    items(console) { l ->
                        Text(l, fontFamily = FontFamily.Monospace, fontSize = 12.sp,
                            color = if (l.startsWith(">")) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                    }
                }
                TextButton(onClick = { vm.clearConsole() }, modifier = Modifier.align(Alignment.TopEnd)) {
                    Text("Temizle", fontSize = 12.sp)
                }
            }
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dims.itemGap)) {
            OutlinedTextField(
                line, { line = it }, Modifier.weight(1f), singleLine = true,
                placeholder = { Text("komut, ör. set kpA 0.09", maxLines = 1) },
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { if (vm.send(line)) line = "" }),
            )
            Button(onClick = { if (vm.send(line)) line = "" }, modifier = Modifier.height(Dims.bigButton)) { Text("Gönder") }
        }
    }
}

@Composable
private fun PadButton(text: String, modifier: Modifier, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick, modifier = modifier.height(Dims.bigButton),
        contentPadding = PaddingValues(horizontal = 4.dp),
    ) { Text(text, maxLines = 1, softWrap = false) }
}
