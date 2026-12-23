# Stremio Grabber

An Android TV (leanback) app for the Nvidia Shield that detects what **Stremio** is currently
playing through Stremio's local streaming server and saves that video to a USB drive or internal
storage. It also includes a TV-friendly file browser that can open local files in Stremio's
built-in player or in any installed player (VLC, etc.).

> **Not affiliated with or endorsed by Stremio.** Stremio Grabber does not bypass DRM and does
> not fetch anything Stremio isn't already streaming: it pulls the playing file over HTTP from
> Stremio's own local server on `127.0.0.1:11470`. Use it only with content you have the right
> to download.

Tested on an Nvidia Shield running Android 11 (API 30). Prebuilt APKs are attached to
[Releases](../../releases).

## Features

- **Now Playing in Stremio** — reads Stremio's local stats endpoint to show the file Stremio's
  player is on. Engines that belong to Grabber's own unfinished downloads are ignored, so a
  background download never masquerades as "Now Playing" while you watch something else. When
  you download the exact movie that is currently playing, it still shows as Now Playing
  (Grabber detects that the engine has a second open stream besides its own download).
- **My Downloads** — a persistent list of downloads:
  - **Download This Stream…** adds the currently playing video. It starts right away when idle,
    or waits as **Queued** when another download is running.
  - One download runs at a time. Select a row and press OK for:
    - **Pause** — the only thing that ever pauses a download. Anything else that interrupts one
      (switching, Android closing the app) puts it back in the queue.
    - **Resume now / Start now** — switches to that download; the current one goes back in the
      queue and carries on afterwards.
    - **Add to queue / Move to back of queue** — waits its turn. The queue runs oldest first.
    - **Cancel download…** (confirmation dialog; deletes the partial file, removes the item, and
      cannot be resumed)
    - **Play (Open with…)** and **Remove from list** for completed downloads
  - Each row shows the file name, live bytes / total / percent / speed / ETA, a thin progress
    bar, status, and the friendly destination path. Speed is smoothed with an exponential moving
    average (α 0.2 per 1-second sample, ~5 s time constant) and the ETA is rounded to 5-second
    steps so it doesn't twitch with bursty torrent speeds.
- **Resumable background downloads** — runs as a foreground service with a notification and wake
  lock, so it keeps downloading while you back out to the home screen or browse files. Partial
  downloads (`.part`) resume with HTTP `Range` requests after a pause, app restart, or kill.
  If Android closes the app to free memory, the service restarts and the download carries on.
  If Stremio itself was closed, the download waits until Stremio is open again.
- **Drive checks** — before a download is added, checks free space (counting downloads already in
  the queue for that drive) and FAT32's 4 GB file limit. While downloading, data is
  written through to the drive every few seconds, so a drive that fills up stops the download
  with a "drive is full" message, and only data that was really saved is kept.
- **Unfinished file warning** — opening a `.part` file says how much of it is there first.
- **Move partial on destination change** — picking a new folder for an existing download moves
  the `.part` file there (copy + delete across USB volumes) and continues from its bytes.
- **Online subtitles** — when a finished video has no English subtitles, bundled or embedded, the
  title is looked up in Stremio's catalog (Cinemeta) and the first English subtitle from the
  OpenSubtitles add-on is saved next to it as `<movie name>.srt`, so other players pick it up
  automatically. That is the one Stremio plays by default. If the title isn't certain, nothing is
  added. **Get subtitles…**, on a finished download or by holding OK on any video in Browse files,
  lists them all to pick from. This sends the title, file name, size and OpenSubtitles hash to those two services.
- **Subtitle delay** — **Add subtitle delay…**, on a finished download or by holding OK on a video or
  `.srt`/`.vtt` file in Browse files, builds a delay into the subtitle file so every player shows it
  in sync. The original timing is kept in the app, so the delay can be changed or removed later.
- **Automatic subtitle delay** — a small helper notes the delay you set in Stremio's Subtitles menu
  and builds it into the subtitles Grabber downloads for that video. It is an accessibility service
  limited to Stremio, runs in its own process, and has to be allowed once in Android's Accessibility
  settings. Turn it on or off with the gear on the home screen. A delay you set by hand in Grabber
  is never overridden.
