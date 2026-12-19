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
import java.net.ConnectException
import java.net.NoRouteToHostException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.log10
import kotlin.math.sqrt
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
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject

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
 * Minimal, standard Gemini Live speech-to-speech client (`BidiGenerateContent` over WebSocket):
 * - Streams 16 kHz mono PCM16 microphone audio continuously via `realtimeInput.audio` with hardware AEC
 * - Plays 24 kHz mono PCM16 model audio directly in streaming `AudioTrack` (`MODE_STREAM`)
 * - Relies on Gemini's default server-side turn detection and interruption handling
 * - Reconnects with `sessionResumption` on `goAway` or transient socket drops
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

    private sealed interface PlaybackEvent {
        class AudioChunk(val pcmBytes: ByteArray) : PlaybackEvent
        data object TurnComplete : PlaybackEvent
    }

    private val shouldStayActive = AtomicBoolean(false)
    private val isAssistantSpeaking = AtomicBoolean(false)
    private val setupCompleted = AtomicBoolean(false)
    private val aecActive = AtomicBoolean(false)

    private val sessionEpoch = AtomicInteger(0)
    private val sessionStartNs = AtomicLong(0L)
    private val firstAudioSentNs = AtomicLong(0L)
    private val replyLatencyRecordedForTurn = AtomicBoolean(false)

    private val speakerLock = Any()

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
    private var reconnectJob: Job? = null

    @Volatile
    private var resumptionHandle: String? = null

    @Volatile
    private var modelCandidateIndex = 0

    @Volatile
    private var reconnectAttempts = 0

    @Volatile
    private var previousAudioMode: Int? = null

    @Volatile
    private var previousSpeakerphoneOn: Boolean? = null

    private var playbackQueue: Channel<PlaybackEvent> = Channel(Channel.UNLIMITED)

    private val preConnectAudioBuffer = ArrayDeque<ByteArray>(MAX_PRECONNECT_FRAMES)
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

    private var toolExecutor: JarvisToolExecutor? = null
    private var onTurnCompletedCallback: ((userText: String, assistantText: String) -> Unit)? = null
    var onLiveAudioStarted: (() -> Unit)? = null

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
        maxOf(min, OUTPUT_STREAM_SLICE_BYTES)
    }

    fun prewarm() {
        scope.launch {
            minInputBufSize
            minOutputBufSize
            wsClient
            runCatching { java.net.InetAddress.getByName("generativelanguage.googleapis.com") }
        }
    }

    fun isActive(): Boolean = shouldStayActive.get()

    fun isSpeaking(): Boolean = isAssistantSpeaking.get()

    fun isLiveAudioReady(): Boolean = shouldStayActive.get() && setupCompleted.get() && activeWebSocket != null

    /**
     * Pushes an uploaded image or video (keyframes) directly into the active Gemini Live session.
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
     * Speaks a system outcome out loud during an active Gemini Live voice session.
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
            if (isAssistantSpeaking.get()) {
                interruptAssistantAndListen()
            }
            return
        }

        shouldStayActive.set(true)
        reconnectAttempts = 0
        modelCandidateIndex = 0
        resumptionHandle = null
        isAssistantSpeaking.set(false)
        setupCompleted.set(false)
        sessionStartNs.set(System.nanoTime())
        firstAudioSentNs.set(0L)
        replyLatencyRecordedForTurn.set(false)
        clearCurrentTurnTranscripts()
        synchronized(bufferLock) { preConnectAudioBuffer.clear() }

        _state.value = LiveVoiceState.Connecting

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
     * Immediately stops speaker playback when the user taps to interrupt, without closing the session.
     */
    fun interruptAssistantAndListen() {
        if (!shouldStayActive.get()) return
        commitAccumulatedTurnTranscripts()
        flushSpeakerOnce(reason = "tap_interrupt")
        isAssistantSpeaking.set(false)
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

        commitAccumulatedTurnTranscripts()
        closeWebSocketInternal()
        stopAudioHardware()
        restoreAudioSettings()

        isAssistantSpeaking.set(false)
        setupCompleted.set(false)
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

    private fun getLiveModelCandidates(): List<String> = fallbackLiveModels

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
            Log.i(DEBUG_TAG, "WebSocket reconnecting attempt=$reconnectAttempts model=$chosenModel hasHandle=${!resumptionHandle.isNullOrBlank()}")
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
                    minimal = false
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
                Log.i(DEBUG_TAG, "WebSocket closed code=$code reason=${GeminiDirectAiRepository.sanitizeKeyFromMessage(reason)}")
                handleSocketDisconnected(code = code, rawReason = reason, throwable = null)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (epoch != sessionEpoch.get()) return
                val code = response?.code ?: 1006
                val detail = response?.message ?: t.localizedMessage.orEmpty()
                Log.i(DEBUG_TAG, "WebSocket failure code=$code reason=${GeminiDirectAiRepository.sanitizeKeyFromMessage(detail)}")
                handleSocketDisconnected(code = code, rawReason = detail, throwable = t)
            }
        })
    }

    private fun handleServerFrame(webSocket: WebSocket, rawJson: String) {
        val root = runCatching { JSONObject(rawJson) }.getOrNull() ?: return

        root.optJSONObject("error")?.let { errObj ->
            val errMsg = GeminiDirectAiRepository.sanitizeKeyFromMessage(
                errObj.optString("message", "Live সার্ভার ত্রুটি")
            )
            val errCode = errObj.optInt("code", 0)
            if (!setupCompleted.get() && (errCode == 400 || errCode == 404)) {
                tryNextModel(errMsg)
                return
            }
            if (errCode in listOf(401, 403)) {
                failAndStop("আপনার Gemini API Key সঠিক নয় বা অনুমতি নেই (HTTP $errCode)।")
                return
            }
            failAndStop("Gemini Live ত্রুটি: $errMsg")
            return
        }

        if (root.has("setupComplete")) {
            val setupDoneNs = System.nanoTime()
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
            return
        }

        root.optJSONObject("sessionResumptionUpdate")?.let { update ->
            val resumable = update.optBoolean("resumable", true)
            val handle = update.optString("newHandle")
                .ifBlank { update.optString("new_handle") }
            if (resumable && handle.isNotBlank()) {
                resumptionHandle = handle
            }
        }

        if (root.has("goAway")) {
            Log.i(DEBUG_TAG, "WebSocket goAway received; scheduling reconnect")
            if (shouldStayActive.get()) {
                scheduleSeamlessReconnect(delayMs = 150L, reason = "goAway")
            }
            return
        }

        root.optJSONObject("toolCall")?.let { toolCallObj ->
            val calls = toolCallObj.optJSONArray("functionCalls")
            if (calls != null && calls.length() > 0) {
                val names = (0 until calls.length()).joinToString(",") {
                    calls.optJSONObject(it)?.optString("name").orEmpty()
                }
                Log.i(DEBUG_TAG, "toolCall: [$names]")
                executeLiveToolCalls(webSocket, calls)
            }
            return
        }

        val serverContent = root.optJSONObject("serverContent") ?: return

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

        if (serverContent.optBoolean("interrupted", false)) {
            Log.i(DEBUG_TAG, "interrupted")
            flushSpeakerOnce(reason = "server_interrupted")
            isAssistantSpeaking.set(false)
            firstAudioSentNs.set(0L)
            replyLatencyRecordedForTurn.set(false)
            commitAccumulatedTurnTranscripts()
            if (shouldStayActive.get()) {
                _state.value = LiveVoiceState.Listening(
                    rmsDb = 0f,
                    partialUserText = "",
                    aecEnabled = aecActive.get()
                )
            }
            return
        }

        serverContent.optJSONObject("modelTurn")?.let { modelTurn ->
            val parts = modelTurn.optJSONArray("parts")
            if (parts != null) {
                for (i in 0 until parts.length()) {
                    val part = parts.optJSONObject(i) ?: continue
                    val inlineData = part.optJSONObject("inlineData") ?: part.optJSONObject("inline_data")
                    if (inlineData != null) {
                        val mime = inlineData.optString("mimeType", inlineData.optString("mime_type", ""))
                        val dataB64 = inlineData.optString("data", "")
                        if (mime.startsWith("audio/") && dataB64.isNotBlank()) {
                            onIncomingModelAudioChunk(dataB64)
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

        if (serverContent.optBoolean("turnComplete", false)) {
            Log.i(DEBUG_TAG, "turnComplete")
            firstAudioSentNs.set(0L)
            replyLatencyRecordedForTurn.set(false)
            commitAccumulatedTurnTranscripts()

            if (isAssistantSpeaking.get()) {
                playbackQueue.trySend(PlaybackEvent.TurnComplete)
            } else if (shouldStayActive.get()) {
                _state.value = LiveVoiceState.Listening(
                    rmsDb = 0f,
                    partialUserText = "",
                    aecEnabled = aecActive.get()
                )
            }
        }
    }

    private fun onIncomingModelAudioChunk(dataB64: String) {
        if (!shouldStayActive.get()) return
        val decodeStartNs = System.nanoTime()
        val cleanedB64 = GeminiMediaClient.stripDataUrlPrefix(dataB64).replace(Regex("\\s+"), "")
        val pcmBytes = runCatching { Base64.decode(cleanedB64, Base64.DEFAULT) }.getOrNull() ?: return
        if (pcmBytes.isEmpty()) return

        if (!isAssistantSpeaking.getAndSet(true)) {
            onLiveAudioStarted?.invoke()
            _state.value = LiveVoiceState.Speaking(
                partialAssistantText = _liveAssistantTranscript.value
            )
        }

        playbackQueue.trySend(PlaybackEvent.AudioChunk(pcmBytes))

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
        }
    }

    private fun flushSpeakerOnce(reason: String) {
        Log.i(DEBUG_TAG, "speaker flush reason=$reason")
        while (playbackQueue.tryReceive().isSuccess) {
            // discard queued chunks
        }
        synchronized(speakerLock) {
            runCatching {
                audioTrack?.let { track ->
                    track.pause()
                    track.flush()
                    track.play()
                }
            }
        }
    }

    private fun handleSocketDisconnected(code: Int, rawReason: String, throwable: Throwable?) {
        if (!shouldStayActive.get()) return
        val safeReason = GeminiDirectAiRepository.sanitizeKeyFromMessage(rawReason)
        val lower = safeReason.lowercase()

        if (code == 401 || code == 403 || (code == 1008 && ("api key" in lower || "unauthenticated" in lower || "permission" in lower))) {
            failAndStop("আপনার Gemini API Key সঠিক নয় বা অনুমতি নেই (কোড $code)। Settings-এ Key যাচাই করুন।")
            return
        }

        if (!setupCompleted.get() && (code == 1007 || code == 1008 || code == 400 || code == 404)) {
            tryNextModel(safeReason)
            return
        }

        if (throwable is UnknownHostException || throwable is ConnectException || throwable is NoRouteToHostException) {
            _state.value = LiveVoiceState.Reconnecting((reconnectAttempts + 1).coerceAtLeast(1))
        }

        scheduleSeamlessReconnect(delayMs = calculateReconnectDelayMs(), reason = "code=$code $safeReason")
    }

    private fun tryNextModel(reason: String) {
        if (!shouldStayActive.get()) return
        val candidates = getLiveModelCandidates()
        if (modelCandidateIndex + 1 < candidates.size) {
            modelCandidateIndex++
            resumptionHandle = null
            scheduleSeamlessReconnect(delayMs = 150L, reason = "nextModel=${candidates[modelCandidateIndex]}")
            return
        }
        val extra = if (reason.isNotBlank()) " [${reason.take(120)}]" else ""
        failAndStop("আপনার API Key-তে Gemini Live ভয়েস মডেল চালু করা যায়নি$extra। Settings-এ Key যাচাই করুন অথবা সাধারণ ভয়েস মোড ব্যবহার করুন।")
    }

    private fun scheduleSeamlessReconnect(delayMs: Long, reason: String) {
        if (!shouldStayActive.get()) return
        reconnectJob?.cancel()
        reconnectJob = scope.launch {
            reconnectAttempts++
            Log.i(DEBUG_TAG, "scheduling reconnect attempt=$reconnectAttempts delayMs=$delayMs reason=$reason")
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
        minimal: Boolean = false
    ): String {
        val cleanModelId = modelId.trim().removePrefix("models/")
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
        // Zero thinking budget on Gemini 2.5 native audio so replies start instantly like a real call
        if (cleanModelId.lowercase().startsWith("gemini-2.5")) {
            generationConfig.put("thinkingConfig", JSONObject().put("thinkingBudget", 0))
        }

        val resumptionObj = JSONObject()
        if (!handle.isNullOrBlank()) {
            resumptionObj.put("handle", handle)
        }

        val setupObj = JSONObject()
            .put("model", "models/$cleanModelId")
            .put("generationConfig", generationConfig)
            .put(
                "systemInstruction",
                JSONObject().put(
                    "parts",
                    JSONArray().put(
                        JSONObject().put("text", GeminiDirectAiRepository.LIVE_CHAT_SYSTEM_INSTRUCTION)
                    )
                )
            )
            .put("inputAudioTranscription", JSONObject())
            .put("outputAudioTranscription", JSONObject())
            .put("tools", JarvisModelTools.buildGeminiToolsArray())
            .put("sessionResumption", resumptionObj)

        if (!minimal) {
            // Fast server-side turn detection without activityHandling so natural interruption always works
            val autoVad = JSONObject()
                .put("startOfSpeechSensitivity", "START_SENSITIVITY_LOW")
                .put("endOfSpeechSensitivity", "END_SENSITIVITY_HIGH")
                .put("prefixPaddingMs", 80)
                .put("silenceDurationMs", 1000)
            setupObj.put(
                "realtimeInputConfig",
                JSONObject().put("automaticActivityDetection", autoVad)
            )
        }

        return JSONObject().put("setup", setupObj).toString()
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
        for (pcm in buffered) {
            sendPcmChunk(webSocket, pcm)
        }
    }

    internal fun sendPcmChunk(webSocket: WebSocket, pcmBytes: ByteArray) {
        if (firstAudioSentNs.get() == 0L) {
            firstAudioSentNs.compareAndSet(0L, System.nanoTime())
        }
        val b64 = Base64.encodeToString(pcmBytes, Base64.NO_WRAP)
        val payload = """{"realtimeInput":{"audio":{"mimeType":"audio/pcm;rate=$INPUT_SAMPLE_RATE","data":"$b64"}}}"""
        webSocket.send(payload)
    }

    @SuppressLint("MissingPermission")
    private fun startAudioHardware(): Boolean {
        stopAudioHardware()
        playbackQueue = Channel(Channel.UNLIMITED)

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

        runCatching { track.play() }
        runCatching { recorder.startRecording() }

        playbackJob = scope.launch {
            for (event in playbackQueue) {
                if (!shouldStayActive.get()) break
                when (event) {
                    is PlaybackEvent.AudioChunk -> {
                        val pcm = event.pcmBytes
                        var offset = 0
                        while (offset < pcm.size && shouldStayActive.get()) {
                            val len = minOf(OUTPUT_STREAM_SLICE_BYTES, pcm.size - offset)
                            synchronized(speakerLock) {
                                runCatching {
                                    track.write(pcm, offset, len, AudioTrack.WRITE_BLOCKING)
                                }
                            }
                            offset += len
                        }
                    }
                    PlaybackEvent.TurnComplete -> {
                        if (shouldStayActive.get() && playbackQueue.isEmpty) {
                            isAssistantSpeaking.set(false)
                            _liveAssistantTranscript.value = ""
                            _state.value = LiveVoiceState.Listening(
                                rmsDb = 0f,
                                partialUserText = _liveUserTranscript.value,
                                aecEnabled = aecActive.get()
                            )
                        }
                    }
                }
            }
        }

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
        runCatching { playbackQueue.close() }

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

        synchronized(speakerLock) {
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
            val cb = onTurnCompletedCallback
            if (cb != null) {
                scope.launch { cb.invoke(userTxt, assistantTxt) }
            }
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
        val rms = sqrt(sumSq / samples).coerceAtLeast(1.0)
        val db = (20.0 * log10(rms / 32768.0)).toFloat()
        return ((db + 68f) / 4.8f).coerceIn(0f, 12f)
    }

    companion object {
        private const val DEBUG_TAG = "JarvisLiveDebug"
        private const val INPUT_SAMPLE_RATE = 16_000
        private const val OUTPUT_SAMPLE_RATE = 24_000
        private const val INPUT_FRAME_BYTES = 640
        private const val OUTPUT_STREAM_SLICE_BYTES = 1920
        private const val MAX_PRECONNECT_FRAMES = 60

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
