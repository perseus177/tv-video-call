package sk.videohovor.tv.call

import sk.videohovor.tv.R
import sk.videohovor.tv.tr
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.DefaultVideoDecoderFactory
import org.webrtc.DefaultVideoEncoderFactory
import org.webrtc.EglBase
import org.webrtc.IceCandidate
import org.webrtc.MediaConstraints
import org.webrtc.MediaStream
import org.webrtc.MediaStreamTrack
import org.webrtc.PeerConnection
import org.webrtc.PeerConnectionFactory
import org.webrtc.RTCStats
import org.webrtc.RtpParameters
import org.webrtc.RtpSender
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoCapturer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import org.webrtc.audio.JavaAudioDeviceModule
import sk.videohovor.tv.DiagLog
import sk.videohovor.tv.NativeAec
import sk.videohovor.tv.TestPatternCapturer
import sk.videohovor.tv.TextureViewRenderer
import sk.videohovor.tv.UvcCameraController
import sk.videohovor.tv.UvcVideoCapturer
import sk.videohovor.tv.signaling.Msg

/** Štatistiky hovoru pre debug prekrytie a log (NFR9). */
data class MediaStats(
    val ice: String = tr(R.string.conn_connecting),
    val sendRes: String = "-", val sendFps: Double = 0.0, val sendKbps: Long = 0,
    val recvRes: String = "-", val recvFps: Double = 0.0, val recvKbps: Long = 0,
    val rttMs: Double = 0.0, val encoder: String = "-", val decoder: String = "-",
    val qualityLimit: String = "-",
    val erl: Double = 0.0, val erle: Double = 0.0, val aecDelayMs: Double = 0.0,
    val micLevel: Double = 0.0, val playLevel: Double = 0.0, val audioJbMs: Double = 0.0,
    val audioRxKbps: Long = 0, val framesDropped: Long = 0,
)

/**
 * Médiá jedného hovoru (jedno PeerConnection k druhej strane) — rovnaké overené nastavenie
 * ako zrkadlový hovor (v0.3.0–0.4.0):
 *  - kamera bez GL (NV21 callback), HW H.264 enkodér/dekodér cez pamäť (bez EGL),
 *  - 1080p MAINTAIN_RESOLUTION, štart 6, rozsah 6–10 Mbit/s (bez HW H.264 od 1,5),
 *  - zvuk: USB mikrofón, vlastné AEC3 (NativeAec), vstavané AECM/NS/AGC vypnuté.
 * SDP/ICE sa posielajú cez [send] (signalizácia).
 */
