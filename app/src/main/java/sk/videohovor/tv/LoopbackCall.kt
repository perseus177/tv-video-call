package sk.videohovor.tv

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import android.os.Process
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.webrtc.AudioSource
import org.webrtc.AudioTrack
import org.webrtc.DataChannel
import org.webrtc.audio.JavaAudioDeviceModule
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
import org.webrtc.RTCStatsReport
import org.webrtc.RtpParameters
import org.webrtc.RtpTransceiver
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription
import org.webrtc.SurfaceViewRenderer
import org.webrtc.VideoSource
import org.webrtc.VideoTrack
import java.io.File

/** Štatistiky zrkadlového hovoru pre prekrytie na TV a log (NFR9). */
data class CallStats(
    val state: String = tr(R.string.conn_connecting),
    val sendRes: String = "-",
    val sendFps: Double = 0.0,
    val recvRes: String = "-",
    val recvFps: Double = 0.0,
    val bitrateKbps: Long = 0,
    val codec: String = "-",
    val encoder: String = "-",
    val decoder: String = "-",
    val encodeMs: Double = 0.0,
    val decodeMs: Double = 0.0,
    val jitterMs: Double = 0.0,
    val qualityLimit: String = "-",
    val cpuPercent: Double = 0.0,
    val framesDropped: Long = 0,
    // zvuk
    val audioOn: Boolean = true,
    val audioCodec: String = "-",
    val audioKbps: Long = 0,
    val micLevel: Double = 0.0,
    val playLevel: Double = 0.0,
    val audioJbMs: Double = 0.0,
    val erl: Double = 0.0,
    val erle: Double = 0.0,
    val aecOn: Boolean = true,
    val audioProfile: Int = NativeAec.DEFAULT_PROFILE,
    val recording: Boolean = false,
    val lastRecording: String = "",
    val aecDelayMs: Double = 0.0,
    val aecRender: Long = 0,
    val aecCapture: Long = 0,
    val aecError: Int = 0,
) {
    /** Odhad oneskorenia spracovania (bez kamery a displeja): kódovanie + jitter buffer + dekódovanie. */
    val pipelineMs: Double get() = encodeMs + jitterMs + decodeMs
}

/**
 * Zrkadlový hovor (spike S2): kamera → WebRTC odosielateľ (HW H.264) → lokálne spojenie →
 * WebRTC prijímateľ (HW dekodér) → obrazovka. Obe strany v jednej appke, bez siete.
 * Meria zaťaženie Shieldu a oneskorenie pri 1080p skôr, než sa spoja dve TV.
 * Zvuk zámerne nie (ozvena = spike S3).
 */
class LoopbackCall(private val context: Context, private val camera: UvcCameraController) {

    companion object {
        /** Práve bežiaci zrkadlový hovor (pre diagnostické nahrávanie spustené cez ADB). */
        @Volatile var active: LoopbackCall? = null
    }


    val eglBase: EglBase = EglBase.create()

    private val _stats = MutableStateFlow(CallStats())
    val stats: StateFlow<CallStats> = _stats

    private val main = Handler(Looper.getMainLooper())
    private var factory: PeerConnectionFactory? = null
    private var source: VideoSource? = null
    private var track: VideoTrack? = null
    private var capturer: UvcVideoCapturer? = null
    private var pcSend: PeerConnection? = null
    private var pcRecv: PeerConnection? = null
    private var localRenderer: TextureViewRenderer? = null
    private var remoteRenderer: SurfaceViewRenderer? = null
    private var running = false
    private var adm: JavaAudioDeviceModule? = null
    private var aec: NativeAec? = null
    private var audioSource: AudioSource? = null
    private var audioTrack: AudioTrack? = null
    private var remoteAudio: AudioTrack? = null
    private var lastAudioBytes = 0L
    private var lastAudioTs = 0.0
    private var lastAjb = 0.0
    private var lastAjbCount = 0L
    private val recvProbe = FrameProbe("RECEIVE")

