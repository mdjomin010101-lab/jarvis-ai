package com.example.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.os.Build
import android.os.Process
import android.util.Base64
import com.example.data.ai.GeminiDirectAiRepository
import com.example.data.local.AppPreferences
import com.example.data.local.ChatMessageEntity
import com.example.data.local.SecureKeyStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.log10

sealed interface LiveVoiceState {
    data object Idle : LiveVoiceState
    data object Connecting : LiveVoiceState
    data class Reconnecting(val attempt: Int) : LiveVoiceState
    data class Listening(
        val rmsDb: Float = 0f,
        val partialUserText: String = "",
        val aecEnabled: Boolean = false
    ) : LiveVoiceState
    data class Speaking(
        val partialAssistantText: String = ""
    ) : LiveVoiceState
    data class Error(val message: String) : LiveVoiceState
}

/**
 * Real-time bidirectional speech-to-speech client using Gemini Multimodal Live API
 * (`BidiGenerateContent` over WebSocket):
 * - Captures 16 kHz PCM16 mono via `AudioRecord` (`VOICE_COMMUNICATION`) with hardware
 *   `AcousticEchoCanceler` and `NoiseSuppressor`
 * - Plays 24 kHz PCM16 mono native Bangla voice replies via `AudioTrack` (`USAGE_VOICE_COMMUNICATION`)
 * - Gates microphone transmission while JARVIS is speaking + acoustic tail delay so JARVIS never
 *   hears or interrupts himself
 * - Supports instant tap barge-in (stops speaker immediately and opens mic)
 * - Auto-reconnects on timeouts/`goAway`/drops using `sessionResumption` or conversation history seeding
 */
