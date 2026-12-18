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
    val topicKey: String = "",
    val dayKey: String,
    val learnedAtMs: Long
)

data class FixedProblemRecord(
    val fingerprint: String,
    val title: String,
    val suspectedFile: String,
    val suspectedFunction: String = "",
    val suspectedLine: Int = 0,
    val rootCause: String = "",
    val fixSummaryBn: String = "",
    val commitOrBackupRef: String = "",
    val fixedAtMs: Long = System.currentTimeMillis()
)

/**
 * Persistent learning memory for JARVIS:
 * 1. Tracks every code sample, URL, and coding topic already learned (with deduplication by
 *    normalized URL, short SHA-256 code hash, and normalized topic key) so JARVIS never repeats
 *    the same lesson and always advances to the next topic/step.
 * 2. Tracks every problem/bug already fixed (by fingerprint + file/function/line + root cause)
 *    so the same issue is never diagnosed or fixed twice unnecessarily.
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
    private val learnedTopicKeys = mutableSetOf<String>()
    private val topicOffsets = mutableMapOf<String, Int>()
    private val pageOffsets = mutableMapOf<String, Int>()
    private val dailyCounts = mutableMapOf<String, Int>()
    private val fixedProblems = mutableListOf<FixedProblemRecord>()
    private val fixedFingerprints = mutableSetOf<String>()
    private var rotationCursor: Int = 0

    init {
        loadFromDisk()
    }

    fun isUrlLearned(rawUrl: String): Boolean = synchronized(lock) {
        val norm = normalizeUrl(rawUrl)
        norm.isNotBlank() && norm in learnedUrls
    }

    fun isTopicLearned(language: String, topicTitle: String): Boolean = synchronized(lock) {
        val key = normalizeTopicKey(language, topicTitle)
        key.isNotBlank() && key in learnedTopicKeys
    }

    fun isAlreadyLearned(
        rawUrl: String,
        codeSnippet: String,
        fallbackText: String = "",
        language: String = "",
        topicTitle: String = ""
    ): Boolean = synchronized(lock) {
        val normUrl = normalizeUrl(rawUrl)
        if (normUrl.isNotBlank() && normUrl in learnedUrls) return@synchronized true
        val hash = shortCodeHash(codeSnippet, fallbackText)
        if (hash.isNotBlank() && hash in learnedHashes) return@synchronized true
        if (language.isNotBlank() && topicTitle.isNotBlank()) {
            val tKey = normalizeTopicKey(language, topicTitle)
            if (tKey.isNotBlank() && tKey in learnedTopicKeys) return@synchronized true
        }
        false
    }

    fun recordLearned(
        rawUrl: String,
        codeSnippet: String,
        language: String,
        title: String,
        fallbackText: String = "",
        topicTitle: String = "",
        dayKey: String = currentDayKey(),
        learnedAtMs: Long = System.currentTimeMillis()
    ): Boolean = synchronized(lock) {
        val normUrl = normalizeUrl(rawUrl)
        val hash = shortCodeHash(codeSnippet, fallbackText)
        val topicKey = normalizeTopicKey(language, topicTitle.ifBlank { title })
        if ((normUrl.isNotBlank() && normUrl in learnedUrls) ||
            (hash.isNotBlank() && hash in learnedHashes) ||
            (topicTitle.isNotBlank() && topicKey.isNotBlank() && topicKey in learnedTopicKeys)
        ) {
            return@synchronized false
        }

        val entry = LearnedCodeEntry(
            normalizedUrl = normUrl,
            codeHash = hash,
            language = language.ifBlank { "Code" },
            title = title.trim().take(180),
            topicKey = topicKey,
            dayKey = dayKey,
            learnedAtMs = learnedAtMs
        )
        entries.add(entry)
        if (normUrl.isNotBlank()) learnedUrls.add(normUrl)
        if (hash.isNotBlank()) learnedHashes.add(hash)
        if (topicKey.isNotBlank()) learnedTopicKeys.add(topicKey)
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

    fun recordFixedProblem(record: FixedProblemRecord): Boolean = synchronized(lock) {
        val fp = record.fingerprint.trim().ifBlank {
            AppDiagnosticsMonitor.computeFingerprint(
                record.title,
                record.suspectedFile,
                record.suspectedFunction,
                record.suspectedLine
            )
        }
        if (fp in fixedFingerprints) {
            return@synchronized false
        }
        fixedFingerprints.add(fp)
        fixedProblems.add(0, record.copy(fingerprint = fp))
        if (fixedProblems.size > 80) {
            val trimmed = fixedProblems.take(80)
            fixedProblems.clear()
            fixedProblems.addAll(trimmed)
        }
        saveToDisk()
        true
    }

    fun isProblemAlreadyFixed(fingerprint: String): Boolean = synchronized(lock) {
        fingerprint.isNotBlank() && fingerprint in fixedFingerprints
    }

    fun findFixedProblem(fingerprint: String): FixedProblemRecord? = synchronized(lock) {
        fixedProblems.firstOrNull { it.fingerprint == fingerprint }
    }

    fun getAllFixedProblems(): List<FixedProblemRecord> = synchronized(lock) {
        fixedProblems.toList()
    }

    fun getFixedFingerprints(): Set<String> = synchronized(lock) {
        fixedFingerprints.toSet()
    }

    fun getLearnedTopicKeys(): Set<String> = synchronized(lock) {
        learnedTopicKeys.toSet()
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

            val topicArr = root.optJSONArray("learnedTopicKeys") ?: JSONArray()
            for (i in 0 until topicArr.length()) {
                val tk = topicArr.optString(i, "").trim()
                if (tk.isNotBlank()) learnedTopicKeys.add(tk)
            }

            val arr = root.optJSONArray("entries") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val url = normalizeUrl(obj.optString("url"))
                val hash = obj.optString("codeHash")
                val lang = obj.optString("language", "Code")
                val title = obj.optString("title", "")
                val tKey = obj.optString("topicKey", "").ifBlank { normalizeTopicKey(lang, title) }
                val entry = LearnedCodeEntry(
                    normalizedUrl = url,
                    codeHash = hash,
                    language = lang,
                    title = title,
                    topicKey = tKey,
                    dayKey = obj.optString("dayKey", ""),
                    learnedAtMs = obj.optLong("learnedAtMs", 0L)
                )
                entries.add(entry)
                if (url.isNotBlank()) learnedUrls.add(url)
                if (hash.isNotBlank()) learnedHashes.add(hash)
                if (tKey.isNotBlank()) learnedTopicKeys.add(tKey)
            }

            val fixedArr = root.optJSONArray("fixedProblems") ?: JSONArray()
            for (i in 0 until fixedArr.length()) {
                val o = fixedArr.optJSONObject(i) ?: continue
                val fp = o.optString("fingerprint", "").trim()
                if (fp.isBlank()) continue
                val rec = FixedProblemRecord(
                    fingerprint = fp,
                    title = o.optString("title", ""),
                    suspectedFile = o.optString("suspectedFile", ""),
                    suspectedFunction = o.optString("suspectedFunction", ""),
                    suspectedLine = o.optInt("suspectedLine", 0),
                    rootCause = o.optString("rootCause", ""),
                    fixSummaryBn = o.optString("fixSummaryBn", ""),
                    commitOrBackupRef = o.optString("commitOrBackupRef", ""),
                    fixedAtMs = o.optLong("fixedAtMs", 0L)
                )
                fixedProblems.add(rec)
                fixedFingerprints.add(fp)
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
                put("learnedTopicKeys", JSONArray(learnedTopicKeys.toList()))
                put("entries", JSONArray().apply {
                    entries.forEach { e ->
                        put(
                            JSONObject().apply {
                                put("url", e.normalizedUrl)
                                put("codeHash", e.codeHash)
                                put("language", e.language)
                                put("title", e.title)
                                put("topicKey", e.topicKey)
                                put("dayKey", e.dayKey)
                                put("learnedAtMs", e.learnedAtMs)
                            }
                        )
                    }
                })
                put("fixedProblems", JSONArray().apply {
                    fixedProblems.forEach { f ->
                        put(
                            JSONObject().apply {
                                put("fingerprint", f.fingerprint)
                                put("title", f.title)
                                put("suspectedFile", f.suspectedFile)
                                put("suspectedFunction", f.suspectedFunction)
                                put("suspectedLine", f.suspectedLine)
                                put("rootCause", f.rootCause)
                                put("fixSummaryBn", f.fixSummaryBn)
                                put("commitOrBackupRef", f.commitOrBackupRef)
                                put("fixedAtMs", f.fixedAtMs)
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

        fun normalizeTopicKey(language: String, topicTitle: String): String {
            val lang = language.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9+#]+"), "")
            val title = topicTitle.trim().lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_").trim('_')
            if (lang.isBlank() || title.isBlank()) return ""
            return "$lang:$title"
        }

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
