package sk.videohovor.tv

import android.content.Context
import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.concurrent.Executors

/**
 * Štruktúrovaný diagnostický log (NFR9).
 *
 * Každý záznam = jeden JSON riadok: čas (UTC, ms), úroveň, oblasť, udalosť, údaje, callId.
 * Zapisuje sa do logcat (tag "VH") aj do súboru files/diag/diag-YYYY-MM-DD.jsonl.
 * Rotácia: súbory staršie ako 14 dní alebo nad 50 MB spolu sa mažú.
 * Nikdy sa neloguje obraz ani zvuk, len technické údaje.
 */
object DiagLog {
    const val TAG = "VH"
    private const val MAX_DAYS = 14
    private const val MAX_TOTAL_BYTES = 50L * 1024 * 1024
    private const val RECENT_LINES = 40

    private var dir: File? = null
    private val writer = Executors.newSingleThreadExecutor()
    private val tsFormat = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }
    private val dayFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US).apply {
        timeZone = TimeZone.getTimeZone("UTC")
    }

    /** ID hovoru — v prototype zatiaľ null, neskôr ho nastaví CallManager. */
    @Volatile
    var callId: String? = null

    private val _recent = MutableStateFlow<List<String>>(emptyList())

    /** Posledné riadky v čitateľnej podobe — pre debug panel na TV. */
    val recent: StateFlow<List<String>> = _recent

    fun init(context: Context) {
        val d = File(context.filesDir, "diag").apply { mkdirs() }
        dir = d
        writer.execute { rotate(d) }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            // Pád zapíšeme synchrónne, kým proces ešte žije.
            val line = buildLine("E", "SYSTEM", "crash", mapOf(
                "thread" to thread.name,
                "error" to error.toString(),
                "stack" to Log.getStackTraceString(error).take(4000),
            ))
            Log.e(TAG, line)
            runCatching { currentFile()?.appendText(line + "\n") }
            previous?.uncaughtException(thread, error)
        }
    }

    fun i(area: String, event: String, data: Map<String, Any?> = emptyMap()) = log("I", area, event, data)
    fun w(area: String, event: String, data: Map<String, Any?> = emptyMap()) = log("W", area, event, data)
    fun e(area: String, event: String, data: Map<String, Any?> = emptyMap(), error: Throwable? = null) {
        val full = if (error == null) data else data + mapOf("error" to error.toString())
        log("E", area, event, full)
    }

    private fun log(level: String, area: String, event: String, data: Map<String, Any?>) {
        val line = buildLine(level, area, event, data)
        when (level) {
            "E" -> Log.e(TAG, line)
            "W" -> Log.w(TAG, line)
            else -> Log.i(TAG, line)
        }
        val human = "${tsFormat.format(Date()).substring(11, 23)} $level $area $event " +
            data.entries.joinToString(" ") { "${it.key}=${it.value}" }
        synchronized(this) {
            _recent.value = (_recent.value + human).takeLast(RECENT_LINES)
        }
        writer.execute {
            runCatching { currentFile()?.appendText(line + "\n") }
        }
    }

    private fun buildLine(level: String, area: String, event: String, data: Map<String, Any?>): String {
        val json = JSONObject()
        json.put("t", tsFormat.format(Date()))
        json.put("lvl", level)
        json.put("area", area)
        json.put("ev", event)
        callId?.let { json.put("callId", it) }
        for ((k, v) in data) json.put(k, v ?: JSONObject.NULL)
        return json.toString()
    }

    private fun currentFile(): File? = dir?.let { File(it, "diag-${dayFormat.format(Date())}.jsonl") }

    private fun rotate(d: File) {
        val files = d.listFiles { f -> f.name.startsWith("diag-") }?.sortedBy { it.name } ?: return
        val cutoff = System.currentTimeMillis() - MAX_DAYS * 24L * 3600 * 1000
        files.filter { it.lastModified() < cutoff }.forEach { it.delete() }
        var remaining = d.listFiles { f -> f.name.startsWith("diag-") }?.sortedBy { it.name }?.toMutableList() ?: return
        while (remaining.sumOf { it.length() } > MAX_TOTAL_BYTES && remaining.size > 1) {
            remaining.removeAt(0).delete()
        }
    }
}
