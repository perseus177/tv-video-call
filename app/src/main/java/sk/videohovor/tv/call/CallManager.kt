package sk.videohovor.tv.call

import sk.videohovor.tv.R
import sk.videohovor.tv.tr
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
import org.webrtc.SurfaceViewRenderer
import sk.videohovor.tv.BuildConfig
import sk.videohovor.tv.DeviceHealth
import sk.videohovor.tv.DiagLog
import sk.videohovor.tv.NetMonitor
import sk.videohovor.tv.TextureViewRenderer
import sk.videohovor.tv.UvcCameraController
import sk.videohovor.tv.config.AppConfig
import sk.videohovor.tv.config.ConfigStore
import sk.videohovor.tv.signaling.CallInfo
import sk.videohovor.tv.signaling.CallListener
import sk.videohovor.tv.signaling.CallSignaling
import sk.videohovor.tv.signaling.CallState
import sk.videohovor.tv.signaling.LinkStatus
import sk.videohovor.tv.signaling.Msg
import sk.videohovor.tv.signaling.SignalLog
import kotlin.math.PI
import kotlin.math.sin

/** Zdieľané zariadenia appky (kamera je jedna pre Test kamery, zrkadlový aj skutočný hovor). */
object Devices {
    val camera = UvcCameraController()
}

/**
 * Hovor v appke: spája signalizáciu (CallSignaling), médiá (CallMedia), zvonenie a stav pre UI.
 *
 * Signalizácia beží LEN keď je appka na obrazovke ([setForeground]). Mimo obrazovky je zariadenie
 * pre druhú stranu „nedostupné“ a prebiehajúci hovor sa ukončí — inak by mikrofón zostal živý
 * na pozadí a prichádzajúci hovor by zvonil bez obrazovky, na ktorej sa dá prijať.
 */
object CallManager {

    data class Ui(
        val state: CallState = CallState.IDLE,
        val info: CallInfo? = null,
        /** Text po skončení hovoru alebo pri probléme (zobrazí sa na pár sekúnd). */
        val endMessage: String? = null,
        val endAt: Long = 0,
    )

    private val _ui = MutableStateFlow(Ui())
    val ui: StateFlow<Ui> = _ui

    private val _media = MutableStateFlow<CallMedia?>(null)
    val media: StateFlow<CallMedia?> = _media

    /** Stav zariadení druhej strany počas hovoru (zakrytá kamera, nefunkčný mikrofón); null = nič nehlási. */
    private val _peerStatus = MutableStateFlow<Msg.Status?>(null)
    val peerStatus: StateFlow<Msg.Status?> = _peerStatus
    /** Posledný stav, ktorý sme druhej strane poslali (aby sa neposielal dokola ten istý). */
    private var sentHealth: DeviceHealth.State? = null

    /** Stav spojenia s každým kontaktom (id → stav) — pre bodku pri tlačidle „Volať …“. */
    private val _links = MutableStateFlow<Map<String, LinkStatus>>(emptyMap())
    val links: StateFlow<Map<String, LinkStatus>> = _links

