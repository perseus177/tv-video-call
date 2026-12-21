package sk.videohovor.tv

import android.graphics.SurfaceTexture
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.os.Handler
import android.os.Looper
import com.herohan.uvcapp.CameraHelper
import com.herohan.uvcapp.ICameraHelper
import com.serenegiant.usb.Size
import com.serenegiant.usb.UVCCamera
import com.serenegiant.usb.IFrameCallback
import java.nio.ByteBuffer
import com.serenegiant.usb.UVCParam
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * USB (UVC) kamera priamo cez libuvc — `UvcSource` z návrhu architektúry (A5).
 *
 * - otvorí kameru v 1080p30 MJPEG (NFR5),
 * - stráži, či chodia snímky (watchdog), a sama sa zotavuje v krokoch (NFR6):
 *   1) reštart náhľadu → 2) zatvoriť/otvoriť kameru → 3) úplný reset USB spojenia,
 * - záťažový test opakovaného otvárania (kritický moment z Duo).
 *
 * Všetky callbacky a volania bežia na hlavnom vlákne.
 */
class UvcCameraController {

    enum class State { STOPPED, WAITING_DEVICE, OPENING, STREAMING, RECOVERING, ERROR }

    data class Status(
        val state: State = State.STOPPED,
        val device: String = "-",
        val size: String = "-",
        val fps: Float = 0f,
        val firstFrameMs: Long = -1,
        val frames: Long = 0,
        val recoveries: Int = 0,
        val message: String = "",
        val openSeq: Int = 0,
        val firstFrameSeq: Int = 0,
        /** true = plynulosť (fps sa neznižuje), false = jas (kamera smie znížiť fps pri slabom svetle). */
        val fpsLocked: Boolean = false,
        /** Ochrana proti blikaniu svetiel: 0 = vyp., 1 = 50 Hz (Európa), 2 = 60 Hz. */
        val powerLine: Int = 1,
    )

    private val _status = MutableStateFlow(Status())
    val status: StateFlow<Status> = _status

    private val main = Handler(Looper.getMainLooper())
    private var helper: ICameraHelper? = null
    private var device: UsbDevice? = null
    private var surface: SurfaceTexture? = null
    private var surfaceAttached = false
    /**
     * Režim bez grafiky (pre hovor): snímky NV21 do pamäte, bez Surface/GL. Na Tegre zdieľanie OES
     * textúr medzi viacerými GL kontextmi viedlo k čiernym snímkam a zaseknutiu GPU (2026-12-14).
     * [frameUsers] = počet odberateľov (zahrievanie pri zvonení + samotné snímanie hovoru).
     */
    private var frameUsers = 0
    private val framesEnabled get() = frameUsers > 0
    @Volatile private var frameSink: ((ByteBuffer) -> Unit)? = null
    /** Jediný callback voči knižnici — odberateľ sa mení len cez [frameSink], knižnica nič neprepína. */
    private val nv21Callback = IFrameCallback { buf ->
        main.post { onFrame() }
        runCatching { DeviceHealth.onNv21Frame(buf, frameWidth, frameHeight) } // zakrytá kamera
        frameSink?.invoke(buf)
    }
    private var lastReleaseAt = 0L
    private var gaveUpAt = 0L
    private var previewStarted = false
    /**
     * Predvolene NIE: kamera si fps volí sama (pri svetle 30, v tme 15 s dlhšou expozíciou).
     * Overené 2026-12-14 na TV: 30 fps v tme = zosilnený a rozmazaný obraz, 15 fps vyzerá lepšie.
     */
    private var lockFps = false
    /** UVC Power Line Frequency: 1 = 50 Hz. C920 má z výroby 60 Hz → pri 50 Hz svetlách pulzuje jas. */
    private var powerLine = 1
    private var chosen: Size? = null

    private var wantRunning = false
    private var stressRunning = false
    private var openRequestedAt = 0L
    private var lastFrameAt = 0L
    private var lastFirstFrameAt = 0L
    private var fpsWindowStart = 0L
    private var fpsWindowFrames = 0
    private var lastFpsLogAt = 0L
    private var recoveryStep = 0
    private var closeWaiter: CompletableDeferred<Unit>? = null

    private fun update(block: Status.() -> Status) {
        _status.value = _status.value.block()
    }

    // ---------------------------------------------------------------- verejné API

