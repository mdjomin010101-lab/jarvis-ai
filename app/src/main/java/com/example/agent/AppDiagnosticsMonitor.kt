package com.example.agent

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

enum class ProblemSeverity(val rank: Int, val labelBn: String, val badgeText: String) {
    CRITICAL(4, "অতি জরুরি", "CRITICAL"),
    HIGH(3, "বেশি গুরুত্বপূর্ণ", "HIGH"),
    MEDIUM(2, "মাঝারি", "MEDIUM"),
    LOW(1, "কম গুরুত্বপূর্ণ", "LOW")
}

data class ExactCodeLocation(
    val file: String,
    val function: String,
    val line: Int
) {
    fun formatLocation(): String = buildString {
        append(file.ifBlank { "unknown file" })
        if (function.isNotBlank()) append(" -> ").append(function).append("()")
        if (line > 0) append(" : line ").append(line)
    }
}

data class RootCauseAnalysis(
    val symptom: String,
    val realCause: String,
    val realCauseBn: String,
    val affectedFeatures: List<String>
)

data class RuntimeErrorLogEntry(
    val id: String,
    val source: String,
    val title: String,
    val message: String,
    val file: String,
    val function: String,
    val line: Int,
    val stackTrace: String,
    val severity: ProblemSeverity,
    val timestampMs: Long
)

data class DetectedProblem(
    val id: String,
    val title: String,
    val simpleExplanation: String,
    val suspectedFile: String,
    val technicalDetail: String,
    val detectedAtMs: Long,
    val canAttemptLocalRecovery: Boolean = true,
    val suspectedFunction: String = "",
    val suspectedLine: Int = 0,
    val severity: ProblemSeverity = ProblemSeverity.MEDIUM,
    val rootCause: String = "",
    val affectedFeatures: List<String> = emptyList(),
    val fingerprint: String = ""
) {
    fun locationSummary(): String = buildString {
        append(suspectedFile.ifBlank { "unknown file" })
        if (suspectedFunction.isNotBlank()) append(" -> ").append(suspectedFunction).append("()")
        if (suspectedLine > 0) append(" (line ").append(suspectedLine).append(")")
    }
}

data class PreUpdateDiagnosticReport(
    val rankedProblems: List<DetectedProblem>,
    val scannedLogCount: Int,
    val scannedCrashCount: Int,
    val skippedAlreadyFixedCount: Int,
    val summaryBn: String,
    val rootCauseBriefBn: String,
    val scannedAtMs: Long = System.currentTimeMillis()
)

/**
 * Captures, parses, persists, and ranks real errors/crashes inside JARVIS
 * (uncaught exceptions, runtime error logs, logcat errors, and subsystem checks),
 * extracting exact file/function/line, tracing root causes and cross-feature impact,
 * and never silently modifying code without explicit owner permission.
 */
