package sk.videohovor.tv.call

/** Jedna položka štatistík WebRTC (oddelené od RTCStats, aby sa výpočty dali testovať bez Androidu). */
data class StatEntry(val id: String, val type: String, val members: Map<String, Any?>)

/**
 * Sieťové údaje hovoru do logu (NFR9): straty, kolísanie, dopočítaný zvuk, zamrznutia, odhad linky,
 * skutočne použitá cesta a súhrn celého hovoru. Volá sa z jedného (hlavného) vlákna.
 *
 * Počítadlá WebRTC sú od začiatku hovoru; [update] z nich robí hodnoty za posledný interval.
 */
class NetStats {
    private val last = HashMap<String, Double>()
    private var path: Map<String, Any?>? = null

    // súhrn
    private var ticks = 0
    private var rttSum = 0.0; private var rttN = 0; private var rttMax = 0.0
    private var availMin = Double.MAX_VALUE
    private var lossMaxA = 0.0; private var lossMaxV = 0.0; private var outLossMax = 0.0
    private var txSum = 0L; private var rxSum = 0L
    private var pathChanges = 0
    private val totals = LinkedHashMap<String, Any?>()

    /** [data] = hodnoty za interval; [newPath] = cesta, len ak sa od minula zmenila. */
    class Tick(val data: Map<String, Any?>, val newPath: Map<String, Any?>?)

    fun update(all: Collection<StatEntry>, txKbps: Long, rxKbps: Long): Tick {
        val byId = all.associateBy { it.id }
        fun rtp(type: String, kind: String) = all.firstOrNull { it.type == type && it.members["kind"] == kind }
        val aIn = rtp("inbound-rtp", "audio"); val vIn = rtp("inbound-rtp", "video")
        val vOut = rtp("outbound-rtp", "video")
        val aRemote = rtp("remote-inbound-rtp", "audio"); val vRemote = rtp("remote-inbound-rtp", "video")
        val pair = selectedPair(all)

        val aLoss = lossPct("a", aIn); val vLoss = lossPct("v", vIn)
        // zvuk, ktorý WebRTC dopočítal namiesto chýbajúceho (bez ticha) = „prehltnuté“ slabiky
        val conceal = delta("conc", num(aIn, "concealedSamples") - num(aIn, "silentConcealedSamples"))
        val samples = delta("samp", num(aIn, "totalSamplesReceived"))
        val concealPct = if (samples > 0) conceal * 100 / samples else 0.0
        val outLoss = maxOf(num(aRemote, "fractionLost"), num(vRemote, "fractionLost")) * 100
        val rtt = num(pair, "currentRoundTripTime") * 1000
        val avail = num(pair, "availableOutgoingBitrate") / 1000

        ticks++
        txSum += txKbps; rxSum += rxKbps
        if (rtt > 0) { rttSum += rtt; rttN++; rttMax = maxOf(rttMax, rtt) }
        if (avail > 0) availMin = minOf(availMin, avail)
        lossMaxA = maxOf(lossMaxA, aLoss); lossMaxV = maxOf(lossMaxV, vLoss); outLossMax = maxOf(outLossMax, outLoss)
        totals["aLost"] = num(aIn, "packetsLost").toLong()
        totals["aRecv"] = num(aIn, "packetsReceived").toLong()
        totals["vLost"] = num(vIn, "packetsLost").toLong()
        totals["vRecv"] = num(vIn, "packetsReceived").toLong()
        totals["concealPct"] = num(aIn, "totalSamplesReceived").let { t ->
            f1(if (t > 0) (num(aIn, "concealedSamples") - num(aIn, "silentConcealedSamples")) * 100 / t else 0.0)
        }
        totals["freezes"] = num(vIn, "freezeCount").toLong()
        totals["freezeS"] = f1(num(vIn, "totalFreezesDuration"))
        totals["dropped"] = num(vIn, "framesDropped").toLong()
        totals["limitS"] = vOut?.members?.get("qualityLimitationDurations")?.toString()

        val data = linkedMapOf<String, Any?>(
            "aLossPct" to f1(aLoss), "aJitterMs" to f1(num(aIn, "jitter") * 1000), "aConcealPct" to f1(concealPct),
            "vLossPct" to f1(vLoss), "vJitterMs" to f1(num(vIn, "jitter") * 1000),
            "nack" to delta("nack", num(vIn, "nackCount")).toLong(),
            "pli" to delta("pli", num(vIn, "pliCount")).toLong(),
            "freezes" to delta("frz", num(vIn, "freezeCount")).toLong(),
            "freezeMs" to (delta("frzD", num(vIn, "totalFreezesDuration")) * 1000).toLong(),
            // čo z nášho vysielania nedorazilo (hlási druhá strana)
            "outLossPct" to f1(outLoss),
            "outNack" to delta("onack", num(vOut, "nackCount")).toLong(),
            "outPli" to delta("opli", num(vOut, "pliCount")).toLong(),
            "availKbps" to avail.toLong(),
            "txCodec" to codec(byId, vOut), "rxCodec" to codec(byId, vIn),
        )

        val p = pair?.let { pathOf(byId, it) }
        val changed = p != null && p != path
        if (changed) {
            if (path != null) pathChanges++
            path = p
        }
        return Tick(data, if (changed) p else null)
    }

