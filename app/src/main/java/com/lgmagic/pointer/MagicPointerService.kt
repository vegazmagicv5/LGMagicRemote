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
    private var ipcJob: Job? = null
    private var btAutoConnectJob: Job? = null
    private val btReconnectSignal = Channel<Unit>(Channel.CONFLATED)
    private val forceBtReset = AtomicBoolean(false)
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
                    Log.i(TAG, "Screen turned ON; triggering LG Magic Remote reconnect")
                    triggerBluetoothReconnect(forceReset = false)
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
        createNotificationChannel()
        val filter = IntentFilter().apply {
            addAction(BluetoothAdapter.ACTION_STATE_CHANGED)
            addAction(Intent.ACTION_SCREEN_ON)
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
                pushAllSettings(prefs.load())
                return START_STICKY
            }
        }

        startForegroundCompat("กำลังเชื่อมต่อ LG Magic Remote...")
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
        btAutoConnectJob?.cancel()
        ipcJob?.cancel()
        scope.cancel()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun stopServiceAndDaemon() {
        btAutoConnectJob?.cancel()
        ipcJob?.cancel()
        scope.launch {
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
        try {
            val json = JSONObject(line)
            when (json.optString("type")) {
                "status" -> {
                    _statusFlow.value = DaemonStatus.fromJson(json, rootAvailable)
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
            }
        } catch (e: Exception) {
            Log.w(TAG, "Malformed JSON from daemon: $line", e)
        }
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
        const val EXTRA_CMD = "extra_cmd"

        private val _statusFlow = MutableStateFlow(DaemonStatus())
        val statusFlow: StateFlow<DaemonStatus> = _statusFlow.asStateFlow()

        private val _devicesFlow = MutableStateFlow<List<HidrawDeviceItem>>(emptyList())
        val devicesFlow: StateFlow<List<HidrawDeviceItem>> = _devicesFlow.asStateFlow()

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
    }
}
