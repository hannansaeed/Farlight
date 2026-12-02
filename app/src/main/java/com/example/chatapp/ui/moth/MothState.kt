package com.example.chatapp.ui.moth

import android.Manifest
import android.app.AppOpsManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.Rect
import android.media.AudioAttributes
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.Process
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.util.Base64
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.core.app.NotificationCompat
import androidx.core.app.Person
import androidx.core.app.RemoteInput
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.graphics.drawable.IconCompat
import com.example.chatapp.MainActivity
import com.example.chatapp.R
import com.example.chatapp.ui.theme.AppFontOption
import com.example.chatapp.ui.theme.AppThemeOption
import com.example.chatapp.ui.theme.PixelifySans
import com.example.chatapp.ui.theme.activeAppTheme
import com.example.chatapp.ui.theme.activeUiFontScale
import java.lang.ref.WeakReference
import com.example.chatapp.ui.components.decodeOrientedBitmap
import com.example.chatapp.crypto.EcdhAesGcmCrypto
import com.example.chatapp.data.local.ChatDatabaseProvider
import com.example.chatapp.data.local.MothCallLogEntity
import com.example.chatapp.data.local.MothChatEntity
import com.example.chatapp.data.local.MothMessageEntity
import com.example.chatapp.data.local.MothStickerEntity
import com.example.chatapp.ui.calls.WebRtcCallManager
import com.google.firebase.FirebaseApp
import com.google.firebase.firestore.DocumentChange
import com.google.firebase.firestore.DocumentSnapshot
import com.google.firebase.firestore.FieldValue
import com.google.firebase.firestore.FirebaseFirestore
import com.google.firebase.firestore.ListenerRegistration
import com.google.firebase.firestore.SetOptions
import com.google.firebase.messaging.FirebaseMessaging
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.util.UnstableApi
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.DefaultEncoderFactory
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import androidx.media3.transformer.VideoEncoderSettings
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.nio.ByteBuffer
import kotlin.coroutines.resume
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Date
import java.util.Locale
import java.util.UUID
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SafExportRequiredException(
    val fileName: String,
    val mimeType: String,
) : Exception("SAF export required on Android < 10")

