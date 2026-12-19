package com.example

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoStories
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.SmartToy
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.agent.LearningPermissionGate
import com.example.agent.LearningPermissionStep
import com.example.agent.TwoStepApprovalStage
import com.example.ui.JarvisViewModel
import com.example.ui.components.ExternalAppPermissionDialog
import com.example.ui.components.OnlineSearchPermissionDialog
import com.example.ui.screens.AgentWorkspaceScreen
import com.example.ui.screens.AssistantScreen
import com.example.ui.screens.KnowledgeScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.JarvisAiTheme
import kotlinx.coroutines.launch

const val ROUTE_ASSISTANT = "assistant"
const val ROUTE_KNOWLEDGE = "knowledge"
const val ROUTE_AGENT = "agent"
const val ROUTE_SETTINGS = "settings"

private data class NavDestinationItem(
    val route: String,
    val label: String,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector,
    val testTag: String
)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            val viewModel: JarvisViewModel = viewModel()
            val settings by viewModel.userSettings.collectAsStateWithLifecycle()

            DisposableEffect(settings.darkHudTheme) {
                if (settings.darkHudTheme) {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT),
                        navigationBarStyle = SystemBarStyle.dark(android.graphics.Color.TRANSPARENT)
                    )
                } else {
                    enableEdgeToEdge(
                        statusBarStyle = SystemBarStyle.light(
                            android.graphics.Color.TRANSPARENT,
                            Color(0xFF0A1929).toArgb()
                        ),
                        navigationBarStyle = SystemBarStyle.light(
                            android.graphics.Color.TRANSPARENT,
                            Color(0xFF0A1929).toArgb()
                        )
                    )
                }
                onDispose {}
            }

            JarvisAiTheme(darkTheme = settings.darkHudTheme) {
                JarvisRootScreen(viewModel = viewModel)
            }
        }
    }
}

