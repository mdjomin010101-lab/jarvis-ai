package com.example.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.net.Uri
import android.widget.MediaController
import android.widget.VideoView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AudioFile
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.AutoFixHigh
import androidx.compose.material.icons.rounded.CleaningServices
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.MovieCreation
import androidx.compose.material.icons.rounded.OpenInNew
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Share
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material.icons.rounded.VideoFile
import androidx.compose.material.icons.rounded.Videocam
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.example.data.local.ChatMessageEntity
import com.example.data.local.MediaAttachmentHelper
import com.example.data.local.PendingAttachment
import com.example.ui.MediaActionMode
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun ChatAttachmentPreviewBar(
    pendingAttachment: PendingAttachment?,
    mediaActionMode: MediaActionMode,
    onClearAttachment: () -> Unit,
    onSelectMode: (MediaActionMode) -> Unit,
    onQuickRunEdit: (String, MediaActionMode) -> Unit,
    modifier: Modifier = Modifier
) {
    if (pendingAttachment == null && mediaActionMode == MediaActionMode.AUTO) return

    Column(
        modifier = modifier
            .fillMaxWidth()
            .padding(bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (pendingAttachment != null) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)),
                shape = MaterialTheme.shapes.small,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("pending_attachment_card")
            ) {
                Row(
                    modifier = Modifier.padding(start = 10.dp, top = 6.dp, bottom = 6.dp, end = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    if (pendingAttachment.kind == "image") {
                        LocalImageThumbnail(
                            filePath = pendingAttachment.filePath,
                            modifier = Modifier
                                .size(48.dp)
                                .clip(RoundedCornerShape(8.dp))
                        )
                    } else {
                        val icon = when (pendingAttachment.kind) {
                            "video" -> Icons.Rounded.VideoFile
                            "audio" -> Icons.Rounded.AudioFile
                            else -> Icons.Rounded.Description
                        }
                        Surface(
                            color = MaterialTheme.colorScheme.primaryContainer,
                            shape = RoundedCornerShape(8.dp),
                            modifier = Modifier.size(44.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = icon,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onPrimaryContainer
                                )
                            }
                        }
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = pendingAttachment.displayName,
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "${pendingAttachment.kind.uppercase()} • ${MediaAttachmentHelper.formatBytes(pendingAttachment.sizeBytes)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }

                    IconButton(
                        onClick = onClearAttachment,
                        modifier = Modifier.testTag("clear_attachment_button")
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "সংযুক্তি সরান",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            if (pendingAttachment.kind == "image") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    AssistChip(
                        onClick = {
                            onQuickRunEdit(
                                "ছবিটির কোয়ালিটি উন্নত করো, নয়েজ রিমুভ করে পরিষ্কার ও ঝকঝকে করো",
                                MediaActionMode.EDIT_IMAGE
                            )
                        },
                        leadingIcon = {
                            Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        label = { Text("কোয়ালিটি বাড়ান", style = MaterialTheme.typography.labelMedium) }
                    )
                    AssistChip(
                        onClick = {
                            onQuickRunEdit(
                                "ছবি থেকে নয়েজ ও ব্লার দূর করে পরিষ্কার ও শার্প করো",
                                MediaActionMode.EDIT_IMAGE
                            )
                        },
                        leadingIcon = {
                            Icon(Icons.Rounded.CleaningServices, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        label = { Text("নয়েজ রিমুভ", style = MaterialTheme.typography.labelMedium) }
                    )
                    FilterChip(
                        selected = mediaActionMode == MediaActionMode.EDIT_IMAGE,
                        onClick = {
                            onSelectMode(
                                if (mediaActionMode == MediaActionMode.EDIT_IMAGE) MediaActionMode.AUTO else MediaActionMode.EDIT_IMAGE
                            )
                        },
                        leadingIcon = {
                            Icon(Icons.Rounded.AutoFixHigh, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        label = { Text("ছবি এডিট", style = MaterialTheme.typography.labelMedium) }
                    )
                    FilterChip(
                        selected = mediaActionMode == MediaActionMode.CREATE_VIDEO,
                        onClick = {
                            onSelectMode(
                                if (mediaActionMode == MediaActionMode.CREATE_VIDEO) MediaActionMode.AUTO else MediaActionMode.CREATE_VIDEO
                            )
                        },
                        leadingIcon = {
                            Icon(Icons.Rounded.MovieCreation, contentDescription = null, modifier = Modifier.size(16.dp))
                        },
                        label = { Text("ভিডিও বানান", style = MaterialTheme.typography.labelMedium) }
                    )
                    FilterChip(
                        selected = mediaActionMode == MediaActionMode.ASK_ABOUT_MEDIA,
                        onClick = {
                            onSelectMode(
                                if (mediaActionMode == MediaActionMode.ASK_ABOUT_MEDIA) MediaActionMode.AUTO else MediaActionMode.ASK_ABOUT_MEDIA
                            )
                        },
                        label = { Text("জিজ্ঞাসা করুন", style = MaterialTheme.typography.labelMedium) }
                    )
                }
            }
        } else if (mediaActionMode == MediaActionMode.CREATE_VIDEO || mediaActionMode == MediaActionMode.CREATE_IMAGE) {
            Surface(
                color = MaterialTheme.colorScheme.primaryContainer,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(
                        text = if (mediaActionMode == MediaActionMode.CREATE_VIDEO) {
                            "🎬 ভিডিও তৈরি মোড: প্রম্পট লিখে Send চাপুন"
                        } else {
                            "🖼️ ছবি তৈরি মোড: প্রম্পট লিখে Send চাপুন"
                        },
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = { onSelectMode(MediaActionMode.AUTO) }) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "মোড বাতিল করুন",
                            tint = MaterialTheme.colorScheme.onPrimaryContainer
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AttachmentPickerSheet(
    onDismiss: () -> Unit,
    onPickImage: () -> Unit,
    onPickVideo: () -> Unit,
    onPickAudio: () -> Unit,
    onPickAnyFile: () -> Unit,
    onSelectVideoGenMode: () -> Unit,
    onSelectImageGenMode: () -> Unit
) {
    ModalBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Text(
                text = "ফাইল বা মিডিয়া পাঠান / তৈরি করুন",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(horizontal = 8.dp, vertical = 6.dp)
            )
            ListItem(
                headlineContent = { Text("ছবি (Image)") },
                supportingContent = { Text("ছবি বিশ্লেষণ, নয়েজ রিমুভ, কোয়ালিটি উন্নত বা ভিডিও তৈরি") },
                leadingContent = { Icon(Icons.Rounded.Image, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        onDismiss()
                        onPickImage()
                    }
                    .testTag("pick_image_option")
            )
            ListItem(
                headlineContent = { Text("ভিডিও (Video)") },
                supportingContent = { Text("ভিডিও দেখে বাংলা বা ইংরেজিতে উত্তর") },
                leadingContent = { Icon(Icons.Rounded.Videocam, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        onDismiss()
                        onPickVideo()
                    }
                    .testTag("pick_video_option")
            )
            ListItem(
                headlineContent = { Text("অডিও (Audio)") },
                supportingContent = { Text("ভয়েস বা অডিও শুনে বিশ্লেষণ ও প্রশ্নোত্তর") },
                leadingContent = { Icon(Icons.Rounded.AudioFile, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        onDismiss()
                        onPickAudio()
                    }
                    .testTag("pick_audio_option")
            )
            ListItem(
                headlineContent = { Text("যেকোনো ফাইল / ডকুমেন্ট (PDF, TXT, Code, DOCX)") },
                supportingContent = { Text("ফোন থেকে ডকুমেন্ট বা কোড ফাইল পাঠান") },
                leadingContent = { Icon(Icons.Rounded.Description, contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        onDismiss()
                        onPickAnyFile()
                    }
                    .testTag("pick_file_option")
            )
            ListItem(
                headlineContent = { Text("প্রম্পট থেকে ভিডিও তৈরি (Gemini Veo)") },
                supportingContent = { Text("লিখে দিলে জার্ভিস নতুন ভিডিও বানিয়ে দেবে") },
                leadingContent = { Icon(Icons.Rounded.MovieCreation, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary) },
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        onDismiss()
                        onSelectVideoGenMode()
                    }
                    .testTag("create_video_mode_option")
            )
            ListItem(
                headlineContent = { Text("প্রম্পট থেকে ছবি তৈরি (Gemini Image)") },
                supportingContent = { Text("লিখে দিলে জার্ভিস নতুন ছবি এঁকে দেবে") },
                leadingContent = { Icon(Icons.Rounded.AutoFixHigh, contentDescription = null, tint = MaterialTheme.colorScheme.tertiary) },
                modifier = Modifier
                    .clip(RoundedCornerShape(12.dp))
                    .clickable {
                        onDismiss()
                        onSelectImageGenMode()
                    }
                    .testTag("create_image_mode_option")
            )
        }
    }
}

@Composable
fun ChatMediaAttachmentCard(
    message: ChatMessageEntity,
    onSaveMedia: (ChatMessageEntity) -> Unit,
    onShareMedia: (ChatMessageEntity) -> Unit,
    onOpenMedia: (ChatMessageEntity) -> Unit
) {
    val path = message.attachmentPath ?: return
    val kind = message.attachmentKind ?: return
    val fileExists = remember(path) { File(path).exists() }
    if (!fileExists) return

    var showFullImage by remember { mutableStateOf(false) }
    var showVideoPlayer by remember { mutableStateOf(false) }

    val isImage = kind == "image" || kind == "generated_image"
    val isVideo = kind == "video" || kind == "generated_video"
    val isAudio = kind == "audio"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(top = 6.dp, bottom = 6.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        when {
            isImage -> {
                LocalImageThumbnail(
                    filePath = path,
                    maxDimension = 1280,
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 140.dp, max = 280.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .clickable { showFullImage = true }
                )
            }

            isVideo -> {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(190.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Color.Black.copy(alpha = 0.75f))
                        .clickable { showVideoPlayer = true },
                    contentAlignment = Alignment.Center
                ) {
                    LocalVideoThumbnail(
                        filePath = path,
                        modifier = Modifier.fillMaxSize()
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.9f),
                        shape = CircleShape,
                        modifier = Modifier.size(54.dp)
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Rounded.PlayArrow,
                                contentDescription = "ভিডিও চালান",
                                tint = MaterialTheme.colorScheme.onPrimary,
                                modifier = Modifier.size(32.dp)
                            )
                        }
                    }
                    Surface(
                        color = Color.Black.copy(alpha = 0.6f),
                        shape = RoundedCornerShape(6.dp),
                        modifier = Modifier
                            .align(Alignment.BottomStart)
                            .padding(8.dp)
                    ) {
                        Text(
                            text = message.attachmentName ?: "video.mp4",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }
                }
            }

            isAudio -> {
                InlineAudioAttachmentRow(
                    filePath = path,
                    fileName = message.attachmentName ?: "audio"
                )
            }

            else -> {
                Surface(
                    onClick = { onOpenMedia(message) },
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Description,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.primary
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = message.attachmentName ?: "ফাইল",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = message.attachmentMimeType ?: "file",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Icon(
                            imageVector = Icons.Rounded.OpenInNew,
                            contentDescription = "ফাইল খুলুন",
                            tint = MaterialTheme.colorScheme.primary,
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }
        }

        if (isImage || isVideo || kind == "generated_image" || kind == "generated_video") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                OutlinedButton(
                    onClick = { onSaveMedia(message) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("save_media_${message.id}")
                ) {
                    Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("সেভ (Save)", maxLines = 1)
                }
                OutlinedButton(
                    onClick = { onShareMedia(message) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("share_media_${message.id}")
                ) {
                    Icon(Icons.Rounded.Share, contentDescription = null, modifier = Modifier.size(18.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("শেয়ার (Share)", maxLines = 1)
                }
            }
        }
    }

    if (showFullImage) {
        Dialog(
            onDismissRequest = { showFullImage = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                color = Color.Black,
                modifier = Modifier.fillMaxSize()
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    LocalImageThumbnail(
                        filePath = path,
                        maxDimension = 2048,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(16.dp)
                    )
                    IconButton(
                        onClick = { showFullImage = false },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(16.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "বন্ধ করুন",
                            tint = Color.White
                        )
                    }
                }
            }
        }
    }

    if (showVideoPlayer) {
        Dialog(
            onDismissRequest = { showVideoPlayer = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Surface(
                color = Color.Black,
                modifier = Modifier.fillMaxSize()
            ) {
                Box(modifier = Modifier.fillMaxSize()) {
                    AndroidView(
                        factory = { ctx ->
                            VideoView(ctx).apply {
                                val controller = MediaController(ctx)
                                controller.setAnchorView(this)
                                setMediaController(controller)
                                setVideoURI(Uri.fromFile(File(path)))
                                setOnPreparedListener { mp ->
                                    mp.isLooping = true
                                    start()
                                }
                            }
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .align(Alignment.Center)
                    )
                    IconButton(
                        onClick = { showVideoPlayer = false },
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(16.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Close,
                            contentDescription = "ভিডিও প্লেয়ার বন্ধ করুন",
                            tint = Color.White
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun InlineAudioAttachmentRow(
    filePath: String,
    fileName: String
) {
    var isPlaying by remember { mutableStateOf(false) }
    var player by remember { mutableStateOf<MediaPlayer?>(null) }

    DisposableEffect(filePath) {
        onDispose {
            runCatching {
                player?.stop()
                player?.release()
            }
            player = null
        }
    }

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        shape = RoundedCornerShape(10.dp),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            IconButton(
                onClick = {
                    if (isPlaying) {
                        runCatching {
                            player?.stop()
                            player?.release()
                        }
                        player = null
                        isPlaying = false
                    } else {
                        runCatching {
                            val mp = MediaPlayer().apply {
                                setDataSource(filePath)
                                prepare()
                                setOnCompletionListener {
                                    isPlaying = false
                                    release()
                                    player = null
                                }
                                start()
                            }
                            player = mp
                            isPlaying = true
                        }.onFailure {
                            isPlaying = false
                        }
                    }
                }
            ) {
                Icon(
                    imageVector = if (isPlaying) Icons.Rounded.Stop else Icons.Rounded.PlayArrow,
                    contentDescription = if (isPlaying) "অডিও থামান" else "অডিও শুনুন",
                    tint = MaterialTheme.colorScheme.primary
                )
            }
            Text(
                text = fileName,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun LocalImageThumbnail(
    filePath: String,
    maxDimension: Int = 512,
    contentScale: ContentScale = ContentScale.Crop,
    modifier: Modifier = Modifier
) {
    val bitmap by produceState<Bitmap?>(initialValue = null, key1 = filePath, key2 = maxDimension) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                BitmapFactory.decodeFile(filePath, bounds)
                var sampleSize = 1
                while (bounds.outWidth / sampleSize > maxDimension || bounds.outHeight / sampleSize > maxDimension) {
                    sampleSize *= 2
                }
                BitmapFactory.decodeFile(
                    filePath,
                    BitmapFactory.Options().apply { inSampleSize = sampleSize }
                )
            }.getOrNull()
        }
    }

    val bmp = bitmap
    if (bmp != null) {
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = "সংযুক্ত বা তৈরি ছবি",
            contentScale = contentScale,
            modifier = modifier
        )
    } else {
        Box(
            modifier = modifier.background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = Icons.Rounded.Image,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun LocalVideoThumbnail(
    filePath: String,
    modifier: Modifier = Modifier
) {
    val thumb by produceState<Bitmap?>(initialValue = null, key1 = filePath) {
        value = withContext(Dispatchers.IO) {
            runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(filePath)
                    retriever.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                } finally {
                    retriever.release()
                }
            }.getOrNull()
        }
    }

    val bmp = thumb
    if (bmp != null) {
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = "ভিডিও থাম্বনেইল",
            contentScale = ContentScale.Crop,
            modifier = modifier
        )
    }
}
