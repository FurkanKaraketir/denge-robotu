package com.dengerobotu.app.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiInfo
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import android.os.PatternMatcher
import android.os.SystemClock
import android.util.Log
import com.dengerobotu.app.Settings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.SocketTimeoutException

/**
 * UDP link to the robot (firmware/robot_esp32/comms.cpp):
 * the phone sends one text command per packet to robotHost:robotPort and "hello" every second as a
 * heartbeat; the robot answers each command with text and streams one telemetry JSON per packet.
 *
 * The robot's access point has no internet, so Android would route sockets over mobile data. The
 * socket is therefore bound to the Wi-Fi network: either the one the app requested itself with
 * [connectToRobotAp], or any Wi-Fi network the phone is on.
 */
class RobotLink(
    private val context: Context,
    private val scope: CoroutineScope,
    private val settings: StateFlow<Settings>,
) {
    enum class Status { NO_WIFI, WAITING, CONNECTED, LOST }

    data class State(
        val status: Status = Status.NO_WIFI,
        val appNetwork: Boolean = false,       // bound to the network requested by the app
        val requesting: Boolean = false,       // system Wi-Fi picker is open
        val telemetry: Telemetry? = null,
        val lastTelemetryMs: Long = 0,         // elapsedRealtime of the last telemetry packet
        val lastRxMs: Long = 0,                // of any packet
        val telemetryPackets: Long = 0,
        val measuredHz: Float = 0f,
        val message: String? = null,
    )

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    private val _telemetry = MutableSharedFlow<TimedTelemetry>(extraBufferCapacity = 64)
    val telemetry: SharedFlow<TimedTelemetry> = _telemetry.asSharedFlow()

    /** Text replies (not telemetry, not the heartbeat's "ok hello"), for the console. */
    private val _replies = MutableSharedFlow<String>(extraBufferCapacity = 64)
    val replies: SharedFlow<String> = _replies.asSharedFlow()

    private val cm = context.getSystemService(ConnectivityManager::class.java)
    @Volatile private var wifiNetwork: Network? = null
    @Volatile private var appNetwork: Network? = null
    private var appCallback: ConnectivityManager.NetworkCallback? = null
    private var wifiCallback: ConnectivityManager.NetworkCallback? = null

    private val socketLock = Any()
    @Volatile private var socket: DatagramSocket? = null
    private var socketNetwork: Network? = null
    private var socketBound = false

    @Volatile private var rateOverride: Float? = null
    private var wasConnected = false
    /** The user asked for the robot's AP: rejoin it by itself when it drops (robot restart, brief outage). */
    @Volatile private var wantRobotAp = false
    /** Exact SSID of the robot AP once joined, so a rejoin can skip the picker where Android allows. */
    @Volatile private var robotSsid: String? = null
    private var rejoinJob: Job? = null
    private var lastRobotT = -1L
    private val jobs = mutableListOf<Job>()
    private val rxTimes = ArrayDeque<Long>()

    fun start() {
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) { wifiNetwork = network }
            override fun onLost(network: Network) { if (wifiNetwork == network) wifiNetwork = null }
        }
        runCatching { cm.registerNetworkCallback(req, cb) }.onSuccess { wifiCallback = cb }
        jobs += scope.launch(Dispatchers.IO) { receiveLoop() }
        jobs += scope.launch(Dispatchers.IO) { heartbeatLoop() }
        jobs += scope.launch { watchdog() }
    }

    fun stop() {
        jobs.forEach { it.cancel() }
        wifiCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        appCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        synchronized(socketLock) { socket?.close(); socket = null }
    }

    /**
     * Ask Android to join the robot's access point (SSID starting with ssidPrefix). The system shows
     * a picker; the network then belongs to this app while it runs. Android 10+.
     */
    fun connectToRobotAp() {
        wantRobotAp = true
        rejoinJob?.cancel()
        requestRobotAp()
    }

    private fun requestRobotAp() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            _state.update { it.copy(message = "Android 10 öncesi: telefonun Wi‑Fi ayarlarından robota bağlanın") }
            return
        }
        appCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        appNetwork = null
        val s = settings.value
        val exact = robotSsid?.takeIf { it.startsWith(s.ssidPrefix) }
        val spec = WifiNetworkSpecifier.Builder()
            .apply {
                if (exact != null) setSsid(exact)
                else setSsidPattern(PatternMatcher(s.ssidPrefix, PatternMatcher.PATTERN_PREFIX))
            }
            .setWpa2Passphrase(s.wifiPassword)
            .build()
        val req = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
            .setNetworkSpecifier(spec)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                appNetwork = network
                _state.update { it.copy(requesting = false, message = "Robotun Wi‑Fi ağına bağlanıldı") }
            }
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
                // stays "<unknown ssid>" without location permission: the prefix pattern is used then
                val ssid = (caps.transportInfo as? WifiInfo)?.ssid?.removeSurrounding("\"")
                if (ssid != null && ssid.startsWith(settings.value.ssidPrefix)) robotSsid = ssid
            }
            override fun onLost(network: Network) {
                if (appNetwork == network) appNetwork = null
                // Android does not rejoin a network an app requested: ask again by itself.
                if (wantRobotAp && appCallback === this) {
                    _state.update { it.copy(message = "Robotun Wi‑Fi ağı kayboldu, yeniden bağlanılıyor…") }
                    rejoinJob?.cancel()
                    rejoinJob = scope.launch {
                        delay(1500)   // a restarting robot needs ~1-2 s to bring its AP back
                        if (wantRobotAp && appNetwork == null) requestRobotAp()
                    }
                } else {
                    _state.update { it.copy(message = "Robotun Wi‑Fi ağı kayboldu") }
                }
            }
            override fun onUnavailable() {
                _state.update { it.copy(requesting = false, message = "Robotun ağı bulunamadı veya seçilmedi") }
            }
        }
        appCallback = cb
        _state.update { it.copy(requesting = true, message = null) }
        try {
            cm.requestNetwork(req, cb)
        } catch (e: Exception) {
            _state.update { it.copy(requesting = false, message = "Wi‑Fi isteği başarısız: ${e.message}") }
        }
    }

    fun disconnectAppNetwork() {
        wantRobotAp = false
        rejoinJob?.cancel()
        appCallback?.let { runCatching { cm.unregisterNetworkCallback(it) } }
        appCallback = null
        appNetwork = null
    }

    fun clearMessage() = _state.update { it.copy(message = null) }

    /** Telemetry rate for a test (e.g. 10 Hz for the push-recovery test); null = the setting. */
    fun setRateOverride(hz: Float?) {
        rateOverride = hz
        sendRate()
    }

    private fun sendRate() {
        val hz = rateOverride ?: settings.value.telemetryHz
        send("rate ${"%.1f".format(java.util.Locale.US, hz)}")
    }

    fun send(command: String) {
        scope.launch(Dispatchers.IO) { sendNow(command) }
    }

    private fun sendNow(command: String) {
        val s = settings.value
        val sock = ensureSocket() ?: return
        try {
            val data = command.toByteArray(Charsets.UTF_8)
            sock.send(DatagramPacket(data, data.size, InetAddress.getByName(s.robotHost), s.robotPort))
        } catch (e: Exception) {
            Log.d(TAG, "send failed: ${e.message}")
        }
    }

    /** A socket bound to the current robot network, recreated when that network changes. */
    private fun ensureSocket(): DatagramSocket? = synchronized(socketLock) {
        val net = appNetwork ?: wifiNetwork
        val cur = socket
        if (cur != null && !cur.isClosed && net == socketNetwork && (net == null || socketBound)) return cur
        cur?.close()
        return try {
            val sock = DatagramSocket(null as InetSocketAddress?).apply {
                reuseAddress = true
                bind(InetSocketAddress(0))
                soTimeout = 300
            }
            socketBound = false
            if (net != null) {
                try { net.bindSocket(sock); socketBound = true } catch (e: Exception) { Log.d(TAG, "bindSocket: ${e.message}") }
            }
            socket = sock
            socketNetwork = net
            _state.update { it.copy(appNetwork = net != null && net == appNetwork) }
            sock
        } catch (e: Exception) {
            Log.w(TAG, "socket: ${e.message}")
            socket = null
            null
        }
    }

    private suspend fun receiveLoop() {
        val buf = ByteArray(2048)
        while (scope.isActive) {
            val sock = synchronized(socketLock) { socket }
            if (sock == null || sock.isClosed) { delay(100); continue }
            try {
                val p = DatagramPacket(buf, buf.size)
                sock.receive(p)
                val text = String(p.data, 0, p.length, Charsets.UTF_8)
                onPacket(text)
            } catch (_: SocketTimeoutException) {
            } catch (e: Exception) {
                delay(50)   // socket closed while being replaced
            }
        }
    }

    private fun onPacket(text: String) {
        val now = SystemClock.elapsedRealtime()
        val tel = Telemetry.parse(text)
        if (tel != null) {
            // the robot's clock went back: it restarted (and its AP with it)
            if (lastRobotT >= 0 && tel.t + 2000 < lastRobotT) {
                val why = when (tel.boot) {
                    "brownout" -> "besleme gerilimi düştü (BROWNOUT). Motorlar akım çekince ESP32 resetlendi: güç hattını kontrol edin"
                    "panic" -> "yazılım hatası (panic)"
                    "task_wdt", "int_wdt", "wdt" -> "watchdog (bir döngü takıldı)"
                    "power_on" -> "güç kesilip geldi (ana anahtar, BMS koruması veya gevşek kablo)"
                    "" -> "bilinmiyor"
                    else -> tel.boot
                }
                _state.update { it.copy(message = "Robot yeniden başladı: $why") }
                Log.w(TAG, "robot restarted, reason ${tel.boot}")
            }
            lastRobotT = tel.t
            // The reply to "status" is the same JSON, but command replies end with a newline and the periodic
            // packets do not. Show it in the console and keep it out of the rate and the test recordings.
            if (text.endsWith("\n")) {
                _state.update { it.copy(telemetry = tel, lastTelemetryMs = now, lastRxMs = now) }
                _replies.tryEmit(text.trimEnd())
                return
            }
            synchronized(rxTimes) {
                rxTimes.addLast(now)
                while (rxTimes.isNotEmpty() && now - rxTimes.first() > 5000) rxTimes.removeFirst()
            }
            val hz = synchronized(rxTimes) {
                if (rxTimes.size < 2) 0f else (rxTimes.size - 1) * 1000f / (rxTimes.last() - rxTimes.first()).coerceAtLeast(1)
            }
            _state.update {
                it.copy(
                    telemetry = tel, lastTelemetryMs = now, lastRxMs = now,
                    telemetryPackets = it.telemetryPackets + 1, measuredHz = hz,
                )
            }
            _telemetry.tryEmit(TimedTelemetry(now, tel))
        } else {
            _state.update { it.copy(lastRxMs = now) }
            val t = text.trimEnd()
            if (t != "ok hello" && !t.startsWith("ok rate")) _replies.tryEmit(t)
        }
    }

    private suspend fun heartbeatLoop() {
        while (scope.isActive) {
            sendNow("hello")
            delay(1000)
        }
    }

    private suspend fun watchdog() {
        var lastRate = settings.value.telemetryHz
        while (scope.isActive) {
            delay(250)
            val now = SystemClock.elapsedRealtime()
            val st = _state.value
            val haveNet = appNetwork != null || wifiNetwork != null
            val status = when {
                st.lastRxMs > 0 && now - st.lastRxMs <= 2500 -> Status.CONNECTED
                st.lastRxMs > 0 -> Status.LOST
                haveNet -> Status.WAITING
                else -> Status.NO_WIFI
            }
            if (status != st.status) _state.update { it.copy(status = status) }
            val connected = status == Status.CONNECTED
            if (connected && !wasConnected) sendRate()   // (re)connected: ask for our telemetry rate
            wasConnected = connected
            val hz = settings.value.telemetryHz
            if (hz != lastRate) { lastRate = hz; if (rateOverride == null) sendRate() }
        }
    }

    companion object { private const val TAG = "RobotLink" }
}
