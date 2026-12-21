package sk.videohovor.tv

import android.content.Context

/** Roh, v ktorom je počas hovoru malý vlastný obraz. Mení sa šípkami a pamätá sa pre ďalšie hovory. */
enum class SelfViewCorner(val right: Boolean, val bottom: Boolean) {
    TOP_LEFT(false, false), TOP_RIGHT(true, false), BOTTOM_LEFT(false, true), BOTTOM_RIGHT(true, true);

    enum class Dir { LEFT, RIGHT, UP, DOWN }

    /** Posun smerom k okraju, pri ktorom už obraz je, nič nemení. */
    fun move(d: Dir): SelfViewCorner = when (d) {
        Dir.LEFT -> of(false, bottom)
        Dir.RIGHT -> of(true, bottom)
        Dir.UP -> of(right, false)
        Dir.DOWN -> of(right, true)
    }

    companion object {
        val DEFAULT = TOP_RIGHT
        private const val PREFS = "ui"
        private const val KEY = "self_view_corner"

        fun of(right: Boolean, bottom: Boolean) = entries.first { it.right == right && it.bottom == bottom }

        /** Neznáma alebo chýbajúca hodnota → predvolený roh. */
        fun parse(name: String?) = entries.firstOrNull { it.name == name } ?: DEFAULT

        fun load(c: Context) = parse(c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null))

        fun save(c: Context, v: SelfViewCorner) =
            c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, v.name).apply()
    }
}
