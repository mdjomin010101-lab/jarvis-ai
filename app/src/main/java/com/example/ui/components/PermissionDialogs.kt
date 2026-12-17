package com.example.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.Public
import androidx.compose.material.icons.rounded.Security
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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

@Composable
fun OnlineSearchPermissionDialog(
    query: String,
    onConfirm: (rememberChoice: Boolean) -> Unit,
    onDismiss: () -> Unit
) {
    var rememberForSession by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.Public,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = {
            Text(
                text = "অনলাইন ডকুমেন্টেশন সার্চ অনুমতি",
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column {
                Text(
                    text = "জার্ভিস AI নিচের বিষয়ে অফিসিয়াল ডকুমেন্টেশন (kotlinlang.org, developer.android.com) ও Stack Overflow থেকে অনলাইনে তথ্য খুঁজতে চায়:",
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = "“$query”",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary
                )
                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Checkbox(
                        checked = rememberForSession,
                        onCheckedChange = { rememberForSession = it }
                    )
                    Text(
                        text = "ভবিষ্যতে জিজ্ঞাসা না করে সরাসরি অনলাইন সার্চ চালু রাখুন",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(rememberForSession) },
                modifier = Modifier.testTag("confirm_online_search_button")
            ) {
                Text("অনুমতি দিন")
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("cancel_online_search_button")
            ) {
                Text("বাতিল")
            }
        }
    )
}

@Composable
fun ExternalAppPermissionDialog(
    url: String,
    description: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.OpenInNew,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.tertiary
            )
        },
        title = {
            Text(
                text = "বাহ্যিক অ্যাপ খোলার অনুমতি",
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Column {
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium
                )
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = url,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(vertical = 4.dp)
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                modifier = Modifier.testTag("confirm_external_app_button")
            ) {
                Text("খুলুন")
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("cancel_external_app_button")
            ) {
                Text("বাতিল")
            }
        }
    )
}

@Composable
fun MicRationaleDialog(
    onConfirm: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        icon = {
            Icon(
                imageVector = Icons.Rounded.Security,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary
            )
        },
        title = {
            Text(
                text = "মাইক্রোফোন অনুমতি প্রয়োজন",
                style = MaterialTheme.typography.titleLarge
            )
        },
        text = {
            Text(
                text = "বাংলায় ভয়েস কমান্ড শোনার জন্য জার্ভিস AI-কে আপনার ডিভাইসের মাইক্রোফোন ব্যবহারের অনুমতি দিতে হবে। অডিও শুধুমাত্র স্পিচ-টু-টেক্সটের জন্য ব্যবহৃত হয়।",
                style = MaterialTheme.typography.bodyMedium
            )
        },
        confirmButton = {
            Button(
                onClick = onConfirm,
                modifier = Modifier.testTag("confirm_mic_rationale_button")
            ) {
                Text("অনুমতি দিন")
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text("এখন নয়")
            }
        }
    )
}
