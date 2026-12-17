package com.example.agent

import android.content.Context
import com.example.data.local.JarvisRepository
import com.example.data.local.KnowledgeNoteEntity
import com.example.data.remote.DocSearchService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class PauseReason {
    NONE,
    INCOMING_CALL,
    USER_TOUCH,
    MANUAL_PAUSE
}

data class StudyChapter(
    val topic: String,
    val title: String,
    val primaryUrl: String,
    val fallbackSearchQuery: String
)

sealed interface AutonomousStudyState {
    data object Idle : AutonomousStudyState
    data class Studying(
        val courseName: String,
        val currentStep: Int,
        val totalSteps: Int,
        val currentTitle: String
    ) : AutonomousStudyState
    data class Paused(
        val courseName: String,
        val nextStep: Int,
        val totalSteps: Int,
        val currentTitle: String,
        val reason: PauseReason
    ) : AutonomousStudyState
    data class Completed(
        val courseName: String,
        val totalSteps: Int
    ) : AutonomousStudyState
    data class Error(val message: String) : AutonomousStudyState
}

/**
 * Autonomously searches and studies HTML, CSS, and JavaScript courses step by step,
 * optionally opening the browser on owner's command, saving every lesson to
 * `jarvis_memory_notes.md` and Knowledge Vault, pausing on phone calls or manual phone
 * touch, and stopping once a course finishes.
 */
