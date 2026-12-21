package sk.videohovor.tv

import android.content.Context
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.nio.ByteBuffer

/**
 * Stav vlastnej kamery a mikrofónu, ktorý človek pri TV vie opraviť sám — appka mu to musí povedať
 * (a počas hovoru aj druhej strane), inak ide čierny obraz alebo tichý hovor a nikto nevie prečo.
 *
 * - **Kamera zakrytá**: priemerný jas snímkov ≤ [DARK_MAX] aspoň [COVERED_AFTER_MS] (zatvorená krytka
 *   C920s/C925e alebo úplná tma). Meria sa zo snímok NV21, keď kamera beží bez grafiky (zvonenie, hovor).
 * - **Mikrofón chýba**: USB kamera so zvukom je pripojená a appka má k nej povolenie, ale Android
 *   jej mikrofón medzi vstupmi neponúka (2026-12-21: Shield po štarte, AudioService ho mal, audio policy nie;
 *   pomohlo len odpojiť a zapojiť kábel).
 */
object DeviceHealth {
    data class State(val cameraCovered: Boolean = false, val micMissing: Boolean = false)

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    private const val DARK_MAX = 22        // Y = 16 je čierna (obmedzený rozsah)
    private const val BRIGHT_MIN = 28      // hysterézia: späť až pri zreteľne svetlejšom obraze
    private const val COVERED_AFTER_MS = 3_000L
    private const val UNCOVERED_AFTER_MS = 1_000L
    private const val MIC_MISSING_AFTER_MS = 6_000L
    private const val MIC_CHECK_MS = 2_000L
    private const val LUMA_EVERY_N_FRAMES = 10

    // ------------------------------------------------------------------ kamera

    private var frameNo = 0
    private var darkSince = -1L
    private var brightSince = -1L

    /** Snímok NV21 z kamery (vlákno kamery). Jas sa počíta z každého [LUMA_EVERY_N_FRAMES]. snímku. */
    fun onNv21Frame(buf: ByteBuffer, w: Int, h: Int) {
        if (++frameNo % LUMA_EVERY_N_FRAMES != 0) return
        val luma = meanLuma(buf, w, h)
        if (luma >= 0) onLuma(luma, System.currentTimeMillis())
    }

    /** Priemerný jas z mriežky 32×18 bodov roviny Y (bez kopírovania snímku). */
    fun meanLuma(buf: ByteBuffer, w: Int, h: Int): Int {
        if (w <= 0 || h <= 0 || buf.capacity() < w * h) return -1
        var sum = 0L
        for (r in 0 until 18) {
            val row = (r * 2 + 1) * h / 36
            for (c in 0 until 32) {
                val col = (c * 2 + 1) * w / 64
                sum += buf.get(row * w + col).toInt() and 0xFF
            }
        }
        return (sum / (32 * 18)).toInt()
    }

    @Synchronized
    fun onLuma(luma: Int, now: Long) {
        val covered = _state.value.cameraCovered
        when {
            luma <= DARK_MAX -> {
                brightSince = -1
                if (darkSince < 0) darkSince = now
                if (!covered && now - darkSince >= COVERED_AFTER_MS) setCovered(true, luma)
            }
            luma >= BRIGHT_MIN -> {
                darkSince = -1
                if (covered) {
                    if (brightSince < 0) brightSince = now
                    if (now - brightSince >= UNCOVERED_AFTER_MS) setCovered(false, luma)
                }
            }
            else -> { darkSince = -1; brightSince = -1 }
        }
    }

    /** Kamera prestala posielať snímky (koniec hovoru, odpojenie) — o zakrytí už nič nevieme. */
    @Synchronized
    fun cameraStopped() {
        darkSince = -1; brightSince = -1; frameNo = 0
        if (_state.value.cameraCovered) setCovered(false, -1)
    }

    private fun setCovered(on: Boolean, luma: Int) {
        if (luma >= 0) DiagLog.w("HEALTH", "camera_covered", mapOf("on" to on, "luma" to luma))
        _state.value = _state.value.copy(cameraCovered = on)
    }

    // ------------------------------------------------------------------ mikrofón

    private val main by lazy { Handler(Looper.getMainLooper()) }
    private var am: AudioManager? = null
    private var usb: UsbManager? = null
    private var micMissingSince = 0L
    private var running = false

    private val micTick = object : Runnable {
        override fun run() {
            if (!running) return
            runCatching { checkMic(System.currentTimeMillis()) }
            main.postDelayed(this, MIC_CHECK_MS)
        }
    }

    /** Appka na obrazovke (MainActivity.onStart). */
    fun start(context: Context) {
        if (running) return
        am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        running = true
        micMissingSince = 0
        main.post(micTick)
    }

    fun stop() {
        running = false
        main.removeCallbacks(micTick)
    }

    private fun checkMic(now: Long) {
        val missing = micMissingNow()
        if (!missing) {
            micMissingSince = 0
            if (_state.value.micMissing) setMicMissing(false)
            return
        }
        if (micMissingSince == 0L) micMissingSince = now
        if (!_state.value.micMissing && now - micMissingSince >= MIC_MISSING_AFTER_MS) setMicMissing(true)
    }

    /** USB zariadenie so zvukom je pripojené a povolené, ale Android neponúka žiadny USB vstup zvuku. */
    private fun micMissingNow(): Boolean {
        val u = usb ?: return false
        val a = am ?: return false
        val audioUsb = u.deviceList.values.firstOrNull { d ->
            (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_AUDIO }
        } ?: return false
        // bez povolenia USB (po štarte Shieldu pred prvým otvorením kamery) Android mikrofón appke ešte neukáže
        if (!u.hasPermission(audioUsb)) return false
        return a.getDevices(AudioManager.GET_DEVICES_INPUTS).none {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
    }

    private fun setMicMissing(on: Boolean) {
        DiagLog.w("HEALTH", "mic_missing", mapOf("on" to on))
        _state.value = _state.value.copy(micMissing = on)
    }

    // ------------------------------------------------------------------ texty

    const val TEXT_COVERED = "Kamera je zakrytá — odsuňte krytku na kamere"
    const val TEXT_MIC = "Mikrofón kamery nefunguje — odpojte kábel kamery a znova ho zapojte"

    fun peerCoveredText(name: String) = "$name: kamera je zakrytá (alebo je tam úplná tma)"
    fun peerMicText(name: String) = "$name: nefunguje mikrofón — nepočujete ich"
}
