package sk.videohovor.tv

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame

/**
 * Most medzi USB kamerou (UvcCameraController) a WebRTC.
 *
 * Kamera kreslí snímky do SurfaceTexture, ktorú vlastní WebRTC (SurfaceTextureHelper).
 * Snímky idú ako OES textúry priamo do HW enkodéra bez kopírovania do CPU (A3).
 */
class UvcVideoCapturer(
    private val camera: UvcCameraController,
    private val width: Int = 1920,
    private val height: Int = 1080,
) : VideoCapturer {

    private val main = Handler(Looper.getMainLooper())
    private var helper: SurfaceTextureHelper? = null
    private var observer: CapturerObserver? = null
    private val probe = FrameProbe("CAPTURE")
    @Volatile private var lastFrameMs = 0L

    override fun initialize(helper: SurfaceTextureHelper, context: Context, observer: CapturerObserver) {
        this.helper = helper
        this.observer = observer
    }

    override fun startCapture(w: Int, h: Int, fps: Int) {
        val sth = helper ?: return
        sth.setTextureSize(width, height)
        lastFrameMs = System.currentTimeMillis()
        StallWatchdog.captureLastFrameMs = { lastFrameMs }
        sth.startListening { frame ->
            lastFrameMs = System.currentTimeMillis()
            main.post { camera.onFrame() }
            // Textúru kamery (OES) prevedieme do pamäte (I420) HNEĎ, v tom istom GL vlákne.
            // Čítanie tej istej textúry neskôr z iných kontextov (enkodér, náhľad) dávalo na Tegre
            // občas čierny obraz → blikanie. Probe číta v tomto vlákne a videl vždy čistý obraz.
            val i420 = frame.buffer.toI420()
            if (i420 == null) {
                DiagLog.w("MEDIA", "to_i420_failed")
                return@startListening
            }
            val cpuFrame = VideoFrame(i420, frame.rotation, frame.timestampNs)
            probe.onFrame(cpuFrame)
            observer?.onFrameCaptured(cpuFrame)
            cpuFrame.release()
        }
        main.post { camera.setSurface(sth.surfaceTexture) }
        observer?.onCapturerStarted(true)
        DiagLog.i("MEDIA", "capturer_start", mapOf("w" to width, "h" to height))
    }

    override fun stopCapture() {
        val sth = helper ?: return
        StallWatchdog.captureLastFrameMs = null
        sth.stopListening()
        main.post { camera.surfaceDestroyed(sth.surfaceTexture) }
        observer?.onCapturerStopped()
        DiagLog.i("MEDIA", "capturer_stop")
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) = Unit

    override fun dispose() {
        helper = null
        observer = null
    }

    override fun isScreencast(): Boolean = false
}
