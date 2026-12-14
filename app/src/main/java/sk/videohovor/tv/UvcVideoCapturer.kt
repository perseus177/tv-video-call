package sk.videohovor.tv

import android.content.Context
import android.os.Handler
import android.os.Looper
import org.webrtc.CapturerObserver
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer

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

    override fun initialize(helper: SurfaceTextureHelper, context: Context, observer: CapturerObserver) {
        this.helper = helper
        this.observer = observer
    }

    override fun startCapture(w: Int, h: Int, fps: Int) {
        val sth = helper ?: return
        sth.setTextureSize(width, height)
        sth.startListening { frame ->
            main.post { camera.onFrame() }
            probe.onFrame(frame)
            observer?.onFrameCaptured(frame)
        }
        main.post { camera.setSurface(sth.surfaceTexture) }
        observer?.onCapturerStarted(true)
        DiagLog.i("MEDIA", "capturer_start", mapOf("w" to width, "h" to height))
    }

    override fun stopCapture() {
        val sth = helper ?: return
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
