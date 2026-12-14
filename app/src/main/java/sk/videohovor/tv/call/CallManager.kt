package sk.videohovor.tv.call

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import sk.videohovor.tv.BuildConfig
import sk.videohovor.tv.DiagLog
import sk.videohovor.tv.TextureViewRenderer
import sk.videohovor.tv.UvcCameraController
import sk.videohovor.tv.config.AppConfig
import sk.videohovor.tv.config.ConfigStore
import sk.videohovor.tv.signaling.CallInfo
import sk.videohovor.tv.signaling.CallListener
import sk.videohovor.tv.signaling.CallSignaling
import sk.videohovor.tv.signaling.CallState
import sk.videohovor.tv.signaling.Msg
import sk.videohovor.tv.signaling.SignalLog
import org.webrtc.SurfaceViewRenderer
import kotlin.math.PI
import kotlin.math.sin

/** Zdieľané zariadenia appky (kamera je jedna pre Test kamery, zrkadlový aj skutočný hovor). */
object Devices {
    val camera = UvcCameraController()
}

/**
 * Hovor v appke: spája signalizáciu (CallSignaling), médiá (CallMedia), zvonenie a stav pre UI.
 * Signalizácia beží, kým žije proces appky (FR2: zvoní, keď je appka otvorená).
 */
object CallManager : CallListener {

    data class Ui(
        val state: CallState = CallState.IDLE,
        val info: CallInfo? = null,
        /** Text po skončení hovoru (zobrazí sa na pár sekúnd). */
        val endMessage: String? = null,
        val endAt: Long = 0,
    )

    private val _ui = MutableStateFlow(Ui())
    val ui: StateFlow<Ui> = _ui

    private val _media = MutableStateFlow<CallMedia?>(null)
    val media: StateFlow<CallMedia?> = _media

    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    private var signaling: CallSignaling? = null
    private val ringer = Ringer()

    private val log = SignalLog { lvl, ev, data ->
        when (lvl) {
            'E' -> DiagLog.e("SIGNAL", ev, data)
            'W' -> DiagLog.w("SIGNAL", ev, data)
            else -> DiagLog.i("SIGNAL", ev, data)
        }
    }

    fun init(context: Context) {
        app = context.applicationContext
        CoroutineScope(Dispatchers.Main).launch {
            ConfigStore.config.collect { restart(it) }
        }
    }

    private fun restart(cfg: AppConfig) {
        signaling?.stop()
        signaling = null
        if (cfg.deviceId == AppConfig.EMPTY.deviceId) {
            DiagLog.w("CALL", "signaling_off", mapOf("why" to "nenakonfigurované"))
            return
        }
        val s = CallSignaling(cfg, BuildConfig.VERSION_NAME, log, this)
        runCatching { s.start() }
            .onSuccess { signaling = s }
            .onFailure { DiagLog.e("CALL", "signaling_start_failed", error = it) }
    }

    fun call(contactId: String) {
        DiagLog.i("UI", "press_call", mapOf("contact" to contactId))
        val s = signaling ?: return DiagLog.w("CALL", "call_without_signaling")
        s.call(contactId)
    }
    fun accept() { DiagLog.i("UI", "press_accept"); signaling?.accept() }
    fun reject() { DiagLog.i("UI", "press_reject"); signaling?.reject() }
    fun hangup() { DiagLog.i("UI", "press_hangup", mapOf("state" to _ui.value.state.name)); signaling?.hangup() }

    /** UI odovzdá renderery, keď sa zobrazí obrazovka hovoru. */
    fun attachRenderers(local: TextureViewRenderer, remote: SurfaceViewRenderer) {
        _media.value?.start(local, remote)
    }

    // ------------------------------------------------------------------ CallListener (vlákna siete)

    override fun onState(state: CallState, info: CallInfo?, reason: String?) {
        main.post { applyState(state, info, reason) }
    }

    override fun onMedia(msg: Msg) {
        main.post { _media.value?.onRemote(msg) }
    }