- **Bundled subtitles** — the video's own subtitle files in the same torrent (`.srt`, `.vtt`,
  `.ass`, `.ssa`, `.sub`, `.smi`) are fetched after the video completes and saved next to it. In
  a series pack only the matching episode's subtitles are taken. Files not already named after
  the video get its name as a prefix, so players pair them up automatically.
- **Destination picker** — friendly storage names and breadcrumbs such as `16GB PNY › Stremio`
  instead of `/storage/<uuid>` paths; folders are listed first, then the folder's files inline
  (dimmed, with sizes); the full breadcrumb is always visible; remembers the folder last
  used/selected for a download. D-pad shortcuts: **Right** jumps from the list to the bottom
  buttons, **Left** cycles back. **Back** closes the picker without changing folder; use **UP**
  or the Up row to go up.
- **Browse files** — the same TV-friendly browser in "Open a file" mode, with its own memory of
  the last folder browsed (first use starts at your latest download folder). **Back** always
  closes the browser back to the previous screen from any folder (so exiting doesn't lose your
  place); navigate up inside the browser with the **UP** button or the **Up a folder /
  Storage locations** row at the top of the list.
- **Open with chooser** — pressing OK on a file opens Grabber's own chooser:
  - **Stremio** is always listed first and plays the file in Stremio's built-in ExoPlayer (no
    plugin or add-on needed — see "How it works").
    Subtitle files next to the video are passed along, so they show up in Stremio's own
    subtitle menu.
  - Other apps registered for the file type (VLC, Gallery, X-plore, …) follow below and receive
    a read-only `content://` URI with a temporary read grant. They can't see the
    video's folder, so its subtitle files are passed along too: VLC's own way for VLC, and MX
    Player's (`subs`), which Just Player and mpv also use, for the rest.
  - Nothing is ever saved as a default; the chooser is shown every time.
- **Delete files** — hold OK on a file or folder in Browse files and choose Delete, with a
  confirmation (for a folder, it says how many files and how much data go with it).
  Removing a completed download from the list also asks whether to delete its file.
- **Home screen** — **Stream Grabber** and **Browse files** with a live download status line.
- All screens are D-pad navigable and use a dark theme with Stremio-blue accents.

## Requirements

