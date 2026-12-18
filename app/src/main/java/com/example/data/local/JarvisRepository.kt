package com.example.data.local

import kotlinx.coroutines.flow.Flow

class JarvisRepository(private val dao: JarvisDao) {
    val messages: Flow<List<ChatMessageEntity>> = dao.observeMessages()
    val allNotes: Flow<List<KnowledgeNoteEntity>> = dao.observeAllNotes()

    fun searchNotes(query: String): Flow<List<KnowledgeNoteEntity>> {
        return if (query.isBlank()) dao.observeAllNotes() else dao.searchNotes(query.trim())
    }

    suspend fun getAllMessagesOnce(): List<ChatMessageEntity> = dao.getAllMessagesOnce()

    suspend fun saveMessage(message: ChatMessageEntity): Long = dao.insertMessage(message)

    suspend fun clearMessages() = dao.clearMessages()

    suspend fun getAllNotesOnce(): List<KnowledgeNoteEntity> = dao.getAllNotesOnce()

    suspend fun findRelevantNotes(query: String, limit: Int = 3): List<KnowledgeNoteEntity> {
        val tokens = query.lowercase()
            .split(Regex("[\\s,.;:?!()\\[\\]{}\"'/\\\\]+"))
            .map { it.trim() }
            .filter { it.length >= 2 }
            .distinct()

        if (tokens.isEmpty()) return emptyList()

        val all = dao.getAllNotesOnce()
        return all.map { note ->
            val haystack = buildString {
                append(note.title.lowercase()).append(' ')
                append(note.topic.lowercase()).append(' ')
                append(note.summary.lowercase()).append(' ')
                append(note.codeSnippet.lowercase()).append(' ')
                append(note.sourceName.lowercase())
            }
            val score = tokens.sumOf { token ->
                var pts = 0
                if (note.title.lowercase().contains(token)) pts += 4
                if (note.topic.lowercase().contains(token)) pts += 3
                if (haystack.contains(token)) pts += 1
                pts
            }
            note to score
        }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
    }

    suspend fun saveNote(note: KnowledgeNoteEntity): Long = dao.insertNote(note)

    suspend fun updateNote(note: KnowledgeNoteEntity) = dao.updateNote(note)

    suspend fun deleteNote(id: Long) = dao.deleteNoteById(id)

    suspend fun clearNotes() = dao.clearNotes()

    suspend fun findRelevantConversationMessages(
        query: String,
        excludeIds: Set<Long>,
        limit: Int = 8
    ): List<ChatMessageEntity> {
        val tokens = query.lowercase()
            .split(Regex("[\\s,.;:?!()\\[\\]{}\"'/\\\\]+"))
            .map { it.trim() }
            .filter { it.length >= 2 }
            .distinct()
        if (tokens.isEmpty()) return emptyList()

        return dao.getAllMessagesOnce()
            .asSequence()
            .filter { it.id !in excludeIds && !it.isSamplePlaceholder && it.text.isNotBlank() }
            .map { msg ->
                val lower = msg.text.lowercase()
                val score = tokens.count { lower.contains(it) }
                msg to score
            }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
            .sortedBy { it.timestamp }
            .toList()
    }
}
