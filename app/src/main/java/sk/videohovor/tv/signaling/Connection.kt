package sk.videohovor.tv.signaling

import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.io.Reader
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** Záznam udalostí signalizácie — v appke DiagLog, v testoch zoznam. Bez závislosti na Androide. */
fun interface SignalLog {
    fun log(level: Char, event: String, data: Map<String, Any?>)
}

/**
 * Jedno spojenie medzi dvoma zariadeniami (TCP, riadky JSON). v1 = priamo cez LAN/tailnet (A6, A7).
 * Udržiava sa PING/PONG; ak 15 s nič nepríde, spojenie sa považuje za mŕtve.
 *
 * Čítanie je blokujúce BEZ časového limitu (ukončí ho zatvorenie socketu): limit na čítanie by pri
 * zdržaní uprostred správy (strata paketu na internete) zahodil jej začiatok a správa by sa stratila.
 */
class Connection(
    private val socket: Socket,
    private val log: SignalLog,
    private val onMessage: (Connection, Msg) -> Unit,
    private val onClosed: (Connection, String) -> Unit,
) {
    val remote: String = socket.remoteSocketAddress?.toString() ?: "?"
    private val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
    private val closed = AtomicBoolean(false)

    // Dve vlákna: keby odoslanie PINGu uviazlo (plný buffer), kontrola „mŕtveho“ spojenia beží ďalej.
    private val timers: ScheduledExecutorService = Executors.newScheduledThreadPool(2) { r ->
        Thread(r, "sig-ping").apply { isDaemon = true }
    }
    @Volatile private var lastRxMs = System.currentTimeMillis()

    fun start() {
        socket.tcpNoDelay = true
        socket.keepAlive = true
        Thread({ readLoop() }, "sig-read").apply { isDaemon = true }.start()
        timers.scheduleWithFixedDelay({ runCatching { send(Msg.Ping) } }, PING_MS, PING_MS, TimeUnit.MILLISECONDS)
        timers.scheduleWithFixedDelay({
            runCatching { if (System.currentTimeMillis() - lastRxMs > DEAD_MS) close("timeout") }
        }, 1_000, 1_000, TimeUnit.MILLISECONDS)
    }

    fun send(m: Msg): Boolean {
        if (closed.get()) return false
        return try {
            synchronized(writer) {
                writer.write(Codec.encode(m))
                writer.write("\n")
                writer.flush()
            }
            if (m !is Msg.Ping && m !is Msg.Pong) log.log('I', "sig_tx", mapOf("type" to m::class.simpleName, "remote" to remote))
            true
        } catch (e: Exception) {
            close("send_failed: ${e.message}")
            false
        }
    }

    fun close(reason: String) {
        if (!closed.compareAndSet(false, true)) return
        timers.shutdownNow()
        runCatching { socket.close() }
        log.log('I', "sig_closed", mapOf("remote" to remote, "reason" to reason))
        onClosed(this, reason)
    }

    val isClosed get() = closed.get()

    private fun readLoop() {
        try {
            val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8), 16 * 1024)
            while (!closed.get()) {
                val line = readLine(reader) ?: break
                lastRxMs = System.currentTimeMillis()
                val msg = try {
                    Codec.decode(line)
                } catch (e: IllegalArgumentException) {
                    log.log('W', "sig_bad_message", mapOf("error" to e.message))
                    continue
                }
                when (msg) {
                    Msg.Ping -> send(Msg.Pong)
                    Msg.Pong -> Unit
                    else -> {
                        log.log('I', "sig_rx", mapOf("type" to msg::class.simpleName, "remote" to remote))
                        onMessage(this, msg)
                    }
                }
            }
            close("eof")
        } catch (e: Exception) {
            close("read_failed: ${e.message}")
        }
    }

    /** Riadok po „\n“ s horným limitom dĺžky (ochrana pamäte pred nekonečným riadkom). null = koniec. */
    private fun readLine(reader: Reader): String? {
        val sb = StringBuilder()
        while (true) {
            val ch = reader.read()
            if (ch < 0) return if (sb.isEmpty()) null else sb.toString()
            if (ch == '\n'.code) return sb.toString()
            if (sb.length >= MAX_LINE) throw IOException("line_too_long")
            sb.append(ch.toChar())
        }
    }

    companion object {
        const val PING_MS = 5_000L
        const val DEAD_MS = 15_000L
        const val MAX_LINE = 256 * 1024 // SDP sa zmestí s rezervou

        /** Otvorí spojenie (ešte nečíta — volajúci si ho najprv zaregistruje a potom zavolá start()). */
        fun open(host: String, port: Int, timeoutMs: Int, log: SignalLog,
                 onMessage: (Connection, Msg) -> Unit, onClosed: (Connection, String) -> Unit): Connection {
            val s = Socket()
            try {
                s.connect(InetSocketAddress(host, port), timeoutMs)
            } catch (e: Exception) {
                runCatching { s.close() }
                throw e
            }
            return Connection(s, log, onMessage, onClosed)
        }
    }
}

/** Čaká na prichádzajúce spojenia (druhá strana sa pripája). */
class SignalingServer(
    private val port: Int,
    private val log: SignalLog,
    private val onAccepted: (Socket) -> Unit,
) {
    private var server: ServerSocket? = null
    private val running = AtomicBoolean(false)

    /** Vráti skutočný port (pri port=0 náhodný — pre testy). Počúva na všetkých rozhraniach (LAN aj tailnet). */
    fun start(): Int {
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port))
        server = ss
        running.set(true)
        Thread({
            while (running.get()) {
                val s = try { ss.accept() } catch (e: Exception) { break }
                log.log('I', "sig_incoming", mapOf("remote" to s.remoteSocketAddress.toString()))
                onAccepted(s)
            }
        }, "sig-accept").apply { isDaemon = true }.start()
        log.log('I', "sig_listen", mapOf("port" to ss.localPort))
        return ss.localPort
    }

    fun stop() {
        running.set(false)
        runCatching { server?.close() }
    }
}
