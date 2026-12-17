package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BookmarkAdd
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.MenuBook
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FloatingActionButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.SegmentedButton
import androidx.compose.material3.SegmentedButtonDefaults
import androidx.compose.material3.SingleChoiceSegmentedButtonRow
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.unit.dp
import com.example.data.local.KnowledgeNoteEntity
import com.example.data.remote.DocSearchResult
import com.example.ui.theme.JarvisAmber
import com.example.ui.theme.JarvisEmerald
import com.example.ui.theme.JetBrainsMonoFontFamily

@Composable
fun KnowledgeScreen(
    vaultSearchQuery: String,
    selectedTopic: String,
    allTopics: List<String>,
    savedNotes: List<KnowledgeNoteEntity>,
    onlineQuery: String,
    isSearchingOnline: Boolean,
    onlineResults: List<DocSearchResult>,
    onlineError: String?,
    onVaultQueryChange: (String) -> Unit,
    onSelectTopic: (String) -> Unit,
    onOnlineQueryChange: (String) -> Unit,
    onRequestOnlineSearch: (String) -> Unit,
    onSaveOnlineResult: (DocSearchResult) -> Unit,
    onSaveManualNote: (
        existingId: Long?,
        title: String,
        topic: String,
        summary: String,
        codeSnippet: String,
        sourceUrl: String,
        sourceName: String,
        isVerified: Boolean
    ) -> Unit,
    onToggleNoteVerified: (KnowledgeNoteEntity) -> Unit,
    onDeleteNote: (Long) -> Unit,
    onAskJarvisWithNote: (KnowledgeNoteEntity) -> Unit,
    onOpenSourceUrl: (String) -> Unit,
    onShowMessage: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val clipboard = LocalClipboardManager.current
    var selectedTab by remember { mutableIntStateOf(0) }
    var editingNote by remember { mutableStateOf<KnowledgeNoteEntity?>(null) }
    var showNoteDialog by remember { mutableStateOf(false) }

    if (showNoteDialog) {
        AddEditNoteDialog(
            initialNote = editingNote,
            onDismiss = {
                showNoteDialog = false
                editingNote = null
            },
            onSave = { title, topic, summary, code, url, source, verified ->
                onSaveManualNote(
                    editingNote?.id,
                    title,
                    topic,
                    summary,
                    code,
                    url,
                    source,
                    verified
                )
                showNoteDialog = false
                editingNote = null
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
                .padding(horizontal = 16.dp)
        ) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "নলেজ ও ডকুমেন্টেশন সিস্টেম",
                style = MaterialTheme.typography.titleLarge,
                color = MaterialTheme.colorScheme.primary
            )
            Text(
                text = "অফিসিয়াল ডকস খুঁজুন, লোকাল ভল্টে নোট সেভ করুন এবং যাচাইকৃত তথ্য দিয়ে কোড লিখুন",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            Spacer(modifier = Modifier.height(10.dp))

            SingleChoiceSegmentedButtonRow(modifier = Modifier.fillMaxWidth()) {
                SegmentedButton(
                    selected = selectedTab == 0,
                    onClick = { selectedTab = 0 },
                    shape = SegmentedButtonDefaults.itemShape(index = 0, count = 2),
                    modifier = Modifier.testTag("vault_tab_button")
                ) {
                    Text("লোকাল ভল্ট (${savedNotes.size})")
                }
                SegmentedButton(
                    selected = selectedTab == 1,
                    onClick = { selectedTab = 1 },
                    shape = SegmentedButtonDefaults.itemShape(index = 1, count = 2),
                    modifier = Modifier.testTag("online_docs_tab_button")
                ) {
                    Text("অনলাইন ডকস সার্চ")
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            if (selectedTab == 0) {
                VaultTabContent(
                    searchQuery = vaultSearchQuery,
                    selectedTopic = selectedTopic,
                    allTopics = allTopics,
                    notes = savedNotes,
                    onSearchChange = onVaultQueryChange,
                    onSelectTopic = onSelectTopic,
                    onToggleVerified = onToggleNoteVerified,
                    onEdit = { note ->
                        editingNote = note
                        showNoteDialog = true
                    },
                    onDelete = { onDeleteNote(it.id) },
                    onAskJarvis = onAskJarvisWithNote,
                    onOpenSource = onOpenSourceUrl,
                    onCopyCode = { code ->
                        clipboard.setText(AnnotatedString(code))
                        onShowMessage("কোটলিন কোড কপি হয়েছে।")
                    },
                    onJumpToOnlineSearch = { selectedTab = 1 }
                )
            } else {
                OnlineSearchTabContent(
                    query = onlineQuery,
                    isLoading = isSearchingOnline,
                    results = onlineResults,
                    error = onlineError,
                    onQueryChange = onOnlineQueryChange,
                    onSearch = onRequestOnlineSearch,
                    onSaveResult = onSaveOnlineResult,
                    onOpenUrl = onOpenSourceUrl,
                    onCopyCode = { code ->
                        clipboard.setText(AnnotatedString(code))
                        onShowMessage("কোড কপি হয়েছে।")
                    }
                )
            }
        }

        if (selectedTab == 0) {
            FloatingActionButton(
                onClick = {
                    editingNote = null
                    showNoteDialog = true
                },
                modifier = Modifier
                    .align(Alignment.BottomEnd)
                    .padding(20.dp)
                    .testTag("add_note_fab")
            ) {
                Icon(
                    imageVector = Icons.Rounded.Add,
                    contentDescription = "নতুন নোট যোগ করুন"
                )
            }
        }
    }
}

@Composable
private fun VaultTabContent(
    searchQuery: String,
    selectedTopic: String,
    allTopics: List<String>,
    notes: List<KnowledgeNoteEntity>,
    onSearchChange: (String) -> Unit,
    onSelectTopic: (String) -> Unit,
    onToggleVerified: (KnowledgeNoteEntity) -> Unit,
    onEdit: (KnowledgeNoteEntity) -> Unit,
    onDelete: (KnowledgeNoteEntity) -> Unit,
    onAskJarvis: (KnowledgeNoteEntity) -> Unit,
    onOpenSource: (String) -> Unit,
    onCopyCode: (String) -> Unit,
    onJumpToOnlineSearch: () -> Unit
) {
    Column(modifier = Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = searchQuery,
            onValueChange = onSearchChange,
            placeholder = { Text("সংরক্ষিত নোট, কোড বা সোর্স খুঁজুন...") },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("vault_search_input")
        )

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            allTopics.forEach { topic ->
                FilterChip(
                    selected = selectedTopic == topic,
                    onClick = { onSelectTopic(topic) },
                    label = { Text(topic) }
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        if (notes.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.Rounded.MenuBook,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(44.dp)
                )
                Spacer(modifier = Modifier.height(10.dp))
                Text(
                    text = "লোকাল নলেজ ভল্ট এখনো খালি",
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = "জার্ভিস কখনোই না-শেখা বা না-পরীক্ষিত বিষয় শেখা বলে দাবি করে না। অনলাইন ডকস সার্চ করে অথবা '+' বাটনে নোট যোগ করে শুরু করুন।",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(modifier = Modifier.height(14.dp))
                Button(onClick = onJumpToOnlineSearch) {
                    Icon(Icons.Rounded.Public, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("অনলাইন ডকস সার্চ করুন")
                }
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(bottom = 88.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(notes, key = { it.id }) { note ->
                    SavedNoteCard(
                        note = note,
                        onToggleVerified = { onToggleVerified(note) },
                        onEdit = { onEdit(note) },
                        onDelete = { onDelete(note) },
                        onAskJarvis = { onAskJarvis(note) },
                        onOpenSource = onOpenSource,
                        onCopyCode = onCopyCode
                    )
                }
            }
        }
    }
}

@Composable
private fun SavedNoteCard(
    note: KnowledgeNoteEntity,
    onToggleVerified: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit,
    onAskJarvis: () -> Unit,
    onOpenSource: (String) -> Unit,
    onCopyCode: (String) -> Unit
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f)
                ) {
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = MaterialTheme.shapes.extraSmall
                    ) {
                        Text(
                            text = note.topic,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                    Text(
                        text = note.sourceName,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                Row {
                    IconButton(onClick = onEdit) {
                        Icon(
                            imageVector = Icons.Rounded.Edit,
                            contentDescription = "নোট সম্পাদনা করুন",
                            modifier = Modifier.size(20.dp)
                        )
                    }
                    IconButton(onClick = onDelete) {
                        Icon(
                            imageVector = Icons.Rounded.DeleteOutline,
                            contentDescription = "নোট মুছে ফেলুন",
                            tint = MaterialTheme.colorScheme.error,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            Text(
                text = note.title,
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )

            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = note.summary,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (note.codeSnippet.isNotBlank()) {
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
                                text = "KOTLIN SNIPPET",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.primary
                            )
                            IconButton(onClick = { onCopyCode(note.codeSnippet) }) {
                                Icon(
                                    imageVector = Icons.Rounded.ContentCopy,
                                    contentDescription = "কোড কপি করুন",
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                        Text(
                            text = note.codeSnippet,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = JetBrainsMonoFontFamily
                            )
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                FilterChip(
                    selected = note.isTestedOrVerified,
                    onClick = onToggleVerified,
                    leadingIcon = {
                        Icon(
                            imageVector = if (note.isTestedOrVerified) {
                                Icons.Rounded.VerifiedUser
                            } else {
                                Icons.Rounded.CheckCircle
                            },
                            contentDescription = null,
                            tint = if (note.isTestedOrVerified) JarvisEmerald else JarvisAmber,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    label = {
                        Text(
                            text = if (note.isTestedOrVerified) "যাচাইকৃত (Verified)" else "অপরীক্ষিত (Not Tested)",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                )

                AssistChip(
                    onClick = onAskJarvis,
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                    },
                    label = { Text("জার্ভিসে ব্যবহার করুন") }
                )

                if (note.sourceUrl.isNotBlank()) {
                    AssistChip(
                        onClick = { onOpenSource(note.sourceUrl) },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Rounded.OpenInNew,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                        },
                        label = { Text("সোর্স লিংক") }
                    )
                }
            }
        }
    }
}

@Composable
private fun OnlineSearchTabContent(
    query: String,
    isLoading: Boolean,
    results: List<DocSearchResult>,
    error: String?,
    onQueryChange: (String) -> Unit,
    onSearch: (String) -> Unit,
    onSaveResult: (DocSearchResult) -> Unit,
    onOpenUrl: (String) -> Unit,
    onCopyCode: (String) -> Unit
) {
    val quickTopics = listOf("Kotlin Coroutines", "Kotlin Flow", "Jetpack Compose State", "Room DAO", "Null Safety")

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                placeholder = { Text("টপিক বা https:// ডক URL লিখুন...") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Search),
                keyboardActions = KeyboardActions(onSearch = { onSearch(query) }),
                modifier = Modifier
                    .weight(1f)
                    .testTag("online_docs_query_input")
            )
            Button(
                onClick = { onSearch(query) },
                enabled = !isLoading && query.isNotBlank(),
                modifier = Modifier.testTag("online_docs_search_button")
            ) {
                Text("খুঁজুন")
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            quickTopics.forEach { topic ->
                AssistChip(
                    onClick = {
                        onQueryChange(topic)
                        onSearch(topic)
                    },
                    label = { Text(topic, style = MaterialTheme.typography.bodySmall) }
                )
            }
        }

        if (isLoading) {
            Spacer(modifier = Modifier.height(10.dp))
            LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "অফিসিয়াল ডকুমেন্টেশন ও ডেভেলপার সোর্স থেকে তথ্য সংগ্রহ করা হচ্ছে...",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary
            )
        }

        if (error != null) {
            Spacer(modifier = Modifier.height(10.dp))
            Surface(
                color = MaterialTheme.colorScheme.errorContainer,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Icon(
                        imageVector = Icons.Rounded.ErrorOutline,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onErrorContainer
                    )
                    Text(
                        text = error,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onErrorContainer,
                        modifier = Modifier.weight(1f)
                    )
                    OutlinedButton(onClick = { onSearch(query) }) {
                        Text("আবার চেষ্টা")
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (results.isEmpty() && !isLoading && error == null) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Icon(
                    imageVector = Icons.Rounded.Public,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.size(42.dp)
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "অনলাইন অফিসিয়াল ডকুমেন্টেশন সার্চ",
                    style = MaterialTheme.typography.titleMedium
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "ফ্রি kotlinlang.org, developer.android.com এবং Stack Overflow পাবলিক API থেকে তথ্য এনে লোকাল ভল্টে সংরক্ষণ করা যাবে। প্রতিটি অনলাইন সার্চের আগে অনুমতি নেওয়া হয়।",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize()
            ) {
                items(results, key = { it.sourceUrl }) { item ->
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceContainer
                        ),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Surface(
                                    color = MaterialTheme.colorScheme.primaryContainer,
                                    shape = MaterialTheme.shapes.extraSmall
                                ) {
                                    Text(
                                        text = "${item.sourceName} • ${item.topic}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                                    )
                                }
                                Text(
                                    text = "অপরীক্ষিত সোর্স",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = JarvisAmber
                                )
                            }

                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = item.title,
                                style = MaterialTheme.typography.titleMedium
                            )
                            Spacer(modifier = Modifier.height(4.dp))
                            Text(
                                text = item.summary,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            if (item.codeSnippet.isNotBlank()) {
                                Spacer(modifier = Modifier.height(8.dp))
                                Surface(
                                    color = MaterialTheme.colorScheme.surfaceContainerLowest,
                                    shape = MaterialTheme.shapes.small
                                ) {
                                    Column(modifier = Modifier.padding(10.dp)) {
                                        Row(
                                            modifier = Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.SpaceBetween,
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Text(
                                                text = "EXTRACTED CODE",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = MaterialTheme.colorScheme.primary
                                            )
                                            IconButton(onClick = { onCopyCode(item.codeSnippet) }) {
                                                Icon(
                                                    imageVector = Icons.Rounded.ContentCopy,
                                                    contentDescription = "কোড কপি করুন",
                                                    modifier = Modifier.size(18.dp)
                                                )
                                            }
                                        }
                                        Text(
                                            text = item.codeSnippet,
                                            style = MaterialTheme.typography.bodySmall.copy(
                                                fontFamily = JetBrainsMonoFontFamily
                                            )
                                        )
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(10.dp))
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = { onSaveResult(item) },
                                    modifier = Modifier.weight(1f)
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.BookmarkAdd,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(6.dp))
                                    Text("ভল্টে সেভ করুন")
                                }
                                OutlinedButton(
                                    onClick = { onOpenUrl(item.sourceUrl) }
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.OpenInNew,
                                        contentDescription = null,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("সোর্স")
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun AddEditNoteDialog(
    initialNote: KnowledgeNoteEntity?,
    onDismiss: () -> Unit,
    onSave: (
        title: String,
        topic: String,
        summary: String,
        codeSnippet: String,
        sourceUrl: String,
        sourceName: String,
        isVerified: Boolean
    ) -> Unit
) {
    var title by remember { mutableStateOf(initialNote?.title.orEmpty()) }
    var topic by remember { mutableStateOf(initialNote?.topic ?: "Kotlin") }
    var summary by remember { mutableStateOf(initialNote?.summary.orEmpty()) }
    var codeSnippet by remember { mutableStateOf(initialNote?.codeSnippet.orEmpty()) }
    var sourceUrl by remember { mutableStateOf(initialNote?.sourceUrl.orEmpty()) }
    var sourceName by remember { mutableStateOf(initialNote?.sourceName ?: "Local Note") }
    var isVerified by remember { mutableStateOf(initialNote?.isTestedOrVerified ?: false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Text(if (initialNote == null) "নতুন নলেজ নোট" else "নোট সম্পাদনা")
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    label = { Text("শিরোনাম *") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = topic,
                    onValueChange = { topic = it },
                    label = { Text("টপিক (যেমন Kotlin, Compose, Room)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = summary,
                    onValueChange = { summary = it },
                    label = { Text("সারসংক্ষেপ / ব্যাখ্যা *") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = codeSnippet,
                    onValueChange = { codeSnippet = it },
                    label = { Text("কোটলিন কোড (ঐচ্ছিক)") },
                    minLines = 3,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = sourceUrl,
                    onValueChange = { sourceUrl = it },
                    label = { Text("সোর্স লিংক (URL)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = sourceName,
                    onValueChange = { sourceName = it },
                    label = { Text("সোর্সের নাম") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Checkbox(
                        checked = isVerified,
                        onCheckedChange = { isVerified = it }
                    )
                    Text(
                        text = "আমি এই কোড/তথ্য নিজে পরীক্ষা করে যাচাই করেছি",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    onSave(title, topic, summary, codeSnippet, sourceUrl, sourceName, isVerified)
                },
                enabled = title.isNotBlank() && summary.isNotBlank()
            ) {
                Text("সংরক্ষণ")
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text("বাতিল")
            }
        }
    )
}
