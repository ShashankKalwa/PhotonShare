package app.photonshare.turbo

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.photonshare.engine.StructuredLogger
import kotlinx.coroutines.suspendCancellableCoroutine
import java.net.Inet4Address
import java.net.NetworkInterface
import kotlin.coroutines.resume

data class LocalHotspotInfo(
    val ssid: String,
    val passphrase: String,
    val hostIp: String
)

/**
 * Manages offline LocalOnlyHotspot creation on Android (QR fallback path for Turbo TCP).
 * Wi-Fi Direct Radar discovery & group ownership now live in [RadarLinkManager].
 */
class LocalLinkManager(private val context: Context) {
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private var hotspotReservation: WifiManager.LocalOnlyHotspotReservation? = null

    @SuppressLint("MissingPermission")
    suspend fun startLocalOnlyHotspot(): Result<LocalHotspotInfo> = suspendCancellableCoroutine { cont ->
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            cont.resume(Result.failure(UnsupportedOperationException("LocalOnlyHotspot requires Android 8+")))
            return@suspendCancellableCoroutine
        }
        try {
            wifiManager.startLocalOnlyHotspot(
                object : WifiManager.LocalOnlyHotspotCallback() {
                    override fun onStarted(reservation: WifiManager.LocalOnlyHotspotReservation) {
                        hotspotReservation = reservation
                        val config = reservation.softApConfiguration
                        val ssid = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            config.wifiSsid?.toString()?.trim('"') ?: "PhotonShare"
                        } else {
                            @Suppress("DEPRECATION")
                            config.ssid ?: "PhotonShare"
                        }
                        val pass = config.passphrase ?: ""
                        val ip = findLocalIpv4() ?: "192.168.43.1"
                        StructuredLogger.log("info", "LocalLink", "LocalOnlyHotspot started")
                        cont.resume(Result.success(LocalHotspotInfo(ssid, pass, ip)))
                    }

                    override fun onStopped() {
                        hotspotReservation = null
                        StructuredLogger.log("info", "LocalLink", "LocalOnlyHotspot stopped")
                    }

                    override fun onFailed(reason: Int) {
                        StructuredLogger.log("error", "LocalLink", "LocalOnlyHotspot failed: $reason")
                        if (cont.isActive) {
                            cont.resume(Result.failure(IllegalStateException("LocalOnlyHotspot failed (code $reason)")))
                        }
                    }
                },
                Handler(Looper.getMainLooper())
            )
        } catch (t: Throwable) {
            if (cont.isActive) cont.resume(Result.failure(t))
        }
        cont.invokeOnCancellation { stopAll() }
    }

    fun stopAll() {
        try {
            hotspotReservation?.close()
        } catch (_: Throwable) {
        }
        hotspotReservation = null
    }

    fun findLocalIpv4(): String? = findLocalIpv4Addresses().firstOrNull()

    fun findLocalIpv4Addresses(): List<String> {
        return try {
            val interfaces = NetworkInterface.getNetworkInterfaces()?.toList() ?: return emptyList()
            // Prefer hotspot / Wi-Fi Direct / WLAN interfaces before falling back to generic RFC 1918 IPv4 (avoids VPN/tun)
            val ordered = interfaces.sortedByDescending { intf ->
                val n = intf.name.lowercase()
                when {
                    n.startsWith("ap") || n.startsWith("swlan") || n.startsWith("softap") -> 3
                    n.startsWith("p2p") -> 2
                    n.startsWith("wlan") -> 1
                    else -> 0
                }
            }
            val found = LinkedHashSet<String>()
            for (intf in ordered) {
                if (!intf.isUp || intf.isLoopback) continue
                for (addr in intf.inetAddresses) {
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (isPrivateIpv4(ip)) {
                            found.add(ip)
                        }
                    }
                }
            }
            found.toList()
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun isPrivateIpv4(ip: String): Boolean {
        val parts = ip.split('.')
        if (parts.size != 4) return false
        val a = parts[0].toIntOrNull() ?: return false
        val b = parts[1].toIntOrNull() ?: return false
        return a == 10 || (a == 192 && b == 168) || (a == 172 && b in 16..31)
    }
}
