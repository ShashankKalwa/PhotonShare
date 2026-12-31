package app.photonshare.optical

import android.graphics.Bitmap
import android.graphics.Color
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import app.photonshare.engine.RateLimiter
import app.photonshare.engine.StructuredLogger
import app.photonshare.protocol.DecodeResult
import app.photonshare.protocol.OpticalPacket
import app.photonshare.protocol.ProtocolConstants
import app.photonshare.protocol.ProtocolPackets
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import java.util.Arrays
import zxingcpp.BarcodeReader

/**
 * Generates integer-scaled crisp QR bitmaps with required 4-module quiet zone (no anti-aliasing/smoothing).
 */
object QrBitmapGenerator {
    fun encodeBinaryQr(
        bytes: ByteArray,
        eccLevel: String = "L",
        moduleScalePx: Int = 6,
        quietZoneModules: Int = 4
    ): Bitmap {
        val ecc = when (eccLevel.uppercase()) {
            "M" -> ErrorCorrectionLevel.M
            "Q" -> ErrorCorrectionLevel.Q
            "H" -> ErrorCorrectionLevel.H
            else -> ErrorCorrectionLevel.L
        }
        val content = String(bytes, Charsets.ISO_8859_1)
        val hints = mapOf(
            EncodeHintType.ERROR_CORRECTION to ecc,
            EncodeHintType.CHARACTER_SET to "ISO-8859-1",
            EncodeHintType.MARGIN to quietZoneModules
        )
        val matrix = QRCodeWriter().encode(content, BarcodeFormat.QR_CODE, 0, 0, hints)
        val mw = matrix.width
        val mh = matrix.height
        val w = mw * moduleScalePx
        val h = mh * moduleScalePx
        val pixels = IntArray(w * h)
        // Fast run-length row fill + System.arraycopy vertical row duplication (~5-10x faster than nested per-pixel loops)
        for (my in 0 until mh) {
            val baseRowOffset = my * moduleScalePx * w
            var mx = 0
            while (mx < mw) {
                val isDark = matrix.get(mx, my)
                val startX = mx
                while (mx < mw && matrix.get(mx, my) == isDark) mx++
                val color = if (isDark) Color.BLACK else Color.WHITE
                Arrays.fill(pixels, baseRowOffset + startX * moduleScalePx, baseRowOffset + mx * moduleScalePx, color)
            }
            for (dy in 1 until moduleScalePx) {
                System.arraycopy(pixels, baseRowOffset, pixels, baseRowOffset + dy * w, w)
            }
        }
        return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888)
    }

    fun encodeTextQr(
        text: String,
        eccLevel: String = "L",
        moduleScalePx: Int = 6,
        quietZoneModules: Int = 4
    ): Bitmap = encodeBinaryQr(text.toByteArray(Charsets.UTF_8), eccLevel, moduleScalePx, quietZoneModules)
}

data class CameraFrameMetrics(
    val sharpnessScore: Double,
    val glareFraction: Double,
    val decodeLatencyMs: Long,
    val qrFoundCount: Int
)

/**
 * CameraX ImageAnalysis analyzer powered by ZXing-C++ (`io.github.zxing-cpp:android`).
 * Supports 1, 2, or 4 simultaneous QR codes per frame, checks sharpness & glare,
 * validates PhotonShare CRC-32C before passing packets upstream.
 */
class CameraQrAnalyzer(
    private val onPacket: (OpticalPacket) -> Unit,
    private val onTextQr: (String) -> Unit,
    private val onMetrics: (CameraFrameMetrics) -> Unit
) : ImageAnalysis.Analyzer {

    private val invalidRateLimiter = RateLimiter(ProtocolConstants.MAX_INVALID_PER_SEC)
    private val infoRateLimiter = RateLimiter(2)

    private val reader = BarcodeReader().apply {
        options = BarcodeReader.Options(
            formats = setOf(BarcodeReader.Format.QR_CODE),
            tryHarder = true,
            // Allow rotated phones and close-up high-resolution frames to decode reliably
            tryRotate = true,
            tryDownscale = true,
            maxNumberOfSymbols = 4
        )
    }

    override fun analyze(image: ImageProxy) {
        val startNs = System.nanoTime()
        try {
            val yPlane = image.planes[0]
            val yBuf = yPlane.buffer
            val len = yBuf.remaining()
            if (len <= 0) return
            val sampleStep = maxOf(1, len / 4096)
            var glarePixels = 0
            var samples = 0
            var edgeSum = 0.0
            var prev = yBuf.get(0).toInt() and 0xff
            var idx = 0
            while (idx < len) {
                val v = yBuf.get(idx).toInt() and 0xff
                if (v >= 250) glarePixels++
                edgeSum += kotlin.math.abs(v - prev)
                prev = v
                samples++
                idx += sampleStep
            }
            val glareFraction = if (samples > 0) glarePixels.toDouble() / samples else 0.0
            val sharpnessScore = if (samples > 0) (edgeSum / samples) else 0.0

            val results = reader.read(image)
            val latencyMs = (System.nanoTime() - startNs) / 1_000_000L

            for (res in results) {
                val rawBytes = res.bytes
                if (rawBytes != null && rawBytes.size >= 48 &&
                    rawBytes[0] == 0x50.toByte() && rawBytes[1] == 0x53.toByte() &&
                    rawBytes[2] == 0x48.toByte() && rawBytes[3] == 0x31.toByte()
                ) {
                    when (val decoded = ProtocolPackets.decodeOptical(rawBytes)) {
                        is DecodeResult.Ok -> onPacket(decoded.value)
                        is DecodeResult.Err -> {
                            if (invalidRateLimiter.allow()) {
                                StructuredLogger.log("warn", "OpticalRx", decoded.message, decoded.code.name)
                            }
                        }
                    }
                } else {
                    if (infoRateLimiter.allow()) {
                        StructuredLogger.log(
                            "info",
                            "OpticalRx",
                            "Non-PSH1 QR seen (${rawBytes?.size ?: 0} B, contentType=${res.contentType}, hasError=${res.error != null})"
                        )
                    }
                    res.text?.let { onTextQr(it) }
                }
            }
            onMetrics(CameraFrameMetrics(sharpnessScore, glareFraction, latencyMs, results.size))
        } catch (t: Throwable) {
            StructuredLogger.log("warn", "OpticalRx", "Frame decode error: ${t.message}")
        } finally {
            image.close()
        }
    }
}
