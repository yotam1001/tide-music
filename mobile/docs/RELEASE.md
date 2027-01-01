# Releasing Tide for phones

Nothing here runs by itself. A release needs the owner's approval each time.

1. Raise `versionName` in `androidApp/build.gradle.kts` (the version code follows from it; each part stays below 100)
   and `MARKETING_VERSION` in `iosApp/project.yml`.
2. Push, and wait until "Mobile Android" and "Mobile iOS" are green for that exact commit.
3. Download `tide-android-unsigned` from that run and sign it where the maintainer's key is:
   `mobile/scripts/sign-android.sh androidApp-release-unsigned.apk Tide-1.2.3.apk`. Write down its SHA-256.
4. On a real phone or the emulator, install it over the previous release: still signed in, downloads there, a song
   plays, lyrics move, a download finishes, playback goes on with the screen off. Then the
   [Android Auto checklist](ANDROID_AUTO_CHECKLIST.md) if car code changed.
5. Publish a GitHub release tagged `phone-v1.2.3` with the APK and its SHA-256. The app looks for exactly this tag to
   say that a newer Tide is out. Drafts and pre-releases are never announced.
   Don't mark it as the latest release: that one belongs to desktop Tide, whose updater reads it.

The signing key can't be replaced: without it nobody can update the app they have. Keep a copy off this computer.

iPhone: there is no App Store release. Its rules ask for the music service's permission. Listeners build and sign the
app themselves, see [INSTALL_IPHONE.md](INSTALL_IPHONE.md).