class AppDiagnosticsMonitor(
    context: Context,
    private val logcatReader: (() -> List<String>)? = null
) {
    private val appContext = context.applicationContext
    private val crashFile = File(appContext.filesDir, "jarvis_last_crash.json")
    private val errorLogFile = File(appContext.filesDir, "jarvis_error_logs.json")
    private val lock = Any()

    private val _problems = MutableStateFlow<List<DetectedProblem>>(emptyList())
    val problems: StateFlow<List<DetectedProblem>> = _problems.asStateFlow()

    @Volatile
    private var crashHookInstalled = false

    init {
        loadPersistedErrorsAndCrash()
    }

    fun installUncaughtExceptionMonitor() {
        if (crashHookInstalled) return
        crashHookInstalled = true
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val loc = extractLocationFromThrowable(throwable)
                val stack = throwable.stackTraceToString().take(1200)
                val analysis = analyzeRootCauseAndImpact(
                    title = "App Crash (${throwable.javaClass.simpleName})",
                    detail = stack,
                    file = loc.file,
                    function = loc.function
                )
                val explanation = "অ্যাপ হঠাৎ বন্ধ হয়ে যাওয়ার সমস্যা হয়েছে (${loc.formatLocation()}): " +
                    "${analysis.realCauseBn}। প্রবলেম: ${throwable.message?.take(120) ?: throwable.javaClass.simpleName}"
                val id = "crash_${System.currentTimeMillis()}"
                val obj = JSONObject()
                    .put("id", id)
                    .put("title", "App Crash (${throwable.javaClass.simpleName})")
                    .put("simpleExplanation", explanation)
                    .put("suspectedFile", loc.file)
                    .put("suspectedFunction", loc.function)
                    .put("suspectedLine", loc.line)
                    .put("severity", ProblemSeverity.CRITICAL.name)
                    .put("rootCause", analysis.realCauseBn)
                    .put("affectedFeatures", JSONArray(analysis.affectedFeatures))
                    .put("technicalDetail", "Thread=${thread.name}: $stack")
                    .put("detectedAtMs", System.currentTimeMillis())
                crashFile.writeText(obj.toString(), Charsets.UTF_8)

                appendErrorLogInternal(
                    RuntimeErrorLogEntry(
                        id = id,
                        source = "UncaughtCrash",
                        title = "App Crash (${throwable.javaClass.simpleName})",
                        message = throwable.message.orEmpty().take(220),
                        file = loc.file,
                        function = loc.function,
                        line = loc.line,
                        stackTrace = stack,
                        severity = ProblemSeverity.CRITICAL,
                        timestampMs = System.currentTimeMillis()
                    )
                )
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    fun recordRuntimeException(
        source: String,
        throwable: Throwable,
        simpleExplanation: String = "",
        severity: ProblemSeverity = ProblemSeverity.HIGH
    ): DetectedProblem {
        val loc = extractLocationFromThrowable(throwable)
        val stack = throwable.stackTraceToString().take(900)
        val title = "$source error (${throwable.javaClass.simpleName})"
        val analysis = analyzeRootCauseAndImpact(title, stack, loc.file, loc.function)
        val entryId = "err_${System.currentTimeMillis()}_${source.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_")}"
        val now = System.currentTimeMillis()
        appendErrorLogInternal(
            RuntimeErrorLogEntry(
                id = entryId,
                source = source,
                title = title,
                message = throwable.message.orEmpty().take(220),
                file = loc.file,
                function = loc.function,
                line = loc.line,
                stackTrace = stack,
                severity = severity,
                timestampMs = now
            )
        )
        val fp = computeFingerprint(title, loc.file, loc.function, loc.line)
        return reportProblem(
            key = "runtime_$fp",
            title = title,
            simpleExplanation = simpleExplanation.ifBlank {
                "${loc.formatLocation()} এ সমস্যা হয়েছে: ${analysis.realCauseBn}"
            },
            suspectedFile = loc.file,
            technicalDetail = stack,
            suspectedFunction = loc.function,
            suspectedLine = loc.line,
            severity = severity,
            rootCause = analysis.realCauseBn,
            affectedFeatures = analysis.affectedFeatures,
            fingerprint = fp
        )
    }

    fun recordRuntimeErrorLog(
        source: String,
        message: String,
        stackTrace: String = "",
        severity: ProblemSeverity = ProblemSeverity.HIGH,
        fallbackFile: String = ""
    ) {
        val detail = if (stackTrace.isNotBlank()) "$message\n$stackTrace" else message
        val loc = extractLocationFromStackString(detail, fallbackFile = fallbackFile)
        appendErrorLogInternal(
            RuntimeErrorLogEntry(
                id = "log_${System.currentTimeMillis()}_${source.lowercase(Locale.US).replace(Regex("[^a-z0-9]+"), "_")}",
                source = source,
                title = "$source Error",
                message = message.take(260),
                file = loc.file,
                function = loc.function,
                line = loc.line,
                stackTrace = detail.take(900),
                severity = severity,
                timestampMs = System.currentTimeMillis()
            )
        )
    }

    fun reportProblem(
        key: String,
        title: String,
        simpleExplanation: String,
        suspectedFile: String,
        technicalDetail: String,
        suspectedFunction: String = "",
        suspectedLine: Int = 0,
        severity: ProblemSeverity? = null,
        rootCause: String = "",
        affectedFeatures: List<String> = emptyList(),
        fingerprint: String = ""
    ): DetectedProblem {
        val now = System.currentTimeMillis()
        val parsedLoc = extractLocationFromStackString(technicalDetail, fallbackFile = suspectedFile)
        val resolvedFile = parsedLoc.file.ifBlank { suspectedFile }
        val resolvedFn = suspectedFunction.ifBlank { parsedLoc.function }
        val resolvedLine = if (suspectedLine > 0) suspectedLine else parsedLoc.line
        val resolvedSeverity = severity ?: inferSeverity(key, title, technicalDetail)
        val analysis = analyzeRootCauseAndImpact(title, technicalDetail, resolvedFile, resolvedFn)
        val resolvedCause = rootCause.ifBlank { analysis.realCauseBn }
        val resolvedImpact = if (affectedFeatures.isNotEmpty()) affectedFeatures else analysis.affectedFeatures
        val resolvedFingerprint = fingerprint.ifBlank {
            computeFingerprint(title.ifBlank { key }, resolvedFile, resolvedFn, resolvedLine)
        }

        val problem = DetectedProblem(
            id = key,
            title = title,
            simpleExplanation = simpleExplanation,
            suspectedFile = resolvedFile,
            technicalDetail = technicalDetail.take(800),
            detectedAtMs = now,
            suspectedFunction = resolvedFn,
            suspectedLine = resolvedLine,
            severity = resolvedSeverity,
            rootCause = resolvedCause,
            affectedFeatures = resolvedImpact,
            fingerprint = resolvedFingerprint
        )
        synchronized(lock) {
            val updated = rankProblems(_problems.value.filterNot { it.id == key } + problem)
                .take(16)
            _problems.value = updated
        }
        return problem
    }

    fun resolveProblem(problemId: String, deleteCrashFile: Boolean = true) {
        synchronized(lock) {
            val removed = _problems.value.firstOrNull { it.id == problemId }
            _problems.value = _problems.value.filterNot { it.id == problemId }
            if (deleteCrashFile) {
                if (problemId.startsWith("crash_") && crashFile.exists()) {
                    runCatching { crashFile.delete() }
                }
                if (removed != null) {
                    val logs = loadErrorLogsInternal().filterNot {
                        it.id == problemId ||
                            computeFingerprint(it.title, it.file, it.function, it.line) == removed.fingerprint
                    }
                    saveErrorLogsInternal(logs)
                }
            }
        }
    }

    fun getRecordedErrorLogs(): List<RuntimeErrorLogEntry> = synchronized(lock) {
        loadErrorLogsInternal()
    }

    fun runHealthCheck(
        hasApiKey: Boolean,
        isAccessibilityConnected: Boolean,
        memoryNotesBytes: Long,
        isWebServerRunning: Boolean
    ): List<DetectedProblem> {
        if (!hasApiKey) {
            reportProblem(
                key = "missing_api_key",
                title = "Gemini API Key পাওয়া যায়নি",
                simpleExplanation = "AI উত্তর ও ওয়েব গেম তৈরির জন্য Settings-এ একটি Gemini API Key সংরক্ষণ করা দরকার।",
                suspectedFile = "app/src/main/java/com/example/data/local/SecureKeyStore.kt",
                technicalDetail = "SecureKeyStore.hasApiKey == false",
                suspectedFunction = "getApiKeyResult",
                suspectedLine = 45,
                severity = ProblemSeverity.CRITICAL,
                rootCause = "Settings-এ এখনো বৈধ Gemini API Key সেভ করা হয়নি বা কী ডিক্রিপ্ট হয়নি।",
                affectedFeatures = listOf("ভয়েস ও টেক্সট চ্যাট", "ছবি/ভিডিও তৈরি", "ওয়েব গেম বিল্ডার", "অটো-ডায়াগনসিস ও সেলফ-আপডেট")
            )
        } else {
            resolveProblem("missing_api_key")
        }

        if (memoryNotesBytes <= 0L) {
            reportProblem(
                key = "memory_notes_empty",
                title = "মেমরি নোটস ফাইল তৈরি হয়নি",
                simpleExplanation = "jarvis_memory_notes.md ফাইলটি পাওয়া যাচ্ছে না বা খালি।",
                suspectedFile = "app/src/main/java/com/example/agent/MemoryNotesManager.kt",
                technicalDetail = "notesFile.length() <= 0",
                suspectedFunction = "ensureAndReadInternal",
                suspectedLine = 309,
                severity = ProblemSeverity.MEDIUM,
                rootCause = "স্থায়ী মেমরি ফাইল ইনিশিয়ালাইজ হয়নি বা মুছে গেছে।",
                affectedFeatures = listOf("দীর্ঘমেয়াদী মেমরি", "কোড শেখার ইতিহাস", "আপডেট হিস্ট্রি লগ")
            )
        } else {
            resolveProblem("memory_notes_empty")
        }

        if (!isAccessibilityConnected) {
            reportProblem(
                key = "accessibility_disabled",
                title = "Accessibility অনুমতি বন্ধ আছে",
                simpleExplanation = "স্ক্রিন পড়া, ট্যাপ করা, টাইপ করা এবং আপনি ফোন ধরলে সাথে সাথে থামার জন্য Accessibility চালু করা দরকার।",
                suspectedFile = "app/src/main/java/com/example/agent/JarvisAccessibilityService.kt",
                technicalDetail = "JarvisAccessibilityService.isConnected == false",
                suspectedFunction = "onServiceConnected",
                suspectedLine = 42,
                severity = ProblemSeverity.HIGH,
                rootCause = "Android Accessibility সেটিংসে JARVIS সার্ভিস বন্ধ আছে।",
                affectedFeatures = listOf("স্ক্রিন পড়া", "অটো ট্যাপ ও টাইপ", "টাচ ডিটেকশনে পজ", "ইউটিউব/ব্রাউজার নিয়ন্ত্রণ")
            )
        } else {
            resolveProblem("accessibility_disabled")
        }

        return _problems.value
    }

    /**
     * Scans crash reports, persisted runtime error logs, device logcat errors,
     * and core health checks BEFORE any self-update or bug fix.
     * Ranks problems by severity + cross-feature impact, skips already-fixed fingerprints,
     * and produces a simple-language summary + root-cause & impact brief.
     */
    fun scanBeforeUpdate(
        hasApiKey: Boolean = true,
        isNetworkConnected: Boolean = true,
        isAccessibilityConnected: Boolean = true,
        hasMicPermission: Boolean = true,
        isSpeechAvailable: Boolean = true,
        memoryNotesBytes: Long = 1024L,
        fixedProblemFingerprints: Set<String> = emptySet(),
        includeLogcatScan: Boolean = true
    ): PreUpdateDiagnosticReport {
        val logEntries = synchronized(lock) { loadErrorLogsInternal() }
        var crashCount = if (crashFile.exists()) 1 else 0
        var scannedLogs = logEntries.size

        // Ingest persisted error logs into active problems unless already fixed
        for (entry in logEntries) {
            if (entry.source.equals("UncaughtCrash", ignoreCase = true)) {
                crashCount++
            }
            val fp = computeFingerprint(entry.title, entry.file, entry.function, entry.line)
            if (fp in fixedProblemFingerprints) continue

            val analysis = analyzeRootCauseAndImpact(entry.title, entry.stackTrace.ifBlank { entry.message }, entry.file, entry.function)
            val locText = ExactCodeLocation(entry.file, entry.function, entry.line).formatLocation()
            reportProblem(
                key = entry.id,
                title = entry.title,
                simpleExplanation = "$locText এ সমস্যা পাওয়া গেছে: ${analysis.realCauseBn}",
                suspectedFile = entry.file,
                technicalDetail = entry.stackTrace.ifBlank { entry.message },
                suspectedFunction = entry.function,
                suspectedLine = entry.line,
                severity = entry.severity,
                rootCause = analysis.realCauseBn,
                affectedFeatures = analysis.affectedFeatures,
                fingerprint = fp
            )
        }

        // Scan recent device logcat error lines (safe, non-blocking bounded read)
        if (includeLogcatScan) {
            val logcatLines = readRecentAppErrorLogLines()
            scannedLogs += logcatLines.size
            for ((idx, line) in logcatLines.withIndex()) {
                val loc = extractLocationFromStackString(line, fallbackFile = "app/src/main/java/com/example/ui/JarvisViewModel.kt")
                val title = "Recent Log Error (${loc.file.substringAfterLast('/')})"
                val fp = computeFingerprint(title, loc.file, loc.function, loc.line)
                if (fp in fixedProblemFingerprints) continue
                val analysis = analyzeRootCauseAndImpact(title, line, loc.file, loc.function)
                reportProblem(
                    key = "logcat_${fp.take(10)}_$idx",
                    title = title,
                    simpleExplanation = "অ্যাপ লগে ত্রুটি পাওয়া গেছে (${loc.formatLocation()}): ${analysis.realCauseBn}",
                    suspectedFile = loc.file,
                    technicalDetail = line,
                    suspectedFunction = loc.function,
                    suspectedLine = loc.line,
                    severity = inferSeverity("logcat", title, line),
                    rootCause = analysis.realCauseBn,
                    affectedFeatures = analysis.affectedFeatures,
                    fingerprint = fp
                )
            }
        }

        runFastSystemCheck(
            hasApiKey = hasApiKey,
            isNetworkConnected = isNetworkConnected,
            isAccessibilityConnected = isAccessibilityConnected,
            hasMicPermission = hasMicPermission,
            isSpeechAvailable = isSpeechAvailable,
            memoryNotesBytes = memoryNotesBytes
        )

        var skippedFixed = 0
        val filteredRanked = synchronized(lock) {
            val raw = _problems.value
            val remaining = raw.filter { prob ->
                val fp = prob.fingerprint.ifBlank {
                    computeFingerprint(prob.title.ifBlank { prob.id }, prob.suspectedFile, prob.suspectedFunction, prob.suspectedLine)
                }
                if (fp in fixedProblemFingerprints) {
                    skippedFixed++
                    false
                } else {
                    true
                }
            }
            rankProblems(remaining).also { _problems.value = it }
        }

        val summaryBn = buildPreUpdateSummaryBn(filteredRanked, scannedLogs, crashCount, skippedFixed)
        val rootBriefBn = buildRootCauseImpactBriefBn(filteredRanked)

        return PreUpdateDiagnosticReport(
            rankedProblems = filteredRanked,
            scannedLogCount = scannedLogs,
            scannedCrashCount = crashCount,
            skippedAlreadyFixedCount = skippedFixed,
            summaryBn = summaryBn,
            rootCauseBriefBn = rootBriefBn
        )
    }

    /**
     * Runs a fast, targeted health check ONLY when explicitly requested by the owner.
     */
    fun runFastSystemCheck(
        hasApiKey: Boolean,
        isNetworkConnected: Boolean,
        isAccessibilityConnected: Boolean,
        hasMicPermission: Boolean,
        isSpeechAvailable: Boolean,
        memoryNotesBytes: Long
    ): FastSystemCheckReport {
        val startedMs = System.currentTimeMillis()
        runHealthCheck(
            hasApiKey = hasApiKey,
            isAccessibilityConnected = isAccessibilityConnected,
            memoryNotesBytes = memoryNotesBytes,
            isWebServerRunning = true
        )

        if (!isNetworkConnected) {
            reportProblem(
                key = "no_internet",
                title = "ইন্টারনেট সংযোগ নেই",
                simpleExplanation = "অনলাইন উত্তর, কোড শেখা ও লাইভ ভয়েসের জন্য Wi-Fi বা মোবাইল ডেটা চালু করুন।",
                suspectedFile = "app/src/main/java/com/example/ui/JarvisViewModel.kt",
                technicalDetail = "NetworkCapabilities.NET_CAPABILITY_INTERNET == false",
                suspectedFunction = "runAppDiagnosticsNow",
                suspectedLine = 4284,
                severity = ProblemSeverity.HIGH,
                rootCause = "ডিভাইসে ইন্টারনেট বা ডেটা সংযোগ বন্ধ আছে।",
                affectedFeatures = listOf("Gemini AI উত্তর", "GitHub সেলফ-আপডেট", "অনলাইন কোড শেখা")
            )
        } else {
            resolveProblem("no_internet")
        }

        if (!hasMicPermission) {
            reportProblem(
                key = "missing_mic_permission",
                title = "মাইক্রোফোন অনুমতি নেই",
                simpleExplanation = "ভয়েস কথা বলার জন্য মাইক্রোফোন অনুমতি চালু করা দরকার।",
                suspectedFile = "app/src/main/AndroidManifest.xml",
                technicalDetail = "RECORD_AUDIO != PERMISSION_GRANTED",
                suspectedFunction = "RECORD_AUDIO",
                suspectedLine = 10,
                severity = ProblemSeverity.HIGH,
                rootCause = "অ্যাপটিকে মাইক্রোফোন ব্যবহারের অনুমতি দেওয়া হয়নি।",
                affectedFeatures = listOf("ভয়েস চ্যাট", "লাইভ ভয়েস", "ব্যাকগ্রাউন্ড লিসেনিং")
            )
        } else {
            resolveProblem("missing_mic_permission")
        }

        val currentProblems = synchronized(lock) {
            rankProblems(_problems.value).also { _problems.value = it }
        }
        val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
        val statusLines = buildList {
            add("AI Key: ${if (hasApiKey) "OK" else "Missing"} | Net: ${if (isNetworkConnected) "OK" else "Offline"}")
            add("Mic: ${if (hasMicPermission && isSpeechAvailable) "OK" else if (!hasMicPermission) "No Perm" else "Live Only"} | Memory: ${if (memoryNotesBytes > 0) "OK" else "Empty"}")
            add("Control (Accessibility): ${if (isAccessibilityConnected) "ON" else "OFF"} | Time: ${elapsedMs}ms")
            if (currentProblems.isEmpty()) {
                add("Result: All core systems normal — no issues found.")
            } else {
                val top = currentProblems.first()
                add("Issues (${currentProblems.size}, top ${top.severity.badgeText}): ${top.title} [${top.locationSummary()}]")
            }
        }

        return FastSystemCheckReport(
            problems = currentProblems,
            shortSummaryLines = statusLines,
            elapsedMs = elapsedMs
        )
    }

    data class FastSystemCheckReport(
        val problems: List<DetectedProblem>,
        val shortSummaryLines: List<String>,
        val elapsedMs: Long
    ) {
        fun formattedText(): String = shortSummaryLines.joinToString("\n")
    }

    private fun readRecentAppErrorLogLines(): List<String> {
        logcatReader?.let { reader ->
            return runCatching { reader().filter { it.isNotBlank() }.takeLast(25) }.getOrDefault(emptyList())
        }
        var proc: Process? = null
        return runCatching {
            val started = ProcessBuilder("logcat", "-d", "-t", "150", "*:E")
                .redirectErrorStream(true)
                .start()
            proc = started
            val buffer = StringBuilder()
            val readerThread = Thread {
                runCatching {
                    started.inputStream.bufferedReader(Charsets.UTF_8).use { reader ->
                        var count = 0
                        while (count < 200) {
                            val line = reader.readLine() ?: break
                            synchronized(buffer) {
                                if (buffer.length < 32_768) {
                                    buffer.append(line).append('\n')
                                }
                            }
                            count++
                        }
                    }
                }
            }.apply {
                isDaemon = true
                start()
            }
            val finished = started.waitFor(3, TimeUnit.SECONDS)
            if (!finished) {
                started.destroyForcibly()
            }
            readerThread.join(500L)
            val text = synchronized(buffer) { buffer.toString() }
            text.lines()
                .filter { line ->
                    ("com.example" in line || "AndroidRuntime" in line || "FATAL" in line) &&
                        !line.contains("ProcessBuilder")
                }
                .takeLast(12)
        }.getOrDefault(emptyList()).also {
            runCatching { proc?.destroyForcibly() }
        }
    }

    private fun appendErrorLogInternal(entry: RuntimeErrorLogEntry) {
        synchronized(lock) {
            val existing = loadErrorLogsInternal().toMutableList()
            existing.add(0, entry)
            saveErrorLogsInternal(existing.take(40))
        }
    }

    private fun loadErrorLogsInternal(): List<RuntimeErrorLogEntry> {
        if (!errorLogFile.isFile) return emptyList()
        return runCatching {
            val arr = JSONArray(errorLogFile.readText(Charsets.UTF_8))
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.optJSONObject(i) ?: continue
                    add(
                        RuntimeErrorLogEntry(
                            id = o.optString("id", "log_$i"),
                            source = o.optString("source", "Runtime"),
                            title = o.optString("title", "Error"),
                            message = o.optString("message", ""),
                            file = o.optString("file", ""),
                            function = o.optString("function", ""),
                            line = o.optInt("line", 0),
                            stackTrace = o.optString("stackTrace", ""),
                            severity = runCatching {
                                ProblemSeverity.valueOf(o.optString("severity", "HIGH"))
                            }.getOrDefault(ProblemSeverity.HIGH),
                            timestampMs = o.optLong("timestampMs", 0L)
                        )
                    )
                }
            }
        }.getOrDefault(emptyList())
    }

    private fun saveErrorLogsInternal(entries: List<RuntimeErrorLogEntry>) {
        runCatching {
            errorLogFile.parentFile?.mkdirs()
            val arr = JSONArray()
            entries.forEach { e ->
                arr.put(
                    JSONObject()
                        .put("id", e.id)
                        .put("source", e.source)
                        .put("title", e.title)
                        .put("message", e.message)
                        .put("file", e.file)
                        .put("function", e.function)
                        .put("line", e.line)
                        .put("stackTrace", e.stackTrace)
                        .put("severity", e.severity.name)
                        .put("timestampMs", e.timestampMs)
                )
            }
            errorLogFile.writeText(arr.toString(2), Charsets.UTF_8)
        }
    }

    private fun loadPersistedErrorsAndCrash() {
        val loaded = mutableListOf<DetectedProblem>()
        if (crashFile.exists()) {
            runCatching {
                val obj = JSONObject(crashFile.readText(Charsets.UTF_8))
                val file = obj.optString("suspectedFile", "")
                val fn = obj.optString("suspectedFunction", "")
                val line = obj.optInt("suspectedLine", 0)
                val sev = runCatching {
                    ProblemSeverity.valueOf(obj.optString("severity", "CRITICAL"))
                }.getOrDefault(ProblemSeverity.CRITICAL)
                val impactArr = obj.optJSONArray("affectedFeatures")
                val impact = if (impactArr != null) {
                    (0 until impactArr.length()).mapNotNull { impactArr.optString(it).takeIf { s -> s.isNotBlank() } }
                } else emptyList()
                val title = obj.getString("title")
                loaded.add(
                    DetectedProblem(
                        id = obj.getString("id"),
                        title = title,
                        simpleExplanation = obj.getString("simpleExplanation"),
                        suspectedFile = file,
                        technicalDetail = obj.optString("technicalDetail", ""),
                        detectedAtMs = obj.optLong("detectedAtMs", System.currentTimeMillis()),
                        suspectedFunction = fn,
                        suspectedLine = line,
                        severity = sev,
                        rootCause = obj.optString("rootCause", ""),
                        affectedFeatures = impact,
                        fingerprint = computeFingerprint(title, file, fn, line)
                    )
                )
            }
        }
        _problems.value = rankProblems(loaded)
    }

    fun exportDiagnosticSummary(): String {
        val current = _problems.value
        if (current.isEmpty()) return "No runtime problems detected."
        val arr = JSONArray()
        current.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("severity", it.severity.name)
                    .put("title", it.title)
                    .put("file", it.suspectedFile)
                    .put("function", it.suspectedFunction)
                    .put("line", it.suspectedLine)
                    .put("rootCause", it.rootCause)
                    .put("affectedFeatures", JSONArray(it.affectedFeatures))
                    .put("explanation", it.simpleExplanation)
            )
        }
        return arr.toString(2)
    }

    companion object {
        fun computeFingerprint(titleOrKey: String, file: String, function: String, line: Int): String {
            val norm = "${titleOrKey.trim().lowercase(Locale.US)}|${file.trim()}|${function.trim()}|$line"
            val digest = MessageDigest.getInstance("SHA-256").digest(norm.toByteArray(Charsets.UTF_8))
            return digest.take(8).joinToString("") { "%02x".format(it) }
        }

        fun extractLocationFromThrowable(throwable: Throwable): ExactCodeLocation {
            val frames = throwable.stackTrace
            val appFrame = frames.firstOrNull { it.className.startsWith("com.example") }
                ?: frames.firstOrNull()
            if (appFrame == null) {
                return ExactCodeLocation("app/src/main/java/com/example/ui/JarvisViewModel.kt", "", 0)
            }
            val filePath = resolveSourcePathFromClass(appFrame.className, appFrame.fileName)
            val cleanFn = appFrame.methodName
                .substringBefore("$")
                .takeIf { it.isNotBlank() && it != "invokeSuspend" && it != "invoke" }
                ?: appFrame.methodName
            return ExactCodeLocation(
                file = filePath,
                function = cleanFn,
                line = appFrame.lineNumber.coerceAtLeast(0)
            )
        }

        fun extractLocationFromStackString(text: String, fallbackFile: String = ""): ExactCodeLocation {
            // Pattern 1: JVM stack frame -> at com.example.agent.Foo.bar(Foo.kt:123)
            val jvmFrameRegex = Regex("""at\s+(com\.example\.[A-Za-z0-9_.$]+)\.([A-Za-z0-9_<>]+)\(([^():]+):(\d+)\)""")
            val jvmMatch = jvmFrameRegex.find(text)
            if (jvmMatch != null) {
                val cls = jvmMatch.groupValues[1]
                val fn = jvmMatch.groupValues[2]
                val fileName = jvmMatch.groupValues[3]
                val line = jvmMatch.groupValues[4].toIntOrNull() ?: 0
                return ExactCodeLocation(
                    file = resolveSourcePathFromClass(cls, fileName),
                    function = fn,
                    line = line
                )
            }
            // Pattern 2: Kotlin compiler / log style -> Foo.kt:45 or path/Foo.kt:45
            val ktLineRegex = Regex("""([A-Za-z0-9_./-]+\.kt):(\d+)""")
            val ktMatch = ktLineRegex.find(text)
            if (ktMatch != null) {
                val rawFile = ktMatch.groupValues[1]
                val line = ktMatch.groupValues[2].toIntOrNull() ?: 0
                val normalized = if (rawFile.contains("/")) rawFile else inferSourcePathFromFileName(rawFile)
                return ExactCodeLocation(file = normalized, function = "", line = line)
            }
            // Pattern 3: any FileName.kt mentioned
            val fileOnlyRegex = Regex("""([A-Za-z0-9_]+\.kt)""")
            val fileOnly = fileOnlyRegex.find(text)?.groupValues?.getOrNull(1)
            val resolvedFile = when {
                fallbackFile.isNotBlank() -> fallbackFile
                fileOnly != null -> inferSourcePathFromFileName(fileOnly)
                else -> "app/src/main/java/com/example/ui/JarvisViewModel.kt"
            }
            return ExactCodeLocation(file = resolvedFile, function = "", line = 0)
        }

        private fun resolveSourcePathFromClass(className: String, fileName: String?): String {
            val cleanPkg = className.substringBeforeLast('.', "com.example")
                .substringBefore('$')
                .replace('.', '/')
            val resolvedFile = fileName?.takeIf { it.isNotBlank() }
                ?: (className.substringAfterLast('.').substringBefore('$') + ".kt")
            return "app/src/main/java/$cleanPkg/$resolvedFile"
        }

        private fun inferSourcePathFromFileName(fileName: String): String {
            val lower = fileName.lowercase(Locale.US)
            return when {
                "viewmodel" in lower -> "app/src/main/java/com/example/ui/$fileName"
                "screen" in lower -> "app/src/main/java/com/example/ui/screens/$fileName"
                "component" in lower || "section" in lower || "dialog" in lower || "orb" in lower ->
                    "app/src/main/java/com/example/ui/components/$fileName"
                "voice" in lower || "tts" in lower -> "app/src/main/java/com/example/voice/$fileName"
                "ai" in lower || "gemini" in lower || "tools" in lower -> "app/src/main/java/com/example/data/ai/$fileName"
                "store" in lower || "pref" in lower || "dao" in lower || "repo" in lower || "db" in lower ->
                    "app/src/main/java/com/example/data/local/$fileName"
                "docsearch" in lower -> "app/src/main/java/com/example/data/remote/$fileName"
                else -> "app/src/main/java/com/example/agent/$fileName"
            }
        }

        fun inferSeverity(key: String, title: String, detail: String): ProblemSeverity {
            val all = "$key $title $detail".lowercase(Locale.US)
            return when {
                "crash" in all || "fatal" in all || "outofmemory" in all || "missing_api_key" in all ||
                    "unresolved reference" in all || "compile" in all -> ProblemSeverity.CRITICAL
                "github" in all || "voice" in all || "audio" in all || "accessibility" in all ||
                    "no_internet" in all || "exception" in all || "fail" in all -> ProblemSeverity.HIGH
                "memory" in all || "storage" in all || "timeout" in all -> ProblemSeverity.MEDIUM
                else -> ProblemSeverity.LOW
            }
        }

        fun analyzeRootCauseAndImpact(
            title: String,
            detail: String,
            file: String,
            function: String
        ): RootCauseAnalysis {
            val combined = "$title $detail $file $function".lowercase(Locale.US)
            return when {
                "thinkinglevel" in combined || "thinking_level" in combined || "gemini-4-hydrogen" in combined ->
                    RootCauseAnalysis(
                        symptom = title,
                        realCause = "Unsupported thinkingConfig parameter sent to Gemini model.",
                        realCauseBn = "মডেল কনফিগারেশনে অসমর্থিত thinkingLevel পাঠানো হয়েছে।",
                        affectedFeatures = listOf("ভয়েস ও টেক্সট চ্যাট", "ওয়েব গেম বিল্ডার", "সেলফ-আপডেট", "অটো-কারেকশন ডায়াগনসিস")
                    )
                "api key" in combined || "securekeystore" in combined || "401" in combined || "403" in combined ->
                    RootCauseAnalysis(
                        symptom = title,
                        realCause = "Missing, expired, or unauthorized Gemini API key.",
                        realCauseBn = "Gemini API Key অনুপস্থিত, মেয়াদোত্তীর্ণ, অথবা অনুমোদিত নয়।",
                        affectedFeatures = listOf("ভয়েস ও টেক্সট চ্যাট", "ছবি ও ভিডিও জেনারেটর", "ওয়েব প্রজেক্ট বিল্ডার", "সেলফ-আপডেট")
                    )
                "github" in combined || "ghp_" in combined || "push" in combined || "ci" in combined ->
                    RootCauseAnalysis(
                        symptom = title,
                        realCause = "GitHub repository credentials, branch state, or Actions build verification failed.",
                        realCauseBn = "GitHub টোকেন, রিপোজিটরি ব্রাঞ্চ বা Actions বিল্ড যাচাইয়ে সমস্যা হয়েছে।",
                        affectedFeatures = listOf("সেলফ-আপডেট", "ব্যাকআপ ব্রাঞ্চ তৈরি", "অটো-রোলব্যাক")
                    )
                "voice" in combined || "speech" in combined || "audiorecord" in combined || "tts" in combined ->
                    RootCauseAnalysis(
                        symptom = title,
                        realCause = "SpeechRecognizer, microphone focus, or TTS audio pipeline interruption.",
                        realCauseBn = "মাইক্রোফোন স্ট্রিম, স্পিচ রেকগনাইজার বা ভয়েস আউটপুট পাইপলাইনে বিঘ্ন ঘটেছে।",
                        affectedFeatures = listOf("বাংলা ভয়েস ইনপুট", "লাইভ ভয়েস চ্যাট", "দ্রুত ভয়েস উত্তর", "Barge-in ও TTS")
                    )
                "nullpointer" in combined || "indexoutofbounds" in combined || "illegalstate" in combined || "jsonexception" in combined ->
                    RootCauseAnalysis(
                        symptom = title,
                        realCause = "Unhandled null/empty state or unexpected data format at ${ExactCodeLocation(file, function, 0).formatLocation()}.",
                        realCauseBn = "অপ্রত্যাশিত খালি/অবৈধ ডেটা বা অবজেক্ট স্টেট সঠিকভাবে হ্যান্ডেল করা হয়নি।",
                        affectedFeatures = listOf("চলমান ফিচার", "ডেটা পার্সিং ও UI স্টেট")
                    )
                "timeout" in combined || "network" in combined || "socket" in combined || "offline" in combined ->
                    RootCauseAnalysis(
                        symptom = title,
                        realCause = "Slow network response, DNS failure, or offline connectivity.",
                        realCauseBn = "দুর্বল বা বিচ্ছিন্ন ইন্টারনেট সংযোগের কারণে সার্ভার রেসপন্স টাইমআউট হয়েছে।",
                        affectedFeatures = listOf("অনলাইন কোড শেখা", "Gemini API কল", "GitHub সিঙ্ক")
                    )
                "accessibility" in combined || "screen" in combined || "tap" in combined ->
                    RootCauseAnalysis(
                        symptom = title,
                        realCause = "Accessibility service disconnected or UI node tree changed mid-action.",
                        realCauseBn = "Accessibility সার্ভিস বন্ধ আছে অথবা পর্দার উপাদান হঠাৎ বদলে গেছে।",
                        affectedFeatures = listOf("স্ক্রিন পড়া", "ট্যাপ/টাইপ নিয়ন্ত্রণ", "ব্রাউজার সেফটি ও স্টাডি পজ")
                    )
                else ->
                    RootCauseAnalysis(
                        symptom = title,
                        realCause = detail.take(160).ifBlank { "Runtime fault in $file" },
                        realCauseBn = "${file.substringAfterLast('/')} ফাইলের ${function.ifBlank { "কার্যক্রমে" }} ত্রুটি দেখা দিয়েছে।",
                        affectedFeatures = listOf("সংশ্লিষ্ট মডিউল")
                    )
            }
        }

        fun rankProblems(list: List<DetectedProblem>): List<DetectedProblem> {
            return list.sortedWith(
                compareByDescending<DetectedProblem> { it.severity.rank }
                    .thenByDescending { it.affectedFeatures.size }
                    .thenByDescending { it.detectedAtMs }
            )
        }

        fun buildPreUpdateSummaryBn(
            ranked: List<DetectedProblem>,
            scannedLogs: Int,
            crashCount: Int,
            skippedFixed: Int
        ): String {
            if (ranked.isEmpty()) {
                val fixedNote = if (skippedFixed > 0) " ($skippedFixed টি আগে ঠিক করা সমস্যা বাদ দেওয়া হয়েছে)" else ""
                return "সেলফ-ডায়াগনস্টিক স্ক্যান সম্পন্ন ($scannedLogs টি লগ, $crashCount টি ক্র্যাশ রিপোর্ট পরীক্ষিত)$fixedNote: কোনো নতুন সমস্যা পাওয়া যায়নি।"
            }
            return buildString {
                append("সেলফ-ডায়াগনস্টিক স্ক্যান ($scannedLogs টি লগ, $crashCount টি ক্র্যাশ রিপোর্ট পরীক্ষিত): ")
                append("গুরুত্ব অনুযায়ী ${ranked.size} টি সমস্যা পাওয়া গেছে:\n")
                ranked.take(5).forEachIndexed { idx, p ->
                    append("${idx + 1}. [${p.severity.labelBn}] ${p.title}\n")
                    append("   • স্থান: ${p.locationSummary()}\n")
                    append("   • সহজ ব্যাখ্যা: ${p.simpleExplanation}\n")
                }
            }.trim()
        }

        fun buildRootCauseImpactBriefBn(ranked: List<DetectedProblem>): String {
            if (ranked.isEmpty()) {
                return "মূল কারণ বিশ্লেষণ: কোনো চলমান রুট-কজ ত্রুটি বা অন্য ফিচারে প্রভাব নেই।"
            }
            return buildString {
                append("মূল কারণ ও প্রভাব বিশ্লেষণ (পরিবর্তনের আগে):\n")
                ranked.take(3).forEach { p ->
                    val cause = p.rootCause.ifBlank { p.simpleExplanation }
                    val impact = if (p.affectedFeatures.isNotEmpty()) {
                        p.affectedFeatures.joinToString(", ")
                    } else {
                        "একক মডিউল"
                    }
                    append("• ${p.title}: মূল কারণ — $cause | প্রভাবিত ফিচারসমূহ: $impact\n")
                }
            }.trim()
        }
    }
}