@Composable
private fun JarvisRootScreen(viewModel: JarvisViewModel) {
    val context = LocalContext.current
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    val settings by viewModel.userSettings.collectAsStateWithLifecycle()
    val hasApiKey by viewModel.hasApiKey.collectAsStateWithLifecycle()
    val apiKeyVerification by viewModel.apiKeyVerification.collectAsStateWithLifecycle()
    val messages by viewModel.messages.collectAsStateWithLifecycle()
    val voiceState by viewModel.voiceInputState.collectAsStateWithLifecycle()
    val liveVoiceState by viewModel.liveVoiceState.collectAsStateWithLifecycle()
    val liveUserTranscript by viewModel.liveUserTranscript.collectAsStateWithLifecycle()
    val liveAssistantTranscript by viewModel.liveAssistantTranscript.collectAsStateWithLifecycle()
    val ttsStatus by viewModel.ttsStatus.collectAsStateWithLifecycle()
    val isGenerating by viewModel.isGenerating.collectAsStateWithLifecycle()
    val generationStatusText by viewModel.generationStatusText.collectAsStateWithLifecycle()
    val streamingReplyText by viewModel.streamingReplyText.collectAsStateWithLifecycle()
    val assistantError by viewModel.assistantError.collectAsStateWithLifecycle()
    val pendingAttachment by viewModel.pendingAttachment.collectAsStateWithLifecycle()
    val mediaActionMode by viewModel.mediaActionMode.collectAsStateWithLifecycle()
    val backgroundVoiceActive by viewModel.backgroundVoiceActive.collectAsStateWithLifecycle()
    val isWaitingForMoreSpeech by viewModel.isWaitingForMoreSpeech.collectAsStateWithLifecycle()

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP) {
                viewModel.clearWaitingForMoreSpeechIndicator()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    val vaultQuery by viewModel.vaultSearchQuery.collectAsStateWithLifecycle()
    val selectedTopic by viewModel.selectedTopic.collectAsStateWithLifecycle()
    val allTopics by viewModel.allTopics.collectAsStateWithLifecycle()
    val savedNotes by viewModel.filteredNotes.collectAsStateWithLifecycle()
    val onlineQuery by viewModel.onlineQuery.collectAsStateWithLifecycle()
    val isSearchingOnline by viewModel.isSearchingOnline.collectAsStateWithLifecycle()
    val onlineResults by viewModel.onlineResults.collectAsStateWithLifecycle()
    val onlineError by viewModel.onlineSearchError.collectAsStateWithLifecycle()

    val pendingOnlineQuery by viewModel.pendingOnlineSearchQuery.collectAsStateWithLifecycle()
    val pendingExternalUrl by viewModel.pendingExternalUrl.collectAsStateWithLifecycle()
    val pendingExternalDesc by viewModel.pendingExternalActionDescription.collectAsStateWithLifecycle()
    val snackbarMsg by viewModel.snackbarMessage.collectAsStateWithLifecycle()

    val isAccessibilityConnected by viewModel.isAccessibilityConnected.collectAsStateWithLifecycle()
    val screenSummary by viewModel.screenSummary.collectAsStateWithLifecycle()
    val isCallActive by viewModel.isCallActive.collectAsStateWithLifecycle()
    val studyState by viewModel.studyState.collectAsStateWithLifecycle()
    val learningPermissionStep by viewModel.learningPermissionStep.collectAsStateWithLifecycle()
    val memoryNotesText by viewModel.memoryNotesText.collectAsStateWithLifecycle()
    val builtProjects by viewModel.builtProjects.collectAsStateWithLifecycle()
    val isBuildingWebProject by viewModel.isBuildingWebProject.collectAsStateWithLifecycle()
    val streamingGameCode by viewModel.streamingGameCode.collectAsStateWithLifecycle()
    val bigGameBuildStatus by viewModel.bigGameBuildStatus.collectAsStateWithLifecycle()
    val gameExtrasMap by viewModel.gameExtrasMap.collectAsStateWithLifecycle()
    val resumableGameProjects by viewModel.resumableGameProjects.collectAsStateWithLifecycle()
    val storageStatus by viewModel.storageStatus.collectAsStateWithLifecycle()
    val disposableFiles by viewModel.disposableFiles.collectAsStateWithLifecycle()
    val pendingDeleteFile by viewModel.pendingDeleteFile.collectAsStateWithLifecycle()

    val maintenanceStatus by viewModel.maintenanceStatus.collectAsStateWithLifecycle()
    val detectedProblems by viewModel.detectedProblems.collectAsStateWithLifecycle()
    val pendingProblemFix by viewModel.pendingProblemFix.collectAsStateWithLifecycle()
    val pendingProblemApproval by viewModel.pendingProblemApproval.collectAsStateWithLifecycle()
    val pendingSuggestion by viewModel.pendingSuggestion.collectAsStateWithLifecycle()
    val pendingUpdateApproval by viewModel.pendingUpdateApproval.collectAsStateWithLifecycle()
    val maintenanceBackups by viewModel.maintenanceBackups.collectAsStateWithLifecycle()
    val gitHubConfig by viewModel.gitHubConfig.collectAsStateWithLifecycle()
    val gitHubTestState by viewModel.gitHubTestState.collectAsStateWithLifecycle()

    LaunchedEffect(snackbarMsg) {
        val msg = snackbarMsg
        if (!msg.isNullOrBlank()) {
            snackbarHostState.showSnackbar(msg)
            viewModel.clearSnackbar()
        }
    }

    fun openUrlSafely(url: String) {
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
            .onFailure {
                scope.launch {
                    snackbarHostState.showSnackbar("বাহ্যিক ব্রাউজার অ্যাপ পাওয়া যায়নি।")
                }
            }
    }

    // If user disabled external-app prompt in settings, verify website safety first then launch
    LaunchedEffect(pendingExternalUrl, pendingExternalDesc) {
        val url = pendingExternalUrl
        if (url != null && pendingExternalDesc == null) {
            viewModel.consumePendingExternalUrl()?.let { target ->
                viewModel.openExternalWebsiteSafely(target) { safeUrl -> openUrlSafely(safeUrl) }
            }
        }
    }

    pendingOnlineQuery?.let { query ->
        OnlineSearchPermissionDialog(
            query = query,
            onConfirm = { rememberChoice -> viewModel.confirmOnlineDocSearch(rememberChoice) },
            onDismiss = { viewModel.dismissOnlineDocSearchPrompt() }
        )
    }

    if (pendingExternalUrl != null && pendingExternalDesc != null) {
        ExternalAppPermissionDialog(
            url = pendingExternalUrl.orEmpty(),
            description = pendingExternalDesc.orEmpty(),
            onConfirm = {
                viewModel.consumePendingExternalUrl()?.let { target ->
                    viewModel.openExternalWebsiteSafely(target) { safeUrl -> openUrlSafely(safeUrl) }
                }
            },
            onDismiss = { viewModel.dismissExternalUrlPrompt() }
        )
    }

    pendingDeleteFile?.let { fileToDelete ->
        AlertDialog(
            onDismissRequest = { viewModel.declinePendingFileDeletion() },
            title = { Text("ফাইল ডিলিটের অনুমতি দিন") },
            text = {
                Text(
                    "ফাইলের নাম: ${fileToDelete.name}\n" +
                        "ধরন: ${fileToDelete.category}\n" +
                        "সাইজ: ${viewModel.formatBytes(fileToDelete.sizeBytes)}\n\n" +
                        "আপনি স্পষ্টভাবে \"হ্যাঁ\" না বললে আমি এই ফাইলটি মুছব না। ডিলিট করতে চান?"
                )
            },
            confirmButton = {
                Button(
                    onClick = { viewModel.confirmPendingFileDeletion() },
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error,
                        contentColor = MaterialTheme.colorScheme.onError
                    ),
                    modifier = Modifier.testTag("confirm_delete_file_yes")
                ) {
                    Text("হ্যাঁ (Yes)")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { viewModel.declinePendingFileDeletion() },
                    modifier = Modifier.testTag("decline_delete_file_no")
                ) {
                    Text("না (No - রাখুন)")
                }
            }
        )
    }

    // Rule 9: Explicit two-step permission dialog before fixing any detected app problem
    if (pendingDeleteFile == null) {
        pendingProblemFix?.let { problem ->
            val step = pendingProblemApproval?.confirmationStep ?: TwoStepApprovalStage.AWAITING_FIRST_YES
            val isSecondStep = step == TwoStepApprovalStage.AWAITING_SECOND_YES
            val stepBadge = if (isSecondStep) "২/২" else "১/২"
            val rootBrief = pendingProblemApproval?.rootCauseBriefBn?.takeIf { it.isNotBlank() }
            AlertDialog(
                onDismissRequest = { viewModel.declineProblemFix() },
                title = { Text("সমস্যা ফিক্সের অনুমতি ($stepBadge): ${problem.title}") },
                text = {
                    Text(
                        buildString {
                            append("[${problem.severity.labelBn}] স্থান: ${problem.locationSummary()}\n")
                            append("${problem.simpleExplanation}\n")
                            if (rootBrief != null) {
                                append("\n$rootBrief\n")
                            }
                            if (isSecondStep) {
                                append("\nদ্বিতীয় ও চূড়ান্ত অনুমতি: ব্যাকআপ রেখে আলাদা কপিতে টেস্ট করার পর সমস্যাটি ঠিক করব। নিশ্চিত?")
                            } else {
                                append("\nঠিক করার আগে বর্তমান ভার্সনের ব্যাকআপ নেওয়া হবে এবং ফিক্স করার পর আমি নিজে ইনস্টল করব না। সমস্যাটি কি ঠিক করব?")
                            }
                        }
                    )
                },
                confirmButton = {
                    Button(
                        onClick = { viewModel.approveProblemFix(problem) },
                        modifier = Modifier.testTag("confirm_fix_problem_yes")
                    ) {
                        Text(if (isSecondStep) "Confirm Yes (২/২)" else "Yes (১/২)")
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { viewModel.declineProblemFix() },
                        modifier = Modifier.testTag("decline_fix_problem_no")
                    ) {
                        Text("No (বাদ দাও)")
                    }
                }
            )
        }
    }

    // Rule 8: Explicit permission dialog for online new feature suggestion
    if (pendingDeleteFile == null && pendingProblemFix == null) {
        pendingSuggestion?.let { sug ->
            AlertDialog(
                onDismissRequest = { viewModel.declinePendingSuggestion() },
                title = { Text("নতুন ফিচার সাজেশন: ${sug.title}") },
                text = {
                    Text("${sug.simpleDescription}\n\nShould I add this?")
                },
                confirmButton = {
                    Button(
                        onClick = { viewModel.acceptPendingSuggestion() },
                        modifier = Modifier.testTag("confirm_suggestion_yes")
                    ) {
                        Text("Yes (যোগ করো)")
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { viewModel.declinePendingSuggestion() },
                        modifier = Modifier.testTag("decline_suggestion_no_dialog")
                    ) {
                        Text("No (দরকার নেই)")
                    }
                }
            )
        }
    }

    // Rule 7 & 10: Explicit two-step permission dialog before self-updating own app code
    if (pendingDeleteFile == null && pendingProblemFix == null && pendingSuggestion == null) {
        pendingUpdateApproval?.let { upd ->
            val isSecondStep = upd.confirmationStep == TwoStepApprovalStage.AWAITING_SECOND_YES
            val stepBadge = if (isSecondStep) "২/২" else "১/২"
            AlertDialog(
                onDismissRequest = { viewModel.declinePendingSelfUpdate() },
                title = { Text("নিজেকে আপডেট করার অনুমতি ($stepBadge)") },
                text = {
                    Text(
                        buildString {
                            append("পরিবর্তন: ${upd.description}\n")
                            if (upd.diagnosticSummaryBn.isNotBlank()) {
                                append("\n${upd.diagnosticSummaryBn}\n")
                            }
                            if (upd.rootCauseBriefBn.isNotBlank()) {
                                append("\n${upd.rootCauseBriefBn}\n")
                            }
                            if (isSecondStep) {
                                append("\nদ্বিতীয় ও চূড়ান্ত অনুমতি: আগে ব্যাকআপ নিয়ে আলাদা কপিতে টেস্ট করে তারপর আপডেট করব। নিশ্চিত?")
                            } else {
                                append("\nশুরু করার আগে বর্তমান ভার্সনের ব্যাকআপ রাখা হবে, শুধু নিজের প্রজেক্টের কোড আপডেট করে টেস্ট করা হবে, এবং কখনোই নিজে ইনস্টল করা হবে না। শুরু করব?")
                            }
                        }
                    )
                },
                confirmButton = {
                    Button(
                        onClick = { viewModel.confirmPendingSelfUpdate() },
                        modifier = Modifier.testTag("confirm_self_update_yes")
                    ) {
                        Text(if (isSecondStep) "Confirm Yes (২/২)" else "Yes (১/২)")
                    }
                },
                dismissButton = {
                    TextButton(
                        onClick = { viewModel.declinePendingSelfUpdate() },
                        modifier = Modifier.testTag("decline_self_update_no")
                    ) {
                        Text("No (বাতিল)")
                    }
                }
            )
        }
    }

    // Three-step permission dialog before every browser learning session (includes final explicit screen tap!)
    if (pendingDeleteFile == null &&
        pendingProblemFix == null &&
        pendingSuggestion == null &&
        pendingUpdateApproval == null &&
        learningPermissionStep != LearningPermissionStep.NONE
    ) {
        val dialogTitle = when (learningPermissionStep) {
            LearningPermissionStep.AWAITING_FIRST_YES -> "Browser Learning Permission (1/3)"
            LearningPermissionStep.AWAITING_SECOND_YES -> "Confirm Permission (2/3)"
            LearningPermissionStep.AWAITING_SCREEN_TAP -> "Tap Screen to Open Chrome (3/3)"
            LearningPermissionStep.NONE -> ""
        }
        val promptText = when (learningPermissionStep) {
            LearningPermissionStep.AWAITING_FIRST_YES -> LearningPermissionGate.FIRST_PERMISSION_PROMPT
            LearningPermissionStep.AWAITING_SECOND_YES -> LearningPermissionGate.SECOND_PERMISSION_PROMPT
            LearningPermissionStep.AWAITING_SCREEN_TAP -> LearningPermissionGate.TAP_SCREEN_PROMPT
            LearningPermissionStep.NONE -> ""
        }
        val isTapStep = learningPermissionStep == LearningPermissionStep.AWAITING_SCREEN_TAP
        val buttonLabel = when (learningPermissionStep) {
            LearningPermissionStep.AWAITING_FIRST_YES -> "Yes"
            LearningPermissionStep.AWAITING_SECOND_YES -> "Confirm Yes"
            LearningPermissionStep.AWAITING_SCREEN_TAP -> "Tap to Open Browser"
            LearningPermissionStep.NONE -> "Yes"
        }
        AlertDialog(
            onDismissRequest = { viewModel.respondToLearningPermission(approved = false, fromScreenTap = true) },
            title = { Text(dialogTitle) },
            text = { Text(promptText) },
            confirmButton = {
                Button(
                    onClick = {
                        viewModel.respondToLearningPermission(
                            approved = true,
                            fromScreenTap = isTapStep
                        )
                    },
                    modifier = Modifier.testTag(
                        if (isTapStep) "confirm_learning_tap_screen" else "confirm_learning_yes"
                    )
                ) {
                    Text(buttonLabel)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { viewModel.respondToLearningPermission(approved = false, fromScreenTap = true) },
                    modifier = Modifier.testTag("decline_learning_no")
                ) {
                    Text("No")
                }
            }
        )
    }

    val destinations = remember {
        listOf(
            NavDestinationItem(
                route = ROUTE_ASSISTANT,
                label = "জার্ভিস",
                selectedIcon = Icons.Rounded.GraphicEq,
                unselectedIcon = Icons.Outlined.GraphicEq,
                testTag = "nav_assistant"
            ),
            NavDestinationItem(
                route = ROUTE_AGENT,
                label = "এজেন্ট",
                selectedIcon = Icons.Rounded.SmartToy,
                unselectedIcon = Icons.Outlined.SmartToy,
                testTag = "nav_agent"
            ),
            NavDestinationItem(
                route = ROUTE_KNOWLEDGE,
                label = "নলেজ",
                selectedIcon = Icons.Rounded.AutoStories,
                unselectedIcon = Icons.Outlined.AutoStories,
                testTag = "nav_knowledge"
            ),
            NavDestinationItem(
                route = ROUTE_SETTINGS,
                label = "সেটিংস",
                selectedIcon = Icons.Rounded.Tune,
                unselectedIcon = Icons.Outlined.Tune,
                testTag = "nav_settings"
            )
        )
    }

    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentRoute = backStackEntry?.destination?.route ?: ROUTE_ASSISTANT

    fun navigateTo(route: String) {
        navController.navigate(route) {
            popUpTo(navController.graph.findStartDestination().id) {
                saveState = true
            }
            launchSingleTop = true
            restoreState = true
        }
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val useNavigationRail = maxWidth >= 600.dp

        Scaffold(
            contentWindowInsets = WindowInsets.safeDrawing,
            snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
            bottomBar = {
                if (!useNavigationRail) {
                    NavigationBar(
                        windowInsets = WindowInsets.navigationBars,
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                    ) {
                        destinations.forEach { item ->
                            val selected = currentRoute == item.route
                            NavigationBarItem(
                                selected = selected,
                                onClick = { navigateTo(item.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                        contentDescription = item.label
                                    )
                                },
                                label = { Text(item.label) },
                                modifier = Modifier.testTag(item.testTag)
                            )
                        }
                    }
                }
            }
        ) { innerPadding ->
            Row(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
            ) {
                if (useNavigationRail) {
                    NavigationRail(
                        containerColor = MaterialTheme.colorScheme.surfaceContainerLow
                    ) {
                        destinations.forEach { item ->
                            val selected = currentRoute == item.route
                            NavigationRailItem(
                                selected = selected,
                                onClick = { navigateTo(item.route) },
                                icon = {
                                    Icon(
                                        imageVector = if (selected) item.selectedIcon else item.unselectedIcon,
                                        contentDescription = item.label
                                    )
                                },
                                label = { Text(item.label) },
                                modifier = Modifier.testTag(item.testTag)
                            )
                        }
                    }
                }

                NavHost(
                    navController = navController,
                    startDestination = ROUTE_ASSISTANT,
                    modifier = Modifier.weight(1f)
                ) {
                    composable(ROUTE_ASSISTANT) {
                        AssistantScreen(
                            messages = messages,
                            voiceState = voiceState,
                            liveVoiceState = liveVoiceState,
                            liveUserTranscript = liveUserTranscript,
                            liveAssistantTranscript = liveAssistantTranscript,
                            ttsStatus = ttsStatus,
                            isGenerating = isGenerating,
                            generationStatusText = generationStatusText,
                            streamingReplyText = streamingReplyText,
                            assistantError = assistantError,
                            hasApiKey = hasApiKey,
                            backgroundVoiceActive = backgroundVoiceActive,
                            pendingAttachment = pendingAttachment,
                            mediaActionMode = mediaActionMode,
                            onOpenSettings = { navigateTo(ROUTE_SETTINGS) },
                            onStartOrInterruptVoice = { viewModel.startOrInterruptVoiceSession() },
                            onStopVoice = { viewModel.stopBanglaVoiceInput() },
                            onClearVoiceError = { viewModel.clearVoiceError() },
                            onAttachUri = { uri -> viewModel.attachMediaUri(uri) },
                            onClearAttachment = { viewModel.clearPendingAttachment() },
                            onSelectMediaMode = { mode -> viewModel.setMediaActionMode(mode) },
                            onSendMessage = { text, mode -> viewModel.sendUserMessage(text, mode) },
                            onSaveMedia = { msg -> viewModel.saveMessageMedia(msg) },
                            onShareMedia = { msg ->
                                val intent = viewModel.buildShareMediaIntent(msg)
                                if (intent != null) {
                                    runCatching { context.startActivity(intent) }
                                        .onFailure {
                                            scope.launch { snackbarHostState.showSnackbar("শেয়ার করার অ্যাপ পাওয়া যায়নি।") }
                                        }
                                }
                            },
                            onOpenMedia = { msg ->
                                val intent = viewModel.buildOpenMediaIntent(msg)
                                if (intent != null) {
                                    runCatching { context.startActivity(intent) }
                                        .onFailure {
                                            scope.launch { snackbarHostState.showSnackbar("এই ফাইল খোলার উপযুক্ত অ্যাপ পাওয়া যায়নি।") }
                                        }
                                }
                            },
                            onSpeakMessage = { viewModel.speakMessage(it) },
                            onStopSpeaking = { viewModel.stopSpeaking() },
                            onClearError = { viewModel.clearAssistantError() },
                            onClearHistory = { viewModel.clearChatHistory() },
                            onOpenLink = { url ->
                                viewModel.openExternalWebsiteSafely(url) { safeUrl -> openUrlSafely(safeUrl) }
                            },
                            onShowMessage = { msg ->
                                scope.launch { snackbarHostState.showSnackbar(msg) }
                            },
                            learningPermissionStep = learningPermissionStep,
                            waitingForMoreSpeech = isWaitingForMoreSpeech,
                            onRespondLearningPermission = { approved, fromScreenTap ->
                                viewModel.respondToLearningPermission(
                                    approved = approved,
                                    fromScreenTap = fromScreenTap
                                )
                            },
                            builtProjects = builtProjects,
                            gameExtrasMap = gameExtrasMap,
                            bigGameBuildStatus = bigGameBuildStatus,
                            onPlayBuiltGame = { proj -> openUrlSafely(proj.url) },
                            onDownloadBuiltGame = { dlUrl -> openUrlSafely(dlUrl) },
                            onBuildOrInstallGameApk = { proj -> viewModel.buildOrInstallGameApk(proj) }
                        )
                    }

                    composable(ROUTE_AGENT) {
                        AgentWorkspaceScreen(
                            isAccessibilityConnected = isAccessibilityConnected,
                            screenSummary = screenSummary,
                            isCallActive = isCallActive,
                            studyState = studyState,
                            memoryNotesText = memoryNotesText,
                            builtProjects = builtProjects,
                            isBuildingWebProject = isBuildingWebProject,
                            streamingGameCode = streamingGameCode,
                            storageStatus = storageStatus,
                            disposableFiles = disposableFiles,
                            onOpenAccessibilitySettings = { viewModel.openAccessibilitySettings() },
                            onRefreshPhoneStatePermission = { viewModel.refreshPhoneStatePermission() },
                            onReadScreen = { viewModel.readPhoneScreenNow() },
                            onOpenBrowser = { query -> viewModel.openBrowserFromAgent(query) },
                            onOpenYouTube = { viewModel.openYouTubeFromAgent() },
                            onStartStudy = { openBrowser -> viewModel.startAutonomousStudy(openBrowser) },
                            onPauseStudy = { viewModel.pauseAutonomousStudy() },
                            onResumeStudy = { viewModel.resumeAutonomousStudy() },
                            onStopStudy = { viewModel.stopAutonomousStudy() },
                            onBuildWebProject = { prompt -> viewModel.buildWebProject(prompt) },
                            onOpenBuiltUrl = { url -> openUrlSafely(url) },
                            onScanStorage = { viewModel.scanStorageAndPrompt() },
                            onRequestDeleteFile = { item -> viewModel.requestDeleteFilePermission(item) },
                            formatBytes = { bytes -> viewModel.formatBytes(bytes) },
                            maintenanceStatus = maintenanceStatus,
                            detectedProblems = detectedProblems,
                            pendingSuggestion = pendingSuggestion,
                            backups = maintenanceBackups,
                            gitHubConfig = gitHubConfig,
                            gitHubTestState = gitHubTestState,
                            onRequestSelfUpdate = { desc -> viewModel.executeSelfUpdateDirectly(desc) },
                            onCheckFeatureSuggestion = { viewModel.checkFeatureSuggestionNow() },
                            onAcceptSuggestion = { viewModel.acceptPendingSuggestion() },
                            onDeclineSuggestion = { viewModel.declinePendingSuggestion() },
                            onRunDiagnostics = { viewModel.runAppDiagnosticsNow() },
                            onApproveFixProblem = { prob -> viewModel.approveProblemFix(prob) },
                            onDismissProblem = { viewModel.declineProblemFix() },
                            onCreateManualBackup = { viewModel.createManualBackup() },
                            onRestoreBackup = { bk -> viewModel.restoreBackupRecord(bk) },
                            onSaveGitHubRepoAndToken = { repoFullName, token ->
                                viewModel.saveGitHubRepoAndToken(repoFullName, token)
                            },
                            onTestGitHubConnection = { repoFullName, token ->
                                viewModel.testGitHubConnection(repoFullName, token)
                            },
                            onClearGitHubConfig = { viewModel.clearGitHubConfig() },
                            bigGameBuildStatus = bigGameBuildStatus,
                            gameExtrasMap = gameExtrasMap,
                            resumableGameProjects = resumableGameProjects,
                            onResumeBigGame = { slug -> viewModel.resumeBigGameBuild(slug) },
                            onBuildOrInstallGameApk = { proj -> viewModel.buildOrInstallGameApk(proj) }
                        )
                    }

                    composable(ROUTE_KNOWLEDGE) {
                        KnowledgeScreen(
                            vaultSearchQuery = vaultQuery,
                            selectedTopic = selectedTopic,
                            allTopics = allTopics,
                            savedNotes = savedNotes,
                            onlineQuery = onlineQuery,
                            isSearchingOnline = isSearchingOnline,
                            onlineResults = onlineResults,
                            onlineError = onlineError,
                            onVaultQueryChange = { viewModel.updateVaultSearchQuery(it) },
                            onSelectTopic = { viewModel.selectTopic(it) },
                            onOnlineQueryChange = { viewModel.updateOnlineQuery(it) },
                            onRequestOnlineSearch = { viewModel.requestOnlineDocSearch(it) },
                            onSaveOnlineResult = { viewModel.saveOnlineResultToVault(it) },
                            onSaveManualNote = { id, title, topic, summary, code, url, source, verified ->
                                viewModel.saveManualNote(id, title, topic, summary, code, url, source, verified)
                            },
                            onToggleNoteVerified = { viewModel.toggleNoteVerified(it) },
                            onDeleteNote = { viewModel.deleteNote(it) },
                            onAskJarvisWithNote = { note ->
                                viewModel.askAboutNote(note)
                                navigateTo(ROUTE_ASSISTANT)
                            },
                            onOpenSourceUrl = { url -> viewModel.requestOpenExternalUrl(url) },
                            onShowMessage = { msg ->
                                scope.launch { snackbarHostState.showSnackbar(msg) }
                            }
                        )
                    }

                    composable(ROUTE_SETTINGS) {
                        SettingsScreen(
                            settings = settings,
                            ttsStatus = ttsStatus,
                            isSpeechRecognizerAvailable = viewModel.voiceInputManager.isAvailable(),
                            hasApiKey = hasApiKey,
                            apiKeyVerification = apiKeyVerification,
                            onSaveApiKey = { viewModel.saveAndVerifyGeminiApiKey(it) },
                            onVerifyApiKey = { viewModel.verifyGeminiApiKey() },
                            onClearApiKey = { viewModel.clearGeminiApiKey() },
                            onToggleDarkHud = { viewModel.setDarkHudTheme(it) },
                            onToggleAutoSpeak = { viewModel.setAutoSpeakReplies(it) },
                            onToggleContinuousVoice = { viewModel.setContinuousVoiceMode(it) },
                            onToggleLiveVoice = { viewModel.setLiveVoiceMode(it) },
                            onSpeechRateChange = { viewModel.setSpeechRate(it) },
                            onVoiceSensitivityChange = { viewModel.setVoiceSensitivity(it) },
                            onTogglePatientListening = { viewModel.setPatientListeningEnabled(it) },
                            onToggleAskOnline = { viewModel.setAskBeforeOnlineSearch(it) },
                            onToggleAskExternal = { viewModel.setAskBeforeExternalApp(it) },
                            onClearChatHistory = { viewModel.clearChatHistory() },
                            onClearKnowledgeVault = { viewModel.clearAllNotes() },
                            onGamesGitHubRepoChange = { repo -> viewModel.setGamesGitHubRepo(repo) }
                        )
                    }
                }
            }
        }
    }
}
