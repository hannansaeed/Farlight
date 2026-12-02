package com.example.chatapp.ui.moth

import androidx.compose.ui.graphics.Color

enum class MessageType {
    REGULAR,
    DISAPPEARING,
    VIEW_ONCE,
    BURNED_TRACE
}

enum class MessageStatus {
    SENDING,
    SENT,
    DELIVERED,
    READ
}

enum class ViewOnceStatus {
    UNOPENED,
    REVEALED,
    BURNED
}

enum class AttachmentType {
    PHOTO,
    VIDEO,
    FILE,
    STICKER,
    VOICE,
    CALL
}

enum class CallType {
    VOICE
}

enum class CallDirection {
    INCOMING,
    OUTGOING,
    MISSED
}

data class PendingAttachment(
    val type: AttachmentType,
    val name: String,
    val localPath: String,
    val mimeType: String,
    val sizeBytes: Long,
    val base64Data: String?,
    val audioDurationSec: Int = 0,
)

data class CropRectNorm(
    val left: Float = 0f,
    val top: Float = 0f,
    val right: Float = 1f,
    val bottom: Float = 1f,
)

data class MediaDraftItem(
    val id: String,
    val sourcePath: String,
    val type: AttachmentType,
    val name: String,
    val mimeType: String,
    val caption: String = "",
    val viewOnce: Boolean = false,
    val editedPath: String? = null,
    val cropRect: CropRectNorm = CropRectNorm(),
    val rotationQuarterTurns: Int = 0,
    val durationMs: Long = 0L,
    val trimStartMs: Long = 0L,
    val trimEndMs: Long = 0L,
    val muteAudio: Boolean = false,
    val originalSizeBytes: Long = 0L,
)

data class StorageStats(
    val mediaBytes: Long = 0L,
    val messageCount: Int = 0,
    val chatCount: Int = 0,
    val callLogCount: Int = 0,
)

data class MothSticker(
    val id: String,
    val label: String,
    val imageLocalPath: String,
)

data class ContactPresence(
    val isOnline: Boolean = false,
    val lastSeen: Long = 0L,
    val label: String = "offline",
)

data class UserProfileDetails(
    val username: String,
    val avatarPath: String?,
    val avatarColor: Color,
    val isOnline: Boolean,
    val statusLabel: String,
    val joinedLabel: String,
    val localMessageCount: Int,
    val bio: String = "",
)

data class MothMessage(
    val id: String,
    val senderUsername: String = "",
    val text: String,
    val isMine: Boolean,
    val type: MessageType = MessageType.REGULAR,
    val reactionCount: Int = 0,
    val hasReacted: Boolean = false,
    val reactions: Map<String, List<String>> = emptyMap(),
    val viewOnceStatus: ViewOnceStatus = ViewOnceStatus.UNOPENED,
    val embersRemaining: Int = 10,
    val leaveTrace: Boolean = false,
    val burnStartAt: Long = 0L,
    val time: String = "now",
    val timestamp: Long = 0L,
    val attachmentType: AttachmentType? = null,
    val attachmentName: String? = null,
    val attachmentLocalPath: String? = null,
    val attachmentMimeType: String? = null,
    val attachmentSizeBytes: Long = 0L,
    val audioDurationSec: Int = 0,
    val replyToId: String? = null,
    val replyToSender: String? = null,
    val replyToPreview: String? = null,
    val isForwarded: Boolean = false,
    val isEdited: Boolean = false,
    val isDeleted: Boolean = false,
    val isPinned: Boolean = false,
    val isStarred: Boolean = false,
    val status: MessageStatus = MessageStatus.SENT,
    val sentAt: Long = 0L,
    val deliveredAt: Long = 0L,
    val readAt: Long = 0L,
    val listenedAt: Long = 0L,
)

