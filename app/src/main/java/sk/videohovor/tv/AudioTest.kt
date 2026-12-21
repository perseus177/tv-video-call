package sk.videohovor.tv

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Handler
import android.os.Looper
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.PI
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

data class MicStatus(
    val running: Boolean = false,
    val device: String = "-",
    val levelDb: Float = -100f,
    val receivingData: Boolean = false,
    val message: String = "",
)

/**
 * Indikátor mikrofónu pre Test kamery (UI3). Číta LEN z USB mikrofónu (C920).
 *
 * Po štarte Shieldu Android ukáže USB mikrofón appke až po udelení povolenia USB (OK pri
 * prvom otvorení kamery). Preto meter na mikrofón kamery čaká a prepne sa naň hneď, ako sa
 * objaví (AudioDeviceCallback). „Vstavaný mikrofón“ Shieldu (mikrofón v ovládači) nepoužíva.
 * "Prijíma zvuk" = úroveň nad prahom; "žiadne dáta" = AudioRecord nevracia vzorky (porucha).
 */
class MicMeter(private val context: Context) {
    private val _status = MutableStateFlow(MicStatus())
    val status: StateFlow<MicStatus> = _status

    @Volatile private var running = false
    @Volatile private var reopen = false
    /** Id zariadenia, z ktorého sa práve nahráva (aby úvodné ohlásenie zariadení nevyvolalo zbytočné znovuotvorenie). */
    @Volatile private var currentMicId = -1
    private var thread: Thread? = null
    private val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            val usb = added.firstOrNull { it.isSource && isUsb(it) } ?: return
            if (usb.id == currentMicId) return // už z neho nahrávame (callback ohlási aj existujúce zariadenia)
            DiagLog.i("AUDIO", "usb_mic_added", mapOf("name" to usb.productName?.toString()))
            reopen = true
        }

        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            if (removed.any { it.isSource && isUsb(it) }) {
                DiagLog.w("AUDIO", "usb_mic_removed")
                reopen = true
            }
        }
    }

    fun start() {
        if (running) return
        running = true
        am.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
        thread = Thread({ loop() }, "mic-meter").also { it.start() }
    }

    fun stop() {
        if (!running) return
        running = false
        am.unregisterAudioDeviceCallback(deviceCallback)
        thread?.join(1000)
        thread = null
        _status.value = _status.value.copy(running = false)
    }

    private fun isUsb(d: AudioDeviceInfo) =
        d.type == AudioDeviceInfo.TYPE_USB_DEVICE || d.type == AudioDeviceInfo.TYPE_USB_HEADSET

    private fun loop() {
        var waitingLogged = false
        while (running) {
            reopen = false
            val usbMic = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { isUsb(it) }
            if (usbMic == null) {
                if (!waitingLogged) {
                    DiagLog.i("AUDIO", "mic_waiting_for_usb")
                    waitingLogged = true
                }
                _status.value = MicStatus(message = tr(R.string.mic_waiting))
                Thread.sleep(300)
                continue
            }
            waitingLogged = false
            record(usbMic)
        }
        DiagLog.i("AUDIO", "mic_stop")
    }

    /** Číta z daného mikrofónu, kým appka beží a nie je požiadavka na znovuotvorenie. */
    @SuppressLint("MissingPermission")
    private fun record(mic: AudioDeviceInfo) {
        val rate = 48000
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, max(minBuf, rate / 5 * 2))
        } catch (t: Throwable) {
            DiagLog.e("AUDIO", "mic_create_failed", error = t)
            _status.value = MicStatus(message = tr(R.string.mic_open_failed, t.toString()))
            Thread.sleep(1000)
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            DiagLog.e("AUDIO", "mic_not_initialized")
            _status.value = MicStatus(message = tr(R.string.mic_init_failed))
            record.release()
            Thread.sleep(1000)
            return
        }
        record.setPreferredDevice(mic)
        record.startRecording()
        val routed = record.routedDevice
        val devName = routed?.let { "${DeviceInfo.typeName(it.type)} ${it.productName}" } ?: "?"
        DiagLog.i("AUDIO", "mic_start", mapOf(
            "preferred" to mic.productName?.toString(),
            "routed" to devName,
            "rate" to rate,
        ))
        if (routed == null || !isUsb(routed)) {
            // Systém nahrávanie z USB ešte nepustil (napr. chýba povolenie USB) — skúsime znova.
            DiagLog.w("AUDIO", "mic_not_routed_to_usb", mapOf("routed" to devName))
            _status.value = MicStatus(message = tr(R.string.mic_waiting))
            runCatching { record.stop() }
            record.release()
            Thread.sleep(1000)
            return
        }
        _status.value = MicStatus(running = true, device = devName)
        currentMicId = mic.id

        val buf = ShortArray(rate / 10) // 100 ms
        var lastDataAt = System.currentTimeMillis()
        var lastLogAt = 0L
        var reportedNoData = false
        while (running && !reopen) {
            val n = record.read(buf, 0, buf.size)
            val now = System.currentTimeMillis()
            if (n > 0) {
                var sum = 0.0
                var nonZero = false
                for (i in 0 until n) {
                    val v = buf[i].toDouble()
                    sum += v * v
                    if (buf[i].toInt() != 0) nonZero = true
                }
                if (nonZero) lastDataAt = now
                val rms = sqrt(sum / n) / 32768.0
                val db = if (rms > 0) (20 * log10(rms)).toFloat() else -100f
                val receiving = now - lastDataAt < 2000
                if (!receiving && !reportedNoData) {
                    DiagLog.w("AUDIO", "mic_no_data", mapOf("forMs" to (now - lastDataAt), "device" to devName))
                    reportedNoData = true
                }
                if (receiving) reportedNoData = false
                _status.value = MicStatus(true, devName, db, receiving)
                if (now - lastLogAt > 1000) {
                    DiagLog.i("AUDIO", "mic_level", mapOf("db" to "%.1f".format(db), "receiving" to receiving))
                    lastLogAt = now
                }
            } else {
                DiagLog.w("AUDIO", "mic_read_error", mapOf("code" to n))
                _status.value = _status.value.copy(receivingData = false, message = tr(R.string.mic_read_error, n))
                Thread.sleep(100)
            }
        }
        currentMicId = -1
        runCatching { record.stop() }
        record.release()
        if (reopen) DiagLog.i("AUDIO", "mic_reopen")
    }
}

