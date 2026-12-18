package com.example.agent

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class PermanentMemoryEntry(
    val id: String,
    val text: String,
    val createdAtMs: Long
)

/**
 * Persistent on-device memory (`jarvis_memory_notes.md` + `jarvis_owner_preferences.json`)
 * storing all owner conversations, preferences, personal details, instructions, and learned lessons.
 * Preferences & standing instructions are kept lossless (never forgotten unless explicitly deleted).
 */
class MemoryNotesManager(context: Context) {
    private val appContext = context.applicationContext
    private val notesFile = File(appContext.filesDir, NOTES_FILE_NAME)
    private val preferencesFile = File(appContext.filesDir, PREFS_MEMORY_FILE_NAME)
    private val lock = Any()
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    private val _notesText = MutableStateFlow(ensureAndReadInternal())
    val notesText: StateFlow<String> = _notesText.asStateFlow()

    fun getFileName(): String = NOTES_FILE_NAME

    fun getFileSizeBytes(): Long = synchronized(lock) {
        val notesLen = if (notesFile.exists()) notesFile.length() else 0L
        val prefsLen = if (preferencesFile.exists()) preferencesFile.length() else 0L
        notesLen + prefsLen
    }

    /**
     * Reads `jarvis_owner_preferences.json` + `jarvis_memory_notes.md` directly from disk.
     */
    fun readNotesBeforeTask(maxChars: Int = 5500): String = buildMemoryPromptContext(
        query = "",
        maxLogChars = maxChars
    )

    /**
     * Builds a comprehensive memory block containing:
     * 1. ALL permanent owner preferences & instructions (never truncated)
     * 2. Relevant past memories matched by keywords from the entire history
     * 3. The latest conversation/notes tail
     */
    fun buildMemoryPromptContext(query: String, maxLogChars: Int = 5500): String = synchronized(lock) {
        val full = ensureAndReadInternal()
        _notesText.value = full
        val permanent = loadPermanentEntriesInternal()

        val sb = StringBuilder()
        if (permanent.isNotEmpty()) {
            sb.append("### Permanent Owner Preferences & Instructions (Always Follow & Remember)\n")
            permanent.forEach { entry ->
                sb.append("- ").append(entry.text).append("\n")
            }
            sb.append("\n")
        }

        val recentTail = if (full.length <= maxLogChars) full else "...\n" + full.takeLast(maxLogChars)
        val olderSection = if (full.length > maxLogChars) {
            full.dropLast(maxLogChars)
        } else {
            ""
        }

        if (olderSection.isNotBlank() && query.isNotBlank()) {
            val matchedLines = findRelevantLines(olderSection, query, maxMatches = 12)
            if (matchedLines.isNotEmpty()) {
                sb.append("### Recalled Earlier Memories\n")
                matchedLines.forEach { line ->
                    sb.append(line).append("\n")
                }
                sb.append("\n")
            }
        }

        sb.append(recentTail)
        sb.toString().trim()
    }

    fun getPermanentPreferences(): List<PermanentMemoryEntry> = synchronized(lock) {
        loadPermanentEntriesInternal()
    }

    fun appendOwnerInstruction(instruction: String) {
        val clean = instruction.trim()
        if (clean.isBlank()) return
        val lower = clean.lowercase()
        if (lower in SKIP_ACKS) return

        val stamp = timeFormat.format(Date())
        appendBlock("\n- [$stamp] **মালিকের নির্দেশ / তথ্য:** $clean")

        if (isPreferenceOrInstruction(clean)) {
            savePermanentEntryInternal(clean)
        }
    }

    fun appendConversationTurn(userText: String, assistantText: String) {
        val cleanUser = userText.trim()
        val cleanAssistant = assistantText.trim()
        if (cleanUser.isBlank() && cleanAssistant.isBlank()) return
        if (cleanUser.lowercase() in SKIP_ACKS && cleanAssistant.isBlank()) return

        val stamp = timeFormat.format(Date())
        val block = buildString {
            append("\n- [$stamp] **Chat Turn**")
            if (cleanUser.isNotBlank()) {
                append(" | User: ").append(cleanUser.replace("\n", " ").take(600))
            }
            if (cleanAssistant.isNotBlank()) {
                append(" | JARVIS: ").append(cleanAssistant.replace("\n", " ").take(600))
            }
        }
        appendBlock(block)

        if (cleanUser.isNotBlank() && isPreferenceOrInstruction(cleanUser)) {
            savePermanentEntryInternal(cleanUser)
        }
    }

