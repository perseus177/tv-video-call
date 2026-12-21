package sk.videohovor.tv.signaling

import org.json.JSONObject

/**
 * Signalizačný protokol (architektúra kap. 5): jedna správa = jeden riadok JSON.
 * Verzia protokolu sa porovnáva v HELLO (EXT6); v1 navyše vyžaduje rovnakú verziu appky (NFR7).
 */
const val PROTOCOL_VERSION = 1

sealed interface Msg {
    data class Hello(val protocol: Int, val appVersion: String, val deviceId: String, val name: String, val key: String) : Msg
    data class Call(val callId: String) : Msg
    data class Ringing(val callId: String) : Msg
    data class Accept(val callId: String) : Msg
    data class Reject(val callId: String?, val reason: String, val detail: String = "") : Msg
    data class Hangup(val callId: String, val reason: String = "user") : Msg
    data class Offer(val callId: String, val sdp: String) : Msg
    data class Answer(val callId: String, val sdp: String) : Msg
    data class Ice(val callId: String, val sdpMid: String?, val sdpMLineIndex: Int, val candidate: String) : Msg
    /** Stav vlastných zariadení počas hovoru — druhá strana ukáže, prečo nevidí / nepočuje. */
    data class Status(val callId: String, val cameraCovered: Boolean, val micMissing: Boolean) : Msg
    data object Ping : Msg
    data object Pong : Msg
}

/** Dôvody odmietnutia (Reject.reason) — zobrazia sa na TV v čitateľnej podobe. */
object RejectReason {
    const val VERSION = "version"      // iná verzia appky (NFR7)
    const val UNKNOWN = "unknown"      // neznáme zariadenie alebo zlý kľúč
    const val BUSY = "busy"            // druhá strana práve volá
    const val DECLINED = "declined"    // používateľ dal Odmietnuť
    const val TIMEOUT = "timeout"      // nikto neprijal
    const val PROTOCOL = "protocol"    // nečakaná správa
}

object Codec {
    fun encode(m: Msg): String {
        val o = JSONObject()
        when (m) {
            is Msg.Hello -> o.put("t", "hello").put("protocol", m.protocol).put("appVersion", m.appVersion)
                .put("deviceId", m.deviceId).put("name", m.name).put("key", m.key)
            is Msg.Call -> o.put("t", "call").put("callId", m.callId)
            is Msg.Ringing -> o.put("t", "ringing").put("callId", m.callId)
            is Msg.Accept -> o.put("t", "accept").put("callId", m.callId)
            is Msg.Reject -> o.put("t", "reject").put("callId", m.callId ?: JSONObject.NULL)
                .put("reason", m.reason).put("detail", m.detail)
            is Msg.Hangup -> o.put("t", "hangup").put("callId", m.callId).put("reason", m.reason)
            is Msg.Offer -> o.put("t", "offer").put("callId", m.callId).put("sdp", m.sdp)
            is Msg.Answer -> o.put("t", "answer").put("callId", m.callId).put("sdp", m.sdp)
            is Msg.Ice -> o.put("t", "ice").put("callId", m.callId).put("sdpMid", m.sdpMid ?: JSONObject.NULL)
                .put("sdpMLineIndex", m.sdpMLineIndex).put("candidate", m.candidate)
            is Msg.Status -> o.put("t", "status").put("callId", m.callId)
                .put("cameraCovered", m.cameraCovered).put("micMissing", m.micMissing)
            Msg.Ping -> o.put("t", "ping")
            Msg.Pong -> o.put("t", "pong")
        }
        return o.toString()
    }

    /** Neznáma alebo poškodená správa → IllegalArgumentException. */
    fun decode(line: String): Msg {
        val o = runCatching { JSONObject(line) }.getOrElse { throw IllegalArgumentException("nie je JSON") }
        fun s(k: String) = o.optString(k, "")
        fun sOrNull(k: String) = if (o.isNull(k) || !o.has(k)) null else o.getString(k)
        return when (o.optString("t")) {
            "hello" -> Msg.Hello(o.optInt("protocol", -1), s("appVersion"), s("deviceId"), s("name"), s("key"))
            "call" -> Msg.Call(s("callId"))
            "ringing" -> Msg.Ringing(s("callId"))
            "accept" -> Msg.Accept(s("callId"))
            "reject" -> Msg.Reject(sOrNull("callId"), s("reason"), s("detail"))
            "hangup" -> Msg.Hangup(s("callId"), o.optString("reason", "user"))
            "offer" -> Msg.Offer(s("callId"), s("sdp"))
            "answer" -> Msg.Answer(s("callId"), s("sdp"))
            "ice" -> Msg.Ice(s("callId"), sOrNull("sdpMid"), o.optInt("sdpMLineIndex", 0), s("candidate"))
            "status" -> Msg.Status(s("callId"), o.optBoolean("cameraCovered", false), o.optBoolean("micMissing", false))
            "ping" -> Msg.Ping
            "pong" -> Msg.Pong
            else -> throw IllegalArgumentException("neznámy typ správy: ${o.optString("t")}")
        }
    }
}
