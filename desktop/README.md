# Anikku for desktop

Compose Desktop (JVM 17) build of Anikku. It is a standalone Gradle build: the Android modules
(`app`, `domain`, `data`, `core:*`) are bound to Android APIs, so the desktop app ships its own
small library layer and UI while reusing the Anikku theme palette.

## Features

- Local anime library: add folders, every sub-folder becomes a series with its video files as episodes
- Search across series and episode names
- **Built-in video player** with seek bar, play/pause, ±10s, next episode and keyboard shortcuts
  (`Space`, `←`/`→`, `Esc`)
- **Captions**: casts arrive with the phone's subtitle selection already on, the `CC:` menu in the
  player switches between every caption file the cast sent (or the stream's own tracks), and *Off*
  turns them off again
- **Resume positions**: playback is saved every 5 seconds, and reopening an episode offers
  "Resume from 12:34" or "Start over". Watched episodes (≥ 90 %) are marked automatically
- **Continue watching**: the library opens with a row of the episodes you stopped in the middle of,
  newest first, so one click resumes the right episode of the right series. The episodes from the
  Android app's Continue watching are mirrored here too, marked *from phone*: the phone sends the
  stream address with each progress update, so they start on the computer without casting again
- **Two-way Android sync**: the app runs a small HTTP server on your network. Anikku on the phone
  sends watch progress and optionally the episode it is playing — including downloads, which the
  phone serves over Wi-Fi — and pulls back what you watched here so both devices resume at the same
  place
- Dark/light theme using the Android default color scheme
- Settings, library folders and watch state stored in `~/.anikku/desktop/settings.json`

## Video playback

In-app playback decodes with FFmpeg, bundled through [JavaCV](https://github.com/bytedeco/javacv),
so nothing has to be installed. A cast that keeps its audio in a separate file (common for anime)
is decoded from both inputs at once and the picture is paced by the sound card, which is what keeps
the audio in sync.

The older libvlc engine is still selectable in *Settings → Playback → Player engine*; it uses
[vlcj](https://github.com/caprica/vlcj) and needs [VLC](https://www.videolan.org/) (64-bit)
installed. If no engine can start, the player screen says so and offers the system video player
instead; resume positions and casts only work with an in-app player.

## Sync with Anikku on Android

1. Settings → **Anikku on Android** → enable *Share progress with the Android app*.
2. The screen lists the addresses to use, e.g. `http://192.168.1.20:8585`. Both devices must be on
   the same network and the port must be allowed through the firewall.
3. In Anikku on the phone: Settings → Data and storage → **Desktop app**, enter the same host and
   port, enable progress sharing, and turn on **Play episodes on desktop** to pull the episode you
   open (streams and downloads) onto this screen.

### Sync through your Google account

Signing in with Google makes progress follow the account instead of the network, so it works when
the phone is on mobile data and the computer is somewhere else.

1. Create an OAuth client of type **Desktop app** in [Google Cloud](https://console.cloud.google.com/apis/credentials)
   with the **Google Drive API** enabled.
2. Settings → **Google account**: paste the **Client ID** and **Client secret** and press
   *Save and sign in*. The app writes them to `~/.anikku/desktop/client_secrets.json`, so saving the
   downloaded JSON there by hand works too.
3. On the phone, Settings → **Google account** → *Sign in with Google*, using the same account.
   The phone reads `app/src/main/assets/client_secrets.json`, which holds two clients from the same
   Cloud project:

   ```json
   { "installed": { "client_id": "…apps.googleusercontent.com" },
     "web": { "client_id": "…apps.googleusercontent.com", "client_secret": "…",
              "redirect_uris": ["http://127.0.0.1:8130/oauth2redirect"] } }
   ```

   The binders ship the `web` client, so sign-in goes through a loopback listener on
   `127.0.0.1:8130` and never needs the **Enable custom URI scheme** toggle that Android clients
   otherwise require. That toggle was the cause of *Error 400: invalid_request — Custom URI scheme
   is not enabled for your Android client*.

   Create that Web client in [Google Cloud](https://console.cloud.google.com/apis/credentials) as
   type **Web application** with `http://127.0.0.1:8130/oauth2redirect` as an authorized redirect
   URI, then paste its ID and secret into the `web` block (and into the CI build's
   `GOOGLE_CLIENT_SECRETS_JSON` repository secret, which overwrites the file at build time).

   Without a `web` block the phone falls back to the Android client's reverse-ID scheme
   (`com.googleusercontent.apps.<id>:/oauth2redirect`), which only works when that toggle is on.

Google requires a secret for *Desktop app* clients even with PKCE, which is why the desktop has its
own client. Both clients must live in the same Google Cloud project, and the consent screen must
list the `drive.appdata` scope with your account as a test user (or be published).

Both apps keep one small JSON file in the hidden Drive app data folder (`anikku_account_progress.json`).
It is private to Anikku, invisible in Drive, and the granted scope cannot read anything else in the
account. Every minute — and whenever you tap *Sync now* — the app merges the newest entry per
distributed episode and pushes the union back, so whichever device played last wins and nothing
rewinds. The local-network sync above still works and needs no account.

Progress travels both ways. The Android app pushes while you watch and the desktop merges it into
the matching series (series title + episode number), so partly watched episodes show up here as
resumable. In the other direction the desktop exposes its own progress at `/api/watchlist`; the phone
pulls it when it opens and merges entries that move an episode forward. Settings → Data and storage →
Desktop app → *Sync progress from desktop* forces a pull.

Optional: with *Play episodes sent from the phone* enabled, the desktop opens the episode the phone
is playing, at the same position. Network streams (HTTP/HLS/DASH) play directly; downloaded episodes
are served from the phone by its local HTTP server, so the desktop can fetch and seek them over the
same Wi-Fi. Progress made while watching a cast is written against the phone's series and episode
number, so the phone resumes where you stopped the next time it pulls the watchlist (or syncs
through Google).

### API

| Method | Path            | Purpose                                            |
|--------|-----------------|----------------------------------------------------|
| GET    | `/api/status`   | App name, version and number of stored entries      |
| GET    | `/api/progress` | Every progress entry the phone has sent here        |
| POST   | `/api/progress` | Merge one entry or an array of entries              |
| GET    | `/api/watchlist` | Progress made on this computer, for the phone      |
| POST   | `/api/cast`     | Play `{series, episodeNumber, episodeTitle, url, positionMs, headers}` here |

Example:

```bash
curl -X POST http://localhost:8585/api/progress \
  -H 'Content-Type: application/json' \
  -d '{"series":"Frieren","episodeNumber":4,"positionMs":600000,"durationMs":1440000,"updatedAt":1}'
```

## Run

The desktop app is a separate build so its Compose Multiplatform plugin does not clash with the
Android build, which already has a `compose` version catalog:

```bash
./gradlew -p desktop run
```

## Install

On Windows, build the installer and run it:

```bash
./gradlew -p desktop packageMsi
# → desktop/build/compose/binaries/main/msi/Anikku-<version>.msi
```

The MSI installs **per user** — no administrator prompt — into `%LOCALAPPDATA%\Anikku`, with a
shortcut in the Start menu and on the Desktop. Installing a newer version upgrades the previous
one, and *Settings → Apps → Anikku* uninstalls it. Because it bundles its own Java runtime, nothing
else has to be installed except VLC for in-app playback.

```bash
./gradlew -p desktop packageDistributionForCurrentOS   # MSI on Windows, DMG on macOS, DEB on Linux
```

Output is written to `desktop/build/compose/binaries`. Packaging runs `jpackage`, so `JAVA_HOME`
must point at a full JDK 17+ (Android Studio's bundled JBR is a JRE and cannot package); the WiX
toolset jpackage needs on Windows is downloaded automatically by the Compose plugin.

## Tests

```bash
./gradlew -p desktop test
```
