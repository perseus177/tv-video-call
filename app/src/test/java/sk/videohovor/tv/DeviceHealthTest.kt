package sk.videohovor.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.nio.ByteBuffer

/** Zakrytá kamera: prahy jasu, hysterézia a časovanie (bez zariadenia). */
class DeviceHealthTest {

    @Before
    fun reset() = DeviceHealth.cameraStopped()

    private fun covered() = DeviceHealth.state.value.cameraCovered

    @Test
    fun `tma kratsia ako 3 s nie je zakrytie`() {
        DeviceHealth.onLuma(17, 0)
        DeviceHealth.onLuma(17, 2_900)
        assertFalse(covered())
    }

    @Test
    fun `cierny obraz 3 s je zakryta kamera a po rozsvieteni zmizne`() {
        DeviceHealth.onLuma(17, 0)
        DeviceHealth.onLuma(18, 3_000)
        assertTrue(covered())
        DeviceHealth.onLuma(25, 3_500)          // medzi prahmi → stále zakrytá
        assertTrue(covered())
        DeviceHealth.onLuma(60, 4_000)
        DeviceHealth.onLuma(60, 4_500)          // svetlo len 0,5 s → ešte nie
        assertTrue(covered())
        DeviceHealth.onLuma(60, 5_000)          // 1 s svetla → odkrytá
        assertFalse(covered())
    }

    @Test
    fun `prerusena tma sa pocita odznova`() {
        DeviceHealth.onLuma(17, 0)
        DeviceHealth.onLuma(40, 2_000)          // niekto prešiel pred kamerou / svetlo
        DeviceHealth.onLuma(17, 2_500)
        DeviceHealth.onLuma(17, 5_000)          // tma len 2,5 s od prerušenia
        assertFalse(covered())
        DeviceHealth.onLuma(17, 5_500)
        assertTrue(covered())
    }

    @Test
    fun `koniec snimok zrusi hlasenie`() {
        DeviceHealth.onLuma(17, 0)
        DeviceHealth.onLuma(17, 3_000)
        assertTrue(covered())
        DeviceHealth.cameraStopped()
        assertFalse(covered())
    }

    @Test
    fun `jas z roviny Y snimku NV21`() {
        val w = 64; val h = 36
        val buf = ByteBuffer.allocate(w * h * 3 / 2)
        for (i in 0 until w * h) buf.put(i, 200.toByte())   // Y = 200 (bajt so znamienkom!)
        for (i in w * h until w * h * 3 / 2) buf.put(i, 128.toByte())
        assertEquals(200, DeviceHealth.meanLuma(buf, w, h))
        assertEquals(-1, DeviceHealth.meanLuma(ByteBuffer.allocate(10), w, h))
    }
}
