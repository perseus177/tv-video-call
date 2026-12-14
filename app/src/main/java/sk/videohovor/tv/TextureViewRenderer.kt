package sk.videohovor.tv

import android.content.Context
import android.graphics.SurfaceTexture
import android.view.TextureView
import org.webrtc.EglBase
import org.webrtc.EglRenderer
import org.webrtc.GlRectDrawer
import org.webrtc.VideoFrame
import org.webrtc.VideoSink

/**
 * WebRTC renderer do TextureView (namiesto SurfaceViewRenderer).
 *
 * Malé okienko s vlastným obrazom (UI8) ako druhý SurfaceView nad veľkým (setZOrderMediaOverlay)
 * na Shielde blikalo — skladanie dvoch video vrstiev. TextureView je bežná časť rozhrania,
 * takže sa kreslí spolu s ním a neprekrýva sa ako samostatná vrstva.
 */
class TextureViewRenderer(context: Context) : TextureView(context), VideoSink, TextureView.SurfaceTextureListener {

    private val renderer = EglRenderer("pip")
    private var initialized = false

    init {
        surfaceTextureListener = this
    }

    fun init(sharedContext: EglBase.Context) {
        renderer.init(sharedContext, EglBase.CONFIG_PLAIN, GlRectDrawer())
        renderer.setLayoutAspectRatio(16f / 9f)
        initialized = true
        surfaceTexture?.let { renderer.createEglSurface(it) }
    }

    fun release() {
        if (!initialized) return
        initialized = false
        renderer.release()
    }

    override fun onFrame(frame: VideoFrame) {
        if (initialized) renderer.onFrame(frame)
    }

    override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
        if (initialized) renderer.createEglSurface(st)
    }

    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) = Unit

    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
        if (initialized) {
            val done = java.util.concurrent.CountDownLatch(1)
            renderer.releaseEglSurface { done.countDown() }
            done.await(500, java.util.concurrent.TimeUnit.MILLISECONDS)
        }
        return true
    }

    override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
}
