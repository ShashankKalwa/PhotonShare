package app.photonshare.ui

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.View
import android.view.WindowManager
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.addCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import android.util.Size
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import app.photonshare.PhotonShareApp
import app.photonshare.R
import app.photonshare.data.TransferHistoryEntity
import app.photonshare.data.TransferSessionEntity
import app.photonshare.databinding.ActivityMainBinding
import app.photonshare.engine.AppPrefs
import app.photonshare.engine.CompressionEngine
import app.photonshare.engine.RaptorQCodec
import app.photonshare.engine.StorageHelper
import app.photonshare.engine.StructuredLogger
import app.photonshare.optical.CameraQrAnalyzer
import app.photonshare.optical.QrBitmapGenerator
import app.photonshare.protocol.Argon2Params
import app.photonshare.protocol.DecodeResult
import app.photonshare.protocol.FilenameSanitizer
import app.photonshare.protocol.ManifestFileEntry
import app.photonshare.protocol.OpticalKeys
import app.photonshare.protocol.OpticalPacket
import app.photonshare.protocol.OpticalPreset
import app.photonshare.protocol.ProtocolConstants
import app.photonshare.protocol.ProtocolCrypto
import app.photonshare.protocol.ProtocolErrorCode
import app.photonshare.protocol.ProtocolPackets
import app.photonshare.protocol.TransferManifest
import app.photonshare.protocol.TransferMode
import app.photonshare.service.TransferForegroundService
import app.photonshare.turbo.AdaptiveTransferController
import app.photonshare.turbo.BleRadarBeacon
import app.photonshare.turbo.BleRadarHelper
import app.photonshare.turbo.BrowserLinkFileItem
import app.photonshare.turbo.ByteBufferPool
import app.photonshare.turbo.LocalBrowserLinkServer
import app.photonshare.turbo.LocalLinkManager
import app.photonshare.turbo.MultiStreamConfig
import app.photonshare.turbo.PipelineBottleneck
import app.photonshare.turbo.RadarLinkManager
import app.photonshare.turbo.RadarPeer
import app.photonshare.turbo.RangeWatermark
import app.photonshare.turbo.ReceiverTelemetry
import app.photonshare.turbo.TurboBenchmark
import app.photonshare.turbo.TurboTcpTransport
import app.photonshare.turbo.TurboWebRtcTransport
import app.photonshare.turbo.WifiJoiner
import java.io.BufferedInputStream
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.webrtc.DataChannel
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPair
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

private enum class Screen {
    HOME,
    ROLE,
    FILES,
    SIZE_LIMIT,
    SIZE_WARNING,
    PERMISSIONS,
    PERM_DENIED,
    OPT_SET_PASS,
    OPT_SEND,
    OPT_SKIP_SEGS,
    OPT_SCAN_COMPLETION,
    OPT_NOT_CONFIRMED,
    OPT_STOPPED_UNCONFIRMED,
    OPT_TX_FINISHED,
    OPT_RX_PASS,
    OPT_RX_SCAN,
    OPT_RX_STATS,
    OPT_RX_RECOVERY,
    OPT_RX_WRONG_PASS,
    OPT_CALIBRATE,
    TURBO_TARGET,
    TURBO_RADAR_RX,
    TURBO_RADAR_TX,
    TURBO_NET_SETUP,
    TURBO_BROWSER_LINK,
    TURBO_RX_SHOW_QR,
    TURBO_TX_SCAN_QR,
    TURBO_TX_SHOW_REPLY,
    TURBO_RX_SCAN_REPLY,
    TURBO_INVALID_QR,
    TURBO_CONNECTING,
    TURBO_RECONNECTING,
    TURBO_CONN_FAILED,
    TURBO_SAS,
    TURBO_TX_WAITING,
    TURBO_DECLINED,
    APPROVE,
    CONFIRM_REPLACE,
    LOW_STORAGE,
    TRANSFERRING,
    PAUSED,
    CANCEL_CONFIRM,
    VERIFYING,
    VERIFIED,
    PARTIAL,
    FAILED,
    HISTORY,
    UNFINISHED_DETAIL,
    REPORT_DETAIL,
    SETTINGS,
    OPTICAL_SETTINGS,
    TEMP_FILES,
    HELP,
    DIAGNOSTICS
}

private data class VerifiedOutput(
    val entry: ManifestFileEntry,
    val verified: Boolean,
    val savedLocation: String?
)

private data class StreamSlice(
    val uri: Uri?,
    val tempFile: File?,
    val size: Long
)

private class BundleStreamSource(
    val manifest: TransferManifest,
    private val slices: List<StreamSlice>,
    private val contentResolver: android.content.ContentResolver
) {
    private fun openSliceStream(slice: StreamSlice): java.io.InputStream =
        if (slice.tempFile != null) BufferedInputStream(java.io.FileInputStream(slice.tempFile), 512 * 1024)
        else {
            val raw = contentResolver.openInputStream(slice.uri!!) ?: error("Source file handle lost. Please reselect file.")
            BufferedInputStream(raw, 512 * 1024)
        }

    private fun skipFully(inp: java.io.InputStream, count: Long) {
        var rem = count
        val scratch = ByteArray(16 * 1024)
        while (rem > 0L) {
            val skipped = inp.skip(rem)
            if (skipped > 0L) {
                rem -= skipped
            } else {
                val n = inp.read(scratch, 0, minOf(scratch.size.toLong(), rem).toInt())
                if (n <= 0) error("Unexpected EOF while skipping source file")
                rem -= n
            }
        }
    }

    suspend fun forEachChunk(startOffset: Long, chunkSize: Int, onChunk: suspend (Long, ByteArray) -> Unit) {
        var globalOff = 0L
        var skipGlobal = startOffset.coerceAtLeast(0L)
        for (slice in slices) {
            if (skipGlobal >= globalOff + slice.size) {
                globalOff += slice.size
                continue
            }
            val startInSlice = (skipGlobal - globalOff).coerceAtLeast(0L)
            var remaining = slice.size - startInSlice
            var curGlobal = globalOff + startInSlice
            openSliceStream(slice).use { inp ->
                if (startInSlice > 0L) skipFully(inp, startInSlice)
                val buf = ByteArray(chunkSize)
                while (remaining > 0L) {
                    val want = minOf(buf.size.toLong(), remaining).toInt()
                    val n = inp.read(buf, 0, want)
                    if (n <= 0) error("Source file shortened during transfer")
                    val out = if (n == buf.size) buf.copyOf() else buf.copyOf(n)
                    onChunk(curGlobal, out)
                    curGlobal += n
                    remaining -= n
                }
            }
            globalOff += slice.size
            skipGlobal = maxOf(skipGlobal, globalOff)
        }
    }

    /**
     * Reads sequential file chunks directly into pooled buffers for zero-copy,
     * GC-friendly Turbo pipelined streaming. Consecutive small files (< target chunk)
     * are coalesced into the same pooled buffer to eliminate per-file framing overhead.
     */
    suspend fun forEachPooledChunk(
        startOffset: Long,
        pool: ByteBufferPool,
        maxChunkProvider: () -> Int,
        onChunk: suspend (Long, ByteArray, Int) -> Unit
    ) {
        forEachPooledRange(startOffset, manifest.totalEncodedBytes, pool, maxChunkProvider, onChunk)
    }

    /**
     * Reads an arbitrary byte subrange `[rangeStart, rangeEndExclusive)` into pooled buffers,
     * coalescing consecutive small files so multi-stream lanes & small-file batches stay fast.
     */
    suspend fun forEachPooledRange(
        rangeStart: Long,
        rangeEndExclusive: Long,
        pool: ByteBufferPool,
        maxChunkProvider: () -> Int,
        onChunk: suspend (Long, ByteArray, Int) -> Unit
    ) {
        val safeEnd = rangeEndExclusive.coerceAtMost(manifest.totalEncodedBytes)
        if (safeEnd <= rangeStart) return
        var globalOff = 0L
        var skipGlobal = rangeStart.coerceAtLeast(0L)
        var batchBuf: ByteArray? = null
        var batchStartOff = 0L
        var batchFilled = 0
        var batchTarget = 0

        suspend fun flushBatch() {
            val b = batchBuf ?: return
            if (batchFilled > 0) {
                onChunk(batchStartOff, b, batchFilled)
            } else {
                pool.release(b)
            }
            batchBuf = null
            batchFilled = 0
        }

        try {
            for (slice in slices) {
                if (globalOff >= safeEnd) break
                val sliceEnd = globalOff + slice.size
                if (skipGlobal >= sliceEnd) {
                    globalOff = sliceEnd
                    continue
                }
                val startInSlice = (skipGlobal - globalOff).coerceAtLeast(0L)
                val endInSlice = minOf(slice.size, safeEnd - globalOff)
                var remaining = endInSlice - startInSlice
                var curGlobal = globalOff + startInSlice
                openSliceStream(slice).use { inp ->
                    if (startInSlice > 0L) skipFully(inp, startInSlice)
                    while (remaining > 0L) {
                        if (batchBuf == null) {
                            val b = pool.acquire()
                            batchBuf = b
                            batchStartOff = curGlobal
                            batchFilled = 0
                            batchTarget = maxChunkProvider().coerceIn(64 * 1024, b.size)
                        }
                        val b = batchBuf!!
                        val space = (batchTarget - batchFilled).coerceAtLeast(0)
                        val want = minOf(space.toLong(), remaining).toInt()
                        if (want > 0) {
                            val n = inp.read(b, batchFilled, want)
                            if (n <= 0) error("Source file shortened during transfer")
                            batchFilled += n
                            curGlobal += n
                            remaining -= n
                        }
                        if (batchFilled >= batchTarget) {
                            flushBatch()
                        }
                    }
                }
                globalOff = sliceEnd
                skipGlobal = maxOf(skipGlobal, globalOff)
            }
            flushBatch()
        } catch (t: Throwable) {
            batchBuf?.let { pool.release(it) }
            throw t
        }
    }

    fun readSegment(segmentIndex: Int): ByteArray {
        val segStart = segmentIndex.toLong() * manifest.segmentSize.toLong()
        val segLen = ((manifest.totalEncodedBytes - segStart).coerceIn(0L, manifest.segmentSize.toLong())).toInt()
        val out = ByteArrayOutputStream(segLen)
        var globalOff = 0L
        var needStart = segStart
        var needRem = segLen.toLong()
        for (slice in slices) {
            if (needRem <= 0L) break
            if (needStart >= globalOff + slice.size) {
                globalOff += slice.size
                continue
            }
            val startInSlice = (needStart - globalOff).coerceAtLeast(0L)
            var take = minOf(needRem, slice.size - startInSlice)
            openSliceStream(slice).use { inp ->
                if (startInSlice > 0L) skipFully(inp, startInSlice)
                val buf = ByteArray(64 * 1024)
                while (take > 0L) {
                    val n = inp.read(buf, 0, minOf(buf.size.toLong(), take).toInt())
                    if (n <= 0) error("Source file shortened while reading segment")
                    out.write(buf, 0, n)
                    take -= n
                    needStart += n
                    needRem -= n
                }
            }
            globalOff += slice.size
        }
        return out.toByteArray()
    }

    fun sha256Prefix(length: Long): String {
        if (length <= 0L) return ""
        val md = MessageDigest.getInstance("SHA-256")
        var remaining = length
        val buf = ByteArray(64 * 1024)
        for (slice in slices) {
            if (remaining <= 0L) break
            var take = minOf(remaining, slice.size)
            openSliceStream(slice).use { inp ->
                while (take > 0L) {
                    val n = inp.read(buf, 0, minOf(buf.size.toLong(), take).toInt())
                    if (n <= 0) error("Source file shortened while verifying resume prefix")
                    md.update(buf, 0, n)
                    take -= n
                    remaining -= n
                }
            }
        }
        if (remaining > 0L) error("Source shorter than requested resume offset")
        return ProtocolCrypto.toHex(md.digest())
    }
}

class MainActivity : AppCompatActivity() {
    private lateinit var binding: ActivityMainBinding
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val db by lazy { (application as PhotonShareApp).database }
    private val localLinkManager by lazy { LocalLinkManager(this) }
    private val radarLinkManager by lazy { RadarLinkManager(this) }
    private val bleRadarHelper by lazy { BleRadarHelper(this) }
    private val adaptiveController = AdaptiveTransferController()
    private var radarPeers: List<RadarPeer> = emptyList()
    private var bleBeacons: List<BleRadarBeacon> = emptyList()
    private var bleBoostStatus: String? = null
    private var radarStatusText: String = "Starting Radar…"
    private var radarPeersContainer: LinearLayout? = null
    private var radarViewRef: RadarView? = null
    private var radarStatusTvRef: TextView? = null
    private var turboLinkSummary: String = "Local Wi-Fi"
    private var turboBottleneckLabel: String = "Balanced"
    private var turboChunkLabel: String = "512 KB"
    private var turboWindowLabel: String = "6 MB"
    private var turboQueuePct: Int = 0
    private var turboIncrementalSha: String? = null
    private val peerConfirmedBytes = AtomicLong(0L)
    private var radarNonce: ByteArray? = null
    private var activeRadarHostIp: String = ""
    private val extraTurboLanes = CopyOnWriteArrayList<TurboTcpTransport>()
    private var turboActiveLaneCount: Int = 1
    private var browserLinkServer: LocalBrowserLinkServer? = null
    private var browserLinkUrl: String = ""
    private var browserLinkAltUrls: List<String> = emptyList()
    private var browserLinkQr: Bitmap? = null
    private var browserLinkStatus: String = "Starting Browser Link…"
    private val browserLinkIncoming = mutableListOf<String>()
    private var browserLinkStatusTv: TextView? = null

    private var screen: Screen = Screen.HOME
    private var mode: TransferMode = TransferMode.TURBO
    private var role: String = "sender" // "sender" | "receiver"
    private var peerKind: String = "android" // "android" | "web"
    private var selectedUris: MutableList<Uri> = mutableListOf()
    private var selectedMeta: List<Pair<String, Long>> = emptyList()
    private var selectedTotalBytes: Long = 0L

    private var unfinishedSessions: List<TransferSessionEntity> = emptyList()
    private var historyList: List<TransferHistoryEntity> = emptyList()
    private var chosenSession: TransferSessionEntity? = null
    private var chosenReport: TransferHistoryEntity? = null
    private var historyTab: String = "unfinished"

    private var requiredPermissions: Array<String> = emptyArray()
    private var afterPermissionsScreen: Screen = Screen.HOME
    private var pendingPermissionAction: (() -> Unit)? = null
    private var returnFromPause: Screen = Screen.HOME
    private var conflictActions: MutableMap<Int, String> = mutableMapOf() // index -> "keep" | "replace" | "skip"
    private var resumingSession: TransferSessionEntity? = null
    private var cachedTurboSource: BundleStreamSource? = null
    private var pendingResumeOffset: Long = 0L
    private var pendingResumePrefixSha: String = ""
    private var awaitingFirstTurboData: Boolean = false
    private var resumeCount: Int = 0
    private val turboFinalizing = AtomicBoolean(false)
    private var turboPeerHost: String = ""
    private var turboPeerPort: Int = 0
    private var reconnectAttempt: Int = 0
    private var calSamples: Int = 0
    private var calValid: Int = 0

    // Shared transfer state
    private var transferJob: Job? = null
    private var paused = false
    private var activeTid: String = ""
    private var activeTidBytes: ByteArray = ByteArray(0)
    private var activeManifest: TransferManifest? = null
    private var progressBytes: Long = 0L
    private var totalBytes: Long = 0L
    private var speedBps: Double = 0.0
    private var showProgressDetails = false
    private var verifiedOutputs: List<VerifiedOutput> = emptyList()
    private var errorText: String = ""
    private var transferStartMs: Long = 0L
    private var resumeOffset: Long = 0L

    // Optical state
    private var opticalPassphrase: String = ""
    private var optKeys: OpticalKeys? = null
    private var optQrBitmap: Bitmap? = null
    private var optQrBitmaps: MutableList<Bitmap?> = mutableListOf(null, null, null, null)
    private var activeQrViews: MutableList<ImageView> = mutableListOf()
    private var optFullscreen = false
    private var optFramesShown = 0L
    private var optTotalQrs = 0
    private var optActiveSeg = 0
    private var optSkippedSegs = mutableSetOf<Int>()
    private var optSegmentCount = 1
    private var optCompletionBitmap: Bitmap? = null
    private var optShowCompletionQr = false

    // Optical RX state
    private var rxEncManifest: ByteArray? = null
    private val rxManifestFrags = mutableMapOf<Int, ByteArray>()
    private var rxManifestExpected = 0
    private val rxSeenKeys = LinkedHashSet<String>()
    private val rxDecoders = mutableMapOf<Int, RaptorQCodec.SegmentDecoder>()
    private val rxCompletedSegs = mutableSetOf<Int>()
    private var rxApproved = false
    private val rxBufferedData = mutableListOf<OpticalPacket>()
    private var rxDupCount = 0
    private var rxValidCount = 0
    private var rxBadCrcCount = 0
    private var rxLatencyMs = 0L
    private var rxSharpness = 0.0
    private var rxGlare = 0.0
    private var rxEstProgress = 0f
    private var rxEstRemaining = 0
    private var rxLastStatusUpdateMs = 0L
    private var rxQrSeenCount = 0
    private val rxLock = Any()

    // Turbo state
    private var pairingQrBitmap: Bitmap? = null
    private var pairingTextFallback: String = ""
    private var sasCode: String = ""
    private var localSasOk = false
    private var peerSasOk = false
    private var turboSessionKey: ByteArray? = null
    private var turboEcdh: KeyPair? = null
    private var turboQrSecret: ByteArray? = null
    private var tcpTransport: TurboTcpTransport? = null
    private var webRtcTransport: TurboWebRtcTransport? = null
    private var rtcRxChannel: Channel<Pair<app.photonshare.protocol.TurboFrame, ByteArray>>? = null
    private var rtcRxJob: Job? = null
    private var wifiLink: WifiJoiner.JoinedLink? = null
    private var cameraProvider: ProcessCameraProvider? = null
    private var activeQrImageView: ImageView? = null
    private var activeStatusTv: TextView? = null
    private var activeProgressBar: android.widget.ProgressBar? = null
    private var activeDetailTv: TextView? = null
    private var rxTotalPlainBytes = 0L
    private var rxBufStream = ByteArrayOutputStream()
    private val rtcSeqLock = Any()
    private var rtcSendSeq = 1uL
    private var rtcRecvSeq = 1uL
    private var lastUiTickMs = 0L
    private var lastDbCheckpointBytes = 0L

