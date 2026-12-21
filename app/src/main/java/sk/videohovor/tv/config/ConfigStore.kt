package sk.videohovor.tv.config

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import sk.videohovor.tv.DiagLog
import java.io.File

/**
 * Uloženie konfigurácie v súkromnom úložisku appky (files/config.json).
 * Nahráva sa cez ADB broadcast (na Shielde shell nezapíše do /sdcard):
 *
 *   adb shell am broadcast -a sk.videohovor.tv.SET_CONFIG -n sk.videohovor.tv/.config.ConfigReceiver \
 *       --es json '{"deviceId":"ba",...}'
 *
 * Receiver vyžaduje oprávnenie DUMP, ktoré má ADB shell, ale bežné appky nie —
 * konfiguráciu teda nezmení žiadna iná appka na TV.
 */
object ConfigStore {
    private const val FILE = "config.json"
    private val _config = MutableStateFlow(AppConfig.EMPTY)
    val config: StateFlow<AppConfig> = _config

    fun load(context: Context) {
        val f = File(context.filesDir, FILE)
        if (!f.exists()) {
            DiagLog.w("CONFIG", "config_missing")
            return
        }
        runCatching { AppConfig.fromJson(f.readText()) }
            .onSuccess {
                _config.value = it
                DiagLog.i("CONFIG", "config_loaded", summary(it))
            }
            .onFailure { DiagLog.e("CONFIG", "config_invalid", error = it) }
    }

    /** Overí a uloží; vráti text výsledku pre ADB výstup. */
    fun save(context: Context, json: String): String {
        return runCatching { AppConfig.fromJson(json) }.fold(
            onSuccess = { cfg ->
                val f = File(context.filesDir, FILE)
                val tmp = File(context.filesDir, "$FILE.tmp")
                tmp.writeText(cfg.toJson().toString(2))
                tmp.renameTo(f)
                _config.value = cfg
                DiagLog.i("CONFIG", "config_saved", summary(cfg))
                "OK: ${cfg.displayName}, contacts: ${cfg.contacts.joinToString { it.label }}"
            },
            onFailure = {
                DiagLog.e("CONFIG", "config_rejected", error = it)
                "ERROR: ${it.message}"
            },
        )
    }

    /** Do logu nikdy nejde kľúč. */
    private fun summary(c: AppConfig) = mapOf(
        "deviceId" to c.deviceId, "displayName" to c.displayName, "listenPort" to c.listenPort,
        "contacts" to c.contacts.joinToString { "${it.id}=${it.label}@${it.host}:${it.port}" },
    )
}

class ConfigReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val json = intent.getStringExtra("json")
        val result = if (json == null) "ERROR: missing --es json" else ConfigStore.save(context, json)
        resultData = result
        setResultCode(if (result.startsWith("OK")) 1 else 0)
    }

    companion object {
        const val ACTION = "sk.videohovor.tv.SET_CONFIG"
    }
}
