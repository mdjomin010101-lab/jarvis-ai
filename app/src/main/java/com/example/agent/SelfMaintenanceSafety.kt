package com.example.agent

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID

enum class ErrorCategory(val label: String) {
    RUNTIME_EXCEPTION("Runtime Exception"),
    SCHEMA_MISMATCH("Schema Mismatch"),
    DEPRECATED_DEPENDENCY("Deprecated Dependency"),
    FLAKY_INTEGRATION("Flaky Integration"),
    CONFIG_DRIFT("Configuration Drift"),
    PERFORMANCE_DEGRADATION("Performance Degradation"),
    UNKNOWN("Unknown")
}

enum class PlaybookRisk(val rank: Int) {
    LOW(1),
    MEDIUM(2),
    HIGH(3)
}

data class KnownPatternPlaybook(
    val id: String,
    val title: String,
    val category: ErrorCategory,
    val risk: PlaybookRisk,
    val signatures: List<String>,
    val remediationSummary: String,
    val recommendedModule: String,
    val allowFastTrackWhenPolicyEnabled: Boolean = false
)

data class ClassifiedError(
    val problemId: String,
    val fingerprint: String,
    val category: ErrorCategory,
    val severity: ProblemSeverity,
    val confidence: Double,
    val matchedPlaybook: KnownPatternPlaybook?,
    val suspectedModule: String,
    val suspectedFunction: String,
    val suspectedLine: Int,
    val canFastTrack: Boolean
)

/**
 * Safety policy controlling autonomous fast-track eligibility, pre-update gates,
 * protected security/auth/data paths, and post-patch rollback thresholds.
 *
 * By default [autonomousFastTrackEnabled] is `false` to preserve the owner's
 * permanent two-step YES permission rule for all code updates.
 */
data class SelfMaintenanceSafetyPolicy(
    val autonomousFastTrackEnabled: Boolean = false,
    val minConfidenceThreshold: Double = 0.85,
    val postPatchMonitorWindowMs: Long = 120_000L,
    val maxErrorRateSpikeRatio: Double = 1.5,
    val requireUnitTestsPass: Boolean = true,
    val protectedPathSubstrings: List<String> = DEFAULT_PROTECTED_PATHS
) {
    fun isProtectedPath(relativePath: String): Boolean {
        val norm = relativePath.trim().replace('\\', '/').lowercase(Locale.US)
        return protectedPathSubstrings.any { pattern -> norm.contains(pattern.lowercase(Locale.US)) }
    }

    companion object {
        val DEFAULT_PROTECTED_PATHS = listOf(
            "securekeystore",
            "githubcredentialstore",
            "learningpermissiongate",
            "androidmanifest.xml",
            "signingconfigs",
            "debug.keystore",
            "appdatabase.kt",
            "build.gradle.kts",
            "settings.gradle.kts",
            "selfmaintenancesafety.kt"
        )
    }
}

