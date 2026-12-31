package app.photonshare.turbo

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.bluetooth.le.AdvertiseCallback
import android.bluetooth.le.AdvertiseData
import android.bluetooth.le.AdvertiseSettings
import android.bluetooth.le.BluetoothLeAdvertiser
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
import app.photonshare.engine.StructuredLogger
import app.photonshare.protocol.ProtocolConstants
import java.util.UUID

data class BleRadarBeacon(
    val deviceKey: String,
    val displayName: String,
    val supports5Ghz: Boolean,
    val rssiDbm: Int,
    val proximityLabel: String,
    val lastSeenMs: Long
)

/**
 * Pure-JVM BLE Radar manufacturer-data codec.
 * Privacy-safe: carries only magic bytes, protocol version, 5 GHz capability flag,
 * and a truncated UTF-8 display name (no passphrases, keys, Transfer IDs, or filenames).
 * Guaranteed <= 24 bytes so it fits safely inside a 31-byte legacy BLE scan response.
 */
object BleRadarPayload {
    const val MANUFACTURER_ID = 0xFFFF // Bluetooth SIG reserved internal/test ID (no vendor spoofing)
    val SERVICE_UUID: UUID = UUID.fromString("0000F07A-5053-4831-8000-00805F9B34FB")
    private const val MAGIC_0: Byte = 'P'.code.toByte()
    private const val MAGIC_1: Byte = 'S'.code.toByte()
    private const val FLAG_5GHZ: Int = 0x01
    private const val MAX_NAME_UTF8_BYTES = 18

    data class Decoded(
        val version: Int,
        val supports5Ghz: Boolean,
        val displayName: String
    )

    fun encode(displayName: String, supports5Ghz: Boolean): ByteArray {
        val clean = displayName
            .replace(Regex("[\\u0000-\\u001F\\u007F]"), "")
            .trim()
            .ifBlank { "Android" }
        val rawUtf8 = clean.toByteArray(Charsets.UTF_8)
        val nameLen = truncateUtf8Boundary(rawUtf8, MAX_NAME_UTF8_BYTES)
        val out = ByteArray(4 + nameLen)
        out[0] = MAGIC_0
        out[1] = MAGIC_1
        out[2] = ProtocolConstants.PROTOCOL_VERSION.toByte()
        out[3] = (if (supports5Ghz) FLAG_5GHZ else 0).toByte()
        System.arraycopy(rawUtf8, 0, out, 4, nameLen)
        return out
    }

    fun decode(bytes: ByteArray?): Decoded? {
        if (bytes == null || bytes.size < 4) return null
        if (bytes[0] != MAGIC_0 || bytes[1] != MAGIC_1) return null
        val version = bytes[2].toInt() and 0xff
        if (version != ProtocolConstants.PROTOCOL_VERSION) return null
        val flags = bytes[3].toInt() and 0xff
        val name = if (bytes.size > 4) {
            String(bytes, 4, bytes.size - 4, Charsets.UTF_8)
                .replace(Regex("[\\u0000-\\u001F\\u007F]"), "")
                .trim()
                .ifBlank { "PhotonShare phone" }
        } else {
            "PhotonShare phone"
        }
        return Decoded(
            version = version,
            supports5Ghz = (flags and FLAG_5GHZ) != 0,
            displayName = name
        )
    }

    fun proximityFromRssi(rssiDbm: Int): String = when {
        rssiDbm >= -55 -> "Very close"
        rssiDbm >= -70 -> "Nearby"
        rssiDbm >= -85 -> "In range"
        else -> "Far"
    }

    private fun truncateUtf8Boundary(utf8: ByteArray, maxBytes: Int): Int {
        if (utf8.size <= maxBytes) return utf8.size
        var end = maxBytes
        // Back up past UTF-8 continuation bytes (10xxxxxx) so multi-byte characters stay valid
        while (end > 0 && (utf8[end].toInt() and 0xC0) == 0x80) {
            end--
        }
        return end
    }
}

