package com.lgmagic.pointer

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.File
import java.io.OutputStreamWriter

data class RootProbeResult(
    val available: Boolean,
    val suPath: String = "",
    val mode: SuMode = SuMode.NONE,
    val buildType: String = Build.TYPE,
    val details: String = ""
)

enum class SuMode {
    NONE,
    DASH_C,      // su -c "<cmd>"
    UID_ZERO_SH, // su 0 sh -c "<cmd>"
    STDIN        // echo "<cmd>" | su
}

class RootDaemonManager(private val context: Context) {

    @Volatile
    private var cachedProbe: RootProbeResult? = null

    fun getDaemonBinaryFile(): File {
        return File(context.applicationInfo.nativeLibraryDir, DAEMON_BINARY_NAME)
    }

    fun probeRoot(): RootProbeResult {
        val candidates = listOf(
            "su",
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/vendor/bin/su",
            "/debug_ramdisk/su",
            "/su/bin/su"
        )

        val tried = mutableListOf<String>()

        for (su in candidates) {
            if (su.startsWith("/") && !File(su).exists()) {
                continue
            }
            // 1) Try `su -c id` (Magisk, SuperSU, KernelSU)
            if (testSuCommand(listOf(su, "-c", "id"))) {
                return RootProbeResult(true, su, SuMode.DASH_C, Build.TYPE, "OK via $su -c").also {
                    cachedProbe = it
                }
            }
            // 2) Try `su 0 sh -c id` (Amlogic / AOSP userdebug su)
            if (testSuCommand(listOf(su, "0", "sh", "-c", "id"))) {
                return RootProbeResult(true, su, SuMode.UID_ZERO_SH, Build.TYPE, "OK via $su 0 sh -c").also {
                    cachedProbe = it
                }
            }
            // 3) Try stdin piping to `su`
            if (testSuStdin(su)) {
                return RootProbeResult(true, su, SuMode.STDIN, Build.TYPE, "OK via $su stdin").also {
                    cachedProbe = it
                }
            }
            tried.add(su)
        }

        val detail = if (tried.isEmpty()) {
            "ไม่พบไฟล์ su ในระบบ (build=${Build.TYPE})"
        } else {
            "พบ ${tried.joinToString()} แต่ไม่ได้รับสิทธิ์ uid=0 (build=${Build.TYPE})"
        }
        // Do not cache negative result so boot-time retries can succeed once su is ready
        cachedProbe = null
        return RootProbeResult(false, "", SuMode.NONE, Build.TYPE, detail)
    }

    fun isRootAvailable(): Boolean = probeRoot().available

    fun startDaemon(settings: PointerSettings): Result<Unit> {
        val probe = cachedProbe ?: probeRoot()
        if (!probe.available) {
            return Result.failure(IllegalStateException(probe.details))
        }

        val bin = getDaemonBinaryFile()
        if (!bin.exists()) {
            return Result.failure(
                IllegalStateException("ไม่พบไฟล์ daemon: ${bin.absolutePath} (ABI: ${Build.SUPPORTED_ABIS.joinToString()})")
            )
        }

        val args = buildDaemonArgs(settings)
        val script = """
            if [ -f /data/local/tmp/lg_magic.pid ]; then
                OLD_PID=$(cat /data/local/tmp/lg_magic.pid 2>/dev/null)
                if [ -n "${'$'}OLD_PID" ]; then
                    kill "${'$'}OLD_PID" 2>/dev/null || true
                    sleep 0.15
                fi
            fi
            chmod 755 "${bin.absolutePath}" 2>/dev/null || true
            nohup "${bin.absolutePath}" $args </dev/null >/data/local/tmp/lg_magic.log 2>&1 &
            exit 0
        """.trimIndent()

        return runAsRoot(probe, script)
    }

    fun stopDaemon() {
        val probe = cachedProbe ?: return
        if (!probe.available) return
        val script = """
            if [ -f /data/local/tmp/lg_magic.pid ]; then
                OLD_PID=$(cat /data/local/tmp/lg_magic.pid 2>/dev/null)
                [ -n "${'$'}OLD_PID" ] && kill "${'$'}OLD_PID" 2>/dev/null || true
                rm -f /data/local/tmp/lg_magic.pid
            fi
            exit 0
        """.trimIndent()
        runAsRoot(probe, script)
    }

