package app.photonshare

import app.photonshare.engine.RaptorQCodec
import app.photonshare.engine.StorageHelper
import app.photonshare.protocol.Argon2Params
import app.photonshare.protocol.Crc32c
import app.photonshare.protocol.ManifestFileEntry
import app.photonshare.protocol.TransferManifest
import app.photonshare.protocol.TransferMode
import app.photonshare.protocol.DecodeResult
import app.photonshare.protocol.FilenameSanitizer
import app.photonshare.protocol.ProtocolConstants
import app.photonshare.protocol.ProtocolCrypto
import app.photonshare.protocol.ProtocolErrorCode
import app.photonshare.protocol.ProtocolPackets
import app.photonshare.protocol.TransferState
import app.photonshare.protocol.TransferStateMachine
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Validates the Kotlin protocol implementation against the exact same
 * spec/test-vectors.json file consumed by the TypeScript/Web test suite.
 */
class ProtocolVectorsTest {
    private val vectors: JSONObject by lazy {
        val candidates = listOf(
            File("../spec/test-vectors.json"),
            File("../../spec/test-vectors.json"),
            File("spec/test-vectors.json")
        )
        val file = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate spec/test-vectors.json from ${File(".").absolutePath}")
        JSONObject(file.readText(Charsets.UTF_8))
    }

    @Test
    fun crc32cVectorsMatch() {
        val arr = vectors.getJSONArray("crc32c")
        for (i in 0 until arr.length()) {
            val v = arr.getJSONObject(i)
            val input = ProtocolCrypto.fromHex(v.getString("inputHex"))
            val expected = v.getLong("expectedUint32").toUInt()
            val actual = Crc32c.compute(input)
            assertEquals("CRC-32C mismatch at vector $i", expected, actual)
        }
    }

    @Test
    fun sha256VectorsMatch() {
        val arr = vectors.getJSONArray("sha256")
        for (i in 0 until arr.length()) {
            val v = arr.getJSONObject(i)
            val input = ProtocolCrypto.fromHex(v.getString("inputHex"))
            val expected = v.getString("expectedHex")
            assertEquals(expected, ProtocolCrypto.sha256Hex(input))
        }
    }

    @Test
    fun opticalPacketVectorsMatchAndRejectCorrupt() {
        val opt = vectors.getJSONObject("opticalPackets")
        val valid = opt.getJSONObject("validData")
        val raw = ProtocolCrypto.fromHex(valid.getString("rawHex"))

        val decoded = ProtocolPackets.decodeOptical(raw)
        assertTrue("Expected valid decode", decoded is DecodeResult.Ok)
        val pkt = (decoded as DecodeResult.Ok).value
        assertEquals(valid.getInt("version"), pkt.version)
        assertEquals(valid.getInt("type"), pkt.type)
        assertEquals(valid.getInt("flags"), pkt.flags)
        assertEquals(valid.getString("transferIdHex"), ProtocolCrypto.toHex(pkt.transferId))
        assertEquals(valid.getLong("segmentIndex").toUInt(), pkt.segmentIndex)
        assertEquals(valid.getLong("symbolId").toUInt(), pkt.symbolId)
        assertEquals(valid.getLong("segmentLength").toUInt(), pkt.segmentLength)
        assertEquals(valid.getInt("symbolSize"), pkt.symbolSize)
        assertEquals(valid.getString("payloadHex"), ProtocolCrypto.toHex(pkt.payload))

        // Re-encode must match byte-for-byte
        assertArrayEquals(raw, ProtocolPackets.encodeOptical(pkt))

        // Corrupt vectors
        val badCrc = ProtocolPackets.decodeOptical(ProtocolCrypto.fromHex(opt.getString("invalidCrcHex")))
        assertEquals(ProtocolErrorCode.ERR_BAD_CRC, (badCrc as DecodeResult.Err).code)

        val badMagic = ProtocolPackets.decodeOptical(ProtocolCrypto.fromHex(opt.getString("invalidMagicHex")))
        assertEquals(ProtocolErrorCode.ERR_BAD_MAGIC, (badMagic as DecodeResult.Err).code)

        val badVer = ProtocolPackets.decodeOptical(ProtocolCrypto.fromHex(opt.getString("invalidVersionHex")))
        assertEquals(ProtocolErrorCode.ERR_VERSION_MISMATCH, (badVer as DecodeResult.Err).code)
    }

    @Test
    fun turboFrameVectorsMatch64BitOffsets() {
        val valid = vectors.getJSONObject("turboFrames").getJSONObject("validData")
        val raw = ProtocolCrypto.fromHex(valid.getString("rawHex"))
        val decoded = ProtocolPackets.decodeTurbo(raw)
        assertTrue(decoded is DecodeResult.Ok)
        val frame = (decoded as DecodeResult.Ok).value
        assertEquals(valid.getString("offsetDecimal"), frame.offset.toString())
        assertEquals(valid.getString("payloadHex"), ProtocolCrypto.toHex(frame.payload))
        assertArrayEquals(raw, ProtocolPackets.encodeTurbo(frame))
    }

