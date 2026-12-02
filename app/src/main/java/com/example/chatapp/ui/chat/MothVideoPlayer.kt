package com.example.chatapp.ui.chat

import android.net.Uri
import android.view.TextureView
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Replay
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import com.example.chatapp.ui.theme.LanternAmber
import com.example.chatapp.ui.theme.PixelifySans
import kotlinx.coroutines.delay
import java.io.File

@OptIn(UnstableApi::class)
@Composable
internal fun MothFullScreenVideoPlayer(
    videoPath: String,
    title: String? = null,
    caption: String? = null,
    showTopBar: Boolean = true,
    showSaveButton: Boolean = true,
    onSave: (() -> Unit)? = null,
    onClose: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val exoPlayer = remember(videoPath) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(File(videoPath))))
            repeatMode = Player.REPEAT_MODE_OFF
            prepare()
            playWhenReady = true
        }
    }

    var isPlaying by remember(videoPath) { mutableStateOf(true) }
    var isEnded by remember(videoPath) { mutableStateOf(false) }
    var isMuted by remember(videoPath) { mutableStateOf(false) }
    var durationMs by remember(videoPath) { mutableLongStateOf(0L) }
    var currentPosMs by remember(videoPath) { mutableLongStateOf(0L) }
    var isScrubbing by remember(videoPath) { mutableStateOf(false) }
    var scrubFraction by remember(videoPath) { mutableFloatStateOf(0f) }
    var controlsVisible by remember(videoPath) { mutableStateOf(true) }
    var videoAspectRatio by remember(videoPath) { mutableFloatStateOf(16f / 9f) }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_READY) {
                    durationMs = exoPlayer.duration.coerceAtLeast(0L)
                    isEnded = false
                } else if (playbackState == Player.STATE_ENDED) {
                    isEnded = true
                    isPlaying = false
                    controlsVisible = true
                    currentPosMs = durationMs
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoAspectRatio = (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                }
            }
        }
        exoPlayer.addListener(listener)

        val lifecycleObserver = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                exoPlayer.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(lifecycleObserver)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(lifecycleObserver)
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    LaunchedEffect(exoPlayer, isPlaying, isScrubbing) {
        while (true) {
            if (!isScrubbing) {
                currentPosMs = exoPlayer.currentPosition.coerceAtLeast(0L)
                val d = exoPlayer.duration
                if (d > 0L) durationMs = d
            }
            delay(120L)
        }
    }

    LaunchedEffect(controlsVisible, isPlaying, isScrubbing, isEnded) {
        if (controlsVisible && isPlaying && !isScrubbing && !isEnded) {
            delay(3000L)
            controlsVisible = false
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color(0xFF07060F))
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                controlsVisible = !controlsVisible
            },
    ) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .align(Alignment.Center),
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(
                factory = { ctx ->
                    AspectRatioFrameLayout(ctx).apply {
                        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                        setAspectRatio(videoAspectRatio)
                        val tv = TextureView(ctx)
                        addView(
                            tv,
                            ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            ),
                        )
                        exoPlayer.setVideoTextureView(tv)
                    }
                },
                update = { frame ->
                    frame.setAspectRatio(videoAspectRatio)
                },
                modifier = Modifier.fillMaxSize(),
            )
        }

        // Center Play/Pause/Replay HUD
        AnimatedVisibility(
            visible = controlsVisible || !isPlaying || isEnded,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.Center),
        ) {
            Box(
                modifier = Modifier
                    .size(68.dp)
                    .clip(CircleShape)
                    .background(Color(0x990B0918))
                    .clickable {
                        controlsVisible = true
                        if (isEnded) {
                            exoPlayer.seekTo(0L)
                            exoPlayer.play()
                            isEnded = false
                        } else if (isPlaying) {
                            exoPlayer.pause()
                        } else {
                            exoPlayer.play()
                        }
                    }
                    .testTag("video_play_pause_button"),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = when {
                        isEnded -> Icons.Rounded.Replay
                        isPlaying -> Icons.Rounded.Pause
                        else -> Icons.Rounded.PlayArrow
                    },
                    contentDescription = if (isPlaying) "Pause" else "Play",
                    tint = Color.White,
                    modifier = Modifier.size(36.dp),
                )
            }
        }

        // Top Bar Controls
        if (showTopBar) {
            AnimatedVisibility(
                visible = controlsVisible || !isPlaying,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(Color(0xCC07060F), Color.Transparent),
                            ),
                        )
                        .statusBarsPadding()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("close_video_viewer_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "Close video",
                            tint = Color.White,
                        )
                    }
                    Text(
                        text = title?.takeIf { it.isNotBlank() } ?: "video",
                        fontFamily = PixelifySans,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.White,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    if (showSaveButton && onSave != null) {
                        IconButton(
                            onClick = onSave,
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("save_video_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Rounded.Download,
                                contentDescription = "Save video",
                                tint = Color.White,
                            )
                        }
                    }
                }
            }
        }

        // Bottom Scrubber & Metadata Bar
        AnimatedVisibility(
            visible = controlsVisible || !isPlaying,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .fillMaxWidth(),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(
                        Brush.verticalGradient(
                            colors = listOf(Color.Transparent, Color(0xD907060F)),
                        ),
                    )
                    .navigationBarsPadding()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                if (!caption.isNullOrBlank()) {
                    Text(
                        text = caption,
                        fontFamily = PixelifySans,
                        fontSize = 14.sp,
                        color = Color.White,
                        maxLines = 3,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.padding(bottom = 4.dp),
                    )
                }

                val safeDur = durationMs.coerceAtLeast(1L)
                val sliderVal = if (isScrubbing) {
                    scrubFraction
                } else {
                    (currentPosMs.toFloat() / safeDur.toFloat()).coerceIn(0f, 1f)
                }

                Slider(
                    value = sliderVal,
                    onValueChange = { next ->
                        isScrubbing = true
                        scrubFraction = next
                        controlsVisible = true
                        val seekPos = (next * safeDur).toLong()
                        currentPosMs = seekPos
                        exoPlayer.seekTo(seekPos)
                    },
                    onValueChangeFinished = {
                        isScrubbing = false
                        isEnded = false
                    },
                    colors = SliderDefaults.colors(
                        thumbColor = LanternAmber,
                        activeTrackColor = LanternAmber,
                        inactiveTrackColor = Color.White.copy(alpha = 0.28f),
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(32.dp)
                        .testTag("video_seek_slider"),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "${formatPlayerTime(currentPosMs)} / ${formatPlayerTime(durationMs)}",
                        fontFamily = PixelifySans,
                        fontSize = 12.sp,
                        color = Color.White.copy(alpha = 0.9f),
                    )
                    IconButton(
                        onClick = {
                            isMuted = !isMuted
                            exoPlayer.volume = if (isMuted) 0f else 1f
                            controlsVisible = true
                        },
                        modifier = Modifier
                            .size(48.dp)
                            .testTag("video_mute_toggle_button"),
                    ) {
                        Icon(
                            imageVector = if (isMuted) {
                                Icons.AutoMirrored.Rounded.VolumeOff
                            } else {
                                Icons.AutoMirrored.Rounded.VolumeUp
                            },
                            contentDescription = if (isMuted) "Unmute" else "Mute",
                            tint = Color.White,
                        )
                    }
                }
            }
        }
    }
}

