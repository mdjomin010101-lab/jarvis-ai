package com.example

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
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
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.rounded.AutoStories
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Tune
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
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import com.example.ui.JarvisViewModel
import com.example.ui.components.ExternalAppPermissionDialog
import com.example.ui.components.OnlineSearchPermissionDialog
import com.example.ui.screens.AssistantScreen
import com.example.ui.screens.KnowledgeScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.theme.JarvisAiTheme
import kotlinx.coroutines.launch

const val ROUTE_ASSISTANT = "assistant"
const val ROUTE_KNOWLEDGE = "knowledge"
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
    val streamingReplyText by viewModel.streamingReplyText.collectAsStateWithLifecycle()
    val assistantError by viewModel.assistantError.collectAsStateWithLifecycle()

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

    // If user disabled external-app prompt in settings, launch directly when requested
    LaunchedEffect(pendingExternalUrl, pendingExternalDesc) {
        val url = pendingExternalUrl
        if (url != null && pendingExternalDesc == null) {
            viewModel.consumePendingExternalUrl()?.let(::openUrlSafely)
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
                viewModel.consumePendingExternalUrl()?.let(::openUrlSafely)
            },
            onDismiss = { viewModel.dismissExternalUrlPrompt() }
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
                            streamingReplyText = streamingReplyText,
                            assistantError = assistantError,
                            hasApiKey = hasApiKey,
                            onOpenSettings = { navigateTo(ROUTE_SETTINGS) },
                            onStartOrInterruptVoice = { viewModel.startOrInterruptVoiceSession() },
                            onStopVoice = { viewModel.stopBanglaVoiceInput() },
                            onClearVoiceError = { viewModel.clearVoiceError() },
                            onSendMessage = { viewModel.sendUserMessage(it) },
                            onSpeakMessage = { viewModel.speakMessage(it) },
                            onStopSpeaking = { viewModel.stopSpeaking() },
                            onClearError = { viewModel.clearAssistantError() },
                            onClearHistory = { viewModel.clearChatHistory() },
                            onShowMessage = { msg ->
                                scope.launch { snackbarHostState.showSnackbar(msg) }
                            }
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
                            onToggleAskOnline = { viewModel.setAskBeforeOnlineSearch(it) },
                            onToggleAskExternal = { viewModel.setAskBeforeExternalApp(it) },
                            onClearChatHistory = { viewModel.clearChatHistory() },
                            onClearKnowledgeVault = { viewModel.clearAllNotes() }
                        )
                    }
                }
            }
        }
    }
}