    @Test
    fun cryptoHkdfSasAndAesGcmVectorsMatch() {
        val cryptoObj = vectors.getJSONObject("crypto")
        val turbo = cryptoObj.getJSONObject("turbo")
        val keys = ProtocolCrypto.deriveTurboKeys(
            ecdhSecret = ProtocolCrypto.fromHex(turbo.getString("ecdhSecretHex")),
            qrSecret = ProtocolCrypto.fromHex(turbo.getString("qrSecretHex")),
            transferId = ProtocolCrypto.fromHex(turbo.getString("transferIdHex"))
        )
        assertEquals(turbo.getString("saltHex"), ProtocolCrypto.toHex(keys.salt))
        assertEquals(turbo.getString("sessionKeyHex"), ProtocolCrypto.toHex(keys.sessionKey))
        assertEquals(turbo.getString("sasCode"), keys.sasCode)

        val ct = ProtocolCrypto.aesGcmEncrypt(
            key = keys.sessionKey,
            nonce = ProtocolCrypto.fromHex(turbo.getString("nonceHex")),
            plaintext = ProtocolCrypto.fromHex(turbo.getString("plaintextHex")),
            aad = ProtocolCrypto.fromHex(turbo.getString("aadHex"))
        )
        assertEquals(turbo.getString("ciphertextAndTagHex"), ProtocolCrypto.toHex(ct))

        val pt = ProtocolCrypto.aesGcmDecrypt(
            key = keys.sessionKey,
            nonce = ProtocolCrypto.fromHex(turbo.getString("nonceHex")),
            ciphertextAndTag = ct,
            aad = ProtocolCrypto.fromHex(turbo.getString("aadHex"))
        )
        assertEquals(turbo.getString("plaintextHex"), ProtocolCrypto.toHex(pt))

        val optical = cryptoObj.getJSONObject("opticalHkdf")
        val optKeys = ProtocolCrypto.deriveOpticalKeysFromRaw(
            kdfOut = ProtocolCrypto.fromHex(optical.getString("kdfOutHex")),
            salt = ProtocolCrypto.fromHex(optical.getString("saltHex")),
            transferId = ProtocolCrypto.fromHex(optical.getString("transferIdHex"))
        )
        assertEquals(optical.getString("segmentKeyHex"), ProtocolCrypto.toHex(optKeys.segmentKey))
        assertEquals(optical.getString("manifestKeyHex"), ProtocolCrypto.toHex(optKeys.manifestKey))
    }

    @Test
    fun filenameSanitizerVectorsMatch() {
        val arr = vectors.getJSONArray("filenames")
        for (i in 0 until arr.length()) {
            val v = arr.getJSONObject(i)
            val actual = FilenameSanitizer.sanitizeFilename(v.getString("input"), v.getInt("index"))
            assertEquals("Filename mismatch for ${v.getString("input")}", v.getString("safeName"), actual)
        }
    }

    @Test
    fun stateTransitionsVectorsMatch() {
        val arr = vectors.getJSONArray("stateTransitions")
        for (i in 0 until arr.length()) {
            val v = arr.getJSONObject(i)
            val from = TransferState.valueOf(v.getString("from"))
            val to = TransferState.valueOf(v.getString("to"))
            val allowed = v.getBoolean("allowed")
            assertEquals("Transition $from -> $to", allowed, TransferStateMachine.canTransition(from, to))
        }
    }

    @Test
    fun ecdhRaw65AndSpkiInterop() {
        val alice = ProtocolCrypto.generateEcdhKeyPair()
        val bob = ProtocolCrypto.generateEcdhKeyPair()
        val aliceRaw = ProtocolCrypto.exportEcdhPublicKeyRaw(alice.public)
        val bobRaw = ProtocolCrypto.exportEcdhPublicKeyRaw(bob.public)
        assertEquals(65, aliceRaw.size)
        assertEquals(0x04, aliceRaw[0].toInt() and 0xff)
        val s1 = ProtocolCrypto.deriveEcdhSharedSecret(alice.private, bobRaw)
        val s2 = ProtocolCrypto.deriveEcdhSharedSecret(bob.private, alice.public.encoded)
        assertArrayEquals(s1, s2)
    }

