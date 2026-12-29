package com.lgmagic.pointer

import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.view.View
import android.widget.Button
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

    private var isDaemonRunning = false
    private var latestDevices: List<HidrawDeviceItem> = emptyList()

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

        val seekListener = object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (!fromUser) return
                settings = settings.copy(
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
            settings = settings.copy(alwaysPointer = checked)
            saveAndPushSettings()
        }
        swAutoBoot.setOnCheckedChangeListener { _, checked ->
            settings = settings.copy(autoStartOnBoot = checked)
            prefs.save(settings)
        }
        swInvertX.setOnCheckedChangeListener { _, checked ->
            settings = settings.copy(invertX = checked)
            saveAndPushSettings()
        }
        swInvertY.setOnCheckedChangeListener { _, checked ->
            settings = settings.copy(invertY = checked)
            saveAndPushSettings()
        }
        swInvertWheel.setOnCheckedChangeListener { _, checked ->
            settings = settings.copy(invertWheel = checked)
            saveAndPushSettings()
        }
        swSwapAxes.setOnCheckedChangeListener { _, checked ->
            settings = settings.copy(swapAxes = checked)
            saveAndPushSettings()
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

        val currentIdx = paths.indexOf(settings.forcedHidraw).coerceAtLeast(0)

        AlertDialog.Builder(this)
            .setTitle("เลือกอุปกรณ์ /dev/hidraw (${latestDevices.size} รายการ)")
            .setSingleChoiceItems(entries.toTypedArray(), currentIdx) { dialog, which ->
                val chosen = paths[which]
                settings = settings.copy(forcedHidraw = chosen)
                saveAndPushSettings()
                Toast.makeText(this, "เลือกอุปกรณ์: $chosen", Toast.LENGTH_SHORT).show()
                dialog.dismiss()
            }
            .setNegativeButton("ปิด", null)
            .show()
    }

    private fun observeServiceFlows() {
        lifecycleScope.launch {
            MagicPointerService.statusFlow.collectLatest { st ->
                renderStatus(st)
            }
        }
        lifecycleScope.launch {
            MagicPointerService.devicesFlow.collectLatest { list ->
                latestDevices = list
            }
        }
    }

    private fun renderStatus(st: DaemonStatus) {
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
