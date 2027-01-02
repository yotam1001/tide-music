# Casting

Tide speaks the Cast protocol (CASTV2) itself, in `shared/src/commonMain/kotlin/tide/cast`, instead of adding Google's
closed SDK. The code is Tide's own; the format follows Chromium's `cast_channel.proto` (BSD) and was checked against the
descriptions in node-castv2 and pychromecast (MIT). Nothing was copied.

| File | What it does |
| --- | --- |
| `CastMessage`, `CastLink` | messages, answers to questions, heartbeat |
| `CastSession` | Google's Default Media Receiver on one device, its volume, making a lost connection again |
| `CastSongs`, `CastServer` | where a device gets a song: from YouTube by itself, or from the phone |
| `CastEngine` | an `AudioEngine` that plays on the device and keeps the next song in the device's queue |
| `HandoverEngine` | stands between the queue and the phone or the device |
| `Casting` | what the interface uses |
| `Platform` | what each phone supplies: finding devices, sockets, staying awake |

**Where the sound comes from.** YouTube binds an address to whoever asked. With an IPv4 address the device is told to
fetch the song itself; if it is refused, the phone serves this song and the following ones. With an IPv6 address, and for
downloads, the phone serves from the start. Its server listens only while casting, only on the phone's address on the
local network, and knows only random names.

**What stays on the phone.** Crossfade, equalizer, even volume and skipped silence. Whoever follows a Jam listens on the
phone; whoever leads one may cast.

**Trying it.** `adb shell setprop log.tag.TideCast DEBUG` says which way each song took. On an emulator
`adb shell setprop debug.tide.cast 10.0.2.2:8009` adds "Test device"; the phone then offers its songs on 127.0.0.1, so
`adb forward tcp:PORT tcp:PORT` with the port from the log lets the computer fetch them.

## iPhone: to finish on a Mac

Everything is in `shared/src/iosMain/kotlin/tide/cast/IosCast.kt`, plus small changes in `IosTide` and `IosAudioEngine`
(`elsewhere`, `rest`). To check on a phone; the simulator doesn't ask for the local network:

1. The first time the list opens, iOS asks for the local network. Refuse once: the list must say so (`DENIED`).
2. Devices appear with names and kinds from their TXT records.
3. Connecting accepts the self-signed certificate (`sec_protocol_options_set_verify_block`).
4. `localAddress` is the phone's IPv4 address on Wi-Fi, without the port, and the device can fetch a downloaded song.
5. `SilentSound`: lock the phone for ten minutes while a device plays. The queue must go on, and the lock screen must
   show the song and obey. Without the silence iOS suspends Tide within seconds, and the device stops after the song it
   holds next.
6. Play a video in another app meanwhile: the silence mixes itself in. Whether iOS lets an app in the background do that
   is not known. If not, Tide sleeps, and catches up when it is opened.
7. Volume buttons change the phone, not the device. iOS has no public way around that; the list has a slider.

## When Android's target moves to 37

It then needs `ACCESS_LOCAL_NETWORK`, asked for when the list opens; without it connections to devices time out.
