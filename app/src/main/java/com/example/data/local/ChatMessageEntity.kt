package com.example.data.local

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "chat_messages")
data class ChatMessageEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val role: String, // "user" or "assistant"
    val text: String,
    val codeSnippet: String? = null,
    val referencedNoteTitles: String = "",
    val isSamplePlaceholder: Boolean = false,
    val attachmentPath: String? = null,
    val attachmentMimeType: String? = null,
    val attachmentName: String? = null,
    val attachmentKind: String? = null, // "image", "video", "audio", "file", "generated_image", "generated_video"
    val timestamp: Long = System.currentTimeMillis()
)
