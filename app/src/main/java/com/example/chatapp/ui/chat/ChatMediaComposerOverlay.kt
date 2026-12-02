package com.example.chatapp.ui.chat

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import coil.compose.AsyncImage
import com.example.chatapp.ui.components.*
import com.example.chatapp.ui.moth.*
import com.example.chatapp.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

private enum class CropAspectPreset(val label: String, val ratio: Float?) {
    FREE("free", null),
    SQUARE("1:1", 1f),
    LANDSCAPE_4_3("4:3", 4f / 3f),
    PORTRAIT_3_4("3:4", 3f / 4f),
    WIDE_16_9("16:9", 16f / 9f),
}

private enum class CropDragHandle {
    NONE,
    TOP_LEFT,
    TOP_RIGHT,
    BOTTOM_LEFT,
    BOTTOM_RIGHT,
    LEFT,
    TOP,
    RIGHT,
    BOTTOM,
    MOVE,
}

@Composable
internal fun ChatMediaComposerOverlay(
    state: MothState,
    recipientLabel: String,
    drafts: List<MediaDraftItem>,
    replyingToMessage: MothMessage?,
    isSending: Boolean,
    sendingProgressText: String?,
    sendingProgressValue: Float? = null,
    errorMessage: String?,
    onUpdateDraft: (index: Int, updated: MediaDraftItem) -> Unit,
    onRemoveDraft: (index: Int) -> Unit,
    onAddMoreMedia: () -> Unit,
    onClearError: () -> Unit,
    onSendAll: () -> Unit,
    onDismiss: () -> Unit,
) {
    if (drafts.isEmpty()) return

    val coroutineScope = rememberCoroutineScope()
    var activeIndex by remember { mutableIntStateOf(0) }
    if (activeIndex >= drafts.size) {
        activeIndex = (drafts.size - 1).coerceAtLeast(0)
    }
    val activeItem = drafts[activeIndex]

    var isCropMode by remember(activeItem.id) { mutableStateOf(false) }
    var isProcessingEdit by remember { mutableStateOf(false) }

    BackHandler {
        when {
            isCropMode -> isCropMode = false
            else -> onDismiss()
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MothBgDark)
            .statusBarsPadding()
            .navigationBarsPadding()
            .imePadding()
            .testTag("media_composer_overlay"),
    ) {
        if (isCropMode && activeItem.type == AttachmentType.PHOTO) {
            PhotoSendCropMode(
                draft = activeItem,
                isSaving = isProcessingEdit,
                onApply = { newRect, newTurns ->
                    isProcessingEdit = true
                    coroutineScope.launch {
                        val res = state.applyPhotoCropAndRotate(
                            sourcePath = activeItem.sourcePath,
                            cropRect = newRect,
                            rotationQuarterTurns = newTurns,
                        )
                        res.onSuccess { newPath ->
                            onUpdateDraft(
                                activeIndex,
                                activeItem.copy(
                                    editedPath = newPath,
                                    cropRect = newRect,
                                    rotationQuarterTurns = newTurns,
                                ),
                            )
                            isCropMode = false
                        }
                        isProcessingEdit = false
                    }
                },
                onCancel = { isCropMode = false },
            )
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                // Top Action Bar
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MothHeaderBg)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SteppedBox(
                        modifier = Modifier
                            .size(48.dp, 36.dp)
                            .clickable(onClick = onDismiss)
                            .testTag("media_composer_close_button"),
                        backgroundColor = MothBgDark,
                        borderColor = TheirBubbleBorder,
                        cutSize = 3.dp,
                        borderWidth = 1.dp,
                    ) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            Text(
                                text = "✕",
                                fontFamily = PixelifySans,
                                fontSize = 15.sp,
                                color = TheirBubbleText,
                            )
                        }
                    }

                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = if (drafts.size > 1) "${activeIndex + 1} / ${drafts.size}" else recipientLabel,
                            fontFamily = PixelifySans,
                            fontWeight = FontWeight.Bold,
                            fontSize = 14.sp,
                            color = LanternAmber,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = if (activeItem.type == AttachmentType.VIDEO) "trim & preview" else "crop & caption",
                            fontFamily = PixelifySans,
                            fontSize = 11.sp,
                            color = MutedText,
                            maxLines = 1,
                        )
                    }

                    if (activeItem.type == AttachmentType.PHOTO) {
                        SteppedButton(
                            text = "rotate",
                            onClick = {
                                if (!isProcessingEdit && !isSending) {
                                    isProcessingEdit = true
                                    val nextTurns = (activeItem.rotationQuarterTurns + 1) % 4
                                    coroutineScope.launch {
                                        val res = state.applyPhotoCropAndRotate(
                                            sourcePath = activeItem.sourcePath,
                                            cropRect = activeItem.cropRect,
                                            rotationQuarterTurns = nextTurns,
                                        )
                                        res.onSuccess { newPath ->
                                            onUpdateDraft(
                                                activeIndex,
                                                activeItem.copy(
                                                    editedPath = newPath,
                                                    rotationQuarterTurns = nextTurns,
                                                ),
                                            )
                                        }
                                        isProcessingEdit = false
                                    }
                                }
                            },
                            backgroundColor = MothBgDark,
                            borderColor = TheirBubbleBorder,
                            textColor = TheirBubbleText,
                            cutSize = 3.dp,
                            borderWidth = 1.dp,
                            modifier = Modifier.testTag("media_composer_rotate_button"),
                        )
                        SteppedButton(
                            text = "crop",
                            onClick = { if (!isSending) isCropMode = true },
                            backgroundColor = MothBgDark,
                            borderColor = LanternAmber,
                            textColor = LanternAmber,
                            cutSize = 3.dp,
                            borderWidth = 1.dp,
                            modifier = Modifier.testTag("media_composer_crop_button"),
                        )
                    } else if (activeItem.type == AttachmentType.VIDEO) {
                        SteppedButton(
                            text = if (activeItem.muteAudio) "muted" else "mute",
                            onClick = {
                                if (!isSending) {
                                    onUpdateDraft(activeIndex, activeItem.copy(muteAudio = !activeItem.muteAudio))
                                }
                            },
                            backgroundColor = if (activeItem.muteAudio) MyBubbleFill else MothBgDark,
                            borderColor = if (activeItem.muteAudio) LanternAmber else TheirBubbleBorder,
                            textColor = if (activeItem.muteAudio) LanternAmber else MutedText,
                            cutSize = 3.dp,
                            borderWidth = 1.dp,
                            modifier = Modifier.testTag("media_composer_mute_button"),
                        )
                    }

                    if (drafts.size > 1) {
                        SteppedButton(
                            text = "remove",
                            onClick = {
                                if (!isSending) {
                                    onRemoveDraft(activeIndex)
                                }
                            },
                            backgroundColor = MothBgDark,
                            borderColor = WaxSealRed,
                            textColor = WaxSealRed,
                            cutSize = 3.dp,
                            borderWidth = 1.dp,
                            modifier = Modifier.testTag("media_composer_remove_item_button"),
                        )
                    }
                }

                Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(MothDivider))

                // Main Preview Stage (with top video trim bar for videos)
                var videoPlaybackPosMs by remember(activeItem.id) { mutableLongStateOf(activeItem.trimStartMs) }
                var seekRequestMs by remember(activeItem.id) { mutableStateOf<Long?>(null) }

                if (activeItem.type == AttachmentType.VIDEO) {
                    VideoTrimTimelineBar(
                        state = state,
                        draft = activeItem,
                        playbackPosMs = videoPlaybackPosMs,
                        onUpdateTrim = { startMs, endMs, scrubMs ->
                            onClearError()
                            onUpdateDraft(
                                activeIndex,
                                activeItem.copy(trimStartMs = startMs, trimEndMs = endMs),
                            )
                            seekRequestMs = scrubMs
                        },
                    )
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (activeItem.type == AttachmentType.PHOTO) {
                        val previewPath = activeItem.editedPath ?: activeItem.sourcePath
                        AsyncImage(
                            model = File(previewPath),
                            contentDescription = activeItem.name,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .clickable(enabled = !isSending) { isCropMode = true },
                        )
                        if (activeItem.editedPath != null) {
                            SteppedBox(
                                modifier = Modifier
                                    .align(Alignment.TopStart)
                                    .padding(6.dp),
                                backgroundColor = MothHeaderBg.copy(alpha = 0.88f),
                                borderColor = SecureGreen,
                                cutSize = 2.dp,
                                borderWidth = 1.dp,
                            ) {
                                Text(
                                    text = "cropped / rotated",
                                    fontFamily = PixelifySans,
                                    fontSize = 10.sp,
                                    color = SecureGreen,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                                )
                            }
                        }
                    } else {
                        key(activeItem.id) {
                            MothTrimVideoSurface(
                                videoPath = activeItem.sourcePath,
                                trimStartMs = activeItem.trimStartMs,
                                trimEndMs = if (activeItem.trimEndMs > activeItem.trimStartMs) activeItem.trimEndMs else activeItem.durationMs,
                                muteAudio = activeItem.muteAudio,
                                seekRequestMs = seekRequestMs,
                                pausePlayback = isSending,
                                onSeekConsumed = { seekRequestMs = null },
                                onPlaybackPosition = { posMs -> videoPlaybackPosMs = posMs },
                            )
                        }
                    }
                }

                if (errorMessage != null) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(TheirBubbleFill)
                            .border(1.dp, WaxSealRed)
                            .padding(horizontal = 14.dp, vertical = 6.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = errorMessage,
                                fontFamily = PixelifySans,
                                fontSize = 11.sp,
                                color = WaxSealRed,
                                modifier = Modifier.weight(1f),
                            )
                            Text(
                                text = "✕",
                                fontFamily = PixelifySans,
                                fontSize = 12.sp,
                                color = MutedText,
                                modifier = Modifier
                                    .clickable(onClick = onClearError)
                                    .padding(start = 8.dp),
                            )
                        }
                    }
                }

                if (isSending) {
                    val targetFrac = (sendingProgressValue ?: 0.08f).coerceIn(0.05f, 1f)
                    val animFrac by animateFloatAsState(
                        targetValue = targetFrac,
                        animationSpec = tween(durationMillis = 180),
                        label = "composer_video_prep_progress",
                    )
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MothHeaderBg)
                            .padding(horizontal = 16.dp, vertical = 8.dp),
                        verticalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = sendingProgressText ?: "preparing media...",
                                fontFamily = PixelifySans,
                                fontSize = 12.sp,
                                color = LanternAmber,
                            )
                            if (sendingProgressValue != null) {
                                Text(
                                    text = "${(sendingProgressValue * 100f).roundToInt().coerceIn(0, 100)}%",
                                    fontFamily = PixelifySans,
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = LanternAmber,
                                )
                            }
                        }
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(6.dp)
                                .background(MothBgDark)
                                .border(1.dp, TheirBubbleBorder)
                                .testTag("media_composer_progress_bar"),
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .fillMaxWidth(animFrac)
                                    .background(LanternAmber),
                            )
                        }
                    }
                }

                if (replyingToMessage != null) {
                    val who = if (replyingToMessage.isMine) "you" else replyingToMessage.senderUsername
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .background(MothHeaderBg)
                            .padding(horizontal = 14.dp, vertical = 4.dp),
                    ) {
                        Text(
                            text = "replying to @$who: ${formatReplyPreview(replyingToMessage)}",
                            fontFamily = PixelifySans,
                            fontSize = 11.sp,
                            color = MutedText,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                // Bottom Multi-Media Thumbnail Strip + Add More (+)
                LazyRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MothHeaderBg)
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    itemsIndexed(drafts, key = { _, item -> item.id }) { idx, item ->
                        val isSelected = idx == activeIndex
                        Box(
                            modifier = Modifier
                                .size(54.dp)
                                .clip(SteppedCornerShape(3.dp))
                                .background(MothBgDark)
                                .border(
                                    width = if (isSelected) 2.dp else 1.dp,
                                    color = if (isSelected) LanternAmber else TheirBubbleBorder,
                                    shape = SteppedCornerShape(3.dp),
                                )
                                .clickable(enabled = !isSending) { activeIndex = idx }
                                .testTag("media_composer_thumb_$idx"),
                            contentAlignment = Alignment.Center,
                        ) {
                            if (item.type == AttachmentType.PHOTO) {
                                AsyncImage(
                                    model = File(item.editedPath ?: item.sourcePath),
                                    contentDescription = item.name,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                VideoThumbnailCell(videoPath = item.sourcePath, durationMs = item.trimEndMs - item.trimStartMs)
                            }
                            if (item.viewOnce) {
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.TopEnd)
                                        .padding(3.dp)
                                        .background(MothHeaderBg.copy(alpha = 0.85f))
                                        .border(1.dp, LanternAmber),
                                ) {
                                    Text(
                                        text = "1",
                                        fontFamily = PixelifySans,
                                        fontSize = 9.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = LanternAmber,
                                        modifier = Modifier.padding(horizontal = 3.dp, vertical = 1.dp),
                                    )
                                }
                            }
                        }
                    }

                    if (drafts.size < 10) {
                        item(key = "add_more_tile") {
                            SteppedBox(
                                modifier = Modifier
                                    .size(54.dp)
                                    .clickable(enabled = !isSending, onClick = onAddMoreMedia)
                                    .testTag("media_composer_add_more"),
                                backgroundColor = MothBgDark,
                                borderColor = LanternAmber,
                                cutSize = 3.dp,
                                borderWidth = 1.dp,
                            ) {
                                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Text(
                                        text = "+",
                                        fontFamily = PixelifySans,
                                        fontSize = 22.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = LanternAmber,
                                    )
                                }
                            }
                        }
                    }
                }

                // Bottom Caption + View-Once + Send Bar
                Box(modifier = Modifier.fillMaxWidth().height(1.dp).background(MothDivider))
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(MothHeaderBg)
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    SteppedBox(
                        modifier = Modifier
                            .weight(1f)
                            .heightIn(min = 44.dp, max = 96.dp),
                        backgroundColor = MothBgDark,
                        borderColor = TheirBubbleBorder,
                        cutSize = 3.dp,
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            if (activeItem.caption.isEmpty()) {
                                Text(
                                    text = if (drafts.size > 1) "caption for item ${activeIndex + 1}..." else "add a caption...",
                                    fontFamily = PixelifySans,
                                    fontSize = 13.sp,
                                    color = PlaceholderText,
                                )
                            }
                            BasicTextField(
                                value = activeItem.caption,
                                onValueChange = { updatedText ->
                                    if (!isSending) {
                                        onUpdateDraft(activeIndex, activeItem.copy(caption = updatedText))
                                    }
                                },
                                textStyle = TextStyle(
                                    fontFamily = PixelifySans,
                                    fontSize = 13.sp,
                                    color = TheirBubbleText,
                                ),
                                cursorBrush = SolidColor(LanternAmber),
                                maxLines = 3,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("media_composer_caption_input"),
                            )
                        }
                    }

                    SteppedBox(
                        modifier = Modifier
                            .size(44.dp)
                            .clickable(enabled = !isSending) {
                                onUpdateDraft(activeIndex, activeItem.copy(viewOnce = !activeItem.viewOnce))
                            }
                            .testTag("media_composer_view_once"),
                        backgroundColor = if (activeItem.viewOnce) MyBubbleFill else MothBgDark,
                        borderColor = if (activeItem.viewOnce) LanternAmber else TheirBubbleBorder,
                        cutSize = 3.dp,
                        borderWidth = 1.dp,
                    ) {
                        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                            PixelViewOnceIcon(
                                tint = if (activeItem.viewOnce) MyBubbleText else MutedText,
                                active = activeItem.viewOnce,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }

                    Box(
                        modifier = Modifier
                            .size(48.dp)
                            .clickable(enabled = !isSending, onClick = onSendAll)
                            .testTag("media_composer_send_button"),
                        contentAlignment = Alignment.Center,
                    ) {
                        PixelWaxSeal(hasArrow = true)
                        if (drafts.size > 1) {
                            Box(
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .background(LanternAmber)
                                    .padding(horizontal = 4.dp, vertical = 1.dp),
                            ) {
                                Text(
                                    text = "${drafts.size}",
                                    fontFamily = PixelifySans,
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                    color = MothInkDark,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VideoThumbnailCell(videoPath: String, durationMs: Long) {
    var thumb by remember(videoPath) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(videoPath) {
        val bmp = withContext(Dispatchers.IO) {
            val retriever = android.media.MediaMetadataRetriever()
            try {
                retriever.setDataSource(videoPath)
                retriever.getFrameAtTime(0L, android.media.MediaMetadataRetriever.OPTION_CLOSEST_SYNC)?.let { raw ->
                    val scaled = Bitmap.createScaledBitmap(raw, 96, 96, true)
                    if (scaled !== raw) raw.recycle()
                    scaled
                }
            } catch (_: Exception) {
                null
            } finally {
                runCatching { retriever.release() }
            }
        }
        thumb = bmp
    }
    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val b = thumb
        if (b != null) {
            Image(
                bitmap = b.asImageBitmap(),
                contentDescription = "Video thumbnail",
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            PixelVideoIcon(tint = LanternAmber, modifier = Modifier.size(20.dp))
        }
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .fillMaxWidth()
                .background(MothBgDark.copy(alpha = 0.72f))
                .padding(horizontal = 3.dp, vertical = 1.dp),
        ) {
            Text(
                text = formatDurationMmSs(durationMs),
                fontFamily = PixelifySans,
                fontSize = 9.sp,
                color = TheirBubbleText,
            )
        }
    }
}

@Composable
private fun VideoTrimTimelineBar(
    state: MothState,
    draft: MediaDraftItem,
    playbackPosMs: Long,
    onUpdateTrim: (startMs: Long, endMs: Long, scrubMs: Long) -> Unit,
) {
    var frames by remember(draft.id) { mutableStateOf<List<Bitmap>>(emptyList()) }
    LaunchedEffect(draft.sourcePath) {
        frames = state.extractVideoFilmstripFrames(draft.sourcePath, frameCount = 8)
    }

    val totalMs = draft.durationMs.coerceAtLeast(1000L)
    val minClipMs = min(1000L, totalMs)
    val startMs = draft.trimStartMs.coerceIn(0L, totalMs - minClipMs)
    val endMs = draft.trimEndMs.coerceIn(startMs + minClipMs, totalMs)

    val currentStart by rememberUpdatedState(startMs)
    val currentEnd by rememberUpdatedState(endMs)

    var trackWidthPx by remember { mutableFloatStateOf(1f) }
    val density = LocalDensity.current
    val handleHitRadiusPx = with(density) { 26.dp.toPx() }
    var activeHandle by remember(draft.id) { mutableStateOf(0) } // 1 = left, 2 = right

    val clipMs = (endMs - startMs).coerceAtLeast(500L)
    val maxVideoBytes = 70L * 1024L * 1024L
    val estBytes = remember(clipMs, totalMs, draft.originalSizeBytes) {
        if (totalMs > 0L) (draft.originalSizeBytes * clipMs) / totalMs else draft.originalSizeBytes
    }
    val willAutoCompress = estBytes > maxVideoBytes

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(MothHeaderBg)
            .padding(horizontal = 14.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(52.dp)
                .background(MothBgDark)
                .border(1.dp, TheirBubbleBorder)
                .onSizeChanged { trackWidthPx = it.width.toFloat().coerceAtLeast(1f) }
                .pointerInput(draft.id, totalMs) {
                    detectDragGestures(
                        onDragStart = { offset ->
                            val w = trackWidthPx
                            val leftX = (currentStart.toFloat() / totalMs) * w
                            val rightX = (currentEnd.toFloat() / totalMs) * w
                            val distLeft = abs(offset.x - leftX)
                            val distRight = abs(offset.x - rightX)
                            activeHandle = when {
                                distLeft <= handleHitRadiusPx && distLeft <= distRight -> 1
                                distRight <= handleHitRadiusPx -> 2
                                else -> 0
                            }
                        },
                        onDragEnd = { activeHandle = 0 },
                        onDragCancel = { activeHandle = 0 },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            val w = trackWidthPx
                            val deltaMs = ((dragAmount.x / w) * totalMs).toLong()
                            when (activeHandle) {
                                1 -> {
                                    val nextStart = (currentStart + deltaMs).coerceIn(0L, currentEnd - minClipMs)
                                    onUpdateTrim(nextStart, currentEnd, nextStart)
                                }
                                2 -> {
                                    val nextEnd = (currentEnd + deltaMs).coerceIn(currentStart + minClipMs, totalMs)
                                    onUpdateTrim(currentStart, nextEnd, nextEnd)
                                }
                            }
                        },
                    )
                }
                .testTag("video_trim_timeline"),
        ) {
            Row(modifier = Modifier.fillMaxSize()) {
                if (frames.isNotEmpty()) {
                    frames.forEach { bmp ->
                        Image(
                            bitmap = bmp.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        )
                    }
                }
            }

            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height
                val leftX = (startMs.toFloat() / totalMs) * w
                val rightX = (endMs.toFloat() / totalMs) * w

                // Darken trimmed-out regions
                if (leftX > 0f) {
                    drawRect(Color.Black.copy(alpha = 0.65f), Offset.Zero, Size(leftX, h))
                }
                if (rightX < w) {
                    drawRect(Color.Black.copy(alpha = 0.65f), Offset(rightX, 0f), Size(w - rightX, h))
                }

                // Active trim bracket
                val borderW = 3.dp.toPx()
                drawRect(
                    color = LanternAmber,
                    topLeft = Offset(leftX, 0f),
                    size = Size((rightX - leftX).coerceAtLeast(4f), h),
                    style = Stroke(width = borderW),
                )

                // Left & Right trim handles
                val handleW = 12.dp.toPx()
                drawRect(LanternAmber, Offset((leftX - handleW / 2f).coerceIn(0f, w - handleW), 0f), Size(handleW, h))
                drawRect(LanternAmber, Offset((rightX - handleW / 2f).coerceIn(0f, w - handleW), 0f), Size(handleW, h))

                // Playhead line
                val clampedPos = playbackPosMs.coerceIn(startMs, endMs)
                val playX = (clampedPos.toFloat() / totalMs) * w
                drawLine(
                    color = SecureGreen,
                    start = Offset(playX, 0f),
                    end = Offset(playX, h),
                    strokeWidth = 2.dp.toPx(),
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "${formatDurationMmSs(startMs)} - ${formatDurationMmSs(endMs)} (${String.format("%.1fs", clipMs / 1000f)})",
                fontFamily = PixelifySans,
                fontSize = 11.sp,
                color = LanternAmber,
            )
            Text(
                text = if (willAutoCompress) {
                    "est ~${formatFileSize(estBytes)} -> HD <70 MB${if (draft.muteAudio) " • muted" else ""}"
                } else {
                    "est ~${formatFileSize(estBytes)}${if (draft.muteAudio) " • muted" else ""}"
                },
                fontFamily = PixelifySans,
                fontSize = 11.sp,
                color = MutedText,
            )
        }
    }
}

@Composable
private fun PhotoSendCropMode(
    draft: MediaDraftItem,
    isSaving: Boolean,
    onApply: (cropRect: CropRectNorm, rotationQuarterTurns: Int) -> Unit,
    onCancel: () -> Unit,
) {
    var workingTurns by remember(draft.id) { mutableIntStateOf(draft.rotationQuarterTurns) }
    var workingRect by remember(draft.id) { mutableStateOf(draft.cropRect) }
    var aspectPreset by remember(draft.id) { mutableStateOf(CropAspectPreset.FREE) }
    var sourceBitmap by remember(draft.sourcePath, workingTurns) { mutableStateOf<Bitmap?>(null) }

    LaunchedEffect(draft.sourcePath, workingTurns) {
        val bmp = withContext(Dispatchers.IO) {
            val decoded = BitmapFactory.decodeFile(draft.sourcePath) ?: return@withContext null
            val turns = ((workingTurns % 4) + 4) % 4
            if (turns == 0) decoded else {
                val matrix = Matrix().apply { postRotate(turns * 90f) }
                val rot = Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true)
                if (rot !== decoded) decoded.recycle()
                rot
            }
        }
        sourceBitmap = bmp
    }

    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    val density = LocalDensity.current
    val cornerHitPx = with(density) { 28.dp.toPx() }
    val minNorm = 0.14f

    fun fittedImageRect(bmp: Bitmap?, box: IntSize): Rect {
        if (bmp == null || box.width <= 0 || box.height <= 0) {
            return Rect(0f, 0f, box.width.toFloat().coerceAtLeast(1f), box.height.toFloat().coerceAtLeast(1f))
        }
        val boxW = box.width.toFloat()
        val boxH = box.height.toFloat()
        val imgRatio = bmp.width.toFloat() / bmp.height.toFloat().coerceAtLeast(1f)
        val boxRatio = boxW / boxH
        val dispW: Float
        val dispH: Float
        if (imgRatio > boxRatio) {
            dispW = boxW
            dispH = boxW / imgRatio
        } else {
            dispH = boxH
            dispW = boxH * imgRatio
        }
        val ox = (boxW - dispW) / 2f
        val oy = (boxH - dispH) / 2f
        return Rect(ox, oy, ox + dispW, oy + dispH)
    }

    fun applyAspectPreset(preset: CropAspectPreset, bmp: Bitmap?) {
        aspectPreset = preset
        val targetRatio = preset.ratio ?: return
        val imgRatio = if (bmp != null && bmp.height > 0) bmp.width.toFloat() / bmp.height.toFloat() else 1f
        // Normalized box aspect: (wNorm * imgW) / (hNorm * imgH) = targetRatio -> wNorm / hNorm = targetRatio / imgRatio
        val normAspect = targetRatio / imgRatio
        val wNorm: Float
        val hNorm: Float
        if (normAspect >= 1f) {
            wNorm = 0.85f
            hNorm = (wNorm / normAspect).coerceIn(minNorm, 0.85f)
        } else {
            hNorm = 0.85f
            wNorm = (hNorm * normAspect).coerceIn(minNorm, 0.85f)
        }
        val cx = (workingRect.left + workingRect.right) / 2f
        val cy = (workingRect.top + workingRect.bottom) / 2f
        val left = (cx - wNorm / 2f).coerceIn(0f, 1f - wNorm)
        val top = (cy - hNorm / 2f).coerceIn(0f, 1f - hNorm)
        workingRect = CropRectNorm(left, top, left + wNorm, top + hNorm)
    }

    val currentRect by rememberUpdatedState(workingRect)
    val currentAspect by rememberUpdatedState(aspectPreset)
    val currentBitmap by rememberUpdatedState(sourceBitmap)
    val currentBox by rememberUpdatedState(containerSize)
    var activeHandle by remember(draft.id) { mutableStateOf(CropDragHandle.NONE) }

    Column(modifier = Modifier.fillMaxSize()) {
        // Crop Header
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MothHeaderBg)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SteppedButton(
                text = "cancel",
                onClick = { if (!isSaving) onCancel() },
                backgroundColor = MothBgDark,
                borderColor = TheirBubbleBorder,
                textColor = MutedText,
                cutSize = 3.dp,
                borderWidth = 1.dp,
                modifier = Modifier.testTag("photo_crop_cancel"),
            )
            Text(
                text = "crop & rotate",
                fontFamily = PixelifySans,
                fontWeight = FontWeight.Bold,
                fontSize = 14.sp,
                color = LanternAmber,
                modifier = Modifier.weight(1f),
            )
            SteppedButton(
                text = "rotate 90°",
                onClick = {
                    if (!isSaving) {
                        workingTurns = (workingTurns + 1) % 4
                        workingRect = CropRectNorm()
                        aspectPreset = CropAspectPreset.FREE
                    }
                },
                backgroundColor = MothBgDark,
                borderColor = TheirBubbleBorder,
                textColor = TheirBubbleText,
                cutSize = 3.dp,
                borderWidth = 1.dp,
                modifier = Modifier.testTag("photo_crop_rotate"),
            )
            SteppedButton(
                text = if (isSaving) "..." else "done",
                onClick = { if (!isSaving) onApply(workingRect, workingTurns) },
                backgroundColor = MyBubbleFill,
                borderColor = MyBubbleBorder,
                textColor = MyBubbleText,
                cutSize = 3.dp,
                borderWidth = 1.dp,
                modifier = Modifier.testTag("photo_crop_done"),
            )
        }

        // Crop Stage
        Box(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(16.dp)
                .onSizeChanged { containerSize = it }
                .pointerInput(draft.id, workingTurns) {
                    detectDragGestures(
                        onDragStart = { pos ->
                            val disp = fittedImageRect(currentBitmap, currentBox)
                            val r = currentRect
                            val lx = disp.left + r.left * disp.width
                            val ty = disp.top + r.top * disp.height
                            val rx = disp.left + r.right * disp.width
                            val by = disp.top + r.bottom * disp.height

                            activeHandle = when {
                                (pos - Offset(lx, ty)).getDistance() <= cornerHitPx -> CropDragHandle.TOP_LEFT
                                (pos - Offset(rx, ty)).getDistance() <= cornerHitPx -> CropDragHandle.TOP_RIGHT
                                (pos - Offset(lx, by)).getDistance() <= cornerHitPx -> CropDragHandle.BOTTOM_LEFT
                                (pos - Offset(rx, by)).getDistance() <= cornerHitPx -> CropDragHandle.BOTTOM_RIGHT
                                currentAspect.ratio == null && abs(pos.x - lx) <= cornerHitPx && pos.y in ty..by -> CropDragHandle.LEFT
                                currentAspect.ratio == null && abs(pos.x - rx) <= cornerHitPx && pos.y in ty..by -> CropDragHandle.RIGHT
                                currentAspect.ratio == null && abs(pos.y - ty) <= cornerHitPx && pos.x in lx..rx -> CropDragHandle.TOP
                                currentAspect.ratio == null && abs(pos.y - by) <= cornerHitPx && pos.x in lx..rx -> CropDragHandle.BOTTOM
                                pos.x in lx..rx && pos.y in ty..by -> CropDragHandle.MOVE
                                else -> CropDragHandle.NONE
                            }
                        },
                        onDragEnd = { activeHandle = CropDragHandle.NONE },
                        onDragCancel = { activeHandle = CropDragHandle.NONE },
                        onDrag = { change, dragAmount ->
                            change.consume()
                            val disp = fittedImageRect(currentBitmap, currentBox)
                            if (disp.width <= 1f || disp.height <= 1f) return@detectDragGestures
                            val dx = dragAmount.x / disp.width
                            val dy = dragAmount.y / disp.height
                            val r = currentRect
                            val lockedRatio = currentAspect.ratio
                            val bmp = currentBitmap
                            val imgRatio = if (bmp != null && bmp.height > 0) bmp.width.toFloat() / bmp.height.toFloat() else 1f
                            val normAspect = lockedRatio?.let { it / imgRatio }

                            workingRect = when (activeHandle) {
                                CropDragHandle.MOVE -> {
                                    val w = r.right - r.left
                                    val h = r.bottom - r.top
                                    val nl = (r.left + dx).coerceIn(0f, 1f - w)
                                    val nt = (r.top + dy).coerceIn(0f, 1f - h)
                                    CropRectNorm(nl, nt, nl + w, nt + h)
                                }
                                CropDragHandle.LEFT -> r.copy(left = (r.left + dx).coerceIn(0f, r.right - minNorm))
                                CropDragHandle.RIGHT -> r.copy(right = (r.right + dx).coerceIn(r.left + minNorm, 1f))
                                CropDragHandle.TOP -> r.copy(top = (r.top + dy).coerceIn(0f, r.bottom - minNorm))
                                CropDragHandle.BOTTOM -> r.copy(bottom = (r.bottom + dy).coerceIn(r.top + minNorm, 1f))
                                CropDragHandle.TOP_LEFT -> {
                                    var nl = (r.left + dx).coerceIn(0f, r.right - minNorm)
                                    var nt = (r.top + dy).coerceIn(0f, r.bottom - minNorm)
                                    if (normAspect != null) {
                                        val w = r.right - nl
                                        val h = (w / normAspect).coerceAtLeast(minNorm)
                                        nt = (r.bottom - h).coerceIn(0f, r.bottom - minNorm)
                                        val clampedH = r.bottom - nt
                                        nl = (r.right - clampedH * normAspect).coerceIn(0f, r.right - minNorm)
                                    }
                                    CropRectNorm(nl, nt, r.right, r.bottom)
                                }
                                CropDragHandle.TOP_RIGHT -> {
                                    var nr = (r.right + dx).coerceIn(r.left + minNorm, 1f)
                                    var nt = (r.top + dy).coerceIn(0f, r.bottom - minNorm)
                                    if (normAspect != null) {
                                        val w = nr - r.left
                                        val h = (w / normAspect).coerceAtLeast(minNorm)
                                        nt = (r.bottom - h).coerceIn(0f, r.bottom - minNorm)
                                        val clampedH = r.bottom - nt
                                        nr = (r.left + clampedH * normAspect).coerceIn(r.left + minNorm, 1f)
                                    }
                                    CropRectNorm(r.left, nt, nr, r.bottom)
                                }
                                CropDragHandle.BOTTOM_LEFT -> {
                                    var nl = (r.left + dx).coerceIn(0f, r.right - minNorm)
                                    var nb = (r.bottom + dy).coerceIn(r.top + minNorm, 1f)
                                    if (normAspect != null) {
                                        val w = r.right - nl
                                        val h = (w / normAspect).coerceAtLeast(minNorm)
                                        nb = (r.top + h).coerceIn(r.top + minNorm, 1f)
                                        val clampedH = nb - r.top
                                        nl = (r.right - clampedH * normAspect).coerceIn(0f, r.right - minNorm)
                                    }
                                    CropRectNorm(nl, r.top, r.right, nb)
                                }
                                CropDragHandle.BOTTOM_RIGHT -> {
                                    var nr = (r.right + dx).coerceIn(r.left + minNorm, 1f)
                                    var nb = (r.bottom + dy).coerceIn(r.top + minNorm, 1f)
                                    if (normAspect != null) {
                                        val w = nr - r.left
                                        val h = (w / normAspect).coerceAtLeast(minNorm)
                                        nb = (r.top + h).coerceIn(r.top + minNorm, 1f)
                                        val clampedH = nb - r.top
                                        nr = (r.left + clampedH * normAspect).coerceIn(r.left + minNorm, 1f)
                                    }
                                    CropRectNorm(r.left, r.top, nr, nb)
                                }
                                CropDragHandle.NONE -> r
                            }
                        },
                    )
                },
            contentAlignment = Alignment.Center,
        ) {
            val bmp = sourceBitmap
            if (bmp == null) {
                Text(
                    text = "loading photo...",
                    fontFamily = PixelifySans,
                    fontSize = 12.sp,
                    color = MutedText,
                )
            } else {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = "Photo to crop",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val disp = fittedImageRect(bmp, IntSize(size.width.toInt(), size.height.toInt()))
                    val lx = disp.left + workingRect.left * disp.width
                    val ty = disp.top + workingRect.top * disp.height
                    val rx = disp.left + workingRect.right * disp.width
                    val by = disp.top + workingRect.bottom * disp.height
                    val cw = (rx - lx).coerceAtLeast(4f)
                    val ch = (by - ty).coerceAtLeast(4f)

                    // Scrim outside crop rectangle over image bounds
                    val scrim = Color.Black.copy(alpha = 0.62f)
                    if (ty > disp.top) drawRect(scrim, Offset(disp.left, disp.top), Size(disp.width, ty - disp.top))
                    if (by < disp.bottom) drawRect(scrim, Offset(disp.left, by), Size(disp.width, disp.bottom - by))
                    if (lx > disp.left) drawRect(scrim, Offset(disp.left, ty), Size(lx - disp.left, ch))
                    if (rx < disp.right) drawRect(scrim, Offset(rx, ty), Size(disp.right - rx, ch))

                    // Crop frame
                    drawRect(
                        color = LanternAmber,
                        topLeft = Offset(lx, ty),
                        size = Size(cw, ch),
                        style = Stroke(width = 2.dp.toPx()),
                    )

                    // Rule-of-thirds guides
                    val guideColor = Color.White.copy(alpha = 0.26f)
                    val gStroke = 1.dp.toPx()
                    drawLine(guideColor, Offset(lx + cw / 3f, ty), Offset(lx + cw / 3f, by), gStroke)
                    drawLine(guideColor, Offset(lx + 2f * cw / 3f, ty), Offset(lx + 2f * cw / 3f, by), gStroke)
                    drawLine(guideColor, Offset(lx, ty + ch / 3f), Offset(rx, ty + ch / 3f), gStroke)
                    drawLine(guideColor, Offset(lx, ty + 2f * ch / 3f), Offset(rx, ty + 2f * ch / 3f), gStroke)

                    // Thick corner handles
                    val bracketLen = min(18.dp.toPx(), min(cw, ch) * 0.35f)
                    val bStroke = 4.dp.toPx()
                    // Top-left
                    drawLine(LanternAmber, Offset(lx, ty), Offset(lx + bracketLen, ty), bStroke)
                    drawLine(LanternAmber, Offset(lx, ty), Offset(lx, ty + bracketLen), bStroke)
                    // Top-right
                    drawLine(LanternAmber, Offset(rx, ty), Offset(rx - bracketLen, ty), bStroke)
                    drawLine(LanternAmber, Offset(rx, ty), Offset(rx, ty + bracketLen), bStroke)
                    // Bottom-left
                    drawLine(LanternAmber, Offset(lx, by), Offset(lx + bracketLen, by), bStroke)
                    drawLine(LanternAmber, Offset(lx, by), Offset(lx, by - bracketLen), bStroke)
                    // Bottom-right
                    drawLine(LanternAmber, Offset(rx, by), Offset(rx - bracketLen, by), bStroke)
                    drawLine(LanternAmber, Offset(rx, by), Offset(rx, by - bracketLen), bStroke)
                }
            }
        }

        // Aspect Ratio Presets & Reset Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(MothHeaderBg)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CropAspectPreset.entries.forEach { preset ->
                val selected = aspectPreset == preset
                SteppedButton(
                    text = preset.label,
                    onClick = { applyAspectPreset(preset, sourceBitmap) },
                    backgroundColor = if (selected) MyBubbleFill else MothBgDark,
                    borderColor = if (selected) LanternAmber else TheirBubbleBorder,
                    textColor = if (selected) LanternAmber else MutedText,
                    cutSize = 2.dp,
                    borderWidth = 1.dp,
                    modifier = Modifier.weight(1f).testTag("crop_aspect_${preset.name.lowercase()}"),
                )
            }
            SteppedButton(
                text = "reset",
                onClick = {
                    workingTurns = 0
                    workingRect = CropRectNorm()
                    aspectPreset = CropAspectPreset.FREE
                },
                backgroundColor = MothBgDark,
                borderColor = MothDivider,
                textColor = MutedText,
                cutSize = 2.dp,
                borderWidth = 1.dp,
                modifier = Modifier.testTag("photo_crop_reset"),
            )
        }
    }
}

private fun formatDurationMmSs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val mins = totalSec / 60L
    val secs = totalSec % 60L
    return String.format("%d:%02d", mins, secs)
}