    fun appendLearnedLesson(
        topic: String,
        title: String,
        summary: String,
        codeSnippet: String,
        sourceUrl: String
    ) {
        val stamp = timeFormat.format(Date())
        val block = buildString {
            append("\n### [$stamp] Learned: $title ($topic)\n")
            if (sourceUrl.isNotBlank()) append("Source: $sourceUrl\n")
            append(summary.trim().take(420)).append("\n")
            if (codeSnippet.isNotBlank()) {
                append("```${topic.lowercase().take(12)}\n")
                append(codeSnippet.trim().take(600))
                append("\n```\n")
            }
        }
        appendBlock(block)
    }

    fun appendBuiltProject(title: String, url: String) {
        val stamp = timeFormat.format(Date())
        appendBlock("\n- [$stamp] **তৈরি করা ওয়েব প্রজেক্ট:** $title ($url)")
    }

    fun appendSelfUpdateLog(
        kind: String,
        summary: String,
        backupRef: String,
        outcome: String
    ) {
        val stamp = timeFormat.format(Date())
        val block = buildString {
            append("\n### [$stamp] $kind\n")
            append("- Summary: ").append(summary.trim().take(400)).append("\n")
            if (backupRef.isNotBlank()) append("- Backup: `").append(backupRef).append("`\n")
            append("- Status: ").append(outcome).append("\n")
        }
        appendBlock(block)
    }

    fun appendOwnerDecision(subject: String, approved: Boolean) {
        val stamp = timeFormat.format(Date())
        val label = if (approved) "YES (Approved)" else "NO (Declined)"
        appendBlock("\n- [$stamp] **Owner Permission ($label):** ${subject.trim().take(240)}")
    }

    fun appendFixedProblemMemory(
        title: String,
        location: String,
        rootCause: String,
        fixSummaryBn: String
    ) {
        val stamp = timeFormat.format(Date())
        val block = buildString {
            append("\n### [$stamp] Fixed Problem (Memory): ${title.trim().take(180)}\n")
            if (location.isNotBlank()) append("- Location: `$location`\n")
            if (rootCause.isNotBlank()) append("- Root Cause: ${rootCause.trim().take(280)}\n")
            if (fixSummaryBn.isNotBlank()) append("- সমাধান: ${fixSummaryBn.trim().take(360)}\n")
        }
        appendBlock(block)
    }

    /**
     * Deletes only memories matching the given topic/keywords when explicitly instructed by the owner.
     * Never called automatically.
     */
    fun forgetMatchingMemories(query: String): Int = synchronized(lock) {
        val tokens = tokenizeQuery(query)
        if (tokens.isEmpty()) return 0

        var removedCount = 0

        // 1. Filter permanent preferences & instructions
        val currentPrefs = loadPermanentEntriesInternal()
        val keptPrefs = currentPrefs.filter { entry ->
            val lower = entry.text.lowercase()
            val matches = tokens.all { lower.contains(it) } ||
                (tokens.size >= 2 && tokens.count { lower.contains(it) } >= (tokens.size + 1) / 2)
            if (matches) {
                removedCount++
                false
            } else {
                true
            }
        }
        if (keptPrefs.size != currentPrefs.size) {
            savePermanentEntriesListInternal(keptPrefs)
        }

        // 2. Filter matching lines from jarvis_memory_notes.md while keeping header
        val full = ensureAndReadInternal()
        val lines = full.lines()
        val headerLinesCount = DEFAULT_HEADER.trimEnd().lines().size
        val keptLines = mutableListOf<String>()
        lines.forEachIndexed { idx, line ->
            if (idx < headerLinesCount) {
                keptLines.add(line)
            } else {
                val lower = line.lowercase()
                val matches = line.isNotBlank() && (
                    tokens.all { lower.contains(it) } ||
                        (tokens.size >= 2 && tokens.count { lower.contains(it) } >= (tokens.size + 1) / 2)
                    )
                if (matches) {
                    removedCount++
                } else {
                    keptLines.add(line)
                }
            }
        }
        val rebuilt = keptLines.joinToString("\n").ifBlank { DEFAULT_HEADER }
        notesFile.writeText(rebuilt, Charsets.UTF_8)
        _notesText.value = rebuilt

        removedCount
    }

    fun clearAllNotes() {
        synchronized(lock) {
            notesFile.writeText(DEFAULT_HEADER, Charsets.UTF_8)
            _notesText.value = DEFAULT_HEADER
            if (preferencesFile.exists()) {
                preferencesFile.delete()
            }
        }
    }

    private fun savePermanentEntryInternal(text: String) {
        val clean = text.trim()
        if (clean.isBlank()) return
        val existing = loadPermanentEntriesInternal().toMutableList()
        val norm = clean.lowercase().replace(Regex("\\s+"), " ")
        if (existing.any { it.text.lowercase().replace(Regex("\\s+"), " ") == norm }) {
            return
        }
        existing.add(
            PermanentMemoryEntry(
                id = "pref_${System.currentTimeMillis()}_${existing.size}",
                text = clean,
                createdAtMs = System.currentTimeMillis()
            )
        )
        savePermanentEntriesListInternal(existing)
    }

