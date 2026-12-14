package sk.videohovor.tv

import org.webrtc.VideoFrame

/**
 * Diagnostika snímok z kamery (pátranie po blikaní): pre každý snímok čas od predchádzajúceho,
 * pre každý 2. snímok priemerný jas (zmenšenina 32×18 cez GPU → I420, lacné).
 * Každé 2 s zaloguje súhrn: medzery medzi snímkami, jas, počet čiernych a skokov jasu.
 */
class FrameProbe(private val area: String = "PROBE") {
    private var lastNs = 0L
    private var count = 0
    private val intervals = ArrayList<Long>()
    private val lumas = ArrayList<Int>()
    private var windowStart = 0L
    private var black = 0
    private var jumps = 0
    private var lastLuma = -1

    fun onFrame(frame: VideoFrame) {
        val now = System.nanoTime()
        if (lastNs != 0L) intervals += (now - lastNs) / 1_000_000
        lastNs = now
        count++
        if (count % 2 == 0) {
            val luma = meanLuma(frame)
            if (luma >= 0) {
                lumas += luma
                if (luma <= 20) black++ // Y=16 = čierna (obmedzený rozsah)
                if (lastLuma >= 0 && kotlin.math.abs(luma - lastLuma) > 12) jumps++
                lastLuma = luma
            }
        }
        if (windowStart == 0L) windowStart = now
        if (now - windowStart >= 2_000_000_000L) {
            DiagLog.i(area, "frames", mapOf(
                "n" to intervals.size,
                "gapMin" to intervals.minOrNull(),
                "gapMax" to intervals.maxOrNull(),
                "gapsOver100" to intervals.count { it > 100 },
                "luma" to lumas.joinToString(","),
                "black" to black,
                "jumps" to jumps,
            ))
            intervals.clear(); lumas.clear(); black = 0; jumps = 0
            windowStart = now
        }
    }

    private fun meanLuma(frame: VideoFrame): Int = runCatching {
        val b = frame.buffer
        val small = b.cropAndScale(0, 0, b.width, b.height, 32, 18)
        val i420 = small.toI420()
        small.release()
        if (i420 == null) return -1
        val y = i420.dataY
        val stride = i420.strideY
        var sum = 0L
        for (row in 0 until 18) for (col in 0 until 32) sum += (y.get(row * stride + col).toInt() and 0xFF)
        i420.release()
        (sum / (32 * 18)).toInt()
    }.getOrDefault(-1)
}
