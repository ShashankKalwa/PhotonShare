package app.photonshare.turbo

import app.photonshare.protocol.DecodeResult
import app.photonshare.protocol.ProtocolConstants
import app.photonshare.protocol.ProtocolCrypto
import app.photonshare.protocol.ProtocolPackets
import app.photonshare.protocol.TurboFrame
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * High-throughput, length-prefixed binary TCP transport for Turbo mode (Android <-> Android).
 * Always encrypted with AES-256-GCM after ephemeral ECDH + session secret key derivation.
 *
 * Tuned for single-hop local Wi-Fi Direct links (SMUFF-inspired):
 * - 2 MiB socket send/receive buffers + 512 KiB buffered streams
 * - Reusable Cipher instance per thread (avoids per-frame JCA lookup/GC churn)
 * - Batched flush support (`flushNow = false` + explicit `flush()`) to cut ACK/syscall overhead
 * - Reusable header/payload scratch buffers on the hot receive path
 */
class TurboTcpTransport {
    private var serverSocket: ServerSocket? = null
    private var socket: Socket? = null
    private var input: DataInputStream? = null
    private var output: DataOutputStream? = null
    private val seqLock = Any()
    private val writeLock = Any()
    private var sendSeq: ULong = 1uL
    private var recvSeq: ULong = 1uL
    private var unFlushedBytes: Long = 0L

    private val encCipherTl = object : ThreadLocal<Cipher>() {
        override fun initialValue(): Cipher = Cipher.getInstance("AES/GCM/NoPadding")
    }
    private val decCipherTl = object : ThreadLocal<Cipher>() {
        override fun initialValue(): Cipher = Cipher.getInstance("AES/GCM/NoPadding")
    }
    private val rxHeaderScratch = ByteArray(ProtocolConstants.TURBO_HEADER_SIZE)
    private var cachedEncKeyRef: ByteArray? = null
    private var cachedEncSpec: SecretKeySpec? = null
    private var cachedDecKeyRef: ByteArray? = null
    private var cachedDecSpec: SecretKeySpec? = null

    suspend fun listen(port: Int = ProtocolConstants.TURBO_TCP_DEFAULT_PORT): Int = withContext(Dispatchers.IO) {
        val srv = ServerSocket()
        srv.reuseAddress = true
        srv.receiveBufferSize = SOCKET_BUFFER_BYTES
        srv.bind(InetSocketAddress(port))
        serverSocket = srv
        srv.localPort
    }

    suspend fun accept(): Unit = withContext(Dispatchers.IO) {
        val srv = serverSocket ?: error("Server socket not listening")
        val client = srv.accept()
        tuneSocket(client)
        attach(client)
    }

    /**
     * Accepts an additional parallel data lane socket on the already-bound ServerSocket
     * (used by multi-stream Turbo TCP for large files >= 32 MiB).
     */
    fun acceptAdditionalLaneBlocking(timeoutMs: Int = 4_000): TurboTcpTransport? {
        val srv = serverSocket ?: return null
        return try {
            val prev = srv.soTimeout
            srv.soTimeout = timeoutMs
            val client = try { srv.accept() } finally { srv.soTimeout = prev }
            tuneSocket(client)
            TurboTcpTransport().also { it.attach(client) }
        } catch (_: Throwable) {
            null
        }
    }

    suspend fun connect(
        host: String,
        port: Int,
        timeoutMs: Int = 12_000,
        socketFactory: javax.net.SocketFactory? = null
    ): Unit = withContext(Dispatchers.IO) {
        val sock = socketFactory?.createSocket() ?: Socket()
        tuneSocket(sock)
        sock.connect(InetSocketAddress(host, port), timeoutMs)
        // Re-apply after connect in case kernel resized buffers during handshake
        try {
            sock.sendBufferSize = SOCKET_BUFFER_BYTES
            sock.receiveBufferSize = SOCKET_BUFFER_BYTES
        } catch (_: Throwable) {
        }
        attach(sock)
    }