object KnownPatternRegistry {
    val defaultPlaybooks: List<KnownPatternPlaybook> = listOf(
        KnownPatternPlaybook(
            id = "thinking_config_unsupported",
            title = "Unsupported thinkingConfig parameter (HTTP 400)",
            category = ErrorCategory.SCHEMA_MISMATCH,
            risk = PlaybookRisk.LOW,
            signatures = listOf("thinkinglevel", "thinking_level", "thinkingbudget", "thinkingconfig"),
            remediationSummary = "Strip thinkingConfig for unsupported models and apply GeminiDirectAiRepository.applySafeThinkingConfig().",
            recommendedModule = "app/src/main/java/com/example/data/ai/GeminiDirectAiRepository.kt",
            allowFastTrackWhenPolicyEnabled = true
        ),
        KnownPatternPlaybook(
            id = "image_modality_rejected",
            title = "Unsupported responseModalities combination (HTTP 400)",
            category = ErrorCategory.SCHEMA_MISMATCH,
            risk = PlaybookRisk.LOW,
            signatures = listOf("responsemodalities", "response_modalities", "modalit"),
            remediationSummary = "Retry image generation request once with IMAGE-only responseModalities.",
            recommendedModule = "app/src/main/java/com/example/data/ai/GeminiMediaClient.kt",
            allowFastTrackWhenPolicyEnabled = true
        ),
        KnownPatternPlaybook(
            id = "duplicate_model_prefix",
            title = "Duplicated models/ prefix in endpoint path",
            category = ErrorCategory.CONFIG_DRIFT,
            risk = PlaybookRisk.LOW,
            signatures = listOf("models/models/", "unexpected model name format"),
            remediationSummary = "Normalize model IDs with .trim().removePrefix(\"models/\") before building endpoint URLs.",
            recommendedModule = "app/src/main/java/com/example/data/ai/GeminiMediaClient.kt",
            allowFastTrackWhenPolicyEnabled = true
        ),
        KnownPatternPlaybook(
            id = "transient_api_5xx_or_429",
            title = "Transient upstream API rate limit or 5xx error",
            category = ErrorCategory.FLAKY_INTEGRATION,
            risk = PlaybookRisk.LOW,
            signatures = listOf("http 503", "http 502", "http 504", "http 500", "http 429", "server busy", "unavailable"),
            remediationSummary = "Retry with bounded backoff and fall back cleanly to alternate verified model.",
            recommendedModule = "app/src/main/java/com/example/data/ai/GeminiMediaClient.kt",
            allowFastTrackWhenPolicyEnabled = true
        ),
        KnownPatternPlaybook(
            id = "corrupt_source_image",
            title = "Unreadable, empty, or corrupt source image attachment",
            category = ErrorCategory.RUNTIME_EXCEPTION,
            risk = PlaybookRisk.LOW,
            signatures = listOf("sourceimageloadexception", "ডিকোড করা যায়নি", "খালি (0 bytes)", "সঠিক ছবি নয়"),
            remediationSummary = "Fail fast before model calls and show a clear error banner requesting a valid JPG/PNG/WebP image.",
            recommendedModule = "app/src/main/java/com/example/data/ai/GeminiMediaClient.kt",
            allowFastTrackWhenPolicyEnabled = true
        ),
        KnownPatternPlaybook(
            id = "network_offline_cache_fallback",
            title = "Offline or unreachable documentation/API endpoint",
            category = ErrorCategory.FLAKY_INTEGRATION,
            risk = PlaybookRisk.LOW,
            signatures = listOf("unknownhostexception", "connectexception", "ইন্টারনেট সংযোগ নেই", "offline"),
            remediationSummary = "Serve verified results from OfflineDocCache / local Room notes without doomed retries.",
            recommendedModule = "app/src/main/java/com/example/data/remote/DocSearchService.kt",
            allowFastTrackWhenPolicyEnabled = true
        ),
        KnownPatternPlaybook(
            id = "auth_key_rejected",
            title = "Invalid or unauthorized API key (HTTP 401/403)",
            category = ErrorCategory.CONFIG_DRIFT,
            risk = PlaybookRisk.HIGH,
            signatures = listOf("api_key_invalid", "api key not valid", "http 401", "http 403", "unauthenticated"),
            remediationSummary = "Stop retries immediately and prompt owner to update the API key in Settings.",
            recommendedModule = "app/src/main/java/com/example/data/local/SecureKeyStore.kt",
            allowFastTrackWhenPolicyEnabled = false
        ),
        KnownPatternPlaybook(
            id = "slow_timeout_degradation",
            title = "Slow request or logcat timeout degradation",
            category = ErrorCategory.PERFORMANCE_DEGRADATION,
            risk = PlaybookRisk.MEDIUM,
            signatures = listOf("sockettimeoutexception", "timeout", "টাইমআউট", "outofmemoryerror"),
            remediationSummary = "Apply bounded timeouts and avoid oversized payloads or unbounded reads.",
            recommendedModule = "app/src/main/java/com/example/agent/AppDiagnosticsMonitor.kt",
            allowFastTrackWhenPolicyEnabled = false
        )
    )

    fun findBestMatch(
        combinedText: String,
        playbooks: List<KnownPatternPlaybook> = defaultPlaybooks
    ): Pair<KnownPatternPlaybook?, Double> {
        val lower = combinedText.lowercase(Locale.US)
        var best: KnownPatternPlaybook? = null
        var bestScore = 0.0
        for (pb in playbooks) {
            val hits = pb.signatures.count { sig -> lower.contains(sig.lowercase(Locale.US)) }
            if (hits > 0) {
                val score = (0.75 + 0.12 * hits).coerceAtMost(0.98)
                if (score > bestScore) {
                    best = pb
                    bestScore = score
                }
            }
        }
        return best to bestScore
    }
}

