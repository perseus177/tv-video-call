package sk.videohovor.tv.signaling

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import sk.videohovor.tv.config.AppConfig
import sk.videohovor.tv.config.Contact
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Simulácia dvoch (troch) TV na jednom počítači cez localhost.
 * Overuje trvalé spojenie medzi zariadeniami, stavový automat hovoru a pravidlá HELLO.
 *
 * Základná topológia ako v praxi: „ba“ (Obývačka) pozná adresu rodičov a pripája sa k nim;
 * „rodicia“ adresu Obývačky NEMAJÚ (len počúvajú) — a aj tak musia vedieť zavolať.
 */
class CallSignalingTest {

    private val KEY_AB = "kluc-ab-0123456789"
    private val KEY_CB = "kluc-cb-0123456789"
    private val fast = Timeouts(connectMs = 1_000, handshakeMs = 1_000, ringMs = 5_000, redialMs = 150, redialRejectedMs = 400)
    private val nodes = mutableListOf<Node>()

    /** Jedna „TV“: signalizácia + fronty udalostí na čakanie v teste. */
    inner class Node(
        val id: String, name: String, port: Int, contacts: List<Contact>,
        version: String = "1.0.0", timeouts: Timeouts = fast,
    ) : CallListener {
        val states = LinkedBlockingQueue<Pair<CallState, String?>>()
        val media = LinkedBlockingQueue<Msg>()
        @Volatile var links: Map<String, LinkStatus> = emptyMap()
        val sig = CallSignaling(AppConfig(id, name, port, contacts), version, SignalLog { _, _, _ -> }, this, timeouts)

        override fun onState(state: CallState, info: CallInfo?, reason: String?) { states.put(state to reason) }
        override fun onMedia(msg: Msg) { media.put(msg) }
        override fun onLinks(links: Map<String, LinkStatus>) { this.links = links }

        /** Počká na daný stav (preskočí medzistavy); vráti dôvod. */
        fun await(s: CallState, sec: Long = 5): String? {
            val deadline = System.currentTimeMillis() + sec * 1000
            while (true) {
                val left = deadline - System.currentTimeMillis()
                val e = states.poll(maxOf(left, 1), TimeUnit.MILLISECONDS)
                    ?: throw AssertionError("$id: nedočkal som sa stavu $s (stav ${sig.currentState})")
                if (e.first == s) return e.second
            }
        }

        fun awaitLink(contactId: String, up: Boolean = true, sec: Long = 5) =
            waitFor("$id: spojenie s $contactId up=$up (je ${links[contactId]})", sec) { links[contactId]?.up == up }

        fun awaitLinkReason(contactId: String, prefix: String, sec: Long = 5) =
            waitFor("$id: dôvod spojenia s $contactId začína „$prefix“ (je ${links[contactId]})", sec) {
                links[contactId]?.reason?.startsWith(prefix) == true
            }
    }

