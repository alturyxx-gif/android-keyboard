package org.futo.inputmethod.latin.spellcheck

import android.content.Context
import android.graphics.Rect
import android.view.ContextThemeWrapper
import android.view.inputmethod.EditorInfo
import org.futo.inputmethod.keyboard.Keyboard
import org.futo.inputmethod.keyboard.KeyboardTheme
import org.futo.inputmethod.keyboard.internal.KeyboardLayoutElement
import org.futo.inputmethod.keyboard.internal.KeyboardLayoutKind
import org.futo.inputmethod.keyboard.internal.KeyboardLayoutPage
import org.futo.inputmethod.v2keyboard.KeyboardLayoutSetV2
import org.futo.inputmethod.v2keyboard.KeyboardLayoutSetV2Params
import org.futo.inputmethod.v2keyboard.LayoutManager
import org.futo.inputmethod.v2keyboard.RegularKeyboardSize
import org.futo.inputmethod.latin.xlm.grammar.RomanUrdu
import org.futo.inputmethod.latin.xlm.personal.PersonalisationStore
import java.util.Locale

/**
 * Keyboard layout used to rank spelling suggestions by which keys are next to each other
 * (FUTO's version of this was an unimplemented stub, so the spell checker never worked).
 */
object SpellCheckerKeyboard {
    private const val WIDTH = 480
    private const val HEIGHT = 301

    @JvmStatic
    fun create(context: Context, locale: Locale, layoutName: String): Keyboard? = try {
        LayoutManager.init(context)
        val themed = ContextThemeWrapper(context, KeyboardTheme.getKeyboardTheme(context).mStyleId)
        val set = KeyboardLayoutSetV2(
            themed,
            KeyboardLayoutSetV2Params(
                computedSize = RegularKeyboardSize(width = WIDTH, height = HEIGHT, padding = Rect()),
                keyboardLayoutSet = layoutName,
                locale = locale,
                editorInfo = EditorInfo(),
                numberRow = false,
                numberRowMode = 0,
                useLocalNumbers = false,
                arrowRow = false,
                alternativePeriodKey = false,
                bottomActionKey = null,
            )
        )
        set.getKeyboard(KeyboardLayoutElement(kind = KeyboardLayoutKind.Alphabet0, page = KeyboardLayoutPage.Base))
    } catch (e: Exception) {
        android.util.Log.e("SpellCheckerKeyboard", "Could not build a keyboard for $locale", e)
        null
    }
}

/**
 * Words that are correct for *you* even if the dictionary doesn't have them: Roman Urdu words
 * (built-in list and ones you've typed) and words you've typed and kept several times.
 */
object SpellCheckerPersonalWords {
    /** Times you must have kept an English word before it counts as correct */
    const val MIN_ENGLISH_COUNT = 3

    @JvmStatic
    fun isKnown(context: Context, word: String): Boolean {
        val w = word.trim().trim('\'')
        if (w.isEmpty()) return false
        if (RomanUrdu.isRomanUrduWord(w)) return true
        return try {
            PersonalisationStore.ensureLoaded(context)
            isKnownIn(w, { PersonalisationStore.urduVocab.knows(it) },
                { PersonalisationStore.memory.count(it) }, { PersonalisationStore.urduMemory.count(it) })
        } catch (e: Exception) {
            false
        }
    }

    /** Pure part (unit tested). */
    fun isKnownIn(word: String, urduKnows: (String) -> Boolean, englishCount: (String) -> Int,
                  urduCount: (String) -> Int): Boolean {
        val lower = word.lowercase()
        if (urduKnows(word) || urduKnows(lower)) return true
        if (maxOf(englishCount(word), englishCount(lower)) >= MIN_ENGLISH_COUNT) return true
        return maxOf(urduCount(word), urduCount(lower)) >= 2
    }
}