    fun start() {
        if (wantRunning) return
        wantRunning = true
        recoveryStep = 0
        gaveUpAt = 0L
        DiagLog.i("CAMERA", "start")
        // Tesne po uvoľnení (napr. prechod z Testu kamery do hovoru) knižnica ešte zatvára USB — chvíľu počkáme.
        val wait = (lastReleaseAt + REOPEN_DELAY_MS - System.currentTimeMillis()).coerceAtLeast(0L)
        if (wait == 0L) {
            createHelperAndSelect()
        } else {
            update { copy(state = State.OPENING, message = "") }
            main.postDelayed({ if (wantRunning && helper == null) createHelperAndSelect() }, wait)
        }
        main.postDelayed(watchdog, WATCHDOG_MS)
    }

    fun stop() {
        if (!wantRunning) return
        wantRunning = false
        main.removeCallbacks(watchdog)
        releaseHelper()
        update { Status(state = State.STOPPED, fpsLocked = lockFps, powerLine = powerLine) }
        DiagLog.i("CAMERA", "stop")
    }

    /** Testovací prepínač: plynulosť (30 fps) vs. jas (kamera smie pri slabom svetle znížiť fps). */
    fun setFpsLocked(locked: Boolean) {
        lockFps = locked
        update { copy(fpsLocked = locked) }
        DiagLog.i("CAMERA", "fps_mode", mapOf("locked" to locked))
        if (helper?.isCameraOpened == true) lockFrameRate()
    }

    /** Testovací prepínač ochrany proti blikaniu: 50 Hz → 60 Hz → vypnuté → 50 Hz. */
    fun cyclePowerLine() {
        powerLine = when (powerLine) { 1 -> 2; 2 -> 0; else -> 1 }
        update { copy(powerLine = this@UvcCameraController.powerLine) }
        DiagLog.i("CAMERA", "power_line_mode", mapOf("value" to powerLine))
        if (helper?.isCameraOpened == true) applyPowerLine()
    }

    /** Je pripojená nejaká USB (UVC) kamera? */
    fun hasUvcDevice(context: android.content.Context): Boolean = runCatching {
        val usb = context.getSystemService(android.content.Context.USB_SERVICE) as android.hardware.usb.UsbManager
        usb.deviceList.values.any { isUvc(it) }
    }.getOrDefault(false)

    /** Rozmery aktuálne zvoleného formátu (pre callback režim). */
    val frameWidth: Int get() = chosen?.width ?: 1920
    val frameHeight: Int get() = chosen?.height ?: 1080

    /** Kam idú snímky NV21 (volá sa na vlákne kamery; buffer platí len počas volania). null = nikam. */
    fun setFrameSink(sink: ((ByteBuffer) -> Unit)?) {
        frameSink = sink
    }

    /** Pribudol odberateľ snímok do pamäte. Prvý odberateľ zapne režim bez grafiky. */
    fun acquireFrames() {
        frameUsers++
        if (frameUsers == 1) applyFrameMode(true)
    }

    /** Odberateľ skončil. Posledný vypne režim bez grafiky. */
    fun releaseFrames() {
        if (frameUsers == 0) return
        frameUsers--
        if (frameUsers == 0) applyFrameMode(false)
    }

    private fun applyFrameMode(on: Boolean) {
        DiagLog.i("CAMERA", "frame_mode", mapOf("on" to on))
        if (!on) DeviceHealth.cameraStopped()
        val h = helper ?: return
        if (!h.isCameraOpened) return
        if (on) {
            h.setFrameCallback(nv21Callback, UVCCamera.PIXEL_FORMAT_NV21)
            if (!previewStarted) {
                openRequestedAt = System.currentTimeMillis()
                update { copy(openSeq = openSeq + 1, state = State.OPENING) }
                h.startPreview()
                previewStarted = true
                DiagLog.i("CAMERA", "preview_start", mapOf("mode" to "callback"))
            }
        } else {
            runCatching { h.setFrameCallback(null, UVCCamera.PIXEL_FORMAT_NV21) }
            if (!surfaceAttached && previewStarted) {
                // nikto snímky neodoberá → zastaviť (inak by watchdog hlásil, že snímky prestali chodiť)
                runCatching { h.stopPreview() }
                previewStarted = false
                update { copy(state = State.OPENING, fps = 0f, message = "") }
            }
        }
    }