    private fun tuneSocket(sock: Socket) {
        sock.tcpNoDelay = true
        try {
            sock.setTrafficClass(0x08) // IPTOS_THROUGHPUT
        } catch (_: Throwable) {
        }
        try {
            sock.sendBufferSize = SOCKET_BUFFER_BYTES
            sock.receiveBufferSize = SOCKET_BUFFER_BYTES
        } catch (_: Throwable) {
        }
        try {
            sock.keepAlive = true
        } catch (_: Throwable) {
        }
    }

    private fun attach(sock: Socket) {
        socket = sock
        input = DataInputStream(BufferedInputStream(sock.getInputStream(), STREAM_BUFFER_BYTES))
        output = DataOutputStream(BufferedOutputStream(sock.getOutputStream(), STREAM_BUFFER_BYTES))
        synchronized(writeLock) { unFlushedBytes = 0L }
    }

    suspend fun sendFrame(frame: TurboFrame, flushNow: Boolean = true): Unit = withContext(Dispatchers.IO) {
        val out = output ?: error("Socket not connected")
        val raw = ProtocolPackets.encodeTurbo(frame)
        synchronized(writeLock) {
            out.write(raw)
            unFlushedBytes += raw.size
            if (flushNow) {
                out.flush()
                unFlushedBytes = 0L
            }
        }
    }