class AutonomousLearnerEngine(
    context: Context,
    private val repository: JarvisRepository,
    private val docSearchService: DocSearchService,
    private val memoryNotesManager: MemoryNotesManager,
    private val phoneControlBridge: PhoneControlBridge
) {
    private val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<AutonomousStudyState>(AutonomousStudyState.Idle)
    val state: StateFlow<AutonomousStudyState> = _state.asStateFlow()

    private val htmlCssJsCourse = listOf(
        StudyChapter(
            topic = "HTML",
            title = "HTML Basic Syntax & Structure",
            primaryUrl = "https://developer.mozilla.org/en-US/docs/Learn_web_development/Core/Structuring_content/Basic_HTML_syntax",
            fallbackSearchQuery = "MDN Basic HTML syntax elements"
        ),
        StudyChapter(
            topic = "HTML",
            title = "HTML Forms, Canvas & Interactive Tags",
            primaryUrl = "https://developer.mozilla.org/en-US/docs/Web/API/Canvas_API/Tutorial",
            fallbackSearchQuery = "HTML5 canvas element tutorial"
        ),
        StudyChapter(
            topic = "CSS",
            title = "CSS Styling Basics & Selectors",
            primaryUrl = "https://developer.mozilla.org/en-US/docs/Learn_web_development/Core/Styling_basics/Getting_started",
            fallbackSearchQuery = "CSS selectors box model basics"
        ),
        StudyChapter(
            topic = "CSS",
            title = "CSS Flexbox & Responsive Layout",
            primaryUrl = "https://developer.mozilla.org/en-US/docs/Learn_web_development/Core/CSS_layout/Flexbox",
            fallbackSearchQuery = "CSS Flexbox responsive layout"
        ),
        StudyChapter(
            topic = "JavaScript",
            title = "JavaScript Fundamentals & DOM",
            primaryUrl = "https://developer.mozilla.org/en-US/docs/Learn_web_development/Core/Scripting/What_is_JavaScript",
            fallbackSearchQuery = "JavaScript DOM manipulation functions"
        ),
        StudyChapter(
            topic = "JavaScript",
            title = "JavaScript 2D Web Game Loop",
            primaryUrl = "https://developer.mozilla.org/en-US/docs/Games/Tutorials/2D_Breakout_game_pure_JavaScript",
            fallbackSearchQuery = "JavaScript requestAnimationFrame canvas 2D game"
        )
    )

    private val courseTitle = "HTML, CSS & JavaScript"
    private var studyJob: Job? = null
    private var nextChapterIndex = prefs.getInt(KEY_NEXT_CHAPTER, 0).coerceIn(0, htmlCssJsCourse.size)
    private var currentPauseReason: PauseReason = PauseReason.NONE

    private var onProgressMessage: ((String) -> Unit)? = null
    private var onCourseFinishedCallback: ((String) -> Unit)? = null

    init {
        if (nextChapterIndex in 1 until htmlCssJsCourse.size) {
            _state.value = AutonomousStudyState.Paused(
                courseName = courseTitle,
                nextStep = nextChapterIndex + 1,
                totalSteps = htmlCssJsCourse.size,
                currentTitle = htmlCssJsCourse[nextChapterIndex].title,
                reason = PauseReason.MANUAL_PAUSE
            )
        }
    }

    fun setListeners(
        onProgress: (String) -> Unit,
        onCompleted: (String) -> Unit
    ) {
        onProgressMessage = onProgress
        onCourseFinishedCallback = onCompleted
    }

    fun startCourse(
        openBrowser: Boolean,
        restartFromBeginning: Boolean = false
    ) {
        if (restartFromBeginning || nextChapterIndex >= htmlCssJsCourse.size) {
            nextChapterIndex = 0
            saveCheckpoint(0)
        }
        currentPauseReason = PauseReason.NONE
        if (openBrowser) {
            val chapter = htmlCssJsCourse[nextChapterIndex.coerceIn(0, htmlCssJsCourse.lastIndex)]
            phoneControlBridge.openBrowser(chapter.primaryUrl)
        }
        runStudyLoop()
    }

    fun canResume(): Boolean = _state.value is AutonomousStudyState.Paused

    fun pauseForIncomingCall() {
        val current = _state.value
        if (current !is AutonomousStudyState.Studying) return
        currentPauseReason = PauseReason.INCOMING_CALL
        studyJob?.cancel()
        studyJob = null
        JarvisAccessibilityService.autonomousTaskActive = false
        val chapter = htmlCssJsCourse.getOrNull(nextChapterIndex) ?: return
        _state.value = AutonomousStudyState.Paused(
            courseName = courseTitle,
            nextStep = nextChapterIndex + 1,
            totalSteps = htmlCssJsCourse.size,
            currentTitle = chapter.title,
            reason = PauseReason.INCOMING_CALL
        )
        onProgressMessage?.invoke("ফোন কল আসায় শেখার কাজ থামানো হয়েছে (ধাপ ${nextChapterIndex + 1}/${htmlCssJsCourse.size})। কল শেষ হলেই আবার শুরু হবে।")
    }

    fun onCallEnded() {
        val current = _state.value
        if (current is AutonomousStudyState.Paused && current.reason == PauseReason.INCOMING_CALL) {
            currentPauseReason = PauseReason.NONE
            onProgressMessage?.invoke("কল শেষ হয়েছে—ঠিক যেখান থেকে থেমেছিলাম (ধাপ ${current.nextStep}/${current.totalSteps}), সেখান থেকেই আবার শুরু করছি।")
            runStudyLoop()
        }
    }

    fun pauseForUserTouch() {
        val current = _state.value
        if (current !is AutonomousStudyState.Studying) return
        currentPauseReason = PauseReason.USER_TOUCH
        studyJob?.cancel()
        studyJob = null
        JarvisAccessibilityService.autonomousTaskActive = false
        val chapter = htmlCssJsCourse.getOrNull(nextChapterIndex) ?: return
        _state.value = AutonomousStudyState.Paused(
            courseName = courseTitle,
            nextStep = nextChapterIndex + 1,
            totalSteps = htmlCssJsCourse.size,
            currentTitle = chapter.title,
            reason = PauseReason.USER_TOUCH
        )
        onProgressMessage?.invoke("আপনি ফোন ব্যবহার শুরু করায় আমি সাথে সাথেই থেমেছি। বাকি কাজ চালাতে \"resume\" বলুন বা লিখুন।")
    }

    fun pauseManually() {
        val current = _state.value
        if (current !is AutonomousStudyState.Studying) return
        currentPauseReason = PauseReason.MANUAL_PAUSE
        studyJob?.cancel()
        studyJob = null
        JarvisAccessibilityService.autonomousTaskActive = false
        val chapter = htmlCssJsCourse.getOrNull(nextChapterIndex) ?: return
        _state.value = AutonomousStudyState.Paused(
            courseName = courseTitle,
            nextStep = nextChapterIndex + 1,
            totalSteps = htmlCssJsCourse.size,
            currentTitle = chapter.title,
            reason = PauseReason.MANUAL_PAUSE
        )
    }

    fun resumeByOwner(): Boolean {
        val current = _state.value
        if (current !is AutonomousStudyState.Paused) return false
        currentPauseReason = PauseReason.NONE
        runStudyLoop()
        return true
    }

    fun stopCompletely() {
        studyJob?.cancel()
        studyJob = null
        JarvisAccessibilityService.autonomousTaskActive = false
        currentPauseReason = PauseReason.NONE
        _state.value = AutonomousStudyState.Idle
    }

    private fun runStudyLoop() {
        studyJob?.cancel()
        studyJob = scope.launch {
            JarvisAccessibilityService.markAgentAction(2500L)
            JarvisAccessibilityService.autonomousTaskActive = true
            try {
                while (nextChapterIndex < htmlCssJsCourse.size) {
                    if (currentPauseReason != PauseReason.NONE) return@launch

                    val chapter = htmlCssJsCourse[nextChapterIndex]
                    _state.value = AutonomousStudyState.Studying(
                        courseName = courseTitle,
                        currentStep = nextChapterIndex + 1,
                        totalSteps = htmlCssJsCourse.size,
                        currentTitle = chapter.title
                    )

                    // Always read persistent memory notes before every task step
                    memoryNotesManager.readNotesBeforeTask()

                    // Try primary MDN URL first; if unavailable, search live via DocSearchService
                    val docResult = docSearchService.searchOnlineDocs(chapter.primaryUrl)
                        .recoverCatching {
                            docSearchService.searchOnlineDocs(chapter.fallbackSearchQuery).getOrThrow()
                        }

                    val fetchedItems = docResult.getOrElse { err ->
                        _state.value = AutonomousStudyState.Error(
                            "অধ্যায় \"${chapter.title}\" পড়তে সমস্যা হয়েছে: ${err.localizedMessage ?: "নেটওয়ার্ক ত্রুটি"}"
                        )
                        JarvisAccessibilityService.autonomousTaskActive = false
                        return@launch
                    }

                    val firstDoc = fetchedItems.firstOrNull()
                    if (firstDoc != null) {
                        val existing = repository.findRelevantNotes(chapter.title)
                        val alreadySaved = existing.any {
                            it.sourceUrl == firstDoc.sourceUrl && it.title == firstDoc.title
                        }
                        if (!alreadySaved) {
                            repository.saveNote(
                                KnowledgeNoteEntity(
                                    title = chapter.title,
                                    topic = chapter.topic,
                                    summary = firstDoc.summary,
                                    codeSnippet = firstDoc.codeSnippet,
                                    sourceUrl = firstDoc.sourceUrl,
                                    sourceName = firstDoc.sourceName,
                                    isTestedOrVerified = false
                                )
                            )
                        }
                        memoryNotesManager.appendLearnedLesson(
                            topic = chapter.topic,
                            title = chapter.title,
                            summary = firstDoc.summary,
                            codeSnippet = firstDoc.codeSnippet,
                            sourceUrl = firstDoc.sourceUrl
                        )
                    }

                    nextChapterIndex++
                    saveCheckpoint(nextChapterIndex)
                    delay(1200L)
                }

                // Completed full course -> Stop automatically and inform the owner!
                JarvisAccessibilityService.autonomousTaskActive = false
                _state.value = AutonomousStudyState.Completed(
                    courseName = courseTitle,
                    totalSteps = htmlCssJsCourse.size
                )
                onCourseFinishedCallback?.invoke(
                    "$courseTitle কোর্সটি সম্পূর্ণ পড়া ও নোট করা শেষ হয়েছে (মোট ${htmlCssJsCourse.size}টি অধ্যায় `jarvis_memory_notes.md`-এ সেভ হয়েছে)। কাজটি শেষ করেছি!"
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                JarvisAccessibilityService.autonomousTaskActive = false
                _state.value = AutonomousStudyState.Error(
                    e.localizedMessage ?: "স্বয়ংক্রিয় শেখার কাজ বন্ধ হয়ে গেছে।"
                )
            }
        }
    }

    private fun saveCheckpoint(idx: Int) {
        prefs.edit().putInt(KEY_NEXT_CHAPTER, idx).apply()
    }

    fun destroy() {
        studyJob?.cancel()
        JarvisAccessibilityService.autonomousTaskActive = false
        scope.cancel()
    }

    companion object {
        private const val PREFS_NAME = "jarvis_study_checkpoint"
        private const val KEY_NEXT_CHAPTER = "next_chapter_idx"
    }
}
