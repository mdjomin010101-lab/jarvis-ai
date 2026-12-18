package com.example.data.ai

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.util.Base64
import com.example.data.local.AppPreferences
import com.example.data.local.MediaAttachmentHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.zip.ZipInputStream

class GeminiMediaClient(
    private val outputDir: File,
    private val preferences: AppPreferences,
    private val errorMapper: (Int, String, String) -> String
) {
    private val client = OkHttpClient.Builder()
        .connectTimeout(25, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(120, TimeUnit.SECONDS)
        .build()

    init {
        outputDir.mkdirs()
    }

    suspend fun buildAttachmentParts(
        apiKey: String,
        attachment: ChatAttachmentPayload,
        onProgress: suspend (String) -> Unit
    ): Result<List<JSONObject>> = withContext(Dispatchers.IO) {
        runCatching {
            val file = File(attachment.filePath)
            if (!file.exists()) {
                error("সংযুক্ত ফাইলটি ডিভাইসে পাওয়া যায়নি।")
            }

            val lowerName = attachment.displayName.lowercase(Locale.US)
            val mime = attachment.mimeType.ifBlank {
                MediaAttachmentHelper.guessMimeFromExtension(attachment.displayName)
            }.lowercase(Locale.US)

            // 1. Plain text / code / JSON / CSV / Markdown / XML files -> send directly as UTF-8 text
            if (isReadableTextFile(mime, lowerName)) {
                val textContent = file.readText(Charsets.UTF_8).take(100_000)
                return@runCatching listOf(
                    JSONObject().put(
                        "text",
                        "[Attached File: ${attachment.displayName} ($mime)]\n$textContent\n[End of Attached File]"
                    )
                )
            }

            // 2. Word .docx -> extract readable XML text
            if (lowerName.endsWith(".docx") ||
                mime == "application/vnd.openxmlformats-officedocument.wordprocessingml.document"
            ) {
                val extracted = extractDocxText(file)
                if (extracted.isNotBlank()) {
                    return@runCatching listOf(
                        JSONObject().put(
                            "text",
                            "[Attached Word Document: ${attachment.displayName}]\n${extracted.take(100_000)}\n[End of Attached Document]"
                        )
                    )
                }
            }

            // 3. Images -> inline_data (compressed safely if larger than 3.5 MB)
            if (mime.startsWith("image/") || attachment.kind == "image") {
                val (bytes, effectiveMime) = prepareImageBytes(file, mime)
                val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
                return@runCatching listOf(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", effectiveMime)
                            .put("data", b64)
                    )
                )
            }

            // 4. Small audio or PDF <= 3.5 MB -> fast inline_data
            val fileSize = file.length()
            if ((mime.startsWith("audio/") || mime == "application/pdf") && fileSize <= 3_500_000L) {
                val b64 = Base64.encodeToString(file.readBytes(), Base64.NO_WRAP)
                return@runCatching listOf(
                    JSONObject().put(
                        "inline_data",
                        JSONObject()
                            .put("mime_type", mime)
                            .put("data", b64)
                    )
                )
            }

            // 5. Video, larger audio, large PDF, or other binary -> Gemini Files API resumable upload
            onProgress("ফাইল Gemini-তে আপলোড হচ্ছে (${MediaAttachmentHelper.formatBytes(fileSize)})...")
            val uploadedUri = uploadFileToGeminiFilesApi(
                apiKey = apiKey,
                file = file,
                mimeType = if (mime == "application/octet-stream" && attachment.kind == "video") "video/mp4" else mime,
                displayName = attachment.displayName,
                onProgress = onProgress
            )
            listOf(
                JSONObject().put(
                    "file_data",
                    JSONObject()
                        .put("mime_type", if (mime == "application/octet-stream" && attachment.kind == "video") "video/mp4" else mime)
                        .put("file_uri", uploadedUri)
                )
            )
        }
    }

    suspend fun editOrGenerateImage(
        apiKey: String,
        prompt: String,
        sourceImagePath: String?,
        sourceMimeType: String?,
        discoveredImageModels: List<String>
    ): Result<GeneratedMediaResult> = withContext(Dispatchers.IO) {
        val candidates = (
            listOf(preferences.settings.value.verifiedImageModelId) +
                discoveredImageModels +
                PREFERRED_IMAGE_MODELS
            ).filter { it.isNotBlank() }.distinct()

        val parts = JSONArray()
        if (!sourceImagePath.isNullOrBlank()) {
            val file = File(sourceImagePath)
            if (!file.exists()) {
                return@withContext Result.failure(IOException("মূল ছবিটি পাওয়া যায়নি।"))
            }
            val rawMime = sourceMimeType?.takeIf { it.isNotBlank() } ?: "image/jpeg"
            val (bytes, effectiveMime) = prepareImageBytes(file, rawMime)
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            parts.put(
                JSONObject().put(
                    "inline_data",
                    JSONObject()
                        .put("mime_type", effectiveMime)
                        .put("data", b64)
                )
            )
        }

        val effectivePrompt = if (!sourceImagePath.isNullOrBlank()) {
            val userInstruction = prompt.trim().ifBlank {
                "Remove noise, sharpen details, improve lighting, contrast, and overall image quality cleanly while keeping the subject natural."
            }
            "Edit the provided image according to this instruction: $userInstruction. " +
                "Preserve the core subject and natural realism unless the instruction asks to change them. " +
                "Also reply with a short 1-2 sentence confirmation in the same language as the instruction (Bengali or English)."
        } else {
            prompt.trim().ifBlank { "Create a clean, detailed, high-quality image." }
        }
        parts.put(JSONObject().put("text", effectivePrompt))

        val payload = JSONObject()
            .put(
                "contents",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put("parts", parts)
                )
            )
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseModalities", JSONArray().put("TEXT").put("IMAGE"))
            )

        var lastError = "Gemini দিয়ে ছবি এডিট বা তৈরি করা যায়নি।"
        for (modelId in candidates) {
            currentCoroutineContext().ensureActive()
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$modelId:generateContent"
            val request = Request.Builder()
                .url(url)
                .header("x-goog-api-key", apiKey)
                .header("Content-Type", "application/json")
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    val rawBody = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        lastError = errorMapper(response.code, rawBody, modelId)
                        if (response.code == 401 || response.code == 403) {
                            return@withContext Result.failure(IOException(lastError))
                        }
                        return@use
                    }

                    val parsed = parseGeneratedImageResponse(rawBody, modelId)
                    if (parsed != null) {
                        if (modelId != preferences.settings.value.verifiedImageModelId) {
                            preferences.setVerifiedImageModelId(modelId)
                        }
                        return@withContext Result.success(parsed)
                    } else {
                        lastError = "মডেল ($modelId) টেক্সট দিলেও কোনো ছবি আউটপুট দেয়নি। অন্যভাবে চেষ্টা করুন।"
                    }
                }
            } catch (e: Exception) {
                lastError = GeminiDirectAiRepository.sanitizeKeyFromMessage(
                    e.localizedMessage ?: "ছবি প্রসেস করতে নেটওয়ার্ক সমস্যা হয়েছে।"
                )
            }
        }
        Result.failure(IOException(lastError))
    }

    suspend fun generateVideo(
        apiKey: String,
        prompt: String,
        sourceImagePath: String?,
        sourceMimeType: String?,
        discoveredVideoModels: List<String>,
        onProgress: suspend (String) -> Unit
    ): Result<GeneratedMediaResult> = withContext(Dispatchers.IO) {
        val candidates = (
            listOf(preferences.settings.value.verifiedVideoModelId) +
                discoveredVideoModels +
                PREFERRED_VIDEO_MODELS
            ).filter { it.isNotBlank() }.distinct()

        val instanceObj = JSONObject().put(
            "prompt",
            prompt.trim().ifBlank {
                "Animate this image smoothly with natural cinematic motion and crisp visual quality."
            }
        )

        if (!sourceImagePath.isNullOrBlank()) {
            val file = File(sourceImagePath)
            if (!file.exists()) {
                return@withContext Result.failure(IOException("মূল ছবিটি পাওয়া যায়নি।"))
            }
            val rawMime = sourceMimeType?.takeIf { it.isNotBlank() } ?: "image/jpeg"
            val (bytes, effectiveMime) = prepareImageBytes(file, rawMime)
            val b64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            instanceObj.put(
                "image",
                JSONObject()
                    .put("bytesBase64Encoded", b64)
                    .put("mimeType", effectiveMime)
            )
        }

        val payload = JSONObject()
            .put("instances", JSONArray().put(instanceObj))
            .put("parameters", JSONObject().put("aspectRatio", "16:9"))

        var lastError = "Gemini Veo দিয়ে ভিডিও তৈরি করা যায়নি।"
        for (modelId in candidates) {
            currentCoroutineContext().ensureActive()
            onProgress("ভিডিও জেনারেশন শুরু হচ্ছে ($modelId)...")
            val url = "https://generativelanguage.googleapis.com/v1beta/models/$modelId:predictLongRunning"
            val request = Request.Builder()
                .url(url)
                .header("x-goog-api-key", apiKey)
                .header("Content-Type", "application/json")
                .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
                .build()

            try {
                var operationName: String? = null
                client.newCall(request).execute().use { response ->
                    val rawBody = response.body?.string().orEmpty()
                    if (!response.isSuccessful) {
                        lastError = errorMapper(response.code, rawBody, modelId)
                        if (response.code == 401) {
                            return@withContext Result.failure(IOException(lastError))
                        }
                        return@use
                    }
                    operationName = JSONObject(rawBody).optString("name", "").takeIf { it.isNotBlank() }
                }

                val opName = operationName ?: continue
                val videoResult = pollAndDownloadVideo(
                    apiKey = apiKey,
                    operationName = opName,
                    modelId = modelId,
                    onProgress = onProgress
                )
                if (videoResult.isSuccess) {
                    if (modelId != preferences.settings.value.verifiedVideoModelId) {
                        preferences.setVerifiedVideoModelId(modelId)
                    }
                    return@withContext videoResult
                } else {
                    lastError = videoResult.exceptionOrNull()?.message ?: lastError
                }
            } catch (e: Exception) {
                lastError = GeminiDirectAiRepository.sanitizeKeyFromMessage(
                    e.localizedMessage ?: "ভিডিও তৈরিতে সমস্যা হয়েছে।"
                )
            }
        }
        Result.failure(IOException(lastError))
    }

    private suspend fun pollAndDownloadVideo(
        apiKey: String,
        operationName: String,
        modelId: String,
        onProgress: suspend (String) -> Unit
    ): Result<GeneratedMediaResult> {
        val cleanOp = operationName.trimStart('/')
        val pollUrl = "https://generativelanguage.googleapis.com/v1beta/$cleanOp"

        for (attempt in 1..40) {
            currentCoroutineContext().ensureActive()
            onProgress("জার্ভিস ভিডিও রেন্ডার করছে (${attempt * 5} সেকেন্ড)...")
            delay(5000L)
            currentCoroutineContext().ensureActive()

            val pollReq = Request.Builder()
                .url(pollUrl)
                .header("x-goog-api-key", apiKey)
                .get()
                .build()

            client.newCall(pollReq).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    return Result.failure(IOException(errorMapper(resp.code, body, modelId)))
                }
                val json = JSONObject(body)
                if (!json.optBoolean("done", false)) {
                    return@use
                }

                json.optJSONObject("error")?.let { errObj ->
                    val errMsg = errObj.optString("message", "ভিডিও তৈরি ব্যর্থ হয়েছে।")
                    return Result.failure(IOException(GeminiDirectAiRepository.sanitizeKeyFromMessage(errMsg)))
                }

                val responseObj = json.optJSONObject("response") ?: JSONObject()
                val videoUri = extractVideoUri(responseObj)
                val base64Video = extractVideoBase64(responseObj)

                val outName = "jarvis_video_${System.currentTimeMillis()}.mp4"
                val outFile = File(outputDir, outName)

                if (!base64Video.isNullOrBlank()) {
                    outFile.writeBytes(Base64.decode(base64Video, Base64.DEFAULT))
                } else if (!videoUri.isNullOrBlank()) {
                    onProgress("তৈরি হওয়া ভিডিও ডাউনলোড হচ্ছে...")
                    downloadFile(apiKey, videoUri, outFile)
                } else {
                    return Result.failure(IOException("ভিডিও রেন্ডার শেষ হলেও ভিডিও ফাইল পাওয়া যায়নি।"))
                }

                return Result.success(
                    GeneratedMediaResult(
                        filePath = outFile.absolutePath,
                        mimeType = "video/mp4",
                        displayName = outName,
                        captionText = "আপনার ভিডিও তৈরি হয়েছে ($modelId)। নিচে প্লে, সেভ বা শেয়ার করতে পারেন।",
                        modelUsed = modelId
                    )
                )
            }
        }
        return Result.failure(IOException("ভিডিও তৈরি হতে বেশি সময় লাগছে (টাইমআউট)। আবার চেষ্টা করুন।"))
    }

    private fun extractVideoUri(responseObj: JSONObject): String? {
        val genResp = responseObj.optJSONObject("generateVideoResponse")
        val samples = genResp?.optJSONArray("generatedSamples")
        if (samples != null && samples.length() > 0) {
            val uri = samples.getJSONObject(0).optJSONObject("video")?.optString("uri", "")
            if (!uri.isNullOrBlank()) return uri
        }
        val genVideos = responseObj.optJSONArray("generatedVideos")
        if (genVideos != null && genVideos.length() > 0) {
            val uri = genVideos.getJSONObject(0).optJSONObject("video")?.optString("uri", "")
            if (!uri.isNullOrBlank()) return uri
        }
        val videos = responseObj.optJSONArray("videos")
        if (videos != null && videos.length() > 0) {
            val item = videos.getJSONObject(0)
            val uri = item.optString("uri", "").ifBlank { item.optString("gcsUri", "") }
            if (uri.isNotBlank()) return uri
        }
        return null
    }

    private fun extractVideoBase64(responseObj: JSONObject): String? {
        val predictions = responseObj.optJSONArray("predictions")
        if (predictions != null && predictions.length() > 0) {
            val b64 = predictions.getJSONObject(0).optString("bytesBase64Encoded", "")
            if (b64.isNotBlank()) return b64
        }
        val videos = responseObj.optJSONArray("videos")
        if (videos != null && videos.length() > 0) {
            val b64 = videos.getJSONObject(0).optString("bytesBase64Encoded", "")
            if (b64.isNotBlank()) return b64
        }
        return null
    }

    private fun downloadFile(apiKey: String, url: String, destFile: File) {
        val reqBuilder = Request.Builder().url(url).get()
        if (url.contains("generativelanguage.googleapis.com", ignoreCase = true)) {
            reqBuilder.header("x-goog-api-key", apiKey)
        }
        client.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string().orEmpty()
                throw IOException(errorMapper(resp.code, errBody, "video-download"))
            }
            val body = resp.body ?: throw IOException("খালি ভিডিও রেসপন্স পাওয়া গেছে।")
            body.byteStream().use { input ->
                destFile.outputStream().use { output ->
                    input.copyTo(output)
                }
            }
        }
    }

    private suspend fun uploadFileToGeminiFilesApi(
        apiKey: String,
        file: File,
        mimeType: String,
        displayName: String,
        onProgress: suspend (String) -> Unit
    ): String {
        val fileLength = file.length()
        val startJson = JSONObject().put("file", JSONObject().put("display_name", displayName))
        val startReq = Request.Builder()
            .url("https://generativelanguage.googleapis.com/upload/v1beta/files")
            .header("x-goog-api-key", apiKey)
            .header("X-Goog-Upload-Protocol", "resumable")
            .header("X-Goog-Upload-Command", "start")
            .header("X-Goog-Upload-Header-Content-Length", fileLength.toString())
            .header("X-Goog-Upload-Header-Content-Type", mimeType)
            .header("Content-Type", "application/json")
            .post(startJson.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        val uploadUrl = client.newCall(startReq).execute().use { resp ->
            if (!resp.isSuccessful) {
                val errBody = resp.body?.string().orEmpty()
                throw IOException(errorMapper(resp.code, errBody, "files-upload-start"))
            }
            resp.header("X-Goog-Upload-URL")
                ?: resp.header("x-goog-upload-url")
                ?: throw IOException("Gemini File Upload URL পাওয়া যায়নি।")
        }

        val uploadReq = Request.Builder()
            .url(uploadUrl)
            .header("X-Goog-Upload-Offset", "0")
            .header("X-Goog-Upload-Command", "upload, finalize")
            .post(file.asRequestBody(mimeType.toMediaType()))
            .build()

        val (fileName, fileUri, initialState) = client.newCall(uploadReq).execute().use { resp ->
            val raw = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw IOException(errorMapper(resp.code, raw, "files-upload-data"))
            }
            val fileObj = JSONObject(raw).optJSONObject("file")
                ?: throw IOException("আপলোডের পর ফাইল তথ্য পাওয়া যায়নি।")
            Triple(
                fileObj.getString("name"),
                fileObj.getString("uri"),
                fileObj.optString("state", "ACTIVE")
            )
        }

        if (initialState == "ACTIVE") return fileUri

        // Poll until Gemini finishes processing video/audio
        for (attempt in 1..45) {
            currentCoroutineContext().ensureActive()
            onProgress("ফাইল প্রসেস হচ্ছে (${attempt * 2} সেকেন্ড)...")
            delay(2000L)
            val statusReq = Request.Builder()
                .url("https://generativelanguage.googleapis.com/v1beta/$fileName")
                .header("x-goog-api-key", apiKey)
                .get()
                .build()
            client.newCall(statusReq).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    throw IOException(errorMapper(resp.code, raw, "files-status"))
                }
                val json = JSONObject(raw)
                val state = json.optString("state", "")
                    .ifBlank { json.optJSONObject("file")?.optString("state", "").orEmpty() }
                if (state == "ACTIVE") return fileUri
                if (state == "FAILED") {
                    throw IOException("Gemini ফাইলটি প্রসেস করতে পারেনি। অনুগ্রহ করে অন্য ফরম্যাট চেষ্টা করুন।")
                }
            }
        }
        throw IOException("ফাইল প্রসেসিং টাইমআউট হয়েছে। আবার চেষ্টা করুন।")
    }

    private fun parseGeneratedImageResponse(rawBody: String, modelId: String): GeneratedMediaResult? {
        val root = JSONObject(rawBody)
        val candidates = root.optJSONArray("candidates") ?: return null
        if (candidates.length() == 0) return null
        val content = candidates.getJSONObject(0).optJSONObject("content") ?: return null
        val parts = content.optJSONArray("parts") ?: return null

        val textSb = StringBuilder()
        var imageB64: String? = null
        var imageMime = "image/png"

        for (i in 0 until parts.length()) {
            val part = parts.getJSONObject(i)
            val t = part.optString("text", "")
            if (t.isNotBlank() && !part.optBoolean("thought", false)) {
                if (textSb.isNotEmpty()) textSb.append('\n')
                textSb.append(t.trim())
            }
            val inlineObj = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
            if (inlineObj != null && imageB64 == null) {
                val data = inlineObj.optString("data", "")
                if (data.isNotBlank()) {
                    imageB64 = data
                    imageMime = inlineObj.optString("mimeType", inlineObj.optString("mime_type", "image/png"))
                }
            }
        }

        val b64 = imageB64 ?: return null
        val decoded = Base64.decode(b64, Base64.DEFAULT)
        val ext = when {
            imageMime.contains("jpeg", true) || imageMime.contains("jpg", true) -> "jpg"
            imageMime.contains("webp", true) -> "webp"
            else -> "png"
        }
        val fileName = "jarvis_edited_${System.currentTimeMillis()}.$ext"
        val outFile = File(outputDir, fileName)
        outFile.writeBytes(decoded)

        val caption = textSb.toString().trim().ifBlank {
            "আপনার ছবিটি প্রস্তুত হয়েছে। নিচে সেভ বা শেয়ার করতে পারেন।"
        }
        return GeneratedMediaResult(
            filePath = outFile.absolutePath,
            mimeType = imageMime,
            displayName = fileName,
            captionText = caption,
            modelUsed = modelId
        )
    }

    private fun prepareImageBytes(file: File, mimeType: String): Pair<ByteArray, String> {
        val supportedDirect = mimeType.equals("image/jpeg", true) ||
            mimeType.equals("image/png", true) ||
            mimeType.equals("image/webp", true)
        if (file.length() <= 3_500_000L && supportedDirect) {
            return file.readBytes() to mimeType.lowercase(Locale.US)
        }
        return compressBitmapFileToJpeg(file, maxDim = 2048, quality = 90) to "image/jpeg"
    }

    fun compressImageToJpegBytes(file: File, maxDim: Int = 1024, quality: Int = 78): ByteArray? {
        if (!file.exists()) return null
        return runCatching { compressBitmapFileToJpeg(file, maxDim, quality) }.getOrNull()
    }

    fun extractVideoKeyframesAsJpeg(videoPath: String, maxFrames: Int = 3): List<ByteArray> {
        val file = File(videoPath)
        if (!file.exists() || maxFrames <= 0) return emptyList()
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                ?.toLongOrNull() ?: 0L
            val timestampsUs = if (durationMs > 600L) {
                (0 until maxFrames).map { idx ->
                    val frac = if (maxFrames == 1) 0.25 else (0.1 + 0.8 * idx / (maxFrames - 1))
                    ((durationMs * frac).toLong().coerceAtLeast(0L)) * 1000L
                }
            } else {
                listOf(0L)
            }
            val frames = mutableListOf<ByteArray>()
            for (ts in timestampsUs) {
                val rawBmp = retriever.getFrameAtTime(ts, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?: continue
                val scaled = scaleBitmapDown(rawBmp, 768)
                val baos = ByteArrayOutputStream()
                scaled.compress(Bitmap.CompressFormat.JPEG, 72, baos)
                if (scaled !== rawBmp) scaled.recycle()
                rawBmp.recycle()
                frames.add(baos.toByteArray())
            }
            frames
        } catch (_: Exception) {
            emptyList()
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun compressBitmapFileToJpeg(file: File, maxDim: Int, quality: Int): ByteArray {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        var sampleSize = 1
        while (bounds.outWidth / sampleSize > maxDim || bounds.outHeight / sampleSize > maxDim) {
            sampleSize *= 2
        }
        val opts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        val bmp = BitmapFactory.decodeFile(file.absolutePath, opts)
            ?: return file.readBytes()
        val scaled = scaleBitmapDown(bmp, maxDim)
        val baos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, quality, baos)
        if (scaled !== bmp) scaled.recycle()
        bmp.recycle()
        return baos.toByteArray()
    }

    private fun scaleBitmapDown(bmp: Bitmap, maxDim: Int): Bitmap {
        val w = bmp.width
        val h = bmp.height
        if (w <= maxDim && h <= maxDim) return bmp
        val ratio = minOf(maxDim.toFloat() / w, maxDim.toFloat() / h)
        val nw = (w * ratio).toInt().coerceAtLeast(1)
        val nh = (h * ratio).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(bmp, nw, nh, true)
    }

    private fun extractDocxText(file: File): String {
        return runCatching {
            val sb = StringBuilder()
            ZipInputStream(file.inputStream().buffered()).use { zip ->
                var entry = zip.nextEntry
                while (entry != null) {
                    if (entry.name == "word/document.xml") {
                        val xml = zip.bufferedReader(Charsets.UTF_8).readText()
                        val cleaned = xml
                            .replace(Regex("</w:p>"), "\n")
                            .replace(Regex("<[^>]+>"), " ")
                            .replace(Regex("\\s+\\n"), "\n")
                            .replace(Regex(" {2,}"), " ")
                            .trim()
                        sb.append(cleaned)
                        break
                    }
                    entry = zip.nextEntry
                }
            }
            sb.toString().trim()
        }.getOrDefault("")
    }

    private fun isReadableTextFile(mime: String, lowerName: String): Boolean {
        if (mime.startsWith("text/")) return true
        if (mime in setOf("application/json", "application/xml", "application/javascript", "application/x-javascript")) {
            return true
        }
        val ext = lowerName.substringAfterLast('.', "")
        return ext in setOf(
            "txt", "md", "log", "csv", "json", "xml", "html", "htm", "css",
            "js", "ts", "tsx", "jsx", "kt", "kts", "java", "py", "c", "cpp",
            "h", "hpp", "yaml", "yml", "toml", "properties", "sh", "sql", "gradle"
        )
    }

    companion object {
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        val PREFERRED_IMAGE_MODELS = listOf(
            "gemini-2.5-flash-image",
            "gemini-2.0-flash-exp-image-generation",
            "gemini-2.0-flash-preview-image-generation",
            "gemini-3.1-flash-image-preview",
            "gemini-3-pro-image-preview"
        )

        val PREFERRED_VIDEO_MODELS = listOf(
            "veo-3.0-fast-generate-001",
            "veo-3.0-generate-001",
            "veo-2.0-generate-001",
            "veo-3.1-generate-preview"
        )
    }
}
