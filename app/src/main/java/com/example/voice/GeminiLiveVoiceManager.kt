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
import android.util.Log
import com.example.data.ai.ChatAttachmentPayload
import com.example.data.ai.GeminiDirectAiRepository
import com.example.data.ai.GeminiMediaClient
import com.example.data.ai.JarvisModelTools
import com.example.data.ai.JarvisToolExecutor
import com.example.data.local.AppPreferences
import com.example.data.local.ChatMessageEntity
import com.example.data.local.SecureKeyStore
import java.io.File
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
import java.net.InetAddress
import java.net.NoRouteToHostException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.log10

data class VoiceLatencyMetrics(
    val modelUsed: String = "",
    val connectToSetupMs: Long = 0L,
    val setupToListeningMs: Long = 0L,
    val audioToFirstReplyMs: Long = 0L,
    val chunkDecodeQueueUs: Long = 0L,
    val outputBufferMs: Long = 0L
)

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
    private val preferences: AppPreferences,
    private val customWsUrlOverride: String? = null,
    private val apiKeyProviderOverride: (() -> Result<String>)? = null
) {
    private val appContext = context.applicationContext
    private val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val wsClient: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(12, TimeUnit.SECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
    }

    private val _state = MutableStateFlow<LiveVoiceState>(LiveVoiceState.Idle)
    val state: StateFlow<LiveVoiceState> = _state.asStateFlow()

    private val _liveUserTranscript = MutableStateFlow("")
    val liveUserTranscript: StateFlow<String> = _liveUserTranscript.asStateFlow()

    private val _liveAssistantTranscript = MutableStateFlow("")
    val liveAssistantTranscript: StateFlow<String> = _liveAssistantTranscript.asStateFlow()

    private val _latencyMetrics = MutableStateFlow<VoiceLatencyMetrics?>(null)
    val latencyMetrics: StateFlow<VoiceLatencyMetrics?> = _latencyMetrics.asStateFlow()

    private val fallbackLiveModels = listOf(
        "gemini-2.5-flash-native-audio-latest",
        "gemini-2.5-flash-native-audio-preview-12-2025",
        "gemini-2.5-flash-native-audio-preview-09-2025",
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
    private val sessionStartNs = AtomicLong(0L)
    private val setupCompleteMsRecorded = AtomicLong(0L)
    private val firstAudioSentNs = AtomicLong(0L)
    private val replyLatencyRecordedForTurn = AtomicBoolean(false)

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

    private val mediaHelperClient by lazy {
        GeminiMediaClient(
            outputDir = File(appContext.filesDir, "generated_media"),
            preferences = preferences,
            errorMapper = { code, body, model -> "HTTP $code ($model): $body" }
        )
    }

    private var historyProvider: (suspend () -> List<ChatMessageEntity>)? = null
    private var memoryNotesProvider: (() -> String)? = null
    private var toolExecutor: JarvisToolExecutor? = null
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
        ).coerceAtLeast(OUTPUT_STREAM_SLICE_BYTES)
        maxOf(min, OUTPUT_STREAM_SLICE_BYTES) // ~40ms low-latency stream buffer (down from 250ms)
    }

    fun prewarm() {
        // Touch lazy hardware sizing, OkHttp client & DNS resolution in background so first tap is instant
        scope.launch {
            minInputBufSize
            minOutputBufSize
            wsClient
            runCatching { InetAddress.getByName("generativelanguage.googleapis.com") }
        }
    }

    fun isActive(): Boolean = shouldStayActive.get()

    fun isSpeaking(): Boolean = isAssistantSpeaking.get()

    fun isLiveAudioReady(): Boolean = shouldStayActive.get() && setupCompleted.get() && activeWebSocket != null

    /**
     * Pushes an uploaded image or video (keyframes) directly into the active Google Live Chat session
     * so the Live voice model can visually see and discuss it immediately.
     */
    fun sendAttachmentToSession(attachment: ChatAttachmentPayload) {
        val ws = activeWebSocket ?: return
        if (!isLiveAudioReady()) return
        scope.launch {
            sendMediaContextOverSocket(
                webSocket = ws,
                filePath = attachment.filePath,
                mimeType = attachment.mimeType,
                kind = attachment.kind,
                displayName = attachment.displayName
            )
        }
    }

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
        toolExecutor: JarvisToolExecutor? = null,
        onTurnCompleted: (userText: String, assistantText: String) -> Unit
    ) {
        this.historyProvider = historyProvider
        this.memoryNotesProvider = memoryNotesProvider
        this.toolExecutor = toolExecutor
        this.onTurnCompletedCallback = onTurnCompleted

        val apiKeyResult = apiKeyProviderOverride?.invoke() ?: secureKeyStore.getApiKeyResult()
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
        sessionStartNs.set(System.nanoTime())
        setupCompleteMsRecorded.set(0L)
        firstAudioSentNs.set(0L)
        replyLatencyRecordedForTurn.set(false)
        clearCurrentTurnTranscripts()
        synchronized(bufferLock) { preConnectAudioBuffer.clear() }

        _state.value = LiveVoiceState.Connecting

        // Start WebSocket TLS handshake in parallel with audio hardware initialization
        openWebSocketConnection(isReconnect = false)

        configureVoiceCommunicationAudio()
        if (!startAudioHardware()) {
            shouldStayActive.set(false)
            closeWebSocketInternal()
            restoreAudioSettings()
            return
        }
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
        currentServerTurnId.incrementAndGet()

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
        val apiKey = (apiKeyProviderOverride?.invoke() ?: secureKeyStore.getApiKeyResult()).getOrElse { err ->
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

        val wsUrl = customWsUrlOverride
            ?: "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$apiKey"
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

        // 1. setupComplete — flush captured audio IMMEDIATELY before background context seeding
        if (root.has("setupComplete")) {
            val setupDoneNs = System.nanoTime()
            val wasResumed = !resumptionHandle.isNullOrBlank()
            reconnectAttempts = 0

            val activeModel = getLiveModelCandidates().getOrElse(modelCandidateIndex) { "" }
            if (activeModel.isNotBlank() && preferences.settings.value.verifiedLiveModelId != activeModel) {
                preferences.setVerifiedLiveModelId(activeModel)
            }

            synchronized(bufferLock) {
                flushPreConnectAudioLocked(webSocket)
                setupCompleted.set(true)
            }

            val setupToListenNs = System.nanoTime()
            val connectMs = ((setupDoneNs - sessionStartNs.get()).coerceAtLeast(0L)) / 1_000_000L
            val readyMs = ((setupToListenNs - setupDoneNs).coerceAtLeast(0L)) / 1_000_000L
            setupCompleteMsRecorded.set(connectMs)
            _latencyMetrics.value = VoiceLatencyMetrics(
                modelUsed = activeModel,
                connectToSetupMs = connectMs,
                setupToListeningMs = readyMs,
                outputBufferMs = (minOutputBufSize * 1000L) / (OUTPUT_SAMPLE_RATE * 2L)
            )

            if (shouldStayActive.get() && !isAssistantSpeaking.get()) {
                _state.value = LiveVoiceState.Listening(
                    rmsDb = 0f,
                    partialUserText = _liveUserTranscript.value,
                    aecEnabled = aecActive.get()
                )
            }

            if (!wasResumed) {
                scope.launch {
                    seedHistoryIntoSession(webSocket)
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

        // 4. toolCall — execute registered app tools and return real toolResponse!
        root.optJSONObject("toolCall")?.let { toolCallObj ->
            val calls = toolCallObj.optJSONArray("functionCalls")
            if (calls != null && calls.length() > 0) {
                val names = (0 until calls.length()).joinToString(",") { calls.optJSONObject(it)?.optString("name").orEmpty() }
                Log.i("JarvisLiveDebug", "toolCall: [$names]")
                executeLiveToolCalls(webSocket, calls)
            }
            return
        }

        // 5. serverContent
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
            Log.i("JarvisLiveDebug", "interrupted")
            discardedTurnId.set(currentServerTurnId.get())
            currentServerTurnId.incrementAndGet()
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
                    val inlineData = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                    if (inlineData != null) {
                        val mime = inlineData.optString("mimeType", inlineData.optString("mime_type", ""))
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
            Log.i("JarvisLiveDebug", "turnComplete")
            val finishedTurnId = currentServerTurnId.getAndIncrement()
            firstAudioSentNs.set(0L)
            replyLatencyRecordedForTurn.set(false)
            commitAccumulatedTurnTranscripts()

            val queuedFrames = turnFramesWritten.get()
            if (finishedTurnId == discardedTurnId.get() || (!isAssistantSpeaking.get() && queuedFrames <= 0L)) {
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
                waitForSpeakerDrainThenResumeMic(expectedTurnFrames = queuedFrames)
            }
        }
    }

    private fun onIncomingModelAudioChunk(turnId: Int, dataB64: String) {
        if (turnId == discardedTurnId.get() || !shouldStayActive.get()) return
        val decodeStartNs = System.nanoTime()
        val cleanedB64 = GeminiMediaClient.stripDataUrlPrefix(dataB64).replace(Regex("\\s+"), "")
        val pcmBytes = runCatching { Base64.decode(cleanedB64, Base64.DEFAULT) }.getOrNull() ?: return
        if (pcmBytes.isEmpty()) return

        // Mute microphone transmission BEFORE audio plays so JARVIS never hears himself
        if (!isAssistantSpeaking.getAndSet(true)) {
            drainWatcherJob?.cancel()
            turnHeadBase.set(readAudioTrackHead())
            turnFramesWritten.set(0L)
            _state.value = LiveVoiceState.Speaking(
                partialAssistantText = _liveAssistantTranscript.value
            )
        }

        // Enqueue immediately in small pieces so playback starts on the first arrived bytes
        var offset = 0
        while (offset < pcmBytes.size) {
            val end = minOf(offset + OUTPUT_STREAM_SLICE_BYTES, pcmBytes.size)
            val slice = if (offset == 0 && end == pcmBytes.size) pcmBytes else pcmBytes.copyOfRange(offset, end)
            turnFramesWritten.addAndGet((slice.size / 2).toLong())
            audioQueue.trySend(AudioChunk(turnId, slice))
            offset = end
        }

        if (!replyLatencyRecordedForTurn.getAndSet(true)) {
            val nowNs = System.nanoTime()
            val sentNs = firstAudioSentNs.get()
            val replyMs = if (sentNs > 0L) ((nowNs - sentNs).coerceAtLeast(0L)) / 1_000_000L else 0L
            val decodeQueueUs = ((nowNs - decodeStartNs).coerceAtLeast(0L)) / 1_000L
            val current = _latencyMetrics.value ?: VoiceLatencyMetrics()
            _latencyMetrics.value = current.copy(
                audioToFirstReplyMs = replyMs,
                chunkDecodeQueueUs = decodeQueueUs
            )
            VoiceTimingLogger.logStage(
                requestId = turnId.toLong(),
                stage = "first_audio_live",
                deltaFromEndOfSpeechMs = replyMs,
                detail = "decode=${decodeQueueUs}us"
            )
        }
    }

    private fun waitForSpeakerDrainThenResumeMic(expectedTurnFrames: Long) {
        drainWatcherJob?.cancel()
        drainWatcherJob = scope.launch {
            var targetFrames = expectedTurnFrames
            val startedAt = System.currentTimeMillis()
            var maxWaitMs = ((targetFrames * 1000L) / OUTPUT_SAMPLE_RATE) + 600L

            while (isActive && shouldStayActive.get() && isAssistantSpeaking.get()) {
                val latestFrames = turnFramesWritten.get()
                if (latestFrames > targetFrames) {
                    targetFrames = latestFrames
                    maxWaitMs = ((targetFrames * 1000L) / OUTPUT_SAMPLE_RATE) + 600L
                }
                val headTarget = turnHeadBase.get() + targetFrames
                val headNow = readAudioTrackHead()
                val elapsed = System.currentTimeMillis() - startedAt
                if (headNow >= headTarget) {
                    break
                }
                if (elapsed >= maxWaitMs + 3000L) {
                    break
                }
                delay(15L)
            }

            // Minimal acoustic echo tail guard before re-opening microphone (hardware AEC handles residual echo)
            delay(70L)

            if (isActive && shouldStayActive.get()) {
                val finalTarget = turnHeadBase.get() + turnFramesWritten.get()
                val elapsed = System.currentTimeMillis() - startedAt
                if (readAudioTrackHead() < finalTarget && elapsed < maxWaitMs + 3000L) {
                    while (isActive && shouldStayActive.get() && isAssistantSpeaking.get()) {
                        val updatedTarget = turnHeadBase.get() + turnFramesWritten.get()
                        if (readAudioTrackHead() >= updatedTarget ||
                            System.currentTimeMillis() - startedAt >= maxWaitMs + 3000L
                        ) {
                            break
                        }
                        delay(15L)
                    }
                    delay(70L)
                }
                if (!isActive || !shouldStayActive.get()) return@launch
                firstAudioSentNs.set(0L)
                replyLatencyRecordedForTurn.set(false)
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

    private fun executeLiveToolCalls(webSocket: WebSocket, calls: JSONArray) {
        val executor = toolExecutor
        scope.launch {
            val responses = JSONArray()
            for (i in 0 until calls.length()) {
                val call = calls.optJSONObject(i) ?: continue
                val id = call.optString("id", "call_$i")
                val name = call.optString("name", "").trim()
                val args = call.optJSONObject("args") ?: JSONObject()
                if (name.isBlank()) continue

                val resultJson = if (executor == null) {
                    JSONObject().put("ok", false).put("error", "Tool executor not attached.")
                } else {
                    runCatching { executor.invoke(name, args) }
                        .getOrElse { err ->
                            JSONObject()
                                .put("ok", false)
                                .put("error", err.message ?: "Function execution failed")
                        }
                }
                responses.put(
                    JSONObject()
                        .put("id", id)
                        .put("name", name)
                        .put("response", JSONObject().put("result", resultJson))
                )
            }
            if (responses.length() > 0 && shouldStayActive.get()) {
                val payload = JSONObject()
                    .put("toolResponse", JSONObject().put("functionResponses", responses))
                    .toString()
                runCatching { webSocket.send(payload) }
            }
        }
    }

    internal fun buildSetupPayloadJson(
        modelId: String,
        handle: String?,
        minimal: Boolean
    ): String {
        val generationConfig = JSONObject()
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

        val cleanModelId = modelId.trim().removePrefix("models/")
        if (!minimal) {
            GeminiDirectAiRepository.applySafeThinkingConfig(cleanModelId, generationConfig)
        }

        val memorySuffix = memoryNotesProvider?.invoke().orEmpty().trim()
            .takeIf { it.isNotBlank() && !minimal }
            ?.let { "\n[Owner Memory]\n${it.take(600)}" }
            .orEmpty()

        val setupObj = JSONObject()
            .put("model", "models/$cleanModelId")
            .put("generationConfig", generationConfig)
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(
                        JSONObject().put(
                            "text",
                            GeminiDirectAiRepository.LIVE_CHAT_SYSTEM_INSTRUCTION + memorySuffix
                        )
                    )
                )
            )

        if (!minimal) {
            setupObj.put("tools", JarvisModelTools.buildGeminiToolsArray())
            setupObj.put("inputAudioTranscription", JSONObject())
            setupObj.put("outputAudioTranscription", JSONObject())
            setupObj.put(
                "realtimeInputConfig",
                JSONObject().put(
                    "automaticActivityDetection",
                    JSONObject()
                        .put("startOfSpeechSensitivity", "START_SENSITIVITY_LOW")
                        .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                        .put("prefixPaddingMs", 80)
                        .put("silenceDurationMs", 1000)
                )
            )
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
        val recent = runCatching { provider.invoke() }.getOrDefault(emptyList())
            .filter { !it.isSamplePlaceholder && (it.text.isNotBlank() || !it.attachmentPath.isNullOrBlank()) }
            .takeLast(4)
        if (recent.isEmpty()) return

        val turns = JSONArray()
        var lastRole: String? = null

        for (msg in recent) {
            val role = if (msg.role == "user") "user" else "model"
            val entryText = buildString {
                if (!msg.attachmentName.isNullOrBlank()) {
                    append("[Uploaded ${msg.attachmentKind ?: "file"}: ${msg.attachmentName}] ")
                }
                append(msg.text.take(240))
            }
            if (role == lastRole && turns.length() > 0) {
                val prevParts = turns.getJSONObject(turns.length() - 1).getJSONArray("parts")
                val prevText = prevParts.getJSONObject(0).getString("text")
                prevParts.getJSONObject(0).put("text", "$prevText\n$entryText")
            } else {
                turns.put(
                    JSONObject()
                        .put("role", role)
                        .put("parts", JSONArray().put(JSONObject().put("text", entryText)))
                )
                lastRole = role
            }
        }

        if (turns.length() > 0) {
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
    }

    private fun sendMediaContextOverSocket(
        webSocket: WebSocket,
        filePath: String,
        mimeType: String,
        kind: String,
        displayName: String
    ) {
        val file = File(filePath)
        if (!file.exists()) return
        val frameList: List<ByteArray> = when {
            kind.contains("image") || mimeType.startsWith("image/") -> {
                listOfNotNull(mediaHelperClient.compressImageToJpegBytes(file, maxDim = 1024, quality = 76))
            }
            kind.contains("video") || mimeType.startsWith("video/") -> {
                mediaHelperClient.extractVideoKeyframesAsJpeg(file.absolutePath, maxFrames = 3)
            }
            else -> emptyList()
        }
        if (frameList.isNotEmpty()) {
            val chunks = JSONArray()
            frameList.forEach { jpeg ->
                chunks.put(
                    JSONObject()
                        .put("mimeType", "image/jpeg")
                        .put("data", Base64.encodeToString(jpeg, Base64.NO_WRAP))
                )
            }
            val mediaPayload = JSONObject()
                .put("realtimeInput", JSONObject().put("mediaChunks", chunks))
                .toString()
            runCatching { webSocket.send(mediaPayload) }
        }
        val infoTurn = JSONObject()
            .put(
                "clientContent",
                JSONObject()
                    .put(
                        "turns",
                        JSONArray().put(
                            JSONObject()
                                .put("role", "user")
                                .put(
                                    "parts",
                                    JSONArray().put(
                                        JSONObject().put(
                                            "text",
                                            "[System notice: User uploaded $kind named '$displayName' ($mimeType). Preview frames have been shared, and you can also call analyze_uploaded_media, edit_image, or image_to_video on it.]"
                                        )
                                    )
                                )
                        )
                    )
                    .put("turnComplete", false)
            )
            .toString()
        runCatching { webSocket.send(infoTurn) }
    }

    private fun flushPreConnectAudioLocked(webSocket: WebSocket) {
        val buffered = preConnectAudioBuffer.toList()
        preConnectAudioBuffer.clear()
        if (isAssistantSpeaking.get()) return
        for (pcm in buffered) {
            sendPcmChunk(webSocket, pcm)
        }
    }

    internal fun sendPcmChunk(webSocket: WebSocket, pcmBytes: ByteArray) {
        if (firstAudioSentNs.get() == 0L) {
            firstAudioSentNs.compareAndSet(0L, System.nanoTime())
        }
        val b64 = Base64.encodeToString(pcmBytes, Base64.NO_WRAP)
        val payload = """{"realtimeInput":{"mediaChunks":[{"mimeType":"audio/pcm;rate=$INPUT_SAMPLE_RATE","data":"$b64"}]}}"""
        webSocket.send(payload)
    }

    @SuppressLint("MissingPermission")
    private fun startAudioHardware(): Boolean {
        stopAudioHardware()
        audioQueue = Channel(Channel.UNLIMITED)

        // 1. Setup 24kHz PCM16 low-latency AudioTrack linked to VOICE_COMMUNICATION for hardware AEC reference
        val track = runCatching {
            val builder = AudioTrack.Builder()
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                builder.setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            }
            builder.build()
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

        // Skip aggressive hardware NoiseSuppressor at higher sensitivities so soft speech is preserved
        if (preferences.settings.value.voiceSensitivity < 0.65f) {
            runCatching {
                if (NoiseSuppressor.isAvailable()) {
                    val ns = NoiseSuppressor.create(recorder.audioSessionId)
                    if (ns != null) {
                        ns.enabled = true
                        noiseSuppressor = ns
                    }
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
            var consecutiveBargeInFrames = 0

            while (shouldStayActive.get()) {
                val bytesRead = runCatching { recorder.read(buffer, 0, buffer.size) }.getOrDefault(-1)
                if (bytesRead <= 0) {
                    runCatching { Thread.sleep(30L) }
                    continue
                }

                val currentSensitivity = preferences.settings.value.voiceSensitivity.coerceIn(0.1f, 1.0f)
                val rawSlice = buffer.copyOf(bytesRead)
                val pcmSlice = applyMicSensitivityGain(rawSlice, currentSensitivity)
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

                // Voice barge-in when hardware AEC protects against self-echo; otherwise mute speaker bleed
                if (isAssistantSpeaking.get()) {
                    consecutiveBargeInFrames = 0
                    continue
                } else {
                    consecutiveBargeInFrames = 0
                }

                synchronized(bufferLock) {
                    val ws = activeWebSocket
                    if (setupCompleted.get() && ws != null) {
                        runCatching { sendPcmChunk(ws, pcmSlice) }
                    } else {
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
        val db = (20.0 * log10(rms / 32768.0)).toFloat() // typically -68..0 dBFS
        return ((db + 68f) / 4.8f).coerceIn(0f, 12f)
    }

    companion object {
        private const val INPUT_SAMPLE_RATE = 16_000
        private const val OUTPUT_SAMPLE_RATE = 24_000
        private const val INPUT_FRAME_BYTES = 640 // 20 ms @ 16kHz 16-bit mono for lowest streaming latency
        private const val OUTPUT_STREAM_SLICE_BYTES = 1920 // 40 ms @ 24kHz 16-bit mono incremental AudioTrack writes
        private const val MAX_PRECONNECT_FRAMES = 60 // ~1.2 seconds pre-connect audio buffer

        /**
         * Amplifies soft PCM16 speech according to `sensitivity` (0.1f..1.0f -> 1.0x..4.5x gain)
         * with a smooth soft-clipper above 26,000 so loud peaks do not distort harshly.
         */
        fun applyMicSensitivityGain(pcmBytes: ByteArray, sensitivity: Float): ByteArray {
            val clamped = sensitivity.coerceIn(0.1f, 1.0f)
            val gain = 1.0f + ((clamped - 0.1f) / 0.9f) * 3.5f
            if (gain <= 1.02f || pcmBytes.size < 2) return pcmBytes

            val out = ByteArray(pcmBytes.size)
            var i = 0
            while (i + 1 < pcmBytes.size) {
                val lo = pcmBytes[i].toInt() and 0xFF
                val hi = pcmBytes[i + 1].toInt()
                val rawSample = ((hi shl 8) or lo).toShort().toFloat()
                val boosted = rawSample * gain
                val limited = when {
                    boosted > 26_000f -> (26_000f + (boosted - 26_000f) / (1f + (boosted - 26_000f) / 6_767f)).coerceAtMost(32_767f)
                    boosted < -26_000f -> (-26_000f + (boosted + 26_000f) / (1f + (-26_000f - boosted) / 6_767f)).coerceAtLeast(-32_768f)
                    else -> boosted
                }
                val s = limited.toInt()
                out[i] = (s and 0xFF).toByte()
                out[i + 1] = ((s shr 8) and 0xFF).toByte()
                i += 2
            }
            if (i < pcmBytes.size) {
                out[i] = pcmBytes[i]
            }
            return out
        }
    }
}