object ErrorClassifier {
    fun classify(
        problem: DetectedProblem,
        policy: SelfMaintenanceSafetyPolicy = SelfMaintenanceSafetyPolicy(),
        playbooks: List<KnownPatternPlaybook> = KnownPatternRegistry.defaultPlaybooks
    ): ClassifiedError {
        val combined = listOf(
            problem.title,
            problem.simpleExplanation,
            problem.technicalDetail,
            problem.rootCause
        ).joinToString(" ")
        val lower = combined.lowercase(Locale.US)

        val (matched, matchConfidence) = KnownPatternRegistry.findBestMatch(combined, playbooks)
        val category = matched?.category ?: when {
            "deprecated" in lower || "removed api" in lower -> ErrorCategory.DEPRECATED_DEPENDENCY
            "schema" in lower || "invalid_argument" in lower || "jsonexception" in lower -> ErrorCategory.SCHEMA_MISMATCH
            "timeout" in lower || "memory" in lower || "anr" in lower || "slow" in lower -> ErrorCategory.PERFORMANCE_DEGRADATION
            "http 5" in lower || "429" in lower || "network" in lower || "socket" in lower -> ErrorCategory.FLAKY_INTEGRATION
            "config" in lower || "missing" in lower || "permission" in lower -> ErrorCategory.CONFIG_DRIFT
            "exception" in lower || "crash" in lower || "nullpointer" in lower -> ErrorCategory.RUNTIME_EXCEPTION
            else -> ErrorCategory.UNKNOWN
        }
        val confidence = if (matched != null) {
            matchConfidence
        } else if (category != ErrorCategory.UNKNOWN) {
            0.65
        } else {
            0.35
        }

        val module = problem.suspectedFile.ifBlank { matched?.recommendedModule.orEmpty() }
        val fingerprint = problem.fingerprint.ifBlank {
            SelfMaintenanceEngine.sha256Hex("${problem.title}|$module|${problem.suspectedFunction}")
        }
        val canFastTrack = policy.autonomousFastTrackEnabled &&
            matched != null &&
            matched.allowFastTrackWhenPolicyEnabled &&
            matched.risk == PlaybookRisk.LOW &&
            confidence >= policy.minConfidenceThreshold &&
            !policy.isProtectedPath(module)

        return ClassifiedError(
            problemId = problem.id,
            fingerprint = fingerprint,
            category = category,
            severity = problem.severity,
            confidence = confidence,
            matchedPlaybook = matched,
            suspectedModule = module,
            suspectedFunction = problem.suspectedFunction,
            suspectedLine = problem.suspectedLine,
            canFastTrack = canFastTrack
        )
    }
}

data class PreUpdateValidationResult(
    val passed: Boolean,
    val blockedReasons: List<String>,
    val warnings: List<String>,
    val preEditSha256: String,
    val postEditSha256: String,
    val touchesProtectedPath: Boolean
)

