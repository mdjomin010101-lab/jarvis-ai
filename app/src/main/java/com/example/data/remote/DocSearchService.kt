package com.example.data.remote

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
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

class DocSearchService {
    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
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
            topic = "Coroutines",
            url = "https://kotlinlang.org/docs/coroutines-guide.html",
            sourceName = "kotlinlang.org"
        ),
        OfficialDocEntry(
            keywords = listOf("flow", "stateflow", "sharedflow", "collect", "emit"),
            title = "Kotlin Asynchronous Flow",
            topic = "Kotlin Flow",
            url = "https://kotlinlang.org/docs/flow.html",
            sourceName = "kotlinlang.org"
        ),
        OfficialDocEntry(
            keywords = listOf("compose", "jetpack compose", "composable", "state", "remember", "modifier"),
            title = "Thinking in Compose",
            topic = "Jetpack Compose",
            url = "https://developer.android.com/develop/ui/compose/mental-model",
            sourceName = "developer.android.com"
        ),
        OfficialDocEntry(
            keywords = listOf("state", "viewmodel", "stateflow", "ui state", "compose state"),
            title = "State and Jetpack Compose",
            topic = "Jetpack Compose",
            url = "https://developer.android.com/develop/ui/compose/state",
            sourceName = "developer.android.com"
        ),
        OfficialDocEntry(
            keywords = listOf("room", "dao", "entity", "database", "sqlite"),
            title = "Save data in a local database using Room",
            topic = "Room",
            url = "https://developer.android.com/training/data-storage/room",
            sourceName = "developer.android.com"
        ),
        OfficialDocEntry(
            keywords = listOf("null", "nullable", "null safety", "safe call", "elvis"),
            title = "Kotlin Null Safety",
            topic = "Kotlin",
            url = "https://kotlinlang.org/docs/null-safety.html",
            sourceName = "kotlinlang.org"
        ),
        OfficialDocEntry(
            keywords = listOf("collection", "list", "map", "set", "sequence", "filter"),
            title = "Kotlin Collections Overview",
            topic = "Kotlin",
            url = "https://kotlinlang.org/docs/collections-overview.html",
            sourceName = "kotlinlang.org"
        ),
        OfficialDocEntry(
            keywords = listOf("navigation", "navhost", "navcontroller", "compose navigation"),
            title = "Navigation with Compose",
            topic = "Android",
            url = "https://developer.android.com/develop/ui/compose/navigation",
            sourceName = "developer.android.com"
        )
    )

    suspend fun searchOnlineDocs(query: String): Result<List<DocSearchResult>> = withContext(Dispatchers.IO) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            return@withContext Result.failure(IllegalArgumentException("অনুসন্ধানের জন্য একটি বিষয় বা URL লিখুন।"))
        }

        // If user entered a direct HTTPS URL, fetch that page directly
        if (trimmed.startsWith("https://", ignoreCase = true) ||
            trimmed.startsWith("http://", ignoreCase = true)
        ) {
            return@withContext fetchDirectUrl(trimmed).map { listOf(it) }
        }

        val combined = mutableListOf<DocSearchResult>()
        val errors = mutableListOf<String>()

        // 1. Fetch matching official documentation pages live
        val lower = trimmed.lowercase()
        val matchingOfficial = officialDocsCatalog.filter { entry ->
            entry.keywords.any { kw -> lower.contains(kw) || kw.contains(lower) } ||
                entry.title.lowercase().contains(lower) ||
                entry.topic.lowercase().contains(lower)
        }.take(2)

        for (entry in matchingOfficial) {
            fetchDirectUrl(entry.url, overrideTopic = entry.topic, overrideSource = entry.sourceName)
                .onSuccess { combined.add(it) }
                .onFailure { errors.add("${entry.sourceName}: ${it.message}") }
        }

        // 2. Query StackExchange Public API (free, no key needed) for Kotlin/Android Q&A
        searchStackOverflow(trimmed)
            .onSuccess { combined.addAll(it) }
            .onFailure { errors.add("StackOverflow: ${it.message}") }

        if (combined.isEmpty()) {
            val detail = errors.firstOrNull() ?: "কোনো ফলাফল পাওয়া যায়নি।"
            Result.failure(IOException("অনলাইন ডকুমেন্টেশন পাওয়া যায়নি: $detail"))
        } else {
            Result.success(combined.distinctBy { it.sourceUrl })
        }
    }

    private fun fetchDirectUrl(
        rawUrl: String,
        overrideTopic: String? = null,
        overrideSource: String? = null
    ): Result<DocSearchResult> {
        val parsedUrl = rawUrl.toHttpUrlOrNull()
            ?: return Result.failure(IllegalArgumentException("সঠিক HTTPS URL দিন।"))
        if (parsedUrl.scheme != "https") {
            return Result.failure(IllegalArgumentException("নিরাপত্তার জন্য শুধুমাত্র HTTPS লিংক সমর্থিত।"))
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
                val html = response.body?.string().orEmpty()
                if (html.isBlank()) {
                    return Result.failure(IOException("পেজ থেকে কোনো কনটেন্ট পাওয়া যায়নি।"))
                }

                val title = extractTagContent(html, "title")
                    .ifBlank { parsedUrl.host }
                val metaDesc = extractMetaDescription(html)
                val firstCode = extractFirstCodeBlock(html)
                val bodyExcerpt = extractParagraphExcerpt(html)

                val summary = buildString {
                    if (metaDesc.isNotBlank()) append(metaDesc)
                    if (bodyExcerpt.isNotBlank() && !metaDesc.contains(bodyExcerpt.take(30))) {
                        if (isNotEmpty()) append("\n\n")
                        append(bodyExcerpt)
                    }
                    if (isEmpty()) append("অফিসিয়াল পেজ থেকে কনটেন্ট সংগৃহীত হয়েছে।")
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

    private fun searchStackOverflow(query: String): Result<List<DocSearchResult>> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val taggedParam = if (query.contains("kotlin", true) || query.contains("compose", true) || query.contains("android", true) || query.contains("room", true)) {
            "&tagged=kotlin"
        } else {
            "&tagged=kotlin;android"
        }
        val url = "https://api.stackexchange.com/2.3/search/advanced?order=desc&sort=relevance&site=stackoverflow&pagesize=5&filter=withbody$taggedParam&q=$encoded"

        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "JarvisAI-Android-KnowledgeClient/1.0")
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    return Result.failure(IOException("HTTP ${response.code}"))
                }
                val body = response.body?.string().orEmpty()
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
                        tagsArray.optString(0, "Kotlin")
                    } else {
                        "Kotlin"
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
                                topic = primaryTag.replaceFirstChar { it.uppercase() },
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
        val codeRegex = Regex("<code[^>]*>([\\s\\S]*?)</code>", RegexOption.IGNORE_CASE)
        val raw = preCodeRegex.find(html)?.groupValues?.getOrNull(1)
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
            "compose" in lower -> "Jetpack Compose"
            "coroutine" in lower -> "Coroutines"
            "flow" in lower -> "Kotlin Flow"
            "room" in lower -> "Room"
            "android" in lower -> "Android"
            else -> "Kotlin"
        }
    }
}
