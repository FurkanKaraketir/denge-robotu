package com.dengerobotu.app

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.dengerobotu.app.test.TestController
import com.dengerobotu.app.ui.AppTheme
import com.dengerobotu.app.ui.ControlScreen
import com.dengerobotu.app.ui.Dims
import com.dengerobotu.app.ui.LiveScreen
import com.dengerobotu.app.ui.ReportsScreen
import com.dengerobotu.app.ui.SettingsScreen
import com.dengerobotu.app.ui.TestScreen

class MainActivity : ComponentActivity() {
    private val vm: AppViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // the phone films a whole test unattended: keep the screen (and so the camera and Wi-Fi) on
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { AppTheme { AppRoot(vm) } }
    }
}

private enum class Tab(val label: String, val icon: ImageVector) {
    LIVE("Canlı", Icons.Filled.Home),
    TEST("Test", Icons.Filled.PlayArrow),
    CONTROL("Kontrol", Icons.Filled.Build),
    REPORTS("Raporlar", Icons.AutoMirrored.Filled.List),
    SETTINGS("Ayarlar", Icons.Filled.Settings),
}

@Composable
private fun AppRoot(vm: AppViewModel) {
    var tab by rememberSaveable { mutableIntStateOf(Tab.LIVE.ordinal) }
    val testUi by vm.test.ui.collectAsStateWithLifecycle()
    // while a test runs the Test tab stays in front: leaving it would stop the camera
    val locked = testUi.phase == TestController.Phase.RUNNING || testUi.phase == TestController.Phase.SAVING

    val select = { t: Tab -> tab = t.ordinal }

    // phones in portrait: bottom bar. Landscape phones and tablets: a rail on the side, so the
    // short screen height goes to the content.
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val rail = maxWidth >= Dims.wide
        Scaffold(
            bottomBar = {
                if (!rail) NavigationBar {
                    Tab.entries.forEach { t ->
                        NavigationBarItem(
                            selected = tab == t.ordinal,
                            onClick = { select(t) },
                            enabled = !locked || t == Tab.TEST,
                            icon = { Icon(t.icon, contentDescription = t.label) },
                            label = { Text(t.label, maxLines = 1) },
                        )
                    }
                }
            },
        ) { pad ->
            if (rail) {
                Row(Modifier.fillMaxSize().padding(pad)) {
                    NavigationRail(windowInsets = WindowInsets(0)) {
                        Spacer(Modifier.weight(1f))
                        Tab.entries.forEach { t ->
                            NavigationRailItem(
                                selected = tab == t.ordinal,
                                onClick = { select(t) },
                                enabled = !locked || t == Tab.TEST,
                                icon = { Icon(t.icon, contentDescription = t.label) },
                                label = { Text(t.label, maxLines = 1) },
                            )
                        }
                        Spacer(Modifier.weight(1f))
                    }
                    Screen(vm, Tab.entries[tab], Modifier.weight(1f).fillMaxHeight())
                }
            } else {
                Screen(vm, Tab.entries[tab], Modifier.padding(pad))
            }
        }
    }
}

@Composable
private fun Screen(vm: AppViewModel, tab: Tab, m: Modifier) {
    when (tab) {
        Tab.LIVE -> LiveScreen(vm, m)
        Tab.TEST -> TestScreen(vm, m)
        Tab.CONTROL -> ControlScreen(vm, m)
        Tab.REPORTS -> ReportsScreen(vm, m)
        Tab.SETTINGS -> SettingsScreen(vm, m)
    }
}
