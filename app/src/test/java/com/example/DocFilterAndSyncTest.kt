package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.data.local.CachedDocItem
import com.example.data.local.OfflineDocCache
import com.example.data.remote.DocSearchService
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class DocFilterAndSyncTest {

    @Test
    fun `doc search catalog filtering enforces word boundaries, category aliases, and avoids 2-item truncation`() {
        val service = DocSearchService(websiteSafetyChecker = null)

        // Exact token matching: "java" must NOT match JavaScript MDN docs
        val javaUrls = service.filterOfficialCatalogUrls("java streams")
        assertTrue(javaUrls.any { it.contains("dev.java") })
        assertFalse(javaUrls.any { it.contains("JavaScript") })

        // Category alias "android" resolves to "kotlin" and returns all 4 Kotlin catalog docs (no .take(2) truncation)
        val androidUrls = service.filterOfficialCatalogUrls("", category = "android", limit = 10)
        assertEquals(4, androidUrls.size)
        assertTrue(androidUrls.any { it.contains("coroutines-guide") })
        assertTrue(androidUrls.any { it.contains("flow.html") })
        assertTrue(androidUrls.any { it.contains("compose") })
        assertTrue(androidUrls.any { it.contains("room") })

        // Strict category filtering excludes other languages even if keyword matches
        val cyberOnly = service.filterOfficialCatalogUrls("https", category = "owasp", limit = 10)
        assertTrue(cyberOnly.isNotEmpty())
        assertTrue(cyberOnly.all { it.contains("owasp.org") || it.contains("Web/Security") })

        // StackOverflow tag inference uses word boundaries
        assertEquals("javascript", service.inferStackOverflowTag("javascript promises tutorial"))
        assertEquals("java", service.inferStackOverflowTag("java records stream api"))
        assertEquals("security", service.inferStackOverflowTag("owasp cybersecurity xss"))
        assertEquals("c++", service.inferStackOverflowTag("c++ vector smart pointer"))
        assertEquals("kotlin", service.inferStackOverflowTag("android coroutines flow"))
    }

    @Test
    fun `offline cache syncMerge resolves version conflicts safely, preserves metadata, and persists schema v2`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cacheFile = File(context.filesDir, "test_sync_cache_${System.nanoTime()}.json")
        try {
            var nowMs = 5_000_000L
            val cache = OfflineDocCache(
                cacheFile = cacheFile,
                maxAgeMs = 60_000L,
                maxUrlEntries = 10,
                maxQueryEntries = 10,
                clockMs = { nowMs }
            )

            val url = "https://kotlinlang.org/docs/coroutines-guide.html"
            val initial = CachedDocItem(
                title = "Coroutines v1",
                topic = "Kotlin",
                summary = "Initial summary.",
                codeSnippet = "suspend fun a() = 1",
                sourceUrl = url,
                sourceName = "kotlinlang.org",
                curatedTopicTitle = "Structured Concurrency",
                cachedAtMs = nowMs,
                version = 1L,
                etag = "etag-v1"
            )
            assertTrue(cache.putUrl(url, initial))

            // Newer version wins while preserving non-blank curatedTopicTitle and codeSnippet if blank in incoming
            val newer = initial.copy(
                title = "Coroutines v2",
                summary = "Updated guide.",
                codeSnippet = "",
                curatedTopicTitle = "",
                cachedAtMs = nowMs + 5_000L,
                version = 2L,
                etag = "etag-v2"
            )
            val merge1 = cache.syncMerge(listOf(newer))
            assertEquals(0, merge1.inserted)
            assertEquals(1, merge1.updated)
            assertEquals(0, merge1.skippedStale)

            val afterNewer = cache.getUrl(url)
            assertNotNull(afterNewer)
            assertEquals("Coroutines v2", afterNewer!!.title)
            assertEquals("Structured Concurrency", afterNewer.curatedTopicTitle)
            assertEquals("suspend fun a() = 1", afterNewer.codeSnippet)
            assertEquals(2L, afterNewer.version)
            assertEquals("etag-v2", afterNewer.etag)

            // Older/stale entry with same metadata is rejected and does NOT overwrite v2
            val stale = initial.copy(
                title = "Coroutines OLD",
                summary = "Stale summary.",
                cachedAtMs = nowMs - 10_000L,
                version = 1L
            )
            assertFalse(cache.putUrl(url, stale))
            val merge2 = cache.syncMerge(listOf(stale))
            assertEquals(1, merge2.skippedStale)
            assertEquals("Coroutines v2", cache.getUrl(url)!!.title)

            // Persisted JSON uses schemaVersion = 2
            val root = JSONObject(cacheFile.readText(Charsets.UTF_8))
            assertEquals(2, root.getInt("schemaVersion"))
        } finally {
            cacheFile.delete()
        }
    }

    @Test
    fun `offline cache filters queries by category alias, refreshes from latest URL version, and prunes expired entries`(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cacheFile = File(context.filesDir, "test_prune_cache_${System.nanoTime()}.json")
        try {
            var nowMs = 1_000_000L
            val cache = OfflineDocCache(
                cacheFile = cacheFile,
                maxAgeMs = 10_000L,
                maxUrlEntries = 10,
                maxQueryEntries = 10,
                clockMs = { nowMs }
            )

            val jsDoc = CachedDocItem(
                title = "MDN Promises",
                topic = "JavaScript",
                summary = "Async promises guide.",
                codeSnippet = "Promise.resolve(1)",
                sourceUrl = "https://developer.mozilla.org/promises",
                sourceName = "developer.mozilla.org",
                cachedAtMs = nowMs,
                version = 1L
            )
            val pyDoc = CachedDocItem(
                title = "Python Asyncio",
                topic = "Python",
                summary = "Async event loops.",
                codeSnippet = "async def run(): pass",
                sourceUrl = "https://docs.python.org/asyncio",
                sourceName = "docs.python.org",
                cachedAtMs = nowMs,
                version = 1L
            )
            cache.putQuery("async programming", listOf(jsDoc, pyDoc))

            // Category alias "js" filters down to JavaScript item only
            val jsOnly = cache.getQuery("async programming", category = "js")
            assertEquals(1, jsOnly.size)
            assertEquals("JavaScript", jsOnly.first().topic)

            // Updating URL entry with newer version is immediately reflected in getQuery
            cache.putUrl(jsDoc.sourceUrl, jsDoc.copy(title = "MDN Promises Updated", version = 2L))
            val refreshed = cache.getQuery("async programming", category = "js")
            assertEquals("MDN Promises Updated", refreshed.single().title)

            // Advance clock past TTL, add a fresh doc, then pruneExpired removes only stale entries
            nowMs += 20_000L
            val freshDoc = CachedDocItem(
                title = "Fresh Kotlin Flow",
                topic = "Kotlin",
                summary = "Cold streams.",
                codeSnippet = "flow { emit(1) }",
                sourceUrl = "https://kotlinlang.org/docs/flow.html",
                sourceName = "kotlinlang.org",
                cachedAtMs = nowMs,
                version = 1L
            )
            cache.putUrl(freshDoc.sourceUrl, freshDoc)

            val removed = cache.pruneExpired()
            assertEquals(3, removed) // 2 expired URLs + 1 expired query snapshot
            assertEquals(1, cache.urlEntryCount())
            assertEquals(0, cache.queryEntryCount())
            assertNotNull(cache.getUrl(freshDoc.sourceUrl, allowStale = false))

            // Category-filtered fuzzy lookup works offline with alias normalization
            val service = DocSearchService(
                websiteSafetyChecker = null,
                offlineCache = cache,
                isOnlineProvider = { false }
            )
            val offlineResult = service.searchOnlineDocs("flow", category = "android")
            assertTrue(offlineResult.isSuccess)
            assertEquals(freshDoc.sourceUrl, offlineResult.getOrThrow().single().sourceUrl)
        } finally {
            cacheFile.delete()
        }
    }
}
