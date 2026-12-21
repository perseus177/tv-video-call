package sk.videohovor.tv

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.os.Build

/**
 * Zistí, čo zariadenie vie (EXT4: schopnosti za behu, nie natvrdo).
 * Výsledok sa zaloguje a ukáže na obrazovke „Info o zariadení“.
 */
object DeviceInfo {

    fun collect(context: Context): String {
        val sb = StringBuilder()
        sb.appendLine(tr(R.string.di_device, "${Build.MANUFACTURER} ${Build.MODEL} (${Build.DEVICE})"))
        sb.appendLine("Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT}), build ${Build.DISPLAY}")
        sb.appendLine(tr(R.string.di_app, "${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"))
        sb.appendLine()
        sb.appendLine(tr(R.string.di_usb))
        usbDevices(context).forEach { sb.appendLine(it) }
        sb.appendLine()
        sb.appendLine(tr(R.string.di_cameras))
        camera2(context).forEach { sb.appendLine(it) }
        sb.appendLine()
        sb.appendLine(tr(R.string.di_audio))
        audioDevices(context).forEach { sb.appendLine(it) }
        sb.appendLine()
        sb.appendLine(tr(R.string.di_codecs))
        codecs().forEach { sb.appendLine(it) }
        return sb.toString()
    }

    fun usbDevices(context: Context): List<String> = runCatching {
        val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
        val list = usb.deviceList.values.map { d ->
            val isVideo = (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_VIDEO }
            val isAudio = (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_AUDIO }
            val line = "%04x:%04x %s %s%s%s".format(
                d.vendorId, d.productId, d.manufacturerName ?: "?", d.productName ?: "?",
                if (isVideo) " [VIDEO]" else "", if (isAudio) " [AUDIO]" else "",
            )
            DiagLog.i("SYSTEM", "usb_device", mapOf("dev" to line, "name" to d.deviceName))
            line
        }
        list.ifEmpty { listOf(tr(R.string.info_none)) }
    }.getOrElse { listOf(tr(R.string.di_error, it.toString())) }

    fun camera2(context: Context): List<String> = runCatching {
        val cm = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
        val ids = cm.cameraIdList
        if (ids.isEmpty()) {
            DiagLog.i("CAMERA", "camera2_none")
            return@runCatching listOf(tr(R.string.di_no_camera2))
        }
        ids.map { id ->
            val ch = cm.getCameraCharacteristics(id)
            val facing = when (ch.get(CameraCharacteristics.LENS_FACING)) {
                CameraCharacteristics.LENS_FACING_EXTERNAL -> "EXTERNAL"
                CameraCharacteristics.LENS_FACING_FRONT -> "FRONT"
                CameraCharacteristics.LENS_FACING_BACK -> "BACK"
                else -> "?"
            }
            val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val max = map?.getOutputSizes(ImageFormat.YUV_420_888)?.maxByOrNull { it.width * it.height }
            val line = "id=$id $facing max YUV=${max ?: "?"}"
            DiagLog.i("CAMERA", "camera2_device", mapOf("id" to id, "facing" to facing, "maxYuv" to max?.toString()))
            line
        }
    }.getOrElse { listOf(tr(R.string.di_error, it.toString())) }

    fun audioDevices(context: Context): List<String> = runCatching {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val ins = am.getDevices(AudioManager.GET_DEVICES_INPUTS).map { "IN  ${typeName(it.type)} ${it.productName}" }
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).map { "OUT ${typeName(it.type)} ${it.productName}" }
        (ins + outs).onEach { DiagLog.i("AUDIO", "audio_device", mapOf("dev" to it)) }
    }.getOrElse { listOf(tr(R.string.di_error, it.toString())) }

    fun codecs(): List<String> = runCatching {
        val types = listOf("video/avc", "video/hevc", "video/x-vnd.on2.vp8", "video/x-vnd.on2.vp9")
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
            .filter { info -> info.supportedTypes.any { it in types } }
            .flatMap { info ->
                info.supportedTypes.filter { it in types }.map { type -> codecLine(info, type) }
            }
            .onEach { DiagLog.i("MEDIA", "codec", mapOf("codec" to it)) }
    }.getOrElse { listOf(tr(R.string.di_error, it.toString())) }

    private fun codecLine(info: MediaCodecInfo, type: String): String {
        val kind = if (info.isEncoder) "ENC" else "DEC"
        val hw = if (Build.VERSION.SDK_INT >= 29) {
            if (info.isHardwareAccelerated) "HW" else "SW"
        } else {
            if (info.name.startsWith("OMX.google") || info.name.startsWith("c2.android")) "SW" else "HW?"
        }
        val caps = runCatching { info.getCapabilitiesForType(type).videoCapabilities }.getOrNull()
        val p1080 = runCatching { caps?.areSizeAndRateSupported(1920, 1080, 30.0) }.getOrNull()
        return "$kind $hw ${type.removePrefix("video/")} ${info.name} 1080p30=${p1080 ?: "?"}"
    }

    fun typeName(type: Int): String = when (type) {
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        AudioDeviceInfo.TYPE_HDMI -> "HDMI"
        AudioDeviceInfo.TYPE_HDMI_ARC -> "HDMI_ARC"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "BUILTIN_MIC"
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "BUILTIN_SPEAKER"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BT_A2DP"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BT_SCO"
        AudioDeviceInfo.TYPE_REMOTE_SUBMIX -> "REMOTE_SUBMIX"
        AudioDeviceInfo.TYPE_TELEPHONY -> "TELEPHONY"
        else -> "type$type"
    }
}
