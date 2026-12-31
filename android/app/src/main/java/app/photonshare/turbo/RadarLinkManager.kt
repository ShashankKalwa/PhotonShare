package app.photonshare.turbo

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkInfo
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.net.wifi.WpsInfo
import android.net.wifi.p2p.WifiP2pConfig
import android.net.wifi.p2p.WifiP2pInfo
import android.net.wifi.p2p.WifiP2pManager
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceInfo
import android.net.wifi.p2p.nsd.WifiP2pDnsSdServiceRequest
import android.os.Build
import android.os.Handler
import android.os.Looper
import app.photonshare.engine.StructuredLogger
import app.photonshare.protocol.ProtocolConstants

data class RadarPeer(
    val deviceAddress: String,
    val displayName: String,
    val supports5Ghz: Boolean,
    val port: Int,
    val verifiedService: Boolean,
    val lastSeenMs: Long
)

data class WifiLinkSnapshot(
    val transportLabel: String,
    val bandLabel: String,
    val frequencyMhz: Int,
    val phyLinkMbps: Int,
    val rssiDbm: Int
)

/**
 * ShareMe-style offline Wi-Fi Direct Radar discovery & 5 GHz-preferred link manager.
 *
 * Receiver path: advertises `_photonshare._tcp` via DNS-SD + creates a 5 GHz-preferred
 * Wi-Fi Direct group (Group Owner) when supported, falling back to auto-band seamlessly.
 * Sender path: scans DNS-SD services + raw Wi-Fi Direct peers and connects directly to
 * the chosen peer's Group Owner IP (no QR scan, zero internet).
 */
class RadarLinkManager(private val context: Context) {
    private val appContext = context.applicationContext
    private val wifiManager = appContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
    private val mainHandler = Handler(Looper.getMainLooper())
    private var p2pManager: WifiP2pManager? = null
    private var channel: WifiP2pManager.Channel? = null
    private var serviceInfo: WifiP2pDnsSdServiceInfo? = null
    private var serviceRequest: WifiP2pDnsSdServiceRequest? = null
    private var receiverRegistered = false
    private val peers = LinkedHashMap<String, RadarPeer>()
    private var peerRefreshRunnable: Runnable? = null
    private var activeConnectionListener: ((WifiP2pInfo) -> Unit)? = null
    private var activePeersListener: ((List<RadarPeer>) -> Unit)? = null
    private var activeStateListener: ((String) -> Unit)? = null
    private var lastGroupInfo: WifiP2pInfo? = null
    private var hasNotifiedConnected = false

    val deviceSupports5Ghz: Boolean
        get() = try {
            wifiManager.is5GHzBandSupported
        } catch (_: Throwable) {
            false
        }

    private fun ensureChannel(): Pair<WifiP2pManager, WifiP2pManager.Channel>? {
        val mgr = p2pManager ?: (appContext.getSystemService(Context.WIFI_P2P_SERVICE) as? WifiP2pManager)
            ?: return null
        p2pManager = mgr
        val ch = channel ?: mgr.initialize(appContext, Looper.getMainLooper()) {
            StructuredLogger.log("warn", "Radar", "Wi-Fi Direct channel disconnected")
            activeStateListener?.invoke("Wi-Fi Direct disconnected. Retrying…")
        }
        channel = ch ?: return null
        return mgr to ch
    }

