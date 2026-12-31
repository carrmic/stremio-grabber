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
  - **Download Video File** adds the currently playing video. It starts right away when idle,
    or waits as **Queued** when another download is running.
  - One download runs at a time. Select a row and press OK for:
    - **Pause** — the only thing that ever pauses a download. Anything else that interrupts one
      (switching, Android closing the app) puts it back in the queue.
    - **Resume now / Start now** — switches to that download; the current one goes back in the
      queue and carries on afterwards.
    - **Add to queue / Move to back of queue** — waits its turn. The queue runs oldest first.
    - **Cancel download…** (confirmation dialog; deletes the partial file, removes the item, and
      cannot be resumed)
    - **Open with…** and **Remove from list** for completed downloads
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
  title is looked up in Stremio's catalog (Cinemeta) and an English subtitle from the
  OpenSubtitles add-on is saved next to it as `<movie name>.srt`, so other players pick it up
  automatically. That is the one whose name is most like the video's, as releases can start at
  different times, or else the one Stremio plays by default. It is also Stremio's if a delay was set
  there, which belongs to that one. Any named after another episode come last. The title is the
  one the Library has or Stremio gave, and only else the file name's. If it isn't certain, nothing
  is added. **Get subtitles…**, on a finished download or by holding OK on any video in Browse files,
  lists them all to pick from. This sends the title, file name, size and OpenSubtitles hash to those two services.
- **Subtitle delay** — **Add subtitle delay…**, on a finished download or by holding OK on a video or
  `.srt`/`.vtt` file in Browse files, builds a delay into the subtitle file so every player shows it
  in sync. The original timing is kept in the app, so the delay can be changed or removed later.
- **Stremio helper** — a small background helper with three jobs. It notes the delay you set in
  Stremio's Subtitles menu and builds it into the subtitles Grabber downloads for that video (a
  delay you set by hand in Grabber is never overridden). It also notices when a video opened from
  Grabber is closed in Stremio, for Return to Grabber. And it notes where a video opened from
  Grabber is in other players, for Resume. It is an accessibility service limited to Stremio, and
  to MX Player while a video from Grabber is in it. It runs in its own process, and has to be
  allowed once in Android's Accessibility settings.
  Turn it on or off with the gear on the home screen.
- **Return to Grabber** — behind the gear, for each installed player and separately for video files
  and streams: **On** comes back to the screen the video was opened from (the default), **Off**
  stays in Stremio or goes to the home screen, and **Ask** asks each time. New players are listed by
  themselves. Stremio needs the Stremio helper for this, and Grabber
  offers to turn it on the first time it matters. Videos started in Stremio itself are never
  affected, and those sent from its **External** menu go back to Stremio.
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
- **Library** — every video Grabber has downloaded, whichever drive or folder it's in, with its
  location in small print. **Library order** behind the gear lists the last viewed first (opened
  from Grabber, then the newest), the most recently added first, or by title. It has the same actions as Browse files. Videos stay listed
  after they're cleared from My Downloads, and leave when their file is deleted, here or anywhere
  else in the app. Videos on an unplugged drive are dimmed. A panel beside the list shows the
  highlighted video's poster, description, running time, rating and genres. These and the titles
  come from Stremio's catalog (Cinemeta), which is sent the title Stremio's player showed for the video, or
  else the one read from the file name. They are used only when exactly one entry fits; otherwise
  Stremio's title is shown, or the tidied file name. Shows with the same name ("Scrubs", from 2001 and
  2026) are told apart by the episode's name, which Stremio's player gives too. If it still isn't
  clear which one a video is, Grabber asks when it is saved, showing each one's poster and year.
  **Pick the right title…** in the menu that holding OK shows does the same later. The catalog has some titles its own search
  doesn't find, mostly short films; for those the title is also looked up on IMDb, which gives the
  number to ask the catalog for. Posters are kept in the app's
  private storage and deleted with their video. An option behind the gear lists full file names
  instead. The panel also has the quality, such as 1080p, if the file name or the video itself
  says it; for a stream that is read while it is saved or opened.
