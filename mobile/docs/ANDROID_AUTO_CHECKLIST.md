# Android Auto check with the Desktop Head Unit

Not yet run. Needs a phone with Android Auto and Tide installed, Tide signed in, one playlist of more than 100 songs and two downloaded songs. [Google's guide](https://developer.android.com/training/cars/testing/dhu).

## Start

1. Android Studio > SDK Manager > SDK Tools: install **Android Auto Desktop Head Unit Emulator**.
2. Turn on Android Auto's developer settings and **Unknown sources** (see the [README](../README.md#in-a-car-android-auto)).
3. Android Auto settings > overflow menu > **Start head unit server**. Check that **Add new cars to Android Auto** is on, and unlock the phone.
4. On the PC:

```sh
adb forward tcp:5277 tcp:5277
cd "$ANDROID_HOME/extras/google/auto"
./desktop-head-unit          # desktop-head-unit.exe on Windows
```

## Check

| # | Do | Expect |
| --- | --- | --- |
| 1 | Open Tide after force-stopping it on the phone | Four tabs with icons: Home, Playlists, Liked songs, Downloads |
| 2 | Look at Home, Playlists and a playlist | Every cover loads. Home and Playlists are covers under headings; songs are rows |
| 3 | Choose the third song of the long playlist, open the queue | That song plays; the queue grows past 100 songs; queue covers load |
| 4 | Choose Shuffle on a playlist | A random song from it plays |
| 5 | Like, shuffle, repeat in the player | Each icon changes, and the phone agrees. A liked song appears in Liked songs |
| 6 | Next, previous, seek, pause | They act on the whole queue |
| 7 | Search for an artist | Songs first, then artists, albums and playlists; each opens or plays |
| 8 | `mic begin` in the DHU console: "Play (artist) on Tide", "Play (album) on Tide", "Play music on Tide" | The named thing plays; the last carries on with the queue, or starts liked songs |
| 9 | Ask for something that does not exist | A short message, and what was playing goes on |
| 10 | Flight mode: open Downloads, play; then Home | Downloads play. Home shows an error, and works again once online |
| 11 | Switch account on the phone while Liked songs is open | The list becomes the new account's |
| 12 | Sign out on the phone, open Playlists | "Open Tide on your phone and sign in". Downloads still play |
| 13 | Close the DHU while playing, start it again | The last song and position are offered; nothing plays by itself |
| 14 | In a real car: a call or navigation prompt during a song | Music pauses or dips, then returns |

Afterwards: `adb forward --remove tcp:5277`.
