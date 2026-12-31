package app.photonshare.turbo

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiNetworkSpecifier
import android.os.Build
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

/**
 * Joins a peer's LocalOnlyHotspot cleanly on Android 10+ using WifiNetworkSpecifier.
 * Returns a Network whose socketFactory routes TCP traffic strictly over the local link
 * (bypassing cellular data without requiring location or manual system settings jumps).
 */
object WifiJoiner {
    data class JoinedLink(
        val network: Network?,
        val release: () -> Unit
    )

    suspend fun joinHotspot(
        context: Context,
        ssid: String,
        passphrase: String,
        timeoutMs: Long = 20_000L
    ): JoinedLink? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return JoinedLink(null) {}
        }
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        return withTimeoutOrNull(timeoutMs) {
            suspendCancellableCoroutine { cont ->
                val spec = WifiNetworkSpecifier.Builder()
                    .setSsid(ssid)
                    .apply { if (passphrase.isNotEmpty()) setWpa2Passphrase(passphrase) }
                    .build()
                val req = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                    .setNetworkSpecifier(spec)
                    .build()
                var released = false
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        if (cont.isActive) {
                            cont.resume(
                                JoinedLink(network) {
                                    if (!released) {
                                        released = true
                                        try { cm.unregisterNetworkCallback(this) } catch (_: Throwable) {}
                                    }
                                }
                            )
                        }
                    }

                    override fun onUnavailable() {
                        if (cont.isActive) cont.resume(null)
                    }
                }
                try {
                    cm.requestNetwork(req, cb)
                } catch (_: Throwable) {
                    if (cont.isActive) cont.resume(null)
                }
                cont.invokeOnCancellation {
                    if (!released) {
                        released = true
                        try { cm.unregisterNetworkCallback(cb) } catch (_: Throwable) {}
                    }
                }
            }
        }
    }
}
