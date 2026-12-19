package com.example.ui.components

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.InstallMobile
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.agent.BuiltWebProject
import com.example.agent.GameApkBuildState
import com.example.agent.GameProjectExtras
import com.example.ui.theme.JarvisAmber

/**
 * Shared Play & Check, Download (ZIP for big games, HTML for small games), and Install APK
 * buttons displayed on screen for every finished game without ever auto-downloading.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun GameActionButtonsRow(
    project: BuiltWebProject,
    extras: GameProjectExtras?,
    onPlay: () -> Unit,
    onDownload: (String) -> Unit,
    onBuildOrInstallApk: () -> Unit,
    modifier: Modifier = Modifier
) {
    val isBig = extras?.isBigGame == true
    val downloadUrl = if (isBig) {
        extras?.zipDownloadUrl?.takeIf { it.isNotBlank() } ?: "${project.url}?zip=1"
    } else {
        project.downloadUrl
    }
    val downloadLabel = if (isBig) "Download ZIP" else "Download"
    val apkState = extras?.apkState ?: GameApkBuildState.Idle

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Button(
                onClick = onPlay,
                modifier = Modifier.testTag("play_game_button_${project.slug}")
            ) {
                Icon(Icons.Rounded.PlayArrow, contentDescription = "Play and check", modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Play and check")
            }

            OutlinedButton(
                onClick = { onDownload(downloadUrl) },
                modifier = Modifier.testTag("download_game_button_${project.slug}")
            ) {
                Icon(Icons.Rounded.Download, contentDescription = downloadLabel, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(6.dp))
                Text(downloadLabel)
            }

            when (apkState) {
                is GameApkBuildState.Building -> {
                    OutlinedButton(
                        onClick = {},
                        enabled = false,
                        modifier = Modifier.testTag("install_apk_button_${project.slug}")
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(14.dp), strokeWidth = 2.dp)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Building APK...")
                    }
                }
                is GameApkBuildState.Ready -> {
                    Button(
                        onClick = onBuildOrInstallApk,
                        modifier = Modifier.testTag("install_apk_button_${project.slug}")
                    ) {
                        Icon(Icons.Rounded.InstallMobile, contentDescription = "Install APK", modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Install APK")
                    }
                }
                is GameApkBuildState.TooLarge -> {
                    OutlinedButton(
                        onClick = onBuildOrInstallApk,
                        enabled = false,
                        modifier = Modifier.testTag("install_apk_button_${project.slug}")
                    ) {
                        Text("APK > 2 GB Limit")
                    }
                }
                else -> {
                    OutlinedButton(
                        onClick = onBuildOrInstallApk,
                        modifier = Modifier.testTag("install_apk_button_${project.slug}")
                    ) {
                        Icon(Icons.Rounded.InstallMobile, contentDescription = "Install APK", modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Install APK")
                    }
                }
            }
        }

        when (apkState) {
            is GameApkBuildState.Building -> {
                Text(
                    text = apkState.statusText,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            is GameApkBuildState.TooLarge -> {
                Text(
                    text = apkState.reason,
                    style = MaterialTheme.typography.labelSmall,
                    color = JarvisAmber
                )
            }
            is GameApkBuildState.Failed -> {
                Text(
                    text = apkState.errorMessage,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            else -> Unit
        }
    }
}