    /** UI odovzdá SurfaceTexture z TextureView. */
    fun setSurface(st: SurfaceTexture) {
        if (surface != null && surface !== st) detachSurface()
        surface = st
        val h = helper ?: return
        if (h.isCameraOpened && !surfaceAttached) attachSurfaceAndStart()
    }

    /** UI hlási zánik plochy; ignoruje sa, ak už medzitým prišla nová (prepnutie na celú obrazovku). */
    fun surfaceDestroyed(st: SurfaceTexture) {
        if (surface !== st) return
        detachSurface()
        surface = null
    }

    /** Volá UI pri každom novom snímku (TextureView.onSurfaceTextureUpdated). */
    fun onFrame() {
        val now = System.currentTimeMillis()
        val s = _status.value
        if (s.firstFrameSeq < s.openSeq) {
            val ms = now - openRequestedAt
            lastFirstFrameAt = now
            DiagLog.i("CAMERA", "first_frame", mapOf("ms" to ms, "seq" to s.openSeq, "size" to s.size))
            update { copy(state = State.STREAMING, firstFrameMs = ms, firstFrameSeq = openSeq, message = "") }
            if (recoveryStep > 0) DiagLog.i("CAMERA", "recovered", mapOf("afterStep" to recoveryStep))
            recoveryStep = 0
            fpsWindowStart = now
            fpsWindowFrames = 0
        }
        lastFrameAt = now
        fpsWindowFrames++
        val elapsed = now - fpsWindowStart
        if (elapsed >= 1000) {
            val fps = fpsWindowFrames * 1000f / elapsed
            update { copy(fps = fps, frames = frames + fpsWindowFrames) }
            fpsWindowStart = now
            fpsWindowFrames = 0
            if (now - lastFpsLogAt > 10_000) {
                DiagLog.i("CAMERA", "fps", mapOf("fps" to "%.1f".format(fps), "size" to _status.value.size))
                lastFpsLogAt = now
            }
        }
    }

    /**
     * Záťažový test: [cycles]× zatvoriť a znovu otvoriť kameru, zmerať čas do prvého snímku.
     * Simuluje „štart hovoru“, pri ktorom kamera s Duo občas nenabehla.
     */
    suspend fun stressTest(cycles: Int, progress: (String) -> Unit): String {
        if (_status.value.state != State.STREAMING) return "Kamera nebeží — najprv spustite náhľad."
        stressRunning = true
        DiagLog.i("CAMERA", "stress_start", mapOf("cycles" to cycles))
        val times = mutableListOf<Long>()
        var fails = 0
        try {
            for (i in 1..cycles) {
                val h = helper ?: break
                val waiter = CompletableDeferred<Unit>()
                closeWaiter = waiter
                detachSurface()
                h.stopPreview()
                previewStarted = false
                h.closeCamera()
                withTimeoutOrNull(3000) { waiter.await() }
                    ?: DiagLog.w("CAMERA", "stress_close_timeout", mapOf("cycle" to i))
                delay(300)
                // CameraHelper.closeCamera() zavrie aj USB zariadenie (device_close), preto sa
                // znovu otvára celé: selectDevice -> onDeviceOpen -> openCamera -> prvý snímok.
                val seqBefore = _status.value.firstFrameSeq
                val t0 = System.currentTimeMillis()
                val d = device
                if (d != null) h.selectDevice(d)
                val ok = withTimeoutOrNull(5000) { status.first { it.firstFrameSeq > seqBefore } } != null
                if (ok) {
                    times += lastFirstFrameAt - t0
                } else {
                    fails++
                    DiagLog.e("CAMERA", "stress_open_failed", mapOf("cycle" to i))
                    // Rovnaký postup ako pri hovore: úplný reset a pokračujeme.
                    releaseHelper()
                    delay(1000)
                    createHelperAndSelect()
                    withTimeoutOrNull(8000) { status.first { it.state == State.STREAMING } }
                }
                progress("Cyklus $i/$cycles — OK ${times.size}, zlyhaní $fails" +
                    (times.lastOrNull()?.let { ", posledný štart $it ms" } ?: ""))
            }
        } finally {
            stressRunning = false
            closeWaiter = null
        }
        val summary = if (times.isEmpty()) {
            "Záťažový test: 0/$cycles úspešných."
        } else {
            "Záťažový test: ${times.size}/$cycles OK, zlyhaní $fails; štart kamery " +
                "min ${times.min()} / priemer ${times.average().toLong()} / max ${times.max()} ms"
        }
        DiagLog.i("CAMERA", "stress_done", mapOf(
            "ok" to times.size, "fail" to fails,
            "minMs" to times.minOrNull(), "avgMs" to times.takeIf { it.isNotEmpty() }?.average()?.toLong(),
            "maxMs" to times.maxOrNull(),
        ))
        return summary
    }

