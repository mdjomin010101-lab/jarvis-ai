package com.example

import com.example.agent.AtomicChecksumFileWriter
import com.example.agent.AuditEventType
import com.example.agent.DetectedProblem
import com.example.agent.ErrorCategory
import com.example.agent.ErrorClassifier
import com.example.agent.MaintenanceAuditEntry
import com.example.agent.MaintenanceAuditLog
import com.example.agent.PostPatchHealthMonitor
import com.example.agent.PostPatchTelemetry
import com.example.agent.PreUpdateValidator
import com.example.agent.ProblemSeverity
import com.example.agent.SelfMaintenanceEngine
import com.example.agent.SelfMaintenanceSafetyPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.nio.file.Files

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class SelfMaintenanceSafetyTest {

    private lateinit var tempDir: File

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("jarvis_safety_test_").toFile()
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun `default safety policy keeps autonomous fast track disabled to preserve double yes permission`() {
        val policy = SelfMaintenanceSafetyPolicy()
        assertFalse(policy.autonomousFastTrackEnabled)
        assertTrue(policy.isProtectedPath("app/src/main/java/com/example/data/local/SecureKeyStore.kt"))
        assertTrue(policy.isProtectedPath("app/src/main/java/com/example/agent/LearningPermissionGate.kt"))
        assertTrue(policy.isProtectedPath("app/src/main/AndroidManifest.xml"))
        assertTrue(policy.isProtectedPath("app/build.gradle.kts"))
        assertFalse(policy.isProtectedPath("app/src/main/java/com/example/data/ai/GeminiMediaClient.kt"))
    }

    @Test
    fun `classifier matches known patterns and gates fast track on policy`() {
        val problem = DetectedProblem(
            id = "p1",
            title = "Image generation HTTP 503",
            simpleExplanation = "Server busy",
            suspectedFile = "app/src/main/java/com/example/data/ai/GeminiMediaClient.kt",
            technicalDetail = "HTTP 503 UNAVAILABLE on gemini-2.5-flash-image",
            detectedAtMs = 1L,
            severity = ProblemSeverity.MEDIUM
        )

        val defaultClassified = ErrorClassifier.classify(problem, SelfMaintenanceSafetyPolicy())
        assertEquals(ErrorCategory.FLAKY_INTEGRATION, defaultClassified.category)
        assertNotNull(defaultClassified.matchedPlaybook)
        assertEquals("transient_api_5xx_or_429", defaultClassified.matchedPlaybook?.id)
        assertFalse("Fast-track must stay off by default", defaultClassified.canFastTrack)

        val enabledPolicy = SelfMaintenanceSafetyPolicy(autonomousFastTrackEnabled = true)
        val fastTrackClassified = ErrorClassifier.classify(problem, enabledPolicy)
        assertTrue("Eligible low-risk playbook should fast-track when policy enabled", fastTrackClassified.canFastTrack)

        val authProblem = problem.copy(
            id = "p2",
            title = "Unauthorized API key",
            suspectedFile = "app/src/main/java/com/example/data/local/SecureKeyStore.kt",
            technicalDetail = "HTTP 401 API_KEY_INVALID"
        )
        val authClassified = ErrorClassifier.classify(authProblem, enabledPolicy)
        assertEquals("auth_key_rejected", authClassified.matchedPlaybook?.id)
        assertFalse("Protected auth paths must never fast-track", authClassified.canFastTrack)
    }

    @Test
    fun `pre update validator blocks protected paths corruption conflict markers bad syntax and bad json`() {
        val validKt = "package com.example\nclass Sample { fun ok(): String = \"hello\" }\n"
        val pass = PreUpdateValidator.validatePatch(
            relativePath = "app/src/main/java/com/example/Sample.kt",
            originalContent = validKt,
            updatedContent = validKt.replace("hello", "world")
        )
        assertTrue("Expected valid patch to pass: ${pass.blockedReasons}", pass.passed)
        assertEquals(SelfMaintenanceEngine.sha256Hex(validKt), pass.preEditSha256)

        val protectedRes = PreUpdateValidator.validatePatch(
            relativePath = "app/src/main/java/com/example/data/local/SecureKeyStore.kt",
            originalContent = validKt,
            updatedContent = validKt
        )
        assertFalse(protectedRes.passed)
        assertTrue(protectedRes.touchesProtectedPath)

        val unbalanced = PreUpdateValidator.validatePatch(
            relativePath = "app/src/main/java/com/example/Sample.kt",
            originalContent = validKt,
            updatedContent = "package com.example\nclass Sample { fun broken() {"
        )
        assertFalse(unbalanced.passed)

        val conflict = PreUpdateValidator.validatePatch(
            relativePath = "app/src/main/java/com/example/Sample.kt",
            originalContent = validKt,
            updatedContent = "$validKt\n<<<<<<< HEAD\nfoo\n=======\nbar\n>>>>>>> main\n"
        )
        assertFalse(conflict.passed)

        val nullByte = PreUpdateValidator.validatePatch(
            relativePath = "app/src/main/java/com/example/Sample.kt",
            originalContent = validKt,
            updatedContent = "$validKt\u0000corrupt"
        )
        assertFalse(nullByte.passed)

        val badJson = PreUpdateValidator.validatePatch(
            relativePath = "config/settings.json",
            originalContent = "{}",
            updatedContent = "{invalid json"
        )
        assertFalse(badJson.passed)

        val lowConfidence = PreUpdateValidator.validatePatch(
            relativePath = "app/src/main/java/com/example/Sample.kt",
            originalContent = validKt,
            updatedContent = validKt,
            confidence = 0.40
        )
        assertFalse(lowConfidence.passed)
    }

    @Test
    fun `atomic checksum writer verifies sha256 and preserves previous file on mismatch`() {
        val target = File(tempDir, "module.kt")
        val initial = "package com.example\nval v = 1\n"
        val updated = "package com.example\nval v = 2\n"
        val initialSha = AtomicChecksumFileWriter.writeAtomicallyWithVerification(target, initial)
        assertEquals(SelfMaintenanceEngine.sha256Hex(initial), initialSha)

        var threw = false
        try {
            AtomicChecksumFileWriter.writeAtomicallyWithVerification(
                targetFile = target,
                content = updated,
                expectedPostSha256 = "0000badchecksum"
            )
        } catch (_: IOException) {
            threw = true
        }
        assertTrue(threw)
        assertEquals("Original file must remain untouched on checksum mismatch", initial, target.readText(Charsets.UTF_8))

        val finalSha = AtomicChecksumFileWriter.writeAtomicallyWithVerification(
            targetFile = target,
            content = updated,
            expectedPostSha256 = SelfMaintenanceEngine.sha256Hex(updated)
        )
        assertEquals(SelfMaintenanceEngine.sha256Hex(updated), finalSha)
        assertEquals(updated, target.readText(Charsets.UTF_8))
    }

    @Test
    fun `audit log persists append only jsonl entries and post patch monitor triggers rollback accurately`() {
        val logFile = File(tempDir, "audit.jsonl")
        val log = MaintenanceAuditLog(logFile)
        log.append(
            MaintenanceAuditEntry(
                id = "a1",
                timestampMs = 1_700_000_000_000L,
                eventType = AuditEventType.PRE_UPDATE_VALIDATION,
                targetFile = "GeminiMediaClient.kt",
                patternId = "transient_api_5xx_or_429",
                category = ErrorCategory.FLAKY_INTEGRATION,
                validationPassed = true,
                testResult = "52/52 passed",
                preSha256 = "abc",
                postSha256 = "def",
                diffSummary = "Added retry backoff",
                rolledBack = false,
                notes = "Verified in sandbox"
            )
        )
        val reloaded = MaintenanceAuditLog(logFile).readRecent(10)
        assertEquals(1, reloaded.size)
        assertEquals("transient_api_5xx_or_429", reloaded[0].patternId)
        assertTrue(log.buildSummaryReport(5).contains("PASSED"))

        val healthy = PostPatchHealthMonitor.evaluate(
            PostPatchTelemetry(
                baselineErrorsPerMin = 1.0,
                postPatchErrorsPerMin = 0.8,
                healthCheckPassed = true,
                newCriticalCrashDetected = false,
                elapsedSinceDeployMs = 30_000L
            )
        )
        assertFalse(healthy.shouldRollback)

        val spike = PostPatchHealthMonitor.evaluate(
            PostPatchTelemetry(
                baselineErrorsPerMin = 1.0,
                postPatchErrorsPerMin = 2.5,
                healthCheckPassed = true,
                newCriticalCrashDetected = false,
                elapsedSinceDeployMs = 30_000L
            )
        )
        assertTrue(spike.shouldRollback)

        val crash = PostPatchHealthMonitor.evaluate(
            PostPatchTelemetry(
                baselineErrorsPerMin = 0.0,
                postPatchErrorsPerMin = 0.0,
                healthCheckPassed = true,
                newCriticalCrashDetected = true,
                elapsedSinceDeployMs = 10_000L
            )
        )
        assertTrue(crash.shouldRollback)
    }
}
