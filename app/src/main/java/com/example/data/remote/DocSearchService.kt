package com.example.data.remote

import com.example.agent.LearnedCodeRegistry
import com.example.agent.WebsiteSafetyChecker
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
    val sourceName: String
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
    private val websiteSafetyChecker: WebsiteSafetyChecker? = null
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
                            topicTitle = doc.title
                        )
                    ) {
                        registry.advanceTopicOffset(language)
                        return@withContext CodeDiscoveryOutcome.Found(doc)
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
                            registry.isAlreadyLearned(item.sourceUrl, item.codeSnippet, item.title)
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
                    registry.isAlreadyLearned(item.sourceUrl, item.codeSnippet, item.title)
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
            CodeDiscoveryOutcome.NetworkError(lastErrorMsg.ifBlank { "ইন্টারনেট সংযোগ পরীক্ষা করুন।" })
        } else {
            CodeDiscoveryOutcome.Exhausted
        }
    }

    suspend fun searchOnlineDocs(
        query: String,
        onSiteSafetyVerdict: ((url: String, isSafe: Boolean, reason: String) -> Unit)? = null
    ): Result<List<DocSearchResult>> = withContext(Dispatchers.IO) {
        val trimmed = WebsiteSafetyChecker.stripBypassDirectivesFromQuery(query).trim()
        if (trimmed.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("অনুসন্ধানের জন্য একটি বিষয় বা URL লিখুন।"))
        }

        if (trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true)
        ) {
            return@withContext fetchDirectUrl(
                rawUrl = trimmed,
                onSiteSafetyVerdict = onSiteSafetyVerdict
            ).map { listOf(it) }
        }

        val combined = mutableListOf<DocSearchResult>()
        val errors = mutableListOf<String>()

        val lower = trimmed.lowercase()
        val matchingOfficial = officialDocsCatalog.filter { entry ->
            entry.keywords.any { kw -> lower.contains(kw) || kw.contains(lower) } ||
                entry.title.lowercase().contains(lower) ||
                entry.topic.lowercase().contains(lower)
        }.take(2)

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

        val inferredTag = inferStackOverflowTag(lower)
        searchStackOverflow(trimmed, languageTag = inferredTag)
            .onSuccess { items ->
                for (item in items) {
                    if (verifyUrlSafetyIfAvailable(item.sourceUrl, item.topic, onSiteSafetyVerdict)) {
                        combined.add(item)
                    }
                }
            }
            .onFailure { errors.add("StackOverflow: ${it.message}") }

        if (combined.isEmpty()) {
            val detail = errors.firstOrNull() ?: "কোনো ফলাফল পাওয়া যায়নি।"
            Result.failure(IOException("অনলাইন ডকুমেন্টেশন পাওয়া যায়নি: $detail"))
        } else {
            Result.success(combined.distinctBy { it.sourceUrl })
        }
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
        maxBytes: Int = STANDARD_MAX_BYTES,
        onSiteSafetyVerdict: ((url: String, isSafe: Boolean, reason: String) -> Unit)? = null
    ): Result<DocSearchResult> {
        val parsedUrl = rawUrl.toHttpUrlOrNull()
            ?: return Result.failure(IllegalArgumentException("সঠিক HTTPS URL দিন।"))
        if (parsedUrl.scheme != "https") {
            onSiteSafetyVerdict?.invoke(rawUrl, false, "Address does not use HTTPS.")
            return Result.failure(IllegalArgumentException("নিরাপত্তার জন্য শুধুমাত্র HTTPS লিংক সমর্থিত।"))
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

                Result.success(
                    DocSearchResult(
                        title = title,
                        topic = topic,
                        summary = summary,
                        codeSnippet = firstCode,
                        sourceUrl = parsedUrl.toString(),
                        sourceName = host
                    )
                )
            }
        } catch (e: Exception) {
            Result.failure(IOException(e.localizedMessage ?: "নেটওয়ার্ক সংযোগ ব্যর্থ হয়েছে।"))
        }
    }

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

    private fun inferStackOverflowTag(lower: String): String = when {
        "cyber" in lower || "owasp" in lower || "security" in lower -> "security"
        "python" in lower -> "python"
        "javascript" in lower || "js " in lower -> "javascript"
        "typescript" in lower -> "typescript"
        "c++" in lower || "cpp" in lower -> "c++"
        "java " in lower || lower == "java" -> "java"
        "sql" in lower -> "sql"
        "css" in lower -> "css"
        "rust" in lower -> "rust"
        "golang" in lower || "go " in lower -> "go"
        "html" in lower -> "html"
        else -> "kotlin"
    }

    private fun extractTagContent(html: String, tag: String): String {
        val regex = Regex("<$tag[^>]*>([\\s\\S]*?)</$tag>", RegexOption.IGNORE_CASE)
        val match = regex.find(html)?.groupValues?.getOrNull(1).orEmpty()
        return decodeHtml(stripHtml(match)).trim()
    }

    private fun extractMetaDescription(html: String): String {
        val regex = Regex(
            "<meta[^>]+name=[\"']description[\"'][^>]+content=[\"']([^\"']+)[\"']",
            RegexOption.IGNORE_CASE
        )
        val altRegex = Regex(
            "<meta[^>]+content=[\"']([^\"']+)[\"'][^>]+name=[\"']description[\"']",
            RegexOption.IGNORE_CASE
        )
        val raw = regex.find(html)?.groupValues?.getOrNull(1)
            ?: altRegex.find(html)?.groupValues?.getOrNull(1)
            ?: ""
        return decodeHtml(raw).trim()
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
