package com.lgmagic.pointer

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Handler
import android.os.Looper
import kotlin.system.exitProcess

/**
 * Standalone helper executed as root (uid=0) via:
 *   CLASSPATH=<apk_path> app_process /system/bin com.lgmagic.pointer.RootBtConnector [--reset-stuck]
 *
 * Running as uid=0 grants BLUETOOTH_CONNECT & BLUETOOTH_PRIVILEGED automatically, allowing us to
 * invoke BluetoothHidHost.connect(device) for bonded LG Magic Remotes on boot or after sleep.
 */
object RootBtConnector {

    private const val PROFILE_HID_HOST = 4
    private const val CONNECTION_POLICY_ALLOWED = 100
    private const val TIMEOUT_MS = 6000L

    @Suppress("DEPRECATION")
    @SuppressLint("PrivateApi", "MissingPermission")
    @JvmStatic
    fun main(args: Array<String>) {
        val resetStuck = args.any { it == "--reset-stuck" }

        try {
            Looper.prepareMainLooper()
        } catch (_: Exception) {
            // Already prepared
        }

        val handler = Handler(Looper.getMainLooper())
        handler.postDelayed({
            println("TIMEOUT")
            exitProcess(2)
        }, TIMEOUT_MS)

        try {
            val initErr = ensureBluetoothFrameworkInitialized()
            val systemContext = obtainSystemContext()
            if (systemContext == null) {
                println("ERR:NO_SYSTEM_CONTEXT")
                exitProcess(1)
            }

            val adapter = obtainBluetoothAdapter(systemContext)
            if (adapter == null) {
                println("ERR:NO_BT_ADAPTER:${initErr ?: "null"}")
                exitProcess(1)
            }

            if (!adapter.isEnabled) {
                println("BT_OFF")
                exitProcess(0)
            }

            val bonded = adapter.bondedDevices ?: emptySet()
            val lgRemotes = bonded.filter { dev -> isLgMagicRemote(dev.name) }
            if (lgRemotes.isEmpty()) {
                println("NO_BONDED_LG_REMOTE")
                exitProcess(0)
            }

            val listener = object : BluetoothProfile.ServiceListener {
                override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                    try {
                        for (device in lgRemotes) {
                            connectSingleRemote(proxy, device, resetStuck)
                        }
                    } catch (t: Throwable) {
                        println("ERR:${t.javaClass.simpleName}:${t.message}")
                    } finally {
                        try {
                            adapter.closeProfileProxy(profile, proxy)
                        } catch (_: Throwable) {
                        }
                        handler.postDelayed({ exitProcess(0) }, 150L)
                    }
                }

                override fun onServiceDisconnected(profile: Int) {
                    // Ignored; process exits right after connect call
                }
            }

            val ok = adapter.getProfileProxy(systemContext, listener, PROFILE_HID_HOST)
            if (!ok) {
                println("ERR:GET_PROFILE_PROXY_FAILED")
                exitProcess(1)
            }

            Looper.loop()
        } catch (t: Throwable) {
            println("ERR:${t.javaClass.simpleName}:${t.message}")
            exitProcess(1)
        }
    }

    @SuppressLint("PrivateApi")
    private fun ensureBluetoothFrameworkInitialized(): String? {
        return try {
            val bfiClass = Class.forName("android.bluetooth.BluetoothFrameworkInitializer")
            val getMgr = bfiClass.getMethod("getBluetoothServiceManager")
            if (getMgr.invoke(null) == null) {
                val bsmClass = Class.forName("android.os.BluetoothServiceManager")
                val bsm = bsmClass.getConstructor().newInstance()
                val setMgr = bfiClass.getMethod("setBluetoothServiceManager", bsmClass)
                setMgr.invoke(null, bsm)
            }
            null
        } catch (t: Throwable) {
            "${t.javaClass.simpleName}:${t.cause?.message ?: t.message}"
        }
    }

    @SuppressLint("PrivateApi")
    private fun obtainSystemContext(): Context? {
        return try {
            val atClass = Class.forName("android.app.ActivityThread")
            val systemMain = atClass.getMethod("systemMain")
            val at = systemMain.invoke(null)
            val getSystemContext = atClass.getMethod("getSystemContext")
            getSystemContext.invoke(at) as? Context
        } catch (_: Throwable) {
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun obtainBluetoothAdapter(context: Context): BluetoothAdapter? {
        val mgr = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        return mgr?.adapter ?: BluetoothAdapter.getDefaultAdapter()
    }

    @SuppressLint("MissingPermission")
    private fun connectSingleRemote(
        hidHostProxy: BluetoothProfile,
        device: BluetoothDevice,
        resetStuck: Boolean
    ) {
        val name = device.name ?: "Unknown"
        val addr = device.address ?: "?"
        val state = try {
            hidHostProxy.getConnectionState(device)
        } catch (_: Throwable) {
            BluetoothProfile.STATE_DISCONNECTED
        }

        if (state == BluetoothProfile.STATE_CONNECTED) {
            println("ALREADY_CONNECTED:$name:$addr")
            return
        }

        ensureConnectionPolicyAllowed(hidHostProxy, device)

        if (state == BluetoothProfile.STATE_CONNECTING) {
            if (!resetStuck) {
                println("STILL_CONNECTING:$name:$addr")
                return
            }
            invokeHiddenBoolean(hidHostProxy, "disconnect", device)
            try {
                Thread.sleep(300L)
            } catch (_: InterruptedException) {
            }
            val started = invokeHiddenBoolean(hidHostProxy, "connect", device)
            println("RESET_CONNECT:$started:$name:$addr")
            return
        }

        val started = invokeHiddenBoolean(hidHostProxy, "connect", device)
        println("CONNECT:$started:$name:$addr")
    }

    private fun ensureConnectionPolicyAllowed(proxy: BluetoothProfile, device: BluetoothDevice) {
        try {
            val m = proxy.javaClass.getMethod(
                "setConnectionPolicy",
                BluetoothDevice::class.java,
                Int::class.javaPrimitiveType
            )
            m.invoke(proxy, device, CONNECTION_POLICY_ALLOWED)
            return
        } catch (_: Throwable) {
        }
        try {
            val m = proxy.javaClass.getMethod(
                "setPriority",
                BluetoothDevice::class.java,
                Int::class.javaPrimitiveType
            )
            m.invoke(proxy, device, CONNECTION_POLICY_ALLOWED)
        } catch (_: Throwable) {
        }
    }

    private fun invokeHiddenBoolean(
        proxy: BluetoothProfile,
        methodName: String,
        device: BluetoothDevice
    ): Boolean {
        return try {
            val m = proxy.javaClass.getMethod(methodName, BluetoothDevice::class.java)
            (m.invoke(proxy, device) as? Boolean) ?: false
        } catch (t: Throwable) {
            println("ERR_INVOKE:$methodName:${t.cause?.message ?: t.message}")
            false
        }
    }

    private fun isLgMagicRemote(name: String?): Boolean {
        if (name.isNullOrBlank()) return false
        val lower = name.lowercase()
        if (lower.contains("lge") || lower.contains("magic")) return true
        return Regex("\\bmr[1-3][0-9]").containsMatchIn(lower)
    }
}
