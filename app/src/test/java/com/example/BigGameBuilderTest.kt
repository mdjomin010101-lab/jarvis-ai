package com.example

import com.example.agent.BigGameBuilder
import com.example.agent.GameApkPublisher
import com.example.agent.GameApkTemplate
import com.example.agent.LocalWebServer
import com.example.data.local.GitHubRepoConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.util.zip.ZipInputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class BigGameBuilderTest {

    @Test
    fun `parseBuildPlanJson parses valid plan, puts index html last, blocks unsafe paths and non-https assets`() {
        val raw = """
            ```json
            {
              "title": "Sky Fortress 3D",
              "slugHint": "Sky Fortress!!",
              "description": "Multi-file 3D action game",
              "cdnLibraries": [
                "https://cdn.jsdelivr.net/npm/three@0.170.0/build/three.min.js",
                "http://insecure.example.com/lib.js"
              ],
              "assets": [
                {
                  "path": "audio/jump.ogg",
                  "url": "https://assets.example.org/jump.ogg",
                  "license": "CC0",
                  "source": "OpenGameArt",
                  "type": "audio"
                },
                {
                  "path": "assets/bad.mp3",
                  "url": "http://insecure.example.org/bad.mp3",
                  "license": "CC0",
                  "source": "Bad"
                },
                {
                  "path": "../escape.png",
                  "url": "https://assets.example.org/escape.png",
                  "license": "CC0",
                  "source": "Escape"
                }
              ],
              "files": [
                {"path": "index.html", "purpose": "Entry"},
                {"path": "css/style.css", "purpose": "Styles"},
                {"path": "js/enemies.js", "purpose": "Enemies", "exports": "EnemyManager"},
                {"path": "../hack.js", "purpose": "Traversal attempt"},
                {"path": "/etc/passwd", "purpose": "Absolute path attempt"},
                {"path": "C:\\windows\\bad.js", "purpose": "Windows path attempt"},
                {"path": "js/enemies.js", "purpose": "Duplicate ignored"}
              ],
              "notes": ["May warm up older phones"]
            }
            ```
        """.trimIndent()

        val plan = BigGameBuilder.parseBuildPlanJson(raw, "fallback")

        assertEquals("Sky Fortress 3D", plan.title)
        assertEquals(listOf("css/style.css", "js/enemies.js", "index.html"), plan.files.map { it.path })
        assertEquals(listOf("https://cdn.jsdelivr.net/npm/three@0.170.0/build/three.min.js"), plan.cdnLibraries)
        assertEquals(1, plan.assets.size)
        assertEquals("assets/audio/jump.ogg", plan.assets[0].path)
        assertEquals("CC0", plan.assets[0].license)
        assertEquals(listOf("May warm up older phones"), plan.notes)
    }

    @Test
    fun `isBigGameRequest detects big games and pasted plans while leaving small requests to fast builder`() {
        assertFalse(BigGameBuilder.isBigGameRequest("Snake Game"))
        assertFalse(BigGameBuilder.isBigGameRequest("Tic-Tac-Toe Game"))
        assertFalse(BigGameBuilder.isBigGameRequest("মোবাইল স্নেক গেম"))
        assertFalse(BigGameBuilder.isBigGameRequest("Modern Calculator Site"))

        assertTrue(BigGameBuilder.isBigGameRequest("Build a big 3D RPG game with levels and enemies"))
        assertTrue(BigGameBuilder.isBigGameRequest("একটা বড় থ্রিডি গেম বানাও অনেক লেভেল সহ"))
        val pastedPlan = """
            Title: Space Odyssey
            1. css/style.css - neon HUD
            2. js/engine.js - game loop
            3. js/enemies.js - boss waves
            4. js/audio.js - synth SFX
            5. index.html - main loader
        """.trimIndent()
        assertTrue(BigGameBuilder.isBigGameRequest(pastedPlan))
    }

    @Test
    fun `strong model selection skips flash-lite as primary and uses at least 16000 maxOutputTokens`() {
        val models = BigGameBuilder.selectStrongModels("gemini-2.5-flash-lite")
        assertFalse(models.first().contains("lite", ignoreCase = true))
        val cfg = BigGameBuilder.buildBigGenerationConfig(models.first(), responseJson = false)
        assertTrue(cfg.getInt("maxOutputTokens") >= 16000)
    }

    @Test
    fun `verifyAndFixIndexLinks automatically injects missing CSS and JS tags into index html`() {
        val tempDir = Files.createTempDirectory("jarvis_link_check").toFile()
        try {
            File(tempDir, "css").mkdirs()
            File(tempDir, "js").mkdirs()
            File(tempDir, "css/style.css").writeText("body { color: white; }")
            File(tempDir, "js/main.js").writeText("console.log('ready');")
            File(tempDir, "index.html").writeText("<!DOCTYPE html><html><head></head><body><canvas></canvas></body></html>")

            val plan = BigGameBuilder.parseBuildPlanJson(
                """
                {
                  "title": "Link Test",
                  "files": [
                    {"path": "css/style.css", "purpose": "Styles"},
                    {"path": "js/main.js", "purpose": "Main"},
                    {"path": "index.html", "purpose": "Entry"}
                  ]
                }
                """.trimIndent(),
                "Link Test"
            )
            val warnings = BigGameBuilder.verifyAndFixIndexLinks(tempDir, plan)
            val updatedHtml = File(tempDir, "index.html").readText()
            assertTrue(updatedHtml.contains("""href="css/style.css""""))
            assertTrue(updatedHtml.contains("""src="js/main.js""""))
            assertTrue(warnings.isNotEmpty())
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `isSafeHttpsDownloadUrl allows public https and blocks http or loopback or private hosts`() {
        assertTrue(BigGameBuilder.isSafeHttpsDownloadUrl("https://cdn.jsdelivr.net/npm/three@0.170.0/build/three.min.js"))
        assertFalse(BigGameBuilder.isSafeHttpsDownloadUrl("http://cdn.jsdelivr.net/three.js"))
        assertFalse(BigGameBuilder.isSafeHttpsDownloadUrl("https://localhost/asset.png"))
        assertFalse(BigGameBuilder.isSafeHttpsDownloadUrl("https://127.0.0.1/asset.png"))
        assertFalse(BigGameBuilder.isSafeHttpsDownloadUrl("https://192.168.1.5/asset.png"))
        assertFalse(BigGameBuilder.isSafeHttpsDownloadUrl("https://169.254.169.254/latest/meta-data"))
    }

    @Test
    fun `LocalWebServer serves multi-file ZIP download, preserves single-file download, blocks traversal, and maps new MIME types`() {
        val rootDir = Files.createTempDirectory("jarvis_zip_server_test").toFile()
        val projectDir = File(rootDir, "sky_game_1").apply { mkdirs() }
        File(projectDir, "index.html").writeText("<!DOCTYPE html><html><body>Hi</body></html>")
        File(projectDir, "css").mkdirs()
        File(projectDir, "css/style.css").writeText("body{margin:0}")
        File(projectDir, "js").mkdirs()
        File(projectDir, "js/enemies.mjs").writeText("export const hp = 10;")
        File(projectDir, "assets").mkdirs()
        File(projectDir, "assets/sfx.ogg").writeBytes(byteArrayOf(1, 2, 3, 4))

        val server = LocalWebServer(rootDir)
        try {
            // 1. MIME types
            assertEquals("audio/mpeg", server.guessMime("track.mp3"))
            assertEquals("audio/ogg", server.guessMime("sfx.ogg"))
            assertEquals("audio/wav", server.guessMime("hit.wav"))
            assertEquals("model/gltf-binary", server.guessMime("hero.glb"))
            assertEquals("model/gltf+json", server.guessMime("scene.gltf"))
            assertEquals("image/webp", server.guessMime("bg.webp"))
            assertEquals("image/jpeg", server.guessMime("sky.jpg"))
            assertEquals("image/jpeg", server.guessMime("sky.jpeg"))
            assertEquals("application/octet-stream", server.guessMime("data.bin"))
            assertEquals("application/wasm", server.guessMime("physics.wasm"))
            assertEquals("application/javascript; charset=utf-8", server.guessMime("mod.mjs"))

            // 2. ZIP download
            val zipUrl = URL("${server.urlFor("sky_game_1")}?zip=1")
            val zipConn = (zipUrl.openConnection() as HttpURLConnection).apply { connectTimeout = 5000; readTimeout = 5000 }
            assertEquals(200, zipConn.responseCode)
            assertEquals("application/zip", zipConn.contentType)
            assertTrue(zipConn.getHeaderField("Content-Disposition").contains("sky_game_1.zip"))
            val zipBytes = zipConn.inputStream.readBytes()
            val entries = mutableMapOf<String, ByteArray>()
            ZipInputStream(ByteArrayInputStream(zipBytes)).use { zis ->
                while (true) {
                    val entry = zis.nextEntry ?: break
                    entries[entry.name] = zis.readBytes()
                    zis.closeEntry()
                }
            }
            assertTrue(entries.containsKey("index.html"))
            assertTrue(entries.containsKey("css/style.css"))
            assertTrue(entries.containsKey("js/enemies.mjs"))
            assertTrue(entries.containsKey("assets/sfx.ogg"))
            assertEquals("export const hp = 10;", String(entries["js/enemies.mjs"]!!, Charsets.UTF_8))

            // 3. Single-file download still works identically
            val dlUrl = URL("${server.urlFor("sky_game_1")}?download=1")
            val dlConn = (dlUrl.openConnection() as HttpURLConnection).apply { connectTimeout = 5000; readTimeout = 5000 }
            assertEquals(200, dlConn.responseCode)
            assertTrue(dlConn.contentType.startsWith("text/html"))
            assertTrue(dlConn.getHeaderField("Content-Disposition").contains("sky_game_1.html"))
            assertTrue(String(dlConn.inputStream.readBytes(), Charsets.UTF_8).contains("Hi"))

            // 4. Root / traversal ZIP request returns 404
            val badUrl = URL("http://127.0.0.1:${server.listeningPort}/../secret?zip=1")
            val badConn = (badUrl.openConnection() as HttpURLConnection).apply { connectTimeout = 5000; readTimeout = 5000 }
            assertEquals(404, badConn.responseCode)
        } finally {
            server.stop()
            rootDir.deleteRecursively()
        }
    }

    @Test
    fun `parseReleaseApkFromJson prefers matching published tag, skips drafts and non-https urls`() {
        val json = """
            [
              {
                "draft": true,
                "tag_name": "game-sky",
                "html_url": "https://github.com/u/jarvis-games/releases/tag/draft",
                "assets": [
                  {"name": "draft.apk", "browser_download_url": "https://github.com/u/jarvis-games/releases/download/draft/draft.apk", "size": 100}
                ]
              },
              {
                "draft": false,
                "tag_name": "game-old",
                "name": "Old Release",
                "html_url": "https://github.com/u/jarvis-games/releases/tag/game-old",
                "assets": [
                  {"name": "readme.txt", "browser_download_url": "https://github.com/u/jarvis-games/releases/download/game-old/readme.txt", "size": 12},
                  {"name": "old.apk", "browser_download_url": "https://github.com/u/jarvis-games/releases/download/game-old/old.apk", "size": 2048}
                ]
              },
              {
                "draft": false,
                "tag_name": "game-sky",
                "name": "Sky Game",
                "html_url": "https://github.com/u/jarvis-games/releases/tag/game-sky",
                "assets": [
                  {"name": "bad.apk", "browser_download_url": "http://insecure.example/bad.apk", "size": 50},
                  {"name": "app-debug.apk", "browser_download_url": "https://github.com/u/jarvis-games/releases/download/game-sky/app-debug.apk", "size": 4096}
                ]
              }
            ]
        """.trimIndent()

        val preferred = GameApkPublisher.parseReleaseApkFromJson(json, preferredTag = "game-sky")
        assertNotNull(preferred)
        assertEquals("game-sky", preferred!!.releaseTag)
        assertEquals("app-debug.apk", preferred.apkFileName)
        assertEquals(4096L, preferred.sizeBytes)
        assertEquals(
            "https://github.com/u/jarvis-games/releases/download/game-sky/app-debug.apk",
            preferred.directApkUrl
        )

        val fallback = GameApkPublisher.parseReleaseApkFromJson(json, preferredTag = "missing-tag")
        assertNotNull(fallback)
        assertEquals("game-old", fallback!!.releaseTag)

        assertNull(GameApkPublisher.parseReleaseApkFromJson("[]", preferredTag = "game-sky"))
    }

    @Test
    fun `resolveGamesRepoConfig, sanitizePackageId, and GameApkTemplate work properly`() {
        val primary = GitHubRepoConfig(owner = "mdjomin", repo = "jarvis-ai", branch = "main", hasToken = true)
        val bare = GameApkPublisher.resolveGamesRepoConfig("jarvis-games", primary)
        assertNotNull(bare)
        assertEquals("mdjomin/jarvis-games", bare!!.repoFullName)

        val full = GameApkPublisher.resolveGamesRepoConfig("otheruser/my-games", primary)
        assertNotNull(full)
        assertEquals("otheruser/my-games", full!!.repoFullName)

        assertNull(GameApkPublisher.resolveGamesRepoConfig("", primary))
        assertEquals("com.jarvisgames.skyfortress3d", GameApkPublisher.sanitizePackageId("Sky Fortress 3D!", "sky_1"))
        assertEquals("com.jarvisgames.g3darena", GameApkPublisher.sanitizePackageId("3D Arena", "a_1"))
        assertEquals(30, GameApkPublisher.sanitizeAppName("A very long game title exceeding thirty characters total").length)

        val files = GameApkTemplate.buildTemplateFiles("Sky Arena", "com.jarvisgames.skyarena", "game-sky")
        assertTrue(files.containsKey(GameApkTemplate.WORKFLOW_PATH))
        assertTrue(files["app/src/main/java/com/jarvisgames/player/MainActivity.kt"]!!.contains("WebViewAssetLoader"))
        assertTrue(files["app/build.gradle.kts"]!!.contains("""applicationId = "com.jarvisgames.skyarena""""))
        assertTrue(files[GameApkTemplate.WORKFLOW_PATH]!!.contains("2147483648"))
    }
}