- **Streams in the Library** — **Add Stream to Library** lists a video without downloading it. Grabber
  keeps the torrent's info hash, file number and trackers, about a kilobyte, and lists it with
  "Streams from the internet" under its title. It plays in Stremio, or in any other player through Stremio's local
  server. If that server isn't running, Grabber opens Stremio just long enough to start it. While
  the stream loads, a full-screen page shows how many people are sharing it and how fast it is
  coming in, and opens the player once some of the video has arrived. The title fills with color
  as that arrives. The poster is shown beside it, unless that is turned off behind the gear. After
  30 seconds it says what is wrong and asks whether to keep waiting, but goes on trying until you
  cancel. A stream that was open in the last five minutes keeps its connections, so it opens again
  at once; an older one starts afresh, as its connections may no longer work. In Stremio, a stream whose
  title the catalog recognizes shows Stremio's own loading screen instead, and Stremio remembers
  where it was left and lists it in Continue Watching. It also finds the subtitles itself: the ones
  Grabber saved for a stream are for the other players, as with those Stremio has no **Play Now**
  or saved time for an episode. Only a stream that isn't recognized, and saved files, get
  Grabber's subtitles in Stremio.
  At the end of an episode, or with **Play Now**, Stremio goes on as it always does: sometimes
  straight into the next one, sometimes to the next one's list of streams. Grabber stays out
  of the way from then on. Closing the player still returns to Grabber.
  Subtitles and delays in the other players, Resume and downloading it later all work. It needs people to still be sharing
  the file.
- **From Stremio's player** — Grabber is in the list Android shows for Stremio's **Player ›
  External**, and offers to download the video, add it to the Library or play it in another app.
  It asks Android only for addresses on the device itself, so it isn't offered for other apps'
  videos. An option behind the gear undoes "Always" in that list, whichever app it was chosen for.
- **Titles from Stremio** — Stremio's player tells Android the title of the video it has open.
  Grabber asks for it once, when a video is downloaded or added to the Library, so that it gets the
  right name whatever its file is called. Nothing is noted for videos that are only watched. This
  needs the same notification access as Resume in Stremio.
- **Resume** — VLC, and players that use MX Player's `position` and `return_result` extras, report
  where a video was left. There is one time for a video, whichever player it was in, shared by the
  file and the stream of the same release (the same file name and size). Opening it again, in any
  of them, offers to resume there or start over.
  Players only report the time when they are closed with Back. For Home, sleep and the screensaver,
  Grabber follows the player's media session while it plays, which takes the same notification
  access as Resume in Stremio. MX Player's says nothing, so the helper reads the time its controls
  show whenever they are up, and counts on while there is sound, at the speed set in its speed box.
  All of them are saved every 15 seconds, for when the power goes. If Android drops MX Player from
  memory, it is opened again where it was. The
  Shield's own Video player, X-plore and BrowseHere are sent the position too, but ignore it.
  Stremio's player can't
  report that or be told where to start, so Grabber does both through its media session, like a
  remote control app: it asks for the time every few seconds, and saves it every 15 seconds and when
  the video is left. Android calls the permission for that notification access; Grabber turns the
  notifications themselves away. Without it, the Stremio helper works out where a video was left
  from the time Stremio's controls show, for resuming it in another player.
  The Library and Browse files show it as a thin bar under the title or file name, with the time and the video's length beside
  it. There is none in the first 30 seconds, or for a stream whose length isn't known yet. Stremio tells the length along with the title, so it
  is noted when the stream is added; otherwise a player reports it.
  A video watched to its last 5%, or its last 5 minutes if that is less, has a full bar and "Watched"
  instead. It can still be resumed, unless it played to the end; the bar goes back to showing the position once it is watched again for 30 seconds. VLC
  doesn't say that it reached the end, so Grabber works that out from the time that has passed.
  **Clear watched time**, in a video's menu in the Library, Browse files and the downloads list,
  shows the time saved for it and forgets it, along with "Watched". Stremio then starts it from the
  beginning too, if Resume in Stremio is allowed.
  MX Player is told to play only that video, not to go on to the next file in the folder, and not to
  change the volume with Up and Down.
- **First run** — asks for the two permissions worth having, the Stremio helper and Resume in
  Stremio, one after the other and once each. Both are also offered when they first matter, and
  behind the gear.
- **Browse files** — the same TV-friendly browser in "Open a file" mode, with its own memory of
  the last folder browsed (first use starts at your latest download folder). **Back** always
  closes the browser back to the previous screen from any folder (so exiting doesn't lose your
  place); navigate up inside the browser with the **UP** button or the **Up a folder /
  Storage locations** row at the top of the list.
