package sk.videohovor.tv

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.SystemClock
import org.webrtc.CapturerObserver
import org.webrtc.JavaI420Buffer
import org.webrtc.SurfaceTextureHelper
import org.webrtc.VideoCapturer
import org.webrtc.VideoFrame
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * Testovací obraz namiesto kamery — pre zariadenie bez kamery (domáci test hovoru, napr. druhá
 * Android TV). Pohyblivý pruh + hodiny s milisekundami + názov zariadenia: na druhej strane
 * hneď vidno plynulosť aj oneskorenie (porovnaním hodín na oboch TV).
 * Kreslí sa do Bitmap (Canvas), prevod ARGB → I420 v Kotline (640×360 @ 15 fps je lacné).
 */
class TestPatternCapturer(private val label: String) : VideoCapturer {
    private val w = 640
    private val h = 360
    private val fps = 15
    private var observer: CapturerObserver? = null
    private var exec: ScheduledExecutorService? = null
    private val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
    private val canvas = Canvas(bmp)
    private val px = IntArray(w * h)
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 46f }
    private val small = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.LTGRAY; textSize = 26f }
    private val bar = Paint().apply { color = Color.rgb(79, 195, 247) }
    private val clock = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)
    private var frame = 0L

    override fun initialize(helper: SurfaceTextureHelper?, context: Context?, observer: CapturerObserver) {
        this.observer = observer
    }

    override fun startCapture(width: Int, height: Int, framerate: Int) {
        observer?.onCapturerStarted(true)
        exec = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "test-pattern").apply { isDaemon = true } }
        exec?.scheduleAtFixedRate({ produce() }, 0, 1000L / fps, TimeUnit.MILLISECONDS)
        DiagLog.i("MEDIA", "capturer_start", mapOf("mode" to "test_pattern", "w" to w, "h" to h, "fps" to fps))
    }

    private fun produce() {
        val obs = observer ?: return
        frame++
        canvas.drawColor(Color.rgb(16, 24, 32))
        val x = ((frame * 8) % (w + 120)).toFloat() - 120f
        canvas.drawRect(x, 0f, x + 120f, h.toFloat(), bar)
        canvas.drawText(clock.format(Date()), 40f, 180f, paint)
        canvas.drawText(tr(R.string.pattern_label, label), 40f, 240f, small)
        canvas.drawText(tr(R.string.pattern_frame, frame), 40f, 290f, small)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val buf = JavaI420Buffer.allocate(w, h)
        val y = buf.dataY; val u = buf.dataU; val v = buf.dataV
        val sy = buf.strideY; val su = buf.strideU; val sv = buf.strideV
        for (row in 0 until h) {
            for (col in 0 until w) {
                val c = px[row * w + col]
                val r = (c shr 16) and 0xFF; val g = (c shr 8) and 0xFF; val b = c and 0xFF
                y.put(row * sy + col, (((66 * r + 129 * g + 25 * b + 128) shr 8) + 16).toByte())
                if (row % 2 == 0 && col % 2 == 0) {
                    u.put((row / 2) * su + col / 2, (((-38 * r - 74 * g + 112 * b + 128) shr 8) + 128).toByte())
                    v.put((row / 2) * sv + col / 2, (((112 * r - 94 * g - 18 * b + 128) shr 8) + 128).toByte())
                }
            }
        }
        val f = VideoFrame(buf, 0, SystemClock.elapsedRealtimeNanos())
        obs.onFrameCaptured(f)
        f.release()
    }

    override fun stopCapture() {
        exec?.shutdownNow()
        exec = null
        observer?.onCapturerStopped()
        DiagLog.i("MEDIA", "capturer_stop", mapOf("mode" to "test_pattern"))
    }

    override fun changeCaptureFormat(width: Int, height: Int, framerate: Int) = Unit
    override fun dispose() { observer = null }
    override fun isScreencast(): Boolean = false
}
