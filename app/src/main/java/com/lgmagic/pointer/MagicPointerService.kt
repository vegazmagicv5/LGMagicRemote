package com.lgmagic.pointer

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean

class MagicPointerService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private lateinit var prefs: PreferencesManager
    private lateinit var rootManager: RootDaemonManager
    private lateinit var webOsClient: LgWebOsClient
    private var webOsStatusJob: Job? = null
    private var ipcJob: Job? = null
    private var btAutoConnectJob: Job? = null
    private val btReconnectSignal = Channel<Unit>(Channel.CONFLATED)
    private val forceBtReset = AtomicBoolean(false)
    private val relayTransitionMutex = Mutex()

    @Volatile
    private var relayTransitionJob: Job? = null

    @Volatile
    private var desiredRelayMode: Boolean = false

    @Volatile
    private var lastTvPowerOffSyncMs: Long = 0L
    private var receiverRegistered = false

    @Volatile
    private var activeWriter: PrintWriter? = null
    private val pendingCommands = LinkedBlockingQueue<String>()

    private val systemEventReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            when (intent.action) {
                BluetoothAdapter.ACTION_STATE_CHANGED -> {
                    val state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR)
                    if (state == BluetoothAdapter.STATE_ON) {
                        Log.i(TAG, "Bluetooth turned ON; triggering LG Magic Remote reconnect")
                        triggerBluetoothReconnect(forceReset = false)
                    }
                }
                Intent.ACTION_SCREEN_ON -> {
                    Log.i(TAG, "Screen turned ON; triggering LG Magic Remote reconnect & TV wake sync")
                    triggerBluetoothReconnect(forceReset = false)
                    scope.launch { handleX96WakeSync() }
                }
                Intent.ACTION_SCREEN_OFF -> {
                    Log.i(TAG, "Screen turned OFF; syncing LG TV power off if on X96 HDMI")
                    scope.launch { handleX96PowerOffSync("ACTION_SCREEN_OFF", isShutdown = false) }
                }
                Intent.ACTION_SHUTDOWN,
                "android.intent.action.QUICKBOOT_POWEROFF" -> {
                    Log.i(TAG, "Device shutting down (${intent.action}); syncing LG TV power off")
                    scope.launch { handleX96PowerOffSync(intent.action ?: "SHUTDOWN", isShutdown = true) }
                }
                BluetoothDevice.ACTION_ACL_DISCONNECTED -> {
                    Log.i(TAG, "ACL disconnected; triggering LG Magic Remote reconnect")
                    triggerBluetoothReconnect(forceReset = false)
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        prefs = PreferencesManager(this)
        rootManager = RootDaemonManager(this)
        webOsClient = LgWebOsClient(
            onCredentialsUpdated = { ip, clientKey, useTls ->
                val cur = prefs.load()
                val updated = cur.copy(
                    webOsEnabled = true,
                    webOsTvIp = ip,
                    webOsClientKey = clientKey,
                    webOsUseTls = useTls
                )
                prefs.save(updated)
                pushAllSettings(updated)
            },
            onMacLearned = { mac ->
                val cur = prefs.load()
                if (cur.webOsTvMac != mac) {
                    prefs.save(cur.copy(webOsTvMac = mac))
                }
            },
            onAutoInputLearned = { detectedInput ->
                val cur = prefs.load()
                if (cur.webOsLastAutoInputId != detectedInput) {
                    prefs.save(cur.copy(webOsLastAutoInputId = detectedInput))
                    Log.i(TAG, "Proactively learned X96 HDMI input: $detectedInput")
                }
            }
        )
        webOsStatusJob = scope.launch {
            webOsClient.statusFlow.collect { ws ->
                _webOsStatusFlow.value = ws
            }
        }
        syncWebOsMetadata(prefs.load(), _statusFlow.value.relayMode)
        createNotificationChannel()
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SHUTDOWN)
            addAction("android.intent.action.QUICKBOOT_POWEROFF")
            addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED)
        }
        ContextCompat.registerReceiver(
            this,
            systemEventReceiver,
            filter,
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
        receiverRegistered = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopServiceAndDaemon()
                return START_NOT_STICKY
            }
            ACTION_COMMAND -> {
                val cmd = intent.getStringExtra(EXTRA_CMD)
                if (!cmd.isNullOrBlank()) {
                    if (cmd.trim().equals("CMD rescan", ignoreCase = true)) {
                        triggerBluetoothReconnect(forceReset = true)
                    }
                    sendCommandAsync(cmd)
                }
                return START_STICKY
            }
            ACTION_PUSH_SETTINGS -> {
                val s = prefs.load()
                pushAllSettings(s)
                syncWebOsMetadata(s, _statusFlow.value.relayMode)
                maybeAutoConnectWebOs(s)
                return START_STICKY
            }
            ACTION_WEBOS_CONNECT -> {
                handleWebOsConnectIntent(intent)
                return START_STICKY
            }
            ACTION_WEBOS_SUBMIT_PIN -> {
                val pin = intent.getStringExtra(EXTRA_PIN).orEmpty()
                if (pin.isNotBlank()) {
                    webOsClient.submitPin(pin)
                }
                return START_STICKY
            }
            ACTION_WEBOS_REFRESH_INPUTS -> {
                scope.launch {
                    val s = prefs.load()
                    if (!webOsClient.isConnected() && s.webOsTvIp.isNotBlank() && s.webOsClientKey.isNotBlank()) {
                        maybeAutoConnectWebOs(s)
                        webOsClient.awaitConnected(2500L)
                    }
                    if (webOsClient.isConnected()) {
                        _webOsInputsFlow.value = webOsClient.getExternalInputList()
                    }
                }
                return START_STICKY
            }
            ACTION_WEBOS_POWER_OFF -> {
                scope.launch {
                    val s = prefs.load()
                    if (!webOsClient.isConnected() && s.webOsTvIp.isNotBlank() && s.webOsClientKey.isNotBlank()) {
                        maybeAutoConnectWebOs(s)
                        webOsClient.awaitConnected(2500L)
                    }
                    if (webOsClient.isConnected()) {
                        webOsClient.turnOffTv()
                        if (_statusFlow.value.relayMode) {
                            sendCommandAsync("SET relay_mode 0")
                            webOsClient.setRelayModeFlag(false)
                        }
                    } else {
                        webOsClient.setLastError("ยังไม่ได้เชื่อมต่อทีวี LG")
                    }
                }
                return START_STICKY
            }
            ACTION_WEBOS_WAKE -> {
                scope.launch {
                    val s = prefs.load()
                    if (s.webOsTvMac.isBlank()) {
                        webOsClient.setLastError("ยังไม่ทราบ MAC ของทีวี (กรุณาเชื่อมต่อทีวีตอนเปิดอยู่ก่อน 1 ครั้ง)")
                    } else {
                        val ok = LgWebOsClient.sendWakeOnLan(s.webOsTvMac)
                        if (!ok) {
                            webOsClient.setLastError("ส่ง Wake-on-LAN ไม่สำเร็จ (${s.webOsTvMac})")
                        }
                    }
                }
                return START_STICKY
            }
            ACTION_WEBOS_TOGGLE_MODE -> {
                val s = prefs.load()
                if (!s.webOsEnabled || s.webOsTvIp.isBlank()) {
                    webOsClient.setLastError("กรุณาตั้งค่าและจับคู่ทีวี LG ก่อนสลับโหมด")
                } else {
                    sendCommandAsync("CMD toggle_relay")
                }
                return START_STICKY
            }
        }

        startForegroundCompat("กำลังเชื่อมต่อ LG Magic Remote...")
        val loaded = prefs.load()
        syncWebOsMetadata(loaded, _statusFlow.value.relayMode)
        maybeAutoConnectWebOs(loaded)
        if (ipcJob == null || ipcJob?.isActive != true) {
            ipcJob = scope.launch { runDaemonSupervisor() }
        } else if (!_statusFlow.value.connected) {
            triggerBluetoothReconnect(forceReset = false)
        }
        return START_STICKY
    }

    override fun onDestroy() {
        if (receiverRegistered) {
            try {
                unregisterReceiver(systemEventReceiver)
            } catch (_: Exception) {
            }
            receiverRegistered = false
        }
        webOsStatusJob?.cancel()
        btAutoConnectJob?.cancel()
        ipcJob?.cancel()
        webOsClient.destroy()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopServiceAndDaemon() {
        btAutoConnectJob?.cancel()
        ipcJob?.cancel()
        scope.launch {
            webOsClient.disconnect()
            sendCommandDirect("CMD quit")
            delay(150)
            rootManager.stopDaemon()
            _statusFlow.value = DaemonStatus(
                daemonRunning = false,
                rootAvailable = _statusFlow.value.rootAvailable
            )
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun triggerBluetoothReconnect(forceReset: Boolean) {
        if (forceReset) {
            forceBtReset.set(true)
        }
        btReconnectSignal.trySend(Unit)
    }

    private suspend fun runBluetoothAutoConnectLoop() {
        var attempt = 0
        var lastAttemptMs = 0L

        val privacyRes = rootManager.ensureBlePrivacyDisabled()
        val privacyStatus = privacyRes.getOrElse { e ->
            Log.w(TAG, "BLE privacy setup failed: ${e.message}")
            ""
        }
        if (privacyRes.isSuccess) {
            Log.i(TAG, "BLE privacy setup: $privacyStatus")
        }
        delay(if (privacyStatus == "DISABLED_AND_RESTARTED_BT") 3000L else 1000L)

        while (scope.isActive) {
            if (_statusFlow.value.connected) {
                attempt = 0
                withTimeoutOrNull(5000L) { btReconnectSignal.receive() }
                continue
            }

            val since = SystemClock.elapsedRealtime() - lastAttemptMs
            if (lastAttemptMs > 0L && since < 2500L) {
                delay(2500L - since)
            }
            if (_statusFlow.value.connected) continue

            val resetStuck = forceBtReset.getAndSet(false) || (attempt > 0 && attempt % 4 == 0)
            lastAttemptMs = SystemClock.elapsedRealtime()
            val res = rootManager.connectBondedLgRemotes(resetIfStuck = resetStuck)
            attempt++

            val output = res.getOrElse { e ->
                Log.w(TAG, "BT auto-connect failed (attempt=$attempt, reset=$resetStuck): ${e.message}")
                ""
            }
            if (res.isSuccess) {
                Log.i(TAG, "BT auto-connect (attempt=$attempt, reset=$resetStuck): $output")
            }

            val waitMs = when {
                output.contains("NO_BONDED_LG_REMOTE") -> 30000L
                output.contains("BT_OFF") -> 5000L
                attempt <= 3 -> 6000L
                else -> 15000L
            }
            withTimeoutOrNull(waitMs) { btReconnectSignal.receive() }
        }
    }

    private suspend fun runDaemonSupervisor() {
        val settings = prefs.load()
        var alreadyRunning = canConnectLoopback()
        var probe = rootManager.probeRoot()

        if (!alreadyRunning && !probe.available) {
            for (retry in 1..9) {
                if (!scope.isActive) return
                if (retry == 1) {
                    updateNotification("กำลังรอสิทธิ์ Root...")
                }
                Log.w(TAG, "Root probe failed at boot, retry $retry/9: ${probe.details}")
                delay(2000L)
                alreadyRunning = canConnectLoopback()
                probe = rootManager.probeRoot()
                if (alreadyRunning || probe.available) break
            }
        }

        val hasRoot = probe.available

        if (!alreadyRunning && !hasRoot) {
            _statusFlow.value = DaemonStatus(
                daemonRunning = false,
                rootAvailable = false,
                error = "${probe.details}\nวิธีแก้: เปิด Root/Magisk หรือรันผ่าน ADB บนคอม:\n${rootManager.buildAdbLaunchCommand(settings)}"
            )
            updateNotification("ไม่พบสิทธิ์ Root (${probe.buildType})")
            return
        }

        _statusFlow.value = DaemonStatus(daemonRunning = alreadyRunning, rootAvailable = hasRoot || alreadyRunning)

        // Launch daemon via su if it isn't already running (e.g. via adb root)
        if (!alreadyRunning) {
            var lastStartErr: String? = null
            var started = false
            for (attempt in 1..3) {
                if (!scope.isActive) return
                val startRes = rootManager.startDaemon(settings)
                delay(400)
                if (startRes.isSuccess || canConnectLoopback()) {
                    started = true
                    break
                }
                lastStartErr = startRes.exceptionOrNull()?.message ?: "ไม่สามารถเริ่ม daemon ได้"
                Log.w(TAG, "Daemon start attempt $attempt/3 failed: $lastStartErr")
                if (attempt < 3) delay(1000L)
            }
            if (!started) {
                _statusFlow.value = DaemonStatus(
                    daemonRunning = false,
                    rootAvailable = true,
                    error = lastStartErr ?: "ไม่สามารถเริ่ม daemon ได้"
                )
                updateNotification("เริ่ม daemon ไม่สำเร็จ")
                return
            }
        }

        if (hasRoot && btAutoConnectJob?.isActive != true) {
            btAutoConnectJob = scope.launch { runBluetoothAutoConnectLoop() }
        }

        while (scope.isActive) {
            var socket: Socket? = null
            try {
                socket = Socket()
                socket.tcpNoDelay = true
                socket.connect(InetSocketAddress("127.0.0.1", RootDaemonManager.IPC_PORT), 1500)
                socket.soTimeout = 5000

                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                val writer = PrintWriter(OutputStreamWriter(socket.getOutputStream()), true)
                activeWriter = writer

                // Sync persisted settings immediately on connect
                sendSettingsToWriter(writer, prefs.load())
                writer.println("CMD list_devices")

                // Flush queued commands
                while (true) {
                    val queued = pendingCommands.poll() ?: break
                    writer.println(queued)
                }

                var lastNotifConnected: Boolean? = null

                while (scope.isActive) {
                    val line = reader.readLine() ?: break
                    handleDaemonJson(line, hasRoot)

                    val st = _statusFlow.value
                    if (lastNotifConnected != st.connected) {
                        val wasConnected = lastNotifConnected == true
                        lastNotifConnected = st.connected
                        if (st.connected) {
                            updateNotification("เชื่อมต่อแล้ว: ${st.deviceName} (แบต ${st.battery}%)")
                        } else {
                            if (wasConnected) {
                                triggerBluetoothReconnect(forceReset = false)
                            }
                            updateNotification("รอการเชื่อมต่อ LG Magic Remote ผ่าน Bluetooth...")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "IPC loop reconnect: ${e.message}")
                activeWriter = null
                _statusFlow.value = _statusFlow.value.copy(
                    daemonRunning = false,
                    connected = false
                )
                delay(1200)
                if (scope.isActive && !canConnectLoopback() && hasRoot) {
                    rootManager.startDaemon(prefs.load())
                    delay(400)
                }
            } finally {
                activeWriter = null
                try {
                    socket?.close()
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun handleDaemonJson(line: String, rootAvailable: Boolean) {
        if (line.startsWith("{\"type\":\"relay_move\"")) {
            val move = parseFastRelayMove(line)
            if (move != null) {
                webOsClient.sendMove(move.first, move.second, 0)
                return
            }
        }
        try {
            val json = JSONObject(line)
            when (json.optString("type")) {
                "status" -> {
                    val st = DaemonStatus.fromJson(json, rootAvailable)
                    _statusFlow.value = st
                    webOsClient.setRelayModeFlag(st.relayMode)
                }
                "devices" -> {
                    val arr = json.optJSONArray("items")
                    val list = mutableListOf<HidrawDeviceItem>()
                    if (arr != null) {
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            list.add(
                                HidrawDeviceItem(
                                    path = o.optString("path"),
                                    name = o.optString("name"),
                                    vid = o.optString("vid"),
                                    pid = o.optString("pid"),
                                    hasLgReports = o.optBoolean("hasLgReports", false),
                                    score = o.optInt("score", 0)
                                )
                            )
                        }
                    }
                    _devicesFlow.value = list
                }
                "relay_mode" -> {
                    val enabled = json.optBoolean("enabled", false)
                    desiredRelayMode = enabled
                    relayTransitionJob?.cancel()
                    relayTransitionJob = scope.launch {
                        relayTransitionMutex.withLock {
                            if (desiredRelayMode == enabled) {
                                handleRelayModeChanged(enabled)
                            }
                        }
                    }
                }
                "relay_move" -> {
                    webOsClient.sendMove(
                        dx = json.optInt("dx", 0),
                        dy = json.optInt("dy", 0),
                        down = json.optInt("down", 0)
                    )
                }
                "relay_click" -> {
                    webOsClient.sendClick()
                }
                "relay_scroll" -> {
                    webOsClient.sendScroll(json.optInt("dy", 0))
                }
                "relay_btn" -> {
                    val name = json.optString("name")
                    if (name.isNotBlank()) {
                        webOsClient.handleDaemonButton(name)
                    }
                }
                "relay_action" -> {
                    if (json.optString("action") == "tv_power_off") {
                        scope.launch { handleTvPowerToggleAction() }
                    }
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "Malformed JSON from daemon: $line", e)
        }
    }

    private fun parseFastRelayMove(line: String): Pair<Int, Int>? {
        val dx = parseIntAfterKey(line, "\"dx\":") ?: return null
        val dy = parseIntAfterKey(line, "\"dy\":") ?: return null
        return Pair(dx, dy)
    }

    private fun parseIntAfterKey(line: String, key: String): Int? {
        val keyIdx = line.indexOf(key)
        if (keyIdx < 0) return null
        var i = keyIdx + key.length
        val len = line.length
        while (i < len && line[i] == ' ') i++
        if (i >= len) return null
        var negative = false
        if (line[i] == '-') {
            negative = true
            i++
        }
        var value = 0
        var hasDigit = false
        while (i < len) {
            val c = line[i]
            if (c < '0' || c > '9') break
            value = value * 10 + (c - '0')
            hasDigit = true
            i++
        }
        if (!hasDigit) return null
        return if (negative) -value else value
    }

    private fun handleWebOsConnectIntent(intent: Intent) {
        val ip = intent.getStringExtra(EXTRA_IP)?.trim().orEmpty()
        val name = intent.getStringExtra(EXTRA_NAME)?.trim().orEmpty()
        val modeName = intent.getStringExtra(EXTRA_PAIRING_MODE).orEmpty()
        val forceRepair = intent.getBooleanExtra(EXTRA_FORCE_REPAIR, false)
        val pairingMode = runCatching { WebOsPairingMode.valueOf(modeName) }
            .getOrDefault(WebOsPairingMode.PIN)

        val cur = prefs.load()
        if (ip.isBlank()) {
            val cleared = cur.copy(
                webOsEnabled = false,
                webOsTvIp = "",
                webOsTvName = "",
                webOsClientKey = "",
                webOsTvMac = "",
                webOsLastAutoInputId = ""
            )
            prefs.save(cleared)
            webOsClient.disconnect(clearError = true)
            syncWebOsMetadata(cleared, false)
            pushAllSettings(cleared)
            sendCommandAsync("SET relay_mode 0")
            return
        }

        val ipChanged = cur.webOsTvIp != ip
        val nextKey = if (forceRepair || ipChanged) "" else cur.webOsClientKey
        val nextMac = if (ipChanged) "" else cur.webOsTvMac
        val updated = cur.copy(
            webOsEnabled = true,
            webOsTvIp = ip,
            webOsTvName = name.ifBlank { if (ipChanged) "LG webOS TV" else cur.webOsTvName.ifBlank { "LG webOS TV" } },
            webOsClientKey = nextKey,
            webOsTvMac = nextMac
        )
        prefs.save(updated)
        syncWebOsMetadata(updated, _statusFlow.value.relayMode)
        pushAllSettings(updated)

        webOsClient.connect(
            ip = updated.webOsTvIp,
            tvName = updated.webOsTvName,
            clientKey = updated.webOsClientKey,
            useTlsPreferred = updated.webOsUseTls,
            pairingMode = pairingMode,
            returnInputId = updated.webOsReturnInputId,
            tvMac = updated.webOsTvMac,
            forceRepair = forceRepair || ipChanged
        )
    }

    private fun syncWebOsMetadata(s: PointerSettings, relayMode: Boolean) {
        webOsClient.syncMetadata(
            tvIp = s.webOsTvIp,
            tvName = s.webOsTvName,
            returnInputId = s.webOsReturnInputId,
            tvMac = s.webOsTvMac,
            relayMode = relayMode
        )
    }

    private fun maybeAutoConnectWebOs(s: PointerSettings) {
        if (!s.webOsEnabled || s.webOsTvIp.isBlank() || s.webOsClientKey.isBlank()) return
        val curState = webOsClient.statusFlow.value.state
        if (curState == WebOsConnectionState.CONNECTED ||
            curState == WebOsConnectionState.CONNECTING ||
            curState == WebOsConnectionState.AWAITING_PIN ||
            curState == WebOsConnectionState.AWAITING_PROMPT
        ) {
            return
        }
        webOsClient.connect(
            ip = s.webOsTvIp,
            tvName = s.webOsTvName,
            clientKey = s.webOsClientKey,
            useTlsPreferred = s.webOsUseTls,
            pairingMode = WebOsPairingMode.PROMPT,
            returnInputId = s.webOsReturnInputId,
            tvMac = s.webOsTvMac,
            forceRepair = false
        )
    }

    private suspend fun ensureWebOsConnected(s: PointerSettings, timeoutMs: Long): Boolean {
        if (webOsClient.isConnected()) return true
        if (s.webOsTvIp.isBlank() || s.webOsClientKey.isBlank()) return false
        maybeAutoConnectWebOs(s)
        webOsClient.triggerReconnectIfNeeded()
        return webOsClient.awaitConnected(timeoutMs)
    }

    private suspend fun handleRelayModeChanged(enabled: Boolean) {
        val s = prefs.load()
        if (enabled) {
            if (!ensureWebOsConnected(s, 3500L)) {
                Log.w(TAG, "Cannot enter webOS relay mode: TV not connected; reverting to X96")
                desiredRelayMode = false
                sendCommandAsync("SET relay_mode 0")
                webOsClient.setRelayModeFlag(false)
                webOsClient.setLastError("ยังไม่เชื่อมต่อทีวี LG — สลับกลับโหมด X96 อัตโนมัติ")
                return
            }

            if (s.webOsReturnInputId.equals("auto", ignoreCase = true)) {
                val fgApp = webOsClient.getForegroundAppId()
                val detected = LgWebOsClient.appIdToInputId(fgApp)
                if (detected != null && detected != s.webOsLastAutoInputId) {
                    prefs.save(s.copy(webOsLastAutoInputId = detected))
                    Log.i(TAG, "Remembered X96 HDMI input before switching: $detected")
                }
            }

            if (desiredRelayMode != true) return
            webOsClient.setRelayModeFlag(true)
            updateNotification("โหมดทีวี LG webOS (${s.webOsTvName.ifBlank { s.webOsTvIp }})")
            webOsClient.openHome()
            webOsClient.showToast("ควบคุมทีวี LG webOS (กดปลั๊กไฟเพื่อกลับ X96)")
            delay(350L)
            if (desiredRelayMode == true) {
                webOsClient.sendMove(2, 0, 0)
            }
        } else {
            webOsClient.setRelayModeFlag(false)
            val st = _statusFlow.value
            updateNotification(
                if (st.connected) "เชื่อมต่อแล้ว: ${st.deviceName} (แบต ${st.battery}%)"
                else "รอการเชื่อมต่อ LG Magic Remote ผ่าน Bluetooth..."
            )
            if (!ensureWebOsConnected(s, 4000L)) {
                Log.w(TAG, "Cannot switch TV input back to X96: webOS TV disconnected")
                return
            }
            val latestPrefs = prefs.load()
            val targetInput = when {
                !latestPrefs.webOsReturnInputId.equals("auto", ignoreCase = true) &&
                    latestPrefs.webOsReturnInputId.isNotBlank() ->
                    latestPrefs.webOsReturnInputId
                latestPrefs.webOsLastAutoInputId.isNotBlank() -> latestPrefs.webOsLastAutoInputId
                else -> {
                    val inputs = webOsClient.getExternalInputList()
                    inputs.firstOrNull { it.connected && it.id.startsWith("HDMI", ignoreCase = true) }?.id
                        ?: "HDMI_1"
                }
            }
            if (desiredRelayMode == false && webOsClient.isConnected()) {
                webOsClient.switchInput(targetInput)
                webOsClient.showToast("กลับสู่กล่อง X96 Android TV ($targetInput)")
            }
        }
    }

    private suspend fun handleTvPowerToggleAction() {
        val s = prefs.load()
        if (webOsClient.isConnected()) {
            webOsClient.turnOffTv()
            if (_statusFlow.value.relayMode) {
                sendCommandAsync("SET relay_mode 0")
                webOsClient.setRelayModeFlag(false)
            }
        } else if (s.webOsTvMac.isNotBlank()) {
            LgWebOsClient.sendWakeOnLan(s.webOsTvMac)
        } else {
            webOsClient.setLastError("ทีวียังไม่เชื่อมต่อและยังไม่ทราบ MAC สำหรับ Wake-on-LAN")
        }
    }

    private suspend fun handleX96PowerOffSync(reason: String, isShutdown: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTvPowerOffSyncMs < 4000L) return

        val s = prefs.load()
        if (!s.webOsEnabled || s.webOsTvIp.isBlank() || s.webOsClientKey.isBlank()) return
        if (_statusFlow.value.relayMode || desiredRelayMode) {
            Log.i(TAG, "Skip TV power off ($reason): currently in webOS relay mode")
            return
        }

        val pm = getSystemService(PowerManager::class.java)
        val wakeLock = runCatching {
            pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LGMagicPointer:TvPowerSync")?.apply {
                setReferenceCounted(false)
                acquire(3500L)
            }
        }.getOrNull()

        try {
            val connected = ensureWebOsConnected(s, if (isShutdown) 1200L else 2500L)
            if (!connected) {
                Log.w(TAG, "Skip TV power off ($reason): LG TV not connected")
                return
            }

            if (!isShutdown) {
                val fg = withTimeoutOrNull(800L) { webOsClient.getForegroundAppId() }
                if (fg != null && !fg.startsWith("com.webos.app.hdmi", ignoreCase = true)) {
                    Log.i(TAG, "Skip TV power off ($reason): LG TV is showing webOS app ($fg)")
                    return
                }
            }

            lastTvPowerOffSyncMs = SystemClock.elapsedRealtime()
            webOsClient.turnOffTv()
            Log.i(TAG, "Sent LG TV turnOff synced with X96 ($reason)")
            // Give the TLS socket time to flush before the SoC enters suspend
            delay(250L)
        } finally {
            runCatching {
                if (wakeLock != null && wakeLock.isHeld) {
                    wakeLock.release()
                }
            }
        }
    }

    private suspend fun handleX96WakeSync() {
        val s = prefs.load()
        if (!s.webOsEnabled || s.webOsTvIp.isBlank()) return

        if (s.webOsTvMac.isNotBlank()) {
            // Brief wait for Wi-Fi/LAN link to come back after X96 resume; WoL is harmless if TV is already ON
            delay(300L)
            LgWebOsClient.sendWakeOnLan(s.webOsTvMac)
            delay(1200L)
            if (!webOsClient.isConnected()) {
                LgWebOsClient.sendWakeOnLan(s.webOsTvMac)
            }
        }
        maybeAutoConnectWebOs(s)
        webOsClient.triggerReconnectIfNeeded()
    }

    private fun canConnectLoopback(): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress("127.0.0.1", RootDaemonManager.IPC_PORT), 300)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun sendSettingsToWriter(writer: PrintWriter, s: PointerSettings) {
        writer.println("SET sensitivity_x ${s.sensitivityX}")
        writer.println("SET sensitivity_y ${s.sensitivityY}")
        writer.println("SET shake_threshold ${s.shakeThreshold}")
        writer.println("SET deadzone ${s.deadzoneTenths / 10.0f}")
        writer.println("SET auto_hide_sec ${s.autoHideSec}")
        writer.println("SET always_pointer ${if (s.alwaysPointer) 1 else 0}")
        writer.println("SET invert_x ${if (s.invertX) 1 else 0}")
        writer.println("SET invert_y ${if (s.invertY) 1 else 0}")
        writer.println("SET invert_wheel ${if (s.invertWheel) 1 else 0}")
        writer.println("SET swap_axes ${if (s.swapAxes) 1 else 0}")
        writer.println("SET webos_enabled ${if (s.webOsEnabled && s.webOsTvIp.isNotBlank()) 1 else 0}")
        writer.println("SET webos_volume_always ${if (s.webOsVolumeAlways) 1 else 0}")
        writer.println("SET hidraw ${s.forcedHidraw}")
    }

    private fun pushAllSettings(s: PointerSettings) {
        scope.launch {
            val w = activeWriter
            if (w != null) {
                sendSettingsToWriter(w, s)
            }
        }
    }

    private fun sendCommandAsync(cmd: String) {
        scope.launch {
            if (!sendCommandDirect(cmd)) {
                pendingCommands.offer(cmd)
            }
        }
    }

    private fun sendCommandDirect(cmd: String): Boolean {
        val w = activeWriter ?: return false
        return try {
            w.println(cmd)
            !w.checkError()
        } catch (_: Exception) {
            false
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                CHANNEL_ID,
                "LG Magic Pointer Service",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "ควบคุมเมาส์ด้วยรีโมท LG Magic Remote บน Android TV"
            }
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(ch)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("LG Magic Pointer")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_launcher_magic)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .build()
    }

    private fun startForegroundCompat(text: String) {
        val notif = buildNotification(text)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.notify(NOTIF_ID, buildNotification(text))
    }

    companion object {
        private const val TAG = "MagicPointerService"
        private const val CHANNEL_ID = "lg_magic_pointer_channel"
        private const val NOTIF_ID = 2026

        const val ACTION_START = "com.lgmagic.pointer.ACTION_START"
        const val ACTION_STOP = "com.lgmagic.pointer.ACTION_STOP"
        const val ACTION_COMMAND = "com.lgmagic.pointer.ACTION_COMMAND"
        const val ACTION_PUSH_SETTINGS = "com.lgmagic.pointer.ACTION_PUSH_SETTINGS"
        const val ACTION_WEBOS_CONNECT = "com.lgmagic.pointer.ACTION_WEBOS_CONNECT"
        const val ACTION_WEBOS_SUBMIT_PIN = "com.lgmagic.pointer.ACTION_WEBOS_SUBMIT_PIN"
        const val ACTION_WEBOS_REFRESH_INPUTS = "com.lgmagic.pointer.ACTION_WEBOS_REFRESH_INPUTS"
        const val ACTION_WEBOS_POWER_OFF = "com.lgmagic.pointer.ACTION_WEBOS_POWER_OFF"
        const val ACTION_WEBOS_WAKE = "com.lgmagic.pointer.ACTION_WEBOS_WAKE"
        const val ACTION_WEBOS_TOGGLE_MODE = "com.lgmagic.pointer.ACTION_WEBOS_TOGGLE_MODE"

        const val EXTRA_CMD = "extra_cmd"
        const val EXTRA_IP = "extra_ip"
        const val EXTRA_NAME = "extra_name"
        const val EXTRA_PAIRING_MODE = "extra_pairing_mode"
        const val EXTRA_FORCE_REPAIR = "extra_force_repair"
        const val EXTRA_PIN = "extra_pin"

        private val _statusFlow = MutableStateFlow(DaemonStatus())
        val statusFlow: StateFlow<DaemonStatus> = _statusFlow.asStateFlow()

        private val _devicesFlow = MutableStateFlow<List<HidrawDeviceItem>>(emptyList())
        val devicesFlow: StateFlow<List<HidrawDeviceItem>> = _devicesFlow.asStateFlow()

        private val _webOsStatusFlow = MutableStateFlow(WebOsStatus())
        val webOsStatusFlow: StateFlow<WebOsStatus> = _webOsStatusFlow.asStateFlow()

        private val _webOsInputsFlow = MutableStateFlow<List<WebOsExternalInput>>(emptyList())
        val webOsInputsFlow: StateFlow<List<WebOsExternalInput>> = _webOsInputsFlow.asStateFlow()

        fun start(context: Context) {
            val intent = Intent(context, MagicPointerService::class.java).setAction(ACTION_START)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            val intent = Intent(context, MagicPointerService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }

        fun sendCommand(context: Context, command: String) {
            val intent = Intent(context, MagicPointerService::class.java)
                .setAction(ACTION_COMMAND)
                .putExtra(EXTRA_CMD, command)
            context.startService(intent)
        }

        fun pushSettings(context: Context) {
            val intent = Intent(context, MagicPointerService::class.java)
                .setAction(ACTION_PUSH_SETTINGS)
            context.startService(intent)
        }

        fun connectWebOs(
            context: Context,
            ip: String,
            name: String = "",
            pairingMode: WebOsPairingMode = WebOsPairingMode.PIN,
            forceRepair: Boolean = false
        ) {
            val intent = Intent(context, MagicPointerService::class.java)
                .setAction(ACTION_WEBOS_CONNECT)
                .putExtra(EXTRA_IP, ip)
                .putExtra(EXTRA_NAME, name)
                .putExtra(EXTRA_PAIRING_MODE, pairingMode.name)
                .putExtra(EXTRA_FORCE_REPAIR, forceRepair)
            context.startService(intent)
        }

        fun submitWebOsPin(context: Context, pin: String) {
            val intent = Intent(context, MagicPointerService::class.java)
                .setAction(ACTION_WEBOS_SUBMIT_PIN)
                .putExtra(EXTRA_PIN, pin)
            context.startService(intent)
        }

        fun refreshWebOsInputs(context: Context) {
            val intent = Intent(context, MagicPointerService::class.java)
                .setAction(ACTION_WEBOS_REFRESH_INPUTS)
            context.startService(intent)
        }

        fun powerOffWebOs(context: Context) {
            val intent = Intent(context, MagicPointerService::class.java)
                .setAction(ACTION_WEBOS_POWER_OFF)
            context.startService(intent)
        }

        fun wakeWebOs(context: Context) {
            val intent = Intent(context, MagicPointerService::class.java)
                .setAction(ACTION_WEBOS_WAKE)
            context.startService(intent)
        }

        fun toggleWebOsMode(context: Context) {
            val intent = Intent(context, MagicPointerService::class.java)
                .setAction(ACTION_WEBOS_TOGGLE_MODE)
            context.startService(intent)
        }
    }
}
