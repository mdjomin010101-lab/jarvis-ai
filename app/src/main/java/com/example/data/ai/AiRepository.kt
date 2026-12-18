package com.example.data.ai

import com.example.data.local.ChatMessageEntity
import com.example.data.local.KnowledgeNoteEntity
import kotlinx.coroutines.flow.Flow

data class ChatAttachmentPayload(
    val filePath: String,
    val mimeType: String,
    val displayName: String,
    val kind: String // "image", "video", "audio", "file"
)

data class GeneratedMediaResult(
    val filePath: String,
    val mimeType: String,
    val displayName: String,
    val captionText: String,
    val modelUsed: String
)

data class AiReply(
    val banglaText: String,
    val kotlinCode: String? = null,
    val usedNotes: List<KnowledgeNoteEntity> = emptyList(),
    val modelUsed: String = ""
)

data class ApiVerificationResult(
    val verifiedModelId: String,
    val availableFreeModels: List<String>,
    val verifiedLiveModelId: String? = null,
    val availableLiveModels: List<String> = emptyList(),
    val verifiedImageModelId: String? = null,
    val availableImageModels: List<String> = emptyList(),
    val verifiedVideoModelId: String? = null,
    val availableVideoModels: List<String> = emptyList(),
    val message: String
)

data class ImageCapabilityReport(
    val isSupported: Boolean,
    val activeModelId: String? = null,
    val availableImageModels: List<String> = emptyList(),
    val message: String
)

data class AiSystemDiagnosticReport(
    val healthy: Boolean,
    val activeTextModelId: String? = null,
    val activeImageModelId: String? = null,
    val activeLiveModelId: String? = null,
    val repairedItems: List<String> = emptyList(),
    val summary: String
)

sealed interface AiStreamEvent {
    data class TextDelta(val delta: String, val accumulatedRaw: String) : AiStreamEvent
    data class StatusUpdate(val message: String) : AiStreamEvent
    data class Completed(val reply: AiReply) : AiStreamEvent
    data class Error(val message: String) : AiStreamEvent
}

interface AiRepository {
    suspend fun verifyApiKeyAndDiscoverModels(): Result<ApiVerificationResult>

    fun streamBanglaReply(
        userQuery: String,
        history: List<ChatMessageEntity>,
        matchedNotes: List<KnowledgeNoteEntity>,
        memoryNotesContext: String = "",
        attachment: ChatAttachmentPayload? = null,
        toolExecutor: JarvisToolExecutor? = null
    ): Flow<AiStreamEvent>

    fun streamFastVoiceReply(
        userQuery: String,
        recentHistory: List<ChatMessageEntity>,
        activeBackgroundTasks: List<String> = emptyList(),
        memoryHint: String = ""
    ): Flow<AiStreamEvent>

    fun prewarmVoiceConnection() {}

    suspend fun editOrGenerateImage(
        prompt: String,
        sourceImagePath: String? = null,
        sourceMimeType: String? = null
    ): Result<GeneratedMediaResult>

    suspend fun generateVideo(
        prompt: String,
        sourceImagePath: String? = null,
        sourceMimeType: String? = null,
        onProgress: (String) -> Unit = {}
    ): Result<GeneratedMediaResult>

    suspend fun diagnoseAndFixImageModel(): Result<String>

    suspend fun autoDiagnoseAndRepairAiSystem(): Result<AiSystemDiagnosticReport>

    suspend fun verifyImageGenerationCapabilities(): Result<ImageCapabilityReport>
}
