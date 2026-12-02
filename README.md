# Farlight

Farlight is an Android messaging app built with Kotlin and Jetpack Compose, featuring SQLCipher-encrypted local storage, Firestore-backed relay messaging, WebRTC voice calls, and a Cloudflare Worker push relay for Firebase Cloud Messaging.

## Features

- **1-on-1 & Group Messaging**: Real-time chat via Firestore relay (`MothState`), swipe-to-reply, message editing, deletion, forwarding, pinning, starring, custom emoji reactions, in-chat search, and WhatsApp-style day dividers with a floating scroll date indicator.
- **Ephemeral & View-Once Messages**: Disappearing ember messages with burn-down traces and view-once photo/video/voice/file cards.
- **Rich Media & Audio**: In-app photo crop/rotate, Media3 video trimming/muting and playback, voice notes with waveform playback, custom stickers, and file attachments.
- **Voice Calling**: Peer-to-peer WebRTC audio calls (`stream-webrtc-android`) using Firestore SDP/ICE signaling (`WebRtcCallManager`).
- **Notifications**:
  - `MessagingStyle` grouped notifications with inline Direct Reply (`NotificationReplyReceiver`), custom notification channels (`farlight_messages_v3`), and lockscreen visibility handling.
  - Background delivery via FCM (`MothFcmService`) triggered by `push-worker/worker.js` (FCM HTTP v1 without requiring Firebase Blaze), plus a `WorkManager` periodic sync fallback (`MothBackgroundSync`).
- **Built-in Activities & Utilities**:
  - **Wordle** and **Truth or Dare** mini-games (with an in-chat Truth or Dare turn card).
  - **Shared Notes** paired with a contact.
  - **Screentime** sharing (using Android `PACKAGE_USAGE_STATS` with per-contact permission approval).
  - **Wish** paired status note backed by a persistent notification (`farlight_wish_v2`).
- **Privacy & Personalization**:
  - Local database encrypted with Room + SQLCipher (`net.zetetic:android-database-sqlcipher`).
  - Optional PIN app lock and screenshot blocking (`FLAG_SECURE`).
  - Two themes (`lighting lanterns` dark night palette and `flowers blooming` light palette), switchable launcher icons (`LauncherDay` / `LauncherNight`), and 17 bundled pixel/sans Google Fonts.

## Tech Stack

- **Language & UI**: Kotlin `2.0.21`, Jetpack Compose (`compose-bom:2024.10.01`), Material 3
- **DI**: Hilt (`2.52`) + KSP
- **Local Storage**: Room (`2.6.1`) + SQLCipher (`4.5.4`)
- **Backend & Push**: Firebase Firestore (named database), Firebase Auth, Firebase Messaging (`firebase-bom:33.7.0`), WorkManager (`2.10.0`), OkHttp (`4.12.0`)
- **Media & Calls**: Media3 (`1.5.1` ExoPlayer & Transformer), Coil (`2.7.0`), Stream WebRTC (`1.2.2`)
- **Push Relay**: Zero-dependency Cloudflare Worker (`push-worker/worker.js`) using Web Crypto RS256 JWT signing for FCM HTTP v1
- **SDK Targets**: `minSdk 26`, `targetSdk 35`, `compileSdk 35`, Java 17

## Project Structure

```text
├── app/src/main/
│   ├── AndroidManifest.xml
│   ├── java/com/example/chatapp/
│   │   ├── ChatApp.kt                         # Application & Hilt entry point
│   │   ├── MainActivity.kt                    # Edge-to-edge host, screen routing, app lock & call overlay
│   │   ├── crypto/MessageCrypto.kt            # Crypto abstraction hook
│   │   ├── data/
│   │   │   ├── local/ChatDatabase.kt          # Room + SQLCipher entities & DAOs
│   │   │   ├── CompositeChatRepository.kt
│   │   │   ├── FirestoreChatRepository.kt
│   │   │   ├── LocalAuthRepository.kt
│   │   │   └── LocalChatRepository.kt
│   │   ├── di/                                # Hilt modules
│   │   ├── domain/                            # Core models & repository interfaces
│   │   └── ui/
│   │       ├── auth/                          # LoginScreen, LoginViewModel
│   │       ├── calls/                         # MothCallsUi, WebRtcCallManager
│   │       ├── chat/                          # ChatScreen, ChatScreenHeaderAndFeed, media composer & player
│   │       ├── chatlist/                      # ChatListScreen, ChatListViewModel
│   │       ├── components/                    # Stepped pixel UI primitives & custom icons
│   │       ├── moth/                          # MothState, MothFcmService, MothBackgroundSync, MothMiniGame, Wish & stickers
│   │       ├── settings/                      # SettingsScreen
│   │       └── theme/                         # Theme palettes & bundled fonts
│   └── res/                                   # Drawables, adaptive icons, bundled TTF fonts, XML configs
├── push-worker/
│   ├── worker.js                              # Cloudflare Worker for FCM HTTP v1 pushes
│   └── wrangler.toml                          # Worker config
├── firestore.rules                            # Firestore security rules
├── firebase.json                              # Firebase emulator & named DB config
└── build.gradle.kts / settings.gradle.kts     # Gradle configuration (rootProject.name = "Farlight")
```

## Setup & Build

### 1. Android App

1. Place your `google-services.json` in `app/` and ensure `firestore_database_id` in Android resources matches your Firestore database ID.
2. Open the project in Android Studio (AGP `8.7.2`, JDK 17) or build from the command line:

```bash
gradle :app:assembleDebug
```

3. Run local JVM / Robolectric unit tests:

```bash
gradle :app:testDebugUnitTest
```

### 2. Push Relay Worker (`push-worker/`)

To enable background FCM pushes for messages, incoming calls, and Wish updates without Firebase Cloud Functions:

1. Deploy `push-worker/` with Wrangler:
   ```bash
   cd push-worker
   npx wrangler deploy
   ```
2. Add the secret `FIREBASE_SERVICE_ACCOUNT_JSON` (your Firebase service account JSON key) in Cloudflare Worker Settings -> Variables & Secrets.
3. Set the deployed Worker URL in Firestore at `app_config/push` (`relayUrl` field) so clients pick it up automatically.

## License

See [LICENSE](LICENSE) for details.
