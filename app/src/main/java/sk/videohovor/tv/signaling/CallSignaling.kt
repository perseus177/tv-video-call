package sk.videohovor.tv.signaling

import sk.videohovor.tv.config.AppConfig
import sk.videohovor.tv.config.Contact
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

enum class CallState { IDLE, CONNECTING, OUTGOING_RINGING, INCOMING_RINGING, IN_CALL, ENDED }

data class CallInfo(val callId: String, val peerId: String, val peerName: String, val outgoing: Boolean)

interface CallListener {
    /** Zmena stavu hovoru; [reason] pri ENDED (RejectReason.* alebo „hangup“, „connection_lost“…). */
    fun onState(state: CallState, info: CallInfo?, reason: String?)
    /** Správy pre médiá (Offer/Answer/Ice) — spracuje ich vrstva WebRTC. */
    fun onMedia(msg: Msg)
}

data class Timeouts(
    val connectMs: Int = 5_000,
    val handshakeMs: Long = 5_000,
    /** Ako dlho zvoní, kým sa hovor zruší (UI7). */
    val ringMs: Long = 45_000,
)

/**
 * Stavový automat hovoru (architektúra kap. 4) nad signalizáciou (kap. 5).
 * Jeden hovor naraz. Bez Androidu — testuje sa na JVM (CallSignalingTest).
 *
 * Volajúci:  connect → HELLO ⇄ HELLO → CALL → RINGING → (ACCEPT | REJECT | timeout)
 * Volaný:    accept  → HELLO overí (kontakt, kľúč, verzia, obsadené) → HELLO → CALL → RINGING …
 */
