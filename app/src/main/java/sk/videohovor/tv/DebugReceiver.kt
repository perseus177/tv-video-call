package sk.videohovor.tv

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * Diagnostika cez ADB (oprávnenie DUMP má len ADB shell, bežné appky nie):
 *
 *   adb shell am broadcast -n sk.videohovor.tv/.DebugReceiver -a sk.videohovor.tv.DEBUG_RECORD \
 *       --ei seconds 12 --es tag test1
 *
 * Počas bežiaceho ZRKADLOVÉHO hovoru nahrá zvuk (do reproduktorov / mikrofón pred / po spracovaní)
 * do files/rec. V skutočnom hovore sa nenahráva nikdy.
 */
class DebugReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_RECORD) return
        val seconds = intent.getIntExtra("seconds", 12).coerceIn(1, 60)
        val tag = intent.getStringExtra("tag") ?: "rec"
        val result = LoopbackCall.active?.recordDiagnostics(seconds, tag) ?: "loopback call is not running"
        resultData = result
        setResultCode(if (result.startsWith("OK")) 1 else 0)
    }

    companion object {
        const val ACTION_RECORD = "sk.videohovor.tv.DEBUG_RECORD"
    }
}