    /** Jeden riadok za celý hovor; null, ak hovor skončil skôr, než prišli štatistiky. */
    fun summary(): Map<String, Any?>? {
        if (ticks == 0) return null
        return linkedMapOf<String, Any?>(
            "txKbpsAvg" to txSum / ticks, "rxKbpsAvg" to rxSum / ticks,
            "rttMsAvg" to f1(if (rttN > 0) rttSum / rttN else 0.0), "rttMsMax" to f1(rttMax),
            "availKbpsMin" to if (availMin == Double.MAX_VALUE) null else availMin.toLong(),
            "aLossMaxPct" to f1(lossMaxA), "vLossMaxPct" to f1(lossMaxV), "outLossMaxPct" to f1(outLossMax),
            "pathChanges" to pathChanges,
        ) + totals + (path ?: emptyMap())
    }

    private fun delta(key: String, now: Double): Double {
        val d = now - (last[key] ?: 0.0)
        last[key] = now
        return d.coerceAtLeast(0.0) // packetsLost môže aj klesnúť (oneskorené pakety)
    }

    private fun lossPct(key: String, s: StatEntry?): Double {
        val lost = delta("$key.lost", num(s, "packetsLost"))
        val recv = delta("$key.recv", num(s, "packetsReceived"))
        return if (lost + recv > 0) lost * 100 / (lost + recv) else 0.0
    }

    private fun codec(byId: Map<String, StatEntry>, s: StatEntry?): String? =
        (byId[s?.members?.get("codecId") as? String]?.members?.get("mimeType") as? String)?.substringAfter("/")

    private fun pathOf(byId: Map<String, StatEntry>, pair: StatEntry): Map<String, Any?> {
        val l = byId[pair.members["localCandidateId"] as? String]?.members
        val r = byId[pair.members["remoteCandidateId"] as? String]?.members
        fun addr(m: Map<String, Any?>?) = m?.let { "${it["address"] ?: it["ip"] ?: "?"}:${it["port"] ?: "?"}" }
        return linkedMapOf(
            "local" to addr(l), "localType" to l?.get("candidateType"), "net" to l?.get("networkType"),
            "remote" to addr(r), "remoteType" to r?.get("candidateType"), "proto" to l?.get("protocol"),
        )
    }

    companion object {
        /** Pár, cez ktorý hovor naozaj ide (podľa transportu; nominovaných párov môže byť viac). */
        fun selectedPair(all: Collection<StatEntry>): StatEntry? {
            val id = all.firstOrNull { it.type == "transport" }?.members?.get("selectedCandidatePairId") as? String
            return all.firstOrNull { it.type == "candidate-pair" && it.id == id }
                ?: all.firstOrNull {
                    it.type == "candidate-pair" && it.members["state"] == "succeeded" && it.members["nominated"] == true
                }
        }

        private fun num(s: StatEntry?, k: String) = (s?.members?.get(k) as? Number)?.toDouble() ?: 0.0
        private fun f1(v: Double) = Math.round(v * 10) / 10.0
    }
}
