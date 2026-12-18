package com.example.agent

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URI
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class LearnedCodeEntry(
    val normalizedUrl: String,
    val codeHash: String,
    val language: String,
    val title: String,
    val dayKey: String,
    val learnedAtMs: Long
)

/**
 * Persistent registry of every code sample and URL JARVIS has already learned.
 * Guarantees deduplication across restarts via normalized URL + short SHA-256 code hash,
 * and drives multi-language rotation (never repeating HTML or the same code twice).
 */
class LearnedCodeRegistry(
    private val storageFile: File
) {
    constructor(context: Context) : this(
        File(context.applicationContext.filesDir, FILE_NAME)
    )

    private val lock = Any()
    private val entries = mutableListOf<LearnedCodeEntry>()
    private val learnedUrls = mutableSetOf<String>()
    private val learnedHashes = mutableSetOf<String>()
    private val topicOffsets = mutableMapOf<String, Int>()
    private val pageOffsets = mutableMapOf<String, Int>()
    private val dailyCounts = mutableMapOf<String, Int>()
    private var rotationCursor: Int = 0

    init {
        loadFromDisk()
    }

    fun isUrlLearned(rawUrl: String): Boolean = synchronized(lock) {
        val norm = normalizeUrl(rawUrl)
        norm.isNotBlank() && norm in learnedUrls
    }

    fun isAlreadyLearned(
        rawUrl: String,
        codeSnippet: String,
        fallbackText: String = ""
    ): Boolean = synchronized(lock) {
        val normUrl = normalizeUrl(rawUrl)
        if (normUrl.isNotBlank() && normUrl in learnedUrls) return@synchronized true
        val hash = shortCodeHash(codeSnippet, fallbackText)
        hash.isNotBlank() && hash in learnedHashes
    }

    fun recordLearned(
        rawUrl: String,
        codeSnippet: String,
        language: String,
        title: String,
        fallbackText: String = "",
        dayKey: String = currentDayKey(),
        learnedAtMs: Long = System.currentTimeMillis()
    ): Boolean = synchronized(lock) {
        val normUrl = normalizeUrl(rawUrl)
        val hash = shortCodeHash(codeSnippet, fallbackText)
        if (normUrl in learnedUrls || (hash.isNotBlank() && hash in learnedHashes)) {
            return@synchronized false
        }

        val entry = LearnedCodeEntry(
            normalizedUrl = normUrl,
            codeHash = hash,
            language = language.ifBlank { "Code" },
            title = title.trim().take(180),
            dayKey = dayKey,
            learnedAtMs = learnedAtMs
        )
        entries.add(entry)
        if (normUrl.isNotBlank()) learnedUrls.add(normUrl)
        if (hash.isNotBlank()) learnedHashes.add(hash)
        dailyCounts[dayKey] = (dailyCounts[dayKey] ?: 0) + 1

        val langIdx = ROTATED_LANGUAGES.indexOfFirst { it.equals(entry.language, ignoreCase = true) }
        if (langIdx >= 0) {
            rotationCursor = (langIdx + 1) % ROTATED_LANGUAGES.size
        } else {
            rotationCursor = (rotationCursor + 1) % ROTATED_LANGUAGES.size
        }

        saveToDisk()
        true
    }

    fun getLanguageRotationOrder(): List<String> = synchronized(lock) {
        val size = ROTATED_LANGUAGES.size
        val start = ((rotationCursor % size) + size) % size
        (0 until size).map { offset -> ROTATED_LANGUAGES[(start + offset) % size] }
    }

    fun getTopicOffset(language: String): Int = synchronized(lock) {
        topicOffsets[language.lowercase(Locale.US)] ?: 0
    }

    fun advanceTopicOffset(language: String) = synchronized(lock) {
        val key = language.lowercase(Locale.US)
        topicOffsets[key] = (topicOffsets[key] ?: 0) + 1
        saveToDisk()
    }

    fun getPageOffset(language: String): Int = synchronized(lock) {
        (pageOffsets[language.lowercase(Locale.US)] ?: 1).coerceAtLeast(1)
    }

    fun advancePageOffset(language: String) = synchronized(lock) {
        val key = language.lowercase(Locale.US)
        pageOffsets[key] = (pageOffsets[key] ?: 1) + 1
        saveToDisk()
    }

    fun getLearnedCountForDay(dayKey: String = currentDayKey()): Int = synchronized(lock) {
        dailyCounts[dayKey] ?: 0
    }

    fun getTotalLearnedCount(): Int = synchronized(lock) { entries.size }

    fun getLastLearnedLanguage(): String? = synchronized(lock) { entries.lastOrNull()?.language }

    fun getRecentEntries(limit: Int = 20): List<LearnedCodeEntry> = synchronized(lock) {
        entries.takeLast(limit).reversed()
    }

    fun getAllEntries(): List<LearnedCodeEntry> = synchronized(lock) { entries.toList() }

    private fun loadFromDisk() {
        if (!storageFile.exists()) return
        runCatching {
            val raw = storageFile.readText(Charsets.UTF_8)
            if (raw.isBlank()) return
            val root = JSONObject(raw)
            rotationCursor = root.optInt("rotationCursor", 0)

            root.optJSONObject("topicOffsets")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    topicOffsets[k] = obj.optInt(k, 0)
                }
            }
            root.optJSONObject("pageOffsets")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    pageOffsets[k] = obj.optInt(k, 1)
                }
            }
            root.optJSONObject("dailyCounts")?.let { obj ->
                val keys = obj.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    dailyCounts[k] = obj.optInt(k, 0)
                }
            }

            val arr = root.optJSONArray("entries") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = normalizeUrl(obj.optString("url"))
                val hash = obj.optString("codeHash")
                val entry = LearnedCodeEntry(
                    normalizedUrl = url,
                    codeHash = hash,
                    language = obj.optString("language", "Code"),
                    title = obj.optString("title", ""),
                    dayKey = obj.optString("dayKey", ""),
                    learnedAtMs = obj.optLong("learnedAtMs", 0L)
                )
                entries.add(entry)
                if (url.isNotBlank()) learnedUrls.add(url)
                if (hash.isNotBlank()) learnedHashes.add(hash)
            }
        }
    }

    private fun saveToDisk() {
        runCatching {
            storageFile.parentFile?.mkdirs()
            val root = JSONObject().apply {
                put("rotationCursor", rotationCursor)
                put("topicOffsets", JSONObject().apply {
                    topicOffsets.forEach { (k, v) -> put(k, v) }
                })
                put("pageOffsets", JSONObject().apply {
                    pageOffsets.forEach { (k, v) -> put(k, v) }
                })
                put("dailyCounts", JSONObject().apply {
                    dailyCounts.forEach { (k, v) -> put(k, v) }
                })
                put("entries", JSONArray().apply {
                    entries.forEach { e ->
                        put(
                            JSONObject().apply {
                                put("url", e.normalizedUrl)
                                put("codeHash", e.codeHash)
                                put("language", e.language)
                                put("title", e.title)
                                put("dayKey", e.dayKey)
                                put("learnedAtMs", e.learnedAtMs)
                            }
                        )
                    }
                })
            }
            storageFile.writeText(root.toString(), Charsets.UTF_8)
        }
    }

    companion object {
        private const val FILE_NAME = "learned_code_index.json"

        val ROTATED_LANGUAGES = listOf(
            "Python",
            "JavaScript",
            "Kotlin",
            "Java",
            "C++",
            "SQL",
            "CSS",
            "TypeScript",
            "Go",
            "Rust",
            "HTML"
        )

        fun currentDayKey(nowMs: Long = System.currentTimeMillis()): String {
            return SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(nowMs))
        }

        fun normalizeUrl(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isBlank()) return ""
            return runCatching {
                val uri = URI(trimmed)
                val scheme = (uri.scheme ?: "https").lowercase(Locale.US)
                val host = (uri.host ?: "").lowercase(Locale.US).removePrefix("www.")
                val path = (uri.rawPath ?: "").trimEnd('/')
                val filteredQuery = uri.rawQuery
                    ?.split("&")
                    ?.filter { param ->
                        val key = param.substringBefore("=").lowercase(Locale.US)
                        key.isNotBlank() &&
                            !key.startsWith("utm_") &&
                            key !in setOf("fbclid", "gclid", "ref", "si")
                    }
                    ?.takeIf { it.isNotEmpty() }
                    ?.joinToString("&")
                buildString {
                    append(scheme).append("://").append(host).append(path)
                    if (!filteredQuery.isNullOrBlank()) append("?").append(filteredQuery)
                }
            }.getOrElse {
                trimmed.substringBefore("#").trimEnd('/').lowercase(Locale.US)
            }
        }

        fun shortCodeHash(codeSnippet: String, fallbackText: String = ""): String {
            val normalizedCode = codeSnippet
                .replace(Regex("\\s+"), " ")
                .trim()
            val payload = if (normalizedCode.isNotBlank()) {
                normalizedCode
            } else {
                val normFallback = fallbackText.replace(Regex("\\s+"), " ").trim()
                if (normFallback.isBlank()) return ""
                "meta:$normFallback"
            }
            val digest = MessageDigest.getInstance("SHA-256")
                .digest(payload.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { b -> "%02x".format(b) }
        }
    }
}