/**
 * Optional, non-blocking Bluetooth LE discovery booster alongside Wi-Fi Direct Radar.
 * Improves peer discovery latency across OEM ROMs where Wi-Fi Direct DNS-SD is slow or
 * delayed. If BLE hardware is missing, disabled, or permission is denied, every call
 * degrades cleanly without blocking or failing Wi-Fi Direct Radar.
 */
class BleRadarHelper(private val context: Context) {
    private val appContext = context.applicationContext
    private val mainHandler = Handler(Looper.getMainLooper())
    private var advertiser: BluetoothLeAdvertiser? = null
    private var scanner: BluetoothLeScanner? = null
    private var advertiseCallback: AdvertiseCallback? = null
    private var scanCallback: ScanCallback? = null
    private var pruneRunnable: Runnable? = null
    private val beacons = LinkedHashMap<String, BleRadarBeacon>()
    private var onBeaconsListener: ((List<BleRadarBeacon>) -> Unit)? = null
    private var onNewBeaconBurst: (() -> Unit)? = null

    private fun adapter(): BluetoothAdapter? {
        return try {
            val bm = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            bm?.adapter
        } catch (_: Throwable) {
            null
        }
    }

    fun hasBleHardware(): Boolean =
        appContext.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)

    fun isBluetoothReady(): Boolean {
        val ad = adapter() ?: return false
        return try {
            hasBleHardware() && ad.isEnabled
        } catch (_: Throwable) {
            false
        }
    }

    fun requiredAdvertisePermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_ADVERTISE)
        } else {
            emptyArray()
        }

    fun requiredScanPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            arrayOf(Manifest.permission.BLUETOOTH_SCAN)
        } else {
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun hasAdvertisePermission(): Boolean = requiredAdvertisePermissions().all {
        ContextCompat.checkSelfPermission(appContext, it) == PackageManager.PERMISSION_GRANTED
    }

    fun hasScanPermission(): Boolean = requiredScanPermissions().all {
        ContextCompat.checkSelfPermission(appContext, it) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    fun startAdvertising(
        displayName: String,
        supports5Ghz: Boolean,
        onStatus: (String?) -> Unit
    ): Boolean {
        stop()
        if (!isBluetoothReady() || !hasAdvertisePermission()) {
            onStatus(null)
            return false
        }
        val adv = try {
            adapter()?.bluetoothLeAdvertiser
        } catch (_: Throwable) {
            null
        } ?: run {
            onStatus(null)
            return false
        }

        val settings = AdvertiseSettings.Builder()
            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
            .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_MEDIUM)
            .setConnectable(false)
            .setTimeout(0)
            .build()

        // Primary packet: 128-bit service UUID only (~21 bytes, always <= 31 bytes)
        val advData = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addServiceUuid(ParcelUuid(BleRadarPayload.SERVICE_UUID))
            .build()

        // Scan response: compact PhotonShare manufacturer payload (<= 24 bytes)
        val scanResp = AdvertiseData.Builder()
            .setIncludeDeviceName(false)
            .setIncludeTxPowerLevel(false)
            .addManufacturerData(
                BleRadarPayload.MANUFACTURER_ID,
                BleRadarPayload.encode(displayName, supports5Ghz)
            )
            .build()

        val cb = object : AdvertiseCallback() {
            override fun onStartSuccess(settingsInEffect: AdvertiseSettings?) {
                StructuredLogger.log("info", "BleRadar", "BLE Radar beacon active")
                mainHandler.post { onStatus("BLE boost active") }
            }

            override fun onStartFailure(errorCode: Int) {
                StructuredLogger.log("warn", "BleRadar", "BLE advertise unavailable (code $errorCode)")
                mainHandler.post { onStatus(null) }
            }
        }
        advertiser = adv
        advertiseCallback = cb
        return try {
            adv.startAdvertising(settings, advData, scanResp, cb)
            true
        } catch (t: Throwable) {
            StructuredLogger.log("warn", "BleRadar", "BLE startAdvertising skipped: ${t.message}")
            advertiseCallback = null
            advertiser = null
            false
        }
    }

    @SuppressLint("MissingPermission")
    fun startScanning(
        onBeaconsChanged: (List<BleRadarBeacon>) -> Unit,
        onNewBeaconDetected: () -> Unit
    ): Boolean {
        stop()
        if (!isBluetoothReady() || !hasScanPermission()) {
            return false
        }
        val sc = try {
            adapter()?.bluetoothLeScanner
        } catch (_: Throwable) {
            null
        } ?: return false

        onBeaconsListener = onBeaconsChanged
        onNewBeaconBurst = onNewBeaconDetected
        synchronized(beacons) { beacons.clear() }

        val filter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(BleRadarPayload.SERVICE_UUID))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setReportDelay(0L)
            .build()

        val cb = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handleScanResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach { handleScanResult(it) }
            }

            override fun onScanFailed(errorCode: Int) {
                StructuredLogger.log("warn", "BleRadar", "BLE scan failed (code $errorCode)")
            }
        }

        scanner = sc
        scanCallback = cb
        return try {
            sc.startScan(listOf(filter), settings, cb)
            schedulePrune()
            StructuredLogger.log("info", "BleRadar", "BLE Radar scan active")
            true
        } catch (t: Throwable) {
            StructuredLogger.log("warn", "BleRadar", "BLE startScan skipped: ${t.message}")
            scanCallback = null
            scanner = null
            false
        }
    }

    private fun handleScanResult(result: ScanResult) {
        val raw = result.scanRecord?.getManufacturerSpecificData(BleRadarPayload.MANUFACTURER_ID)
        val decoded = BleRadarPayload.decode(raw) ?: return
        val key = "${decoded.displayName.lowercase()}|${if (decoded.supports5Ghz) "5" else "2"}"
        val now = System.currentTimeMillis()
        val isBrandNew: Boolean
        synchronized(beacons) {
            isBrandNew = !beacons.containsKey(key)
            beacons[key] = BleRadarBeacon(
                deviceKey = key,
                displayName = decoded.displayName,
                supports5Ghz = decoded.supports5Ghz,
                rssiDbm = result.rssi,
                proximityLabel = BleRadarPayload.proximityFromRssi(result.rssi),
                lastSeenMs = now
            )
            pruneLocked(now)
        }
        emitBeacons()
        if (isBrandNew) {
            mainHandler.post { onNewBeaconBurst?.invoke() }
        }
    }

    private fun schedulePrune() {
        pruneRunnable?.let { mainHandler.removeCallbacks(it) }
        val r = object : Runnable {
            override fun run() {
                if (scanCallback == null) return
                val changed = synchronized(beacons) { pruneLocked(System.currentTimeMillis()) }
                if (changed) emitBeacons()
                mainHandler.postDelayed(this, 4_000L)
            }
        }
        pruneRunnable = r
        mainHandler.postDelayed(r, 4_000L)
    }

    private fun pruneLocked(nowMs: Long): Boolean {
        val before = beacons.size
        val it = beacons.entries.iterator()
        while (it.hasNext()) {
            if (nowMs - it.next().value.lastSeenMs > BEACON_TTL_MS) it.remove()
        }
        return beacons.size != before
    }

    private fun emitBeacons() {
        val snap = synchronized(beacons) {
            beacons.values.sortedByDescending { it.rssiDbm }
        }
        mainHandler.post { onBeaconsListener?.invoke(snap) }
    }

    @SuppressLint("MissingPermission")
    fun stop() {
        pruneRunnable?.let { mainHandler.removeCallbacks(it) }
        pruneRunnable = null
        onBeaconsListener = null
        onNewBeaconBurst = null
        try {
            val cb = advertiseCallback
            if (cb != null) advertiser?.stopAdvertising(cb)
        } catch (_: Throwable) {
        }
        try {
            val scb = scanCallback
            if (scb != null) scanner?.stopScan(scb)
        } catch (_: Throwable) {
        }
        advertiseCallback = null
        scanCallback = null
        advertiser = null
        scanner = null
    }

    companion object {
        private const val BEACON_TTL_MS = 12_000L
    }
}