object PreUpdateValidator {
    fun validatePatch(
        relativePath: String,
        originalContent: String,
        updatedContent: String,
        confidence: Double = 1.0,
        policy: SelfMaintenanceSafetyPolicy = SelfMaintenanceSafetyPolicy()
    ): PreUpdateValidationResult {
        val blocked = mutableListOf<String>()
        val warnings = mutableListOf<String>()
        val preSha = SelfMaintenanceEngine.sha256Hex(originalContent)
        val postSha = SelfMaintenanceEngine.sha256Hex(updatedContent)
        val protectedPath = policy.isProtectedPath(relativePath)

        if (protectedPath) {
            blocked.add("Protected security/auth/permission/build path cannot be auto-patched: $relativePath")
        }
        if (confidence < policy.minConfidenceThreshold) {
            blocked.add("Patch confidence (${String.format(Locale.US, "%.2f", confidence)}) is below minimum threshold (${policy.minConfidenceThreshold}).")
        }
        if (updatedContent.isBlank()) {
            blocked.add("Updated file content is empty.")
        }
        if (updatedContent == originalContent) {
            warnings.add("Updated content is identical to original content (no-op patch).")
        }
        if (updatedContent.indexOf('\u0000') >= 0) {
            blocked.add("Binary/null byte corruption detected in updated content.")
        }
        if (hasGitMergeConflictMarkers(updatedContent)) {
            blocked.add("Git merge conflict markers detected in updated content.")
        }

        val lowerPath = relativePath.lowercase(Locale.US)
        when {
            lowerPath.endsWith(".kt") || lowerPath.endsWith(".kts") -> {
                if (lowerPath.endsWith(".kt") && !Regex("^\\s*package\\s+[\\w.]+", RegexOption.MULTILINE).containsMatchIn(updatedContent)) {
                    blocked.add("Kotlin file is missing a valid package declaration.")
                }
                checkBalancedDelimiters(updatedContent)?.let { blocked.add(it) }
                if (updatedContent.contains("signingConfigs") && !originalContent.contains("signingConfigs")) {
                    blocked.add("Patch attempts to alter signingConfigs.")
                }
                if (Regex("AIza[0-9A-Za-z_\\-]{20,}").containsMatchIn(updatedContent) &&
                    !Regex("AIza[0-9A-Za-z_\\-]{20,}").containsMatchIn(originalContent)
                ) {
                    blocked.add("Potential hardcoded API key detected in patch.")
                }
            }
            lowerPath.endsWith(".json") -> {
                val parsed = runCatching {
                    val trimmed = updatedContent.trim()
                    if (trimmed.startsWith("[")) JSONArray(trimmed) else JSONObject(trimmed)
                }
                if (parsed.isFailure) {
                    blocked.add("Invalid JSON configuration schema: ${parsed.exceptionOrNull()?.message}")
                }
            }
        }

        return PreUpdateValidationResult(
            passed = blocked.isEmpty(),
            blockedReasons = blocked,
            warnings = warnings,
            preEditSha256 = preSha,
            postEditSha256 = postSha,
            touchesProtectedPath = protectedPath
        )
    }

    private fun hasGitMergeConflictMarkers(content: String): Boolean {
        return content.lineSequence().any { line ->
            line.startsWith("<<<<<<< ") || line == "=======" || line.startsWith(">>>>>>> ")
        }
    }

    internal fun checkBalancedDelimiters(code: String): String? {
        var braces = 0
        var parens = 0
        var brackets = 0
        var inLineComment = false
        var inBlockComment = false
        var inString = false
        var inTripleString = false
        var inChar = false
        var i = 0

        while (i < code.length) {
            val c = code[i]
            val next = if (i + 1 < code.length) code[i + 1] else '\u0000'
            val next2 = if (i + 2 < code.length) code[i + 2] else '\u0000'

            when {
                inLineComment -> {
                    if (c == '\n') inLineComment = false
                }
                inBlockComment -> {
                    if (c == '*' && next == '/') {
                        inBlockComment = false
                        i++
                    }
                }
                inTripleString -> {
                    if (c == '"' && next == '"' && next2 == '"') {
                        inTripleString = false
                        i += 2
                    }
                }
                inString -> {
                    if (c == '\\') {
                        i++
                    } else if (c == '"') {
                        inString = false
                    }
                }
                inChar -> {
                    if (c == '\\') {
                        i++
                    } else if (c == '\'') {
                        inChar = false
                    }
                }
                else -> {
                    when {
                        c == '/' && next == '/' -> {
                            inLineComment = true
                            i++
                        }
                        c == '/' && next == '*' -> {
                            inBlockComment = true
                            i++
                        }
                        c == '"' && next == '"' && next2 == '"' -> {
                            inTripleString = true
                            i += 2
                        }
                        c == '"' -> inString = true
                        c == '\'' -> inChar = true
                        c == '{' -> braces++
                        c == '}' -> {
                            braces--
                            if (braces < 0) return "Syntax error: unexpected closing brace '}'."
                        }
                        c == '(' -> parens++
                        c == ')' -> {
                            parens--
                            if (parens < 0) return "Syntax error: unexpected closing parenthesis ')'."
                        }
                        c == '[' -> brackets++
                        c == ']' -> {
                            brackets--
                            if (brackets < 0) return "Syntax error: unexpected closing bracket ']'."
                        }
                    }
                }
            }
            i++
        }

        return when {
            inBlockComment -> "Syntax error: unterminated block comment."
            inTripleString -> "Syntax error: unterminated triple-quoted string."
            inString -> "Syntax error: unterminated string literal."
            braces != 0 -> "Syntax error: unbalanced curly braces (delta=$braces)."
            parens != 0 -> "Syntax error: unbalanced parentheses (delta=$parens)."
            brackets != 0 -> "Syntax error: unbalanced square brackets (delta=$brackets)."
            else -> null
        }
    }
}

