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
```

`gradle.sh` allows one build at a time across checkouts. Linking and running the iOS app needs a Mac with Xcode and XcodeGen; see [docs/INSTALL_IPHONE.md](docs/INSTALL_IPHONE.md).

## Rules

- Signed-in playback works as on desktop: the listener's own session, no token forging.
- Cookies, tokens and stream URLs never reach logs, error text, backups or plain files.
- Requests to YouTube are sequential and modest. Tests use saved fixtures with no account data.
- Tide is MIT. Do not copy code from GPL players.
