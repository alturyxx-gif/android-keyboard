package org.futo.inputmethod.latin.tap

/**
 * The last few autocorrections, so tapping a corrected word later can offer what you
 * originally typed. In memory only (never saved), never from password or incognito fields.
 */
object RecentAutocorrections {
    const val KEEP = 50
    private data class Entry(val committed: String, val typed: String, val previous: String?)
    private val entries = ArrayDeque<Entry>()

    @Synchronized
    fun onAutocorrected(committed: String, typed: String, previous: String?) {
        if (committed.isBlank() || typed.isBlank() || committed.equals(typed, ignoreCase = true)) return
        entries.addLast(Entry(committed, typed, previous?.lowercase()))
        while (entries.size > KEEP) entries.removeFirst()
    }

    /** Backspace undid the last autocorrection: nothing to offer for it */
    @Synchronized
    fun onReverted() { entries.removeLastOrNull() }

    /**
     * What you originally typed for [word], if it was autocorrected recently (newest first;
     * when the previous word is known on both sides it must match).
     */
    @Synchronized
    fun originalFor(word: String, previous: String?): String? = entries.lastOrNull { e ->
        e.committed.equals(word, ignoreCase = true) &&
                (previous == null || e.previous == null || e.previous == previous.lowercase())
    }?.typed

    @Synchronized
    fun clear() = entries.clear()
}
