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

## Without a Mac

Use [AltStore Classic](https://altstore.io) or [SideStore](https://sidestore.io). They sign apps with your
Apple ID and renew them from the phone.

1. Set up AltStore or SideStore by its own guide.
2. Get `Tide.ipa`: open a successful **Mobile iOS** run in the repository's Actions tab and download
   `tide-ios-unsigned` (needs a GitHub account). Unzip it once.
3. Open `Tide.ipa` in AltStore or SideStore.

The file is unsigned, so iOS will not install it directly. The same 7-day and three-app limits apply, and
AltStore or SideStore itself counts as one of the three.