    // pre výpočet rozdielov medzi meraniami
    private var lastBytes = 0L
    private var lastBytesTs = 0.0
    private var lastEncTime = 0.0
    private var lastEncFrames = 0L
    private var lastDecTime = 0.0
    private var lastDecFrames = 0L
    private var lastJbDelay = 0.0
    private var lastJbCount = 0L
    private var lastCpuTicks = 0L
    private var lastCpuAt = 0L

    fun start(local: TextureViewRenderer, remote: SurfaceViewRenderer) {
        if (running) return
        running = true
        localRenderer = local
        remoteRenderer = remote
        active = this
        DiagLog.callId = "loopback-" + System.currentTimeMillis()
        DiagLog.i("CALL", "loopback_start")

        PeerConnectionFactory.initialize(
            PeerConnectionFactory.InitializationOptions.builder(context.applicationContext)
                .createInitializationOptions()
        )
        // Zvuk: mikrofón kamery (USB) → AEC/NS/AGC v softvéri (APM) → Opus; prehrávanie cez HDMI (Denon).
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val usbMic = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
        val audioModule = JavaAudioDeviceModule.builder(context.applicationContext)
            .setUseHardwareAcousticEchoCanceler(false)
            .setUseHardwareNoiseSuppressor(false)
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .createAudioDeviceModule()
        if (usbMic != null) audioModule.setPreferredInputDevice(usbMic)
        adm = audioModule
        DiagLog.i("AUDIO", "adm_created", mapOf("usbMic" to usbMic?.productName?.toString(), "aec" to "software(APM)"))

        // Vlastné AEC3 (natívne) — vstavané AECM WebRTC na Androide nestačí.
        val nativeAec = NativeAec()
        aec = nativeAec

        val f = PeerConnectionFactory.builder()
            .setOptions(PeerConnectionFactory.Options())
            .setAudioDeviceModule(audioModule)
            .setAudioProcessingFactory(nativeAec.factory)
            // Enkodér BEZ EGL kontextu = vstup z pamäte (I420), nie z textúry. S textúrou dával
            // OMX.Nvidia.h264.encoder občas úplne čierne snímky (FrameProbe: kamera čistá, prijaté
            // snímky s Y=15 aj pri dekodéri do pamäte) → blikanie.
            .setVideoEncoderFactory(DefaultVideoEncoderFactory(null, true, false))
            // Dekodér BEZ zdieľaného EGL kontextu = výstup do pamäte (ByteBuffer), nie do textúry.
            // S textúrou dával OMX.Nvidia.h264.decode občas úplne čierne snímky (jas Y=16) → blikanie
            // (zmerané FrameProbe 2026-12-14: kamera stabilná, prijaté snímky s čiernymi zábleskami).
            .setVideoDecoderFactory(DefaultVideoDecoderFactory(null))
            .createPeerConnectionFactory()
        factory = f

        // --- zdroj videa: USB kamera
        val src = f.createVideoSource(false)
        source = src
        // Bez SurfaceTextureHelper: kamera dáva snímky do pamäte (NV21), žiadne GL textúry.
        val cap = UvcVideoCapturer(camera)
        capturer = cap
        cap.initialize(null, context, src.capturerObserver)
        cap.startCapture(1920, 1080, 30)
        val t = f.createVideoTrack("video0", src)
        track = t
        t.addSink(local)

        // --- dve spojenia v jednej appke
        val config = PeerConnection.RTCConfiguration(emptyList()).apply {
            sdpSemantics = PeerConnection.SdpSemantics.UNIFIED_PLAN
        }
        val send = f.createPeerConnection(config, observer("send") { c -> pcRecv?.addIceCandidate(c) })
        val recv = f.createPeerConnection(config, observer("recv") { c -> pcSend?.addIceCandidate(c) })
        if (send == null || recv == null) {
            DiagLog.e("CALL", "peerconnection_create_failed")
            _stats.value = _stats.value.copy(state = tr(R.string.conn_error))
            return
        }
        pcSend = send
        pcRecv = recv

        val transceiver = send.addTransceiver(
            t, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("s0"))
        )
        preferH264(f, transceiver)
        tuneSender(transceiver)

