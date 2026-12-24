package com.paperreader.kindle.parser

import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class LookupResult(
    val query: String,
    val definition: String,
    val translation: String
)

object DictionaryClient {

    fun lookupWordOrPhrase(rawQuery: String): LookupResult {
        val clean = rawQuery.trim()
        if (clean.isEmpty()) return LookupResult("", "", "")

        val isSingleWord = !clean.contains(' ') && clean.length <= 40
        var tdkDef = ""
        var enDef = ""

        if (isSingleWord) {
            val lowerTr = normalizeForTurkish(clean)
            tdkDef = fetchTdkDefinition(lowerTr)
            if (tdkDef.isBlank()) {
                enDef = fetchEnglishDefinition(normalizeForEnglish(clean))
            }
        }

        // If TDK found a Turkish definition, translate TR -> EN; otherwise EN -> TR
        val langPair = if (tdkDef.isNotBlank()) "tr|en" else "en|tr"
        val translation = fetchTranslation(clean.take(350), langPair)

        val finalDef = when {
            tdkDef.isNotBlank() -> "[TDK Türkçe Sözlük]\n$tdkDef"
            enDef.isNotBlank() -> "[English Dictionary]\n$enDef"
            else -> ""
        }

        return LookupResult(
            query = clean,
            definition = finalDef,
            translation = translation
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