    @Test
    fun raptorQCrossPlatformVectorDecodesWasmPackets() {
        val rq = vectors.getJSONObject("raptorq")
        val expected = ProtocolCrypto.fromHex(rq.getString("dataHex"))
        val dataLen = rq.getInt("dataLength")
        val maxTransport = rq.getInt("maxTransportPayloadBytes")
        val arr = rq.getJSONArray("packetsHex")
        val packets = (0 until arr.length()).map { ProtocolCrypto.fromHex(arr.getString(it)) }

        // Decode WASM-generated packets in reverse order, dropping source symbol 0
        val dec = RaptorQCodec.SegmentDecoder(dataLen, maxTransport)
        var out: ByteArray? = null
        for (i in packets.size - 1 downTo 1) {
            out = dec.pushWirePacket(packets[i])
            if (out != null) break
        }
        assertTrue("Expected Kotlin RaptorQDecoder to decode WASM packets with loss", out != null)
        assertArrayEquals(expected, out)

        // Check Kotlin Encoder produces compatible wire packets decodable by SegmentDecoder
        val ktPackets = RaptorQCodec.encodeSegmentPackets(expected, maxTransport, rq.getInt("repairPercent"))
        val dec2 = RaptorQCodec.SegmentDecoder(dataLen, maxTransport)
        var out2: ByteArray? = null
        for (i in ktPackets.size - 1 downTo 1) {
            out2 = dec2.pushWirePacket(ktPackets[i])
            if (out2 != null) break
        }
        assertArrayEquals(expected, out2)
        // Verify source symbols (ESI 0..K-1) match Rust WASM byte-for-byte
        val k = (dataLen + (maxTransport - 4) - 1) / (maxTransport - 4)
        for (esi in 0 until k) {
            assertArrayEquals("Source symbol ESI=$esi mismatch vs WASM", packets[esi], ktPackets[esi])
        }
    }

    @Test
    fun manifestRejectsUnencryptedUnsafeKdfAndBadBundleSha() {
        val entry = ManifestFileEntry(
            index = 0,
            displayName = "doc.txt",
            safeName = "doc.txt",
            mimeType = "text/plain",
            extension = "txt",
            size = 100L,
            encodedOffset = 0L,
            encodedSize = 100L,
            compression = "none",
            sha256 = "b".repeat(64)
        )
        val goodBundleSha = ProtocolCrypto.sha256Hex(TransferManifest.computeBundleCanonical(listOf(entry)).toByteArray(Charsets.UTF_8))
        val valid = TransferManifest(
            transferId = "a".repeat(32),
            createdAt = "2026-12-28T00:00:00Z",
            mode = TransferMode.OPTICAL.wireValue,
            features = ProtocolConstants.ANDROID_SUPPORTED_FEATURES,
            segmentSize = 4 * 1024 * 1024,
            symbolSize = 512,
            encrypted = true,
            kdf = Argon2Params(memoryKiB = 65536, iterations = 2, parallelism = 1, saltHex = "c".repeat(32)),
            totalPlainBytes = 100L,
            totalEncodedBytes = 100L,
            segmentCount = 1,
            bundleSha256 = goodBundleSha,
            files = listOf(entry)
        )
        assertTrue(TransferManifest.parseAndValidate(valid.toJsonBytes()) is DecodeResult.Ok)
        assertTrue(TransferManifest.parseAndValidate(valid.copy(encrypted = false).toJsonBytes()) is DecodeResult.Err)
        assertTrue(TransferManifest.parseAndValidate(valid.copy(kdf = valid.kdf!!.copy(memoryKiB = 524288)).toJsonBytes()) is DecodeResult.Err)
        assertTrue(TransferManifest.parseAndValidate(valid.copy(bundleSha256 = "d".repeat(64)).toJsonBytes()) is DecodeResult.Err)
    }

    @Test
    fun streamingPrefixShaAndVerifiedWriteWorkAndRollbackOnMismatch() {
        val src = File.createTempFile("ps_stream_src_", ".bin")
        val outGood = File.createTempFile("ps_stream_good_", ".bin").apply { delete() }
        val outBad = File.createTempFile("ps_stream_bad_", ".bin").apply { delete() }
        try {
            // 192 KB spans three 64 KB streaming buffers
            val data = ByteArray(192 * 1024) { i -> ((i * 29 + 7) and 0xff).toByte() }
            src.writeBytes(data)

            val prefixLen = 100_000
            val expectedPrefix = ProtocolCrypto.sha256Hex(data.copyOfRange(0, prefixLen))
            assertEquals(expectedPrefix, StorageHelper.sha256FilePrefix(src, prefixLen.toLong()))

            val sliceOffset = 10_000
            val sliceLen = 150_000
            val sliceExpected = data.copyOfRange(sliceOffset, sliceOffset + sliceLen)
            val sliceSha = ProtocolCrypto.sha256Hex(sliceExpected)

            val ok = StorageHelper.streamVerifyToFile(
                encodedFile = src,
                encodedOffset = sliceOffset.toLong(),
                encodedSize = sliceLen.toLong(),
                expectedPlainSize = sliceLen.toLong(),
                expectedSha256 = sliceSha,
                outputFile = outGood
            )
            assertTrue("Expected streaming verify to succeed", ok)
            assertArrayEquals(sliceExpected, outGood.readBytes())

            // Mismatched hash must fail and leave no output or .tmp file behind
            val bad = StorageHelper.streamVerifyToFile(
                encodedFile = src,
                encodedOffset = sliceOffset.toLong(),
                encodedSize = sliceLen.toLong(),
                expectedPlainSize = sliceLen.toLong(),
                expectedSha256 = "0".repeat(64),
                outputFile = outBad
            )
            assertTrue("Expected mismatched hash to fail", !bad)
            assertTrue("Expected no output file on failure", !outBad.exists())
            assertTrue("Expected no leftover .tmp file on failure", !File(outBad.parentFile, "${outBad.name}.tmp").exists())
        } finally {
            src.delete()
            outGood.delete()
            outBad.delete()
        }
    }