@OptIn(UnstableApi::class)
@Composable
internal fun MothTrimVideoSurface(
    videoPath: String,
    trimStartMs: Long,
    trimEndMs: Long,
    muteAudio: Boolean,
    seekRequestMs: Long?,
    pausePlayback: Boolean = false,
    onSeekConsumed: () -> Unit,
    onPlaybackPosition: (Long) -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    val exoPlayer = remember(videoPath) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(Uri.fromFile(File(videoPath))))
            repeatMode = Player.REPEAT_MODE_OFF
            prepare()
            playWhenReady = false
            seekTo(trimStartMs.coerceAtLeast(0L))
        }
    }

    var isPlaying by remember(videoPath) { mutableStateOf(false) }
    var videoAspectRatio by remember(videoPath) { mutableFloatStateOf(16f / 9f) }

    val activeStart by rememberUpdatedState(trimStartMs)
    val activeEnd by rememberUpdatedState(trimEndMs)

    LaunchedEffect(muteAudio, exoPlayer) {
        exoPlayer.volume = if (muteAudio) 0f else 1f
    }

    LaunchedEffect(pausePlayback, exoPlayer) {
        if (pausePlayback && exoPlayer.isPlaying) {
            exoPlayer.pause()
        }
    }

    LaunchedEffect(seekRequestMs, exoPlayer) {
        val target = seekRequestMs
        if (target != null) {
            if (exoPlayer.isPlaying) {
                exoPlayer.pause()
            }
            exoPlayer.seekTo(target.coerceAtLeast(0L))
            onPlaybackPosition(target)
            onSeekConsumed()
        }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    exoPlayer.seekTo(activeStart.coerceAtLeast(0L))
                    exoPlayer.pause()
                }
            }

            override fun onVideoSizeChanged(videoSize: VideoSize) {
                if (videoSize.width > 0 && videoSize.height > 0) {
                    videoAspectRatio = (videoSize.width * videoSize.pixelWidthHeightRatio) / videoSize.height.toFloat()
                }
            }
        }
        exoPlayer.addListener(listener)

        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_PAUSE) {
                exoPlayer.pause()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)

        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            exoPlayer.removeListener(listener)
            exoPlayer.release()
        }
    }

    LaunchedEffect(exoPlayer, isPlaying) {
        while (isPlaying) {
            val pos = exoPlayer.currentPosition.coerceAtLeast(0L)
            onPlaybackPosition(pos)
            if (activeEnd > activeStart && pos >= activeEnd) {
                exoPlayer.seekTo(activeStart.coerceAtLeast(0L))
                exoPlayer.play()
                onPlaybackPosition(activeStart)
            }
            delay(80L)
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .clickable(
                interactionSource = remember { MutableInteractionSource() },
                indication = null,
            ) {
                if (exoPlayer.isPlaying) {
                    exoPlayer.pause()
                } else {
                    val pos = exoPlayer.currentPosition
                    if (pos < activeStart || (activeEnd > activeStart && pos >= activeEnd - 120L)) {
                        exoPlayer.seekTo(activeStart.coerceAtLeast(0L))
                    }
                    exoPlayer.play()
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        AndroidView(
            factory = { ctx ->
                AspectRatioFrameLayout(ctx).apply {
                    resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                    setAspectRatio(videoAspectRatio)
                    val tv = TextureView(ctx)
                    addView(
                        tv,
                        ViewGroup.LayoutParams(
                            ViewGroup.LayoutParams.MATCH_PARENT,
                            ViewGroup.LayoutParams.MATCH_PARENT,
                        ),
                    )
                    exoPlayer.setVideoTextureView(tv)
                }
            },
            update = { frame ->
                frame.setAspectRatio(videoAspectRatio)
            },
            modifier = Modifier.fillMaxSize(),
        )

        AnimatedVisibility(
            visible = !isPlaying,
            enter = fadeIn(),
            exit = fadeOut(),
        ) {
            Box(
                modifier = Modifier
                    .size(64.dp)
                    .clip(CircleShape)
                    .background(Color(0x990B0918)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Rounded.PlayArrow,
                    contentDescription = "Play trimmed preview",
                    tint = Color.White,
                    modifier = Modifier.size(36.dp),
                )
            }
        }
    }
}

private fun formatPlayerTime(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format("%d:%02d", mins, secs)
}
