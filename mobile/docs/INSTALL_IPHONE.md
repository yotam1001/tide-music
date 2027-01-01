# Put Tide on your iPhone

Apple lets you install your own build with a free Apple ID. It works for **7 days**, then you run the
same command again. Your downloads and sign-in stay.

## With a Mac

Once:

1. Install **Xcode** from the App Store (free, about 12 GB). Open it and let it install the **iOS** platform.
2. In Xcode: **Settings → Accounts → +** and sign in with your Apple ID.
3. Install the two other tools with [Homebrew](https://brew.sh): `brew install openjdk@21 xcodegen`
4. Connect the iPhone with a cable, unlock it and tap **Trust**.
5. On the iPhone turn on **Settings → Privacy & Security → Developer Mode**. It restarts.

Then, from the repository:

```sh
mobile/scripts/install-iphone.sh
```

The first time, the iPhone refuses to open Tide until you trust yourself: **Settings → General →
VPN & Device Management →** your Apple ID **→ Trust**.

The script tells you what is missing if a step was skipped. `--build-only` signs without installing.

### Limits of a free Apple ID

- The app stops opening after 7 days. Run the script again.
- At most three apps installed this way on one iPhone.
- Your copy gets its own app id, `com.tidemusic.mobile.<your team>`. Set `TIDE_BUNDLE_ID` to choose another,
  and keep using the same one: a new id is a new, empty app.

A paid Apple Developer account removes the first two limits. Tide does not need one.

## In the car (CarPlay)

**With any build, also from a free Apple ID.** Start a song in Tide on the iPhone, then connect it to the car.
The music plays through the car. CarPlay's **Now Playing** screen shows the song and its cover, and the steering
wheel and Siri ("next song", "pause") control it. Playback pauses when the iPhone leaves the car. Tide has no icon
on the car's screen, so choose what to play on the iPhone before you drive.

**Tide's own icon and lists** (Home, Playlists, Liked songs, Downloads) need permission from Apple:

1. Join the paid Apple Developer Program.
2. Ask for the **CarPlay audio** entitlement at [developer.apple.com/carplay](https://developer.apple.com/carplay)
   and accept the addendum. Apple decides, and may refuse.
3. Once granted, register an app id of your own, switch the CarPlay audio capability on for it, and make a
   development provisioning profile that includes this iPhone. Install the profile in Xcode.
4. Build with `TIDE_CARPLAY=YES TIDE_TEAM=<team> TIDE_BUNDLE_ID=<that id> mobile/scripts/install-iphone.sh`.
   If automatic signing does not pick up the entitlement, open `mobile/iosApp/Tide.xcodeproj`, choose the
   profile under **Signing & Capabilities**, set `TIDE_CARPLAY` to `YES` in the build settings and run it from there.

Leave `TIDE_CARPLAY` alone otherwise: a free Apple ID cannot sign that entitlement, and the build would fail.

## Without a Mac

Use [AltStore Classic](https://altstore.io) or [SideStore](https://sidestore.io). They sign apps with your
Apple ID and renew them from the phone.

1. Set up AltStore or SideStore by its own guide.
2. Get `Tide.ipa`: open a successful **Mobile iOS** run in the repository's Actions tab and download
   `tide-ios-unsigned` (needs a GitHub account). Unzip it once.
3. Open `Tide.ipa` in AltStore or SideStore.

The file is unsigned, so iOS will not install it directly. The same 7-day and three-app limits apply, and
AltStore or SideStore itself counts as one of the three.
