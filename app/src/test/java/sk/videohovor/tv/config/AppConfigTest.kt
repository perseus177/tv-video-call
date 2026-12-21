package sk.videohovor.tv.config

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class AppConfigTest {
    private val key = "0123456789abcdef"

    @Test
    fun platna_konfiguracia_a_spat() {
        val cfg = AppConfig.fromJson("""
            {"deviceId":"ba","displayName":"Obývačka","listenPort":47100,
             "contacts":[{"id":"rodicia","label":"Rodičia","host":"192.168.1.50","key":"$key"}]}
        """)
        assertEquals("ba", cfg.deviceId)
        assertEquals("Rodičia", cfg.contacts.single().label)
        assertEquals(AppConfig.DEFAULT_PORT, cfg.contacts.single().port)
        assertEquals(cfg, AppConfig.fromJson(cfg.toJson().toString()))
    }

    @Test
    fun adresa_kontaktu_je_nepovinna() {
        val cfg = AppConfig.fromJson("""{"deviceId":"rodicia","contacts":[{"id":"ba","label":"Obývačka","key":"$key"}]}""")
        assertEquals("", cfg.contacts.single().host)
        assertEquals("rodicia", cfg.displayName)
    }

    private fun rejects(json: String, expect: String) {
        val e = runCatching { AppConfig.fromJson(json) }.exceptionOrNull()
        assertTrue("očakávaná chyba „$expect“, je: $e", e != null && (e.message ?: "").contains(expect))
    }

    @Test
    fun kratky_kluc_sa_odmietne() =
        rejects("""{"deviceId":"ba","contacts":[{"id":"x","label":"X","key":"kratky"}]}""", "key must")

    @Test
    fun duplicitne_kontakty_sa_odmietnu() =
        rejects("""{"deviceId":"ba","contacts":[{"id":"x","label":"X","key":"$key"},{"id":"x","label":"Y","key":"$key"}]}""", "duplicate")

    @Test
    fun kontakt_s_vlastnym_id_sa_odmietne() =
        rejects("""{"deviceId":"ba","contacts":[{"id":"ba","label":"Ja","key":"$key"}]}""", "the same")
}