object AtomicChecksumFileWriter {
    /**
     * Writes UTF-8 content to a temp file, syncs to disk, verifies the SHA-256 checksum
     * on read-back, then atomically moves it into place. Returns the verified SHA-256 hex.
     */
    fun writeAtomicallyWithVerification(
        targetFile: File,
        content: String,
        expectedPostSha256: String? = null
    ): String {
        val bytes = content.toByteArray(Charsets.UTF_8)
        val computedSha = sha256BytesHex(bytes)
        if (expectedPostSha256 != null && !computedSha.equals(expectedPostSha256, ignoreCase = true)) {
            throw IOException("Checksum mismatch before write (expected=$expectedPostSha256, actual=$computedSha).")
        }

        val parent = targetFile.parentFile ?: throw IOException("Target parent directory missing: ${targetFile.path}")
        if (!parent.exists() && !parent.mkdirs()) {
            throw IOException("Failed to create parent directory: ${parent.path}")
        }

        val tempFile = File(parent, ".${targetFile.name}.${UUID.randomUUID()}.tmp")
        try {
            FileOutputStream(tempFile).use { fos ->
                fos.write(bytes)
                fos.flush()
                runCatching { fos.fd.sync() }
            }
            val readBackSha = sha256BytesHex(tempFile.readBytes())
            if (readBackSha != computedSha) {
                throw IOException("Checksum verification failed after temp write; aborting atomic replace.")
            }
            try {
                Files.move(
                    tempFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                    StandardCopyOption.ATOMIC_MOVE
                )
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(
                    tempFile.toPath(),
                    targetFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING
                )
            }
            val finalSha = sha256BytesHex(targetFile.readBytes())
            if (finalSha != computedSha) {
                throw IOException("Checksum mismatch after atomic replace for ${targetFile.name}.")
            }
            return finalSha
        } finally {
            if (tempFile.exists()) {
                runCatching { tempFile.delete() }
            }
        }
    }

    private fun sha256BytesHex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.joinToString("") { "%02x".format(it) }
    }
}

enum class AuditEventType {
    ERROR_DETECTED,
    PATTERN_MATCHED,
    PRE_UPDATE_VALIDATION,
    PATCH_DEPLOYED,
    ROLLBACK_TRIGGERED
}

data class MaintenanceAuditEntry(
    val id: String,
    val timestampMs: Long,
    val eventType: AuditEventType,
    val targetFile: String,
    val patternId: String,
    val category: ErrorCategory,
    val validationPassed: Boolean,
    val testResult: String,
    val preSha256: String,
    val postSha256: String,
    val diffSummary: String,
    val rolledBack: Boolean,
    val notes: String
)

/**
 * Append-only JSONL immutable audit log of every self-maintenance detection,
 * pattern match, pre-update validation, deployment, and rollback event.
 */
