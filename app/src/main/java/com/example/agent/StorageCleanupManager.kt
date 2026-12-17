package com.example.agent

import android.content.Context
import android.os.StatFs
import java.io.File
import java.util.Locale

data class StorageStatus(
    val freeBytes: Long,
    val totalBytes: Long,
    val isLowStorage: Boolean
)

data class CleanableFileItem(
    val name: String,
    val category: String,
    val sizeBytes: Long,
    val absolutePath: String
)

/**
 * Monitors internal storage and finds disposable cache/temp files.
 * Strictly NEVER deletes any file automatically—always requires explicit owner `"yes"`
 * confirmation per file before removal.
 */
class StorageCleanupManager(context: Context) {
    private val appContext = context.applicationContext

    fun getStorageStatus(): StorageStatus {
        val stat = StatFs(appContext.filesDir.absolutePath)
        val free = stat.availableBytes
        val total = stat.totalBytes.coerceAtLeast(1L)
        val isLow = free < 512L * 1024L * 1024L || (free.toDouble() / total.toDouble()) < 0.12
        return StorageStatus(
            freeBytes = free,
            totalBytes = total,
            isLowStorage = isLow
        )
    }

    fun scanDisposableFiles(): List<CleanableFileItem> {
        val results = mutableListOf<CleanableFileItem>()
        collectDisposable(appContext.cacheDir, "Cache", results)
        collectDisposable(appContext.codeCacheDir, "Code Cache", results)
        appContext.externalCacheDir?.let { collectDisposable(it, "External Cache", results) }

        // Only scan explicitly temporary files in filesDir (.tmp / .bak / .log)
        appContext.filesDir.listFiles()?.forEach { file ->
            if (file.isFile && (
                    file.name.endsWith(".tmp", true) ||
                        file.name.endsWith(".bak", true) ||
                        file.name.endsWith(".log", true)
                    ) && file.name != MemoryNotesManager.NOTES_FILE_NAME
            ) {
                results.add(
                    CleanableFileItem(
                        name = file.name,
                        category = "Temp File",
                        sizeBytes = file.length(),
                        absolutePath = file.absolutePath
                    )
                )
            }
        }
        return results.sortedByDescending { it.sizeBytes }
    }

    fun deleteExplicitlyApprovedFile(item: CleanableFileItem): Boolean {
        val target = File(item.absolutePath)
        if (!target.exists() || !target.isFile) return false
        // Extra safeguard: never delete critical database or memory notes file
        if (target.name == MemoryNotesManager.NOTES_FILE_NAME ||
            target.name.endsWith(".db") ||
            target.name.endsWith(".xml")
        ) {
            return false
        }
        return runCatching { target.delete() }.getOrDefault(false)
    }

    private fun collectDisposable(
        dir: File?,
        category: String,
        out: MutableList<CleanableFileItem>
    ) {
        if (dir == null || !dir.exists()) return
        dir.listFiles()?.forEach { child ->
            if (child.isDirectory) {
                collectDisposable(child, category, out)
            } else if (child.isFile && child.length() > 0L) {
                out.add(
                    CleanableFileItem(
                        name = child.name,
                        category = category,
                        sizeBytes = child.length(),
                        absolutePath = child.absolutePath
                    )
                )
            }
        }
    }

    fun formatBytes(bytes: Long): String {
        return when {
            bytes >= 1024L * 1024L * 1024L -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
            bytes >= 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            bytes >= 1024L -> String.format(Locale.US, "%.1f KB", bytes / 1024.0)
            else -> "$bytes B"
        }
    }
}