    // ---------------------------------------------------------------- interné

    private val callback = object : ICameraHelper.StateCallback {
        override fun onAttach(device: UsbDevice?) {
            device ?: return
            DiagLog.i("CAMERA", "usb_attach", devInfo(device))
            if (wantRunning && this@UvcCameraController.device == null && isUvc(device)) select(device)
        }

        override fun onDeviceOpen(device: UsbDevice?, isFirstOpen: Boolean) {
            DiagLog.i("CAMERA", "device_open", mapOf("firstOpen" to isFirstOpen))
            openCamera()
        }

        override fun onCameraOpen(device: UsbDevice?) {
            DiagLog.i("CAMERA", "camera_open")
            onCameraOpened()
        }

        override fun onCameraClose(device: UsbDevice?) {
            DiagLog.i("CAMERA", "camera_close")
            surfaceAttached = false
            previewStarted = false
            closeWaiter?.complete(Unit)
        }

        override fun onDeviceClose(device: UsbDevice?) {
            DiagLog.i("CAMERA", "device_close")
        }

        override fun onDetach(device: UsbDevice?) {
            DiagLog.w("CAMERA", "usb_detach", device?.let { devInfo(it) } ?: emptyMap())
            DeviceHealth.cameraStopped()
            if (device != null && device.deviceName == this@UvcCameraController.device?.deviceName) {
                this@UvcCameraController.device = null
                surfaceAttached = false
                update { copy(state = State.WAITING_DEVICE, device = "-", fps = 0f, message = "Kamera bola odpojená — čakám na pripojenie") }
            }
        }

        override fun onCancel(device: UsbDevice?) {
            DiagLog.e("CAMERA", "usb_permission_denied")
            update { copy(state = State.ERROR, message = "Povolenie pre USB kameru bolo zamietnuté") }
        }
    }

    private fun createHelperAndSelect() {
        val h = CameraHelper()
        h.setStateCallback(callback)
        helper = h
        val list = h.deviceList.orEmpty()
        DiagLog.i("CAMERA", "device_list", mapOf("count" to list.size, "uvc" to list.count { isUvc(it) }))
        val cam = list.filter { isUvc(it) }.sortedByDescending { it.vendorId == LOGITECH }.firstOrNull()
        if (cam != null) {
            select(cam)
        } else {
            update { copy(state = State.WAITING_DEVICE, message = "Pripojte USB kameru") }
        }
    }

    private fun select(d: UsbDevice) {
        device = d
        update { copy(state = State.OPENING, device = "%04x:%04x %s".format(d.vendorId, d.productId, d.productName ?: "")) }
        DiagLog.i("CAMERA", "select", devInfo(d))
        helper?.selectDevice(d)
    }

    /** Požiada o otvorenie kamery; vráti poradové číslo pokusu (pre meranie prvého snímku). */
    private fun openCamera(): Int {
        openRequestedAt = System.currentTimeMillis()
        update { copy(openSeq = openSeq + 1, state = State.OPENING) }
        val param = chosen?.let { UVCParam(it, 0) } ?: UVCParam()
        DiagLog.i("CAMERA", "open_request", mapOf("seq" to _status.value.openSeq, "size" to chosen?.let { sizeStr(it) }))
        helper?.openCamera(param)
        return _status.value.openSeq
    }

    private fun onCameraOpened() {
        val h = helper ?: return
        val sizes = runCatching { h.supportedSizeList.orEmpty() }.getOrElse { emptyList() }
        DiagLog.i("CAMERA", "supported_sizes", mapOf("sizes" to sizes.joinToString(", ") { sizeStr(it) }))
        val pick = pick1080(sizes)
        if (pick != null) {
            val current = runCatching { h.previewSize }.getOrNull()
            if (current == null || !sameSize(current, pick)) h.previewSize = pick
            chosen = pick
            update { copy(size = sizeStr(pick)) }
        }
        logControls()
        lockFrameRate()
        applyPowerLine()
        if (framesEnabled) h.setFrameCallback(nv21Callback, UVCCamera.PIXEL_FORMAT_NV21)
        attachSurfaceAndStart()
    }

