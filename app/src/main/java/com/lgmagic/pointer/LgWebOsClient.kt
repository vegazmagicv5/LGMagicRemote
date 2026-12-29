package com.lgmagic.pointer

import android.annotation.SuppressLint
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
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
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

class LgWebOsClient(
    private val onCredentialsUpdated: (ip: String, clientKey: String, useTls: Boolean) -> Unit,
    private val onMacLearned: (mac: String) -> Unit,
    private val onAutoInputLearned: (inputId: String) -> Unit = {}
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val httpClient: OkHttpClient = buildLanOkHttpClient()

    private val reqCounter = AtomicInteger(1)
    private val sessionSeq = AtomicLong(0L)
    private val pendingRequests = ConcurrentHashMap<String, CompletableDeferred<JSONObject>>()
    private val connectMutex = Mutex()
    private val pointerMutex = Mutex()
    private val autoReconnectEnabled = AtomicBoolean(false)
    private val reconnectAttempts = AtomicInteger(0)

    private val pendingMoveDx = AtomicInteger(0)
    private val pendingMoveDy = AtomicInteger(0)
    private val moveSignal = Channel<Unit>(Channel.CONFLATED)
    private val pointerSenderJob: Job = scope.launch { runPointerSenderLoop() }

    @Volatile
    private var controlWs: WebSocket? = null

    @Volatile
    private var pointerWs: WebSocket? = null

    @Volatile
    private var currentIp: String = ""

    @Volatile
    private var currentName: String = ""

    @Volatile
    private var currentClientKey: String = ""

    @Volatile
    private var currentUseTls: Boolean = true

    @Volatile
    private var currentPairingMode: WebOsPairingMode = WebOsPairingMode.PIN

    @Volatile
    private var currentReturnInputId: String = "auto"

    @Volatile
    private var currentTvMac: String = ""

    @Volatile
    private var registerRequestId: String = ""

    @Volatile
    private var activeConnectJob: Job? = null

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var connectedDeferred: CompletableDeferred<Boolean>? = null

    private val _statusFlow = MutableStateFlow(WebOsStatus())
    val statusFlow: StateFlow<WebOsStatus> = _statusFlow.asStateFlow()

    fun isConnected(): Boolean =
        _statusFlow.value.state == WebOsConnectionState.CONNECTED && controlWs != null

    fun syncMetadata(
        tvIp: String,
        tvName: String,
        returnInputId: String,
        tvMac: String,
        relayMode: Boolean
    ) {
        val current = _statusFlow.value
        val nextState = if (tvIp.isBlank()) {
            WebOsConnectionState.UNCONFIGURED
        } else if (current.state == WebOsConnectionState.UNCONFIGURED) {
            WebOsConnectionState.DISCONNECTED
        } else {
            current.state
        }
        _statusFlow.value = current.copy(
            state = nextState,
            tvIp = tvIp,
            tvName = tvName,
            returnInputId = returnInputId.ifBlank { "auto" },
            tvMac = tvMac,
            relayMode = relayMode
        )
    }

    fun setRelayModeFlag(enabled: Boolean) {
        _statusFlow.value = _statusFlow.value.copy(relayMode = enabled)
    }

    fun setLastError(message: String) {
        _statusFlow.value = _statusFlow.value.copy(lastError = message)
    }

    fun connect(
        ip: String,
        tvName: String,
        clientKey: String,
        useTlsPreferred: Boolean,
        pairingMode: WebOsPairingMode,
        returnInputId: String,
        tvMac: String,
        forceRepair: Boolean = false
    ) {
        val trimmedIp = ip.trim()
        if (trimmedIp.isBlank()) {
            disconnect(clearError = false)
            _statusFlow.value = WebOsStatus(state = WebOsConnectionState.UNCONFIGURED)
            return
        }

        val effectiveKey = if (forceRepair) "" else clientKey.trim()
        autoReconnectEnabled.set(effectiveKey.isNotBlank())
        reconnectJob?.cancel()
        activeConnectJob?.cancel()

        // Create deferred synchronously so awaitConnected() never observes a stale completed deferred
        val overallDef = CompletableDeferred<Boolean>()
        connectedDeferred = overallDef

        activeConnectJob = scope.launch {
            var succeeded = false
            try {
                connectMutex.withLock {
                    closeSocketsOnly()
                    currentIp = trimmedIp
                    currentName = tvName.ifBlank { "LG webOS TV" }
                    currentClientKey = effectiveKey
                    currentUseTls = useTlsPreferred
                    currentPairingMode = pairingMode
                    currentReturnInputId = returnInputId.ifBlank { "auto" }
                    currentTvMac = tvMac

                    _statusFlow.value = _statusFlow.value.copy(
                        state = WebOsConnectionState.CONNECTING,
                        tvIp = trimmedIp,
                        tvName = currentName,
                        returnInputId = currentReturnInputId,
                        tvMac = currentTvMac,
                        pointerReady = false,
                        lastError = ""
                    )

                    val schemes = if (useTlsPreferred) listOf(true, false) else listOf(false, true)
                    var lastErr = "เชื่อมต่อทีวี LG ($trimmedIp) ไม่สำเร็จ"

                    for (tryTls in schemes) {
                        val result = attemptOpenAndRegister(trimmedIp, tryTls, effectiveKey, pairingMode, overallDef)
                        if (result.first) {
                            currentUseTls = tryTls
                            succeeded = true
                            return@withLock
                        }
                        lastErr = result.second
                        // Do not fall back to ws:// if the TV explicitly rejected pairing/key
                        if (lastErr.contains("ปฏิเสธ") || lastErr.contains("403") || lastErr.contains("rejected", ignoreCase = true)) {
                            autoReconnectEnabled.set(false)
                            break
                        }
                    }

                    _statusFlow.value = _statusFlow.value.copy(
                        state = WebOsConnectionState.ERROR,
                        pointerReady = false,
                        lastError = lastErr
                    )
                    if (autoReconnectEnabled.get() && effectiveKey.isNotBlank()) {
                        scheduleAutoReconnect()
                    }
                }
            } finally {
                if (!overallDef.isCompleted && !succeeded) {
                    overallDef.complete(false)
                }
            }
        }
    }

    fun triggerReconnectIfNeeded() {
        if (!autoReconnectEnabled.get()) return
        if (isConnected()) return
        if (activeConnectJob?.isActive == true) return
        val ip = currentIp
        val key = currentClientKey
        if (ip.isBlank() || key.isBlank()) return
        reconnectJob?.cancel()
        Log.i(TAG, "Immediate reconnect triggered for LG webOS TV ($ip)")
        connect(
            ip = ip,
            tvName = currentName,
            clientKey = key,
            useTlsPreferred = currentUseTls,
            pairingMode = WebOsPairingMode.PROMPT,
            returnInputId = currentReturnInputId,
            tvMac = currentTvMac,
            forceRepair = false
        )
    }

    private fun scheduleAutoReconnect() {
        if (!autoReconnectEnabled.get()) return
        val ip = currentIp
        val key = currentClientKey
        if (ip.isBlank() || key.isBlank()) return
        if (isConnected()) return

        reconnectJob?.cancel()
        val attempt = reconnectAttempts.incrementAndGet()
        val delayMs = when {
            attempt <= 1 -> 1200L
            attempt == 2 -> 2500L
            attempt == 3 -> 5000L
            else -> 10000L
        }
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!autoReconnectEnabled.get() || isConnected()) return@launch
            Log.i(TAG, "Auto-reconnecting LG webOS TV ($ip, attempt=$attempt)")
            connect(
                ip = ip,
                tvName = currentName,
                clientKey = key,
                useTlsPreferred = currentUseTls,
                pairingMode = WebOsPairingMode.PROMPT,
                returnInputId = currentReturnInputId,
                tvMac = currentTvMac,
                forceRepair = false
            )
        }
    }

    private suspend fun attemptOpenAndRegister(
        ip: String,
        useTls: Boolean,
        clientKey: String,
        pairingMode: WebOsPairingMode,
        overallDef: CompletableDeferred<Boolean>
    ): Pair<Boolean, String> {
        val url = if (useTls) "wss://$ip:3001/" else "ws://$ip:3000/"
        val sid = sessionSeq.incrementAndGet()
        val opened = CompletableDeferred<Pair<Boolean, String>>()
        val regComplete = CompletableDeferred<Boolean>()

        val req = Request.Builder().url(url).build()
        val listener = object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (sessionSeq.get() != sid) {
                    webSocket.close(1000, "superseded")
                    return
                }
                controlWs = webSocket
                if (!opened.isCompleted) opened.complete(true to "")
                sendRegister(webSocket, clientKey, pairingMode)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (sessionSeq.get() != sid) return
                handleControlMessage(text, useTls, regComplete, overallDef)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (sessionSeq.get() != sid) return
                val detail = t.message ?: response?.message ?: "Connection failed"
                Log.w(TAG, "Control WS failure ($url): $detail")
                if (!opened.isCompleted) opened.complete(false to "ไม่สามารถเชื่อมต่อ $url ($detail)")
                if (!regComplete.isCompleted) regComplete.complete(false)
                if (controlWs === webSocket) {
                    controlWs = null
                    closePointerSocketOnly()
                    failAllPending("WebSocket disconnected")
                    val cur = _statusFlow.value
                    if (cur.state == WebOsConnectionState.CONNECTED ||
                        cur.state == WebOsConnectionState.AWAITING_PIN ||
                        cur.state == WebOsConnectionState.AWAITING_PROMPT
                    ) {
                        _statusFlow.value = cur.copy(
                            state = WebOsConnectionState.DISCONNECTED,
                            pointerReady = false,
                            lastError = "หลุดการเชื่อมต่อทีวี ($detail)"
                        )
                        if (autoReconnectEnabled.get() && currentClientKey.isNotBlank()) {
                            scheduleAutoReconnect()
                        }
                    }
                }
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (sessionSeq.get() != sid) return
                if (!opened.isCompleted) opened.complete(false to "TV closed socket ($code $reason)")
                if (!regComplete.isCompleted) regComplete.complete(false)
                if (controlWs === webSocket) {
                    controlWs = null
                    closePointerSocketOnly()
                    failAllPending("WebSocket closed")
                    val cur = _statusFlow.value
                    if (cur.state != WebOsConnectionState.ERROR &&
                        cur.state != WebOsConnectionState.UNCONFIGURED
                    ) {
                        _statusFlow.value = cur.copy(
                            state = WebOsConnectionState.DISCONNECTED,
                            pointerReady = false
                        )
                        if (autoReconnectEnabled.get() && currentClientKey.isNotBlank()) {
                            scheduleAutoReconnect()
                        }
                    }
                }
            }
        }

        val ws = httpClient.newWebSocket(req, listener)
        val openRes = withTimeoutOrNull(5000L) { opened.await() }
        if (openRes == null || !openRes.first) {
            ws.cancel()
            val err = openRes?.second ?: "หมดเวลาเชื่อมต่อ $url"
            return false to err
        }

        // Socket opened successfully; wait briefly for silent key auth, or keep alive if PIN/PROMPT shown
        val quickReg = withTimeoutOrNull(3500L) { regComplete.await() }
        if (quickReg == true) {
            return true to ""
        }
        val stateNow = _statusFlow.value.state
        if (stateNow == WebOsConnectionState.AWAITING_PIN ||
            stateNow == WebOsConnectionState.AWAITING_PROMPT
        ) {
            // Keep socket open while user enters PIN or clicks Accept on LG TV
            return true to ""
        }
        if (stateNow == WebOsConnectionState.ERROR) {
            return false to _statusFlow.value.lastError.ifBlank { "ทีวีปฏิเสธการจับคู่" }
        }
        // If no error yet and socket still open (e.g. slow TV showing prompt), consider attempt active
        return if (controlWs != null) {
            true to ""
        } else {
            false to "เชื่อมต่อ $url แล้วแต่ไม่ตอบสนอง"
        }
    }

    private fun sendRegister(ws: WebSocket, clientKey: String, pairingMode: WebOsPairingMode) {
        val id = "reg_${reqCounter.getAndIncrement()}"
        registerRequestId = id

        val permissions = JSONArray().apply {
            put("LAUNCH")
            put("LAUNCH_WEBAPP")
            put("APP_TO_APP")
            put("CONTROL_AUDIO")
            put("CONTROL_INPUT_MEDIA_PLAYBACK")
            put("CONTROL_POWER")
            put("READ_INSTALLED_APPS")
            put("CONTROL_DISPLAY")
            put("CONTROL_INPUT_JOYSTICK")
            put("CONTROL_INPUT_MEDIA_RECORDING")
            put("CONTROL_INPUT_TV")
            put("READ_INPUT_DEVICE_LIST")
            put("READ_NETWORK_STATE")
            put("READ_TV_CHANNEL_LIST")
            put("WRITE_NOTIFICATION_TOAST")
            put("CONTROL_INPUT_TEXT")
            put("CONTROL_MOUSE_AND_KEYBOARD")
            put("READ_CURRENT_CHANNEL")
            put("READ_RUNNING_APPS")
        }

        // Unsigned manifest (no signed/signatures block) for webOS 26 / 43.xx compatibility
        val manifest = JSONObject().apply {
            put("manifestVersion", 1)
            put("appVersion", "1.1")
            put("permissions", permissions)
        }

        val payload = JSONObject().apply {
            put("forcePairing", false)
            put("pairingType", if (pairingMode == WebOsPairingMode.PIN) "PIN" else "PROMPT")
            if (clientKey.isNotBlank()) {
                put("client-key", clientKey)
            }
            put("manifest", manifest)
        }

        val msg = JSONObject().apply {
            put("type", "register")
            put("id", id)
            put("payload", payload)
        }
        Log.i(TAG, "Sending SSAP register (hasKey=${clientKey.isNotBlank()}, pairing=$pairingMode)")
        ws.send(msg.toString())
    }

    private fun handleControlMessage(
        text: String,
        useTls: Boolean,
        regComplete: CompletableDeferred<Boolean>,
        overallDef: CompletableDeferred<Boolean>
    ) {
        val json = try {
            JSONObject(text)
        } catch (e: Exception) {
            Log.w(TAG, "Malformed SSAP JSON: $text", e)
            return
        }

        val type = json.optString("type")
        val id = json.optString("id")
        val payload = json.optJSONObject("payload")

        when (type) {
            "registered" -> {
                val newKey = payload?.optString("client-key").orEmpty().ifBlank { currentClientKey }
                currentClientKey = newKey
                currentUseTls = useTls
                reconnectAttempts.set(0)
                if (newKey.isNotBlank()) {
                    autoReconnectEnabled.set(true)
                    onCredentialsUpdated(currentIp, newKey, useTls)
                }
                _statusFlow.value = _statusFlow.value.copy(
                    state = WebOsConnectionState.CONNECTED,
                    lastError = ""
                )
                if (!regComplete.isCompleted) regComplete.complete(true)
                if (!overallDef.isCompleted) overallDef.complete(true)
                Log.i(TAG, "LG webOS registered successfully at $currentIp (tls=$useTls)")
                scope.launch {
                    openPointerSocket(forceRefresh = false)
                    learnTvMacAddress()
                    if (!_statusFlow.value.relayMode) {
                        val fgApp = getForegroundAppId()
                        val detected = appIdToInputId(fgApp)
                        if (detected != null) {
                            onAutoInputLearned(detected)
                        }
                    }
                }
            }

            "response" -> {
                if (id == registerRequestId) {
                    val pType = payload?.optString("pairingType").orEmpty()
                    when (pType.uppercase()) {
                        "PIN" -> {
                            _statusFlow.value = _statusFlow.value.copy(
                                state = WebOsConnectionState.AWAITING_PIN,
                                lastError = ""
                            )
                        }
                        "PROMPT" -> {
                            _statusFlow.value = _statusFlow.value.copy(
                                state = WebOsConnectionState.AWAITING_PROMPT,
                                lastError = ""
                            )
                        }
                    }
                }
                pendingRequests.remove(id)?.complete(json)
            }

            "error" -> {
                val errText = json.optString("error").ifBlank {
                    payload?.optString("errorText").orEmpty()
                }.ifBlank { "SSAP error" }
                if (id == registerRequestId) {
                    val hint = if (currentClientKey.isNotBlank()) {
                        "ทีวีปฏิเสธคีย์เดิม ($errText) — กรุณากด \"ใส่ IP / จับคู่ทีวี\" เพื่อจับคู่ใหม่"
                    } else {
                        "จับคู่ไม่สำเร็จ ($errText)"
                    }
                    _statusFlow.value = _statusFlow.value.copy(
                        state = WebOsConnectionState.ERROR,
                        lastError = hint
                    )
                    if (!regComplete.isCompleted) regComplete.complete(false)
                    if (!overallDef.isCompleted) overallDef.complete(false)
                }
                pendingRequests.remove(id)?.complete(json)
            }
        }
    }

    fun submitPin(pin: String) {
        val clean = pin.trim()
        if (clean.isEmpty()) return
        val ws = controlWs ?: return
        val msg = JSONObject().apply {
            put("id", "pin_${reqCounter.getAndIncrement()}")
            put("type", "request")
            put("uri", "ssap://pairing/setPin")
            put("payload", JSONObject().put("pin", clean))
        }
        Log.i(TAG, "Submitting webOS pairing PIN")
        ws.send(msg.toString())
    }

    suspend fun awaitConnected(timeoutMs: Long = 2800L): Boolean {
        if (isConnected()) return true
        val def = connectedDeferred
        if (def != null && !def.isCompleted) {
            return withTimeoutOrNull(timeoutMs) { def.await() } == true && isConnected()
        }
        return false
    }

    suspend fun awaitPointerSocket(timeoutMs: Long = 2500L, forceRefresh: Boolean = false): Boolean {
        if (!forceRefresh && pointerWs != null && _statusFlow.value.pointerReady) return true
        if (!isConnected()) return false
        return withTimeoutOrNull(timeoutMs) { openPointerSocket(forceRefresh) } == true
    }

    private suspend fun openPointerSocket(forceRefresh: Boolean = false): Boolean = pointerMutex.withLock {
        if (!forceRefresh && pointerWs != null && _statusFlow.value.pointerReady) return@withLock true
        if (!isConnected()) return@withLock false
        if (forceRefresh) {
            closePointerSocketOnly()
        }

        val resp = requestJson("ssap://com.webos.service.networkinput/getPointerInputSocket", null, 3500L)
        val socketPath = resp?.optJSONObject("payload")?.optString("socketPath").orEmpty()
        if (socketPath.isBlank()) {
            val err = resp?.optString("error").orEmpty()
            Log.w(TAG, "getPointerInputSocket failed: $err")
            if (err.contains("401")) {
                _statusFlow.value = _statusFlow.value.copy(
                    lastError = "สิทธิ์ควบคุมเมาส์/ปุ่มถูกปฏิเสธ (401) กรุณาลองจับคู่ใหม่"
                )
            }
            return@withLock false
        }

        closePointerSocketOnly()
        val ready = CompletableDeferred<Boolean>()
        val wsRef = httpClient.newWebSocket(
            Request.Builder().url(socketPath).build(),
            object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    pointerWs = webSocket
                    _statusFlow.value = _statusFlow.value.copy(pointerReady = true)
                    if (!ready.isCompleted) ready.complete(true)
                    Log.i(TAG, "Pointer input socket connected")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    Log.w(TAG, "Pointer WS failure: ${t.message}")
                    if (pointerWs === webSocket) {
                        pointerWs = null
                        _statusFlow.value = _statusFlow.value.copy(pointerReady = false)
                    }
                    if (!ready.isCompleted) ready.complete(false)
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    if (pointerWs === webSocket) {
                        pointerWs = null
                        _statusFlow.value = _statusFlow.value.copy(pointerReady = false)
                    }
                    if (!ready.isCompleted) ready.complete(false)
                }
            }
        )
        val ok = withTimeoutOrNull(3000L) { ready.await() } == true
        if (!ok) {
            wsRef.cancel()
        }
        ok
    }

    private suspend fun runPointerSenderLoop() {
        while (scope.isActive) {
            moveSignal.receive()
            while (scope.isActive) {
                if (pendingMoveDx.get() == 0 && pendingMoveDy.get() == 0) break

                if (!isConnected()) {
                    triggerReconnectIfNeeded()
                    pendingMoveDx.set(0)
                    pendingMoveDy.set(0)
                    break
                }

                val ws = pointerWs ?: run {
                    if (openPointerSocket(forceRefresh = false)) pointerWs else null
                }
                if (ws == null) {
                    pendingMoveDx.set(0)
                    pendingMoveDy.set(0)
                    break
                }

                // Coalesce deltas while Wi-Fi send queue is backed up instead of stacking stale frames
                var waits = 0
                while (ws.queueSize() > 512L && waits < 6) {
                    delay(4L)
                    waits++
                }

                val dx = pendingMoveDx.getAndSet(0)
                val dy = pendingMoveDy.getAndSet(0)
                if (dx == 0 && dy == 0) break

                val frame = "type:move\ndx:$dx\ndy:$dy\ndown:0\n\n"
                if (!ws.send(frame)) {
                    closePointerSocketOnly()
                    if (openPointerSocket(forceRefresh = true)) {
                        pointerWs?.send(frame)
                    }
                    break
                }
            }
        }
    }

    private fun flushPendingMoveImmediate() {
        val ws = pointerWs ?: return
        val dx = pendingMoveDx.getAndSet(0)
        val dy = pendingMoveDy.getAndSet(0)
        if (dx != 0 || dy != 0) {
            ws.send("type:move\ndx:$dx\ndy:$dy\ndown:0\n\n")
        }
    }

    private suspend fun learnTvMacAddress() {
        val resp = requestJson("ssap://com.webos.service.connectionmanager/getinfo", null, 3000L)
        val payload = resp?.optJSONObject("payload") ?: return
        val wiredMac = payload.optJSONObject("wiredInfo")?.optString("macAddress").orEmpty()
        val wifiMac = payload.optJSONObject("wifiInfo")?.optString("macAddress").orEmpty()
        val best = wiredMac.ifBlank { wifiMac }.trim()
        if (best.isNotBlank() && isValidMac(best)) {
            Log.i(TAG, "Learned LG TV MAC address: $best")
            _statusFlow.value = _statusFlow.value.copy(tvMac = best)
            onMacLearned(best)
        }
    }

    suspend fun requestJson(
        uri: String,
        payload: JSONObject? = null,
        timeoutMs: Long = 3500L
    ): JSONObject? {
        val ws = controlWs ?: return null
        val id = "req_${reqCounter.getAndIncrement()}"
        val def = CompletableDeferred<JSONObject>()
        pendingRequests[id] = def

        val msg = JSONObject().apply {
            put("id", id)
            put("type", "request")
            put("uri", uri)
            put("payload", payload ?: JSONObject())
        }
        if (!ws.send(msg.toString())) {
            pendingRequests.remove(id)
            return null
        }

        val res = withTimeoutOrNull(timeoutMs) { def.await() }
        if (res == null) {
            pendingRequests.remove(id)
        }
        return res
    }

    private fun fireAndForget(uri: String, payload: JSONObject? = null) {
        val ws = controlWs ?: return
        val msg = JSONObject().apply {
            put("id", "ff_${reqCounter.getAndIncrement()}")
            put("type", "request")
            put("uri", uri)
            put("payload", payload ?: JSONObject())
        }
        ws.send(msg.toString())
    }

    fun sendMove(dx: Int, dy: Int, down: Int = 0) {
        if (dx == 0 && dy == 0) return
        // Drag-move with button down is reserved for future use; keep down=0 coalescing lock-free
        if (down != 0) {
            val ws = pointerWs ?: return
            flushPendingMoveImmediate()
            ws.send("type:move\ndx:$dx\ndy:$dy\ndown:$down\n\n")
            return
        }
        pendingMoveDx.addAndGet(dx)
        pendingMoveDy.addAndGet(dy)
        moveSignal.trySend(Unit)
    }

    fun sendClick() {
        flushPendingMoveImmediate()
        if (!isConnected()) {
            triggerReconnectIfNeeded()
            return
        }
        val ws = pointerWs
        if (ws != null && ws.send("type:click\n\n")) return
        scope.launch {
            if (openPointerSocket(forceRefresh = true)) {
                pointerWs?.send("type:click\n\n")
            }
        }
    }

    fun sendScroll(wheelDelta: Int) {
        if (wheelDelta == 0) return
        if (!isConnected()) {
            triggerReconnectIfNeeded()
            return
        }
        val dy = wheelDelta * 5
        val ws = pointerWs
        if (ws != null && ws.send("type:scroll\ndx:0\ndy:$dy\n\n")) return
        scope.launch {
            if (openPointerSocket(forceRefresh = true)) {
                pointerWs?.send("type:scroll\ndx:0\ndy:$dy\n\n")
            }
        }
    }

    fun sendPointerButton(name: String): Boolean {
        flushPendingMoveImmediate()
        if (!isConnected()) {
            triggerReconnectIfNeeded()
            return false
        }
        val ws = pointerWs
        if (ws != null && ws.send("type:button\nname:$name\n\n")) return true
        scope.launch {
            if (openPointerSocket(forceRefresh = true)) {
                pointerWs?.send("type:button\nname:$name\n\n")
            }
        }
        return false
    }

    fun handleDaemonButton(buttonName: String) {
        val key = buttonName.trim().uppercase()
        when (key) {
            "HOME", "BACK", "UP", "DOWN", "LEFT", "RIGHT",
            "RED", "GREEN", "YELLOW", "BLUE",
            "PLAY", "PAUSE", "MENU", "GUIDE",
            "0", "1", "2", "3", "4", "5", "6", "7", "8", "9" -> {
                if (!sendPointerButton(key) && key == "HOME") {
                    fireAndForget("ssap://system.launcher/launch", JSONObject().put("id", "com.webos.app.home"))
                }
            }
            "WHEEL_OK" -> sendPointerButton("ENTER")
            "SETTINGS" -> sendPointerButton("QMENU")
            "LIST" -> sendPointerButton("INFO")
            "CHANNELS" -> sendPointerButton("GUIDE")
            "FAVORITES" -> {
                if (!sendPointerButton("HOME")) {
                    fireAndForget("ssap://system.launcher/launch", JSONObject().put("id", "com.webos.app.home"))
                }
            }
            "VOL_UP" -> {
                if (!sendPointerButton("VOLUMEUP")) {
                    fireAndForget("ssap://audio/volumeUp")
                }
            }
            "VOL_DOWN" -> {
                if (!sendPointerButton("VOLUMEDOWN")) {
                    fireAndForget("ssap://audio/volumeDown")
                }
            }
            "MUTE" -> sendPointerButton("MUTE")
            "CH_UP" -> sendPointerButton("CHANNELUP")
            "CH_DOWN" -> sendPointerButton("CHANNELDOWN")
            "NETFLIX" -> launchApp("netflix")
            "PRIME" -> launchApp("amazon")
            "DISNEY+" -> launchApp("com.disney.disneyplus-prod")
            "YOUTUBE" -> launchApp("youtube.leanback.v4")
            "SLEEP", "STB_MENU" -> turnOffTv()
        }
    }

    private fun launchApp(appId: String) {
        fireAndForget("ssap://system.launcher/launch", JSONObject().put("id", appId))
    }

    suspend fun openHome() {
        awaitPointerSocket(1800L, forceRefresh = false)
        if (!sendPointerButton("HOME")) {
            awaitPointerSocket(1800L, forceRefresh = true)
            if (!sendPointerButton("HOME")) {
                fireAndForget("ssap://system.launcher/launch", JSONObject().put("id", "com.webos.app.home"))
            }
        }
    }

    suspend fun getForegroundAppId(): String? {
        val resp = requestJson("ssap://com.webos.applicationManager/getForegroundAppInfo", null, 2000L)
        return resp?.optJSONObject("payload")?.optString("appId")?.ifBlank { null }
    }

    suspend fun getExternalInputList(): List<WebOsExternalInput> {
        val resp = requestJson("ssap://tv/getExternalInputList", null, 3500L) ?: return emptyList()
        val arr = resp.optJSONObject("payload")?.optJSONArray("devices") ?: return emptyList()
        val list = mutableListOf<WebOsExternalInput>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isBlank()) continue
            list.add(
                WebOsExternalInput(
                    id = id,
                    label = o.optString("label").ifBlank { id },
                    appId = o.optString("appId"),
                    connected = o.optBoolean("connected", false)
                )
            )
        }
        return list
    }

    suspend fun switchInput(inputId: String) {
        val target = inputId.trim().ifBlank { "HDMI_1" }
        val match = HDMI_INPUT_REGEX.find(target)
        val hdmiNum = match?.groupValues?.get(1)
        val expectedAppId = hdmiNum?.let { "com.webos.app.hdmi$it" }
        val normalizedInputId = hdmiNum?.let { "HDMI_$it" } ?: target

        // Step A: Launch HDMI app directly first so full-screen Home/apps are dismissed reliably
        if (expectedAppId != null) {
            requestJson("ssap://system.launcher/launch", JSONObject().put("id", expectedAppId), 2000L)
        }
        // Step B: Also call switchInput for older webOS firmware compatibility
        requestJson("ssap://tv/switchInput", JSONObject().put("inputId", normalizedInputId), 2000L)

        // Step C: Verify foreground app and retry once if Home animation superseded the switch
        if (expectedAppId != null) {
            delay(350L)
            val fg = getForegroundAppId()
            if (fg != null && !fg.equals(expectedAppId, ignoreCase = true)) {
                Log.i(TAG, "Foreground app is still $fg after switching; retrying launch of $expectedAppId")
                sendPointerButton("EXIT")
                fireAndForget("ssap://system.launcher/launch", JSONObject().put("id", expectedAppId))
            }
        }
    }

    fun turnOffTv() {
        fireAndForget("ssap://system/turnOff")
    }

    fun showToast(message: String) {
        if (message.isBlank()) return
        fireAndForget("ssap://system.notifications/createToast", JSONObject().put("message", message))
    }

    fun disconnect(clearError: Boolean = true) {
        autoReconnectEnabled.set(false)
        reconnectJob?.cancel()
        activeConnectJob?.cancel()
        pendingMoveDx.set(0)
        pendingMoveDy.set(0)
        sessionSeq.incrementAndGet()
        closeSocketsOnly()
        val cur = _statusFlow.value
        _statusFlow.value = cur.copy(
            state = if (cur.tvIp.isBlank()) WebOsConnectionState.UNCONFIGURED else WebOsConnectionState.DISCONNECTED,
            pointerReady = false,
            lastError = if (clearError) "" else cur.lastError
        )
    }

    fun destroy() {
        disconnect(clearError = true)
        pointerSenderJob.cancel()
        scope.cancel()
        httpClient.dispatcher.executorService.shutdown()
        httpClient.connectionPool.evictAll()
    }

    private fun closeSocketsOnly() {
        closePointerSocketOnly()
        val ws = controlWs
        controlWs = null
        ws?.close(1000, "client disconnect")
        failAllPending("Closed")
    }

    private fun closePointerSocketOnly() {
        val pws = pointerWs
        pointerWs = null
        pws?.close(1000, "client disconnect")
        _statusFlow.value = _statusFlow.value.copy(pointerReady = false)
    }

    private fun failAllPending(reason: String) {
        val err = JSONObject().put("type", "error").put("error", reason)
        val keys = pendingRequests.keys.toList()
        for (k in keys) {
            pendingRequests.remove(k)?.complete(err)
        }
    }

    private class TcpNoDelaySocketFactory(
        private val delegate: SocketFactory
    ) : SocketFactory() {
        private fun configure(socket: Socket): Socket {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            return socket
        }

        override fun createSocket(): Socket = configure(delegate.createSocket())
        override fun createSocket(host: String, port: Int): Socket =
            configure(delegate.createSocket(host, port))
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            configure(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress, port: Int): Socket =
            configure(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            configure(delegate.createSocket(address, port, localAddress, localPort))
    }

    private class TcpNoDelaySslSocketFactory(
        private val delegate: SSLSocketFactory
    ) : SSLSocketFactory() {
        private fun configure(socket: Socket): Socket {
            socket.tcpNoDelay = true
            socket.keepAlive = true
            return socket
        }

        override fun getDefaultCipherSuites(): Array<String> = delegate.defaultCipherSuites
        override fun getSupportedCipherSuites(): Array<String> = delegate.supportedCipherSuites
        override fun createSocket(): Socket = configure(delegate.createSocket())
        override fun createSocket(s: Socket, host: String, port: Int, autoClose: Boolean): Socket =
            configure(delegate.createSocket(s, host, port, autoClose))
        override fun createSocket(host: String, port: Int): Socket =
            configure(delegate.createSocket(host, port))
        override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
            configure(delegate.createSocket(host, port, localHost, localPort))
        override fun createSocket(host: InetAddress, port: Int): Socket =
            configure(delegate.createSocket(host, port))
        override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
            configure(delegate.createSocket(address, port, localAddress, localPort))
    }

    companion object {
        private const val TAG = "LgWebOsClient"
        private val HDMI_INPUT_REGEX = Regex("HDMI[_\\s-]?(\\d+)", RegexOption.IGNORE_CASE)
        private val MAC_REGEX = Regex("^([0-9A-Fa-f]{2}[:-]){5}[0-9A-Fa-f]{2}$")

        fun isValidMac(mac: String): Boolean = MAC_REGEX.matches(mac.trim())

        fun appIdToInputId(appId: String?): String? {
            if (appId.isNullOrBlank()) return null
            val m = Regex("^com\\.webos\\.app\\.hdmi(\\d+)$", RegexOption.IGNORE_CASE).find(appId.trim())
            return m?.let { "HDMI_${it.groupValues[1]}" }
        }

        @SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
        private fun buildLanOkHttpClient(): OkHttpClient {
            val trustAll = arrayOf<TrustManager>(object : X509TrustManager {
                override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
                override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
            })
            val sslContext = SSLContext.getInstance("TLS").apply {
                init(null, trustAll, SecureRandom())
            }
            return OkHttpClient.Builder()
                .socketFactory(TcpNoDelaySocketFactory(SocketFactory.getDefault()))
                .sslSocketFactory(
                    TcpNoDelaySslSocketFactory(sslContext.socketFactory),
                    trustAll[0] as X509TrustManager
                )
                .hostnameVerifier { _, _ -> true }
                .connectTimeout(4, TimeUnit.SECONDS)
                .readTimeout(0, TimeUnit.MILLISECONDS)
                .pingInterval(15, TimeUnit.SECONDS)
                .build()
        }

        suspend fun sendWakeOnLan(macAddress: String): Boolean = withContext(Dispatchers.IO) {
            val clean = macAddress.trim()
            if (!isValidMac(clean)) return@withContext false

            val macBytes = clean.split(':', '-')
                .map { it.toInt(16).toByte() }
                .toByteArray()
            val packetBytes = ByteArray(6 + 16 * 6)
            for (i in 0 until 6) packetBytes[i] = 0xFF.toByte()
            for (i in 0 until 16) {
                System.arraycopy(macBytes, 0, packetBytes, 6 + i * 6, 6)
            }

            val targets = LinkedHashSet<InetAddress>()
            targets.add(InetAddress.getByName("255.255.255.255"))
            try {
                val interfaces = NetworkInterface.getNetworkInterfaces()
                while (interfaces != null && interfaces.hasMoreElements()) {
                    val nif = interfaces.nextElement()
                    if (!nif.isUp || nif.isLoopback) continue
                    for (ia in nif.interfaceAddresses) {
                        val bcast = ia.broadcast
                        if (bcast is Inet4Address) {
                            targets.add(bcast)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Unable to enumerate broadcast addresses: ${e.message}")
            }

            try {
                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    repeat(3) { attempt ->
                        for (addr in targets) {
                            try {
                                socket.send(DatagramPacket(packetBytes, packetBytes.size, addr, 9))
                            } catch (e: Exception) {
                                Log.d(TAG, "WoL send to ${addr.hostAddress} failed: ${e.message}")
                            }
                        }
                        if (attempt < 2) delay(100L)
                    }
                }
                Log.i(TAG, "Sent Wake-on-LAN magic packets to $clean via ${targets.size} broadcast targets")
                true
            } catch (e: Exception) {
                Log.w(TAG, "WoL failed: ${e.message}")
                false
            }
        }
    }
}
