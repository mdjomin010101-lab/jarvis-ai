package com.example

import android.content.Context
import android.util.Base64
import androidx.test.core.app.ApplicationProvider
import com.example.data.ai.ChatAttachmentPayload
import com.example.data.ai.GeminiMediaClient
import com.example.data.ai.SourceImageLoadException
import com.example.data.local.AppPreferences
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.net.InetSocketAddress
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ImageInputAndGenerationTest {

    private lateinit var tempDir: File
    private lateinit var outDir: File
    private lateinit var prefs: AppPreferences
    private var server: HttpServer? = null

    private val tinyPngBytes: ByteArray = Base64.decode(
        "iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mNk+M9QDwADhgGAWjR9awAAAABJRU5ErkJggg==",
        Base64.DEFAULT
    )

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        tempDir = Files.createTempDirectory("jarvis_img_test_").toFile()
        outDir = File(tempDir, "out").apply { mkdirs() }
        prefs = AppPreferences(context)
        prefs.setVerifiedImageModelId("models/gemini-2.5-flash-image")
    }

    @After
    fun tearDown() {
        server?.stop(0)
        server = null
        tempDir.deleteRecursively()
    }

    private fun newClient(baseUrl: String = "http://127.0.0.1:1"): GeminiMediaClient {
        return GeminiMediaClient(
            outputDir = outDir,
            preferences = prefs,
            errorMapper = { code, body, model -> "HTTP $code on $model: ${body.take(80)}" },
            baseApiUrl = baseUrl,
            retryDelayMs = 0L
        )
    }

    @Test
    fun `valid png attachment encodes as clean camelCase inlineData with normalized mime`() = runBlocking {
        val imgFile = File(tempDir, "sample.jpg").apply { writeBytes(tinyPngBytes) }
        val client = newClient()

        val result = client.buildAttachmentParts(
            apiKey = "test-key",
            attachment = ChatAttachmentPayload(
                filePath = imgFile.absolutePath,
                mimeType = "application/octet-stream",
                displayName = "sample.jpg",
                kind = "image"
            ),
            onProgress = {}
        )

        assertTrue("Expected success, got ${result.exceptionOrNull()}", result.isSuccess)
        val parts = result.getOrThrow()
        assertEquals(1, parts.size)
        val inline = parts[0].getJSONObject("inlineData")
        assertEquals("image/png", inline.getString("mimeType"))
        val data = inline.getString("data")
        assertFalse("Base64 must not contain data URL prefix", data.startsWith("data:"))
        assertFalse("Base64 must not contain line wraps", data.contains('\n') || data.contains('\r'))
        assertArrayEquals(tinyPngBytes, Base64.decode(data, Base64.DEFAULT))
    }

    @Test
    fun `empty missing and corrupt images fail with SourceImageLoadException without crashing`() = runBlocking {
        val emptyFile = File(tempDir, "empty.png").apply { writeBytes(ByteArray(0)) }
        val missingFile = File(tempDir, "does_not_exist.png")
        val corruptFile = File(tempDir, "corrupt.jpg").apply { writeBytes("not a real image!".toByteArray()) }
        val client = newClient()

        for (bad in listOf(emptyFile, missingFile, corruptFile)) {
            val res = client.editOrGenerateImage(
                apiKey = "test-key",
                prompt = "Sharpen this photo",
                sourceImagePath = bad.absolutePath,
                sourceMimeType = "image/jpeg",
                discoveredImageModels = listOf("gemini-2.5-flash-image")
            )
            assertTrue("Expected failure for ${bad.name}", res.isFailure)
            assertTrue(
                "Expected SourceImageLoadException for ${bad.name}, got ${res.exceptionOrNull()}",
                res.exceptionOrNull() is SourceImageLoadException
            )
        }
    }

    @Test
    fun `image generation strips models prefix retries 503 and decodes data url output`() = runBlocking {
        val calls = AtomicInteger(0)
        val seenPaths = mutableListOf<String>()
        val pngB64 = Base64.encodeToString(tinyPngBytes, Base64.NO_WRAP)

        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                seenPaths.add(ex.requestURI.path)
                val attempt = calls.incrementAndGet()
                val (code, body) = if (attempt == 1) {
                    503 to """{"error":{"status":"UNAVAILABLE","message":"Server busy"}}"""
                } else {
                    200 to """
                        {
                          "candidates": [{
                            "content": {
                              "parts": [
                                {"text": "Created image"},
                                {"inlineData": {"mimeType": "image/png", "data": "data:image/png;base64,$pngB64\n"}}
                              ]
                            }
                          }]
                        }
                    """.trimIndent()
                }
                val bytes = body.toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(code, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            start()
        }
        val baseUrl = "http://127.0.0.1:${server!!.address.port}"
        val client = newClient(baseUrl)

        val res = client.editOrGenerateImage(
            apiKey = "test-key",
            prompt = "A scenic river at sunrise",
            sourceImagePath = null,
            sourceMimeType = null,
            discoveredImageModels = listOf("models/gemini-2.5-flash-image")
        )

        assertTrue("Expected retry success, got ${res.exceptionOrNull()}", res.isSuccess)
        assertEquals(2, calls.get())
        assertTrue(
            "Expected stripped models/ path, got $seenPaths",
            seenPaths.all { it == "/v1beta/models/gemini-2.5-flash-image:generateContent" }
        )
        val media = res.getOrThrow()
        assertEquals("image/png", media.mimeType)
        assertArrayEquals(tinyPngBytes, File(media.filePath).readBytes())
    }

    @Test
    fun `image generation falls back to IMAGE modality when TEXT and IMAGE rejected with 400`() = runBlocking {
        val seenModalities = mutableListOf<String>()
        val pngB64 = Base64.encodeToString(tinyPngBytes, Base64.NO_WRAP)

        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                val reqBody = ex.requestBody.bufferedReader(Charsets.UTF_8).readText()
                val reqJson = JSONObject(reqBody)
                val modArr = reqJson.getJSONObject("generationConfig").getJSONArray("responseModalities")
                val modStr = (0 until modArr.length()).joinToString(",") { modArr.getString(it) }
                seenModalities.add(modStr)

                val (code, respBody) = if (modStr == "TEXT,IMAGE") {
                    400 to """{"error":{"status":"INVALID_ARGUMENT","message":"Unsupported responseModalities combination"}}"""
                } else {
                    200 to """{"candidates":[{"content":{"parts":[{"inlineData":{"mimeType":"image/png","data":"$pngB64"}}]}}]}"""
                }
                val bytes = respBody.toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(code, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            start()
        }

        val client = newClient("http://127.0.0.1:${server!!.address.port}")
        val res = client.editOrGenerateImage(
            apiKey = "test-key",
            prompt = "Minimal blue robot icon",
            sourceImagePath = null,
            sourceMimeType = null,
            discoveredImageModels = listOf("gemini-2.5-flash-image")
        )

        assertTrue("Expected IMAGE-only fallback success, got ${res.exceptionOrNull()}", res.isSuccess)
        assertEquals(listOf("TEXT,IMAGE", "IMAGE"), seenModalities)
    }

    @Test
    fun `safety block surfaces clear message without looping needlessly`() = runBlocking {
        val calls = AtomicInteger(0)
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/") { ex ->
                calls.incrementAndGet()
                val body = """{"promptFeedback":{"blockReason":"SAFETY"}}"""
                val bytes = body.toByteArray(Charsets.UTF_8)
                ex.responseHeaders.add("Content-Type", "application/json")
                ex.sendResponseHeaders(200, bytes.size.toLong())
                ex.responseBody.use { it.write(bytes) }
            }
            start()
        }

        val client = newClient("http://127.0.0.1:${server!!.address.port}")
        val res = client.editOrGenerateImage(
            apiKey = "test-key",
            prompt = "test prompt",
            sourceImagePath = null,
            sourceMimeType = null,
            discoveredImageModels = listOf("gemini-2.5-flash-image")
        )

        assertTrue(res.isFailure)
        assertTrue(
            "Expected blockReason detail, got: ${res.exceptionOrNull()?.message}",
            res.exceptionOrNull()?.message.orEmpty().contains("SAFETY")
        )
    }
}