/** Testovací tón (UI6) — overí, že zvuk ide von cez HDMI do Denonu. */
object TestTone {
    fun play() {
        Thread({
            val rate = 48000
            val seconds = 1.5
            val freq = 880.0
            val n = (rate * seconds).toInt()
            val pcm = ShortArray(n) { i ->
                val fade = min(1.0, min(i, n - i) / (rate * 0.05)) // 50 ms nábeh/dobeh
                (sin(2 * PI * freq * i / rate) * 0.5 * fade * Short.MAX_VALUE).toInt().toShort()
            }
            try {
                val track = AudioTrack.Builder()
                    .setAudioAttributes(
                        AudioAttributes.Builder()
                            .setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                            .build()
                    )
                    .setAudioFormat(
                        AudioFormat.Builder()
                            .setSampleRate(rate)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                            .build()
                    )
                    .setTransferMode(AudioTrack.MODE_STATIC)
                    .setBufferSizeInBytes(n * 2)
                    .build()
                track.write(pcm, 0, n)
                track.play()
                Thread.sleep(150)
                val routed = track.routedDevice
                DiagLog.i("AUDIO", "test_tone", mapOf(
                    "routed" to routed?.let { "${DeviceInfo.typeName(it.type)} ${it.productName}" },
                    "freq" to freq,
                ))
                Thread.sleep((seconds * 1000).toLong())
                track.stop()
                track.release()
            } catch (t: Throwable) {
                DiagLog.e("AUDIO", "test_tone_failed", error = t)
            }
        }, "test-tone").start()
    }
}