    private fun applyState(state: CallState, info: CallInfo?, reason: String?) {
        // ID hovoru do všetkých záznamov už od zazvonenia (NFR9: logy oboch strán sa dajú spojiť)
        if (info != null) DiagLog.callId = info.callId
        when (state) {
            CallState.INCOMING_RINGING -> ringer.start(Ringer.Kind.RING)
            CallState.OUTGOING_RINGING -> ringer.start(Ringer.Kind.RINGBACK)
            else -> ringer.stop()
        }
        if (state == CallState.IN_CALL && info != null && _media.value == null) {
            _media.value = CallMedia(app, Devices.camera, info.callId, info.outgoing) { m -> signaling?.sendMedia(m) }
        }
        if (state == CallState.ENDED || state == CallState.IDLE) {
            _media.value?.stop()
            _media.value = null
        }
        if (state == CallState.ENDED) DiagLog.i("CALL", "call_ended", mapOf("reason" to reason, "text" to endText(reason, info)))
        if (state == CallState.IDLE) DiagLog.callId = null
        _ui.value = when (state) {
            CallState.ENDED -> Ui(state, info, endText(reason, info), System.currentTimeMillis())
            CallState.IDLE -> _ui.value.copy(state = state, info = null) // ponechá endMessage
            else -> Ui(state, info)
        }
    }

    private fun endText(reason: String?, info: CallInfo?): String {
        val who = info?.peerName ?: "Druhá strana"
        val r = reason ?: ""
        return when {
            r.startsWith("declined") -> "$who hovor odmietol(a)"
            r.startsWith("busy") -> "$who práve telefonuje"
            r.startsWith("timeout") -> "Nikto neprijal"
            r.startsWith("unreachable") || r.startsWith("connect_timeout") ->
                "$who je nedostupný — je TV zapnutá a appka otvorená?"
            r.startsWith("version") -> "Iná verzia appky (${r.substringAfter(": ", "")}) — treba aktualizovať"
            r.startsWith("unknown") -> "Druhá strana nepozná toto zariadenie (konfigurácia kontaktov)"
            r.startsWith("connection_lost") -> "Spojenie sa prerušilo"
            r.startsWith("hangup") || r.startsWith("remote_hangup") -> "Hovor ukončený"
            else -> "Hovor skončil ($r)"
        }
    }
}

/** Zvonenie a vyzváňací tón — vlastný tón (TV nemusí mať zvonenie), cez HDMI. */
class Ringer {
    enum class Kind { RING, RINGBACK }

    @Volatile private var running = false
    private var thread: Thread? = null

    fun start(kind: Kind) {
        stop()
        DiagLog.i("AUDIO", "ringer_start", mapOf("kind" to kind.name))
        running = true
        thread = Thread({ loop(kind) }, "ringer").apply { isDaemon = true; start() }
    }

    fun stop() {
        if (thread != null) DiagLog.i("AUDIO", "ringer_stop")
        running = false
        thread?.interrupt()
        thread = null
    }

    private fun loop(kind: Kind) {
        val rate = 48000
        val (f1, f2, vol) = if (kind == Kind.RING) Triple(880.0, 1320.0, 0.45) else Triple(425.0, 425.0, 0.2)
        val toneMs = if (kind == Kind.RING) 1200 else 1000
        val pauseMs = if (kind == Kind.RING) 1800 else 4000
        val n = rate * toneMs / 1000
        val pcm = ShortArray(n) { i ->
            val t = i.toDouble() / rate
            val env = minOf(1.0, minOf(i, n - i) / (rate * 0.03))
            val f = if (kind == Kind.RING && (i / (rate / 10)) % 2 == 1) f2 else f1
            (sin(2 * PI * f * t) * vol * env * Short.MAX_VALUE).toInt().toShort()
        }
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(n * 2).build()
        }.getOrNull() ?: return
        track.write(pcm, 0, n)
        try {
            while (running) {
                track.stop()
                track.reloadStaticData()
                track.play()
                Thread.sleep((toneMs + pauseMs).toLong())
            }
        } catch (_: InterruptedException) {
        } finally {
            runCatching { track.stop() }
            track.release()
        }
    }
}
