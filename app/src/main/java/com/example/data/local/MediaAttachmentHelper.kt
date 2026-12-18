package com.example.data.local

import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.webkit.MimeTypeMap
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

data class PendingAttachment(
    val filePath: String,
    val mimeType: String,
    val displayName: String,
    val kind: String, // "image", "video", "audio", "file"
    val sizeBytes: Long
)

class MediaAttachmentHelper(context: Context) {
    private val appContext = context.applicationContext
    private val attachmentsDir = File(appContext.filesDir, "chat_attachments").apply { mkdirs() }

    suspend fun importUri(uri: Uri): Result<PendingAttachment> = withContext(Dispatchers.IO) {
        runCatching {
            val resolver = appContext.contentResolver
            var displayName = queryDisplayName(uri) ?: "attachment_${System.currentTimeMillis()}"
            var mimeType = resolver.getType(uri)?.trim().orEmpty()

            if (mimeType.isBlank() || mimeType == "application/octet-stream") {
                val ext = displayName.substringAfterLast('.', "").lowercase(Locale.US)
                val guessed = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
                if (!guessed.isNullOrBlank()) {
                    mimeType = guessed
                }
            }
            if (mimeType.isBlank()) {
                mimeType = guessMimeFromExtension(displayName)
            }

            if (!displayName.contains('.')) {
                val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
                if (!ext.isNullOrBlank()) {
                    displayName = "$displayName.$ext"
                }
            }

            val safeName = displayName.replace(Regex("[^A-Za-z0-9._-]"), "_").takeLast(80)
            val destFile = File(attachmentsDir, "${System.currentTimeMillis()}_$safeName")

            resolver.openInputStream(uri)?.use { input ->
                destFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            } ?: error("ফাইলটি পড়া যায়নি। অনুগ্রহ করে অন্য ফাইল বাছাই করুন।")

            val size = destFile.length()
            if (size <= 0L) {
                destFile.delete()
                error("ফাইলটি খালি পাওয়া গেছে।")
            }

            val kind = classifyKind(mimeType, displayName)
            PendingAttachment(
                filePath = destFile.absolutePath,
                mimeType = mimeType,
                displayName = displayName,
                kind = kind,
                sizeBytes = size
            )
        }
    }

    suspend fun saveToDeviceGallery(
        filePath: String,
        mimeType: String,
        displayName: String
    ): Result<String> = withContext(Dispatchers.IO) {
        runCatching {
            val src = File(filePath)
            if (!src.exists()) error("ফাইলটি পাওয়া যায়নি।")

            val resolver = appContext.contentResolver
            val lowerMime = mimeType.lowercase(Locale.US)
            val isImage = lowerMime.startsWith("image/")
            val isVideo = lowerMime.startsWith("video/")
            val isAudio = lowerMime.startsWith("audio/")

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val (collection, relativePath) = when {
                    isImage -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_PICTURES}/JarvisAI"
                    isVideo -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_MOVIES}/JarvisAI"
                    isAudio -> MediaStore.Audio.Media.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_MUSIC}/JarvisAI"
                    else -> MediaStore.Downloads.EXTERNAL_CONTENT_URI to "${Environment.DIRECTORY_DOWNLOADS}/JarvisAI"
                }

                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, displayName)
                    put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
                    put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
                    put(MediaStore.MediaColumns.IS_PENDING, 1)
                }

                val outUri = resolver.insert(collection, values)
                    ?: error("ডিভাইসে ফাইল সেভ করা যায়নি।")

                try {
                    resolver.openOutputStream(outUri)?.use { out ->
                        src.inputStream().use { input -> input.copyTo(out) }
                    } ?: error("ফাইল লেখার স্ট্রিম খোলা যায়নি।")

                    values.clear()
                    values.put(MediaStore.MediaColumns.IS_PENDING, 0)
                    resolver.update(outUri, values, null, null)
                } catch (e: Exception) {
                    resolver.delete(outUri, null, null)
                    throw e
                }
                "ডিভাইসে সংরক্ষণ করা হয়েছে: $relativePath/$displayName"
            } else {
                val targetDir = when {
                    isImage -> appContext.getExternalFilesDir(Environment.DIRECTORY_PICTURES)
                    isVideo -> appContext.getExternalFilesDir(Environment.DIRECTORY_MOVIES)
                    isAudio -> appContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
                    else -> appContext.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
                } ?: appContext.filesDir
                val folder = File(targetDir, "JarvisAI").apply { mkdirs() }
                val dest = File(folder, displayName)
                src.copyTo(dest, overwrite = true)
                "সংরক্ষণ করা হয়েছে: ${dest.name}"
            }
        }
    }

    fun getFileProviderUri(filePath: String): Uri? {
        val file = File(filePath)
        if (!file.exists()) return null
        return runCatching {
            FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.fileprovider",
                file
            )
        }.getOrNull()
    }

    fun buildShareIntent(filePath: String, mimeType: String, title: String): Intent? {
        val uri = getFileProviderUri(filePath) ?: return null
        val shareIntent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType.ifBlank { "*/*" }
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, title)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(shareIntent, title).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun buildOpenFileIntent(filePath: String, mimeType: String): Intent? {
        val uri = getFileProviderUri(filePath) ?: return null
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, mimeType.ifBlank { "*/*" })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return intent
    }

    private fun queryDisplayName(uri: Uri): String? {
        return runCatching {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }
    }

    companion object {
        fun classifyKind(mimeType: String, fileName: String): String {
            val lowerMime = mimeType.lowercase(Locale.US)
            val lowerName = fileName.lowercase(Locale.US)
            return when {
                lowerMime.startsWith("image/") || lowerName.endsWith(".jpg") || lowerName.endsWith(".jpeg") ||
                    lowerName.endsWith(".png") || lowerName.endsWith(".webp") || lowerName.endsWith(".gif") -> "image"
                lowerMime.startsWith("video/") || lowerName.endsWith(".mp4") || lowerName.endsWith(".mov") ||
                    lowerName.endsWith(".mkv") || lowerName.endsWith(".webm") -> "video"
                lowerMime.startsWith("audio/") || lowerName.endsWith(".mp3") || lowerName.endsWith(".wav") ||
                    lowerName.endsWith(".m4a") || lowerName.endsWith(".ogg") || lowerName.endsWith(".aac") -> "audio"
                else -> "file"
            }
        }

        fun guessMimeFromExtension(fileName: String): String {
            return when (fileName.substringAfterLast('.', "").lowercase(Locale.US)) {
                "jpg", "jpeg" -> "image/jpeg"
                "png" -> "image/png"
                "webp" -> "image/webp"
                "gif" -> "image/gif"
                "mp4" -> "video/mp4"
                "mov" -> "video/quicktime"
                "webm" -> "video/webm"
                "mkv" -> "video/x-matroska"
                "mp3" -> "audio/mpeg"
                "wav" -> "audio/wav"
                "m4a" -> "audio/mp4"
                "ogg" -> "audio/ogg"
                "aac" -> "audio/aac"
                "pdf" -> "application/pdf"
                "txt", "log" -> "text/plain"
                "md" -> "text/markdown"
                "json" -> "application/json"
                "csv" -> "text/csv"
                "html", "htm" -> "text/html"
                "xml" -> "text/xml"
                "kt", "java", "py", "js", "ts", "css", "yaml", "yml" -> "text/plain"
                "docx" -> "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
                else -> "application/octet-stream"
            }
        }

        fun formatBytes(bytes: Long): String {
            return when {
                bytes < 1024L -> "$bytes B"
                bytes < 1024L * 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
                else -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            }
        }
    }
}