class MothState(
    private val context: Context,
    private val scope: CoroutineScope,
    private val startLiveStreams: Boolean = true,
) {
    private val appContext = context.applicationContext
    private val prefs = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val mothDao by lazy { ChatDatabaseProvider.get(appContext).mothDao() }
    val mediaDir: File by lazy { File(appContext.filesDir, "moth_media").apply { mkdirs() } }
    private val instanceToken = UUID.randomUUID().toString()

    private val db: FirebaseFirestore by lazy {
        try {
            FirebaseApp.initializeApp(appContext)
        } catch (_: Exception) {}
        FirebaseFirestore.getInstance(
            appContext.getString(R.string.firestore_database_id)
        )
    }

    val crypto by lazy { EcdhAesGcmCrypto(appContext) }
    val webRtcManager by lazy { WebRtcCallManager(appContext, db) }
    val voiceRecorder by lazy { VoiceNoteRecorder(appContext, mediaDir, scope) }
    val voicePlayer by lazy { VoiceNotePlayer(scope) }

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val burnMutex = Mutex()
    private val receiptMutex = Mutex()
    private val markReadMutex = Mutex()
    private val pendingReceiptMutex = Mutex()
    private val groupKeysCache = ConcurrentHashMap<String, ByteArray>()

    var currentUsername by mutableStateOf("")
    var userAvatarColor by mutableStateOf(Color(0xFFB8A9E8))
    var userAvatarPath by mutableStateOf<String?>(null)
    var userBio by mutableStateOf(prefs.getString(KEY_USER_BIO, "") ?: "")
    var isAppInForeground by mutableStateOf(true)

    val isLoggedIn: Boolean
        get() = currentUsername.isNotBlank()

    // Privacy, Screen & Notification Controls
    var screenshotBlockingEnabled by mutableStateOf(prefs.getBoolean(KEY_SCREENSHOT_BLOCK, false))
        private set
    var hideTypingIndicators by mutableStateOf(prefs.getBoolean(KEY_HIDE_TYPING, false))
        private set
    var disableReadReceipts by mutableStateOf(prefs.getBoolean(KEY_DISABLE_READ_RECEIPTS, false))
        private set
    var messageFontScale by mutableStateOf(prefs.getFloat(KEY_FONT_SCALE, 1.0f))
        private set
    var uiFontScale by mutableStateOf(prefs.getFloat(KEY_UI_FONT_SCALE, 1.0f).coerceIn(0.75f, 1.35f))
        private set
    var selectedFontId by mutableStateOf(
        prefs.getString(KEY_APP_FONT, AppFontOption.PIXELIFY_SANS.id) ?: AppFontOption.PIXELIFY_SANS.id
    )
        private set
    var selectedThemeId by mutableStateOf(
        prefs.getString(KEY_APP_THEME, AppThemeOption.LANTERN_NIGHT.id) ?: AppThemeOption.LANTERN_NIGHT.id
    )
        private set
    var appLockEnabled by mutableStateOf(prefs.getBoolean(KEY_APP_LOCK_ENABLED, false))
        private set
    var isAppLocked by mutableStateOf(false)
        private set
    var isViewingViewOnce by mutableStateOf(false)
    var messageNotificationsEnabled by mutableStateOf(prefs.getBoolean(KEY_MSG_NOTIF, true))
        private set
    var callNotificationsEnabled by mutableStateOf(prefs.getBoolean(KEY_CALL_NOTIF, true))
        private set
    var notificationPreviewsEnabled by mutableStateOf(prefs.getBoolean(KEY_NOTIF_PREVIEW, true))
        private set
    var saveMediaByDefault by mutableStateOf(prefs.getBoolean(KEY_SAVE_MEDIA_DEFAULT, false))
        private set
    private val saveMediaOverrides = mutableStateMapOf<String, Boolean>()

    var conversations by mutableStateOf<List<MothConversation>>(emptyList())
    var allStarredMessages by mutableStateOf<List<StarredMessageItem>>(emptyList())
    var customReactionEmojis by mutableStateOf(loadCustomReactionEmojis())
        private set
    var activeChatId by mutableStateOf<String?>(null)
    var activeMessages by mutableStateOf<List<MothMessage>>(emptyList())
    var isContactTyping by mutableStateOf(false)
    var activeContactPresence by mutableStateOf(ContactPresence())
    var customStickers by mutableStateOf<List<MothSticker>>(emptyList())
    var callLogs by mutableStateOf<List<MothCallLog>>(emptyList())
    var activeCall by mutableStateOf<ActiveCallState?>(null)
    val contactOnlineMap = mutableStateMapOf<String, Boolean>()
    val videoUploadProgressMap = mutableStateMapOf<String, Float>()
    private val mainHandler = Handler(Looper.getMainLooper())

    // Fun Hub: Shared Notes, Screentime & Internet TOD Bot
    var sharedNoteTopics by mutableStateOf<List<SharedNoteTopic>>(emptyList())
    var activeNotePeer by mutableStateOf<String?>(null)
    var activeChatTodSession by mutableStateOf<TodSessionState?>(null)
    var incomingScreentimeRequests by mutableStateOf<List<ScreentimePermissionEntry>>(emptyList())
    val outgoingScreentimePermissions = mutableStateMapOf<String, ScreentimePermissionEntry>()
    val peerScreentimeSummaries = mutableStateMapOf<String, ScreentimeUserSummary>()
    var myScreentimeSummary by mutableStateOf(ScreentimeUserSummary(username = ""))
    var wishNotifEnabled by mutableStateOf(prefs.getBoolean(KEY_WISH_NOTIF_ENABLED, false))
        private set
    var activeWishPair by mutableStateOf<WishPairState?>(null)
        private set
    var pendingIncomingWishes by mutableStateOf<List<WishPairState>>(emptyList())
        private set
    var pendingOutgoingWish by mutableStateOf<WishPairState?>(null)
        private set

    @Volatile private var volatileActiveChatId: String? = null
    @Volatile private var volatileIsAppInForeground: Boolean = startLiveStreams
    @Volatile private var isDisposed: Boolean = false
    private var foregroundSessionStartedAtMs: Long = System.currentTimeMillis()

    private var localChatsJob: Job? = null
    private var localMessagesJob: Job? = null
    private var localStarredJob: Job? = null
    private var localStickersJob: Job? = null
    private var localCallLogsJob: Job? = null
    private var burnMonitorJob: Job? = null
    private var presenceHeartbeatJob: Job? = null
    private var typingTimeoutJob: Job? = null
    private var callTimerJob: Job? = null

    private var relayListener: ListenerRegistration? = null
    private var typingListener: ListenerRegistration? = null
    private var presenceListener: ListenerRegistration? = null
    private var cloudChatsListener: ListenerRegistration? = null
    private var cloudStickersListener: ListenerRegistration? = null
    private var myProfileListener: ListenerRegistration? = null
    private var incomingCallListener: ListenerRegistration? = null
    private var groupMetaListener: ListenerRegistration? = null
    private var sharedNotesListener: ListenerRegistration? = null
    private var todSessionListener: ListenerRegistration? = null
    private var screentimeIncomingListener: ListenerRegistration? = null
    private var screentimeOutgoingListener: ListenerRegistration? = null
    private val screentimeStatsListeners = ConcurrentHashMap<String, ListenerRegistration>()
    private var wishPairsListener: ListenerRegistration? = null
    private var pushConfigListener: ListenerRegistration? = null

    private val listPresenceListeners = ConcurrentHashMap<String, ListenerRegistration>()
    private val contactPresenceSnapshots = ConcurrentHashMap<String, DocumentSnapshot>()
    private val processingRelayIds = ConcurrentHashMap.newKeySet<String>()
    private val syncedAvatarUsers = ConcurrentHashMap.newKeySet<String>()
    private var lastTypingSentAt: Long = 0L
    private var lastTypingSentState: Boolean = false
    private var lastPausedAtMs: Long = 0L
    @Volatile private var serverClockOffsetMs: Long = 0L

    private fun serverNow(): Long = System.currentTimeMillis() + serverClockOffsetMs

    fun isContactOnline(username: String): Boolean {
        val clean = username.trim().lowercase()
        if (clean == "support") return true
        return contactOnlineMap[clean] == true
    }

    init {
        if (!startLiveStreams) {
            isAppInForeground = false
            volatileIsAppInForeground = false
        } else {
            globalIsForeground = true
        }
        prefs.all.forEach { (k, v) ->
            if (k.startsWith(KEY_SAVE_MEDIA_USER_PREFIX) && v is Boolean) {
                val userKey = k.removePrefix(KEY_SAVE_MEDIA_USER_PREFIX).trim().lowercase()
                if (userKey.isNotBlank()) saveMediaOverrides[userKey] = v
            }
        }
        val fontOption = AppFontOption.fromId(selectedFontId)
        selectedFontId = fontOption.id
        PixelifySans = fontOption.fontFamily
        activeUiFontScale = uiFontScale

        val themeOption = AppThemeOption.fromId(selectedThemeId)
        selectedThemeId = themeOption.id
        activeAppTheme = themeOption

        val savedUser = prefs.getString(KEY_LOGGED_IN_USER, "")?.trim()?.lowercase().orEmpty()
        val savedColorArgb = prefs.getInt(KEY_AVATAR_COLOR, Color(0xFFB8A9E8).toArgb())
        userAvatarColor = Color(savedColorArgb)

        if (savedUser.isNotBlank()) {
            currentUsername = savedUser
            if (!startLiveStreams) {
                crypto.initializeForUser(savedUser)
            }
            if (startLiveStreams && appLockEnabled && !prefs.getString(KEY_APP_LOCK_PIN_HASH, null).isNullOrBlank()) {
                isAppLocked = true
            }
        }

        if (startLiveStreams) {
            activeInstanceRef = WeakReference(this)
            globalActiveInstanceId = instanceToken
            // Move Room / Keystore / filesystem / notification channel / Firestore bootstrap off main thread
            ioScope.launch {
                ensureNotificationChannel()
                if (savedUser.isNotBlank() && currentUsername == savedUser) {
                    loadSavedAvatarForUser(savedUser)
                    startSessionStreams(savedUser)
                }
                try {
                    val supportRef = db.collection("users").document("support")
                    val snap = supportRef.get().await()
                    if (!snap.exists()) {
                        supportRef.set(
                            mapOf(
                                "username" to "support",
                                "passphrase" to "support123",
                                "createdAt" to FieldValue.serverTimestamp()
                            )
                        ).await()
                    }
                } catch (_: Exception) {}
            }
        }
    }

    // -------------------------------------------------------------------------
    // Privacy & Screen Settings
    // -------------------------------------------------------------------------

    fun setScreenshotBlocking(enabled: Boolean) {
        screenshotBlockingEnabled = enabled
        prefs.edit().putBoolean(KEY_SCREENSHOT_BLOCK, enabled).apply()
    }

    fun setHideTyping(enabled: Boolean) {
        hideTypingIndicators = enabled
        prefs.edit().putBoolean(KEY_HIDE_TYPING, enabled).apply()
        if (enabled) {
            activeChatId?.let { updateMyTypingStatus(it, false) }
        }
    }

    fun updateDisableReadReceipts(enabled: Boolean) {
        disableReadReceipts = enabled
        prefs.edit().putBoolean(KEY_DISABLE_READ_RECEIPTS, enabled).apply()
    }

    fun setFontScale(scale: Float) {
        messageFontScale = scale
        prefs.edit().putFloat(KEY_FONT_SCALE, scale).apply()
    }

    fun updateUiFontScale(scale: Float) {
        val clamped = scale.coerceIn(0.75f, 1.35f)
        uiFontScale = clamped
        activeUiFontScale = clamped
        prefs.edit().putFloat(KEY_UI_FONT_SCALE, clamped).apply()
    }

    fun setAppFont(option: AppFontOption) {
        selectedFontId = option.id
        PixelifySans = option.fontFamily
        prefs.edit().putString(KEY_APP_FONT, option.id).apply()
    }

    fun setAppTheme(option: AppThemeOption) {
        selectedThemeId = option.id
        activeAppTheme = option
        prefs.edit().putString(KEY_APP_THEME, option.id).apply()
    }

    fun setMessageNotifications(enabled: Boolean) {
        messageNotificationsEnabled = enabled
        prefs.edit().putBoolean(KEY_MSG_NOTIF, enabled).apply()
        MothBackgroundSync.syncState(appContext)
    }

    fun setCallNotifications(enabled: Boolean) {
        callNotificationsEnabled = enabled
        prefs.edit().putBoolean(KEY_CALL_NOTIF, enabled).apply()
        MothBackgroundSync.syncState(appContext)
    }

    fun setNotificationPreviews(enabled: Boolean) {
        notificationPreviewsEnabled = enabled
        prefs.edit().putBoolean(KEY_NOTIF_PREVIEW, enabled).apply()
    }

    fun updateSaveMediaByDefault(enabled: Boolean) {
        saveMediaByDefault = enabled
        prefs.edit().putBoolean(KEY_SAVE_MEDIA_DEFAULT, enabled).apply()
    }

    fun getSaveMediaOverrideForUser(username: String): Boolean? {
        val clean = username.trim().removePrefix("@").lowercase()
        if (clean.isBlank()) return null
        return saveMediaOverrides[clean]
    }

    fun shouldAutoSaveMediaForUser(username: String): Boolean {
        val clean = username.trim().removePrefix("@").lowercase()
        if (clean.isBlank() || clean == "support") return false
        return saveMediaOverrides[clean] ?: saveMediaByDefault
    }

    fun updateSaveMediaForUser(username: String, enabled: Boolean?) {
        val clean = username.trim().removePrefix("@").lowercase()
        if (clean.isBlank() || clean == "support") return
        val key = "$KEY_SAVE_MEDIA_USER_PREFIX$clean"
        if (enabled == null) {
            saveMediaOverrides.remove(clean)
            prefs.edit().remove(key).apply()
        } else {
            saveMediaOverrides[clean] = enabled
            prefs.edit().putBoolean(key, enabled).apply()
        }
    }

    fun enableAppLock(pin: String): Boolean {
        val clean = pin.trim()
        if (clean.length != 4 || !clean.all { it.isDigit() }) return false
        prefs.edit()
            .putString(KEY_APP_LOCK_PIN_HASH, sha256(clean))
            .putBoolean(KEY_APP_LOCK_ENABLED, true)
            .apply()
        appLockEnabled = true
        isAppLocked = false
        return true
    }

    fun disableAppLock() {
        prefs.edit()
            .remove(KEY_APP_LOCK_PIN_HASH)
            .putBoolean(KEY_APP_LOCK_ENABLED, false)
            .apply()
        appLockEnabled = false
        isAppLocked = false
    }

    fun unlockApp(pin: String): Boolean {
        val storedHash = prefs.getString(KEY_APP_LOCK_PIN_HASH, null) ?: return true
        return if (sha256(pin.trim()) == storedHash) {
            isAppLocked = false
            val owner = currentUsername
            val openChat = volatileActiveChatId ?: activeChatId
            if (owner.isNotBlank() && isAppInForeground && !openChat.isNullOrBlank()) {
                ioScope.launch {
                    val targetConv = mothDao.getChat(openChat)
                    val peer = targetConv?.otherUsername?.lowercase()
                        ?: globalOpenChatPeer?.takeIf { it.isNotBlank() }
                        ?: openChat.substringAfter("::", openChat).lowercase()
                    mothDao.markChatRead(openChat)
                    targetConv?.let { syncChatToCloud(it.copy(unreadCount = 0)) }
                    markIncomingMessagesAsRead(owner, openChat, peer, targetConv?.isGroup == true)
                    flushPendingReceipts(owner)
                }
            }
            true
        } else {
            false
        }
    }

    private fun sha256(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    // -------------------------------------------------------------------------
    // Notifications & Foreground Presence
    // -------------------------------------------------------------------------

    private fun ensureNotificationChannel() {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureFarlightNotificationChannel(nm)
    }

    private fun loadSavedAvatarForUser(username: String) {
        val path = prefs.getString("${KEY_AVATAR_PATH}_$username", null)
        userAvatarPath = if (!path.isNullOrBlank() && File(path).exists()) path else null
    }

    private fun deleteOldUserAvatarFiles(username: String, keepPath: String? = null) {
        try {
            val prefix = "my_avatar_${username}"
            mediaDir.listFiles()?.forEach { file ->
                if (file.name.startsWith(prefix) && file.absolutePath != keepPath) {
                    file.delete()
                }
            }
        } catch (_: Exception) {}
    }

    fun setAppForeground(inForeground: Boolean) {
        volatileIsAppInForeground = inForeground
        globalIsForeground = inForeground
        isAppInForeground = inForeground
        val user = currentUsername
        val now = System.currentTimeMillis()
        if (!inForeground) {
            lastPausedAtMs = now
            recordFarlightUsageInterval(now)
        } else {
            foregroundSessionStartedAtMs = now
            if (user.isNotBlank() && appLockEnabled && lastPausedAtMs > 0L) {
                if (now - lastPausedAtMs > 2500L) {
                    isAppLocked = true
                }
            }
            val openChat = volatileActiveChatId ?: activeChatId
            val openPeer = globalOpenChatPeer
            if (!openChat.isNullOrBlank() || !openPeer.isNullOrBlank()) {
                cancelNotificationForTarget(openChat.orEmpty(), openPeer.orEmpty())
            }
            if (user.isNotBlank()) {
                if (!openChat.isNullOrBlank() && !isAppLocked) {
                    ioScope.launch {
                        val targetConv = mothDao.getChat(openChat)
                        val peer = targetConv?.otherUsername?.lowercase()
                            ?: openPeer?.takeIf { it.isNotBlank() }
                            ?: openChat.substringAfter("::", openChat).lowercase()
                        mothDao.markChatRead(openChat)
                        targetConv?.let { syncChatToCloud(it.copy(unreadCount = 0)) }
                        markIncomingMessagesAsRead(user, openChat, peer, targetConv?.isGroup == true)
                    }
                }
                ioScope.launch { flushPendingReceipts(user) }
                refreshMyScreentimeAndPublish()
            }
        }
        if (user.isNotBlank()) {
            publishMyPresence(user, inForeground)
        }
    }

    private fun publishMyPresence(username: String, online: Boolean) {
        ioScope.launch {
            try {
                val docRef = db.collection("presence").document(username)
                docRef.set(
                    mapOf(
                        "isOnline" to online,
                        "lastSeen" to System.currentTimeMillis(),
                        "serverSeenAt" to FieldValue.serverTimestamp(),
                    )
                ).await()
                if (online) {
                    val snap = docRef.get().await()
                    val serverMs = snap.getTimestamp("serverSeenAt")?.toDate()?.time
                    if (serverMs != null) {
                        serverClockOffsetMs = serverMs - System.currentTimeMillis()
                    }
                }
            } catch (_: Exception) {}
        }
    }

    // -------------------------------------------------------------------------
    // Profile & Avatars
    // -------------------------------------------------------------------------

    private fun loadCustomReactionEmojis(): List<String> {
        val raw = prefs.getString(KEY_CUSTOM_REACTIONS, null)
        if (raw.isNullOrBlank()) return DEFAULT_REACTIONS
        return try {
            val arr = JSONArray(raw)
            val parsed = (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
            if (parsed.isNotEmpty()) parsed.take(8) else DEFAULT_REACTIONS
        } catch (_: Exception) {
            DEFAULT_REACTIONS
        }
    }

    fun updateCustomReactionEmojis(emojis: List<String>) {
        val clean = emojis.map { it.trim() }.filter { it.isNotBlank() }.distinct().take(8)
        if (clean.isEmpty()) return
        customReactionEmojis = clean
        prefs.edit().putString(KEY_CUSTOM_REACTIONS, JSONArray(clean).toString()).apply()
    }

    fun resetCustomReactionEmojis() {
        customReactionEmojis = DEFAULT_REACTIONS
        prefs.edit().remove(KEY_CUSTOM_REACTIONS).apply()
    }

    fun updateAvatarColor(color: Color) {
        userAvatarColor = color
        prefs.edit().putInt(KEY_AVATAR_COLOR, color.toArgb()).apply()
        val user = currentUsername
        if (user.isNotBlank()) {
            ioScope.launch {
                try {
                    db.collection("users").document(user).set(
                        mapOf("avatarColorArgb" to color.toArgb().toLong()),
                        SetOptions.merge()
                    ).await()
                } catch (_: Exception) {}
            }
        }
    }

    fun updateBio(newBio: String, onComplete: () -> Unit = {}) {
        val clean = newBio.trim().take(120)
        userBio = clean
        prefs.edit().putString(KEY_USER_BIO, clean).apply()
        val user = currentUsername
        if (user.isBlank()) {
            onComplete()
            return
        }
        scope.launch {
            try {
                withContext(Dispatchers.IO) {
                    db.collection("users").document(user).set(
                        mapOf("bio" to clean),
                        SetOptions.merge()
                    ).await()
                }
            } catch (_: Exception) {}
            onComplete()
        }
    }

    fun updatePassphrase(currentPass: String, newPass: String, onResult: (String?) -> Unit) {
        val user = currentUsername
        val cleanCurrent = currentPass.trim()
        val cleanNew = newPass.trim()
        if (user.isBlank()) {
            onResult("Not logged in"); return
        }
        if (cleanNew.length < 3) {
            onResult("New passphrase must be at least 3 characters"); return
        }
        scope.launch {
            try {
                val userRef = db.collection("users").document(user)
                val doc = withContext(Dispatchers.IO) { userRef.get().await() }
                val stored = doc.getString("passphrase") ?: ""
                if (stored != cleanCurrent) {
                    onResult("Current passphrase is incorrect")
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    userRef.update("passphrase", cleanNew).await()
                }
                onResult(null)
            } catch (e: Exception) {
                onResult(e.localizedMessage ?: "Failed to update passphrase")
            }
        }
    }

    fun changeUsername(newUsername: String, onResult: (String?) -> Unit) {
        val oldUser = currentUsername
        val cleanNew = newUsername.trim().lowercase()
        if (oldUser.isBlank()) {
            onResult("Not logged in"); return
        }
        if (cleanNew.length < 3) {
            onResult("Username must be at least 3 characters"); return
        }
        if (cleanNew == oldUser) {
            onResult(null); return
        }
        scope.launch {
            try {
                val newUserRef = db.collection("users").document(cleanNew)
                val newDoc = withContext(Dispatchers.IO) { newUserRef.get().await() }
                if (newDoc.exists()) {
                    onResult("Lantern handle '$cleanNew' is already taken")
                    return@launch
                }
                withContext(Dispatchers.IO) {
                    val oldUserRef = db.collection("users").document(oldUser)
                    val oldDoc = oldUserRef.get().await()
                    val data = (oldDoc.data ?: emptyMap()).toMutableMap()
                    data["username"] = cleanNew
                    newUserRef.set(data).await()

                    // Migrate cloud chats subcollection
                    val oldChatsSnap = oldUserRef.collection("chats").get().await()
                    for (chatDoc in oldChatsSnap.documents) {
                        val chatData = (chatDoc.data ?: emptyMap()).toMutableMap()
                        val docKey = chatDoc.id
                        chatData["ownerUsername"] = cleanNew
                        if (chatData["isGroup"] != true) {
                            chatData["id"] = chatIdFor(cleanNew, docKey)
                        } else {
                            chatData["id"] = chatIdFor(cleanNew, docKey)
                        }
                        newUserRef.collection("chats").document(docKey).set(chatData).await()
                    }
                    // Migrate cloud stickers subcollection
                    val oldStickersSnap = oldUserRef.collection("stickers").get().await()
                    for (stkDoc in oldStickersSnap.documents) {
                        stkDoc.data?.let { newUserRef.collection("stickers").document(stkDoc.id).set(it).await() }
                    }

                    // Preserve E2EE keypair under new username
                    crypto.copyUserKeyPairForRename(oldUser, cleanNew)

                    // Migrate local Room rows
                    val existingChats = mothDao.getChatsOnce(oldUser)
                    for (c in existingChats) {
                        val suffix = c.id.substringAfter("::", c.otherUsername)
                        val nextChatId = chatIdFor(cleanNew, suffix)
                        mothDao.updateChatId(c.id, nextChatId)
                        mothDao.updateMessagesChatId(c.id, nextChatId)
                    }
                    mothDao.migrateChatsOwner(oldUser, cleanNew)
                    mothDao.migrateMessagesOwner(oldUser, cleanNew)
                    mothDao.migrateStickersOwner(oldUser, cleanNew)
                    mothDao.migrateCallLogsOwner(oldUser, cleanNew)

                    prefs.getString("${KEY_AVATAR_PATH}_$oldUser", null)?.let { oldPath ->
                        prefs.edit().putString("${KEY_AVATAR_PATH}_$cleanNew", oldPath).apply()
                    }
                    try { db.collection("presence").document(oldUser).delete().await() } catch (_: Exception) {}
                }

                persistSession(cleanNew)
                loadSavedAvatarForUser(cleanNew)
                startSessionStreams(cleanNew)
                onResult(null)
            } catch (e: Exception) {
                onResult(e.localizedMessage ?: "Failed to change username")
            }
        }
    }

    suspend fun updateCustomAvatar(uri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val bitmap = decodeOrientedBitmap(appContext, uri, maxDim = 1200)
                ?: return@withContext Result.failure(IllegalArgumentException("Unable to read photo"))
            val side = minOf(bitmap.width, bitmap.height)
            val xOff = (bitmap.width - side) / 2
            val yOff = (bitmap.height - side) / 2
            val cropped = Bitmap.createBitmap(bitmap, xOff, yOff, side, side)
            if (cropped !== bitmap) bitmap.recycle()
            try {
                updateCustomAvatarBitmap(cropped)
            } finally {
                if (!cropped.isRecycled) cropped.recycle()
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun updateCustomAvatarBitmap(bitmap: Bitmap): Result<Unit> = withContext(Dispatchers.IO) {
        val user = currentUsername
        if (user.isBlank()) return@withContext Result.failure(IllegalStateException("Not logged in"))
        try {
            val scaled = if (bitmap.width > 300 || bitmap.height > 300) {
                Bitmap.createScaledBitmap(bitmap, 300, 300, true)
            } else bitmap

            val outStream = ByteArrayOutputStream()
            var quality = 80
            scaled.compress(Bitmap.CompressFormat.JPEG, quality, outStream)
            while (outStream.size() > MAX_AVATAR_BYTES && quality > 30) {
                outStream.reset()
                quality -= 15
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, outStream)
            }

            if (scaled !== bitmap) scaled.recycle()

            val bytes = outStream.toByteArray()
            val avatarFile = File(mediaDir, "my_avatar_${user}_${System.currentTimeMillis()}.jpg")
            avatarFile.writeBytes(bytes)
            deleteOldUserAvatarFiles(user, keepPath = avatarFile.absolutePath)

            withContext(Dispatchers.Main) {
                userAvatarPath = avatarFile.absolutePath
            }
            prefs.edit().putString("${KEY_AVATAR_PATH}_$user", avatarFile.absolutePath).apply()

            val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            try {
                db.collection("users").document(user).set(
                    mapOf(
                        "avatarBase64" to base64,
                        "avatarColorArgb" to userAvatarColor.toArgb().toLong(),
                    ),
                    SetOptions.merge()
                ).await()
            } catch (_: Exception) {}

            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun clearCustomAvatar() {
        val user = currentUsername
        if (user.isBlank()) return
        userAvatarPath = null
        prefs.edit().remove("${KEY_AVATAR_PATH}_$user").apply()
        ioScope.launch {
            deleteOldUserAvatarFiles(user, keepPath = null)
            try {
                db.collection("users").document(user)
                    .update("avatarBase64", FieldValue.delete()).await()
            } catch (_: Exception) {}
        }
    }

    // -------------------------------------------------------------------------
    // Authentication & Session Streams
    // -------------------------------------------------------------------------

    fun registerUser(
        username: String,
        passphrase: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ) {
        val cleanUser = username.trim().removePrefix("@").lowercase()
        val cleanPass = passphrase.trim()

        if (cleanUser.length < 3) {
            onError("Username must be at least 3 characters")
            return
        }
        if (cleanUser.contains("/")) {
            onError("Username cannot contain '/'")
            return
        }
        if (cleanPass.length < 3) {
            onError("Passphrase must be at least 3 characters")
            return
        }

        scope.launch {
            try {
                val userRef = db.collection("users").document(cleanUser)
                val doc = withContext(Dispatchers.IO) { userRef.get().await() }
                if (doc.exists()) {
                    onError("Lantern handle '$cleanUser' is already taken")
                    return@launch
                }

                withContext(Dispatchers.IO) {
                    val myPubKey = crypto.initializeForUser(cleanUser)
                    val userPayload = mapOf(
                        "username" to cleanUser,
                        "passphrase" to cleanPass,
                        "avatarColorArgb" to userAvatarColor.toArgb().toLong(),
                        "e2eePublicKey" to myPubKey,
                        "createdAt" to FieldValue.serverTimestamp()
                    )
                    userRef.set(userPayload).await()
                }

                persistSession(cleanUser)
                withContext(Dispatchers.IO) {
                    loadSavedAvatarForUser(cleanUser)
                    startSessionStreams(cleanUser)
                }
                onSuccess()
            } catch (e: Exception) {
                onError(e.localizedMessage ?: "Registration failed")
            }
        }
    }

    fun loginUser(
        username: String,
        passphrase: String,
        onSuccess: () -> Unit,
        onError: (String) -> Unit
    ) {
        val cleanUser = username.trim().removePrefix("@").lowercase()
        val cleanPass = passphrase.trim()

        if (cleanUser.isBlank() || cleanPass.isBlank()) {
            onError("Please enter username and passphrase")
            return
        }
        if (cleanUser.contains("/")) {
            onError("Invalid lantern handle")
            return
        }

        scope.launch {
            try {
                val userRef = db.collection("users").document(cleanUser)
                val doc = withContext(Dispatchers.IO) { userRef.get().await() }
                if (!doc.exists()) {
                    onError("No lantern found for '$cleanUser'")
                    return@launch
                }

                val storedPass = doc.getString("passphrase") ?: ""
                if (storedPass != cleanPass) {
                    onError("Incorrect passphrase")
                    return@launch
                }

                val remoteColor = doc.getLong("avatarColorArgb")
                if (remoteColor != null) {
                    userAvatarColor = Color(remoteColor.toInt())
                    prefs.edit().putInt(KEY_AVATAR_COLOR, remoteColor.toInt()).apply()
                }
                val remoteBio = doc.getString("bio").orEmpty()
                userBio = remoteBio
                prefs.edit().putString(KEY_USER_BIO, remoteBio).apply()
                val remoteAvatarBase64 = doc.getString("avatarBase64")
                withContext(Dispatchers.IO) {
                    if (!remoteAvatarBase64.isNullOrBlank()) {
                        val dest = File(mediaDir, "my_avatar_${cleanUser}.jpg")
                        try {
                            dest.writeBytes(Base64.decode(remoteAvatarBase64, Base64.NO_WRAP))
                            deleteOldUserAvatarFiles(cleanUser, keepPath = dest.absolutePath)
                            prefs.edit().putString("${KEY_AVATAR_PATH}_$cleanUser", dest.absolutePath).apply()
                        } catch (_: Exception) {}
                    } else {
                        deleteOldUserAvatarFiles(cleanUser, keepPath = null)
                        prefs.edit().remove("${KEY_AVATAR_PATH}_$cleanUser").apply()
                    }
                }

                persistSession(cleanUser)
                withContext(Dispatchers.IO) {
                    loadSavedAvatarForUser(cleanUser)
                    startSessionStreams(cleanUser)
                }
                onSuccess()
            } catch (e: Exception) {
                onError(e.localizedMessage ?: "Login failed")
            }
        }
    }

    private fun persistSession(username: String) {
        currentUsername = username
        prefs.edit().putString(KEY_LOGGED_IN_USER, username).apply()
    }

    private fun stopAllStreamsAndJobs() {
        localChatsJob?.cancel(); localChatsJob = null
        localMessagesJob?.cancel(); localMessagesJob = null
        localStarredJob?.cancel(); localStarredJob = null
        localStickersJob?.cancel(); localStickersJob = null
        localCallLogsJob?.cancel(); localCallLogsJob = null
        burnMonitorJob?.cancel(); burnMonitorJob = null
        presenceHeartbeatJob?.cancel(); presenceHeartbeatJob = null
        typingTimeoutJob?.cancel(); typingTimeoutJob = null
        callTimerJob?.cancel(); callTimerJob = null

        relayListener?.remove(); relayListener = null
        typingListener?.remove(); typingListener = null
        presenceListener?.remove(); presenceListener = null
        cloudChatsListener?.remove(); cloudChatsListener = null
        cloudStickersListener?.remove(); cloudStickersListener = null
        myProfileListener?.remove(); myProfileListener = null
        incomingCallListener?.remove(); incomingCallListener = null
        groupMetaListener?.remove(); groupMetaListener = null
        sharedNotesListener?.remove(); sharedNotesListener = null
        todSessionListener?.remove(); todSessionListener = null
        screentimeIncomingListener?.remove(); screentimeIncomingListener = null
        screentimeOutgoingListener?.remove(); screentimeOutgoingListener = null
        screentimeStatsListeners.values.forEach { it.remove() }
        screentimeStatsListeners.clear()
        wishPairsListener?.remove(); wishPairsListener = null
        pushConfigListener?.remove(); pushConfigListener = null
        listPresenceListeners.values.forEach { it.remove() }
        listPresenceListeners.clear()
    }

    fun dispose() {
        if (isDisposed) return
        isDisposed = true
        stopAllStreamsAndJobs()
        if (globalActiveInstanceId == instanceToken) {
            globalActiveInstanceId = null
            globalOpenChatId = null
            globalOpenChatPeer = null
            globalIsForeground = false
        }
        ioScope.cancel()
        if (startLiveStreams && currentUsername.isNotBlank()) {
            MothBackgroundSync.onUiDetached(appContext)
        }
    }

    fun signOut() {
        val oldUser = currentUsername
        if (oldUser.isNotBlank()) {
            publishMyPresence(oldUser, false)
            activeChatId?.let { updateMyTypingStatus(it, false) }
        }
        voiceRecorder.cancelRecording()
        voicePlayer.stop()
        if (activeCall != null) {
            declineOrEndCall()
        }

        prefs.edit().remove(KEY_LOGGED_IN_USER).apply()
        if (oldUser.isNotBlank()) {
            val clearScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            clearScope.launch {
                try {
                    FirebaseMessaging.getInstance().unsubscribeFromTopic(fcmTopicForUser(oldUser)).await()
                } catch (_: Exception) {}
                try {
                    db.collection("users").document(oldUser)
                        .set(
                            mapOf(
                                "fcmToken" to FieldValue.delete(),
                                "fcmUpdatedAt" to FieldValue.serverTimestamp(),
                            ),
                            SetOptions.merge(),
                        ).await()
                } catch (_: Exception) {}
                clearScope.cancel()
            }
        }
        MothBackgroundSync.syncState(appContext)
        stopAllStreamsAndJobs()
        contactPresenceSnapshots.clear()
        contactOnlineMap.clear()

        processingRelayIds.clear()
        syncedAvatarUsers.clear()
        groupKeysCache.clear()
        currentUsername = ""
        userAvatarPath = null
        userBio = ""
        volatileActiveChatId = null
        globalOpenChatId = null
        globalOpenChatPeer = null
        activeChatId = null
        isAppLocked = false
        conversations = emptyList()
        allStarredMessages = emptyList()
        activeMessages = emptyList()
        customStickers = emptyList()
        callLogs = emptyList()
        isContactTyping = false
        activeContactPresence = ContactPresence()
        sharedNoteTopics = emptyList()
        activeNotePeer = null
        activeChatTodSession = null
        incomingScreentimeRequests = emptyList()
        outgoingScreentimePermissions.clear()
        peerScreentimeSummaries.clear()
        activeWishPair = null
        pendingIncomingWishes = emptyList()
        pendingOutgoingWish = null
        cancelWishPersistentNotification(appContext)
    }

    private fun startSessionStreams(username: String) {
        if (username.isBlank()) return
        MothBackgroundSync.onUiAttached(appContext)

        // Initialize E2EE keypair & publish public key to Firestore
        val myPubKey = crypto.initializeForUser(username)
        ioScope.launch {
            if (myPubKey.isNotBlank()) {
                try {
                    db.collection("users").document(username).set(
                        mapOf("e2eePublicKey" to myPubKey),
                        SetOptions.merge()
                    ).await()
                } catch (_: Exception) {}
            }
            syncFcmRegistration(username)
        }

        publishMyPresence(username, isAppInForeground)

        ioScope.launch {
            ensureLocalSupportChatExists(username)
            processBurningMessages(username)
            cleanupStaleTypingDocs(username)
            cleanupOrphanedLocalFiles(username)
            flushPendingReceipts(username)
        }

        // Own profile sync
        myProfileListener?.remove()
        myProfileListener = db.collection("users").document(username)
            .addSnapshotListener { doc, error ->
                if (error != null || doc == null || !doc.exists() || currentUsername != username) return@addSnapshotListener
                ioScope.launch {
                    try {
                        val remoteColor = doc.getLong("avatarColorArgb")
                        if (remoteColor != null) {
                            val colorObj = Color(remoteColor.toInt())
                            if (userAvatarColor != colorObj) {
                                withContext(Dispatchers.Main) { userAvatarColor = colorObj }
                                prefs.edit().putInt(KEY_AVATAR_COLOR, remoteColor.toInt()).apply()
                            }
                        }
                        val remoteBio = doc.getString("bio").orEmpty()
                        if (userBio != remoteBio) {
                            withContext(Dispatchers.Main) { userBio = remoteBio }
                            prefs.edit().putString(KEY_USER_BIO, remoteBio).apply()
                        }
                        val remoteBase64 = doc.getString("avatarBase64")
                        if (!remoteBase64.isNullOrBlank()) {
                            val decoded = Base64.decode(remoteBase64, Base64.NO_WRAP)
                            val currentFile = userAvatarPath?.let { File(it) }
                            val alreadyMatches = currentFile != null && currentFile.exists() &&
                                currentFile.length().toInt() == decoded.size
                            if (!alreadyMatches) {
                                val dest = File(mediaDir, "my_avatar_${username}_${System.currentTimeMillis()}.jpg")
                                dest.writeBytes(decoded)
                                deleteOldUserAvatarFiles(username, keepPath = dest.absolutePath)
                                prefs.edit().putString("${KEY_AVATAR_PATH}_$username", dest.absolutePath).apply()
                                withContext(Dispatchers.Main) { userAvatarPath = dest.absolutePath }
                            }
                        } else if (!doc.metadata.hasPendingWrites()) {
                            deleteOldUserAvatarFiles(username, keepPath = null)
                            prefs.edit().remove("${KEY_AVATAR_PATH}_$username").apply()
                            if (userAvatarPath != null) {
                                withContext(Dispatchers.Main) { userAvatarPath = null }
                            }
                        }
                    } catch (_: Exception) {}
                }
            }

        // Cloud chats list sync (1:1 + groups)
        cloudChatsListener?.remove()
        cloudChatsListener = db.collection("users").document(username).collection("chats")
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null || currentUsername != username) return@addSnapshotListener
                ioScope.launch {
                    try {
                        for (change in snapshot.documentChanges) {
                            val doc = change.document
                            val isGroup = doc.getBoolean("isGroup") ?: false
                            val cloudGroupId = doc.getString("groupId")?.takeIf { it.isNotBlank() }
                            val other = doc.getString("otherUsername")?.trim()
                                ?.let { if (isGroup) it else it.lowercase() }
                                ?: doc.id.trim().lowercase()
                            if (other.isBlank()) continue
                            val chatId = doc.getString("id")
                                ?: chatIdFor(username, if (isGroup) (cloudGroupId ?: doc.id) else other)
                            if (change.type == DocumentChange.Type.REMOVED) {
                                mothDao.deleteChat(chatId)
                                continue
                            }
                            val cloudUpdatedAt = doc.getLong("updatedAt") ?: 0L
                            val local = mothDao.getChat(chatId)
                            if (local == null || cloudUpdatedAt > local.updatedAt) {
                                val isGroup = doc.getBoolean("isGroup") ?: (local?.isGroup ?: false)
                                val entity = MothChatEntity(
                                    id = chatId,
                                    ownerUsername = username,
                                    otherUsername = other,
                                    preview = doc.getString("preview") ?: (local?.preview ?: "lantern lit"),
                                    time = doc.getString("time") ?: (local?.time ?: currentTimeLabel()),
                                    avatarColorArgb = doc.getLong("avatarColorArgb")
                                        ?: (local?.avatarColorArgb ?: avatarColorForUsername(other).toArgb().toLong()),
                                    avatarLocalPath = local?.avatarLocalPath,
                                    unreadCount = (doc.getLong("unreadCount") ?: (local?.unreadCount?.toLong() ?: 0L)).toInt(),
                                    isLit = doc.getBoolean("isLit") ?: (local?.isLit ?: false),
                                    isDisappearing = doc.getBoolean("isDisappearing") ?: false,
                                    isViewOnce = doc.getBoolean("isViewOnce") ?: false,
                                    isPinned = doc.getBoolean("isPinned") ?: (local?.isPinned ?: false),
                                    isMuted = doc.getBoolean("isMuted") ?: (local?.isMuted ?: false),
                                    updatedAt = maxOf(cloudUpdatedAt, local?.updatedAt ?: 0L),
                                    isGroup = isGroup,
                                    groupIcon = doc.getString("groupIcon") ?: (local?.groupIcon ?: "🏮"),
                                    adminsJson = doc.getString("adminsJson") ?: (local?.adminsJson ?: "[]"),
                                    membersJson = doc.getString("membersJson") ?: (local?.membersJson ?: "[]"),
                                )
                                mothDao.upsertChat(entity)
                                if (!isGroup && other != "support") {
                                    syncContactAvatarInBackground(username, other, chatId)
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
            }

        // Cloud stickers sync
        cloudStickersListener?.remove()
        var initialStickerPushDone = false
        cloudStickersListener = db.collection("users").document(username).collection("stickers")
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null || currentUsername != username) return@addSnapshotListener
                ioScope.launch {
                    try {
                        val cloudIds = snapshot.documents.map { it.id }.toSet()
                        if (!initialStickerPushDone) {
                            initialStickerPushDone = true
                            val localStickers = mothDao.getStickersOnce(username)
                            for (local in localStickers) {
                                if (local.id !in cloudIds) {
                                    val f = File(local.imageLocalPath)
                                    if (f.exists()) syncStickerToCloud(local, f.readBytes())
                                }
                            }
                        }

                        for (change in snapshot.documentChanges) {
                            val doc = change.document
                            val stkId = doc.getString("id") ?: doc.id
                            if (change.type == DocumentChange.Type.REMOVED) {
                                val existingFile = File(mediaDir, "${stkId}.png")
                                if (existingFile.exists()) existingFile.delete()
                                mothDao.deleteSticker(stkId)
                            } else {
                                val label = doc.getString("label") ?: "sticker"
                                val base64 = doc.getString("imageBase64") ?: continue
                                val createdAt = doc.getLong("createdAt") ?: System.currentTimeMillis()
                                val dest = File(mediaDir, "${stkId}.png")
                                if (!dest.exists()) {
                                    dest.writeBytes(Base64.decode(base64, Base64.NO_WRAP))
                                }
                                mothDao.upsertSticker(
                                    MothStickerEntity(
                                        id = stkId,
                                        ownerUsername = username,
                                        label = label,
                                        imageLocalPath = dest.absolutePath,
                                        createdAt = createdAt,
                                    )
                                )
                            }
                        }
                    } catch (_: Exception) {}
                }
            }

        // Observe local Room chats
        localChatsJob?.cancel()
        localChatsJob = scope.launch {
            mothDao.observeChats(username).collect { entities ->
                syncListPresenceListeners(entities.filter { !it.isGroup }.map { it.otherUsername })
                conversations = entities.map { entity ->
                    if (!entity.isGroup && entity.otherUsername != "support" && syncedAvatarUsers.add(entity.otherUsername)) {
                        syncContactAvatarInBackground(username, entity.otherUsername, entity.id)
                    }
                    MothConversation(
                        id = entity.id,
                        name = entity.otherUsername,
                        preview = entity.preview,
                        time = entity.time,
                        avatarColor = Color(entity.avatarColorArgb.toInt()),
                        avatarLocalPath = entity.avatarLocalPath?.takeIf { File(it).exists() },
                        unreadCount = entity.unreadCount,
                        isLit = if (entity.isGroup) true else isContactOnline(entity.otherUsername),
                        isDisappearing = entity.isDisappearing,
                        isViewOnce = entity.isViewOnce,
                        isPinned = entity.isPinned,
                        isMuted = entity.isMuted,
                        isGroup = entity.isGroup,
                        groupIcon = entity.groupIcon,
                        admins = jsonArrayToList(entity.adminsJson),
                        members = jsonArrayToList(entity.membersJson),
                    )
                }
            }
        }

        // Observe starred messages across all chats
        localStarredJob?.cancel()
        localStarredJob = scope.launch {
            mothDao.observeStarredMessages(username).collect { entities ->
                val chatsMap = withContext(Dispatchers.IO) {
                    mothDao.getChatsOnce(username).associateBy { it.id }
                }
                allStarredMessages = entities.filter { !it.isDeleted }.map { entity ->
                    val chat = chatsMap[entity.chatId]
                    val chatTitle = when {
                        chat == null -> entity.chatId.substringAfter("::")
                        chat.isGroup -> chat.otherUsername
                        else -> "@${chat.otherUsername}"
                    }
                    StarredMessageItem(
                        chatId = entity.chatId,
                        chatName = chatTitle,
                        message = mapMessageEntity(entity, username),
                    )
                }
            }
        }

        // Observe custom stickers
        localStickersJob?.cancel()
        localStickersJob = scope.launch {
            mothDao.observeStickers(username).collect { entities ->
                customStickers = entities.mapNotNull { entity ->
                    if (File(entity.imageLocalPath).exists()) {
                        MothSticker(id = entity.id, label = entity.label, imageLocalPath = entity.imageLocalPath)
                    } else null
                }
            }
        }

        // Observe call logs
        localCallLogsJob?.cancel()
        localCallLogsJob = scope.launch {
            mothDao.observeCallLogs(username).collect { entities ->
                callLogs = entities.map { e ->
                    MothCallLog(
                        id = e.id,
                        peerUsername = e.peerUsername,
                        callType = try { CallType.valueOf(e.callType) } catch (_: Exception) { CallType.VOICE },
                        direction = try { CallDirection.valueOf(e.direction) } catch (_: Exception) { CallDirection.OUTGOING },
                        durationSec = e.durationSec,
                        timestamp = e.timestamp,
                        timeLabel = e.timeLabel,
                    )
                }
            }
        }

        // Background burning ticker
        startBurnMonitor(username)

        // Presence heartbeat
        presenceHeartbeatJob?.cancel()
        presenceHeartbeatJob = ioScope.launch {
            while (isActive && currentUsername == username) {
                delay(15_000L)
                if (currentUsername != username) break
                if (isAppInForeground) {
                    publishMyPresence(username, true)
                }
                refreshPresenceStates()
            }
        }

        // Incoming WebRTC call listener (single-field query avoids composite index errors)
        incomingCallListener?.remove()
        incomingCallListener = db.collection("call_sessions")
            .whereEqualTo("callee", username)
            .addSnapshotListener { snap, error ->
                if (error != null || snap == null || currentUsername != username) return@addSnapshotListener
                val nowServerMs = serverNow()
                val nowLocalMs = System.currentTimeMillis()
                val doc = snap.documents
                    .sortedByDescending { it.getLong("createdAt") ?: 0L }
                    .firstOrNull { d ->
                        val status = d.getString("status") ?: ""
                        if (status != "RINGING") return@firstOrNull false
                        val serverTs = d.getTimestamp("serverCreatedAt")?.toDate()?.time
                        if (serverTs != null) {
                            (nowServerMs - serverTs) in -60_000L..120_000L
                        } else {
                            // Local pending write or doc without server timestamp
                            val created = d.getLong("createdAt") ?: nowLocalMs
                            kotlin.math.abs(nowLocalMs - created) < 120_000L
                        }
                    }
                if (doc != null) {
                    val callId = doc.id
                    val caller = doc.getString("caller")?.removePrefix("@")?.lowercase().orEmpty()
                    val callTypeStr = doc.getString("callType") ?: CallType.VOICE.name
                    val callType = try { CallType.valueOf(callTypeStr) } catch (_: Exception) { CallType.VOICE }
                    val offerSdp = doc.getString("offerSdp")
                    if (activeCall == null) {
                        if (caller.isNotBlank() && !offerSdp.isNullOrBlank()) {
                            activeCall = ActiveCallState(
                                callId = callId,
                                peerUsername = caller,
                                callType = callType,
                                isCaller = false,
                                status = "RINGING",
                                offerSdp = offerSdp,
                            )
                            if (!isAppInForeground) {
                                MothBackgroundSync.markCallNotified(appContext, callId)
                                showIncomingCallNotification(caller, callType)
                            }
                        }
                    } else if (activeCall?.callId == callId && activeCall?.offerSdp.isNullOrBlank() && !offerSdp.isNullOrBlank()) {
                        activeCall = activeCall?.copy(offerSdp = offerSdp)
                    }
                } else if (activeCall?.isCaller == false && activeCall?.status == "RINGING") {
                    val missedCall = activeCall
                    activeCall = null
                    if (missedCall != null) {
                        cancelNotificationForTarget(missedCall.peerUsername)
                        recordCallLog(
                            peer = missedCall.peerUsername,
                            callType = missedCall.callType,
                            direction = CallDirection.MISSED,
                            durationSec = 0,
                            callId = missedCall.callId,
                        )
                    }
                }
            }

        // Incoming relay messages & control events (MESSAGE, REACTION, EDIT, REVOKE, PIN, RECEIPT)
        relayListener?.remove()
        relayListener = db.collection("relay_messages")
            .whereEqualTo("recipientUsername", username)
            .addSnapshotListener { snapshot, error ->
                if (error != null || snapshot == null) return@addSnapshotListener
                if (globalActiveInstanceId != instanceToken || currentUsername != username) return@addSnapshotListener
                for (doc in snapshot.documents) {
                    val docId = doc.id
                    if (!globalProcessingRelayIds.add(docId)) continue
                    ioScope.launch {
                        try {
                            val handled = handleIncomingRelayDoc(username, doc, allowHeadless = false)
                            if (handled) {
                                doc.reference.delete().await()
                            }
                        } catch (_: Exception) {
                        } finally {
                            globalProcessingRelayIds.remove(docId)
                        }
                    }
                }
            }

        startScreentimeListeners(username)
        startWishListeners(username)
        pushConfigListener?.remove()
        pushConfigListener = db.collection("app_config").document("push")
            .addSnapshotListener { doc, _ ->
                if (doc == null || !doc.exists()) return@addSnapshotListener
                val url = (doc.getString("relayUrl") ?: doc.getString("url")).orEmpty().trim()
                if (url.startsWith("https://") || url.startsWith("http://")) {
                    prefs.edit().putString(KEY_PUSH_RELAY_URL, url).apply()
                } else if (url.isBlank()) {
                    prefs.edit().remove(KEY_PUSH_RELAY_URL).apply()
                }
            }
    }

    private suspend fun handleIncomingRelayDoc(
        username: String,
        doc: DocumentSnapshot,
        allowHeadless: Boolean = false,
    ): Boolean {
        if (currentUsername != username) return false
        if (!allowHeadless && globalActiveInstanceId != instanceToken) return false
        if (allowHeadless && isUiForegroundFor(username)) return false
        val recipient = doc.getString("recipientUsername")?.trim()?.lowercase().orEmpty()
        val sender = doc.getString("senderUsername")?.trim()?.lowercase().orEmpty()
        if (recipient != username || sender.isBlank() || sender.equals(username, ignoreCase = true)) return true

        // Cache sender public key if included
        val senderPubKey = doc.getString("senderPublicKey")
        if (!senderPubKey.isNullOrBlank()) {
            crypto.cachePeerPublicKey(sender, senderPubKey)
        } else {
            ensurePeerPublicKey(sender)
        }

        val relayKind = doc.getString("relayKind") ?: "MESSAGE"
        val groupId = doc.getString("groupId")?.takeIf { it.isNotBlank() }

        when (relayKind) {
            "REACTION" -> {
                val targetMsgId = doc.getString("targetMsgId") ?: return true
                val emoji = doc.getString("emoji") ?: return true
                val add = doc.getBoolean("add") ?: true
                val localId = localMsgIdFor(username, targetMsgId)
                val msg = mothDao.getMessage(localId) ?: return true
                val updatedMap = parseReactionsJson(msg.reactionsJson).toMutableMap()
                val users = updatedMap[emoji]?.toMutableList() ?: mutableListOf()
                if (add) {
                    if (!users.contains(sender)) users.add(sender)
                    updatedMap[emoji] = users
                } else {
                    users.remove(sender)
                    if (users.isEmpty()) updatedMap.remove(emoji) else updatedMap[emoji] = users
                }
                val (count, hasMine) = computeReactionSummary(updatedMap, username)
                mothDao.updateReactions(localId, count, hasMine, serializeReactionsJson(updatedMap))
                return true
            }

            "EDIT" -> {
                val targetMsgId = doc.getString("targetMsgId") ?: return true
                val newText = decryptRelayText(doc, sender, groupId)
                val localId = localMsgIdFor(username, targetMsgId)
                mothDao.updateMessageEdited(localId, newText)
                return true
            }

            "REVOKE" -> {
                val targetMsgId = doc.getString("targetMsgId") ?: return true
                val localId = localMsgIdFor(username, targetMsgId)
                val existing = mothDao.getMessage(localId)
                if (!existing?.attachmentLocalPath.isNullOrBlank()) {
                    try {
                        val f = File(existing!!.attachmentLocalPath!!)
                        if (f.exists() && f.absolutePath.startsWith(mediaDir.absolutePath)) f.delete()
                    } catch (_: Exception) {}
                }
                mothDao.markMessageDeleted(localId)
                return true
            }

            "PIN" -> {
                val targetMsgId = doc.getString("targetMsgId") ?: return true
                val pinned = doc.getBoolean("pinned") ?: true
                mothDao.updateMessagePinned(localMsgIdFor(username, targetMsgId), pinned)
                return true
            }

            "VIEW_ONCE_OPENED" -> {
                val targetMsgId = doc.getString("targetMsgId") ?: return true
                burnLocalViewOnceAndCleanup(username, targetMsgId)
                return true
            }

            "RECEIPT" -> {
                val statusStr = doc.getString("receiptStatus") ?: return true
                val receiptAt = doc.getLong("receiptAt") ?: System.currentTimeMillis()
                val ids = (doc.get("targetMsgIds") as? List<*>)?.filterIsInstance<String>().orEmpty()
                val newStatus = try { MessageStatus.valueOf(statusStr) } catch (_: Exception) { return true }
                receiptMutex.withLock {
                    for (targetId in ids) {
                        val localId = localMsgIdFor(username, targetId)
                        val existing = mothDao.getMessage(localId) ?: continue
                        val currentRank = statusRank(existing.status)
                        val targetRank = statusRank(newStatus.name)
                        if (targetRank > currentRank) {
                            val safeReceiptAt = maxOf(receiptAt, existing.sentAt)
                            val deliveredMs = when {
                                newStatus == MessageStatus.DELIVERED -> safeReceiptAt
                                newStatus == MessageStatus.READ && existing.deliveredAt <= 0L -> safeReceiptAt
                                else -> 0L
                            }
                            val readMs = if (newStatus == MessageStatus.READ) {
                                maxOf(safeReceiptAt, existing.deliveredAt)
                            } else 0L
                            mothDao.updateMessageStatus(
                                localId = localId,
                                status = newStatus.name,
                                deliveredAt = deliveredMs,
                                readAt = readMs,
                            )
                        }
                    }
                }
                return true
            }

            "VOICE_LISTENED" -> {
                val targetMsgId = doc.getString("targetMsgId") ?: return true
                val listenedAt = doc.getLong("listenedAt") ?: System.currentTimeMillis()
                val localId = localMsgIdFor(username, targetMsgId)
                val existing = mothDao.getMessage(localId)
                val safeListenedAt = if (existing != null) {
                    maxOf(listenedAt, existing.sentAt, existing.deliveredAt)
                } else {
                    listenedAt
                }
                mothDao.updateMessageListened(localId, safeListenedAt)
                return true
            }

            "MISSED_CALL" -> {
                val callId = doc.getString("callId")?.takeIf { it.isNotBlank() } ?: doc.id
                val callTypeStr = doc.getString("callType") ?: CallType.VOICE.name
                val callType = try { CallType.valueOf(callTypeStr) } catch (_: Exception) { CallType.VOICE }
                val ts = doc.getLong("timestamp") ?: System.currentTimeMillis()
                val existingCallMsg = mothDao.getMessage(localMsgIdFor(username, "call_$callId"))
                if (existingCallMsg == null) {
                    recordCallLogAwait(
                        peer = sender,
                        callType = callType,
                        direction = CallDirection.MISSED,
                        durationSec = 0,
                        callId = callId,
                        customTimestamp = ts,
                    )
                    val chatId = chatIdFor(username, sender)
                    if (!isChatCurrentlyOpen(chatId, sender) && callNotificationsEnabled) {
                        showIncomingMessageNotificationAwait(
                            title = sender,
                            body = "missed voice call",
                            openTarget = sender,
                            chatId = chatId,
                            isCall = false,
                            senderHandle = sender,
                        )
                    }
                }
                return true
            }
        }

        // Standard MESSAGE delivery
        val msgId = doc.getString("id") ?: doc.id
        val text = decryptRelayText(doc, sender, groupId)
        val typeStr = doc.getString("type") ?: MessageType.REGULAR.name
        val msgType = try { MessageType.valueOf(typeStr) } catch (_: Exception) { MessageType.REGULAR }
        val leaveTrace = doc.getBoolean("leaveTrace") ?: false
        val timeStr = doc.getString("time") ?: currentTimeLabel()
        val timestamp = doc.getLong("timestamp") ?: System.currentTimeMillis()
        val receivedAt = System.currentTimeMillis()
        val attachmentType = doc.getString("attachmentType")
        val attachmentName = doc.getString("attachmentName")
        val attachmentCipherB64 = doc.getString("attachmentCiphertext")
        val attachmentPlainB64 = doc.getString("attachmentBase64")
        val attachmentBlobId = doc.getString("attachmentBlobId")
        val attachmentChunkCount = (doc.getLong("attachmentChunkCount") ?: 0L).toInt()
        val attachmentBlobEncrypted = doc.getBoolean("attachmentBlobEncrypted") ?: false
        val attachmentMime = doc.getString("attachmentMimeType")
        val attachmentSize = doc.getLong("attachmentSizeBytes") ?: 0L
        val audioDurationSec = (doc.getLong("audioDurationSec") ?: 0L).toInt()
        val replyToId = doc.getString("replyToId")
        val replyToSender = doc.getString("replyToSender")
        val replyToPreview = doc.getString("replyToPreview")
        val isForwarded = doc.getBoolean("isForwarded") ?: false

        var savedLocalPath: String? = null
        if (!attachmentBlobId.isNullOrBlank() && attachmentChunkCount > 0) {
            val safeName = sanitizeFilename(attachmentName ?: "attachment")
            val targetFile = File(mediaDir, "${msgId}_$safeName")
            val downloaded = downloadRelayAttachmentChunks(
                blobId = attachmentBlobId,
                chunkCount = attachmentChunkCount,
                encrypted = attachmentBlobEncrypted,
                sender = sender,
                groupId = groupId,
                destFile = targetFile,
            )
            if (!downloaded) {
                return false
            }
            savedLocalPath = targetFile.absolutePath
        } else {
            val decodedAttBytes: ByteArray? = when {
                !attachmentCipherB64.isNullOrBlank() -> decryptRelayBytes(attachmentCipherB64, sender, groupId)
                !attachmentPlainB64.isNullOrBlank() -> Base64.decode(attachmentPlainB64, Base64.NO_WRAP)
                else -> null
            }
            if (decodedAttBytes != null) {
                val safeName = sanitizeFilename(attachmentName ?: "attachment")
                val targetFile = File(mediaDir, "${msgId}_$safeName")
                targetFile.writeBytes(decodedAttBytes)
                savedLocalPath = targetFile.absolutePath
            }
        }

        val chatId = if (groupId != null) chatIdFor(username, groupId) else chatIdFor(username, sender)
        val localMsgId = localMsgIdFor(username, msgId)

        if (groupId != null) {
            ensureLocalGroupChatFromCloud(username, groupId)
        }

        val existingMsg = mothDao.getMessage(localMsgId)
        if (existingMsg == null) {
            val isCurrentlyOpen = isChatCurrentlyOpen(chatId, groupId ?: sender)
            val skew = receivedAt - timestamp
            val burnStart = if (msgType == MessageType.DISAPPEARING) {
                if (skew in 0L..8_000L) timestamp else receivedAt
            } else 0L

            mothDao.upsertMessage(
                MothMessageEntity(
                    localId = localMsgId,
                    id = msgId,
                    ownerUsername = username,
                    chatId = chatId,
                    senderUsername = sender,
                    text = text,
                    type = msgType.name,
                    viewOnceStatus = ViewOnceStatus.UNOPENED.name,
                    embersRemaining = 10,
                    leaveTrace = leaveTrace,
                    burnStartAt = burnStart,
                    time = timeStr,
                    timestamp = timestamp,
                    attachmentType = attachmentType,
                    attachmentName = attachmentName,
                    attachmentLocalPath = savedLocalPath,
                    attachmentMimeType = attachmentMime,
                    attachmentSizeBytes = attachmentSize,
                    audioDurationSec = audioDurationSec,
                    replyToId = replyToId,
                    replyToSender = replyToSender,
                    replyToPreview = replyToPreview,
                    isForwarded = isForwarded,
                    status = if (isCurrentlyOpen) MessageStatus.READ.name else MessageStatus.DELIVERED.name,
                    sentAt = timestamp,
                    deliveredAt = receivedAt,
                    readAt = if (isCurrentlyOpen) receivedAt else 0L,
                )
            )

            val existingChat = mothDao.getChat(chatId)
            val preview = buildPreviewText(
                text = text,
                type = msgType,
                attachmentType = attachmentType,
                attachmentName = attachmentName,
                senderPrefix = if (groupId != null) "$sender: " else "",
            )
            val updatedChat = (existingChat ?: MothChatEntity(
                id = chatId,
                ownerUsername = username,
                otherUsername = groupId ?: sender,
                preview = preview,
                time = timeStr,
                avatarColorArgb = avatarColorForUsername(groupId ?: sender).toArgb().toLong(),
                isGroup = groupId != null,
                updatedAt = timestamp,
            )).copy(
                preview = preview,
                time = timeStr,
                unreadCount = if (isCurrentlyOpen) 0 else (existingChat?.unreadCount ?: 0) + 1,
                isLit = true,
                isDisappearing = msgType == MessageType.DISAPPEARING,
                isViewOnce = msgType == MessageType.VIEW_ONCE,
                updatedAt = timestamp,
            )
            mothDao.upsertChat(updatedChat)
            syncChatToCloud(updatedChat)

            if (groupId == null && existingChat?.avatarLocalPath == null) {
                if (allowHeadless) {
                    syncContactAvatarAwait(username, sender, chatId)
                } else {
                    syncContactAvatarInBackground(username, sender, chatId)
                }
            }

            val parsedAttType = attachmentType?.let {
                try { AttachmentType.valueOf(it) } catch (_: Exception) { null }
            }
            if (msgType == MessageType.REGULAR &&
                savedLocalPath != null &&
                (parsedAttType == AttachmentType.PHOTO || parsedAttType == AttachmentType.VIDEO || parsedAttType == AttachmentType.FILE) &&
                shouldAutoSaveMediaForUser(sender)
            ) {
                runCatching {
                    saveMediaToDevice(
                        localPath = savedLocalPath,
                        attachmentType = parsedAttType,
                        mimeType = attachmentMime,
                        fileName = attachmentName,
                    )
                }
            }

            // Send DELIVERED receipt (or READ if currently open & read receipts enabled)
            if (sender != "support") {
                val receiptStatus = if (isCurrentlyOpen && !disableReadReceipts) {
                    MessageStatus.READ
                } else {
                    MessageStatus.DELIVERED
                }
                sendReceiptRelay(username, sender, listOf(msgId), receiptStatus, receivedAt)
            }

            val openNow = isChatCurrentlyOpen(chatId, groupId ?: sender)
            if (openNow) {
                cancelNotificationForTarget(chatId, groupId ?: sender, sender)
            } else if (!updatedChat.isMuted) {
                val notifTitle = if (groupId != null) "${existingChat?.otherUsername ?: "group"} • $sender" else sender
                val notifText = if (notificationPreviewsEnabled) {
                    buildNotificationBody(text, msgType, attachmentType, attachmentName)
                } else {
                    "new encrypted whisper"
                }
                showIncomingMessageNotificationAwait(
                    title = notifTitle,
                    body = notifText,
                    openTarget = groupId ?: sender,
                    chatId = chatId,
                    isCall = false,
                    senderHandle = sender,
                )
            }
        }
        return true
    }

    // -------------------------------------------------------------------------
    // E2EE Helpers
    // -------------------------------------------------------------------------

    private suspend fun ensurePeerPublicKey(peerUsername: String): Boolean {
        val clean = peerUsername.trim().lowercase()
        if (clean.isBlank() || clean == "support") return false
        if (crypto.hasPeerPublicKey(clean)) return true
        return try {
            val doc = db.collection("users").document(clean).get().await()
            val pub = doc.getString("e2eePublicKey")
            if (!pub.isNullOrBlank()) {
                crypto.cachePeerPublicKey(clean, pub)
                true
            } else false
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun getOrFetchGroupKey(groupId: String, memberList: List<String>): ByteArray? {
        groupKeysCache[groupId]?.let { return it }
        val me = currentUsername
        if (me.isBlank()) return null
        return try {
            val doc = db.collection("groups").document(groupId).get().await()
            val keyMap = doc.get("memberKeys") as? Map<*, *>
            val keyEntry = keyMap?.get(me) as? Map<*, *>
            val cipherB64 = keyEntry?.get("cipher") as? String
            val keySender = (keyEntry?.get("from") as? String)?.lowercase()
            if (!cipherB64.isNullOrBlank() && !keySender.isNullOrBlank()) {
                if (keySender == me || ensurePeerPublicKey(keySender)) {
                    val raw = crypto.decrypt(keySender, Base64.decode(cipherB64, Base64.NO_WRAP))
                    groupKeysCache[groupId] = raw
                    return raw
                }
            }
            // Generate new group key if absent
            val newKey = crypto.generateGroupKey()
            groupKeysCache[groupId] = newKey
            distributeGroupKey(groupId, newKey, memberList)
            newKey
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun distributeGroupKey(groupId: String, groupKey: ByteArray, members: List<String>) {
        val me = currentUsername
        if (me.isBlank()) return
        val wrapped = mutableMapOf<String, Map<String, String>>()
        for (member in members.distinct()) {
            if (member == me || ensurePeerPublicKey(member)) {
                try {
                    val c = crypto.encrypt(member, groupKey)
                    wrapped[member] = mapOf(
                        "from" to me,
                        "cipher" to Base64.encodeToString(c, Base64.NO_WRAP),
                    )
                } catch (_: Exception) {}
            }
        }
        if (wrapped.isNotEmpty()) {
            try {
                db.collection("groups").document(groupId)
                    .set(mapOf("memberKeys" to wrapped), SetOptions.merge()).await()
            } catch (_: Exception) {}
        }
    }

    private suspend fun decryptRelayText(doc: DocumentSnapshot, sender: String, groupId: String?): String {
        val isE2ee = doc.getBoolean("e2ee") == true
        val cipherB64 = doc.getString("ciphertext")
        if (isE2ee && !cipherB64.isNullOrBlank()) {
            val decoded = decryptRelayBytes(cipherB64, sender, groupId)
            if (decoded != null) return String(decoded, Charsets.UTF_8)
        }
        return doc.getString("text") ?: ""
    }

    private suspend fun decryptRelayBytes(cipherB64: String, sender: String, groupId: String?): ByteArray? {
        return try {
            val cipherBytes = Base64.decode(cipherB64, Base64.NO_WRAP)
            if (groupId != null) {
                val gk = getOrFetchGroupKey(groupId, emptyList()) ?: return null
                crypto.decryptWithGroupKey(gk, cipherBytes)
            } else {
                ensurePeerPublicKey(sender)
                crypto.decrypt(sender, cipherBytes)
            }
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun downloadRelayAttachmentChunks(
        blobId: String,
        chunkCount: Int,
        encrypted: Boolean,
        sender: String,
        groupId: String?,
        destFile: File,
    ): Boolean {
        return try {
            val tmpFile = File(destFile.parentFile, "${destFile.name}.part")
            if (tmpFile.exists()) tmpFile.delete()
            val chunksRef = db.collection("relay_media").document(blobId).collection("chunks")
            tmpFile.outputStream().buffered().use { out ->
                var batchStart = 0
                while (batchStart < chunkCount) {
                    val batchEnd = minOf(batchStart + 4, chunkCount)
                    val docs = coroutineScope {
                        (batchStart until batchEnd).map { idx ->
                            async(Dispatchers.IO) {
                                chunksRef.document(idx.toString()).get().await()
                            }
                        }.awaitAll()
                    }
                    for (chunkDoc in docs) {
                        if (!chunkDoc.exists()) {
                            tmpFile.delete()
                            return false
                        }
                        val encoded = chunkDoc.getString("data") ?: run {
                            tmpFile.delete()
                            return false
                        }
                        val chunkBytes = if (encrypted) {
                            decryptRelayBytes(encoded, sender, groupId) ?: run {
                                tmpFile.delete()
                                return false
                            }
                        } else {
                            Base64.decode(encoded, Base64.NO_WRAP)
                        }
                        out.write(chunkBytes)
                    }
                    batchStart = batchEnd
                }
            }
            if (destFile.exists()) destFile.delete()
            if (!tmpFile.renameTo(destFile)) {
                tmpFile.copyTo(destFile, overwrite = true)
                tmpFile.delete()
            }
            // Cleanup consumed chunks in background
            ioScope.launch {
                for (idx in 0 until chunkCount) {
                    runCatching { chunksRef.document(idx.toString()).delete().await() }
                }
                runCatching { db.collection("relay_media").document(blobId).delete().await() }
            }
            true
        } catch (_: Exception) {
            runCatching { destFile.delete() }
            false
        }
    }

    // -------------------------------------------------------------------------
    // Contact Avatars, Notifications & Burning Ticker
    // -------------------------------------------------------------------------

    private fun syncContactAvatarInBackground(ownerUsername: String, otherUsername: String, chatId: String) {
        ioScope.launch {
            syncContactAvatarAwait(ownerUsername, otherUsername, chatId)
        }
    }

    private suspend fun syncContactAvatarAwait(ownerUsername: String, otherUsername: String, chatId: String) {
        try {
            val userDoc = db.collection("users").document(otherUsername).get().await()
            if (!userDoc.exists()) return
            userDoc.getString("e2eePublicKey")?.let { crypto.cachePeerPublicKey(otherUsername, it) }
            val base64 = userDoc.getString("avatarBase64")
            val colorLong = userDoc.getLong("avatarColorArgb")
            val existingChat = mothDao.getChat(chatId) ?: return

            val contactFile = File(mediaDir, "contact_avatar_${otherUsername}.jpg")
            val newAvatarPath = if (!base64.isNullOrBlank()) {
                contactFile.writeBytes(Base64.decode(base64, Base64.NO_WRAP))
                contactFile.absolutePath
            } else {
                if (contactFile.exists()) contactFile.delete()
                null
            }

            val newColor = colorLong ?: existingChat.avatarColorArgb
            if (newAvatarPath != existingChat.avatarLocalPath || newColor != existingChat.avatarColorArgb) {
                mothDao.upsertChat(
                    existingChat.copy(avatarLocalPath = newAvatarPath, avatarColorArgb = newColor)
                )
            }
        } catch (_: Exception) {}
    }

    fun markChatScreenVisible(chatId: String, peerOrGroup: String) {
        val cleanPeer = peerOrGroup.trim().removePrefix("@").lowercase()
        volatileActiveChatId = chatId
        globalOpenChatId = chatId
        if (cleanPeer.isNotBlank()) {
            globalOpenChatPeer = cleanPeer
        }
        cancelNotificationForTarget(chatId, cleanPeer)
        val owner = currentUsername
        if (owner.isNotBlank() && isAppInForeground && !isAppLocked) {
            ioScope.launch {
                val targetConv = mothDao.getChat(chatId)
                val otherUser = targetConv?.otherUsername?.lowercase()
                    ?: cleanPeer.ifBlank { chatId.substringAfter("::", chatId).lowercase() }
                mothDao.markChatRead(chatId)
                markIncomingMessagesAsRead(owner, chatId, otherUser, targetConv?.isGroup == true)
                flushPendingReceipts(owner)
            }
        }
    }

    fun clearChatScreenVisible(chatId: String) {
        if (globalOpenChatId.equals(chatId, ignoreCase = true)) {
            globalOpenChatId = null
            globalOpenChatPeer = null
        }
    }

    private fun isChatCurrentlyOpen(chatId: String, targetOrSender: String): Boolean {
        if (isAppLocked) return false
        if (!volatileIsAppInForeground || !isAppInForeground || !globalIsForeground) return false
        val openId = volatileActiveChatId ?: activeChatId ?: globalOpenChatId
        if (!openId.isNullOrBlank()) {
            if (openId.equals(chatId, ignoreCase = true)) return true
            val cleanTarget = targetOrSender.trim().removePrefix("@").lowercase()
            if (cleanTarget.isNotBlank()) {
                val openAfter = openId.substringAfter("::", openId).removePrefix("@").lowercase()
                if (openAfter == cleanTarget) return true
                val openConvName = conversations.firstOrNull { it.id.equals(openId, ignoreCase = true) }?.name?.lowercase()
                if (openConvName != null && openConvName == cleanTarget) return true
            }
        }
        return isChatCurrentlyOpenProcessWide(chatId, targetOrSender, targetOrSender)
    }

    private fun cancelNotificationForTarget(vararg targets: String) {
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        targets.forEach { t ->
            if (t.isNotBlank()) {
                nm.cancel(t.hashCode())
            }
        }
    }

    private suspend fun showIncomingMessageNotificationAwait(
        title: String,
        body: String,
        openTarget: String,
        chatId: String = "",
        isCall: Boolean = false,
        senderHandle: String = openTarget,
    ) {
        if (isCall && !callNotificationsEnabled) return
        if (!isCall && !messageNotificationsEnabled) return
        if (!isCall && isChatCurrentlyOpen(chatId, senderHandle)) {
            cancelNotificationForTarget(chatId, openTarget, senderHandle)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                appContext,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) return
        }
        val nm = appContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
        ensureNotificationChannel()

        val notifId = (chatId.ifBlank { openTarget }).hashCode()
        if (isCall) {
            postIncomingCallNotificationInternal(appContext, senderHandle, body, openTarget, notifId)
            return
        }

        if (chatId.isBlank()) return
        postConversationNotification(
            context = appContext,
            ownerUsername = currentUsername,
            chatId = chatId,
            openTarget = openTarget,
            senderTitle = title,
            senderHandle = senderHandle,
            fallbackBody = body,
            alertOnce = false,
        )
    }

    private fun showIncomingMessageNotification(
        title: String,
        body: String,
        openTarget: String,
        chatId: String = "",
        isCall: Boolean = false,
        senderHandle: String = openTarget,
    ) {
        if (isCall && !callNotificationsEnabled) return
        if (!isCall && !messageNotificationsEnabled) return
        if (!isCall && isChatCurrentlyOpen(chatId, senderHandle)) {
            cancelNotificationForTarget(chatId, openTarget, senderHandle)
            return
        }
        if (isCall) {
            val notifId = (chatId.ifBlank { openTarget }).hashCode()
            postIncomingCallNotificationInternal(appContext, senderHandle, body, openTarget, notifId)
            return
        }
        ioScope.launch {
            showIncomingMessageNotificationAwait(
                title = title,
                body = body,
                openTarget = openTarget,
                chatId = chatId,
                isCall = false,
                senderHandle = senderHandle,
            )
        }
    }

    private fun showIncomingCallNotification(caller: String, callType: CallType) {
        showIncomingMessageNotification("@$caller", "incoming voice call", caller, chatId = "", isCall = true, senderHandle = caller)
    }

    private fun startBurnMonitor(username: String) {
        if (username.isBlank()) return
        burnMonitorJob?.cancel()
        burnMonitorJob = ioScope.launch {
            while (isActive && currentUsername == username) {
                try {
                    processBurningMessages(username)
                } catch (_: Throwable) {}
                delay(500L)
            }
        }
    }

    fun ensureBurnMonitorRunning() {
        val owner = currentUsername
        if (owner.isNotBlank() && burnMonitorJob?.isActive != true) {
            startBurnMonitor(owner)
        }
    }

    suspend fun tickBurningMessagesNow() {
        val owner = currentUsername
        if (owner.isBlank()) return
        withContext(Dispatchers.IO) {
            try {
                processBurningMessages(owner)
            } catch (_: Throwable) {}
        }
    }

    private suspend fun processBurningMessages(ownerUsername: String) = burnMutex.withLock {
        val disappearing = mothDao.getDisappearingMessages(ownerUsername)
        if (disappearing.isEmpty()) return@withLock
        val now = System.currentTimeMillis()
        val openChatId = activeChatId
        var touchedActiveChat = false

        for (msg in disappearing) {
            val startAt = if (msg.burnStartAt > 0L) msg.burnStartAt else msg.timestamp
            val elapsed = (now - startAt).coerceAtLeast(0L)

            if (elapsed >= BURN_DURATION_MS) {
                if (msg.chatId == openChatId) touchedActiveChat = true
                if (!msg.attachmentLocalPath.isNullOrBlank()) {
                    try {
                        val file = File(msg.attachmentLocalPath)
                        if (file.exists() && file.absolutePath.startsWith(mediaDir.absolutePath)) {
                            file.delete()
                        }
                    } catch (_: Exception) {}
                }

                if (msg.leaveTrace) {
                    val isSender = msg.senderUsername.equals(ownerUsername, ignoreCase = true)
                    mothDao.upsertMessage(
                        msg.copy(
                            type = MessageType.BURNED_TRACE.name,
                            text = if (isSender) msg.text else "",
                            embersRemaining = 0,
                            attachmentType = null,
                            attachmentName = null,
                            attachmentLocalPath = null,
                            attachmentMimeType = null,
                            attachmentSizeBytes = 0L,
                        )
                    )
                    val chat = mothDao.getChat(msg.chatId)
                    val latest = mothDao.getLatestMessage(ownerUsername, msg.chatId)
                    if (chat != null && latest?.localId == msg.localId) {
                        val updatedChat = chat.copy(preview = "✦ message burned", isDisappearing = false)
                        mothDao.upsertChat(updatedChat)
                        ioScope.launch { syncChatToCloud(updatedChat) }
                    }
                } else {
                    mothDao.deleteMessage(msg.localId)
                    val chat = mothDao.getChat(msg.chatId)
                    if (chat != null) {
                        val latest = mothDao.getLatestMessage(ownerUsername, msg.chatId)
                        val updatedChat = if (latest == null) {
                            chat.copy(preview = "lantern lit", isDisappearing = false, isViewOnce = false)
                        } else {
                            val latestType = try { MessageType.valueOf(latest.type) } catch (_: Exception) { MessageType.REGULAR }
                            chat.copy(
                                preview = buildPreviewText(latest.text, latestType, latest.attachmentType, latest.attachmentName),
                                time = latest.time,
                                isDisappearing = latestType == MessageType.DISAPPEARING,
                                isViewOnce = latestType == MessageType.VIEW_ONCE,
                            )
                        }
                        mothDao.upsertChat(updatedChat)
                        ioScope.launch { syncChatToCloud(updatedChat) }
                    }
                }
            } else {
                val newEmbers = (10 - (elapsed / BURN_STEP_MS).toInt()).coerceIn(1, 10)
                if (newEmbers != msg.embersRemaining) {
                    mothDao.updateEmbers(msg.localId, newEmbers)
                    if (msg.chatId == openChatId) touchedActiveChat = true
                }
            }
        }

        if (touchedActiveChat && openChatId != null) {
            val latestEntities = mothDao.getMessagesByChatOnce(ownerUsername, openChatId)
            val mapped = latestEntities.map { entity -> mapMessageEntity(entity, ownerUsername) }
            withContext(Dispatchers.Main) {
                if (activeChatId == openChatId) {
                    activeMessages = mapped
                }
            }
        }
    }

    private suspend fun syncChatToCloud(chat: MothChatEntity) {
        try {
            if (chat.ownerUsername.isBlank() || chat.otherUsername.isBlank()) return
            val owner = chat.ownerUsername
            val other = chat.otherUsername
            val docKey = if (chat.isGroup) chat.id.substringAfter("::") else other
            val payload = hashMapOf<String, Any>(
                "id" to chat.id,
                "ownerUsername" to owner,
                "otherUsername" to other,
                "preview" to chat.preview,
                "time" to chat.time,
                "avatarColorArgb" to chat.avatarColorArgb,
                "unreadCount" to chat.unreadCount,
                "isLit" to chat.isLit,
                "isDisappearing" to chat.isDisappearing,
                "isViewOnce" to chat.isViewOnce,
                "isPinned" to chat.isPinned,
                "isMuted" to chat.isMuted,
                "updatedAt" to chat.updatedAt,
                "isGroup" to chat.isGroup,
                "groupIcon" to chat.groupIcon,
                "adminsJson" to chat.adminsJson,
                "membersJson" to chat.membersJson,
            )
            if (chat.isGroup) {
                payload["groupId"] = docKey
                db.collection("users")
                    .document(owner)
                    .collection("chats")
                    .document(docKey)
                    .set(payload, SetOptions.merge())
                    .await()
            } else {
                db.collection("users")
                    .document(owner)
                    .collection("chats")
                    .document(other)
                    .set(payload, SetOptions.merge())
                    .await()

                if (other != "support") {
                    val peerPayload = hashMapOf<String, Any>(
                        "id" to chatIdFor(other, owner),
                        "ownerUsername" to other,
                        "otherUsername" to owner,
                        "preview" to chat.preview,
                        "time" to chat.time,
                        "avatarColorArgb" to chat.avatarColorArgb,
                        "unreadCount" to 0,
                        "isLit" to true,
                        "isDisappearing" to chat.isDisappearing,
                        "isViewOnce" to chat.isViewOnce,
                        "updatedAt" to chat.updatedAt,
                        "isGroup" to false,
                    )
                    db.collection("users")
                        .document(other)
                        .collection("chats")
                        .document(owner)
                        .set(peerPayload, SetOptions.merge())
                        .await()
                }
            }
        } catch (_: Exception) {}
    }

    private suspend fun ensureLocalSupportChatExists(username: String) {
        val chatId = chatIdFor(username, "support")
        val existing = mothDao.getChat(chatId)
        if (existing == null) {
            val now = System.currentTimeMillis()
            val timeStr = currentTimeLabel()
            val supportChat = MothChatEntity(
                id = chatId,
                ownerUsername = username,
                otherUsername = "support",
                preview = "how can we help your lantern tonight?",
                time = timeStr,
                avatarColorArgb = Color(0xFFFFB43B).toArgb().toLong(),
                unreadCount = 1,
                isLit = true,
                updatedAt = now,
            )
            mothDao.upsertChat(supportChat)
            syncChatToCloud(supportChat)
            mothDao.upsertMessage(
                MothMessageEntity(
                    localId = localMsgIdFor(username, "sup_1"),
                    id = "sup_1",
                    ownerUsername = username,
                    chatId = chatId,
                    senderUsername = "support",
                    text = "welcome to moth hours. type !!!text!!! for no-trace burn or !!!!text!!!! to leave ash.",
                    type = MessageType.REGULAR.name,
                    time = timeStr,
                    timestamp = now - 2000L,
                    status = MessageStatus.READ.name,
                    sentAt = now - 2000L,
                    deliveredAt = now - 2000L,
                    readAt = now - 2000L,
                )
            )
            mothDao.upsertMessage(
                MothMessageEntity(
                    localId = localMsgIdFor(username, "sup_2"),
                    id = "sup_2",
                    ownerUsername = username,
                    chatId = chatId,
                    senderUsername = "support",
                    text = "how can we help your lantern tonight?",
                    type = MessageType.REGULAR.name,
                    time = timeStr,
                    timestamp = now - 1000L,
                    status = MessageStatus.READ.name,
                    sentAt = now - 1000L,
                    deliveredAt = now - 1000L,
                    readAt = now - 1000L,
                )
            )
        }
    }

    // -------------------------------------------------------------------------
    // Conversation Opening, Presence & Typing
    // -------------------------------------------------------------------------

    fun getActiveConversation(): MothConversation? {
        return conversations.firstOrNull { it.id == activeChatId }
    }

    fun openConversation(idOrName: String) {
        val owner = currentUsername
        if (owner.isBlank()) return

        val cleanTarget = idOrName.trim().removePrefix("@")
        val target = conversations.firstOrNull {
            it.id.equals(idOrName, ignoreCase = true) ||
                it.id.equals(chatIdFor(owner, cleanTarget), ignoreCase = true) ||
                it.name.equals(cleanTarget, ignoreCase = true)
        }
        val otherUser = target?.name?.lowercase()
            ?: cleanTarget.substringAfter("::", cleanTarget).removePrefix("@").trim().lowercase()
        val chatId = target?.id ?: chatIdFor(owner, otherUser)

        volatileActiveChatId = chatId
        globalOpenChatId = chatId
        globalOpenChatPeer = otherUser
        activeChatId = chatId
        isContactTyping = false
        lastTypingSentAt = 0L
        lastTypingSentState = false
        cancelNotificationForTarget(chatId, otherUser, target?.name ?: "", cleanTarget)

        startObservingLocalMessages(owner, chatId)
        startObservingTodSession(owner, chatId, otherUser, target?.isGroup == true)
        ensureBurnMonitorRunning()

        if (target?.isGroup == true || otherUser.startsWith("grp_")) {
            activeContactPresence = ContactPresence(isOnline = true, label = "${target?.members?.size ?: 1} members")
            typingListener?.remove()
            presenceListener?.remove()
            startObservingGroupMetadata(owner, otherUser, chatId)
        } else {
            groupMetaListener?.remove()
            startObservingContactTypingAndPresence(owner, otherUser)
            if (otherUser != "support") {
                syncContactAvatarInBackground(owner, otherUser, chatId)
            }
        }

        ioScope.launch {
            processBurningMessages(owner)
            mothDao.markChatRead(chatId)
            mothDao.getChat(chatId)?.let { syncChatToCloud(it.copy(unreadCount = 0)) }
            if (!isAppLocked) {
                markIncomingMessagesAsRead(owner, chatId, otherUser, target?.isGroup == true)
            }
            flushPendingReceipts(owner)
        }
    }

    private suspend fun markIncomingMessagesAsRead(owner: String, chatId: String, otherUser: String, isGroup: Boolean) {
        markReadMutex.withLock {
            val msgs = mothDao.getMessagesByChatOnce(owner, chatId)
            val unreadIncoming = msgs.filter {
                !it.isDeleted &&
                    !it.senderUsername.equals(owner, ignoreCase = true) &&
                    it.status != MessageStatus.READ.name
            }
            if (unreadIncoming.isEmpty()) return
            val now = System.currentTimeMillis()
            unreadIncoming.forEach { m ->
                mothDao.updateMessageStatus(
                    localId = m.localId,
                    status = MessageStatus.READ.name,
                    deliveredAt = if (m.deliveredAt <= 0L) now else 0L,
                    readAt = now,
                )
            }
            if (!disableReadReceipts) {
                val bySender = unreadIncoming.groupBy { m ->
                    val s = m.senderUsername.trim().removePrefix("@").lowercase()
                    if (s.isNotBlank()) s else otherUser.trim().removePrefix("@").lowercase()
                }
                bySender.forEach { (recipient, senderMsgs) ->
                    if (recipient.isNotBlank() && recipient != "support" && !recipient.equals(owner, ignoreCase = true)) {
                        sendReceiptRelay(owner, recipient, senderMsgs.map { it.id }, MessageStatus.READ, now)
                    }
                }
            }
        }
    }

    private suspend fun sendReceiptRelay(
        sender: String,
        recipient: String,
        targetMsgIds: List<String>,
        status: MessageStatus,
        receiptAt: Long = System.currentTimeMillis(),
    ) {
        val cleanRecipient = recipient.trim().removePrefix("@").lowercase()
        val distinctIds = targetMsgIds.distinct().filter { it.isNotBlank() }
        if (distinctIds.isEmpty() || cleanRecipient.isBlank() || cleanRecipient == "support") return

        enqueuePendingReceipts(
            owner = sender,
            recipient = cleanRecipient,
            targetMsgIds = distinctIds,
            statusName = status.name,
            atMs = receiptAt,
        )
        val sent = trySendReceiptDoc(sender, cleanRecipient, distinctIds, status, receiptAt)
        if (sent) {
            removePendingReceipts(
                owner = sender,
                recipient = cleanRecipient,
                targetMsgIds = distinctIds,
                kind = "RECEIPT",
                maxStatusRank = statusRank(status.name),
            )
        }
    }

    private suspend fun sendVoiceListenedRelay(
        sender: String,
        recipient: String,
        targetMsgId: String,
        listenedAt: Long,
    ) {
        val cleanRecipient = recipient.trim().removePrefix("@").lowercase()
        if (targetMsgId.isBlank() || cleanRecipient.isBlank() || cleanRecipient == "support") return
        enqueuePendingVoiceListened(sender, cleanRecipient, targetMsgId, listenedAt)
        val sent = trySendVoiceListenedDoc(sender, cleanRecipient, targetMsgId, listenedAt)
        if (sent) {
            removePendingReceipts(
                owner = sender,
                recipient = cleanRecipient,
                targetMsgIds = listOf(targetMsgId),
                kind = "VOICE_LISTENED",
                maxStatusRank = Int.MAX_VALUE,
            )
        }
    }

    private suspend fun trySendReceiptDoc(
        sender: String,
        recipient: String,
        targetMsgIds: List<String>,
        status: MessageStatus,
        receiptAt: Long,
    ): Boolean {
        return try {
            val docId = "rcpt_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(5)}"
            db.collection("relay_messages").document(docId).set(
                mapOf(
                    "relayKind" to "RECEIPT",
                    "senderUsername" to sender,
                    "recipientUsername" to recipient,
                    "targetMsgIds" to targetMsgIds,
                    "receiptStatus" to status.name,
                    "receiptAt" to receiptAt,
                )
            ).await()
            true
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun trySendVoiceListenedDoc(
        sender: String,
        recipient: String,
        targetMsgId: String,
        listenedAt: Long,
    ): Boolean {
        return try {
            val docId = "vlisten_${targetMsgId}_${recipient}_${listenedAt}"
            db.collection("relay_messages").document(docId).set(
                mapOf(
                    "relayKind" to "VOICE_LISTENED",
                    "senderUsername" to sender,
                    "recipientUsername" to recipient,
                    "targetMsgId" to targetMsgId,
                    "listenedAt" to listenedAt,
                )
            ).await()
            true
        } catch (_: Exception) {
            false
        }
    }

    private data class PendingReceiptEntry(
        val kind: String,
        val owner: String,
        val recipient: String,
        val msgId: String,
        val status: String,
        val atMs: Long,
    )

    private fun readPendingReceiptsLocked(): MutableList<PendingReceiptEntry> {
        val raw = prefs.getString(KEY_PENDING_RECEIPTS, null) ?: return mutableListOf()
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<PendingReceiptEntry>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val kind = obj.optString("kind", "RECEIPT")
                val owner = obj.optString("owner").lowercase()
                val recipient = obj.optString("recipient").lowercase()
                val msgId = obj.optString("msgId")
                val status = obj.optString("status", MessageStatus.DELIVERED.name)
                val atMs = obj.optLong("atMs", System.currentTimeMillis())
                if (owner.isNotBlank() && recipient.isNotBlank() && msgId.isNotBlank()) {
                    list.add(PendingReceiptEntry(kind, owner, recipient, msgId, status, atMs))
                }
            }
            list
        } catch (_: Exception) {
            mutableListOf()
        }
    }

    private fun writePendingReceiptsLocked(entries: List<PendingReceiptEntry>) {
        if (entries.isEmpty()) {
            prefs.edit().remove(KEY_PENDING_RECEIPTS).apply()
            return
        }
        val arr = JSONArray()
        entries.takeLast(400).forEach { e ->
            arr.put(
                JSONObject().apply {
                    put("kind", e.kind)
                    put("owner", e.owner)
                    put("recipient", e.recipient)
                    put("msgId", e.msgId)
                    put("status", e.status)
                    put("atMs", e.atMs)
                }
            )
        }
        prefs.edit().putString(KEY_PENDING_RECEIPTS, arr.toString()).apply()
    }

    private suspend fun enqueuePendingReceipts(
        owner: String,
        recipient: String,
        targetMsgIds: List<String>,
        statusName: String,
        atMs: Long,
    ) {
        pendingReceiptMutex.withLock {
            val list = readPendingReceiptsLocked()
            val newRank = statusRank(statusName)
            for (msgId in targetMsgIds) {
                val existingIdx = list.indexOfFirst {
                    it.kind == "RECEIPT" && it.owner == owner && it.recipient == recipient && it.msgId == msgId
                }
                if (existingIdx >= 0) {
                    val existing = list[existingIdx]
                    if (newRank >= statusRank(existing.status)) {
                        list[existingIdx] = PendingReceiptEntry("RECEIPT", owner, recipient, msgId, statusName, maxOf(atMs, existing.atMs))
                    }
                } else {
                    list.add(PendingReceiptEntry("RECEIPT", owner, recipient, msgId, statusName, atMs))
                }
            }
            writePendingReceiptsLocked(list)
        }
    }

    private suspend fun enqueuePendingVoiceListened(
        owner: String,
        recipient: String,
        msgId: String,
        atMs: Long,
    ) {
        pendingReceiptMutex.withLock {
            val list = readPendingReceiptsLocked()
            val exists = list.any {
                it.kind == "VOICE_LISTENED" && it.owner == owner && it.recipient == recipient && it.msgId == msgId
            }
            if (!exists) {
                list.add(PendingReceiptEntry("VOICE_LISTENED", owner, recipient, msgId, MessageStatus.READ.name, atMs))
                writePendingReceiptsLocked(list)
            }
        }
    }

    private suspend fun removePendingReceipts(
        owner: String,
        recipient: String,
        targetMsgIds: List<String>,
        kind: String,
        maxStatusRank: Int,
    ) {
        val idSet = targetMsgIds.toSet()
        pendingReceiptMutex.withLock {
            val list = readPendingReceiptsLocked()
            val changed = list.removeAll {
                it.kind == kind &&
                    it.owner == owner &&
                    it.recipient == recipient &&
                    it.msgId in idSet &&
                    statusRank(it.status) <= maxStatusRank
            }
            if (changed) writePendingReceiptsLocked(list)
        }
    }

    private suspend fun flushPendingReceipts(ownerUsername: String) {
        val owner = ownerUsername.trim().lowercase()
        if (owner.isBlank()) return
        val pendingForOwner = pendingReceiptMutex.withLock {
            readPendingReceiptsLocked().filter { it.owner == owner }
        }
        if (pendingForOwner.isEmpty()) return

        // Flush batched RECEIPT entries grouped by (recipient, status)
        pendingForOwner.filter { it.kind == "RECEIPT" }
            .groupBy { it.recipient to it.status }
            .forEach { (pair, entries) ->
                val (recipient, statusStr) = pair
                val statusEnum = try { MessageStatus.valueOf(statusStr) } catch (_: Exception) { return@forEach }
                val ids = entries.map { it.msgId }.distinct()
                val atMs = entries.maxOfOrNull { it.atMs } ?: System.currentTimeMillis()
                if (trySendReceiptDoc(owner, recipient, ids, statusEnum, atMs)) {
                    removePendingReceipts(owner, recipient, ids, "RECEIPT", statusRank(statusEnum.name))
                }
            }

        // Flush VOICE_LISTENED entries
        pendingForOwner.filter { it.kind == "VOICE_LISTENED" }.forEach { entry ->
            if (trySendVoiceListenedDoc(owner, entry.recipient, entry.msgId, entry.atMs)) {
                removePendingReceipts(owner, entry.recipient, listOf(entry.msgId), "VOICE_LISTENED", Int.MAX_VALUE)
            }
        }
    }

    fun closeActiveConversation() {
        val oldChatId = activeChatId
        if (oldChatId != null) {
            updateMyTypingStatus(oldChatId, false)
        }
        voiceRecorder.cancelRecording()
        voicePlayer.stop()
        volatileActiveChatId = null
        if (oldChatId != null && globalOpenChatId.equals(oldChatId, ignoreCase = true)) {
            globalOpenChatId = null
            globalOpenChatPeer = null
        }
        activeChatId = null
        localMessagesJob?.cancel(); localMessagesJob = null
        typingTimeoutJob?.cancel(); typingTimeoutJob = null
        typingListener?.remove(); typingListener = null
        presenceListener?.remove(); presenceListener = null
        groupMetaListener?.remove(); groupMetaListener = null
        todSessionListener?.remove(); todSessionListener = null
        activeChatTodSession = null
        isContactTyping = false
        activeContactPresence = ContactPresence()
    }

    private fun evaluatePresence(snap: DocumentSnapshot?): ContactPresence {
        if (snap == null || !snap.exists()) {
            return ContactPresence(isOnline = false, lastSeen = 0L, label = "offline")
        }
        val online = snap.getBoolean("isOnline") == true
        val serverSeenMs = snap.getTimestamp("serverSeenAt")?.toDate()?.time
        val clientLastSeen = snap.getLong("lastSeen") ?: 0L
        val referenceMs = serverSeenMs ?: clientLastSeen
        val nowRef = if (serverSeenMs != null) serverNow() else System.currentTimeMillis()
        val fresh = online && (referenceMs == 0L || (nowRef - referenceMs) < 75_000L)
        val displaySeen = serverSeenMs ?: clientLastSeen
        val label = when {
            fresh -> "active"
            displaySeen > 0L -> "last seen ${formatLastSeen(displaySeen)}"
            else -> "offline"
        }
        return ContactPresence(isOnline = fresh, lastSeen = displaySeen, label = label)
    }

    private fun syncListPresenceListeners(otherUsers: List<String>) {
        val activeSet = otherUsers.map { it.trim().lowercase() }
            .filter { it.isNotBlank() && it != "support" }
            .toSet()

        val toRemove = listPresenceListeners.keys.filter { it !in activeSet }
        for (user in toRemove) {
            listPresenceListeners.remove(user)?.remove()
            contactPresenceSnapshots.remove(user)
            contactOnlineMap.remove(user)
        }

        for (user in activeSet) {
            if (!listPresenceListeners.containsKey(user)) {
                val reg = db.collection("presence").document(user)
                    .addSnapshotListener { snap, error ->
                        if (error != null) return@addSnapshotListener
                        if (snap != null) contactPresenceSnapshots[user] = snap else contactPresenceSnapshots.remove(user)
                        contactOnlineMap[user] = evaluatePresence(snap).isOnline
                    }
                listPresenceListeners[user] = reg
            }
        }
    }

    private fun refreshPresenceStates() {
        for ((user, snap) in contactPresenceSnapshots) {
            val evaluated = evaluatePresence(snap)
            if (contactOnlineMap[user] != evaluated.isOnline) {
                contactOnlineMap[user] = evaluated.isOnline
            }
        }
        val activeId = activeChatId ?: return
        val conv = conversations.firstOrNull { it.id == activeId }
        if (conv?.isGroup == true) return
        val other = conv?.name?.lowercase() ?: activeId.substringAfter("::", "").lowercase()
        if (other.isNotBlank() && other != "support") {
            contactPresenceSnapshots[other]?.let { snap ->
                activeContactPresence = evaluatePresence(snap)
            }
        }
    }

    private fun startObservingContactTypingAndPresence(owner: String, otherUser: String) {
        typingListener?.remove()
        presenceListener?.remove()
        typingTimeoutJob?.cancel()

        if (otherUser == "support") {
            activeContactPresence = ContactPresence(isOnline = true, lastSeen = System.currentTimeMillis(), label = "active")
            return
        }

        activeContactPresence = contactPresenceSnapshots[otherUser]?.let { evaluatePresence(it) }
            ?: ContactPresence(label = "offline")

        val typingDocId = "${otherUser}_to_${owner}"
        typingListener = db.collection("typing_status").document(typingDocId)
            .addSnapshotListener { snap, error ->
                if (error != null || snap == null || !snap.exists()) {
                    isContactTyping = false
                    return@addSnapshotListener
                }
                val isTyping = snap.getBoolean("isTyping") == true
                val updatedAt = snap.getLong("updatedAt") ?: 0L
                val ageMs = System.currentTimeMillis() - updatedAt
                if (isTyping && ageMs < 9_000L) {
                    isContactTyping = true
                    typingTimeoutJob?.cancel()
                    typingTimeoutJob = scope.launch {
                        delay(9_000L - ageMs.coerceAtLeast(0L))
                        isContactTyping = false
                    }
                } else {
                    typingTimeoutJob?.cancel()
                    isContactTyping = false
                }
            }

        presenceListener = db.collection("presence").document(otherUser)
            .addSnapshotListener { snap, error ->
                if (error != null) return@addSnapshotListener
                if (snap != null) contactPresenceSnapshots[otherUser] = snap
                val evaluated = evaluatePresence(snap)
                activeContactPresence = evaluated
                contactOnlineMap[otherUser] = evaluated.isOnline
            }
    }

    fun updateMyTypingStatus(chatId: String, isTyping: Boolean) {
        val owner = currentUsername
        if (owner.isBlank()) return
        val conv = conversations.firstOrNull { it.id == chatId }
        if (conv?.isGroup == true) return
        val otherUser = conv?.name?.lowercase() ?: chatId.substringAfter("::", "").lowercase()
        if (otherUser.isBlank() || otherUser == "support") return

        val effectiveTyping = if (hideTypingIndicators) false else isTyping
        val now = System.currentTimeMillis()
        if (effectiveTyping && lastTypingSentState && (now - lastTypingSentAt) < 1800L) return
        if (!effectiveTyping && !lastTypingSentState) return
        lastTypingSentState = effectiveTyping
        lastTypingSentAt = now

        val docId = "${owner}_to_${otherUser}"
        ioScope.launch {
            try {
                val ref = db.collection("typing_status").document(docId)
                if (effectiveTyping) {
                    ref.set(
                        mapOf(
                            "senderUsername" to owner,
                            "isTyping" to true,
                            "updatedAt" to now,
                        )
                    ).await()
                } else {
                    ref.delete().await()
                }
            } catch (_: Exception) {}
        }
    }

    private suspend fun cleanupStaleTypingDocs(username: String) {
        try {
            val snap = db.collection("typing_status")
                .whereEqualTo("senderUsername", username)
                .get()
                .await()
            for (doc in snap.documents) doc.reference.delete().await()
        } catch (_: Exception) {}
    }

    private suspend fun cleanupOrphanedLocalFiles(username: String) {
        try {
            val referenced = buildSet {
                addAll(mothDao.getAllAttachmentPaths())
                addAll(mothDao.getAllChatAvatarPaths())
                addAll(mothDao.getAllStickerPaths())
                userAvatarPath?.let { add(it) }
            }
            mediaDir.listFiles()?.forEach { file ->
                val name = file.name
                val belongs = name.startsWith("sent_") ||
                    name.startsWith("msg_") ||
                    name.startsWith("voice_") ||
                    name.startsWith("cam_") ||
                    name.startsWith("my_avatar_${username}")
                if (belongs && file.absolutePath !in referenced) {
                    file.delete()
                }
            }
        } catch (_: Exception) {}
    }

    suspend fun fetchUserProfile(username: String): UserProfileDetails = withContext(Dispatchers.IO) {
        val clean = username.trim().lowercase()
        val owner = currentUsername
        val chatId = chatIdFor(owner, clean)
        val localChat = mothDao.getChat(chatId)
        val msgCount = mothDao.getChatMessageCount(owner, chatId)

        if (clean == "support") {
            return@withContext UserProfileDetails(
                username = "support",
                avatarPath = null,
                avatarColor = Color(0xFFFFB43B),
                isOnline = true,
                statusLabel = "active",
                joinedLabel = "system lantern",
                localMessageCount = msgCount,
            )
        }

        var avatarPath = localChat?.avatarLocalPath?.takeIf { File(it).exists() }
        var avatarColor = Color((localChat?.avatarColorArgb ?: avatarColorForUsername(clean).toArgb().toLong()).toInt())
        var bio = ""
        var joinedLabel = "unknown"
        var isOnline = false
        var statusLabel = "offline"

        try {
            val userDoc = db.collection("users").document(clean).get().await()
            if (userDoc.exists()) {
                userDoc.getLong("avatarColorArgb")?.let { avatarColor = Color(it.toInt()) }
                bio = userDoc.getString("bio").orEmpty()
                val base64 = userDoc.getString("avatarBase64")
                val file = File(mediaDir, "contact_avatar_${clean}.jpg")
                if (!base64.isNullOrBlank()) {
                    file.writeBytes(Base64.decode(base64, Base64.NO_WRAP))
                    avatarPath = file.absolutePath
                    mothDao.updateChatAvatarPath(chatId, avatarPath)
                } else {
                    if (file.exists()) file.delete()
                    avatarPath = null
                    mothDao.updateChatAvatarPath(chatId, null)
                }
                userDoc.getTimestamp("createdAt")?.toDate()?.let { created ->
                    joinedLabel = SimpleDateFormat("MMM d, yyyy", Locale.getDefault()).format(created).lowercase()
                }
            }

            val presenceDoc = db.collection("presence").document(clean).get().await()
            val evaluated = evaluatePresence(presenceDoc)
            isOnline = evaluated.isOnline
            statusLabel = evaluated.label
            contactOnlineMap[clean] = evaluated.isOnline
        } catch (_: Exception) {}

        UserProfileDetails(
            username = clean,
            avatarPath = avatarPath,
            avatarColor = avatarColor,
            bio = bio,
            isOnline = isOnline,
            statusLabel = statusLabel,
            joinedLabel = joinedLabel,
            localMessageCount = msgCount,
        )
    }

    fun getPeerKeyFingerprint(username: String): String {
        val clean = username.trim().lowercase()
        if (clean == "support") return "local device lantern"
        return crypto.getPeerFingerprint(clean) ?: "awaiting key exchange"
    }

    suspend fun computeStorageStats(): StorageStats = withContext(Dispatchers.IO) {
        val owner = currentUsername
        if (owner.isBlank()) return@withContext StorageStats()
        val mediaBytes = mediaDir.listFiles()?.sumOf { if (it.isFile) it.length() else 0L } ?: 0L
        val msgCount = mothDao.getTotalMessageCount(owner)
        val chatCount = mothDao.getTotalChatCount(owner)
        val callCount = mothDao.getTotalCallLogCount(owner)
        StorageStats(
            mediaBytes = mediaBytes,
            messageCount = msgCount,
            chatCount = chatCount,
            callLogCount = callCount,
        )
    }

    suspend fun clearCachedMedia() = withContext(Dispatchers.IO) {
        val owner = currentUsername
        if (owner.isBlank()) return@withContext
        val keepPaths = buildSet {
            addAll(mothDao.getAllStickerPaths())
            addAll(mothDao.getAllChatAvatarPaths())
            userAvatarPath?.let { add(it) }
        }
        mediaDir.listFiles()?.forEach { file ->
            if (file.isFile && file.absolutePath !in keepPaths) {
                try { file.delete() } catch (_: Exception) {}
            }
        }
        mothDao.clearAllAttachmentPaths(owner)
    }

    suspend fun clearAllCallLogs() = withContext(Dispatchers.IO) {
        val owner = currentUsername
        if (owner.isBlank()) return@withContext
        mothDao.clearAllCallLogs(owner)
    }

    fun markAllAsRead() {
        val owner = currentUsername
        if (owner.isBlank()) return
        ioScope.launch {
            val allChats = mothDao.getChatsOnce(owner)
            mothDao.markAllChatsRead(owner)
            allChats.forEach { chat ->
                syncChatToCloud(chat.copy(unreadCount = 0))
                markIncomingMessagesAsRead(owner, chat.id, chat.otherUsername, chat.isGroup)
            }
            flushPendingReceipts(owner)
        }
    }

    private fun mapMessageEntity(entity: MothMessageEntity, ownerUsername: String): MothMessage {
        val type = try { MessageType.valueOf(entity.type) } catch (_: Exception) { MessageType.REGULAR }
        val voStatus = try { ViewOnceStatus.valueOf(entity.viewOnceStatus) } catch (_: Exception) { ViewOnceStatus.UNOPENED }
        val attType = entity.attachmentType?.let {
            try { AttachmentType.valueOf(it) } catch (_: Exception) { null }
        }
        val statusEnum = try { MessageStatus.valueOf(entity.status) } catch (_: Exception) { MessageStatus.SENT }
        val reactionsMap = parseReactionsJson(entity.reactionsJson)
        val (count, hasMine) = if (reactionsMap.isNotEmpty()) {
            computeReactionSummary(reactionsMap, ownerUsername)
        } else {
            entity.reactionCount to entity.hasReacted
        }

        return MothMessage(
            id = entity.id,
            senderUsername = entity.senderUsername,
            text = entity.text,
            isMine = entity.senderUsername.equals(ownerUsername, ignoreCase = true),
            type = type,
            reactionCount = count,
            hasReacted = hasMine,
            reactions = reactionsMap,
            viewOnceStatus = voStatus,
            embersRemaining = entity.embersRemaining,
            leaveTrace = entity.leaveTrace,
            burnStartAt = entity.burnStartAt,
            time = entity.time,
            timestamp = entity.timestamp,
            attachmentType = attType,
            attachmentName = entity.attachmentName,
            attachmentLocalPath = entity.attachmentLocalPath,
            attachmentMimeType = entity.attachmentMimeType,
            attachmentSizeBytes = entity.attachmentSizeBytes,
            audioDurationSec = entity.audioDurationSec,
            replyToId = entity.replyToId,
            replyToSender = entity.replyToSender,
            replyToPreview = entity.replyToPreview,
            isForwarded = entity.isForwarded,
            isEdited = entity.isEdited,
            isDeleted = entity.isDeleted,
            isPinned = entity.isPinned,
            isStarred = entity.isStarred,
            status = statusEnum,
            sentAt = entity.sentAt,
            deliveredAt = entity.deliveredAt,
            readAt = entity.readAt,
            listenedAt = entity.listenedAt,
        )
    }

    private fun startObservingLocalMessages(ownerUsername: String, chatId: String) {
        localMessagesJob?.cancel()
        localMessagesJob = scope.launch {
            mothDao.observeMessages(ownerUsername, chatId).collect { entities ->
                activeMessages = entities.map { entity -> mapMessageEntity(entity, ownerUsername) }
                if (isAppInForeground && !isAppLocked && activeChatId.equals(chatId, ignoreCase = true)) {
                    val hasUnreadIncoming = entities.any {
                        !it.isDeleted &&
                            !it.senderUsername.equals(ownerUsername, ignoreCase = true) &&
                            it.status != MessageStatus.READ.name
                    }
                    if (hasUnreadIncoming) {
                        ioScope.launch {
                            val chatEntity = mothDao.getChat(chatId)
                            val other = chatEntity?.otherUsername?.lowercase()
                                ?: chatId.substringAfter("::", chatId).lowercase()
                            mothDao.markChatRead(chatId)
                            markIncomingMessagesAsRead(ownerUsername, chatId, other, chatEntity?.isGroup == true)
                        }
                    }
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Media, Camera, Voice Note & Sticker Preparation
    // -------------------------------------------------------------------------

    fun createTempCameraPhotoUri(): Uri {
        val file = File(mediaDir, "cam_${System.currentTimeMillis()}.jpg")
        return FileProvider.getUriForFile(appContext, "${appContext.packageName}.fileprovider", file)
    }

    suspend fun prepareVoiceAttachment(audioFile: File, durationSec: Int): Result<PendingAttachment> = withContext(Dispatchers.IO) {
        try {
            if (!audioFile.exists()) return@withContext Result.failure(IllegalArgumentException("Audio file missing"))
            val bytes = audioFile.readBytes()
            if (bytes.size > MAX_RELAY_ATTACHMENT_BYTES) {
                return@withContext Result.failure(IllegalArgumentException("Voice note too large for relay"))
            }
            val mime = if (audioFile.name.endsWith(".wav", ignoreCase = true)) "audio/wav" else "audio/mp4"
            val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            Result.success(
                PendingAttachment(
                    type = AttachmentType.VOICE,
                    name = audioFile.name,
                    localPath = audioFile.absolutePath,
                    mimeType = mime,
                    sizeBytes = bytes.size.toLong(),
                    base64Data = base64,
                    audioDurationSec = durationSec,
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun preparePhotoAttachment(uri: Uri): Result<PendingAttachment> = withContext(Dispatchers.IO) {
        try {
            val mime = appContext.contentResolver.getType(uri) ?: "image/jpeg"
            val rawName = queryDisplayName(uri) ?: "photo_${System.currentTimeMillis()}.jpg"
            val fileName = sanitizeFilename(
                if (rawName.endsWith(".jpg", true) || rawName.endsWith(".jpeg", true) || rawName.endsWith(".png", true))
                    rawName else "$rawName.jpg"
            )

            val originalBitmap = decodeOrientedBitmap(appContext, uri, maxDim = 1200)
                ?: appContext.contentResolver.openInputStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream)
                }
                ?: return@withContext Result.failure(IllegalArgumentException("Unable to read image"))

            val maxDim = 800
            val width = originalBitmap.width
            val height = originalBitmap.height
            val scale = if (width > maxDim || height > maxDim) {
                minOf(maxDim.toFloat() / width, maxDim.toFloat() / height)
            } else 1f

            val scaledBitmap = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    originalBitmap,
                    (width * scale).toInt().coerceAtLeast(1),
                    (height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else originalBitmap

            val outStream = ByteArrayOutputStream()
            var quality = 75
            scaledBitmap.compress(Bitmap.CompressFormat.JPEG, quality, outStream)
            while (outStream.size() > MAX_RELAY_ATTACHMENT_BYTES && quality > 30) {
                outStream.reset()
                quality -= 15
                scaledBitmap.compress(Bitmap.CompressFormat.JPEG, quality, outStream)
            }

            if (scaledBitmap !== originalBitmap) scaledBitmap.recycle()
            originalBitmap.recycle()

            val bytes = outStream.toByteArray()
            if (bytes.size > MAX_RELAY_ATTACHMENT_BYTES) {
                return@withContext Result.failure(IllegalArgumentException("Image exceeds 600 KB relay limit"))
            }

            val destFile = File(mediaDir, "sent_${System.currentTimeMillis()}_$fileName")
            destFile.writeBytes(bytes)
            val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)

            Result.success(
                PendingAttachment(
                    type = AttachmentType.PHOTO,
                    name = fileName,
                    localPath = destFile.absolutePath,
                    mimeType = if (mime.startsWith("image/")) "image/jpeg" else mime,
                    sizeBytes = bytes.size.toLong(),
                    base64Data = base64,
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun preparePhotoFromFile(path: String, fileName: String): Result<PendingAttachment> = withContext(Dispatchers.IO) {
        try {
            val file = File(path)
            if (!file.exists()) {
                return@withContext Result.failure(IllegalArgumentException("Photo file missing"))
            }
            val cleanName = sanitizeFilename(
                if (fileName.endsWith(".jpg", true) || fileName.endsWith(".jpeg", true) || fileName.endsWith(".png", true))
                    fileName else "$fileName.jpg"
            )
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(path, bounds)
            var sampleSize = 1
            while ((bounds.outWidth / sampleSize) > 1200 || (bounds.outHeight / sampleSize) > 1200) {
                sampleSize *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sampleSize }
            val decoded = BitmapFactory.decodeFile(path, decodeOpts)
                ?: return@withContext Result.failure(IllegalArgumentException("Unable to decode image"))

            val maxDim = 960
            val scale = if (decoded.width > maxDim || decoded.height > maxDim) {
                minOf(maxDim.toFloat() / decoded.width, maxDim.toFloat() / decoded.height)
            } else 1f
            val scaledBitmap = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    decoded,
                    (decoded.width * scale).toInt().coerceAtLeast(1),
                    (decoded.height * scale).toInt().coerceAtLeast(1),
                    true,
                )
            } else decoded

            val outStream = ByteArrayOutputStream()
            var quality = 80
            scaledBitmap.compress(Bitmap.CompressFormat.JPEG, quality, outStream)
            while (outStream.size() > MAX_RELAY_ATTACHMENT_BYTES && quality > 25) {
                outStream.reset()
                quality -= 12
                scaledBitmap.compress(Bitmap.CompressFormat.JPEG, quality, outStream)
            }

            if (scaledBitmap !== decoded) scaledBitmap.recycle()
            decoded.recycle()

            val bytes = outStream.toByteArray()
            if (bytes.size > MAX_RELAY_ATTACHMENT_BYTES) {
                return@withContext Result.failure(IllegalArgumentException("Image exceeds 600 KB relay limit"))
            }
            val destFile = File(mediaDir, "sent_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(4)}_$cleanName")
            destFile.writeBytes(bytes)
            val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            Result.success(
                PendingAttachment(
                    type = AttachmentType.PHOTO,
                    name = cleanName,
                    localPath = destFile.absolutePath,
                    mimeType = "image/jpeg",
                    sizeBytes = bytes.size.toLong(),
                    base64Data = base64,
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun stageMediaDrafts(uris: List<Uri>): Result<List<MediaDraftItem>> = withContext(Dispatchers.IO) {
        if (uris.isEmpty()) return@withContext Result.success(emptyList())
        try {
            val staged = mutableListOf<MediaDraftItem>()
            for ((idx, uri) in uris.withIndex()) {
                val mime = appContext.contentResolver.getType(uri).orEmpty()
                val rawName = queryDisplayName(uri) ?: ""
                val isVideo = mime.startsWith("video/") ||
                    rawName.endsWith(".mp4", true) ||
                    rawName.endsWith(".mov", true) ||
                    rawName.endsWith(".webm", true) ||
                    rawName.endsWith(".mkv", true) ||
                    rawName.endsWith(".3gp", true)

                if (isVideo) {
                    val fileName = sanitizeFilename(
                        if (rawName.isNotBlank()) rawName else "video_${System.currentTimeMillis()}_$idx.mp4"
                    )
                    val destFile = File(mediaDir, "draft_src_${System.currentTimeMillis()}_${idx}_${UUID.randomUUID().toString().take(4)}.mp4")
                    appContext.contentResolver.openInputStream(uri)?.use { input ->
                        destFile.outputStream().use { output -> input.copyTo(output) }
                    } ?: continue
                    if (!destFile.exists() || destFile.length() == 0L) continue

                    val durationMs = extractVideoDurationMs(destFile.absolutePath)
                    staged += MediaDraftItem(
                        id = "draft_${System.currentTimeMillis()}_${idx}_${UUID.randomUUID().toString().take(4)}",
                        sourcePath = destFile.absolutePath,
                        type = AttachmentType.VIDEO,
                        name = fileName,
                        mimeType = if (mime.startsWith("video/")) mime else "video/mp4",
                        durationMs = durationMs,
                        trimStartMs = 0L,
                        trimEndMs = durationMs,
                        originalSizeBytes = destFile.length(),
                    )
                } else {
                    val fileName = sanitizeFilename(
                        when {
                            rawName.endsWith(".jpg", true) || rawName.endsWith(".jpeg", true) || rawName.endsWith(".png", true) -> rawName
                            rawName.isNotBlank() -> "$rawName.jpg"
                            else -> "photo_${System.currentTimeMillis()}_$idx.jpg"
                        }
                    )
                    val bmp = decodeOrientedBitmap(appContext, uri, maxDim = 1600)
                        ?: appContext.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it) }
                        ?: continue
                    val destFile = File(mediaDir, "draft_src_${System.currentTimeMillis()}_${idx}_${UUID.randomUUID().toString().take(4)}.jpg")
                    destFile.outputStream().use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
                    }
                    bmp.recycle()
                    staged += MediaDraftItem(
                        id = "draft_${System.currentTimeMillis()}_${idx}_${UUID.randomUUID().toString().take(4)}",
                        sourcePath = destFile.absolutePath,
                        type = AttachmentType.PHOTO,
                        name = fileName,
                        mimeType = "image/jpeg",
                        originalSizeBytes = destFile.length(),
                    )
                }
            }
            if (staged.isEmpty()) {
                Result.failure(IllegalArgumentException("Unable to load selected media"))
            } else {
                Result.success(staged)
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun stageCameraPhotoDraft(uri: Uri): Result<MediaDraftItem> {
        return stageMediaDrafts(listOf(uri)).mapCatching { list ->
            list.firstOrNull() ?: throw IllegalArgumentException("Failed to load captured photo")
        }
    }

    suspend fun applyPhotoCropAndRotate(
        sourcePath: String,
        cropRect: CropRectNorm,
        rotationQuarterTurns: Int,
    ): Result<String> = withContext(Dispatchers.IO) {
        try {
            val file = File(sourcePath)
            if (!file.exists()) {
                return@withContext Result.failure(IllegalArgumentException("Source image missing"))
            }
            val base = BitmapFactory.decodeFile(sourcePath)
                ?: return@withContext Result.failure(IllegalArgumentException("Unable to decode image"))
            val turns = ((rotationQuarterTurns % 4) + 4) % 4
            val oriented = if (turns != 0) {
                val matrix = Matrix().apply { postRotate(turns * 90f) }
                val rot = Bitmap.createBitmap(base, 0, 0, base.width, base.height, matrix, true)
                if (rot !== base) base.recycle()
                rot
            } else base

            val left = cropRect.left.coerceIn(0f, 0.95f)
            val top = cropRect.top.coerceIn(0f, 0.95f)
            val right = cropRect.right.coerceIn(left + 0.05f, 1f)
            val bottom = cropRect.bottom.coerceIn(top + 0.05f, 1f)

            val srcX = (left * oriented.width).roundToInt().coerceIn(0, oriented.width - 1)
            val srcY = (top * oriented.height).roundToInt().coerceIn(0, oriented.height - 1)
            val srcW = ((right - left) * oriented.width).roundToInt().coerceIn(1, oriented.width - srcX)
            val srcH = ((bottom - top) * oriented.height).roundToInt().coerceIn(1, oriented.height - srcY)

            val cropped = Bitmap.createBitmap(oriented, srcX, srcY, srcW, srcH)
            if (cropped !== oriented) oriented.recycle()

            val outFile = File(mediaDir, "draft_crop_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(4)}.jpg")
            outFile.outputStream().use { out ->
                cropped.compress(Bitmap.CompressFormat.JPEG, 90, out)
            }
            cropped.recycle()
            Result.success(outFile.absolutePath)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun extractVideoDurationMs(videoPath: String): Long {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(videoPath)
            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.coerceAtLeast(500L) ?: 0L
        } catch (_: Exception) {
            0L
        } finally {
            runCatching { retriever.release() }
        }
    }

    suspend fun extractVideoFilmstripFrames(videoPath: String, frameCount: Int = 8): List<Bitmap> = withContext(Dispatchers.IO) {
        val retriever = MediaMetadataRetriever()
        val frames = mutableListOf<Bitmap>()
        try {
            retriever.setDataSource(videoPath)
            val durMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (durMs <= 0L) return@withContext emptyList()
            val count = frameCount.coerceIn(2, 12)
            for (i in 0 until count) {
                val timeUs = ((durMs * i) / count.coerceAtLeast(1)) * 1000L
                val raw = retriever.getFrameAtTime(timeUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                if (raw != null) {
                    val thumb = Bitmap.createScaledBitmap(raw, 96, 96, true)
                    if (thumb !== raw) raw.recycle()
                    frames += thumb
                }
            }
        } catch (_: Exception) {
        } finally {
            runCatching { retriever.release() }
        }
        frames
    }

    private fun extractVideoOrientedHeight(videoPath: String): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(videoPath)
            val w = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) w else h
        } catch (_: Exception) {
            720
        } finally {
            runCatching { retriever.release() }
        }
    }

    @androidx.annotation.OptIn(UnstableApi::class)
    private suspend fun runMedia3VideoExport(
        inputPath: String,
        outputPath: String,
        startMs: Long,
        endMs: Long,
        muteAudio: Boolean,
        targetHeight: Int?,
        videoBitrate: Int,
        onProgress: (Float) -> Unit = {},
    ): Result<File> = withContext(Dispatchers.Main.immediate) {
        val outFile = File(outputPath)
        if (outFile.exists()) outFile.delete()
        try {
            withTimeout(45_000L) {
                suspendCancellableCoroutine { cont ->
                    val mediaItemBuilder = MediaItem.Builder().setUri(Uri.fromFile(File(inputPath)))
                    if (endMs > startMs) {
                        mediaItemBuilder.setClippingConfiguration(
                            MediaItem.ClippingConfiguration.Builder()
                                .setStartPositionMs(startMs.coerceAtLeast(0L))
                                .setEndPositionMs(endMs)
                                .build()
                        )
                    }
                    val effects = if (targetHeight != null && targetHeight > 0) {
                        Effects(emptyList(), listOf(Presentation.createForHeight(targetHeight)))
                    } else {
                        Effects.EMPTY
                    }
                    val editedMediaItem = EditedMediaItem.Builder(mediaItemBuilder.build())
                        .setRemoveAudio(muteAudio)
                        .setEffects(effects)
                        .build()

                    val encoderFactory = DefaultEncoderFactory.Builder(appContext)
                        .setRequestedVideoEncoderSettings(
                            VideoEncoderSettings.Builder()
                                .setBitrate(videoBitrate)
                                .build()
                        )
                        .build()

                    var transformer: Transformer? = null
                    val progressHolder = ProgressHolder()
                    var pollRunnable: Runnable? = null
                    val stopPolling = {
                        pollRunnable?.let { mainHandler.removeCallbacks(it) }
                    }
                    val listener = object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, result: ExportResult) {
                            stopPolling()
                            onProgress(1f)
                            if (cont.isActive) cont.resume(Result.success(outFile))
                        }

                        override fun onError(composition: Composition, result: ExportResult, exception: ExportException) {
                            stopPolling()
                            if (cont.isActive) cont.resume(Result.failure(exception))
                        }
                    }

                    try {
                        transformer = Transformer.Builder(appContext)
                            .setVideoMimeType(MimeTypes.VIDEO_H264)
                            .setEncoderFactory(encoderFactory)
                            .experimentalSetTrimOptimizationEnabled(true)
                            .addListener(listener)
                            .build()
                        pollRunnable = object : Runnable {
                            override fun run() {
                                if (!cont.isActive) return
                                val state = transformer.getProgress(progressHolder)
                                if (state == Transformer.PROGRESS_STATE_AVAILABLE) {
                                    onProgress((progressHolder.progress / 100f).coerceIn(0f, 0.99f))
                                }
                                mainHandler.postDelayed(this, 180L)
                            }
                        }
                        cont.invokeOnCancellation {
                            stopPolling()
                            runCatching { transformer.cancel() }
                        }
                        transformer.start(editedMediaItem, outputPath)
                        pollRunnable?.let { mainHandler.postDelayed(it, 180L) }
                    } catch (e: Exception) {
                        stopPolling()
                        if (cont.isActive) cont.resume(Result.failure(e))
                    }
                }
            }
        } catch (e: TimeoutCancellationException) {
            Result.failure(IllegalStateException("Video export timed out"))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun remuxTrimmedVideoLossless(
        inputPath: String,
        outputPath: String,
        startMs: Long,
        endMs: Long,
        muteAudio: Boolean,
    ): Result<File> {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        return try {
            extractor.setDataSource(inputPath)
            val trackIndexMap = mutableMapOf<Int, Int>()
            muxer = MediaMuxer(outputPath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(inputPath)
                val rot = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                if (rot in listOf(0, 90, 180, 270)) muxer.setOrientationHint(rot)
            } catch (_: Exception) {
            } finally {
                runCatching { retriever.release() }
            }

            var maxInputSize = 256 * 1024
            for (i in 0 until extractor.trackCount) {
                val format = extractor.getTrackFormat(i)
                val mime = format.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("video/") || (!muteAudio && mime.startsWith("audio/"))) {
                    val dstIdx = muxer.addTrack(format)
                    trackIndexMap[i] = dstIdx
                    extractor.selectTrack(i)
                    if (format.containsKey(MediaFormat.KEY_MAX_INPUT_SIZE)) {
                        maxInputSize = maxOf(maxInputSize, format.getInteger(MediaFormat.KEY_MAX_INPUT_SIZE))
                    }
                }
            }
            if (trackIndexMap.isEmpty()) {
                return Result.failure(IllegalArgumentException("No supported media tracks"))
            }

            muxer.start()
            val buffer = ByteBuffer.allocate(maxInputSize)
            val bufferInfo = MediaCodec.BufferInfo()
            val startUs = startMs.coerceAtLeast(0L) * 1000L
            val endUs = if (endMs > startMs) endMs * 1000L else Long.MAX_VALUE
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var baseSampleUs = -1L

            while (true) {
                bufferInfo.offset = 0
                bufferInfo.size = extractor.readSampleData(buffer, 0)
                if (bufferInfo.size < 0) break
                val sampleTime = extractor.sampleTime
                if (sampleTime > endUs) break
                val trackIdx = extractor.sampleTrackIndex
                val dstTrack = trackIndexMap[trackIdx]
                if (dstTrack != null) {
                    if (baseSampleUs < 0L) baseSampleUs = sampleTime
                    bufferInfo.presentationTimeUs = (sampleTime - baseSampleUs).coerceAtLeast(0L)
                    bufferInfo.flags = extractor.sampleFlags
                    muxer.writeSampleData(dstTrack, buffer, bufferInfo)
                }
                extractor.advance()
            }
            muxer.stop()
            Result.success(File(outputPath))
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            runCatching { muxer?.release() }
            runCatching { extractor.release() }
        }
    }

    suspend fun prepareTrimmedVideoAttachment(
        draft: MediaDraftItem,
        onProgress: (Float) -> Unit = {},
    ): Result<PendingAttachment> = withContext(Dispatchers.IO) {
        try {
            val srcFile = File(draft.sourcePath)
            if (!srcFile.exists()) {
                return@withContext Result.failure(IllegalArgumentException("Video file missing"))
            }
            val origSize = srcFile.length()
            val duration = draft.durationMs.coerceAtLeast(extractVideoDurationMs(draft.sourcePath))
            val startMs = draft.trimStartMs.coerceAtLeast(0L)
            val endMs = if (draft.trimEndMs > startMs) draft.trimEndMs else duration
            val isTrimmed = startMs > 250L || (duration > 0L && endMs < duration - 250L) || draft.muteAudio

            // Only compress if larger than 70 MB (or trimmed output exceeds 70 MB).
            if (!isTrimmed && origSize in 1L..MAX_VIDEO_SIZE_BYTES) {
                val destFile = File(mediaDir, "sent_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(4)}_${draft.name}")
                srcFile.copyTo(destFile, overwrite = true)
                val inlineB64 = if (origSize <= INLINE_RELAY_THRESHOLD_BYTES) {
                    Base64.encodeToString(destFile.readBytes(), Base64.NO_WRAP)
                } else null
                onProgress(1f)
                return@withContext Result.success(
                    PendingAttachment(
                        type = AttachmentType.VIDEO,
                        name = draft.name,
                        localPath = destFile.absolutePath,
                        mimeType = draft.mimeType,
                        sizeBytes = destFile.length(),
                        base64Data = inlineB64,
                    )
                )
            }

            val srcHeight = extractVideoOrientedHeight(draft.sourcePath).coerceAtLeast(480)
            val clipSec = ((endMs - startMs).coerceAtLeast(1000L)) / 1000.0
            val estTrimBytes = if (duration > 0L) (origSize.toDouble() * ((endMs - startMs).coerceAtLeast(500L).toDouble() / duration)).toLong() else origSize
            val needsHeavyCompress = estTrimBytes > MAX_VIDEO_SIZE_BYTES || origSize > MAX_VIDEO_SIZE_BYTES

            val exportedPath = File(mediaDir, "sent_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(4)}_${draft.name}").absolutePath

            var exportRes: Result<File>
            if (!needsHeavyCompress) {
                onProgress(0.1f)
                // Trimmed clip <= 70 MB: fast lossless remux first (instant, 0 quality loss, no codec stall)
                exportRes = remuxTrimmedVideoLossless(
                    inputPath = draft.sourcePath,
                    outputPath = exportedPath,
                    startMs = startMs,
                    endMs = endMs,
                    muteAudio = draft.muteAudio,
                )
                val remuxedFile = exportRes.getOrNull()
                if (exportRes.isFailure || remuxedFile == null || !remuxedFile.exists() || remuxedFile.length() == 0L) {
                    val keepHeight = if (srcHeight > 1080) 1080 else null
                    val preserveBitrate = when {
                        srcHeight >= 1080 -> 5_500_000
                        srcHeight >= 720 -> 3_500_000
                        else -> 2_200_000
                    }
                    exportRes = runMedia3VideoExport(
                        inputPath = draft.sourcePath,
                        outputPath = exportedPath,
                        startMs = startMs,
                        endMs = endMs,
                        muteAudio = draft.muteAudio,
                        targetHeight = keepHeight,
                        videoBitrate = preserveBitrate,
                        onProgress = onProgress,
                    )
                }
            } else {
                onProgress(0.05f)
                // Larger than 70 MB: WhatsApp-style HD compression targeting ~55 MB at 720p (or 1080p if fits high bitrate)
                val targetHeight = if (srcHeight > 720) 720 else null
                val audioBps = if (draft.muteAudio) 0 else 96_000
                val totalBudgetBps = ((56.0 * 1024.0 * 1024.0 * 8.0) / clipSec).toInt()
                var targetBitrate = (totalBudgetBps - audioBps).coerceIn(1_600_000, 4_500_000)

                exportRes = runMedia3VideoExport(
                    inputPath = draft.sourcePath,
                    outputPath = exportedPath,
                    startMs = startMs,
                    endMs = endMs,
                    muteAudio = draft.muteAudio,
                    targetHeight = targetHeight,
                    videoBitrate = targetBitrate,
                    onProgress = onProgress,
                )

                val firstFile = exportRes.getOrNull()
                if (firstFile != null && firstFile.exists() && firstFile.length() > MAX_VIDEO_SIZE_BYTES) {
                    val lowerHeight = if (srcHeight > 480) 480 else null
                    targetBitrate = ((55.0 * 1024.0 * 1024.0 * 8.0) / clipSec).toInt().coerceIn(900_000, 2_200_000)
                    exportRes = runMedia3VideoExport(
                        inputPath = draft.sourcePath,
                        outputPath = exportedPath,
                        startMs = startMs,
                        endMs = endMs,
                        muteAudio = draft.muteAudio,
                        targetHeight = lowerHeight,
                        videoBitrate = targetBitrate,
                        onProgress = onProgress,
                    )
                }
            }

            // If exported file from non-heavy pass exceeded 70 MB, run a WhatsApp 720p pass
            val passFile = exportRes.getOrNull()
            if (passFile != null && passFile.exists() && passFile.length() > MAX_VIDEO_SIZE_BYTES) {
                val targetHeight = if (srcHeight > 720) 720 else null
                val audioBps = if (draft.muteAudio) 0 else 96_000
                val totalBudgetBps = ((56.0 * 1024.0 * 1024.0 * 8.0) / clipSec).toInt()
                val targetBitrate = (totalBudgetBps - audioBps).coerceIn(1_400_000, 4_000_000)
                exportRes = runMedia3VideoExport(
                    inputPath = draft.sourcePath,
                    outputPath = exportedPath,
                    startMs = startMs,
                    endMs = endMs,
                    muteAudio = draft.muteAudio,
                    targetHeight = targetHeight,
                    videoBitrate = targetBitrate,
                    onProgress = onProgress,
                )
            }

            val outFile = exportRes.getOrElse { err ->
                return@withContext Result.failure(
                    IllegalArgumentException(err.localizedMessage ?: "Failed to trim video")
                )
            }
            if (!outFile.exists() || outFile.length() == 0L) {
                return@withContext Result.failure(IllegalArgumentException("Trimmed video is empty"))
            }
            val finalSize = outFile.length()
            if (finalSize > MAX_VIDEO_SIZE_BYTES) {
                outFile.delete()
                return@withContext Result.failure(
                    IllegalArgumentException("Video is ${finalSize / (1024 * 1024)} MB (max 70 MB). Trim a shorter clip.")
                )
            }
            val inlineB64 = if (finalSize <= INLINE_RELAY_THRESHOLD_BYTES) {
                Base64.encodeToString(outFile.readBytes(), Base64.NO_WRAP)
            } else null
            Result.success(
                PendingAttachment(
                    type = AttachmentType.VIDEO,
                    name = draft.name,
                    localPath = outFile.absolutePath,
                    mimeType = "video/mp4",
                    sizeBytes = finalSize,
                    base64Data = inlineB64,
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun cleanupMediaDraftFiles(drafts: List<MediaDraftItem>) {
        ioScope.launch {
            drafts.forEach { d ->
                runCatching {
                    val src = File(d.sourcePath)
                    if (src.exists() && src.name.startsWith("draft_")) src.delete()
                    d.editedPath?.let { ep ->
                        val ef = File(ep)
                        if (ef.exists() && ef.name.startsWith("draft_")) ef.delete()
                    }
                }
            }
        }
    }

    suspend fun sendMediaDraftBatch(
        chatId: String,
        drafts: List<MediaDraftItem>,
        replyTo: MothMessage?,
        onProgress: (sentCount: Int, totalCount: Int, itemProgress: Float?) -> Unit = { _, _, _ -> },
    ): Result<Int> {
        if (drafts.isEmpty()) return Result.success(0)
        ensureBurnMonitorRunning()
        val prepared = mutableListOf<Pair<MediaDraftItem, PendingAttachment>>()
        for ((idx, item) in drafts.withIndex()) {
            onProgress(idx + 1, drafts.size, null)
            val attRes = when (item.type) {
                AttachmentType.VIDEO -> prepareTrimmedVideoAttachment(item) { p ->
                    onProgress(idx + 1, drafts.size, p)
                }
                else -> preparePhotoFromFile(item.editedPath ?: item.sourcePath, item.name)
            }
            val att = attRes.getOrElse { err ->
                // Delete any already-generated sent_ files from this aborted batch
                prepared.forEach { (_, p) -> runCatching { File(p.localPath).delete() } }
                return Result.failure(err)
            }
            prepared += item to att
        }
        cleanupMediaDraftFiles(drafts)
        // Dispatch local message rows & relay/chunk uploads in background ioScope so composer returns to chat immediately
        ioScope.launch {
            for ((idx, pair) in prepared.withIndex()) {
                val (item, att) = pair
                val msgType = if (item.viewOnce) MessageType.VIEW_ONCE else MessageType.REGULAR
                dispatchMessageInternal(
                    chatId = chatId,
                    rawTrimmed = item.caption.trim(),
                    type = msgType,
                    attachment = att,
                    replyTo = if (idx == 0) replyTo else null,
                    isForwarded = false,
                )
            }
        }
        return Result.success(prepared.size)
    }

    suspend fun prepareMediaAttachment(uri: Uri): Result<PendingAttachment> = withContext(Dispatchers.IO) {
        val mime = appContext.contentResolver.getType(uri).orEmpty()
        val rawName = queryDisplayName(uri) ?: ""
        val isVideo = mime.startsWith("video/") ||
            rawName.endsWith(".mp4", true) ||
            rawName.endsWith(".mov", true) ||
            rawName.endsWith(".webm", true) ||
            rawName.endsWith(".mkv", true)
        if (!isVideo) {
            return@withContext preparePhotoAttachment(uri)
        }
        try {
            val fileName = sanitizeFilename(
                if (rawName.isNotBlank()) rawName else "video_${System.currentTimeMillis()}.mp4"
            )
            val bytes = appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return@withContext Result.failure(IllegalArgumentException("Unable to read video"))
            if (bytes.size > MAX_RELAY_ATTACHMENT_BYTES) {
                return@withContext Result.failure(
                    IllegalArgumentException("Video too large (${bytes.size / 1024} KB). Max 600 KB for relay.")
                )
            }
            val destFile = File(mediaDir, "sent_${System.currentTimeMillis()}_$fileName")
            destFile.writeBytes(bytes)
            val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            Result.success(
                PendingAttachment(
                    type = AttachmentType.VIDEO,
                    name = fileName,
                    localPath = destFile.absolutePath,
                    mimeType = if (mime.startsWith("video/")) mime else "video/mp4",
                    sizeBytes = bytes.size.toLong(),
                    base64Data = base64,
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun prepareFileAttachment(uri: Uri): Result<PendingAttachment> = withContext(Dispatchers.IO) {
        try {
            val mime = appContext.contentResolver.getType(uri) ?: "application/octet-stream"
            val rawName = queryDisplayName(uri) ?: "attachment_${System.currentTimeMillis()}"
            val fileName = sanitizeFilename(rawName)

            val bytes = appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: return@withContext Result.failure(IllegalArgumentException("Unable to read file"))

            if (bytes.size > MAX_RELAY_ATTACHMENT_BYTES) {
                return@withContext Result.failure(
                    IllegalArgumentException("File too large (${bytes.size / 1024} KB). Max 600 KB for relay.")
                )
            }

            val destFile = File(mediaDir, "sent_${System.currentTimeMillis()}_$fileName")
            destFile.writeBytes(bytes)
            val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)

            Result.success(
                PendingAttachment(
                    type = AttachmentType.FILE,
                    name = fileName,
                    localPath = destFile.absolutePath,
                    mimeType = mime,
                    sizeBytes = bytes.size.toLong(),
                    base64Data = base64,
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun createPixelSticker(
        label: String,
        pixelColors: List<Int>,
        gridSize: Int = 10,
    ): Result<MothSticker> = withContext(Dispatchers.IO) {
        val owner = currentUsername
        if (owner.isBlank()) return@withContext Result.failure(IllegalStateException("Not logged in"))
        try {
            val sizePx = 240
            val cellPx = sizePx / gridSize
            val bitmap = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            val paint = Paint().apply { isAntiAlias = false; style = Paint.Style.FILL }

            for (row in 0 until gridSize) {
                for (col in 0 until gridSize) {
                    val idx = row * gridSize + col
                    val argb = pixelColors.getOrElse(idx) { 0 }
                    if (argb != 0) {
                        paint.color = argb
                        canvas.drawRect(
                            (col * cellPx).toFloat(),
                            (row * cellPx).toFloat(),
                            ((col + 1) * cellPx).toFloat(),
                            ((row + 1) * cellPx).toFloat(),
                            paint,
                        )
                    }
                }
            }

            val id = "stk_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(4)}"
            val cleanLabel = label.trim().ifBlank { "pixel sticker" }.take(24)
            val file = File(mediaDir, "${id}.png")
            file.outputStream().use { out -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, out) }
            bitmap.recycle()

            val entity = MothStickerEntity(
                id = id,
                ownerUsername = owner,
                label = cleanLabel,
                imageLocalPath = file.absolutePath,
            )
            mothDao.upsertSticker(entity)
            val bytes = file.readBytes()
            ioScope.launch { syncStickerToCloud(entity, bytes) }
            Result.success(MothSticker(id = id, label = cleanLabel, imageLocalPath = file.absolutePath))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    fun resolveUriDisplayName(uri: Uri): String = queryDisplayName(uri) ?: "sticker"

    suspend fun createPhotoSticker(uri: Uri): Result<MothSticker> = withContext(Dispatchers.IO) {
        try {
            val original = decodeOrientedBitmap(appContext, uri, maxDim = 1200)
                ?: return@withContext Result.failure(IllegalArgumentException("Unable to read image"))

            val side = minOf(original.width, original.height)
            val xOff = (original.width - side) / 2
            val yOff = (original.height - side) / 2
            val cropped = Bitmap.createBitmap(original, xOff, yOff, side, side)
            if (cropped !== original) original.recycle()

            val rawName = queryDisplayName(uri) ?: "sticker"
            val cleanLabel = rawName.substringBeforeLast('.').take(24).ifBlank { "sticker" }
            try {
                createPhotoStickerBitmap(cropped, cleanLabel)
            } finally {
                if (!cropped.isRecycled) cropped.recycle()
            }
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun createPhotoStickerBitmap(bitmap: Bitmap, label: String): Result<MothSticker> = withContext(Dispatchers.IO) {
        val owner = currentUsername
        if (owner.isBlank()) return@withContext Result.failure(IllegalStateException("Not logged in"))
        try {
            val scaled = if (bitmap.width > 320 || bitmap.height > 320) {
                Bitmap.createScaledBitmap(bitmap, 320, 320, true)
            } else bitmap

            val outStream = ByteArrayOutputStream()
            var quality = 85
            scaled.compress(Bitmap.CompressFormat.PNG, 100, outStream)
            if (outStream.size() > 240 * 1024) {
                outStream.reset()
                scaled.compress(Bitmap.CompressFormat.JPEG, quality, outStream)
                while (outStream.size() > 240 * 1024 && quality > 35) {
                    outStream.reset()
                    quality -= 15
                    scaled.compress(Bitmap.CompressFormat.JPEG, quality, outStream)
                }
            }

            if (scaled !== bitmap) scaled.recycle()

            val cleanLabel = label.trim().take(24).ifBlank { "sticker" }
            val id = "stk_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(4)}"
            val file = File(mediaDir, "${id}.png")
            val bytes = outStream.toByteArray()
            file.writeBytes(bytes)

            val entity = MothStickerEntity(
                id = id,
                ownerUsername = owner,
                label = cleanLabel,
                imageLocalPath = file.absolutePath,
            )
            mothDao.upsertSticker(entity)
            ioScope.launch { syncStickerToCloud(entity, bytes) }
            Result.success(MothSticker(id = id, label = cleanLabel, imageLocalPath = file.absolutePath))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun favoriteStickerFromMessage(message: MothMessage): Result<MothSticker> = withContext(Dispatchers.IO) {
        val owner = currentUsername
        if (owner.isBlank()) return@withContext Result.failure(IllegalStateException("Not logged in"))
        if (message.attachmentType != AttachmentType.STICKER) {
            return@withContext Result.failure(IllegalArgumentException("Message is not a sticker"))
        }
        val path = message.attachmentLocalPath
            ?: return@withContext Result.failure(IllegalArgumentException("Sticker file unavailable"))
        val srcFile = File(path)
        if (!srcFile.exists()) {
            return@withContext Result.failure(IllegalArgumentException("Sticker file missing"))
        }
        try {
            val bytes = srcFile.readBytes()
            val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
            val existing = mothDao.getStickersOnce(owner).firstOrNull { stk ->
                val f = File(stk.imageLocalPath)
                f.exists() && MessageDigest.getInstance("SHA-256").digest(f.readBytes()).contentEquals(digest)
            }
            if (existing != null) {
                return@withContext Result.success(
                    MothSticker(id = existing.id, label = existing.label, imageLocalPath = existing.imageLocalPath)
                )
            }

            val rawLabel = message.attachmentName?.substringBeforeLast('.')?.trim().orEmpty()
            val cleanLabel = rawLabel.ifBlank { "${message.senderUsername}_stk" }.take(24)
            val id = "stk_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(4)}"
            val destFile = File(mediaDir, "${id}.png")
            destFile.writeBytes(bytes)

            val entity = MothStickerEntity(
                id = id,
                ownerUsername = owner,
                label = cleanLabel,
                imageLocalPath = destFile.absolutePath,
            )
            mothDao.upsertSticker(entity)
            ioScope.launch { syncStickerToCloud(entity, bytes) }
            Result.success(MothSticker(id = id, label = cleanLabel, imageLocalPath = destFile.absolutePath))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun saveMediaToDevice(
        localPath: String,
        attachmentType: AttachmentType?,
        mimeType: String?,
        fileName: String?,
    ): Result<String> = withContext(Dispatchers.IO) {
        val srcFile = File(localPath)
        if (!srcFile.exists()) {
            return@withContext Result.failure(IllegalArgumentException("Media file not found on device"))
        }
        val resolvedType = attachmentType ?: when {
            srcFile.name.endsWith(".mp4", true) || srcFile.name.endsWith(".mov", true) -> AttachmentType.VIDEO
            srcFile.name.endsWith(".m4a", true) || srcFile.name.endsWith(".mp3", true) || srcFile.name.endsWith(".wav", true) -> AttachmentType.VOICE
            else -> AttachmentType.PHOTO
        }
        val fallbackExt = when (resolvedType) {
            AttachmentType.VIDEO -> "mp4"
            AttachmentType.VOICE -> if (srcFile.name.endsWith(".wav", true)) "wav" else "m4a"
            AttachmentType.STICKER -> "png"
            AttachmentType.PHOTO -> "jpg"
            AttachmentType.FILE, AttachmentType.CALL -> "bin"
        }
        val safeName = sanitizeFilename(
            fileName?.takeIf { it.isNotBlank() } ?: "farlight_${System.currentTimeMillis()}.$fallbackExt"
        ).let { base ->
            if (base.contains('.')) base else "$base.$fallbackExt"
        }
        val resolvedMime = mimeType?.takeIf { it.isNotBlank() && it != "*/*" } ?: when (resolvedType) {
            AttachmentType.VIDEO -> "video/mp4"
            AttachmentType.VOICE -> if (srcFile.name.endsWith(".wav", true)) "audio/wav" else "audio/mp4"
            AttachmentType.STICKER -> "image/png"
            AttachmentType.PHOTO -> "image/jpeg"
            AttachmentType.FILE, AttachmentType.CALL -> "application/octet-stream"
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) {
            return@withContext Result.failure(SafExportRequiredException(safeName, resolvedMime))
        }

        try {
            val resolver = appContext.contentResolver
            val (collectionUri, relDir) = when (resolvedType) {
                AttachmentType.PHOTO, AttachmentType.STICKER ->
                    MediaStore.Images.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                        "${Environment.DIRECTORY_PICTURES}/Farlight"
                AttachmentType.VIDEO ->
                    MediaStore.Video.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                        "${Environment.DIRECTORY_MOVIES}/Farlight"
                AttachmentType.VOICE, AttachmentType.FILE, AttachmentType.CALL ->
                    MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY) to
                        "${Environment.DIRECTORY_DOWNLOADS}/Farlight"
            }
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, safeName)
                put(MediaStore.MediaColumns.MIME_TYPE, resolvedMime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, relDir)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val itemUri = resolver.insert(collectionUri, values)
                ?: return@withContext Result.failure(IllegalStateException("Unable to create media entry"))
            try {
                resolver.openOutputStream(itemUri)?.use { out ->
                    srcFile.inputStream().use { input -> input.copyTo(out) }
                } ?: throw IllegalStateException("Unable to write to storage")
                val doneValues = ContentValues().apply {
                    put(MediaStore.MediaColumns.IS_PENDING, 0)
                }
                resolver.update(itemUri, doneValues, null, null)
            } catch (e: Exception) {
                try { resolver.delete(itemUri, null, null) } catch (_: Exception) {}
                throw e
            }
            Result.success("saved to $relDir/$safeName")
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    suspend fun writeLocalFileToUri(localPath: String, destUri: Uri): Result<Unit> = withContext(Dispatchers.IO) {
        try {
            val src = File(localPath)
            if (!src.exists()) return@withContext Result.failure(IllegalArgumentException("Source file missing"))
            appContext.contentResolver.openOutputStream(destUri)?.use { out ->
                src.inputStream().use { input -> input.copyTo(out) }
            } ?: return@withContext Result.failure(IllegalStateException("Unable to open destination"))
            Result.success(Unit)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private suspend fun syncStickerToCloud(sticker: MothStickerEntity, bytes: ByteArray) {
        try {
            if (sticker.ownerUsername.isBlank()) return
            val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)
            db.collection("users")
                .document(sticker.ownerUsername)
                .collection("stickers")
                .document(sticker.id)
                .set(
                    mapOf(
                        "id" to sticker.id,
                        "label" to sticker.label,
                        "imageBase64" to base64,
                        "createdAt" to sticker.createdAt,
                    )
                )
                .await()
        } catch (_: Exception) {}
    }

    fun deleteSticker(id: String) {
        val owner = currentUsername
        ioScope.launch {
            val file = File(mediaDir, "${id}.png")
            if (file.exists()) file.delete()
            mothDao.deleteSticker(id)
            if (owner.isNotBlank()) {
                try {
                    db.collection("users")
                        .document(owner)
                        .collection("stickers")
                        .document(id)
                        .delete()
                        .await()
                } catch (_: Exception) {}
            }
        }
    }

    fun sendSticker(
        chatId: String,
        sticker: MothSticker,
        asViewOnce: Boolean = false,
        replyTo: MothMessage? = null,
    ) {
        ioScope.launch {
            val file = File(sticker.imageLocalPath)
            if (!file.exists()) return@launch
            val bytes = file.readBytes()
            if (bytes.size > MAX_RELAY_ATTACHMENT_BYTES) return@launch
            val copyFile = File(mediaDir, "sent_stk_${System.currentTimeMillis()}.png")
            copyFile.writeBytes(bytes)
            val base64 = Base64.encodeToString(bytes, Base64.NO_WRAP)

            val attachment = PendingAttachment(
                type = AttachmentType.STICKER,
                name = "${sanitizeFilename(sticker.label)}.png",
                localPath = copyFile.absolutePath,
                mimeType = "image/png",
                sizeBytes = bytes.size.toLong(),
                base64Data = base64,
            )
            sendMessage(
                chatId = chatId,
                text = "",
                type = if (asViewOnce) MessageType.VIEW_ONCE else MessageType.REGULAR,
                attachment = attachment,
                replyTo = replyTo,
            )
        }
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (idx >= 0) cursor.getString(idx) else null
                    } else null
                }
        } catch (_: Exception) {
            null
        }
    }

    // -------------------------------------------------------------------------
    // Messaging: Send, Reply, Forward, Edit, Delete, Pin, React
    // -------------------------------------------------------------------------

    fun sendMessage(
        chatId: String,
        text: String,
        type: MessageType = MessageType.REGULAR,
        attachment: PendingAttachment? = null,
        replyTo: MothMessage? = null,
        isForwarded: Boolean = false,
    ) {
        val rawTrimmed = text.trim()
        if (rawTrimmed.isBlank() && attachment == null) return
        if (currentUsername.isBlank()) return
        ensureBurnMonitorRunning()
        ioScope.launch {
            dispatchMessageInternal(
                chatId = chatId,
                rawTrimmed = rawTrimmed,
                type = type,
                attachment = attachment,
                replyTo = replyTo,
                isForwarded = isForwarded,
            )
        }
    }

    suspend fun sendReplyFromNotificationAwait(chatId: String, replyText: String) {
        val clean = replyText.trim()
        val owner = currentUsername
        if (clean.isBlank() || owner.isBlank()) return
        withContext(Dispatchers.IO) {
            crypto.initializeForUser(owner)
            dispatchMessageInternal(
                chatId = chatId,
                rawTrimmed = clean,
                type = MessageType.REGULAR,
                attachment = null,
                replyTo = null,
                isForwarded = false,
            )
            mothDao.markChatRead(chatId)
            val chatEntity = mothDao.getChat(chatId)
            if (chatEntity != null) {
                syncChatToCloud(chatEntity.copy(unreadCount = 0))
            }
            val other = chatEntity?.otherUsername?.lowercase() ?: chatId.substringAfter("::", chatId).lowercase()
            markIncomingMessagesAsRead(owner, chatId, other, chatEntity?.isGroup == true)
            flushPendingReceipts(owner)
        }
    }

    private suspend fun dispatchMessageInternal(
        chatId: String,
        rawTrimmed: String,
        type: MessageType,
        attachment: PendingAttachment?,
        replyTo: MothMessage?,
        isForwarded: Boolean,
    ) {
        val sender = currentUsername
        if (sender.isBlank()) return

        var effectiveText = rawTrimmed
        var effectiveType = type
        var leaveTrace = false

        if (effectiveType != MessageType.VIEW_ONCE && rawTrimmed.isNotEmpty()) {
            when {
                rawTrimmed.startsWith("!!!!") && rawTrimmed.endsWith("!!!!") && rawTrimmed.length > 8 -> {
                    val inner = rawTrimmed.substring(4, rawTrimmed.length - 4).trim()
                    if (inner.isNotEmpty()) {
                        effectiveText = inner
                        effectiveType = MessageType.DISAPPEARING
                        leaveTrace = true
                    }
                }
                rawTrimmed.startsWith("!!!") && rawTrimmed.endsWith("!!!") && rawTrimmed.length > 6 -> {
                    val inner = rawTrimmed.substring(3, rawTrimmed.length - 3).trim()
                    if (inner.isNotEmpty()) {
                        effectiveText = inner
                        effectiveType = MessageType.DISAPPEARING
                        leaveTrace = false
                    }
                }
            }
        }

        val now = System.currentTimeMillis()
        val timeStr = currentTimeLabel()
        val msgId = "msg_${now}_${UUID.randomUUID().toString().replace("-", "").take(6)}"

        updateMyTypingStatus(chatId, false)

        val replyPreview = replyTo?.let { formatReplyPreview(it) }

        try {
            val chatEntity = mothDao.getChat(chatId)
            val otherUser = chatEntity?.otherUsername
                ?: conversations.firstOrNull { it.id == chatId }?.name?.lowercase()
                ?: chatId.substringAfter("::", "")
            if (otherUser.isBlank()) return
            val isGroup = chatEntity?.isGroup == true
            val isSupport = otherUser == "support"

            val msgEntity = MothMessageEntity(
                localId = localMsgIdFor(sender, msgId),
                id = msgId,
                ownerUsername = sender,
                chatId = chatId,
                senderUsername = sender,
                text = effectiveText,
                type = effectiveType.name,
                viewOnceStatus = ViewOnceStatus.UNOPENED.name,
                embersRemaining = 10,
                leaveTrace = leaveTrace,
                burnStartAt = if (effectiveType == MessageType.DISAPPEARING) now else 0L,
                time = timeStr,
                timestamp = now,
                attachmentType = attachment?.type?.name,
                attachmentName = attachment?.name,
                attachmentLocalPath = attachment?.localPath,
                attachmentMimeType = attachment?.mimeType,
                attachmentSizeBytes = attachment?.sizeBytes ?: 0L,
                audioDurationSec = attachment?.audioDurationSec ?: 0,
                replyToId = replyTo?.id,
                replyToSender = replyTo?.senderUsername?.ifBlank { if (replyTo.isMine) sender else otherUser },
                replyToPreview = replyPreview,
                isForwarded = isForwarded,
                status = if (isSupport) MessageStatus.READ.name else MessageStatus.SENDING.name,
                sentAt = now,
                deliveredAt = if (isSupport) now else 0L,
                readAt = if (isSupport) now else 0L,
            )
            mothDao.upsertMessage(msgEntity)

            val preview = buildPreviewText(
                text = effectiveText,
                type = effectiveType,
                attachmentType = attachment?.type?.name,
                attachmentName = attachment?.name,
            )
            val updatedChat = (chatEntity ?: MothChatEntity(
                id = chatId,
                ownerUsername = sender,
                otherUsername = otherUser,
                preview = preview,
                time = timeStr,
                avatarColorArgb = avatarColorForUsername(otherUser).toArgb().toLong(),
                unreadCount = 0,
                isLit = true,
                updatedAt = now,
            )).copy(
                preview = preview,
                time = timeStr,
                isDisappearing = effectiveType == MessageType.DISAPPEARING,
                isViewOnce = effectiveType == MessageType.VIEW_ONCE,
                updatedAt = now,
            )
            mothDao.upsertChat(updatedChat)
            syncChatToCloud(updatedChat)

            val isVideoUpload = attachment?.type == AttachmentType.VIDEO && otherUser != "support"
            if (isVideoUpload) {
                mainHandler.post { videoUploadProgressMap[msgId] = 0.02f }
            }

            try {
                if (otherUser == "support") {
                    triggerSupportReply(sender, chatId, attachment != null)
                } else if (isGroup) {
                    val groupId = chatId.substringAfter("::")
                    val members = jsonArrayToList(chatEntity?.membersJson ?: "[]").filter { it != sender }
                    val groupKey = getOrFetchGroupKey(groupId, members + sender)
                    val memberTotal = members.size.coerceAtLeast(1)
                    for ((mIdx, member) in members.withIndex()) {
                        val relayDocId = "${msgId}_${member}"
                        val payload = buildRelayPayload(
                            msgId = msgId,
                            sender = sender,
                            recipient = member,
                            groupId = groupId,
                            text = effectiveText,
                            type = effectiveType,
                            leaveTrace = leaveTrace,
                            timeStr = timeStr,
                            timestamp = now,
                            attachment = attachment,
                            replyToId = msgEntity.replyToId,
                            replyToSender = msgEntity.replyToSender,
                            replyToPreview = msgEntity.replyToPreview,
                            isForwarded = isForwarded,
                            groupKey = groupKey,
                            blobId = "${msgId}_${member}",
                            onUploadProgress = { p ->
                                if (isVideoUpload) {
                                    val totalFrac = ((mIdx + p.coerceIn(0f, 1f)) / memberTotal.toFloat()).coerceIn(0.02f, 0.99f)
                                    mainHandler.post {
                                        if (videoUploadProgressMap.containsKey(msgId)) {
                                            videoUploadProgressMap[msgId] = totalFrac
                                        }
                                    }
                                }
                            },
                        )
                        db.collection("relay_messages").document(relayDocId).set(payload).await()
                        triggerExternalPushRelayAsync(
                            appContext,
                            JSONObject().apply {
                                put("kind", "MESSAGE")
                                put("docId", relayDocId)
                                put("recipient", member)
                                put("sender", sender)
                                put("groupId", groupId)
                            },
                        )
                    }
                    mothDao.updateMessageStatus(msgEntity.localId, MessageStatus.SENT.name, sentAt = System.currentTimeMillis())
                } else {
                    val payload = buildRelayPayload(
                        msgId = msgId,
                        sender = sender,
                        recipient = otherUser,
                        groupId = null,
                        text = effectiveText,
                        type = effectiveType,
                        leaveTrace = leaveTrace,
                        timeStr = timeStr,
                        timestamp = now,
                        attachment = attachment,
                        replyToId = msgEntity.replyToId,
                        replyToSender = msgEntity.replyToSender,
                        replyToPreview = msgEntity.replyToPreview,
                        isForwarded = isForwarded,
                        groupKey = null,
                        blobId = "${msgId}_${otherUser}",
                        onUploadProgress = { p ->
                            if (isVideoUpload) {
                                val clamped = p.coerceIn(0.02f, 0.99f)
                                mainHandler.post {
                                    if (videoUploadProgressMap.containsKey(msgId)) {
                                        videoUploadProgressMap[msgId] = clamped
                                    }
                                }
                            }
                        },
                    )
                    db.collection("relay_messages").document(msgId).set(payload).await()
                    triggerExternalPushRelayAsync(
                        appContext,
                        JSONObject().apply {
                            put("kind", "MESSAGE")
                            put("docId", msgId)
                            put("recipient", otherUser)
                            put("sender", sender)
                        },
                    )
                    mothDao.updateMessageStatus(msgEntity.localId, MessageStatus.SENT.name, sentAt = System.currentTimeMillis())
                }
                flushPendingReceipts(sender)
            } finally {
                if (isVideoUpload) {
                    mainHandler.post { videoUploadProgressMap.remove(msgId) }
                }
            }
        } catch (_: Exception) {}
    }

    private suspend fun uploadRelayAttachmentChunks(
        blobId: String,
        file: File,
        recipient: String,
        canEncrypt1to1: Boolean,
        groupKey: ByteArray?,
        onProgress: (Float) -> Unit = {},
    ): Int {
        val totalLen = file.length()
        if (totalLen <= 0L) return 0
        val chunksRef = db.collection("relay_media").document(blobId).collection("chunks")
        val chunkCount = ((totalLen + CHUNK_RELAY_BYTES - 1) / CHUNK_RELAY_BYTES).toInt()
        val encrypted = groupKey != null || canEncrypt1to1
        val completedChunks = AtomicInteger(0)

        withContext(Dispatchers.IO) {
            file.inputStream().buffered().use { input ->
                val buffer = ByteArray(CHUNK_RELAY_BYTES)
                var idx = 0
                val batch = mutableListOf<Pair<Int, ByteArray>>()
                while (idx < chunkCount) {
                    var readTotal = 0
                    while (readTotal < CHUNK_RELAY_BYTES) {
                        val n = input.read(buffer, readTotal, CHUNK_RELAY_BYTES - readTotal)
                        if (n <= 0) break
                        readTotal += n
                    }
                    if (readTotal <= 0) break
                    batch += idx to buffer.copyOf(readTotal)
                    idx++
                    if (batch.size >= 4 || idx == chunkCount) {
                        val toSend = batch.toList()
                        batch.clear()
                        coroutineScope {
                            toSend.map { (chunkIdx, rawBytes) ->
                                async(Dispatchers.IO) {
                                    val encoded = when {
                                        groupKey != null -> Base64.encodeToString(
                                            crypto.encryptWithGroupKey(groupKey, rawBytes),
                                            Base64.NO_WRAP,
                                        )
                                        canEncrypt1to1 -> Base64.encodeToString(
                                            crypto.encrypt(recipient, rawBytes),
                                            Base64.NO_WRAP,
                                        )
                                        else -> Base64.encodeToString(rawBytes, Base64.NO_WRAP)
                                    }
                                    chunksRef.document(chunkIdx.toString()).set(
                                        hashMapOf(
                                            "index" to chunkIdx,
                                            "data" to encoded,
                                            "encrypted" to encrypted,
                                            "createdAt" to FieldValue.serverTimestamp(),
                                        )
                                    ).await()
                                    val done = completedChunks.incrementAndGet()
                                    onProgress((done.toFloat() / chunkCount.toFloat()).coerceIn(0f, 1f))
                                }
                            }.awaitAll()
                        }
                    }
                }
            }
        }
        return chunkCount
    }

    private suspend fun buildRelayPayload(
        msgId: String,
        sender: String,
        recipient: String,
        groupId: String?,
        text: String,
        type: MessageType,
        leaveTrace: Boolean,
        timeStr: String,
        timestamp: Long,
        attachment: PendingAttachment?,
        replyToId: String?,
        replyToSender: String?,
        replyToPreview: String?,
        isForwarded: Boolean,
        groupKey: ByteArray?,
        blobId: String,
        onUploadProgress: (Float) -> Unit = {},
    ): HashMap<String, Any> {
        val payload = hashMapOf<String, Any>(
            "relayKind" to "MESSAGE",
            "id" to msgId,
            "senderUsername" to sender,
            "recipientUsername" to recipient,
            "fcmTopic" to fcmTopicForUser(recipient),
            "senderPublicKey" to crypto.getPublicKeyBase64(),
            "type" to type.name,
            "leaveTrace" to leaveTrace,
            "time" to timeStr,
            "timestamp" to timestamp,
            "isForwarded" to isForwarded,
            "createdAt" to FieldValue.serverTimestamp(),
        )
        if (groupId != null) payload["groupId"] = groupId
        if (!replyToId.isNullOrBlank()) payload["replyToId"] = replyToId
        if (!replyToSender.isNullOrBlank()) payload["replyToSender"] = replyToSender
        if (!replyToPreview.isNullOrBlank()) payload["replyToPreview"] = replyToPreview
        val cachedRecipientToken = resolveRecipientFcmToken(recipient)
        if (!cachedRecipientToken.isNullOrBlank()) {
            payload["recipientFcmToken"] = cachedRecipientToken
        }

        val canEncrypt1to1 = groupId == null && ensurePeerPublicKey(recipient)
        if (groupKey != null) {
            payload["e2ee"] = true
            val c = crypto.encryptWithGroupKey(groupKey, text.toByteArray(Charsets.UTF_8))
            payload["ciphertext"] = Base64.encodeToString(c, Base64.NO_WRAP)
        } else if (canEncrypt1to1) {
            payload["e2ee"] = true
            val c = crypto.encrypt(recipient, text.toByteArray(Charsets.UTF_8))
            payload["ciphertext"] = Base64.encodeToString(c, Base64.NO_WRAP)
        } else {
            payload["e2ee"] = false
            payload["text"] = text
        }

        if (attachment != null) {
            payload["attachmentType"] = attachment.type.name
            payload["attachmentName"] = attachment.name
            payload["attachmentMimeType"] = attachment.mimeType
            payload["attachmentSizeBytes"] = attachment.sizeBytes
            payload["audioDurationSec"] = attachment.audioDurationSec
            val attFile = File(attachment.localPath)
            val useChunked = attFile.exists() && attFile.length() > INLINE_RELAY_THRESHOLD_BYTES
            if (useChunked) {
                val chunks = uploadRelayAttachmentChunks(
                    blobId = blobId,
                    file = attFile,
                    recipient = recipient,
                    canEncrypt1to1 = canEncrypt1to1,
                    groupKey = groupKey,
                    onProgress = onUploadProgress,
                )
                payload["attachmentBlobId"] = blobId
                payload["attachmentChunkCount"] = chunks
                payload["attachmentBlobEncrypted"] = (groupKey != null || canEncrypt1to1)
            } else {
                onUploadProgress(0.4f)
                val b64 = attachment.base64Data ?: if (attFile.exists()) {
                    Base64.encodeToString(attFile.readBytes(), Base64.NO_WRAP)
                } else null
                if (!b64.isNullOrBlank()) {
                    val raw = Base64.decode(b64, Base64.NO_WRAP)
                    if (groupKey != null) {
                        val enc = crypto.encryptWithGroupKey(groupKey, raw)
                        payload["attachmentCiphertext"] = Base64.encodeToString(enc, Base64.NO_WRAP)
                    } else if (canEncrypt1to1) {
                        val enc = crypto.encrypt(recipient, raw)
                        payload["attachmentCiphertext"] = Base64.encodeToString(enc, Base64.NO_WRAP)
                    } else {
                        payload["attachmentBase64"] = b64
                    }
                }
                onUploadProgress(0.85f)
            }
        }
        return payload
    }

    fun forwardMessage(message: MothMessage, targetConversation: MothConversation) {
        ioScope.launch {
            var pending: PendingAttachment? = null
            if (message.attachmentType != null && !message.attachmentLocalPath.isNullOrBlank()) {
                val srcFile = File(message.attachmentLocalPath)
                if (srcFile.exists() && srcFile.length() <= MAX_VIDEO_SIZE_BYTES) {
                    val copyFile = File(mediaDir, "sent_fwd_${System.currentTimeMillis()}_${sanitizeFilename(message.attachmentName ?: "att")}")
                    srcFile.copyTo(copyFile, overwrite = true)
                    val inlineB64 = if (copyFile.length() <= INLINE_RELAY_THRESHOLD_BYTES) {
                        Base64.encodeToString(copyFile.readBytes(), Base64.NO_WRAP)
                    } else null
                    pending = PendingAttachment(
                        type = message.attachmentType,
                        name = message.attachmentName ?: "attachment",
                        localPath = copyFile.absolutePath,
                        mimeType = message.attachmentMimeType ?: "*/*",
                        sizeBytes = copyFile.length(),
                        base64Data = inlineB64,
                        audioDurationSec = message.audioDurationSec,
                    )
                }
            }
            sendMessage(
                chatId = targetConversation.id,
                text = message.text,
                type = MessageType.REGULAR,
                attachment = pending,
                isForwarded = true,
            )
        }
    }

    fun editMessage(chatId: String, messageId: String, newText: String) {
        val clean = newText.trim()
        val owner = currentUsername
        if (clean.isBlank() || owner.isBlank()) return
        ioScope.launch {
            val localId = localMsgIdFor(owner, messageId)
            val msg = mothDao.getMessage(localId) ?: return@launch
            if (!msg.senderUsername.equals(owner, ignoreCase = true) || msg.isDeleted) return@launch

            mothDao.updateMessageEdited(localId, clean)
            val chat = mothDao.getChat(chatId) ?: return@launch
            val recipients = if (chat.isGroup) {
                jsonArrayToList(chat.membersJson).filter { it != owner }
            } else if (chat.otherUsername != "support") {
                listOf(chat.otherUsername)
            } else emptyList()

            val groupId = if (chat.isGroup) chat.id.substringAfter("::") else null
            val groupKey = if (groupId != null) getOrFetchGroupKey(groupId, recipients + owner) else null
            for (recipient in recipients) {
                val docId = "edit_${messageId}_${recipient}_${System.currentTimeMillis()}"
                val payload = hashMapOf<String, Any>(
                    "relayKind" to "EDIT",
                    "targetMsgId" to messageId,
                    "senderUsername" to owner,
                    "recipientUsername" to recipient,
                    "senderPublicKey" to crypto.getPublicKeyBase64(),
                )
                if (groupId != null) payload["groupId"] = groupId
                if (groupKey != null) {
                    payload["e2ee"] = true
                    payload["ciphertext"] = Base64.encodeToString(crypto.encryptWithGroupKey(groupKey, clean.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
                } else if (ensurePeerPublicKey(recipient)) {
                    payload["e2ee"] = true
                    payload["ciphertext"] = Base64.encodeToString(crypto.encrypt(recipient, clean.toByteArray(Charsets.UTF_8)), Base64.NO_WRAP)
                } else {
                    payload["e2ee"] = false
                    payload["text"] = clean
                }
                try { db.collection("relay_messages").document(docId).set(payload).await() } catch (_: Exception) {}
            }
        }
    }

    fun deleteMessageForMe(chatId: String, messageId: String) {
        val owner = currentUsername
        if (owner.isBlank()) return
        ioScope.launch {
            val localId = localMsgIdFor(owner, messageId)
            val msg = mothDao.getMessage(localId)
            if (!msg?.attachmentLocalPath.isNullOrBlank()) {
                try {
                    val f = File(msg!!.attachmentLocalPath!!)
                    if (f.exists() && f.absolutePath.startsWith(mediaDir.absolutePath)) f.delete()
                } catch (_: Exception) {}
            }
            mothDao.deleteMessage(localId)
        }
    }

    fun deleteMessageForEveryone(chatId: String, messageId: String) {
        val owner = currentUsername
        if (owner.isBlank()) return
        ioScope.launch {
            val localId = localMsgIdFor(owner, messageId)
            val msg = mothDao.getMessage(localId) ?: return@launch
            if (!msg.senderUsername.equals(owner, ignoreCase = true)) return@launch

            if (!msg.attachmentLocalPath.isNullOrBlank()) {
                try {
                    val f = File(msg.attachmentLocalPath)
                    if (f.exists() && f.absolutePath.startsWith(mediaDir.absolutePath)) f.delete()
                } catch (_: Exception) {}
            }
            mothDao.markMessageDeleted(localId)

            val chat = mothDao.getChat(chatId) ?: return@launch
            val groupId = if (chat.isGroup) chat.id.substringAfter("::") else null
            val recipients = if (chat.isGroup) {
                jsonArrayToList(chat.membersJson).filter { it != owner }
            } else if (chat.otherUsername != "support") {
                listOf(chat.otherUsername)
            } else emptyList()

            for (recipient in recipients) {
                val docId = "rev_${messageId}_${recipient}_${System.currentTimeMillis()}"
                val payload = hashMapOf<String, Any>(
                    "relayKind" to "REVOKE",
                    "targetMsgId" to messageId,
                    "senderUsername" to owner,
                    "recipientUsername" to recipient,
                )
                if (groupId != null) payload["groupId"] = groupId
                try { db.collection("relay_messages").document(docId).set(payload).await() } catch (_: Exception) {}
            }
        }
    }

    fun togglePinMessage(chatId: String, messageId: String) {
        val owner = currentUsername
        if (owner.isBlank()) return
        ioScope.launch {
            val localId = localMsgIdFor(owner, messageId)
            val msg = mothDao.getMessage(localId) ?: return@launch
            if (msg.isDeleted) return@launch
            val newPinned = !msg.isPinned
            mothDao.updateMessagePinned(localId, newPinned)

            val chat = mothDao.getChat(chatId) ?: return@launch
            val groupId = if (chat.isGroup) chat.id.substringAfter("::") else null
            val recipients = if (chat.isGroup) {
                jsonArrayToList(chat.membersJson).filter { it != owner }
            } else if (chat.otherUsername != "support") {
                listOf(chat.otherUsername)
            } else emptyList()

            for (recipient in recipients) {
                val docId = "pin_${messageId}_${recipient}_${System.currentTimeMillis()}"
                val payload = hashMapOf<String, Any>(
                    "relayKind" to "PIN",
                    "targetMsgId" to messageId,
                    "senderUsername" to owner,
                    "recipientUsername" to recipient,
                    "pinned" to newPinned,
                )
                if (groupId != null) payload["groupId"] = groupId
                try { db.collection("relay_messages").document(docId).set(payload).await() } catch (_: Exception) {}
            }
        }
    }

    fun toggleStarMessage(chatId: String, messageId: String) {
        val owner = currentUsername
        if (owner.isBlank()) return
        ioScope.launch {
            val localId = localMsgIdFor(owner, messageId)
            val msg = mothDao.getMessage(localId) ?: return@launch
            if (msg.isDeleted) return@launch
            mothDao.updateMessageStarred(localId, !msg.isStarred)
        }
    }

    fun setMessagesStarred(chatId: String, messageIds: Collection<String>, starred: Boolean) {
        val owner = currentUsername
        if (owner.isBlank() || messageIds.isEmpty()) return
        ioScope.launch {
            for (msgId in messageIds) {
                val localId = localMsgIdFor(owner, msgId)
                val msg = mothDao.getMessage(localId) ?: continue
                if (!msg.isDeleted) {
                    mothDao.updateMessageStarred(localId, starred)
                }
            }
        }
    }

    fun markVoiceNoteListened(chatId: String, message: MothMessage) {
        val owner = currentUsername
        if (owner.isBlank() || message.attachmentType != AttachmentType.VOICE || message.isMine) return
        if (message.listenedAt > 0L) return
        val now = System.currentTimeMillis()
        ioScope.launch {
            val localId = localMsgIdFor(owner, message.id)
            val existing = mothDao.getMessage(localId) ?: return@launch
            if (existing.listenedAt > 0L) return@launch
            mothDao.updateMessageListened(localId, now)

            val sender = message.senderUsername.trim().lowercase()
            if (!disableReadReceipts && sender.isNotBlank() && sender != "support" && sender != owner) {
                sendVoiceListenedRelay(owner, sender, message.id, now)
            }
        }
    }

    fun togglePinChat(chatId: String) {
        val owner = currentUsername
        if (owner.isBlank()) return
        ioScope.launch {
            val chat = mothDao.getChat(chatId) ?: return@launch
            val nextPinned = !chat.isPinned
            mothDao.updateChatPinned(chatId, nextPinned)
            syncChatToCloud(chat.copy(isPinned = nextPinned))
        }
    }

    fun toggleMuteChat(chatId: String) {
        val owner = currentUsername
        if (owner.isBlank()) return
        ioScope.launch {
            val chat = mothDao.getChat(chatId) ?: return@launch
            val nextMuted = !chat.isMuted
            mothDao.updateChatMuted(chatId, nextMuted)
            syncChatToCloud(chat.copy(isMuted = nextMuted))
        }
    }

    fun deleteChatConversation(chatId: String) {
        val owner = currentUsername
        if (owner.isBlank()) return
        ioScope.launch {
            val chat = mothDao.getChat(chatId)
            val messages = mothDao.getMessagesByChatOnce(owner, chatId)
            for (m in messages) {
                val path = m.attachmentLocalPath
                if (!path.isNullOrBlank()) {
                    try {
                        val f = File(path)
                        if (f.exists() && f.absolutePath.startsWith(mediaDir.absolutePath)) f.delete()
                    } catch (_: Exception) {}
                }
            }
            mothDao.deleteMessagesByChat(owner, chatId)
            mothDao.deleteChat(chatId)
            if (activeChatId == chatId) {
                volatileActiveChatId = null
                withContext(Dispatchers.Main) { activeChatId = null }
            }
            if (chat != null) {
                val docKey = if (chat.isGroup) chat.id.substringAfter("::") else chat.otherUsername
                try {
                    db.collection("users").document(owner).collection("chats").document(docKey).delete().await()
                } catch (_: Exception) {}
            }
        }
    }

    fun reactToMessage(chatId: String, messageId: String, emoji: String) {
        val owner = currentUsername
        if (owner.isBlank()) return
        ioScope.launch {
            val localId = localMsgIdFor(owner, messageId)
            val msg = mothDao.getMessage(localId) ?: return@launch
            val map = parseReactionsJson(msg.reactionsJson).toMutableMap()
            val list = map[emoji]?.toMutableList() ?: mutableListOf()
            val added: Boolean
            if (list.contains(owner)) {
                list.remove(owner)
                added = false
                if (list.isEmpty()) map.remove(emoji) else map[emoji] = list
            } else {
                list.add(owner)
                added = true
                map[emoji] = list
            }
            val (count, hasMine) = computeReactionSummary(map, owner)
            mothDao.updateReactions(localId, count, hasMine, serializeReactionsJson(map))

            val chat = mothDao.getChat(chatId) ?: return@launch
            val groupId = if (chat.isGroup) chat.id.substringAfter("::") else null
            val recipients = if (chat.isGroup) {
                jsonArrayToList(chat.membersJson).filter { it != owner }
            } else if (chat.otherUsername != "support") {
                listOf(chat.otherUsername)
            } else emptyList()

            for (recipient in recipients) {
                val docId = "rx_${messageId}_${recipient}_${System.currentTimeMillis()}"
                val payload = hashMapOf<String, Any>(
                    "relayKind" to "REACTION",
                    "targetMsgId" to messageId,
                    "senderUsername" to owner,
                    "recipientUsername" to recipient,
                    "emoji" to emoji,
                    "add" to added,
                )
                if (groupId != null) payload["groupId"] = groupId
                try { db.collection("relay_messages").document(docId).set(payload).await() } catch (_: Exception) {}
            }
        }
    }

    fun toggleReaction(chatId: String, messageId: String) {
        reactToMessage(chatId, messageId, "🔥")
    }

    private fun triggerSupportReply(ownerUsername: String, chatId: String, hadAttachment: Boolean) {
        scope.launch {
            delay(850)
            isContactTyping = true
            delay(1300)
            isContactTyping = false

            val replyText = if (hadAttachment) {
                "attachment received and sealed locally on your lantern."
            } else {
                listOf(
                    "your transmission is received and stored locally.",
                    "lantern signal is stable across the network.",
                    "all channels are E2EE sealed with on-device history.",
                    "let us know if you need assistance with your wicks or cipher."
                ).random()
            }

            val now = System.currentTimeMillis()
            val timeStr = currentTimeLabel()
            val replyId = "reply_${now}_${UUID.randomUUID().toString().replace("-", "").take(6)}"

            withContext(Dispatchers.IO) {
                mothDao.upsertMessage(
                    MothMessageEntity(
                        localId = localMsgIdFor(ownerUsername, replyId),
                        id = replyId,
                        ownerUsername = ownerUsername,
                        chatId = chatId,
                        senderUsername = "support",
                        text = replyText,
                        type = MessageType.REGULAR.name,
                        time = timeStr,
                        timestamp = now,
                        status = MessageStatus.READ.name,
                        sentAt = now,
                        deliveredAt = now,
                        readAt = now,
                    )
                )
                mothDao.getChat(chatId)?.let { existingChat ->
                    mothDao.upsertChat(existingChat.copy(preview = replyText, time = timeStr, updatedAt = now))
                }
            }
        }
    }

    private suspend fun burnLocalViewOnceAndCleanup(owner: String, messageId: String) {
        val localId = localMsgIdFor(owner, messageId)
        val msg = mothDao.getMessage(localId) ?: return
        if (!msg.attachmentLocalPath.isNullOrBlank()) {
            try {
                val file = File(msg.attachmentLocalPath)
                if (file.exists() && file.absolutePath.startsWith(mediaDir.absolutePath)) file.delete()
            } catch (_: Exception) {}
        }
        mothDao.burnViewOnceMessage(localId)
        val chat = mothDao.getChat(msg.chatId)
        val latest = mothDao.getLatestMessage(owner, msg.chatId)
        if (chat != null && latest?.localId == localId) {
            val updatedChat = chat.copy(preview = "view once opened", isViewOnce = false)
            mothDao.upsertChat(updatedChat)
            syncChatToCloud(updatedChat)
        }
    }

    fun markViewOnceOpenedAndBurn(chatId: String, messageId: String) {
        val owner = currentUsername
        if (owner.isBlank()) return
        ioScope.launch {
            val localId = localMsgIdFor(owner, messageId)
            val msg = mothDao.getMessage(localId) ?: return@launch
            if (msg.senderUsername.equals(owner, ignoreCase = true)) return@launch
            burnLocalViewOnceAndCleanup(owner, messageId)

            val chat = mothDao.getChat(chatId) ?: return@launch
            val groupId = if (chat.isGroup) chat.id.substringAfter("::") else null
            val recipients = if (chat.isGroup) {
                jsonArrayToList(chat.membersJson).filter { !it.equals(owner, ignoreCase = true) }
            } else if (chat.otherUsername != "support") {
                listOf(chat.otherUsername)
            } else emptyList()

            for (recipient in recipients) {
                val docId = "vo_${messageId}_${recipient}_${System.currentTimeMillis()}"
                val payload = hashMapOf<String, Any>(
                    "relayKind" to "VIEW_ONCE_OPENED",
                    "targetMsgId" to messageId,
                    "senderUsername" to owner,
                    "recipientUsername" to recipient,
                )
                if (groupId != null) payload["groupId"] = groupId
                try { db.collection("relay_messages").document(docId).set(payload).await() } catch (_: Exception) {}
            }
        }
    }

    // -------------------------------------------------------------------------
    // Direct Chats & Group Conversations
    // -------------------------------------------------------------------------

    fun createNewChat(
        name: String,
        initialMessage: String,
        onError: (String) -> Unit,
        onSuccess: () -> Unit = {}
    ) {
        val owner = currentUsername
        val cleanName = name.trim().removePrefix("@").lowercase()
        if (owner.isBlank()) {
            onError("Not logged in"); return
        }
        if (cleanName.isBlank()) {
            onError("Please enter a username"); return
        }
        if (cleanName == owner) {
            onError("You cannot chat with yourself"); return
        }

        scope.launch {
            try {
                var remoteColor = avatarColorForUsername(cleanName).toArgb().toLong()
                var savedAvatarPath: String? = null
                if (cleanName != "support") {
                    val userDoc = withContext(Dispatchers.IO) {
                        db.collection("users").document(cleanName).get().await()
                    }
                    if (!userDoc.exists()) {
                        onError("User '@$cleanName' does not exist")
                        return@launch
                    }
                    withContext(Dispatchers.IO) {
                        userDoc.getString("e2eePublicKey")?.let { crypto.cachePeerPublicKey(cleanName, it) }
                        userDoc.getLong("avatarColorArgb")?.let { remoteColor = it }
                        val remoteAvatarBase64 = userDoc.getString("avatarBase64")
                        if (!remoteAvatarBase64.isNullOrBlank()) {
                            val file = File(mediaDir, "contact_avatar_${cleanName}.jpg")
                            file.writeBytes(Base64.decode(remoteAvatarBase64, Base64.NO_WRAP))
                            savedAvatarPath = file.absolutePath
                        }
                    }
                }

                val chatId = chatIdFor(owner, cleanName)
                val now = System.currentTimeMillis()
                val timeStr = currentTimeLabel()

                withContext(Dispatchers.IO) {
                    val existing = mothDao.getChat(chatId)
                    val newChat = MothChatEntity(
                        id = chatId,
                        ownerUsername = owner,
                        otherUsername = cleanName,
                        preview = initialMessage.trim().ifBlank { if (activeAppTheme == AppThemeOption.FLOWER_BLOOM) "flower planted" else "lantern lit" },
                        time = timeStr,
                        avatarColorArgb = remoteColor,
                        avatarLocalPath = savedAvatarPath ?: existing?.avatarLocalPath,
                        unreadCount = 0,
                        isLit = true,
                        updatedAt = now,
                    )
                    mothDao.upsertChat(newChat)
                    syncChatToCloud(newChat)
                }

                openConversation(chatId)
                if (initialMessage.isNotBlank()) {
                    sendMessage(chatId, initialMessage.trim())
                }
                onSuccess()
            } catch (e: Exception) {
                onError(e.localizedMessage ?: "Unable to verify user. Check your connection.")
            }
        }
    }

    fun createGroupChat(
        groupName: String,
        groupIcon: String,
        memberHandles: List<String>,
        onError: (String) -> Unit,
        onSuccess: (String) -> Unit = {},
    ) {
        val owner = currentUsername
        val cleanTitle = groupName.trim()
        if (owner.isBlank()) { onError("Not logged in"); return }
        if (cleanTitle.length < 2) { onError("Group name must be at least 2 characters"); return }

        scope.launch {
            try {
                val requested = memberHandles.map { it.trim().lowercase() }
                    .filter { it.isNotBlank() && it != owner && it != "support" }
                    .distinct()
                val verifiedMembers = mutableListOf(owner)
                for (handle in requested) {
                    val doc = withContext(Dispatchers.IO) { db.collection("users").document(handle).get().await() }
                    if (!doc.exists()) {
                        onError("User '$handle' does not exist")
                        return@launch
                    }
                    doc.getString("e2eePublicKey")?.let { crypto.cachePeerPublicKey(handle, it) }
                    verifiedMembers.add(handle)
                }

                val groupId = "grp_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(4)}"
                val now = System.currentTimeMillis()
                val timeStr = currentTimeLabel()
                val colorArgb = avatarColorForUsername(cleanTitle).toArgb().toLong()
                val admins = listOf(owner)
                val adminsJson = listToJsonArray(admins)
                val membersJson = listToJsonArray(verifiedMembers)
                val icon = groupIcon.ifBlank { "🏮" }

                withContext(Dispatchers.IO) {
                    db.collection("groups").document(groupId).set(
                        mapOf(
                            "id" to groupId,
                            "name" to cleanTitle,
                            "icon" to icon,
                            "colorArgb" to colorArgb,
                            "admins" to admins,
                            "members" to verifiedMembers,
                            "updatedAt" to now,
                        )
                    ).await()

                    val gk = crypto.generateGroupKey()
                    groupKeysCache[groupId] = gk
                    distributeGroupKey(groupId, gk, verifiedMembers)

                    for (member in verifiedMembers) {
                        val memberChat = MothChatEntity(
                            id = chatIdFor(member, groupId),
                            ownerUsername = member,
                            otherUsername = cleanTitle,
                            preview = "group lantern lit",
                            time = timeStr,
                            avatarColorArgb = colorArgb,
                            isLit = true,
                            updatedAt = now,
                            isGroup = true,
                            groupIcon = icon,
                            adminsJson = adminsJson,
                            membersJson = membersJson,
                        )
                        if (member == owner) {
                            mothDao.upsertChat(memberChat)
                        }
                        // Store under doc key groupId in cloud chats subcollection
                        db.collection("users").document(member).collection("chats").document(groupId)
                            .set(
                                mapOf(
                                    "id" to chatIdFor(member, groupId),
                                    "ownerUsername" to member,
                                    "otherUsername" to cleanTitle,
                                    "groupId" to groupId,
                                    "preview" to "group lantern lit",
                                    "time" to timeStr,
                                    "avatarColorArgb" to colorArgb,
                                    "unreadCount" to if (member == owner) 0 else 1,
                                    "isLit" to true,
                                    "isGroup" to true,
                                    "groupIcon" to icon,
                                    "adminsJson" to adminsJson,
                                    "membersJson" to membersJson,
                                    "updatedAt" to now,
                                )
                            ).await()
                    }
                }

                // Patch local chat row to preserve groupId cleanly inside id (`owner::grp_...`) while display name uses otherUsername
                val myChatId = chatIdFor(owner, groupId)
                // Re-read carefully: `chatId` ends with `::grp_xxx`, while `otherUsername` stores `cleanTitle`!
                // Note: In `sendMessage`/`relay`, extract `groupId` from `chatId.substringAfter("::")`!
                openConversation(myChatId)
                onSuccess(myChatId)
            } catch (e: Exception) {
                onError(e.localizedMessage ?: "Failed to create group")
            }
        }
    }

    private suspend fun ensureLocalGroupChatFromCloud(owner: String, groupId: String) {
        val chatId = chatIdFor(owner, groupId)
        if (mothDao.getChat(chatId) != null) return
        try {
            val doc = db.collection("groups").document(groupId).get().await()
            if (!doc.exists()) return
            val name = doc.getString("name") ?: "group"
            val icon = doc.getString("icon") ?: "🏮"
            val colorArgb = doc.getLong("colorArgb") ?: avatarColorForUsername(name).toArgb().toLong()
            val admins = (doc.get("admins") as? List<*>)?.filterIsInstance<String>().orEmpty()
            val members = (doc.get("members") as? List<*>)?.filterIsInstance<String>().orEmpty()
            mothDao.upsertChat(
                MothChatEntity(
                    id = chatId,
                    ownerUsername = owner,
                    otherUsername = name,
                    preview = "group lantern lit",
                    time = currentTimeLabel(),
                    avatarColorArgb = colorArgb,
                    isGroup = true,
                    groupIcon = icon,
                    adminsJson = listToJsonArray(admins),
                    membersJson = listToJsonArray(members),
                    updatedAt = System.currentTimeMillis(),
                )
            )
        } catch (_: Exception) {}
    }

    private fun startObservingGroupMetadata(owner: String, groupIdOrName: String, chatId: String) {
        val groupId = chatId.substringAfter("::")
        if (!groupId.startsWith("grp_")) return
        groupMetaListener?.remove()
        groupMetaListener = db.collection("groups").document(groupId)
            .addSnapshotListener { doc, error ->
                if (error != null || doc == null || !doc.exists()) return@addSnapshotListener
                ioScope.launch {
                    val local = mothDao.getChat(chatId) ?: return@launch
                    val name = doc.getString("name") ?: local.otherUsername
                    val icon = doc.getString("icon") ?: local.groupIcon
                    val admins = (doc.get("admins") as? List<*>)?.filterIsInstance<String>().orEmpty()
                    val members = (doc.get("members") as? List<*>)?.filterIsInstance<String>().orEmpty()
                    val updated = local.copy(
                        otherUsername = name,
                        groupIcon = icon,
                        adminsJson = listToJsonArray(admins),
                        membersJson = listToJsonArray(members),
                    )
                    mothDao.upsertChat(updated)
                    withContext(Dispatchers.Main) {
                        activeContactPresence = ContactPresence(isOnline = true, label = "${members.size} members")
                    }
                }
            }
    }

    fun addGroupMember(chatId: String, handle: String, onResult: (String?) -> Unit) {
        val clean = handle.trim().lowercase()
        val owner = currentUsername
        val groupId = chatId.substringAfter("::")
        if (clean.isBlank() || !groupId.startsWith("grp_")) {
            onResult("Invalid group or handle")
            return
        }
        scope.launch {
            try {
                val userDoc = withContext(Dispatchers.IO) { db.collection("users").document(clean).get().await() }
                if (!userDoc.exists()) {
                    onResult("User '$clean' not found")
                    return@launch
                }
                userDoc.getString("e2eePublicKey")?.let { crypto.cachePeerPublicKey(clean, it) }

                withContext(Dispatchers.IO) {
                    val grpRef = db.collection("groups").document(groupId)
                    val grpSnap = grpRef.get().await()
                    val members = ((grpSnap.get("members") as? List<*>)?.filterIsInstance<String>().orEmpty() + clean).distinct()
                    val admins = (grpSnap.get("admins") as? List<*>)?.filterIsInstance<String>().orEmpty()
                    if (!admins.contains(owner)) {
                        withContext(Dispatchers.Main) { onResult("Only admins can add members") }
                        return@withContext
                    }
                    val now = System.currentTimeMillis()
                    grpRef.update(mapOf("members" to members, "updatedAt" to now)).await()
                    val gk = getOrFetchGroupKey(groupId, members)
                    if (gk != null) distributeGroupKey(groupId, gk, members)

                    val membersJson = listToJsonArray(members)
                    val adminsJson = listToJsonArray(admins)
                    val name = grpSnap.getString("name") ?: "group"
                    val icon = grpSnap.getString("icon") ?: "🏮"
                    val color = grpSnap.getLong("colorArgb") ?: avatarColorForUsername(name).toArgb().toLong()

                    for (m in members) {
                        db.collection("users").document(m).collection("chats").document(groupId)
                            .set(
                                mapOf(
                                    "id" to chatIdFor(m, groupId),
                                    "ownerUsername" to m,
                                    "otherUsername" to name,
                                    "groupId" to groupId,
                                    "preview" to "$clean joined",
                                    "time" to currentTimeLabel(),
                                    "avatarColorArgb" to color,
                                    "isGroup" to true,
                                    "groupIcon" to icon,
                                    "adminsJson" to adminsJson,
                                    "membersJson" to membersJson,
                                    "updatedAt" to now,
                                ),
                                SetOptions.merge()
                            ).await()
                    }
                }
                onResult(null)
            } catch (e: Exception) {
                onResult(e.localizedMessage ?: "Failed to add member")
            }
        }
    }

    fun removeGroupMember(chatId: String, handle: String) {
        val clean = handle.trim().lowercase()
        val owner = currentUsername
        val groupId = chatId.substringAfter("::")
        if (!groupId.startsWith("grp_") || clean == owner) return
        ioScope.launch {
            try {
                val grpRef = db.collection("groups").document(groupId)
                val grpSnap = grpRef.get().await()
                val admins = (grpSnap.get("admins") as? List<*>)?.filterIsInstance<String>().orEmpty()
                if (!admins.contains(owner)) return@launch
                val members = (grpSnap.get("members") as? List<*>)?.filterIsInstance<String>().orEmpty().filter { it != clean }
                val newAdmins = admins.filter { it != clean }
                val now = System.currentTimeMillis()
                grpRef.update(mapOf("members" to members, "admins" to newAdmins, "updatedAt" to now)).await()
                db.collection("users").document(clean).collection("chats").document(groupId).delete().await()

                val membersJson = listToJsonArray(members)
                val adminsJson = listToJsonArray(newAdmins)
                for (m in members) {
                    db.collection("users").document(m).collection("chats").document(groupId)
                        .update(mapOf("membersJson" to membersJson, "adminsJson" to adminsJson, "updatedAt" to now))
                }
            } catch (_: Exception) {}
        }
    }

    // -------------------------------------------------------------------------
    // WebRTC Voice Calling + Call History Log
    // -------------------------------------------------------------------------

    fun startCall(peerUsername: String, callType: CallType = CallType.VOICE, onError: (String) -> Unit = {}) {
        val me = currentUsername
        val cleanPeer = peerUsername.trim().removePrefix("@").lowercase()
        if (me.isBlank() || cleanPeer.isBlank() || cleanPeer == me || cleanPeer == "support") {
            onError("Cannot call '$cleanPeer'")
            return
        }
        if (activeCall != null) {
            onError("Already in a call")
            return
        }

        webRtcManager.prepareForNewCall(isCaller = true)

        scope.launch {
            try {
                val userDoc = withContext(Dispatchers.IO) { db.collection("users").document(cleanPeer).get().await() }
                if (!userDoc.exists()) {
                    onError("User '$cleanPeer' not found")
                    return@launch
                }

                val callId = "call_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(5)}"
                val callState = ActiveCallState(
                    callId = callId,
                    peerUsername = cleanPeer,
                    callType = callType,
                    isCaller = true,
                    status = "RINGING",
                    startedAtMs = 0L,
                )
                activeCall = callState

                withContext(Dispatchers.IO) {
                    // Mark any stale prior ringing calls to this peer as ended so they don't shadow this call
                    try {
                        val existing = db.collection("call_sessions")
                            .whereEqualTo("callee", cleanPeer)
                            .get()
                            .await()
                        for (oldDoc in existing.documents) {
                            if (oldDoc.getString("caller") == me && oldDoc.getString("status") == "RINGING") {
                                oldDoc.reference.update("status", "ENDED").await()
                            }
                        }
                    } catch (_: Exception) {}

                    db.collection("call_sessions").document(callId).set(
                        mapOf(
                            "caller" to me,
                            "callee" to cleanPeer,
                            "callType" to callType.name,
                            "status" to "RINGING",
                            "createdAt" to serverNow(),
                            "serverCreatedAt" to FieldValue.serverTimestamp(),
                        )
                    ).await()
                    triggerExternalPushRelayAsync(
                        appContext,
                        JSONObject().apply {
                            put("kind", "CALL")
                            put("callId", callId)
                            put("recipient", cleanPeer)
                            put("sender", me)
                            put("callType", callType.name)
                        },
                    )
                }

                webRtcManager.startCallerSession(
                    callId = callId,
                    onRemoteHangup = {
                        scope.launch(Dispatchers.Main) {
                            val answered = webRtcManager.connectionState == "connected" ||
                                webRtcManager.connectionState == "reconnecting" ||
                                activeCall?.status == "ACTIVE"
                            finishCallLocally(wasAnswered = answered)
                        }
                    }
                )

                // Monitor when callee answers so timer starts, and time out unanswered rings after 45s
                val ringStartedAt = System.currentTimeMillis()
                callTimerJob?.cancel()
                callTimerJob = scope.launch {
                    while (isActive && activeCall?.callId == callId) {
                        val rtcConn = webRtcManager.connectionState
                        if (rtcConn == "connected" && activeCall?.status != "ACTIVE") {
                            activeCall = activeCall?.copy(status = "ACTIVE", startedAtMs = System.currentTimeMillis())
                        } else if (rtcConn == "connecting" && activeCall?.status == "RINGING") {
                            activeCall = activeCall?.copy(status = "CONNECTING")
                        } else if (activeCall?.status == "RINGING" && (System.currentTimeMillis() - ringStartedAt) > 45_000L) {
                            declineOrEndCall()
                            break
                        }
                        delay(300L)
                    }
                }
            } catch (e: Exception) {
                activeCall = null
                onError(e.localizedMessage ?: "Failed to start call")
            }
        }
    }

    fun acceptIncomingCall() {
        val call = activeCall ?: return
        if (call.isCaller || call.offerSdp.isNullOrBlank()) return
        val callId = call.callId
        cancelNotificationForTarget(call.peerUsername)
        webRtcManager.prepareForNewCall(isCaller = false)
        activeCall = call.copy(status = "CONNECTING", startedAtMs = 0L)
        webRtcManager.acceptCalleeSession(
            callId = callId,
            offerSdp = call.offerSdp,
            onRemoteHangup = {
                scope.launch(Dispatchers.Main) {
                    finishCallLocally(
                        wasAnswered = webRtcManager.connectionState == "connected" ||
                            webRtcManager.connectionState == "reconnecting" ||
                            activeCall?.status == "ACTIVE"
                    )
                }
            }
        )
        callTimerJob?.cancel()
        callTimerJob = scope.launch {
            while (isActive && activeCall?.callId == callId) {
                if (webRtcManager.connectionState == "connected" && activeCall?.status != "ACTIVE") {
                    activeCall = activeCall?.copy(status = "ACTIVE", startedAtMs = System.currentTimeMillis())
                }
                delay(300L)
            }
        }
    }

    fun declineOrEndCall() {
        val call = activeCall ?: return
        val wasAnswered = call.status == "ACTIVE" ||
            webRtcManager.connectionState == "connected" ||
            webRtcManager.connectionState == "reconnecting"
        val newStatus = if (!call.isCaller && call.status == "RINGING") "DECLINED" else "ENDED"
        finishCallLocally(wasAnswered = wasAnswered)

        ioScope.launch {
            try {
                val docRef = db.collection("call_sessions").document(call.callId)
                docRef.update("status", newStatus).await()
                delay(1500L)
                cleanupCallSessionDoc(call.callId)
            } catch (_: Exception) {}
        }
    }

    private fun finishCallLocally(wasAnswered: Boolean) {
        val call = activeCall ?: return
        val me = currentUsername
        activeCall = null
        callTimerJob?.cancel()
        callTimerJob = null
        cancelNotificationForTarget(call.peerUsername)
        webRtcManager.endSession()

        val durationSec = if (wasAnswered && call.startedAtMs > 0L) {
            ((System.currentTimeMillis() - call.startedAtMs) / 1000L).toInt().coerceAtLeast(1)
        } else 0
        val direction = when {
            call.isCaller -> CallDirection.OUTGOING
            wasAnswered -> CallDirection.INCOMING
            else -> CallDirection.MISSED
        }
        recordCallLog(
            peer = call.peerUsername,
            callType = call.callType,
            direction = direction,
            durationSec = durationSec,
            callId = call.callId,
        )

        // Notify peer if caller hung up / timed out before callee answered so callee sees Missed Call in chat
        if (call.isCaller && !wasAnswered && me.isNotBlank() && call.peerUsername.isNotBlank()) {
            val missedRelayId = "missed_call_${call.callId}"
            val ts = System.currentTimeMillis()
            ioScope.launch {
                try {
                    db.collection("relay_messages").document(missedRelayId).set(
                        mapOf(
                            "relayKind" to "MISSED_CALL",
                            "senderUsername" to me,
                            "recipientUsername" to call.peerUsername.lowercase(),
                            "callId" to call.callId,
                            "callType" to call.callType.name,
                            "timestamp" to ts,
                        )
                    ).await()
                    triggerExternalPushRelayAsync(
                        appContext,
                        JSONObject().apply {
                            put("kind", "MISSED_CALL")
                            put("docId", missedRelayId)
                            put("recipient", call.peerUsername.lowercase())
                            put("sender", me)
                            put("callId", call.callId)
                            put("callType", call.callType.name)
                        },
                    )
                } catch (_: Exception) {}
            }
        }
    }

    private suspend fun cleanupCallSessionDoc(callId: String) {
        try {
            val ref = db.collection("call_sessions").document(callId)
            ref.collection("callerCandidates").get().await().documents.forEach { it.reference.delete().await() }
            ref.collection("calleeCandidates").get().await().documents.forEach { it.reference.delete().await() }
            ref.delete().await()
        } catch (_: Exception) {}
    }

    private fun recordCallLog(
        peer: String,
        callType: CallType,
        direction: CallDirection,
        durationSec: Int,
        callId: String? = null,
        customTimestamp: Long = System.currentTimeMillis(),
    ) {
        ioScope.launch {
            recordCallLogAwait(peer, callType, direction, durationSec, callId, customTimestamp)
        }
    }

    private suspend fun recordCallLogAwait(
        peer: String,
        callType: CallType,
        direction: CallDirection,
        durationSec: Int,
        callId: String? = null,
        customTimestamp: Long = System.currentTimeMillis(),
    ) {
        val owner = currentUsername
        val cleanPeer = peer.trim().removePrefix("@").lowercase()
        if (owner.isBlank() || cleanPeer.isBlank()) return
        val now = customTimestamp
        val timeLabel = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(now)).lowercase()
        val msgId = if (!callId.isNullOrBlank()) "call_$callId" else "call_${now}_${UUID.randomUUID().toString().take(4)}"
        val localMsgId = localMsgIdFor(owner, msgId)
        val chatId = chatIdFor(owner, cleanPeer)

        val logId = if (!callId.isNullOrBlank()) "clog_${owner}_$callId" else "clog_${now}_${UUID.randomUUID().toString().take(4)}"
        mothDao.upsertCallLog(
            MothCallLogEntity(
                id = logId,
                ownerUsername = owner,
                peerUsername = cleanPeer,
                callType = callType.name,
                direction = direction.name,
                durationSec = durationSec,
                timestamp = now,
                timeLabel = timeLabel,
            )
        )

        if (mothDao.getMessage(localMsgId) == null) {
            val preview = when (direction) {
                CallDirection.MISSED -> "missed voice call"
                CallDirection.INCOMING -> "incoming voice call"
                CallDirection.OUTGOING -> "outgoing voice call"
            }
            mothDao.upsertMessage(
                MothMessageEntity(
                    localId = localMsgId,
                    id = msgId,
                    ownerUsername = owner,
                    chatId = chatId,
                    senderUsername = if (direction == CallDirection.OUTGOING) owner else cleanPeer,
                    text = "",
                    type = MessageType.REGULAR.name,
                    time = timeLabel,
                    timestamp = now,
                    attachmentType = AttachmentType.CALL.name,
                    attachmentName = direction.name,
                    audioDurationSec = durationSec,
                    status = MessageStatus.READ.name,
                    sentAt = now,
                    deliveredAt = now,
                    readAt = now,
                )
            )

            val existingChat = mothDao.getChat(chatId)
            val isCurrentlyOpen = isChatCurrentlyOpen(chatId, cleanPeer)
            val unreadIncrement = if (direction == CallDirection.MISSED && !isCurrentlyOpen) 1 else 0
            val updatedChat = (existingChat ?: MothChatEntity(
                id = chatId,
                ownerUsername = owner,
                otherUsername = cleanPeer,
                preview = preview,
                time = timeLabel,
                avatarColorArgb = avatarColorForUsername(cleanPeer).toArgb().toLong(),
                unreadCount = unreadIncrement,
                isLit = true,
                updatedAt = now,
            )).copy(
                preview = preview,
                time = timeLabel,
                unreadCount = if (isCurrentlyOpen) 0 else (existingChat?.unreadCount ?: 0) + unreadIncrement,
                isLit = true,
                updatedAt = now,
            )
            mothDao.upsertChat(updatedChat)
            syncChatToCloud(updatedChat)
        }
    }

    fun deleteCallLog(id: String) {
        ioScope.launch { mothDao.deleteCallLog(id) }
    }

    // -------------------------------------------------------------------------
    // Fun Hub: Shared Notes, Internet TOD Bot, Screentime Sharing
    // -------------------------------------------------------------------------

    fun pairKeyFor(userA: String, userB: String): String {
        val a = userA.trim().lowercase()
        val b = userB.trim().lowercase()
        return if (a <= b) "${a}__${b}" else "${b}__${a}"
    }

    suspend fun verifyUserExists(handle: String): Boolean = withContext(Dispatchers.IO) {
        val clean = handle.trim().removePrefix("@").lowercase()
        if (clean.isBlank() || clean == "support") return@withContext false
        try {
            db.collection("users").document(clean).get().await().exists()
        } catch (_: Exception) {
            false
        }
    }

    fun openSharedNotesWith(peerUsername: String) {
        val me = currentUsername
        val cleanPeer = peerUsername.trim().removePrefix("@").lowercase()
        if (me.isBlank() || cleanPeer.isBlank()) return
        activeNotePeer = cleanPeer
        sharedNotesListener?.remove()
        sharedNoteTopics = emptyList()
        val pairKey = pairKeyFor(me, cleanPeer)
        sharedNotesListener = db.collection("shared_notes")
            .document(pairKey)
            .collection("topics")
            .addSnapshotListener { snap, error ->
                if (error != null || snap == null) return@addSnapshotListener
                val list = snap.documents.map { d ->
                    SharedNoteTopic(
                        id = d.getString("id") ?: d.id,
                        pairKey = pairKey,
                        title = d.getString("title") ?: "untitled",
                        content = d.getString("content") ?: "",
                        updatedBy = d.getString("updatedBy") ?: "",
                        updatedAt = d.getLong("updatedAt") ?: 0L,
                    )
                }.sortedByDescending { it.updatedAt }
                sharedNoteTopics = list
            }
    }

    fun closeSharedNotes() {
        sharedNotesListener?.remove()
        sharedNotesListener = null
        activeNotePeer = null
        sharedNoteTopics = emptyList()
    }

    fun saveSharedNoteTopic(
        peerUsername: String,
        topicId: String?,
        title: String,
        content: String,
        onDone: (String) -> Unit = {},
    ) {
        val me = currentUsername
        val cleanPeer = peerUsername.trim().removePrefix("@").lowercase()
        val cleanTitle = title.trim().ifBlank { "untitled topic" }
        if (me.isBlank() || cleanPeer.isBlank()) return
        val pairKey = pairKeyFor(me, cleanPeer)
        val docId = topicId?.takeIf { it.isNotBlank() }
            ?: "note_${System.currentTimeMillis()}_${UUID.randomUUID().toString().take(4)}"
        ioScope.launch {
            try {
                val payload = mapOf(
                    "id" to docId,
                    "pairKey" to pairKey,
                    "participants" to listOf(me, cleanPeer).sorted(),
                    "title" to cleanTitle,
                    "content" to content,
                    "updatedBy" to me,
                    "updatedAt" to System.currentTimeMillis(),
                )
                db.collection("shared_notes")
                    .document(pairKey)
                    .collection("topics")
                    .document(docId)
                    .set(payload, SetOptions.merge())
                    .await()
                withContext(Dispatchers.Main) { onDone(docId) }
            } catch (_: Exception) {}
        }
    }

    fun deleteSharedNoteTopic(peerUsername: String, topicId: String) {
        val me = currentUsername
        val cleanPeer = peerUsername.trim().removePrefix("@").lowercase()
        if (me.isBlank() || cleanPeer.isBlank() || topicId.isBlank()) return
        val pairKey = pairKeyFor(me, cleanPeer)
        ioScope.launch {
            try {
                db.collection("shared_notes")
                    .document(pairKey)
                    .collection("topics")
                    .document(topicId)
                    .delete()
                    .await()
            } catch (_: Exception) {}
        }
    }

    private fun todSessionIdForChat(chatId: String, owner: String, otherName: String, isGroup: Boolean): String {
        val tail = chatId.substringAfter("::", "")
        return if (isGroup || tail.startsWith("grp_")) tail else pairKeyFor(owner, otherName)
    }

    private fun startObservingTodSession(owner: String, chatId: String, otherUser: String, isGroup: Boolean) {
        todSessionListener?.remove()
        activeChatTodSession = null
        if (!isGroup && otherUser == "support") return
        val sessionId = todSessionIdForChat(chatId, owner, otherUser, isGroup)
        if (sessionId.isBlank()) return
        todSessionListener = db.collection("tod_sessions").document(sessionId)
            .addSnapshotListener { snap, error ->
                if (error != null || snap == null || !snap.exists()) {
                    activeChatTodSession = null
                    return@addSnapshotListener
                }
                val isActive = snap.getBoolean("active") ?: true
                if (!isActive) {
                    activeChatTodSession = null
                    return@addSnapshotListener
                }
                val participants = (snap.get("participants") as? List<*>).orEmpty().filterIsInstance<String>()
                activeChatTodSession = TodSessionState(
                    sessionId = sessionId,
                    active = true,
                    summonedBy = snap.getString("summonedBy") ?: "",
                    participants = participants,
                    turnUsername = snap.getString("turnUsername") ?: participants.firstOrNull().orEmpty(),
                    roundNumber = (snap.getLong("roundNumber") ?: 1L).toInt(),
                    promptType = snap.getString("promptType") ?: "",
                    selectedMode = snap.getString("selectedMode") ?: "",
                    promptText = snap.getString("promptText") ?: "",
                    promptPickedBy = snap.getString("promptPickedBy") ?: "",
                    lastActionText = snap.getString("lastActionText") ?: "",
                    updatedAt = snap.getLong("updatedAt") ?: 0L,
                )
            }
    }

    fun summonTodBot(targetConv: MothConversation, onReady: (String) -> Unit) {
        val me = currentUsername
        if (me.isBlank()) return
        val sessionId = todSessionIdForChat(targetConv.id, me, targetConv.name, targetConv.isGroup)
        val participants = if (targetConv.isGroup && targetConv.members.isNotEmpty()) {
            targetConv.members.distinct()
        } else {
            listOf(me, targetConv.name.lowercase()).distinct()
        }
        val firstTurn = participants.randomOrNull() ?: me
        ioScope.launch {
            try {
                db.collection("tod_sessions").document(sessionId).set(
                    mapOf(
                        "sessionId" to sessionId,
                        "active" to true,
                        "summonedBy" to me,
                        "participants" to participants,
                        "turnUsername" to firstTurn,
                        "roundNumber" to 1,
                        "promptType" to "",
                        "selectedMode" to "",
                        "promptText" to "",
                        "promptPickedBy" to "",
                        "lastActionText" to "@$me summoned TOD bot • @$firstTurn starts",
                        "updatedAt" to System.currentTimeMillis(),
                    )
                ).await()
            } catch (_: Exception) {}
            withContext(Dispatchers.Main) {
                openConversation(targetConv.id)
                onReady(targetConv.name)
            }
        }
    }

    fun playTodTurn(chatId: String, requestedType: String) {
        val session = activeChatTodSession ?: return
        val me = currentUsername
        if (me.isBlank()) return
        if (!session.turnUsername.equals(me, ignoreCase = true)) return
        val effectiveType = if (requestedType == "RANDOM") {
            if (kotlin.random.Random.nextBoolean()) "TRUTH" else "DARE"
        } else {
            requestedType
        }
        val promptPool = if (effectiveType == "TRUTH") BOT_TRUTHS else BOT_DARES
        val candidates = promptPool.filterNot { it == session.promptText }.ifEmpty { promptPool }
        val chosen = candidates.random()
        ioScope.launch {
            try {
                db.collection("tod_sessions").document(session.sessionId).update(
                    mapOf(
                        "promptType" to effectiveType,
                        "selectedMode" to requestedType,
                        "promptText" to chosen,
                        "promptPickedBy" to me,
                        "lastActionText" to "@$me picked $requestedType",
                        "updatedAt" to System.currentTimeMillis(),
                    )
                ).await()
            } catch (_: Exception) {}
        }
    }

    fun skipTodPrompt(chatId: String) {
        val session = activeChatTodSession ?: return
        val me = currentUsername
        if (me.isBlank()) return
        if (!session.turnUsername.equals(me, ignoreCase = true)) return
        val mode = session.selectedMode.ifBlank { session.promptType }.ifBlank { "RANDOM" }
        val effectiveType = if (mode == "RANDOM") {
            if (kotlin.random.Random.nextBoolean()) "TRUTH" else "DARE"
        } else {
            mode
        }
        val promptPool = if (effectiveType == "TRUTH") BOT_TRUTHS else BOT_DARES
        val candidates = promptPool.filterNot { it == session.promptText }.ifEmpty { promptPool }
        val chosen = candidates.random()
        ioScope.launch {
            try {
                db.collection("tod_sessions").document(session.sessionId).update(
                    mapOf(
                        "promptType" to effectiveType,
                        "selectedMode" to mode,
                        "promptText" to chosen,
                        "promptPickedBy" to me,
                        "lastActionText" to "@$me skipped for another ${mode.lowercase()}",
                        "updatedAt" to System.currentTimeMillis(),
                    )
                ).await()
            } catch (_: Exception) {}
        }
    }

    fun advanceTodTurn(chatId: String) {
        val session = activeChatTodSession ?: return
        val me = currentUsername
        if (me.isBlank() || !session.turnUsername.equals(me, ignoreCase = true)) return
        val conv = conversations.firstOrNull { it.id == chatId }
        val participants = session.participants.ifEmpty {
            if (conv?.isGroup == true) conv.members else listOf(me, conv?.name?.lowercase() ?: me)
        }.distinct()
        val curIdx = participants.indexOfFirst { it.equals(session.turnUsername, ignoreCase = true) }
        val nextPlayer = if (participants.isNotEmpty()) {
            participants[(curIdx + 1) % participants.size]
        } else me
        ioScope.launch {
            try {
                db.collection("tod_sessions").document(session.sessionId).update(
                    mapOf(
                        "turnUsername" to nextPlayer,
                        "roundNumber" to (session.roundNumber + 1),
                        "promptType" to "",
                        "selectedMode" to "",
                        "promptText" to "",
                        "promptPickedBy" to "",
                        "lastActionText" to "next turn: @$nextPlayer",
                        "updatedAt" to System.currentTimeMillis(),
                    )
                ).await()
            } catch (_: Exception) {}
        }
    }

    fun removeTodBotFromChat(chatId: String) {
        val session = activeChatTodSession
        val owner = currentUsername
        val conv = conversations.firstOrNull { it.id == chatId }
        val sessionId = session?.sessionId ?: if (owner.isNotBlank() && conv != null) {
            todSessionIdForChat(chatId, owner, conv.name, conv.isGroup)
        } else ""
        if (sessionId.isBlank()) return
        activeChatTodSession = null
        ioScope.launch {
            try {
                db.collection("tod_sessions").document(sessionId).delete().await()
            } catch (_: Exception) {}
        }
    }

    fun hasSystemUsageStatsPermission(): Boolean {
        return try {
            val appOps = appContext.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
            val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                appOps.unsafeCheckOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), appContext.packageName)
            } else {
                @Suppress("DEPRECATION")
                appOps.checkOpNoThrow(AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), appContext.packageName)
            }
            mode == AppOpsManager.MODE_ALLOWED
        } catch (_: Exception) {
            false
        }
    }

    private fun recordFarlightUsageInterval(nowMs: Long) {
        val start = foregroundSessionStartedAtMs
        if (start <= 0L || nowMs <= start) return
        val deltaSec = ((nowMs - start) / 1000L).coerceIn(0L, 12 * 3600L)
        foregroundSessionStartedAtMs = nowMs
        val todayKey = LocalDate.now().toString()
        val storedDay = prefs.getString(KEY_FARLIGHT_DAY_KEY, "") ?: ""
        val prevSec = if (storedDay == todayKey) prefs.getLong(KEY_FARLIGHT_SECONDS, 0L) else 0L
        prefs.edit()
            .putString(KEY_FARLIGHT_DAY_KEY, todayKey)
            .putLong(KEY_FARLIGHT_SECONDS, prevSec + deltaSec)
            .apply()
    }

    private fun computeLocalScreentimeSummary(username: String): ScreentimeUserSummary {
        val now = System.currentTimeMillis()
        recordFarlightUsageInterval(now)
        val todayKey = LocalDate.now().toString()
        val farlightSec = if (prefs.getString(KEY_FARLIGHT_DAY_KEY, "") == todayKey) {
            prefs.getLong(KEY_FARLIGHT_SECONDS, 0L)
        } else 0L
        val farlightMin = (farlightSec / 60L).toInt()
        val hasAccess = hasSystemUsageStatsPermission()
        if (!hasAccess) {
            return ScreentimeUserSummary(
                username = username,
                todayMinutes = farlightMin,
                farlightMinutes = farlightMin,
                hasUsageAccess = false,
                topAppsText = "Farlight: ${farlightMin}m",
                updatedAt = now,
            )
        }
        return try {
            val usm = appContext.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            val zone = ZoneId.systemDefault()
            val startOfDayMs = LocalDate.now(zone).atStartOfDay(zone).toInstant().toEpochMilli()
            val perPackageMs = mutableMapOf<String, Long>()
            if (usm != null) {
                val events = usm.queryEvents(startOfDayMs, now)
                val event = UsageEvents.Event()
                val activeStarts = mutableMapOf<String, Long>()
                while (events.hasNextEvent()) {
                    events.getNextEvent(event)
                    val pkg = event.packageName ?: continue
                    when (event.eventType) {
                        UsageEvents.Event.ACTIVITY_RESUMED -> activeStarts[pkg] = event.timeStamp
                        UsageEvents.Event.ACTIVITY_PAUSED,
                        UsageEvents.Event.ACTIVITY_STOPPED -> {
                            val st = activeStarts.remove(pkg)
                            if (st != null && event.timeStamp > st) {
                                perPackageMs[pkg] = (perPackageMs[pkg] ?: 0L) + (event.timeStamp - st)
                            }
                        }
                    }
                }
                activeStarts.forEach { (pkg, st) ->
                    if (now > st) {
                        perPackageMs[pkg] = (perPackageMs[pkg] ?: 0L) + (now - st)
                    }
                }
            }
            val totalMs = perPackageMs.values.sum()
            val totalMin = maxOf(farlightMin, (totalMs / 60_000L).toInt())
            val pm = appContext.packageManager
            val topEntries = perPackageMs.entries
                .filter { it.value >= 60_000L }
                .sortedByDescending { it.value }
                .take(4)
                .map { (pkg, ms) ->
                    val label = runCatching {
                        val ai = pm.getApplicationInfo(pkg, 0)
                        pm.getApplicationLabel(ai).toString()
                    }.getOrElse {
                        pkg.substringAfterLast('.').replaceFirstChar { c -> c.uppercase() }
                    }
                    "$label: ${(ms / 60_000L).toInt()}m"
                }
            ScreentimeUserSummary(
                username = username,
                todayMinutes = totalMin,
                farlightMinutes = farlightMin,
                hasUsageAccess = true,
                topAppsText = if (topEntries.isNotEmpty()) topEntries.joinToString(" • ") else "Farlight: ${farlightMin}m",
                updatedAt = now,
            )
        } catch (_: Exception) {
            ScreentimeUserSummary(
                username = username,
                todayMinutes = farlightMin,
                farlightMinutes = farlightMin,
                hasUsageAccess = hasAccess,
                topAppsText = "Farlight: ${farlightMin}m",
                updatedAt = now,
            )
        }
    }

    fun refreshMyScreentimeAndPublish() {
        val me = currentUsername
        if (me.isBlank()) return
        ioScope.launch {
            val summary = computeLocalScreentimeSummary(me)
            withContext(Dispatchers.Main) {
                myScreentimeSummary = summary
            }
            try {
                db.collection("screentime_stats").document(me).set(
                    mapOf(
                        "username" to me,
                        "todayMinutes" to summary.todayMinutes,
                        "farlightMinutes" to summary.farlightMinutes,
                        "hasUsageAccess" to summary.hasUsageAccess,
                        "topAppsText" to summary.topAppsText,
                        "updatedAt" to summary.updatedAt,
                    ),
                    SetOptions.merge()
                ).await()
            } catch (_: Exception) {}
        }
    }

    private fun startScreentimeListeners(username: String) {
        screentimeIncomingListener?.remove()
        screentimeIncomingListener = db.collection("screentime_permissions")
            .whereEqualTo("targetUser", username)
            .addSnapshotListener { snap, error ->
                if (error != null || snap == null) return@addSnapshotListener
                incomingScreentimeRequests = snap.documents.map { d ->
                    ScreentimePermissionEntry(
                        docId = d.id,
                        targetUser = d.getString("targetUser") ?: username,
                        requester = d.getString("requester") ?: "",
                        status = d.getString("status") ?: "PENDING",
                        requestedAt = d.getLong("requestedAt") ?: 0L,
                        respondedAt = d.getLong("respondedAt") ?: 0L,
                    )
                }.filter { it.requester.isNotBlank() }
                    .sortedByDescending { it.requestedAt }
            }

        screentimeOutgoingListener?.remove()
        screentimeOutgoingListener = db.collection("screentime_permissions")
            .whereEqualTo("requester", username)
            .addSnapshotListener { snap, error ->
                if (error != null || snap == null) return@addSnapshotListener
                val nextMap = mutableMapOf<String, ScreentimePermissionEntry>()
                for (d in snap.documents) {
                    val entry = ScreentimePermissionEntry(
                        docId = d.id,
                        targetUser = d.getString("targetUser") ?: "",
                        requester = username,
                        status = d.getString("status") ?: "PENDING",
                        requestedAt = d.getLong("requestedAt") ?: 0L,
                        respondedAt = d.getLong("respondedAt") ?: 0L,
                    )
                    if (entry.targetUser.isNotBlank()) {
                        nextMap[entry.targetUser] = entry
                    }
                }
                outgoingScreentimePermissions.clear()
                outgoingScreentimePermissions.putAll(nextMap)

                val approvedPeers = nextMap.filterValues { it.status == "APPROVED" }.keys
                val stale = screentimeStatsListeners.keys.filter { it !in approvedPeers }
                stale.forEach { p ->
                    screentimeStatsListeners.remove(p)?.remove()
                    peerScreentimeSummaries.remove(p)
                }
                approvedPeers.forEach { peer ->
                    if (!screentimeStatsListeners.containsKey(peer)) {
                        val reg = db.collection("screentime_stats").document(peer)
                            .addSnapshotListener { statDoc, statErr ->
                                if (statErr != null || statDoc == null || !statDoc.exists()) return@addSnapshotListener
                                peerScreentimeSummaries[peer] = ScreentimeUserSummary(
                                    username = peer,
                                    todayMinutes = (statDoc.getLong("todayMinutes") ?: 0L).toInt(),
                                    farlightMinutes = (statDoc.getLong("farlightMinutes") ?: 0L).toInt(),
                                    hasUsageAccess = statDoc.getBoolean("hasUsageAccess") ?: false,
                                    topAppsText = statDoc.getString("topAppsText") ?: "",
                                    updatedAt = statDoc.getLong("updatedAt") ?: 0L,
                                )
                            }
                        screentimeStatsListeners[peer] = reg
                    }
                }
            }

        refreshMyScreentimeAndPublish()
    }

    fun requestPeerScreentimePermission(peerUsername: String, onError: (String) -> Unit = {}) {
        val me = currentUsername
        val target = peerUsername.trim().removePrefix("@").lowercase()
        if (me.isBlank() || target.isBlank() || target == me || target == "support") {
            onError("Invalid username")
            return
        }
        ioScope.launch {
            try {
                val exists = db.collection("users").document(target).get().await().exists()
                if (!exists) {
                    withContext(Dispatchers.Main) { onError("User @$target not found") }
                    return@launch
                }
                val docId = "${target}__by__${me}"
                db.collection("screentime_permissions").document(docId).set(
                    mapOf(
                        "targetUser" to target,
                        "requester" to me,
                        "status" to "PENDING",
                        "requestedAt" to System.currentTimeMillis(),
                        "respondedAt" to 0L,
                    )
                ).await()
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onError(e.localizedMessage ?: "Failed to request permission") }
            }
        }
    }

    fun respondScreentimeRequest(requester: String, approve: Boolean) {
        val me = currentUsername
        val reqClean = requester.trim().lowercase()
        if (me.isBlank() || reqClean.isBlank()) return
        val docId = "${me}__by__${reqClean}"
        ioScope.launch {
            try {
                db.collection("screentime_permissions").document(docId).set(
                    mapOf(
                        "targetUser" to me,
                        "requester" to reqClean,
                        "status" to if (approve) "APPROVED" else "DENIED",
                        "respondedAt" to System.currentTimeMillis(),
                    ),
                    SetOptions.merge()
                ).await()
                if (approve) {
                    refreshMyScreentimeAndPublish()
                }
            } catch (_: Exception) {}
        }
    }

    // -------------------------------------------------------------------------
    // Wish (Single Paired User + Persistent Notification)
    // -------------------------------------------------------------------------

    private fun wishPairIdFor(u1: String, u2: String): String {
        val sorted = listOf(u1.trim().lowercase(), u2.trim().lowercase()).sorted()
        return "${sorted[0]}__${sorted[1]}"
    }

    private fun parseWishPairDoc(doc: DocumentSnapshot, me: String): WishPairState? {
        val userA = doc.getString("userA")?.trim()?.lowercase().orEmpty()
        val userB = doc.getString("userB")?.trim()?.lowercase().orEmpty()
        if (userA.isBlank() || userB.isBlank()) return null
        val isUserA = me.equals(userA, ignoreCase = true)
        val isUserB = me.equals(userB, ignoreCase = true)
        if (!isUserA && !isUserB) return null
        val partner = if (isUserA) userB else userA
        val myText = if (isUserA) doc.getString("textByUserA").orEmpty() else doc.getString("textByUserB").orEmpty()
        val partnerText = if (isUserA) doc.getString("textByUserB").orEmpty() else doc.getString("textByUserA").orEmpty()
        val myUpdatedAt = if (isUserA) (doc.getLong("updatedAtByUserA") ?: 0L) else (doc.getLong("updatedAtByUserB") ?: 0L)
        val partnerUpdatedAt = if (isUserA) (doc.getLong("updatedAtByUserB") ?: 0L) else (doc.getLong("updatedAtByUserA") ?: 0L)
        return WishPairState(
            pairId = doc.id,
            partnerUsername = partner,
            status = doc.getString("status") ?: "PENDING",
            requestedBy = doc.getString("requestedBy")?.trim()?.lowercase().orEmpty(),
            targetUser = doc.getString("targetUser")?.trim()?.lowercase().orEmpty(),
            myText = myText,
            partnerText = partnerText,
            myUpdatedAt = myUpdatedAt,
            partnerUpdatedAt = partnerUpdatedAt,
            updatedAt = doc.getLong("updatedAt") ?: 0L,
        )
    }

    fun syncWishNotificationFromState() {
        val me = currentUsername
        val active = activeWishPair
        if (me.isBlank() || !wishNotifEnabled || active == null || active.status != "ACTIVE") {
            cancelWishPersistentNotification(appContext)
            return
        }
        ioScope.launch {
            syncWishPersistentNotification(
                context = appContext,
                username = me,
                wishEnabled = wishNotifEnabled,
                partnerUsername = active.partnerUsername,
                partnerText = active.partnerText,
            )
        }
    }

    fun setWishNotificationEnabled(enabled: Boolean) {
        wishNotifEnabled = enabled
        prefs.edit().putBoolean(KEY_WISH_NOTIF_ENABLED, enabled).apply()
        syncWishNotificationFromState()
        if (currentUsername.isNotBlank()) {
            MothBackgroundSync.syncState(appContext)
        }
    }

    private fun startWishListeners(username: String) {
        wishPairsListener?.remove()
        wishPairsListener = db.collection("wish_pairs")
            .whereArrayContains("users", username)
            .addSnapshotListener { snap, err ->
                if (err != null || snap == null || currentUsername != username) return@addSnapshotListener
                val parsed = snap.documents.mapNotNull { parseWishPairDoc(it, username) }
                val active = parsed.firstOrNull { it.status == "ACTIVE" }
                val incoming = parsed.filter { it.status == "PENDING" && it.targetUser == username }
                    .sortedByDescending { it.updatedAt }
                val outgoing = parsed.firstOrNull { it.status == "PENDING" && it.requestedBy == username }

                activeWishPair = active
                pendingIncomingWishes = incoming
                pendingOutgoingWish = outgoing
                syncWishNotificationFromState()
            }
    }

    fun requestWishPair(
        peerUsername: String,
        onError: (String) -> Unit = {},
        onSuccess: () -> Unit = {},
    ) {
        val me = currentUsername
        val target = peerUsername.trim().removePrefix("@").lowercase()
        if (me.isBlank() || target.isBlank() || target == me || target == "support") {
            onError("enter a valid username")
            return
        }
        if (activeWishPair != null) {
            onError("you are already paired with @${activeWishPair?.partnerUsername}. unpair first.")
            return
        }
        ioScope.launch {
            try {
                val userDoc = db.collection("users").document(target).get().await()
                if (!userDoc.exists()) {
                    withContext(Dispatchers.Main) { onError("user @$target not found") }
                    return@launch
                }
                val myLock = db.collection("wish_locks").document(me).get().await()
                if (myLock.exists() && myLock.getString("status") == "ACTIVE") {
                    val lockedWith = myLock.getString("partner").orEmpty()
                    withContext(Dispatchers.Main) {
                        onError("you are already paired${if (lockedWith.isNotBlank()) " with @$lockedWith" else ""}")
                    }
                    return@launch
                }
                val peerLock = db.collection("wish_locks").document(target).get().await()
                if (peerLock.exists() && peerLock.getString("status") == "ACTIVE") {
                    withContext(Dispatchers.Main) { onError("@$target is already paired with someone else") }
                    return@launch
                }

                // Clear any previous pending outgoing request by me so only one pending outgoing exists
                val existingMine = db.collection("wish_pairs")
                    .whereArrayContains("users", me)
                    .get()
                    .await()
                for (doc in existingMine.documents) {
                    if (doc.getString("status") == "PENDING" && doc.getString("requestedBy") == me) {
                        doc.reference.delete().await()
                    }
                }

                val sorted = listOf(me, target).sorted()
                val pairId = wishPairIdFor(me, target)
                val now = System.currentTimeMillis()
                db.collection("wish_pairs").document(pairId).set(
                    mapOf(
                        "users" to sorted,
                        "userA" to sorted[0],
                        "userB" to sorted[1],
                        "status" to "PENDING",
                        "requestedBy" to me,
                        "targetUser" to target,
                        "textByUserA" to "",
                        "textByUserB" to "",
                        "updatedAtByUserA" to 0L,
                        "updatedAtByUserB" to 0L,
                        "updatedAt" to now,
                    )
                ).await()
                withContext(Dispatchers.Main) { onSuccess() }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { onError(e.localizedMessage ?: "failed to send pair request") }
            }
        }
    }

    fun respondWishPairRequest(
        pair: WishPairState,
        accept: Boolean,
        onError: (String) -> Unit = {},
    ) {
        val me = currentUsername
        if (me.isBlank()) return
        val requester = pair.requestedBy.trim().lowercase()
        ioScope.launch {
            if (!accept) {
                runCatching { db.collection("wish_pairs").document(pair.pairId).delete().await() }
                return@launch
            }
            try {
                val now = System.currentTimeMillis()
                db.runTransaction { tx ->
                    val myLockRef = db.collection("wish_locks").document(me)
                    val peerLockRef = db.collection("wish_locks").document(requester)
                    val pairRef = db.collection("wish_pairs").document(pair.pairId)

                    val myLock = tx.get(myLockRef)
                    if (myLock.exists() && myLock.getString("status") == "ACTIVE") {
                        throw IllegalStateException("you already have an active pair")
                    }
                    val peerLock = tx.get(peerLockRef)
                    if (peerLock.exists() && peerLock.getString("status") == "ACTIVE") {
                        throw IllegalStateException("@$requester is already paired with someone else")
                    }
                    val pairSnap = tx.get(pairRef)
                    if (!pairSnap.exists() || pairSnap.getString("status") != "PENDING") {
                        throw IllegalStateException("request is no longer available")
                    }

                    tx.set(
                        myLockRef,
                        mapOf(
                            "pairId" to pair.pairId,
                            "partner" to requester,
                            "status" to "ACTIVE",
                            "updatedAt" to now,
                        )
                    )
                    tx.set(
                        peerLockRef,
                        mapOf(
                            "pairId" to pair.pairId,
                            "partner" to me,
                            "status" to "ACTIVE",
                            "updatedAt" to now,
                        )
                    )
                    tx.update(
                        pairRef,
                        mapOf(
                            "status" to "ACTIVE",
                            "updatedAt" to now,
                        )
                    )
                }.await()
                triggerExternalPushRelayAsync(
                    appContext,
                    JSONObject().apply {
                        put("kind", "WISH")
                        put("pairId", pair.pairId)
                        put("recipient", requester)
                        put("sender", me)
                        put("status", "ACTIVE")
                        put("partnerText", "")
                    },
                )

                // Remove any other leftover pending requests involving me
                val myDocs = db.collection("wish_pairs").whereArrayContains("users", me).get().await()
                for (d in myDocs.documents) {
                    if (d.id != pair.pairId && d.getString("status") == "PENDING") {
                        runCatching { d.reference.delete().await() }
                    }
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    onError(e.localizedMessage ?: "could not accept pair request")
                }
            }
        }
    }

    fun cancelOutgoingWishRequest(pairId: String) {
        ioScope.launch {
            runCatching { db.collection("wish_pairs").document(pairId).delete().await() }
        }
    }

    fun updateMyWishText(text: String, onResult: (Boolean) -> Unit = {}) {
        val me = currentUsername
        val pair = activeWishPair ?: return
        if (me.isBlank() || pair.status != "ACTIVE") return
        val sorted = listOf(me.lowercase(), pair.partnerUsername.lowercase()).sorted()
        val isUserA = me.equals(sorted[0], ignoreCase = true)
        val trimmed = text.trim().take(240)
        val now = System.currentTimeMillis()
        ioScope.launch {
            try {
                val updates = if (isUserA) {
                    mapOf(
                        "textByUserA" to trimmed,
                        "updatedAtByUserA" to now,
                        "updatedAt" to now,
                    )
                } else {
                    mapOf(
                        "textByUserB" to trimmed,
                        "updatedAtByUserB" to now,
                        "updatedAt" to now,
                    )
                }
                db.collection("wish_pairs").document(pair.pairId)
                    .set(updates, SetOptions.merge())
                    .await()
                triggerExternalPushRelayAsync(
                    appContext,
                    JSONObject().apply {
                        put("kind", "WISH")
                        put("pairId", pair.pairId)
                        put("recipient", pair.partnerUsername.lowercase())
                        put("sender", me.lowercase())
                        put("status", "ACTIVE")
                        put("partnerText", trimmed)
                    },
                )
                withContext(Dispatchers.Main) { onResult(true) }
            } catch (_: Exception) {
                withContext(Dispatchers.Main) { onResult(false) }
            }
        }
    }

    fun unpairWish() {
        val me = currentUsername
        val pair = activeWishPair ?: return
        val partner = pair.partnerUsername
        ioScope.launch {
            runCatching { db.collection("wish_pairs").document(pair.pairId).delete().await() }
            runCatching { db.collection("wish_locks").document(me).delete().await() }
            runCatching { db.collection("wish_locks").document(partner).delete().await() }
            triggerExternalPushRelayAsync(
                appContext,
                JSONObject().apply {
                    put("kind", "WISH")
                    put("pairId", pair.pairId)
                    put("recipient", partner.lowercase())
                    put("sender", me.lowercase())
                    put("status", "UNPAIRED")
                },
            )
            withContext(Dispatchers.Main) {
                activeWishPair = null
                cancelWishPersistentNotification(appContext)
            }
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------

    private fun statusRank(status: String): Int = when (status) {
        MessageStatus.SENDING.name -> 0
        MessageStatus.SENT.name -> 1
        MessageStatus.DELIVERED.name -> 2
        MessageStatus.READ.name -> 3
        else -> 1
    }

    private fun parseReactionsJson(jsonStr: String): Map<String, List<String>> {
        if (jsonStr.isBlank() || jsonStr == "{}") return emptyMap()
        return try {
            val obj = JSONObject(jsonStr)
            val result = linkedMapOf<String, List<String>>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val emoji = keys.next()
                val arr = obj.optJSONArray(emoji) ?: continue
                val users = mutableListOf<String>()
                for (i in 0 until arr.length()) {
                    val u = arr.optString(i)
                    if (u.isNotBlank()) users.add(u)
                }
                if (users.isNotEmpty()) result[emoji] = users
            }
            result
        } catch (_: Exception) {
            emptyMap()
        }
    }

    private fun serializeReactionsJson(map: Map<String, List<String>>): String {
        val obj = JSONObject()
        map.forEach { (emoji, users) ->
            if (users.isNotEmpty()) obj.put(emoji, JSONArray(users))
        }
        return obj.toString()
    }

    private fun computeReactionSummary(map: Map<String, List<String>>, username: String): Pair<Int, Boolean> {
        var count = 0
        var hasMine = false
        map.values.forEach { list ->
            count += list.size
            if (list.any { it.equals(username, ignoreCase = true) }) hasMine = true
        }
        return count to hasMine
    }

    private fun jsonArrayToList(jsonStr: String): List<String> {
        if (jsonStr.isBlank() || jsonStr == "[]") return emptyList()
        return try {
            val arr = JSONArray(jsonStr)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { s -> s.isNotBlank() } }
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun listToJsonArray(items: List<String>): String = JSONArray(items).toString()

    private fun buildPreviewText(
        text: String,
        type: MessageType,
        attachmentType: String?,
        attachmentName: String?,
        senderPrefix: String = "",
    ): String {
        val core = when {
            type == MessageType.VIEW_ONCE -> "view once"
            type == MessageType.DISAPPEARING -> "burning message"
            type == MessageType.BURNED_TRACE -> "message burned"
            attachmentType == AttachmentType.STICKER.name -> "sticker"
            attachmentType == AttachmentType.VOICE.name -> "voice note"
            attachmentType == AttachmentType.CALL.name -> when (attachmentName) {
                CallDirection.MISSED.name -> "missed voice call"
                CallDirection.OUTGOING.name -> "outgoing voice call"
                else -> "incoming voice call"
            }
            attachmentType == AttachmentType.VIDEO.name -> if (text.isNotBlank()) "video: $text" else "video"
            attachmentType == AttachmentType.PHOTO.name -> if (text.isNotBlank()) "photo: $text" else "photo"
            attachmentType == AttachmentType.FILE.name -> if (text.isNotBlank()) "file: $text" else (attachmentName ?: "file")
            else -> text
        }
        return "$senderPrefix$core"
    }

    private fun buildNotificationBody(
        text: String,
        type: MessageType,
        attachmentType: String?,
        attachmentName: String?,
    ): String {
        if (type == MessageType.VIEW_ONCE) return "sent a view-once message"
        if (type == MessageType.DISAPPEARING) return if (activeAppTheme == AppThemeOption.FLOWER_BLOOM) "petals falling • ephemeral message" else "sent a burning message"
        if (attachmentType == AttachmentType.STICKER.name) return "sent a sticker"
        if (attachmentType == AttachmentType.VOICE.name) return "sent a voice note"
        if (attachmentType == AttachmentType.CALL.name) return if (attachmentName == CallDirection.MISSED.name) "missed voice call" else "voice call"
        if (attachmentType == AttachmentType.VIDEO.name) return if (text.isNotBlank()) "video: $text" else "sent a video"
        if (attachmentType == AttachmentType.PHOTO.name) return if (text.isNotBlank()) "photo: $text" else "sent a photo"
        if (attachmentType == AttachmentType.FILE.name) return if (text.isNotBlank()) "file: $text" else "sent a file: ${attachmentName ?: "attachment"}"
        return text
    }

    private fun formatLastSeen(lastSeenMs: Long): String {
        val now = System.currentTimeMillis()
        val diff = (now - lastSeenMs).coerceAtLeast(0L)
        val zone = ZoneId.systemDefault()
        val seenDate = Instant.ofEpochMilli(lastSeenMs).atZone(zone).toLocalDate()
        val todayDate = Instant.ofEpochMilli(now).atZone(zone).toLocalDate()
        val daysAgo = ChronoUnit.DAYS.between(seenDate, todayDate).coerceAtLeast(0L)
        val timeStr = SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date(lastSeenMs)).lowercase()

        return when {
            diff < 60_000L -> "just now"
            diff < 3_600_000L -> "${(diff / 60_000L).coerceAtLeast(1)}m ago"
            daysAgo == 0L -> "${(diff / 3_600_000L).coerceAtLeast(1)}h ago"
            daysAgo == 1L -> "$timeStr yesterday"
            daysAgo in 2L..6L -> {
                val weekday = SimpleDateFormat("EEEE", Locale.getDefault()).format(Date(lastSeenMs)).lowercase()
                "$timeStr $weekday"
            }
            else -> {
                val pattern = if (seenDate.year == todayDate.year) "MMM d" else "MMM d, yyyy"
                SimpleDateFormat(pattern, Locale.getDefault()).format(Date(lastSeenMs)).lowercase()
            }
        }
    }

    private fun chatIdFor(ownerUsername: String, otherUsername: String): String {
        return "${ownerUsername.lowercase()}::${otherUsername.lowercase()}"
    }

    private fun localMsgIdFor(ownerUsername: String, msgId: String): String {
        return "${ownerUsername.lowercase()}::$msgId"
    }

    private fun currentTimeLabel(): String {
        return SimpleDateFormat("h:mm a", Locale.getDefault()).format(Date()).lowercase()
    }

    private fun sanitizeFilename(raw: String): String {
        return raw.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(64).ifBlank { "file" }
    }

    private fun avatarColorForUsername(username: String): Color {
        if (username.equals("support", ignoreCase = true)) return Color(0xFFFFB43B)
        val palette = listOf(
            Color(0xFFB8A9E8),
            Color(0xFF82D8A7),
            Color(0xFFF38D71),
            Color(0xFFFFD152),
            Color(0xFF70D6FF),
        )
        val idx = (username.hashCode() and 0x7FFFFFFF) % palette.size
        return palette[idx]
    }

    companion object {
        @Volatile
        private var activeInstanceRef: WeakReference<MothState>? = null
        @Volatile
        private var globalActiveInstanceId: String? = null
        @Volatile
        private var globalOpenChatId: String? = null
        @Volatile
        private var globalOpenChatPeer: String? = null
        @Volatile
        private var globalIsForeground: Boolean = false
        private val globalProcessingRelayIds = ConcurrentHashMap.newKeySet<String>()

        fun getActiveInstance(): MothState? = activeInstanceRef?.get()

        fun hasActiveUiInstanceFor(username: String): Boolean {
            val active = activeInstanceRef?.get() ?: return false
            return !active.isDisposed &&
                globalActiveInstanceId == active.instanceToken &&
                active.currentUsername.equals(username, ignoreCase = true)
        }

        fun isUiForegroundFor(username: String): Boolean {
            return globalIsForeground && hasActiveUiInstanceFor(username)
        }

        fun disposeActiveUiIfPresent() {
            activeInstanceRef?.get()?.dispose()
        }

        suspend fun processIncomingRelayBatchAwait(context: Context, docs: List<DocumentSnapshot>) {
            if (docs.isEmpty()) return
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedUser = prefs.getString(KEY_LOGGED_IN_USER, "")?.trim()?.lowercase().orEmpty()
            if (savedUser.isBlank()) return

            val active = getActiveInstance()
            if (active != null && !active.isDisposed &&
                globalActiveInstanceId == active.instanceToken &&
                active.currentUsername == savedUser
            ) {
                for (doc in docs) {
                    val docId = doc.id
                    if (!globalProcessingRelayIds.add(docId)) continue
                    try {
                        val handled = active.handleIncomingRelayDoc(savedUser, doc, allowHeadless = false)
                        if (handled) {
                            doc.reference.delete().await()
                        }
                    } catch (_: Exception) {
                    } finally {
                        globalProcessingRelayIds.remove(docId)
                    }
                }
                active.flushPendingReceipts(savedUser)
                return
            }

            val tempScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val tempState = MothState(appCtx, tempScope, startLiveStreams = false)
            try {
                if (tempState.currentUsername != savedUser) return
                for (doc in docs) {
                    val docId = doc.id
                    if (!globalProcessingRelayIds.add(docId)) continue
                    try {
                        val handled = tempState.handleIncomingRelayDoc(savedUser, doc, allowHeadless = true)
                        if (handled) {
                            doc.reference.delete().await()
                        }
                    } catch (_: Exception) {
                    } finally {
                        globalProcessingRelayIds.remove(docId)
                    }
                }
                tempState.flushPendingReceipts(savedUser)
            } finally {
                tempState.dispose()
                tempScope.cancel()
            }
        }

        private fun postIncomingCallNotificationInternal(
            context: Context,
            senderHandle: String,
            body: String,
            openTarget: String,
            notifId: Int,
        ) {
            val appCtx = context.applicationContext
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    appCtx,
                    Manifest.permission.POST_NOTIFICATIONS
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            ensureFarlightNotificationChannel(nm)

            val intent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra("open_chat_user", openTarget)
            }
            val pendingIntent = PendingIntent.getActivity(
                appCtx,
                notifId,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            val peerBitmap = buildNotificationAvatarBitmap(appCtx, senderHandle)
            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val builder = NotificationCompat.Builder(appCtx, NOTIF_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_moth_notification)
                .setColor(0xFFFFB43B.toInt())
                .setLargeIcon(peerBitmap)
                .setContentTitle("@${senderHandle.trim().removePrefix("@")}")
                .setContentText(body)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_CALL)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setSound(soundUri)
                .setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE)
                .setAutoCancel(true)
                .setContentIntent(pendingIntent)
            nm.notify(notifId, builder.build())
        }

        fun postIncomingCallNotification(context: Context, caller: String, callType: CallType) {
            val clean = caller.trim().removePrefix("@").lowercase()
            if (clean.isBlank()) return
            postIncomingCallNotificationInternal(
                context = context.applicationContext,
                senderHandle = clean,
                body = "incoming voice call",
                openTarget = clean,
                notifId = clean.hashCode(),
            )
        }

        fun cancelNotificationForHandle(context: Context, target: String) {
            if (target.isBlank()) return
            val nm = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            nm.cancel(target.hashCode())
        }

        fun isChatCurrentlyOpenProcessWide(chatId: String, senderHandle: String, openTarget: String): Boolean {
            if (!globalIsForeground) return false
            val openId = globalOpenChatId
            val openPeer = globalOpenChatPeer
            val cleanSender = senderHandle.trim().removePrefix("@").lowercase()
            val cleanTarget = openTarget.trim().removePrefix("@").lowercase()
            if (!openId.isNullOrBlank()) {
                if (chatId.isNotBlank() && openId.equals(chatId, ignoreCase = true)) return true
                val openAfter = openId.substringAfter("::", openId).removePrefix("@").lowercase()
                if (cleanSender.isNotBlank() && openAfter == cleanSender) return true
                if (cleanTarget.isNotBlank() && openAfter == cleanTarget) return true
            }
            if (!openPeer.isNullOrBlank()) {
                if (cleanSender.isNotBlank() && openPeer == cleanSender) return true
                if (cleanTarget.isNotBlank() && openPeer == cleanTarget) return true
            }
            return false
        }

        suspend fun sendDirectReplyAwait(context: Context, chatId: String, replyText: String): String {
            val active = getActiveInstance()
            if (active != null && active.isLoggedIn) {
                active.sendReplyFromNotificationAwait(chatId, replyText)
                return active.currentUsername
            }
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedUser = prefs.getString(KEY_LOGGED_IN_USER, "")?.trim()?.lowercase().orEmpty()
            if (savedUser.isBlank()) return ""
            val tempScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val tempState = MothState(appCtx, tempScope, startLiveStreams = false)
            try {
                tempState.sendReplyFromNotificationAwait(chatId, replyText)
            } finally {
                tempState.dispose()
                tempScope.cancel()
            }
            return savedUser
        }

        fun ensureFarlightNotificationChannel(nm: NotificationManager) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching { nm.deleteNotificationChannel("moth_messages") }
                runCatching { nm.deleteNotificationChannel("farlight_messages_v2") }
                if (nm.getNotificationChannel(NOTIF_CHANNEL_ID) == null) {
                    val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
                    val audioAttrs = AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_NOTIFICATION_COMMUNICATION_INSTANT)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                    val channel = NotificationChannel(
                        NOTIF_CHANNEL_ID,
                        "Farlight Messages",
                        NotificationManager.IMPORTANCE_HIGH,
                    ).apply {
                        description = "Notifications for incoming Farlight messages and calls"
                        lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                        setSound(soundUri, audioAttrs)
                        enableVibration(true)
                        vibrationPattern = longArrayOf(0L, 180L, 90L, 180L)
                    }
                    nm.createNotificationChannel(channel)
                }
            }
        }

        fun ensureWishNotificationChannel(nm: NotificationManager) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                runCatching { nm.deleteNotificationChannel("farlight_wish_v1") }
                if (nm.getNotificationChannel(WISH_CHANNEL_ID) == null) {
                    val channel = NotificationChannel(
                        WISH_CHANNEL_ID,
                        "Farlight Wish",
                        NotificationManager.IMPORTANCE_LOW,
                    ).apply {
                        description = "Persistent status bar note from your paired Wish user"
                        lockscreenVisibility = android.app.Notification.VISIBILITY_PUBLIC
                        setShowBadge(false)
                        setSound(null, null)
                        enableVibration(false)
                    }
                    nm.createNotificationChannel(channel)
                }
            }
        }

        fun cancelWishPersistentNotification(context: Context) {
            val nm = context.applicationContext.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
            nm?.cancel(WISH_NOTIF_ID)
        }

        suspend fun syncWishPersistentNotification(
            context: Context,
            username: String,
            wishEnabled: Boolean,
            partnerUsername: String?,
            partnerText: String?,
        ) {
            val appCtx = context.applicationContext
            if (!wishEnabled || username.isBlank() || partnerUsername.isNullOrBlank()) {
                cancelWishPersistentNotification(appCtx)
                return
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    appCtx,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            ensureWishNotificationChannel(nm)

            val launchIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
            }
            val pendingIntent = PendingIntent.getActivity(
                appCtx,
                WISH_NOTIF_ID,
                launchIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val cleanPartner = partnerUsername.trim().removePrefix("@")
            val bodyText = partnerText?.trim()?.takeIf { it.isNotBlank() }
                ?: "waiting for @$cleanPartner to write..."
            val peerBitmap = buildNotificationAvatarBitmap(appCtx, cleanPartner)

            val notification = NotificationCompat.Builder(appCtx, WISH_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_moth_notification)
                .setColor(0xFFFFB43B.toInt())
                .setLargeIcon(peerBitmap)
                .setContentTitle("wish • @$cleanPartner")
                .setContentText(bodyText)
                .setStyle(NotificationCompat.BigTextStyle().bigText(bodyText))
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
                .setOngoing(true)
                .setAutoCancel(false)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setShowWhen(false)
                .setContentIntent(pendingIntent)
                .build()

            nm.notify(WISH_NOTIF_ID, notification)
        }

        suspend fun refreshWishNotificationFromFirestore(context: Context, username: String) {
            val appCtx = context.applicationContext
            val cleanUser = username.trim().lowercase()
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val wishEnabled = prefs.getBoolean(KEY_WISH_NOTIF_ENABLED, false)
            if (!wishEnabled || cleanUser.isBlank()) {
                cancelWishPersistentNotification(appCtx)
                return
            }
            try {
                try {
                    FirebaseApp.initializeApp(appCtx)
                } catch (_: Exception) {}
                val firestore = FirebaseFirestore.getInstance(
                    appCtx.getString(R.string.firestore_database_id)
                )
                val snap = firestore.collection("wish_pairs")
                    .whereArrayContains("users", cleanUser)
                    .get()
                    .await()
                val activeDoc = snap.documents.firstOrNull { it.getString("status") == "ACTIVE" }
                if (activeDoc == null) {
                    cancelWishPersistentNotification(appCtx)
                    return
                }
                val userA = activeDoc.getString("userA")?.trim()?.lowercase().orEmpty()
                val userB = activeDoc.getString("userB")?.trim()?.lowercase().orEmpty()
                val isUserA = cleanUser == userA
                val partner = if (isUserA) userB else userA
                val partnerText = if (isUserA) {
                    activeDoc.getString("textByUserB").orEmpty()
                } else {
                    activeDoc.getString("textByUserA").orEmpty()
                }
                syncWishPersistentNotification(
                    context = appCtx,
                    username = cleanUser,
                    wishEnabled = true,
                    partnerUsername = partner,
                    partnerText = partnerText,
                )
            } catch (_: Exception) {}
        }

        private fun renderCircularAvatarBitmap(
            avatarFile: File?,
            fallbackBgColor: Int,
            initialLetter: String,
            sizePx: Int = 128,
        ): Bitmap {
            val rawBitmap = if (avatarFile != null && avatarFile.exists()) {
                runCatching { BitmapFactory.decodeFile(avatarFile.absolutePath) }.getOrNull()
            } else null

            val output = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(output)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG)

            if (rawBitmap != null) {
                val side = minOf(rawBitmap.width, rawBitmap.height).coerceAtLeast(1)
                val xOff = (rawBitmap.width - side) / 2
                val yOff = (rawBitmap.height - side) / 2
                val square = Bitmap.createBitmap(rawBitmap, xOff, yOff, side, side)
                val scaled = Bitmap.createScaledBitmap(square, sizePx, sizePx, true)
                paint.color = 0xFFFFFFFF.toInt()
                canvas.drawCircle(sizePx / 2f, sizePx / 2f, sizePx / 2f, paint)
                paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
                canvas.drawBitmap(scaled, null, Rect(0, 0, sizePx, sizePx), paint)
                if (square !== rawBitmap) square.recycle()
                if (scaled !== square) scaled.recycle()
                rawBitmap.recycle()
            } else {
                paint.color = fallbackBgColor
                canvas.drawCircle(sizePx / 2f, sizePx / 2f, sizePx / 2f, paint)
                val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                    color = 0xFF1A1633.toInt()
                    textSize = sizePx * 0.48f
                    textAlign = Paint.Align.CENTER
                    isFakeBoldText = true
                }
                val textY = (sizePx / 2f) - ((textPaint.descent() + textPaint.ascent()) / 2f)
                canvas.drawText(initialLetter, sizePx / 2f, textY, textPaint)
            }
            return output
        }

        fun buildNotificationAvatarBitmap(context: Context, handle: String, sizePx: Int = 128): Bitmap {
            val clean = handle.trim().removePrefix("@").lowercase()
            val mediaFolder = File(context.applicationContext.filesDir, "moth_media")
            val avatarFile = File(mediaFolder, "contact_avatar_${clean}.jpg")
            val palette = intArrayOf(
                0xFFB8A9E8.toInt(),
                0xFF82D8A7.toInt(),
                0xFFF38D71.toInt(),
                0xFFFFD152.toInt(),
                0xFF70D6FF.toInt(),
            )
            val bgColor = if (clean == "support") 0xFFFFB43B.toInt()
            else palette[(clean.hashCode() and 0x7FFFFFFF) % palette.size]
            val letter = clean.firstOrNull()?.uppercase() ?: "F"
            return renderCircularAvatarBitmap(
                avatarFile = if (clean.isNotBlank()) avatarFile else null,
                fallbackBgColor = bgColor,
                initialLetter = letter,
                sizePx = sizePx,
            )
        }

        fun buildSelfNotificationAvatarBitmap(context: Context, ownerUsername: String, sizePx: Int = 128): Bitmap {
            val appCtx = context.applicationContext
            val clean = ownerUsername.trim().removePrefix("@").lowercase()
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val savedPath = if (clean.isNotBlank()) prefs.getString("${KEY_AVATAR_PATH}_$clean", null) else null
            val avatarFile = when {
                !savedPath.isNullOrBlank() && File(savedPath).exists() -> File(savedPath)
                clean.isNotBlank() -> File(File(appCtx.filesDir, "moth_media"), "contact_avatar_${clean}.jpg").takeIf { it.exists() }
                else -> null
            }
            val savedColor = prefs.getInt(KEY_AVATAR_COLOR, 0xFFB8A9E8.toInt())
            val letter = clean.firstOrNull()?.uppercase() ?: "Y"
            return renderCircularAvatarBitmap(
                avatarFile = avatarFile,
                fallbackBgColor = savedColor,
                initialLetter = letter,
                sizePx = sizePx,
            )
        }

        suspend fun postConversationNotification(
            context: Context,
            ownerUsername: String,
            chatId: String,
            openTarget: String,
            senderTitle: String,
            senderHandle: String,
            fallbackBody: String = "",
            alertOnce: Boolean = false,
        ) {
            val appCtx = context.applicationContext
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                val granted = ContextCompat.checkSelfPermission(
                    appCtx,
                    Manifest.permission.POST_NOTIFICATIONS,
                ) == PackageManager.PERMISSION_GRANTED
                if (!granted) return
            }
            val nm = appCtx.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager ?: return
            ensureFarlightNotificationChannel(nm)

            val notifId = (chatId.ifBlank { openTarget }).hashCode()
            val openIntent = Intent(appCtx, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                    Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP
                putExtra("open_chat_user", openTarget)
            }
            val openPending = PendingIntent.getActivity(
                appCtx,
                notifId,
                openIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )

            val safeTitle = senderTitle.trim().ifBlank {
                senderHandle.trim().removePrefix("@").ifBlank { "farlight" }
            }
            val previewsEnabled = appCtx
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getBoolean(KEY_NOTIF_PREVIEW, true)
            val dao = ChatDatabaseProvider.get(appCtx).mothDao()
            val chatMeta = if (chatId.isNotBlank()) runCatching { dao.getChat(chatId) }.getOrNull() else null
            val isGroupChat = chatMeta?.isGroup == true || safeTitle.contains(" • ")

            val peerBitmap = buildNotificationAvatarBitmap(appCtx, senderHandle.ifBlank { openTarget })
            val meBitmap = buildSelfNotificationAvatarBitmap(appCtx, ownerUsername)
            val mePerson = Person.Builder()
                .setKey("farlight_self_${ownerUsername.ifBlank { "me" }}")
                .setName("you")
                .setIcon(IconCompat.createWithBitmap(meBitmap))
                .build()
            val peerPerson = Person.Builder()
                .setKey("farlight_peer_${senderHandle.ifBlank { openTarget }.ifBlank { safeTitle }}")
                .setName(safeTitle)
                .setIcon(IconCompat.createWithBitmap(peerBitmap))
                .build()

            val style = NotificationCompat.MessagingStyle(mePerson)
                .setGroupConversation(isGroupChat)
            if (isGroupChat) {
                style.setConversationTitle(safeTitle)
            }

            val unreadMsgs = if (ownerUsername.isNotBlank() && chatId.isNotBlank()) {
                runCatching {
                    dao.getMessagesByChatOnce(ownerUsername, chatId)
                        .filter { !it.isDeleted && !it.senderUsername.equals(ownerUsername, ignoreCase = true) && it.status != MessageStatus.READ.name }
                }.getOrDefault(emptyList())
            } else emptyList()

            val messagesToDisplay = unreadMsgs.ifEmpty {
                if (ownerUsername.isNotBlank() && chatId.isNotBlank()) {
                    val allIncoming = runCatching {
                        dao.getMessagesByChatOnce(ownerUsername, chatId)
                            .filter { !it.isDeleted && !it.senderUsername.equals(ownerUsername, ignoreCase = true) }
                    }.getOrDefault(emptyList())
                    allIncoming.takeLast(1)
                } else emptyList()
            }

            var latestSummaryText = if (!previewsEnabled) {
                "new encrypted message"
            } else {
                fallbackBody.trim().ifBlank { "new encrypted message" }
            }

            if (messagesToDisplay.isNotEmpty()) {
                messagesToDisplay.forEach { msg ->
                    val isMine = msg.senderUsername.equals(ownerUsername, ignoreCase = true)
                    val msgPerson = if (isMine) mePerson else {
                        val msgSender = msg.senderUsername.ifBlank { safeTitle }
                        if (msgSender.equals(safeTitle, ignoreCase = true)) {
                            peerPerson
                        } else {
                            Person.Builder()
                                .setKey("farlight_peer_${msgSender.lowercase()}")
                                .setName(msgSender)
                                .setIcon(IconCompat.createWithBitmap(buildNotificationAvatarBitmap(appCtx, msgSender)))
                                .build()
                        }
                    }
                    val displayLine = if (!previewsEnabled) {
                        "new encrypted message"
                    } else {
                        when {
                            msg.attachmentType == AttachmentType.CALL.name ->
                                if (msg.attachmentName == CallDirection.MISSED.name) "missed voice call" else "voice call"
                            msg.text.isNotBlank() -> msg.text.trim()
                            msg.attachmentType == AttachmentType.PHOTO.name -> "photo"
                            msg.attachmentType == AttachmentType.VIDEO.name -> "video"
                            msg.attachmentType == AttachmentType.VOICE.name -> "voice message"
                            msg.attachmentType == AttachmentType.STICKER.name -> "sticker"
                            msg.attachmentType == AttachmentType.FILE.name ->
                                msg.attachmentName?.trim()?.takeIf { it.isNotBlank() } ?: "file"
                            else -> msg.attachmentName?.trim()?.takeIf { it.isNotBlank() } ?: "new message"
                        }
                    }
                    val msgTs = if (msg.timestamp > 0L) msg.timestamp else System.currentTimeMillis()
                    style.addMessage(displayLine, msgTs, msgPerson)
                    latestSummaryText = displayLine
                }
            } else {
                style.addMessage(latestSummaryText, System.currentTimeMillis(), peerPerson)
            }

            val remoteInput = RemoteInput.Builder(NotificationReplyReceiver.KEY_TEXT_REPLY)
                .setLabel("reply")
                .build()
            val replyIntent = Intent(appCtx, NotificationReplyReceiver::class.java).apply {
                action = NotificationReplyReceiver.ACTION_REPLY
                putExtra(NotificationReplyReceiver.EXTRA_CHAT_ID, chatId)
                putExtra(NotificationReplyReceiver.EXTRA_OPEN_TARGET, openTarget)
                putExtra(NotificationReplyReceiver.EXTRA_NOTIF_ID, notifId)
                putExtra(NotificationReplyReceiver.EXTRA_SENDER_TITLE, safeTitle)
                putExtra(NotificationReplyReceiver.EXTRA_SENDER_HANDLE, senderHandle)
                putExtra(NotificationReplyReceiver.EXTRA_INCOMING_BODY, latestSummaryText)
            }
            val replyPending = PendingIntent.getBroadcast(
                appCtx,
                notifId xor 0x4D4F,
                replyIntent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,
            )
            val replyAction = NotificationCompat.Action.Builder(
                R.drawable.ic_moth_notification,
                "reply",
                replyPending,
            )
                .addRemoteInput(remoteInput)
                .setAllowGeneratedReplies(true)
                .build()

            val soundUri = RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)
            val publicVersion = NotificationCompat.Builder(appCtx, NOTIF_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_moth_notification)
                .setColor(0xFFFFB43B.toInt())
                .setContentTitle("farlight")
                .setContentText("new encrypted message")
                .build()

            val builder = NotificationCompat.Builder(appCtx, NOTIF_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_moth_notification)
                .setColor(0xFFFFB43B.toInt())
                .setLargeIcon(peerBitmap)
                .setContentTitle(safeTitle)
                .setContentText(latestSummaryText)
                .setStyle(style)
                .addAction(replyAction)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_MESSAGE)
                .setVisibility(if (previewsEnabled) NotificationCompat.VISIBILITY_PUBLIC else NotificationCompat.VISIBILITY_PRIVATE)
                .setPublicVersion(publicVersion)
                .setOnlyAlertOnce(alertOnce)
                .setAutoCancel(true)
                .setContentIntent(openPending)
            if (alertOnce) {
                builder.setSilent(true)
            } else {
                builder.setSound(soundUri)
                builder.setDefaults(NotificationCompat.DEFAULT_SOUND or NotificationCompat.DEFAULT_VIBRATE)
            }

            if (!alertOnce && isChatCurrentlyOpenProcessWide(chatId, senderHandle, openTarget)) {
                listOf(chatId, openTarget, senderHandle).filter { it.isNotBlank() }.forEach {
                    nm.cancel(it.hashCode())
                }
                return
            }

            nm.notify(notifId, builder.build())
        }

        private val BOT_TRUTHS = listOf(
            "What is a secret hobby nobody in your contacts knows about?",
            "Who was the last person you searched for online?",
            "What message did you type out recently and delete before sending?",
            "What is the pettiest reason you stopped talking to someone?",
            "If everyone in this chat read your camera roll, which photo would be hardest to explain?",
            "What is one thing you pretend to understand just to fit in?",
            "Have you ever blamed someone else for something you definitely did?",
            "What is your most irrational 2am fear?",
            "What is the weirdest dream you remember vividly?",
            "If you had to delete every app except three, which three stay?",
            "What compliment do you still think about years later?",
            "What's the biggest lie you told to get out of plans?",
        )

        private val BOT_DARES = listOf(
            "Send a voice note saying 'the lantern has landed' in this chat.",
            "Draw the weirdest pixel sticker you can in 15 seconds and send it here.",
            "Speak only in questions for the next two minutes.",
            "Type a dramatic 2-sentence review of your favorite snack and send it here.",
            "Describe your entire day using only 4 words and no punctuation.",
            "Change your lantern bio for the rest of tonight.",
            "Send the most recent meme or photo you saved in your gallery.",
            "Rate the other person's last reply honestly out of 10 with zero explanation.",
            "Record a 5-second voice note humming a random song without saying the name.",
            "Tell a completely made-up fun fact as convincingly as possible.",
        )

        private const val PREFS_NAME = "moth_session_prefs"
        private const val KEY_LOGGED_IN_USER = "logged_in_username"
        private const val KEY_AVATAR_COLOR = "user_avatar_color"
        private const val KEY_AVATAR_PATH = "user_avatar_path"
        private const val KEY_USER_BIO = "user_bio"
        private const val KEY_CUSTOM_REACTIONS = "custom_reaction_emojis"
        private val DEFAULT_REACTIONS = listOf("❤️", "🔥", "😂", "😮", "😢", "👍", "✨")
        private const val KEY_SCREENSHOT_BLOCK = "pref_screenshot_blocking"
        private const val KEY_HIDE_TYPING = "pref_hide_typing"
        private const val KEY_DISABLE_READ_RECEIPTS = "pref_disable_read_receipts"
        private const val KEY_FONT_SCALE = "pref_font_scale"
        private const val KEY_UI_FONT_SCALE = "pref_ui_font_scale"
        private const val KEY_FCM_TOKEN = "pref_fcm_token"
        private const val KEY_APP_FONT = "pref_app_font"
        private const val KEY_APP_THEME = "pref_app_theme"
        private const val KEY_APP_LOCK_ENABLED = "pref_app_lock_enabled"
        private const val KEY_APP_LOCK_PIN_HASH = "pref_app_lock_pin_hash"
        private const val KEY_MSG_NOTIF = "pref_msg_notifications"
        private const val KEY_CALL_NOTIF = "pref_call_notifications"
        private const val KEY_NOTIF_PREVIEW = "pref_notif_previews"
        private const val KEY_SAVE_MEDIA_DEFAULT = "pref_save_media_default"
        private const val KEY_SAVE_MEDIA_USER_PREFIX = "pref_save_media_user_"
        private const val KEY_PENDING_RECEIPTS = "pref_pending_receipts"
        private const val KEY_FARLIGHT_DAY_KEY = "pref_farlight_usage_day"
        private const val KEY_FARLIGHT_SECONDS = "pref_farlight_usage_sec"
        private const val KEY_WISH_NOTIF_ENABLED = "pref_wish_notif_enabled"
        private const val KEY_PUSH_RELAY_URL = "pref_push_relay_url"
        private const val DEFAULT_PUSH_RELAY_URL = ""
        const val NOTIF_CHANNEL_ID = "farlight_messages_v3"
        const val WISH_CHANNEL_ID = "farlight_wish_v2"
        const val WISH_NOTIF_ID = 44029
        private const val BURN_STEP_MS = 1500L
        private const val BURN_DURATION_MS = 10 * BURN_STEP_MS
        private const val MAX_RELAY_ATTACHMENT_BYTES = 600 * 1024
        private const val INLINE_RELAY_THRESHOLD_BYTES = 450 * 1024
        private const val CHUNK_RELAY_BYTES = 450 * 1024
        private const val MAX_VIDEO_SIZE_BYTES = 70L * 1024L * 1024L
        private const val MAX_AVATAR_BYTES = 150 * 1024

        private val pushHttpClient: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(6, TimeUnit.SECONDS)
                .readTimeout(8, TimeUnit.SECONDS)
                .writeTimeout(6, TimeUnit.SECONDS)
                .build()
        }

        private val pushMediaType = "application/json; charset=utf-8".toMediaType()

        fun resolvePushRelayUrl(context: Context): String {
            val saved = context.applicationContext
                .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .getString(KEY_PUSH_RELAY_URL, null)
                ?.trim()
                .orEmpty()
            return when {
                saved.startsWith("https://") || saved.startsWith("http://") -> saved
                DEFAULT_PUSH_RELAY_URL.startsWith("https://") || DEFAULT_PUSH_RELAY_URL.startsWith("http://") -> DEFAULT_PUSH_RELAY_URL
                else -> ""
            }
        }

        fun triggerExternalPushRelayAsync(context: Context, payload: JSONObject) {
            val appCtx = context.applicationContext
            val url = resolvePushRelayUrl(appCtx)
            if (url.isBlank()) return
            CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
                try {
                    val req = Request.Builder()
                        .url(url)
                        .post(payload.toString().toRequestBody(pushMediaType))
                        .build()
                    pushHttpClient.newCall(req).execute().use { /* consume & close */ }
                } catch (_: Exception) {}
            }
        }

        fun fcmTopicForUser(username: String): String {
            val clean = username.trim().removePrefix("@").lowercase()
                .replace(Regex("[^a-zA-Z0-9_.~%-]"), "_")
            return "moth_user_${clean.ifBlank { "unknown" }}"
        }

        suspend fun persistFcmToken(context: Context, token: String) {
            if (token.isBlank()) return
            val appCtx = context.applicationContext
            val prefs = appCtx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            prefs.edit().putString(KEY_FCM_TOKEN, token).apply()
            val savedUser = prefs.getString(KEY_LOGGED_IN_USER, "")?.trim()?.lowercase().orEmpty()
            if (savedUser.isBlank()) return
            try {
                FirebaseApp.initializeApp(appCtx)
            } catch (_: Exception) {}
            try {
                val topic = fcmTopicForUser(savedUser)
                FirebaseMessaging.getInstance().subscribeToTopic(topic).await()
                val firestore = FirebaseFirestore.getInstance(
                    appCtx.getString(R.string.firestore_database_id)
                )
                firestore.collection("users").document(savedUser).set(
                    mapOf(
                        "fcmToken" to token,
                        "fcmTopic" to topic,
                        "fcmUpdatedAt" to FieldValue.serverTimestamp(),
                    ),
                    SetOptions.merge(),
                ).await()
            } catch (_: Exception) {}
        }
    }

    private suspend fun syncFcmRegistration(username: String) {
        if (username.isBlank()) return
        val topic = fcmTopicForUser(username)
        try {
            FirebaseMessaging.getInstance().subscribeToTopic(topic).await()
        } catch (_: Exception) {}
        try {
            val token = FirebaseMessaging.getInstance().token.await()
            if (!token.isNullOrBlank()) {
                prefs.edit().putString(KEY_FCM_TOKEN, token).apply()
                db.collection("users").document(username).set(
                    mapOf(
                        "fcmToken" to token,
                        "fcmTopic" to topic,
                        "fcmUpdatedAt" to FieldValue.serverTimestamp(),
                    ),
                    SetOptions.merge(),
                ).await()
            }
        } catch (_: Exception) {}
    }

    private data class CachedFcmToken(val token: String, val fetchedAtMs: Long)
    private val recipientFcmTokenCache = ConcurrentHashMap<String, CachedFcmToken>()

    private suspend fun resolveRecipientFcmToken(recipient: String): String? {
        val clean = recipient.trim().removePrefix("@").lowercase()
        if (clean.isBlank() || clean == "support") return null
        val now = System.currentTimeMillis()
        recipientFcmTokenCache[clean]?.let { cached ->
            if ((now - cached.fetchedAtMs) < 120_000L) return cached.token
        }
        return try {
            val snap = db.collection("users").document(clean).get().await()
            val token = snap.getString("fcmToken")?.trim().orEmpty()
            if (token.isNotBlank()) {
                recipientFcmTokenCache[clean] = CachedFcmToken(token, now)
                token
            } else null
        } catch (_: Exception) {
            null
        }
    }
}
