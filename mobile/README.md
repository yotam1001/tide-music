# Tide for phones

Android and iOS from one Kotlin Multiplatform project. Preview; not released.

| Path | Holds |
| --- | --- |
| `shared/src/commonMain` | Models, YouTube Music client, queue logic and every screen (Compose) |
| `shared/src/androidMain` | Media3 audio, media session, downloads, Keystore, sign-in window |
| `shared/src/iosMain` | AVFoundation audio, Now Playing, Keychain, sign-in window |
| `shared/src/jvmMain`, `jvmTest` | Tests and screen renders without a phone. Never shipped |
| `androidApp` | The Android app shell |
| `iosApp` | The Xcode shell, generated with XcodeGen from `project.yml` |

`model/`, `data/Music.kt`, `player/Playback.kt` and `AppGraph.kt` are the contracts between the parts.

## Build

Needs JDK 21 and an Android SDK named in `local.properties` (`sdk.dir=…`). Run from the repository root:

```sh
mobile/scripts/gradle.sh :shared:jvmTest              # shared tests
mobile/scripts/gradle.sh :androidApp:assembleDebug    # Android app
mobile/scripts/gradle.sh :shared:compileKotlinIosArm64  # type-checks the iOS code on any PC
mobile/scripts/ios-simulator.sh                       # Mac: audio tests, then the app in a simulator
mobile/scripts/install-iphone.sh                      # Mac: sign and install on your iPhone
mobile/scripts/install-iphone.sh --keep-fresh         # the same, and renewed by itself every few days
mobile/scripts/install-iphone.sh --updates            # the same, and newer versions install by themselves
```

`gradle.sh` allows one build at a time across checkouts. Linking and running the iOS app needs a Mac with Xcode and XcodeGen; see [docs/INSTALL_IPHONE.md](docs/INSTALL_IPHONE.md).

## In a car (Android Auto)

Tide shows up in Android Auto as a music app with Home, Playlists, Liked songs and Downloads, plus search and "Play … on Tide". Sign in on the phone first. Downloads play without a connection.

Android Auto hides apps that did not come from a store. For an APK you installed yourself, turn on its developer setting once:

1. On the phone open Settings > Apps > See all apps > Android Auto > Advanced > Additional settings in the app. Menu names differ a little between phones.
2. Near the bottom, under About, tap **Version**, then tap **Version and permission info** 10 times. Accept "Allow development settings?".
3. Open the overflow menu (three dots) > **Developer settings** and turn on **Unknown sources**.
4. Connect the phone to the car again. If Tide is missing, check **Customize launcher** in the Android Auto settings.

Google documents [steps 1 and 2](https://developer.android.com/training/cars/testing#developer-mode) and says the setting [applies to media apps](https://developer.android.com/training/cars/testing). It does not spell out the menu labels in steps 3 and 4.

The browse logic is `CarLibrary.kt` in `commonMain` (tested in `CarLibraryTest`); `PlaybackService`, `CarItems` and `CarArtwork` hand it to Android. To check it without a car, follow [docs/ANDROID_AUTO_CHECKLIST.md](docs/ANDROID_AUTO_CHECKLIST.md).

## YouTube links (Android)

Share a song, album, playlist or artist from YouTube or YouTube Music to Tide. To open links in Tide directly, allow them once under Settings > Apps > Tide > Open by default. `parseLink` in `commonMain` decides what a link may be; `OpenActivity` takes it in.

## Rules

- Signed-in playback works as on desktop: the listener's own session, no token forging.
- Cookies, tokens and stream URLs never reach logs, error text, backups or plain files.
- Requests to YouTube are sequential and modest. Tests use saved fixtures with no account data.
- Tide is MIT. Do not copy code from GPL players.
