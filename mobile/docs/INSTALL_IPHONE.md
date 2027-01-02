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

### Keep it from expiring

```sh
mobile/scripts/install-iphone.sh --keep-fresh
```

installs Tide and leaves a small background job on the Mac. Every half hour it looks whether fewer than four
days are left. If so, it gets a new seven-day profile from Apple, signs the same Tide with it and installs it
over the old one. Songs, settings and sign-in stay.

- The Mac has to be on and **unlocked** now and then, as Xcode can't use your Apple ID behind the lock screen. The
  iPhone has to be on the cable or on the same Wi-Fi; Wi-Fi needs it to have been connected and trusted once.
- It waits while the Mac is on battery or nearly full, and while Tide is open on the iPhone. With under two days
  left it no longer waits for the charger and, if it still can't renew, shows one notification. On the last day it renews
  even if Tide is open.
- If you delete Tide from the iPhone, it stays deleted.
- If Apple wants you to sign in again, do that in **Xcode → Settings → Accounts**.

`mobile/scripts/renew-iphone.sh --status` shows the version and commit, the expiry date and the last log lines, `--now` renews at once.
`mobile/scripts/install-iphone.sh --stop-keeping` ends it and removes everything it kept on the Mac.

### Update it by itself

```sh
mobile/scripts/install-iphone.sh --updates
```

does all of the above, and the same job also installs newer versions of Tide. If Tide is already kept fresh,
`mobile/scripts/renew-iphone.sh --updates` turns it on without installing anything now.

- It only takes commits that are in `feat/mobile` of this repository and whose **Mobile iOS** checks on GitHub passed.
  The Mac then runs that code to build it, so turn this on only if you trust the repository.
- It builds in its own copy of the source, in `~/Library/Caches/com.tidemusic.renew-iphone`, one build at a time and at
  low priority. It waits for the charger and for 8 GB of free space.
- It installs once the iPhone is reachable and Tide isn't playing. Songs, settings and sign-in stay, and the new version
  is the one that is renewed from then on.
- If a build or an install fails, the version you have stays and is still renewed. It tries again later, without
  notifications; `--status` says since when it has been failing.
- Each update also brings the version of this script that belongs to it.
- A build you made yourself from a commit that isn't in `feat/mobile` is left alone.

`--status` also shows when it last looked and what an update is waiting for.
`mobile/scripts/renew-iphone.sh --no-updates` turns updates off; renewing goes on.

### Limits of a free Apple ID

- The app stops opening after 7 days. Run the script again, or let the Mac do it with `--keep-fresh`.
- At most three apps installed this way on one iPhone.
- Your copy gets its own app id, `com.tidemusic.mobile.<your team>`. Set `TIDE_BUNDLE_ID` to choose another,
  and keep using the same one: a new id is a new, empty app.

A paid Apple Developer account removes the first two limits. Tide does not need one.

## Open YouTube Music links in Tide

iOS only hands `https` links to the app of the site's owner. Tide opens the same link with `tide:` in front, and a
shortcut can add that for you. In **Shortcuts** make a new one, turn on **Show in Share Sheet** for URLs, add
**Open URLs** and enter `tide:` followed by **Shortcut Input**. Then share a song from YouTube Music and choose it.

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