- Android TV device (developed and tested on Nvidia Shield, Android 11 / API 30).
- [Stremio](https://www.stremio.com/) installed and running with something playing.
- Android's **All files access** permission (the app opens the system grant screen when needed).
- A USB drive or internal storage with enough free space.

## Install

1. Download `StremioGrab.apk` from [Releases](../../releases).
2. Sideload it: `adb install -r StremioGrab.apk`.
3. Open **Stremio Grabber** from the TV's apps row, pick **Stream Grabber**, and grant All files
   access when prompted (or run
   `adb shell appops set com.stremiograb MANAGE_EXTERNAL_STORAGE allow`).

## How it works

Stremio for Android runs a local streaming server on `127.0.0.1:11470`. Grabber uses:

- `GET /stats.json` — lists active torrent engines (files, peers, downloaded, selections).
- `GET /<infoHash>/<idx>/stats.json` — per-file `streamName`, `streamLen`, `streamProgress`.
- `GET /<infoHash>/<idx>/<filename>` — the video itself, with HTTP `Range` support.

Downloads are fetched from that local URL into `<folder>/<name>.part`, resumed with
`Range: bytes=<n>-`, then renamed on completion. Stremio's server keeps an engine alive while
our stream is connected and recreates an engine from its info hash on demand.

**Playing a local file in Stremio without a plugin:** Stremio's TV app has no intent handler for
local video files, but its built-in player accepts a player deep link. Grabber starts a tiny
loopback HTTP server (`LocalStreamServer`, with `Range` support), then launches:

```
stremio:///player/<token>
```

where `<token>` is `base64( zlib( {"url":"http://127.0.0.1:<port>/stream/<id>/<name>"} ) )`
URL-encoded — the same encoding stremio-core uses for its stream deep links. Stremio's internal
ExoPlayer opens the URL directly. A foreground service keeps Grabber's process alive while
Stremio streams and stops itself after 20 minutes without requests.

Subtitles go in the same JSON as `"subtitles":[{"id":"…","lang":"eng","url":"…"}]`; Stremio shows
the `id` as the name in its subtitle menu.

Other players are opened with `ACTION_VIEW` against a read-only
`content://com.stremiograb.files/...` URI (custom `ContentProvider`, `exported=false`,
temporary read grant).

## Project layout

```
AndroidManifest.xml          manifest (leanback launcher, services, provider, queries)
src/com/stremiograb/
  HomeActivity.java          launcher home screen + live status
  MainActivity.java          Now Playing, My Downloads list, item actions, cancel confirm
  FolderPickerActivity.java  D-pad folder/file browser (destination + browse modes)
  OpenWithActivity.java      custom Open with chooser (Stremio first, then registered apps)
  DownloadService.java       foreground download service (queue, pause, cancel, move, subs)
  LocalStreamServer.java     loopback HTTP server for Stremio playback
  LocalStreamService.java    foreground keep-alive while Stremio plays
  LocalFileProvider.java     read-only content:// provider for external players
  DownloadStore.java         persistent My Downloads list (SharedPreferences JSON)
  StremioServer.java         Stremio local-server stats client + Now Playing detection
  StorageLabels.java         friendly drive names / breadcrumb paths
  DownloadState.java         in-process live download state
  SubtitleFinder.java        title lookup and OpenSubtitles search/download
  SubtitlePicker.java        "Get subtitles" dialogs
  SubtitleDelay.java         builds a delay into a subtitle file, keeping the original
  SubtitleDelayDialog.java   "Add subtitle delay" dialog
  DelayHelper.java           accessibility service that notes the delay set in Stremio
  DelayReceiver.java         applies a newly noted delay to finished downloads
  StremioDelays.java         the noted delays, by video name and size
  StreamMatch.java           works out which open stream is on screen
  OptionsActivity.java       options screen (gear)
  VideoTitle.java            title, year and episode from a file name
  VideoTracks.java           checks for subtitles inside a video
  DriveSpace.java            free space and FAT32 file-size checks
res/                         layouts, drawables, colors, strings, banner & icon
build.ps1                    builds and signs StremioGrab.apk (no Gradle needed)
```

Plain Java, no AndroidX or third-party libraries. Built with the Android SDK command-line tools
(`aapt2`, `javac`, `d8`, `zipalign`, `apksigner`).

## Build

Requirements:

- Windows with PowerShell
- JDK 21 (`javac`, `java`, `keytool` on `PATH`, via `JAVA_HOME`, or from Android Studio's JBR)
- Android SDK with platform `android-33` and build-tools 36.x (or newer), found through
  `ANDROID_HOME` / `ANDROID_SDK_ROOT` or the default `%LOCALAPPDATA%\Android\Sdk` path

```powershell
.\build.ps1
adb install -r .\StremioGrab.apk
```

`build.ps1` generates a local `stremiograb.keystore` (password/alias `stremiograb`) if one
doesn't exist. The keystore and the built APK are git-ignored — generate your own key for
distributed builds.

## Limitations / notes

- Downloads only work while Stremio's local server is alive. If Stremio is closed, the download
  waits and carries on once Stremio is open again (Stremio's server rebuilds the torrent engine
  from the info hash, which can take a moment).
- Only the video file Stremio is playing is downloaded (one file per download; multiple
  downloads are queued one at a time).
- Subtitles found online are matched by title, so their timing can be off for some releases. Grabber
  can't see which subtitle was picked by hand in Stremio; use Get subtitles to choose the same one.
- When opening a file in Stremio via the player deep link, Stremio receives only the video URL
  and does not auto-load sidecar `.srt` files from the same folder.
- The app is tailored to Stremio's Android TV app (package `com.stremio.one`) and the local
  server API used by that version; Stremio updates could change the undocumented endpoints.
- Use only with content you are entitled to download. You are responsible for how you use it.

## License

MIT — see [LICENSE](LICENSE).
