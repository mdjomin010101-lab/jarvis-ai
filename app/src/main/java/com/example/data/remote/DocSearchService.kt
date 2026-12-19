package com.example.data.remote

import com.example.agent.LearnedCodeRegistry
import com.example.agent.WebsiteSafetyChecker
import com.example.data.local.CachedDocItem
import com.example.data.local.OfflineDocCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

data class DocSearchResult(
    val title: String,
    val topic: String,
    val summary: String,
    val codeSnippet: String,
    val sourceUrl: String,
    val sourceName: String,
    val curatedTopicTitle: String = "",
    val fromOfflineCache: Boolean = false
)

data class LanguageTopicSource(
    val language: String,
    val stackOverflowTag: String,
    val topicTitle: String,
    val searchQuery: String,
    val candidateUrls: List<String>
)

sealed interface CodeDiscoveryOutcome {
    data class Found(val doc: DocSearchResult) : CodeDiscoveryOutcome
    data object Exhausted : CodeDiscoveryOutcome
    data class NetworkError(val message: String) : CodeDiscoveryOutcome
}

class DocSearchService(
    private val websiteSafetyChecker: WebsiteSafetyChecker? = null,
    private val offlineCache: OfflineDocCache? = null,
    private val isOnlineProvider: () -> Boolean = { true }
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private data class OfficialDocEntry(
        val keywords: List<String>,
        val title: String,
        val topic: String,
        val url: String,
        val sourceName: String
    )

    private val officialDocsCatalog = listOf(
        OfficialDocEntry(
            keywords = listOf("coroutine", "coroutines", "suspend", "launch", "async", "dispatcher"),
            title = "Kotlin Coroutines Guide",
            topic = "Kotlin",
            url = "https://kotlinlang.org/docs/coroutines-guide.html",
            sourceName = "kotlinlang.org"
        ),
        OfficialDocEntry(
            keywords = listOf("flow", "stateflow", "sharedflow", "collect", "emit"),
            title = "Kotlin Asynchronous Flow",
            topic = "Kotlin",
            url = "https://kotlinlang.org/docs/flow.html",
            sourceName = "kotlinlang.org"
        ),
        OfficialDocEntry(
            keywords = listOf("compose", "jetpack compose", "composable", "state", "remember", "modifier"),
            title = "Thinking in Compose",
            topic = "Kotlin",
            url = "https://developer.android.com/develop/ui/compose/mental-model",
            sourceName = "developer.android.com"
        ),
        OfficialDocEntry(
            keywords = listOf("room", "dao", "entity", "database", "sqlite"),
            title = "Save data in a local database using Room",
            topic = "Kotlin",
            url = "https://developer.android.com/training/data-storage/room",
            sourceName = "developer.android.com"
        ),
        OfficialDocEntry(
            keywords = listOf("python", "list comprehension", "asyncio", "decorator", "dictionary"),
            title = "Python Data Structures",
            topic = "Python",
            url = "https://docs.python.org/3/tutorial/datastructures.html",
            sourceName = "docs.python.org"
        ),
        OfficialDocEntry(
            keywords = listOf("javascript", "promise", "async", "await", "fetch", "closure"),
            title = "MDN Using Promises",
            topic = "JavaScript",
            url = "https://developer.mozilla.org/en-US/docs/Web/JavaScript/Guide/Using_promises",
            sourceName = "developer.mozilla.org"
        ),
        OfficialDocEntry(
            keywords = listOf("java", "stream", "lambda", "collections", "records"),
            title = "Java Streams & Lambdas",
            topic = "Java",
            url = "https://dev.java/learn/api/streams/",
            sourceName = "dev.java"
        ),
        OfficialDocEntry(
            keywords = listOf("c++", "cpp", "vector", "smart pointer", "unique_ptr", "stl"),
            title = "C++ std::vector Reference",
            topic = "C++",
            url = "https://en.cppreference.com/w/cpp/container/vector",
            sourceName = "en.cppreference.com"
        ),
        OfficialDocEntry(
            keywords = listOf("sql", "select", "join", "group by", "cte", "window"),
            title = "SQLite SELECT Syntax & Queries",
            topic = "SQL",
            url = "https://www.sqlite.org/lang_select.html",
            sourceName = "sqlite.org"
        ),
        OfficialDocEntry(
            keywords = listOf("css", "grid", "flexbox", "animation", "selector"),
            title = "MDN CSS Grid Layout",
            topic = "CSS",
            url = "https://developer.mozilla.org/en-US/docs/Web/CSS/CSS_grid_layout/Basic_concepts_of_grid_layout",
            sourceName = "developer.mozilla.org"
        ),
        OfficialDocEntry(
            keywords = listOf("cybersecurity", "cyber security", "owasp", "xss", "sql injection", "csrf", "security"),
            title = "OWASP Top 10 Web Application Security Risks",
            topic = "Cybersecurity",
            url = "https://owasp.org/www-project-top-ten/",
            sourceName = "owasp.org"
        ),
        OfficialDocEntry(
            keywords = listOf("web security", "cors", "csp", "https", "tls", "authentication"),
            title = "MDN Web Security Guidelines",
            topic = "Cybersecurity",
            url = "https://developer.mozilla.org/en-US/docs/Web/Security",
            sourceName = "developer.mozilla.org"
        )
    )

    fun getOrderedCandidateBrowserUrls(
        language: String,
        registry: LearnedCodeRegistry
    ): List<String> {
        val topics = MULTI_LANGUAGE_SOURCES.filter { it.language.equals(language, ignoreCase = true) }
        val result = mutableListOf<String>()
        if (topics.isNotEmpty()) {
            val start = registry.getTopicOffset(language) % topics.size
            val ordered = (topics.indices).map { topics[(start + it) % topics.size] }
            for (topic in ordered) {
                topic.candidateUrls.filterNot { registry.isUrlLearned(it) }.forEach { result.add(it) }
            }
            val currentTopic = ordered.first()
            result.add(
                "https://stackoverflow.com/questions/tagged/${
                    URLEncoder.encode(currentTopic.stackOverflowTag, "UTF-8")
                }?tab=Votes"
            )
        } else {
            result.add(
                "https://stackoverflow.com/questions/tagged/${
                    URLEncoder.encode(language.lowercase(), "UTF-8")
                }"
            )
        }
        return result.distinct()
    }

    fun previewBrowserTargetForLanguage(
        language: String,
        registry: LearnedCodeRegistry
    ): String {
        val topics = MULTI_LANGUAGE_SOURCES.filter { it.language.equals(language, ignoreCase = true) }
        if (topics.isNotEmpty()) {
            val start = registry.getTopicOffset(language) % topics.size
            val ordered = (topics.indices).map { topics[(start + it) % topics.size] }
            for (topic in ordered) {
                val unlearnedUrl = topic.candidateUrls.firstOrNull { !registry.isUrlLearned(it) }
                if (unlearnedUrl != null) return unlearnedUrl
            }
            val currentTopic = ordered.first()
            return "https://stackoverflow.com/questions/tagged/${
                URLEncoder.encode(currentTopic.stackOverflowTag, "UTF-8")
            }?tab=Votes"
        }
        return "https://stackoverflow.com/questions/tagged/${
            URLEncoder.encode(language.lowercase(), "UTF-8")
        }"
    }

    /**
     * Searches diverse curated sites + Stack Overflow + GitHub public repos for NEW code
     * in [language] that is NOT present in [registry] by URL or short code hash.
     * Every candidate website is verified by [websiteSafetyChecker] BEFORE opening or learning.
     */
    suspend fun discoverNextNewCodeForLanguage(
        language: String,
        registry: LearnedCodeRegistry,
        preferLowData: Boolean,
        onSiteSafetyVerdict: ((url: String, isSafe: Boolean, reason: String) -> Unit)? = null
    ): CodeDiscoveryOutcome = withContext(Dispatchers.IO) {
        val topics = MULTI_LANGUAGE_SOURCES.filter { it.language.equals(language, ignoreCase = true) }
        if (topics.isEmpty()) return@withContext CodeDiscoveryOutcome.Exhausted

        if (!isOnlineProvider()) {
            val cachedFallback = offlineCache
                ?.findForLanguage(language, limit = 6, allowStale = true)
                .orEmpty()
                .map { it.toDocSearchResult(fromCache = true) }
                .firstOrNull { doc ->
                    doc.codeSnippet.length >= 18 &&
                        !registry.isAlreadyLearned(
                            rawUrl = doc.sourceUrl,
                            codeSnippet = doc.codeSnippet,
                            fallbackText = doc.title,
                            language = language,
                            topicTitle = doc.curatedTopicTitle.ifBlank { doc.title }
                        )
                }
            return@withContext if (cachedFallback != null) {
                registry.advanceTopicOffset(language)
                CodeDiscoveryOutcome.Found(cachedFallback)
            } else {
                CodeDiscoveryOutcome.NetworkError("ইন্টারনেট সংযোগ নেই।")
            }
        }

        val startOffset = registry.getTopicOffset(language) % topics.size
        val rotatedTopics = topics.indices.map { topics[(startOffset + it) % topics.size] }
        var hadNetworkFailure = false
        var lastErrorMsg = ""

        // 1. Try unlearned curated topics & URLs across varied sites (skipping already-learned topics)
        val unlearnedTopics = rotatedTopics.filterNot { registry.isTopicLearned(it.language, it.topicTitle) }
            .ifEmpty { rotatedTopics }
        for (topic in unlearnedTopics) {
            for (url in topic.candidateUrls) {
                if (registry.isUrlLearned(url)) continue
                val res = fetchDirectUrl(
                    rawUrl = url,
                    overrideTopic = topic.language,
                    curatedTopicTitle = topic.topicTitle,
                    maxBytes = if (preferLowData) LOW_DATA_MAX_BYTES else STANDARD_MAX_BYTES,
                    onSiteSafetyVerdict = onSiteSafetyVerdict
                )
                res.onSuccess { doc ->
                    if (doc.codeSnippet.length >= 18 &&
                        !registry.isAlreadyLearned(
                            rawUrl = doc.sourceUrl,
                            codeSnippet = doc.codeSnippet,
                            fallbackText = doc.title,
                            language = topic.language,
                            topicTitle = topic.topicTitle
                        )
                    ) {
                        registry.advanceTopicOffset(language)
                        return@withContext CodeDiscoveryOutcome.Found(doc.copy(curatedTopicTitle = topic.topicTitle))
                    }
                }.onFailure { err ->
                    hadNetworkFailure = true
                    lastErrorMsg = err.message ?: "নেটওয়ার্ক ত্রুটি"
                }
            }
        }

        // 2. Live multi-page Stack Overflow search for the language & rotated topics
        val pageStart = registry.getPageOffset(language)
        val maxPagesToProbe = if (preferLowData) 2 else 3
        val pageSize = if (preferLowData) 5 else 8
        for (topic in rotatedTopics.take(2)) {
            for (pageOffset in 0 until maxPagesToProbe) {
                val page = pageStart + pageOffset
                if (page > MAX_LIVE_SEARCH_PAGES) break
                val soRes = searchStackOverflow(
                    query = topic.searchQuery,
                    languageTag = topic.stackOverflowTag,
                    overrideTopic = topic.language,
                    page = page,
                    pageSize = pageSize
                )
                soRes.onSuccess { items ->
                    for (item in items) {
                        if (item.codeSnippet.length < 18 ||
                            registry.isAlreadyLearned(
                                rawUrl = item.sourceUrl,
                                codeSnippet = item.codeSnippet,
                                fallbackText = item.title,
                                language = topic.language,
                                topicTitle = item.curatedTopicTitle.ifBlank { item.title }
                            )
                        ) {
                            continue
                        }
                        if (verifyUrlSafetyIfAvailable(item.sourceUrl, topic.language, onSiteSafetyVerdict)) {
                            registry.advancePageOffset(language)
                            registry.advanceTopicOffset(language)
                            return@withContext CodeDiscoveryOutcome.Found(item)
                        }
                    }
                }.onFailure { err ->
                    hadNetworkFailure = true
                    lastErrorMsg = err.message ?: "StackOverflow সার্চ ব্যর্থ"
                }
            }
        }

        // 3. Fallback: Search public GitHub repositories/README code snippets for this language
        val ghPage = ((pageStart - 1) % 5) + 1
        val ghTopic = rotatedTopics.first()
        val ghRes = searchGitHubCodeExamples(
            language = ghTopic.language,
            query = ghTopic.searchQuery,
            page = ghPage,
            perPage = if (preferLowData) 4 else 6
        )
        ghRes.onSuccess { items ->
            for (item in items) {
                if ((item.codeSnippet.length < 18 && item.summary.length < 40) ||
                    registry.isAlreadyLearned(
                        rawUrl = item.sourceUrl,
                        codeSnippet = item.codeSnippet,
                        fallbackText = item.title,
                        language = ghTopic.language,
                        topicTitle = item.curatedTopicTitle.ifBlank { item.title }
                    )
                ) {
                    continue
                }
                if (verifyUrlSafetyIfAvailable(item.sourceUrl, ghTopic.language, onSiteSafetyVerdict)) {
                    registry.advancePageOffset(language)
                    return@withContext CodeDiscoveryOutcome.Found(item)
                }
            }
        }.onFailure { err ->
            hadNetworkFailure = true
            lastErrorMsg = err.message ?: "GitHub সার্চ ব্যর্থ"
        }

        if (hadNetworkFailure) {
            val cachedFallback = offlineCache
                ?.findForLanguage(language, limit = 6, allowStale = true)
                .orEmpty()
                .map { it.toDocSearchResult(fromCache = true) }
                .firstOrNull { doc ->
                    doc.codeSnippet.length >= 18 &&
                        !registry.isAlreadyLearned(
                            rawUrl = doc.sourceUrl,
                            codeSnippet = doc.codeSnippet,
                            fallbackText = doc.title,
                            language = language,
                            topicTitle = doc.curatedTopicTitle.ifBlank { doc.title }
                        )
                }
            if (cachedFallback != null) {
                registry.advanceTopicOffset(language)
                CodeDiscoveryOutcome.Found(cachedFallback)
            } else {
                CodeDiscoveryOutcome.NetworkError(lastErrorMsg.ifBlank { "ইন্টারনেট সংযোগ পরীক্ষা করুন।" })
            }
        } else {
            CodeDiscoveryOutcome.Exhausted
        }
    }

    suspend fun searchOnlineDocs(
        query: String,
        category: String? = null,
        maxResults: Int = DEFAULT_MAX_RESULTS,
        onSiteSafetyVerdict: ((url: String, isSafe: Boolean, reason: String) -> Unit)? = null
    ): Result<List<DocSearchResult>> = withContext(Dispatchers.IO) {
        val trimmed = WebsiteSafetyChecker.stripBypassDirectivesFromQuery(query).trim()
        if (trimmed.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("অনুসন্ধানের জন্য একটি বিষয় বা URL লিখুন।"))
        }

        val normalizedCategory = category?.let(OfflineDocCache::normalizeCategoryAlias)?.takeIf { it.isNotBlank() }
        val effectiveLimit = maxResults.coerceIn(1, 30)

        if (trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true)
        ) {
            return@withContext fetchDirectUrl(
                rawUrl = trimmed,
                overrideTopic = category?.takeIf { it.isNotBlank() },
                onSiteSafetyVerdict = onSiteSafetyVerdict
            ).map { listOf(it) }
        }

        if (!isOnlineProvider()) {
            val cachedResults = offlineCache?.getQuery(trimmed, allowStale = true, category = normalizedCategory)
                ?.takeIf { it.isNotEmpty() }
                ?: offlineCache?.findMatching(
                    query = trimmed,
                    limit = effectiveLimit,
                    allowStale = true,
                    category = normalizedCategory
                ).orEmpty()
            return@withContext if (cachedResults.isNotEmpty()) {
                Result.success(cachedResults.take(effectiveLimit).map { it.toDocSearchResult(fromCache = true) })
            } else {
                Result.failure(IOException("ইন্টারনেট সংযোগ নেই এবং অফলাইন ক্যাশে কোনো ফলাফল পাওয়া যায়নি।"))
            }
        }

        val combined = mutableListOf<DocSearchResult>()
        val errors = mutableListOf<String>()

        val lower = trimmed.lowercase()
        val matchingOfficial = filterOfficialCatalog(lower, normalizedCategory, effectiveLimit)

        for (entry in matchingOfficial) {
            fetchDirectUrl(
                rawUrl = entry.url,
                overrideTopic = entry.topic,
                overrideSource = entry.sourceName,
                onSiteSafetyVerdict = onSiteSafetyVerdict
            )
                .onSuccess { combined.add(it) }
                .onFailure { errors.add("${entry.sourceName}: ${it.message}") }
        }

        val inferredTag = normalizedCategory?.let(::categoryToStackOverflowTag) ?: inferStackOverflowTag(lower)
        searchStackOverflow(
            query = trimmed,
            languageTag = inferredTag,
            overrideTopic = category?.takeIf { it.isNotBlank() },
            pageSize = effectiveLimit.coerceIn(5, 15)
        )
            .onSuccess { items ->
                for (item in items) {
                    if (normalizedCategory != null &&
                        OfflineDocCache.normalizeCategoryAlias(item.topic) != normalizedCategory
                    ) {
                        continue
                    }
                    if (verifyUrlSafetyIfAvailable(item.sourceUrl, item.topic, onSiteSafetyVerdict)) {
                        combined.add(item)
                    }
                }
            }
            .onFailure { errors.add("StackOverflow: ${it.message}") }

        val filtered = combined
            .filter {
                normalizedCategory == null ||
                    OfflineDocCache.normalizeCategoryAlias(it.topic) == normalizedCategory
            }
            .distinctBy { OfflineDocCache.normalizeUrlKey(it.sourceUrl) }
            .take(effectiveLimit)

        if (filtered.isEmpty()) {
            val cachedResults = offlineCache?.getQuery(trimmed, allowStale = true, category = normalizedCategory)
                ?.takeIf { it.isNotEmpty() }
                ?: offlineCache?.findMatching(
                    query = trimmed,
                    limit = effectiveLimit,
                    allowStale = true,
                    category = normalizedCategory
                ).orEmpty()
            if (cachedResults.isNotEmpty()) {
                Result.success(cachedResults.take(effectiveLimit).map { it.toDocSearchResult(fromCache = true) })
            } else {
                val detail = errors.firstOrNull() ?: "কোনো ফলাফল পাওয়া যায়নি।"
                Result.failure(IOException("অনলাইন ডকুমেন্টেশন পাওয়া যায়নি: $detail"))
            }
        } else {
            // Only cache unfiltered full query snapshots under the bare query key; category queries use scoped key
            val cacheKey = if (normalizedCategory != null) "$trimmed [cat:$normalizedCategory]" else trimmed
            offlineCache?.putQuery(cacheKey, filtered.map { it.toCachedItem() })
            Result.success(filtered)
        }
    }

    internal fun filterOfficialCatalogUrls(query: String, category: String? = null, limit: Int = DEFAULT_MAX_RESULTS): List<String> {
        val normCategory = category?.let(OfflineDocCache::normalizeCategoryAlias)?.takeIf { it.isNotBlank() }
        return filterOfficialCatalog(query.trim().lowercase(), normCategory, limit).map { it.url }
    }

    private fun filterOfficialCatalog(
        lowerQuery: String,
        normalizedCategory: String?,
        limit: Int
    ): List<OfficialDocEntry> {
        val queryTokens = lowerQuery
            .split(Regex("[^a-z0-9+#]+"))
            .filter { it.isNotBlank() }
            .toSet()

        return officialDocsCatalog
            .filter { entry ->
                normalizedCategory == null ||
                    OfflineDocCache.normalizeCategoryAlias(entry.topic) == normalizedCategory
            }
            .map { entry ->
                val titleLower = entry.title.lowercase()
                val topicNorm = OfflineDocCache.normalizeCategoryAlias(entry.topic)
                var score = 0
                if (normalizedCategory != null && topicNorm == normalizedCategory) score += 2
                for (kw in entry.keywords) {
                    val kwLower = kw.lowercase()
                    if (kwLower.contains(' ')) {
                        if (lowerQuery.contains(kwLower)) score += 5
                    } else if (kwLower in queryTokens) {
                        score += 4
                    } else if (kwLower.length >= 4 && queryTokens.any {
                            it.length >= 4 && (
                                it == "${kwLower}s" || kwLower == "${it}s" ||
                                    it == "${kwLower}es" || kwLower == "${it}es" ||
                                    (kwLower.length >= 6 && it.length >= 6 && (it.contains(kwLower) || kwLower.contains(it)))
                                )
                        }
                    ) {
                        score += 2
                    }
                }
                if (queryTokens.any { tok -> tok.length >= 2 && containsWordToken(titleLower, tok) }) {
                    score += 3
                }
                if (normalizedCategory == null && topicNorm in queryTokens) {
                    score += 3
                }
                entry to score
            }
            .filter { (_, score) -> if (normalizedCategory != null && queryTokens.isEmpty()) score >= 2 else score >= 3 }
            .sortedByDescending { it.second }
            .take(limit)
            .map { it.first }
    }

    private fun containsWordToken(haystack: String, token: String): Boolean {
        val escaped = Regex.escape(token)
        return Regex("(^|[^a-z0-9+#])$escaped([^a-z0-9+#]|$)").containsMatchIn(haystack)
    }

    private fun categoryToStackOverflowTag(normalizedCategory: String): String = when (normalizedCategory) {
        "cybersecurity" -> "security"
        else -> normalizedCategory
    }

    private suspend fun verifyUrlSafetyIfAvailable(
        url: String,
        purpose: String,
        onSiteSafetyVerdict: ((url: String, isSafe: Boolean, reason: String) -> Unit)?
    ): Boolean {
        val checker = websiteSafetyChecker ?: return true
        val verdict = checker.checkWebsiteBeforeOpening(url, learningPurpose = purpose)
        onSiteSafetyVerdict?.invoke(verdict.checkedUrl, verdict.isVerifiedHttpsSafe, verdict.reason)
        return verdict.isVerifiedHttpsSafe
    }

    private suspend fun fetchDirectUrl(
        rawUrl: String,
        overrideTopic: String? = null,
        overrideSource: String? = null,
        curatedTopicTitle: String = "",
        maxBytes: Int = STANDARD_MAX_BYTES,
        onSiteSafetyVerdict: ((url: String, isSafe: Boolean, reason: String) -> Unit)? = null
    ): Result<DocSearchResult> {
        val parsedUrl = rawUrl.toHttpUrlOrNull()
            ?: return Result.failure(IllegalArgumentException("সঠিক HTTPS URL দিন।"))
        if (parsedUrl.scheme != "https") {
            onSiteSafetyVerdict?.invoke(rawUrl, false, "Address does not use HTTPS.")
            return Result.failure(IllegalArgumentException("নিরাপত্তার জন্য শুধুমাত্র HTTPS লিংক সমর্থিত।"))
        }

        if (!isOnlineProvider()) {
            offlineCache?.getUrl(parsedUrl.toString(), allowStale = true)?.let { cached ->
                return Result.success(cached.toDocSearchResult(fromCache = true))
            }
            return Result.failure(IOException("ইন্টারনেট সংযোগ নেই এবং এই লিংকটি অফলাইন ক্যাশে সংরক্ষিত নেই।"))
        }

        // Mandatory pre-open website safety inspection before fetching/learning any URL
        val checker = websiteSafetyChecker
        if (checker != null) {
            val verdict = checker.checkWebsiteBeforeOpening(
                rawUrl = parsedUrl.toString(),
                learningPurpose = overrideTopic ?: "documentation"
            )
            onSiteSafetyVerdict?.invoke(verdict.checkedUrl, verdict.isVerifiedHttpsSafe, verdict.reason)
            if (!verdict.isVerifiedHttpsSafe) {
                return Result.failure(IOException("Unsafe website blocked (${verdict.reason})"))
            }
        }

        val request = Request.Builder()
            .url(parsedUrl)
            .header("User-Agent", "JarvisAI-Android-KnowledgeClient/1.0")
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    if (response.code >= 500) {
                        offlineCache?.getUrl(parsedUrl.toString(), allowStale = true)?.let { cached ->
                            return Result.success(cached.toDocSearchResult(fromCache = true))
                        }
                    }
                    return Result.failure(IOException("HTTP ${response.code} ত্রুটি হয়েছে"))
                }
                val disp = response.header("Content-Disposition").orEmpty().lowercase()
                val ctype = response.header("Content-Type").orEmpty().lowercase()
                if ("attachment" in disp || ("filename=" in disp && "inline" !in disp) ||
                    "application/vnd.android.package-archive" in ctype || "application/octet-stream" in ctype
                ) {
                    return Result.failure(IOException("Forced download blocked for safety."))
                }
                val html = readBoundedText(response, maxBytes)
                if (html.isBlank()) {
                    return Result.failure(IOException("পেজ থেকে কোনো কনটেন্ট পাওয়া যায়নি।"))
                }
                WebsiteSafetyChecker.inspectPageContentForThreats(parsedUrl.toString(), parsedUrl.host, html)?.let { blocked ->
                    return Result.failure(IOException("Unsafe page content blocked (${blocked.reason})"))
                }

                val title = extractTagContent(html, "title").ifBlank { parsedUrl.host }
                val metaDesc = extractMetaDescription(html)
                val firstCode = extractFirstCodeBlock(html)
                val bodyExcerpt = extractParagraphExcerpt(html)

                val summary = buildString {
                    if (metaDesc.isNotBlank()) append(metaDesc)
                    if (bodyExcerpt.isNotBlank() && !metaDesc.contains(bodyExcerpt.take(30))) {
                        if (isNotEmpty()) append("\n\n")
                        append(bodyExcerpt)
                    }
                    if (isEmpty()) append("অফিসিয়াল ডকুমেন্টেশন থেকে সংগৃহীত।")
                }.take(650)

                val host = overrideSource ?: parsedUrl.host.removePrefix("www.")
                val topic = overrideTopic ?: inferTopic("$title $summary $host")

                val doc = DocSearchResult(
                    title = title,
                    topic = topic,
                    summary = summary,
                    codeSnippet = firstCode,
                    sourceUrl = parsedUrl.toString(),
                    sourceName = host,
                    curatedTopicTitle = curatedTopicTitle
                )
                offlineCache?.putUrl(parsedUrl.toString(), doc.toCachedItem())
                Result.success(doc)
            }
        } catch (e: Exception) {
            offlineCache?.getUrl(parsedUrl.toString(), allowStale = true)?.let { cached ->
                return Result.success(cached.toDocSearchResult(fromCache = true))
            }
            Result.failure(IOException(e.localizedMessage ?: "নেটওয়ার্ক সংযোগ ব্যর্থ হয়েছে।"))
        }
    }

    private fun DocSearchResult.toCachedItem(): CachedDocItem = CachedDocItem(
        title = title,
        topic = topic,
        summary = summary,
        codeSnippet = codeSnippet,
        sourceUrl = sourceUrl,
        sourceName = sourceName,
        curatedTopicTitle = curatedTopicTitle
    )

    private fun CachedDocItem.toDocSearchResult(fromCache: Boolean): DocSearchResult = DocSearchResult(
        title = title,
        topic = topic,
        summary = summary,
        codeSnippet = codeSnippet,
        sourceUrl = sourceUrl,
        sourceName = sourceName,
        curatedTopicTitle = curatedTopicTitle,
        fromOfflineCache = fromCache
    )

    private fun readBoundedText(response: okhttp3.Response, maxBytes: Int): String {
        val body = response.body ?: return ""
        body.byteStream().use { stream ->
            val buffer = ByteArray(4096)
            val out = java.io.ByteArrayOutputStream()
            var total = 0
            while (total < maxBytes) {
                val read = stream.read(buffer)
                if (read <= 0) break
                val allowed = minOf(read, maxBytes - total)
                out.write(buffer, 0, allowed)
                total += allowed
            }
            return out.toString(Charsets.UTF_8.name())
        }
    }

    private fun searchStackOverflow(
        query: String,
        languageTag: String,
        overrideTopic: String? = null,
        page: Int = 1,
        pageSize: Int = 5
    ): Result<List<DocSearchResult>> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val encodedTag = URLEncoder.encode(languageTag, "UTF-8")
        val url = "https://api.stackexchange.com/2.3/search/advanced?page=$page&pagesize=$pageSize&order=desc&sort=votes&site=stackoverflow&filter=withbody&tagged=$encodedTag&q=$encoded"

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "JarvisAI-Android-KnowledgeClient/1.0")
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return Result.failure(IOException("HTTP ${response.code}"))
                }
                val body = readBoundedText(response, STANDARD_MAX_BYTES)
                val root = JSONObject(body)
                val items = root.optJSONArray("items") ?: return Result.success(emptyList())

                val results = mutableListOf<DocSearchResult>()
                for (i in 0 until items.length()) {
                    val item = items.getJSONObject(i)
                    val title = decodeHtml(item.optString("title", "StackOverflow Topic"))
                    val link = item.optString("link", "")
                    val rawHtmlBody = item.optString("body", "")
                    val tagsArray = item.optJSONArray("tags")
                    val primaryTag = if (tagsArray != null && tagsArray.length() > 0) {
                        tagsArray.optString(0, languageTag)
                    } else {
                        languageTag
                    }
                    val code = extractFirstCodeBlock(rawHtmlBody)
                    val cleanSummary = stripHtml(rawHtmlBody)
                        .replace(Regex("\\s+"), " ")
                        .trim()
                        .take(420)

                    if (link.isNotBlank()) {
                        results.add(
                            DocSearchResult(
                                title = title,
                                topic = overrideTopic ?: primaryTag.replaceFirstChar { it.uppercase() },
                                summary = cleanSummary.ifBlank { "StackOverflow আলোচনা থেকে সংগৃহীত।" },
                                codeSnippet = code,
                                sourceUrl = link,
                                sourceName = "Stack Overflow"
                            )
                        )
                    }
                }
                Result.success(results)
            }
        } catch (e: Exception) {
            Result.failure(IOException(e.localizedMessage ?: "অনলাইন সার্চ ব্যর্থ হয়েছে।"))
        }
    }

    private fun searchGitHubCodeExamples(
        language: String,
        query: String,
        page: Int,
        perPage: Int
    ): Result<List<DocSearchResult>> {
        val langQuery = if (language.equals("C++", ignoreCase = true)) "cpp" else language.lowercase()
        val fullQuery = URLEncoder.encode("$query language:$langQuery", "UTF-8")
        val url = "https://api.github.com/search/repositories?q=$fullQuery&sort=stars&order=desc&page=$page&per_page=$perPage"

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "JarvisAI-Android-KnowledgeClient/1.0")
            .header("Accept", "application/vnd.github+json")
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return Result.failure(IOException("GitHub HTTP ${response.code}"))
                }
                val body = readBoundedText(response, LOW_DATA_MAX_BYTES)
                val items = JSONObject(body).optJSONArray("items") ?: JSONArray()
                val results = mutableListOf<DocSearchResult>()
                for (i in 0 until items.length()) {
                    val repo = items.optJSONObject(i) ?: continue
                    val fullName = repo.optString("full_name", "")
                    val htmlUrl = repo.optString("html_url", "")
                    val desc = repo.optString("description", "").ifBlank { "$language open-source project" }
                    val stars = repo.optInt("stargazers_count", 0)
                    val defaultBranch = repo.optString("default_branch", "main")
                    if (fullName.isBlank() || htmlUrl.isBlank()) continue

                    // Try fetching compact README excerpt for code blocks when possible
                    val readmeSnippet = fetchGitHubReadmeSnippet(fullName, defaultBranch)
                    results.add(
                        DocSearchResult(
                            title = "$fullName ($language)",
                            topic = language,
                            summary = "$desc (★ $stars)",
                            codeSnippet = readmeSnippet.ifBlank { "// GitHub Repository: $fullName\n// $desc" },
                            sourceUrl = htmlUrl,
                            sourceName = "github.com"
                        )
                    )
                }
                Result.success(results)
            }
        } catch (e: Exception) {
            Result.failure(IOException(e.localizedMessage ?: "GitHub সার্চ ব্যর্থ হয়েছে।"))
        }
    }

    private fun fetchGitHubReadmeSnippet(fullName: String, branch: String): String {
        val rawUrl = "https://raw.githubusercontent.com/$fullName/$branch/README.md"
        val request = Request.Builder()
            .url(rawUrl)
            .header("User-Agent", "JarvisAI-Android-KnowledgeClient/1.0")
            .build()
        return runCatching {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return@use ""
                val md = readBoundedText(resp, 32 * 1024)
                val fence = Regex("```[a-zA-Z0-9+#-]*\\s*([\\s\\S]*?)```")
                fence.find(md)?.groupValues?.getOrNull(1)?.trim()?.take(1000).orEmpty()
            }
        }.getOrDefault("")
    }

    internal fun inferStackOverflowTag(lower: String): String {
        val tokens = lower.split(Regex("[^a-z0-9+#]+")).filter { it.isNotBlank() }.toSet()
        return when {
            "cyber" in tokens || "cybersecurity" in tokens || "owasp" in tokens || "security" in tokens -> "security"
            "python" in tokens || "python3" in tokens || "asyncio" in tokens -> "python"
            "javascript" in tokens || "js" in tokens -> "javascript"
            "typescript" in tokens || "ts" in tokens -> "typescript"
            "c++" in tokens || "cpp" in tokens -> "c++"
            "java" in tokens -> "java"
            "sql" in tokens || "sqlite" in tokens || "postgresql" in tokens -> "sql"
            "css" in tokens || "flexbox" in tokens -> "css"
            "rust" in tokens -> "rust"
            "golang" in tokens || "go" in tokens -> "go"
            "html" in tokens || "html5" in tokens -> "html"
            else -> "kotlin"
        }
    }

    private fun extractTagContent(html: String, tag: String): String {
        val regex = Regex("<$tag[^>]*>([\\s\\S]*?)</$tag>", RegexOption.IGNORE_CASE)
        val match = regex.find(html)?.groupValues?.getOrNull(1).orEmpty()
        return decodeHtml(stripHtml(match)).trim()
    }

    private fun extractMetaDescription(html: String): String {
        val regex = Regex(
            "<meta[^>]+(?:name|property)=[\"'](?:description|og:description)[\"'][^>]+content=[\"']([^\"']+)[\"']",
            RegexOption.IGNORE_CASE
        )
        val altRegex = Regex(
            "<meta[^>]+content=[\"']([^\"']+)[\"'][^>]+(?:name|property)=[\"'](?:description|og:description)[\"']",
            RegexOption.IGNORE_CASE
        )
        val raw = regex.find(html)?.groupValues?.getOrNull(1)
            ?: altRegex.find(html)?.groupValues?.getOrNull(1)
            ?: ""
        return decodeHtml(raw).replace(Regex("\\s+"), " ").trim()
    }

    private fun extractFirstCodeBlock(html: String): String {
        val preCodeRegex = Regex("<pre[^>]*><code[^>]*>([\\s\\S]*?)</code></pre>", RegexOption.IGNORE_CASE)
        val preRegex = Regex("<pre[^>]*>([\\s\\S]*?)</pre>", RegexOption.IGNORE_CASE)
        val codeRegex = Regex("<code[^>]*>([\\s\\S]*?)</code>", RegexOption.IGNORE_CASE)
        val raw = preCodeRegex.findAll(html)
            .map { it.groupValues[1] }
            .firstOrNull { decodeHtml(stripHtml(it)).trim().length >= 18 }
            ?: preRegex.findAll(html)
                .map { it.groupValues[1] }
                .firstOrNull { decodeHtml(stripHtml(it)).trim().length >= 18 }
            ?: codeRegex.findAll(html)
                .map { it.groupValues[1] }
                .firstOrNull { it.length > 24 && (it.contains("\n") || it.contains("(") || it.contains("{")) }
            ?: ""
        return decodeHtml(stripHtml(raw)).trim().take(1200)
    }

    private fun extractParagraphExcerpt(html: String): String {
        val pRegex = Regex("<p[^>]*>([\\s\\S]*?)</p>", RegexOption.IGNORE_CASE)
        val paragraphs = pRegex.findAll(html)
            .map { decodeHtml(stripHtml(it.groupValues[1])).replace(Regex("\\s+"), " ").trim() }
            .filter { it.length > 45 }
            .take(2)
            .toList()
        return paragraphs.joinToString("\n\n")
    }

    private fun stripHtml(input: String): String {
        return input
            .replace(Regex("<!--[\\s\\S]*?-->"), " ")
            .replace(Regex("<script[\\s\\S]*?</script>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("<style[\\s\\S]*?</style>", RegexOption.IGNORE_CASE), " ")
            .replace(Regex("<[^>]+>"), " ")
    }

    private fun decodeHtml(input: String): String {
        return input
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&nbsp;", " ")
    }

    private fun inferTopic(text: String): String {
        val lower = text.lowercase()
        return when {
            "owasp" in lower || "cyber" in lower || "web security" in lower -> "Cybersecurity"
            "python" in lower -> "Python"
            "javascript" in lower -> "JavaScript"
            "typescript" in lower -> "TypeScript"
            "c++" in lower || "cpp" in lower -> "C++"
            "sqlite" in lower || "postgresql" in lower || "sql" in lower -> "SQL"
            "rust" in lower -> "Rust"
            "golang" in lower || "gobyexample" in lower -> "Go"
            "css" in lower -> "CSS"
            "java" in lower && "javascript" !in lower -> "Java"
            "compose" in lower || "kotlin" in lower -> "Kotlin"
            else -> "Code"
        }
    }

    companion object {
        private const val LOW_DATA_MAX_BYTES = 96 * 1024
        private const val STANDARD_MAX_BYTES = 180 * 1024
        private const val MAX_LIVE_SEARCH_PAGES = 10
        const val DEFAULT_MAX_RESULTS = 10

        val MULTI_LANGUAGE_SOURCES: List<LanguageTopicSource> = listOf(
            // Python
            LanguageTopicSource(
                language = "Python",
                stackOverflowTag = "python",
                topicTitle = "Python Lists, Comprehensions & Dictionaries",
                searchQuery = "list comprehension dictionary example",
                candidateUrls = listOf(
                    "https://docs.python.org/3/tutorial/datastructures.html",
                    "https://docs.python.org/3/tutorial/controlflow.html"
                )
            ),
            LanguageTopicSource(
                language = "Python",
                stackOverflowTag = "python",
                topicTitle = "Python Asyncio, Generators & Iterators",
                searchQuery = "asyncio gather await coroutine",
                candidateUrls = listOf(
                    "https://docs.python.org/3/library/asyncio-task.html",
                    "https://docs.python.org/3/tutorial/classes.html"
                )
            ),
            // JavaScript
            LanguageTopicSource(
                language = "JavaScript",
                stackOverflowTag = "javascript",
                topicTitle = "JavaScript Promises, Async/Await & Fetch",
                searchQuery = "async await fetch promise",
                candidateUrls = listOf(
                    "https://developer.mozilla.org/en-US/docs/Web/JavaScript/Guide/Using_promises",
                    "https://javascript.info/async-await"
                )
            ),
            LanguageTopicSource(
                language = "JavaScript",
                stackOverflowTag = "javascript",
                topicTitle = "JavaScript Array Map/Reduce & Closures",
                searchQuery = "array reduce map closure",
                candidateUrls = listOf(
                    "https://developer.mozilla.org/en-US/docs/Web/JavaScript/Reference/Global_Objects/Array/reduce",
                    "https://developer.mozilla.org/en-US/docs/Web/JavaScript/Closures"
                )
            ),
            // Kotlin
            LanguageTopicSource(
                language = "Kotlin",
                stackOverflowTag = "kotlin",
                topicTitle = "Kotlin Coroutines & Structured Concurrency",
                searchQuery = "coroutine flow suspend",
                candidateUrls = listOf(
                    "https://kotlinlang.org/docs/coroutines-basics.html",
                    "https://kotlinlang.org/docs/flow.html"
                )
            ),
            LanguageTopicSource(
                language = "Kotlin",
                stackOverflowTag = "kotlin",
                topicTitle = "Kotlin Null Safety & Collections",
                searchQuery = "collections sequence filter groupBy",
                candidateUrls = listOf(
                    "https://kotlinlang.org/docs/null-safety.html",
                    "https://kotlinlang.org/docs/collections-overview.html"
                )
            ),
            // Java
            LanguageTopicSource(
                language = "Java",
                stackOverflowTag = "java",
                topicTitle = "Java Streams, Lambdas & Records",
                searchQuery = "stream collectors lambda example",
                candidateUrls = listOf(
                    "https://dev.java/learn/api/streams/",
                    "https://dev.java/learn/language-basics/records/"
                )
            ),
            LanguageTopicSource(
                language = "Java",
                stackOverflowTag = "java",
                topicTitle = "Java CompletableFuture & Concurrency",
                searchQuery = "CompletableFuture async executor",
                candidateUrls = listOf(
                    "https://dev.java/learn/api/collections-framework/",
                    "https://docs.oracle.com/en/java/javase/21/docs/api/java.base/java/util/concurrent/CompletableFuture.html"
                )
            ),
            // C++
            LanguageTopicSource(
                language = "C++",
                stackOverflowTag = "c++",
                topicTitle = "C++ STL Vectors, Maps & Smart Pointers",
                searchQuery = "unique_ptr std vector example",
                candidateUrls = listOf(
                    "https://en.cppreference.com/w/cpp/container/vector",
                    "https://en.cppreference.com/w/cpp/memory/unique_ptr"
                )
            ),
            LanguageTopicSource(
                language = "C++",
                stackOverflowTag = "c++",
                topicTitle = "C++ Lambdas, Ranges & Algorithms",
                searchQuery = "std sort lambda algorithm",
                candidateUrls = listOf(
                    "https://en.cppreference.com/w/cpp/language/lambda",
                    "https://www.learncpp.com/cpp-tutorial/introduction-to-lambdas-anonymous-functions/"
                )
            ),
            // SQL
            LanguageTopicSource(
                language = "SQL",
                stackOverflowTag = "sql",
                topicTitle = "SQL Joins, CTEs & Window Functions",
                searchQuery = "window function partition by cte",
                candidateUrls = listOf(
                    "https://www.sqlite.org/lang_select.html",
                    "https://www.sqlite.org/windowfunctions.html"
                )
            ),
            LanguageTopicSource(
                language = "SQL",
                stackOverflowTag = "sql",
                topicTitle = "PostgreSQL Indexes & Aggregations",
                searchQuery = "group by having inner join",
                candidateUrls = listOf(
                    "https://www.postgresql.org/docs/current/tutorial-agg.html",
                    "https://www.sqlite.org/lang_with.html"
                )
            ),
            // CSS
            LanguageTopicSource(
                language = "CSS",
                stackOverflowTag = "css",
                topicTitle = "CSS Grid, Flexbox & Responsive Variables",
                searchQuery = "css grid flexbox responsive",
                candidateUrls = listOf(
                    "https://developer.mozilla.org/en-US/docs/Web/CSS/CSS_grid_layout/Basic_concepts_of_grid_layout",
                    "https://developer.mozilla.org/en-US/docs/Web/CSS/CSS_flexible_box_layout/Basic_concepts_of_flexbox"
                )
            ),
            // TypeScript
            LanguageTopicSource(
                language = "TypeScript",
                stackOverflowTag = "typescript",
                topicTitle = "TypeScript Generics & Utility Types",
                searchQuery = "generics interface keyof type",
                candidateUrls = listOf(
                    "https://www.typescriptlang.org/docs/handbook/2/generics.html",
                    "https://www.typescriptlang.org/docs/handbook/utility-types.html"
                )
            ),
            // Go
            LanguageTopicSource(
                language = "Go",
                stackOverflowTag = "go",
                topicTitle = "Go Goroutines, Channels & Interfaces",
                searchQuery = "goroutines channels select",
                candidateUrls = listOf(
                    "https://gobyexample.com/goroutines",
                    "https://gobyexample.com/channels"
                )
            ),
            // Rust
            LanguageTopicSource(
                language = "Rust",
                stackOverflowTag = "rust",
                topicTitle = "Rust Ownership, Borrowing & Iterators",
                searchQuery = "ownership borrowing iterator match",
                candidateUrls = listOf(
                    "https://doc.rust-lang.org/book/ch04-01-what-is-ownership.html",
                    "https://doc.rust-lang.org/rust-by-example/fn/closures.html"
                )
            ),
            // HTML (only 1 slot in rotation so it is never repeated back-to-back)
            LanguageTopicSource(
                language = "HTML",
                stackOverflowTag = "html",
                topicTitle = "HTML Semantic Elements & Canvas",
                searchQuery = "semantic html5 canvas accessibility",
                candidateUrls = listOf(
                    "https://developer.mozilla.org/en-US/docs/Web/API/Canvas_API/Tutorial/Basic_usage"
                )
            ),
            // Cybersecurity
            LanguageTopicSource(
                language = "Cybersecurity",
                stackOverflowTag = "security",
                topicTitle = "OWASP & Web Application Security Fundamentals",
                searchQuery = "owasp xss sql injection prevention",
                candidateUrls = listOf(
                    "https://owasp.org/www-project-top-ten/",
                    "https://developer.mozilla.org/en-US/docs/Web/Security"
                )
            )
        )
    }
}
