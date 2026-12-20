package dev.local.permissiontester

import android.Manifest.permission.RECORD_AUDIO
import android.content.Context
import android.content.pm.PackageManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal fun encryptSignalSdp(
    event: String,
    roomId: String,
    keyBytes: ByteArray,
    sdp: String,
    encoder: (ByteArray) -> String
): EncryptedPacket {
    val out = ByteArrayOutputStream()
    GZIPOutputStream(out).use { it.write(sdp.toByteArray(Charsets.UTF_8)) }
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"))
    cipher.updateAAD("$roomId:$event".toByteArray(Charsets.UTF_8))
    val encrypted = cipher.doFinal(out.toByteArray())
    return EncryptedPacket(encoder(cipher.iv), encoder(encrypted))
}

internal fun decryptSignalSdp(
    event: String,
    roomId: String,
    keyBytes: ByteArray,
    iv: String,
    data: String,
    decoder: (String) -> ByteArray
): String? = runCatching {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(128, decoder(iv)))
    cipher.updateAAD("$roomId:$event".toByteArray(Charsets.UTF_8))
    val unzipped = cipher.doFinal(decoder(data))
    GZIPInputStream(ByteArrayInputStream(unzipped)).bufferedReader(Charsets.UTF_8).use { it.readText() }
}.getOrNull()

internal fun parseIceServersJson(array: JSONArray?): List<PeerConnection.IceServer> {
    if (array == null) return listOf(
        PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
    )
    val result = mutableListOf<PeerConnection.IceServer>()
    for (i in 0 until array.length()) {
        val obj = array.optJSONObject(i) ?: continue
        val urlsValue = obj.opt("urls")
        val urls = mutableListOf<String>()
        when (urlsValue) {
            is String -> if (urlsValue.isNotBlank()) urls += urlsValue
            is JSONArray -> for (j in 0 until urlsValue.length()) {
                val u = urlsValue.optString(j)
                if (u.isNotBlank()) urls += u
            }
        }
        if (urls.isEmpty()) continue
        val builder = PeerConnection.IceServer.builder(urls)
        val user = obj.optString("username")
        val cred = obj.optString("credential")
        if (user.isNotEmpty()) builder.setUsername(user)
        if (cred.isNotEmpty()) builder.setPassword(cred)
        result += builder.createIceServer()
    }
    if (result.isEmpty()) {
        result += PeerConnection.IceServer.builder("stun:stun.l.google.com:19302").createIceServer()
    }
    return result
}

internal object WebRtcMic {
    @Volatile
    private var factoryInitialized = false
    @Volatile
    private var factory: PeerConnectionFactory? = null
    @Volatile
    private var peerConnection: PeerConnection? = null
    @Volatile
    private var audioSource: AudioSource? = null
    @Volatile
    private var audioTrack: AudioTrack? = null
    @Volatile
    private var activeRoomId: String? = null
    @Volatile
    private var activeKey: ByteArray? = null

    @Volatile
    var isActive: Boolean = false
        private set

    @Synchronized
    private fun ensureFactory(context: Context): PeerConnectionFactory {
        factory?.let { return it }
        if (!factoryInitialized) {
            val initOpts = PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .createInitializationOptions()
            PeerConnectionFactory.initialize(initOpts)
            factoryInitialized = true
        }
        return PeerConnectionFactory.builder()
            .createPeerConnectionFactory()
            .also { factory = it }
    }

