package sk.videohovor.tv.signaling

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sk.videohovor.tv.config.AppConfig
import sk.videohovor.tv.config.Contact
import java.net.ServerSocket
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/**
 * Simulácia dvoch (troch) TV na jednom počítači cez localhost.
 * Overuje stavový automat hovoru a pravidlá HELLO (kontakt, kľúč, verzia, obsadené).
 */
class CallSignalingTest {

    private val KEY_AB = "kluc-ab-0123456789"
    private val KEY_CB = "kluc-cb-0123456789"
    private val nodes = mutableListOf<Node>()

    /** Jedna „TV“: signalizácia + fronta udalostí na čakanie v teste. */
    inner class Node(
        val id: String, name: String, port: Int, contacts: List<Contact>,
        version: String = "1.0.0", timeouts: Timeouts = Timeouts(ringMs = 5_000),
    ) : CallListener {
        val states = LinkedBlockingQueue<Pair<CallState, String?>>()
        val media = LinkedBlockingQueue<Msg>()
        val sig = CallSignaling(
            AppConfig(id, name, port, contacts), version,
            SignalLog { _, _, _ -> }, this, timeouts,
        )

        override fun onState(state: CallState, info: CallInfo?, reason: String?) { states.put(state to reason) }
        override fun onMedia(msg: Msg) { media.put(msg) }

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
    }

    private fun freePort() = ServerSocket(0).use { it.localPort }

    private fun node(id: String, name: String, port: Int, contacts: List<Contact>,
                     version: String = "1.0.0", timeouts: Timeouts = Timeouts(ringMs = 5_000)) =
        Node(id, name, port, contacts, version, timeouts).also { it.sig.start(); nodes += it }

    @After
    fun tearDown() = nodes.forEach { it.sig.stop() }

    /** A (Obývačka) a B (rodičia) sa poznajú navzájom. */
    private fun pair(versionB: String = "1.0.0", keyBknowsA: String = KEY_AB, ringMs: Long = 5_000): Pair<Node, Node> {
        val pa = freePort(); val pb = freePort()
        val a = node("ba", "Obývačka", pa, listOf(Contact("rodicia", "Rodičia", "127.0.0.1", pb, KEY_AB)))
        val b = node("rodicia", "Rodičia", pb, listOf(Contact("ba", "Obývačka", "127.0.0.1", pa, keyBknowsA)),
            version = versionB, timeouts = Timeouts(ringMs = ringMs))
        return a to b
    }

    @Test
    fun hovor_prijaty_media_a_ukoncenie() {
        val (a, b) = pair()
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
        b.await(CallState.IDLE)
    }

    @Test
    fun odmietnuty_hovor() {
        val (a, b) = pair()
        a.sig.call("rodicia")
        b.await(CallState.INCOMING_RINGING)
        b.sig.reject()
        assertEquals(RejectReason.DECLINED, a.await(CallState.ENDED))
        b.await(CallState.IDLE)
    }

    @Test
    fun ina_verzia_appky_hovor_nezazvoni() {
        val (a, b) = pair(versionB = "1.0.1")
        a.sig.call("rodicia")
        val reason = a.await(CallState.ENDED)
        assertNotNull(reason)
        assertTrue("dôvod: $reason", reason!!.startsWith(RejectReason.VERSION))
        assertTrue("u volaného nesmie zvoniť", b.states.none { it.first == CallState.INCOMING_RINGING })
    }

    @Test
    fun zly_kluc_odmietnuty() {
        val (a, b) = pair(keyBknowsA = "iny-kluc-0123456789")
        a.sig.call("rodicia")
        val reason = a.await(CallState.ENDED)
        assertTrue("dôvod: $reason", reason!!.startsWith(RejectReason.UNKNOWN))
        assertTrue(b.states.none { it.first == CallState.INCOMING_RINGING })
    }

    @Test
    fun obsadene_busy_presne() {
        val pa = freePort(); val pb = freePort(); val pc = freePort()
        val a = node("ba", "Obývačka", pa, listOf(Contact("rodicia", "Rodičia", "127.0.0.1", pb, KEY_AB)))
        val b = node("rodicia", "Rodičia", pb, listOf(
            Contact("ba", "Obývačka", "127.0.0.1", pa, KEY_AB),
            Contact("bratranec", "Bratranec", "127.0.0.1", pc, KEY_CB),
        ))
        val c = node("bratranec", "Bratranec", pc, listOf(Contact("rodicia", "Rodičia", "127.0.0.1", pb, KEY_CB)))
        a.sig.call("rodicia")
        b.await(CallState.INCOMING_RINGING)
        c.sig.call("rodicia")
        assertEquals(RejectReason.BUSY, c.await(CallState.ENDED))
        assertEquals(CallState.INCOMING_RINGING, b.sig.currentState)
    }

    @Test
    fun nikto_neprijal_timeout() {
        val (a, b) = pair(ringMs = 1_000)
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
    }

    @Test
    fun vypadok_spojenia_pocas_hovoru() {
        val (a, b) = pair()
        a.sig.call("rodicia")
        b.await(CallState.INCOMING_RINGING)
        b.sig.accept()
        a.await(CallState.IN_CALL)
        b.sig.stop() // TV rodičov „spadla“
        assertEquals("connection_lost", a.await(CallState.ENDED, 20))
    }

    @Test
    fun codec_tam_a_spat() {
        val msgs = listOf(
            Msg.Hello(1, "1.0.0", "ba", "Obývačka", "k"), Msg.Call("x"), Msg.Ringing("x"), Msg.Accept("x"),
            Msg.Reject(null, "busy"), Msg.Reject("x", "version", "a ≠ b"), Msg.Hangup("x"),
            Msg.Offer("x", "v=0\r\na=1"), Msg.Answer("x", "v=0"), Msg.Ice("x", "0", 0, "candidate:1"),
            Msg.Ice("x", null, 1, "c"), Msg.Ping, Msg.Pong,
        )
        msgs.forEach { assertEquals(it, Codec.decode(Codec.encode(it))) }
    }
}