    private fun loadPermanentEntriesInternal(): List<PermanentMemoryEntry> {
        if (!preferencesFile.exists()) return emptyList()
        return runCatching {
            val arr = JSONArray(preferencesFile.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    val txt = obj.optString("text", "").trim()
                    if (txt.isNotBlank()) {
                        add(
                            PermanentMemoryEntry(
                                id = obj.optString("id", "pref_$i"),
                                text = txt,
                                createdAtMs = obj.optLong("createdAtMs", 0L)
                            )
                        )
                    }
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun savePermanentEntriesListInternal(entries: List<PermanentMemoryEntry>) {
        preferencesFile.parentFile?.mkdirs()
        val arr = JSONArray()
        entries.forEach { entry ->
            arr.put(
                JSONObject()
                    .put("id", entry.id)
                    .put("text", entry.text)
                    .put("createdAtMs", entry.createdAtMs)
            )
        }
        preferencesFile.writeText(arr.toString(2), Charsets.UTF_8)
    }

    private fun appendBlock(block: String) {
        synchronized(lock) {
            ensureAndReadInternal()
            notesFile.appendText(block, Charsets.UTF_8)
            _notesText.value = notesFile.readText(Charsets.UTF_8)
        }
    }

    private fun ensureAndReadInternal(): String {
        if (!notesFile.exists()) {
            notesFile.parentFile?.mkdirs()
            notesFile.writeText(DEFAULT_HEADER, Charsets.UTF_8)
        }
        return runCatching { notesFile.readText(Charsets.UTF_8) }.getOrDefault(DEFAULT_HEADER)
    }

    companion object {
        const val NOTES_FILE_NAME = "jarvis_memory_notes.md"
        const val PREFS_MEMORY_FILE_NAME = "jarvis_owner_preferences.json"

        private val SKIP_ACKS = setOf("yes", "no", "resume", "stop", "হ্যাঁ", "না", "থামো", "ok", "okay")

        private val PREFERENCE_INDICATORS = listOf(
            "remember", "don't forget", "never forget", "keep in mind", "from now on",
            "always ", "never ", "prefer", "i like", "i love", "i hate", "i dislike",
            "i use", "i work", "i live", "my name", "call me", "my ", "i am ",
            "please keep", "keep responses", "keep answers", "reply in ", "answer in ",
            "respond in ", "speak in ", "note that", "save this", "store this",
            "মনে রাখ", "মনে রেখো", "ভুলো না", "সবসময়", "সবসময়", "কখনো", "পছন্দ",
            "আমার নাম", "আমাকে", "আমার ", "আমি ", "উত্তর দিবে", "কথা বলবে", "সেভ রাখো"
        )

        private val STOP_WORDS = setOf(
            "the", "and", "for", "that", "this", "with", "what", "how", "why", "who",
            "please", "jarvis", "forget", "delete", "remove", "memory", "about", "from",
            "ভুলে", "যাও", "মুছে", "ফেলো", "দাও", "মেমরি", "আমার"
        )

        fun isPreferenceOrInstruction(text: String): Boolean {
            val lower = text.trim().lowercase()
            if (lower.isBlank() || lower.endsWith("?") && !lower.contains("remember")) return false
            return PREFERENCE_INDICATORS.any { lower.contains(it) }
        }

        fun tokenizeQuery(query: String): List<String> {
            return query.lowercase()
                .split(Regex("[\\s,.;:?!()\\[\\]{}\"'/\\\\]+"))
                .map { it.trim() }
                .filter { it.length >= 2 && it !in STOP_WORDS }
                .distinct()
        }

        fun findRelevantLines(haystackText: String, query: String, maxMatches: Int = 12): List<String> {
            val tokens = tokenizeQuery(query)
            if (tokens.isEmpty()) return emptyList()
            return haystackText.lines()
                .asSequence()
                .map { it.trim() }
                .filter { it.length >= 6 && !it.startsWith("---") && !it.startsWith("# ") }
                .map { line ->
                    val lower = line.lowercase()
                    val score = tokens.count { lower.contains(it) }
                    line to score
                }
                .filter { it.second > 0 }
                .sortedByDescending { it.second }
                .take(maxMatches)
                .map { it.first }
                .toList()
        }

        private val DEFAULT_HEADER = """
            # JARVIS AI — Persistent Memory Notes
            Owner: Shakil
            All instructions from the owner and learned coding lessons (HTML, CSS, JavaScript, Kotlin) are stored here and read before every task.
            ---
        """.trimIndent() + "\n"
    }
}
