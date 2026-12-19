package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.agent.AppDiagnosticsMonitor
import com.example.agent.LearnedCodeRegistry
import com.example.agent.MemoryNotesManager
import com.example.agent.WebBuildEvent
import com.example.agent.WebProjectBuilder
import com.example.data.local.AppPreferences
import com.example.data.local.CachedDocItem
import com.example.data.local.JarvisDatabase
import com.example.data.local.JarvisRepository
import com.example.data.local.KnowledgeNoteEntity
import com.example.data.local.OfflineDocCache
import com.example.data.local.SecureKeyStore
import com.example.data.remote.CodeDiscoveryOutcome
import com.example.data.remote.DocSearchService
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OfflineCacheFallbackTest {

    @Test
    fun `offline doc cache persists entries, evicts oldest, supports stale fallback, and recovers from corruption`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cacheFile = File(context.filesDir, "test_offline_cache_${System.nanoTime()}.json")
        try {
            var nowMs = 1_000_000L
            val cache = OfflineDocCache(
                cacheFile = cacheFile,
                maxAgeMs = 60_000L,
                maxUrlEntries = 2,
                maxQueryEntries = 2,
                clockMs = { nowMs }
            )

            val doc1 = CachedDocItem(
                title = "Kotlin Coroutines Guide",
                topic = "Kotlin",
                summary = "Structured concurrency and suspend functions.",
                codeSnippet = "suspend fun fetch() = 42",
                sourceUrl = "https://kotlinlang.org/docs/coroutines-guide.html",
                sourceName = "kotlinlang.org"
            )
            val doc2 = CachedDocItem(
                title = "Python Asyncio",
                topic = "Python",
                summary = "Async await event loops in Python.",
                codeSnippet = "async def main(): pass",
                sourceUrl = "https://docs.python.org/3/library/asyncio.html",
                sourceName = "docs.python.org"
            )
            val doc3 = CachedDocItem(
                title = "JavaScript Promises",
                topic = "JavaScript",
                summary = "Async fetch chains using Promise.",
                codeSnippet = "const p = Promise.resolve(1);",
                sourceUrl = "https://developer.mozilla.org/promises",
                sourceName = "developer.mozilla.org"
            )

            cache.putUrl(doc1.sourceUrl, doc1)
            nowMs += 10_000L
            cache.putUrl(doc2.sourceUrl, doc2)
            nowMs += 10_000L
            cache.putUrl(doc3.sourceUrl, doc3)

            // Bounded eviction keeps only newest 2 entries
            assertEquals(2, cache.urlEntryCount())
            assertNull(cache.getUrl(doc1.sourceUrl))
            assertNotNull(cache.getUrl(doc2.sourceUrl))
            assertNotNull(cache.getUrl(doc3.sourceUrl))

            // Save query entry and reload from disk
            cache.putQuery("python asyncio", listOf(doc2))
            val reloaded = OfflineDocCache(
                cacheFile = cacheFile,
                maxAgeMs = 60_000L,
                maxUrlEntries = 2,
                maxQueryEntries = 2,
                clockMs = { nowMs + 120_000L }
            )
            assertTrue(reloaded.getQuery("python asyncio", allowStale = false).isEmpty())
            assertEquals(1, reloaded.getQuery("python asyncio", allowStale = true).size)
            val fuzzyMatches = reloaded.findMatching("async event loops", allowStale = true)
            assertTrue(fuzzyMatches.isNotEmpty())
            assertEquals(doc2.sourceUrl, fuzzyMatches.first().sourceUrl)
            assertEquals(1, reloaded.findForLanguage("JavaScript", allowStale = true).size)

            // Corrupted JSON recovers cleanly without crashing
            cacheFile.writeText("{not valid json!!!", Charsets.UTF_8)
            val recovered = OfflineDocCache(cacheFile)
            assertEquals(0, recovered.urlEntryCount())
            assertEquals(0, recovered.queryEntryCount())
        } finally {
            cacheFile.delete()
        }
    }

    @Test
    fun `doc search falls back to offline cache when unreachable and still blocks non-https`(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val cacheFile = File(context.filesDir, "test_doc_search_cache_${System.nanoTime()}.json")
        try {
            val cache = OfflineDocCache(cacheFile)
            val cachedUrl = "https://kotlinlang.invalid/docs/flow.html"
            cache.putUrl(
                cachedUrl,
                CachedDocItem(
                    title = "Kotlin Flow Guide",
                    topic = "Kotlin",
                    summary = "Cold asynchronous data streams with Flow.",
                    codeSnippet = "fun numbers(): Flow<Int> = flow { emit(1) }",
                    sourceUrl = cachedUrl,
                    sourceName = "kotlinlang.invalid"
                )
            )
            cache.putQuery(
                "kotlin flow",
                listOf(
                    CachedDocItem(
                        title = "Kotlin Flow Guide",
                        topic = "Kotlin",
                        summary = "Cold asynchronous data streams with Flow.",
                        codeSnippet = "fun numbers(): Flow<Int> = flow { emit(1) }",
                        sourceUrl = cachedUrl,
                        sourceName = "kotlinlang.invalid"
                    )
                )
            )

            val service = DocSearchService(
                websiteSafetyChecker = null,
                offlineCache = cache,
                isOnlineProvider = { false }
            )

            // 1. Direct HTTPS URL falls back instantly to cached copy when offline
            val directRes = service.searchOnlineDocs(cachedUrl)
            assertTrue("Expected offline cache fallback for unreachable URL", directRes.isSuccess)
            val directItem = directRes.getOrThrow().single()
            assertEquals("Kotlin Flow Guide", directItem.title)
            assertTrue(directItem.fromOfflineCache)

            // 2. Query offline fallback returns cached query results marked fromOfflineCache
            val queryRes = service.searchOnlineDocs("kotlin flow")
            assertTrue("Expected offline cache fallback for query", queryRes.isSuccess)
            assertTrue(queryRes.getOrThrow().all { it.fromOfflineCache })

            // 3. Uncached query returns clean error when offline
            val missRes = service.searchOnlineDocs("totally uncached rust lifetimes topic")
            assertTrue(missRes.isFailure)

            // 4. Uncached HTTP URL is still blocked immediately for safety even offline
            val httpRes = service.searchOnlineDocs("http://example.invalid/insecure")
            assertTrue(httpRes.isFailure)
            assertTrue(httpRes.exceptionOrNull()?.message.orEmpty().contains("HTTPS"))

            // 5. Discovery offline fallback skips already-learned docs and returns fresh cached item
            val regFile = File(context.filesDir, "test_reg_offline_${System.nanoTime()}.json")
            try {
                val reg = LearnedCodeRegistry(regFile)
                val outcome = service.discoverNextNewCodeForLanguage(
                    language = "Kotlin",
                    registry = reg,
                    preferLowData = true
                )
                assertTrue(
                    "Expected offline cached Kotlin doc, got $outcome",
                    outcome is CodeDiscoveryOutcome.Found && outcome.doc.fromOfflineCache
                )
            } finally {
                regFile.delete()
            }
        } finally {
            cacheFile.delete()
        }
    }

    @Test
    fun `room repository provides local fallback notes and web project builder replays cached project offline`(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val db = JarvisDatabase.getInstance(context)
        val repo = JarvisRepository(db.jarvisDao())

        val noteId = repo.saveNote(
            KnowledgeNoteEntity(
                title = "Offline Fallback Pattern",
                topic = "Kotlin",
                summary = "Serve cached JSON notes when the network request throws IOException.",
                codeSnippet = "cache.getUrl(url, allowStale = true)",
                sourceUrl = "https://example.org/offline",
                sourceName = "Local Vault"
            )
        )
        try {
            val matches = repo.findRelevantNotes("offline fallback cache", limit = 3)
            assertTrue(matches.any { it.id == noteId })
        } finally {
            repo.deleteNote(noteId)
        }

        // Seed a locally built project and verify offline replay works with NO API key configured
        val keyStore = SecureKeyStore(context)
        val prefs = AppPreferences(context)
        val memory = MemoryNotesManager(context)
        val builder = WebProjectBuilder(context, keyStore, prefs, memory)
        val slug = "offline_cached_demo_${System.nanoTime()}"
        val projDir = File(builder.getProjectsRootDir(), slug).apply { mkdirs() }
        try {
            val promptText = "build offline pong demo"
            File(projDir, "index.html").writeText(
                "<!DOCTYPE html><html><head><title>Offline Pong</title></head><body><canvas id='c'></canvas><script>console.log('ok')</script></body></html>",
                Charsets.UTF_8
            )
            File(projDir, "meta.json").writeText(
                JSONObject()
                    .put("title", "Offline Pong")
                    .put("prompt", promptText)
                    .put("promptKey", WebProjectBuilder.normalizePromptKey(promptText))
                    .put("createdAt", System.currentTimeMillis())
                    .toString(),
                Charsets.UTF_8
            )
            // Also seed a corrupted meta.json directory to verify refreshProjectsList never crashes
            val badDir = File(builder.getProjectsRootDir(), "corrupt_meta_${System.nanoTime()}").apply { mkdirs() }
            File(badDir, "index.html").writeText("<html><body>ok</body></html>", Charsets.UTF_8)
            File(badDir, "meta.json").writeText("{corrupted", Charsets.UTF_8)

            builder.refreshProjectsList()
            val events = builder.streamBuildWebProject(promptText).toList()
            val completed = events.filterIsInstance<WebBuildEvent.Completed>().singleOrNull()
            assertNotNull("Expected cached offline project replay", completed)
            assertTrue(completed!!.fromCache)
            assertEquals("Offline Pong", completed.project.title)

            badDir.deleteRecursively()
        } finally {
            projDir.deleteRecursively()
            builder.refreshProjectsList()
        }
    }
}
