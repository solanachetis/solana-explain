package io.github.solanachetis.explain

import io.github.solanachetis.explain.guard.GuardTexts

/** The languages the library ships with. For another one, pass your own [GuardTexts] (see [GuardTexts.of]). */
public enum class Language {
    EN, FR;

    public val texts: GuardTexts get() = if (this == FR) GuardTexts.FR else GuardTexts.EN

    public companion object {
        /** [FR] for a French language tag ("fr", "fr-FR"…), [EN] for anything else. */
        public fun fromTag(languageTag: String): Language =
            if (languageTag.substringBefore('-').substringBefore('_').equals("fr", ignoreCase = true)) FR else EN
    }
}
