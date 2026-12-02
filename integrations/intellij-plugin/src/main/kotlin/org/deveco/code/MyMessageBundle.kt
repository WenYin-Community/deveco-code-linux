package org.deveco.code

import com.intellij.DynamicBundle
import java.util.Locale

private const val BUNDLE = "messages.MyMessageBundle"
private const val CLOUD_LANGUAGE_EN = "en"
// The gateway spells Chinese `cn`, not the ISO code `zh`.
private const val CLOUD_LANGUAGE_CN = "cn"
private const val LOCALE_LANGUAGE_ZH = "zh"

object MyMessageBundle {

    private val instance = DynamicBundle(MyMessageBundle::class.java, BUNDLE)

    fun message(key: String, vararg params: Any?): String = instance.getMessage(key, *params)

    /**
     * Language tag the Huawei gateway accepts in its `lang` header. The engine
     * forwards it to every credit and inference request so cloud-authored messages
     * follow the IDE locale instead of the hard-coded English the backend used
     * before. The IDE locale is fixed for the process (IntelliJ needs a restart
     * to switch), so reading it per request is cheap and always consistent.
     */
    fun cloudLanguage(): String = cloudLanguage(DynamicBundle.getLocale())

    /**
     * Any Chinese locale variant maps to cn; everything else maps to en, matching the resource bundle
     * fallback. `Locale.forLanguageTag("cn")` reports language "cn" rather than ISO "zh", so accept both
     * spellings — the same rule the engine's normalizeLanguage applies to the TUI header.
     */
    internal fun cloudLanguage(locale: Locale): String =
        if (
            locale.language.equals(LOCALE_LANGUAGE_ZH, ignoreCase = true) ||
            locale.language.equals(CLOUD_LANGUAGE_CN, ignoreCase = true)
        ) {
            CLOUD_LANGUAGE_CN
        } else {
            CLOUD_LANGUAGE_EN
        }

    /** Exposed for tests: the IDE locale is process-fixed, so the JVM default cannot be used to switch it. */
    internal fun cloudLanguage(languageTag: String): String = cloudLanguage(Locale.forLanguageTag(languageTag))
}