    /**
     * Disables Android BLE Local Privacy (RPA) at boot so LGE MR22N always reconnects to the
     * box's fixed Public MAC address instead of timing out on a rotated random address.
     */
    fun ensureBlePrivacyDisabled(): Result<String> {
        val probe = cachedProbe ?: probeRoot()
        if (!probe.available) {
            return Result.failure(IllegalStateException(probe.details))
        }
        val script = """
            CUR=$(getprop bluetooth.core.gap.le.privacy.enabled 2>/dev/null)
            if [ "${'$'}CUR" = "false" ]; then
                echo "ALREADY_FALSE"
                exit 0
            fi
            if grep -qiE 'LGE|0000000F:00003412' /sys/class/hidraw/hidraw*/device/uevent 2>/dev/null; then
                echo "SKIPPED_REMOTE_ACTIVE"
                exit 0
            fi
            setprop bluetooth.core.gap.le.privacy.enabled false 2>/dev/null || true
            NEW=$(getprop bluetooth.core.gap.le.privacy.enabled 2>/dev/null)
            if [ "${'$'}NEW" != "false" ]; then
                echo "SET_FAILED:${'$'}NEW"
                exit 0
            fi
            BT_ON=$(settings get global bluetooth_on 2>/dev/null)
            if [ "${'$'}BT_ON" = "1" ] || dumpsys bluetooth_manager 2>/dev/null | grep -q 'enabled: true'; then
                cmd bluetooth_manager disable >/dev/null 2>&1 || true
                sleep 2
                cmd bluetooth_manager enable >/dev/null 2>&1 || true
                echo "DISABLED_AND_RESTARTED_BT"
            else
                echo "DISABLED_NO_RESTART"
            fi
            exit 0
        """.trimIndent()
        return runAsRootWithOutput(probe, script)
    }

    /**
     * Triggers BluetoothHidHost.connect() as uid=0 for any bonded LG Magic Remote so it
     * automatically reconnects after TV box boot or sleep without opening Bluetooth Settings.
     */
    fun connectBondedLgRemotes(resetIfStuck: Boolean = false): Result<String> {
        val probe = cachedProbe ?: probeRoot()
        if (!probe.available) {
            return Result.failure(IllegalStateException(probe.details))
        }
        val apkPath = context.applicationInfo.sourceDir
        if (apkPath.isNullOrBlank()) {
            return Result.failure(IllegalStateException("APK sourceDir unavailable"))
        }
        val flag = if (resetIfStuck) " --reset-stuck" else ""
        val script = "CLASSPATH=\"$apkPath\" /system/bin/app_process /system/bin com.lgmagic.pointer.RootBtConnector$flag"
        return runAsRootWithOutput(probe, script)
    }

    fun buildAdbLaunchCommand(settings: PointerSettings): String {
        val binPath = getDaemonBinaryFile().absolutePath
        val args = buildDaemonArgs(settings)
        return "adb root && adb shell \"nohup $binPath $args >/dev/null 2>&1 &\""
    }

    private fun buildDaemonArgs(settings: PointerSettings): String = buildString {
        append("--port ").append(IPC_PORT)
        append(" --sens-x ").append(settings.sensitivityX)
        append(" --sens-y ").append(settings.sensitivityY)
        append(" --shake ").append(settings.shakeThreshold)
        if (settings.forcedHidraw.isNotBlank() && settings.forcedHidraw != "auto") {
            append(" --hidraw ").append(sanitizeShellArg(settings.forcedHidraw))
        }
        if (settings.alwaysPointer) {
            append(" --always-pointer")
        }
    }

    private fun testSuCommand(cmd: List<String>): Boolean {
        return try {
            val proc = ProcessBuilder(cmd).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText()
            val code = proc.waitFor()
            code == 0 && out.contains("uid=0")
        } catch (_: Exception) {
            false
        }
    }

    private fun testSuStdin(suPath: String): Boolean {
        return try {
            val proc = ProcessBuilder(suPath).redirectErrorStream(true).start()
            OutputStreamWriter(proc.outputStream).use { w ->
                w.write("id\nexit\n")
                w.flush()
            }
            val out = proc.inputStream.bufferedReader().readText()
            val code = proc.waitFor()
            code == 0 && out.contains("uid=0")
        } catch (_: Exception) {
            false
        }
    }

    private fun runAsRoot(probe: RootProbeResult, script: String): Result<Unit> {
        return runAsRootWithOutput(probe, script).map { }
    }

    private fun runAsRootWithOutput(probe: RootProbeResult, script: String): Result<String> {
        return try {
            val proc = when (probe.mode) {
                SuMode.DASH_C -> ProcessBuilder(probe.suPath, "-c", script)
                    .redirectErrorStream(true).start()
                SuMode.UID_ZERO_SH -> ProcessBuilder(probe.suPath, "0", "sh", "-c", script)
                    .redirectErrorStream(true).start()
                SuMode.STDIN -> ProcessBuilder(probe.suPath)
                    .redirectErrorStream(true).start().also { p ->
                        OutputStreamWriter(p.outputStream).use { w ->
                            w.write(script)
                            w.write("\nexit\n")
                            w.flush()
                        }
                    }
                SuMode.NONE -> return Result.failure(IllegalStateException("No root mode"))
            }
            val output = proc.inputStream.bufferedReader().readText().trim()
            val code = proc.waitFor()
            if (code == 0) {
                Result.success(output)
            } else {
                Result.failure(RuntimeException("su exit=$code: $output"))
            }
        } catch (e: Exception) {
            Log.w(TAG, "runAsRoot failed: ${e.message}")
            Result.failure(e)
        }
    }

    private fun sanitizeShellArg(value: String): String {
        return value.replace(Regex("[^a-zA-Z0-9/_.-]"), "")
    }

    companion object {
        private const val TAG = "RootDaemonManager"
        const val DAEMON_BINARY_NAME = "liblg_magic_daemon.so"
        const val IPC_PORT = 47921
    }
}
