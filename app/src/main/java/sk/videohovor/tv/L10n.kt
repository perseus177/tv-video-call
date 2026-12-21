package sk.videohovor.tv

import android.annotation.SuppressLint
import android.content.Context
import androidx.annotation.StringRes

/**
 * Texty pre používateľa: `res/values` = angličtina (predvolená), `res/values-sk` = slovenčina.
 * Jazyk sa riadi jazykom TV. Logy a výstupy pre ADB sa neprekladajú, sú vždy po anglicky.
 */
@SuppressLint("StaticFieldLeak") // aplikačný kontext, žije ako proces
object L10n {
    @Volatile private var ctx: Context? = null

    fun init(context: Context) { ctx = context.applicationContext }

    fun get(@StringRes id: Int, args: Array<out Any>): String {
        val c = ctx ?: return "" // JVM testy bez Androidu
        return if (args.isEmpty()) c.getString(id) else c.getString(id, *args)
    }
}

/** Preložený text aj mimo Compose (stavy kamery, dôvody konca hovoru). */
fun tr(@StringRes id: Int, vararg args: Any): String = L10n.get(id, args)