    @Test
    fun binaryQrRoundtripPreservesAllByteValues() {
        val raw = ByteArray(256) { i -> i.toByte() }
        raw[0] = 'P'.code.toByte()
        raw[1] = 'S'.code.toByte()
        raw[2] = 'H'.code.toByte()
        raw[3] = '1'.code.toByte()
        val hints = mapOf(
            com.google.zxing.EncodeHintType.ERROR_CORRECTION to com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.L,
            com.google.zxing.EncodeHintType.CHARACTER_SET to "ISO-8859-1",
            com.google.zxing.EncodeHintType.MARGIN to 4
        )
        val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
            String(raw, Charsets.ISO_8859_1),
            com.google.zxing.BarcodeFormat.QR_CODE,
            0,
            0,
            hints
        )
        val scale = 4
        val w = matrix.width * scale
        val h = matrix.height * scale
        val pixels = IntArray(w * h) { idx ->
            val mx = (idx % w) / scale
            val my = (idx / w) / scale
            if (matrix.get(mx, my)) 0x000000 else 0xffffff
        }
        val bmp = com.google.zxing.BinaryBitmap(
            com.google.zxing.common.HybridBinarizer(
                com.google.zxing.RGBLuminanceSource(w, h, pixels)
            )
        )
        val decodeHints = mapOf(
            com.google.zxing.DecodeHintType.TRY_HARDER to true,
            com.google.zxing.DecodeHintType.CHARACTER_SET to "ISO-8859-1"
        )
        val res = com.google.zxing.qrcode.QRCodeReader().decode(bmp, decodeHints)
        val segs = res.resultMetadata[com.google.zxing.ResultMetadataType.BYTE_SEGMENTS] as List<*>
        val decoded = segs.first() as ByteArray
        assertArrayEquals("Binary QR ISO-8859-1 byte roundtrip mismatch", raw, decoded)
    }

    @Test
    fun qrV40MaxOpticalPacketRoundtripsLosslessly() {
        val raw = ByteArray(2952) { i -> ((i * 37 + 13) and 0xff).toByte() }
        raw[0] = 'P'.code.toByte()
        raw[1] = 'S'.code.toByte()
        raw[2] = 'H'.code.toByte()
        raw[3] = '1'.code.toByte()
        val hints = mapOf(
            com.google.zxing.EncodeHintType.ERROR_CORRECTION to com.google.zxing.qrcode.decoder.ErrorCorrectionLevel.L,
            com.google.zxing.EncodeHintType.CHARACTER_SET to "ISO-8859-1",
            com.google.zxing.EncodeHintType.MARGIN to 4
        )
        val matrix = com.google.zxing.qrcode.QRCodeWriter().encode(
            String(raw, Charsets.ISO_8859_1),
            com.google.zxing.BarcodeFormat.QR_CODE,
            0,
            0,
            hints
        )
        val scale = 2
        val w = matrix.width * scale
        val h = matrix.height * scale
        val pixels = IntArray(w * h) { idx ->
            if (matrix.get((idx % w) / scale, (idx / w) / scale)) 0x000000 else 0xffffff
        }
        val bmp = com.google.zxing.BinaryBitmap(
            com.google.zxing.common.HybridBinarizer(
                com.google.zxing.RGBLuminanceSource(w, h, pixels)
            )
        )
        val decodeHints = mapOf(
            com.google.zxing.DecodeHintType.TRY_HARDER to true,
            com.google.zxing.DecodeHintType.CHARACTER_SET to "ISO-8859-1"
        )
        val res = com.google.zxing.qrcode.QRCodeReader().decode(bmp, decodeHints)
        val segs = res.resultMetadata[com.google.zxing.ResultMetadataType.BYTE_SEGMENTS] as List<*>
        val decoded = segs.first() as ByteArray
        assertArrayEquals("QR v40 2952 B packet roundtrip mismatch", raw, decoded)
    }
}
