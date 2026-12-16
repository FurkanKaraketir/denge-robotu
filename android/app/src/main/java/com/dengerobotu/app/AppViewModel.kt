package com.dengerobotu.app

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.dengerobotu.app.net.RobotLink
import com.dengerobotu.app.report.ReportStore
import com.dengerobotu.app.test.TestController
import com.dengerobotu.app.vision.CameraMotion
import com.dengerobotu.app.vision.CameraSession
import com.dengerobotu.app.vision.MarkerTracker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

class AppViewModel(app: Application) : AndroidViewModel(app) {
    val settingsRepo = SettingsRepo(app)
    val settings: StateFlow<Settings> = settingsRepo.state
    val link = RobotLink(app, viewModelScope, settings)
    val motion = CameraMotion()
    val tracker = MarkerTracker(settings).also { t -> t.onFrame = { f, s -> motion.onFrame(f, s) } }
    val camera = CameraSession(app, tracker)
    val reports = ReportStore(app)
    val test = TestController(viewModelScope, link, motion, camera, reports, settings)

    private val _console = MutableStateFlow<List<String>>(emptyList())
    val console: StateFlow<List<String>> = _console.asStateFlow()

    /** Bumped when a record is saved, so the report list reloads. */
    private val _reportsVersion = MutableStateFlow(0)
    val reportsVersion: StateFlow<Int> = _reportsVersion.asStateFlow()

    init {
        link.start()
        viewModelScope.launch { link.replies.collect { r -> addConsole(r) } }
        viewModelScope.launch {
            test.ui.collect { if (it.phase == TestController.Phase.DONE) _reportsVersion.update { v -> v + 1 } }
        }
    }

    /**
     * A manual command from the phone. Refused while a test runs: in the acceptance tests the robot
     * may be commanded only by the glove (spec 5.1).
     */
    fun send(command: String): Boolean {
        val c = command.trim()
        if (c.isEmpty() || test.running) return false
        addConsole("> $c")
        link.send(c)
        return true
    }

    fun clearConsole() { _console.value = emptyList() }

    private fun addConsole(line: String) {
        _console.update { (it + line.lines()).takeLast(300) }
    }

    override fun onCleared() {
        link.stop()
        camera.shutdown()
    }
}