data class MothConversation(
    val id: String,
    val name: String,
    val preview: String,
    val time: String,
    val avatarColor: Color,
    val avatarLocalPath: String? = null,
    val unreadCount: Int = 0,
    val isLit: Boolean = true,
    val isDisappearing: Boolean = false,
    val isViewOnce: Boolean = false,
    val messages: List<MothMessage> = emptyList(),
    val isGroup: Boolean = false,
    val groupIcon: String = "🏮",
    val admins: List<String> = emptyList(),
    val members: List<String> = emptyList(),
    val isPinned: Boolean = false,
    val isMuted: Boolean = false,
)

data class StarredMessageItem(
    val chatId: String,
    val chatName: String,
    val message: MothMessage,
)

data class MothCallLog(
    val id: String,
    val peerUsername: String,
    val callType: CallType,
    val direction: CallDirection,
    val durationSec: Int,
    val timestamp: Long,
    val timeLabel: String,
)

data class ActiveCallState(
    val callId: String,
    val peerUsername: String,
    val callType: CallType,
    val isCaller: Boolean,
    val status: String, // RINGING | CONNECTING | ACTIVE
    val startedAtMs: Long = 0L,
    val offerSdp: String? = null,
)

data class SharedNoteTopic(
    val id: String,
    val pairKey: String,
    val title: String,
    val content: String,
    val updatedBy: String,
    val updatedAt: Long,
)

data class TodSessionState(
    val sessionId: String,
    val active: Boolean = true,
    val summonedBy: String = "",
    val participants: List<String> = emptyList(),
    val turnUsername: String = "",
    val roundNumber: Int = 1,
    val promptType: String = "",
    val selectedMode: String = "",
    val promptText: String = "",
    val promptPickedBy: String = "",
    val lastActionText: String = "",
    val updatedAt: Long = 0L,
)

data class ScreentimePermissionEntry(
    val docId: String,
    val targetUser: String,
    val requester: String,
    val status: String, // PENDING | APPROVED | DENIED
    val requestedAt: Long = 0L,
    val respondedAt: Long = 0L,
)

data class ScreentimeUserSummary(
    val username: String,
    val todayMinutes: Int = 0,
    val farlightMinutes: Int = 0,
    val hasUsageAccess: Boolean = false,
    val topAppsText: String = "",
    val updatedAt: Long = 0L,
)

data class WishPairState(
    val pairId: String,
    val partnerUsername: String,
    val status: String, // PENDING | ACTIVE
    val requestedBy: String,
    val targetUser: String,
    val myText: String = "",
    val partnerText: String = "",
    val myUpdatedAt: Long = 0L,
    val partnerUpdatedAt: Long = 0L,
    val updatedAt: Long = 0L,
)

fun formatReplyPreview(message: MothMessage): String {
    if (message.isDeleted) return "deleted message"
    if (message.type == MessageType.VIEW_ONCE) {
        return when (message.attachmentType) {
            AttachmentType.PHOTO -> "view once photo"
            AttachmentType.VIDEO -> "view once video"
            AttachmentType.VOICE -> "view once voice note"
            AttachmentType.STICKER -> "view once sticker"
            AttachmentType.FILE -> "view once file"
            AttachmentType.CALL -> "voice call"
            null -> "view once"
        }
    }
    val typeLabel = when (message.attachmentType) {
        AttachmentType.PHOTO -> "photo"
        AttachmentType.VIDEO -> "video"
        AttachmentType.VOICE -> "voice note"
        AttachmentType.STICKER -> "sticker"
        AttachmentType.FILE -> "file"
        AttachmentType.CALL -> when (message.attachmentName) {
            CallDirection.MISSED.name -> "missed voice call"
            CallDirection.OUTGOING.name -> "outgoing voice call"
            else -> "voice call"
        }
        null -> null
    }
    return when {
        typeLabel != null && message.text.isNotBlank() -> "$typeLabel: ${message.text}".take(60)
        typeLabel != null -> typeLabel
        message.text.isNotBlank() -> message.text.take(60)
        else -> "message"
    }
}