        // --- zvuk (potlačenie ozveny, šumu a automatické zosilnenie sú v WebRTC predvolene zapnuté)
        // Vstavané spracovanie WebRTC vypnuté — robí ho vlastné AEC3 (NS, HPF, AGC2 vrátane).
        val aConstraints = MediaConstraints().apply {
            listOf("googEchoCancellation", "googAutoGainControl", "googNoiseSuppression", "googHighpassFilter")
                .forEach { mandatory.add(MediaConstraints.KeyValuePair(it, "false")) }
        }
        val aSrc = f.createAudioSource(aConstraints)
        audioSource = aSrc
        val aTrack = f.createAudioTrack("audio0", aSrc)
        audioTrack = aTrack
        send.addTransceiver(
            aTrack, RtpTransceiver.RtpTransceiverInit(RtpTransceiver.RtpTransceiverDirection.SEND_ONLY, listOf("s0"))
        )

        // --- výmena SDP priamo v pamäti
        send.createOffer(onCreate("offer") { offer ->
            send.setLocalDescription(onSet("send.setLocal") {}, offer)
            recv.setRemoteDescription(onSet("recv.setRemote") {
                recv.createAnswer(onCreate("answer") { answer ->
                    recv.setLocalDescription(onSet("recv.setLocal") {}, answer)
                    send.setRemoteDescription(onSet("send.setRemote") {
                        DiagLog.i("CALL", "sdp_done")
                    }, answer)
                }, MediaConstraints())
            }, offer)
        }, MediaConstraints())

