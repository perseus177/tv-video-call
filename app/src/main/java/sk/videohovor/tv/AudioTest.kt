package sk.videohovor.tv

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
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
 * Indikátor mikrofónu pre Test kamery (UI3). Číta z USB mikrofónu (C920), ak je k dispozícii.
 * "Prijíma zvuk" = úroveň nad prahom; "žiadne dáta" = AudioRecord nevracia vzorky (porucha).
 */
class MicMeter(private val context: Context) {
    private val _status = MutableStateFlow(MicStatus())
    val status: StateFlow<MicStatus> = _status

    @Volatile private var running = false
    private var thread: Thread? = null

    @SuppressLint("MissingPermission")
    fun start() {
        if (running) return
        running = true
        thread = Thread({ loop() }, "mic-meter").also { it.start() }
    }

    fun stop() {
        running = false
        thread?.join(1000)
        thread = null
        _status.value = _status.value.copy(running = false)
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        val rate = 48000
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val usbMic = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE || it.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
        val minBuf = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val record = try {
            AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT, max(minBuf, rate / 5 * 2))
        } catch (t: Throwable) {
            DiagLog.e("AUDIO", "mic_create_failed", error = t)
            _status.value = MicStatus(message = "Mikrofón sa nedá otvoriť: $t")
            running = false
            return
        }
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            DiagLog.e("AUDIO", "mic_not_initialized")
            _status.value = MicStatus(message = "Mikrofón sa nepodarilo inicializovať")
            record.release()
            running = false
            return
        }
        if (usbMic != null) record.setPreferredDevice(usbMic)
        record.startRecording()
        val routed = record.routedDevice
        val devName = routed?.let { "${DeviceInfo.typeName(it.type)} ${it.productName}" } ?: "?"
        DiagLog.i("AUDIO", "mic_start", mapOf(
            "preferred" to usbMic?.productName?.toString(),
            "routed" to devName,
            "rate" to rate,
        ))
        _status.value = MicStatus(running = true, device = devName)

        val buf = ShortArray(rate / 10) // 100 ms
        var lastDataAt = System.currentTimeMillis()
        var lastLogAt = 0L
        var reportedNoData = false
        while (running) {
            val n = record.read(buf, 0, buf.size)
            val now = System.currentTimeMillis()
            if (n > 0) {
                var sum = 0.0
                var nonZero = false
                for (i in 0 until n) {
                    val s = buf[i].toDouble()
                    sum += s * s
                    if (buf[i].toInt() != 0) nonZero = true
                }
                if (nonZero) lastDataAt = now
                val rms = sqrt(sum / n) / 32768.0
                val db = if (rms > 0) (20 * log10(rms)).toFloat() else -100f
                val receiving = now - lastDataAt < 2000
                if (!receiving && !reportedNoData) {
                    DiagLog.w("AUDIO", "mic_no_data", mapOf("forMs" to (now - lastDataAt)))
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
                _status.value = _status.value.copy(receivingData = false, message = "Chyba čítania: $n")
                Thread.sleep(100)
            }
        }
        runCatching { record.stop() }
        record.release()
        DiagLog.i("AUDIO", "mic_stop")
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
