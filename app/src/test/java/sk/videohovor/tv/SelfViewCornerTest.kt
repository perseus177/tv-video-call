package sk.videohovor.tv

import org.junit.Assert.assertEquals
import org.junit.Test
import sk.videohovor.tv.SelfViewCorner.*
import sk.videohovor.tv.SelfViewCorner.Dir

class SelfViewCornerTest {
    @Test fun `sipky obidu vsetky styri rohy`() {
        assertEquals(BOTTOM_RIGHT, TOP_RIGHT.move(Dir.DOWN))
        assertEquals(BOTTOM_LEFT, BOTTOM_RIGHT.move(Dir.LEFT))
        assertEquals(TOP_LEFT, BOTTOM_LEFT.move(Dir.UP))
        assertEquals(TOP_RIGHT, TOP_LEFT.move(Dir.RIGHT))
    }

    @Test fun `sipka k okraju nic nemeni`() {
        assertEquals(TOP_RIGHT, TOP_RIGHT.move(Dir.RIGHT))
        assertEquals(TOP_RIGHT, TOP_RIGHT.move(Dir.UP))
        assertEquals(BOTTOM_LEFT, BOTTOM_LEFT.move(Dir.LEFT))
        assertEquals(BOTTOM_LEFT, BOTTOM_LEFT.move(Dir.DOWN))
    }

    @Test fun `neznama ulozena hodnota da predvoleny roh`() {
        assertEquals(TOP_RIGHT, SelfViewCorner.parse(null))
        assertEquals(TOP_RIGHT, SelfViewCorner.parse("nezmysel"))
        assertEquals(BOTTOM_LEFT, SelfViewCorner.parse("BOTTOM_LEFT"))
    }
}
