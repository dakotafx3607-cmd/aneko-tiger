package org.nqmgaming.aneko.core.service

import android.content.SharedPreferences

/**
 * Tiger patch: pet slots ("motion.skin.0", "motion.skin.1", ...) are no longer capped at 6,
 * so cleanup has to find every numbered slot key instead of looping to a fixed number.
 */
object PetSlots {
    private val SLOT_KEY = Regex("""^motion\.skin\.(\d+)$""")

    /** Removes every numbered slot key whose index is >= [fromIndex]. */
    fun clearFrom(editor: SharedPreferences.Editor, prefs: SharedPreferences, fromIndex: Int) {
        prefs.all.keys.forEach { key ->
            val index = SLOT_KEY.matchEntire(key)?.groupValues?.get(1)?.toIntOrNull()
            if (index != null && index >= fromIndex) editor.remove(key)
        }
    }

    /** Rewrites slot keys so slot i holds [packages][i], and clears any slots after them. */
    fun write(editor: SharedPreferences.Editor, prefs: SharedPreferences, packages: List<String>) {
        packages.forEachIndexed { index, pkg -> editor.putString("motion.skin.$index", pkg) }
        clearFrom(editor, prefs, packages.size)
    }
}
