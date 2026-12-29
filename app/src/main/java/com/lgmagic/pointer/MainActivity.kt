package com.lgmagic.pointer

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.text.InputType
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.SwitchCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var prefs: PreferencesManager
    private lateinit var settings: PointerSettings

    private lateinit var tvStatusPill: TextView
    private lateinit var tvSubtitle: TextView
    private lateinit var tvConnectionDetails: TextView
    private lateinit var tvErrorBanner: TextView
    private lateinit var tvTelemetry: TextView

    private lateinit var btnToggleService: Button
    private lateinit var btnBluetoothSettings: Button
    private lateinit var btnCalibrate: Button
    private lateinit var btnPickHidraw: Button
    private lateinit var btnRescan: Button

    private lateinit var tvWebOsStatus: TextView
    private lateinit var btnScanWebOs: Button
    private lateinit var btnPairWebOsIp: Button
    private lateinit var btnPickWebOsInput: Button
    private lateinit var btnToggleWebOsMode: Button
    private lateinit var btnWebOsPowerOff: Button
    private lateinit var btnWebOsWake: Button
    private lateinit var swWebOsVolumeAlways: SwitchCompat

    private lateinit var tvSensXLabel: TextView
    private lateinit var seekSensX: SeekBar
    private lateinit var tvSensYLabel: TextView
    private lateinit var seekSensY: SeekBar
    private lateinit var tvShakeLabel: TextView
    private lateinit var seekShake: SeekBar
    private lateinit var tvDeadzoneLabel: TextView
    private lateinit var seekDeadzone: SeekBar

    private lateinit var swAlwaysPointer: SwitchCompat
    private lateinit var swAutoBoot: SwitchCompat
    private lateinit var swInvertX: SwitchCompat
    private lateinit var swInvertY: SwitchCompat
    private lateinit var swInvertWheel: SwitchCompat
    private lateinit var swSwapAxes: SwitchCompat
    private lateinit var btnResetPointerDefaults: Button

    private var isDaemonRunning = false
    private var latestDevices: List<HidrawDeviceItem> = emptyList()
    private var latestDaemonStatus: DaemonStatus = DaemonStatus()
    private var latestWebOsStatus: WebOsStatus = WebOsStatus()
    private var latestWebOsInputs: List<WebOsExternalInput> = emptyList()
    private var pinDialog: AlertDialog? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        prefs = PreferencesManager(this)
        settings = prefs.load()

        bindViews()
        setupControls()
        observeServiceFlows()

        val abiInfo = Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown"
        tvSubtitle.text = "Android ${Build.VERSION.RELEASE} ($abiInfo) • รองรับ LG Magic Remote MR19–MR25+"

        // Auto-start service on app open so user gets immediate status & plug-and-play
        MagicPointerService.start(this)
        btnToggleService.requestFocus()
    }

    override fun onDestroy() {
        pinDialog?.dismiss()
        pinDialog = null
        super.onDestroy()
    }

    private fun bindViews() {
        tvStatusPill = findViewById(R.id.tvStatusPill)
        tvSubtitle = findViewById(R.id.tvSubtitle)
        tvConnectionDetails = findViewById(R.id.tvConnectionDetails)
        tvErrorBanner = findViewById(R.id.tvErrorBanner)
        tvTelemetry = findViewById(R.id.tvTelemetry)

        btnToggleService = findViewById(R.id.btnToggleService)
        btnBluetoothSettings = findViewById(R.id.btnBluetoothSettings)
        btnCalibrate = findViewById(R.id.btnCalibrate)
        btnPickHidraw = findViewById(R.id.btnPickHidraw)
        btnRescan = findViewById(R.id.btnRescan)

        tvWebOsStatus = findViewById(R.id.tvWebOsStatus)
        btnScanWebOs = findViewById(R.id.btnScanWebOs)
        btnPairWebOsIp = findViewById(R.id.btnPairWebOsIp)
        btnPickWebOsInput = findViewById(R.id.btnPickWebOsInput)
        btnToggleWebOsMode = findViewById(R.id.btnToggleWebOsMode)
        btnWebOsPowerOff = findViewById(R.id.btnWebOsPowerOff)
        btnWebOsWake = findViewById(R.id.btnWebOsWake)
        swWebOsVolumeAlways = findViewById(R.id.swWebOsVolumeAlways)

        tvSensXLabel = findViewById(R.id.tvSensXLabel)
        seekSensX = findViewById(R.id.seekSensX)
        tvSensYLabel = findViewById(R.id.tvSensYLabel)
        seekSensY = findViewById(R.id.seekSensY)
        tvShakeLabel = findViewById(R.id.tvShakeLabel)
        seekShake = findViewById(R.id.seekShake)
        tvDeadzoneLabel = findViewById(R.id.tvDeadzoneLabel)
        seekDeadzone = findViewById(R.id.seekDeadzone)

        swAlwaysPointer = findViewById(R.id.swAlwaysPointer)
        swAutoBoot = findViewById(R.id.swAutoBoot)
        swInvertX = findViewById(R.id.swInvertX)
        swInvertY = findViewById(R.id.swInvertY)
        swInvertWheel = findViewById(R.id.swInvertWheel)
        swSwapAxes = findViewById(R.id.swSwapAxes)
        btnResetPointerDefaults = findViewById(R.id.btnResetPointerDefaults)
    }

    private fun setupControls() {
        // Hydrate initial values
        seekSensX.progress = ((settings.sensitivityX - 400) / 100).coerceIn(0, 26)
        seekSensY.progress = ((settings.sensitivityY - 400) / 100).coerceIn(0, 26)
        seekShake.progress = ((settings.shakeThreshold - 100) / 20).coerceIn(0, 20)
        seekDeadzone.progress = settings.deadzoneTenths.coerceIn(0, 50)
        updateSliderLabels()

        swAlwaysPointer.isChecked = settings.alwaysPointer
        swAutoBoot.isChecked = settings.autoStartOnBoot
        swInvertX.isChecked = settings.invertX
        swInvertY.isChecked = settings.invertY
        swInvertWheel.isChecked = settings.invertWheel
        swSwapAxes.isChecked = settings.swapAxes
        swWebOsVolumeAlways.isChecked = settings.webOsVolumeAlways

        btnToggleService.setOnClickListener {
            if (isDaemonRunning) {
                MagicPointerService.stop(this)
                Toast.makeText(this, "หยุดบริการ LG Magic Pointer แล้ว", Toast.LENGTH_SHORT).show()
            } else {
                MagicPointerService.start(this)
                Toast.makeText(this, "กำลังเริ่มบริการ LG Magic Pointer...", Toast.LENGTH_SHORT).show()
            }
        }

        btnBluetoothSettings.setOnClickListener {
            try {
                startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS))
            } catch (_: Exception) {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            }
        }

        btnCalibrate.setOnClickListener {
            MagicPointerService.sendCommand(this, "CMD calibrate")
            Toast.makeText(
                this,
                "วางรีโมทนิ่งๆ บนโต๊ะ 1 วินาที เพื่อปรับศูนย์ Gyro...",
                Toast.LENGTH_SHORT
            ).show()
        }

        btnRescan.setOnClickListener {
            MagicPointerService.sendCommand(this, "CMD rescan")
            MagicPointerService.sendCommand(this, "CMD list_devices")
            Toast.makeText(this, "กำลังสแกนหา LG Magic Remote ใหม่...", Toast.LENGTH_SHORT).show()
        }

        btnPickHidraw.setOnClickListener {
            MagicPointerService.sendCommand(this, "CMD list_devices")
            showHidrawPickerDialog()
        }

        btnScanWebOs.setOnClickListener {
            scanAndPickWebOsTv()
        }

        btnPairWebOsIp.setOnClickListener {
            showManualWebOsIpDialog()
        }

        btnPickWebOsInput.setOnClickListener {
            MagicPointerService.refreshWebOsInputs(this)
            showWebOsInputPickerDialog()
        }

        btnToggleWebOsMode.setOnClickListener {
            MagicPointerService.toggleWebOsMode(this)
        }

        btnWebOsPowerOff.setOnClickListener {
            MagicPointerService.powerOffWebOs(this)
            Toast.makeText(this, "ส่งคำสั่งปิดทีวี LG แล้ว", Toast.LENGTH_SHORT).show()
        }

        btnWebOsWake.setOnClickListener {
            val saved = prefs.load()
            if (saved.webOsTvMac.isBlank()) {
                Toast.makeText(
                    this,
                    "ยังไม่ทราบ MAC ของทีวี — กรุณาเชื่อมต่อทีวีตอนเปิดอยู่ก่อน 1 ครั้ง",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                MagicPointerService.wakeWebOs(this)
                Toast.makeText(this, "กำลังส่ง Wake-on-LAN ไปยัง ${saved.webOsTvMac}...", Toast.LENGTH_SHORT).show()
            }
        }

        swWebOsVolumeAlways.setOnCheckedChangeListener { _, checked ->
            settings = prefs.load().copy(webOsVolumeAlways = checked)
            saveAndPushSettings()
        }

        val seekListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                settings = prefs.load().copy(
                    sensitivityX = 400 + seekSensX.progress * 100,
                    sensitivityY = 400 + seekSensY.progress * 100,
                    shakeThreshold = 100 + seekShake.progress * 20,
                    deadzoneTenths = seekDeadzone.progress
                )
                updateSliderLabels()
                saveAndPushSettings()
            }

            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {}
        }

        seekSensX.setOnSeekBarChangeListener(seekListener)
        seekSensY.setOnSeekBarChangeListener(seekListener)
        seekShake.setOnSeekBarChangeListener(seekListener)
        seekDeadzone.setOnSeekBarChangeListener(seekListener)

        swAlwaysPointer.setOnCheckedChangeListener { _, checked ->
            settings = prefs.load().copy(alwaysPointer = checked)
            saveAndPushSettings()
        }
        swAutoBoot.setOnCheckedChangeListener { _, checked ->
            settings = prefs.load().copy(autoStartOnBoot = checked)
            prefs.save(settings)
        }
        swInvertX.setOnCheckedChangeListener { _, checked ->
            settings = prefs.load().copy(invertX = checked)
            saveAndPushSettings()
        }
        swInvertY.setOnCheckedChangeListener { _, checked ->
            settings = prefs.load().copy(invertY = checked)
            saveAndPushSettings()
        }
        swInvertWheel.setOnCheckedChangeListener { _, checked ->
            settings = prefs.load().copy(invertWheel = checked)
            saveAndPushSettings()
        }
        swSwapAxes.setOnCheckedChangeListener { _, checked ->
            settings = prefs.load().copy(swapAxes = checked)
            saveAndPushSettings()
        }

        btnResetPointerDefaults.setOnClickListener {
            settings = prefs.load().copy(
                sensitivityX = 1500,
                sensitivityY = 1500,
                shakeThreshold = 220,
                deadzoneTenths = 4,
                autoHideSec = 6,
                alwaysPointer = false,
                invertX = false,
                invertY = false,
                invertWheel = false,
                swapAxes = false
            )
            seekSensX.progress = ((settings.sensitivityX - 400) / 100).coerceIn(0, 26)
            seekSensY.progress = ((settings.sensitivityY - 400) / 100).coerceIn(0, 26)
            seekShake.progress = ((settings.shakeThreshold - 100) / 20).coerceIn(0, 20)
            seekDeadzone.progress = settings.deadzoneTenths.coerceIn(0, 50)
            updateSliderLabels()
            swAlwaysPointer.isChecked = false
            swInvertX.isChecked = false
            swInvertY.isChecked = false
            swInvertWheel.isChecked = false
            swSwapAxes.isChecked = false
            saveAndPushSettings()
            Toast.makeText(this, "ตั้งค่าเมาส์แนะนำแบบ webOS แล้ว (1500 / 0.4 / ไม่สลับแกน)", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateSliderLabels() {
        tvSensXLabel.text = "ความเร็วแกน X (ซ้าย-ขวา): ${settings.sensitivityX}"
        tvSensYLabel.text = "ความเร็วแกน Y (ขึ้น-ลง): ${settings.sensitivityY}"
        tvShakeLabel.text = "แรงเขย่าเพื่อเปิดเมาส์: ${settings.shakeThreshold} deg/s"
        tvDeadzoneLabel.text = "กันมือสั่น (Deadzone): ${"%.1f".format(settings.deadzoneTenths / 10.0f)} deg/s"
    }

    private fun saveAndPushSettings() {
        prefs.save(settings)
        MagicPointerService.pushSettings(this)
    }

    private fun showHidrawPickerDialog() {
        val entries = mutableListOf("อัตโนมัติ (แนะนำ - ตรวจจับ 0xFD/0xF9)")
        val paths = mutableListOf("auto")

        latestDevices.forEach { d ->
            val tag = if (d.hasLgReports) " [LG Magic 0xFD]" else ""
            entries.add("${d.path} — ${d.name} (${d.vid}:${d.pid})$tag")
            paths.add(d.path)
        }

        val currentIdx = paths.indexOf(prefs.load().forcedHidraw).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("เลือกอุปกรณ์ /dev/hidraw (${latestDevices.size} รายการ)")
            .setSingleChoiceItems(entries.toTypedArray(), currentIdx) { dialog, which ->
                val chosen = paths[which]
                settings = prefs.load().copy(forcedHidraw = chosen)
                saveAndPushSettings()
                Toast.makeText(this, "เลือกอุปกรณ์: $chosen", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("ปิด", null)
            .show()
    }

    private fun scanAndPickWebOsTv() {
        btnScanWebOs.isEnabled = false
        btnScanWebOs.text = "กำลังค้นหา..."
        Toast.makeText(this, "กำลังค้นหาทีวี LG webOS ในวง LAN/Wi-Fi...", Toast.LENGTH_SHORT).show()

        lifecycleScope.launch {
            val found = LgWebOsDiscovery.discover(this@MainActivity, timeoutMs = 2800L)
            btnScanWebOs.isEnabled = true
            btnScanWebOs.text = "ค้นหาทีวี LG (Wi-Fi)"

            if (found.isEmpty()) {
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("ไม่พบทีวี LG อัตโนมัติ")
                    .setMessage("ตรวจสอบว่ากล่อง X96 และทีวี LG อยู่ในวง Wi-Fi/LAN เดียวกัน และเปิด TV On with Mobile / LG Connect Apps แล้ว")
                    .setPositiveButton("กรอก IP เอง") { _, _ -> showManualWebOsIpDialog() }
                    .setNegativeButton("ปิด", null)
                    .show()
                return@launch
            }

            val labels = found.map { tv ->
                val model = if (tv.model.isNotBlank()) " (${tv.model})" else ""
                "${tv.name}$model — ${tv.ip}"
            } + "กรอก IP เอง..."

            AlertDialog.Builder(this@MainActivity)
                .setTitle("เลือกทีวี LG webOS (${found.size} เครื่อง)")
                .setItems(labels.toTypedArray()) { _, which ->
                    if (which == found.size) {
                        showManualWebOsIpDialog()
                    } else {
                        val tv = found[which]
                        showPairingModePickerDialog(tv.ip, tv.name, forceRepair = false)
                    }
                }
                .setNegativeButton("ยกเลิก", null)
                .show()
        }
    }

    private fun showManualWebOsIpDialog() {
        val saved = prefs.load()
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val input = EditText(this).apply {
            hint = "เช่น 192.168.100.50"
            setText(saved.webOsTvIp)
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
            isSingleLine = true
        }
        container.addView(input)

        val builder = AlertDialog.Builder(this)
            .setTitle("ใส่ IP ทีวี LG webOS")
            .setMessage("ดูได้จาก ตั้งค่าทีวี → เครือข่าย → Wi-Fi / LAN")
            .setView(container)
            .setPositiveButton("ถัดไป (เลือกวิธีจับคู่)") { _, _ ->
                val ip = input.text.toString().trim()
                if (ip.isBlank()) {
                    Toast.makeText(this, "กรุณากรอก IP ของทีวี LG", Toast.LENGTH_SHORT).show()
                } else {
                    showPairingModePickerDialog(ip, saved.webOsTvName.ifBlank { "LG webOS TV" }, forceRepair = true)
                }
            }
            .setNegativeButton("ยกเลิก", null)

        if (saved.webOsTvIp.isNotBlank()) {
            builder.setNeutralButton("ล้างการเชื่อมต่อทีวี") { _, _ ->
                MagicPointerService.connectWebOs(this, ip = "")
                Toast.makeText(this, "ล้างการตั้งค่าทีวี LG แล้ว", Toast.LENGTH_SHORT).show()
            }
        }
        builder.show()
    }

    private fun showPairingModePickerDialog(ip: String, tvName: String, forceRepair: Boolean) {
        val options = arrayOf(
            "จับคู่ด้วยรหัส PIN 8 หลัก (แนะนำ — ใช้ได้กับ webOS รุ่นใหม่)",
            "กดยอมรับบนหน้าจอทีวี (PROMPT)"
        )
        AlertDialog.Builder(this)
            .setTitle("เลือกวิธีจับคู่กับ $tvName ($ip)")
            .setItems(options) { _, which ->
                val mode = if (which == 0) WebOsPairingMode.PIN else WebOsPairingMode.PROMPT
                MagicPointerService.connectWebOs(
                    context = this,
                    ip = ip,
                    name = tvName,
                    pairingMode = mode,
                    forceRepair = forceRepair
                )
                val hint = if (mode == WebOsPairingMode.PIN) {
                    "กำลังเชื่อมต่อไป $ip — รอรหัส PIN บนจอทีวี LG..."
                } else {
                    "กำลังเชื่อมต่อไป $ip — กด Accept/ตกลง บนจอทีวี LG..."
                }
                Toast.makeText(this, hint, Toast.LENGTH_LONG).show()
            }
            .setNegativeButton("ยกเลิก", null)
            .show()
    }

    private fun showPinEntryDialog(tvName: String) {
        if (pinDialog?.isShowing == true) return
        val input = EditText(this).apply {
            hint = "รหัส PIN 8 หลักบนจอทีวี"
            inputType = InputType.TYPE_CLASS_NUMBER
            isSingleLine = true
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
            addView(input)
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle("กรอกรหัส PIN จาก $tvName")
            .setMessage("ดูรหัส PIN ที่แสดงบนหน้าจอทีวี LG แล้วกรอกด้านล่าง")
            .setView(container)
            .setCancelable(false)
            .setPositiveButton("ยืนยัน") { _, _ ->
                val pin = input.text.toString().trim()
                if (pin.isNotBlank()) {
                    MagicPointerService.submitWebOsPin(this, pin)
                    Toast.makeText(this, "กำลังส่งรหัส PIN...", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("ยกเลิก", null)
            .create()
        dialog.setOnDismissListener { pinDialog = null }
        pinDialog = dialog
        dialog.show()
        input.requestFocus()
    }

    private fun showWebOsInputPickerDialog() {
        val ids = mutableListOf("auto")
        val labels = mutableListOf("อัตโนมัติ (จำช่อง HDMI ก่อนสลับออก)")

        val seen = HashSet<String>()
        latestWebOsInputs.forEach { inp ->
            if (inp.id.isNotBlank() && seen.add(inp.id)) {
                val connTag = if (inp.connected) " [เชื่อมต่ออยู่]" else ""
                ids.add(inp.id)
                labels.add("${inp.label} (${inp.id})$connTag")
            }
        }
        listOf("HDMI_1", "HDMI_2", "HDMI_3", "HDMI_4").forEach { fallback ->
            if (seen.add(fallback)) {
                ids.add(fallback)
                labels.add(fallback)
            }
        }

        val current = prefs.load().webOsReturnInputId
        val selected = ids.indexOfFirst { it.equals(current, ignoreCase = true) }.coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("เลือกช่อง HDMI ของกล่อง X96")
            .setSingleChoiceItems(labels.toTypedArray(), selected) { dialog, which ->
                val chosen = ids[which]
                settings = prefs.load().copy(webOsReturnInputId = chosen)
                saveAndPushSettings()
                Toast.makeText(this, "ตั้งช่อง HDMI กลับสู่ X96: $chosen", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("ปิด", null)
            .show()
    }

    private fun observeServiceFlows() {
        lifecycleScope.launch {
            MagicPointerService.statusFlow.collectLatest { st ->
                latestDaemonStatus = st
                renderStatus(st, latestWebOsStatus)
            }
        }
        lifecycleScope.launch {
            MagicPointerService.devicesFlow.collectLatest { list ->
                latestDevices = list
            }
        }
        lifecycleScope.launch {
            MagicPointerService.webOsStatusFlow.collectLatest { ws ->
                latestWebOsStatus = ws
                renderWebOsStatus(ws)
                renderStatus(latestDaemonStatus, ws)
                if (ws.state == WebOsConnectionState.AWAITING_PIN) {
                    showPinEntryDialog(ws.tvName.ifBlank { ws.tvIp })
                } else {
                    pinDialog?.dismiss()
                    pinDialog = null
                }
            }
        }
        lifecycleScope.launch {
            MagicPointerService.webOsInputsFlow.collectLatest { inputs ->
                latestWebOsInputs = inputs
            }
        }
    }

    private fun renderWebOsStatus(ws: WebOsStatus) {
        val stateTxt = when (ws.state) {
            WebOsConnectionState.UNCONFIGURED -> "ยังไม่ตั้งค่า"
            WebOsConnectionState.DISCONNECTED -> "ยังไม่เชื่อมต่อ (${ws.tvIp})"
            WebOsConnectionState.CONNECTING -> "กำลังเชื่อมต่อ ${ws.tvIp}..."
            WebOsConnectionState.AWAITING_PROMPT -> "รอยืนยัน (Accept) บนจอทีวี LG..."
            WebOsConnectionState.AWAITING_PIN -> "รอกรอกรหัส PIN จากจอทีวี LG..."
            WebOsConnectionState.CONNECTED -> {
                val ptr = if (ws.pointerReady) "Pointer พร้อม" else "กำลังเปิด Pointer"
                "เชื่อมต่อแล้ว: ${ws.tvName.ifBlank { "LG TV" }} (${ws.tvIp}) • $ptr"
            }
            WebOsConnectionState.ERROR -> "ผิดพลาด (${ws.tvIp})"
        }
        val modeTxt = if (ws.relayMode) "LG webOS TV" else "X96 Android TV"
        val retTxt = if (ws.returnInputId.equals("auto", ignoreCase = true)) {
            val remembered = prefs.load().webOsLastAutoInputId
            if (remembered.isNotBlank()) "อัตโนมัติ ($remembered)" else "อัตโนมัติ"
        } else {
            ws.returnInputId
        }
        val macTxt = ws.tvMac.ifBlank { "ยังไม่ทราบ" }

        tvWebOsStatus.text = buildString {
            append("ทีวี LG: ").append(stateTxt).append('\n')
            append("โหมดรีโมทตอนนี้: ").append(modeTxt).append("  |  ")
            append("HDMI กลับ X96: ").append(retTxt).append('\n')
            append("MAC (WoL): ").append(macTxt)
            if (ws.lastError.isNotBlank()) {
                append('\n').append("⚠ ").append(ws.lastError)
            }
        }

        btnToggleWebOsMode.text = if (ws.relayMode) {
            "กลับสู่ X96"
        } else {
            "สลับไป LG webOS"
        }
    }

    private fun renderStatus(st: DaemonStatus, ws: WebOsStatus) {
        isDaemonRunning = st.daemonRunning

        btnToggleService.text = if (st.daemonRunning) {
            "หยุดบริการ Magic Pointer"
        } else {
            "เริ่มบริการ Magic Pointer"
        }

        when {
            !st.rootAvailable && st.error.isNotBlank() -> {
                tvStatusPill.text = "● ไม่มีสิทธิ์ Root"
                tvStatusPill.setTextColor(ContextCompat.getColor(this, R.color.status_red))
            }
            ws.relayMode || st.relayMode -> {
                tvStatusPill.text = "● โหมดทีวี LG webOS"
                tvStatusPill.setTextColor(ContextCompat.getColor(this, R.color.accent_cyan))
            }
            st.daemonRunning && st.connected -> {
                val modeTxt = if (st.pointerMode) "โหมดเมาส์ ON" else "โหมดปุ่มกด (เขย่าเพื่อเปิดเมาส์)"
                tvStatusPill.text = "● เชื่อมต่อแล้ว • $modeTxt"
                tvStatusPill.setTextColor(ContextCompat.getColor(this, R.color.status_green))
            }
            st.daemonRunning -> {
                tvStatusPill.text = "● รอเชื่อมต่อรีโมท Bluetooth..."
                tvStatusPill.setTextColor(ContextCompat.getColor(this, R.color.status_amber))
            }
            else -> {
                tvStatusPill.text = "● บริการหยุดทำงาน"
                tvStatusPill.setTextColor(ContextCompat.getColor(this, R.color.text_secondary))
            }
        }

        val rootTxt = if (st.rootAvailable) "พร้อมใช้งาน (su OK)" else "ไม่พบสิทธิ์ Root"
        val uinputTxt = if (st.uinputOk) "พร้อม (/dev/uinput)" else "ยังไม่พร้อม"
        val remoteTxt = if (st.connected) {
            "${st.deviceName} (${st.hidrawPath}, ${st.vendorId}:${st.productId})"
        } else {
            "ยังไม่ได้เชื่อมต่อ (จับคู่ผ่านตั้งค่า Bluetooth ก่อน)"
        }
        val calTxt = if (st.scdLoaded) "SCD จากรีโมท (แม่นยำสูง)" else "ค่ามาตรฐาน (Auto-Bias)"

        tvConnectionDetails.text = buildString {
            append("Root: ").append(rootTxt).append('\n')
            append("Virtual Mouse: ").append(uinputTxt).append('\n')
            append("รีโมท: ").append(remoteTxt).append('\n')
            append("แบตเตอรี่: ").append(if (st.connected) "${st.battery}%" else "-").append("  |  ")
            append("Calibration: ").append(calTxt)
        }

        if (st.error.isNotBlank()) {
            tvErrorBanner.visibility = View.VISIBLE
            tvErrorBanner.text = "⚠ ${st.error}"
        } else {
            tvErrorBanner.visibility = View.GONE
        }

        tvTelemetry.text = buildString {
            append("Packets: ${st.packets}   |   Omega: ${"%.1f".format(st.omegaDps)} deg/s\n")
            append("Gyro : X=${st.gyroX}, Y=${st.gyroY}, Z=${st.gyroZ}\n")
            append("Accel: X=${st.accelX}, Y=${st.accelY}, Z=${st.accelZ}\n")
            append("ปุ่มล่าสุด: ${st.lastButtonName} (${st.lastButton})")
        }
    }
}
