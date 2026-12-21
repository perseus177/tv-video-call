package sk.videohovor.tv

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.webrtc.CapturerObserver
import org.webrtc.NV21Buffer
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue

/**
 * Most medzi USB kamerou (UvcCameraController) a WebRTC — BEZ grafiky.
 *
 * Knižnica kamery dekóduje MJPEG do pamäte (NV21); snímok zabalíme do NV21Buffer a pošleme do WebRTC.
 * Žiadne OES textúry, žiadne zdieľanie GL kontextov: cesta cez textúry dávala na Tegre čierne snímky
 * a nakoniec zasekla GPU (2026-12-14). Bajtové polia sa recyklujú (pool), aby 1080p@30 nezahlcovalo GC.
 */
class UvcVideoCapturer(private val camera: UvcCameraController) : VideoCapturer {

    private val main = Handler(Looper.getMainLooper())
    private var observer: CapturerObserver? = null
    private val probe = FrameProbe("CAPTURE")
    private val pool = ArrayBlockingQueue<ByteArray>(POOL_SIZE)
    @Volatile private var running = false
    @Volatile private var lastFrameMs = 0L
    @Volatile private var allocated = 0
    private val deliverLock = Any()
    private var acquired = false
    private var dropped = 0L

    override fun initialize(helper: SurfaceTextureHelper?, context: Context?, observer: CapturerObserver) {
        this.observer = observer
    }

    /** Volá sa na vlákne kamery pre každý snímok; [buf] platí len počas volania → kopírujeme. */
    private fun onNv21(buf: ByteBuffer) {
        if (!running) return
        lastFrameMs = System.currentTimeMillis()
        val w = camera.frameWidth
        val h = camera.frameHeight
        val size = w * h * 3 / 2
        if (buf.remaining() < size) {
            DiagLog.w("MEDIA", "frame_too_small", mapOf("remaining" to buf.remaining(), "expected" to size))
            return
        }
        var arr = pool.poll()
        if (arr != null && arr.size != size) { // zmena rozlíšenia → staré pole zahodiť
            allocated--
            arr = null
        }
        if (arr == null) {
            if (allocated >= POOL_SIZE) {
                // všetky polia sú ešte v kódovaní/zobrazení → snímok zahodíme
                dropped++
                if (dropped % 30 == 1L) DiagLog.w("MEDIA", "capture_pool_full", mapOf("dropped" to dropped))
                return
            }
            allocated++
            arr = ByteArray(size)
        }
        val data = arr
        buf.position(0)
        buf.get(data, 0, size)
        val frame = VideoFrame(NV21Buffer(data, w, h) { pool.offer(data) }, 0, SystemClock.elapsedRealtimeNanos())
        probe.onFrame(frame)
        // zámok: stopCapture() počká na rozpracovaný snímok, potom už žiadny nepríde do zrušeného zdroja
        synchronized(deliverLock) { if (running) observer?.onFrameCaptured(frame) }
        frame.release()
    }

    override fun startCapture(w: Int, h: Int, fps: Int) {
        running = true
        lastFrameMs = System.currentTimeMillis()
        StallWatchdog.captureLastFrameMs = { lastFrameMs }
        camera.setFrameSink(::onNv21)
        main.post {
            if (!acquired) {
                acquired = true
                camera.acquireFrames()
            }
        }
        observer?.onCapturerStarted(true)
        DiagLog.i("MEDIA", "capturer_start", mapOf("mode" to "nv21"))
    }

    override fun stopCapture() {
        synchronized(deliverLock) { running = false }
        StallWatchdog.captureLastFrameMs = null
        camera.setFrameSink(null)
        main.post {
            if (acquired) {
                acquired = false
                camera.releaseFrames()
            }
        }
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
