package com.example.data.ai

import com.example.data.local.ChatMessageEntity
import com.example.data.local.KnowledgeNoteEntity
import com.example.data.local.SecureKeyStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

class GeminiDirectAiRepository(
    private val secureKeyStore: SecureKeyStore
) : AiRepository {

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .writeTimeout(20, TimeUnit.SECONDS)
        .build()

    // Free-tier Gemini models only (no billing/paid tier models)
    private data class FreeModelSpec(val modelId: String, val thinkingLevel: String)

    private val freeModels = listOf(
        FreeModelSpec("gemini-4-hydrogen", "LOW"),
        FreeModelSpec("gemini-3.5-flash-lite", "MINIMAL"),
        FreeModelSpec("gemini-3.8-flash", "LOW")
    )

    override suspend fun generateBanglaReply(
        userQuery: String,
        history: List<ChatMessageEntity>,
        matchedNotes: List<KnowledgeNoteEntity>
    ): Result<AiReply> = withContext(Dispatchers.IO) {
        val apiKey = secureKeyStore.getApiKey()
        if (apiKey.isNullOrBlank()) {
            return@withContext Result.failure(
                IllegalStateException("Settings-এ API Key দিন।")
            )
        }

        val payload = buildRequestJson(userQuery, history, matchedNotes)
        var lastErrorMessage = "Gemini থেকে উত্তর পাওয়া যায়নি। আবার চেষ্টা করুন।"

        for ((index, spec) in freeModels.withIndex()) {
            val attempt = callModel(apiKey, spec, payload)
            if (attempt.isSuccess) {
                val rawText = attempt.getOrThrow()
                val (cleanBangla, code) = splitBanglaAndCode(rawText)
                return@withContext Result.success(
                    AiReply(
                        banglaText = cleanBangla,
                        kotlinCode = code,
                        usedNotes = matchedNotes,
                        modelUsed = spec.modelId
                    )
                )
            }

            val err = attempt.exceptionOrNull()
            if (err is NonRetryableGeminiException) {
                return@withContext Result.failure(IOException(err.userBanglaMessage))
            }
            lastErrorMessage = err?.message ?: lastErrorMessage
            // Try next free-tier fallback model if available
            if (index == freeModels.lastIndex) {
                return@withContext Result.failure(IOException(lastErrorMessage))
            }
        }

        Result.failure(IOException(lastErrorMessage))
    }

    private fun callModel(
        apiKey: String,
        spec: FreeModelSpec,
        basePayload: JSONObject
    ): Result<String> {
        val bodyJson = JSONObject(basePayload.toString()).apply {
            val genConfig = optJSONObject("generationConfig") ?: JSONObject()
            genConfig.put(
                "thinkingConfig",
                JSONObject().put("thinkingLevel", spec.thinkingLevel)
            )
            put("generationConfig", genConfig)
        }

        val url = "https://generativelanguage.googleapis.com/v1beta/models/${spec.modelId}:generateContent"
        val request = Request.Builder()
            .url(url)
            .header("x-goog-api-key", apiKey)
            .header("Content-Type", "application/json")
            .post(bodyJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                val responseBody = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val apiErr = parseApiErrorMessage(responseBody)
                    val lowerErr = apiErr.lowercase()

                    return when (response.code) {
                        400 -> {
                            if ("api_key_invalid" in lowerErr || "api key not valid" in lowerErr || "invalid" in lowerErr && "key" in lowerErr) {
                                Result.failure(
                                    NonRetryableGeminiException(
                                        "আপনার Gemini API Key সঠিক নয়। Settings-এ গিয়ে সঠিক Key দিন।"
                                    )
                                )
                            } else {
                                Result.failure(
                                    NonRetryableGeminiException(
                                        "অনুরোধটি Gemini গ্রহণ করতে পারেনি। অনুগ্রহ করে প্রশ্নটি সহজভাবে লিখে আবার চেষ্টা করুন।"
                                    )
                                )
                            }
                        }
                        401, 403 -> Result.failure(
                            NonRetryableGeminiException(
                                "আপনার Gemini API Key ভুল বা অনুমতি নেই। Settings-এ গিয়ে Key যাচাই করুন।"
                            )
                        )
                        404 -> Result.failure(
                            IOException("বিনামূল্যের মডেল (${spec.modelId}) পাওয়া যায়নি।")
                        )
                        429 -> Result.failure(
                            IOException("বিনামূল্যের Gemini API ব্যবহারের সীমা আপাতত শেষ হয়েছে। একটু পর আবার চেষ্টা করুন।")
                        )
                        500, 502, 503, 504 -> Result.failure(
                            IOException("Gemini সার্ভার এখন ব্যস্ত আছে। কিছুক্ষণ পর আবার চেষ্টা করুন।")
                        )
                        else -> Result.failure(
                            IOException("Gemini API ত্রুটি (${response.code}): আবার চেষ্টা করুন।")
                        )
                    }
                }

                val extracted = extractResponseText(responseBody)
                if (extracted.isNullOrBlank()) {
                    Result.failure(
                        NonRetryableGeminiException(
                            "নিরাপত্তা নীতি বা অস্পষ্ট অনুরোধের কারণে কোনো উত্তর পাওয়া যায়নি। অন্যভাবে জিজ্ঞাসা করুন।"
                        )
                    )
                } else {
                    Result.success(extracted)
                }
            }
        } catch (e: UnknownHostException) {
            Result.failure(
                NonRetryableGeminiException("ইন্টারনেট সংযোগ নেই। Wi-Fi বা মোবাইল ডেটা চালু করে আবার চেষ্টা করুন।")
            )
        } catch (e: ConnectException) {
            Result.failure(
                NonRetryableGeminiException("ইন্টারনেট সংযোগ পাওয়া যাচ্ছে না। নেটওয়ার্ক পরীক্ষা করে আবার চেষ্টা করুন।")
            )
        } catch (e: NoRouteToHostException) {
            Result.failure(
                NonRetryableGeminiException("ইন্টারনেট সংযোগ নেই। নেটওয়ার্ক চালু করে চেষ্টা করুন।")
            )
        } catch (e: SocketTimeoutException) {
            Result.failure(
                IOException("উত্তর আসতে বেশি সময় লাগছে। ইন্টারনেট গতি পরীক্ষা করে আবার চেষ্টা করুন।")
            )
        } catch (e: Exception) {
            Result.failure(
                IOException("নেটওয়ার্ক সমস্যার কারণে Gemini-এর সাথে যোগাযোগ করা যায়নি।")
            )
        }
    }

    private fun buildRequestJson(
        userQuery: String,
        history: List<ChatMessageEntity>,
        matchedNotes: List<KnowledgeNoteEntity>
    ): JSONObject {
        val systemText = buildString {
            append("You are JARVIS AI, a polite, intelligent, and practical Bangla AI voice and Kotlin coding assistant. ")
            append("Always reply naturally in clear Bangla (বাংলা) unless the user specifically asks for another language. ")
            append("Keep spoken explanations concise, helpful, and natural for Bangla text-to-speech. ")
            append("When providing Kotlin code, put the code inside a fenced ```kotlin ... ``` block and explain it clearly in Bangla. ")
            append("CRITICAL HONESTY RULE: Never claim to have run, compiled, or tested code unless the user's saved knowledge note explicitly states it was verified. ")
            append("If saved knowledge notes are provided below, use them and mention their source name or URL accurately.")
        }

        val contents = JSONArray()

        // Include up to last 8 saved turns for context (excluding the latest user message if already persisted)
        val priorTurns = history
            .dropLastWhile { it.role == "user" && it.text == userQuery }
            .takeLast(8)

        for (msg in priorTurns) {
            val role = if (msg.role == "user") "user" else "model"
            val fullMsg = buildString {
                append(msg.text)
                if (!msg.codeSnippet.isNullOrBlank()) {
                    append("\n```kotlin\n").append(msg.codeSnippet).append("\n```")
                }
            }
            contents.put(
                JSONObject()
                    .put("role", role)
                    .put("parts", JSONArray().put(JSONObject().put("text", fullMsg)))
            )
        }

        val currentPrompt = buildString {
            if (matchedNotes.isNotEmpty()) {
                append("[User's Saved Local Knowledge Vault Notes]\n")
                matchedNotes.forEachIndexed { idx, note ->
                    append("${idx + 1}. Title: ${note.title} | Topic: ${note.topic} | Source: ${note.sourceName} (${note.sourceUrl.ifBlank { "Local" }})\n")
                    append("Verified by user: ${if (note.isTestedOrVerified) "Yes" else "No (Untested)"}\n")
                    append("Summary: ${note.summary}\n")
                    if (note.codeSnippet.isNotBlank()) {
                        append("Saved Code:\n```kotlin\n${note.codeSnippet}\n```\n")
                    }
                    append("\n")
                }
                append("[End of Saved Notes]\n\n")
            }
            append(userQuery)
        }

        contents.put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", currentPrompt)))
        )

        return JSONObject()
            .put(
                "system_instruction",
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemText)))
            )
            .put("contents", contents)
            .put(
                "generationConfig",
                JSONObject()
                    .put("temperature", 0.7)
                    .put("maxOutputTokens", 2048)
            )
    }

    private fun extractResponseText(rawJson: String): String? {
        return runCatching {
            val root = JSONObject(rawJson)
            val candidates = root.optJSONArray("candidates") ?: return null
            if (candidates.length() == 0) return null
            val content = candidates.getJSONObject(0).optJSONObject("content") ?: return null
            val parts = content.optJSONArray("parts") ?: return null
            val sb = StringBuilder()
            for (i in 0 until parts.length()) {
                val part = parts.getJSONObject(i)
                if (!part.optBoolean("thought", false)) {
                    val t = part.optString("text", "")
                    if (t.isNotEmpty()) sb.append(t)
                }
            }
            sb.toString().trim().ifEmpty { null }
        }.getOrNull()
    }

    private fun parseApiErrorMessage(rawJson: String): String {
        return runCatching {
            val err = JSONObject(rawJson).optJSONObject("error")
            val status = err?.optString("status", "").orEmpty()
            val message = err?.optString("message", "").orEmpty()
            "$status $message".trim()
        }.getOrDefault("")
    }

    private fun splitBanglaAndCode(raw: String): Pair<String, String?> {
        val codeFenceRegex = Regex("```(?:kotlin|kt)?\\s*\\n([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
        val match = codeFenceRegex.find(raw)
        if (match == null) {
            return raw.trim() to null
        }
        val code = match.groupValues[1].trim()
        val textWithoutFence = raw.replace(match.value, "").trim()
        val banglaText = textWithoutFence.ifBlank {
            "নিচে আপনার অনুরোধ অনুযায়ী কোড দেওয়া হলো:"
        }
        return banglaText to code.ifBlank { null }
    }

    private class NonRetryableGeminiException(val userBanglaMessage: String) : Exception(userBanglaMessage)

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
