package sk.videohovor.tv

import android.os.Handler
import android.os.Looper

/**
 * Strážca zaseknutia (NFR6, NFR9). Samostatné vlákno každú sekundu overí:
 *  - či hlavné (UI) vlákno odpovedá (pošle mu prázdnu úlohu),
 *  - či chodia snímky z kamery (ak je zaregistrovaný zdroj [captureLastFrameMs]).
 * Ak niečo stojí > 3 s, zapíše do diagnostického logu zásobníky všetkých vlákien appky
 * (raz za každé zaseknutie), aby sa dalo zistiť, na čom visí.
 */
object StallWatchdog {
    private const val STALL_MS = 3000L
    private val main = Handler(Looper.getMainLooper())

    @Volatile private var mainPongAt = System.currentTimeMillis()
    @Volatile private var started = false

    /** Čas posledného snímku z kamery (ms), alebo null, ak snímanie nebeží. */
    @Volatile var captureLastFrameMs: (() -> Long)? = null

    fun start() {
        if (started) return
        started = true
        Thread({ loop() }, "stall-watchdog").apply { isDaemon = true }.start()
    }

    private fun loop() {
        var mainStallReported = false
        var captureStallReported = false
        while (true) {
            main.post { mainPongAt = System.currentTimeMillis() }
            Thread.sleep(1000)
            val now = System.currentTimeMillis()

            val mainLag = now - mainPongAt
            if (mainLag > STALL_MS) {
                if (!mainStallReported) {
                    dump("main_stall", mainLag)
                    mainStallReported = true
                }
            } else if (mainStallReported) {
                DiagLog.i("SYSTEM", "main_stall_end", mapOf("lagMs" to mainLag))
                mainStallReported = false
            }

            val last = captureLastFrameMs?.invoke()
            if (last != null && last > 0 && now - last > STALL_MS) {
                if (!captureStallReported) {
                    dump("capture_stall", now - last)
                    captureStallReported = true
                }
            } else if (captureStallReported) {
                DiagLog.i("SYSTEM", "capture_stall_end")
                captureStallReported = false
            }
        }
    }

    private fun dump(reason: String, lagMs: Long) {
        val traces = Thread.getAllStackTraces()
        DiagLog.e("SYSTEM", reason, mapOf("lagMs" to lagMs, "threads" to traces.size))
        for ((t, stack) in traces) {
            if (stack.isEmpty()) continue
            // Nečinné vlákna (čakajú vo fronte) vynecháme, nech je log čitateľný.
            val top = stack.first().toString()
            if (top.contains("MessageQueue.nativePollOnce") && t.name != "main") continue
            DiagLog.e("SYSTEM", "stack", mapOf(
                "thread" to t.name,
                "state" to t.state.name,
                "frames" to stack.take(14).joinToString(" | ") { it.toString() },
            ))
        }
    }
}
