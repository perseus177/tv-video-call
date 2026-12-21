package sk.videohovor.tv

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.util.Locale
import javax.xml.parsers.DocumentBuilderFactory

/** Preklady: rovnaké kľúče a rovnaké parametre vo všetkých jazykoch, platné formáty. */
class StringsTest {
    private fun load(dir: String): Map<String, String> {
        val nodes = DocumentBuilderFactory.newInstance().newDocumentBuilder()
            .parse(File("src/main/res/$dir/strings.xml")).getElementsByTagName("string")
        return (0 until nodes.length).associate {
            nodes.item(it).attributes.getNamedItem("name").nodeValue to nodes.item(it).textContent
        }
    }

    private val param = Regex("""%(\d+)\$(?:\.\d+)?([sdf])""")
    private fun params(s: String) = param.findAll(s).map { it.groupValues[1].toInt() to it.groupValues[2] }.toSortedSet(compareBy { it.first })

    private val en = load("values")
    private val sk = load("values-sk")

    @Test
    fun `oba jazyky maju rovnake kluce`() {
        assertTrue(en.size > 100)
        assertEquals(en.keys, sk.keys)
    }

    @Test
    fun `parametre sa zhoduju a formatovanie nespadne`() {
        for ((key, text) in en) {
            val p = params(text)
            assertEquals(key, p.toList(), params(sk.getValue(key)).toList())
            assertEquals(key, (1..p.size).toList(), p.map { it.first })
            if (p.isEmpty()) continue
            val args = p.map { (_, t) -> when (t) { "s" -> "x"; "d" -> 1L; else -> 1.5f } }.toTypedArray<Any>()
            for (t in listOf(text, sk.getValue(key))) String.format(Locale.ROOT, t, *args)
        }
    }
}
