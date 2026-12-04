package tv.own.owntv.core.ui.stage

import java.util.Locale

/**
 * The short outlined mark that says which playlist a row comes from ("GOLD"), and its colour as an
 * ARGB long (core has no Compose `Color`; each app wraps it once). Shared by the TV and the phone.
 */
data class PlaylistMark(
    val text: String,
    val argb: Long,
    /** glcn: the picture the user chose for the playlist, shown in place of the text when set. */
    val logoUrl: String? = null,
) {
    companion object {
        /**
         * The first four letters of the playlist's name, upper-case, after dropping a
         * leading "IPTV" or "TV" word and every separator — IPTV_GOLD → GOLD, Junior → JUNI, X → X. A
         * prefix only counts as a whole word, so "Tvoli" keeps its T; a name that is nothing but the
         * prefix keeps it.
         *
         * The colour comes from [Palette] by [index] (the playlist's position), so marks
         * stay distinct and never change while the playlists do not.
         */
        fun of(name: String, index: Int): PlaylistMark = PlaylistMark(textOf(name), Palette[Math.floorMod(index, Palette.size)])

        /**
         * glcn: the mark of playlist [id] — the user's own colour and tag text when set in Playlists
         * ([tv.own.owntv.core.repository.SourceGlcnPrefs]), else as [of].
         */
        fun forSource(id: Long, name: String, index: Int): PlaylistMark {
            val prefs = tv.own.owntv.core.repository.SourceGlcnPrefs
            val colour = prefs.markColour(id)?.let { Palette[Math.floorMod(it, Palette.size)] } ?: Palette[Math.floorMod(index, Palette.size)]
            return PlaylistMark(prefs.markText(id)?.take(MAX_TEXT)?.uppercase(Locale.ROOT) ?: textOf(name), colour, prefs.logo(id))
        }

        /** glcn: the colours a mark can take, for choosing one. */
        val colours: List<Long> get() = Palette

        /** glcn: the longest tag text. */
        const val MAX_TEXT = 6

        internal fun textOf(name: String): String {
            val words = name.split(Regex("[^\\p{L}\\p{N}]+")).filter { it.isNotEmpty() }
            val kept = words.dropWhile { it.equals("IPTV", ignoreCase = true) || it.equals("TV", ignoreCase = true) }
                .ifEmpty { words }
            val letters = kept.joinToString("").uppercase(Locale.ROOT)
            val end = if (letters.codePointCount(0, letters.length) <= 4) letters.length else letters.offsetByCodePoints(0, 4)
            return letters.substring(0, end)
        }

        /** The first three are the Stage palette's; the rest continue its spacing round the colour wheel. */
        private val Palette = listOf(
            0xFFE8B64AL,
            0xFF6FB0FFL,
            0xFFFF8A7AL,
            0xFF7BE3A4L,
            0xFFC792FFL,
            0xFF52DBC8L,
        )
    }
}
