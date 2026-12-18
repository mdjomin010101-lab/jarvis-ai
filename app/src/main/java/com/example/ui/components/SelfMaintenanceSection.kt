package com.example.ui.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.Backup
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.Lightbulb
import androidx.compose.material.icons.rounded.OpenInBrowser
import androidx.compose.material.icons.rounded.Restore
import androidx.compose.material.icons.rounded.SystemUpdateAlt
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.agent.BackupRecord
import com.example.agent.DetectedProblem
import com.example.agent.FeatureSuggestion
import com.example.agent.MaintenanceStatus
import com.example.data.local.GitHubRepoConfig
import com.example.ui.theme.JarvisAmber
import com.example.ui.theme.JarvisCyan
import com.example.ui.theme.JarvisEmerald
import com.example.ui.theme.JetBrainsMonoFontFamily

@Composable
fun SelfMaintenanceSection(
    maintenanceStatus: MaintenanceStatus,
    detectedProblems: List<DetectedProblem>,
    pendingSuggestion: FeatureSuggestion?,
    backups: List<BackupRecord>,
    gitHubConfig: GitHubRepoConfig,
    onRequestSelfUpdate: (String) -> Unit,
    onCheckFeatureSuggestion: () -> Unit,
    onAcceptSuggestion: () -> Unit,
    onDeclineSuggestion: () -> Unit,
    onRunDiagnostics: () -> Unit,
    onApproveFixProblem: (DetectedProblem) -> Unit,
    onDismissProblem: (DetectedProblem) -> Unit,
    onCreateManualBackup: () -> Unit,
    onRestoreBackup: (BackupRecord) -> Unit,
    onOpenUrl: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    var updateInput by remember { mutableStateOf("") }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        // Pending Online Feature Suggestion (Rule 8)
        pendingSuggestion?.let { sug ->
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, JarvisCyan.copy(alpha = 0.65f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.Lightbulb, contentDescription = null, tint = JarvisCyan)
                        Text("নতুন ফিচার সাজেশন: ${sug.title}", style = MaterialTheme.typography.titleSmall)
                    }
                    Text(sug.simpleDescription, style = MaterialTheme.typography.bodySmall)
                    Text(
                        text = "Should I add this? (আপনার \"Yes\" অনুমতি ছাড়া যোগ করা হবে না)",
                        style = MaterialTheme.typography.labelSmall,
                        color = JarvisCyan
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = onAcceptSuggestion,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("accept_suggestion_yes")
                        ) {
                            Text("Yes (যোগ করো)")
                        }
                        OutlinedButton(
                            onClick = onDeclineSuggestion,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("decline_suggestion_no")
                        ) {
                            Text("No (দরকার নেই)")
                        }
                    }
                }
            }
        }

        // Detected App Problems (Rule 9)
        if (detectedProblems.isNotEmpty()) {
            val topProblem = detectedProblems.first()
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceContainer),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.7f)),
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.BugReport, contentDescription = null, tint = MaterialTheme.colorScheme.error)
                        Text("সমস্যা পাওয়া গেছে: ${topProblem.title}", style = MaterialTheme.typography.titleSmall)
                    }
                    Text(topProblem.simpleExplanation, style = MaterialTheme.typography.bodySmall)
                    if (topProblem.suspectedFile.isNotBlank()) {
                        Text(
                            text = "ফাইল: ${topProblem.suspectedFile}",
                            style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Button(
                            onClick = { onApproveFixProblem(topProblem) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .testTag("approve_fix_problem_yes")
                        ) {
                            Text("Yes (ঠিক করো)")
                        }
                        OutlinedButton(
                            onClick = { onDismissProblem(topProblem) },
                            modifier = Modifier
                                .weight(1f)
                                .testTag("dismiss_fix_problem_no")
                        ) {
                            Text("No (বাদ দাও)")
                        }
                    }
                }
            }
        }

        // Self-Updating & Backups Card (Rule 7 & Rule 10)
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
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Rounded.SystemUpdateAlt, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                        Text("নিজেকে আপডেট, ব্যাকআপ ও ডায়াগনস্টিকস", style = MaterialTheme.typography.titleMedium)
                    }
                    Surface(
                        color = if (gitHubConfig.isConfigured) JarvisEmerald.copy(alpha = 0.14f) else JarvisAmber.copy(alpha = 0.14f),
                        shape = MaterialTheme.shapes.extraSmall
                    ) {
                        Text(
                            text = if (gitHubConfig.isConfigured) gitHubConfig.repoFullName else "GitHub required",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (gitHubConfig.isConfigured) JarvisEmerald else JarvisAmber,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }

                when (maintenanceStatus) {
                    MaintenanceStatus.Idle -> {
                        Text(
                            text = "যেকোনো আপডেটের আগে জার্ভিস ব্যাকআপ নেয়, সংযুক্ত GitHub রিপোতে কোড পরিবর্তন ও পুশ করে এবং বিল্ড শেষ হওয়া পর্যন্ত অপেক্ষা করে ফলাফল জানায়।",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    is MaintenanceStatus.Working -> {
                        Text(
                            text = maintenanceStatus.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = JarvisCyan
                        )
                        LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    }
                    is MaintenanceStatus.Finished -> {
                        Surface(
                            color = JarvisEmerald.copy(alpha = 0.14f),
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Column(
                                modifier = Modifier.padding(10.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp)
                            ) {
                                Text(
                                    text = maintenanceStatus.message,
                                    style = MaterialTheme.typography.titleSmall,
                                    color = JarvisEmerald
                                )
                                Text(
                                    text = maintenanceStatus.simpleSummary,
                                    style = MaterialTheme.typography.bodySmall
                                )
                                if (maintenanceStatus.linkUrl.isNotBlank()) {
                                    OutlinedButton(onClick = { onOpenUrl(maintenanceStatus.linkUrl) }) {
                                        Icon(Icons.Rounded.OpenInBrowser, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(modifier = Modifier.size(6.dp))
                                        Text("GitHub APK বিল্ড দেখুন")
                                    }
                                }
                            }
                        }
                    }
                    is MaintenanceStatus.Failed -> {
                        Text(
                            text = maintenanceStatus.message,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                }

                OutlinedTextField(
                    value = updateInput,
                    onValueChange = { updateInput = it },
                    label = { Text("কী নতুন ফিচার বা আপডেট চান?") },
                    placeholder = { Text("যেমন: ভয়েস কমান্ড শর্টকাট বা ডেট-টাইম হেল্পার যোগ করো") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("self_update_input")
                )

                Button(
                    onClick = {
                        if (updateInput.isNotBlank()) {
                            onRequestSelfUpdate(updateInput)
                            updateInput = ""
                        }
                    },
                    enabled = updateInput.isNotBlank() && maintenanceStatus !is MaintenanceStatus.Working,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("request_self_update_button")
                ) {
                    Icon(Icons.Rounded.AutoFixHigh, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(modifier = Modifier.size(6.dp))
                    Text(
                        if (maintenanceStatus is MaintenanceStatus.Working) {
                            "Updating & Waiting for Build..."
                        } else {
                            "Start Self-Update (Backup, Push & Build)"
                        }
                    )
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    OutlinedButton(onClick = onCheckFeatureSuggestion) {
                        Text("ফিচার সাজেশন")
                    }
                    OutlinedButton(onClick = onRunDiagnostics) {
                        Text("সমস্যা খুঁজুন")
                    }
                    OutlinedButton(onClick = onCreateManualBackup) {
                        Icon(Icons.Rounded.Backup, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.size(4.dp))
                        Text("ব্যাকআপ নিন")
                    }
                }

                if (backups.isNotEmpty()) {
                    Text("সংরক্ষিত ব্যাকআপ:", style = MaterialTheme.typography.labelMedium)
                    backups.take(3).forEach { bk ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(bk.label, style = MaterialTheme.typography.bodySmall)
                                Text(
                                    text = if (bk.gitBranchName.isNotBlank()) "${bk.id} • ${bk.gitBranchName}" else bk.id,
                                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = JetBrainsMonoFontFamily),
                                    color = JarvisAmber
                                )
                            }
                            OutlinedButton(onClick = { onRestoreBackup(bk) }) {
                                Icon(Icons.Rounded.Restore, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.size(4.dp))
                                Text("রিস্টোর")
                            }
                        }
                    }
                }
            }
        }
    }
}