    private val p2pReceiver = object : BroadcastReceiver() {
        @SuppressLint("MissingPermission")
        override fun onReceive(ctx: Context, intent: Intent) {
            val (mgr, ch) = ensureChannel() ?: return
            when (intent.action) {
                WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION -> {
                    val state = intent.getIntExtra(WifiP2pManager.EXTRA_WIFI_STATE, -1)
                    if (state == WifiP2pManager.WIFI_P2P_STATE_DISABLED) {
                        activeStateListener?.invoke("Turn on Wi-Fi to use Radar.")
                    }
                }
                WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION -> {
                    if (activePeersListener != null) {
                        mgr.requestPeers(ch) { list ->
                            val now = System.currentTimeMillis()
                            synchronized(peers) {
                                // Only promote raw peers if they match PhotonShare hint or haven't already been verified via DNS-SD
                                for (dev in list.deviceList) {
                                    val addr = dev.deviceAddress ?: continue
                                    val existing = peers[addr]
                                    if (existing != null && existing.verifiedService) {
                                        peers[addr] = existing.copy(lastSeenMs = now)
                                    } else if (dev.deviceName?.startsWith("PS-") == true ||
                                        dev.deviceName?.contains("PhotonShare", ignoreCase = true) == true
                                    ) {
                                        peers[addr] = RadarPeer(
                                            deviceAddress = addr,
                                            displayName = dev.deviceName.removePrefix("PS-").ifBlank { "Android device" },
                                            supports5Ghz = false,
                                            port = ProtocolConstants.TURBO_TCP_DEFAULT_PORT,
                                            verifiedService = false,
                                            lastSeenMs = now
                                        )
                                    }
                                }
                                pruneStalePeersLocked(now)
                            }
                            emitPeers()
                        }
                    }
                }
                WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION -> {
                    val connected = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        val p2pGroupInfo = intent.getParcelableExtra<WifiP2pInfo>(WifiP2pManager.EXTRA_WIFI_P2P_INFO)
                        p2pGroupInfo?.groupFormed == true
                    } else {
                        @Suppress("DEPRECATION")
                        val netInfo = intent.getParcelableExtra<NetworkInfo>(WifiP2pManager.EXTRA_NETWORK_INFO)
                        netInfo?.isConnected == true
                    }
                    if (connected) {
                        mgr.requestConnectionInfo(ch) { info ->
                            if (info != null && info.groupFormed) {
                                lastGroupInfo = info
                                if (!hasNotifiedConnected) {
                                    hasNotifiedConnected = true
                                    activeConnectionListener?.invoke(info)
                                }
                            }
                        }
                    } else {
                        hasNotifiedConnected = false
                    }
                }
            }
        }
    }

    private fun registerReceiverIfNeeded() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(WifiP2pManager.WIFI_P2P_STATE_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_PEERS_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_CONNECTION_CHANGED_ACTION)
            addAction(WifiP2pManager.WIFI_P2P_THIS_DEVICE_CHANGED_ACTION)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            appContext.registerReceiver(p2pReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            appContext.registerReceiver(p2pReceiver, filter)
        }
        receiverRegistered = true
    }

    /**
     * Starts Receiver visibility on Wi-Fi Direct Radar:
     * 1. Removes any stale group.
     * 2. Creates a 5 GHz-preferred Group Owner group (API 29+); falls back to auto-band.
     * 3. Registers `_photonshare._tcp` DNS-SD service with device name & 5 GHz capability.
     */
    @SuppressLint("MissingPermission")
    fun startReceiverBroadcast(
        deviceLabel: String,
        port: Int = ProtocolConstants.TURBO_TCP_DEFAULT_PORT,
        onStatus: (String) -> Unit,
        onGroupReady: (bandLabel: String, hostIp: String, ssid: String?, passphrase: String?) -> Unit,
        onPeerConnected: (WifiP2pInfo) -> Unit,
        onError: (String) -> Unit
    ) {
        stop()
        val pair = ensureChannel() ?: run {
            onError("Wi-Fi Direct is not supported on this device.")
            return
        }
        val (mgr, ch) = pair
        registerReceiverIfNeeded()
        activeStateListener = onStatus
        activeConnectionListener = onPeerConnected
        hasNotifiedConnected = false

        val cleanName = deviceLabel.replace(Regex("[^A-Za-z0-9 _-]"), "").trim().take(24).ifBlank { "Android" }
        onStatus("Starting Radar beacon…")

        fun registerServiceAndCreateGroup(prefer5Ghz: Boolean) {
            val txt = mapOf(
                "v" to ProtocolConstants.PROTOCOL_VERSION.toString(),
                "n" to cleanName,
                "p" to port.toString(),
                "b5" to if (deviceSupports5Ghz) "1" else "0"
            )
            val svc = WifiP2pDnsSdServiceInfo.newInstance(SERVICE_INSTANCE, SERVICE_TYPE, txt)
            serviceInfo = svc
            mgr.clearLocalServices(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {
                    mgr.addLocalService(ch, svc, object : WifiP2pManager.ActionListener {
                        override fun onSuccess() {
                            StructuredLogger.log("info", "Radar", "DNS-SD beacon active ($cleanName)")
                            createPreferredGroup(mgr, ch, prefer5Ghz, onStatus, onGroupReady, onError)
                        }
                        override fun onFailure(reason: Int) {
                            StructuredLogger.log("warn", "Radar", "DNS-SD addLocalService failed ($reason); continuing with group")
                            createPreferredGroup(mgr, ch, prefer5Ghz, onStatus, onGroupReady, onError)
                        }
                    })
                }
                override fun onFailure(reason: Int) {
                    createPreferredGroup(mgr, ch, prefer5Ghz, onStatus, onGroupReady, onError)
                }
            })
        }

        mgr.removeGroup(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() = registerServiceAndCreateGroup(deviceSupports5Ghz)
            override fun onFailure(reason: Int) = registerServiceAndCreateGroup(deviceSupports5Ghz)
        })
    }

    @SuppressLint("MissingPermission")
    private fun createPreferredGroup(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        prefer5Ghz: Boolean,
        onStatus: (String) -> Unit,
        onGroupReady: (bandLabel: String, hostIp: String, ssid: String?, passphrase: String?) -> Unit,
        onError: (String) -> Unit
    ) {
        val listener = object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                mgr.requestConnectionInfo(ch) { info ->
                    val hostIp = info?.groupOwnerAddress?.hostAddress ?: "192.168.49.1"
                    mgr.requestGroupInfo(ch) { grp ->
                        val band = when {
                            Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && grp != null -> {
                                val freq = grp.frequency
                                when {
                                    freq >= 5925 -> "6 GHz (${freq} MHz)"
                                    freq >= 4900 -> "5 GHz (${freq} MHz)"
                                    freq in 2400..2500 -> "2.4 GHz (${freq} MHz)"
                                    prefer5Ghz -> "5 GHz preferred"
                                    else -> "Wi-Fi Direct"
                                }
                            }
                            prefer5Ghz -> "5 GHz preferred"
                            else -> "Wi-Fi Direct"
                        }
                        onStatus("Visible on Radar · $band")
                        onGroupReady(band, hostIp, grp?.networkName, grp?.passphrase)
                        // Keep P2P discovery active so DNS-SD queries from senders are answered immediately
                        mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
                            override fun onSuccess() {}
                            override fun onFailure(reason: Int) {
                                StructuredLogger.log("warn", "Radar", "Beacon discoverPeers note: $reason")
                            }
                        })
                    }
                }
            }

            override fun onFailure(reason: Int) {
                if (prefer5Ghz) {
                    StructuredLogger.log("warn", "Radar", "5 GHz group failed ($reason); retrying auto-band")
                    createPreferredGroup(mgr, ch, false, onStatus, onGroupReady, onError)
                } else {
                    onError(describeP2pError(reason))
                }
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && prefer5Ghz) {
            try {
                val rng = java.security.SecureRandom()
                val chars = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"
                val ssidSuffix = (1..4).map { chars[rng.nextInt(chars.length)] }.joinToString("")
                val strongPsk = (1..16).map { chars[rng.nextInt(chars.length)] }.joinToString("")
                val cfg = WifiP2pConfig.Builder()
                    .setNetworkName("DIRECT-PS-$ssidSuffix")
                    .setPassphrase(strongPsk)
                    .setGroupOperatingBand(WifiP2pConfig.GROUP_OWNER_BAND_5GHZ)
                    .build()
                mgr.createGroup(ch, cfg, listener)
                return
            } catch (t: Throwable) {
                StructuredLogger.log("warn", "Radar", "5 GHz WifiP2pConfig fallback: ${t.message}")
            }
        }
        mgr.createGroup(ch, listener)
    }

    /**
     * Starts Sender Radar discovery for nearby PhotonShare receivers.
     * Re-polls every 8 s while active so devices that open Receive later appear quickly.
     */
    @SuppressLint("MissingPermission")
    fun startSenderScan(
        onStatus: (String) -> Unit,
        onPeersChanged: (List<RadarPeer>) -> Unit,
        onError: (String) -> Unit
    ) {
        stop()
        val pair = ensureChannel() ?: run {
            onError("Wi-Fi Direct is not supported on this device.")
            return
        }
        val (mgr, ch) = pair
        registerReceiverIfNeeded()
        activeStateListener = onStatus
        activePeersListener = onPeersChanged
        synchronized(peers) { peers.clear() }
        onPeersChanged(emptyList())
        onStatus("Scanning nearby PhotonShare devices…")

        val txtListener = WifiP2pManager.DnsSdTxtRecordListener { fullDomain, record, device ->
            if (!fullDomain.contains("photonshare", ignoreCase = true)) return@DnsSdTxtRecordListener
            val addr = device.deviceAddress ?: return@DnsSdTxtRecordListener
            val now = System.currentTimeMillis()
            val name = record["n"]?.takeIf { it.isNotBlank() }
                ?: device.deviceName?.takeIf { it.isNotBlank() }
                ?: "PhotonShare phone"
            val port = record["p"]?.toIntOrNull()?.takeIf { it in 1..65535 }
                ?: ProtocolConstants.TURBO_TCP_DEFAULT_PORT
            val b5 = record["b5"] == "1"
            synchronized(peers) {
                peers[addr] = RadarPeer(
                    deviceAddress = addr,
                    displayName = name,
                    supports5Ghz = b5,
                    port = port,
                    verifiedService = true,
                    lastSeenMs = now
                )
                pruneStalePeersLocked(now)
            }
            emitPeers()
        }

        val svcListener = WifiP2pManager.DnsSdServiceResponseListener { instanceName, registrationType, device ->
            if (instanceName.startsWith(SERVICE_INSTANCE, ignoreCase = true) ||
                registrationType.contains("photonshare", ignoreCase = true)
            ) {
                val addr = device.deviceAddress ?: return@DnsSdServiceResponseListener
                val now = System.currentTimeMillis()
                synchronized(peers) {
                    val prev = peers[addr]
                    if (prev == null) {
                        peers[addr] = RadarPeer(
                            deviceAddress = addr,
                            displayName = device.deviceName?.ifBlank { "PhotonShare phone" } ?: "PhotonShare phone",
                            supports5Ghz = false,
                            port = ProtocolConstants.TURBO_TCP_DEFAULT_PORT,
                            verifiedService = true,
                            lastSeenMs = now
                        )
                    } else {
                        peers[addr] = prev.copy(lastSeenMs = now, verifiedService = true)
                    }
                    pruneStalePeersLocked(now)
                }
                emitPeers()
            }
        }

        mgr.setDnsSdResponseListeners(ch, svcListener, txtListener)
        val req = WifiP2pDnsSdServiceRequest.newInstance()
        serviceRequest = req
        mgr.clearServiceRequests(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                mgr.addServiceRequest(ch, req, object : WifiP2pManager.ActionListener {
                    override fun onSuccess() {
                        triggerDiscoveryCycle(mgr, ch, onStatus, onError)
                    }
                    override fun onFailure(reason: Int) {
                        StructuredLogger.log("warn", "Radar", "addServiceRequest failed ($reason); falling back to peer scan")
                        triggerPeerOnlyCycle(mgr, ch, onStatus, onError)
                    }
                })
            }
            override fun onFailure(reason: Int) {
                triggerPeerOnlyCycle(mgr, ch, onStatus, onError)
            }
        })
    }

    @SuppressLint("MissingPermission")
    private fun triggerDiscoveryCycle(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        onStatus: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        mgr.discoverServices(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                onStatus("Radar active — tap a nearby device")
            }
            override fun onFailure(reason: Int) {
                StructuredLogger.log("warn", "Radar", "discoverServices failed ($reason)")
                if (reason == WifiP2pManager.P2P_UNSUPPORTED) {
                    onError(describeP2pError(reason))
                    return
                }
                triggerPeerOnlyCycle(mgr, ch, onStatus, onError)
            }
        })
        scheduleNextScan {
            if (activePeersListener != null) {
                triggerDiscoveryCycle(mgr, ch, onStatus, onError)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun triggerPeerOnlyCycle(
        mgr: WifiP2pManager,
        ch: WifiP2pManager.Channel,
        onStatus: (String) -> Unit,
        onError: (String) -> Unit
    ) {
        mgr.discoverPeers(ch, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                onStatus("Radar active — tap a nearby device")
            }
            override fun onFailure(reason: Int) {
                if (reason == WifiP2pManager.P2P_UNSUPPORTED) {
                    onError(describeP2pError(reason))
                } else {
                    onStatus("Waiting for Wi-Fi Direct… (${describeP2pError(reason)})")
                }
            }
        })
    }

    /**
     * Nudges an immediate Wi-Fi Direct DNS-SD discovery burst (throttled to >= 2 s)
     * when optional BLE Radar detects a brand-new nearby PhotonShare device.
     */
    @SuppressLint("MissingPermission")
    fun triggerImmediateDiscoveryBurst() {
        val now = System.currentTimeMillis()
        if (now - lastBurstMs < 2_000L) return
        lastBurstMs = now
        if (activePeersListener == null) return
        val (mgr, ch) = ensureChannel() ?: return
        try {
            mgr.discoverServices(ch, object : WifiP2pManager.ActionListener {
                override fun onSuccess() {}
                override fun onFailure(reason: Int) {
                    try { mgr.discoverPeers(ch, null) } catch (_: Throwable) {}
                }
            })
        } catch (_: Throwable) {
        }
    }

    private var lastBurstMs = 0L

    private fun scheduleNextScan(block: () -> Unit) {
        peerRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = Runnable { block() }
        peerRefreshRunnable = r
        mainHandler.postDelayed(r, SCAN_REFRESH_MS)
    }

    @SuppressLint("MissingPermission")
    fun connectToPeer(
        peer: RadarPeer,
        onConnected: (WifiP2pInfo) -> Unit,
        onError: (String) -> Unit
    ) {
        val (mgr, ch) = ensureChannel() ?: run {
            onError("Wi-Fi Direct unavailable.")
            return
        }
        peerRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        peerRefreshRunnable = null
        activeConnectionListener = onConnected
        hasNotifiedConnected = false

        val cfg = WifiP2pConfig().apply {
            deviceAddress = peer.deviceAddress
            wps.setup = WpsInfo.PBC
            groupOwnerIntent = 0 // Prefer receiver as Group Owner for predictable IP/5 GHz band
        }
        mgr.connect(ch, cfg, object : WifiP2pManager.ActionListener {
            override fun onSuccess() {
                StructuredLogger.log("info", "Radar", "Connecting to peer via Wi-Fi Direct")
            }
            override fun onFailure(reason: Int) {
                onError(describeP2pError(reason))
            }
        })
    }

    /**
     * Reads current Wi-Fi / P2P link metrics so UI clearly distinguishes advertised
     * PHY Mbps & band from measured application-level goodput (MB/s).
     */
    fun readLinkSnapshot(): WifiLinkSnapshot {
        val info: WifiInfo? = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val cm = appContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
                val active: Network? = cm.allNetworks.firstOrNull { n ->
                    val caps = cm.getNetworkCapabilities(n)
                    caps != null && caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                        !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                } ?: cm.activeNetwork
                (active?.let { cm.getNetworkCapabilities(it)?.transportInfo } as? WifiInfo)
                    ?: @Suppress("DEPRECATION") wifiManager.connectionInfo
            } else {
                @Suppress("DEPRECATION")
                wifiManager.connectionInfo
            }
        } catch (_: Throwable) {
            null
        }
        val freq = try { info?.frequency ?: 0 } catch (_: Throwable) { 0 }
        val band = when {
            freq >= 5925 -> "6 GHz"
            freq >= 4900 -> "5 GHz"
            freq in 2400..2500 -> "2.4 GHz"
            deviceSupports5Ghz -> "5 GHz pref."
            else -> "2.4 GHz"
        }
        val phy = try { info?.linkSpeed?.coerceAtLeast(0) ?: 0 } catch (_: Throwable) { 0 }
        val rssi = try { info?.rssi ?: -127 } catch (_: Throwable) { -127 }
        return WifiLinkSnapshot(
            transportLabel = if (lastGroupInfo?.groupFormed == true) "Wi-Fi Direct" else "Local Wi-Fi",
            bandLabel = band,
            frequencyMhz = freq,
            phyLinkMbps = phy,
            rssiDbm = rssi
        )
    }

    private fun pruneStalePeersLocked(nowMs: Long) {
        val it = peers.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (nowMs - e.value.lastSeenMs > PEER_TTL_MS) it.remove()
        }
    }

    private fun emitPeers() {
        val snapshot = synchronized(peers) {
            peers.values.sortedWith(compareByDescending<RadarPeer> { it.verifiedService }.thenByDescending { it.supports5Ghz }.thenBy { it.displayName })
        }
        mainHandler.post { activePeersListener?.invoke(snapshot) }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        peerRefreshRunnable?.let { mainHandler.removeCallbacks(it) }
        peerRefreshRunnable = null
        activePeersListener = null
        activeConnectionListener = null
        activeStateListener = null
        hasNotifiedConnected = false
        lastGroupInfo = null
        val mgr = p2pManager
        val ch = channel
        if (mgr != null && ch != null) {
            try { mgr.stopPeerDiscovery(ch, null) } catch (_: Throwable) {}
            try { serviceRequest?.let { mgr.removeServiceRequest(ch, it, null) } } catch (_: Throwable) {}
            try { mgr.clearServiceRequests(ch, null) } catch (_: Throwable) {}
            try { serviceInfo?.let { mgr.removeLocalService(ch, it, null) } } catch (_: Throwable) {}
            try { mgr.clearLocalServices(ch, null) } catch (_: Throwable) {}
            try { mgr.cancelConnect(ch, null) } catch (_: Throwable) {}
            try { mgr.removeGroup(ch, null) } catch (_: Throwable) {}
        }
        serviceRequest = null
        serviceInfo = null
        if (receiverRegistered) {
            try { appContext.unregisterReceiver(p2pReceiver) } catch (_: Throwable) {}
            receiverRegistered = false
        }
    }

    private fun describeP2pError(reason: Int): String = when (reason) {
        WifiP2pManager.P2P_UNSUPPORTED -> "Wi-Fi Direct is not supported on this device. Use Hotspot/QR fallback."
        WifiP2pManager.BUSY -> "Wi-Fi radio is busy. Try again in a moment."
        WifiP2pManager.ERROR -> "Wi-Fi Direct error. Toggle Wi-Fi off and on, then retry."
        else -> "Wi-Fi Direct unavailable (code $reason). Try Hotspot/QR fallback."
    }

    companion object {
        const val SERVICE_INSTANCE = "PhotonShare"
        const val SERVICE_TYPE = "_photonshare._tcp"
        private const val SCAN_REFRESH_MS = 8_000L
        private const val PEER_TTL_MS = 25_000L
    }
}

