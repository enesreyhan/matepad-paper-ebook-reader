package com.paperreader.kindle.parser

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class LookupResult(
    val query: String,
    val definition: String,
    val translation: String,
    val langPair: String = "en|tr"
)

object DictionaryClient {

    private val TURKISH_CHAR_REGEX = Regex("[çğıöşüÇĞİÖŞÜ]")
    private val TURKISH_COMMON_WORDS = setOf(
        "ve", "bir", "bu", "da", "de", "ile", "için", "gibi", "daha", "çok",
        "ama", "fakat", "veya", "ya", "ne", "kim", "nasıl", "neden", "çünkü",
        "olarak", "kadar", "sonra", "önce", "olan", "oldu", "var", "yok", "ben",
        "sen", "biz", "siz", "onlar", "değil", "mı", "mi", "mu", "mü", "ise", "her"
    )
    private val ENGLISH_COMMON_WORDS = setOf(
        "the", "and", "of", "to", "in", "is", "it", "for", "on", "with", "that",
        "this", "are", "was", "were", "be", "have", "has", "had", "not", "but",
        "or", "from", "at", "by", "as", "an", "you", "we", "they", "he", "she"
    )

    internal fun detectLikelyLanguage(text: String): String {
        val clean = text.trim()
        if (clean.isEmpty()) return "unknown"
        if (TURKISH_CHAR_REGEX.containsMatchIn(clean)) return "tr"
        val tokens = clean.lowercase(java.util.Locale.ROOT)
            .split(Regex("[^a-zA-Z]+"))
            .filter { it.isNotEmpty() }
        var trHits = 0
        var enHits = 0
        for (tok in tokens) {
            if (tok in TURKISH_COMMON_WORDS) trHits++
            if (tok in ENGLISH_COMMON_WORDS) enHits++
        }
        return when {
            trHits > enHits -> "tr"
            enHits > trHits -> "en"
            else -> "unknown"
        }
    }

    fun lookupWordOrPhrase(rawQuery: String, preferredLangPair: String? = null): LookupResult {
        val clean = rawQuery.trim()
        if (clean.isEmpty()) return LookupResult("", "", "", preferredLangPair ?: "en|tr")

        val isSingleWord = !clean.contains(' ') && clean.length <= 40
        val detected = detectLikelyLanguage(clean)
        var tdkDef = ""
        var enDef = ""

        if (isSingleWord) {
            when (preferredLangPair) {
                "tr|en" -> {
                    tdkDef = fetchTdkDefinition(normalizeForTurkish(clean))
                }
                "en|tr" -> {
                    enDef = fetchEnglishDefinition(normalizeForEnglish(clean))
                }
                else -> {
                    if (detected != "en") {
                        tdkDef = fetchTdkDefinition(normalizeForTurkish(clean))
                    }
                    if (tdkDef.isBlank()) {
                        enDef = fetchEnglishDefinition(normalizeForEnglish(clean))
                    }
                }
            }
        }

        val langPair = preferredLangPair ?: when {
            tdkDef.isNotBlank() -> "tr|en"
            enDef.isNotBlank() -> "en|tr"
            detected == "tr" -> "tr|en"
            else -> "en|tr"
        }
        val translation = fetchTranslation(clean.take(350), langPair)

        val finalDef = when {
            tdkDef.isNotBlank() -> "[TDK Türkçe Sözlük]\n$tdkDef"
            enDef.isNotBlank() -> "[English Dictionary]\n$enDef"
            else -> ""
        }

        return LookupResult(
            query = clean,
            definition = finalDef,
            translation = translation,
            langPair = langPair
        )
    }

    internal fun normalizeForTurkish(word: String): String =
        word.trim()
            .lowercase(java.util.Locale("tr", "TR"))
            .trim('.', ',', ';', ':', '!', '?', '"', '\'', '“', '”', '(', ')')

    internal fun normalizeForEnglish(word: String): String =
        word.trim()
            .lowercase(java.util.Locale.ROOT)
            .trim('.', ',', ';', ':', '!', '?', '"', '\'', '“', '”', '(', ')')

    internal fun parseTdkJson(jsonText: String): String {
        return try {
            if (!jsonText.trimStart().startsWith("[")) return ""
            val arr = JSONArray(jsonText)
            if (arr.length() == 0) return ""
            val first = arr.getJSONObject(0)
            val meanings = first.optJSONArray("anlamlarListe") ?: return ""
            val lines = mutableListOf<String>()
            for (i in 0 until minOf(meanings.length(), 4)) {
                val m = meanings.getJSONObject(i)
                val anlam = m.optString("anlam", "").trim()
                if (anlam.isNotBlank()) {
                    lines.add("${i + 1}. $anlam")
                }
            }
            lines.joinToString("\n")
        } catch (_: Exception) {
            ""
        }
    }

    internal fun parseEnglishDictJson(jsonText: String): String {
        return try {
            if (!jsonText.trimStart().startsWith("[")) return ""
            val arr = JSONArray(jsonText)
            if (arr.length() == 0) return ""
            val first = arr.getJSONObject(0)
            val phonetic = first.optString("phonetic", "")
            val meanings = first.optJSONArray("meanings") ?: return ""
            val lines = mutableListOf<String>()
            if (phonetic.isNotBlank()) lines.add("Okunuş: $phonetic")
            for (i in 0 until minOf(meanings.length(), 3)) {
                val m = meanings.getJSONObject(i)
                val pos = m.optString("partOfSpeech", "")
                val defs = m.optJSONArray("definitions") ?: continue
                if (defs.length() > 0) {
                    val d = defs.getJSONObject(0).optString("definition", "")
                    if (d.isNotBlank()) {
                        lines.add("• ($pos) $d")
                    }
                }
            }
            lines.joinToString("\n")
        } catch (_: Exception) {
            ""
        }
    }

    private fun fetchTdkDefinition(word: String): String {
        return try {
            val url = "https://sozluk.gov.tr/gts?ara=${URLEncoder.encode(word, "UTF-8")}"
            val text = httpGet(url) ?: return ""
            parseTdkJson(text)
        } catch (_: Exception) {
            ""
        }
    }

    private fun fetchEnglishDefinition(word: String): String {
        return try {
            val url = "https://api.dictionaryapi.dev/api/v2/entries/en/${URLEncoder.encode(word, "UTF-8")}"
            val text = httpGet(url) ?: return ""
            parseEnglishDictJson(text)
        } catch (_: Exception) {
            ""
        }
    }

    private fun fetchTranslation(text: String, langPair: String): String {
        return try {
            val q = URLEncoder.encode(text, "UTF-8")
            val lp = URLEncoder.encode(langPair, "UTF-8")
            val resp = httpGet("https://api.mymemory.translated.net/get?q=$q&langpair=$lp") ?: return ""
            val obj = JSONObject(resp)
            obj.optJSONObject("responseData")?.optString("translatedText", "")?.trim().orEmpty()
        } catch (_: Exception) {
            ""
        }
    }

    private fun httpGet(urlStr: String): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 7_000
            readTimeout = 7_000
            setRequestProperty("User-Agent", "PaperReader/1.0")
        }
        return try {
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }
}