    /**
     * Hot-path encrypted frame writer supporting chunk slices, pooled Cipher reuse,
     * and batched flushing so high-rate data streaming avoids per-frame syscalls.
     */
    fun sendEncryptedFrameBlocking(
        sessionKey: ByteArray,
        direction: String,
        type: Int,
        transferId: ByteArray,
        offset: ULong,
        plaintext: ByteArray,
        plainLen: Int = plaintext.size,
        flushThresholdBytes: Int = 0
    ): Int {
        val out = output ?: error("Socket not connected")
        val seq = synchronized(seqLock) { sendSeq++ }
        val nonce = ProtocolCrypto.makeTurboNonce(direction, seq)
        val aad = ProtocolPackets.buildTurboAad(type, ProtocolConstants.FLAG_ENCRYPTED, transferId, offset, seq)
        val cipher = encCipherTl.get()!!
        val spec = if (cachedEncKeyRef === sessionKey && cachedEncSpec != null) {
            cachedEncSpec!!
        } else {
            SecretKeySpec(sessionKey, "AES").also {
                cachedEncKeyRef = sessionKey
                cachedEncSpec = it
            }
        }
        cipher.init(Cipher.ENCRYPT_MODE, spec, GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val ctLen = cipher.getOutputSize(plainLen)
        val payloadLen = 8 + ctLen
        val wire = ByteArray(ProtocolConstants.TURBO_HEADER_SIZE + payloadLen)
        // Encode PTF1 header directly without intermediate frame/payload allocations
        System.arraycopy(ProtocolConstants.TURBO_MAGIC, 0, wire, 0, 4)
        wire[4] = ProtocolConstants.PROTOCOL_VERSION.toByte()
        wire[5] = type.toByte()
        wire[6] = ((ProtocolConstants.FLAG_ENCRYPTED ushr 8) and 0xff).toByte()
        wire[7] = (ProtocolConstants.FLAG_ENCRYPTED and 0xff).toByte()
        System.arraycopy(transferId, 0, wire, 8, ProtocolConstants.TRANSFER_ID_SIZE)
        val bb = ByteBuffer.wrap(wire).order(ByteOrder.BIG_ENDIAN)
        bb.putLong(24, offset.toLong())
        bb.putInt(32, payloadLen)
        bb.putLong(36, seq.toLong())
        cipher.doFinal(plaintext, 0, plainLen, wire, ProtocolConstants.TURBO_HEADER_SIZE + 8)

        synchronized(writeLock) {
            out.write(wire)
            unFlushedBytes += wire.size
            if (flushThresholdBytes <= 0 || unFlushedBytes >= flushThresholdBytes) {
                out.flush()
                unFlushedBytes = 0L
            }
        }
        return wire.size
    }

    suspend fun sendEncryptedFrame(
        sessionKey: ByteArray,
        direction: String,
        type: Int,
        transferId: ByteArray,
        offset: ULong,
        plaintext: ByteArray,
        flushNow: Boolean = true
    ): Unit = withContext(Dispatchers.IO) {
        sendEncryptedFrameBlocking(
            sessionKey = sessionKey,
            direction = direction,
            type = type,
            transferId = transferId,
            offset = offset,
            plaintext = plaintext,
            plainLen = plaintext.size,
            flushThresholdBytes = if (flushNow) 0 else Int.MAX_VALUE
        )
    }

    fun setReadTimeoutMs(timeoutMs: Int) {
        try {
            socket?.soTimeout = timeoutMs.coerceAtLeast(0)
        } catch (_: Throwable) {
        }
    }

    fun flushBlocking() {
        val out = output ?: return
        synchronized(writeLock) {
            if (unFlushedBytes > 0L) {
                out.flush()
                unFlushedBytes = 0L
            }
        }
    }

    suspend fun flush(): Unit = withContext(Dispatchers.IO) { flushBlocking() }

    /** Blocking receive for dedicated reader threads (avoids coroutine dispatch overhead per frame). */
    fun receiveFrameBlocking(): TurboFrame? {
        val inp = input ?: return null
        return try {
            inp.readFully(rxHeaderScratch)
            val declaredLen = ByteBuffer.wrap(rxHeaderScratch, 32, 4).order(ByteOrder.BIG_ENDIAN).int.toLong() and 0xffffffffL
            if (declaredLen > ProtocolConstants.MAX_TURBO_FRAME_BYTES) {
                throw IllegalStateException("Declared frame length exceeds limit: $declaredLen")
            }
            val full = ByteArray(ProtocolConstants.TURBO_HEADER_SIZE + declaredLen.toInt())
            System.arraycopy(rxHeaderScratch, 0, full, 0, rxHeaderScratch.size)
            if (declaredLen > 0) {
                inp.readFully(full, rxHeaderScratch.size, declaredLen.toInt())
            }
            when (val res = ProtocolPackets.decodeTurbo(full)) {
                is DecodeResult.Ok -> res.value
                is DecodeResult.Err -> throw IllegalStateException("${res.code}: ${res.message}")
            }
        } catch (_: EOFException) {
            null
        }
    }

    suspend fun receiveFrame(): TurboFrame? = withContext(Dispatchers.IO) {
        receiveFrameBlocking()
    }

    fun decryptFramePayload(
        sessionKey: ByteArray,
        peerDirection: String,
        frame: TurboFrame
    ): ByteArray {
        require((frame.flags and ProtocolConstants.FLAG_ENCRYPTED) != 0) { "Expected encrypted frame" }
        require(frame.payload.size >= 8 + 16) { "Encrypted payload truncated" }
        val seq = ByteBuffer.wrap(frame.payload, 0, 8).order(ByteOrder.BIG_ENDIAN).long.toULong()
        synchronized(seqLock) {
            if (seq < recvSeq) {
                throw SecurityException("Replay detected: frameSeq=$seq < expected=$recvSeq")
            }
        }
        val nonce = ProtocolCrypto.makeTurboNonce(peerDirection, seq)
        val aad = ProtocolPackets.buildTurboAad(frame.type, frame.flags, frame.transferId, frame.offset, seq)
        val cipher = decCipherTl.get()!!
        val spec = if (cachedDecKeyRef === sessionKey && cachedDecSpec != null) {
            cachedDecSpec!!
        } else {
            SecretKeySpec(sessionKey, "AES").also {
                cachedDecKeyRef = sessionKey
                cachedDecSpec = it
            }
        }
        cipher.init(Cipher.DECRYPT_MODE, spec, GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        val plain = cipher.doFinal(frame.payload, 8, frame.payload.size - 8)
        synchronized(seqLock) {
            if (seq >= recvSeq) recvSeq = seq + 1uL
        }
        return plain
    }

    fun close() {
        try { flushBlocking() } catch (_: Throwable) {}
        try { socket?.close() } catch (_: Throwable) {}
        try { serverSocket?.close() } catch (_: Throwable) {}
        socket = null
        serverSocket = null
        input = null
        output = null
        synchronized(writeLock) { unFlushedBytes = 0L }
    }

    companion object {
        private const val SOCKET_BUFFER_BYTES = 2 * 1024 * 1024
        private const val STREAM_BUFFER_BYTES = 512 * 1024
    }
}