    private fun attachSurfaceAndStart() {
        val h = helper ?: return
        val st = surface ?: run {
            if (framesEnabled && !previewStarted) {
                h.startPreview()
                previewStarted = true
                DiagLog.i("CAMERA", "preview_start", mapOf("mode" to "callback"))
            } else {
                DiagLog.i("CAMERA", "waiting_for_surface")
            }
            return
        }
        chosen?.let { st.setDefaultBufferSize(it.width, it.height) }
        h.addSurface(st, false)
        surfaceAttached = true
        if (!previewStarted) {
            h.startPreview()
            previewStarted = true
            DiagLog.i("CAMERA", "preview_start")
        } else {
            DiagLog.i("CAMERA", "surface_switched")
        }
    }

    private fun detachSurface() {
        val st = surface ?: return
        if (surfaceAttached) {
            runCatching { helper?.removeSurface(st) }
            surfaceAttached = false
        }
    }

    private fun releaseHelper() {
        val h = helper ?: return
        runCatching {
            detachSurface()
            if (h.isCameraOpened) {
                h.stopPreview()
                h.closeCamera()
            }
            h.release()
        }.onFailure { DiagLog.e("CAMERA", "release_failed", error = it) }
        helper = null
        device = null
        surfaceAttached = false
        previewStarted = false
        lastReleaseAt = System.currentTimeMillis()
    }

    private val watchdog = object : Runnable {
        override fun run() {
            if (!wantRunning) return
            if (!stressRunning) check()
            main.postDelayed(this, WATCHDOG_MS)
        }

        private fun check() {
            val now = System.currentTimeMillis()
            when (_status.value.state) {
                State.OPENING, State.RECOVERING ->
                    if ((surfaceAttached || framesEnabled) && previewStarted && now - openRequestedAt > FIRST_FRAME_TIMEOUT_MS) {
                        recover("no_first_frame")
                    } else if (_status.value.state == State.RECOVERING && !previewStarted && now - openRequestedAt > REOPEN_TIMEOUT_MS) {
                        recover("reopen_stuck") // znovuotvorenie sa vôbec neozvalo → ďalší krok, nečakať donekonečna
                    }
                State.STREAMING ->
                    if (now - lastFrameAt > FRAME_GAP_TIMEOUT_MS) recover("frames_stopped")
                State.ERROR ->
                    // po vzdaní sa to skúšame znova úplným resetom (hovor môže trvať dlho) — nie po zamietnutom povolení
                    if (gaveUpAt > 0 && now - gaveUpAt > RETRY_AFTER_GIVEUP_MS) {
                        gaveUpAt = 0L
                        recoveryStep = 2
                        recover("retry_after_giveup")
                    }
                else -> Unit
            }
        }
    }

    private fun recover(reason: String) {
        recoveryStep++
        DiagLog.w("CAMERA", "recover", mapOf("reason" to reason, "step" to recoveryStep))
        update { copy(state = State.RECOVERING, recoveries = recoveries + 1, fps = 0f, message = "Kamera neodpovedá — skúšam znova (krok $recoveryStep)") }
        val h = helper
        when (recoveryStep) {
            1 -> {
                // 1) reštart náhľadu
                openRequestedAt = System.currentTimeMillis()
                update { copy(openSeq = openSeq + 1) }
                runCatching { h?.stopPreview(); h?.startPreview() }
                previewStarted = true
            }
            2 -> {
                // 2) zatvoriť a znovu otvoriť kameru
                detachSurface()
                runCatching { h?.stopPreview(); h?.closeCamera() }
                previewStarted = false
                openRequestedAt = System.currentTimeMillis()
                main.postDelayed({
                    if (wantRunning) device?.let { helper?.selectDevice(it) } ?: openCamera()
                }, 500)
            }
            3 -> {
                // 3) úplný reset USB spojenia
                releaseHelper()
                openRequestedAt = System.currentTimeMillis()
                main.postDelayed({ if (wantRunning) createHelperAndSelect() }, 1000)
            }
            else -> {
                DiagLog.e("CAMERA", "recover_gave_up", mapOf("reason" to reason))
                gaveUpAt = System.currentTimeMillis()
                update { copy(state = State.ERROR, message = "Kamera neodpovedá ani po resete — skúšam ďalej. Pomôcť môže odpojiť a pripojiť kameru.") }
            }
        }
    }