class GeminiLiveVoiceManager(
    context: Context,
    private val secureKeyStore: SecureKeyStore,
    private val preferences: AppPreferences
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val wsClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    private val _state = MutableStateFlow<LiveVoiceState>(LiveVoiceState.Idle)
    val state: StateFlow<LiveVoiceState> = _state.asStateFlow()

    private val _liveUserTranscript = MutableStateFlow("")
    val liveUserTranscript: StateFlow<String> = _liveUserTranscript.asStateFlow()

    private val _liveAssistantTranscript = MutableStateFlow("")
    val liveAssistantTranscript: StateFlow<String> = _liveAssistantTranscript.asStateFlow()

    private val fallbackLiveModels = listOf(
        "gemini-2.5-flash-native-audio-preview-12-2025",
        "gemini-2.5-flash-native-audio-preview-09-2025",
        "gemini-2.5-flash-native-audio-latest",
        "gemini-live-2.5-flash-preview",
        "gemini-2.0-flash-live-001",
        "gemini-2.0-flash-exp"
    )

    private val shouldStayActive = AtomicBoolean(false)
    private val isAssistantSpeaking = AtomicBoolean(false)
    private val setupCompleted = AtomicBoolean(false)
    private val audioStreamEndSent = AtomicBoolean(false)
    private val aecActive = AtomicBoolean(false)

    private val sessionEpoch = AtomicInteger(0)
    private val currentServerTurnId = AtomicInteger(1)
    private val discardedTurnId = AtomicInteger(-1)
    private val turnFramesWritten = AtomicLong(0L)
    private val turnHeadBase = AtomicLong(0L)

    @Volatile
    private var activeWebSocket: WebSocket? = null

    @Volatile
    private var audioRecord: AudioRecord? = null

    @Volatile
    private var audioTrack: AudioTrack? = null

    @Volatile
    private var echoCanceler: AcousticEchoCanceler? = null

    @Volatile
    private var noiseSuppressor: NoiseSuppressor? = null

    @Volatile
    private var captureThread: Thread? = null

    @Volatile
    private var playbackJob: Job? = null

    @Volatile
    private var drainWatcherJob: Job? = null

    @Volatile
    private var reconnectJob: Job? = null

    @Volatile
    private var resumptionHandle: String? = null

    @Volatile
    private var modelCandidateIndex = 0

    @Volatile
    private var useMinimalSetupFallback = false

    @Volatile
    private var reconnectAttempts = 0

    @Volatile
    private var previousAudioMode: Int? = null

    @Volatile
    private var previousSpeakerphoneOn: Boolean? = null

    private var audioQueue: Channel<AudioChunk> = Channel(Channel.UNLIMITED)

    private data class AudioChunk(val turnId: Int, val pcmBytes: ByteArray)

    private val preConnectAudioBuffer = ArrayDeque<ByteArray>(40)
    private val bufferLock = Any()

    private val transcriptLock = Any()
    private val userTurnTranscript = StringBuilder()
    private val assistantTurnTranscript = StringBuilder()

    private var historyProvider: (suspend () -> List<ChatMessageEntity>)? = null
    private var memoryNotesProvider: (() -> String)? = null
    private var onTurnCompletedCallback: ((userText: String, assistantText: String) -> Unit)? = null

    private val minInputBufSize: Int by lazy {
        val min = AudioRecord.getMinBufferSize(
            INPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        maxOf(min, INPUT_FRAME_BYTES * 4)
    }

    private val minOutputBufSize: Int by lazy {
        val min = AudioTrack.getMinBufferSize(
            OUTPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        )
        maxOf(min, OUTPUT_SAMPLE_RATE * 2 / 4) // ~250ms buffer
    }

    fun prewarm() {
        // Touch lazy hardware sizing & OkHttp client on background thread so start is instant
        scope.launch {
            minInputBufSize
            minOutputBufSize
            wsClient
        }
    }

    fun isActive(): Boolean = shouldStayActive.get()

    fun isSpeaking(): Boolean = isAssistantSpeaking.get()

    fun isLiveAudioReady(): Boolean = shouldStayActive.get() && setupCompleted.get() && activeWebSocket != null

    /**
     * Speaks a self-correction outcome out loud during an active Gemini Live voice session
     * without conflicting with Android TextToSpeech audio focus.
     */
    fun speakSystemNotice(noticeText: String): Boolean {
        val ws = activeWebSocket ?: return false
        if (!isLiveAudioReady()) return false
        val clean = noticeText.trim()
        if (clean.isBlank()) return false

        val prompt = "Immediately speak this exact outcome out loud to the user briefly in natural speech: $clean"
        val payload = JSONObject()
            .put(
                "clientContent",
                JSONObject()
                    .put(
                        "turns",
                        JSONArray().put(
                            JSONObject()
                                .put("role", "user")
                                .put("parts", JSONArray().put(JSONObject().put("text", prompt)))
                        )
                    )
                    .put("turnComplete", true)
            )
            .toString()

        return runCatching { ws.send(payload) }.getOrDefault(false)
    }

    fun startSession(
        historyProvider: suspend () -> List<ChatMessageEntity>,
        memoryNotesProvider: (() -> String)? = null,
        onTurnCompleted: (userText: String, assistantText: String) -> Unit
    ) {
        this.historyProvider = historyProvider
        this.memoryNotesProvider = memoryNotesProvider
        this.onTurnCompletedCallback = onTurnCompleted

        val apiKeyResult = secureKeyStore.getApiKeyResult()
        if (apiKeyResult.isFailure) {
            _state.value = LiveVoiceState.Error(
                apiKeyResult.exceptionOrNull()?.message ?: "Settings-এ API Key দিন।"
            )
            return
        }

        if (shouldStayActive.get()) {
            // If already running and Jarvis is speaking, tapping triggers instant barge-in!
            if (isAssistantSpeaking.get()) {
                interruptAssistantAndListen()
            }
            return
        }

        shouldStayActive.set(true)
        reconnectAttempts = 0
        modelCandidateIndex = 0
        useMinimalSetupFallback = false
        resumptionHandle = null
        isAssistantSpeaking.set(false)
        setupCompleted.set(false)
        audioStreamEndSent.set(false)
        discardedTurnId.set(-1)
        currentServerTurnId.set(1)
        clearCurrentTurnTranscripts()
        synchronized(bufferLock) { preConnectAudioBuffer.clear() }

        _state.value = LiveVoiceState.Connecting

        configureVoiceCommunicationAudio()
        if (!startAudioHardware()) {
            shouldStayActive.set(false)
            restoreAudioSettings()
            return
        }

        openWebSocketConnection(isReconnect = false)
    }

    /**
     * Immediately stops JARVIS speaker playback (barge-in) and re-opens the microphone
     * without closing the Live session.
     */
    fun interruptAssistantAndListen() {
        if (!shouldStayActive.get()) return
        drainWatcherJob?.cancel()
        drainWatcherJob = null

        val activeTurn = currentServerTurnId.get()
        discardedTurnId.set(activeTurn)

        commitAccumulatedTurnTranscripts()

        // Flush pending audio chunks in channel immediately
        while (audioQueue.tryReceive().isSuccess) {
            // discard queued audio
        }

        runCatching {
            audioTrack?.let { track ->
                track.pause()
                track.flush()
                track.play()
            }
        }
        turnHeadBase.set(0L)
        turnFramesWritten.set(0L)

        isAssistantSpeaking.set(false)
        audioStreamEndSent.set(false)
        _liveAssistantTranscript.value = ""

        if (setupCompleted.get()) {
            _state.value = LiveVoiceState.Listening(
                rmsDb = 0f,
                partialUserText = _liveUserTranscript.value,
                aecEnabled = aecActive.get()
            )
        }
    }

    fun stopSession() {
        shouldStayActive.set(false)
        reconnectJob?.cancel()
        reconnectJob = null
        drainWatcherJob?.cancel()
        drainWatcherJob = null

        commitAccumulatedTurnTranscripts()
        closeWebSocketInternal()
        stopAudioHardware()
        restoreAudioSettings()

        isAssistantSpeaking.set(false)
        setupCompleted.set(false)
        audioStreamEndSent.set(false)
        resumptionHandle = null
        _liveUserTranscript.value = ""
        _liveAssistantTranscript.value = ""
        _state.value = LiveVoiceState.Idle
    }

    fun clearError() {
        if (_state.value is LiveVoiceState.Error) {
            _state.value = LiveVoiceState.Idle
        }
    }

    fun destroy() {
        stopSession()
        scope.cancel()
    }

    private fun getLiveModelCandidates(): List<String> {
        val preferredFromPrefs = preferences.settings.value.verifiedLiveModelId.trim()
        return buildList {
            if (preferredFromPrefs.isNotBlank()) add(preferredFromPrefs)
            addAll(fallbackLiveModels)
        }.distinct()
    }

    private fun openWebSocketConnection(isReconnect: Boolean) {
        if (!shouldStayActive.get()) return
        val apiKey = secureKeyStore.getApiKeyResult().getOrElse { err ->
            failAndStop(err.message ?: "Settings-এ API Key দিন।")
            return
        }

        val candidates = getLiveModelCandidates()
        val chosenModel = candidates.getOrElse(modelCandidateIndex) { candidates.first() }
        val epoch = sessionEpoch.incrementAndGet()
        setupCompleted.set(false)

        if (isReconnect) {
            _state.value = LiveVoiceState.Reconnecting(reconnectAttempts.coerceAtLeast(1))
        } else {
            _state.value = LiveVoiceState.Connecting
        }

        closeWebSocketInternal()

        val wsUrl =
            "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
        val request = Request.Builder()
            .url(wsUrl)
            .build()

        activeWebSocket = wsClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (epoch != sessionEpoch.get() || !shouldStayActive.get()) {
                    webSocket.close(1000, "Session superseded")
                    return
                }
                val setupPayload = buildSetupPayloadJson(
                    modelId = chosenModel,
                    handle = resumptionHandle,
                    minimal = useMinimalSetupFallback
                )
                webSocket.send(setupPayload)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (epoch != sessionEpoch.get() || !shouldStayActive.get()) return
                handleServerFrame(webSocket, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                if (epoch != sessionEpoch.get() || !shouldStayActive.get()) return
                handleServerFrame(webSocket, bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (epoch != sessionEpoch.get()) return
                handleSocketDisconnected(code = code, rawReason = reason, throwable = null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (epoch != sessionEpoch.get()) return
                val code = response?.code ?: 1006
                val detail = response?.message ?: t.localizedMessage.orEmpty()
                handleSocketDisconnected(code = code, rawReason = detail, throwable = t)
            }
        })
    }

    private fun handleServerFrame(webSocket: WebSocket, rawJson: String) {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return

        // Top-level server error frame
        root.optJSONObject("error")?.let { errObj ->
            val errMsg = GeminiDirectAiRepository.sanitizeKeyFromMessage(
                errObj.optString("message", "Live সার্ভার ত্রুটি")
            )
            val errCode = errObj.optInt("code", 0)
            if (!setupCompleted.get() && (errCode == 400 || errCode == 404)) {
                tryNextModelOrMinimalSetup(errMsg)
                return
            }
            if (errCode in listOf(401, 403)) {
                failAndStop("আপনার Gemini API Key সঠিক নয় বা অনুমতি নেই (HTTP $errCode)।")
                return
            }
            failAndStop("Gemini Live ত্রুটি: $errMsg")
            return
        }

        // 1. setupComplete
        if (root.has("setupComplete")) {
            val wasResumed = !resumptionHandle.isNullOrBlank()
            setupCompleted.set(true)
            reconnectAttempts = 0

            val activeModel = getLiveModelCandidates().getOrElse(modelCandidateIndex) { "" }
            if (activeModel.isNotBlank() && preferences.settings.value.verifiedLiveModelId != activeModel) {
                preferences.setVerifiedLiveModelId(activeModel)
            }

            scope.launch {
                if (!wasResumed) {
                    seedHistoryIntoSession(webSocket)
                }
                flushPreConnectAudio(webSocket)
                if (shouldStayActive.get() && !isAssistantSpeaking.get()) {
                    _state.value = LiveVoiceState.Listening(
                        rmsDb = 0f,
                        partialUserText = _liveUserTranscript.value,
                        aecEnabled = aecActive.get()
                    )
                }
            }
            return
        }

        // 2. sessionResumptionUpdate
        root.optJSONObject("sessionResumptionUpdate")?.let { update ->
            val resumable = update.optBoolean("resumable", true)
            val handle = update.optString("newHandle")
                .ifBlank { update.optString("new_handle") }
            if (resumable && handle.isNotBlank()) {
                resumptionHandle = handle
            }
        }

        // 3. goAway — server will recycle connection soon -> seamlessly reconnect!
        if (root.has("goAway")) {
            if (shouldStayActive.get()) {
                scheduleSeamlessReconnect(delayMs = 150L)
            }
            return
        }

        // 4. serverContent
        val serverContent = root.optJSONObject("serverContent") ?: return

        // Handle user input transcription
        serverContent.optJSONObject("inputTranscription")?.let { inTr ->
            val txt = inTr.optString("text", "")
            if (txt.isNotEmpty()) {
                synchronized(transcriptLock) {
                    userTurnTranscript.append(txt)
                    _liveUserTranscript.value = userTurnTranscript.toString().trim()
                }
                if (!isAssistantSpeaking.get() && _state.value is LiveVoiceState.Listening) {
                    _state.value = (_state.value as LiveVoiceState.Listening).copy(
                        partialUserText = _liveUserTranscript.value
                    )
                }
            }
        }

        // Handle model output transcription
        serverContent.optJSONObject("outputTranscription")?.let { outTr ->
            val txt = outTr.optString("text", "")
            if (txt.isNotEmpty()) {
                synchronized(transcriptLock) {
                    assistantTurnTranscript.append(txt)
                    _liveAssistantTranscript.value = assistantTurnTranscript.toString().trim()
                }
                if (isAssistantSpeaking.get()) {
                    _state.value = LiveVoiceState.Speaking(
                        partialAssistantText = _liveAssistantTranscript.value
                    )
                }
            }
        }

        // Server interrupted signal
        if (serverContent.optBoolean("interrupted", false)) {
            discardedTurnId.set(currentServerTurnId.get())
            while (audioQueue.tryReceive().isSuccess) {
                // clear buffered chunks
            }
            runCatching {
                audioTrack?.let { track ->
                    track.pause()
                    track.flush()
                    track.play()
                }
            }
            turnHeadBase.set(0L)
            turnFramesWritten.set(0L)
            isAssistantSpeaking.set(false)
            audioStreamEndSent.set(false)
            currentServerTurnId.incrementAndGet()
            commitAccumulatedTurnTranscripts()
            _state.value = LiveVoiceState.Listening(
                rmsDb = 0f,
                partialUserText = "",
                aecEnabled = aecActive.get()
            )
            return
        }

        // Model turn audio/text parts
        serverContent.optJSONObject("modelTurn")?.let { modelTurn ->
            val parts = modelTurn.optJSONArray("parts")
            val activeTurn = currentServerTurnId.get()
            if (parts != null && activeTurn != discardedTurnId.get()) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inlineData = part.optJSONObject("inlineData")
                    if (inlineData != null) {
                        val mime = inlineData.optString("mimeType", "")
                        val dataB64 = inlineData.optString("data", "")
                        if (mime.startsWith("audio/") && dataB64.isNotBlank()) {
                            onIncomingModelAudioChunk(activeTurn, dataB64)
                        }
                    } else if (!part.optBoolean("thought", false)) {
                        val textPart = part.optString("text", "")
                        if (textPart.isNotBlank() && assistantTurnTranscript.isEmpty()) {
                            synchronized(transcriptLock) {
                                assistantTurnTranscript.append(textPart)
                                _liveAssistantTranscript.value = assistantTurnTranscript.toString().trim()
                            }
                        }
                    }
                }
            }
        }

        // Turn completed
        if (serverContent.optBoolean("turnComplete", false)) {
            val finishedTurnId = currentServerTurnId.getAndIncrement()
            commitAccumulatedTurnTranscripts()

            if (finishedTurnId == discardedTurnId.get() || !isAssistantSpeaking.get()) {
                isAssistantSpeaking.set(false)
                audioStreamEndSent.set(false)
                if (shouldStayActive.get()) {
                    _state.value = LiveVoiceState.Listening(
                        rmsDb = 0f,
                        partialUserText = "",
                        aecEnabled = aecActive.get()
                    )
                }
            } else {
                // Keep microphone muted until AudioTrack actually finishes playing all speaker audio!
                waitForSpeakerDrainThenResumeMic(expectedTurnFrames = turnFramesWritten.get())
            }
        }
    }

    private fun onIncomingModelAudioChunk(turnId: Int, dataB64: String) {
        if (turnId == discardedTurnId.get() || !shouldStayActive.get()) return
        val pcmBytes = runCatching { Base64.decode(dataB64, Base64.DEFAULT) }.getOrNull() ?: return
        if (pcmBytes.isEmpty()) return

        // Mute microphone transmission BEFORE audio plays so JARVIS never hears himself
        if (!isAssistantSpeaking.getAndSet(true)) {
            drainWatcherJob?.cancel()
            turnHeadBase.set(readAudioTrackHead())
            turnFramesWritten.set(0L)
            if (!audioStreamEndSent.getAndSet(true)) {
                runCatching {
                    activeWebSocket?.send("""{"realtimeInput":{"audioStreamEnd":true}}""")
                }
            }
            _state.value = LiveVoiceState.Speaking(
                partialAssistantText = _liveAssistantTranscript.value
            )
        }

        turnFramesWritten.addAndGet((pcmBytes.size / 2).toLong())
        audioQueue.trySend(AudioChunk(turnId, pcmBytes))
    }

    private fun waitForSpeakerDrainThenResumeMic(expectedTurnFrames: Long) {
        drainWatcherJob?.cancel()
        drainWatcherJob = scope.launch {
            val headTarget = turnHeadBase.get() + expectedTurnFrames
            val maxWaitMs = ((expectedTurnFrames * 1000L) / OUTPUT_SAMPLE_RATE) + 900L
            val startedAt = System.currentTimeMillis()

            while (isActive && shouldStayActive.get() && isAssistantSpeaking.get()) {
                val headNow = readAudioTrackHead()
                val elapsed = System.currentTimeMillis() - startedAt
                if (headNow >= headTarget || elapsed >= maxWaitMs) {
                    break
                }
                delay(28L)
            }

            // Room echo tail guard before re-opening microphone
            delay(260L)

            if (isActive && shouldStayActive.get()) {
                isAssistantSpeaking.set(false)
                audioStreamEndSent.set(false)
                _liveAssistantTranscript.value = ""
                _state.value = LiveVoiceState.Listening(
                    rmsDb = 0f,
                    partialUserText = _liveUserTranscript.value,
                    aecEnabled = aecActive.get()
                )
            }
        }
    }

    private fun readAudioTrackHead(): Long {
        val track = audioTrack ?: return 0L
        return runCatching { track.playbackHeadPosition.toLong() and 0xFFFFFFFFL }.getOrDefault(0L)
    }

    private fun handleSocketDisconnected(code: Int, rawReason: String, throwable: Throwable?) {
        if (!shouldStayActive.get()) return
        val safeReason = GeminiDirectAiRepository.sanitizeKeyFromMessage(rawReason)
        val lower = safeReason.lowercase()

        // Fatal key / auth errors: stop and display clearly
        if (code == 401 || code == 403 || code == 1008 && ("api key" in lower || "unauthenticated" in lower || "permission" in lower)) {
            failAndStop("আপনার Gemini API Key সঠিক নয় বা অনুমতি নেই (কোড $code)। Settings-এ Key যাচাই করুন।")
            return
        }

        // Model / setup schema rejection before setupComplete -> try next model or minimal setup
        if (!setupCompleted.get() && (code == 1007 || code == 1008 || code == 400 || code == 404)) {
            tryNextModelOrMinimalSetup(safeReason)
            return
        }

        // Transient disconnect / temporary network loss -> keep retrying cleanly until user stops!
        if (throwable is UnknownHostException || throwable is ConnectException || throwable is NoRouteToHostException) {
            _state.value = LiveVoiceState.Reconnecting((reconnectAttempts + 1).coerceAtLeast(1))
        }

        // Seamless keep-alive reconnect while active
        scheduleSeamlessReconnect(delayMs = calculateReconnectDelayMs())
    }

    private fun tryNextModelOrMinimalSetup(reason: String) {
        if (!shouldStayActive.get()) return
        val candidates = getLiveModelCandidates()
        if (!useMinimalSetupFallback) {
            useMinimalSetupFallback = true
            scheduleSeamlessReconnect(delayMs = 150L)
            return
        }
        if (modelCandidateIndex + 1 < candidates.size) {
            modelCandidateIndex++
            useMinimalSetupFallback = false
            resumptionHandle = null
            scheduleSeamlessReconnect(delayMs = 150L)
            return
        }
        val extra = if (reason.isNotBlank()) " [${reason.take(120)}]" else ""
        failAndStop("আপনার API Key-তে Gemini Live ভয়েস মডেল চালু করা যায়নি$extra। Settings-এ Key যাচাই করুন অথবা সাধারণ ভয়েস মোড ব্যবহার করুন।")
    }

    private fun scheduleSeamlessReconnect(delayMs: Long) {
        if (!shouldStayActive.get()) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            reconnectAttempts++
            _state.value = LiveVoiceState.Reconnecting(reconnectAttempts)
            delay(delayMs)
            if (shouldStayActive.get()) {
                openWebSocketConnection(isReconnect = true)
            }
        }
    }

    private fun calculateReconnectDelayMs(): Long {
        return when {
            reconnectAttempts == 0 -> 250L
            reconnectAttempts == 1 -> 500L
            reconnectAttempts == 2 -> 1000L
            reconnectAttempts <= 5 -> 2000L
            else -> 4000L
        }
    }

    private fun failAndStop(banglaMessage: String) {
        shouldStayActive.set(false)
        reconnectJob?.cancel()
        drainWatcherJob?.cancel()
        closeWebSocketInternal()
        stopAudioHardware()
        restoreAudioSettings()
        isAssistantSpeaking.set(false)
        setupCompleted.set(false)
        _state.value = LiveVoiceState.Error(GeminiDirectAiRepository.sanitizeKeyFromMessage(banglaMessage))
    }

    private fun buildSetupPayloadJson(
        modelId: String,
        handle: String?,
        minimal: Boolean
    ): String {
        val setupObj = JSONObject()
            .put("model", "models/$modelId")
            .put(
                "generationConfig",
                JSONObject()
                    .put("responseModalities", JSONArray().put("AUDIO"))
                    .put(
                        "speechConfig",
                        JSONObject().put(
                            "voiceConfig",
                            JSONObject().put(
                                "prebuiltVoiceConfig",
                                JSONObject().put("voiceName", "Puck")
                            )
                        )
                    )
            )
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(
                        JSONObject().put(
                            "text",
                            GeminiDirectAiRepository.LIVE_CHAT_SYSTEM_INSTRUCTION
                        )
                    )
                )
            )

        if (!minimal) {
            setupObj.put("inputAudioTranscription", JSONObject())
            setupObj.put("outputAudioTranscription", JSONObject())
            setupObj.put(
                "contextWindowCompression",
                JSONObject()
                    .put("triggerTokens", 25000)
                    .put("slidingWindow", JSONObject().put("targetTokens", 12500))
            )
            val resumptionObj = JSONObject()
            if (!handle.isNullOrBlank()) {
                resumptionObj.put("handle", handle)
            }
            setupObj.put("sessionResumption", resumptionObj)
        }

        return JSONObject().put("setup", setupObj).toString()
    }

    private suspend fun seedHistoryIntoSession(webSocket: WebSocket) {
        val provider = historyProvider ?: return
        val memoryNotes = memoryNotesProvider?.invoke().orEmpty().trim()
        val recent = runCatching { provider.invoke() }.getOrDefault(emptyList())
            .filter { !it.isSamplePlaceholder && it.text.isNotBlank() }
            .takeLast(20)

        val turns = JSONArray()
        var lastRole: String? = null
        val seedBanner = buildString {
            append("[Voice Mode Context: Keep guiding and advising the user naturally while they use this or other apps in the background. Remember and follow all owner preferences, instructions, and saved history below.]\n")
            if (memoryNotes.isNotBlank()) {
                append("[Persistent Memory Notes & Preferences]\n")
                append(memoryNotes.take(6500))
            }
        }
        turns.put(
            JSONObject()
                .put("role", "user")
                .put("parts", JSONArray().put(JSONObject().put("text", seedBanner)))
        )
        turns.put(
            JSONObject()
                .put("role", "model")
                .put("parts", JSONArray().put(JSONObject().put("text", "ঠিক আছে, সব মনে রেখেছি এবং গাইড করছি।")))
        )
        lastRole = "model"

        for (msg in recent) {
            val role = if (msg.role == "user") "user" else "model"
            if (turns.length() == 0 && role != "user") continue
            if (role == lastRole && turns.length() > 0) {
                val prevParts = turns.getJSONObject(turns.length() - 1).getJSONArray("parts")
                val prevText = prevParts.getJSONObject(0).getString("text")
                prevParts.getJSONObject(0).put("text", "$prevText\n${msg.text}")
            } else {
                turns.put(
                    JSONObject()
                        .put("role", role)
                        .put("parts", JSONArray().put(JSONObject().put("text", msg.text)))
                )
                lastRole = role
            }
        }

        if (turns.length() == 0) return

        val clientContentPayload = JSONObject()
            .put(
                "clientContent",
                JSONObject()
                    .put("turns", turns)
                    .put("turnComplete", false)
            )
            .toString()

        runCatching { webSocket.send(clientContentPayload) }
    }

    private fun flushPreConnectAudio(webSocket: WebSocket) {
        val buffered = synchronized(bufferLock) {
            val copy = preConnectAudioBuffer.toList()
            preConnectAudioBuffer.clear()
            copy
        }
        if (isAssistantSpeaking.get()) return
        for (pcm in buffered) {
            sendPcmChunk(webSocket, pcm)
        }
    }

    private fun sendPcmChunk(webSocket: WebSocket, pcmBytes: ByteArray) {
        val b64 = Base64.encodeToString(pcmBytes, Base64.NO_WRAP)
        val json = JSONObject()
            .put(
                "realtimeInput",
                JSONObject().put(
                    "mediaChunks",
                    JSONArray().put(
                        JSONObject()
                            .put("mimeType", "audio/pcm;rate=$INPUT_SAMPLE_RATE")
                            .put("data", b64)
                    )
                )
            )
            .toString()
        webSocket.send(json)
    }

    @SuppressLint("MissingPermission")
    private fun startAudioHardware(): Boolean {
        stopAudioHardware()
        audioQueue = Channel(Channel.UNLIMITED)

        // 1. Setup 24kHz PCM16 AudioTrack linked to VOICE_COMMUNICATION for hardware AEC reference
        val track = runCatching {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(OUTPUT_SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(minOutputBufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        }.getOrElse { err ->
            _state.value = LiveVoiceState.Error("অডিও আউটপুট চালু করা যায়নি: ${err.localizedMessage ?: "ত্রুটি"}")
            return false
        }

        // 2. Setup 16kHz PCM16 AudioRecord with VOICE_COMMUNICATION source + hardware AEC & NS
        val recorder = runCatching {
            AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                INPUT_SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                minInputBufSize
            )
        }.getOrElse { err ->
            runCatching { track.release() }
            _state.value = LiveVoiceState.Error("মাইক্রোফোন চালু করা যায়নি: ${err.localizedMessage ?: "ত্রুটি"}")
            return false
        }

        if (recorder.state != AudioRecord.STATE_INITIALIZED) {
            runCatching { recorder.release() }
            runCatching { track.release() }
            _state.value = LiveVoiceState.Error("মাইক্রোফোন অনুমতি বা অডিও হার্ডওয়্যার প্রস্তুত নয়।")
            return false
        }

        var hasAec = false
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                val aec = AcousticEchoCanceler.create(recorder.audioSessionId)
                if (aec != null) {
                    aec.enabled = true
                    hasAec = aec.enabled
                    echoCanceler = aec
                }
            }
        }
        aecActive.set(hasAec)

        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                val ns = NoiseSuppressor.create(recorder.audioSessionId)
                if (ns != null) {
                    ns.enabled = true
                    noiseSuppressor = ns
                }
            }
        }

        audioTrack = track
        audioRecord = recorder
        turnHeadBase.set(0L)
        turnFramesWritten.set(0L)

        runCatching { track.play() }
        runCatching { recorder.startRecording() }

        // Speaker playback consumer coroutine
        playbackJob = scope.launch {
            for (chunk in audioQueue) {
                if (!shouldStayActive.get()) break
                if (chunk.turnId == discardedTurnId.get()) continue
                runCatching {
                    track.write(chunk.pcmBytes, 0, chunk.pcmBytes.size, AudioTrack.WRITE_BLOCKING)
                }
            }
        }

        // Low-latency mic reader thread
        captureThread = Thread({
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            val buffer = ByteArray(INPUT_FRAME_BYTES)
            var lastUiMeterAt = 0L

            while (shouldStayActive.get()) {
                val bytesRead = runCatching { recorder.read(buffer, 0, buffer.size) }.getOrDefault(-1)
                if (bytesRead <= 0) {
                    runCatching { Thread.sleep(30L) }
                    continue
                }

                val pcmSlice = buffer.copyOf(bytesRead)
                val rmsLevel = computeRmsLevel(pcmSlice)
                val now = System.currentTimeMillis()
                if (now - lastUiMeterAt >= 90L &&
                    setupCompleted.get() &&
                    !isAssistantSpeaking.get() &&
                    _state.value is LiveVoiceState.Listening
                ) {
                    lastUiMeterAt = now
                    _state.value = LiveVoiceState.Listening(
                        rmsDb = rmsLevel,
                        partialUserText = _liveUserTranscript.value,
                        aecEnabled = aecActive.get()
                    )
                }

                // Problem 6: Gate mic input completely while JARVIS is speaking!
                if (isAssistantSpeaking.get()) {
                    continue
                }

                val ws = activeWebSocket
                if (setupCompleted.get() && ws != null) {
                    runCatching { sendPcmChunk(ws, pcmSlice) }
                } else {
                    synchronized(bufferLock) {
                        if (preConnectAudioBuffer.size >= MAX_PRECONNECT_FRAMES) {
                            preConnectAudioBuffer.removeFirst()
                        }
                        preConnectAudioBuffer.addLast(pcmSlice)
                    }
                }
            }
        }, "JarvisLiveAudioCapture").apply { start() }

        return true
    }

    private fun stopAudioHardware() {
        playbackJob?.cancel()
        playbackJob = null
        runCatching { audioQueue.close() }

        val thread = captureThread
        captureThread = null
        runCatching { thread?.join(250L) }

        runCatching { echoCanceler?.release() }
        echoCanceler = null
        aecActive.set(false)

        runCatching { noiseSuppressor?.release() }
        noiseSuppressor = null

        runCatching {
            audioRecord?.let { rec ->
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    rec.stop()
                }
                rec.release()
            }
        }
        audioRecord = null

        runCatching {
            audioTrack?.let { tr ->
                tr.pause()
                tr.flush()
                tr.stop()
                tr.release()
            }
        }
        audioTrack = null
    }

    private fun configureVoiceCommunicationAudio() {
        runCatching {
            previousAudioMode = audioManager.mode
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val devices = audioManager.availableCommunicationDevices
                val hasExternalHeadset = devices.any {
                    it.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                        it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                        it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                        it.type == AudioDeviceInfo.TYPE_USB_HEADSET
                }
                if (!hasExternalHeadset) {
                    val speaker = devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
                    if (speaker != null) {
                        audioManager.setCommunicationDevice(speaker)
                    }
                }
            } else {
                @Suppress("DEPRECATION")
                val hasExternalHeadset = audioManager.isWiredHeadsetOn ||
                    audioManager.isBluetoothScoOn ||
                    audioManager.isBluetoothA2dpOn
                @Suppress("DEPRECATION")
                previousSpeakerphoneOn = audioManager.isSpeakerphoneOn
                if (!hasExternalHeadset) {
                    @Suppress("DEPRECATION")
                    audioManager.isSpeakerphoneOn = true
                }
            }
        }
    }

    private fun restoreAudioSettings() {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                audioManager.clearCommunicationDevice()
            } else {
                @Suppress("DEPRECATION")
                previousSpeakerphoneOn?.let { audioManager.isSpeakerphoneOn = it }
            }
            previousAudioMode?.let { audioManager.mode = it }
        }
        previousAudioMode = null
        previousSpeakerphoneOn = null
    }

    private fun closeWebSocketInternal() {
        val ws = activeWebSocket
        activeWebSocket = null
        runCatching { ws?.close(1000, "Client stop") }
    }

    private fun commitAccumulatedTurnTranscripts() {
        val userTxt: String
        val assistantTxt: String
        synchronized(transcriptLock) {
            userTxt = userTurnTranscript.toString().trim()
            assistantTxt = assistantTurnTranscript.toString().trim()
            userTurnTranscript.clear()
            assistantTurnTranscript.clear()
            _liveUserTranscript.value = ""
            _liveAssistantTranscript.value = ""
        }
        if (userTxt.isNotBlank() || assistantTxt.isNotBlank()) {
            onTurnCompletedCallback?.invoke(userTxt, assistantTxt)
        }
    }

    private fun clearCurrentTurnTranscripts() {
        synchronized(transcriptLock) {
            userTurnTranscript.clear()
            assistantTurnTranscript.clear()
            _liveUserTranscript.value = ""
            _liveAssistantTranscript.value = ""
        }
    }

    private fun computeRmsLevel(pcmBytes: ByteArray): Float {
        if (pcmBytes.size < 2) return 0f
        var sumSq = 0.0
        var samples = 0
        var i = 0
        while (i + 1 < pcmBytes.size) {
            val lo = pcmBytes[i].toInt() and 0xFF
            val hi = pcmBytes[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toDouble()
            sumSq += sample * sample
            samples++
            i += 2
        }
        if (samples == 0) return 0f
        val rms = kotlin.math.sqrt(sumSq / samples).coerceAtLeast(1.0)
        val db = (20.0 * log10(rms / 32768.0)).toFloat() // typically -60..0 dBFS
        return ((db + 55f) / 4.5f).coerceIn(0f, 12f)
    }

    companion object {
        private const val INPUT_SAMPLE_RATE = 16_000
        private const val OUTPUT_SAMPLE_RATE = 24_000
        private const val INPUT_FRAME_BYTES = 1_280 // 40 ms @ 16kHz 16-bit mono
        private const val MAX_PRECONNECT_FRAMES = 35 // ~1.4 seconds pre-connect audio buffer
    }
}
