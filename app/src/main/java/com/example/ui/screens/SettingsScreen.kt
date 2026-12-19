package com.example.ui.screens

import android.content.Intent
import android.speech.tts.TextToSpeech
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteForever
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Key
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.example.data.local.UserSettings
import com.example.ui.ApiKeyVerificationState
import com.example.ui.theme.JarvisAmber
import com.example.ui.theme.JarvisEmerald
import com.example.voice.TtsStatus
import kotlin.math.roundToInt

@Composable
fun SettingsScreen(
    settings: UserSettings,
    ttsStatus: TtsStatus,
    isSpeechRecognizerAvailable: Boolean,
    hasApiKey: Boolean,
    apiKeyVerification: ApiKeyVerificationState,
    onSaveApiKey: (String) -> Boolean,
    onVerifyApiKey: () -> Unit,
    onClearApiKey: () -> Unit,
    onToggleDarkHud: (Boolean) -> Unit,
    onToggleAutoSpeak: (Boolean) -> Unit,
    onToggleContinuousVoice: (Boolean) -> Unit,
    onToggleLiveVoice: (Boolean) -> Unit,
    onSpeechRateChange: (Float) -> Unit,
    onVoiceSensitivityChange: (Float) -> Unit = {},
    onTogglePatientListening: (Boolean) -> Unit = {},
    onToggleAskOnline: (Boolean) -> Unit,
    onToggleAskExternal: (Boolean) -> Unit,
    onClearChatHistory: () -> Unit,
    onClearKnowledgeVault: () -> Unit,
    onGamesGitHubRepoChange: (String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var apiKeyInput by remember { mutableStateOf("") }
    var showApiKeyText by remember { mutableStateOf(false) }
    var showTtsInstallPrompt by remember { mutableStateOf(false) }
    var showClearNotesDialog by remember { mutableStateOf(false) }

    if (showTtsInstallPrompt) {
        AlertDialog(
            onDismissRequest = { showTtsInstallPrompt = false },
            title = { Text("বাহ্যিক সিস্টেম সেটিংস খুলবেন?") },
            text = { Text("বাংলা ভয়েস ডেটা ইনস্টল বা আপডেট করতে অ্যান্ড্রয়েডের TTS সেটিংস অ্যাপ খুলতে চান?") },
            confirmButton = {
                Button(onClick = {
                    showTtsInstallPrompt = false
                    val intent = Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    runCatching { context.startActivity(intent) }
                }) {
                    Text("খুলুন")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showTtsInstallPrompt = false }) {
                    Text("বাতিল")
                }
            }
        )
    }

    if (showClearNotesDialog) {
        AlertDialog(
            onDismissRequest = { showClearNotesDialog = false },
            title = { Text("সব নলেজ নোট মুছবেন?") },
            text = { Text("লোকাল ভল্টে সংরক্ষিত সব লার্নিং নোট এবং কোড স্নিপেট স্থায়ীভাবে মুছে যাবে।") },
            confirmButton = {
                Button(
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                    onClick = {
                        showClearNotesDialog = false
                        onClearKnowledgeVault()
                    }
                ) {
                    Text("সব মুছুন")
                }
            },
            dismissButton = {
                OutlinedButton(onClick = { showClearNotesDialog = false }) {
                    Text("বাতিল")
                }
            }
        )
    }

    Box(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 840.dp)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Text(
                text = "সিস্টেম ও ভয়েস সেটিংস",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.primary
            )

            // Gemini API Key Card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(
                    1.dp,
                    if (hasApiKey) JarvisEmerald.copy(alpha = 0.55f) else MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)
                ),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Key,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "Gemini API Key",
                                style = MaterialTheme.typography.titleMedium
                            )
                        }

                        Surface(
                            color = if (hasApiKey) {
                                JarvisEmerald.copy(alpha = 0.18f)
                            } else {
                                JarvisAmber.copy(alpha = 0.18f)
                            },
                            shape = MaterialTheme.shapes.extraSmall
                        ) {
                            Text(
                                text = if (hasApiKey) "সংরক্ষিত" else "সেভ করা নেই",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (hasApiKey) JarvisEmerald else JarvisAmber,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Text(
                        text = "আপনার বিনামূল্যের Google AI Studio API Key এখানে পেস্ট করুন। Save চাপলে Key-টি এনক্রিপ্টেড হয়ে সংরক্ষিত হবে এবং সরাসরি Gemini সার্ভারে যাচাই করা হবে।",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OutlinedTextField(
                        value = apiKeyInput,
                        onValueChange = { apiKeyInput = it },
                        label = { Text("Gemini API Key") },
                        placeholder = {
                            Text(
                                if (hasApiKey) "নতুন Key পরিবর্তন করতে এখানে পেস্ট করুন" else "আপনার Gemini API Key পেস্ট করুন"
                            )
                        },
                        singleLine = true,
                        visualTransformation = if (showApiKeyText) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(onClick = { showApiKeyText = !showApiKeyText }) {
                                Icon(
                                    imageVector = if (showApiKeyText) {
                                        Icons.Rounded.VisibilityOff
                                    } else {
                                        Icons.Rounded.Visibility
                                    },
                                    contentDescription = if (showApiKeyText) "Key লুকান" else "Key দেখুন"
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("gemini_api_key_input")
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                if (onSaveApiKey(apiKeyInput)) {
                                    apiKeyInput = ""
                                    showApiKeyText = false
                                }
                            },
                            enabled = apiKeyInput.isNotBlank() && apiKeyVerification !is ApiKeyVerificationState.Verifying,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("save_api_key_button")
                        ) {
                            Text("Save")
                        }

                        if (hasApiKey) {
                            OutlinedButton(
                                onClick = onVerifyApiKey,
                                enabled = apiKeyVerification !is ApiKeyVerificationState.Verifying,
                                modifier = Modifier.testTag("verify_api_key_button")
                            ) {
                                Text("যাচাই করুন")
                            }

                            OutlinedButton(
                                onClick = {
                                    apiKeyInput = ""
                                    onClearApiKey()
                                },
                                modifier = Modifier.testTag("clear_api_key_button")
                            ) {
                                Text("মুছুন")
                            }
                        }
                    }

                    // Live Verification Feedback (never swallows errors!)
                    when (apiKeyVerification) {
                        ApiKeyVerificationState.Idle -> {
                            if (settings.verifiedModelId.isNotBlank() && hasApiKey) {
                                val liveTag = if (settings.verifiedLiveModelId.isNotBlank()) {
                                    " | Live ভয়েস: ${settings.verifiedLiveModelId}"
                                } else {
                                    ""
                                }
                                Text(
                                    text = "সক্রিয় ফ্রি মডেল: ${settings.verifiedModelId}$liveTag",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = JarvisEmerald
                                )
                            }
                        }
                        ApiKeyVerificationState.Verifying -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp
                                )
                                Text(
                                    text = "Gemini API Key এবং ফ্রি মডেল যাচাই করা হচ্ছে...",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        is ApiKeyVerificationState.Success -> {
                            Surface(
                                color = JarvisEmerald.copy(alpha = 0.14f),
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.CheckCircle,
                                        contentDescription = null,
                                        tint = JarvisEmerald,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = apiKeyVerification.message,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                        is ApiKeyVerificationState.Error -> {
                            Surface(
                                color = MaterialTheme.colorScheme.errorContainer,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.fillMaxWidth()
                            ) {
                                Row(
                                    modifier = Modifier.padding(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.ErrorOutline,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.onErrorContainer,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Text(
                                        text = apiKeyVerification.message,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                            }
                        }
                    }

                    Text(
                        text = "মডেল নীতি: শুধুমাত্র আপনার Key-তে থাকা বিনামূল্যের Gemini Flash মডেল স্বয়ংক্রিয়ভাবে নির্বাচিত হয়।",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            // Voice & TTS Card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.GraphicEq, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text("বাংলা ভয়েস ও TTS", style = MaterialTheme.typography.titleMedium)
                    }

                    Text(
                        text = "ভয়েস ইনপুট সার্ভিস: ${if (isSpeechRecognizerAvailable) "উপলব্ধ (bn-BD)" else "পাওয়া যায়নি"}",
                        style = MaterialTheme.typography.bodySmall
                    )
                    val ttsSummary = when (ttsStatus) {
                        is TtsStatus.Ready -> "বাংলা TTS: ${ttsStatus.localeLabel} (${if (ttsStatus.isBanglaSupported) "সাপোর্টেড" else "ভয়েস ডেটা অনুপস্থিত"})"
                        is TtsStatus.Speaking -> "বাংলা TTS: এখন বলছে"
                        is TtsStatus.Initializing -> "বাংলা TTS: চালু হচ্ছে..."
                        is TtsStatus.Error -> "বাংলা TTS ত্রুটি: ${ttsStatus.message}"
                    }
                    Text(text = ttsSummary, style = MaterialTheme.typography.bodySmall)

                    SettingSwitchRow(
                        title = "Gemini Live সরাসরি অডিও মোড (বন্ধ থাকলে ফাস্ট স্ট্রিমিং STT + প্রথম বাক্যেই TTS চালু থাকবে)",
                        checked = settings.liveVoiceMode,
                        onCheckedChange = onToggleLiveVoice
                    )

                    SettingSwitchRow(
                        title = "চলমান হ্যান্ডস-ফ্রি মাইক (নিজে Stop না করা পর্যন্ত ব্যাকগ্রাউন্ডে চলবে)",
                        checked = settings.continuousVoiceMode,
                        onCheckedChange = onToggleContinuousVoice
                    )

                    SettingSwitchRow(
                        title = "উত্তর আসার সাথে সাথে বাংলায় পড়ে শোনান",
                        checked = settings.autoSpeakReplies,
                        onCheckedChange = onToggleAutoSpeak
                    )

                    SettingSwitchRow(
                        title = "ধৈর্য ধরে শোনা (অসমাপ্ত বাক্য শেষ করার জন্য ২.৫ সেকেন্ড অপেক্ষা করবে)",
                        checked = settings.patientListeningEnabled,
                        onCheckedChange = onTogglePatientListening
                    )

                    Column {
                        val speedLabel = ((settings.speechRate * 10).roundToInt() / 10.0)
                        Text(
                            text = "কথা বলার গতি: ${speedLabel}x",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Slider(
                            value = settings.speechRate,
                            onValueChange = onSpeechRateChange,
                            valueRange = 0.6f..1.5f
                        )
                    }

                    Column {
                        val sensPercent = (settings.voiceSensitivity * 100f).roundToInt()
                        val sensLabel = when {
                            settings.voiceSensitivity >= 0.8f -> "Very High — hears whispers"
                            settings.voiceSensitivity >= 0.6f -> "High — soft speech"
                            settings.voiceSensitivity >= 0.4f -> "Balanced"
                            else -> "Standard"
                        }
                        Text(
                            text = "মাইক্রোফোন সেন্সিটিভিটি / Voice Sensitivity: $sensPercent% ($sensLabel)",
                            style = MaterialTheme.typography.bodyMedium
                        )
                        Slider(
                            value = settings.voiceSensitivity,
                            onValueChange = onVoiceSensitivityChange,
                            valueRange = 0.1f..1.0f,
                            modifier = Modifier.testTag("voice_sensitivity_slider")
                        )
                    }

                    OutlinedButton(
                        onClick = { showTtsInstallPrompt = true },
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("সিস্টেম বাংলা TTS ভয়েস প্যাক সেটিংস")
                    }
                }
            }

            // Games APK GitHub Repository Card (uses existing saved GitHub token)
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                var gamesRepoInput by remember(settings.gamesGitHubRepo) {
                    mutableStateOf(settings.gamesGitHubRepo)
                }
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text("Games APK GitHub Repository", style = MaterialTheme.typography.titleMedium)
                    Text(
                        text = "বড় বা ছোট গেম থেকে ইনস্টলযোগ্য APK বানানোর জন্য আলাদা GitHub repo নাম দিন (যেমন: jarvis-games বা username/jarvis-games)। আগে সেভ করা GitHub টোকেনই ব্যবহৃত হবে।",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    OutlinedTextField(
                        value = gamesRepoInput,
                        onValueChange = { gamesRepoInput = it },
                        label = { Text("Games Repo (e.g. jarvis-games)") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("settings_games_github_repo_input")
                    )
                    Button(
                        onClick = { onGamesGitHubRepoChange(gamesRepoInput.trim()) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("settings_games_github_repo_save")
                    ) {
                        Text("Save Games Repository")
                    }
                }
            }

            // Permissions & Privacy Card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.Security, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text("অনুমতি ও ইন্টারফেস", style = MaterialTheme.typography.titleMedium)
                    }

                    SettingSwitchRow(
                        title = "অনলাইন ডকস সার্চের আগে অনুমতি চাইবে",
                        checked = settings.askBeforeOnlineSearch,
                        onCheckedChange = onToggleAskOnline
                    )

                    SettingSwitchRow(
                        title = "বাহ্যিক অ্যাপ বা ব্রাউজার খোলার আগে অনুমতি চাইবে",
                        checked = settings.askBeforeExternalApp,
                        onCheckedChange = onToggleAskExternal
                    )

                    SettingSwitchRow(
                        title = "ডার্ক JARVIS HUD থিম",
                        checked = settings.darkHudTheme,
                        onCheckedChange = onToggleDarkHud
                    )
                }
            }

            // Local Storage Management
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.DeleteForever, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                        Text("লোকাল ডেটা ব্যবস্থাপনা", style = MaterialTheme.typography.titleMedium)
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        OutlinedButton(
                            onClick = onClearChatHistory,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("settings_clear_chat")
                        ) {
                            Text("চ্যাট ইতিহাস মুছুন")
                        }
                        OutlinedButton(
                            onClick = { showClearNotesDialog = true },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("settings_clear_notes")
                        ) {
                            Text("নলেজ ভল্ট মুছুন")
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}

@Composable
private fun SettingSwitchRow(
    title: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp)
        )
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}
