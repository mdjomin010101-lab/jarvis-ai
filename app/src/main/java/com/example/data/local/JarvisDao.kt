package com.example.data.local

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Update
import kotlinx.coroutines.flow.Flow

@Dao
interface JarvisDao {
    @Query("SELECT * FROM chat_messages ORDER BY timestamp ASC, id ASC")
    fun observeMessages(): Flow<List<ChatMessageEntity>>

    @Query("SELECT * FROM chat_messages ORDER BY timestamp ASC, id ASC")
    suspend fun getAllMessagesOnce(): List<ChatMessageEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertMessage(message: ChatMessageEntity): Long

    @Query("DELETE FROM chat_messages")
    suspend fun clearMessages()

    @Query("SELECT * FROM knowledge_notes ORDER BY updatedAt DESC, id DESC")
    fun observeAllNotes(): Flow<List<KnowledgeNoteEntity>>

    @Query(
        """
        SELECT * FROM knowledge_notes
        WHERE title LIKE '%' || :query || '%'
           OR topic LIKE '%' || :query || '%'
           OR summary LIKE '%' || :query || '%'
           OR codeSnippet LIKE '%' || :query || '%'
           OR sourceName LIKE '%' || :query || '%'
           OR sourceUrl LIKE '%' || :query || '%'
        ORDER BY updatedAt DESC, id DESC
        """
    )
    fun searchNotes(query: String): Flow<List<KnowledgeNoteEntity>>

    @Query("SELECT * FROM knowledge_notes ORDER BY updatedAt DESC, id DESC")
    suspend fun getAllNotesOnce(): List<KnowledgeNoteEntity>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertNote(note: KnowledgeNoteEntity): Long

    @Update
    suspend fun updateNote(note: KnowledgeNoteEntity)

    @Query("DELETE FROM knowledge_notes WHERE id = :id")
    suspend fun deleteNoteById(id: Long)

    @Query("DELETE FROM knowledge_notes")
    suspend fun clearNotes()
}
