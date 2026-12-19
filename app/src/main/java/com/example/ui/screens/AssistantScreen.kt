package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.AttachFile
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteSweep
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LocalContentColor
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import com.example.agent.BigGameBuildStatus
import com.example.agent.BuiltWebProject
import com.example.agent.GameProjectExtras
import com.example.agent.LearningPermissionGate
import com.example.agent.LearningPermissionStep
import com.example.data.local.ChatMessageEntity
import com.example.data.local.PendingAttachment
import com.example.ui.MediaActionMode
import com.example.ui.components.AttachmentPickerSheet
import com.example.ui.components.ChatAttachmentPreviewBar
import com.example.ui.components.ChatMediaAttachmentCard
import com.example.ui.components.GameActionButtonsRow
import com.example.ui.components.JarvisHudOrb
import com.example.ui.components.MicRationaleDialog
import com.example.ui.theme.JarvisCyan
import com.example.ui.theme.JetBrainsMonoFontFamily
import com.example.ui.theme.jarvisOutlinedTextFieldColors
import com.example.voice.LiveVoiceState
import com.example.voice.TtsStatus
import com.example.voice.VoiceInputState
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun AssistantScreen(
    messages: List<ChatMessageEntity>,
    voiceState: VoiceInputState,
    liveVoiceState: LiveVoiceState,
    liveUserTranscript: String,
    liveAssistantTranscript: String,
    ttsStatus: TtsStatus,
    isGenerating: Boolean,
    generationStatusText: String,
    streamingReplyText: String,
    assistantError: String?,
    hasApiKey: Boolean,
    backgroundVoiceActive: Boolean,
    pendingAttachment: PendingAttachment?,
    mediaActionMode: MediaActionMode,
    onOpenSettings: () -> Unit,
    onStartOrInterruptVoice: () -> Unit,
    onStopVoice: () -> Unit,
    onClearVoiceError: () -> Unit,
    onAttachUri: (Uri) -> Unit,
    onClearAttachment: () -> Unit,
    onSelectMediaMode: (MediaActionMode) -> Unit,
    onSendMessage: (String, MediaActionMode?) -> Unit,
    onSaveMedia: (ChatMessageEntity) -> Unit,
    onShareMedia: (ChatMessageEntity) -> Unit,
    onOpenMedia: (ChatMessageEntity) -> Unit,
    onSpeakMessage: (ChatMessageEntity) -> Unit,
    onStopSpeaking: () -> Unit,
    onClearError: () -> Unit,
    onClearHistory: () -> Unit,
    onOpenLink: (String) -> Unit,
    onShowMessage: (String) -> Unit,
    learningPermissionStep: LearningPermissionStep = LearningPermissionStep.NONE,
    onRespondLearningPermission: (approved: Boolean, fromScreenTap: Boolean) -> Unit = { _, _ -> },
    waitingForMoreSpeech: Boolean = false,
    builtProjects: List<BuiltWebProject> = emptyList(),
    gameExtrasMap: Map<String, GameProjectExtras> = emptyMap(),
    bigGameBuildStatus: BigGameBuildStatus = BigGameBuildStatus(),
    onPlayBuiltGame: (BuiltWebProject) -> Unit = {},
    onDownloadBuiltGame: (String) -> Unit = {},
    onBuildOrInstallGameApk: (BuiltWebProject) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val clipboard = LocalClipboardManager.current
    val listState = rememberLazyListState()

    var inputValue by remember { mutableStateOf(TextFieldValue("")) }
    var showMicRationale by remember { mutableStateOf(false) }
    var showClearDialog by remember { mutableStateOf(false) }
    var showAttachmentSheet by remember { mutableStateOf(false) }

    val visualMediaLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia()
    ) { uri ->
        uri?.let(onAttachUri)
    }

    val documentPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        uri?.let(onAttachUri)
    }

    val notifPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) {
        onStartOrInterruptVoice()
    }

    fun startVoiceWithNotificationPermIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            onStartOrInterruptVoice()
        }
    }

    val micPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) {
            startVoiceWithNotificationPermIfNeeded()
        } else {
            onShowMessage("মাইক্রোফোন অনুমতি দেওয়া হয়নি। নিচে বাংলায় টাইপ করে কথা বলতে পারেন।")
        }
    }

    val isAnyMicListening = voiceState is VoiceInputState.Listening ||
        liveVoiceState is LiveVoiceState.Listening ||
        liveVoiceState is LiveVoiceState.Connecting ||
        liveVoiceState is LiveVoiceState.Reconnecting
    val isAnyAssistantSpeaking = ttsStatus is TtsStatus.Speaking ||
        liveVoiceState is LiveVoiceState.Speaking

    fun handleOrbOrMicClick() {
        when {
            // If Jarvis is speaking or generating, tapping interrupts immediately (barge-in) and keeps listening!
            isAnyAssistantSpeaking || isGenerating || voiceState is VoiceInputState.PausedForReply -> {
                val hasPermission = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasPermission) {
                    onStartOrInterruptVoice()
                } else {
                    onStopSpeaking()
                    showMicRationale = true
                }
            }
            // If mic/live session is listening or connecting while idle, tapping stops the session
            isAnyMicListening -> onStopVoice()
            else -> {
                val hasPermission = ContextCompat.checkSelfPermission(
                    context,
                    Manifest.permission.RECORD_AUDIO
                ) == PackageManager.PERMISSION_GRANTED
                if (hasPermission) {
                    startVoiceWithNotificationPermIfNeeded()
                } else {
                    showMicRationale = true
                }
            }
        }
    }

    val partialClassicSpeech = (voiceState as? VoiceInputState.Listening)?.partialText.orEmpty()
    val activeLiveUserText = liveUserTranscript.ifBlank { partialClassicSpeech }
    val liveTextToShow = liveAssistantTranscript.ifBlank { streamingReplyText }
    val extraListItems = (if (activeLiveUserText.isNotBlank()) 1 else 0) +
        (if (liveTextToShow.isNotBlank() || isGenerating) 1 else 0)

    LaunchedEffect(
        messages.size,
        extraListItems,
        streamingReplyText.length,
        liveUserTranscript.length,
        liveAssistantTranscript.length,
        isGenerating
    ) {
        val totalItems = messages.size + extraListItems
        if (totalItems > 0) {
            listState.animateScrollToItem((totalItems - 1).coerceAtLeast(0))
        }
    }

    if (showMicRationale) {
        MicRationaleDialog(
            onConfirm = {
                showMicRationale = false
                micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
            },
            onDismiss = { showMicRationale = false }
        )
    }

    if (showClearDialog) {
        AlertDialog(
            onDismissRequest = { showClearDialog = false },
            title = { Text("ইতিহাস মুছে ফেলবেন?") },
            text = { Text("সংরক্ষিত সব বাংলা কথোপকথন স্থায়ীভাবে মুছে যাবে।") },
            confirmButton = {
                Button(onClick = {
                    showClearDialog = false
                    onClearHistory()
                }) {
                    Text("মুছুন")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showClearDialog = false }) {
                    Text("বাতিল")
                }
            }
        )
    }

    if (showAttachmentSheet) {
        AttachmentPickerSheet(
            onDismiss = { showAttachmentSheet = false },
            onPickImage = {
                visualMediaLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                )
            },
            onPickVideo = {
                visualMediaLauncher.launch(
                    PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.VideoOnly)
                )
            },
            onPickAudio = {
                documentPickerLauncher.launch(arrayOf("audio/*"))
            },
            onPickAnyFile = {
                documentPickerLauncher.launch(arrayOf("*/*"))
            },
            onSelectVideoGenMode = {
                onClearAttachment()
                onSelectMediaMode(MediaActionMode.CREATE_VIDEO)
            },
            onSelectImageGenMode = {
                onClearAttachment()
                onSelectMediaMode(MediaActionMode.CREATE_IMAGE)
            }
        )
    }

    val gridColor = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.25f)

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .drawBehind {
                val step = 48.dp.toPx()
                var x = 0f
                while (x < size.width) {
                    drawLine(gridColor, Offset(x, 0f), Offset(x, size.height), strokeWidth = 1f)
                    x += step
                }
                var y = 0f
                while (y < size.height) {
                    drawLine(gridColor, Offset(0f, y), Offset(size.width, y), strokeWidth = 1f)
                    y += step
                }
            },
        contentAlignment = Alignment.TopCenter
    ) {
        val isCompactHeight = maxHeight < 640.dp
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 840.dp)
                .padding(horizontal = 16.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 8.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "J.A.R.V.I.S // বাংলা ভয়েস কোর",
                        style = MaterialTheme.typography.titleLarge,
                        color = MaterialTheme.colorScheme.primary
                    )
                    val ttsLabel = when (ttsStatus) {
                        is TtsStatus.Ready -> "TTS: ${ttsStatus.localeLabel}"
                        is TtsStatus.Speaking -> "TTS: সক্রিয় (ট্যাপ করলে থামবে)"
                        is TtsStatus.Initializing -> "TTS: চালু হচ্ছে..."
                        is TtsStatus.Error -> "TTS: ত্রুটি"
                    }
                    Text(
                        text = ttsLabel,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                IconButton(
                    onClick = { showClearDialog = true },
                    enabled = messages.isNotEmpty(),
                    modifier = Modifier.testTag("clear_chat_button")
                ) {
                    Icon(
                        imageVector = Icons.Rounded.DeleteSweep,
                        contentDescription = "কথোপকথনের ইতিহাস মুছুন",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (!hasApiKey) {
                Surface(
                    onClick = onOpenSettings,
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .testTag("missing_api_key_notice")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Key,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Settings-এ API Key দিন",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            val ttsWarning = (ttsStatus as? TtsStatus.Ready)?.warningMessage
            val activeError = assistantError
                ?: (liveVoiceState as? LiveVoiceState.Error)?.message
                ?: (voiceState as? VoiceInputState.Error)?.message
                ?: (ttsStatus as? TtsStatus.Error)?.message
                ?: ttsWarning

            AnimatedVisibility(visible = activeError != null) {
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .testTag("chat_error_banner")
                ) {
                    Row(
                        modifier = Modifier.padding(start = 12.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.ErrorOutline,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.size(18.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = activeError.orEmpty(),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onErrorContainer,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = {
                                onClearError()
                                onClearVoiceError()
                            }
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Close,
                                contentDescription = "সতর্কতা বন্ধ করুন",
                                tint = MaterialTheme.colorScheme.onErrorContainer,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }
            }

            AnimatedVisibility(visible = backgroundVoiceActive) {
                Surface(
                    color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 6.dp)
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Mic,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Background voice active — keeps guiding in other apps",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(
                            onClick = onStopVoice,
                            modifier = Modifier.testTag("stop_background_voice_button")
                        ) {
                            Text("Stop")
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = if (isCompactHeight) 4.dp else 8.dp),
                contentAlignment = Alignment.Center
            ) {
                JarvisHudOrb(
                    voiceState = voiceState,
                    liveVoiceState = liveVoiceState,
                    ttsStatus = ttsStatus,
                    isGenerating = isGenerating,
                    compact = isCompactHeight,
                    waitingForMoreSpeech = waitingForMoreSpeech,
                    onOrbClick = ::handleOrbOrMicClick,
                    modifier = if (isCompactHeight) Modifier.fillMaxWidth() else Modifier
                )
            }

            AnimatedVisibility(visible = waitingForMoreSpeech) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(bottom = 4.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.72f),
                        shape = RoundedCornerShape(999.dp),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.4f)),
                        modifier = Modifier.testTag("waiting_more_speech_hint")
                    ) {
                        Text(
                            text = "শুনছি...",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                if (messages.isEmpty() &&
                    streamingReplyText.isBlank() &&
                    activeLiveUserText.isBlank() &&
                    liveAssistantTranscript.isBlank() &&
                    !isGenerating
                ) {
                    EmptyAssistantView(onQuickPrompt = { prompt -> onSendMessage(prompt, null) })
                } else {
                    LazyColumn(
                        state = listState,
                        contentPadding = PaddingValues(vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("chat_message_list")
                    ) {
                        items(messages, key = { it.id }) { msg ->
                            ChatMessageBubble(
                                message = msg,
                                isSpeakingThis = ttsStatus is TtsStatus.Speaking &&
                                    ttsStatus.utteranceId == "msg_${msg.id}",
                                onSpeak = { onSpeakMessage(msg) },
                                onStopSpeak = onStopSpeaking,
                                onOpenLink = onOpenLink,
                                onSaveMedia = onSaveMedia,
                                onShareMedia = onShareMedia,
                                onOpenMedia = onOpenMedia,
                                onCopyCode = { code ->
                                    clipboard.setText(AnnotatedString(code))
                                    onShowMessage("কোটলিন কোড কপি হয়েছে।")
                                },
                                builtProjects = builtProjects,
                                gameExtrasMap = gameExtrasMap,
                                onPlayBuiltGame = onPlayBuiltGame,
                                onDownloadBuiltGame = onDownloadBuiltGame,
                                onBuildOrInstallGameApk = onBuildOrInstallGameApk
                            )
                        }

                        if (activeLiveUserText.isNotBlank()) {
                            item(key = "live_user_bubble") {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.End
                                ) {
                                    Card(
                                        colors = CardDefaults.cardColors(
                                            containerColor = MaterialTheme.colorScheme.secondaryContainer
                                        ),
                                        shape = RoundedCornerShape(18.dp, 18.dp, 4.dp, 18.dp),
                                        modifier = Modifier.widthIn(max = 560.dp)
                                    ) {
                                        Column(modifier = Modifier.padding(14.dp)) {
                                            Text(
                                                text = "আপনি • লাইভ",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = MaterialTheme.colorScheme.onSecondaryContainer
                                            )
                                            Spacer(modifier = Modifier.height(4.dp))
                                            Text(
                                                text = activeLiveUserText,
                                                style = MaterialTheme.typography.bodyMedium,
                                                color = MaterialTheme.colorScheme.onSecondaryContainer
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (liveTextToShow.isNotBlank()) {
                            item(key = "streaming_bubble") {
                                Card(
                                    colors = CardDefaults.cardColors(
                                        containerColor = MaterialTheme.colorScheme.surfaceContainer
                                    ),
                                    border = BorderStroke(1.dp, JarvisCyan.copy(alpha = 0.55f)),
                                    shape = RoundedCornerShape(
                                        topStart = 18.dp,
                                        topEnd = 18.dp,
                                        bottomStart = 4.dp,
                                        bottomEnd = 18.dp
                                    ),
                                    modifier = Modifier
                                        .widthIn(max = 560.dp)
                                        .testTag("streaming_reply_bubble")
                                ) {
                                    Column(modifier = Modifier.padding(14.dp)) {
                                        Row(
                                            verticalAlignment = Alignment.CenterVertically,
                                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                                        ) {
                                            Text(
                                                text = "J.A.R.V.I.S • লাইভ উত্তর",
                                                style = MaterialTheme.typography.labelMedium,
                                                color = JarvisCyan
                                            )
                                            if (isGenerating) {
                                                CircularProgressIndicator(
                                                    modifier = Modifier.size(12.dp),
                                                    strokeWidth = 1.5.dp,
                                                    color = JarvisCyan
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = liveTextToShow,
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = MaterialTheme.colorScheme.onSurface
                                        )
                                    }
                                }
                            }
                        } else if (isGenerating) {
                            item(key = "loading_indicator") {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    modifier = Modifier
                                        .padding(vertical = 6.dp)
                                        .testTag("chat_loading_indicator")
                                ) {
                                    CircularProgressIndicator(
                                        modifier = Modifier.size(20.dp),
                                        strokeWidth = 2.dp
                                    )
                                    Text(
                                        text = generationStatusText.ifBlank { "জার্ভিস Gemini থেকে উত্তর আনছে..." },
                                        style = MaterialTheme.typography.bodySmall,
                                        color = JarvisCyan
                                    )
                                }
                            }
                        }
                    }
                }
            }

            AnimatedVisibility(visible = learningPermissionStep != LearningPermissionStep.NONE) {
                val stepTitle = when (learningPermissionStep) {
                    LearningPermissionStep.AWAITING_FIRST_YES -> "Browser Learning Permission (1/3)"
                    LearningPermissionStep.AWAITING_SECOND_YES -> "Confirm Permission (2/3)"
                    LearningPermissionStep.AWAITING_SCREEN_TAP -> "Tap Screen to Open Browser (3/3)"
                    LearningPermissionStep.NONE -> ""
                }
                val stepMessage = when (learningPermissionStep) {
                    LearningPermissionStep.AWAITING_FIRST_YES -> LearningPermissionGate.FIRST_PERMISSION_PROMPT
                    LearningPermissionStep.AWAITING_SECOND_YES -> LearningPermissionGate.SECOND_PERMISSION_PROMPT
                    LearningPermissionStep.AWAITING_SCREEN_TAP -> LearningPermissionGate.TAP_SCREEN_PROMPT
                    LearningPermissionStep.NONE -> ""
                }
                val actionLabel = when (learningPermissionStep) {
                    LearningPermissionStep.AWAITING_FIRST_YES -> "Yes, Continue"
                    LearningPermissionStep.AWAITING_SECOND_YES -> "Confirm Yes"
                    LearningPermissionStep.AWAITING_SCREEN_TAP -> "Tap to Open Browser"
                    LearningPermissionStep.NONE -> "Yes"
                }
                val isTapStep = learningPermissionStep == LearningPermissionStep.AWAITING_SCREEN_TAP
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.6f)),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 6.dp)
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stepTitle,
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.primary
                        )
                        Text(
                            text = stepMessage,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            OutlinedButton(
                                onClick = { onRespondLearningPermission(false, true) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("assistant_learning_no_button")
                            ) {
                                Text("No / Cancel")
                            }
                            Button(
                                onClick = { onRespondLearningPermission(true, isTapStep) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("assistant_learning_yes_button")
                            ) {
                                Text(actionLabel)
                            }
                        }
                    }
                }
            }

            AnimatedVisibility(visible = bigGameBuildStatus.isActive && bigGameBuildStatus.message.isNotBlank()) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 4.dp)
                        .testTag("assistant_big_game_progress")
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                        Text(
                            text = bigGameBuildStatus.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSecondaryContainer
                        )
                    }
                }
            }

            ChatAttachmentPreviewBar(
                pendingAttachment = pendingAttachment,
                mediaActionMode = mediaActionMode,
                onClearAttachment = onClearAttachment,
                onSelectMode = onSelectMediaMode,
                onQuickRunEdit = { prompt, mode ->
                    if (!isGenerating) {
                        onSendMessage(prompt, mode)
                        inputValue = TextFieldValue("")
                    }
                }
            )

            val canSend = (inputValue.text.isNotBlank() || pendingAttachment != null) && !isGenerating

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp, bottom = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Surface(
                    onClick = { showAttachmentSheet = true },
                    enabled = !isGenerating,
                    shape = RoundedCornerShape(16.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.testTag("attach_media_button")
                ) {
                    Box(
                        modifier = Modifier.padding(12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.AttachFile,
                            contentDescription = "ছবি, ভিডিও, অডিও বা ফাইল যুক্ত করুন",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }

                CompositionLocalProvider(LocalContentColor provides MaterialTheme.colorScheme.onSurface) {
                    OutlinedTextField(
                        value = inputValue,
                        onValueChange = { updated ->
                            // Strip pasted rich-text color spans so pasted text never renders black on dark backgrounds
                            inputValue = updated.copy(annotatedString = AnnotatedString(updated.text))
                        },
                        placeholder = {
                            Text(
                                text = when {
                                    pendingAttachment?.kind == "image" -> "ছবি এডিট বা প্রশ্ন লিখুন..."
                                    pendingAttachment != null -> "এই ফাইল সম্পর্কে প্রশ্ন লিখুন..."
                                    mediaActionMode == MediaActionMode.CREATE_VIDEO -> "কী ভিডিও বানাতে চান লিখুন..."
                                    mediaActionMode == MediaActionMode.CREATE_IMAGE -> "কী ছবি আঁকতে চান লিখুন..."
                                    else -> "বাংলা বা ইংরেজিতে লিখুন..."
                                },
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        },
                        textStyle = MaterialTheme.typography.bodyLarge.copy(
                            color = MaterialTheme.colorScheme.onSurface
                        ),
                        colors = jarvisOutlinedTextFieldColors(),
                        singleLine = false,
                        maxLines = 4,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                        keyboardActions = KeyboardActions(
                            onSend = {
                                if (canSend) {
                                    onSendMessage(inputValue.text.trim(), null)
                                    inputValue = TextFieldValue("")
                                }
                            }
                        ),
                        shape = RoundedCornerShape(18.dp),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("bangla_prompt_input")
                    )
                }

                Surface(
                    onClick = ::handleOrbOrMicClick,
                    shape = RoundedCornerShape(16.dp),
                    color = if (isAnyMicListening) {
                        MaterialTheme.colorScheme.errorContainer
                    } else {
                        MaterialTheme.colorScheme.primaryContainer
                    },
                    modifier = Modifier.testTag("mic_input_button")
                ) {
                    Box(
                        modifier = Modifier.padding(12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = if (isAnyMicListening) {
                                Icons.Rounded.Stop
                            } else {
                                Icons.Rounded.Mic
                            },
                            contentDescription = "বাংলা ভয়েস ইনপুট",
                            tint = if (isAnyMicListening) {
                                MaterialTheme.colorScheme.onErrorContainer
                            } else {
                                MaterialTheme.colorScheme.onPrimaryContainer
                            },
                            modifier = Modifier.size(22.dp)
                        )
                    }
                }

                Surface(
                    onClick = {
                        if (canSend) {
                            val messageText = inputValue.text.trim()
                            onSendMessage(messageText, null)
                            inputValue = TextFieldValue("")
                        }
                    },
                    enabled = canSend,
                    shape = RoundedCornerShape(16.dp),
                    color = if (canSend) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.surfaceContainerHighest
                    },
                    modifier = Modifier.testTag("send_prompt_button")
                ) {
                    Box(
                        modifier = Modifier.padding(12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isGenerating) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(22.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        } else {
                            Icon(
                                imageVector = Icons.AutoMirrored.Rounded.Send,
                                contentDescription = "বার্তা পাঠান",
                                tint = if (canSend) {
                                    MaterialTheme.colorScheme.onPrimary
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.size(22.dp)
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun EmptyAssistantView(onQuickPrompt: (String) -> Unit) {
    val starters = listOf(
        "আজকের আবহাওয়া ও কোডিং টিপস বলো",
        "কোটলিন করুটিন সহজ বাংলায় বোঝাও",
        "জেটপ্যাক কম্পোজ স্টেট কীভাবে কাজ করে?"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(vertical = 12.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Icon(
            imageVector = Icons.Rounded.AutoAwesome,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier.size(34.dp)
        )
        Spacer(modifier = Modifier.height(8.dp))
        Text(
            text = "বাংলায় ভয়েস বা টেক্সট দিয়ে শুরু করুন",
            style = MaterialTheme.typography.titleMedium
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = "সব কথোপকথন লোকাল ডাটাবেজে সংরক্ষিত থাকে।",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(modifier = Modifier.height(14.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            starters.forEach { prompt ->
                AssistChip(
                    onClick = { onQuickPrompt(prompt) },
                    label = { Text(prompt, style = MaterialTheme.typography.bodySmall) }
                )
            }
        }
    }
}

@Composable
private fun ChatMessageBubble(
    message: ChatMessageEntity,
    isSpeakingThis: Boolean,
    onSpeak: () -> Unit,
    onStopSpeak: () -> Unit,
    onOpenLink: (String) -> Unit,
    onSaveMedia: (ChatMessageEntity) -> Unit,
    onShareMedia: (ChatMessageEntity) -> Unit,
    onOpenMedia: (ChatMessageEntity) -> Unit,
    onCopyCode: (String) -> Unit,
    builtProjects: List<BuiltWebProject> = emptyList(),
    gameExtrasMap: Map<String, GameProjectExtras> = emptyMap(),
    onPlayBuiltGame: (BuiltWebProject) -> Unit = {},
    onDownloadBuiltGame: (String) -> Unit = {},
    onBuildOrInstallGameApk: (BuiltWebProject) -> Unit = {}
) {
    val isUser = message.role == "user"
    val formattedTime = remember(message.timestamp) { formatChatTimestamp(message.timestamp) }
    val bubbleTag = if (isUser) "chat_bubble_user_${message.id}" else "chat_bubble_assistant_${message.id}"
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start
    ) {
        Card(
            colors = CardDefaults.cardColors(
                containerColor = if (isUser) {
                    MaterialTheme.colorScheme.secondaryContainer
                } else {
                    MaterialTheme.colorScheme.surfaceContainer
                }
            ),
            border = if (isUser) null else BorderStroke(
                1.dp,
                MaterialTheme.colorScheme.primary.copy(alpha = 0.28f)
            ),
            shape = RoundedCornerShape(
                topStart = 18.dp,
                topEnd = 18.dp,
                bottomStart = if (isUser) 18.dp else 4.dp,
                bottomEnd = if (isUser) 4.dp else 18.dp
            ),
            modifier = Modifier
                .widthIn(max = 560.dp)
                .testTag(bubbleTag)
        ) {
            Column(modifier = Modifier.padding(14.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = if (isUser) "আপনি" else "J.A.R.V.I.S",
                            style = MaterialTheme.typography.labelMedium,
                            color = if (isUser) {
                                MaterialTheme.colorScheme.onSecondaryContainer
                            } else {
                                MaterialTheme.colorScheme.primary
                            }
                        )
                        if (formattedTime.isNotBlank()) {
                            Text(
                                text = formattedTime,
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isUser) {
                                    MaterialTheme.colorScheme.onSecondaryContainer.copy(alpha = 0.72f)
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                                modifier = Modifier.testTag("chat_timestamp_${message.id}")
                            )
                        }
                    }

                    if (!isUser) {
                        IconButton(
                            onClick = { if (isSpeakingThis) onStopSpeak() else onSpeak() },
                            modifier = Modifier.testTag("tts_replay_button_${message.id}")
                        ) {
                            Icon(
                                imageVector = if (isSpeakingThis) {
                                    Icons.Rounded.Stop
                                } else {
                                    Icons.AutoMirrored.Rounded.VolumeUp
                                },
                                contentDescription = if (isSpeakingThis) "পড়া থামান" else "বাংলায় শুনুন",
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }

                if (!message.attachmentPath.isNullOrBlank()) {
                    ChatMediaAttachmentCard(
                        message = message,
                        onSaveMedia = onSaveMedia,
                        onShareMedia = onShareMedia,
                        onOpenMedia = onOpenMedia
                    )
                }

                Text(
                    text = message.text,
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (isUser) {
                        MaterialTheme.colorScheme.onSecondaryContainer
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    }
                )

                val detectedUrl = remember(message.text) {
                    Regex("https?://[^\\s\\)\\]]+").find(message.text)?.value
                }
                val matchedGame = remember(message.text, builtProjects) {
                    builtProjects.firstOrNull { proj ->
                        message.text.contains(proj.url) || message.text.contains("/${proj.slug}/")
                    }
                }
                if (!isUser && matchedGame != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    GameActionButtonsRow(
                        project = matchedGame,
                        extras = gameExtrasMap[matchedGame.slug],
                        onPlay = { onPlayBuiltGame(matchedGame) },
                        onDownload = onDownloadBuiltGame,
                        onBuildOrInstallApk = { onBuildOrInstallGameApk(matchedGame) }
                    )
                } else if (!isUser && detectedUrl != null) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Button(
                        onClick = { onOpenLink(detectedUrl) },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("ব্রাউজারে ওপেন করুন / Open Link")
                    }
                }

                if (!message.codeSnippet.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(10.dp))
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        shape = MaterialTheme.shapes.small,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                    ) {
                        Column(modifier = Modifier.padding(10.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "KOTLIN",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                                IconButton(
                                    onClick = { onCopyCode(message.codeSnippet) }
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ContentCopy,
                                        contentDescription = "কোড কপি করুন",
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                            Text(
                                text = message.codeSnippet,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    fontFamily = JetBrainsMonoFontFamily
                                ),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }

                if (message.referencedNoteTitles.isNotBlank()) {
                    Spacer(modifier = Modifier.height(8.dp))
                    Text(
                        text = "সংরক্ষিত নোট: ${message.referencedNoteTitles}",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.tertiary
                    )
                }
            }
        }
    }
}

private fun formatChatTimestamp(timestampMs: Long): String {
    if (timestampMs <= 0L) return ""
    return runCatching {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(timestampMs))
    }.getOrDefault("")
}