class CallMedia(
    private val context: Context,
    private val camera: UvcCameraController,
    private val callId: String,
    private val isCaller: Boolean,
    private val send: (Msg) -> Unit,
) {
    val eglBase: EglBase = EglBase.create()
    private val main = Handler(Looper.getMainLooper())
    private val _stats = MutableStateFlow(MediaStats())
    val stats: StateFlow<MediaStats> = _stats

    private var factory: PeerConnectionFactory? = null
    private var adm: JavaAudioDeviceModule? = null
    private var aec: NativeAec? = null
    private var pc: PeerConnection? = null
    private var videoSource: VideoSource? = null
    private var audioSource: AudioSource? = null
    private var capturer: VideoCapturer? = null
    private var localTrack: VideoTrack? = null
    private var localRenderer: TextureViewRenderer? = null
    private var remoteRenderer: SurfaceViewRenderer? = null
    private var running = false
    private var stopped = false
    private var remoteDescSet = false
    private val pendingIce = ArrayList<IceCandidate>()
    private val pendingRemote = ArrayList<Msg>()

    // rozdiely pre bitrate
    private var lastTx = 0L; private var lastRx = 0L; private var lastTs = 0.0
    private var lastQp = 0.0; private var lastEnc = 0.0; private var lastEncS = 0.0
    private var lastARx = 0L; private var lastAjb = 0.0; private var lastAjbN = 0L
    private val recvProbe = sk.videohovor.tv.FrameProbe("RECEIVE")
    private val net = NetStats()
    private var mediaStartedAt = 0L

    fun start(local: TextureViewRenderer, remote: SurfaceViewRenderer) {
        if (running || stopped) return
        running = true
        localRenderer = local
        remoteRenderer = remote
        DiagLog.callId = callId
        DiagLog.i("CALL", "media_start", mapOf("caller" to isCaller))
        mediaStartedAt = android.os.SystemClock.elapsedRealtime()

        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext).createInitializationOptions()
        )
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val usbMic = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
        val module = JavaAudioDeviceModule.builder(context.applicationContext)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .createAudioDeviceModule()
        if (usbMic != null) module.setPreferredInputDevice(usbMic)
        adm = module
        val nativeAec = NativeAec()
        aec = nativeAec

        val f = PeerConnectionFactory.builder()
            .setOptions(PeerConnectionFactory.Options())
            .setAudioDeviceModule(module)
            .setAudioProcessingFactory(nativeAec.factory)
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(null, true, false))
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(null))
            .createPeerConnectionFactory()
        factory = f

        // video
        val vs = f.createVideoSource(false)
        videoSource = vs
        // Bez USB kamery (napr. druhá TV na domáci test) → testovací obraz.
        val hasCamera = camera.hasUvcDevice(context)
        val cap: VideoCapturer = if (hasCamera) UvcVideoCapturer(camera) else TestPatternCapturer(android.os.Build.MODEL)
        DiagLog.i("CALL", "video_source", mapOf("camera" to hasCamera))
        capturer = cap
        cap.initialize(null, context, vs.capturerObserver)
        cap.startCapture(1920, 1080, 30)
        val vTrack = f.createVideoTrack("video0", vs)
        localTrack = vTrack
        vTrack.addSink(local)

        // zvuk (vstavané spracovanie vypnuté — robí ho AEC3)
        val ac = MediaConstraints().apply {
            listOf("googEchoCancellation", "googAutoGainControl", "googNoiseSuppression", "googHighpassFilter")
                .forEach { mandatory.add(MediaConstraints.KeyValuePair(it, "false")) }
        }
        val asrc = f.createAudioSource(ac)
        audioSource = asrc
        val aTrack = f.createAudioTrack("audio0", asrc)

        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
            continualGatheringPolicy = PeerConnection.ContinualGatheringPolicy.GATHER_CONTINUALLY
        }
        val p = f.createPeerConnection(config, observer) ?: run {
            DiagLog.e("CALL", "peerconnection_create_failed")
            return
        }
        pc = p
        // addTrack, NIE addTransceiver: pri prichádzajúcej ponuke WebRTC spáruje s jej m-riadkami len
        // transceivery vytvorené cez addTrack (JSEP 5.10). S addTransceiver by volaný obraz ani zvuk
        // neodosielal (odpoveď by bola recvonly) — hovor by bol jednosmerný.
        val vSender = p.addTrack(vTrack, listOf("s0"))
        p.addTrack(aTrack, listOf("s0"))
        p.transceivers.firstOrNull { it.sender.id() == vSender.id() }?.let { preferH264(f, it) }
        tuneSender(vSender, hwH264 = hasH264Encoder(f))
        // Bez toho WebRTC začína na ~300 kb/s; HW kóder Tegry ostáva dlho na toku, s ktorým bol spustený.
        val startOk = p.setBitrate(null, START_BITRATE_BPS, null)
        DiagLog.i("MEDIA", "start_bitrate", mapOf("kbps" to START_BITRATE_BPS / 1000, "ok" to startOk))

        if (isCaller) {
            p.createOffer(onCreate("offer") { offer ->
                logSdp("offer_local", offer.description)
                p.setLocalDescription(onSet("setLocal(offer)") {}, offer)
                send(Msg.Offer(callId, offer.description))
            }, MediaConstraints())
        }
        // správy, ktoré prišli skôr, než sa médiá spustili
        val early = ArrayList(pendingRemote)
        pendingRemote.clear()
        early.forEach { onRemote(it) }
        main.postDelayed(statsTick, 2000)
    }

    /** Offer/Answer/Ice od druhej strany (volá sa na hlavnom vlákne). */
    fun onRemote(m: Msg) {
        val p = pc
        if (p == null) {
            pendingRemote += m
            return
        }
        when (m) {
            is Msg.Offer -> p.setRemoteDescription(onSet("setRemote(offer)") {
                logSdp("offer_remote", m.sdp)
                remoteDescSet = true
                flushIce(p)
                p.createAnswer(onCreate("answer") { answer ->
                    logSdp("answer_local", answer.description)
                    p.setLocalDescription(onSet("setLocal(answer)") {}, answer)
                    send(Msg.Answer(callId, answer.description))
                }, MediaConstraints())
            }, SessionDescription(SessionDescription.Type.OFFER, m.sdp))
            is Msg.Answer -> p.setRemoteDescription(onSet("setRemote(answer)") {
                logSdp("answer_remote", m.sdp)
                remoteDescSet = true
                flushIce(p)
            }, SessionDescription(SessionDescription.Type.ANSWER, m.sdp))
            is Msg.Ice -> {
                val c = IceCandidate(m.sdpMid, m.sdpMLineIndex, m.candidate)
                if (remoteDescSet) p.addIceCandidate(c) else pendingIce += c
            }
            else -> Unit
        }
    }

    /**
     * Do logu: pre každý m-riadok typ a smer, napr. „video:sendrecv audio:sendrecv“.
     * V odpovedi musí byť sendrecv — „recvonly“ znamená jednosmerný hovor.
     */
    private fun logSdp(kind: String, sdp: String) {
        val parts = ArrayList<String>()
        for (line in sdp.split("\r\n", "\n")) {
            if (line.startsWith("m=")) {
                parts += line.removePrefix("m=").substringBefore(" ")
            } else if (parts.isNotEmpty() && line in DIRECTIONS) {
                parts[parts.size - 1] = parts.last() + ":" + line.removePrefix("a=")
            }
        }
        val summary = parts.joinToString(" ")
        val oneWay = kind.startsWith("answer") && parts.any { !it.endsWith(":sendrecv") }
        if (oneWay) DiagLog.e("CALL", "sdp_not_sendrecv", mapOf("kind" to kind, "m" to summary))
        else DiagLog.i("CALL", "sdp", mapOf("kind" to kind, "m" to summary))
    }

    private fun flushIce(p: PeerConnection) {
        ifRunning {
            pendingIce.forEach { p.addIceCandidate(it) }
            pendingIce.clear()
        }
    }

    fun stop() {
        if (stopped) return
        stopped = true
        val wasRunning = running
        running = false
        main.removeCallbacks(statsTick)
        runCatching { capturer?.stopCapture() }
        runCatching { localTrack?.removeSink(localRenderer) }
        runCatching { pc?.dispose() }
        runCatching { capturer?.dispose() }
        runCatching { videoSource?.dispose() }
        runCatching { audioSource?.dispose() }
        runCatching { factory?.dispose() }
        runCatching { adm?.release() }
        runCatching { aec?.release() }
        runCatching { localRenderer?.release() }
        runCatching { remoteRenderer?.release() }
        runCatching { eglBase.release() }
        pc = null; factory = null
        if (wasRunning) {
            DiagLog.i("CALL", "media_stop")
            val s = (android.os.SystemClock.elapsedRealtime() - mediaStartedAt) / 1000
            DiagLog.i("NET", "call_summary", mapOf<String, Any?>("durationS" to s) + (net.summary() ?: mapOf("stats" to "none")))
        }
    }

    // ------------------------------------------------------------------ WebRTC callbacky

    private val observer = object : PeerConnection.Observer {
        override fun onSignalingChange(s: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionChange(s: PeerConnection.IceConnectionState?) {
            DiagLog.i("ICE", "ice_state", mapOf("state" to s?.name))
            main.post { _stats.value = _stats.value.copy(ice = s?.name ?: "-") }
        }
        override fun onIceConnectionReceivingChange(b: Boolean) = Unit
        override fun onIceGatheringChange(s: PeerConnection.IceGatheringState?) = Unit
        override fun onIceCandidate(c: IceCandidate) {
            DiagLog.i("ICE", "local_candidate", mapOf("c" to c.sdp.substringBefore(" generation")))
            main.post { send(Msg.Ice(callId, c.sdpMid, c.sdpMLineIndex, c.sdp)) }
        }
        override fun onIceCandidatesRemoved(c: Array<out IceCandidate>?) = Unit
        override fun onAddStream(s: MediaStream?) = Unit
        override fun onRemoveStream(s: MediaStream?) = Unit
        override fun onDataChannel(d: DataChannel?) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onTrack(t: RtpTransceiver) {
            when (val track = t.receiver.track()) {
                is VideoTrack -> {
                    remoteRenderer?.let { track.addSink(it) }
                    track.addSink { f -> recvProbe.onFrame(f) } // čierne snímky / medzery (NFR9)
                    DiagLog.i("CALL", "remote_video")
                }
                is AudioTrack -> { track.setEnabled(true); DiagLog.i("CALL", "remote_audio") }
            }
        }
    }

    /**
     * Pokračovanie na hlavnom vlákne, len ak hovor medzitým neskončil. Po stop() je PeerConnection
     * zrušené a volanie na ňom by zhodilo appku v natívnom kóde (zloženie tesne po prijatí).
     */
    private fun ifRunning(block: () -> Unit) {
        main.post { if (!stopped) block() }
    }

    private fun onCreate(step: String, next: (SessionDescription) -> Unit) = object : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) = ifRunning { next(d) }
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(e: String?) = DiagLog.e("CALL", "sdp_failed", mapOf("step" to step, "error" to e))
        override fun onSetFailure(e: String?) = DiagLog.e("CALL", "sdp_failed", mapOf("step" to step, "error" to e))
    }

    private fun onSet(step: String, next: () -> Unit) = object : SdpObserver {
        override fun onCreateSuccess(d: SessionDescription) = Unit
        override fun onSetSuccess() = ifRunning { next() }
        override fun onCreateFailure(e: String?) = DiagLog.e("CALL", "sdp_failed", mapOf("step" to step, "error" to e))
        override fun onSetFailure(e: String?) = DiagLog.e("CALL", "sdp_failed", mapOf("step" to step, "error" to e))
    }

    private companion object {
        const val START_BITRATE_BPS = 6_000_000
        const val MAX_BITRATE_BPS = 10_000_000
        /** = štart: HW kóder Tegry ostáva na toku, s ktorým sa spustil; volaný sa spúšťa na minime (merané 2026-12-22). */
        const val MIN_BITRATE_HW_BPS = START_BITRATE_BPS
        const val MIN_BITRATE_SW_BPS = 1_500_000
        val DIRECTIONS = setOf("a=sendrecv", "a=sendonly", "a=recvonly", "a=inactive")
    }

    private fun preferH264(f: PeerConnectionFactory, t: RtpTransceiver) = runCatching {
        val caps = f.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
        t.setCodecPreferences(caps.sortedBy { c ->
            when {
                c.mimeType.equals("video/H264", true) -> 0
                c.mimeType.equals("video/VP8", true) -> 1
                else -> 2
            }
        })
    }.onFailure { DiagLog.w("MEDIA", "codec_preferences_failed", mapOf("error" to it.toString())) }

    /** WebRTC ponúka odosielanie H.264, len ak ho zariadenie vie kódovať hardvérom. */
    private fun hasH264Encoder(f: PeerConnectionFactory) = runCatching {
        f.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
            .any { it.mimeType.equals("video/H264", true) }
    }.getOrDefault(false)

    private fun tuneSender(s: RtpSender, hwH264: Boolean) = runCatching {
        val min = if (hwH264) MIN_BITRATE_HW_BPS else MIN_BITRATE_SW_BPS
        val p = s.parameters
        p.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
        p.encodings.forEach { it.maxBitrateBps = MAX_BITRATE_BPS; it.minBitrateBps = min; it.maxFramerate = 30 }
        s.setParameters(p)
    }.onFailure { DiagLog.w("MEDIA", "sender_params_failed", mapOf("error" to it.toString())) }

    // ------------------------------------------------------------------ štatistiky

    private val statsTick = object : Runnable {
        override fun run() {
            if (!running) return
            pc?.getStats { r -> main.post { onStats(r.statsMap.values) } }
            main.postDelayed(this, 2000)
        }
    }

    private fun onStats(all: Collection<RTCStats>) {
        val out = all.firstOrNull { it.type == "outbound-rtp" && it.members["kind"] == "video" }
        val inn = all.firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == "video" }
        val entries = all.map { StatEntry(it.id, it.type, it.members) }
        val pairId = NetStats.selectedPair(entries)?.id
        val pair = all.firstOrNull { it.id == pairId }
        val ts = (out ?: inn)?.timestampUs?.div(1000.0) ?: 0.0
        val tx = (out?.members?.get("bytesSent") as? Number)?.toLong() ?: 0
        val rx = (inn?.members?.get("bytesReceived") as? Number)?.toLong() ?: 0
        val dt = ts - lastTs
        val txK = if (lastTs > 0 && dt > 0) ((tx - lastTx) * 8 / dt).toLong() else 0
        val rxK = if (lastTs > 0 && dt > 0) ((rx - lastRx) * 8 / dt).toLong() else 0
        lastTx = tx; lastRx = rx; lastTs = ts
        fun num(s: RTCStats?, k: String) = (s?.members?.get(k) as? Number)?.toDouble() ?: 0.0
        val aSrc = all.firstOrNull { it.type == "media-source" && it.members["kind"] == "audio" }
        val aIn = all.firstOrNull { it.type == "inbound-rtp" && it.members["kind"] == "audio" }
        val aRx = (aIn?.members?.get("bytesReceived") as? Number)?.toLong() ?: 0
        val aRxK = if (dt > 0 && lastARx > 0) ((aRx - lastARx) * 8 / dt).toLong() else 0
        lastARx = aRx
        val jb = num(aIn, "jitterBufferDelay"); val jbN = (aIn?.members?.get("jitterBufferEmittedCount") as? Number)?.toLong() ?: 0
        val ajbMs = if (jbN > lastAjbN) (jb - lastAjb) * 1000 / (jbN - lastAjbN) else _stats.value.audioJbMs
        lastAjb = jb; lastAjbN = jbN
        // cieľ kodéra vs. skutočnosť + kvantizácia (menej = krajší obraz) a čas kódovania za interval
        val encN = num(out, "framesEncoded"); val qpSum = num(out, "qpSum"); val encS = num(out, "totalEncodeTime")
        val dn = encN - lastEnc
        val qp = if (dn > 0) (qpSum - lastQp) / dn else 0.0
        val encMs = if (dn > 0) (encS - lastEncS) * 1000 / dn else 0.0
        lastEnc = encN; lastQp = qpSum; lastEncS = encS
        val st = aec?.stats()
        val s = _stats.value.copy(
            sendRes = "${num(out, "frameWidth").toInt()}×${num(out, "frameHeight").toInt()}",
            sendFps = num(out, "framesPerSecond"), sendKbps = txK,
            recvRes = "${num(inn, "frameWidth").toInt()}×${num(inn, "frameHeight").toInt()}",
            recvFps = num(inn, "framesPerSecond"), recvKbps = rxK,
            rttMs = num(pair, "currentRoundTripTime") * 1000,
            encoder = out?.members?.get("encoderImplementation")?.toString() ?: "-",
            decoder = inn?.members?.get("decoderImplementation")?.toString() ?: "-",
            qualityLimit = out?.members?.get("qualityLimitationReason")?.toString() ?: "-",
            erl = st?.erl ?: 0.0, erle = st?.erle ?: 0.0, aecDelayMs = st?.delayMs ?: 0.0,
            micLevel = num(aSrc, "audioLevel"), playLevel = num(aIn, "audioLevel"), audioJbMs = ajbMs,
            audioRxKbps = aRxK, framesDropped = num(inn, "framesDropped").toLong(),
        )
        _stats.value = s
        val t = net.update(entries, txK, rxK)
        t.newPath?.let { DiagLog.i("NET", "call_path", it) }
        DiagLog.i("MEDIA", "call_stats", mapOf(
            "ice" to s.ice, "send" to s.sendRes, "sendFps" to "%.0f".format(s.sendFps), "txKbps" to s.sendKbps,
            "targetKbps" to (num(out, "targetBitrate") / 1000).toLong(), "qp" to "%.0f".format(qp), "encMs" to "%.0f".format(encMs),
            "recv" to s.recvRes, "recvFps" to "%.0f".format(s.recvFps), "rxKbps" to s.recvKbps,
            "rttMs" to "%.0f".format(s.rttMs), "enc" to s.encoder, "dec" to s.decoder, "limit" to s.qualityLimit,
            "erl" to "%.1f".format(s.erl), "erle" to "%.1f".format(s.erle), "aecDelayMs" to "%.0f".format(s.aecDelayMs),
            "dropped" to s.framesDropped,
        ))
        DiagLog.i("NET", "call_net", t.data)
        DiagLog.i("AUDIO", "call_audio", mapOf(
            "mic" to "%.3f".format(s.micLevel), "play" to "%.3f".format(s.playLevel),
            "jbMs" to "%.0f".format(s.audioJbMs), "rxKbps" to s.audioRxKbps,
            "aecRender" to st?.renderFrames, "aecCapture" to st?.captureFrames, "aecErr" to st?.lastError,
        ))
    }
}