    private fun logControls() {
        val c = runCatching { helper?.getUVCControl() }.getOrNull() ?: run {
            DiagLog.w("CAMERA", "uvc_control_unavailable")
            return
        }
        runCatching {
            DiagLog.i("CAMERA", "uvc_controls", mapOf(
                "focusAutoSupported" to c.isFocusAutoEnable(),
                "focusAuto" to c.getFocusAuto(),
                "focusAbsSupported" to c.isFocusAbsoluteEnable(),
                "focusAbs" to c.getFocusAbsolute(),
                "aeModeSupported" to c.isAutoExposureModeEnable(),
                "aeMode" to c.getAutoExposureMode(),
            ))
        }.onFailure { DiagLog.w("CAMERA", "uvc_controls_read_failed", mapOf("error" to it.toString())) }
    }

    /**
     * UVC Auto-Exposure Priority: 1 = kamera smie pri slabom svetle znížiť fps (predĺžiť expozíciu),
     * 0 = drží 30 fps. Nastavuje sa vždy explicitne, lebo C920 si hodnotu pamätá aj po reštarte appky.
     */
    private fun lockFrameRate() {
        val c = runCatching { helper?.getUVCControl() }.getOrNull() ?: return
        runCatching {
            if (!c.isAutoExposurePriorityEnable()) {
                DiagLog.w("CAMERA", "ae_priority_unsupported")
                return
            }
            val want = if (lockFps) 0 else 1
            val before = c.getAutoExposurePriority()
            if (before != want) c.setAutoExposurePriority(want)
            DiagLog.i("CAMERA", "ae_priority", mapOf("before" to before, "after" to c.getAutoExposurePriority()))
        }.onFailure { DiagLog.e("CAMERA", "ae_priority_failed", error = it) }
    }

    private fun applyPowerLine() {
        val c = runCatching { helper?.getUVCControl() }.getOrNull() ?: return
        runCatching {
            if (!c.isPowerlineFrequencyEnable()) {
                DiagLog.w("CAMERA", "power_line_unsupported")
                return
            }
            val before = c.getPowerlineFrequency()
            if (before != powerLine) c.setPowerlineFrequency(powerLine)
            DiagLog.i("CAMERA", "power_line", mapOf(
                "before" to before, "after" to c.getPowerlineFrequency(),
                "gain" to runCatching { c.getGain() }.getOrNull(),
                "backlightComp" to runCatching { c.getBacklightComp() }.getOrNull(),
            ))
        }.onFailure { DiagLog.e("CAMERA", "power_line_failed", error = it) }
    }

    private fun pick1080(sizes: List<Size>): Size? {
        if (sizes.isEmpty()) return null
        val full = sizes.filter { it.width == 1920 && it.height == 1080 }
        return full.firstOrNull { it.type == UVCCamera.UVC_VS_FRAME_MJPEG }
            ?: full.firstOrNull()
            ?: sizes.filter { it.type == UVCCamera.UVC_VS_FRAME_MJPEG }.maxByOrNull { it.width * it.height }
            ?: sizes.maxByOrNull { it.width * it.height }
    }

    private fun sameSize(a: Size, b: Size) =
        a.width == b.width && a.height == b.height && a.type == b.type && a.fps == b.fps

    private fun sizeStr(s: Size): String {
        val fmt = when (s.type) {
            UVCCamera.UVC_VS_FRAME_MJPEG -> "MJPEG"
            UVCCamera.UVC_VS_FRAME_UNCOMPRESSED -> "YUYV"
            else -> "t${s.type}"
        }
        return "$fmt ${s.width}x${s.height}@${s.fps}"
    }

    private fun isUvc(d: UsbDevice) =
        (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_VIDEO }

    private fun devInfo(d: UsbDevice) = mapOf(
        "vid" to "%04x".format(d.vendorId), "pid" to "%04x".format(d.productId),
        "name" to d.productName, "path" to d.deviceName,
    )

    companion object {
        private const val LOGITECH = 0x046d
        private const val WATCHDOG_MS = 500L
        private const val REOPEN_DELAY_MS = 600L
        private const val RETRY_AFTER_GIVEUP_MS = 10_000L
        private const val FIRST_FRAME_TIMEOUT_MS = 4000L
        private const val REOPEN_TIMEOUT_MS = 10_000L
        private const val FRAME_GAP_TIMEOUT_MS = 2000L
    }
}
