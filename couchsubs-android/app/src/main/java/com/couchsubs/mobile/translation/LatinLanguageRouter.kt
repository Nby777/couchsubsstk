// SPDX-License-Identifier: AGPL-3.0-only
package com.couchsubs.mobile.translation

import com.couchsubs.mobile.core.TextTranslator
import com.google.android.gms.tasks.Tasks
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import java.util.concurrent.TimeUnit

/**
 * Oyun dili "Otomatik" iken her uzun cümlenin dilini ML Kit dil tanıyıcıyla (cihazda) bulur: Almanca, Fransızca ve İspanyolca
 * cümleler o dilden çevrilir, Türkçe cümle olduğu gibi geçer, gerisi İngilizce çevirmene gider. Kısa cümlede (20 karakterden
 * az) ya da tanıyıcı emin değilse İngilizce sayılır. Yardımcı modeller ilk kullanımda indirilir; inmezse cümle çevrilmez.
 */
class LatinLanguageRouter(
    private val base: TextTranslator,
    private val other: (String) -> TextTranslator?,
) : TextTranslator by base {
    private val identifier = LanguageIdentification.getClient(
        LanguageIdentificationOptions.Builder().setConfidenceThreshold(0.8f).build())
    private val translators = HashMap<String, TextTranslator?>()

    private fun detect(text: String): String? {
        val sample = text.trim()
        if (sample.length < MIN_LENGTH) return null
        val code = runCatching { Tasks.await(identifier.identifyLanguage(sample), 2, TimeUnit.SECONDS) }.getOrNull() ?: return null
        return if (code in SUPPORTED) code else null
    }

    override fun translate(text: String): String {
        val language = detect(text) ?: return base.translate(text)
        if (language == "tr") return text
        val translator = synchronized(translators) { translators.getOrPut(language) { runCatching { other(language) }.getOrNull() } }
            ?: return text
        return runCatching { translator.translate(text) }.getOrDefault(text)
    }

    override fun translateAll(texts: List<String>): List<String> = texts.map(::translate)

    companion object {
        private const val MIN_LENGTH = 20
        private val SUPPORTED = setOf("de", "fr", "es", "tr")

        /** [enabled] değilse (oyun dili Japonca ya da Çince) çevirmen olduğu gibi kalır. */
        fun wrap(base: TextTranslator, enabled: Boolean, other: (String) -> TextTranslator?): TextTranslator =
            if (enabled) LatinLanguageRouter(base, other) else base
    }
}
