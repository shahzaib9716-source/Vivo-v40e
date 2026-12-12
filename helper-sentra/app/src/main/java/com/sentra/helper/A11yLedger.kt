package com.sentra.helper

/**
 * Pure merge logic for the flat, colon-separated Settings.Secure ledgers
 * (ENABLED_ACCESSIBILITY_SERVICES / ENABLED_NOTIFICATION_LISTENERS).
 *
 * The classic helper bug — and the reason naive "fixers" break people's phones — is *replacing*
 * the set with only our own component and therefore silently switching off the user's TalkBack,
 * Bitwarden, password manager or password autofill service. Everything here is written to be
 * idempotent, case-insensitively deduplicated and non-destructive.
 *
 * No Android imports on purpose: this file is covered by plain JVM unit tests.
 */
object A11yLedger {

    const val SEP = ':'

    /** Split a stored flat value ("a/b:c/d") into trimmed, non-empty entries. */
    fun split(flat: String?): List<String> =
        flat.orEmpty().split(SEP).map { it.trim() }.filter { it.isNotEmpty() }

    /**
     * Merge [current] + [keep] + [target] preserving first-seen casing, de-duplicating
     * case-insensitively and returning the joined flat string.
     *
     * @param current parsed entries already present in Settings.Secure
     * @param extra   entries observed elsewhere (e.g. AccessibilityManager's live list) that
     *                must not be dropped
     * @param target  the component we are defending — always ends up present exactly once
     */
    fun merge(current: List<String>?, extra: List<String>?, target: String?): String {
        val seen = LinkedHashMap<String, String>()
        fun put(value: String?) {
            val v = value?.trim().orEmpty()
            if (v.isEmpty()) return
            val key = v.lowercase()
            if (!seen.containsKey(key)) seen[key] = v
        }
        current?.forEach(::put)
        extra?.forEach(::put)
        put(target)
        return seen.values.joinToString(SEP.toString())
    }

    /** Convenience: merge straight from the raw stored flat value. */
    fun mergeFlat(currentFlat: String?, extra: List<String>?, target: String): String =
        merge(split(currentFlat), extra, target)

    /**
     * True when (case-insensitively) [target] is already inside [currentFlat] as a whole entry —
     * plain `contains` is wrong because "a.b.Accessibility" is a substring of
     * "a.b.AccessibilityExtra/…".
     */
    fun contains(currentFlat: String?, target: String): Boolean {
        val t = target.trim().lowercase()
        if (t.isEmpty()) return false
        return split(currentFlat).any { it.lowercase() == t }
    }
}