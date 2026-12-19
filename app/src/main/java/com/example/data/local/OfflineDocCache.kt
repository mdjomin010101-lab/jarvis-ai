package com.example.data.local

import android.content.Context
import com.example.agent.AtomicChecksumFileWriter
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.Locale

data class CachedDocItem(
    val title: String,
    val topic: String,
    val summary: String,
    val codeSnippet: String,
    val sourceUrl: String,
    val sourceName: String,
    val curatedTopicTitle: String = "",
    val cachedAtMs: Long = 0L,
    val version: Long = 1L,
    val etag: String = ""
)

data class OfflineCacheSyncResult(
    val inserted: Int,
    val updated: Int,
    val skippedStale: Int
)

/**
 * Bounded, atomic, checksum-verified disk-backed cache providing conflict-safe
 * offline fallback storage for documentation lookups, fetched pages, and coding lessons.
 *
 * Sync & durability guarantees:
 * - Uses AtomicChecksumFileWriter (temp file + fsync + SHA-256 read-back + atomic move).
 * - Reloads automatically if the backing file was modified externally before writes.
 * - Uses monotonic version/timestamp last-writer-wins conflict resolution while preserving
 *   non-blank metadata (curatedTopicTitle, codeSnippet, etag) across merges.
 * - Supports category/topic filtering and explicit stale-entry pruning.
 */