    suspend fun startOffer(
        context: Context,
        pair: Pairing,
        sessionInfo: JSONObject,
        keyBytes: ByteArray,
        onEnded: () -> Unit
    ): Boolean {
        if (context.checkSelfPermission(RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
        stop()

        val roomId = sessionInfo.optString("id").takeIf { it.isNotEmpty() } ?: return false
        val iceServers = parseIceServersJson(sessionInfo.optJSONArray("iceServers"))
        val pcf = runCatching { ensureFactory(context) }.getOrNull() ?: return false

        val rtcConfig = PeerConnection.RTCConfiguration(iceServers).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_ONCE
        }

        val gatheringDone = CompletableDeferred<Unit>()
        val pc = pcf.createPeerConnection(rtcConfig, object : PeerConnection.Observer {
            override fun onSignalingChange(state: PeerConnection.SignalingState?) {}
            override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
                if (state == PeerConnection.IceConnectionState.FAILED ||
                    state == PeerConnection.IceConnectionState.CLOSED ||
                    state == PeerConnection.IceConnectionState.DISCONNECTED
                ) {
                    stop()
                    onEnded()
                }
            }
            override fun onIceConnectionReceivingChange(receiving: Boolean) {}
            override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) {
                if (state == PeerConnection.IceGatheringState.COMPLETE) {
                    gatheringDone.complete(Unit)
                }
            }
            override fun onIceCandidate(candidate: IceCandidate?) {}
            override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) {}
            override fun onAddStream(stream: MediaStream?) {}
            override fun onRemoveStream(stream: MediaStream?) {}
            override fun onDataChannel(dc: DataChannel?) {}
            override fun onRenegotiationNeeded() {}
        }) ?: return false

        val constraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("googEchoCancellation", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googAutoGainControl", "true"))
            mandatory.add(MediaConstraints.KeyValuePair("googNoiseSuppression", "false"))
        }
        val source = pcf.createAudioSource(constraints)
        val track = pcf.createAudioTrack("live-mic-audio", source).apply { setEnabled(true) }
        pc.addTrack(track, listOf("live-mic-stream"))

        synchronized(this) {
            peerConnection = pc
            audioSource = source
            audioTrack = track
            activeRoomId = roomId
            activeKey = keyBytes
            isActive = true
        }

        val offerDeferred = CompletableDeferred<SessionDescription?>()
        val offerConstraints = MediaConstraints().apply {
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveAudio", "false"))
            mandatory.add(MediaConstraints.KeyValuePair("OfferToReceiveVideo", "false"))
        }
        pc.createOffer(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription?) { offerDeferred.complete(desc) }
            override fun onSetSuccess() {}
            override fun onCreateFailure(error: String?) { offerDeferred.complete(null) }
            override fun onSetFailure(error: String?) {}
        }, offerConstraints)

        val offer = offerDeferred.await() ?: run { stop(); return false }
        val localSet = CompletableDeferred<Boolean>()
        pc.setLocalDescription(object : SdpObserver {
            override fun onCreateSuccess(desc: SessionDescription?) {}
            override fun onSetSuccess() { localSet.complete(true) }
            override fun onCreateFailure(error: String?) {}
            override fun onSetFailure(error: String?) { localSet.complete(false) }
        }, offer)
        if (!localSet.await()) { stop(); return false }

        // Wait up to 6s for TURN/STUN candidates to finish gathering before sending SDP.
        withTimeoutOrNull(6_000L) { gatheringDone.await() }
        val finalSdp = pc.localDescription?.description ?: run { stop(); return false }
        val packet = encryptSignalSdp("offer", roomId, keyBytes, finalSdp, ::encode)
        val code = runCatching { sendSignalPacket(pair, "offer", packet) }.getOrDefault(0)
        if (code != 204) {
            stop()
            return false
        }
        return true
    }

    fun handleAnswer(iv: String, data: String, decoder: (String) -> ByteArray) {
        val pc = peerConnection ?: return
        val roomId = activeRoomId ?: return
        val keyBytes = activeKey ?: return
        if (pc.signalingState() != PeerConnection.SignalingState.HAVE_LOCAL_OFFER) return
        val sdp = decryptSignalSdp("answer", roomId, keyBytes, iv, data, decoder) ?: return
        val desc = SessionDescription(SessionDescription.Type.ANSWER, sdp)
        pc.setRemoteDescription(object : SdpObserver {
            override fun onCreateSuccess(d: SessionDescription?) {}
            override fun onSetSuccess() {}
            override fun onCreateFailure(error: String?) {}
            override fun onSetFailure(error: String?) { stop() }
        }, desc)
    }

    @Synchronized
    fun stop() {
        isActive = false
        activeRoomId = null
        activeKey = null
        runCatching { audioTrack?.setEnabled(false) }
        runCatching { audioTrack?.dispose() }
        runCatching { audioSource?.dispose() }
        runCatching { peerConnection?.close() }
        runCatching { peerConnection?.dispose() }
        audioTrack = null
        audioSource = null
        peerConnection = null
    }
}