    private val pickFilesLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            uris.forEach { uri ->
                try {
                    contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                } catch (_: Throwable) {
                }
            }
            if (screen == Screen.TURBO_BROWSER_LINK && browserLinkServer != null) {
                addUrisToBrowserLink(uris)
            } else {
                selectedUris.addAll(uris)
                refreshSelectedMeta()
                navigate(Screen.FILES)
            }
        } else if (screen != Screen.TURBO_BROWSER_LINK && selectedUris.isEmpty()) {
            navigate(Screen.FILES)
        }
    }

    private val blePermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { _ ->
        // Non-blocking: start BLE if granted, otherwise keep Wi-Fi Direct Radar running seamlessly
        if (screen == Screen.TURBO_RADAR_RX) startBleBoostForReceiver()
        else if (screen == Screen.TURBO_RADAR_TX) startBleBoostForSender()
        render()
    }

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { results ->
        val denied = results.filterValues { !it }.keys
        if (denied.isEmpty()) {
            val action = pendingPermissionAction
            pendingPermissionAction = null
            navigate(afterPermissionsScreen)
            action?.invoke()
        } else {
            navigate(Screen.PERM_DENIED)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.btnBack.setOnClickListener { handleBack() }
        onBackPressedDispatcher.addCallback(this) {
            if (screen == Screen.HOME) {
                finish()
            } else {
                handleBack()
            }
        }

        lifecycleScope.launch {
            db.sessionDao().observeAll().collect { list ->
                unfinishedSessions = list.filter { it.state != "COMPLETED" }
                if (screen == Screen.HOME) render()
            }
        }
        lifecycleScope.launch {
            db.historyDao().observeAll().collect { list ->
                historyList = list
                if (screen == Screen.HISTORY) render()
            }
        }

        handleShareIntent(intent)
        render()
    }

    override fun onResume() {
        super.onResume()
        if (screen == Screen.PERM_DENIED && requiredPermissions.all {
                ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
            }
        ) {
            val action = pendingPermissionAction
            pendingPermissionAction = null
            navigate(afterPermissionsScreen)
            action?.invoke()
        }
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent == null) return
        when (intent.action) {
            Intent.ACTION_SEND -> {
                @Suppress("DEPRECATION")
                val uri = intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM) ?: return
                selectedUris = mutableListOf(uri)
                refreshSelectedMeta()
                role = "sender"
            }
            Intent.ACTION_SEND_MULTIPLE -> {
                @Suppress("DEPRECATION")
                val uris = intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM) ?: return
                selectedUris = uris.toMutableList()
                refreshSelectedMeta()
                role = "sender"
            }
        }
    }

    private fun navigate(next: Screen) {
        if (screen != next && (screen == Screen.OPT_RX_SCAN || screen == Screen.TURBO_TX_SCAN_QR ||
                screen == Screen.TURBO_RX_SCAN_REPLY || screen == Screen.OPT_SCAN_COMPLETION ||
                screen == Screen.OPT_CALIBRATE)
        ) {
            stopCamera()
        }
        screen = next
        render()
    }

    private fun handleBack() {
        when (screen) {
            Screen.ROLE -> navigate(if (mode == TransferMode.TURBO) Screen.TURBO_TARGET else Screen.HOME)
            Screen.FILES, Screen.SIZE_LIMIT, Screen.SIZE_WARNING -> navigate(Screen.ROLE)
            Screen.HISTORY -> navigate(Screen.HOME)
            Screen.UNFINISHED_DETAIL, Screen.REPORT_DETAIL -> navigate(Screen.HISTORY)
            Screen.SETTINGS -> navigate(Screen.HISTORY)
            Screen.OPTICAL_SETTINGS, Screen.TEMP_FILES, Screen.HELP -> navigate(Screen.SETTINGS)
            Screen.OPT_CALIBRATE -> navigate(Screen.OPTICAL_SETTINGS)
            Screen.DIAGNOSTICS -> navigate(Screen.HELP)
            Screen.CONFIRM_REPLACE -> navigate(Screen.APPROVE)
            Screen.OPT_SKIP_SEGS -> navigate(Screen.OPT_SEND)
            Screen.OPT_SCAN_COMPLETION -> navigate(Screen.OPT_SEND)
            Screen.OPT_RX_STATS, Screen.OPT_RX_RECOVERY -> navigate(Screen.OPT_RX_SCAN)
            Screen.OPT_SEND, Screen.OPT_RX_SCAN, Screen.TRANSFERRING -> {
                returnFromPause = screen
                navigate(Screen.CANCEL_CONFIRM)
            }
            else -> {
                cleanupSession()
                navigate(Screen.HOME)
            }
        }
    }

    private fun render() {
        val c = binding.screenContainer
        c.removeAllViews()
        activeQrImageView = null
        activeQrViews.clear()
        activeStatusTv = null
        activeProgressBar = null
        activeDetailTv = null

        val isHome = screen == Screen.HOME
        binding.ivBrandLogo.visibility = if (isHome) View.VISIBLE else View.GONE
        binding.btnBack.visibility = if (isHome) View.GONE else View.VISIBLE
        binding.tvBarTitle.text = when {
            isHome -> getString(R.string.app_name)
            screen.name.startsWith("OPT_") -> "Optical"
            screen.name.startsWith("TURBO_") -> "Turbo"
            screen in listOf(Screen.HISTORY, Screen.UNFINISHED_DETAIL, Screen.REPORT_DETAIL) -> "History"
            screen in listOf(Screen.SETTINGS, Screen.OPTICAL_SETTINGS, Screen.TEMP_FILES) -> "Settings"
            screen in listOf(Screen.HELP, Screen.DIAGNOSTICS) -> "Help"
            else -> getString(R.string.app_name)
        }

        if (AppPrefs.isKeepScreenAwake(this) &&
            screen in listOf(Screen.OPT_SEND, Screen.OPT_RX_SCAN, Screen.TRANSFERRING, Screen.TURBO_RX_SHOW_QR, Screen.TURBO_BROWSER_LINK)
        ) {
            window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }

        when (screen) {
            Screen.HOME -> renderHome(c)
            Screen.ROLE -> renderRole(c)
            Screen.FILES -> renderFiles(c)
            Screen.SIZE_LIMIT -> renderSizeLimit(c)
            Screen.SIZE_WARNING -> renderSizeWarning(c)
            Screen.PERMISSIONS -> renderPermissions(c)
            Screen.PERM_DENIED -> renderPermDenied(c)
            Screen.OPT_SET_PASS -> renderOptSetPass(c)
            Screen.OPT_SEND -> renderOptSend(c)
            Screen.OPT_SKIP_SEGS -> renderOptSkipSegs(c)
            Screen.OPT_SCAN_COMPLETION -> renderCameraScreen(c, "Scan their completion code", "Point at the optional reverse QR on the receiver.", isCompletion = true)
            Screen.OPT_NOT_CONFIRMED -> renderOptNotConfirmed(c)
            Screen.OPT_STOPPED_UNCONFIRMED -> renderSimpleOutcome(c, "Stopped", "Delivery was not confirmed.")
            Screen.OPT_TX_FINISHED -> renderTxFinished(c)
            Screen.OPT_RX_PASS -> renderOptRxPass(c)
            Screen.OPT_RX_SCAN -> renderOptRxScan(c)
            Screen.OPT_RX_STATS -> renderOptRxStats(c)
            Screen.OPT_RX_RECOVERY -> renderOptRxRecovery(c)
            Screen.OPT_RX_WRONG_PASS -> renderOptRxWrongPass(c)
            Screen.OPT_CALIBRATE -> renderOptCalibrate(c)
            Screen.TURBO_TARGET -> renderTurboTarget(c)
            Screen.TURBO_RADAR_RX -> renderTurboRadarScreen(c, isReceiver = true)
            Screen.TURBO_RADAR_TX -> renderTurboRadarScreen(c, isReceiver = false)
            Screen.TURBO_NET_SETUP -> renderTurboNetSetup(c)
            Screen.TURBO_BROWSER_LINK -> renderBrowserLink(c)
            Screen.TURBO_RX_SHOW_QR -> renderTurboShowQr(c, "Ready to receive", "Let the sender scan this code.", waitLabel = "Waiting for sender…")
            Screen.TURBO_TX_SCAN_QR -> renderCameraScreen(c, if (peerKind == "web") "Scan receiver offer QR" else "Scan receiver QR", "Point at the code on the other device.", isPairing = true)
            Screen.TURBO_TX_SHOW_REPLY -> renderTurboShowQr(c, "Show this reply code", "The receiver scans this to finish connecting.", waitLabel = "Waiting for receiver…")
            Screen.TURBO_RX_SCAN_REPLY -> renderCameraScreen(c, "Scan the reply code", "Keep your camera on the reply code shown by the sender.", isPairing = true)
            Screen.TURBO_INVALID_QR -> renderInvalidQr(c)
            Screen.TURBO_CONNECTING -> renderConnecting(c)
            Screen.TURBO_RECONNECTING -> renderReconnecting(c)
            Screen.TURBO_CONN_FAILED -> renderConnFailed(c)
            Screen.TURBO_SAS -> renderSasConfirm(c)
            Screen.TURBO_TX_WAITING -> renderWaitingApproval(c)
            Screen.TURBO_DECLINED -> renderSimpleOutcome(c, "Transfer declined", "The receiver declined. No files were saved and the session is closed.")
            Screen.APPROVE -> renderApprove(c)
            Screen.CONFIRM_REPLACE -> renderConfirmReplace(c)
            Screen.LOW_STORAGE -> renderLowStorage(c)
            Screen.TRANSFERRING -> renderTransferring(c)
            Screen.PAUSED -> renderPaused(c)
            Screen.CANCEL_CONFIRM -> renderCancelConfirm(c)
            Screen.VERIFYING -> renderVerifying(c)
            Screen.VERIFIED, Screen.PARTIAL -> renderVerified(c, screen == Screen.PARTIAL)
            Screen.FAILED -> renderSimpleOutcome(c, "File check failed", errorText.ifBlank { "The damaged copy was not saved. Ask the sender to send it again." })
            Screen.HISTORY -> renderHistory(c)
            Screen.UNFINISHED_DETAIL -> renderUnfinishedDetail(c)
            Screen.REPORT_DETAIL -> renderReportDetail(c)
            Screen.SETTINGS -> renderSettings(c)
            Screen.OPTICAL_SETTINGS -> renderOpticalSettings(c)
            Screen.TEMP_FILES -> renderTempFiles(c)
            Screen.HELP -> renderHelp(c)
            Screen.DIAGNOSTICS -> renderDiagnostics(c)
        }
    }

    // ---------- 1. HOME (inflated from res/layout/screen_home.xml) ----------
    private fun renderHome(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_home, c, false)
        if (selectedUris.isNotEmpty()) {
            view.findViewById<View>(R.id.bannerSharedFiles).visibility = View.VISIBLE
            view.findViewById<TextView>(R.id.tvSharedFilesTitle).text = "${selectedUris.size} shared file(s) ready"
            view.findViewById<TextView>(R.id.tvSharedFilesSub).text = "${formatBytes(selectedTotalBytes)} · Pick a mode below"
        }
        view.findViewById<View>(R.id.cardTurbo).setOnClickListener {
            mode = TransferMode.TURBO
            // Skip premature Send/Receive & file selection — Browser Link is default for PCs,
            // and Android-to-Android Radar keeps its existing flow after picking "Android phone (Radar)".
            navigate(Screen.TURBO_TARGET)
        }
        view.findViewById<View>(R.id.cardOptical).setOnClickListener {
            mode = TransferMode.OPTICAL
            if (selectedUris.isNotEmpty()) {
                role = "sender"
                navigate(Screen.FILES)
            } else navigate(Screen.ROLE)
        }
        if (unfinishedSessions.isNotEmpty()) {
            val top = unfinishedSessions.first()
            view.findViewById<View>(R.id.bannerUnfinished).apply {
                visibility = View.VISIBLE
                setOnClickListener {
                    historyTab = "unfinished"
                    navigate(Screen.HISTORY)
                }
            }
            view.findViewById<TextView>(R.id.tvUnfinishedTitle).text = "${unfinishedSessions.size} unfinished transfer(s)"
            view.findViewById<TextView>(R.id.tvUnfinishedSub).text = "${top.mode} · ${top.state} · Tap to view"
        }
        view.findViewById<View>(R.id.btnHistory).setOnClickListener { navigate(Screen.HISTORY) }
        c.addView(view)
    }

    // ---------- 2. ROLE (inflated from res/layout/screen_role.xml) ----------
    private fun renderRole(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_role, c, false)
        view.findViewById<TextView>(R.id.tvRoleSubtitle).text =
            if (mode == TransferMode.TURBO) "Fast encrypted transfer over local Wi-Fi" else "Encrypted RaptorQ transfer by QR code"
        view.findViewById<View>(R.id.cardSend).setOnClickListener {
            role = "sender"
            resumingSession = null
            cachedTurboSource = null
            navigate(Screen.FILES)
            pickFilesLauncher.launch(arrayOf("*/*"))
        }
        view.findViewById<View>(R.id.cardReceive).setOnClickListener {
            role = "receiver"
            resumingSession = null
            cachedTurboSource = null
            when {
                mode == TransferMode.OPTICAL -> navigate(Screen.OPT_RX_PASS)
                peerKind == "web" -> navigate(Screen.TURBO_NET_SETUP)
                else -> requestAndGo(buildTurboPermissions(), Screen.TURBO_RADAR_RX) { startTurboRadarReceiver() }
            }
        }
        c.addView(view)
    }

    // ---------- 3. FILES (inflated from res/layout/screen_files.xml) ----------
    private fun renderFiles(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_files, c, false)
        view.findViewById<TextView>(R.id.tvFilesTitle).text =
            if (selectedUris.isEmpty()) "Select files" else "${selectedUris.size} file(s) selected"
        val sub = view.findViewById<TextView>(R.id.tvFilesSubtitle)
        val listHost = view.findViewById<LinearLayout>(R.id.filesContainer)
        if (selectedUris.isNotEmpty()) {
            val turboSec = selectedTotalBytes / (4.0 * 1024 * 1024)
            val optRate = (AppPrefs.getOpticalPayload(this) * AppPrefs.getOpticalFps(this) * AppPrefs.getOpticalGrid(this) * 0.62).coerceAtLeast(100.0)
            val optSec = selectedTotalBytes / optRate
            val resumeHint = resumingSession?.takeIf { it.mode == mode.wireValue && it.role == "sender" }
                ?.let { "\nResuming ${it.transferId.take(8)}… — SHA-256 will be verified before resuming." } ?: ""
            val qrHint = if (mode == TransferMode.OPTICAL) {
                val (totalQrs, dataQrs, _) = estimateOpticalQrCount(selectedTotalBytes, selectedUris.size, AppPrefs.getOpticalPayload(this))
                "\nEst. $totalQrs QRs total per loop ($dataQrs data + manifest repeats, before compression)"
            } else ""
            sub.text = "${formatBytes(selectedTotalBytes)} total • Turbo: ~${formatSec(turboSec)} • Optical: ~${formatSec(optSec)} (estimate)$qrHint$resumeHint"
            selectedMeta.forEachIndexed { idx, (name, sz) ->
                listHost.addView(UiKit.infoRow(this, name, "${formatBytes(sz)} · Tap to remove", monoSub = true) {
                    if (idx in selectedUris.indices) {
                        selectedUris.removeAt(idx)
                        refreshSelectedMeta()
                        render()
                    }
                })
            }
        } else {
            sub.text = "No files chosen yet. Receive never asks for files."
        }
        view.findViewById<View>(R.id.btnAddFiles).setOnClickListener {
            pickFilesLauncher.launch(arrayOf("*/*"))
        }
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnFilesContinue).apply {
            isEnabled = selectedUris.isNotEmpty()
            setOnClickListener {
                val limit = if (mode == TransferMode.OPTICAL) ProtocolConstants.MAX_FILE_SIZE_OPTICAL else ProtocolConstants.MAX_FILE_SIZE_TURBO
                if (selectedTotalBytes > limit) {
                    navigate(Screen.SIZE_LIMIT)
                    return@setOnClickListener
                }
                val optRate = (AppPrefs.getOpticalPayload(this@MainActivity) * AppPrefs.getOpticalFps(this@MainActivity) * AppPrefs.getOpticalGrid(this@MainActivity) * 0.62).coerceAtLeast(100.0)
                if (mode == TransferMode.OPTICAL && selectedTotalBytes / optRate > 300.0) {
                    navigate(Screen.SIZE_WARNING)
                    return@setOnClickListener
                }
                when {
                    mode == TransferMode.OPTICAL -> navigate(Screen.OPT_SET_PASS)
                    peerKind == "web" -> navigate(Screen.TURBO_NET_SETUP)
                    else -> requestAndGo(buildTurboPermissions(), Screen.TURBO_RADAR_TX) { startTurboRadarSenderScan() }
                }
            }
        }
        c.addView(view)
    }

    private fun renderSizeLimit(c: LinearLayout) = renderOutcomeLayout(
        c,
        "File is too large",
        "${formatBytes(selectedTotalBytes)} exceeds the configured limit for ${mode.wireValue}.",
        primaryLabel = "Choose other files",
        onPrimary = { navigate(Screen.FILES) },
        secondaryLabel = if (mode == TransferMode.OPTICAL) "Switch to Turbo" else null,
        onSecondary = if (mode == TransferMode.OPTICAL) ({ mode = TransferMode.TURBO; navigate(Screen.TURBO_TARGET) }) else null
    )

    private fun renderSizeWarning(c: LinearLayout) {
        val estMin = ((selectedTotalBytes / (20.0 * 1024.0)) / 60.0).toInt().coerceAtLeast(1)
        renderOutcomeLayout(
            c,
            "This will be slow",
            "At an assumed 20 KB/s, ${formatBytes(selectedTotalBytes)} takes about $estMin minutes.",
            primaryLabel = "Use Turbo instead",
            onPrimary = { mode = TransferMode.TURBO; navigate(Screen.TURBO_TARGET) },
            secondaryLabel = "Continue with Optical",
            onSecondary = { navigate(Screen.OPT_SET_PASS) }
        )
    }

    // ---------- 4. PERMISSIONS ----------
    private fun requestAndGo(perms: Array<String>, next: Screen, onGranted: (() -> Unit)? = null) {
        requiredPermissions = perms
        afterPermissionsScreen = next
        pendingPermissionAction = onGranted
        val missing = perms.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isEmpty()) {
            val action = pendingPermissionAction
            pendingPermissionAction = null
            navigate(next)
            action?.invoke()
        } else {
            navigate(Screen.PERMISSIONS)
        }
    }

    private fun renderPermissions(c: LinearLayout) {
        val labels = requiredPermissions.map {
            when {
                it.contains("CAMERA") -> "Camera"
                it.contains("NEARBY_WIFI") || it.contains("LOCATION") -> "Nearby devices"
                it.contains("NOTIFICATION") -> "Notifications"
                else -> it.substringAfterLast('.')
            }
        }.distinct().joinToString(" and ")
        renderOutcomeLayout(
            c,
            "Allow $labels",
            "Needed offline to scan codes and connect locally without internet.",
            primaryLabel = "Allow",
            onPrimary = { permLauncher.launch(requiredPermissions) },
            secondaryLabel = "Not now",
            onSecondary = { navigate(Screen.HOME) }
        )
    }

    private fun renderPermDenied(c: LinearLayout) {
        val missing = requiredPermissions.filter { ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED }
            .joinToString(", ") { it.substringAfterLast('.') }
        renderOutcomeLayout(
            c,
            "Permission is off",
            "Open Settings and enable: $missing. PhotonShare re-checks automatically on return.",
            primaryLabel = "Open Settings",
            onPrimary = { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) },
            secondaryLabel = "Back to home",
            onSecondary = { navigate(Screen.HOME) }
        )
    }

    // ---------- 5. OPTICAL SENDER (inflated from screen_passphrase.xml) ----------
    private fun renderOptSetPass(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_passphrase, c, false)
        view.findViewById<TextView>(R.id.tvPassTitle).text = "Set a passphrase"
        view.findViewById<TextView>(R.id.tvPassSubtitle).text =
            "Tell it to the receiver. It is never in the QR code. Encryption is required in Optical mode."
        val p1 = view.findViewById<android.widget.EditText>(R.id.etPass1).apply { setText(opticalPassphrase) }
        val p2 = view.findViewById<android.widget.EditText>(R.id.etPass2).apply {
            visibility = View.VISIBLE
            setText(opticalPassphrase)
        }
        val currentPreset = AppPrefs.getOpticalPreset(this)
        view.findViewById<View>(R.id.rowPreset).apply {
            visibility = View.VISIBLE
            setOnClickListener {
                val next = when (currentPreset) {
                    OpticalPreset.SAFE -> OpticalPreset.BALANCED
                    OpticalPreset.BALANCED -> OpticalPreset.FAST
                    OpticalPreset.FAST -> OpticalPreset.SUPERFAST
                    OpticalPreset.SUPERFAST -> OpticalPreset.SAFE
                }
                AppPrefs.setOpticalPreset(this@MainActivity, next)
                render()
            }
        }
        val (estTotalQrs, estDataQrs, _) = estimateOpticalQrCount(selectedTotalBytes, selectedUris.size, AppPrefs.getOpticalPayload(this))
        view.findViewById<TextView>(R.id.tvPresetTitle).text =
            "Preset: ${currentPreset.displayName} — ${currentPreset.deviceTier} (${AppPrefs.getOpticalGrid(this)} QR · ${AppPrefs.getOpticalFps(this)} FPS · ECC ${AppPrefs.getOpticalEcc(this)})\nEst. $estTotalQrs QRs total ($estDataQrs data + manifest repeats)"
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnPassPrimary).apply {
            text = "Start sending (encrypted)"
            setOnClickListener {
                val a = p1.text?.toString()?.trim().orEmpty()
                val b = p2.text?.toString()?.trim().orEmpty()
                if (a.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Enter a passphrase first.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                if (a != b) {
                    Toast.makeText(this@MainActivity, "Passphrases do not match.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                opticalPassphrase = a
                startOpticalSender()
            }
        }
        c.addView(view)
    }

    private fun startOpticalSender() {
        paused = false
        optSkippedSegs.clear()
        optFramesShown = 0
        navigate(Screen.OPT_SEND)

        transferJob?.cancel()
        transferJob = lifecycleScope.launch {
            try {
                val tidBytes = ProtocolCrypto.randomBytes(ProtocolConstants.TRANSFER_ID_SIZE)
                activeTidBytes = tidBytes
                activeTid = ProtocolCrypto.toHex(tidBytes)
                transferStartMs = System.currentTimeMillis()

                val presetPayload = AppPrefs.getOpticalPayload(this@MainActivity)
                val ecc = AppPrefs.getOpticalEcc(this@MainActivity)
                val fps = AppPrefs.getOpticalFps(this@MainActivity)
                val maxTransportPayload = (presetPayload - ProtocolConstants.OPTICAL_ENVELOPE_OVERHEAD).coerceIn(128, ProtocolConstants.MAX_OPTICAL_SYMBOL_BYTES)
                val alignedSymbol = RaptorQCodec.alignSymbolSize(maxTransportPayload)
                val transportMax = alignedSymbol + 4

                val streamSource = withContext(Dispatchers.IO) {
                    buildStreamSourceFromUris(selectedUris, activeTid, TransferMode.OPTICAL, transportMax)
                }
                val manifest = streamSource.manifest
                activeManifest = manifest
                optSegmentCount = manifest.segmentCount

                val kdf = manifest.kdf!!
                val salt = ProtocolCrypto.fromHex(kdf.saltHex)
                val keys = withContext(Dispatchers.Default) {
                    ProtocolCrypto.deriveOpticalKeysFromPassphrase(opticalPassphrase, salt, tidBytes, kdf.memoryKiB, kdf.iterations, kdf.parallelism)
                }
                optKeys = keys

                // Mandatory encrypted manifest + 23-byte cleartext KDF wrapper
                val mCt = ProtocolCrypto.aesGcmEncrypt(keys.manifestKey, ProtocolCrypto.makeOpticalNonce(true, 0u), manifest.toJsonBytes(), ProtocolPackets.buildOpticalAad(tidBytes, 0u, 0))
                val kdfHdr = ByteBuffer.allocate(23).order(ByteOrder.BIG_ENDIAN).apply {
                    put(1.toByte())
                    putInt(kdf.memoryKiB)
                    put(kdf.iterations.toByte())
                    put(kdf.parallelism.toByte())
                    put(salt)
                }.array()
                val manifestWire = kdfHdr + mCt
                val fragChunk = transportMax.coerceIn(160, 1100)
                val fragCount = ((manifestWire.size + fragChunk - 1) / fragChunk).coerceAtLeast(1)
                val manifestFrames = (0 until fragCount).map { fi ->
                    ProtocolPackets.encodeOptical(
                        OpticalPacket(
                            type = ProtocolConstants.TYPE_MANIFEST,
                            flags = ProtocolConstants.FLAG_ENCRYPTED or ProtocolConstants.FLAG_FRAGMENTED,
                            transferId = tidBytes,
                            segmentIndex = fi.toUInt(),
                            symbolId = fragCount.toUInt(),
                            segmentLength = manifestWire.size.toUInt(),
                            symbolSize = 0,
                            payload = manifestWire.copyOfRange(fi * fragChunk, minOf((fi + 1) * fragChunk, manifestWire.size))
                        )
                    )
                }

                // Real RFC 6330 RaptorQ encoding per encrypted segment (reads one segment at a time)
                val segmentFrames = withContext(Dispatchers.Default) {
                    val all = mutableListOf<Pair<Int, ByteArray>>()
                    for (segIdx in 0 until manifest.segmentCount) {
                        val plainSeg = streamSource.readSegment(segIdx)
                        val encSeg = ProtocolCrypto.aesGcmEncrypt(
                            keys.segmentKey,
                            ProtocolCrypto.makeOpticalNonce(false, segIdx.toUInt()),
                            plainSeg,
                            ProtocolPackets.buildOpticalAad(tidBytes, segIdx.toUInt(), 1)
                        )
                        val rqPackets = RaptorQCodec.encodeSegmentPackets(encSeg, transportMax, repairPercent = 65)
                        rqPackets.forEachIndexed { esi, wire ->
                            // Interleave manifest regularly so late-joining receivers unlock within ~1 second
                            if (esi % 10 == 0) {
                                manifestFrames.forEach { all.add(segIdx to it) }
                            }
                            all.add(
                                segIdx to ProtocolPackets.encodeOptical(
                                    OpticalPacket(
                                        type = ProtocolConstants.TYPE_DATA,
                                        flags = ProtocolConstants.FLAG_ENCRYPTED,
                                        transferId = tidBytes,
                                        segmentIndex = segIdx.toUInt(),
                                        symbolId = esi.toUInt(),
                                        segmentLength = encSeg.size.toUInt(),
                                        symbolSize = transportMax,
                                        payload = wire
                                    )
                                )
                            )
                        }
                    }
                    all
                }

                TransferForegroundService.startOrUpdate(this@MainActivity, "PhotonShare Optical Send", "Broadcasting encrypted RaptorQ QR", "optical")
                optTotalQrs = segmentFrames.size
                var cursor = 0
                val grid = AppPrefs.getOpticalGrid(this@MainActivity)
                val delayMs = (1000L / fps).coerceAtLeast(33L)
                val modulePx = when {
                    optFullscreen && grid == 4 -> 3
                    optFullscreen && grid == 2 -> 5
                    optFullscreen -> 6
                    grid == 4 -> 3
                    grid == 2 -> 5
                    else -> 6
                }
                val bmpCache = object : LinkedHashMap<Int, Bitmap>(48, 0.75f, true) {
                    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Int, Bitmap>?): Boolean = size > 48
                }
                while (isActive && screen == Screen.OPT_SEND) {
                    if (paused) { delay(150); continue }
                    val picked = mutableListOf<Pair<Int, Pair<Int, ByteArray>>>()
                    var guard = 0
                    while (picked.size < grid && guard < segmentFrames.size * 2) {
                        val fIdx = cursor % segmentFrames.size
                        val cand = segmentFrames[fIdx]
                        cursor++
                        guard++
                        if (cand.first !in optSkippedSegs) picked.add(fIdx to cand)
                    }
                    if (picked.isEmpty()) { delay(200); continue }
                    val quietZone = if (grid == 4) 2 else 4
                    val bitmaps = withContext(Dispatchers.Default) {
                        picked.map { (fIdx, pair) ->
                            bmpCache[fIdx] ?: QrBitmapGenerator.encodeBinaryQr(pair.second, ecc, moduleScalePx = modulePx, quietZoneModules = quietZone).also {
                                bmpCache[fIdx] = it
                            }
                        }
                    }
                    bitmaps.forEachIndexed { idx, bmp ->
                        if (idx < optQrBitmaps.size) optQrBitmaps[idx] = bmp
                        activeQrViews.getOrNull(idx)?.setImageBitmap(bmp)
                    }
                    optQrBitmap = bitmaps.firstOrNull()
                    optActiveSeg = picked.first().second.first
                    optFramesShown += bitmaps.size
                    val elSec = (System.currentTimeMillis() - transferStartMs) / 1000L
                    val qPos = ((cursor - 1) % optTotalQrs.coerceAtLeast(1)) + 1
                    activeStatusTv?.text = "QR $qPos of $optTotalQrs · Seg ${optActiveSeg + 1}/$optSegmentCount · ${grid} QR · ${elSec / 60}:${"%02d".format(elSec % 60)} · #$optFramesShown · AES-256-GCM"
                    delay(delayMs)
                }
            } catch (t: Throwable) {
                errorText = t.message ?: "Optical encoding failed"
                StructuredLogger.log("error", "OpticalTx", errorText)
                navigate(Screen.FAILED)
            } finally {
                TransferForegroundService.stop(this@MainActivity)
            }
        }
    }

    private fun renderListScreen(
        c: LinearLayout,
        heading: String,
        subtitle: String? = null,
        build: (items: LinearLayout, actions: LinearLayout) -> Unit
    ) {
        val view = layoutInflater.inflate(R.layout.screen_list_action, c, false)
        view.findViewById<TextView>(R.id.tvListTitle).text = heading
        view.findViewById<TextView>(R.id.tvListSubtitle).apply {
            if (!subtitle.isNullOrBlank()) {
                text = subtitle
                visibility = View.VISIBLE
            } else visibility = View.GONE
        }
        build(view.findViewById(R.id.listItemsContainer), view.findViewById(R.id.listActionsContainer))
        c.addView(view)
    }

    private fun renderOptSend(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_opt_send, c, false)
        val grid = AppPrefs.getOpticalGrid(this)
        view.findViewById<View>(R.id.optSendHeader).visibility = if (optFullscreen) View.GONE else View.VISIBLE
        view.findViewById<TextView>(R.id.tvOptSendSub).text =
            "Tap below when they see Verified. Encrypted with RFC 6330 RaptorQ ($grid QR)."

        val (stage, views) = UiKit.qrGridStage(this, grid, optQrBitmaps)
        activeQrViews.clear()
        activeQrViews.addAll(views)
        activeQrImageView = views.firstOrNull()
        view.findViewById<android.widget.FrameLayout>(R.id.qrGridHost).addView(stage)

        activeStatusTv = view.findViewById(R.id.tvOptSendStatus)
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnFullscreenQr).apply {
            text = if (optFullscreen) "Exit fullscreen" else "Fullscreen QR"
            setOnClickListener { optFullscreen = !optFullscreen; render() }
        }
        view.findViewById<View>(R.id.optSendControls).visibility = if (optFullscreen) View.GONE else View.VISIBLE
        view.findViewById<View>(R.id.btnReceiverVerified).setOnClickListener {
            recordHistory(activeTid, "sender", "optical", activeManifest?.files?.map { it.safeName } ?: emptyList(), activeManifest?.totalPlainBytes ?: 0L, "COMPLETED", true, System.currentTimeMillis() - transferStartMs)
            navigate(Screen.OPT_TX_FINISHED)
        }
        view.findViewById<View>(R.id.btnScanCompletion).setOnClickListener {
            requestAndGo(arrayOf(Manifest.permission.CAMERA), Screen.OPT_SCAN_COMPLETION)
        }
        view.findViewById<View>(R.id.btnSkipSegments).apply {
            visibility = if (optSegmentCount > 1) View.VISIBLE else View.GONE
            setOnClickListener { navigate(Screen.OPT_SKIP_SEGS) }
        }
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnOptPause).apply {
            text = if (paused) "Resume" else "Pause"
            setOnClickListener { paused = !paused; render() }
        }
        view.findViewById<View>(R.id.btnOptStop).setOnClickListener {
            navigate(Screen.OPT_NOT_CONFIRMED)
        }
        c.addView(view)
    }

    private fun renderOptSkipSegs(c: LinearLayout) = renderListScreen(
        c,
        "Resume sending",
        "Mark segments the receiver already shows as complete."
    ) { items, actions ->
        for (i in 0 until optSegmentCount) {
            val done = i in optSkippedSegs
            items.addView(UiKit.infoRow(this, "Segment ${i + 1}", if (done) "Complete, skip" else "Send") {
                if (done) optSkippedSegs.remove(i) else optSkippedSegs.add(i)
                render()
            })
        }
        actions.addView(UiKit.primaryButton(this, "Resume") { navigate(Screen.OPT_SEND) })
    }

    private fun renderOptNotConfirmed(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_outcome, c, false)
        view.findViewById<TextView>(R.id.tvOutcomeTitle).text = "Not confirmed"
        view.findViewById<TextView>(R.id.tvOutcomeBody).text =
            "This phone cannot tell whether the receiver finished or declined. Check their screen."
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnOutcomePrimary).apply {
            text = "Keep sending"
            setOnClickListener { navigate(Screen.OPT_SEND) }
        }
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnOutcomeSecondary).apply {
            text = "They show Verified"
            visibility = View.VISIBLE
            setOnClickListener {
                recordHistory(activeTid, "sender", "optical", activeManifest?.files?.map { it.safeName } ?: emptyList(), activeManifest?.totalPlainBytes ?: 0L, "COMPLETED", true, System.currentTimeMillis() - transferStartMs)
                navigate(Screen.OPT_TX_FINISHED)
            }
        }
        c.addView(view)
        c.addView(UiKit.textButton(this, "Stop, mark unconfirmed", danger = true) {
            transferJob?.cancel()
            recordHistory(activeTid, "sender", "optical", activeManifest?.files?.map { it.safeName } ?: emptyList(), activeManifest?.totalPlainBytes ?: 0L, "UNCONFIRMED", false, System.currentTimeMillis() - transferStartMs)
            navigate(Screen.OPT_STOPPED_UNCONFIRMED)
        })
    }

    private fun renderTxFinished(c: LinearLayout) = renderListScreen(
        c,
        "Transfer finished",
        "You confirmed the receiver shows Verified."
    ) { items, actions ->
        activeManifest?.files?.forEach {
            items.addView(UiKit.infoRow(this, it.displayName, formatBytes(it.size), monoSub = true))
        }
        actions.addView(UiKit.primaryButton(this, "Back to home") { cleanupSession(); navigate(Screen.HOME) })
    }

    // ---------- 6. OPTICAL RECEIVER (inflated from screen_passphrase / screen_camera_scan / screen_list_action) ----------
    private fun renderOptRxPass(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_passphrase, c, false)
        view.findViewById<TextView>(R.id.tvPassTitle).text = "Enter passphrase"
        view.findViewById<TextView>(R.id.tvPassSubtitle).text =
            "Ask the sender for it. Wrong passphrases are shown only after scanning."
        val pf = view.findViewById<android.widget.EditText>(R.id.etPass1).apply { setText(opticalPassphrase) }
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnPassPrimary).apply {
            text = "Open camera"
            setOnClickListener {
                val v = pf.text?.toString()?.trim().orEmpty()
                if (v.isEmpty()) {
                    Toast.makeText(this@MainActivity, "Enter the passphrase first.", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                opticalPassphrase = v
                resetOpticalRxState()
                requestAndGo(arrayOf(Manifest.permission.CAMERA), Screen.OPT_RX_SCAN)
            }
        }
        c.addView(view)
    }

    private fun renderOptRxScan(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_camera_scan, c, false)
        view.findViewById<TextView>(R.id.tvCameraTitle).text = "Scan the sender"
        val pv = view.findViewById<PreviewView>(R.id.cameraPreview)
        val pct = rxEstimatePct()
        activeProgressBar = view.findViewById<android.widget.ProgressBar>(R.id.pbCamera).apply {
            visibility = View.VISIBLE
            progress = pct
        }
        activeStatusTv = view.findViewById<TextView>(R.id.tvCameraStatus).apply {
            visibility = View.VISIBLE
            text = if (activeManifest == null) "Looking for an encrypted PhotonShare code…" else "~$pct% est. · Verified: ${rxCompletedSegs.size}/${activeManifest!!.segmentCount} segs"
        }
        val actions = view.findViewById<LinearLayout>(R.id.cameraActions)
        actions.addView(UiKit.secondaryButton(this, "Scan details") { navigate(Screen.OPT_RX_STATS) })
        actions.addView(UiKit.textButton(this, "Still missing codes?") { navigate(Screen.OPT_RX_RECOVERY) })
        actions.addView(UiKit.textButton(this, "Pause") {
            returnFromPause = Screen.OPT_RX_SCAN
            stopCamera()
            navigate(Screen.PAUSED)
        })
        c.addView(view)
        startCamera(pv, isPairing = false, isCompletion = false)
    }

    private fun renderOptRxStats(c: LinearLayout) = renderListScreen(c, "Live scan stats") { items, actions ->
        val m = activeManifest
        val verified = if (m != null) minOf(m.totalPlainBytes, rxCompletedSegs.size.toLong() * m.segmentSize) else 0L
        items.addView(UiKit.infoRow(this, "Decode progress (estimate)", "~${rxEstimatePct()}% est.", monoSub = true))
        items.addView(UiKit.infoRow(this, "Verified file data", "${formatBytes(verified)} of ${formatBytes(m?.totalPlainBytes ?: 0L)}", monoSub = true))
        items.addView(UiKit.infoRow(this, "Valid / Duplicate / Bad CRC", "$rxValidCount / $rxDupCount / $rxBadCrcCount", monoSub = true))
        items.addView(UiKit.infoRow(this, "Latency / Sharpness / Glare", "${rxLatencyMs}ms · ${"%.1f".format(rxSharpness)} · ${"%.0f%%".format(rxGlare * 100)}", monoSub = true))
        actions.addView(UiKit.primaryButton(this, "Keep scanning") { navigate(Screen.OPT_RX_SCAN) })
    }

    private fun renderOptRxRecovery(c: LinearLayout) = renderOutcomeLayout(
        c,
        "Still collecting",
        "Missed codes are fine. New RaptorQ symbols replace them, so keep scanning.\nNeeds about $rxEstRemaining more symbols (estimate) · Duplicates ignored: $rxDupCount",
        primaryLabel = "Keep scanning",
        onPrimary = { navigate(Screen.OPT_RX_SCAN) },
        secondaryLabel = "Pause",
        onSecondary = { returnFromPause = Screen.OPT_RX_SCAN; navigate(Screen.PAUSED) }
    )

    private fun renderOptRxWrongPass(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_passphrase, c, false)
        view.findViewById<TextView>(R.id.tvPassTitle).text = "Passphrase doesn’t match"
        view.findViewById<TextView>(R.id.tvPassSubtitle).text =
            "Check it with the sender and try again. The encrypted manifest is already captured."
        val pf = view.findViewById<android.widget.EditText>(R.id.etPass1).apply { setText(opticalPassphrase) }
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnPassPrimary).apply {
            text = "Try again"
            setOnClickListener {
                opticalPassphrase = pf.text?.toString()?.trim().orEmpty()
                val enc = rxEncManifest ?: return@setOnClickListener
                unlockOpticalManifest(enc, activeTidBytes)
            }
        }
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnPassSecondary).apply {
            text = "Cancel"
            visibility = View.VISIBLE
            setOnClickListener { cleanupSession(); navigate(Screen.HOME) }
        }
        c.addView(view)
    }

    private fun renderOptCalibrate(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_camera_scan, c, false)
        view.findViewById<TextView>(R.id.tvCameraTitle).text = "Optical calibration"
        view.findViewById<TextView>(R.id.tvCameraSubtitle).apply {
            visibility = View.VISIBLE
            text = "Point the camera at any PhotonShare QR screen for a few seconds to measure sharpness, glare, and latency."
        }
        val pv = view.findViewById<PreviewView>(R.id.cameraPreview)
        activeStatusTv = view.findViewById<TextView>(R.id.tvCameraStatus).apply {
            visibility = View.VISIBLE
            text = "Measuring camera frames…"
        }
        val actions = view.findViewById<LinearLayout>(R.id.cameraActions)
        actions.addView(UiKit.primaryButton(this, "Apply recommended preset") {
            val recommended = when {
                rxGlare > 0.14 || rxSharpness < 8.0 || rxLatencyMs > 120 -> OpticalPreset.SAFE
                rxLatencyMs < 55 && rxSharpness > 18.0 -> OpticalPreset.FAST
                else -> OpticalPreset.BALANCED
            }
            AppPrefs.setOpticalPreset(this, recommended)
            Toast.makeText(this, "Applied ${recommended.displayName} preset.", Toast.LENGTH_SHORT).show()
            stopCamera()
            navigate(Screen.OPTICAL_SETTINGS)
        })
        actions.addView(UiKit.textButton(this, "Done") { stopCamera(); navigate(Screen.OPTICAL_SETTINGS) })
        c.addView(view)
        startCamera(pv, isPairing = false, isCompletion = false, isCalibration = true)
    }

    private fun handleOpticalPacketRx(pkt: OpticalPacket) {
        // Mandatory encryption check!
        if ((pkt.type == ProtocolConstants.TYPE_MANIFEST || pkt.type == ProtocolConstants.TYPE_DATA) &&
            (pkt.flags and ProtocolConstants.FLAG_ENCRYPTED) == 0
        ) {
            rxBadCrcCount++
            return
        }
        val tidHex = ProtocolCrypto.toHex(pkt.transferId)
        val key = "${pkt.type}:${pkt.segmentIndex}:${pkt.symbolId}"
        var unlockNow: ByteArray? = null
        synchronized(rxLock) {
            if (!rxSeenKeys.add(key)) {
                rxDupCount++
                updateOpticalScanStatusThrottled()
                return
            }
            if (rxSeenKeys.size > 12_000) rxSeenKeys.iterator().let { if (it.hasNext()) { it.next(); it.remove() } }
            if (activeTid.isEmpty()) {
                activeTid = tidHex
                activeTidBytes = pkt.transferId
                transferStartMs = System.currentTimeMillis()
                StructuredLogger.log("info", "OpticalRx", "Locked onto sender transfer", transferId = tidHex)
            } else if (activeTid != tidHex) {
                return
            }
            rxValidCount++

            if (pkt.type == ProtocolConstants.TYPE_MANIFEST && activeManifest == null && rxEncManifest == null) {
                val fragCount = pkt.symbolId.toInt()
                if (fragCount !in 1..4096 || pkt.segmentIndex.toInt() !in 0 until fragCount) {
                    rxBadCrcCount++
                    return
                }
                if (rxManifestExpected == 0) {
                    rxManifestExpected = fragCount
                } else if (rxManifestExpected != fragCount) {
                    rxBadCrcCount++
                    return
                }
                rxManifestFrags[pkt.segmentIndex.toInt()] = pkt.payload
                if (rxManifestFrags.size == rxManifestExpected && rxManifestExpected > 0) {
                    val out = ByteArrayOutputStream()
                    for (i in 0 until rxManifestExpected) {
                        out.write(rxManifestFrags[i] ?: return)
                    }
                    rxEncManifest = out.toByteArray()
                    unlockNow = rxEncManifest
                }
            } else if (pkt.type == ProtocolConstants.TYPE_DATA) {
                if (!rxApproved || activeManifest == null) {
                    if (rxBufferedData.size < 400) rxBufferedData.add(pkt)
                } else {
                    processOpticalDataPacket(pkt)
                    return
                }
            }
        }
        if (unlockNow != null) {
            runOnUiThread { activeStatusTv?.text = "Manifest received — decrypting…" }
            unlockOpticalManifest(unlockNow, pkt.transferId)
        } else {
            updateOpticalScanStatusThrottled()
        }
    }

    private fun updateOpticalScanStatusThrottled(force: Boolean = false) {
        val now = System.currentTimeMillis()
        if (!force && now - rxLastStatusUpdateMs < 200L) return
        rxLastStatusUpdateMs = now
        val glare = if (rxGlare > 0.14) " · Glare: tilt" else ""
        val blur = if (rxSharpness in 0.1..7.9) " · Move closer" else ""
        val m = activeManifest
        runOnUiThread {
            if (screen != Screen.OPT_RX_SCAN) return@runOnUiThread
            activeStatusTv?.text = when {
                m != null -> "~${rxEstimatePct()}% est. · Seg ${rxCompletedSegs.size}/${m.segmentCount} · Valid: $rxValidCount$glare$blur"
                rxValidCount > 0 -> "Collecting manifest (${rxManifestFrags.size}/${rxManifestExpected.coerceAtLeast(1)}) · Packets: $rxValidCount · Dup: $rxDupCount$glare$blur"
                else -> "Scanning… (${rxLatencyMs}ms · QR seen: $rxQrSeenCount$glare$blur)"
            }
        }
    }

    private fun unlockOpticalManifest(enc: ByteArray, tidBytes: ByteArray) {
        lifecycleScope.launch {
            try {
                if (enc.size < 23 + 16 || enc[0].toInt() != 1) throw IllegalArgumentException("Bad KDF header")
                val buf = ByteBuffer.wrap(enc).order(ByteOrder.BIG_ENDIAN)
                buf.get()
                val mem = buf.int
                val iters = buf.get().toInt() and 0xff
                val par = buf.get().toInt() and 0xff
                if (mem !in 8192..131072 || iters !in 1..8 || par !in 1..4) {
                    errorText = "Rejected unsafe Argon2id KDF parameters in manifest header."
                    navigate(Screen.FAILED)
                    return@launch
                }
                val salt = ByteArray(16).also { buf.get(it) }
                val ct = enc.copyOfRange(23, enc.size)

                val keys = withContext(Dispatchers.Default) {
                    ProtocolCrypto.deriveOpticalKeysFromPassphrase(opticalPassphrase, salt, tidBytes, mem, iters, par)
                }
                val plain = ProtocolCrypto.aesGcmDecrypt(keys.manifestKey, ProtocolCrypto.makeOpticalNonce(true, 0u), ct, ProtocolPackets.buildOpticalAad(tidBytes, 0u, 0))
                val mRes = TransferManifest.parseAndValidate(plain)
                if (mRes is DecodeResult.Err) {
                    errorText = mRes.message
                    navigate(Screen.FAILED)
                    return@launch
                }
                optKeys = keys
                val parsedManifest = (mRes as DecodeResult.Ok).value
                activeManifest = parsedManifest
                // Hydrate already-verified segments if resuming an unfinished session with matching Transfer ID
                val existing = withContext(Dispatchers.IO) {
                    try { db.sessionDao().getById(parsedManifest.transferId) } catch (_: Throwable) { null }
                }
                if (existing != null && existing.completedSegmentsCsv.isNotBlank()) {
                    existing.completedSegmentsCsv.split(',').mapNotNull { it.toIntOrNull() }.forEach { seg ->
                        if (seg in 0 until parsedManifest.segmentCount && StorageHelper.readSegment(this@MainActivity, parsedManifest.transferId, seg) != null) {
                            rxCompletedSegs.add(seg)
                        }
                    }
                }
                stopCamera()
                if (!StorageHelper.hasSpaceFor(this@MainActivity, parsedManifest.totalPlainBytes)) {
                    navigate(Screen.LOW_STORAGE)
                } else {
                    navigate(Screen.APPROVE)
                }
            } catch (_: Throwable) {
                stopCamera()
                navigate(Screen.OPT_RX_WRONG_PASS)
            }
        }
    }

    private fun processOpticalDataPacket(pkt: OpticalPacket) {
        val m = activeManifest ?: return
        val segIdx = pkt.segmentIndex.toInt()
        if (segIdx in rxCompletedSegs || segIdx >= m.segmentCount) return
        val expectedEncLen = try {
            TransferManifest.segmentLengthAt(m.totalEncodedBytes, m.segmentSize, segIdx) + 16
        } catch (_: Throwable) {
            return
        }
        if (pkt.segmentLength.toInt() != expectedEncLen) {
            rxBadCrcCount++
            return
        }

        val dec = rxDecoders[segIdx] ?: run {
            if (rxDecoders.size >= 4) return
            RaptorQCodec.SegmentDecoder(expectedEncLen, pkt.symbolSize).also { rxDecoders[segIdx] = it }
        }
        val decodedEnc = dec.pushWirePacket(pkt.payload)
        rxEstProgress = dec.estimatedProgress
        rxEstRemaining = dec.estimatedSymbolsRemaining

        if (decodedEnc != null) {
            rxDecoders.remove(segIdx)
            lifecycleScope.launch(Dispatchers.IO) {
                try {
                    val plainSeg = ProtocolCrypto.aesGcmDecrypt(
                        optKeys!!.segmentKey,
                        ProtocolCrypto.makeOpticalNonce(false, pkt.segmentIndex),
                        decodedEnc,
                        ProtocolPackets.buildOpticalAad(pkt.transferId, pkt.segmentIndex, 1)
                    )
                    StorageHelper.writeSegment(this@MainActivity, m.transferId, segIdx, plainSeg)
                    rxCompletedSegs.add(segIdx)
                    persistSessionCheckpoint(
                        tid = m.transferId,
                        role = "receiver",
                        mode = "optical",
                        state = "TRANSFERRING",
                        manifest = m,
                        completedSegs = rxCompletedSegs,
                        bytesVerified = minOf(m.totalPlainBytes, rxCompletedSegs.size.toLong() * m.segmentSize),
                        resumeOff = 0L
                    )
                    if (rxCompletedSegs.size >= m.segmentCount) {
                        finalizeBundleFromSegments(m)
                    }
                } catch (t: Throwable) {
                    StructuredLogger.log("error", "OpticalRx", "Decrypt segment failed: ${t.message}")
                }
            }
        }

        runOnUiThread {
            val pct = rxEstimatePct()
            activeProgressBar?.progress = pct
            val glare = if (rxGlare > 0.12) " • Glare: tilt screen" else ""
            val blur = if (rxSharpness in 0.1..7.9) " • Move closer" else ""
            activeStatusTv?.text = "~$pct% est. · Seg ${rxCompletedSegs.size}/${m.segmentCount}$glare$blur"
        }
    }

    private fun finalizeBundleFromSegments(m: TransferManifest) {
        runOnUiThread { stopCamera(); navigate(Screen.VERIFYING) }
        lifecycleScope.launch(Dispatchers.IO) {
            val assembledFile = StorageHelper.assembleSegmentsToFile(this@MainActivity, m.transferId, m.segmentCount)
            if (assembledFile == null) {
                withContext(Dispatchers.Main) { errorText = "Missing segment while reconstructing transfer."; navigate(Screen.FAILED) }
                return@launch
            }
            verifyAndSaveBundleStreamed(m, assembledFile)
        }
    }

    private fun rxEstimatePct(): Int {
        val m = activeManifest ?: return 0
        return (((rxCompletedSegs.size + rxEstProgress) / m.segmentCount.coerceAtLeast(1)) * 100f).toInt().coerceIn(0, 99)
    }

    // ---------- 7. TURBO FLOW (Browser Link default for PC/Web; Radar for Android-to-Android) ----------
    private fun renderTurboTarget(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_turbo_target, c, false)
        view.findViewById<View>(R.id.cardPeerWeb).setOnClickListener {
            peerKind = "web"
            startBrowserLink()
        }
        view.findViewById<View>(R.id.cardPeerAndroid).setOnClickListener {
            peerKind = "android"
            if (selectedUris.isNotEmpty()) {
                role = "sender"
                navigate(Screen.FILES)
            } else {
                navigate(Screen.ROLE)
            }
        }
        c.addView(view)
    }

    private fun renderTurboRadarScreen(c: LinearLayout, isReceiver: Boolean) {
        val view = layoutInflater.inflate(R.layout.screen_turbo_radar, c, false)
        view.findViewById<TextView>(R.id.tvRadarTitle).text =
            if (isReceiver) "Visible on Radar" else "Nearby phones"
        view.findViewById<TextView>(R.id.tvRadarSubtitle).text = if (isReceiver) {
            "Keep this screen open. The sender taps your phone on their Radar — no QR needed."
        } else {
            "Tap the receiver's phone below to connect directly over 5 GHz Wi-Fi Direct."
        }
        radarViewRef = view.findViewById<RadarView>(R.id.radarCanvas).apply {
            setState(active = true, discoveredCount = radarPeers.size)
        }
        radarStatusTvRef = view.findViewById<TextView>(R.id.tvRadarStatus).apply {
            text = formatRadarStatusLine()
        }
        radarPeersContainer = view.findViewById(R.id.radarPeersContainer)
        updateRadarPeersUi()

        val btnBle = view.findViewById<View>(R.id.btnRadarBleBoost)
        val bleEnabled = AppPrefs.isBleRadarEnabled(this)
        val needsBlePerm = if (isReceiver) !bleRadarHelper.hasAdvertisePermission() else !bleRadarHelper.hasScanPermission()
        if (bleEnabled && bleRadarHelper.hasBleHardware() && needsBlePerm) {
            btnBle.visibility = View.VISIBLE
            btnBle.setOnClickListener {
                val req = if (isReceiver) bleRadarHelper.requiredAdvertisePermissions() else bleRadarHelper.requiredScanPermissions()
                if (req.isNotEmpty()) blePermLauncher.launch(req)
            }
        } else {
            btnBle.visibility = View.GONE
        }

        view.findViewById<View>(R.id.btnRadarRetry).setOnClickListener {
            if (isReceiver) startTurboRadarReceiver() else startTurboRadarSenderScan()
        }
        view.findViewById<View>(R.id.btnRadarQrFallback).setOnClickListener {
            bleRadarHelper.stop()
            radarLinkManager.stop()
            val perms = buildTurboPermissions()
            if (isReceiver) requestAndGo(perms, Screen.TURBO_RX_SHOW_QR) { startTurboAndroidReceiver() }
            else requestAndGo(perms, Screen.TURBO_TX_SCAN_QR)
        }
        c.addView(view)
    }

    private fun formatRadarStatusLine(): String {
        val boost = bleBoostStatus
        return if (!boost.isNullOrBlank()) "$radarStatusText · $boost" else radarStatusText
    }

    private fun startBleBoostForReceiver() {
        bleBoostStatus = null
        if (!AppPrefs.isBleRadarEnabled(this)) return
        val devName = Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"
        bleRadarHelper.startAdvertising(
            displayName = devName,
            supports5Ghz = radarLinkManager.deviceSupports5Ghz,
            onStatus = { status ->
                bleBoostStatus = status
                radarStatusTvRef?.text = formatRadarStatusLine()
            }
        )
    }

    private fun startBleBoostForSender() {
        bleBeacons = emptyList()
        bleBoostStatus = null
        if (!AppPrefs.isBleRadarEnabled(this)) return
        val started = bleRadarHelper.startScanning(
            onBeaconsChanged = { list ->
                bleBeacons = list
                if (screen == Screen.TURBO_RADAR_TX) updateRadarPeersUi()
            },
            onNewBeaconDetected = {
                radarLinkManager.triggerImmediateDiscoveryBurst()
            }
        )
        if (started) {
            bleBoostStatus = "BLE boost active"
            radarStatusTvRef?.text = formatRadarStatusLine()
        }
    }

    private fun updateRadarPeersUi() {
        val container = radarPeersContainer ?: return
        container.removeAllViews()
        val combinedCount = maxOf(radarPeers.size, bleBeacons.size)
        radarViewRef?.setState(active = true, discoveredCount = combinedCount)
        if (screen == Screen.TURBO_RADAR_TX) {
            val matchedNames = mutableSetOf<String>()
            for (peer in radarPeers) {
                matchedNames.add(peer.displayName.lowercase())
                val bleMatch = bleBeacons.firstOrNull { it.displayName.equals(peer.displayName, ignoreCase = true) }
                val badge = buildString {
                    append(if (peer.supports5Ghz || bleMatch?.supports5Ghz == true) "5 GHz Wi-Fi Direct" else "Wi-Fi Direct")
                    if (bleMatch != null) append(" · BLE ${bleMatch.proximityLabel}")
                    else if (peer.verifiedService) append(" · PhotonShare")
                }
                container.addView(UiKit.infoRow(this, peer.displayName, "$badge · Ready to connect"))
                val btn = UiKit.primaryButton(this, "Connect to ${peer.displayName}") {
                    connectToRadarPeer(peer)
                }
                container.addView(btn)
            }
            val pendingBle = bleBeacons.filter { !matchedNames.contains(it.displayName.lowercase()) }
            for (b in pendingBle) {
                val band = if (b.supports5Ghz) "5 GHz" else "2.4 GHz"
                container.addView(
                    UiKit.infoRow(
                        this,
                        "${b.displayName} (detected via BLE)",
                        "$band · ${b.proximityLabel} · Locking Wi-Fi Direct…"
                    )
                )
            }
            if (radarPeers.isEmpty() && pendingBle.isEmpty()) {
                container.addView(UiKit.infoRow(this, "No phones found yet", "Open Turbo → Receive → Android phone on the other device."))
            }
        } else {
            container.addView(UiKit.infoRow(this, "This device", "${android.os.Build.MODEL} · ${if (radarLinkManager.deviceSupports5Ghz) "5 GHz capable" else "2.4 GHz"}"))
            if (!bleBoostStatus.isNullOrBlank()) {
                container.addView(UiKit.infoRow(this, "Discovery boost", "Bluetooth LE beacon active alongside Wi-Fi Direct"))
            }
            container.addView(UiKit.infoRow(this, "Security", "ECDH P-256 + AES-256-GCM + 6-digit code confirm"))
        }
    }

    private fun startTurboRadarReceiver() {
        transferJob?.cancel()
        radarStatusText = "Starting Wi-Fi Direct Radar…"
        radarStatusTvRef?.text = formatRadarStatusLine()
        radarPeers = emptyList()
        startBleBoostForReceiver()
        val devName = android.os.Build.MODEL?.takeIf { it.isNotBlank() } ?: "Android"
        radarLinkManager.startReceiverBroadcast(
            deviceLabel = devName,
            port = ProtocolConstants.TURBO_TCP_DEFAULT_PORT,
            onStatus = { status ->
                runOnUiThread {
                    radarStatusText = status
                    radarStatusTvRef?.text = formatRadarStatusLine()
                }
            },
            onGroupReady = { bandLabel, hostIp, _, _ ->
                activeRadarHostIp = hostIp
                turboLinkSummary = "Wi-Fi Direct · $bandLabel"
                runOnUiThread {
                    radarStatusText = "Ready on Radar ($bandLabel) — waiting for sender…"
                    radarStatusTvRef?.text = formatRadarStatusLine()
                }
                startRadarTcpAcceptLoop()
            },
            onPeerConnected = { info ->
                bleRadarHelper.stop()
                bleBoostStatus = null
                activeRadarHostIp = info.groupOwnerAddress?.hostAddress ?: activeRadarHostIp.ifBlank { "192.168.49.1" }
                val snap = radarLinkManager.readLinkSnapshot()
                turboLinkSummary = "${snap.transportLabel} · ${snap.bandLabel}" + if (snap.phyLinkMbps > 0) " · ${snap.phyLinkMbps} Mbps PHY" else ""
                runOnUiThread {
                    radarStatusText = "Peer joined — securing encrypted link…"
                    radarStatusTvRef?.text = formatRadarStatusLine()
                }
            },
            onError = { msg ->
                runOnUiThread {
                    radarStatusText = msg
                    radarStatusTvRef?.text = formatRadarStatusLine()
                }
            }
        )
    }

    private fun startRadarTcpAcceptLoop() {
        transferJob?.cancel()
        transferJob = lifecycleScope.launch {
            try {
                extraTurboLanes.forEach { try { it.close() } catch (_: Throwable) {} }
        extraTurboLanes.clear()
        turboActiveLaneCount = 1
        tcpTransport?.close()
                val tcp = TurboTcpTransport().also { tcpTransport = it }
                tcp.listen(ProtocolConstants.TURBO_TCP_DEFAULT_PORT)
                TransferForegroundService.startOrUpdate(this@MainActivity, "PhotonShare Turbo", "Radar listening (Wi-Fi Direct)", "turbo")
                tcp.accept()
                performRadarServerHandshake(tcp)
            } catch (t: Throwable) {
                if (isActive && screen != Screen.HOME) {
                    errorText = t.message ?: "Radar connection failed."
                    navigate(Screen.TURBO_CONN_FAILED)
                }
            }
        }
    }

    private suspend fun performRadarServerHandshake(tcp: TurboTcpTransport) {
        tcp.setReadTimeoutMs(10_000)
        val pairFrame = tcp.receiveFrame() ?: error("Sender disconnected before handshake")
        tcp.setReadTimeoutMs(0)
        if (pairFrame.type != ProtocolConstants.TYPE_PAIRING || pairFrame.payload.size > 4096) {
            error("Invalid Radar pairing request")
        }
        val reqObj = JSONObject(String(pairFrame.payload, Charsets.UTF_8))
        if (reqObj.optInt("v", -1) != ProtocolConstants.PROTOCOL_VERSION) {
            error("Protocol version mismatch")
        }
        val tidBytes = pairFrame.transferId.copyOf()
        require(tidBytes.size == ProtocolConstants.TRANSFER_ID_SIZE) { "Invalid Transfer ID size" }
        activeTidBytes = tidBytes
        activeTid = ProtocolCrypto.toHex(tidBytes)
        val senderPk = Base64.getUrlDecoder().decode(reqObj.getString("pk"))
        require(senderPk.size == 65 || senderPk.size == 91) { "Invalid peer public key" }

        val ecdh = ProtocolCrypto.generateEcdhKeyPair().also { turboEcdh = it }
        val rNonce = ProtocolCrypto.randomBytes(16).also { radarNonce = it }
        val b64 = Base64.getUrlEncoder().withoutPadding()
        val respJson = JSONObject()
            .put("v", ProtocolConstants.PROTOCOL_VERSION)
            .put("pk", b64.encodeToString(ProtocolCrypto.exportEcdhPublicKeyRaw(ecdh.public)))
            .put("sec", b64.encodeToString(rNonce))
            .put("name", android.os.Build.MODEL ?: "Android")
            .put("feat", ProtocolConstants.ANDROID_SUPPORTED_FEATURES)
            .toString()
        tcp.sendFrame(
            app.photonshare.protocol.TurboFrame(
                type = ProtocolConstants.TYPE_PAIRING,
                flags = 0,
                transferId = tidBytes,
                offset = 0uL,
                payload = respJson.toByteArray(Charsets.UTF_8)
            )
        )
        val shared = ProtocolCrypto.deriveEcdhSharedSecret(ecdh.private, senderPk)
        val keys = ProtocolCrypto.deriveTurboKeys(shared, rNonce, tidBytes)
        turboSessionKey = keys.sessionKey
        sasCode = keys.sasCode
        localSasOk = false
        peerSasOk = false
        val snap = radarLinkManager.readLinkSnapshot()
        turboLinkSummary = "${snap.transportLabel} · ${snap.bandLabel}" + if (snap.phyLinkMbps > 0) " · ${snap.phyLinkMbps} Mbps PHY" else ""
        withContext(Dispatchers.Main) { navigate(Screen.TURBO_SAS) }
        listenTurboTcpReceiverLoop(tcp, keys.sessionKey)
    }

    private fun startTurboRadarSenderScan() {
        transferJob?.cancel()
        radarPeers = emptyList()
        radarStatusText = "Scanning nearby PhotonShare devices…"
        startBleBoostForSender()
        radarStatusTvRef?.text = formatRadarStatusLine()
        updateRadarPeersUi()
        radarLinkManager.startSenderScan(
            onStatus = { status ->
                runOnUiThread {
                    radarStatusText = status
                    radarStatusTvRef?.text = formatRadarStatusLine()
                }
            },
            onPeersChanged = { list ->
                radarPeers = list
                if (screen == Screen.TURBO_RADAR_TX) updateRadarPeersUi()
            },
            onError = { msg ->
                runOnUiThread {
                    radarStatusText = msg
                    radarStatusTvRef?.text = formatRadarStatusLine()
                }
            }
        )
    }

    private fun connectToRadarPeer(peer: RadarPeer) {
        bleRadarHelper.stop()
        bleBoostStatus = null
        navigate(Screen.TURBO_CONNECTING)
        transferJob?.cancel()
        radarLinkManager.connectToPeer(
            peer = peer,
            onConnected = { info ->
                val hostIp = info.groupOwnerAddress?.hostAddress ?: "192.168.49.1"
                val port = peer.port.takeIf { it in 1..65535 } ?: ProtocolConstants.TURBO_TCP_DEFAULT_PORT
                turboPeerHost = hostIp
                turboPeerPort = port
                transferJob = lifecycleScope.launch {
                    try {
                        val snap = radarLinkManager.readLinkSnapshot()
                        turboLinkSummary = "${snap.transportLabel} · ${snap.bandLabel}" + if (snap.phyLinkMbps > 0) " · ${snap.phyLinkMbps} Mbps PHY" else ""
                        TransferForegroundService.startOrUpdate(this@MainActivity, "PhotonShare Turbo", "Connected via Wi-Fi Direct", "turbo")
                        // Brief retry loop while receiver's ServerSocket completes bind
                        var tcp: TurboTcpTransport? = null
                        var lastErr: Throwable? = null
                        for (attempt in 1..10) {
                            try {
                                val cand = TurboTcpTransport()
                                cand.connect(hostIp, port, 4_000)
                                tcp = cand
                                break
                            } catch (e: Throwable) {
                                lastErr = e
                                delay(400L)
                            }
                        }
                        val connected = tcp ?: throw (lastErr ?: IllegalStateException("Could not reach receiver TCP port"))
                        tcpTransport = connected
                        performRadarClientHandshake(connected)
                    } catch (t: Throwable) {
                        errorText = t.message ?: "Failed to connect over Wi-Fi Direct."
                        navigate(Screen.TURBO_CONN_FAILED)
                    }
                }
            },
            onError = { msg ->
                errorText = msg
                navigate(Screen.TURBO_CONN_FAILED)
            }
        )
    }

    private suspend fun performRadarClientHandshake(tcp: TurboTcpTransport) {
        val tidBytes = ProtocolCrypto.randomBytes(16)
        activeTidBytes = tidBytes
        activeTid = ProtocolCrypto.toHex(tidBytes)
        val ecdh = ProtocolCrypto.generateEcdhKeyPair().also { turboEcdh = it }
        val b64 = Base64.getUrlEncoder().withoutPadding()
        val reqJson = JSONObject()
            .put("v", ProtocolConstants.PROTOCOL_VERSION)
            .put("pk", b64.encodeToString(ProtocolCrypto.exportEcdhPublicKeyRaw(ecdh.public)))
            .put("name", android.os.Build.MODEL ?: "Android")
            .put("feat", ProtocolConstants.ANDROID_SUPPORTED_FEATURES)
            .toString()
        tcp.sendFrame(
            app.photonshare.protocol.TurboFrame(
                type = ProtocolConstants.TYPE_PAIRING,
                flags = 0,
                transferId = tidBytes,
                offset = 0uL,
                payload = reqJson.toByteArray(Charsets.UTF_8)
            )
        )
        val respFrame = tcp.receiveFrame() ?: error("Receiver disconnected during handshake")
        if (respFrame.type != ProtocolConstants.TYPE_PAIRING || !respFrame.transferId.contentEquals(tidBytes) || respFrame.payload.size > 4096) {
            error("Invalid Radar pairing response")
        }
        val respObj = JSONObject(String(respFrame.payload, Charsets.UTF_8))
        if (respObj.optInt("v", -1) != ProtocolConstants.PROTOCOL_VERSION) {
            error("Protocol version mismatch")
        }
        val peerPk = Base64.getUrlDecoder().decode(respObj.getString("pk"))
        val rNonce = Base64.getUrlDecoder().decode(respObj.getString("sec"))
        require(rNonce.size == 16) { "Invalid receiver session nonce" }
        radarNonce = rNonce
        require(peerPk.size == 65 || peerPk.size == 91) { "Invalid receiver public key" }
        val shared = ProtocolCrypto.deriveEcdhSharedSecret(ecdh.private, peerPk)
        val keys = ProtocolCrypto.deriveTurboKeys(shared, rNonce, tidBytes)
        turboSessionKey = keys.sessionKey
        sasCode = keys.sasCode
        localSasOk = false
        peerSasOk = false
        val snap = radarLinkManager.readLinkSnapshot()
        turboLinkSummary = "${snap.transportLabel} · ${snap.bandLabel}" + if (snap.phyLinkMbps > 0) " · ${snap.phyLinkMbps} Mbps PHY" else ""
        withContext(Dispatchers.Main) { navigate(Screen.TURBO_SAS) }
        listenTurboTcpSenderLoop(tcp, keys.sessionKey)
    }

    private fun renderTurboNetSetup(c: LinearLayout) = renderListScreen(
        c,
        "Connect to one network",
        "Same Wi-Fi/Ethernet router or phone hotspot. Zero internet or STUN/TURN servers are used."
    ) { items, actions ->
        items.addView(UiKit.infoRow(this, "1. Connect both devices", "Join the same router (PC Ethernet works!) or turn on your phone hotspot"))
        items.addView(UiKit.infoRow(this, "2. Browser Link (no webcam)", "Type a short link like http://192.168.1.x:8080/abc234 in any PC browser"))
        items.addView(UiKit.infoRow(this, "3. Encrypted WebRTC (QR)", "App-layer AES-256-GCM + 6-digit code; requires webcam or pasting reply"))
        actions.addView(UiKit.primaryButton(this, "Browser Link (no webcam needed)") {
            startBrowserLink()
        })
        actions.addView(UiKit.secondaryButton(this, "Encrypted WebRTC (QR pairing)") {
            if (role == "receiver") startTurboWebRtcReceiver()
            else requestAndGo(arrayOf(Manifest.permission.CAMERA), Screen.TURBO_TX_SCAN_QR)
        })
    }

    private fun startBrowserLink() {
        browserLinkServer?.stop()
        browserLinkServer = null
        browserLinkUrl = ""
        browserLinkAltUrls = emptyList()
        browserLinkQr = null
        browserLinkIncoming.clear()
        browserLinkStatus = "Preparing local Browser Link…"
        navigate(Screen.TURBO_BROWSER_LINK)

        lifecycleScope.launch {
            try {
                val ips = withContext(Dispatchers.IO) { localLinkManager.findLocalIpv4Addresses() }
                if (ips.isEmpty()) {
                    browserLinkStatus = "No local Wi-Fi or hotspot IP found. Connect to Wi-Fi or turn on hotspot, then retry."
                    browserLinkStatusTv?.text = browserLinkStatus
                    return@launch
                }
                val primaryIp = ips.first()
                val uploadDir = File(filesDir, "sessions/browser_link")
                val server = LocalBrowserLinkServer(
                    uploadTempDir = uploadDir,
                    maxUploadBytes = ProtocolConstants.MAX_FILE_SIZE_TURBO,
                    onStatus = { msg ->
                        runOnUiThread {
                            browserLinkStatus = msg
                            browserLinkStatusTv?.text = msg
                        }
                    },
                    onDownloadProgress = { sent, name ->
                        val now = System.currentTimeMillis()
                        if (now - lastUiTickMs >= 200L) {
                            lastUiTickMs = now
                            runOnUiThread {
                                browserLinkStatus = "Sending $name · ${formatBytes(sent)}"
                                browserLinkStatusTv?.text = browserLinkStatus
                            }
                        }
                    },
                    onPendingDevice = { remoteIp ->
                        runOnUiThread {
                            browserLinkStatus = "Device $remoteIp wants to connect — tap Allow below."
                            if (screen == Screen.TURBO_BROWSER_LINK) render()
                        }
                    },
                    onUploadComplete = { upload ->
                        lifecycleScope.launch(Dispatchers.IO) {
                            val (ok, saved) = StorageHelper.verifyAndSaveStreamedFile(
                                context = this@MainActivity,
                                encodedFile = upload.tempFile,
                                encodedOffset = 0L,
                                encodedSize = upload.sizeBytes,
                                expectedPlainSize = upload.sizeBytes,
                                expectedSha256 = upload.sha256,
                                compression = "none",
                                safeName = upload.safeName,
                                mimeType = "application/octet-stream",
                                replaceExisting = false
                            )
                            try { upload.tempFile.delete() } catch (_: Throwable) {}
                            runOnUiThread {
                                val line = if (ok) {
                                    "Saved: ${upload.displayName} (${formatBytes(upload.sizeBytes)}) · SHA-256 verified"
                                } else {
                                    "Failed check: ${upload.displayName} (not saved)"
                                }
                                browserLinkIncoming.add(0, line)
                                browserLinkStatus = line
                                if (ok && saved != null) {
                                    recordHistory(
                                        ProtocolCrypto.toHex(ProtocolCrypto.randomBytes(16)),
                                        "receiver", "turbo", listOf(upload.safeName),
                                        upload.sizeBytes, "COMPLETED", true, 100L
                                    )
                                }
                                if (screen == Screen.TURBO_BROWSER_LINK) render()
                            }
                        }
                    }
                )
                withContext(Dispatchers.IO) { server.start() }
                browserLinkServer = server
                val url = server.buildUrl(primaryIp)
                browserLinkUrl = url
                browserLinkAltUrls = ips.drop(1).map { server.buildUrl(it) }
                browserLinkQr = withContext(Dispatchers.Default) { QrBitmapGenerator.encodeTextQr(url, "M", 6) }
                browserLinkStatus = "Waiting for browser at $url"
                TransferForegroundService.startOrUpdate(this@MainActivity, "PhotonShare Browser Link", "Listening on $primaryIp:${server.boundPort}", "turbo")
                if (selectedUris.isNotEmpty()) {
                    val preloaded = selectedUris.toList()
                    selectedUris.clear()
                    selectedMeta = emptyList()
                    selectedTotalBytes = 0L
                    addUrisToBrowserLink(preloaded)
                }
                if (screen == Screen.TURBO_BROWSER_LINK) render()
            } catch (t: Throwable) {
                browserLinkStatus = "Could not start Browser Link: ${t.message}"
                browserLinkStatusTv?.text = browserLinkStatus
            }
        }
    }

    private fun addUrisToBrowserLink(uris: List<Uri>) {
        val srv = browserLinkServer ?: return
        lifecycleScope.launch(Dispatchers.IO) {
            uris.forEach { uri ->
                var name = "file_${System.currentTimeMillis()}"
                var size = 0L
                val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                try {
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cur ->
                        if (cur.moveToFirst()) {
                            name = cur.getString(0) ?: name
                            if (!cur.isNull(1)) size = cur.getLong(1)
                        }
                    }
                } catch (_: Throwable) {}
                val idx = srv.nextIndex()
                val safeName = FilenameSanitizer.sanitizeFilename(name, idx)
                val displayName = FilenameSanitizer.sanitizeDisplayName(name)
                val item = BrowserLinkFileItem(
                    index = idx,
                    displayName = displayName,
                    safeName = safeName,
                    mimeType = mime,
                    sizeBytes = size,
                    sha256 = "",
                    openStream = {
                        contentResolver.openInputStream(uri) ?: error("Source file handle lost: $displayName")
                    }
                )
                srv.addSharedFile(item)
                runOnUiThread { if (screen == Screen.TURBO_BROWSER_LINK) render() }

                // Compute SHA-256 asynchronously so picking large files never freezes the UI
                try {
                    val computed = contentResolver.openInputStream(uri)?.use { StorageHelper.sha256Stream(it) }
                    if (computed != null) {
                        srv.updateFileHash(idx, computed.second)
                        runOnUiThread { if (screen == Screen.TURBO_BROWSER_LINK) render() }
                    }
                } catch (_: Throwable) {}
            }
        }
    }

    private fun renderBrowserLink(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_browser_link, c, false)
        view.findViewById<TextView>(R.id.tvBrowserLinkUrl).text =
            browserLinkUrl.ifBlank { "Starting local address…" }
        val altTv = view.findViewById<TextView>(R.id.tvBrowserLinkAltUrls)
        if (browserLinkAltUrls.isNotEmpty()) {
            altTv.visibility = View.VISIBLE
            altTv.text = "Also try: ${browserLinkAltUrls.joinToString("\n")}"
        } else {
            altTv.visibility = View.GONE
        }

        val srv = browserLinkServer
        val pendingContainer = view.findViewById<LinearLayout>(R.id.browserLinkPendingContainer)
        val pending = srv?.getPendingDevices().orEmpty()
        if (srv != null && pending.isNotEmpty()) {
            pendingContainer.visibility = View.VISIBLE
            pending.forEach { ip ->
                pendingContainer.addView(UiKit.infoRow(this, "Approve device: $ip", "Tap Allow to let this browser send & receive"))
                pendingContainer.addView(UiKit.primaryButton(this, "Allow $ip") {
                    srv.approveDevice(ip)
                    render()
                })
                pendingContainer.addView(UiKit.textButton(this, "Block $ip", danger = true) {
                    srv.denyDevice(ip)
                    render()
                })
            }
        } else {
            pendingContainer.visibility = View.GONE
        }

        val approvedTv = view.findViewById<TextView>(R.id.tvBrowserLinkApproved)
        val approved = srv?.getApprovedDevices().orEmpty()
        if (approved.isNotEmpty()) {
            approvedTv.visibility = View.VISIBLE
            approvedTv.text = "Allowed: ${approved.joinToString(", ")}"
        } else {
            approvedTv.visibility = View.GONE
        }

        view.findViewById<View>(R.id.btnBrowserLinkPickFiles).setOnClickListener {
            pickFilesLauncher.launch(arrayOf("*/*"))
        }

        val sharedContainer = view.findViewById<LinearLayout>(R.id.browserLinkSharedContainer)
        val shared = srv?.listSharedFiles().orEmpty()
        if (srv != null && shared.isNotEmpty()) {
            sharedContainer.visibility = View.VISIBLE
            sharedContainer.addView(UiKit.subtitle(this, "Shared with browser (tap to remove):"))
            shared.forEach { item ->
                val hashNote = if (item.sha256.isNotEmpty()) "SHA-256 ready" else "Preparing hash…"
                sharedContainer.addView(UiKit.infoRow(this, item.displayName, "${formatBytes(item.sizeBytes)} · $hashNote", monoSub = true) {
                    srv.removeSharedFile(item.index)
                    render()
                })
            }
        } else {
            sharedContainer.visibility = View.GONE
        }

        val incomingContainer = view.findViewById<LinearLayout>(R.id.browserLinkIncomingContainer)
        if (browserLinkIncoming.isNotEmpty()) {
            incomingContainer.visibility = View.VISIBLE
            incomingContainer.addView(UiKit.subtitle(this, "Received from browser:"))
            browserLinkIncoming.take(5).forEach { line ->
                incomingContainer.addView(UiKit.infoRow(this, line, "Downloads/PhotonShare"))
            }
        } else {
            incomingContainer.visibility = View.GONE
        }

        browserLinkStatusTv = view.findViewById<TextView>(R.id.tvBrowserLinkStatus).apply {
            text = browserLinkStatus
        }

        val iv = view.findViewById<ImageView>(R.id.ivBrowserLinkQr)
        if (browserLinkQr != null) {
            iv.setImageBitmap(browserLinkQr)
            iv.visibility = View.VISIBLE
        } else {
            iv.visibility = View.GONE
        }

        view.findViewById<View>(R.id.btnBrowserLinkCopy).setOnClickListener {
            if (browserLinkUrl.isNotEmpty()) {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("PhotonShare Browser Link", browserLinkUrl))
                Toast.makeText(this, "Copied $browserLinkUrl", Toast.LENGTH_SHORT).show()
            }
        }
        view.findViewById<View>(R.id.btnBrowserLinkWebRtc).setOnClickListener {
            cleanupSession()
            peerKind = "web"
            navigate(Screen.ROLE)
        }
        view.findViewById<View>(R.id.btnBrowserLinkStop).setOnClickListener {
            cleanupSession()
            navigate(Screen.HOME)
        }
        c.addView(view)
    }

    private fun startTurboAndroidReceiver() {
        transferJob?.cancel()
        transferJob = lifecycleScope.launch {
            try {
                val hotspot = localLinkManager.startLocalOnlyHotspot().getOrThrow()
                val tcp = TurboTcpTransport().also { tcpTransport = it }
                val port = tcp.listen()
                val tidBytes = ProtocolCrypto.randomBytes(16)
                activeTidBytes = tidBytes
                activeTid = ProtocolCrypto.toHex(tidBytes)
                val ecdh = ProtocolCrypto.generateEcdhKeyPair().also { turboEcdh = it }
                val sec = ProtocolCrypto.randomBytes(16).also { turboQrSecret = it }
                val b64 = Base64.getUrlEncoder().withoutPadding()
                val json = JSONObject()
                    .put("v", ProtocolConstants.PROTOCOL_VERSION)
                    .put("m", "tcp")
                    .put("tid", b64.encodeToString(tidBytes))
                    .put("pk", b64.encodeToString(ProtocolCrypto.exportEcdhPublicKeyRaw(ecdh.public)))
                    .put("sec", b64.encodeToString(sec))
                    .put("host", hotspot.hostIp)
                    .put("port", port)
                    .put("ssid", hotspot.ssid)
                    .put("psk", hotspot.passphrase)
                    .put("feat", ProtocolConstants.ANDROID_SUPPORTED_FEATURES)
                    .toString()
                val uri = "photonshare://pair?data=${b64.encodeToString(json.toByteArray(Charsets.UTF_8))}"
                pairingTextFallback = uri
                pairingQrBitmap = withContext(Dispatchers.Default) { QrBitmapGenerator.encodeTextQr(uri, "M", 6) }
                render()

                TransferForegroundService.startOrUpdate(this@MainActivity, "PhotonShare Turbo", "Hosting local link", "turbo")
                tcp.accept()
                val pairFrame = tcp.receiveFrame() ?: error("Sender disconnected")
                if (pairFrame.type != ProtocolConstants.TYPE_PAIRING || !pairFrame.transferId.contentEquals(tidBytes) || pairFrame.payload.size > 4096) {
                    error("Invalid pairing frame from sender")
                }
                val senderPk = Base64.getUrlDecoder().decode(JSONObject(String(pairFrame.payload, Charsets.UTF_8)).getString("pk"))
                require(senderPk.size == 65 || senderPk.size == 91) { "Invalid peer public key" }
                val shared = ProtocolCrypto.deriveEcdhSharedSecret(ecdh.private, senderPk)
                val keys = ProtocolCrypto.deriveTurboKeys(shared, sec, tidBytes)
                turboSessionKey = keys.sessionKey
                sasCode = keys.sasCode
                pairingQrBitmap = null
                pairingTextFallback = ""
                localSasOk = false
                peerSasOk = false
                navigate(Screen.TURBO_SAS)
                listenTurboTcpReceiverLoop(tcp, keys.sessionKey)
            } catch (t: Throwable) {
                errorText = t.message ?: "Could not start Turbo hotspot"
                navigate(Screen.TURBO_CONN_FAILED)
            }
        }
    }

    private fun startTurboAndroidSenderFromQr(rawUri: String) {
        val dataB64 = rawUri.removePrefix("photonshare://pair?data=")
        val obj = try {
            val parsed = JSONObject(String(Base64.getUrlDecoder().decode(dataB64), Charsets.UTF_8))
            if (parsed.optInt("v") != ProtocolConstants.PROTOCOL_VERSION || parsed.optString("m") != "tcp") {
                throw IllegalArgumentException("Unsupported pairing version or mode")
            }
            val p = parsed.getInt("port")
            if (p !in 1..65535) throw IllegalArgumentException("Invalid port")
            parsed
        } catch (_: Throwable) {
            navigate(Screen.TURBO_INVALID_QR)
            return
        }
        stopCamera()
        navigate(Screen.TURBO_CONNECTING)
        transferJob?.cancel()
        transferJob = lifecycleScope.launch {
            try {
                val tidBytes = Base64.getUrlDecoder().decode(obj.getString("tid"))
                activeTidBytes = tidBytes
                activeTid = ProtocolCrypto.toHex(tidBytes)
                val peerPk = Base64.getUrlDecoder().decode(obj.getString("pk"))
                val sec = Base64.getUrlDecoder().decode(obj.getString("sec"))
                val host = obj.getString("host")
                val port = obj.getInt("port")
                turboPeerHost = host
                turboPeerPort = port
                val ssid = obj.optString("ssid", "")
                val psk = obj.optString("psk", "")

                val link = if (ssid.isNotEmpty()) WifiJoiner.joinHotspot(this@MainActivity, ssid, psk) else null
                wifiLink = link
                val tcp = TurboTcpTransport().also { tcpTransport = it }
                tcp.connect(host, port, 12_000, link?.network?.socketFactory)

                val ecdh = ProtocolCrypto.generateEcdhKeyPair().also { turboEcdh = it }
                val b64 = Base64.getUrlEncoder().withoutPadding()
                val replyJson = JSONObject().put("pk", b64.encodeToString(ProtocolCrypto.exportEcdhPublicKeyRaw(ecdh.public))).toString()
                tcp.sendFrame(
                    app.photonshare.protocol.TurboFrame(
                        type = ProtocolConstants.TYPE_PAIRING,
                        flags = 0,
                        transferId = tidBytes,
                        offset = 0uL,
                        payload = replyJson.toByteArray(Charsets.UTF_8)
                    )
                )
                val shared = ProtocolCrypto.deriveEcdhSharedSecret(ecdh.private, peerPk)
                val keys = ProtocolCrypto.deriveTurboKeys(shared, sec, tidBytes)
                turboSessionKey = keys.sessionKey
                sasCode = keys.sasCode
                localSasOk = false
                peerSasOk = false
                navigate(Screen.TURBO_SAS)
                listenTurboTcpSenderLoop(tcp, keys.sessionKey)
            } catch (t: Throwable) {
                errorText = t.message ?: "Could not connect to receiver"
                navigate(Screen.TURBO_CONN_FAILED)
            }
        }
    }

    private suspend fun prepareIncomingManifestResume(m: TransferManifest) {
        activeManifest = m
        totalBytes = m.totalEncodedBytes
        rxTotalPlainBytes = m.totalPlainBytes
        turboFinalizing.set(false)
        pendingResumeOffset = 0L
        pendingResumePrefixSha = ""
        val saved = withContext(Dispatchers.IO) {
            try { db.sessionDao().getById(m.transferId) } catch (_: Throwable) { null }
        }
        if (saved != null && !saved.manifestJson.isNullOrBlank()) {
            val savedRes = TransferManifest.parseAndValidate(saved.manifestJson.toByteArray(Charsets.UTF_8))
            if (savedRes is DecodeResult.Ok &&
                savedRes.value.bundleSha256 == m.bundleSha256 &&
                savedRes.value.totalEncodedBytes == m.totalEncodedBytes
            ) {
                val partFile = StorageHelper.turboPartFile(this@MainActivity, m.transferId)
                val savedLen = if (partFile.exists()) partFile.length() else 0L
                if (savedLen in 1 until m.totalEncodedBytes) {
                    val prefixSha = withContext(Dispatchers.IO) {
                        try { StorageHelper.sha256FilePrefix(partFile, savedLen) } catch (_: Throwable) { "" }
                    }
                    if (prefixSha.length == 64) {
                        pendingResumeOffset = savedLen
                        pendingResumePrefixSha = prefixSha
                    }
                }
            }
        }
    }

    private fun parseAcceptMessage(txt: String): Pair<Long, String?> {
        val parts = txt.split(':')
        val off = parts.getOrNull(1)?.toLongOrNull()?.coerceAtLeast(0L) ?: 0L
        val prefix = parts.getOrNull(2)?.lowercase()?.takeIf { p ->
            p.length == 64 && p.all { ch -> ch in '0'..'9' || ch in 'a'..'f' }
        }
        return off to prefix
    }

    private fun listenTurboTcpReceiverLoop(tcp: TurboTcpTransport, sessionKey: ByteArray) {
        lifecycleScope.launch(Dispatchers.IO) {
            lastDbCheckpointBytes = 0L
            turboIncrementalSha = null
            val rxMaxQueueSlots = 24
            val rxEstimatedSlotBytes = 512L * 1024L
            val rxMaxQueueBytes = rxMaxQueueSlots * rxEstimatedSlotBytes
            val diskQueue = Channel<Pair<Long, ByteArray>>(capacity = rxMaxQueueSlots)
            val queuedBytes = AtomicLong(0L)
            val diskWrittenTotal = AtomicLong(0L)
            val netRxTotal = AtomicLong(0L)
            var diskWriterJob: Job? = null
            var telemetryJob: Job? = null
            var writer: StorageHelper.TurboStreamWriter? = null
            var writerError: Throwable? = null
            var singlePlainUncompressed = false
            var lastCtrlSentMs = 0L
            var expectedRxOffset = -1L
            var multiStreamWatermark: RangeWatermark? = null
            val multiStreamActive = AtomicBoolean(false)
            val extraLaneJobs = CopyOnWriteArrayList<Job>()
            var extraAcceptorJob: Job? = null
            val multiCompleteSignal = Channel<Unit>(capacity = 1)

            suspend fun sendCtrlTelemetry(force: Boolean = false) {
                val m = activeManifest ?: return
                val now = System.currentTimeMillis()
                if (!force && now - lastCtrlSentMs < 250L) return
                lastCtrlSentMs = now
                val el = ((now - transferStartMs) / 1000.0).coerceAtLeast(0.1)
                val qBytes = queuedBytes.get().coerceAtLeast(0L)
                val qPct = ((qBytes * 100L) / rxMaxQueueBytes.coerceAtLeast(1L)).toInt().coerceIn(0, 100)
                val freeBuf = (rxMaxQueueBytes - qBytes).coerceAtLeast(0L)
                val diskBps = (diskWrittenTotal.get() / el).toLong()
                val netBps = (netRxTotal.get() / el).toLong()
                turboQueuePct = qPct
                val ctrlJson = JSONObject()
                    .put("free", freeBuf)
                    .put("q", qPct)
                    .put("disk", diskBps)
                    .put("net", netBps)
                    .put("done", progressBytes)
                    .toString()
                try {
                    tcp.sendEncryptedFrame(
                        sessionKey, "R2S1", ProtocolConstants.TYPE_RESUME, activeTidBytes, 0uL,
                        "CTRL:$ctrlJson".toByteArray(Charsets.UTF_8),
                        flushNow = true
                    )
                } catch (_: Throwable) {
                }
            }

            fun startDiskPipeline(m: TransferManifest, initialOff: Long) {
                if (diskWriterJob != null) return
                val canMulti = m.totalEncodedBytes >= MultiStreamConfig.MIN_MULTI_STREAM_BYTES
                if (multiStreamWatermark == null) multiStreamWatermark = RangeWatermark(initialOff)
                singlePlainUncompressed = !canMulti && m.files.size == 1 && m.files[0].compression == "none" && initialOff == 0L
                val partFile = StorageHelper.turboPartFile(this@MainActivity, m.transferId)
                val canPrealloc = initialOff == 0L && StorageHelper.hasSpaceFor(this@MainActivity, m.totalEncodedBytes)
                writer = StorageHelper.TurboStreamWriter(
                    file = partFile,
                    expectedTotalBytes = m.totalEncodedBytes,
                    initialOffset = initialOff,
                    preallocate = canPrealloc,
                    trackIncrementalSha = singlePlainUncompressed
                )
                diskWriterJob = launch(Dispatchers.IO) {
                    var lastDiskTick = System.currentTimeMillis()
                    var lastDiskBytes = initialOff
                    try {
                        for ((writeOff, data) in diskQueue) {
                            val w = writer ?: error("Stream writer closed")
                            val wm = multiStreamWatermark
                            val writtenEnd = if (multiStreamActive.get() && wm != null) {
                                w.writeAt(writeOff, data, data.size)
                                wm.record(writeOff, data.size)
                            } else {
                                w.write(writeOff, data, data.size)
                                wm?.record(writeOff, data.size) ?: (writeOff + data.size)
                            }
                            queuedBytes.addAndGet(-data.size.toLong())
                            diskWrittenTotal.addAndGet(data.size.toLong())
                            progressBytes = writtenEnd
                            w.syncIfLarge(16L * 1024L * 1024L)
                            if (writtenEnd - lastDbCheckpointBytes >= 8L * 1024L * 1024L || writtenEnd >= m.totalEncodedBytes) {
                                lastDbCheckpointBytes = writtenEnd
                                persistSessionCheckpoint(m.transferId, "receiver", "turbo", "TRANSFERRING", m, emptySet(), writtenEnd, writtenEnd)
                            }
                            val now = System.currentTimeMillis()
                            if (writtenEnd >= m.totalEncodedBytes) {
                                multiCompleteSignal.trySend(Unit)
                            }
                            if (now - lastDiskTick >= 200L || writtenEnd >= m.totalEncodedBytes) {
                                val el = ((now - transferStartMs) / 1000.0).coerceAtLeast(0.1)
                                val displayBytes = if (multiStreamActive.get() && wm != null) (initialOff + wm.totalBytesReceived()).coerceAtMost(m.totalEncodedBytes) else writtenEnd
                                speedBps = (displayBytes - resumeOffset).coerceAtLeast(0L) / el
                                val instDisk = ((displayBytes - lastDiskBytes) * 1000.0) / (now - lastDiskTick).coerceAtLeast(1L)
                                lastDiskTick = now
                                lastDiskBytes = displayBytes
                                val qPct = ((queuedBytes.get().coerceAtLeast(0L) * 100L) / rxMaxQueueBytes.coerceAtLeast(1L)).toInt().coerceIn(0, 100)
                                turboQueuePct = qPct
                                turboBottleneckLabel = if (qPct >= 75) PipelineBottleneck.STORAGE_RX.label
                                    else if (instDisk > 0 && speedBps < instDisk * 0.65) PipelineBottleneck.NETWORK.label
                                    else PipelineBottleneck.BALANCED.label
                                withContext(Dispatchers.Main) {
                                    val pct = if (totalBytes > 0) ((displayBytes * 100) / totalBytes).toInt() else 100
                                    activeProgressBar?.progress = pct
                                    activeStatusTv?.text = "$pct% · ${formatBytes(displayBytes)} / ${formatBytes(totalBytes)} · ${formatBytes(speedBps.toLong())}/s"
                                }
                            }
                        }
                    } catch (t: Throwable) {
                        writerError = t
                    }
                }
                telemetryJob = launch(Dispatchers.IO) {
                    while (isActive && writerError == null) {
                        delay(250L)
                        sendCtrlTelemetry(force = false)
                    }
                }
            }

            suspend fun finalizeMultiIfReady(m: TransferManifest) {
                val wm = multiStreamWatermark ?: return
                if (wm.contiguousOffset() >= m.totalEncodedBytes && turboFinalizing.compareAndSet(false, true)) {
                    extraAcceptorJob?.cancel()
                    diskQueue.close()
                    telemetryJob?.cancel()
                    diskWriterJob?.join()
                    val incSha = writer?.finishAndTrim(m.totalEncodedBytes)
                    writer?.close()
                    writer = null
                    val wErr = writerError
                    if (wErr != null) {
                        errorText = wErr.message ?: "Disk write error during Turbo transfer."
                        withContext(Dispatchers.Main) { navigate(Screen.FAILED) }
                        return
                    }
                    if (singlePlainUncompressed) turboIncrementalSha = incSha
                    withContext(Dispatchers.Main) { navigate(Screen.VERIFYING) }
                    tcp.setReadTimeoutMs(0)
                    val partFile = StorageHelper.turboPartFile(this@MainActivity, m.transferId)
                    val allOk = verifyAndSaveBundleStreamed(m, partFile)
                    tcp.sendEncryptedFrame(
                        sessionKey, "R2S1", ProtocolConstants.TYPE_COMPLETION, activeTidBytes, 0uL,
                        JSONObject().put("verified", allOk).toString().toByteArray(Charsets.UTF_8)
                    )
                }
            }

            fun startExtraLaneAcceptor(m: TransferManifest) {
                if (extraAcceptorJob != null || m.totalEncodedBytes < MultiStreamConfig.MIN_MULTI_STREAM_BYTES) return
                extraAcceptorJob = launch(Dispatchers.IO) {
                    val maxExtras = MultiStreamConfig.DEFAULT_LANE_COUNT - 1
                    val usedLaneIndices = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
                    val activeExtraCount = java.util.concurrent.atomic.AtomicInteger(0)
                    var attempts = 0
                    val maxAttempts = 8
                    while (isActive && !turboFinalizing.get() && usedLaneIndices.size < maxExtras && attempts < maxAttempts) {
                        val extra = tcp.acceptAdditionalLaneBlocking(4_500) ?: break
                        attempts++
                        val laneJob = launch(Dispatchers.IO) {
                            var boundLaneIdx = -1
                            var addedToPool = false
                            try {
                                // Enforce short timeout before authentication to prevent silent socket DoS
                                extra.setReadTimeoutMs(4_000)
                                val bind = try { extra.receiveFrameBlocking() } catch (_: Throwable) { null } ?: return@launch
                                val laneIdx = bind.offset.toInt()
                                if (bind.type != ProtocolConstants.TYPE_PAIRING ||
                                    !bind.transferId.contentEquals(activeTidBytes) ||
                                    laneIdx !in 1 until MultiStreamConfig.MAX_LANE_COUNT
                                ) {
                                    return@launch
                                }
                                val dir = MultiStreamConfig.senderDirection(laneIdx)
                                val bindPt = try {
                                    String(extra.decryptFramePayload(sessionKey, dir, bind), Charsets.UTF_8)
                                } catch (_: Throwable) {
                                    return@launch
                                }
                                if (bindPt != "LANE:$laneIdx") {
                                    return@launch
                                }
                                // Reject duplicate lane claims strictly so AES-GCM (key, dir, seq) tuples stay unique
                                if (!usedLaneIndices.add(laneIdx)) {
                                    StructuredLogger.log("warn", "MultiStream", "Rejected duplicate lane $laneIdx claim")
                                    return@launch
                                }
                                boundLaneIdx = laneIdx
                                extraTurboLanes.add(extra)
                                addedToPool = true
                                multiStreamActive.set(true)
                                turboActiveLaneCount = 1 + activeExtraCount.incrementAndGet()
                                StructuredLogger.log("info", "MultiStream", "Parallel TCP lane $laneIdx attached")
                                extra.setReadTimeoutMs(15_000)
                                while (isActive && !turboFinalizing.get()) {
                                    val lf = try { extra.receiveFrameBlocking() } catch (_: Throwable) { null } ?: break
                                    if (!lf.transferId.contentEquals(activeTidBytes)) break
                                    val lpt = try { extra.decryptFramePayload(sessionKey, dir, lf) } catch (_: Throwable) { break }
                                    if (lf.type == ProtocolConstants.TYPE_DATA) {
                                        val off = lf.offset.toLong()
                                        if (off < 0L || off + lpt.size > m.totalEncodedBytes) break
                                        netRxTotal.addAndGet(lpt.size.toLong())
                                        val curQ = queuedBytes.addAndGet(lpt.size.toLong())
                                        if (curQ > rxMaxQueueBytes * 3 / 4) {
                                            sendCtrlTelemetry(force = true)
                                        }
                                        diskQueue.send(off to lpt)
                                    }
                                }
                            } finally {
                                if (addedToPool) {
                                    extraTurboLanes.remove(extra)
                                    turboActiveLaneCount = 1 + activeExtraCount.decrementAndGet().coerceAtLeast(0)
                                }
                                if (boundLaneIdx > 0) usedLaneIndices.remove(boundLaneIdx)
                                extra.close()
                            }
                        }
                        extraLaneJobs.add(laneJob)
                    }
                }
            }

            val completionWatcher = launch(Dispatchers.IO) {
                for (@Suppress("UNUSED_VARIABLE") unit in multiCompleteSignal) {
                    val m = activeManifest ?: continue
                    finalizeMultiIfReady(m)
                }
            }

            try {
                while (isActive) {
                    val frame = try { tcp.receiveFrameBlocking() } catch (_: Throwable) { null } ?: break
                    if (!frame.transferId.contentEquals(activeTidBytes)) break
                    val pt = try { tcp.decryptFramePayload(sessionKey, "S2R1", frame) } catch (_: Throwable) { break }
                    when (frame.type) {
                        ProtocolConstants.TYPE_RESUME -> {
                            val txt = String(pt, Charsets.UTF_8)
                            if (txt == "SAS_OK") {
                                peerSasOk = true
                            }
                            // "HB" keepalive frames simply keep the active TCP socket timeout refreshed
                        }
                        ProtocolConstants.TYPE_MANIFEST -> {
                            if (!localSasOk || !peerSasOk) continue
                            val mRes = TransferManifest.parseAndValidate(pt)
                            if (mRes is DecodeResult.Ok) {
                                prepareIncomingManifestResume(mRes.value)
                                withContext(Dispatchers.Main) {
                                    if (!StorageHelper.hasSpaceFor(this@MainActivity, mRes.value.totalPlainBytes)) {
                                        navigate(Screen.LOW_STORAGE)
                                    } else {
                                        navigate(Screen.APPROVE)
                                    }
                                }
                            }
                        }
                        ProtocolConstants.TYPE_DATA -> {
                            val m = activeManifest ?: continue
                            if (!localSasOk || !peerSasOk || !rxApproved) continue
                            val writeOff = frame.offset.toLong()
                            if (awaitingFirstTurboData && writeOff == 0L && progressBytes > 0L) {
                                StorageHelper.truncateTurboPartial(this@MainActivity, m.transferId, 0L)
                                progressBytes = 0L
                                resumeOffset = 0L
                                lastDbCheckpointBytes = 0L
                                expectedRxOffset = 0L
                            }
                            if (expectedRxOffset < 0L) {
                                expectedRxOffset = if (awaitingFirstTurboData && writeOff == 0L) 0L else progressBytes
                            }
                            if (awaitingFirstTurboData) {
                                startDiskPipeline(m, expectedRxOffset)
                            }
                            awaitingFirstTurboData = false
                            if (diskWriterJob == null) startDiskPipeline(m, expectedRxOffset)
                            startExtraLaneAcceptor(m)
                            tcp.setReadTimeoutMs(if (paused) 0 else 15_000)

                            if (!multiStreamActive.get() && writeOff != expectedRxOffset) {
                                errorText = "Unexpected data offset rejected during Turbo transfer."
                                withContext(Dispatchers.Main) { navigate(Screen.FAILED) }
                                break
                            }
                            if (writeOff < 0L || writeOff + pt.size > m.totalEncodedBytes) {
                                errorText = "Unexpected data offset rejected during Turbo transfer."
                                withContext(Dispatchers.Main) { navigate(Screen.FAILED) }
                                break
                            }
                            if (!multiStreamActive.get()) expectedRxOffset += pt.size
                            netRxTotal.addAndGet(pt.size.toLong())
                            val curQ = queuedBytes.addAndGet(pt.size.toLong())
                            if (curQ > rxMaxQueueBytes * 3 / 4) {
                                sendCtrlTelemetry(force = true)
                            }
                            diskQueue.send(writeOff to pt)
                            if (!multiStreamActive.get() && writeOff + pt.size >= m.totalEncodedBytes) {
                                finalizeMultiIfReady(m)
                                break
                            }
                        }
                    }
                }
                // Wait briefly for parallel lanes if lane 0 finished its last stripe before lanes 1/2
                if (multiStreamActive.get() && !turboFinalizing.get()) {
                    extraLaneJobs.forEach { try { it.join() } catch (_: Throwable) {} }
                    activeManifest?.let { finalizeMultiIfReady(it) }
                }
            } finally {
                extraAcceptorJob?.cancel()
                extraLaneJobs.forEach { it.cancel() }
                completionWatcher.cancel()
                multiCompleteSignal.close()
                telemetryJob?.cancel()
                diskQueue.close()
                try { diskWriterJob?.cancel() } catch (_: Throwable) {}
                try { writer?.close() } catch (_: Throwable) {}
            }
            val m = activeManifest
            if (isActive && m != null && progressBytes < m.totalEncodedBytes && (screen == Screen.TRANSFERRING || screen == Screen.PAUSED)) {
                persistSessionCheckpoint(m.transferId, "receiver", "turbo", "PAUSED", m, emptySet(), progressBytes, progressBytes)
                withContext(Dispatchers.Main) {
                    errorText = "Connection dropped at ${formatBytes(progressBytes)}. Reconnect on Radar to resume from byte offset $progressBytes."
                    navigate(Screen.TURBO_CONN_FAILED)
                }
            }
        }
    }

    private fun listenTurboTcpSenderLoop(tcp: TurboTcpTransport, sessionKey: ByteArray) {
        lifecycleScope.launch(Dispatchers.IO) {
            while (isActive) {
                val frame = try { tcp.receiveFrameBlocking() } catch (_: Throwable) { null } ?: break
                if (!frame.transferId.contentEquals(activeTidBytes)) break
                val pt = try { tcp.decryptFramePayload(sessionKey, "R2S1", frame) } catch (_: Throwable) { break }
                when (frame.type) {
                    ProtocolConstants.TYPE_RESUME -> {
                        val txt = String(pt, Charsets.UTF_8)
                        when {
                            txt == "SAS_OK" -> {
                                peerSasOk = true
                                if (localSasOk) sendTurboManifestAndWait()
                            }
                            !localSasOk || !peerSasOk -> continue
                            txt.startsWith("CTRL:") -> {
                                try {
                                    val o = JSONObject(txt.removePrefix("CTRL:"))
                                    val done = o.optLong("done", 0L)
                                    peerConfirmedBytes.updateAndGet { prev -> maxOf(prev, done) }
                                    val tel = ReceiverTelemetry(
                                        freeBufferBytes = o.optLong("free", 0L),
                                        queueOccupancyPct = o.optInt("q", 0),
                                        diskWriteBps = o.optLong("disk", 0L),
                                        rxNetBps = o.optLong("net", 0L),
                                        committedBytes = done,
                                        timestampMs = System.currentTimeMillis()
                                    )
                                    adaptiveController.onPeerTelemetry(tel)
                                    turboQueuePct = tel.queueOccupancyPct
                                } catch (_: Throwable) {
                                }
                            }
                            txt == "DECLINED" -> withContext(Dispatchers.Main) { navigate(Screen.TURBO_DECLINED) }
                            txt.startsWith("ACCEPT") -> {
                                val (off, prefixSha) = parseAcceptMessage(txt)
                                startTurboSenderStream(off, prefixSha)
                            }
                        }
                    }
                    ProtocolConstants.TYPE_COMPLETION -> {
                        if (!localSasOk || !peerSasOk) continue
                        val ok = try { JSONObject(String(pt, Charsets.UTF_8)).optBoolean("verified", false) } catch (_: Throwable) { false }
                        val m = activeManifest
                        if (ok && m != null) {
                            withContext(Dispatchers.IO) {
                                StorageHelper.deleteSessionFiles(this@MainActivity, m.transferId)
                                try { db.sessionDao().deleteById(m.transferId) } catch (_: Throwable) {}
                            }
                            val dur = (System.currentTimeMillis() - transferStartMs).coerceAtLeast(100L)
                            recordHistory(m.transferId, "sender", "turbo", m.files.map { it.safeName }, m.totalPlainBytes, "COMPLETED", true, dur)
                        }
                        withContext(Dispatchers.Main) {
                            navigate(if (ok) Screen.VERIFIED else Screen.FAILED)
                        }
                        break
                    }
                }
            }
        }
    }

    private fun startTurboWebRtcReceiver() {
        navigate(Screen.TURBO_RX_SHOW_QR)
        lifecycleScope.launch {
            try {
                val tidBytes = ProtocolCrypto.randomBytes(16)
                activeTidBytes = tidBytes
                activeTid = ProtocolCrypto.toHex(tidBytes)
                val ecdh = ProtocolCrypto.generateEcdhKeyPair().also { turboEcdh = it }
                val sec = ProtocolCrypto.randomBytes(16).also { turboQrSecret = it }
                val rtc = createWebRtcTransport().also { webRtcTransport = it }
                val sdp = rtc.createOfferWithCandidates()
                val b64 = Base64.getUrlEncoder().withoutPadding()
                val obj = JSONObject()
                    .put("v", 1).put("m", "webrtc")
                    .put("tid", b64.encodeToString(tidBytes))
                    .put("pk", b64.encodeToString(ProtocolCrypto.exportEcdhPublicKeyRaw(ecdh.public)))
                    .put("sec", b64.encodeToString(sec))
                    .put("sdp", sdp)
                    .put("feat", ProtocolConstants.ANDROID_SUPPORTED_FEATURES)
                val uri = "photonshare://offer?data=${b64.encodeToString(obj.toString().toByteArray(Charsets.UTF_8))}"
                pairingTextFallback = uri
                pairingQrBitmap = withContext(Dispatchers.Default) {
                    try { QrBitmapGenerator.encodeTextQr(uri, "L", 4) } catch (_: Throwable) { null }
                }
                render()
            } catch (t: Throwable) {
                errorText = t.message ?: "Could not create WebRTC offer"
                navigate(Screen.TURBO_CONN_FAILED)
            }
        }
    }

    private fun createWebRtcTransport(): TurboWebRtcTransport {
        rxBufStream = ByteArrayOutputStream()
        rtcRxJob?.cancel()
        rtcRxChannel?.close()
        val ch = Channel<Pair<app.photonshare.protocol.TurboFrame, ByteArray>>(Channel.UNLIMITED)
        rtcRxChannel = ch
        rtcRxJob = lifecycleScope.launch(Dispatchers.IO) {
            for ((frame, pt) in ch) {
                processWebRtcDecryptedFrame(frame, pt)
            }
        }
        return TurboWebRtcTransport(
            context = this,
            onMessage = { slice -> handleWebRtcBytes(slice) },
            onStateChange = { state ->
                if (state == DataChannel.State.OPEN) {
                    runOnUiThread {
                        pairingQrBitmap = null
                        pairingTextFallback = ""
                        localSasOk = false
                        peerSasOk = false
                        navigate(Screen.TURBO_SAS)
                    }
                } else if (state == DataChannel.State.CLOSED) {
                    val m = activeManifest
                    if (m != null && role == "receiver" && progressBytes < m.totalEncodedBytes &&
                        (screen == Screen.TRANSFERRING || screen == Screen.PAUSED)
                    ) {
                        persistSessionCheckpoint(m.transferId, "receiver", "turbo", "PAUSED", m, emptySet(), progressBytes, progressBytes)
                        runOnUiThread {
                            errorText = "Connection dropped at ${formatBytes(progressBytes)}. Pair again to resume from byte offset $progressBytes."
                            navigate(Screen.TURBO_CONN_FAILED)
                        }
                    }
                }
            }
        )
    }

    private suspend fun processWebRtcDecryptedFrame(frame: app.photonshare.protocol.TurboFrame, pt: ByteArray) {
        when (frame.type) {
            ProtocolConstants.TYPE_RESUME -> {
                val txt = String(pt, Charsets.UTF_8)
                when {
                    txt == "SAS_OK" -> {
                        peerSasOk = true
                        if (role == "sender" && localSasOk) {
                            withContext(Dispatchers.Main) { sendTurboManifestAndWait() }
                        }
                    }
                    !localSasOk || !peerSasOk -> Unit
                    txt == "DECLINED" -> withContext(Dispatchers.Main) { navigate(Screen.TURBO_DECLINED) }
                    txt.startsWith("ACCEPT") -> {
                        val (off, prefixSha) = parseAcceptMessage(txt)
                        startTurboSenderStream(off, prefixSha)
                    }
                }
            }
            ProtocolConstants.TYPE_MANIFEST -> {
                if (!localSasOk || !peerSasOk) return
                val mRes = TransferManifest.parseAndValidate(pt)
                if (mRes is DecodeResult.Ok) {
                    prepareIncomingManifestResume(mRes.value)
                    withContext(Dispatchers.Main) {
                        navigate(if (StorageHelper.hasSpaceFor(this@MainActivity, mRes.value.totalPlainBytes)) Screen.APPROVE else Screen.LOW_STORAGE)
                    }
                }
            }
            ProtocolConstants.TYPE_DATA -> {
                val m = activeManifest ?: return
                if (!localSasOk || !peerSasOk || !rxApproved) return
                val writeOff = frame.offset.toLong()
                if (awaitingFirstTurboData && writeOff == 0L && progressBytes > 0L) {
                    StorageHelper.truncateTurboPartial(this@MainActivity, m.transferId, 0L)
                    progressBytes = 0L
                    resumeOffset = 0L
                    lastDbCheckpointBytes = 0L
                }
                awaitingFirstTurboData = false
                if (writeOff != progressBytes || writeOff < 0L || writeOff + pt.size > m.totalEncodedBytes) {
                    errorText = "Unexpected data offset rejected during WebRTC transfer."
                    withContext(Dispatchers.Main) { navigate(Screen.FAILED) }
                    return
                }
                StorageHelper.writeTurboChunk(this@MainActivity, m.transferId, writeOff, pt)
                progressBytes = writeOff + pt.size
                if (progressBytes - lastDbCheckpointBytes >= 2L * 1024L * 1024L || progressBytes >= m.totalEncodedBytes) {
                    lastDbCheckpointBytes = progressBytes
                    persistSessionCheckpoint(m.transferId, "receiver", "turbo", "TRANSFERRING", m, emptySet(), progressBytes, progressBytes)
                }
                val now = System.currentTimeMillis()
                if (now - lastUiTickMs >= 100L || progressBytes >= m.totalEncodedBytes) {
                    lastUiTickMs = now
                    val el = ((now - transferStartMs) / 1000.0).coerceAtLeast(0.1)
                    speedBps = (progressBytes - resumeOffset).coerceAtLeast(0L) / el
                    val pct = if (totalBytes > 0) ((progressBytes * 100) / totalBytes).toInt() else 100
                    withContext(Dispatchers.Main) {
                        activeProgressBar?.progress = pct
                        activeStatusTv?.text = "$pct% · ${formatBytes(progressBytes)} / ${formatBytes(totalBytes)} · ${formatBytes(speedBps.toLong())}/s"
                    }
                }
                if (progressBytes >= m.totalEncodedBytes && turboFinalizing.compareAndSet(false, true)) {
                    withContext(Dispatchers.Main) { navigate(Screen.VERIFYING) }
                    val partFile = StorageHelper.turboPartFile(this@MainActivity, m.transferId)
                    val ok = verifyAndSaveBundleStreamed(m, partFile)
                    sendTurboEncrypted(ProtocolConstants.TYPE_COMPLETION, 0uL, JSONObject().put("verified", ok).toString().toByteArray(Charsets.UTF_8))
                }
            }
            ProtocolConstants.TYPE_COMPLETION -> {
                if (!localSasOk || !peerSasOk) return
                val ok = try { JSONObject(String(pt, Charsets.UTF_8)).optBoolean("verified", false) } catch (_: Throwable) { false }
                val m = activeManifest
                if (ok && m != null) {
                    StorageHelper.deleteSessionFiles(this@MainActivity, m.transferId)
                    try { db.sessionDao().deleteById(m.transferId) } catch (_: Throwable) {}
                    val dur = (System.currentTimeMillis() - transferStartMs).coerceAtLeast(100L)
                    recordHistory(m.transferId, "sender", "turbo", m.files.map { it.safeName }, m.totalPlainBytes, "COMPLETED", true, dur)
                }
                withContext(Dispatchers.Main) {
                    navigate(if (ok) Screen.VERIFIED else Screen.FAILED)
                }
            }
        }
    }

    private fun handleWebRtcBytes(slice: ByteArray) {
        synchronized(rxBufStream) {
            rxBufStream.write(slice)
            var all = rxBufStream.toByteArray()
            var pos = 0
            while (all.size - pos >= 36) {
                // Verify PTF1 magic and declared frame length immediately before buffering
                if (all[pos] != 0x50.toByte() || all[pos + 1] != 0x54.toByte() ||
                    all[pos + 2] != 0x46.toByte() || all[pos + 3] != 0x31.toByte()
                ) {
                    rxBufStream.reset()
                    StructuredLogger.log("warn", "WebRTC", "Bad Turbo magic rejected", "ERR_BAD_MAGIC")
                    return
                }
                val declared = ByteBuffer.wrap(all, pos + 32, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
                if (declared > ProtocolConstants.MAX_TURBO_FRAME_BYTES) {
                    rxBufStream.reset()
                    StructuredLogger.log("warn", "WebRTC", "Oversized frame rejected", "ERR_BAD_LENGTH")
                    return
                }
                val needed = 36 + declared.toInt()
                if (all.size - pos < needed) break
                val frameBytes = all.copyOfRange(pos, pos + needed)
                pos += needed

                val res = ProtocolPackets.decodeTurbo(frameBytes)
                if (res !is DecodeResult.Ok) continue
                val frame = res.value
                val key = turboSessionKey ?: continue
                if ((frame.flags and ProtocolConstants.FLAG_ENCRYPTED) == 0 ||
                    !frame.transferId.contentEquals(activeTidBytes) ||
                    frame.payload.size < 24
                ) {
                    StructuredLogger.log("warn", "WebRTC", "Unencrypted or mismatched Turbo frame rejected", "ERR_DECRYPT_FAILED")
                    continue
                }
                val peerDir = if (role == "receiver") "S2R1" else "R2S1"
                val seq = ByteBuffer.wrap(frame.payload, 0, 8).order(ByteOrder.BIG_ENDIAN).long.toULong()
                val pt = try {
                    synchronized(rtcSeqLock) {
                        if (seq < rtcRecvSeq) {
                            throw SecurityException("Replay frame rejected")
                        }
                    }
                    val decrypted = ProtocolCrypto.aesGcmDecrypt(
                        key,
                        ProtocolCrypto.makeTurboNonce(peerDir, seq),
                        frame.payload.copyOfRange(8, frame.payload.size),
                        ProtocolPackets.buildTurboAad(frame.type, frame.flags, frame.transferId, frame.offset, seq)
                    )
                    synchronized(rtcSeqLock) {
                        if (seq >= rtcRecvSeq) rtcRecvSeq = seq + 1uL
                    }
                    decrypted
                } catch (_: Throwable) {
                    StructuredLogger.log("warn", "WebRTC", "Frame auth/replay check failed", "ERR_DECRYPT_FAILED")
                    continue
                }

                rtcRxChannel?.trySend(frame to pt)
            }
            rxBufStream.reset()
            if (pos < all.size) {
                rxBufStream.write(all, pos, all.size - pos)
            }
        }
    }

    private suspend fun sendTurboEncrypted(type: Int, offset: ULong, plaintext: ByteArray) {
        val key = turboSessionKey ?: return
        val dir = if (role == "sender") "S2R1" else "R2S1"
        val tcp = tcpTransport
        if (tcp != null) {
            tcp.sendEncryptedFrame(key, dir, type, activeTidBytes, offset, plaintext)
        } else {
            val seq = synchronized(rtcSeqLock) { rtcSendSeq++ }
            val ct = ProtocolCrypto.aesGcmEncrypt(
                key,
                ProtocolCrypto.makeTurboNonce(dir, seq),
                plaintext,
                ProtocolPackets.buildTurboAad(type, ProtocolConstants.FLAG_ENCRYPTED, activeTidBytes, offset, seq)
            )
            val payload = ByteBuffer.allocate(8 + ct.size).order(ByteOrder.BIG_ENDIAN).apply { putLong(seq.toLong()); put(ct) }.array()
            val wire = ProtocolPackets.encodeTurbo(app.photonshare.protocol.TurboFrame(type = type, flags = ProtocolConstants.FLAG_ENCRYPTED, transferId = activeTidBytes, offset = offset, payload = payload))
            webRtcTransport?.sendBinary(wire)
        }
    }

    private fun sendTurboManifestAndWait() {
        lifecycleScope.launch {
            try {
                val saved = resumingSession?.takeIf { it.mode == "turbo" && it.role == "sender" }
                val targetTid = saved?.transferId ?: activeTid
                val built = withContext(Dispatchers.IO) {
                    buildStreamSourceFromUris(selectedUris, targetTid, TransferMode.TURBO, 0)
                }
                if (saved != null && !saved.manifestJson.isNullOrBlank()) {
                    val savedRes = TransferManifest.parseAndValidate(saved.manifestJson.toByteArray(Charsets.UTF_8))
                    if (savedRes is DecodeResult.Ok) {
                        val prev = savedRes.value
                        val filesMatch = prev.files.size == built.manifest.files.size &&
                            prev.files.zip(built.manifest.files).all { (a, b) -> a.size == b.size && a.sha256 == b.sha256 }
                        if (!filesMatch || prev.bundleSha256 != built.manifest.bundleSha256 || prev.totalEncodedBytes != built.manifest.totalEncodedBytes) {
                            errorText = ProtocolErrorCode.ERR_SOURCE_CHANGED.recovery
                            StructuredLogger.log("warn", "TurboTx", "Source file changed since pause", "ERR_SOURCE_CHANGED")
                            navigate(Screen.FAILED)
                            return@launch
                        }
                    }
                }
                cachedTurboSource = built
                activeManifest = built.manifest
                totalBytes = built.manifest.totalEncodedBytes
                sendTurboEncrypted(ProtocolConstants.TYPE_MANIFEST, 0uL, built.manifest.toJsonBytes())
                navigate(Screen.TURBO_TX_WAITING)
            } catch (t: Throwable) {
                errorText = t.message ?: "Could not read selected file(s)."
                navigate(Screen.FAILED)
            }
        }
    }

    private fun startTurboSenderStream(startOffset: Long, claimedPrefixSha: String?) {
        lifecycleScope.launch(Dispatchers.IO) {
            val saved = resumingSession?.takeIf { it.mode == "turbo" && it.role == "sender" }
            val targetTid = saved?.transferId ?: activeTid
            val source = cachedTurboSource ?: try {
                buildStreamSourceFromUris(selectedUris, targetTid, TransferMode.TURBO, 0).also { cachedTurboSource = it }
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    errorText = t.message ?: "Source file unavailable. Please reselect."
                    navigate(Screen.FAILED)
                }
                return@launch
            }
            val manifest = source.manifest
            activeManifest = manifest
            totalBytes = manifest.totalEncodedBytes

            val effectiveStart = if (startOffset in 1 until manifest.totalEncodedBytes) {
                if (claimedPrefixSha != null && claimedPrefixSha.length == 64) {
                    val actualPrefix = try { source.sha256Prefix(startOffset) } catch (_: Throwable) { "" }
                    if (actualPrefix.equals(claimedPrefixSha, ignoreCase = true)) {
                        resumeCount++
                        startOffset
                    } else {
                        StructuredLogger.log("warn", "TurboTx", "Resume prefix hash mismatch; restarting at byte 0")
                        0L
                    }
                } else {
                    StructuredLogger.log("warn", "TurboTx", "Resume missing prefix SHA-256; restarting at byte 0")
                    0L
                }
            } else {
                0L
            }

            resumeOffset = effectiveStart
            progressBytes = effectiveStart
            peerConfirmedBytes.set(effectiveStart)
            transferStartMs = System.currentTimeMillis()
            lastDbCheckpointBytes = effectiveStart
            persistSessionCheckpoint(manifest.transferId, "sender", "turbo", "TRANSFERRING", manifest, emptySet(), effectiveStart, effectiveStart)
            withContext(Dispatchers.Main) { navigate(Screen.TRANSFERRING) }

            var lastSentOff = effectiveStart
            val tcp = tcpTransport
            val key = turboSessionKey
            if (tcp != null && key != null) {
                val remainingToSend = manifest.totalEncodedBytes - effectiveStart
                // Attempt parallel TCP data lanes for large files (>= 32 MiB) when host/port are known
                val lanes = mutableListOf(tcp)
                if (remainingToSend >= MultiStreamConfig.MIN_MULTI_STREAM_BYTES && turboPeerHost.isNotEmpty() && turboPeerPort > 0) {
                    for (laneIdx in 1 until MultiStreamConfig.DEFAULT_LANE_COUNT) {
                        try {
                            val extra = TurboTcpTransport()
                            extra.connect(turboPeerHost, turboPeerPort, 2_000, wifiLink?.network?.socketFactory)
                            val bindDir = MultiStreamConfig.senderDirection(laneIdx)
                            extra.sendEncryptedFrame(
                                sessionKey = key,
                                direction = bindDir,
                                type = ProtocolConstants.TYPE_PAIRING,
                                transferId = activeTidBytes,
                                offset = laneIdx.toULong(),
                                plaintext = "LANE:$laneIdx".toByteArray(Charsets.UTF_8),
                                flushNow = true
                            )
                            extraTurboLanes.add(extra)
                            lanes.add(extra)
                        } catch (_: Throwable) {
                            break
                        }
                    }
                }
                turboActiveLaneCount = lanes.size
                if (lanes.size > 1) {
                    StructuredLogger.log("info", "MultiStream", "Sending with ${lanes.size} parallel TCP lanes")
                    val pool = ByteBufferPool(slotSize = 1024 * 1024, maxSlots = 16)
                    val stripesByLane = MultiStreamConfig.buildStripes(effectiveStart, manifest.totalEncodedBytes, lanes.size).groupBy { it.laneIndex }
                    val sentTotal = AtomicLong(effectiveStart)
                    var multiError: Throwable? = null
                    try {
                        coroutineScope {
                            lanes.mapIndexed { laneIdx, laneTcp ->
                                val myStripes = stripesByLane[laneIdx].orEmpty()
                                val dir = MultiStreamConfig.senderDirection(laneIdx)
                                launch(Dispatchers.IO) {
                                    try {
                                        for (stripe in myStripes) {
                                            source.forEachPooledRange(
                                                rangeStart = stripe.startOffset,
                                                rangeEndExclusive = stripe.endOffsetExclusive,
                                                pool = pool,
                                                maxChunkProvider = { adaptiveController.currentChunkSize() }
                                            ) { off, buf, len ->
                                                while (paused && isActive) delay(120)
                                                if (!isActive) {
                                                    pool.release(buf)
                                                    return@forEachPooledRange
                                                }
                                                laneTcp.sendEncryptedFrameBlocking(
                                                    sessionKey = key,
                                                    direction = dir,
                                                    type = ProtocolConstants.TYPE_DATA,
                                                    transferId = activeTidBytes,
                                                    offset = off.toULong(),
                                                    plaintext = buf,
                                                    plainLen = len,
                                                    flushThresholdBytes = adaptiveController.currentFlushThreshold()
                                                )
                                                pool.release(buf)
                                                val done = sentTotal.addAndGet(len.toLong())
                                                progressBytes = done
                                                val now = System.currentTimeMillis()
                                                if (now - lastUiTickMs >= 200L || done >= totalBytes) {
                                                    lastUiTickMs = now
                                                    val el = ((now - transferStartMs) / 1000.0).coerceAtLeast(0.1)
                                                    speedBps = (done - effectiveStart).coerceAtLeast(0L) / el
                                                    withContext(Dispatchers.Main) {
                                                        val pct = if (totalBytes > 0) ((done * 100) / totalBytes).toInt() else 100
                                                        activeProgressBar?.progress = pct
                                                        activeStatusTv?.text = "$pct% · ${formatBytes(done)} / ${formatBytes(totalBytes)} · ${formatBytes(speedBps.toLong())}/s"
                                                    }
                                                }
                                            }
                                        }
                                        laneTcp.flushBlocking()
                                    } catch (t: Throwable) {
                                        multiError = t
                                        throw t
                                    }
                                }
                            }.forEach { it.join() }
                        }
                        multiError?.let { throw it }
                        withContext(Dispatchers.Main) { navigate(Screen.VERIFYING) }
                    } catch (_: Throwable) {
                        val safeOff = peerConfirmedBytes.get().coerceAtLeast(effectiveStart)
                        persistSessionCheckpoint(manifest.transferId, "sender", "turbo", "PAUSED", manifest, emptySet(), safeOff, safeOff)
                        withContext(Dispatchers.Main) {
                            errorText = "Connection lost at ${formatBytes(safeOff)}. Reconnect on Radar to resume safely."
                            navigate(Screen.TURBO_CONN_FAILED)
                        }
                    } finally {
                        for (i in 1 until lanes.size) {
                            extraTurboLanes.remove(lanes[i])
                            lanes[i].close()
                        }
                        turboActiveLaneCount = 1
                    }
                    return@launch
                }

                // SMUFF-inspired 3-stage adaptive pipelined TCP sender (single lane):
                //   [Pooled Disk Reader] -> bounded channel -> [Adaptive Pacer + Encryptor + Batched TCP Writer]
                val pool = ByteBufferPool(slotSize = 1024 * 1024, maxSlots = 14)
                val readQueue = Channel<Triple<Long, ByteArray, Int>>(capacity = 10)
                val initialChunk = AdaptiveTransferController.initialChunkForSize(manifest.totalEncodedBytes - effectiveStart)
                var readNs = 0L
                var cryptoWriteNs = 0L
                var windowWaitNs = 0L
                var lastAdaptMs = System.currentTimeMillis()
                var lastAdaptBytes = effectiveStart
                var readerError: Throwable? = null
                val readerJob = launch(Dispatchers.IO) {
                    try {
                        source.forEachPooledChunk(
                            startOffset = effectiveStart,
                            pool = pool,
                            maxChunkProvider = {
                                if (manifest.totalEncodedBytes - effectiveStart < 2L * 1024L * 1024L) initialChunk
                                else adaptiveController.currentChunkSize()
                            }
                        ) { off, buf, len ->
                            while (paused && isActive) delay(120)
                            if (!isActive) {
                                pool.release(buf)
                                return@forEachPooledChunk
                            }
                            val t0 = System.nanoTime()
                            readQueue.send(Triple(off, buf, len))
                            readNs += (System.nanoTime() - t0)
                        }
                    } catch (t: Throwable) {
                        readerError = t
                    } finally {
                        readQueue.close()
                    }
                }
                try {
                    var lastLinkPollMs = 0L
                    for ((off, buf, len) in readQueue) {
                        var lastHbMs = 0L
                        while (paused && isActive) {
                            val nowHb = System.currentTimeMillis()
                            if (nowHb - lastHbMs >= 3_000L) {
                                lastHbMs = nowHb
                                try {
                                    tcp.sendEncryptedFrame(
                                        key, "S2R1", ProtocolConstants.TYPE_RESUME, activeTidBytes, 0uL,
                                        "HB".toByteArray(Charsets.UTF_8), flushNow = true
                                    )
                                } catch (_: Throwable) {}
                            }
                            delay(150)
                        }
                        if (!isActive) {
                            pool.release(buf)
                            break
                        }
                        // Receiver-aware AIMD window backpressure (bounded by receiver CTRL telemetry)
                        val winLimit = adaptiveController.currentWindowLimit()
                        val waitStart = System.nanoTime()
                        var waited = 0
                        while (isActive && (off - peerConfirmedBytes.get()) > winLimit && waited < 25) {
                            delay(8L)
                            waited++
                        }
                        windowWaitNs += (System.nanoTime() - waitStart)

                        val cwStart = System.nanoTime()
                        val flushThresh = adaptiveController.currentFlushThreshold()
                        tcp.sendEncryptedFrameBlocking(
                            sessionKey = key,
                            direction = "S2R1",
                            type = ProtocolConstants.TYPE_DATA,
                            transferId = activeTidBytes,
                            offset = off.toULong(),
                            plaintext = buf,
                            plainLen = len,
                            flushThresholdBytes = flushThresh
                        )
                        cryptoWriteNs += (System.nanoTime() - cwStart)
                        pool.release(buf)

                        lastSentOff = off + len
                        progressBytes = lastSentOff
                        if (progressBytes - lastDbCheckpointBytes >= 8L * 1024L * 1024L) {
                            lastDbCheckpointBytes = progressBytes
                            persistSessionCheckpoint(manifest.transferId, "sender", "turbo", "TRANSFERRING", manifest, emptySet(), progressBytes, progressBytes)
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastAdaptMs >= 500L) {
                            val dtSec = ((now - lastAdaptMs) / 1000.0).coerceAtLeast(0.05)
                            val instBps = (progressBytes - lastAdaptBytes).coerceAtLeast(0L) / dtSec
                            val totalNs = (readNs + cryptoWriteNs + windowWaitNs).coerceAtLeast(1L).toDouble()
                            val decision = adaptiveController.evaluate(
                                instantGoodputBps = instBps,
                                readRatio = readNs / totalNs,
                                cryptoRatio = if (windowWaitNs == 0L && cryptoWriteNs > readNs) 0.45 else 0.25,
                                writeWaitRatio = windowWaitNs / totalNs,
                                thermalStatus = readThermalStatus()
                            )
                            turboBottleneckLabel = decision.bottleneck.label
                            turboChunkLabel = formatBytes(decision.chunkSizeBytes.toLong())
                            turboWindowLabel = formatBytes(decision.windowBytes)
                            turboQueuePct = adaptiveController.lastQueuePct()
                            if (decision.targetPaceDelayMs > 0L) delay(decision.targetPaceDelayMs)
                            lastAdaptMs = now
                            lastAdaptBytes = progressBytes
                            readNs = 0L; cryptoWriteNs = 0L; windowWaitNs = 0L
                        }
                        if (now - lastLinkPollMs >= 2000L) {
                            lastLinkPollMs = now
                            val snap = radarLinkManager.readLinkSnapshot()
                            turboLinkSummary = "${snap.transportLabel} · ${snap.bandLabel}" + if (snap.phyLinkMbps > 0) " · ${snap.phyLinkMbps} Mbps PHY" else ""
                        }
                        if (now - lastUiTickMs >= 200L || progressBytes >= totalBytes) {
                            lastUiTickMs = now
                            val el = ((now - transferStartMs) / 1000.0).coerceAtLeast(0.1)
                            speedBps = (progressBytes - effectiveStart).coerceAtLeast(0L) / el
                            withContext(Dispatchers.Main) {
                                val pct = if (totalBytes > 0) ((progressBytes * 100) / totalBytes).toInt() else 100
                                activeProgressBar?.progress = pct
                                activeStatusTv?.text = "$pct% · ${formatBytes(progressBytes)} / ${formatBytes(totalBytes)} · ${formatBytes(speedBps.toLong())}/s"
                            }
                        }
                    }
                    readerJob.join()
                    readerError?.let { throw it }
                    tcp.flushBlocking()
                    withContext(Dispatchers.Main) { navigate(Screen.VERIFYING) }
                } catch (_: Throwable) {
                    readerJob.cancel()
                    persistSessionCheckpoint(manifest.transferId, "sender", "turbo", "PAUSED", manifest, emptySet(), lastSentOff, lastSentOff)
                    withContext(Dispatchers.Main) {
                        errorText = "Connection lost at ${formatBytes(lastSentOff)}. Reconnect on Radar to resume safely."
                        navigate(Screen.TURBO_CONN_FAILED)
                    }
                }
            } else {
                // WebRTC DataChannel fallback for Android <-> Web transfers
                val chunk = ProtocolConstants.DEFAULT_TURBO_CHUNK_BYTES
                try {
                    source.forEachChunk(effectiveStart, chunk) { off, bytes ->
                        while (paused && isActive) delay(150)
                        if (!isActive) return@forEachChunk
                        sendTurboEncrypted(ProtocolConstants.TYPE_DATA, off.toULong(), bytes)
                        lastSentOff = off + bytes.size
                        progressBytes = lastSentOff
                        if (progressBytes - lastDbCheckpointBytes >= 2L * 1024L * 1024L) {
                            lastDbCheckpointBytes = progressBytes
                            persistSessionCheckpoint(manifest.transferId, "sender", "turbo", "TRANSFERRING", manifest, emptySet(), progressBytes, progressBytes)
                        }
                        val now = System.currentTimeMillis()
                        if (now - lastUiTickMs >= 200L || progressBytes >= totalBytes) {
                            lastUiTickMs = now
                            val el = ((now - transferStartMs) / 1000.0).coerceAtLeast(0.1)
                            speedBps = (progressBytes - effectiveStart).coerceAtLeast(0L) / el
                            withContext(Dispatchers.Main) {
                                val pct = if (totalBytes > 0) ((progressBytes * 100) / totalBytes).toInt() else 100
                                activeProgressBar?.progress = pct
                                activeStatusTv?.text = "$pct% · ${formatBytes(progressBytes)} / ${formatBytes(totalBytes)} · ${formatBytes(speedBps.toLong())}/s"
                            }
                        }
                    }
                    withContext(Dispatchers.Main) { navigate(Screen.VERIFYING) }
                } catch (_: Throwable) {
                    persistSessionCheckpoint(manifest.transferId, "sender", "turbo", "PAUSED", manifest, emptySet(), lastSentOff, lastSentOff)
                    withContext(Dispatchers.Main) {
                        errorText = "Connection lost at ${formatBytes(lastSentOff)}. Pair again and resume."
                        navigate(Screen.TURBO_CONN_FAILED)
                    }
                }
            }
        }
    }

    private suspend fun verifyAndSaveBundleStreamed(m: TransferManifest, encodedFile: File): Boolean {
        val results = mutableListOf<VerifiedOutput>()
        var allOk = true
        val fileLen = if (encodedFile.exists()) encodedFile.length() else 0L
        for (entry in m.files) {
            val action = conflictActions[entry.index] ?: "keep"
            if (action == "skip") {
                results.add(VerifiedOutput(entry, true, "Skipped by user"))
                continue
            }
            if (entry.encodedOffset < 0L || entry.encodedOffset + entry.encodedSize > fileLen) {
                allOk = false
                results.add(VerifiedOutput(entry, false, null))
                continue
            }
            val (ok, saved) = StorageHelper.verifyAndSaveStreamedFile(
                context = this,
                encodedFile = encodedFile,
                encodedOffset = entry.encodedOffset,
                encodedSize = entry.encodedSize,
                expectedPlainSize = entry.size,
                expectedSha256 = entry.sha256,
                compression = entry.compression,
                safeName = entry.safeName,
                mimeType = entry.mimeType,
                replaceExisting = (action == "replace")
            )
            if (!ok) allOk = false
            results.add(VerifiedOutput(entry, ok, saved))
        }
        verifiedOutputs = results
        StorageHelper.deleteSessionFiles(this, m.transferId)
        try { db.sessionDao().deleteById(m.transferId) } catch (_: Throwable) {}
        val dur = (System.currentTimeMillis() - transferStartMs).coerceAtLeast(100L)
        recordHistory(m.transferId, "receiver", m.mode, m.files.map { it.safeName }, m.totalPlainBytes, if (allOk) "COMPLETED" else "PARTIAL", allOk, dur)
        withContext(Dispatchers.Main) {
            when {
                allOk -> navigate(Screen.VERIFIED)
                results.any { it.verified } -> navigate(Screen.PARTIAL)
                else -> { errorText = "SHA-256 mismatch. Damaged copy was not saved."; navigate(Screen.FAILED) }
            }
        }
        return allOk
    }

    // ---------- SHARED SCREENS (inflated from screen_turbo_show_qr / screen_camera_scan) ----------
    private fun renderTurboShowQr(c: LinearLayout, heading: String, sub: String, waitLabel: String) {
        val view = layoutInflater.inflate(R.layout.screen_turbo_show_qr, c, false)
        view.findViewById<TextView>(R.id.tvTurboQrTitle).text = heading
        view.findViewById<TextView>(R.id.tvTurboQrSub).text = sub
        activeQrImageView = view.findViewById<ImageView>(R.id.ivTurboQr).apply {
            pairingQrBitmap?.let { setImageBitmap(it) }
        }
        view.findViewById<TextView>(R.id.tvTurboQrWait).text = waitLabel
        if (pairingTextFallback.isNotEmpty() && peerKind == "web") {
            view.findViewById<View>(R.id.btnCopyPairCode).apply {
                visibility = View.VISIBLE
                setOnClickListener {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                    cm.setPrimaryClip(ClipData.newPlainText("PhotonShare", pairingTextFallback))
                    Toast.makeText(this@MainActivity, "Copied pairing payload.", Toast.LENGTH_SHORT).show()
                }
            }
            if (role == "receiver") {
                view.findViewById<View>(R.id.btnScanReply).apply {
                    visibility = View.VISIBLE
                    setOnClickListener { requestAndGo(arrayOf(Manifest.permission.CAMERA), Screen.TURBO_RX_SCAN_REPLY) }
                }
            }
        }
        view.findViewById<View>(R.id.btnCancelTurboQr).setOnClickListener { cleanupSession(); navigate(Screen.HOME) }
        c.addView(view)
    }

    private fun renderCameraScreen(c: LinearLayout, heading: String, sub: String, isPairing: Boolean = false, isCompletion: Boolean = false) {
        val view = layoutInflater.inflate(R.layout.screen_camera_scan, c, false)
        view.findViewById<TextView>(R.id.tvCameraTitle).text = heading
        view.findViewById<TextView>(R.id.tvCameraSubtitle).apply {
            visibility = View.VISIBLE
            text = sub
        }
        val pv = view.findViewById<PreviewView>(R.id.cameraPreview)
        view.findViewById<LinearLayout>(R.id.cameraActions).addView(UiKit.textButton(this, "Cancel") {
            stopCamera()
            if (isCompletion) navigate(Screen.OPT_SEND) else { cleanupSession(); navigate(Screen.HOME) }
        })
        c.addView(view)
        startCamera(pv, isPairing = isPairing, isCompletion = isCompletion)
    }

    private fun renderOutcomeLayout(
        c: LinearLayout,
        heading: String,
        body: String,
        primaryLabel: String? = null,
        onPrimary: (() -> Unit)? = null,
        secondaryLabel: String? = null,
        secondaryDanger: Boolean = false,
        onSecondary: (() -> Unit)? = null
    ) {
        val view = layoutInflater.inflate(R.layout.screen_outcome, c, false)
        view.findViewById<TextView>(R.id.tvOutcomeTitle).text = heading
        view.findViewById<TextView>(R.id.tvOutcomeBody).text = body
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnOutcomePrimary).apply {
            if (primaryLabel != null && onPrimary != null) {
                text = primaryLabel
                visibility = View.VISIBLE
                setOnClickListener { onPrimary() }
            } else {
                visibility = View.GONE
            }
        }
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnOutcomeSecondary).apply {
            if (secondaryLabel != null && onSecondary != null) {
                text = secondaryLabel
                visibility = View.VISIBLE
                if (secondaryDanger) setTextColor(UiKit.col(this@MainActivity, R.color.ps_danger))
                setOnClickListener { onSecondary() }
            } else {
                visibility = View.GONE
            }
        }
        c.addView(view)
    }

    private fun renderInvalidQr(c: LinearLayout) = renderOutcomeLayout(
        c,
        "Not a PhotonShare code",
        "Scan the code shown by the sending or receiving device.",
        primaryLabel = "Scan again",
        onPrimary = { navigate(if (role == "sender") Screen.TURBO_TX_SCAN_QR else Screen.TURBO_RX_SCAN_REPLY) },
        secondaryLabel = "Cancel",
        onSecondary = { cleanupSession(); navigate(Screen.HOME) }
    )

    private fun renderConnecting(c: LinearLayout) = renderOutcomeLayout(
        c,
        "Connecting…",
        "Keep both devices close on the local link.",
        primaryLabel = "Cancel",
        onPrimary = { cleanupSession(); navigate(Screen.HOME) }
    )

    private fun renderReconnecting(c: LinearLayout) = renderOutcomeLayout(
        c,
        "Connection lost — Reconnecting…",
        "Attempt $reconnectAttempt of 3. Progress is saved on disk so no completed bytes are lost.",
        primaryLabel = "Cancel",
        onPrimary = { cleanupSession(); navigate(Screen.HOME) }
    )

    private fun renderConnFailed(c: LinearLayout) = renderOutcomeLayout(
        c,
        "Couldn’t connect",
        errorText.ifBlank { "Check that Wi-Fi is on for both phones, then scan again." },
        primaryLabel = "Pair again",
        onPrimary = { navigate(Screen.TURBO_TARGET) },
        secondaryLabel = "Cancel",
        onSecondary = { cleanupSession(); navigate(Screen.HOME) }
    )

    private fun renderSasConfirm(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_sas_confirm, c, false)
        view.findViewById<TextView>(R.id.tvSasDigits).text =
            if (sasCode.length == 6) "${sasCode.substring(0, 3)} ${sasCode.substring(3)}" else sasCode
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnCodesMatch).apply {
            text = if (localSasOk) "Waiting for other device…" else "Codes match"
            isEnabled = !localSasOk
            setOnClickListener {
                localSasOk = true
                lifecycleScope.launch { sendTurboEncrypted(ProtocolConstants.TYPE_RESUME, 0uL, "SAS_OK".toByteArray(Charsets.UTF_8)) }
                if (peerSasOk && role == "sender") sendTurboManifestAndWait()
                render()
            }
        }
        view.findViewById<View>(R.id.btnCodesDiffer).setOnClickListener { cleanupSession(); navigate(Screen.HOME) }
        c.addView(view)
    }

    private fun renderWaitingApproval(c: LinearLayout) = renderOutcomeLayout(
        c,
        "Waiting for the receiver",
        "They need to accept ${selectedUris.size} file(s).",
        primaryLabel = "Cancel",
        onPrimary = { cleanupSession(); navigate(Screen.HOME) }
    )

    private fun acceptIncomingTransfer() {
        val m = activeManifest ?: return
        if (mode == TransferMode.OPTICAL) {
            rxApproved = true
            rxBufferedData.toList().forEach { processOpticalDataPacket(it) }
            rxBufferedData.clear()
            navigate(Screen.OPT_RX_SCAN)
        } else {
            rxApproved = true
            val resumeAt = pendingResumeOffset.takeIf { it in 1 until m.totalEncodedBytes && pendingResumePrefixSha.length == 64 } ?: 0L
            val prefixSha = if (resumeAt > 0L) pendingResumePrefixSha else ""
            if (resumeAt > 0L) resumeCount++
            progressBytes = resumeAt
            resumeOffset = resumeAt
            lastDbCheckpointBytes = resumeAt
            awaitingFirstTurboData = true
            turboFinalizing.set(false)
            transferStartMs = System.currentTimeMillis()
            val acceptMsg = if (resumeAt > 0L) "ACCEPT:$resumeAt:$prefixSha" else "ACCEPT:0"
            if (m.totalEncodedBytes == 0L && turboFinalizing.compareAndSet(false, true)) {
                navigate(Screen.VERIFYING)
                lifecycleScope.launch(Dispatchers.IO) {
                    sendTurboEncrypted(ProtocolConstants.TYPE_RESUME, 0uL, acceptMsg.toByteArray(Charsets.UTF_8))
                    val partFile = StorageHelper.turboPartFile(this@MainActivity, m.transferId).apply { createNewFile() }
                    val ok = verifyAndSaveBundleStreamed(m, partFile)
                    sendTurboEncrypted(ProtocolConstants.TYPE_COMPLETION, 0uL, JSONObject().put("verified", ok).toString().toByteArray(Charsets.UTF_8))
                }
            } else {
                navigate(Screen.TRANSFERRING)
                lifecycleScope.launch { sendTurboEncrypted(ProtocolConstants.TYPE_RESUME, 0uL, acceptMsg.toByteArray(Charsets.UTF_8)) }
            }
        }
    }

    private fun renderApprove(c: LinearLayout) {
        val m = activeManifest ?: return
        val resumeNote = if (mode == TransferMode.TURBO && pendingResumeOffset > 0L) {
            " Resuming from ${formatBytes(pendingResumeOffset)} (SHA-256 prefix verified)."
        } else ""
        renderListScreen(
            c,
            "Receive ${m.files.size} file(s)?",
            "${formatBytes(m.totalPlainBytes)}. Nothing is saved until you accept.$resumeNote Tap conflicting rows to choose Keep both / Replace / Skip."
        ) { items, actions ->
            m.files.forEach { entry ->
                val exists = StorageHelper.existsInDownloads(this, entry.safeName)
                val act = conflictActions[entry.index] ?: "keep"
                val conflictLabel = if (!exists) "" else when (act) {
                    "replace" -> " · Exists → Replace"
                    "skip" -> " · Exists → Skip"
                    else -> " · Exists → Keep both (rename)"
                }
                val risky = if (entry.extension.lowercase() in setOf("apk", "exe", "msi", "bat", "cmd", "sh", "ps1", "js", "jar", "dmg")) {
                    " · Executable/archive — never auto-opened"
                } else ""
                items.addView(
                    UiKit.infoRow(
                        this,
                        entry.displayName,
                        "${formatBytes(entry.size)} · ${entry.mimeType}$conflictLabel$risky",
                        monoSub = true,
                        onClick = if (exists) ({
                            conflictActions[entry.index] = when (act) {
                                "keep" -> "replace"
                                "replace" -> "skip"
                                else -> "keep"
                            }
                            render()
                        }) else null
                    )
                )
            }
            actions.addView(UiKit.primaryButton(this, "Accept") {
                val hasReplace = m.files.any { StorageHelper.existsInDownloads(this, it.safeName) && conflictActions[it.index] == "replace" }
                if (hasReplace) navigate(Screen.CONFIRM_REPLACE) else acceptIncomingTransfer()
            })
            actions.addView(UiKit.textButton(this, "Decline", danger = true) {
                if (mode == TransferMode.TURBO) {
                    lifecycleScope.launch { sendTurboEncrypted(ProtocolConstants.TYPE_RESUME, 0uL, "DECLINED".toByteArray(Charsets.UTF_8)) }
                }
                cleanupSession()
                navigate(Screen.HOME)
            })
        }
    }

    private fun renderConfirmReplace(c: LinearLayout) {
        val m = activeManifest ?: return
        val replacing = m.files.filter { StorageHelper.existsInDownloads(this, it.safeName) && conflictActions[it.index] == "replace" }
        renderOutcomeLayout(
            c,
            "Replace existing file(s)?",
            "${replacing.joinToString(", ") { it.displayName }} will be replaced only after SHA-256 verification succeeds.",
            primaryLabel = "Confirm replace & accept",
            onPrimary = { acceptIncomingTransfer() },
            secondaryLabel = "Go back",
            onSecondary = { navigate(Screen.APPROVE) }
        )
    }

    private fun renderLowStorage(c: LinearLayout) {
        val req = activeManifest?.totalPlainBytes ?: 0L
        renderOutcomeLayout(
            c,
            "Not enough space",
            "Free at least ${formatBytes(req)}, then try again.",
            primaryLabel = "Try again",
            onPrimary = { if (StorageHelper.hasSpaceFor(this, req)) navigate(Screen.APPROVE) },
            secondaryLabel = "Cancel",
            onSecondary = { cleanupSession(); navigate(Screen.HOME) }
        )
    }

    private fun renderTransferring(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_transfer_progress, c, false)
        view.findViewById<TextView>(R.id.tvTransferHeading).text =
            if (role == "sender") "Transferring" else "Receiving"
        val pct = if (totalBytes > 0) ((progressBytes * 100) / totalBytes).toInt() else 0
        val pb = view.findViewById<android.widget.ProgressBar>(R.id.pbTransfer).apply {
            progress = pct.coerceIn(0, 100)
        }
        activeProgressBar = pb
        val st = view.findViewById<TextView>(R.id.tvTransferStatus).apply {
            text = "$pct% · ${formatBytes(progressBytes)} / ${formatBytes(totalBytes)} · Tap for details"
            setOnClickListener { showProgressDetails = !showProgressDetails; render() }
        }
        activeStatusTv = st
        val details = view.findViewById<LinearLayout>(R.id.detailsContainer)
        if (showProgressDetails) {
            details.visibility = View.VISIBLE
            details.addView(UiKit.infoRow(this, "Measured goodput", "${formatBytes(speedBps.toLong())}/s", monoSub = true))
            if (mode == TransferMode.TURBO) {
                details.addView(UiKit.infoRow(this, "Radio link", turboLinkSummary, monoSub = true))
                details.addView(UiKit.infoRow(this, "Bottleneck", turboBottleneckLabel, monoSub = true))
                details.addView(UiKit.infoRow(this, "Adaptive pipeline", "Chunk $turboChunkLabel · Window $turboWindowLabel · Lanes $turboActiveLaneCount · RX buf ${turboQueuePct}%", monoSub = true))
            }
            details.addView(UiKit.infoRow(this, "Resumed offset", "$resumeOffset bytes", monoSub = true))
        }
        view.findViewById<View>(R.id.btnPauseTransfer).setOnClickListener {
            paused = true
            returnFromPause = Screen.TRANSFERRING
            navigate(Screen.PAUSED)
        }
        view.findViewById<View>(R.id.btnCancelTransfer).setOnClickListener {
            returnFromPause = Screen.TRANSFERRING
            navigate(Screen.CANCEL_CONFIRM)
        }
        c.addView(view)
    }

    private fun renderPaused(c: LinearLayout) = renderOutcomeLayout(
        c,
        if (role == "sender") "Sending paused" else "Transfer paused",
        "Your progress is kept on this phone.",
        primaryLabel = "Resume",
        onPrimary = { paused = false; navigate(returnFromPause) },
        secondaryLabel = "Cancel and delete",
        secondaryDanger = true,
        onSecondary = { navigate(Screen.CANCEL_CONFIRM) }
    )

    private fun renderCancelConfirm(c: LinearLayout) = renderOutcomeLayout(
        c,
        "Cancel this transfer?",
        "Partly received data will be deleted.",
        primaryLabel = "Keep transfer",
        onPrimary = { navigate(returnFromPause) },
        secondaryLabel = "Cancel and delete",
        secondaryDanger = true,
        onSecondary = {
            val manifestTid = activeManifest?.transferId
            if (!manifestTid.isNullOrEmpty()) StorageHelper.deleteSessionFiles(this, manifestTid)
            if (activeTid.isNotEmpty() && activeTid != manifestTid) StorageHelper.deleteSessionFiles(this, activeTid)
            lifecycleScope.launch(Dispatchers.IO) {
                try { if (!manifestTid.isNullOrEmpty()) db.sessionDao().deleteById(manifestTid) } catch (_: Throwable) {}
                try { if (activeTid.isNotEmpty()) db.sessionDao().deleteById(activeTid) } catch (_: Throwable) {}
            }
            cleanupSession()
            navigate(Screen.HOME)
        }
    )

    private fun renderVerifying(c: LinearLayout) = renderOutcomeLayout(
        c,
        "Checking files",
        "All data has arrived. Comparing SHA-256 before saving."
    )

    private fun renderVerified(c: LinearLayout, partial: Boolean) {
        val okCount = verifiedOutputs.count { it.verified }
        renderListScreen(
            c,
            if (partial) "$okCount of ${verifiedOutputs.size} files verified" else "Files verified",
            if (role == "sender") "The receiver confirmed SHA-256 verification." else "Saved to Downloads/PhotonShare. Never auto-opened."
        ) { items, actions ->
            verifiedOutputs.forEach { v ->
                items.addView(UiKit.infoRow(this, v.entry.displayName, if (v.verified) "Verified · ${v.savedLocation ?: ""}\nSHA-256: ${v.entry.sha256.take(16)}…" else "Check failed, not saved", monoSub = true))
                if (v.verified) {
                    val shareUri = StorageHelper.findShareUri(this, v.savedLocation)
                    if (shareUri != null) {
                        items.addView(UiKit.secondaryButton(this, "Share ${v.entry.displayName}") {
                            val send = Intent(Intent.ACTION_SEND).apply {
                                type = v.entry.mimeType.ifBlank { "*/*" }
                                putExtra(Intent.EXTRA_STREAM, shareUri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            startActivity(Intent.createChooser(send, "Share verified file"))
                        })
                    }
                    items.addView(UiKit.textButton(this, "Copy SHA-256 (${v.entry.displayName})") {
                        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("SHA-256", v.entry.sha256))
                        Toast.makeText(this, "Copied SHA-256 checksum.", Toast.LENGTH_SHORT).show()
                    })
                }
            }
            if (role == "receiver" && mode == TransferMode.OPTICAL && activeTidBytes.size == 16) {
                if (optShowCompletionQr) {
                    val payload = JSONObject().put("verified", !partial).toString().toByteArray(Charsets.UTF_8)
                    val pkt = ProtocolPackets.encodeOptical(
                        OpticalPacket(type = ProtocolConstants.TYPE_COMPLETION, transferId = activeTidBytes, segmentIndex = 0u, symbolId = 0u, segmentLength = payload.size.toUInt(), symbolSize = 0, payload = payload)
                    )
                    optCompletionBitmap = QrBitmapGenerator.encodeBinaryQr(pkt, "M", 5)
                    items.addView(UiKit.qrStage(this, optCompletionBitmap, "Optional completion confirmation QR"))
                }
                actions.addView(UiKit.secondaryButton(this, if (optShowCompletionQr) "Hide completion code" else "Show completion code") {
                    optShowCompletionQr = !optShowCompletionQr
                    render()
                })
            }
            actions.addView(UiKit.primaryButton(this, "Back to home") { cleanupSession(); navigate(Screen.HOME) })
        }
    }

    private fun renderSimpleOutcome(c: LinearLayout, heading: String, sub: String) = renderOutcomeLayout(
        c,
        heading,
        sub,
        primaryLabel = "Back to home",
        onPrimary = { cleanupSession(); navigate(Screen.HOME) }
    )

    // ---------- HISTORY, SETTINGS, HELP, DIAGNOSTICS (dedicated screen_*.xml layouts) ----------
    private fun renderHistory(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_history, c, false)
        view.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnToggleHistoryTab).apply {
            text = if (historyTab == "unfinished") "Showing: Unfinished (${unfinishedSessions.size}) • Tap for Completed"
            else "Showing: Completed (${historyList.size}) • Tap for Unfinished"
            setOnClickListener {
                historyTab = if (historyTab == "unfinished") "completed" else "unfinished"
                render()
            }
        }
        val emptyTv = view.findViewById<TextView>(R.id.tvHistoryEmpty)
        val listHost = view.findViewById<LinearLayout>(R.id.historyListContainer)
        if (historyTab == "unfinished") {
            if (unfinishedSessions.isEmpty()) {
                emptyTv.text = "No unfinished transfers saved."
                emptyTv.visibility = View.VISIBLE
            } else {
                emptyTv.visibility = View.GONE
                unfinishedSessions.forEach { s ->
                    listHost.addView(UiKit.infoRow(this, "Transfer ${s.transferId.take(8)}…", "${s.role} · ${s.mode} · ${s.state}") {
                        chosenSession = s
                        navigate(Screen.UNFINISHED_DETAIL)
                    })
                }
            }
        } else {
            if (historyList.isEmpty()) {
                emptyTv.text = "No completed transfers yet."
                emptyTv.visibility = View.VISIBLE
            } else {
                emptyTv.visibility = View.GONE
                historyList.forEach { h ->
                    listHost.addView(UiKit.infoRow(this, h.fileNamesSummary.ifBlank { "Transfer" }, "${h.role} by ${h.mode} · ${if (h.verified) "Verified" else h.finalStatus}") {
                        chosenReport = h
                        navigate(Screen.REPORT_DETAIL)
                    })
                }
            }
        }
        view.findViewById<View>(R.id.btnOpenSettings).setOnClickListener { navigate(Screen.SETTINGS) }
        c.addView(view)
    }

    private fun renderUnfinishedDetail(c: LinearLayout) {
        val s = chosenSession ?: return
        renderListScreen(c, "Transfer ${s.transferId.take(8)}…") { items, actions ->
            items.addView(UiKit.infoRow(this, "Mode / State", "${s.mode} · ${s.state}"))
            items.addView(UiKit.infoRow(this, "Verified so far", formatBytes(s.bytesVerified), monoSub = true))
            actions.addView(UiKit.primaryButton(this, "Resume") {
                mode = if (s.mode == "optical") TransferMode.OPTICAL else TransferMode.TURBO
                role = s.role
                resumingSession = s
                cachedTurboSource = null
                if (role == "sender") navigate(Screen.FILES)
                else if (mode == TransferMode.OPTICAL) navigate(Screen.OPT_RX_PASS)
                else navigate(Screen.TURBO_TARGET)
            })
            actions.addView(UiKit.textButton(this, "Delete partial data", danger = true) {
                lifecycleScope.launch(Dispatchers.IO) {
                    StorageHelper.deleteSessionFiles(this@MainActivity, s.transferId)
                    db.sessionDao().deleteById(s.transferId)
                    withContext(Dispatchers.Main) { navigate(Screen.HISTORY) }
                }
            })
        }
    }

    private fun renderReportDetail(c: LinearLayout) {
        val h = chosenReport ?: return
        renderListScreen(c, "Transfer report") { items, actions ->
            items.addView(UiKit.infoRow(this, "Transfer ID", h.transferId, monoSub = true))
            items.addView(UiKit.infoRow(this, "Files", h.fileNamesSummary))
            items.addView(UiKit.infoRow(this, "Size", formatBytes(h.totalBytes), monoSub = true))
            items.addView(UiKit.infoRow(this, "Verification", if (h.verified) "SHA-256 matched" else h.finalStatus))
            items.addView(UiKit.infoRow(this, "Average speed", "${formatBytes(h.avgBytesPerSec.toLong())}/s", monoSub = true))
            actions.addView(UiKit.secondaryButton(this, "Copy Transfer ID") {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Transfer ID", h.transferId))
                Toast.makeText(this, "Copied Transfer ID.", Toast.LENGTH_SHORT).show()
            })
        }
    }

    private fun renderSettings(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_settings, c, false)
        view.findViewById<TextView>(R.id.tvOpticalSummary).text =
            "${AppPrefs.getOpticalPreset(this).displayName} · ${AppPrefs.getOpticalGrid(this)} QR · ${AppPrefs.getOpticalFps(this)} FPS · Encryption required"
        view.findViewById<View>(R.id.rowOpticalSettings).setOnClickListener { navigate(Screen.OPTICAL_SETTINGS) }
        view.findViewById<TextView>(R.id.tvRetentionSub).text =
            "${AppPrefs.getRetentionDays(this)} days (Tap to cycle 1 / 3 / 7 / 14 / 30)"
        view.findViewById<View>(R.id.rowRetention).setOnClickListener {
            val opts = listOf(1, 3, 7, 14, 30)
            val cur = AppPrefs.getRetentionDays(this)
            AppPrefs.setRetentionDays(this, opts[(opts.indexOf(cur) + 1) % opts.size])
            render()
        }
        view.findViewById<TextView>(R.id.tvThemeSub).text =
            "${AppPrefs.getThemeMode(this)} (Tap to cycle dark / light / system)"
        view.findViewById<View>(R.id.rowTheme).setOnClickListener {
            val next = when (AppPrefs.getThemeMode(this)) { "dark" -> "light"; "light" -> "system"; else -> "dark" }
            AppPrefs.setThemeMode(this, next)
        }
        view.findViewById<TextView>(R.id.tvPowerSavingSub).text = if (AppPrefs.isPowerSaving(this)) "On" else "Off"
        view.findViewById<View>(R.id.rowPowerSaving).setOnClickListener {
            AppPrefs.setPowerSaving(this, !AppPrefs.isPowerSaving(this))
            render()
        }
        view.findViewById<TextView>(R.id.tvKeepAwakeSub).text = if (AppPrefs.isKeepScreenAwake(this)) "During transfers" else "Off"
        view.findViewById<View>(R.id.rowKeepAwake).setOnClickListener {
            AppPrefs.setKeepScreenAwake(this, !AppPrefs.isKeepScreenAwake(this))
            render()
        }
        view.findViewById<TextView>(R.id.tvBleRadarSub).text =
            if (AppPrefs.isBleRadarEnabled(this)) "On · Optional, speeds up Wi-Fi Direct discovery" else "Off · Wi-Fi Direct only"
        view.findViewById<View>(R.id.rowBleRadar).setOnClickListener {
            AppPrefs.setBleRadarEnabled(this, !AppPrefs.isBleRadarEnabled(this))
            render()
        }
        view.findViewById<TextView>(R.id.tvTempFilesSub).text = "${unfinishedSessions.size} partial transfer(s)"
        view.findViewById<View>(R.id.rowTempFiles).setOnClickListener { navigate(Screen.TEMP_FILES) }
        view.findViewById<View>(R.id.rowHelp).setOnClickListener { navigate(Screen.HELP) }
        c.addView(view)
    }

    private fun renderOpticalSettings(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_optical_settings, c, false)
        val presetsHost = view.findViewById<LinearLayout>(R.id.presetsContainer)
        OpticalPreset.entries.forEach { p ->
            val selected = AppPrefs.getOpticalPreset(this) == p
            presetsHost.addView(UiKit.infoRow(this, "${if (selected) "✓ " else ""}${p.displayName} · ${p.deviceTier}", "${p.payloadBytes} B · ECC ${p.ecc} · ${p.fps} FPS · ${p.gridCount} QR") {
                AppPrefs.setOpticalPreset(this, p)
                render()
            })
        }
        val grid = AppPrefs.getOpticalGrid(this)
        view.findViewById<TextView>(R.id.tvGridSub).text = "$grid QR (Tap to cycle 1 / 2 / 4)"
        view.findViewById<View>(R.id.rowGrid).setOnClickListener {
            AppPrefs.setOpticalGrid(this, when (grid) { 1 -> 2; 2 -> 4; else -> 1 })
            render()
        }
        val fps = AppPrefs.getOpticalFps(this)
        view.findViewById<TextView>(R.id.tvFpsSub).text = "$fps FPS (Tap to cycle 4 / 8 / 10 / 12 / 14 / 15 / 20 / 23 / 25 / 30)"
        view.findViewById<View>(R.id.rowFps).setOnClickListener {
            val opts = listOf(4, 8, 10, 12, 14, 15, 20, 23, 25, 30)
            AppPrefs.setOpticalFps(this, opts[(opts.indexOf(fps) + 1) % opts.size])
            render()
        }
        val payload = AppPrefs.getOpticalPayload(this)
        view.findViewById<TextView>(R.id.tvPayloadSub).text = "$payload bytes (Tap to cycle 256 / 512 / 1024 / 1200 / 1400 / 1800 / 2068 / 2400 / 2953)"
        view.findViewById<View>(R.id.rowPayload).setOnClickListener {
            val opts = listOf(256, 512, 1024, 1200, 1400, 1800, 2068, 2400, 2953)
            AppPrefs.setOpticalPayload(this, opts[(opts.indexOf(payload) + 1) % opts.size])
            render()
        }
        val ecc = AppPrefs.getOpticalEcc(this)
        view.findViewById<TextView>(R.id.tvEccSub).text = "ECC $ecc (Tap to cycle L / M / Q / H)"
        view.findViewById<View>(R.id.rowEcc).setOnClickListener {
            val opts = listOf("L", "M", "Q", "H")
            AppPrefs.setOpticalEcc(this, opts[(opts.indexOf(ecc) + 1) % opts.size])
            render()
        }
        view.findViewById<View>(R.id.btnRunCalibration).setOnClickListener {
            calSamples = 0
            calValid = 0
            requestAndGo(arrayOf(Manifest.permission.CAMERA), Screen.OPT_CALIBRATE)
        }
        view.findViewById<View>(R.id.btnOpticalSettingsDone).setOnClickListener { navigate(Screen.SETTINGS) }
        c.addView(view)
    }

    private fun renderTempFiles(c: LinearLayout) = renderListScreen(
        c,
        "Temporary files",
        "${unfinishedSessions.size} partial transfer(s) in app-private storage."
    ) { items, actions ->
        unfinishedSessions.forEach { s ->
            items.addView(UiKit.infoRow(this, "Transfer ${s.transferId.take(8)}…", "${formatBytes(s.bytesVerified)} · ${s.mode}", monoSub = true))
        }
        actions.addView(UiKit.primaryButton(this, "Delete all", enabled = unfinishedSessions.isNotEmpty()) {
            lifecycleScope.launch(Dispatchers.IO) {
                unfinishedSessions.forEach { StorageHelper.deleteSessionFiles(this@MainActivity, it.transferId); db.sessionDao().deleteById(it.transferId) }
                withContext(Dispatchers.Main) { navigate(Screen.SETTINGS) }
            }
        })
    }

    private fun renderHelp(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_help, c, false)
        view.findViewById<View>(R.id.rowDiagnostics).setOnClickListener { navigate(Screen.DIAGNOSTICS) }
        view.findViewById<View>(R.id.rowLegal).setOnClickListener { showLegalDocPicker() }
        view.findViewById<View>(R.id.rowWebsite).setOnClickListener {
            openExternalUrl("https://photon-share.vercel.app/")
        }
        view.findViewById<View>(R.id.rowGithub).setOnClickListener {
            openExternalUrl("https://github.com/ShashankKalwa/PhotonShare")
        }
        c.addView(view)
    }

    private fun openExternalUrl(url: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Throwable) {
            Toast.makeText(this, "No browser found to open $url", Toast.LENGTH_SHORT).show()
        }
    }

    private fun showLegalDocPicker() {
        val docs = listOf(
            "Privacy Policy" to "legal/PRIVACY_POLICY.md",
            "Terms of Service" to "legal/TERMS_OF_SERVICE.md",
            "Acceptable Use Policy" to "legal/ACCEPTABLE_USE_POLICY.md",
            "Copyright & IP Policy" to "legal/COPYRIGHT_AND_IP_POLICY.md",
            "Security Disclosure Policy" to "legal/SECURITY_DISCLOSURE_POLICY.md",
            "Contact & Grievance Policy" to "legal/CONTACT_AND_GRIEVANCE_POLICY.md",
            "Open-Source & Patent Notices" to "legal/THIRD_PARTY_NOTICES.md"
        )
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Legal & Notices (v1.0)")
            .setItems(docs.map { it.first }.toTypedArray()) { _, idx ->
                val (title, assetPath) = docs[idx]
                val body = try {
                    assets.open(assetPath).bufferedReader(Charsets.UTF_8).use { it.readText() }
                } catch (_: Throwable) {
                    "Document unavailable offline."
                }
                val tv = TextView(this).apply {
                    text = body
                    setTextIsSelectable(true)
                    setPadding(48, 32, 48, 32)
                    textSize = 12.5f
                }
                val scroll = android.widget.ScrollView(this).apply { addView(tv) }
                androidx.appcompat.app.AlertDialog.Builder(this)
                    .setTitle(title)
                    .setView(scroll)
                    .setPositiveButton("Close", null)
                    .show()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun readThermalStatus(): Int {
        return try {
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                pm.currentThermalStatus
            } else {
                0
            }
        } catch (_: Throwable) {
            0
        }
    }

    private fun renderDiagnostics(c: LinearLayout) {
        val view = layoutInflater.inflate(R.layout.screen_diagnostics, c, false)
        view.findViewById<TextView>(R.id.tvDiagFreeSpace).text = formatBytes(StorageHelper.availableBytes(this))
        val tail = StructuredLogger.entries.value.takeLast(12).joinToString("\n") { "[${it.component}] ${it.event}" }
        view.findViewById<TextView>(R.id.tvDiagLogs).text = tail.ifBlank { "No events logged yet." }
        val tvBench = view.findViewById<TextView>(R.id.tvDiagBench)
        val btnBench = view.findViewById<View>(R.id.btnRunBench)
        btnBench.setOnClickListener {
            btnBench.isEnabled = false
            tvBench.text = "Running 12 MB disk, AES-256-GCM & TCP loopback test…"
            lifecycleScope.launch {
                try {
                    val res = TurboBenchmark.run(File(cacheDir, "bench"))
                    val snap = radarLinkManager.readLinkSnapshot()
                    tvBench.text = buildString {
                        append(res.summary)
                        append("\nDevice: ${android.os.Build.MODEL} · API ${android.os.Build.VERSION.SDK_INT} · ")
                        append(if (radarLinkManager.deviceSupports5Ghz) "5 GHz Wi-Fi" else "2.4 GHz Wi-Fi")
                        append("\nThermal level: ${readThermalStatus()} · Current link: ${snap.bandLabel}")
                    }
                } catch (t: Throwable) {
                    tvBench.text = "Self-test failed: ${t.message}"
                } finally {
                    btnBench.isEnabled = true
                }
            }
        }
        view.findViewById<View>(R.id.btnCopyLogs).setOnClickListener {
            val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            cm.setPrimaryClip(ClipData.newPlainText("PhotonShare logs", tail))
            Toast.makeText(this, "Copied privacy-safe logs.", Toast.LENGTH_SHORT).show()
        }
        c.addView(view)
    }

    // ---------- CAMERA & HELPERS ----------
    private fun startCamera(previewView: PreviewView, isPairing: Boolean, isCompletion: Boolean, isCalibration: Boolean = false) {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            cameraProvider = provider
            val preview = Preview.Builder().build().also { it.setSurfaceProvider(previewView.surfaceProvider) }
            val resolutionSelector = ResolutionSelector.Builder()
                .setAspectRatioStrategy(AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY)
                .setResolutionStrategy(
                    ResolutionStrategy(
                        Size(1440, 1080),
                        ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                    )
                )
                .build()
            val analysis = ImageAnalysis.Builder()
                .setResolutionSelector(resolutionSelector)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also {
                    it.setAnalyzer(
                        cameraExecutor,
                        CameraQrAnalyzer(
                            onPacket = { pkt ->
                                if (isCalibration) {
                                    calValid++
                                } else if (isCompletion && pkt.type == ProtocolConstants.TYPE_COMPLETION && pkt.transferId.contentEquals(activeTidBytes)) {
                                    runOnUiThread {
                                        stopCamera()
                                        recordHistory(activeTid, "sender", "optical", activeManifest?.files?.map { f -> f.safeName } ?: emptyList(), activeManifest?.totalPlainBytes ?: 0L, "COMPLETED", true, System.currentTimeMillis() - transferStartMs)
                                        navigate(Screen.OPT_TX_FINISHED)
                                    }
                                } else if (!isPairing) {
                                    handleOpticalPacketRx(pkt)
                                }
                            },
                            onTextQr = { text ->
                                if (isPairing) runOnUiThread { handleScannedPairingText(text) }
                            },
                            onMetrics = { m ->
                                rxLatencyMs = m.decodeLatencyMs
                                rxSharpness = m.sharpnessScore
                                rxGlare = m.glareFraction
                                if (m.qrFoundCount > 0) rxQrSeenCount += m.qrFoundCount
                                if (!isPairing && !isCompletion && !isCalibration) {
                                    updateOpticalScanStatusThrottled()
                                }
                                if (isCalibration) {
                                    calSamples++
                                    runOnUiThread {
                                        val rec = when {
                                            m.glareFraction > 0.14 || m.sharpnessScore < 8.0 || m.decodeLatencyMs > 120 -> "Safe"
                                            m.decodeLatencyMs < 55 && m.sharpnessScore > 18.0 -> "Fast"
                                            else -> "Balanced"
                                        }
                                        activeStatusTv?.text = "Frames: $calSamples · Valid QR: $calValid · ${m.decodeLatencyMs}ms\nSharpness: ${"%.1f".format(m.sharpnessScore)} · Glare: ${"%.0f%%".format(m.glareFraction * 100)} · Suggest: $rec"
                                    }
                                }
                            }
                        )
                    )
                }
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
            } catch (t: Throwable) {
                StructuredLogger.log("error", "Camera", "Start failed: ${t.message}")
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun handleScannedPairingText(text: String) {
        when {
            text.startsWith("photonshare://pair?data=") && role == "sender" -> startTurboAndroidSenderFromQr(text)
            text.startsWith("photonshare://offer?data=") && role == "sender" -> {
                stopCamera()
                lifecycleScope.launch {
                    try {
                        val obj = JSONObject(String(Base64.getUrlDecoder().decode(text.removePrefix("photonshare://offer?data=")), Charsets.UTF_8))
                        val tidBytes = Base64.getUrlDecoder().decode(obj.getString("tid"))
                        activeTidBytes = tidBytes
                        activeTid = ProtocolCrypto.toHex(tidBytes)
                        val peerPk = Base64.getUrlDecoder().decode(obj.getString("pk"))
                        val sec = Base64.getUrlDecoder().decode(obj.getString("sec"))
                        val offerSdp = obj.getString("sdp")
                        val ecdh = ProtocolCrypto.generateEcdhKeyPair().also { turboEcdh = it }
                        val shared = ProtocolCrypto.deriveEcdhSharedSecret(ecdh.private, peerPk)
                        val keys = ProtocolCrypto.deriveTurboKeys(shared, sec, tidBytes)
                        turboSessionKey = keys.sessionKey
                        sasCode = keys.sasCode
                        val rtc = createWebRtcTransport().also { webRtcTransport = it }
                        val answerSdp = rtc.acceptOfferAndCreateAnswer(offerSdp)
                        val b64 = Base64.getUrlEncoder().withoutPadding()
                        val ansJson = JSONObject().put("v", 1).put("tid", obj.getString("tid")).put("pk", b64.encodeToString(ProtocolCrypto.exportEcdhPublicKeyRaw(ecdh.public))).put("sdp", answerSdp).put("feat", ProtocolConstants.ANDROID_SUPPORTED_FEATURES)
                        val ansUri = "photonshare://answer?data=${b64.encodeToString(ansJson.toString().toByteArray(Charsets.UTF_8))}"
                        pairingTextFallback = ansUri
                        pairingQrBitmap = withContext(Dispatchers.Default) { try { QrBitmapGenerator.encodeTextQr(ansUri, "L", 4) } catch (_: Throwable) { null } }
                        navigate(Screen.TURBO_TX_SHOW_REPLY)
                    } catch (_: Throwable) {
                        navigate(Screen.TURBO_INVALID_QR)
                    }
                }
            }
            text.startsWith("photonshare://answer?data=") && role == "receiver" -> {
                stopCamera()
                lifecycleScope.launch {
                    try {
                        val obj = JSONObject(String(Base64.getUrlDecoder().decode(text.removePrefix("photonshare://answer?data=")), Charsets.UTF_8))
                        val ansTid = Base64.getUrlDecoder().decode(obj.getString("tid"))
                        if (!ansTid.contentEquals(activeTidBytes)) {
                            navigate(Screen.TURBO_INVALID_QR)
                            return@launch
                        }
                        val peerPk = Base64.getUrlDecoder().decode(obj.getString("pk"))
                        val shared = ProtocolCrypto.deriveEcdhSharedSecret(turboEcdh!!.private, peerPk)
                        val keys = ProtocolCrypto.deriveTurboKeys(shared, turboQrSecret!!, activeTidBytes)
                        turboSessionKey = keys.sessionKey
                        sasCode = keys.sasCode
                        webRtcTransport?.acceptAnswer(obj.getString("sdp"))
                        navigate(Screen.TURBO_CONNECTING)
                    } catch (_: Throwable) {
                        navigate(Screen.TURBO_INVALID_QR)
                    }
                }
            }
            else -> {
                stopCamera()
                navigate(Screen.TURBO_INVALID_QR)
            }
        }
    }

    private fun stopCamera() {
        try { cameraProvider?.unbindAll() } catch (_: Throwable) {}
    }

    private fun resetOpticalRxState() {
        rxEncManifest = null
        rxManifestFrags.clear()
        rxManifestExpected = 0
        rxSeenKeys.clear()
        rxDecoders.clear()
        rxCompletedSegs.clear()
        rxBufferedData.clear()
        rxApproved = false
        rxDupCount = 0
        rxValidCount = 0
        rxBadCrcCount = 0
        rxQrSeenCount = 0
        rxLastStatusUpdateMs = 0L
        activeManifest = null
        activeTid = ""
        activeTidBytes = ByteArray(0)
        optShowCompletionQr = false
    }

    private fun refreshSelectedMeta() {
        var total = 0L
        val items = mutableListOf<Pair<String, Long>>()
        for (uri in selectedUris) {
            var name = "file"
            var size = 0L
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    name = c.getString(0) ?: "file"
                    size = c.getLong(1).coerceAtLeast(0L)
                }
            }
            items.add(name to size)
            total += size
        }
        selectedMeta = items
        selectedTotalBytes = total
    }

    private suspend fun buildStreamSourceFromUris(uris: List<Uri>, tidHex: String, mode: TransferMode, symbolSize: Int): BundleStreamSource = coroutineScope {
        val maxCompressBytes = 16L * 1024L * 1024L
        val sessionDir = StorageHelper.sessionDir(this@MainActivity, tidHex)
        // Bounded parallel metadata & SHA-256 prep (items #45/#49/#50) — big win for multi-file batches
        val sem = Semaphore(4)
        val prepared = uris.mapIndexed { i, uri ->
            async(Dispatchers.IO) {
                sem.withPermit {
                    var name = "file_$i"
                    val mime = contentResolver.getType(uri) ?: "application/octet-stream"
                    contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                        if (c.moveToFirst()) name = c.getString(0) ?: name
                    }
                    val ext = FilenameSanitizer.extensionOf(name)
                    val (actualSize, sha) = contentResolver.openInputStream(uri)?.use { StorageHelper.sha256Stream(it) }
                        ?: error("Could not read selected file: $name")
                    val compressible = actualSize in 256..maxCompressBytes && !CompressionEngine.shouldSkip(ext, mime)
                    if (compressible) {
                        val raw = contentResolver.openInputStream(uri)?.use { it.readBytes() }
                            ?: error("Could not read selected file: $name")
                        val comp = CompressionEngine.compressIfWorthwhile(raw, ext, mime)
                        if (comp.compression == "zstd") {
                            val tempFile = File(sessionDir, "tx_$i.bin")
                            tempFile.writeBytes(comp.bytes)
                            Triple(i, Triple(name, mime, ext), Triple(StreamSlice(null, tempFile, comp.bytes.size.toLong()), actualSize to sha, "zstd"))
                        } else {
                            Triple(i, Triple(name, mime, ext), Triple(StreamSlice(uri, null, actualSize), actualSize to sha, "none"))
                        }
                    } else {
                        Triple(i, Triple(name, mime, ext), Triple(StreamSlice(uri, null, actualSize), actualSize to sha, "none"))
                    }
                }
            }
        }.awaitAll().sortedBy { it.first }

        val entries = mutableListOf<ManifestFileEntry>()
        val slices = mutableListOf<StreamSlice>()
        var plainTotal = 0L
        var encodedOffset = 0L
        for ((i, meta, data) in prepared) {
            val (name, mime, ext) = meta
            val (slice, sizeSha, compression) = data
            val (actualSize, sha) = sizeSha
            val encSize = slice.size
            slices.add(slice)
            entries.add(
                ManifestFileEntry(
                    i,
                    FilenameSanitizer.sanitizeDisplayName(name),
                    FilenameSanitizer.sanitizeFilename(name, i),
                    mime,
                    ext,
                    actualSize,
                    encodedOffset,
                    encSize,
                    compression,
                    sha
                )
            )
            plainTotal += actualSize
            encodedOffset += encSize
        }
        val segSize = ProtocolConstants.DEFAULT_SEGMENT_BYTES
        val segCount = if (encodedOffset == 0L) 1 else ((encodedOffset + segSize - 1) / segSize).toInt()
        val bundleSha = ProtocolCrypto.sha256Hex(TransferManifest.computeBundleCanonical(entries).toByteArray(Charsets.UTF_8))
        val kdf = if (mode == TransferMode.OPTICAL) Argon2Params(saltHex = ProtocolCrypto.toHex(ProtocolCrypto.randomBytes(16))) else null
        val manifest = TransferManifest(
            transferId = tidHex, createdAt = Instant.now().toString(), mode = mode.wireValue,
            features = ProtocolConstants.ANDROID_SUPPORTED_FEATURES, segmentSize = segSize,
            symbolSize = if (mode == TransferMode.OPTICAL) symbolSize else 0,
            encrypted = true, kdf = kdf, totalPlainBytes = plainTotal, totalEncodedBytes = encodedOffset,
            segmentCount = segCount, bundleSha256 = bundleSha, files = entries
        )
        BundleStreamSource(manifest, slices, contentResolver)
    }

    private fun persistSessionCheckpoint(
        tid: String,
        role: String,
        mode: String,
        state: String,
        manifest: TransferManifest?,
        completedSegs: Set<Int>,
        bytesVerified: Long,
        resumeOff: Long
    ) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val now = System.currentTimeMillis()
                db.sessionDao().upsert(
                    TransferSessionEntity(
                        transferId = tid,
                        role = role,
                        mode = mode,
                        state = state,
                        manifestJson = manifest?.let { String(it.toJsonBytes(), Charsets.UTF_8) },
                        completedSegmentsCsv = completedSegs.sorted().joinToString(","),
                        bytesVerified = bytesVerified,
                        resumeOffset = resumeOff,
                        resumeCount = resumeCount,
                        overheadBytes = 0L,
                        extraSymbols = 0,
                        avgBytesPerSec = speedBps,
                        verifiedSha256Match = null,
                        errorMessage = null,
                        createdAt = if (transferStartMs > 0) transferStartMs else now,
                        updatedAt = now
                    )
                )
            } catch (_: Throwable) {}
        }
    }

    private fun recordHistory(tid: String, role: String, mode: String, names: List<String>, bytes: Long, status: String, verified: Boolean, durMs: Long) {
        lifecycleScope.launch(Dispatchers.IO) {
            try {
                db.historyDao().insert(
                    TransferHistoryEntity(
                        id = UUID.randomUUID().toString(), transferId = tid.ifBlank { UUID.randomUUID().toString() },
                        role = role, mode = mode, fileNamesSummary = names.joinToString(", "),
                        totalBytes = bytes, finalStatus = status, verified = verified, resumeCount = resumeCount,
                        avgBytesPerSec = if (durMs > 0) bytes / (durMs / 1000.0) else 0.0,
                        overheadBytes = 0L, durationMs = durMs, finishedAt = System.currentTimeMillis(), errorMessage = null
                    )
                )
            } catch (_: Throwable) {}
        }
    }

    private fun buildTurboPermissions(): Array<String> {
        val list = mutableListOf(Manifest.permission.CAMERA)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            list.add(Manifest.permission.NEARBY_WIFI_DEVICES)
            list.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            list.add(Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return list.toTypedArray()
    }

    private fun cleanupSession() {
        transferJob?.cancel()
        stopCamera()
        rtcRxJob?.cancel()
        rtcRxJob = null
        rtcRxChannel?.close()
        rtcRxChannel = null
        extraTurboLanes.forEach { try { it.close() } catch (_: Throwable) {} }
        extraTurboLanes.clear()
        turboActiveLaneCount = 1
        tcpTransport?.close()
        tcpTransport = null
        webRtcTransport?.close()
        webRtcTransport = null
        wifiLink?.release?.invoke()
        wifiLink = null
        try { localLinkManager.stopAll() } catch (_: Throwable) {}
        try { bleRadarHelper.stop() } catch (_: Throwable) {}
        try { browserLinkServer?.stop() } catch (_: Throwable) {}
        browserLinkServer = null
        browserLinkUrl = ""
        browserLinkAltUrls = emptyList()
        browserLinkQr = null
        browserLinkIncoming.clear()
        browserLinkStatusTv = null
        try { radarLinkManager.stop() } catch (_: Throwable) {}
        bleBeacons = emptyList()
        bleBoostStatus = null
        radarPeers = emptyList()
        radarPeersContainer = null
        radarViewRef = null
        radarStatusTvRef = null
        radarNonce?.fill(0)
        radarNonce = null
        turboIncrementalSha = null
        peerConfirmedBytes.set(0L)
        turboQueuePct = 0
        turboBottleneckLabel = "Balanced"
        activeRadarHostIp = ""
        TransferForegroundService.stop(this)
        pairingQrBitmap = null
        pairingTextFallback = ""
        optQrBitmap = null
        for (i in optQrBitmaps.indices) optQrBitmaps[i] = null
        optCompletionBitmap = null
        optFullscreen = false
        paused = false
        // Wipe cryptographic material and passphrases from memory on session teardown
        opticalPassphrase = ""
        optKeys = null
        rxEncManifest = null
        turboSessionKey?.fill(0)
        turboSessionKey = null
        turboQrSecret?.fill(0)
        turboQrSecret = null
        turboEcdh = null
        sasCode = ""
        localSasOk = false
        peerSasOk = false
        rxApproved = false
        synchronized(rtcSeqLock) {
            rtcSendSeq = 1uL
            rtcRecvSeq = 1uL
        }
        synchronized(rxBufStream) { rxBufStream.reset() }
        resumingSession = null
        cachedTurboSource = null
        pendingResumeOffset = 0L
        pendingResumePrefixSha = ""
        awaitingFirstTurboData = false
        resumeCount = 0
        turboFinalizing.set(false)
        conflictActions.clear()
        turboPeerHost = ""
        turboPeerPort = 0
        reconnectAttempt = 0
        pendingPermissionAction = null
    }

    private fun estimateOpticalQrCount(
        totalPlainBytes: Long,
        fileCount: Int,
        payloadBytes: Int,
        segmentBytes: Long = ProtocolConstants.DEFAULT_SEGMENT_BYTES.toLong(),
        repairPercent: Int = 65
    ): Triple<Int, Int, Int> {
        val safeBytes = totalPlainBytes.coerceAtLeast(0L)
        val rawMax = (payloadBytes - ProtocolConstants.OPTICAL_ENVELOPE_OVERHEAD).coerceIn(128, ProtocolConstants.MAX_OPTICAL_SYMBOL_BYTES)
        val symbolSize = RaptorQCodec.alignSymbolSize(rawMax)
        val transportMax = symbolSize + 4
        val fragChunk = transportMax.coerceIn(160, 1100)
        val estManifestWire = 23 + 16 + 420 + fileCount.coerceAtLeast(1) * 240
        val estManifestFrags = ((estManifestWire + fragChunk - 1) / fragChunk).coerceAtLeast(1)
        val segCount = if (safeBytes == 0L) 1 else ((safeBytes + segmentBytes - 1) / segmentBytes).toInt()

        var totalData = 0
        var totalAll = 0
        for (i in 0 until segCount) {
            val segPlain = if (safeBytes == 0L) 0L else minOf(segmentBytes, safeBytes - i * segmentBytes)
            val encSegLen = segPlain + 16L
            val sourceSymbols = ((encSegLen + symbolSize - 1) / symbolSize).toInt().coerceAtLeast(1)
            val repairSymbols = kotlin.math.ceil(sourceSymbols * repairPercent / 100.0).toInt().coerceAtLeast(2)
            val dataQrs = sourceSymbols + repairSymbols
            val manifestRepeats = (dataQrs + 9) / 10
            totalData += dataQrs
            totalAll += dataQrs + manifestRepeats * estManifestFrags
        }
        return Triple(totalAll, totalData, segCount)
    }

    private fun formatBytes(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> "${"%.1f".format(b / 1024.0)} KB"
        else -> "${"%.2f".format(b / (1024.0 * 1024.0))} MB"
    }

    private fun formatSec(sec: Double): String = when {
        sec < 1.0 -> "< 1 s"
        sec < 60.0 -> "${sec.toInt()} s"
        else -> "${(sec / 60).toInt()}m ${(sec % 60).toInt()}s"
    }

    override fun onDestroy() {
        cleanupSession()
        cameraExecutor.shutdown()
        super.onDestroy()
    }
}