class OfflineDocCache(
    private val cacheFile: File,
    private val maxAgeMs: Long = DEFAULT_MAX_AGE_MS,
    private val maxUrlEntries: Int = DEFAULT_MAX_URL_ENTRIES,
    private val maxQueryEntries: Int = DEFAULT_MAX_QUERY_ENTRIES,
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    constructor(context: Context) : this(
        cacheFile = File(context.applicationContext.filesDir, FILE_NAME)
    )

    private val lock = Any()
    private val urlEntries = LinkedHashMap<String, CachedDocItem>()
    private val queryEntries = LinkedHashMap<String, Pair<Long, List<CachedDocItem>>>()
    private var lastDiskModifiedMs: Long = -1L

    init {
        loadFromDiskLocked()
    }

    fun putUrl(rawUrl: String, item: CachedDocItem): Boolean {
        val key = normalizeUrlKey(rawUrl.ifBlank { item.sourceUrl })
        if (key.isBlank()) return false
        val effectiveTime = if (item.cachedAtMs > 0L) item.cachedAtMs else clockMs()
        val candidate = item.copy(cachedAtMs = effectiveTime)
        synchronized(lock) {
            refreshIfDiskChangedLocked()
            val existing = urlEntries[key]
            val merged = mergeIfNewerOrRicher(existing, candidate) ?: return false
            urlEntries.remove(key)
            urlEntries[key] = merged
            trimUrlEntriesLocked()
            saveToDiskLocked()
            return true
        }
    }

    fun getUrl(rawUrl: String, allowStale: Boolean = true): CachedDocItem? {
        val key = normalizeUrlKey(rawUrl)
        if (key.isBlank()) return null
        val now = clockMs()
        synchronized(lock) {
            refreshIfDiskChangedLocked()
            val item = urlEntries[key] ?: return null
            if (!allowStale && now - item.cachedAtMs > maxAgeMs) {
                return null
            }
            return item
        }
    }

    fun putQuery(query: String, items: List<CachedDocItem>) {
        val key = normalizeQueryKey(query)
        if (key.isBlank() || items.isEmpty()) return
        val now = clockMs()
        val stampedItems = items
            .distinctBy { normalizeUrlKey(it.sourceUrl) }
            .take(MAX_ITEMS_PER_QUERY)
            .map { doc ->
                doc.copy(cachedAtMs = if (doc.cachedAtMs > 0L) doc.cachedAtMs else now)
            }
        synchronized(lock) {
            refreshIfDiskChangedLocked()
            val existingQuery = queryEntries[key]
            val newestBatchTime = stampedItems.maxOf { it.cachedAtMs }
            if (existingQuery == null || newestBatchTime >= existingQuery.first) {
                queryEntries.remove(key)
                queryEntries[key] = newestBatchTime to stampedItems
                trimQueryEntriesLocked()
            }
            stampedItems.forEach { doc ->
                val urlKey = normalizeUrlKey(doc.sourceUrl)
                if (urlKey.isNotBlank()) {
                    val merged = mergeIfNewerOrRicher(urlEntries[urlKey], doc)
                    if (merged != null) {
                        urlEntries.remove(urlKey)
                        urlEntries[urlKey] = merged
                    }
                }
            }
            trimUrlEntriesLocked()
            saveToDiskLocked()
        }
    }

    fun getQuery(
        query: String,
        allowStale: Boolean = true,
        category: String? = null
    ): List<CachedDocItem> {
        val key = normalizeQueryKey(query)
        if (key.isBlank()) return emptyList()
        val normCategory = category?.let(::normalizeCategoryAlias)?.takeIf { it.isNotBlank() }
        val now = clockMs()
        synchronized(lock) {
            refreshIfDiskChangedLocked()
            val (storedAt, items) = queryEntries[key] ?: return emptyList()
            if (!allowStale && now - storedAt > maxAgeMs) {
                return emptyList()
            }
            val filtered = if (normCategory != null) {
                items.filter { normalizeCategoryAlias(it.topic) == normCategory }
            } else {
                items
            }
            // Prefer freshest URL entry versions when available to avoid stale query snapshots
            return filtered.map { qItem ->
                val latest = urlEntries[normalizeUrlKey(qItem.sourceUrl)]
                if (latest != null && (latest.version > qItem.version ||
                        (latest.version == qItem.version && latest.cachedAtMs >= qItem.cachedAtMs))
                ) {
                    latest
                } else {
                    qItem
                }
            }
        }
    }

    /**
     * Conflict-safe batch merge for offline/online synchronization.
     * Newer timestamp or higher version wins; older entries are skipped cleanly.
     */
    fun syncMerge(incomingItems: List<CachedDocItem>): OfflineCacheSyncResult {
        if (incomingItems.isEmpty()) return OfflineCacheSyncResult(0, 0, 0)
        var inserted = 0
        var updated = 0
        var skippedStale = 0
        val now = clockMs()
        synchronized(lock) {
            refreshIfDiskChangedLocked()
            for (rawItem in incomingItems) {
                val item = rawItem.copy(cachedAtMs = if (rawItem.cachedAtMs > 0L) rawItem.cachedAtMs else now)
                val key = normalizeUrlKey(item.sourceUrl)
                if (key.isBlank()) continue
                val existing = urlEntries[key]
                val merged = mergeIfNewerOrRicher(existing, item)
                if (merged == null) {
                    skippedStale++
                } else {
                    if (existing == null) inserted++ else updated++
                    urlEntries.remove(key)
                    urlEntries[key] = merged
                }
            }
            if (inserted > 0 || updated > 0) {
                trimUrlEntriesLocked()
                saveToDiskLocked()
            }
        }
        return OfflineCacheSyncResult(inserted, updated, skippedStale)
    }

    /**
     * Removes expired URL and query cache entries older than [maxAgeMsOverride].
     * Returns the total number of removed entries.
     */
    fun pruneExpired(maxAgeMsOverride: Long = maxAgeMs): Int {
        val now = clockMs()
        var removed = 0
        synchronized(lock) {
            refreshIfDiskChangedLocked()
            val urlIter = urlEntries.entries.iterator()
            while (urlIter.hasNext()) {
                val entry = urlIter.next()
                if (now - entry.value.cachedAtMs > maxAgeMsOverride) {
                    urlIter.remove()
                    removed++
                }
            }
            val queryIter = queryEntries.entries.iterator()
            while (queryIter.hasNext()) {
                val entry = queryIter.next()
                if (now - entry.value.first > maxAgeMsOverride) {
                    queryIter.remove()
                    removed++
                }
            }
            if (removed > 0) {
                saveToDiskLocked()
            }
        }
        return removed
    }

    /**
     * Fuzzy offline lookup across cached URL entries with optional normalized category filter.
     */
    fun findMatching(
        query: String,
        limit: Int = 5,
        allowStale: Boolean = true,
        category: String? = null
    ): List<CachedDocItem> {
        val tokens = normalizeQueryKey(query)
            .split(' ')
            .filter { it.length >= 2 }
            .distinct()
        val normCategory = category?.let(::normalizeCategoryAlias)?.takeIf { it.isNotBlank() }
        if (tokens.isEmpty() && normCategory == null) return emptyList()

        val now = clockMs()
        synchronized(lock) {
            refreshIfDiskChangedLocked()
            return urlEntries.values
                .asSequence()
                .filter { allowStale || now - it.cachedAtMs <= maxAgeMs }
                .filter { normCategory == null || normalizeCategoryAlias(it.topic) == normCategory }
                .map { item ->
                    val titleLower = item.title.lowercase(Locale.US)
                    val topicLower = item.topic.lowercase(Locale.US)
                    val curatedLower = item.curatedTopicTitle.lowercase(Locale.US)
                    val haystack = "$titleLower $topicLower $curatedLower ${item.summary.lowercase(Locale.US)} ${item.codeSnippet.lowercase(Locale.US)}"
                    val score = if (tokens.isEmpty()) {
                        1
                    } else {
                        tokens.sumOf { tok ->
                            var pts = 0
                            if (titleLower.contains(tok)) pts += 4
                            if (curatedLower.contains(tok)) pts += 4
                            if (topicLower.contains(tok)) pts += 3
                            if (haystack.contains(tok)) pts += 1
                            pts
                        }
                    }
                    item to score
                }
                .filter { it.second > 0 }
                .sortedWith(compareByDescending<Pair<CachedDocItem, Int>> { it.second }.thenByDescending { it.first.cachedAtMs })
                .take(limit)
                .map { it.first }
                .toList()
        }
    }

    fun findForLanguage(
        language: String,
        limit: Int = 5,
        allowStale: Boolean = true
    ): List<CachedDocItem> {
        val target = normalizeCategoryAlias(language)
        if (target.isBlank()) return emptyList()
        val now = clockMs()
        synchronized(lock) {
            refreshIfDiskChangedLocked()
            return urlEntries.values
                .asSequence()
                .filter { allowStale || now - it.cachedAtMs <= maxAgeMs }
                .filter { normalizeCategoryAlias(it.topic) == target }
                .sortedByDescending { it.cachedAtMs }
                .take(limit)
                .toList()
        }
    }

    fun urlEntryCount(): Int = synchronized(lock) { urlEntries.size }

    fun queryEntryCount(): Int = synchronized(lock) { queryEntries.size }

    fun clear() {
        synchronized(lock) {
            urlEntries.clear()
            queryEntries.clear()
            lastDiskModifiedMs = -1L
            runCatching {
                if (cacheFile.exists()) cacheFile.delete()
            }
        }
    }

    private fun mergeIfNewerOrRicher(existing: CachedDocItem?, incoming: CachedDocItem): CachedDocItem? {
        if (existing == null) return incoming
        val incomingWins = incoming.version > existing.version ||
            (incoming.version == existing.version && incoming.cachedAtMs > existing.cachedAtMs)
        val sameInstant = incoming.version == existing.version && incoming.cachedAtMs == existing.cachedAtMs

        if (!incomingWins && !sameInstant) {
            // Do not overwrite newer data with stale entry; only backfill missing metadata if empty
            val canBackfill = (existing.curatedTopicTitle.isBlank() && incoming.curatedTopicTitle.isNotBlank()) ||
                (existing.codeSnippet.isBlank() && incoming.codeSnippet.isNotBlank())
            return if (canBackfill) {
                existing.copy(
                    curatedTopicTitle = existing.curatedTopicTitle.ifBlank { incoming.curatedTopicTitle },
                    codeSnippet = existing.codeSnippet.ifBlank { incoming.codeSnippet }
                )
            } else {
                null
            }
        }
        return incoming.copy(
            curatedTopicTitle = incoming.curatedTopicTitle.ifBlank { existing.curatedTopicTitle },
            codeSnippet = incoming.codeSnippet.ifBlank { existing.codeSnippet },
            etag = incoming.etag.ifBlank { existing.etag },
            version = maxOf(existing.version, incoming.version)
        )
    }

    private fun trimUrlEntriesLocked() {
        while (urlEntries.size > maxUrlEntries) {
            val oldestKey = urlEntries.entries.firstOrNull()?.key ?: break
            urlEntries.remove(oldestKey)
        }
    }

    private fun trimQueryEntriesLocked() {
        while (queryEntries.size > maxQueryEntries) {
            val oldestKey = queryEntries.entries.firstOrNull()?.key ?: break
            queryEntries.remove(oldestKey)
        }
    }

    private fun refreshIfDiskChangedLocked() {
        if (!cacheFile.isFile) return
        val mod = cacheFile.lastModified()
        if (lastDiskModifiedMs >= 0L && mod != lastDiskModifiedMs) {
            loadFromDiskLocked()
        }
    }

    private fun loadFromDiskLocked() {
        urlEntries.clear()
        queryEntries.clear()
        if (!cacheFile.isFile) {
            lastDiskModifiedMs = -1L
            return
        }
        val parsed = runCatching {
            JSONObject(cacheFile.readText(Charsets.UTF_8))
        }.getOrNull() ?: run {
            lastDiskModifiedMs = cacheFile.lastModified()
            return
        }

        val urlsObj = parsed.optJSONObject("urls")
        if (urlsObj != null) {
            val keys = urlsObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val obj = urlsObj.optJSONObject(k) ?: continue
                val item = obj.toCachedDocItem() ?: continue
                urlEntries[k] = item
            }
        }

        val queriesObj = parsed.optJSONObject("queries")
        if (queriesObj != null) {
            val keys = queriesObj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val qObj = queriesObj.optJSONObject(k) ?: continue
                val storedAt = qObj.optLong("cachedAtMs", 0L)
                val arr = qObj.optJSONArray("items") ?: continue
                val list = buildList {
                    for (i in 0 until arr.length()) {
                        arr.optJSONObject(i)?.toCachedDocItem()?.let(::add)
                    }
                }
                if (list.isNotEmpty()) {
                    queryEntries[k] = storedAt to list
                }
            }
        }
        trimUrlEntriesLocked()
        trimQueryEntriesLocked()
        lastDiskModifiedMs = cacheFile.lastModified()
    }

    private fun saveToDiskLocked() {
        runCatching {
            val root = JSONObject().put("schemaVersion", CACHE_SCHEMA_VERSION)
            val urlsObj = JSONObject()
            urlEntries.forEach { (k, item) ->
                urlsObj.put(k, item.toJsonObject())
            }
            root.put("urls", urlsObj)

            val queriesObj = JSONObject()
            queryEntries.forEach { (k, pair) ->
                val arr = JSONArray()
                pair.second.forEach { arr.put(it.toJsonObject()) }
                queriesObj.put(
                    k,
                    JSONObject()
                        .put("cachedAtMs", pair.first)
                        .put("items", arr)
                )
            }
            root.put("queries", queriesObj)

            AtomicChecksumFileWriter.writeAtomicallyWithVerification(
                targetFile = cacheFile,
                content = root.toString()
            )
            lastDiskModifiedMs = cacheFile.lastModified()
        }
    }

    private fun CachedDocItem.toJsonObject(): JSONObject = JSONObject()
        .put("title", title.take(240))
        .put("topic", topic.take(64))
        .put("summary", summary.take(800))
        .put("codeSnippet", codeSnippet.take(1600))
        .put("sourceUrl", sourceUrl.take(500))
        .put("sourceName", sourceName.take(120))
        .put("curatedTopicTitle", curatedTopicTitle.take(180))
        .put("cachedAtMs", cachedAtMs)
        .put("version", version)
        .put("etag", etag.take(120))

    private fun JSONObject.toCachedDocItem(): CachedDocItem? {
        val url = optString("sourceUrl", "")
        val title = optString("title", "")
        if (url.isBlank() || title.isBlank()) return null
        return CachedDocItem(
            title = title,
            topic = optString("topic", "Code"),
            summary = optString("summary", ""),
            codeSnippet = optString("codeSnippet", ""),
            sourceUrl = url,
            sourceName = optString("sourceName", "Cached"),
            curatedTopicTitle = optString("curatedTopicTitle", ""),
            cachedAtMs = optLong("cachedAtMs", 0L),
            version = optLong("version", 1L).coerceAtLeast(1L),
            etag = optString("etag", "")
        )
    }

    companion object {
        const val FILE_NAME = "jarvis_offline_doc_cache.json"
        const val CACHE_SCHEMA_VERSION = 2
        const val DEFAULT_MAX_AGE_MS = 7L * 24L * 60L * 60L * 1000L
        const val DEFAULT_MAX_URL_ENTRIES = 60
        const val DEFAULT_MAX_QUERY_ENTRIES = 40
        private const val MAX_ITEMS_PER_QUERY = 8

        fun normalizeCategoryAlias(raw: String): String {
            return when (raw.trim().lowercase(Locale.US)) {
                "cpp", "c++", "cplusplus" -> "c++"
                "js", "javascript", "ecmascript" -> "javascript"
                "ts", "typescript" -> "typescript"
                "py", "python", "python3" -> "python"
                "kt", "kotlin", "android", "jetpack compose", "compose" -> "kotlin"
                "golang", "go" -> "go"
                "cyber", "cyber security", "cybersecurity", "owasp", "security", "web security" -> "cybersecurity"
                "sqlite", "postgres", "postgresql", "sql" -> "sql"
                "htm", "html", "html5" -> "html"
                "css", "css3" -> "css"
                "rs", "rust" -> "rust"
                "java" -> "java"
                else -> raw.trim().lowercase(Locale.US)
            }
        }

        fun normalizeQueryKey(query: String): String {
            return query.trim()
                .lowercase(Locale.US)
                .replace(Regex("[^a-z0-9\\u0980-\\u09ff+.#]+"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
        }

        fun normalizeUrlKey(rawUrl: String): String {
            val trimmed = rawUrl.trim()
            if (trimmed.isEmpty()) return ""
            return trimmed
                .substringBefore('#')
                .trimEnd('/')
                .lowercase(Locale.US)
        }
    }
}