class CallSignaling(
    private val config: AppConfig,
    private val appVersion: String,
    private val log: SignalLog,
    private val listener: CallListener,
    private val timeouts: Timeouts = Timeouts(),
    private val listenPortOverride: Int? = null,
) {
    private val lock = Any()
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "sig-timer").apply { isDaemon = true } }
    private val server = SignalingServer(listenPortOverride ?: config.listenPort, log) { s -> onIncomingSocket(s) }

    private var state = CallState.IDLE
    private var conn: Connection? = null
    private var info: CallInfo? = null
    private var peer: Contact? = null
    private var timeout: ScheduledFuture<*>? = null
    /** Spojenia, ktoré ešte nedokončili HELLO (a teda nie sú „hovor“). */
    private val pending = HashSet<Connection>()

    val currentState: CallState get() = synchronized(lock) { state }
    val currentInfo: CallInfo? get() = synchronized(lock) { info }

    /** Spustí čakanie na hovory; vráti port. */
    fun start(): Int = server.start()

    fun stop() {
        server.stop()
        synchronized(lock) {
            conn?.close("stop")
            pending.toList().forEach { it.close("stop") }
        }
        timer.shutdownNow()
    }

    // ------------------------------------------------------------------ akcie používateľa

    fun call(contactId: String) {
        val contact = config.contactById(contactId) ?: run {
            log.log('E', "call_unknown_contact", mapOf("id" to contactId))
            return
        }
        synchronized(lock) {
            if (state != CallState.IDLE) {
                log.log('W', "call_ignored_busy", mapOf("state" to state.name))
                return
            }
            val id = UUID.randomUUID().toString()
            peer = contact
            info = CallInfo(id, contact.id, contact.label, outgoing = true)
            setState(CallState.CONNECTING, null)
            armTimeout(timeouts.connectMs + timeouts.handshakeMs, "connect_timeout")
        }
        Thread({
            try {
                val c = Connection.connect(contact.host, contact.port, timeouts.connectMs, log, ::onMessage, ::onClosed)
                synchronized(lock) {
                    if (state != CallState.CONNECTING) { c.close("cancelled"); return@Thread }
                    conn = c
                }
                c.send(hello(contact))
            } catch (e: Exception) {
                log.log('W', "call_connect_failed", mapOf("host" to contact.host, "error" to e.message))
                synchronized(lock) { if (state == CallState.CONNECTING) end("unreachable") }
            }
        }, "sig-connect").apply { isDaemon = true }.start()
    }

    fun accept() { synchronized(lock) {
        if (state != CallState.INCOMING_RINGING) return
        val i = info ?: return
        conn?.send(Msg.Accept(i.callId))
        cancelTimeout()
        setState(CallState.IN_CALL, null)
    } }

    fun reject() { synchronized(lock) {
        if (state != CallState.INCOMING_RINGING) return
        val i = info ?: return
        conn?.send(Msg.Reject(i.callId, RejectReason.DECLINED))
        end(RejectReason.DECLINED)
    } }

    /** Ukončiť (aj zrušiť odchádzajúci hovor pred prijatím). */
    fun hangup() { synchronized(lock) {
        if (state == CallState.IDLE || state == CallState.ENDED) return
        info?.let { conn?.send(Msg.Hangup(it.callId)) }
        end("hangup")
    } }

    /** Offer/Answer/Ice z vrstvy WebRTC → druhej strane. */
    fun sendMedia(m: Msg) {
        val c = synchronized(lock) { if (state == CallState.IN_CALL) conn else null } ?: return
        c.send(m)
    }

    // ------------------------------------------------------------------ sieť

    private fun onIncomingSocket(s: java.net.Socket) {
        val c = Connection(s, log, ::onMessage, ::onClosed)
        synchronized(lock) { pending += c }
        c.start()
        timer.schedule({
            synchronized(lock) {
                if (c in pending) {
                    pending -= c
                    c.close("handshake_timeout")
                }
            }
        }, timeouts.handshakeMs, TimeUnit.MILLISECONDS)
    }

    private fun onMessage(c: Connection, m: Msg) { synchronized(lock) {
        if (c in pending) {
            handleIncomingHandshake(c, m)
            return
        }
        if (c !== conn) return // staré spojenie
        val i = info
        when (m) {
            is Msg.Hello -> {
                // odpoveď volaného na náš HELLO
                if (state != CallState.CONNECTING || i == null) return
                val problem = validateHello(m, expected = peer)
                if (problem != null) {
                    c.send(Msg.Reject(null, problem.first, problem.second))
                    end(problem.first)
                    return
                }
                c.send(Msg.Call(i.callId))
            }
            is Msg.Ringing -> if (state == CallState.CONNECTING && m.callId == i?.callId) {
                setState(CallState.OUTGOING_RINGING, null)
                armTimeout(timeouts.ringMs + 5_000, RejectReason.TIMEOUT)
            }
            is Msg.Accept -> if (state == CallState.OUTGOING_RINGING && m.callId == i?.callId) {
                cancelTimeout()
                setState(CallState.IN_CALL, null)
            }
            is Msg.Reject -> end(m.reason.ifEmpty { "rejected" }, m.detail)
            is Msg.Hangup -> if (m.callId == i?.callId) end("remote_hangup")
            is Msg.Call -> { // volaný: CALL po výmene HELLO
                if (state != CallState.CONNECTING || i != null) return
                val p = peer ?: return
                info = CallInfo(m.callId, p.id, p.label, outgoing = false)
                c.send(Msg.Ringing(m.callId))
                setState(CallState.INCOMING_RINGING, null)
                armTimeout(timeouts.ringMs, RejectReason.TIMEOUT, notifyPeer = true)
            }
            is Msg.Offer, is Msg.Answer, is Msg.Ice ->
                if (state == CallState.IN_CALL) listener.onMedia(m)
            Msg.Ping, Msg.Pong -> Unit
        }
    } }

    /** Volaný: prvá správa nového spojenia musí byť HELLO. */
    private fun handleIncomingHandshake(c: Connection, m: Msg) {
        pending -= c
        if (m !is Msg.Hello) {
            c.send(Msg.Reject(null, RejectReason.PROTOCOL, "prvá správa nie je HELLO"))
            c.close("protocol")
            return
        }
        val contact = config.contacts.firstOrNull { it.id == m.deviceId }
        val problem = validateHello(m, expected = contact)
        if (problem != null) {
            log.log('W', "incoming_rejected", mapOf("deviceId" to m.deviceId, "reason" to problem.first, "detail" to problem.second))
            c.send(Msg.Reject(null, problem.first, problem.second))
            c.close(problem.first)
            return
        }
        if (state != CallState.IDLE) {
            c.send(Msg.Reject(null, RejectReason.BUSY))
            c.close(RejectReason.BUSY)
            return
        }
        conn = c
        peer = contact
        info = null
        setState(CallState.CONNECTING, null) // čakáme na CALL
        armTimeout(timeouts.handshakeMs, "handshake_timeout")
        c.send(hello(contact!!))
    }

    /** null = v poriadku; inak (dôvod, detail). */
    private fun validateHello(h: Msg.Hello, expected: Contact?): Pair<String, String>? {
        if (h.protocol != PROTOCOL_VERSION) return RejectReason.VERSION to "protokol ${h.protocol} ≠ $PROTOCOL_VERSION"
        if (expected == null || expected.id != h.deviceId || expected.key != h.key) return RejectReason.UNKNOWN to h.deviceId
        if (h.appVersion != appVersion) return RejectReason.VERSION to "${h.appVersion} ≠ $appVersion"
        return null
    }

    private fun onClosed(c: Connection, reason: String) { synchronized(lock) {
        pending -= c
        if (c !== conn) return
        conn = null
        if (state != CallState.IDLE && state != CallState.ENDED) end(if (state == CallState.IN_CALL) "connection_lost" else reason)
    } }

    // ------------------------------------------------------------------ pomocné

    private fun hello(contact: Contact) =
        Msg.Hello(PROTOCOL_VERSION, appVersion, config.deviceId, config.displayName, contact.key)

    private fun setState(s: CallState, reason: String?) {
        state = s
        log.log('I', "call_state", mapOf("state" to s.name, "reason" to reason, "callId" to info?.callId, "peer" to info?.peerId))
        listener.onState(s, info, reason)
    }

    private fun end(reason: String, detail: String = "") {
        cancelTimeout()
        val c = conn
        conn = null
        setState(CallState.ENDED, if (detail.isEmpty()) reason else "$reason: $detail")
        c?.close("ended")
        info = null
        peer = null
        setState(CallState.IDLE, null)
    }

    private fun armTimeout(ms: Long, reason: String, notifyPeer: Boolean = false) {
        cancelTimeout()
        timeout = timer.schedule({
            synchronized(lock) {
                if (state == CallState.IDLE || state == CallState.ENDED || state == CallState.IN_CALL) return@schedule
                if (notifyPeer) info?.let { conn?.send(Msg.Reject(it.callId, reason)) }
                end(reason)
            }
        }, ms, TimeUnit.MILLISECONDS)
    }


    private fun cancelTimeout() {
        timeout?.cancel(false)
        timeout = null
    }
}
