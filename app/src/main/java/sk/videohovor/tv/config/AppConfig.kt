package sk.videohovor.tv.config

import org.json.JSONArray
import org.json.JSONObject

/** Kontakt, ktorému sa dá zavolať (EXT1 — kontakty z konfigurácie, nie z kódu). */
data class Contact(
    val id: String,
    /** Text tlačidla „Volať <label>“ (UI5). */
    val label: String,
    /** Adresa druhej strany (v1: tailnet IP/hostname). */
    val host: String,
    val port: Int = AppConfig.DEFAULT_PORT,
    /** Zdieľaný kľúč — druhá strana ho musí poslať v HELLO, inak sa hovor odmietne. */
    val key: String,
)

data class AppConfig(
    /** Identita tohto zariadenia (deviceId posiela v HELLO). */
    val deviceId: String,
    /** Ako sa toto zariadenie zobrazí druhej strane („Volá <displayName>“, UI7). */
    val displayName: String,
    /** Port, na ktorom appka čaká na hovory. */
    val listenPort: Int = DEFAULT_PORT,
    val contacts: List<Contact> = emptyList(),
) {
    fun contactById(id: String) = contacts.firstOrNull { it.id == id }

    fun toJson(): JSONObject = JSONObject().apply {
        put("deviceId", deviceId)
        put("displayName", displayName)
        put("listenPort", listenPort)
        put("contacts", JSONArray().apply {
            contacts.forEach { c ->
                put(JSONObject().apply {
                    put("id", c.id); put("label", c.label); put("host", c.host)
                    put("port", c.port); put("key", c.key)
                })
            }
        })
    }

    companion object {
        /** Neprázdna konfigurácia pred prvým nahratím: žiadne kontakty. */
        val EMPTY = AppConfig(deviceId = "unconfigured", displayName = "TV")

        /** Parsovanie s kontrolou — chyba = výnimka s čitateľnou správou (pre log a ADB výstup). */
        fun fromJson(text: String): AppConfig {
            val o = JSONObject(text)
            val deviceId = o.getString("deviceId").trim()
            require(deviceId.isNotEmpty()) { "deviceId je prázdne" }
            val contacts = o.optJSONArray("contacts") ?: JSONArray()
            val list = (0 until contacts.length()).map { i ->
                val c = contacts.getJSONObject(i)
                Contact(
                    id = c.getString("id").trim(),
                    label = c.getString("label").trim(),
                    host = c.getString("host").trim(),
                    port = c.optInt("port", DEFAULT_PORT),
                    key = c.getString("key"),
                ).also {
                    require(it.id.isNotEmpty() && it.label.isNotEmpty() && it.host.isNotEmpty()) { "kontakt $i: prázdne id/label/host" }
                    require(it.key.length >= 16) { "kontakt ${it.id}: kľúč musí mať aspoň 16 znakov" }
                    require(it.port in 1..65535) { "kontakt ${it.id}: neplatný port" }
                }
            }
            require(list.map { it.id }.toSet().size == list.size) { "duplicitné id kontaktov" }
            return AppConfig(
                deviceId = deviceId,
                displayName = o.optString("displayName", deviceId).trim(),
                listenPort = o.optInt("listenPort", DEFAULT_PORT),
                contacts = list,
            )
        }

        const val DEFAULT_PORT = 47100
    }
}