    private fun waitFor(what: String, sec: Long = 5, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + sec * 1000
        while (!cond()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("nedočkal som sa: $what")
            Thread.sleep(20)
        }
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private fun node(id: String, name: String, port: Int, contacts: List<Contact>,
                     version: String = "1.0.0", timeouts: Timeouts = fast) =
        Node(id, name, port, contacts, version, timeouts).also { it.sig.start(); nodes += it }

    @After
    fun tearDown() = nodes.forEach { it.sig.stop() }

    /** A pozná adresu B; B adresu A nemá (iba počúva), ak [bDialsToo] nie je true. */
    private fun pair(
        versionB: String = "1.0.0", keyBknowsA: String = KEY_AB,
        bDialsToo: Boolean = false, timeouts: Timeouts = fast,
    ): Pair<Node, Node> {
        val pa = freePort(); val pb = freePort()
        val a = node("ba", "Obývačka", pa, listOf(Contact("rodicia", "Rodičia", "127.0.0.1", pb, KEY_AB)), timeouts = timeouts)
        val b = node("rodicia", "Rodičia", pb,
            listOf(Contact("ba", "Obývačka", if (bDialsToo) "127.0.0.1" else "", pa, keyBknowsA)),
            version = versionB, timeouts = timeouts)
        return a to b
    }

    private fun linked(a: Node, b: Node) {
        a.awaitLink(b.id)
        b.awaitLink(a.id)
    }

    @Test
    fun hovor_oboma_smermi_cez_jedno_spojenie() {
        val (a, b) = pair()
        linked(a, b)

        // 1) Obývačka volá rodičom
        a.sig.call("rodicia")
        b.await(CallState.INCOMING_RINGING)
        a.await(CallState.OUTGOING_RINGING)
        assertEquals("Obývačka", b.sig.currentInfo!!.peerName)
        b.sig.accept()
        b.await(CallState.IN_CALL)
        a.await(CallState.IN_CALL)

        val callId = a.sig.currentInfo!!.callId
        a.sig.sendMedia(Msg.Offer(callId, "v=0 offer"))
        val got = b.media.poll(5, TimeUnit.SECONDS)
        assertTrue(got is Msg.Offer && got.sdp == "v=0 offer")
        b.sig.sendMedia(Msg.Answer(callId, "v=0 answer"))
        assertTrue(a.media.poll(5, TimeUnit.SECONDS) is Msg.Answer)

        a.sig.hangup()
        assertEquals("hangup", a.await(CallState.ENDED))
        assertEquals("remote_hangup", b.await(CallState.ENDED))
        a.await(CallState.IDLE); b.await(CallState.IDLE)
        assertTrue("spojenie musí hovor prežiť", a.links["rodicia"]!!.up && b.links["ba"]!!.up)

        // 2) rodičia volajú Obývačke — hoci jej adresu nemajú (ide to cez spojenie, ktoré nadviazala obývačka)
        b.sig.call("ba")
        a.await(CallState.INCOMING_RINGING)
        b.await(CallState.OUTGOING_RINGING)
        a.sig.accept()
        a.await(CallState.IN_CALL)
        b.await(CallState.IN_CALL)
        b.sig.hangup()
        assertEquals("remote_hangup", a.await(CallState.ENDED))
    }

    @Test
    fun odmietnuty_hovor() {
        val (a, b) = pair()
        linked(a, b)
        a.sig.call("rodicia")
        b.await(CallState.INCOMING_RINGING)
        b.sig.reject()
        assertEquals(RejectReason.DECLINED, a.await(CallState.ENDED))
        b.await(CallState.IDLE)
    }

    @Test
    fun zrusenie_pred_prijatim() {
        val (a, b) = pair()
        linked(a, b)
        a.sig.call("rodicia")
        b.await(CallState.INCOMING_RINGING)
        a.sig.hangup()
        assertEquals("remote_hangup", b.await(CallState.ENDED))
    }

    @Test
    fun ina_verzia_appky_spojenie_nevznikne_a_hovor_nezazvoni() {
        val (a, b) = pair(versionB = "1.0.1")
        a.awaitLinkReason("rodicia", RejectReason.VERSION)
        b.awaitLinkReason("ba", RejectReason.VERSION) // dôvod vidno aj na strane rodičov
        a.sig.call("rodicia")
        val reason = a.await(CallState.ENDED)
        assertTrue("dôvod: $reason", reason!!.startsWith(RejectReason.VERSION))
        assertTrue("u volaného nesmie zvoniť", b.states.none { it.first == CallState.INCOMING_RINGING })
        // ani opačným smerom
        b.sig.call("ba")
        assertTrue(b.await(CallState.ENDED)!!.startsWith(RejectReason.VERSION))
    }

    @Test
    fun zly_kluc_odmietnuty() {
        val (a, b) = pair(keyBknowsA = "iny-kluc-0123456789")
        a.awaitLinkReason("rodicia", RejectReason.UNKNOWN)
        a.sig.call("rodicia")
        val reason = a.await(CallState.ENDED)
        assertTrue("dôvod: $reason", reason!!.startsWith(RejectReason.UNKNOWN))
        assertTrue(b.states.none { it.first == CallState.INCOMING_RINGING })
        assertEquals(false, b.links["ba"]!!.up)
    }

    @Test
    fun obsadene_ked_uz_zvoni() {
        val pa = freePort(); val pb = freePort(); val pc = freePort()
        val a = node("ba", "Obývačka", pa, listOf(Contact("rodicia", "Rodičia", "127.0.0.1", pb, KEY_AB)))
        val b = node("rodicia", "Rodičia", pb, listOf(
            Contact("ba", "Obývačka", "", pa, KEY_AB),
            Contact("bratranec", "Bratranec", "", pc, KEY_CB),
        ))
        val c = node("bratranec", "Bratranec", pc, listOf(Contact("rodicia", "Rodičia", "127.0.0.1", pb, KEY_CB)))
        linked(a, b); linked(c, b)
        a.sig.call("rodicia")
        b.await(CallState.INCOMING_RINGING)
        c.sig.call("rodicia")
        assertEquals(RejectReason.BUSY, c.await(CallState.ENDED))
        assertEquals(CallState.INCOMING_RINGING, b.sig.currentState)
    }

    @Test
    fun nikto_neprijal_timeout() {
        val (a, b) = pair(timeouts = fast.copy(ringMs = 800))
        linked(a, b)
        a.sig.call("rodicia")
        b.await(CallState.INCOMING_RINGING)
        assertEquals(RejectReason.TIMEOUT, b.await(CallState.ENDED, 5))
        assertEquals(RejectReason.TIMEOUT, a.await(CallState.ENDED, 5))
    }

    @Test
    fun druha_strana_nedostupna() {
        val pa = freePort(); val dead = freePort()
        val a = node("ba", "Obývačka", pa, listOf(Contact("rodicia", "Rodičia", "127.0.0.1", dead, KEY_AB)))
        a.sig.call("rodicia")
        assertEquals("unreachable", a.await(CallState.ENDED))
        assertEquals(false, a.links["rodicia"]!!.up)
    }

    @Test
    fun strana_bez_adresy_a_bez_spojenia_hned_hlasi_nedostupnost() {
        val pb = freePort()
        val b = node("rodicia", "Rodičia", pb, listOf(Contact("ba", "Obývačka", "", freePort(), KEY_AB)))
        b.sig.call("ba")
        assertEquals("unreachable", b.await(CallState.ENDED, 2))
    }

    @Test
    fun vypadok_spojenia_pocas_hovoru() {
        val (a, b) = pair()
        linked(a, b)
        a.sig.call("rodicia")
        b.await(CallState.INCOMING_RINGING)
        b.sig.accept()
        a.await(CallState.IN_CALL)
        b.sig.stop() // TV rodičov „spadla“
        assertEquals("connection_lost", a.await(CallState.ENDED, 20))
        a.awaitLink("rodicia", up = false)
    }

    @Test
    fun spojenie_sa_obnovi_po_restarte_druhej_strany() {
        val pa = freePort(); val pb = freePort()
        val a = node("ba", "Obývačka", pa, listOf(Contact("rodicia", "Rodičia", "127.0.0.1", pb, KEY_AB)))
        val contactsB = listOf(Contact("ba", "Obývačka", "", pa, KEY_AB))
        val b1 = node("rodicia", "Rodičia", pb, contactsB)
        linked(a, b1)
        b1.sig.stop() // rodičia zavreli appku
        a.awaitLink("rodicia", up = false)
        val b2 = node("rodicia", "Rodičia", pb, contactsB) // …a znovu otvorili
        linked(a, b2)
        b2.sig.call("ba")
        a.await(CallState.INCOMING_RINGING)
    }

    @Test
    fun ked_sa_pripajaju_obe_strany_ostane_jedno_spojenie() {
        val (a, b) = pair(bDialsToo = true)
        linked(a, b)
        Thread.sleep(700) // nech dobehnú obe pripojenia a rozhodne sa, ktoré ostane
        linked(a, b)
        a.sig.call("rodicia")
        b.await(CallState.INCOMING_RINGING)
        b.sig.accept()
        a.await(CallState.IN_CALL)
        a.sig.hangup()
        b.await(CallState.IDLE)
        a.await(CallState.IDLE)
        b.sig.call("ba")
        a.await(CallState.INCOMING_RINGING)
    }

    @Test
    fun ked_obaja_zavolaju_naraz_vznikne_jeden_hovor() {
        val (a, b) = pair()
        linked(a, b)
        val go = CountDownLatch(1)
        val t1 = Thread { go.await(); a.sig.call("rodicia") }
        val t2 = Thread { go.await(); b.sig.call("ba") }
        t1.start(); t2.start(); go.countDown(); t1.join(); t2.join()

        val ringing = setOf(CallState.OUTGOING_RINGING, CallState.INCOMING_RINGING)
        waitFor("obe strany zvonia (a=${a.sig.currentState}, b=${b.sig.currentState})") {
            a.sig.currentState in ringing && b.sig.currentState in ringing
        }
        assertNotEquals("jedna volá, druhej zvoní", a.sig.currentState, b.sig.currentState)
        assertEquals(a.sig.currentInfo!!.callId, b.sig.currentInfo!!.callId)
        val callee = if (a.sig.currentState == CallState.INCOMING_RINGING) a else b
        callee.sig.accept()
        waitFor("obe strany v hovore") {
            a.sig.currentState == CallState.IN_CALL && b.sig.currentState == CallState.IN_CALL
        }
    }

    @Test
    fun sprava_zdrzana_v_polovici_sa_nestrati() {
        // Strata paketu na internete môže správu rozdeliť s pauzou > 1 s. Nesmie sa zahodiť.
        val received = LinkedBlockingQueue<Msg>()
        val log = SignalLog { _, _, _ -> }
        val server = SignalingServer(0, log) { s -> Connection(s, log, { _, m -> received.put(m) }, { _, _ -> }).start() }
        val port = server.start()
        try {
            Socket("127.0.0.1", port).use { s ->
                val msg = Msg.Offer("x", "v=0\r\n" + "a=dlhy-riadok ".repeat(300))
                val line = (Codec.encode(msg) + "\n").toByteArray(Charsets.UTF_8)
                val out = s.getOutputStream()
                out.write(line, 0, line.size / 2); out.flush()
                Thread.sleep(1_500)
                out.write(line, line.size / 2, line.size - line.size / 2); out.flush()
                assertEquals(msg, received.poll(3, TimeUnit.SECONDS))
            }
        } finally {
            server.stop()
        }
    }

    @Test
    fun codec_tam_a_spat() {
        val msgs = listOf(
            Msg.Hello(1, "1.0.0", "ba", "Obývačka", "k"), Msg.Call("x"), Msg.Ringing("x"), Msg.Accept("x"),
            Msg.Reject(null, "busy"), Msg.Reject("x", "version", "a ≠ b"), Msg.Hangup("x"),
            Msg.Offer("x", "v=0\r\na=1"), Msg.Answer("x", "v=0"), Msg.Ice("x", "0", 0, "candidate:1"),
            Msg.Ice("x", null, 1, "c"), Msg.Ping, Msg.Pong,
            Msg.Status("x", cameraCovered = true, micMissing = false),
        )
        msgs.forEach { assertEquals(it, Codec.decode(Codec.encode(it))) }
    }

    /**
     * Regresia v0.6.2 (2026-12-21): tlačidlo Volať volalo send() na hlavnom vlákne → Android
     * NetworkOnMainThreadException → „send_failed: null“, hovor skončil ako nedostupný.
     * send() teda nesmie zapisovať do socketu na vlákne volajúceho.
     */
    @Test
    fun `send nezapisuje do socketu na vlakne volajuceho`() {
        val writers = LinkedBlockingQueue<String>()
        val out = object : java.io.OutputStream() {
            override fun write(b: Int) { writers.offer(Thread.currentThread().name) }
            override fun write(b: ByteArray, off: Int, len: Int) { writers.offer(Thread.currentThread().name) }
        }
        val sock = object : Socket() { override fun getOutputStream() = out }
        val c = Connection(sock, SignalLog { _, _, _ -> }, { _, _ -> }, { _, _ -> })
        assertTrue(c.send(Msg.Call("x")))
        val writer = writers.poll(2, TimeUnit.SECONDS) ?: throw AssertionError("nič sa neodoslalo")
        assertNotEquals(Thread.currentThread().name, writer)
        c.close("test")
        assertTrue(!c.send(Msg.Call("y")))
    }

    /** Druhá strana zavrie spojenie skôr, než sa rozbehne → start() nesmie hodiť výnimku (zhodila by appku). */
    @Test
    fun `start na uz zatvorenom spojeni nehodi vynimku`() {
        ServerSocket(0).use { ss ->
            val sock = Socket("localhost", ss.localPort)
            val closed = LinkedBlockingQueue<String>()
            val c = Connection(sock, SignalLog { _, _, _ -> }, { _, _ -> }, { _, r -> closed.put(r) })
            c.close("test")
            c.start()
            assertEquals("test", closed.poll(2, TimeUnit.SECONDS))
        }
    }

    /** Cudzie pripojenia, ktoré hneď zavrú (skener portov), nesmú zastaviť prijímanie skutočných. */
    @Test
    fun `spojenia hned zatvorene druhou stranou neznefunkcnia pocuvanie`() {
        val port = freePort()
        val crashes = LinkedBlockingQueue<Throwable>()
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { _, e -> crashes.offer(e) }
        try {
            val r = node("rodicia", "Rodičia", port, listOf(Contact("ba", "Obývačka", key = KEY_AB)))
            repeat(300) {
                Socket("localhost", port).apply { if (it % 2 == 0) setSoLinger(true, 0) }.close()
            }
            node("ba", "Obývačka", freePort(), listOf(Contact("rodicia", "Rodičia", "localhost", port, KEY_AB)))
            r.awaitLink("ba", sec = 10)
            assertTrue("pád vlákna: ${crashes.peek()}", crashes.isEmpty())
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
    }
}
