package app.photonshare.turbo

import android.content.Context
import android.os.Handler
import android.os.Looper
import app.photonshare.engine.StructuredLogger
import app.photonshare.protocol.ProtocolConstants
import kotlinx.coroutines.suspendCancellableCoroutine
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RtpReceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Offline WebRTC DataChannel transport for Android <-> Web Turbo mode.
 * Uses zero STUN/TURN servers (iceServers = emptyList()) so pairing works strictly
 * over a shared local Wi-Fi or hotspot with SDP exchanged via QR codes.
 */
class TurboWebRtcTransport(
    private val context: Context,
    private val onMessage: (ByteArray) -> Unit,
    private val onStateChange: (DataChannel.State) -> Unit
) {
    private var factory: PeerConnectionFactory? = null
    private var peerConnection: PeerConnection? = null
    private var dataChannel: DataChannel? = null

    private fun ensureFactory(): PeerConnectionFactory {
        factory?.let { return it }
        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .setEnableInternalTracer(false)
                .createInitializationOptions()
        )
        return PeerConnectionFactory.builder()
            .createPeerConnectionFactory()
            .also { factory = it }
    }

    private fun createPc(onIceComplete: () -> Unit): PeerConnection {
        val rtcConfig = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }
        val pc = ensureFactory().createPeerConnection(
            rtcConfig,
            object : PeerConnection.Observer {
                override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                    if (state == PeerConnection.IceGatheringState.COMPLETE) {
                        onIceComplete()
                    }
                }
                override fun onDataChannel(dc: DataChannel?) {
                    if (dc != null) attachChannel(dc)
                }
                override fun onIceCandidate(c: IceCandidate?) {}
                override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) {}
                override fun onSignalingChange(s: PeerConnection.SignalingState?) {}
                override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
                    StructuredLogger.log("info", "WebRTC", "ICE state: $s")
                }
                override fun onIceConnectionReceivingChange(r: Boolean) {}
                override fun onAddStream(s: MediaStream?) {}
                override fun onRemoveStream(s: MediaStream?) {}
                override fun onRenegotiationNeeded() {}
                override fun onAddTrack(r: RtpReceiver?, s: Array<out MediaStream>?) {}
            }
        ) ?: error("Failed to create PeerConnection")
        peerConnection = pc
        return pc
    }

    private fun attachChannel(dc: DataChannel) {
        dataChannel = dc
        dc.registerObserver(object : DataChannel.Observer {
            override fun onBufferedAmountChange(previousAmount: Long) {}
            override fun onStateChange() {
                onStateChange(dc.state())
            }
            override fun onMessage(buffer: DataChannel.Buffer) {
                val data = ByteArray(buffer.data.remaining())
                buffer.data.get(data)
                onMessage(data)
            }
        })
    }

    suspend fun createOfferWithCandidates(timeoutMs: Long = 4500L): String = suspendCancellableCoroutine { cont ->
        var resumed = false
        val handler = Handler(Looper.getMainLooper())
        val finish = {
            if (!resumed && cont.isActive) {
                resumed = true
                cont.resume(peerConnection?.localDescription?.description ?: "")
            }
        }
        val timeout = Runnable { finish() }
        handler.postDelayed(timeout, timeoutMs)
        cont.invokeOnCancellation { handler.removeCallbacks(timeout) }
        val pc = createPc {
            handler.removeCallbacks(timeout)
            finish()
        }
        val dcInit = DataChannel.Init().apply {
            ordered = true
            negotiated = false
        }
        attachChannel(pc.createDataChannel("photonshare-turbo", dcInit))
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(sdp: SessionDescription) {
                pc.setLocalDescription(object : SdpObserver {
                    override fun onCreateSuccess(p0: SessionDescription?) {}
                    override fun onSetSuccess() {}
                    override fun onCreateFailure(e: String?) {}
                    override fun onSetFailure(e: String?) {
                        handler.removeCallbacks(timeout)
                        if (!resumed && cont.isActive) {
                            resumed = true
                            cont.resumeWithException(IllegalStateException(e ?: "setLocalDescription failed"))
                        }
                    }
                }, sdp)
            }
            override fun onSetSuccess() {}
            override fun onCreateFailure(e: String?) {
                handler.removeCallbacks(timeout)
                if (!resumed && cont.isActive) {
                    resumed = true
                    cont.resumeWithException(IllegalStateException(e ?: "createOffer failed"))
                }
            }
            override fun onSetFailure(e: String?) {}
        }, MediaConstraints())
    }

    suspend fun acceptOfferAndCreateAnswer(offerSdp: String, timeoutMs: Long = 4500L): String = suspendCancellableCoroutine { cont ->
        var resumed = false
        val handler = Handler(Looper.getMainLooper())
        val finish = {
            if (!resumed && cont.isActive) {
                resumed = true
                cont.resume(peerConnection?.localDescription?.description ?: "")
            }
        }
        val timeout = Runnable { finish() }
        handler.postDelayed(timeout, timeoutMs)
        cont.invokeOnCancellation { handler.removeCallbacks(timeout) }
        val pc = createPc {
            handler.removeCallbacks(timeout)
            finish()
        }
        val remote = SessionDescription(SessionDescription.Type.OFFER, offerSdp)
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onSetSuccess() {
                pc.createAnswer(object : SdpObserver {
                    override fun onCreateSuccess(answer: SessionDescription) {
                        pc.setLocalDescription(object : SdpObserver {
                            override fun onCreateSuccess(p0: SessionDescription?) {}
                            override fun onSetSuccess() {}
                            override fun onCreateFailure(e: String?) {}
                            override fun onSetFailure(e: String?) {
                                handler.removeCallbacks(timeout)
                                if (!resumed && cont.isActive) {
                                    resumed = true
                                    cont.resumeWithException(IllegalStateException(e ?: "setLocalDescription answer failed"))
                                }
                            }
                        }, answer)
                    }
                    override fun onSetSuccess() {}
                    override fun onCreateFailure(e: String?) {
                        handler.removeCallbacks(timeout)
                        if (!resumed && cont.isActive) {
                            resumed = true
                            cont.resumeWithException(IllegalStateException(e ?: "createAnswer failed"))
                        }
                    }
                    override fun onSetFailure(e: String?) {}
                }, MediaConstraints())
            }
            override fun onCreateFailure(e: String?) {}
            override fun onSetFailure(e: String?) {
                handler.removeCallbacks(timeout)
                if (!resumed && cont.isActive) {
                    resumed = true
                    cont.resumeWithException(IllegalStateException(e ?: "setRemoteDescription offer failed"))
                }
            }
        }, remote)
    }

    suspend fun acceptAnswer(answerSdp: String): Unit = suspendCancellableCoroutine { cont ->
        val pc = peerConnection ?: run {
            cont.resumeWithException(IllegalStateException("PeerConnection not initialized"))
            return@suspendCancellableCoroutine
        }
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(p0: SessionDescription?) {}
            override fun onSetSuccess() = cont.resume(Unit)
            override fun onCreateFailure(e: String?) {}
            override fun onSetFailure(e: String?) =
                cont.resumeWithException(IllegalStateException(e ?: "setRemoteDescription answer failed"))
        }, SessionDescription(SessionDescription.Type.ANSWER, answerSdp))
    }

    fun sendBinary(bytes: ByteArray) {
        val dc = dataChannel ?: return
        var offset = 0
        while (offset < bytes.size) {
            val end = minOf(offset + ProtocolConstants.WEBRTC_SCTP_SLICE_BYTES, bytes.size)
            val slice = ByteBuffer.wrap(bytes, offset, end - offset)
            dc.send(DataChannel.Buffer(slice, true))
            offset = end
        }
    }

    fun close() {
        try { dataChannel?.close() } catch (_: Throwable) {}
        try { peerConnection?.close() } catch (_: Throwable) {}
        try { factory?.dispose() } catch (_: Throwable) {}
        dataChannel = null
        peerConnection = null
        factory = null
    }
}
