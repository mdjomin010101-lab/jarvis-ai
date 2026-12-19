package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AccessibilityNew
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Code
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.Games
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PhoneInTalk
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.SmartDisplay
import androidx.compose.material.icons.rounded.Source
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.Visibility
import androidx.compose.material.icons.rounded.VisibilityOff
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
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
import androidx.core.content.ContextCompat
import com.example.agent.AutonomousStudyState
import com.example.agent.BackupRecord
import com.example.agent.BigGameBuildStatus
import com.example.agent.BuiltWebProject
import com.example.agent.CleanableFileItem
import com.example.agent.DetectedProblem
import com.example.agent.FeatureSuggestion
import com.example.agent.GameProjectExtras
import com.example.agent.MaintenanceStatus
import com.example.agent.PauseReason
import com.example.agent.StorageStatus
import com.example.data.local.GitHubRepoConfig
import com.example.ui.GitHubTestState
import com.example.ui.components.GameActionButtonsRow
import com.example.ui.components.SelfMaintenanceSection
import com.example.ui.theme.JarvisAmber
import com.example.ui.theme.JarvisCyan
import com.example.ui.theme.JarvisEmerald
import com.example.ui.theme.JetBrainsMonoFontFamily

@Composable
fun AgentWorkspaceScreen(
    isAccessibilityConnected: Boolean,
    screenSummary: String,
    isCallActive: Boolean,
    studyState: AutonomousStudyState,
    memoryNotesText: String,
    builtProjects: List<BuiltWebProject>,
    isBuildingWebProject: Boolean,
    streamingGameCode: String = "",
    storageStatus: StorageStatus,
    disposableFiles: List<CleanableFileItem>,
    onOpenAccessibilitySettings: () -> Unit,
    onRefreshPhoneStatePermission: () -> Unit,
    onReadScreen: () -> Unit,
    onOpenBrowser: (String) -> Unit,
    onOpenYouTube: () -> Unit,
    onStartStudy: (Boolean) -> Unit,
    onPauseStudy: () -> Unit,
    onResumeStudy: () -> Unit,
    onStopStudy: () -> Unit = {},
    onBuildWebProject: (String) -> Unit,
    onOpenBuiltUrl: (String) -> Unit,
    onScanStorage: () -> Unit,
    onRequestDeleteFile: (CleanableFileItem) -> Unit,
    formatBytes: (Long) -> String,
    maintenanceStatus: MaintenanceStatus,
    detectedProblems: List<DetectedProblem>,
    pendingSuggestion: FeatureSuggestion?,
    backups: List<BackupRecord>,
    gitHubConfig: GitHubRepoConfig,
    gitHubTestState: GitHubTestState = GitHubTestState.Idle,
    onRequestSelfUpdate: (String) -> Unit,
    onCheckFeatureSuggestion: () -> Unit,
    onAcceptSuggestion: () -> Unit,
    onDeclineSuggestion: () -> Unit,
    onRunDiagnostics: () -> Unit,
    onApproveFixProblem: (DetectedProblem) -> Unit,
    onDismissProblem: (DetectedProblem) -> Unit,
    onCreateManualBackup: () -> Unit,
    onRestoreBackup: (BackupRecord) -> Unit,
    onSaveGitHubRepoAndToken: (repoFullName: String, token: String) -> Unit,
    onTestGitHubConnection: (repoFullName: String, token: String) -> Unit,
    onClearGitHubConfig: () -> Unit,
    bigGameBuildStatus: BigGameBuildStatus = BigGameBuildStatus(),
    gameExtrasMap: Map<String, GameProjectExtras> = emptyMap(),
    resumableGameProjects: List<Pair<String, String>> = emptyList(),
    onResumeBigGame: (String) -> Unit = {},
    onBuildOrInstallGameApk: (BuiltWebProject) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var gamePrompt by remember { mutableStateOf("") }
    var showFullNotes by remember { mutableStateOf(false) }
    var repoInput by remember(gitHubConfig.repoFullName) { mutableStateOf(gitHubConfig.repoFullName) }
    var tokenInput by remember { mutableStateOf("") }
    var showTokenText by remember { mutableStateOf(false) }

    var hasPhonePerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.READ_PHONE_STATE
            ) == PackageManager.PERMISSION_GRANTED
        )
    }

    val phonePermLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted ->
        hasPhonePerm = granted
        if (granted) onRefreshPhoneStatePermission()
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
                text = "J.A.R.V.I.S // অটোনোমাস এজেন্ট ও মেমরি",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.primary
            )

            // 0. GitHub Repository & Token Configuration Card (for autonomous self-updates)
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(
                    1.dp,
                    if (gitHubConfig.isConfigured) JarvisEmerald.copy(alpha = 0.6f) else MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("github_section_card")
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
                            Icon(Icons.Rounded.Source, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text("GitHub Self-Update Repository", style = MaterialTheme.typography.titleMedium)
                        }
                        Surface(
                            color = if (gitHubConfig.isConfigured) JarvisEmerald.copy(alpha = 0.16f) else JarvisAmber.copy(alpha = 0.16f),
                            shape = MaterialTheme.shapes.extraSmall
                        ) {
                            Text(
                                text = if (gitHubConfig.isConfigured) "Connected" else "Not Connected",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (gitHubConfig.isConfigured) JarvisEmerald else JarvisAmber,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Text(
                        text = "Connect your GitHub repository so Jarvis can back up, commit self-updates, and monitor builds automatically. Stored with AES-GCM encryption.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OutlinedTextField(
                        value = repoInput,
                        onValueChange = { repoInput = it },
                        label = { Text("Repository (username/repo)") },
                        placeholder = { Text("e.g. mdjomin010101-lab/jarvis-ai") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("github_repo_input")
                    )

                    OutlinedTextField(
                        value = tokenInput,
                        onValueChange = { tokenInput = it },
                        label = { Text("GitHub Personal Access Token") },
                        placeholder = {
                            Text(
                                if (gitHubConfig.hasToken) {
                                    "Token encrypted & saved (paste new token to replace)"
                                } else {
                                    "ghp_... or github_pat_..."
                                }
                            )
                        },
                        singleLine = true,
                        visualTransformation = if (showTokenText) {
                            VisualTransformation.None
                        } else {
                            PasswordVisualTransformation()
                        },
                        trailingIcon = {
                            IconButton(
                                onClick = { showTokenText = !showTokenText },
                                modifier = Modifier.testTag("github_token_toggle_visibility")
                            ) {
                                Icon(
                                    imageVector = if (showTokenText) Icons.Rounded.VisibilityOff else Icons.Rounded.Visibility,
                                    contentDescription = if (showTokenText) "Hide GitHub token" else "Show GitHub token"
                                )
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("github_token_input")
                    )

                    val isTesting = gitHubTestState is GitHubTestState.Testing
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = {
                                onSaveGitHubRepoAndToken(repoInput, tokenInput)
                                if (tokenInput.isNotBlank()) {
                                    tokenInput = ""
                                    showTokenText = false
                                }
                            },
                            enabled = repoInput.isNotBlank() &&
                                (tokenInput.isNotBlank() || gitHubConfig.hasToken) &&
                                !isTesting,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("github_save_button")
                        ) {
                            Text("Save")
                        }

                        OutlinedButton(
                            onClick = { onTestGitHubConnection(repoInput, tokenInput) },
                            enabled = (repoInput.isNotBlank() || gitHubConfig.hasRepoTarget) &&
                                (tokenInput.isNotBlank() || gitHubConfig.hasToken) &&
                                !isTesting,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("github_test_button")
                        ) {
                            Text("Test")
                        }

                        if (gitHubConfig.hasRepoTarget || gitHubConfig.hasToken) {
                            OutlinedButton(
                                onClick = {
                                    repoInput = ""
                                    tokenInput = ""
                                    showTokenText = false
                                    onClearGitHubConfig()
                                },
                                enabled = !isTesting,
                                modifier = Modifier.testTag("github_clear_button")
                            ) {
                                Text("Clear")
                            }
                        }
                    }

                    when (gitHubTestState) {
                        GitHubTestState.Idle -> {
                            if (gitHubConfig.isConfigured) {
                                Text(
                                    text = "Active target: ${gitHubConfig.repoFullName} (branch: ${gitHubConfig.branch})",
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                    color = JarvisEmerald
                                )
                            }
                        }
                        GitHubTestState.Testing -> {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp
                                )
                                Text(
                                    text = "Testing write access to repository...",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.primary
                                )
                            }
                        }
                        is GitHubTestState.Success -> {
                            Surface(
                                color = JarvisEmerald.copy(alpha = 0.14f),
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("github_status_banner")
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
                                        text = gitHubTestState.message,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface
                                    )
                                }
                            }
                        }
                        is GitHubTestState.Error -> {
                            Surface(
                                color = MaterialTheme.colorScheme.errorContainer,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("github_status_banner")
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
                                        text = gitHubTestState.message,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onErrorContainer
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // 1. Phone Control (Accessibility) & Call Pause Card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(
                    1.dp,
                    if (isAccessibilityConnected) JarvisEmerald.copy(alpha = 0.55f) else JarvisAmber.copy(alpha = 0.55f)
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
                            Icon(Icons.Rounded.AccessibilityNew, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text("ফোন কন্ট্রোল ও কল পজ", style = MaterialTheme.typography.titleMedium)
                        }
                        Surface(
                            color = if (isAccessibilityConnected) JarvisEmerald.copy(alpha = 0.16f) else JarvisAmber.copy(alpha = 0.16f),
                            shape = MaterialTheme.shapes.extraSmall
                        ) {
                            Text(
                                text = if (isAccessibilityConnected) "Accessibility চালু" else "চালু নেই",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (isAccessibilityConnected) JarvisEmerald else JarvisAmber,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                            )
                        }
                    }

                    Text(
                        text = "Accessibility চালু থাকলে জার্ভিস পর্দা পড়তে, ট্যাপ করতে, টাইপ করতে, ব্রাউজার/ইউটিউব খুলতে এবং আপনি ফোন ধরলে সাথে সাথে থামতে পারে।",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = onOpenAccessibilitySettings,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("enable_accessibility_button")
                        ) {
                            Text(if (isAccessibilityConnected) "Accessibility সেটিংস" else "Accessibility চালু করুন")
                        }

                        if (!hasPhonePerm) {
                            OutlinedButton(
                                onClick = { phonePermLauncher.launch(Manifest.permission.READ_PHONE_STATE) },
                                modifier = Modifier.testTag("grant_phone_state_button")
                            ) {
                                Icon(Icons.Rounded.PhoneInTalk, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.size(6.dp))
                                Text("কল অনুমতি")
                            }
                        }
                    }

                    if (isCallActive) {
                        Text(
                            text = "ফোন কল চলছে — চলমান কাজ পজ করা আছে (মেসেজ উপেক্ষা করা হয়)।",
                            style = MaterialTheme.typography.labelSmall,
                            color = JarvisAmber
                        )
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        AssistChip(
                            onClick = onReadScreen,
                            leadingIcon = { Icon(Icons.Rounded.Visibility, contentDescription = null, modifier = Modifier.size(16.dp)) },
                            label = { Text("স্ক্রিন পড়ো") }
                        )
                        AssistChip(
                            onClick = { onOpenBrowser("https://www.google.com") },
                            leadingIcon = { Icon(Icons.Rounded.Public, contentDescription = null, modifier = Modifier.size(16.dp)) },
                            label = { Text("ব্রাউজার খোলো") }
                        )
                        AssistChip(
                            onClick = onOpenYouTube,
                            leadingIcon = { Icon(Icons.Rounded.SmartDisplay, contentDescription = null, modifier = Modifier.size(16.dp)) },
                            label = { Text("YouTube খোলো") }
                        )
                    }

                    if (screenSummary.isNotBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLowest,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Text(
                                text = screenSummary,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                modifier = Modifier.padding(10.dp)
                            )
                        }
                    }
                }
            }

            // 2. Autonomous Multi-Language Coding Study Card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.Code, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text("স্বয়ংক্রিয় কোডিং শেখা (বহু-ভাষা ও নতুন কোড)", style = MaterialTheme.typography.titleMedium)
                    }

                    when (studyState) {
                        AutonomousStudyState.Idle -> {
                            Text(
                                text = "অনুমতি নিয়ে ব্রাউজারে Python, JavaScript, Kotlin, Java, C++, SQL, CSS সহ বিভিন্ন ভাষা ঘুরে ঘুরে প্রতিদিন অল্প করে শুধু নতুন কোড শিখে সেভ করবে (একই কোড বা HTML বারবার নয়)।",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        is AutonomousStudyState.Studying -> {
                            Text(
                                text = "পড়ছে (${studyState.currentStep}/${studyState.totalSteps}): ${studyState.currentTitle} • মোট সংরক্ষিত: ${studyState.totalLearnedCount}",
                                style = MaterialTheme.typography.bodySmall,
                                color = JarvisCyan
                            )
                            LinearProgressIndicator(
                                progress = { studyState.currentStep.toFloat() / studyState.totalSteps.coerceAtLeast(1) },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        is AutonomousStudyState.Paused -> {
                            val why = when (studyState.reason) {
                                PauseReason.INCOMING_CALL -> "কল আসায় পজ করা আছে (কল শেষ হলে নিজে চলবে)"
                                PauseReason.USER_TOUCH -> "আপনি ফোন ধরায় থেমেছে — \"go learn code\" বা Resume চাপুন"
                                PauseReason.MANUAL_PAUSE -> "বিরতি দেওয়া আছে"
                                PauseReason.LOW_BATTERY -> "ব্যাটারি কম থাকায় পজ করা আছে"
                                PauseReason.DAILY_QUOTA_REACHED -> "ব্যাটারি ও ডেটা বাঁচাতে আজকের সেশন শেষে বিরতি"
                                PauseReason.NONE -> "বিরতি"
                            }
                            Text(
                                text = "$why • ${studyState.currentTitle} (মোট সংরক্ষিত: ${studyState.totalLearnedCount})",
                                style = MaterialTheme.typography.bodySmall,
                                color = JarvisAmber
                            )
                        }
                        is AutonomousStudyState.Completed -> {
                            Text(
                                text = "Browser code learning is complete. (মোট সংরক্ষিত: ${studyState.totalSteps})",
                                style = MaterialTheme.typography.bodySmall,
                                color = JarvisEmerald
                            )
                        }
                        is AutonomousStudyState.Error -> {
                            Text(
                                text = studyState.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        when (studyState) {
                            is AutonomousStudyState.Studying -> {
                                OutlinedButton(
                                    onClick = onPauseStudy,
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(Icons.Rounded.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.size(6.dp))
                                    Text("বিরতি")
                                }
                                OutlinedButton(
                                    onClick = onStopStudy,
                                    modifier = Modifier.testTag("stop_study_button")
                                ) {
                                    Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.size(6.dp))
                                    Text("বন্ধ করো")
                                }
                            }
                            is AutonomousStudyState.Paused -> {
                                Button(
                                    onClick = onResumeStudy,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("resume_study_button")
                                ) {
                                    Icon(Icons.Rounded.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.size(6.dp))
                                    Text("নতুন সেশন")
                                }
                                OutlinedButton(
                                    onClick = onStopStudy,
                                    modifier = Modifier.testTag("stop_study_button")
                                ) {
                                    Icon(Icons.Rounded.Stop, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(modifier = Modifier.size(6.dp))
                                    Text("বন্ধ করো")
                                }
                            }
                            else -> {
                                Button(
                                    onClick = { onStartStudy(true) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("start_study_button")
                                ) {
                                    Text("ব্রাউজারসহ কোড শেখা")
                                }
                                OutlinedButton(onClick = { onStartStudy(false) }) {
                                    Text("ব্রাউজার ছাড়া")
                                }
                            }
                        }
                    }
                }
            }

            // 3. Web Game & Website Builder Card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.Games, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text("ওয়েব গেম ও ওয়েবসাইট বিল্ডার", style = MaterialTheme.typography.titleMedium)
                    }

                    OutlinedTextField(
                        value = gamePrompt,
                        onValueChange = { gamePrompt = it },
                        label = { Text("কী গেম বা ওয়েবসাইট বানাতে চান?") },
                        placeholder = { Text("যেমন: মোবাইল স্নেক গেম বা সায়েন্টিফিক ক্যালকুলেটর") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        listOf("Snake Game", "Tic-Tac-Toe Game", "Space Shooter", "Modern Calculator Site").forEach { idea ->
                            AssistChip(
                                onClick = { gamePrompt = idea },
                                label = { Text(idea) }
                            )
                        }
                    }

                    Button(
                        onClick = {
                            if (gamePrompt.isNotBlank()) {
                                onBuildWebProject(gamePrompt)
                                gamePrompt = ""
                            }
                        },
                        enabled = gamePrompt.isNotBlank() && !isBuildingWebProject,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("build_web_project_button")
                    ) {
                        Text(if (isBuildingWebProject) "দ্রুত কোড লেখা হচ্ছে..." else "ওয়েব গেম / সাইট বানান ও লিংক দিন")
                    }

                    if (isBuildingWebProject) {
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }

                    if (bigGameBuildStatus.isActive && bigGameBuildStatus.message.isNotBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.secondaryContainer,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("big_game_progress_banner")
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                Text(
                                    text = bigGameBuildStatus.message,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSecondaryContainer
                                )
                                if (bigGameBuildStatus.totalSteps > 0) {
                                    LinearProgressIndicator(
                                        progress = {
                                            (bigGameBuildStatus.stepIndex.toFloat() / bigGameBuildStatus.totalSteps.toFloat())
                                                .coerceIn(0f, 1f)
                                        },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                }
                            }
                        }
                    }

                    resumableGameProjects.forEach { (slug, title) ->
                        Surface(
                            color = JarvisAmber.copy(alpha = 0.14f),
                            shape = MaterialTheme.shapes.small,
                            border = BorderStroke(1.dp, JarvisAmber.copy(alpha = 0.5f)),
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier.padding(10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = "অসমাপ্ত গেম: $title",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f)
                                )
                                OutlinedButton(
                                    onClick = { onResumeBigGame(slug) },
                                    enabled = !isBuildingWebProject,
                                    modifier = Modifier.testTag("resume_big_game_$slug")
                                ) {
                                    Text("Resume")
                                }
                            }
                        }
                    }

                    if (isBuildingWebProject && streamingGameCode.isNotBlank()) {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerLowest,
                            shape = MaterialTheme.shapes.small,
                            border = BorderStroke(1.dp, JarvisCyan.copy(alpha = 0.45f)),
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 220.dp)
                                .testTag("streaming_game_code_box")
                        ) {
                            Text(
                                text = streamingGameCode,
                                style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                color = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier
                                    .padding(10.dp)
                                    .verticalScroll(rememberScrollState())
                            )
                        }
                    }

                    builtProjects.forEach { proj ->
                        val extras = gameExtrasMap[proj.slug]
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth(),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = proj.title,
                                        style = MaterialTheme.typography.titleSmall,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (extras != null && extras.totalSizeBytes > 0L) {
                                        Text(
                                            text = buildString {
                                                if (extras.isBigGame) append("Multi-file • ")
                                                append(formatBytes(extras.totalSizeBytes))
                                            },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = JarvisCyan
                                        )
                                    }
                                }
                                if (extras != null && extras.summaryNote.isNotBlank()) {
                                    Text(
                                        text = extras.summaryNote,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                GameActionButtonsRow(
                                    project = proj,
                                    extras = extras,
                                    onPlay = { onOpenBuiltUrl(proj.url) },
                                    onDownload = { dlUrl -> onOpenBuiltUrl(dlUrl) },
                                    onBuildOrInstallApk = { onBuildOrInstallGameApk(proj) }
                                )
                            }
                        }
                    }
                }
            }

            // 4. Persistent Memory Notes File Card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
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
                            Icon(Icons.Rounded.Description, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                            Text("স্থায়ী মেমরি নোটস (jarvis_memory_notes.md)", style = MaterialTheme.typography.titleSmall)
                        }
                        OutlinedButton(onClick = { showFullNotes = !showFullNotes }) {
                            Text(if (showFullNotes) "সংক্ষেপ" else "সব দেখুন")
                        }
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainerLowest,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = if (showFullNotes) 320.dp else 130.dp)
                    ) {
                        Text(
                            text = if (showFullNotes) memoryNotesText else memoryNotesText.takeLast(700),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFontFamily),
                            modifier = Modifier
                                .verticalScroll(rememberScrollState())
                                .padding(10.dp)
                        )
                    }
                }
            }

            // 5. Storage Monitor & Safe Permission-Gated Cleanup Card
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.CleaningServices, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text("স্টোরেজ ও নিরাপদ ক্লিনআপ", style = MaterialTheme.typography.titleMedium)
                    }

                    Text(
                        text = "খালি জায়গা: ${formatBytes(storageStatus.freeBytes)} / মোট: ${formatBytes(storageStatus.totalBytes)}" +
                            if (storageStatus.isLowStorage) " (স্টোরেজ কম!)" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (storageStatus.isLowStorage) JarvisAmber else MaterialTheme.colorScheme.onSurfaceVariant
                    )

                    OutlinedButton(
                        onClick = onScanStorage,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Text("অপ্রয়োজনীয় ক্যাশ/টেম্প ফাইল খুঁজুন")
                    }

                    disposableFiles.take(8).forEach { file ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(file.name, style = MaterialTheme.typography.bodySmall)
                                Text(
                                    text = "${file.category} • ${formatBytes(file.sizeBytes)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            OutlinedButton(onClick = { onRequestDeleteFile(file) }) {
                                Text("ডিলিট অনুমতি")
                            }
                        }
                    }
                }
            }

            SelfMaintenanceSection(
                maintenanceStatus = maintenanceStatus,
                detectedProblems = detectedProblems,
                pendingSuggestion = pendingSuggestion,
                backups = backups,
                gitHubConfig = gitHubConfig,
                onRequestSelfUpdate = onRequestSelfUpdate,
                onCheckFeatureSuggestion = onCheckFeatureSuggestion,
                onAcceptSuggestion = onAcceptSuggestion,
                onDeclineSuggestion = onDeclineSuggestion,
                onRunDiagnostics = onRunDiagnostics,
                onApproveFixProblem = onApproveFixProblem,
                onDismissProblem = onDismissProblem,
                onCreateManualBackup = onCreateManualBackup,
                onRestoreBackup = onRestoreBackup,
                onOpenUrl = onOpenBuiltUrl
            )

            Spacer(modifier = Modifier.height(16.dp))
        }
    }
}
