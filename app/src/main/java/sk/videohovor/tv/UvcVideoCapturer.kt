package sk.videohovor.tv

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import com.serenegiant.usb.IFrameCallback
import org.webrtc.CapturerObserver
import org.webrtc.NV21Buffer
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import java.util.concurrent.ArrayBlockingQueue

/**
 * Most medzi USB kamerou (UvcCameraController) a WebRTC — BEZ grafiky.
 *
 * Knižnica kamery dekóduje MJPEG do pamäte (NV21) a odovzdá snímok cez callback; ten zabalíme
 * do NV21Buffer a pošleme do WebRTC. Žiadne OES textúry, žiadne zdieľanie GL kontextov:
 * cesta cez textúry dávala na Tegre čierne snímky a nakoniec zasekla GPU (2026-12-14).
 * Bajtové polia sa recyklujú (pool), aby 1080p@30 nezahlcovalo garbage collector.
 */
class UvcVideoCapturer(private val camera: UvcCameraController) : VideoCapturer {

    private val main = Handler(Looper.getMainLooper())
    private var observer: CapturerObserver? = null
    private val probe = FrameProbe("CAPTURE")
    private val pool = ArrayBlockingQueue<ByteArray>(POOL_SIZE)
    @Volatile private var running = false
    @Volatile private var lastFrameMs = 0L
    private var dropped = 0L

    override fun initialize(helper: SurfaceTextureHelper?, context: Context?, observer: CapturerObserver) {
        this.observer = observer
    }

    private val callback = IFrameCallback { buf ->
        if (!running) return@IFrameCallback
        lastFrameMs = System.currentTimeMillis()
        main.post { camera.onFrame() }
        val w = camera.frameWidth
        val h = camera.frameHeight
        val size = w * h * 3 / 2
        if (buf.remaining() < size) {
            DiagLog.w("MEDIA", "frame_too_small", mapOf("remaining" to buf.remaining(), "expected" to size))
            return@IFrameCallback
        }
        val arr = pool.poll()?.takeIf { it.size == size } ?: run {
            if (allocated >= POOL_SIZE) {
                // všetky polia sú ešte v kódovaní/zobrazení → snímok zahodíme
                dropped++
                if (dropped % 30 == 1L) DiagLog.w("MEDIA", "capture_pool_full", mapOf("dropped" to dropped))
                return@IFrameCallback
            }
            allocated++
            ByteArray(size)
        }
        buf.position(0)
        buf.get(arr, 0, size)
        val frame = VideoFrame(NV21Buffer(arr, w, h) { pool.offer(arr) }, 0, SystemClock.elapsedRealtimeNanos())
        probe.onFrame(frame)
        observer?.onFrameCaptured(frame)
        frame.release()
    }
    @Volatile private var allocated = 0

    override fun startCapture(w: Int, h: Int, fps: Int) {
        running = true
        lastFrameMs = System.currentTimeMillis()
        StallWatchdog.captureLastFrameMs = { lastFrameMs }
        main.post { camera.setFrameCallback(callback) }
        observer?.onCapturerStarted(true)
        DiagLog.i("MEDIA", "capturer_start", mapOf("mode" to "nv21_callback"))
    }

    override fun stopCapture() {
        running = false
        StallWatchdog.captureLastFrameMs = null
        main.post { camera.setFrameCallback(null) }
        observer?.onCapturerStopped()
        DiagLog.i("MEDIA", "capturer_stop", mapOf("dropped" to dropped))
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) = Unit

    override fun dispose() {
        observer = null
        pool.clear()
    }

    override fun isScreencast(): Boolean = false

    companion object {
        private const val POOL_SIZE = 6
    }
}
