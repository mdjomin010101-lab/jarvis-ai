package com.example.data.ai

import com.example.data.local.ChatMessageEntity
import com.example.data.local.KnowledgeNoteEntity

data class AiReply(
    val banglaText: String,
    val kotlinCode: String? = null,
    val usedNotes: List<KnowledgeNoteEntity> = emptyList(),
    val modelUsed: String = ""
)

interface AiRepository {
    suspend fun generateBanglaReply(
        userQuery: String,
        history: List<ChatMessageEntity>,
        matchedNotes: List<KnowledgeNoteEntity>
    ): Result<AiReply>
}