- **Open with chooser** — pressing OK on a video opens it in the player used last, remembered
  separately for video files and streams. **Open with…**, at the top of the menu that holding OK
  shows, opens Grabber's own chooser instead, a grid of tiles in the order the players were last
  used, followed by the ones never used, Stremio first. A player counts once a video has gone to
  it. Pressing OK when no player was used yet, or on a file that isn't a video, opens it too.
  **Open With players** behind the gear lists every player with an on/off switch, to hide the ones
  that aren't wanted. Its **Sort** menu keeps the order at last used, or fixes it: hold OK on a
  player there, move it with Up and Down, and press OK to put it down. With a fixed order, pressing
  OK on a video always opens it in the first player that is on, for files and streams alike.
  The tiles:
  - **Stremio** plays the file in Stremio's built-in ExoPlayer (no
    plugin or add-on needed — see "How it works").
    Subtitle files next to the video are passed along, so they show up in Stremio's own
    subtitle menu.
  - Other apps registered for the file type (VLC, Gallery, X-plore, …) follow below and receive
    a read-only `content://` URI with a temporary read grant. They can't see the
    video's folder, so its subtitle files are passed along too: VLC's own way for VLC, and MX
    Player's (`subs`), which Just Player and mpv also use, for the rest.
- **Delete files** — hold OK on a file or folder in Browse files and choose Delete, with a
  confirmation (for a folder, it says how many files and how much data go with it).
  Removing a completed download from the list also asks whether to delete its file.
- **Home screen** — **Stream Grabber** with a live download status, **Library** and **Open Stremio**,
  with **Browse Files** (the folder) and the options (the gear) in the corner. Without Stremio
  installed, Browse Files is the third large button. Nothing is highlighted until the first press.
  **Themes** behind the gear chooses between three posters beside the buttons and wide artwork
  behind them. Each theme shows the newest movies or shows in the Library, keeps the current
  pictures, or shows ones chosen from the Library or from **Choose images**. That offers the app's
  own movie classics and then the images that were added, newest first. **Search by movie title**
  finds the poster or wide artwork of a title in Stremio's catalogue (Cinemeta and metahub.space), and **Browse for an image** opens the file
  browser on any folder or drive, with a preview. Either way a copy is put in
  `Pictures/Grabber posters`, or `Pictures/Grabber artwork` for the background theme, and the
  original is left alone. Holding OK on an added image deletes that copy, after a confirmation; the
  app's own can't be deleted. The artwork comes from the same place as the
  posters, and only the last one is kept.
  The classics also stand in when the Library has no pictures: Heinz Schulz-Neudamm's poster of
  Metropolis (1926, shortened to fit), the US poster of Godzilla, King of the Monsters! (1956), and
  The Wolf Man (a portrait from Horror Monsters magazine, 1961, with a title added), or the city of
  Metropolis (photo by Horst von Harbou). Wikimedia lists them all as public domain in the US.
- All screens are D-pad navigable, work with a mouse or touch, and use a dark theme with Stremio-blue accents.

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
  OpenWithActivity.java      custom Open with chooser, and where to go when the player closes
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
  DelayHelper.java           accessibility service: notes the delay set in Stremio, and when a video closes
  DelayReceiver.java         applies a newly noted delay to finished downloads
  StremioDelays.java         the noted delays, by video name and size
  StreamMatch.java           works out which open stream is on screen
  OptionsActivity.java       options screen (gear)
  ReturnActivity.java        "Return to Grabber" options, by player
  PlayersActivity.java       "Open With players" options: which ones are hidden
  ThemeActivity.java         home screen themes, and which pictures they show
  HomePictures.java          the home screen's pictures: newest, locked, chosen or classics
  PickTitleActivity.java     asks which movie or show a video is, by poster and year
  ChooseActivity.java        picks those pictures from the Library or images
  Library.java               the downloaded videos and added streams, wherever they are
  Streams.java               streams kept in the Library, and starting them in Stremio's server
  ExternalActivity.java      menu shown when picked from Stremio's Player > External
  PlayPositions.java         where each video was left
  PlayerWatch.java           notes where a video is in players other than Stremio's
  SetupPopup.java            how to switch something in Android's settings, beside them
  StremioSession.java        starts Stremio at a given time and hears where it is (media session)
  StremioTitles.java         asks Stremio what it calls a video that is being saved (media session)
  PlayClock.java             works out where a video is from the times a player shows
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