class MaintenanceAuditLog(private val logFile: File) {
    private val lock = Any()
    private val timeFmt = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)

    fun append(entry: MaintenanceAuditEntry) {
        synchronized(lock) {
            logFile.parentFile?.mkdirs()
            val json = JSONObject()
                .put("id", entry.id)
                .put("timestampMs", entry.timestampMs)
                .put("eventType", entry.eventType.name)
                .put("targetFile", entry.targetFile)
                .put("patternId", entry.patternId)
                .put("category", entry.category.name)
                .put("validationPassed", entry.validationPassed)
                .put("testResult", entry.testResult)
                .put("preSha256", entry.preSha256)
                .put("postSha256", entry.postSha256)
                .put("diffSummary", entry.diffSummary.take(400))
                .put("rolledBack", entry.rolledBack)
                .put("notes", entry.notes.take(400))
            logFile.appendText(json.toString() + "\n", Charsets.UTF_8)
        }
    }

    fun readRecent(limit: Int = 50): List<MaintenanceAuditEntry> {
        synchronized(lock) {
            if (!logFile.isFile) return emptyList()
            val lines = runCatching { logFile.readLines(Charsets.UTF_8) }.getOrDefault(emptyList())
            return lines.asReversed()
                .asSequence()
                .filter { it.isNotBlank() }
                .mapNotNull { line ->
                    runCatching {
                        val o = JSONObject(line)
                        MaintenanceAuditEntry(
                            id = o.optString("id"),
                            timestampMs = o.optLong("timestampMs", 0L),
                            eventType = runCatching {
                                AuditEventType.valueOf(o.optString("eventType"))
                            }.getOrDefault(AuditEventType.ERROR_DETECTED),
                            targetFile = o.optString("targetFile"),
                            patternId = o.optString("patternId"),
                            category = runCatching {
                                ErrorCategory.valueOf(o.optString("category"))
                            }.getOrDefault(ErrorCategory.UNKNOWN),
                            validationPassed = o.optBoolean("validationPassed", false),
                            testResult = o.optString("testResult"),
                            preSha256 = o.optString("preSha256"),
                            postSha256 = o.optString("postSha256"),
                            diffSummary = o.optString("diffSummary"),
                            rolledBack = o.optBoolean("rolledBack", false),
                            notes = o.optString("notes")
                        )
                    }.getOrNull()
                }
                .take(limit.coerceAtLeast(1))
                .toList()
        }
    }

    fun buildSummaryReport(limit: Int = 10): String {
        val entries = readRecent(limit)
        if (entries.isEmpty()) return "No self-maintenance audit events recorded yet."
        return buildString {
            append("Self-Maintenance Audit Summary (latest ${entries.size}):\n")
            entries.forEach { e ->
                val ts = synchronized(timeFmt) { timeFmt.format(Date(e.timestampMs)) }
                val status = when {
                    e.rolledBack -> "ROLLED_BACK"
                    e.validationPassed -> "PASSED"
                    else -> "BLOCKED"
                }
                append("- [$ts] ${e.eventType.name} | $status | ${e.targetFile.ifBlank { "system" }}")
                if (e.patternId.isNotBlank()) append(" (pattern=${e.patternId})")
                if (e.notes.isNotBlank()) append(" — ${e.notes}")
                append("\n")
            }
        }.trim()
    }
}

data class PostPatchTelemetry(
    val baselineErrorsPerMin: Double,
    val postPatchErrorsPerMin: Double,
    val healthCheckPassed: Boolean,
    val newCriticalCrashDetected: Boolean,
    val elapsedSinceDeployMs: Long
)

data class RollbackDecision(
    val shouldRollback: Boolean,
    val reason: String
)

object PostPatchHealthMonitor {
    fun evaluate(
        telemetry: PostPatchTelemetry,
        policy: SelfMaintenanceSafetyPolicy = SelfMaintenanceSafetyPolicy()
    ): RollbackDecision {
        if (telemetry.newCriticalCrashDetected) {
            return RollbackDecision(true, "New critical crash detected during post-patch monitoring.")
        }
        if (!telemetry.healthCheckPassed) {
            return RollbackDecision(true, "Post-patch health check failed.")
        }
        val baseline = telemetry.baselineErrorsPerMin.coerceAtLeast(0.0)
        val post = telemetry.postPatchErrorsPerMin.coerceAtLeast(0.0)
        if (baseline == 0.0 && post >= 1.0) {
            return RollbackDecision(true, "Error rate jumped from 0.0 to $post/min after patch.")
        }
        if (baseline > 0.0 && post > baseline * policy.maxErrorRateSpikeRatio) {
            return RollbackDecision(
                true,
                "Error rate spike detected ($post/min > ${baseline * policy.maxErrorRateSpikeRatio}/min threshold)."
            )
        }
        return RollbackDecision(false, "Post-patch telemetry is healthy.")
    }
}
