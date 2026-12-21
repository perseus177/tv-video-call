package sk.videohovor.tv.signaling

import sk.videohovor.tv.config.AppConfig
import sk.videohovor.tv.config.Contact
import java.net.Socket
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

enum class CallState { IDLE, CONNECTING, OUTGOING_RINGING, INCOMING_RINGING, IN_CALL, ENDED }

data class CallInfo(val callId: String, val peerId: String, val peerName: String, val outgoing: Boolean)

/**
 * Stav trvalého spojenia s kontaktom. [reason] pri výpadku: null = druhá strana je nedostupná,
 * inak konkrétna príčina, napr. „version: 0.6.0 ≠ 0.6.1“ alebo „unknown: …“.
 */
data class LinkStatus(val up: Boolean, val reason: String? = null)

interface CallListener {
    /** Zmena stavu hovoru; [reason] pri ENDED (RejectReason.* alebo „hangup“, „connection_lost“…). */
    fun onState(state: CallState, info: CallInfo?, reason: String?)
    /** Správy pre médiá (Offer/Answer/Ice) — spracuje ich vrstva WebRTC. */
    fun onMedia(msg: Msg)
    /** Zmena stavu spojení s kontaktmi (id kontaktu → stav). */
    fun onLinks(links: Map<String, LinkStatus>) {}
}

data class Timeouts(
    val connectMs: Int = 5_000,
    val handshakeMs: Long = 5_000,
    /** Ako dlho zvoní, kým sa hovor zruší (UI7). */
    val ringMs: Long = 45_000,
    /** Ako často sa skúša obnoviť spojenie s nedostupným kontaktom. */
    val redialMs: Long = 5_000,
    /** To isté po odmietnutí (iná verzia, neznáme zariadenie) — netreba skúšať tak často. */
    val redialRejectedMs: Long = 30_000,
)

/**
 * Signalizácia hovorov (architektúra kap. 4 a 5). Bez Androidu — testuje sa na JVM (CallSignalingTest).
 *
 * TRVALÉ SPOJENIE: kým appka beží na obrazovke, drží s každým kontaktom jedno overené spojenie („link“).
 * Nadväzuje ho tá strana, ktorá má v konfigurácii adresu druhej (host); druhá strana len počúva.
 * Volať potom môže KTORÁKOĽVEK strana — aj tá, ktorá sa k druhej sama pripojiť nevie
 * (napr. rodičia za sieťou, do ktorej vedie cesta len z jednej strany).
 *
 *   nadviazanie:  pripájajúci → HELLO → počúvajúci overí (kontakt, kľúč, verzia) → HELLO späť
 *   hovor:        CALL → RINGING → (ACCEPT | REJECT | timeout) → OFFER/ANSWER/ICE … → HANGUP
 *
 * Jeden hovor naraz. Ak obaja zavolajú naraz, vyhráva hovor zariadenia s menším deviceId.
 */
