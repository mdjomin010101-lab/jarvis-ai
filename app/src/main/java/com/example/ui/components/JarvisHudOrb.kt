package com.example.ui.components

import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.ui.theme.JarvisAmber
import com.example.ui.theme.JarvisCyan
import com.example.ui.theme.JarvisElectricBlue
import com.example.voice.LiveVoiceState
import com.example.voice.TtsStatus
import com.example.voice.VoiceInputState

@Composable
fun JarvisHudOrb(
    voiceState: VoiceInputState,
    liveVoiceState: LiveVoiceState,
    ttsStatus: TtsStatus,
    isGenerating: Boolean,
    onOrbClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    waitingForMoreSpeech: Boolean = false
) {
    val isLiveConnecting = liveVoiceState is LiveVoiceState.Connecting || liveVoiceState is LiveVoiceState.Reconnecting
    val isLiveListening = liveVoiceState is LiveVoiceState.Listening
    val isLiveSpeaking = liveVoiceState is LiveVoiceState.Speaking
    val isClassicListening = voiceState is VoiceInputState.Listening
    val isPausedForReply = voiceState is VoiceInputState.PausedForReply
    val isClassicSpeaking = ttsStatus is TtsStatus.Speaking

    val isListening = isLiveListening || isClassicListening || waitingForMoreSpeech
    val isSpeaking = isLiveSpeaking || isClassicSpeaking
    val rms = when {
        liveVoiceState is LiveVoiceState.Listening -> liveVoiceState.rmsDb
        voiceState is VoiceInputState.Listening -> voiceState.rmsDb
        else -> 0f
    }

    val infiniteTransition = rememberInfiniteTransition(label = "jarvis_hud_rings")
    val outerAngle by infiniteTransition.animateFloat(
        initialValue = 0f,
        targetValue = 360f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (isListening || isGenerating || isLiveConnecting) 4500 else 12000,
                easing = LinearEasing
            )
        ),
        label = "outer_angle"
    )
    val innerAngle by infiniteTransition.animateFloat(
        initialValue = 360f,
        targetValue = 0f,
        animationSpec = infiniteRepeatable(
            animation = tween(
                durationMillis = if (isListening || isSpeaking) 3200 else 9000,
                easing = LinearEasing
            )
        ),
        label = "inner_angle"
    )
    val pulse by infiniteTransition.animateFloat(
        initialValue = 0.92f,
        targetValue = 1.08f,
        animationSpec = infiniteRepeatable(
            animation = tween(1100, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "pulse"
    )

    val dynamicScale by animateFloatAsState(
        targetValue = if (isListening) (1f + (rms / 30f)).coerceIn(1f, 1.25f) else 1f,
        animationSpec = spring(),
        label = "rms_scale"
    )

    val primaryGlow = when {
        isSpeaking -> JarvisElectricBlue
        isGenerating || isLiveConnecting -> JarvisAmber
        isListening -> JarvisCyan
        isPausedForReply -> JarvisElectricBlue
        else -> MaterialTheme.colorScheme.primary
    }

    val statusTitle = when {
        liveVoiceState is LiveVoiceState.Connecting -> "লাইভ ভয়েস সংযোগ হচ্ছে..."
        liveVoiceState is LiveVoiceState.Reconnecting -> "নতুন সেশন পুনঃসংযোগ হচ্ছে..."
        isLiveSpeaking -> "জার্ভিস বলছে • থামাতে ট্যাপ করুন"
        isClassicSpeaking -> "জার্ভিস বলছে • কথা বলুন বা থামাতে ট্যাপ করুন"
        waitingForMoreSpeech -> "শুনছি..."
        isLiveListening -> if (liveVoiceState.aecEnabled) "লাইভ কথা (AEC চালু) • বাংলায় বলুন" else "লাইভ কথা • বাংলায় বলুন"
        isClassicListening -> if (voiceState.isContinuous) "চলমান স্ট্রিমিং মাইক • বাংলায় বলুন" else "শুনছি... বাংলায় বলুন"
        isGenerating -> "উত্তর আসছে... (থামাতে ট্যাপ করুন)"
        isPausedForReply -> "উত্তর প্রস্তুত হচ্ছে..."
        else -> "প্রস্তুত • কথা বলতে ট্যাপ করুন"
    }

    val statusCode = when {
        liveVoiceState is LiveVoiceState.Connecting -> "LIVE // CONNECTING BIDI STREAM"
        liveVoiceState is LiveVoiceState.Reconnecting -> "LIVE // SEAMLESS RESUME"
        isLiveSpeaking -> "LIVE TX // TALK OR TAP TO BARGE-IN"
        isClassicSpeaking -> "TX // STREAMING TTS (BARGE-IN READY)"
        isLiveListening -> "LIVE RX // DIRECT VOICE ACTIVE"
        isClassicListening -> "RX // WARM STREAMING MIC"
        isGenerating -> "CORE // FAST STREAMING GEMINI"
        isPausedForReply -> "SYNC // PREPARING REPLY"
        else -> "SYS // JARVIS STREAMING VOICE READY"
    }

    val partial = when {
        liveVoiceState is LiveVoiceState.Listening && liveVoiceState.partialUserText.isNotBlank() ->
            liveVoiceState.partialUserText
        liveVoiceState is LiveVoiceState.Speaking && liveVoiceState.partialAssistantText.isNotBlank() ->
            liveVoiceState.partialAssistantText
        voiceState is VoiceInputState.Listening -> voiceState.partialText
        else -> ""
    }

    val orbSize = if (compact) 64.dp else 164.dp
    val coreSize = if (compact) 34.dp else 66.dp
    val iconSize = if (compact) 20.dp else 30.dp

    val orbVisual: @Composable () -> Unit = {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(orbSize)
                .clip(CircleShape)
                .clickable(onClick = onOrbClick)
                .testTag("jarvis_voice_orb")
                .semantics { contentDescription = statusTitle }
        ) {
            Canvas(modifier = Modifier.size(orbSize)) {
                val center = Offset(size.width / 2f, size.height / 2f)
                val maxR = size.minDimension / 2f - (if (compact) 4f else 8f)

                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            primaryGlow.copy(alpha = if (isListening || isSpeaking) 0.34f else 0.18f),
                            primaryGlow.copy(alpha = 0.05f),
                            Color.Transparent
                        ),
                        center = center,
                        radius = maxR * dynamicScale
                    ),
                    radius = maxR * dynamicScale,
                    center = center
                )

                rotate(degrees = outerAngle, pivot = center) {
                    val ringRadius = maxR * 0.94f
                    val arcSize = Size(ringRadius * 2, ringRadius * 2)
                    val topLeft = Offset(center.x - ringRadius, center.y - ringRadius)
                    val segments = listOf(0f to 65f, 95f to 55f, 180f to 70f, 280f to 50f)
                    segments.forEach { (start, sweep) ->
                        drawArc(
                            color = primaryGlow.copy(alpha = 0.72f),
                            startAngle = start,
                            sweepAngle = sweep,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Stroke(width = if (compact) 2.5f else 3.5f, cap = StrokeCap.Round)
                        )
                    }
                }

                rotate(degrees = innerAngle, pivot = center) {
                    val midRadius = maxR * 0.75f * (if (isListening) pulse else 1f)
                    val arcSize = Size(midRadius * 2, midRadius * 2)
                    val topLeft = Offset(center.x - midRadius, center.y - midRadius)
                    for (i in 0 until 6) {
                        drawArc(
                            color = JarvisElectricBlue.copy(alpha = 0.65f),
                            startAngle = i * 60f + 8f,
                            sweepAngle = 36f,
                            useCenter = false,
                            topLeft = topLeft,
                            size = arcSize,
                            style = Stroke(width = if (compact) 2f else 2.5f, cap = StrokeCap.Round)
                        )
                    }
                }

                val coreRadius = maxR * 0.52f * dynamicScale
                drawCircle(
                    color = primaryGlow.copy(alpha = 0.85f),
                    radius = coreRadius,
                    center = center,
                    style = Stroke(width = if (compact) 2f else 3f)
                )
            }

            Box(
                contentAlignment = Alignment.Center,
                modifier = Modifier
                    .size(coreSize)
                    .clip(CircleShape)
                    .background(
                        Brush.linearGradient(
                            listOf(
                                primaryGlow.copy(alpha = 0.30f),
                                MaterialTheme.colorScheme.surfaceContainerHigh
                            )
                        )
                    )
            ) {
                Icon(
                    imageVector = when {
                        isSpeaking -> Icons.Rounded.GraphicEq
                        isListening -> Icons.Rounded.Stop
                        else -> Icons.Rounded.Mic
                    },
                    contentDescription = statusTitle,
                    tint = primaryGlow,
                    modifier = Modifier.size(iconSize)
                )
            }
        }
    }

    if (compact) {
        Row(
            modifier = modifier.padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            orbVisual()
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Surface(
                    color = primaryGlow.copy(alpha = 0.12f),
                    shape = MaterialTheme.shapes.small
                ) {
                    Text(
                        text = statusCode,
                        style = MaterialTheme.typography.labelSmall,
                        color = primaryGlow,
                        maxLines = 1,
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 2.dp)
                    )
                }
                Text(
                    text = statusTitle,
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onBackground,
                    maxLines = 1
                )
                if (partial.isNotBlank()) {
                    Text(
                        text = "“$partial”",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (liveVoiceState is LiveVoiceState.Speaking) JarvisElectricBlue else JarvisCyan,
                        maxLines = 1
                    )
                }
            }
        }
    } else {
        Column(
            modifier = modifier,
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            orbVisual()

            Spacer(modifier = Modifier.height(6.dp))

            Surface(
                color = primaryGlow.copy(alpha = 0.12f),
                shape = MaterialTheme.shapes.small
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = statusCode,
                        style = MaterialTheme.typography.labelSmall,
                        color = primaryGlow
                    )
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            Text(
                text = statusTitle,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onBackground
            )

            if (partial.isNotBlank()) {
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "“$partial”",
                    style = MaterialTheme.typography.bodyMedium,
                    color = if (liveVoiceState is LiveVoiceState.Speaking) JarvisElectricBlue else JarvisCyan
                )
            }
        }
    }
}
