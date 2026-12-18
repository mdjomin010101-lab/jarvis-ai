package com.example.agent

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class DetectedProblem(
    val id: String,
    val title: String,
    val simpleExplanation: String,
    val suspectedFile: String,
    val technicalDetail: String,
    val detectedAtMs: Long,
    val canAttemptLocalRecovery: Boolean = true
)

/**
 * Captures real errors/bugs inside JARVIS (including previous uncaught exceptions and
 * runtime subsystem errors) without ever silently modifying or fixing anything.
 * All fixes strictly require explicit owner confirmation ("yes").
 */
class AppDiagnosticsMonitor(context: Context) {
    private val appContext = context.applicationContext
    private val crashFile = File(appContext.filesDir, "jarvis_last_crash.json")
    private val lock = Any()

    private val _problems = MutableStateFlow<List<DetectedProblem>>(emptyList())
    val problems: StateFlow<List<DetectedProblem>> = _problems.asStateFlow()

    @Volatile
    private var crashHookInstalled = false

    init {
        loadPersistedCrashIfAny()
    }

    fun installUncaughtExceptionMonitor() {
        if (crashHookInstalled) return
        crashHookInstalled = true
        val previousHandler = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            runCatching {
                val topFrame = throwable.stackTrace.firstOrNull {
                    it.className.startsWith("com.example")
                } ?: throwable.stackTrace.firstOrNull()

                val suspected = topFrame?.fileName?.let { "app/src/main/java/.../$it" }
                    ?: "app/src/main/java/com/example/ui/JarvisViewModel.kt"

                val obj = JSONObject()
                    .put("id", "crash_${System.currentTimeMillis()}")
                    .put("title", "App Crash (${throwable.javaClass.simpleName})")
                    .put(
                        "simpleExplanation",
                        "আগেরবার ব্যবহারের সময় অ্যাপে একটি হঠাৎ বন্ধ হয়ে যাওয়ার সমস্যা হয়েছে (${throwable.message?.take(120) ?: throwable.javaClass.simpleName})।"
                    )
                    .put("suspectedFile", suspected)
                    .put(
                        "technicalDetail",
                        "Thread=${thread.name}: ${throwable.stackTraceToString().take(800)}"
                    )
                    .put("detectedAtMs", System.currentTimeMillis())
                crashFile.writeText(obj.toString(), Charsets.UTF_8)
            }
            previousHandler?.uncaughtException(thread, throwable)
        }
    }

    fun reportProblem(
        key: String,
        title: String,
        simpleExplanation: String,
        suspectedFile: String,
        technicalDetail: String
    ): DetectedProblem {
        val now = System.currentTimeMillis()
        val problem = DetectedProblem(
            id = key,
            title = title,
            simpleExplanation = simpleExplanation,
            suspectedFile = suspectedFile,
            technicalDetail = technicalDetail.take(600),
            detectedAtMs = now
        )
        synchronized(lock) {
            val updated = (_problems.value.filterNot { it.id == key } + problem)
                .sortedByDescending { it.detectedAtMs }
                .take(12)
            _problems.value = updated
        }
        return problem
    }

    fun resolveProblem(problemId: String) {
        synchronized(lock) {
            _problems.value = _problems.value.filterNot { it.id == problemId }
            if (problemId.startsWith("crash_") && crashFile.exists()) {
                runCatching { crashFile.delete() }
            }
        }
    }

    fun checkMediaSubsystems(hasApiKey: Boolean): Boolean {
        // Verifies image and video generation prerequisites with strict fallback checks
        val filesDirReady = appContext.filesDir != null && appContext.filesDir.exists()
        val imageSubsystemOk = hasApiKey && filesDirReady
        val videoSubsystemOk = hasApiKey && (android.os.Environment.getExternalStorageState() == android.os.Environment.MEDIA_MOUNTED || filesDirReady)
        if (!imageSubsystemOk) {
            reportProblem(
                key = "image_gen_issue",
                title = "ইমেজ তৈরি করার সাবসিস্টেম সমস্যা",
                simpleExplanation = "ইমেজ জেনারেশনের জন্য API Key এবং ফাইল স্টোরেজ সঠিকভাবে কনফিগার করা হয়েছে কিনা যাচাই করুন।",
                suspectedFile = "app/src/main/java/com/example/agent/AppDiagnosticsMonitor.kt",
                technicalDetail = "imageSubsystemOk == false (hasApiKey=$hasApiKey, filesDirReady=$filesDirReady)"
            )
        } else {
            resolveProblem(
                key = "image_gen_issue"
            )
        }
        if (!videoSubsystemOk) {
            reportProblem(
                key = "video_gen_issue",
                title = "ভিডিও তৈরি করার সাবসিস্টেম সমস্যা",
                simpleExplanation = "ভিডিও প্রসেসিং ও রেন্ডারিংয়ের জন্য স্টোরেজ ও API Key সঠিক থাকা প্রয়োজন।",
                suspectedFile = "app/src/main/java/com/example/agent/AppDiagnosticsMonitor.kt",
                technicalDetail = "videoSubsystemOk == false"
            )
        } else {
            resolveProblem(
                key = "video_gen_issue"
            )
        }
        return hasApiKey && imageSubsystemOk && videoSubsystemOk
    }

    fun diagnoseMediaGeneration(hasApiKey: Boolean): String {
        val ok = checkMediaSubsystems(hasApiKey)
        return if (ok) "Media subsystems (Image & Video) are fully operational." else "Media subsystems require attention. Check API Key and storage permissions."
    }

    fun runHealthCheck(
        hasApiKey: Boolean,
        isAccessibilityConnected: Boolean,
        memoryNotesBytes: Long,
        isWebServerRunning: Boolean
    ): List<DetectedProblem> {
        // Only surface genuine issues — never invent problems
        if (!hasApiKey) {
            reportProblem(
                key = "missing_api_key",
                title = "Gemini API Key পাওয়া যায়নি",
                simpleExplanation = "AI উত্তর ও ওয়েব গেম তৈরির জন্য Settings-এ একটি Gemini API Key সংরক্ষণ করা দরকার।",
                suspectedFile = "app/src/main/java/com/example/data/local/SecureKeyStore.kt",
                technicalDetail = "SecureKeyStore.hasApiKey == false"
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
                technicalDetail = "notesFile.length() <= 0"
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
                technicalDetail = "JarvisAccessibilityService.isConnected == false"
            )
        } else {
            resolveProblem("accessibility_disabled")
        }

        return _problems.value
    }

    /**
     * Runs a fast, targeted health check ONLY when explicitly requested by the owner.
     * Tests only critical subsystems (API key, internet, memory, mic/speech, crash log, accessibility)
     * and formats a concise 3-4 line result.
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
        val found = runHealthCheck(
            hasApiKey = hasApiKey,
            isAccessibilityConnected = isAccessibilityConnected,
            memoryNotesBytes = memoryNotesBytes,
            isWebServerRunning = true
        ).toMutableList()

        if (!isNetworkConnected) {
            reportProblem(
                key = "no_internet",
                title = "ইন্টারনেট সংযোগ নেই",
                simpleExplanation = "অনলাইন উত্তর, কোড শেখা ও লাইভ ভয়েসের জন্য Wi-Fi বা মোবাইল ডেটা চালু করুন।",
                suspectedFile = "app/src/main/java/com/example/ui/JarvisViewModel.kt",
                technicalDetail = "NetworkCapabilities.NET_CAPABILITY_INTERNET == false"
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
                technicalDetail = "RECORD_AUDIO != PERMISSION_GRANTED"
            )
        } else {
            resolveProblem("missing_mic_permission")
        }

        val currentProblems = _problems.value
        val elapsedMs = (System.currentTimeMillis() - startedMs).coerceAtLeast(1L)
        val statusLines = buildList {
            add("AI Key: ${if (hasApiKey) "OK" else "Missing"} | Net: ${if (isNetworkConnected) "OK" else "Offline"}")
            add("Mic: ${if (hasMicPermission && isSpeechAvailable) "OK" else if (!hasMicPermission) "No Perm" else "Live Only"} | Memory: ${if (memoryNotesBytes > 0) "OK" else "Empty"}")
            add("Control (Accessibility): ${if (isAccessibilityConnected) "ON" else "OFF"} | Time: ${elapsedMs}ms")
            if (currentProblems.isEmpty()) {
                add("Result: All core systems normal — no issues found.")
            } else {
                add("Issues (${currentProblems.size}): ${currentProblems.take(2).joinToString("; ") { it.title }}")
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

    private fun loadPersistedCrashIfAny() {
        if (!crashFile.exists()) return
        runCatching {
            val obj = JSONObject(crashFile.readText(Charsets.UTF_8))
            val problem = DetectedProblem(
                id = obj.getString("id"),
                title = obj.getString("title"),
                simpleExplanation = obj.getString("simpleExplanation"),
                suspectedFile = obj.optString("suspectedFile", ""),
                technicalDetail = obj.optString("technicalDetail", ""),
                detectedAtMs = obj.optLong("detectedAtMs", System.currentTimeMillis())
            )
            _problems.value = listOf(problem)
        }
    }

    fun exportDiagnosticSummary(): String {
        val current = _problems.value
        if (current.isEmpty()) return "No runtime problems detected."
        val arr = JSONArray()
        current.forEach {
            arr.put(
                JSONObject()
                    .put("id", it.id)
                    .put("title", it.title)
                    .put("file", it.suspectedFile)
                    .put("explanation", it.simpleExplanation)
            )
        }
        return arr.toString(2)
    }
}
