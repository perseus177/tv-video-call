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
class NativeAec {
    private var handle = nativeCreate()

    data class Stats(val erl: Double, val erle: Double, val delayMs: Double,
                     val renderFrames: Long, val captureFrames: Long, val lastError: Int)

    /** Továreň pre PeerConnectionFactory.Builder.setAudioProcessingFactory(). */
    val factory: ExternalAudioProcessingFactory = ExternalAudioProcessingFactory().apply {
        setRenderPreProcessing(object : ExternalAudioProcessingFactory.AudioProcessing {
            override fun initialize(sampleRateHz: Int, numChannels: Int) {
                DiagLog.i("AUDIO", "aec_render_init", mapOf("rate" to sampleRateHz, "ch" to numChannels))
            }
            override fun reset(newRate: Int) = Unit
            override fun process(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
                val h = handle
                if (h != 0L) nativeRender(h, buffer, numFrames)
            }
        })
        setCapturePostProcessing(object : ExternalAudioProcessingFactory.AudioProcessing {
            override fun initialize(sampleRateHz: Int, numChannels: Int) {
                DiagLog.i("AUDIO", "aec_capture_init", mapOf("rate" to sampleRateHz, "ch" to numChannels))
            }
            override fun reset(newRate: Int) = Unit
            override fun process(numBands: Int, numFrames: Int, buffer: ByteBuffer) {
                val h = handle
                if (h != 0L) nativeCapture(h, buffer, numFrames)
            }
        })
    }

    fun setEnabled(on: Boolean) {
        if (handle != 0L) nativeSetEnabled(handle, on)
    }

    fun stats(): Stats? {
        val h = handle
        if (h == 0L) return null
        val v = nativeStats(h)
        return Stats(v[0], v[1], v[2], v[3].toLong(), v[4].toLong(), v[5].toInt())
    }

    /** Volať až po zrušení PeerConnectionFactory (audio vlákna už nebežia). */
    fun release() {
        val h = handle
        handle = 0L
        runCatching { factory.destroy() }
        if (h != 0L) nativeDestroy(h)
    }

    companion object {
        init { System.loadLibrary("vhaec") }
        @JvmStatic private external fun nativeCreate(): Long
        @JvmStatic private external fun nativeDestroy(h: Long)
        @JvmStatic private external fun nativeSetEnabled(h: Long, on: Boolean)
        @JvmStatic private external fun nativeRender(h: Long, buf: ByteBuffer, frames: Int)
        @JvmStatic private external fun nativeCapture(h: Long, buf: ByteBuffer, frames: Int)
        @JvmStatic private external fun nativeStats(h: Long): DoubleArray
    }
}