        main.postDelayed(statsTick, 2000)
    }

    /** Zapnúť/vypnúť prehrávanie vlastného hlasu v zrkadle. */
    fun toggleAudio() {
        val on = !_stats.value.audioOn
        remoteAudio?.setEnabled(on)
        _stats.value = _stats.value.copy(audioOn = on)
        DiagLog.i("AUDIO", "loopback_audio", mapOf("on" to on))
    }

    /**
     * Diagnostická nahrávka zvuku ([seconds] s): do reproduktorov / mikrofón pred / mikrofón po spracovaní.
     * Len v tomto teste a len na výslovný pokyn (tlačidlo alebo ADB); súbory v files/rec sa po analýze mažú.
     */
    fun recordDiagnostics(seconds: Int, tag: String): String {
        val a = aec ?: return "loopback call is not running"
        if (_stats.value.recording) return "already recording"
        val safeTag = tag.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.ifEmpty { "rec" }
        val dir = File(context.filesDir, "rec").apply { mkdirs() }
        a.startRecording(seconds)
        _stats.value = _stats.value.copy(recording = true)
        DiagLog.i("AUDIO", "rec_start", mapOf("seconds" to seconds, "tag" to safeTag, "profile" to _stats.value.audioProfile))
        main.postDelayed({
            val res = aec?.saveRecording(dir.absolutePath, safeTag) ?: tr(R.string.rec_ended_early)
            _stats.value = _stats.value.copy(recording = false, lastRecording = "$safeTag: $res")
            DiagLog.i("AUDIO", "rec_saved", mapOf("tag" to safeTag, "result" to res))
        }, seconds * 1000L + 300)
        return "OK: recording $seconds s as $safeTag"
    }

    /** Testovací prepínač zvukového profilu (A → B → C → A). */
    fun cycleAudioProfile() {
        val p = (_stats.value.audioProfile + 1) % 3
        aec?.setProfile(p)
        _stats.value = _stats.value.copy(audioProfile = p)
        DiagLog.i("AUDIO", "audio_profile", mapOf("profile" to p, "name" to NativeAec.PROFILE_NAMES[p]))
    }

    /** Testovací prepínač vlastného AEC3 (porovnanie s ozvenou / bez nej). */
    fun toggleAec() {
        val on = !_stats.value.aecOn
        aec?.setEnabled(on)
        _stats.value = _stats.value.copy(aecOn = on)
        DiagLog.i("AUDIO", "aec_toggle", mapOf("on" to on))
    }

    fun stop() {
        if (!running) return
        running = false
        if (active === this) active = null
        main.removeCallbacks(statsTick)
        runCatching { capturer?.stopCapture() }
        runCatching { track?.removeSink(localRenderer) }
        runCatching { pcSend?.dispose() }
        runCatching { pcRecv?.dispose() }
        runCatching { capturer?.dispose() }
        runCatching { source?.dispose() }
        runCatching { audioSource?.dispose() }
        runCatching { factory?.dispose() }
        runCatching { adm?.release() }
        runCatching { aec?.release() }
        aec = null
        runCatching { localRenderer?.release() }
        runCatching { remoteRenderer?.release() }
        runCatching { eglBase.release() }
        pcSend = null; pcRecv = null; capturer = null; source = null; factory = null; track = null
        DiagLog.i("CALL", "loopback_stop")
        DiagLog.callId = null
    }

    // ------------------------------------------------------------------ nastavenie

    private fun preferH264(f: PeerConnectionFactory, transceiver: RtpTransceiver) {
        runCatching {
            val caps = f.getRtpSenderCapabilities(MediaStreamTrack.MediaType.MEDIA_TYPE_VIDEO).codecs
            val sorted = caps.sortedBy { c ->
                when {
                    c.mimeType.equals("video/H264", ignoreCase = true) -> 0
                    c.mimeType.equals("video/VP8", ignoreCase = true) -> 1
                    else -> 2
                }
            }
            transceiver.setCodecPreferences(sorted)
            DiagLog.i("MEDIA", "codec_preferences", mapOf("order" to sorted.joinToString(",") { it.mimeType }))
        }.onFailure { DiagLog.w("MEDIA", "codec_preferences_failed", mapOf("error" to it.toString())) }
    }

    private fun tuneSender(transceiver: RtpTransceiver) {
        runCatching {
            val sender = transceiver.sender
            val p = sender.parameters
            p.degradationPreference = RtpParameters.DegradationPreference.MAINTAIN_RESOLUTION
            p.encodings.forEach {
                it.maxBitrateBps = 8_000_000
                it.minBitrateBps = 1_500_000
                it.maxFramerate = 30
            }
            sender.setParameters(p)
            DiagLog.i("MEDIA", "sender_params", mapOf("maxKbps" to 8000, "minKbps" to 1500, "degradation" to "MAINTAIN_RESOLUTION"))
        }.onFailure { DiagLog.w("MEDIA", "sender_params_failed", mapOf("error" to it.toString())) }
    }

    private fun observer(name: String, onCandidate: (IceCandidate) -> Unit) = object : PeerConnection.Observer {
        override fun onSignalingChange(state: PeerConnection.SignalingState?) = Unit
        override fun onIceConnectionChange(state: PeerConnection.IceConnectionState?) {
            DiagLog.i("ICE", "ice_state", mapOf("pc" to name, "state" to state?.name))
            if (name == "recv") _stats.value = _stats.value.copy(state = when (state) {
                PeerConnection.IceConnectionState.CONNECTED, PeerConnection.IceConnectionState.COMPLETED -> tr(R.string.conn_connected)
                PeerConnection.IceConnectionState.FAILED -> "spojenie zlyhalo"
                PeerConnection.IceConnectionState.DISCONNECTED -> tr(R.string.conn_interrupted)
                else -> tr(R.string.conn_connecting)
            })
        }
        override fun onIceConnectionReceivingChange(receiving: Boolean) = Unit
        override fun onIceGatheringChange(state: PeerConnection.IceGatheringState?) = Unit
        override fun onIceCandidate(candidate: IceCandidate) = onCandidate(candidate)
        override fun onIceCandidatesRemoved(candidates: Array<out IceCandidate>?) = Unit
        override fun onAddStream(stream: MediaStream?) = Unit
        override fun onRemoveStream(stream: MediaStream?) = Unit
        override fun onDataChannel(channel: DataChannel?) = Unit
        override fun onRenegotiationNeeded() = Unit
        override fun onTrack(transceiver: RtpTransceiver) {
            val remoteTrack = transceiver.receiver.track()
            if (name == "recv" && remoteTrack is AudioTrack) {
                remoteAudio = remoteTrack
                remoteTrack.setEnabled(_stats.value.audioOn)
                DiagLog.i("CALL", "remote_audio_track")
            }
            if (name == "recv" && remoteTrack is VideoTrack) {
                DiagLog.i("CALL", "remote_track")
                remoteRenderer?.let { remoteTrack.addSink(it) }
                remoteTrack.addSink { f -> recvProbe.onFrame(f) }
            }
        }
    }

    private fun onCreate(step: String, next: (SessionDescription) -> Unit) = object : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription) = next(desc)
        override fun onSetSuccess() = Unit
        override fun onCreateFailure(error: String?) = sdpFailed(step, error)
        override fun onSetFailure(error: String?) = sdpFailed(step, error)
    }

    private fun onSet(step: String, next: () -> Unit) = object : SdpObserver {
        override fun onCreateSuccess(desc: SessionDescription) = Unit
        override fun onSetSuccess() = next()
        override fun onCreateFailure(error: String?) = sdpFailed(step, error)
        override fun onSetFailure(error: String?) = sdpFailed(step, error)
    }

    private fun sdpFailed(step: String, error: String?) {
        DiagLog.e("CALL", "sdp_failed", mapOf("step" to step, "error" to error))
        _stats.value = _stats.value.copy(state = tr(R.string.conn_sdp_error, step, error ?: "?"))
    }

    // ------------------------------------------------------------------ štatistiky

    private val statsTick = object : Runnable {
        override fun run() {
            if (!running) return
            val send = pcSend
            val recv = pcRecv
            if (send != null && recv != null) {
                send.getStats { sendReport ->
                    recv.getStats { recvReport -> main.post { onStats(sendReport, recvReport) } }
                }
            }
            main.postDelayed(this, 2000)
        }
    }

    private fun onStats(sendReport: RTCStatsReport, recvReport: RTCStatsReport) {
        val out = sendReport.statsMap.values.firstOrNull { it.type == "outbound-rtp" && it.str("kind") == "video" }
        val inn = recvReport.statsMap.values.firstOrNull { it.type == "inbound-rtp" && it.str("kind") == "video" }
        val codecStats = out?.str("codecId")?.let { sendReport.statsMap[it] }

        var s = _stats.value
        if (out != null) {
            val bytes = out.long("bytesSent")
            val ts = out.timestampUs / 1000.0
            val kbps = if (lastBytesTs > 0 && ts > lastBytesTs) ((bytes - lastBytes) * 8 / (ts - lastBytesTs)).toLong() else 0
            lastBytes = bytes; lastBytesTs = ts
            val encTime = out.double("totalEncodeTime")
            val encFrames = out.long("framesEncoded")
            val encMs = if (encFrames > lastEncFrames) (encTime - lastEncTime) * 1000 / (encFrames - lastEncFrames) else s.encodeMs
            lastEncTime = encTime; lastEncFrames = encFrames
            s = s.copy(
                sendRes = "${out.long("frameWidth")}×${out.long("frameHeight")}",
                sendFps = out.double("framesPerSecond"),
                bitrateKbps = kbps,
                encoder = out.str("encoderImplementation") ?: "-",
                encodeMs = encMs,
                qualityLimit = out.str("qualityLimitationReason") ?: "-",
                codec = codecStats?.str("mimeType") ?: "-",
            )
        }
        if (inn != null) {
            val decTime = inn.double("totalDecodeTime")
            val decFrames = inn.long("framesDecoded")
            val decMs = if (decFrames > lastDecFrames) (decTime - lastDecTime) * 1000 / (decFrames - lastDecFrames) else s.decodeMs
            lastDecTime = decTime; lastDecFrames = decFrames
            val jb = inn.double("jitterBufferDelay")
            val jbCount = inn.long("jitterBufferEmittedCount")
            val jbMs = if (jbCount > lastJbCount) (jb - lastJbDelay) * 1000 / (jbCount - lastJbCount) else s.jitterMs
            lastJbDelay = jb; lastJbCount = jbCount
            s = s.copy(
                recvRes = "${inn.long("frameWidth")}×${inn.long("frameHeight")}",
                recvFps = inn.double("framesPerSecond"),
                decoder = inn.str("decoderImplementation") ?: "-",
                decodeMs = decMs,
                jitterMs = jbMs,
                framesDropped = inn.long("framesDropped"),
            )
        }
        // --- zvuk
        val aOut = sendReport.statsMap.values.firstOrNull { it.type == "outbound-rtp" && it.str("kind") == "audio" }
        val aSrc = sendReport.statsMap.values.firstOrNull { it.type == "media-source" && it.str("kind") == "audio" }
        val aIn = recvReport.statsMap.values.firstOrNull { it.type == "inbound-rtp" && it.str("kind") == "audio" }
        if (aOut != null) {
            val b = aOut.long("bytesSent")
            val ts = aOut.timestampUs / 1000.0
            val kbps = if (lastAudioTs > 0 && ts > lastAudioTs) ((b - lastAudioBytes) * 8 / (ts - lastAudioTs)).toLong() else 0
            lastAudioBytes = b; lastAudioTs = ts
            s = s.copy(audioKbps = kbps, audioCodec = aOut.str("codecId")?.let { sendReport.statsMap[it]?.str("mimeType") } ?: "-")
        }
        if (aSrc != null) s = s.copy(micLevel = aSrc.double("audioLevel"))
        aec?.stats()?.let { st ->
            s = s.copy(erl = st.erl, erle = st.erle, aecDelayMs = st.delayMs,
                aecRender = st.renderFrames, aecCapture = st.captureFrames, aecError = st.lastError)
        }
        if (aIn != null) {
            val jb = aIn.double("jitterBufferDelay")
            val cnt = aIn.long("jitterBufferEmittedCount")
            val ms = if (cnt > lastAjbCount) (jb - lastAjb) * 1000 / (cnt - lastAjbCount) else s.audioJbMs
            lastAjb = jb; lastAjbCount = cnt
            s = s.copy(playLevel = aIn.double("audioLevel"), audioJbMs = ms)
        }
        s = s.copy(cpuPercent = cpuPercent())
        _stats.value = s
        DiagLog.i("MEDIA", "call_stats", mapOf(
            "send" to s.sendRes, "sendFps" to "%.1f".format(s.sendFps),
            "recv" to s.recvRes, "recvFps" to "%.1f".format(s.recvFps),
            "kbps" to s.bitrateKbps, "codec" to s.codec, "enc" to s.encoder, "dec" to s.decoder,
            "encMs" to "%.1f".format(s.encodeMs), "decMs" to "%.1f".format(s.decodeMs),
            "jbMs" to "%.1f".format(s.jitterMs), "pipelineMs" to "%.0f".format(s.pipelineMs),
            "limit" to s.qualityLimit, "cpu" to "%.0f".format(s.cpuPercent), "dropped" to s.framesDropped,
        ))
        DiagLog.i("AUDIO", "audio_stats", mapOf(
            "on" to s.audioOn, "codec" to s.audioCodec, "kbps" to s.audioKbps,
            "mic" to "%.3f".format(s.micLevel), "play" to "%.3f".format(s.playLevel),
            "jbMs" to "%.0f".format(s.audioJbMs), "erl" to "%.1f".format(s.erl), "erle" to "%.1f".format(s.erle),
            "aecOn" to s.aecOn, "profile" to s.audioProfile, "aecDelayMs" to "%.0f".format(s.aecDelayMs),
            "aecRender" to s.aecRender, "aecCapture" to s.aecCapture, "aecErr" to s.aecError,
        ))
    }

    /** CPU appky v % jedného jadra (z /proc/self/stat, utime+stime). */
    private fun cpuPercent(): Double = runCatching {
        val fields = File("/proc/${Process.myPid()}/stat").readText().substringAfterLast(')').trim().split(" ")
        val ticks = fields[11].toLong() + fields[12].toLong() // utime, stime (polia 14, 15)
        val now = System.currentTimeMillis()
        val pct = if (lastCpuAt > 0) (ticks - lastCpuTicks) * 10.0 * 100 / (now - lastCpuAt) else 0.0 // 100 tickov/s
        lastCpuTicks = ticks; lastCpuAt = now
        pct
    }.getOrDefault(0.0)

    private fun RTCStats.str(key: String): String? = members[key]?.toString()
    private fun RTCStats.long(key: String): Long = (members[key] as? Number)?.toLong() ?: members[key]?.toString()?.toLongOrNull() ?: 0
    private fun RTCStats.double(key: String): Double = (members[key] as? Number)?.toDouble() ?: 0.0
}