class CallSignaling(
    private val config: AppConfig,
    private val appVersion: String,
    private val log: SignalLog,
    private val listener: CallListener,
    private val timeouts: Timeouts = Timeouts(),
) {
    private class Link(val contact: Contact, val conn: Connection, val dialedByMe: Boolean)
    private class Handshake(val contact: Contact?, val dialedByMe: Boolean)

    private val lock = Any()
    private val timer = Executors.newSingleThreadScheduledExecutor { r -> Thread(r, "sig-timer").apply { isDaemon = true } }
    private val server = SignalingServer(config.listenPort, log) { s -> onIncomingSocket(s) }
    @Volatile private var stopped = false

    private val links = HashMap<String, Link>()
    private val handshakes = HashMap<Connection, Handshake>()
    private val status = HashMap<String, LinkStatus>()
    private val dialing = HashSet<String>()
    private val nextDialAt = HashMap<String, Long>()

    private var state = CallState.IDLE
    private var info: CallInfo? = null
    /** Hovor čaká, kým sa nadviaže spojenie s kontaktom. */
    private var waitingForLink = false
    private var timeout: ScheduledFuture<*>? = null
    private var timeoutGen = 0

    val currentState: CallState get() = synchronized(lock) { state }
    val currentInfo: CallInfo? get() = synchronized(lock) { info }
    val linkStatus: Map<String, LinkStatus> get() = synchronized(lock) { HashMap(status) }

    /** Spustí počúvanie a udržiavanie spojení; vráti port. */
    fun start(): Int {
        val port = server.start()
        synchronized(lock) {
            config.contacts.forEach { status[it.id] = LinkStatus(false) }
            notifyLinks()
        }
        val tick = minOf(timeouts.redialMs, 1_000L).coerceAtLeast(50L)
        timer.scheduleWithFixedDelay({ runCatching { dialTick() } }, 0, tick, TimeUnit.MILLISECONDS)
        return port
    }

    fun stop() {
        stopped = true
        server.stop()
        val toClose = synchronized(lock) { links.values.map { it.conn } + handshakes.keys.toList() }
        toClose.forEach { it.close("stop") }
        timer.shutdownNow()
    }

    // ------------------------------------------------------------------ akcie používateľa

    fun call(contactId: String) {
        synchronized(lock) {
            val contact = config.contactById(contactId)
            if (contact == null) {
                log.log('E', "call_unknown_contact", mapOf("id" to contactId))
                return
            }
            if (state != CallState.IDLE) {
                log.log('W', "call_ignored_busy", mapOf("state" to state.name))
                return
            }
            val id = UUID.randomUUID().toString()
            info = CallInfo(id, contact.id, contact.label, outgoing = true)
            waitingForLink = false
            setState(CallState.CONNECTING, null)
            val link = links[contact.id]
            when {
                link != null -> {
                    link.conn.send(Msg.Call(id))
                    armTimeout(timeouts.handshakeMs, "unreachable")
                }
                contact.host.isNotBlank() -> {
                    // spojenie práve nie je — skúsime ho hneď nadviazať a zavoláme, keď nabehne
                    waitingForLink = true
                    nextDialAt[contact.id] = 0L
                    armTimeout(timeouts.connectMs + timeouts.handshakeMs, "unreachable")
                }
                else -> end(status[contact.id]?.reason ?: "unreachable")
            }
        }
        runCatching { timer.execute { runCatching { dialTick() } } }
    }

    fun accept() {
        synchronized(lock) {
            val i = info ?: return
            if (state != CallState.INCOMING_RINGING) return
            links[i.peerId]?.conn?.send(Msg.Accept(i.callId))
            if (state != CallState.INCOMING_RINGING) return // odoslanie zlyhalo → hovor už skončil
            cancelTimeout()
            setState(CallState.IN_CALL, null)
        }
    }

    fun reject() {
        synchronized(lock) {
            val i = info ?: return
            if (state != CallState.INCOMING_RINGING) return
            links[i.peerId]?.conn?.send(Msg.Reject(i.callId, RejectReason.DECLINED))
            if (state == CallState.INCOMING_RINGING) end(RejectReason.DECLINED)
        }
    }

    /** Ukončiť (aj zrušiť odchádzajúci hovor pred prijatím). */
    fun hangup() {
        synchronized(lock) {
            if (state == CallState.IDLE || state == CallState.ENDED) return
            val i = info
            if (i != null && !waitingForLink) links[i.peerId]?.conn?.send(Msg.Hangup(i.callId))
            if (state != CallState.IDLE && state != CallState.ENDED) end("hangup")
        }
    }

    /** Offer/Answer/Ice z vrstvy WebRTC → druhej strane. */
    fun sendMedia(m: Msg) {
        val c = synchronized(lock) {
            val i = info
            if (state == CallState.IN_CALL && i != null) links[i.peerId]?.conn else null
        } ?: return
        c.send(m)
    }

    // ------------------------------------------------------------------ nadväzovanie spojení

    private fun dialTick() {
        if (stopped) return
        val now = System.currentTimeMillis()
        val todo = synchronized(lock) {
            config.contacts.filter { c ->
                c.host.isNotBlank() && c.id !in links && c.id !in dialing && (nextDialAt[c.id] ?: 0L) <= now
            }.onEach { dialing += it.id }
        }
        todo.forEach { dial(it) }
    }

    private fun dial(contact: Contact) {
        Thread({
            val c = try {
                Connection.open(contact.host, contact.port, timeouts.connectMs, log, ::onMessage, ::onClosed)
            } catch (e: Exception) {
                synchronized(lock) {
                    dialing -= contact.id
                    nextDialAt[contact.id] = System.currentTimeMillis() + timeouts.redialMs
                    if (contact.id !in links) setLinkDown(contact.id, null)
                    if (waitingForLink && info?.peerId == contact.id) end("unreachable")
                }
                return@Thread
            }
            val go = synchronized(lock) {
                if (stopped) false else {
                    handshakes[c] = Handshake(contact, dialedByMe = true)
                    true
                }
            }
            if (!go) {
                c.close("stop")
                return@Thread
            }
            c.start()
            c.send(hello(contact))
            armHandshakeTimeout(c)
        }, "sig-dial").apply { isDaemon = true }.start()
    }

    private fun onIncomingSocket(s: Socket) {
        val c = Connection(s, log, ::onMessage, ::onClosed)
        val go = synchronized(lock) {
            if (stopped || handshakes.size >= MAX_PENDING_HANDSHAKES) false else {
                handshakes[c] = Handshake(null, dialedByMe = false)
                true
            }
        }
        if (!go) {
            c.close("refused")
            return
        }
        c.start()
        armHandshakeTimeout(c)
    }

    private fun armHandshakeTimeout(c: Connection) {
        runCatching {
            timer.schedule(Runnable {
                val pending = synchronized(lock) { c in handshakes }
                if (pending) c.close("handshake_timeout")
            }, timeouts.handshakeMs, TimeUnit.MILLISECONDS)
        }
    }

    private fun onMessage(c: Connection, m: Msg) {
        synchronized(lock) {
            val hs = handshakes[c]
            if (hs != null) {
                handleHandshake(c, hs, m)
                return
            }
            val link = links.values.firstOrNull { it.conn === c } ?: return
            handleLinkMessage(link, m)
        }
    }

    private fun handleHandshake(c: Connection, hs: Handshake, m: Msg) {
        val expected = hs.contact
        if (hs.dialedByMe && expected != null) {
            // my sme sa pripojili: čakáme HELLO (alebo odmietnutie) od druhej strany
            when (m) {
                is Msg.Hello -> {
                    val problem = validateHello(m, expected)
                    if (problem == null) {
                        establish(expected, c, dialedByMe = true)
                    } else {
                        c.send(Msg.Reject(null, problem.first, problem.second))
                        failDial(c, expected, problem.first, problem.second)
                    }
                }
                is Msg.Reject -> failDial(c, expected, m.reason.ifEmpty { "rejected" }, m.detail)
                else -> failDial(c, expected, RejectReason.PROTOCOL, "unexpected message")
            }
            return
        }
        // pripojila sa druhá strana: prvá správa musí byť HELLO
        handshakes.remove(c)
        if (m !is Msg.Hello) {
            c.send(Msg.Reject(null, RejectReason.PROTOCOL, "first message is not HELLO"))
            c.close(RejectReason.PROTOCOL)
            return
        }
        val contact = config.contacts.firstOrNull { it.id == m.deviceId }
        val problem = validateHello(m, contact)
        if (problem != null || contact == null) {
            val reason = problem?.first ?: RejectReason.UNKNOWN
            val detail = problem?.second ?: m.deviceId
            log.log('W', "incoming_rejected", mapOf("deviceId" to m.deviceId, "reason" to reason, "detail" to detail))
            c.send(Msg.Reject(null, reason, detail))
            // známy kontakt so správnym kľúčom, len iná verzia → zapamätať, nech to vidno aj na tejto TV
            if (contact != null && contact.key == m.key && reason == RejectReason.VERSION && contact.id !in links) {
                setLinkDown(contact.id, joinReason(reason, detail))
            }
            c.close(reason)
            return
        }
        c.send(hello(contact))
        establish(contact, c, dialedByMe = false)
    }

    private fun failDial(c: Connection, contact: Contact, reason: String, detail: String) {
        handshakes.remove(c)
        dialing -= contact.id
        val specific = reason == RejectReason.VERSION || reason == RejectReason.UNKNOWN || reason == RejectReason.PROTOCOL
        nextDialAt[contact.id] = System.currentTimeMillis() +
            if (specific) timeouts.redialRejectedMs else timeouts.redialMs
        if (contact.id !in links) setLinkDown(contact.id, if (specific) joinReason(reason, detail) else null)
        c.close(reason)
        if (waitingForLink && info?.peerId == contact.id) end(reason, detail)
    }

    /** Overené spojenie s kontaktom. Ak už jedno existuje (obe strany sa pripájali naraz), nechá sa len jedno. */
    private fun establish(contact: Contact, c: Connection, dialedByMe: Boolean) {
        handshakes.remove(c)
        if (dialedByMe) dialing -= contact.id
        val old = links[contact.id]
        if (old != null) {
            val i = info
            val callOnOld = i != null && i.peerId == contact.id && !waitingForLink &&
                state != CallState.IDLE && state != CallState.ENDED
            val keepOld = when {
                callOnOld -> true
                old.dialedByMe == dialedByMe -> false // ten istý smer → novšie nahradí (možno mŕtve) staré
                else -> old.dialedByMe == (config.deviceId < contact.id) // vyhráva spojenie od menšieho id
            }
            if (keepOld) {
                c.close("duplicate")
                return
            }
            links.remove(contact.id)
            old.conn.close("replaced")
        }
        links[contact.id] = Link(contact, c, dialedByMe)
        nextDialAt.remove(contact.id)
        log.log('I', "link_up", mapOf("peer" to contact.id, "dialedByMe" to dialedByMe))
        val up = LinkStatus(true)
        if (status[contact.id] != up) {
            status[contact.id] = up
            notifyLinks()
        }
        val i = info
        if (waitingForLink && i != null && i.peerId == contact.id && state == CallState.CONNECTING) {
            waitingForLink = false
            c.send(Msg.Call(i.callId))
            armTimeout(timeouts.handshakeMs, "unreachable")
        }
    }

    private fun onClosed(c: Connection, reason: String) {
        synchronized(lock) {
            val hs = handshakes.remove(c)
            if (hs != null) {
                val contact = hs.contact
                if (hs.dialedByMe && contact != null) {
                    dialing -= contact.id
                    nextDialAt[contact.id] = System.currentTimeMillis() + timeouts.redialMs
                    if (contact.id !in links) setLinkDown(contact.id, null)
                    if (waitingForLink && info?.peerId == contact.id) end("unreachable")
                }
                return
            }
            val link = links.values.firstOrNull { it.conn === c } ?: return
            links.remove(link.contact.id)
            log.log('I', "link_down", mapOf("peer" to link.contact.id, "reason" to reason))
            setLinkDown(link.contact.id, null)
            val i = info
            if (i != null && i.peerId == link.contact.id && state != CallState.IDLE && state != CallState.ENDED) {
                end(if (state == CallState.CONNECTING) "unreachable" else "connection_lost")
            }
        }
    }

    // ------------------------------------------------------------------ hovor cez nadviazané spojenie

    private fun handleLinkMessage(link: Link, m: Msg) {
        val peer = link.contact
        val i = info
        // „cur“ = prebiehajúci hovor s týmto kontaktom (inak null)
        val cur = if (i != null && i.peerId == peer.id) i else null
        when (m) {
            is Msg.Call -> when {
                state == CallState.IDLE -> ring(link, m.callId)
                cur != null && cur.outgoing && state == CallState.CONNECTING && peer.id < config.deviceId -> {
                    // súbeh: obaja zavolali naraz → vyhráva hovor zariadenia s menším id; náš zahodíme
                    log.log('I', "call_glare", mapOf("mine" to cur.callId, "theirs" to m.callId))
                    waitingForLink = false
                    ring(link, m.callId)
                }
                else -> link.conn.send(Msg.Reject(m.callId, RejectReason.BUSY))
            }
            is Msg.Ringing -> if (cur != null && cur.outgoing && state == CallState.CONNECTING && m.callId == cur.callId) {
                setState(CallState.OUTGOING_RINGING, null)
                armTimeout(timeouts.ringMs + 5_000, RejectReason.TIMEOUT)
            }
            is Msg.Accept -> if (cur != null && state == CallState.OUTGOING_RINGING && m.callId == cur.callId) {
                cancelTimeout()
                setState(CallState.IN_CALL, null)
            }
            is Msg.Reject -> if (cur != null && m.callId != null && m.callId == cur.callId) {
                end(m.reason.ifEmpty { "rejected" }, m.detail)
            }
            is Msg.Hangup -> if (cur != null && m.callId == cur.callId) end("remote_hangup")
            is Msg.Offer -> if (cur != null && state == CallState.IN_CALL && m.callId == cur.callId) listener.onMedia(m)
            is Msg.Answer -> if (cur != null && state == CallState.IN_CALL && m.callId == cur.callId) listener.onMedia(m)
            is Msg.Ice -> if (cur != null && state == CallState.IN_CALL && m.callId == cur.callId) listener.onMedia(m)
            is Msg.Status -> if (cur != null && state == CallState.IN_CALL && m.callId == cur.callId) listener.onMedia(m)
            is Msg.Hello, Msg.Ping, Msg.Pong -> Unit
        }
    }

    private fun ring(link: Link, callId: String) {
        info = CallInfo(callId, link.contact.id, link.contact.label, outgoing = false)
        link.conn.send(Msg.Ringing(callId))
        setState(CallState.INCOMING_RINGING, null)
        armTimeout(timeouts.ringMs, RejectReason.TIMEOUT, notifyPeer = true)
    }

    // ------------------------------------------------------------------ pomocné

    private fun hello(contact: Contact) =
        Msg.Hello(PROTOCOL_VERSION, appVersion, config.deviceId, config.displayName, contact.key)

    /** null = v poriadku; inak (dôvod, detail). */
    private fun validateHello(h: Msg.Hello, expected: Contact?): Pair<String, String>? {
        if (h.protocol != PROTOCOL_VERSION) return RejectReason.VERSION to "protocol ${h.protocol} ≠ $PROTOCOL_VERSION"
        if (expected == null || expected.id != h.deviceId || expected.key != h.key) return RejectReason.UNKNOWN to h.deviceId
        if (h.appVersion != appVersion) return RejectReason.VERSION to "${h.appVersion} ≠ $appVersion"
        return null
    }

    private fun joinReason(reason: String, detail: String) = if (detail.isEmpty()) reason else "$reason: $detail"

    private fun setLinkDown(contactId: String, reason: String?) {
        val down = LinkStatus(false, reason)
        if (status[contactId] == down) return
        status[contactId] = down
        log.log('I', "link_status", mapOf("peer" to contactId, "up" to false, "reason" to reason))
        notifyLinks()
    }

    private fun notifyLinks() = listener.onLinks(HashMap(status))

    private fun setState(s: CallState, reason: String?) {
        state = s
        log.log('I', "call_state", mapOf("state" to s.name, "reason" to reason, "callId" to info?.callId, "peer" to info?.peerId))
        listener.onState(s, info, reason)
    }

    /** Koniec hovoru. Spojenie s kontaktom zostáva (ďalší hovor ho použije znova). */
    private fun end(reason: String, detail: String = "") {
        cancelTimeout()
        waitingForLink = false
        setState(CallState.ENDED, joinReason(reason, detail))
        info = null
        setState(CallState.IDLE, null)
    }

    private fun armTimeout(ms: Long, reason: String, notifyPeer: Boolean = false) {
        cancelTimeout()
        val gen = timeoutGen
        timeout = runCatching {
            timer.schedule(Runnable {
                synchronized(lock) {
                    if (gen != timeoutGen) return@Runnable
                    if (state == CallState.IDLE || state == CallState.ENDED || state == CallState.IN_CALL) return@Runnable
                    val i = info
                    if (notifyPeer && i != null) links[i.peerId]?.conn?.send(Msg.Reject(i.callId, reason))
                    if (state != CallState.IDLE && state != CallState.ENDED) end(reason)
                }
            }, ms, TimeUnit.MILLISECONDS)
        }.getOrNull()
    }

    private fun cancelTimeout() {
        timeoutGen++
        timeout?.cancel(false)
        timeout = null
    }

    companion object {
        private const val MAX_PENDING_HANDSHAKES = 16
    }
}
