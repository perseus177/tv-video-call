package sk.videohovor.tv

import org.webrtc.ExternalAudioProcessingFactory
import java.nio.ByteBuffer

/**
 * Vlastné potlačenie ozveny AEC3 (natívna knižnica libvhaec.so, webrtc-audio-processing).
 *
 * WebRTC na Androide napevno používa AECM, ktoré na TV s 5.1 cez HDMI/Denon nestačí
 * (zistené 2026-12-14: ozvena dokola, ERL/ERLE = 0). Napojenie cez ExternalAudioProcessingFactory:
 * zvuk druhej strany → referencia, mikrofón → vyčistenie. Vstavané AEC/NS/AGC WebRTC sa vypína.
 */
class NativeAec(initialProfile: Int = DEFAULT_PROFILE) {
    @Volatile private var handle = nativeCreate(initialProfile)
    var profile: Int = initialProfile
        private set

    init { active = handle }

    data class Stats(val erl: Double, val erle: Double, val delayMs: Double,
                     val renderFrames: Long, val captureFrames: Long, val lastError: Int)

    /** Továreň pre PeerConnectionFactory.Builder.setAudioProcessingFactory() — spoločná pre celú appku. */
    val factory: ExternalAudioProcessingFactory get() = sharedFactory

    /** 0 = NS vysoké + AGC2, 1 = NS mierne bez AGC, 2 = len AEC3. */
    fun setProfile(p: Int) {
        profile = p
        if (handle != 0L) nativeSetProfile(handle, p)
    }

    /** Diagnostika (len zrkadlový test, na výslovný pokyn): nahrá [seconds] s troch zvukových tokov do pamäte. */
    fun startRecording(seconds: Int) {
        if (handle != 0L) nativeRecStart(handle, seconds)
    }

    /** Zapíše nahrávku do [dir] ako <tag>_render.wav, _mic_in.wav, _mic_out.wav, _times.csv; vráti zhrnutie. */
    fun saveRecording(dir: String, tag: String): String =
        if (handle != 0L) nativeRecSave(handle, dir, tag) else "the call has already ended"

    fun setEnabled(on: Boolean) {
        if (handle != 0L) nativeSetEnabled(handle, on)
    }

    fun stats(): Stats? {
        val h = handle
        if (h == 0L) return null
        val v = nativeStats(h)
        return Stats(v[0], v[1], v[2], v[3].toLong(), v[4].toLong(), v[5].toInt())
    }

    /**
     * Volať až po zrušení PeerConnectionFactory (audio vlákna už nebežia).
     * ExternalAudioProcessingFactory.destroy() sa NEVOLÁ: v knižnici WebRTC je to jeden spoločný natívny objekt
     * na celý proces, destroy() ho zmaže bez vynulovania (a vo verzii GetStream padá SIGSEGV už pri prvom
     * volaní) — 2026-12-21 appka padala pri každom ukončení hovoru. Uvoľní sa len naše AEC3.
     */
    fun release() {
        val h = handle
        handle = 0L
        if (active == h) active = 0L
        if (h != 0L) nativeDestroy(h)
    }

    companion object {
        init { System.loadLibrary("vhaec") }

        /** AEC3 práve bežiaceho hovoru (0 = žiadny) — naň posielajú zvuk spoločné spätné volania. */
        @Volatile private var active: Long = 0L

        private val sharedFactory: ExternalAudioProcessingFactory by lazy {
            ExternalAudioProcessingFactory().apply {
                setRenderPreProcessing(object : ExternalAudioProcessingFactory.AudioProcessing {
                    override fun initialize(sampleRateHz: Int, numChannels: Int) {
                        DiagLog.i("AUDIO", "aec_render_init", mapOf("rate" to sampleRateHz, "ch" to numChannels))
                    }
                    override fun reset(newRate: Int) = Unit
                    override fun process(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
                        val h = active
                        if (h != 0L) nativeRender(h, buffer, numFrames)
                    }
                })
                setCapturePostProcessing(object : ExternalAudioProcessingFactory.AudioProcessing {
                    override fun initialize(sampleRateHz: Int, numChannels: Int) {
                        DiagLog.i("AUDIO", "aec_capture_init", mapOf("rate" to sampleRateHz, "ch" to numChannels))
                    }
                    override fun reset(newRate: Int) = Unit
                    override fun process(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
                        val h = active
                        if (h != 0L) nativeCapture(h, buffer, numFrames)
                    }
                })
            }
        }
        /** Predvolený profil pre hovor — doladiť podľa porovnania ušami. */
        const val DEFAULT_PROFILE = 0
        val PROFILE_NAMES = listOf("A: strong NS + gain", "B: mild NS", "C: echo only")
        @JvmStatic private external fun nativeCreate(profile: Int): Long
        @JvmStatic private external fun nativeSetProfile(h: Long, profile: Int)
        @JvmStatic private external fun nativeRecStart(h: Long, seconds: Int)
        @JvmStatic private external fun nativeRecSave(h: Long, dir: String, tag: String): String
        @JvmStatic private external fun nativeDestroy(h: Long)
        @JvmStatic private external fun nativeSetEnabled(h: Long, on: Boolean)
        @JvmStatic private external fun nativeRender(h: Long, buf: ByteBuffer, frames: Int)
        @JvmStatic private external fun nativeCapture(h: Long, buf: ByteBuffer, frames: Int)
        @JvmStatic private external fun nativeStats(h: Long): DoubleArray
    }
}
