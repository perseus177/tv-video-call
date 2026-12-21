package sk.videohovor.tv.call

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import sk.videohovor.tv.NetMonitor

class NetStatsTest {
    private fun audio(lost: Int, recv: Long, conc: Long = 0, silent: Long = 0, samples: Long = 0) =
        StatEntry("AI", "inbound-rtp", mapOf("kind" to "audio", "packetsLost" to lost, "packetsReceived" to recv,
            "concealedSamples" to conc, "silentConcealedSamples" to silent, "totalSamplesReceived" to samples))

    private fun path(pairId: String) = listOf(
        StatEntry("T", "transport", mapOf("selectedCandidatePairId" to pairId)),
        StatEntry("P1", "candidate-pair", mapOf("state" to "succeeded", "nominated" to true,
            "localCandidateId" to "L1", "remoteCandidateId" to "R", "currentRoundTripTime" to 0.010)),
        StatEntry("P2", "candidate-pair", mapOf("state" to "succeeded", "nominated" to true,
            "localCandidateId" to "L2", "remoteCandidateId" to "R", "currentRoundTripTime" to 0.030,
            "availableOutgoingBitrate" to 5_000_000.0)),
        StatEntry("L1", "local-candidate", mapOf("address" to "192.168.0.10", "port" to 1, "candidateType" to "host")),
        StatEntry("L2", "local-candidate", mapOf("address" to "100.64.0.10", "port" to 2, "candidateType" to "host")),
        StatEntry("R", "remote-candidate", mapOf("address" to "192.168.1.20", "port" to 3, "candidateType" to "host")),
    )

    @Test fun `straty su za interval, nie od zaciatku`() {
        val n = NetStats()
        assertEquals(10.0, n.update(listOf(audio(10, 90)), 0, 0).data["aLossPct"])
        assertEquals(0.0, n.update(listOf(audio(10, 190)), 0, 0).data["aLossPct"])
        assertEquals(0.0, n.update(listOf(audio(8, 290)), 0, 0).data["aLossPct"]) // oneskorené pakety dorazili
        assertEquals(10.0, n.summary()!!["aLossMaxPct"])
        assertEquals(8L, n.summary()!!["aLost"])
    }

    @Test fun `dopocitany zvuk bez ticha`() {
        val d = NetStats().update(listOf(audio(0, 1, conc = 3000, silent = 1000, samples = 10000)), 0, 0).data
        assertEquals(20.0, d["aConcealPct"])
    }

    @Test fun `cesta sa hlasi podla transportu a len pri zmene`() {
        val n = NetStats()
        val t = n.update(path("P2"), 100, 200)
        assertEquals("100.64.0.10:2", t.newPath!!["local"])
        assertEquals("192.168.1.20:3", t.newPath!!["remote"])
        assertEquals(5000L, t.data["availKbps"])
        assertNull(n.update(path("P2"), 300, 200).newPath)
        assertNotNull(n.update(path("P1"), 200, 200).newPath)
        val s = n.summary()!!
        assertEquals(1, s["pathChanges"])
        assertEquals(200L, s["txKbpsAvg"])
        assertEquals(30.0, s["rttMsMax"])
    }

    @Test fun `bez statistik ziadny suhrn a prazdne statistiky nepadnu`() {
        val n = NetStats()
        assertNull(n.summary())
        n.update(emptyList(), 0, 0)
        assertNotNull(n.summary())
    }

    @Test fun `rozsah adries tailscale`() {
        fun ip(a: Int, b: Int) = byteArrayOf(a.toByte(), b.toByte(), 1, 1)
        assertTrue(NetMonitor.isTailscale(ip(100, 92)))
        assertTrue(NetMonitor.isTailscale(ip(100, 127)))
        assertFalse(NetMonitor.isTailscale(ip(100, 128)))
        assertFalse(NetMonitor.isTailscale(ip(100, 63)))
        assertFalse(NetMonitor.isTailscale(ip(192, 168)))
    }
}