    private val main = Handler(Looper.getMainLooper())
    private lateinit var app: Context
    private var signaling: CallSignaling? = null
    private var cfg: AppConfig = AppConfig.EMPTY
    private var foreground = false
    private var startError: String? = null
    /** Poradové číslo inštancie signalizácie — oneskorené udalosti zo starej inštancie sa zahodia. */
    private var generation = 0
    /** Kamera „zahriata“ pre hovor (beží už počas zvonenia, aby sa chyba ukázala pred prijatím). */
    private var warm = false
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
        cfg = ConfigStore.config.value
        CoroutineScope(Dispatchers.Main).launch {
            ConfigStore.config.collect {
                if (it != cfg) { // nová konfigurácia nahratá cez ADB
                    cfg = it
                    restart()
                }
            }
        }
        CoroutineScope(Dispatchers.Main).launch {
            DeviceHealth.state.collect { sendHealthIfInCall() }
        }
    }

    /** Počas hovoru pošle druhej strane stav kamery a mikrofónu, ak sa zmenil (vždy na hlavnom vlákne). */
    private fun sendHealthIfInCall() {
        val info = _ui.value.info ?: return
        if (_ui.value.state != CallState.IN_CALL) return
        val h = DeviceHealth.state.value
        if (h == sentHealth) return
        sentHealth = h
        DiagLog.i("CALL", "health_tx", mapOf("cameraCovered" to h.cameraCovered, "micMissing" to h.micMissing))
        signaling?.sendMedia(Msg.Status(info.callId, h.cameraCovered, h.micMissing))
    }

    /** Appka je / nie je na obrazovke (MainActivity.onStart / onStop). */
    fun setForeground(fg: Boolean) {
        if (foreground == fg) return
        foreground = fg
        DiagLog.i("CALL", "foreground", mapOf("on" to fg))
        if (fg) NetMonitor.start(app) else NetMonitor.stop()
        // odchod z appky: hovor ukončiť hneď (druhá strana dostane HANGUP), nie ho nechať bežať na pozadí
        if (!fg) signaling?.hangup()
        restart()
    }

    private fun restart() {
        signaling?.stop()
        signaling = null
        startError = null
        generation++ // udalosti zo zastavenej inštancie sa už nespracujú…
        applyState(CallState.IDLE, null, null) // …preto prípadný hovor upraceme tu (médiá, zvonenie, kamera)
        _links.value = emptyMap()
        if (!foreground) return
        if (cfg.deviceId == AppConfig.EMPTY.deviceId) {
            DiagLog.w("CALL", "signaling_off", mapOf("why" to "not configured"))
            return
        }
        val gen = generation
        val listener = object : CallListener {
            override fun onState(state: CallState, info: CallInfo?, reason: String?) {
                main.post { if (gen == generation) applyState(state, info, reason) }
            }
            override fun onMedia(msg: Msg) {
                main.post {
                    if (gen != generation) return@post
                    if (msg is Msg.Status) {
                        DiagLog.i("CALL", "health_rx", mapOf("cameraCovered" to msg.cameraCovered, "micMissing" to msg.micMissing))
                        _peerStatus.value = msg
                    } else {
                        _media.value?.onRemote(msg)
                    }
                }
            }
            override fun onLinks(links: Map<String, LinkStatus>) {
                main.post { if (gen == generation) _links.value = links }
            }
        }
        val s = CallSignaling(cfg, BuildConfig.VERSION_NAME, log, listener)
        runCatching { s.start() }
            .onSuccess { signaling = s }
            .onFailure {
                startError = it.message ?: it.toString()
                DiagLog.e("CALL", "signaling_start_failed", error = it)
                s.stop()
            }
    }

    fun call(contactId: String) {
        DiagLog.i("UI", "press_call", mapOf("contact" to contactId))
        val s = signaling
        if (s == null) {
            val why = startError?.let { tr(R.string.end_not_started, it) } ?: tr(R.string.end_not_configured)
            DiagLog.w("CALL", "call_without_signaling", mapOf("why" to (startError ?: "not configured")))
            _ui.value = Ui(CallState.IDLE, null, why, System.currentTimeMillis())
            return
        }
        s.call(contactId)
    }

    fun accept() { DiagLog.i("UI", "press_accept"); signaling?.accept() }
    fun reject() { DiagLog.i("UI", "press_reject"); signaling?.reject() }
    fun hangup() { DiagLog.i("UI", "press_hangup", mapOf("state" to _ui.value.state.name)); signaling?.hangup() }

    /** UI odovzdá renderery, keď sa zobrazí obrazovka hovoru. */
    fun attachRenderers(local: TextureViewRenderer, remote: SurfaceViewRenderer) {
        _media.value?.start(local, remote)
    }

    /** Vždy na hlavnom vlákne. */
    private fun applyState(state: CallState, info: CallInfo?, reason: String?) {
        // ID hovoru do všetkých záznamov už od zazvonenia (NFR9: logy oboch strán sa dajú spojiť)
        if (info != null) DiagLog.callId = info.callId
        when (state) {
            CallState.INCOMING_RINGING -> ringer.start(Ringer.Kind.RING)
            CallState.OUTGOING_RINGING -> ringer.start(Ringer.Kind.RINGBACK)
            else -> ringer.stop()
        }
        // Kamera sa rozbehne už pri spájaní/zvonení: povolenie USB a prípadná chyba sa ukážu PRED prijatím.
        val active = state != CallState.IDLE && state != CallState.ENDED
        if (active && !warm) {
            warm = true
            Devices.camera.acquireFrames()
            NetMonitor.snapshot("call_start")
        }
        if (state == CallState.IN_CALL && info != null && _media.value == null) {
            _media.value = CallMedia(app, Devices.camera, info.callId, info.outgoing) { m -> signaling?.sendMedia(m) }
        }
        if (!active) {
            _media.value?.stop()
            _media.value = null
            if (warm) {
                warm = false
                Devices.camera.releaseFrames()
            }
        }
        if (state == CallState.ENDED) {
            DiagLog.i("CALL", "call_ended", mapOf("reason" to reason))
            NetMonitor.snapshot("call_end")
        }
        if (state == CallState.IDLE) DiagLog.callId = null
        _ui.value = when (state) {
            CallState.ENDED -> Ui(state, info, endText(reason, info), System.currentTimeMillis())
            CallState.IDLE -> _ui.value.copy(state = state, info = null) // ponechá endMessage
            else -> Ui(state, info)
        }
        if (state == CallState.IN_CALL) {
            sentHealth = null // nový hovor → stav poslať hneď (aj keď je všetko v poriadku)
            sendHealthIfInCall()
        }
        if (!active) {
            _peerStatus.value = null
            sentHealth = null
        }
    }

    private fun endText(reason: String?, info: CallInfo?): String {
        val who = info?.peerName ?: tr(R.string.other_side)
        val r = reason ?: ""
        return when {
            r.startsWith("declined") -> tr(R.string.end_declined, who)
            r.startsWith("busy") -> tr(R.string.end_busy, who)
            r.startsWith("timeout") -> tr(R.string.end_timeout)
            r.startsWith("unreachable") -> tr(R.string.end_unreachable, who)
            r.startsWith("version") -> tr(R.string.end_version, r.substringAfter(": ", ""))
            r.startsWith("unknown") -> tr(R.string.end_unknown)
            r.startsWith("connection_lost") -> tr(R.string.end_lost)
            r.startsWith("hangup") || r.startsWith("remote_hangup") -> tr(R.string.end_hangup)
            else -> tr(R.string.end_other, r)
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
                // USAGE_MEDIA: na TV sa hlasitosť „zvonenia“ nedá spoľahlivo nastaviť (môže byť 0) —
                // zvonenie má hrať rovnakou cestou a hlasitosťou ako zvuk hovoru.
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
                .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(n * 2).build()
        }.onFailure { DiagLog.e("AUDIO", "ringer_failed", error = it) }.getOrNull() ?: return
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
