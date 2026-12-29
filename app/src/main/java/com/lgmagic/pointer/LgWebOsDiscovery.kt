package com.lgmagic.pointer

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.SocketTimeoutException
import java.net.URL

object LgWebOsDiscovery {
    private const val TAG = "LgWebOsDiscovery"
    private const val SSDP_ADDRESS = "239.255.255.250"
    private const val SSDP_PORT = 1900
    private const val SEARCH_TARGET = "urn:lge-com:service:webos-second-screen:1"

    private val FRIENDLY_NAME_REGEX =
        Regex("<friendlyName>([^<]+)</friendlyName>", RegexOption.IGNORE_CASE)
    private val MODEL_NAME_REGEX =
        Regex("<modelName>([^<]+)</modelName>", RegexOption.IGNORE_CASE)

    suspend fun discover(context: Context, timeoutMs: Long = 2600L): List<DiscoveredWebOsTv> =
        withContext(Dispatchers.IO) {
            val found = LinkedHashMap<String, DiscoveredWebOsTv>()
            val wifiManager =
                context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val multicastLock = try {
                wifiManager?.createMulticastLock("lg_webos_ssdp")?.apply {
                    setReferenceCounted(false)
                    acquire()
                }
            } catch (e: Exception) {
                Log.w(TAG, "MulticastLock unavailable (continuing anyway): ${e.message}")
                null
            }

            try {
                val request = buildString {
                    append("M-SEARCH * HTTP/1.1\r\n")
                    append("HOST: $SSDP_ADDRESS:$SSDP_PORT\r\n")
                    append("MAN: \"ssdp:discover\"\r\n")
                    append("MX: 2\r\n")
                    append("ST: $SEARCH_TARGET\r\n")
                    append("\r\n")
                }.toByteArray(Charsets.UTF_8)

                val group = InetAddress.getByName(SSDP_ADDRESS)
                val sendPacket = DatagramPacket(request, request.size, group, SSDP_PORT)

                DatagramSocket().use { socket ->
                    socket.broadcast = true
                    socket.soTimeout = 400
                    val deadline = System.currentTimeMillis() + timeoutMs
                    var sentCount = 0
                    var nextSendMs = 0L
                    val buf = ByteArray(4096)

                    while (System.currentTimeMillis() < deadline) {
                        val now = System.currentTimeMillis()
                        if (sentCount < 2 && now >= nextSendMs) {
                            try {
                                socket.send(sendPacket)
                            } catch (e: Exception) {
                                Log.w(TAG, "SSDP send error: ${e.message}")
                            }
                            sentCount++
                            nextSendMs = now + 400L
                        }

                        val remaining = (deadline - System.currentTimeMillis()).toInt()
                        if (remaining <= 0) break
                        socket.soTimeout = remaining.coerceIn(100, 400)

                        try {
                            val packet = DatagramPacket(buf, buf.size)
                            socket.receive(packet)
                            val ip = packet.address?.hostAddress ?: continue
                            if (found.containsKey(ip)) continue

                            val response = String(packet.data, 0, packet.length, Charsets.UTF_8)
                            val location = parseHeader(response, "LOCATION")
                            val details = location?.let { fetchDeviceDetails(it) }
                            val tv = DiscoveredWebOsTv(
                                ip = ip,
                                name = details?.first?.ifBlank { "LG webOS TV" } ?: "LG webOS TV",
                                model = details?.second.orEmpty()
                            )
                            found[ip] = tv
                            Log.i(TAG, "Discovered LG TV: ${tv.name} (${tv.model}) at ${tv.ip}")
                        } catch (_: SocketTimeoutException) {
                            // Continue loop until deadline
                        } catch (e: Exception) {
                            Log.w(TAG, "SSDP receive error: ${e.message}")
                        }
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "SSDP discovery failed: ${e.message}")
            } finally {
                try {
                    if (multicastLock?.isHeld == true) {
                        multicastLock.release()
                    }
                } catch (_: Exception) {
                }
            }

            found.values.toList()
        }

    private fun parseHeader(rawResponse: String, headerName: String): String? {
        val prefix = "$headerName:"
        for (line in rawResponse.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.startsWith(prefix, ignoreCase = true)) {
                return trimmed.substring(prefix.length).trim().ifBlank { null }
            }
        }
        return null
    }

    private fun fetchDeviceDetails(locationUrl: String): Pair<String, String>? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(locationUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 1500
                readTimeout = 1500
                requestMethod = "GET"
            }
            if (conn.responseCode !in 200..299) return null
            val body = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use {
                it.readText()
            }
            val friendly = FRIENDLY_NAME_REGEX.find(body)?.groupValues?.get(1)?.trim().orEmpty()
            val model = MODEL_NAME_REGEX.find(body)?.groupValues?.get(1)?.trim().orEmpty()
            friendly to model
        } catch (e: Exception) {
            Log.d(TAG, "Failed fetching SSDP XML from $locationUrl: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }
}
