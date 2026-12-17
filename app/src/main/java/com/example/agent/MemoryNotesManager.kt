package com.example.agent

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Persistent Markdown notes file (`jarvis_memory_notes.md`) storing everything
 * the owner tells JARVIS and everything JARVIS learns from coding courses.
 * Always read before every task.
 */
class MemoryNotesManager(context: Context) {
    private val notesFile = File(context.applicationContext.filesDir, NOTES_FILE_NAME)
    private val lock = Any()
    private val timeFormat = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)

    private val _notesText = MutableStateFlow(ensureAndReadInternal())
    val notesText: StateFlow<String> = _notesText.asStateFlow()

    fun getFileName(): String = NOTES_FILE_NAME

    fun getFileSizeBytes(): Long = synchronized(lock) {
        if (notesFile.exists()) notesFile.length() else 0L
    }

    /**
     * Reads `jarvis_memory_notes.md` directly from disk before starting any task.
     */
    fun readNotesBeforeTask(maxChars: Int = 5500): String = synchronized(lock) {
        val full = ensureAndReadInternal()
        _notesText.value = full
        if (full.length <= maxChars) full else "...\n" + full.takeLast(maxChars)
    }

    fun appendOwnerInstruction(instruction: String) {
        val clean = instruction.trim()
        if (clean.isBlank()) return
        // Avoid bloating notes with single-word control acks
        val lower = clean.lowercase()
        if (lower in listOf("yes", "no", "resume", "stop", "হ্যাঁ", "না", "থামো")) return

        val stamp = timeFormat.format(Date())
        appendBlock("\n- [$stamp] **মালিকের নির্দেশ / তথ্য:** $clean")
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

    fun clearAllNotes() {
        synchronized(lock) {
            notesFile.writeText(DEFAULT_HEADER, Charsets.UTF_8)
            _notesText.value = DEFAULT_HEADER
        }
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

        private val DEFAULT_HEADER = """
            # JARVIS AI — Persistent Memory Notes
            Owner: Shakil
            All instructions from the owner and learned coding lessons (HTML, CSS, JavaScript, Kotlin) are stored here and read before every task.
            ---
        """.trimIndent() + "\n"
    }
}
