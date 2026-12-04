package com.example.voice

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import java.util.Locale

private val Context.lumenPrefs by preferencesDataStore(name = "lumen_prefs")

class LanguageDetector(private val context: Context) {

    companion object {
        val SUPPORTED_LANGS = listOf("fr-FR", "ar-MA", "en-US", "es-ES")
        private val KEY_VOICE_LANG = stringPreferencesKey("lumen_voice_lang")

        private val FR_WORDS = setOf(
            "le", "la", "les", "des", "est", "et", "je", "tu", "vous", "une", "un",
            "pour", "que", "pas", "dans", "avec", "ce", "qui", "sur", "au", "du",
            "mais", "ça", "c'est", "suis", "nous", "il", "elle", "ne", "bonjour", "salut"
        )
        private val EN_WORDS = setOf(
            "the", "and", "is", "are", "you", "i", "to", "of", "that", "it",
            "for", "with", "this", "what", "have", "not", "can", "your", "my", "in", "on", "be", "hello"
        )
        private val ES_WORDS = setOf(
            "el", "los", "las", "es", "y", "que", "de", "una", "para", "por",
            "con", "no", "en", "yo", "muy", "pero", "un", "se", "lo", "hola"
        )
    }

    @Volatile
    var voiceLang: String = defaultFromLocale()
        private set

    private var lowConfidenceCount = 0

    private fun defaultFromLocale(): String {
        val code = Locale.getDefault().language.lowercase()
        return SUPPORTED_LANGS.firstOrNull { it.startsWith(code) } ?: "fr-FR"
    }

    suspend fun loadSavedLang() {
        val saved = context.lumenPrefs.data.first()[KEY_VOICE_LANG]
        if (!saved.isNullOrBlank() && saved in SUPPORTED_LANGS) {
            voiceLang = saved
        }
    }

    suspend fun setVoiceLang(lang: String) {
        voiceLang = lang
        context.lumenPrefs.edit { prefs ->
            prefs[KEY_VOICE_LANG] = lang
        }
    }

    suspend fun rotateLang() {
        val idx = SUPPORTED_LANGS.indexOfFirst { it.take(2) == voiceLang.take(2) }
        val next = SUPPORTED_LANGS[(idx + 1).coerceAtLeast(0) % SUPPORTED_LANGS.size]
        setVoiceLang(next)
    }

    suspend fun learnLang(text: String): Boolean {
        val detected = detectLang(text)
        val target = SUPPORTED_LANGS.firstOrNull { it.take(2) == detected.take(2) }
        if (target != null && target.take(2) != voiceLang.take(2)) {
            setVoiceLang(target)
            return true
        }
        return false
    }

    suspend fun noteConfidence(confidence: Float) {
        if (confidence > 0f && confidence < 0.55f) {
            lowConfidenceCount++
            if (lowConfidenceCount >= 2) {
                rotateLang()
                lowConfidenceCount = 0
            }
        } else if (confidence >= 0.55f) {
            lowConfidenceCount = 0
        }
    }

    fun detectLang(text: String): String {
        val letters = text.filter { it.isLetter() }
        if (letters.isEmpty()) return voiceLang
        val arabicCount = letters.count { ch -> ch in '\u0600'..'\u06FF' }
        if (arabicCount.toFloat() / letters.length > 0.4f) {
            return "ar-SA"
        }
        val tokens = text.lowercase()
            .split(Regex("[^\\p{L}']+"))
            .filter { it.isNotBlank() }

        val fr = tokens.count { it in FR_WORDS }
        val en = tokens.count { it in EN_WORDS }
        val es = tokens.count { it in ES_WORDS }
        val best = maxOf(fr, en, es)
        if (best == 0) return voiceLang
        return when (best) {
            fr -> "fr-FR"
            en -> "en-US"
            else -> "es-ES"
        }
    }
}
