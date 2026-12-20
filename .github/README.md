# SmartTube Piped

An unofficial fork of [SmartTube](https://github.com/yuliskov/SmartTube) that syncs your
subscriptions and playlists with a [Piped](https://github.com/TeamPiped/Piped) account, so the TV,
your phone ([LibreTube](https://github.com/libre-tube/LibreTube)) and the Piped web page share the
same channels and playlists, without a Google account.

Everything else is stock SmartTube. This fork follows SmartTube's **beta** releases (which get
YouTube fixes first) as well as its stable ones, and is rebuilt automatically when a new one comes out.

> Not affiliated with SmartTube or Piped. Please report problems with the sync here, not to the
> SmartTube project.

## Install

1. Download the APK for your device from the [latest release](../../releases/latest).
   Most Android TV boxes (NVIDIA Shield, Chromecast with Google TV, Fire TV 4K) use
   `arm64-v8a`; if unsure, use `armeabi-v7a`.
2. Install it with your usual sideloading tool. It is a separate app called **SmartTube Piped**
   and installs next to the official SmartTube, which keeps working as before.

Updates arrive through SmartTube's built-in updater, from this repository's releases.

## Set up the sync

1. Don't sign in to a Google account in SmartTube Piped. The sync uses SmartTube's local
   subscriptions and playlists, which it only uses when no Google account is signed in.
2. Open **Settings → Piped sync → Log in to a Piped server** and enter your Piped **API** URL
   (for example `https://pipedapi.example.com`), username and password.

The first sync merges both lists and never removes anything. After that:

- Subscribing or unsubscribing on the TV reaches Piped within about a minute.
- Changes made in Piped (web page, LibreTube) reach the TV at app start, every 30 minutes,
  or right away with **Settings → Piped sync → Sync now**.

Playlists you create in SmartTube Piped sync the same way: creating, renaming and deleting
playlists, and adding and removing videos. Saved YouTube playlists stay on the TV only. A
playlist that exists on both sides with the same name is merged on the first sync. Video order
isn't synced: new videos go to the top on the TV and to the end in Piped.

Videos you watch on the TV are added to your Piped watch history, one way: within a minute
while the app is open, for videos watched past the first 10 seconds. This needs a Piped backend
with the watch history endpoints of [youtube-sync](https://github.com/dcdude71/youtube-sync)
(patch 0003); on a standard Piped instance it does nothing. History from Piped is not shown on
the TV, and playback positions are not synced.

**Proposed Categories** is a sidebar section with themes learned from your watch history, each
row holding videos you haven't watched yet. It needs the themes service of
[youtube-sync](https://github.com/dcdude71/youtube-sync) next to your Piped backend. The section
loads the themes each time you open it. To drop a theme, long-press one of its videos and choose
**Hide**: a new theme takes its place.

The Piped API must be reachable without an extra login page in front of it (such as Cloudflare
Access): the app only sends Piped's own login token.

## How it works

The fork is kept small so it can follow upstream with little effort:

- `common/src/main/java/.../common/piped/`: the Piped API client, the sync and the settings
  screen. The sync is a three-way merge of the TV's list, the Piped list and the list after the
  last sync, so it knows which side added or removed a channel, playlist or video.
- A few single lines in upstream files: the settings entry, the start-up hook, the `stpiped`
  build variant (own app id, name and update URL), and the Proposed Categories section and its
  Hide menu entry.
- `.github/workflows/piped-release.yml`: daily, checks for a new upstream release (beta or stable),
  rebases the fork onto it, builds the signed APKs and publishes them with the update manifest.

Build locally with JDK 17: `./gradlew :smarttubetv:assembleStpipedDebug`.

## License

MIT, like SmartTube. Copyright (c) 2020-present yuliskov; Piped sync additions by dcdude71.
See [LICENSE](../LICENSE).
