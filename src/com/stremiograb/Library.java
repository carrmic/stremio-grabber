package com.stremiograb;

import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.util.Log;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Every video Grabber has downloaded, wherever it was saved. Kept apart from the downloads
 * list, which finished videos can be cleared from while their files stay. Titles and posters
 * come from Stremio's catalogue, by what Stremio called the video if that is known (see
 * StremioTitles) and else by its file name; the posters are in the app's private storage and go when
 * their video does.
 */
final class Library {
    private static final String KEY_VIDEOS = "videos"; // {path: folder as shown on screen}
    private static final String KEY_CHECKED = "checked_folders";
    private static final String KEY_INFO = "info"; // {path: what the catalogue says}
    private static final String KEY_ADDED = "added"; // {path: when}
    private static final String KEY_VIEWED = "viewed"; // {path: when it was last opened from here}
    private static final String KEY_ORDER = "library_order";
    static final int LAST_VIEWED = 0, LAST_ADDED = 1, ALPHABETICAL = 2;
    /** How long to leave a video the catalogue didn't recognize before asking again. */
    private static final long RETRY_MS = 3 * 24 * 60 * 60 * 1000L;
    private static final String KEY_FILE_NAMES = "library_file_names";
    private static final String KEY_LOADING_POSTER = "loading_poster";
    private static final String KEY_HOME_ART = "home_art";
    private static final String BACKDROPS = "https://images.metahub.space/background/";
    private static boolean lookingUp, lookAgain;
    private static Runnable foundOne; // the last screen that asked

    private Library() {
    }

    static final class Video {
        File file;
        String title;
        /** The folder, such as "16GB PNY › Stremio". */
        String where;
        /** False while its drive is unplugged. */
        boolean available;
        /** It isn't saved anywhere; file is its stand-in. */
        boolean stream;
        /** When, or 0 if that isn't known or never happened. */
        long added, viewed;
        VideoTitle parsed;
        /** From the catalogue, or as read from the file name. */
        String name;
        int year;
        /** Null if there isn't one. */
        File poster;
        /** See SubtitleFinder.details; empty if the catalogue has no match. */
        JSONObject details = new JSONObject();
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext()
                .getSharedPreferences("library", Context.MODE_PRIVATE);
    }

    private static String pathOf(File f) {
        try {
            return f.getCanonicalPath();
        } catch (IOException e) {
            return f.getAbsolutePath();
        }
    }

    private static JSONObject read(Context ctx) {
        return read(ctx, KEY_VIDEOS);
    }

    private static JSONObject read(Context ctx, String key) {
        try {
            return new JSONObject(prefs(ctx).getString(key, "{}"));
        } catch (JSONException e) {
            return new JSONObject();
        }
    }

    private static void write(Context ctx, JSONObject videos) {
        prefs(ctx).edit().putString(KEY_VIDEOS, videos.toString()).apply();
    }

    /** Whether to list full file names instead of titles. */
    static boolean showsFileNames(Context ctx) {
        return ctx.getSharedPreferences("options", Context.MODE_PRIVATE)
                .getBoolean(KEY_FILE_NAMES, false);
    }

    static void setShowsFileNames(Context ctx, boolean on) {
        ctx.getSharedPreferences("options", Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_FILE_NAMES, on).apply();
    }

    /** LAST_VIEWED, LAST_ADDED or ALPHABETICAL. */
    static int order(Context ctx) {
        return ctx.getSharedPreferences("options", Context.MODE_PRIVATE)
                .getInt(KEY_ORDER, LAST_VIEWED);
    }

    static void setOrder(Context ctx, int order) {
        ctx.getSharedPreferences("options", Context.MODE_PRIVATE).edit()
                .putInt(KEY_ORDER, order).apply();
    }

    /** A player has been opened with it. */
    static synchronized void noteViewed(Context ctx, File file) {
        if (read(ctx).has(pathOf(file))) noteTime(ctx, KEY_VIEWED, file);
    }

    private static void noteTime(Context ctx, String key, File file) {
        JSONObject times = read(ctx, key);
        try {
            times.put(pathOf(file), System.currentTimeMillis());
        } catch (JSONException ignored) {
        }
        prefs(ctx).edit().putString(key, times.toString()).apply();
    }

    /** Whether the page shown while a stream loads has its poster. */
    static boolean showsLoadingPoster(Context ctx) {
        return ctx.getSharedPreferences("options", Context.MODE_PRIVATE)
                .getBoolean(KEY_LOADING_POSTER, true);
    }

    static void setShowsLoadingPoster(Context ctx, boolean on) {
        ctx.getSharedPreferences("options", Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_LOADING_POSTER, on).apply();
    }

    /** Whether the home screen has artwork behind it instead of posters beside it. */
    static boolean showsHomeArt(Context ctx) {
        return ctx.getSharedPreferences("options", Context.MODE_PRIVATE)
                .getBoolean(KEY_HOME_ART, false);
    }

    static void setShowsHomeArt(Context ctx, boolean on) {
        ctx.getSharedPreferences("options", Context.MODE_PRIVATE).edit()
                .putBoolean(KEY_HOME_ART, on).apply();
    }

    /** One of each movie or show, the last one saved first. */
    static List<Video> newest(Context ctx) {
        List<Video> all = list(ctx);
        final Map<Video, Long> saved = new HashMap<Video, Long>();
        for (Video v : all) saved.put(v, v.file.lastModified()); // 0 while its drive is unplugged
        Collections.sort(all, new Comparator<Video>() {
            @Override
            public int compare(Video a, Video b) {
                return Long.compare(saved.get(b), saved.get(a));
            }
        });
        return oneOfEach(ctx, all);
    }

    private static List<Video> oneOfEach(Context ctx, List<Video> all) {
        Set<String> seen = new HashSet<String>();
        List<Video> out = new ArrayList<Video>();
        for (Video v : all) {
            String id = idOf(ctx, v.file);
            if (seen.add(id.isEmpty() ? VideoTitle.key(v.name) : id)) out.add(v);
        }
        return out;
    }

    /** One of each movie or show that can have wide artwork, or has a poster, as listed. */
    static List<Video> withPictures(Context ctx, boolean art) {
        List<Video> out = new ArrayList<Video>();
        for (Video v : oneOfEach(ctx, list(ctx))) {
            if (art ? !idOf(ctx, v.file).isEmpty() : v.poster != null) out.add(v);
        }
        return out;
    }

    /** "Show Name (2016)", whichever episode it is. */
    static String nameAndYearOf(Video v) {
        return v.year > 0 ? v.name + " (" + v.year + ")" : v.name;
    }

    /** In the size "small" or "medium". */
    static String artworkUrl(String id, String size) {
        return BACKDROPS + size + "/" + id + "/img";
    }

    /** Wide artwork in full size. Downloads it unless it is the one kept for the home screen. */
    static byte[] artworkOf(Context ctx, Video v) throws IOException {
        String id = idOf(ctx, v.file);
        synchronized (BACKDROPS) {
            File f = new File(backdropDir(ctx), id);
            if (f.isFile()) return SubtitleDelay.read(f);
        }
        return SubtitleFinder.get(artworkUrl(id, "medium"), 4 * 1024 * 1024);
    }

    /** Wide artwork for browsing, or null. Android clears these when it needs the space. */
    static byte[] smallArtworkOf(Context ctx, Video v) {
        String id = idOf(ctx, v.file);
        File f = new File(new File(ctx.getCacheDir(), "artwork"), id);
        try {
            if (f.isFile()) return SubtitleDelay.read(f);
            byte[] small = SubtitleFinder.get(artworkUrl(id, "small"), 1024 * 1024);
            f.getParentFile().mkdirs();
            SubtitleDelay.write(f, small);
            return small;
        } catch (IOException e) {
            return null; // offline, or there is none for this one
        }
    }

    /** The artwork last shown behind the home screen, or null. */
    static File lastBackdrop(Context ctx) {
        File[] files = backdropDir(ctx).listFiles();
        return files == null || files.length == 0 ? null : files[0];
    }

    private static File backdropDir(Context ctx) {
        return new File(ctx.getFilesDir(), "backdrop");
    }

    /**
     * Wide artwork for the first of the videos that has any, or null. Only one is kept, and it is
     * downloaded if need be. It has its own lock, so a slow download doesn't hold up the library.
     */
    static File backdropFor(Context ctx, List<Video> videos) {
        synchronized (BACKDROPS) {
            return findBackdrop(ctx, videos);
        }
    }

    private static File findBackdrop(Context ctx, List<Video> videos) {
        File dir = backdropDir(ctx);
        int asked = 0;
        for (Video v : videos) {
            String id = idOf(ctx, v.file);
            if (id.isEmpty()) continue;
            File f = new File(dir, id);
            if (f.isFile()) return f;
            if (++asked > 3) break;
            try {
                byte[] art = SubtitleFinder.get(artworkUrl(id, "medium"), 4 * 1024 * 1024);
                File[] old = dir.listFiles();
                for (int i = 0; old != null && i < old.length; i++) old[i].delete();
                dir.mkdirs();
                SubtitleDelay.write(f, art);
                return f;
            } catch (IOException e) {
                // Offline, or there is none for this one.
            }
        }
        return videos.isEmpty() ? null : lastBackdrop(ctx);
    }

    /** A video's poster, or null. */
    static Bitmap posterOf(Context ctx, File file) {
        return BitmapFactory.decodeFile(posterFor(ctx, pathOf(file)).getPath());
    }

    static synchronized void add(Context ctx, File file) {
        if (!SubtitleMatcher.isVideo(file.getName())) return;
        JSONObject videos = read(ctx);
        put(ctx, videos, file);
        write(ctx, videos);
        noteTime(ctx, KEY_ADDED, file);
    }

    private static void put(Context ctx, JSONObject videos, File file) {
        try {
            videos.put(pathOf(file), whereIs(ctx, file));
        } catch (JSONException ignored) {
        }
    }

    static final String STREAMS = "Streams from the internet";

    private static String whereIs(Context ctx, File file) {
        return Streams.is(file) ? STREAMS
                : StorageLabels.prettyPath(ctx, file.getParent());
    }

    static synchronized void remove(Context ctx, File file) {
        Streams.delete(file);
        JSONObject videos = read(ctx);
        if (videos.remove(pathOf(file)) != null) write(ctx, videos);
        forgetInfo(ctx, Collections.singletonList(pathOf(file)));
    }

    private static File posterDir(Context ctx) {
        return new File(ctx.getFilesDir(), "posters");
    }

    private static File posterFor(Context ctx, String path) {
        return new File(posterDir(ctx), SubtitleDelay.sha1(path));
    }

    /** Drops the title, times and poster kept for videos that are gone. */
    private static void forgetInfo(Context ctx, List<String> paths) {
        for (String key : new String[]{KEY_ADDED, KEY_VIEWED}) {
            JSONObject times = read(ctx, key);
            boolean had = false;
            for (String path : paths) had |= times.remove(path) != null;
            if (had) prefs(ctx).edit().putString(key, times.toString()).apply();
        }
        JSONObject info = read(ctx, KEY_INFO);
        boolean changed = false;
        for (String path : paths) {
            changed |= info.remove(path) != null;
            if (posterFor(ctx, path).delete()) {
                String[] left = posterDir(ctx).list();
                Log.i("GrabberLibrary", "Deleted the poster of " + new File(path).getName()
                        + ", " + (left == null ? 0 : left.length) + " left");
            }
        }
        if (changed) prefs(ctx).edit().putString(KEY_INFO, info.toString()).apply();
    }

    /** After deleting a folder: forgets the videos that went with it. */
    static synchronized void removeDeletedIn(Context ctx, File dir) {
        JSONObject videos = read(ctx);
        String inside = pathOf(dir) + File.separator;
        List<String> gone = new ArrayList<String>();
        for (String path : keys(videos)) {
            if (path.startsWith(inside) && !new File(path).exists()) {
                videos.remove(path);
                gone.add(path);
            }
        }
        if (gone.isEmpty()) return;
        write(ctx, videos);
        forgetInfo(ctx, gone);
    }

    private static List<String> keys(JSONObject o) {
        List<String> out = new ArrayList<String>();
        for (java.util.Iterator<String> it = o.keys(); it.hasNext(); ) out.add(it.next());
        return out;
    }

    /**
     * What to list, in the chosen order. A video that is gone from a connected drive (deleted or moved by
     * another app) is left out; one on an unplugged drive is kept, marked unavailable.
     */
    static synchronized List<Video> list(Context ctx) {
        JSONObject videos = read(ctx);
        boolean changed = addEarlierDownloads(ctx, videos);
        JSONObject info = read(ctx, KEY_INFO);
        JSONObject added = read(ctx, KEY_ADDED);
        JSONObject viewed = read(ctx, KEY_VIEWED);
        boolean dated = false;
        List<Video> out = new ArrayList<Video>();
        List<String> gone = new ArrayList<String>();
        for (String path : keys(videos)) {
            Video v = new Video();
            v.file = new File(path);
            v.available = v.file.isFile();
            v.stream = Streams.is(v.file);
            if (!v.available && driveConnected(path)) {
                gone.add(path);
                continue;
            }
            v.where = videos.optString(path);
            v.viewed = viewed.optLong(path);
            v.added = added.optLong(path);
            if (v.added == 0 && v.available) {
                // From before this was kept. Kept now, as the file can't say while it's unplugged.
                v.added = v.file.lastModified();
                try {
                    added.put(path, v.added);
                    dated = true;
                } catch (JSONException ignored) {
                }
            }
            if (v.available) {
                String now = whereIs(ctx, v.file);
                if (!now.equals(v.where)) { // the drive was renamed
                    v.where = now;
                    put(ctx, videos, v.file);
                    changed = true;
                }
            }
            JSONObject i = info.optJSONObject(path);
            v.parsed = parse(v.file, i);
            v.name = v.parsed.name;
            // For an episode, the one in its file name may not be the year the show began.
            v.year = v.parsed.isEpisode() ? 0 : v.parsed.year;
            if (i != null && i.has("name")) {
                v.name = i.optString("name");
                v.year = i.optInt("year");
                if (i.has("details")) v.details = i.optJSONObject("details");
                File poster = posterFor(ctx, path);
                if (poster.isFile()) v.poster = poster;
            }
            out.add(v);
        }
        if (changed) write(ctx, videos);
        if (dated) prefs(ctx).edit().putString(KEY_ADDED, added.toString()).apply();
        if (!gone.isEmpty()) forgetInfo(ctx, gone);
        if (showsFileNames(ctx)) sortByFileName(out);
        else nameAndSort(out);
        sortByTime(out, order(ctx));
        return out;
    }

    /** What the file name says, with the episode the catalogue found if it doesn't say that. */
    static VideoTitle parse(Context ctx, File file) {
        return parse(file, read(ctx, KEY_INFO).optJSONObject(pathOf(file)));
    }

    private static VideoTitle parse(File file, JSONObject info) {
        VideoTitle t = VideoTitle.parse(file.getName());
        if (info != null && !t.isEpisode() && info.has("episode")) {
            t.season = info.optInt("season");
            t.episode = info.optInt("episode");
        }
        return t;
    }

    /** After sorting by title, which is kept for equal times. */
    static void sortByTime(List<Video> videos, final int order) {
        if (order == ALPHABETICAL) return;
        Collections.sort(videos, new Comparator<Video>() {
            @Override
            public int compare(Video a, Video b) {
                int c = order == LAST_VIEWED ? Long.compare(b.viewed, a.viewed) : 0;
                return c != 0 ? c : Long.compare(b.added, a.added);
            }
        });
    }

    private static void sortByFileName(List<Video> videos) {
        for (Video v : videos) v.title = v.file.getName();
        Collections.sort(videos, new Comparator<Video>() {
            @Override
            public int compare(Video a, Video b) {
                return a.title.compareToIgnoreCase(b.title);
            }
        });
    }

    static void nameAndSort(List<Video> videos) {
        for (Video v : videos) v.title = titleOf(v);
        Collections.sort(videos, new Comparator<Video>() {
            @Override
            public int compare(Video a, Video b) {
                int c = VideoTitle.key(a.name).compareTo(VideoTitle.key(b.name));
                if (c == 0) c = Integer.compare(a.parsed.season, b.parsed.season);
                if (c == 0) c = Integer.compare(a.parsed.episode, b.parsed.episode);
                return c != 0 ? c : a.title.compareToIgnoreCase(b.title);
            }
        });
    }

    /** The title for the loading page: as in the library, but without the year. */
    static String loadingTitleOf(Context ctx, File file) {
        if (showsFileNames(ctx)) return file.getName();
        String path = pathOf(file);
        for (Video v : list(ctx)) {
            if (pathOf(v.file).equals(path)) return yearlessTitleOf(v);
        }
        Video v = new Video();
        v.file = file;
        v.parsed = VideoTitle.parse(file.getName());
        v.name = v.parsed.name;
        return yearlessTitleOf(v);
    }

    /** The movie's or show's name, without year or episode. */
    static String nameOf(Context ctx, File file) {
        JSONObject i = read(ctx, KEY_INFO).optJSONObject(pathOf(file));
        String name = i == null ? "" : i.optString("name");
        return name.isEmpty() ? VideoTitle.parse(file.getName()).name : name;
    }

    /**
     * The catalogue's id for a video in the library ("tt0094721"), or "" if it isn't known which
     * one it is.
     */
    static String idOf(Context ctx, File file) {
        JSONObject i = read(ctx, KEY_INFO).optJSONObject(pathOf(file));
        String id = i == null ? "" : i.optString("id");
        return id.matches("tt\\d+") ? id : "";
    }

    /** The movie or show a video in the library is, or null if that isn't known. */
    static SubtitleFinder.Title known(Context ctx, File file) {
        String id = idOf(ctx, file);
        if (id.isEmpty()) return null;
        SubtitleFinder.Title t = new SubtitleFinder.Title();
        t.id = id;
        t.name = nameOf(ctx, file);
        t.year = read(ctx, KEY_INFO).optJSONObject(pathOf(file)).optInt("year");
        return t;
    }

    /**
     * "Movie Name (2024)", or "Show Name (2016) S01E02" with the year the show began; the file
     * name if no title can be read.
     */
    static String titleOf(Video v) {
        return titleOf(v, v.year > 0 ? " (" + v.year + ")" : "");
    }

    private static String yearlessTitleOf(Video v) {
        return titleOf(v, "");
    }

    private static String titleOf(Video v, String year) {
        if (v.name.isEmpty()) return SubtitleMatcher.stem(v.file.getName());
        if (!v.parsed.isEpisode()) return v.name + year;
        return v.name + year + String.format(Locale.US, " S%02dE%02d", v.parsed.season, v.parsed.episode);
    }

    /**
     * Gets titles, posters and descriptions from Stremio's catalogue for the videos that don't have them,
     * in the background. A video keeps the title from its file name unless exactly one entry
     * fits it. onFound runs on that background thread after each one found.
     */
    static void lookUpMissing(Context context, final Runnable onFound) {
        final Context ctx = context.getApplicationContext();
        synchronized (Library.class) {
            foundOne = onFound;
            lookAgain = lookingUp; // something may have been picked or saved since it began
            if (lookingUp) return;
            lookingUp = true;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                boolean more = true;
                while (more) {
                    try {
                        lookUpAll(ctx);
                    } finally {
                        synchronized (Library.class) {
                            more = lookAgain;
                            lookAgain = false;
                            if (!more) lookingUp = false;
                        }
                    }
                }
            }
        }, "library-titles").start();
    }

    private static void lookUpAll(Context ctx) {
        int failed = 0;
        List<Video> all = list(ctx);
        for (Video v : all) {
            if (!v.available) continue;
            PlayPositions.addLength(ctx, v.file);
            if (!v.stream) PlayPositions.addQuality(ctx, v.file);
        }
        for (Video v : all) {
            if (!v.available || !wantsLookUp(ctx, v)) continue;
            try {
                if (lookUp(ctx, v)) {
                    Runnable tell;
                    synchronized (Library.class) {
                        tell = foundOne;
                    }
                    tell.run();
                }
            } catch (IOException e) {
                // Offline, or the catalogue is down: the rest can wait too.
                if (++failed == 3) return;
            }
        }
    }

    private static synchronized boolean wantsLookUp(Context ctx, Video v) {
        JSONObject i = read(ctx, KEY_INFO).optJSONObject(pathOf(v.file));
        if (i == null) return true;
        boolean complete = i.has("name") && i.has("details")
                && (v.poster != null || !i.optBoolean("poster"));
        if (i.has("name") && !i.has("id")) return true; // saved before there were descriptions
        if (v.poster != null && !i.optBoolean("medium")) return true; // they used to be small
        StremioTitles.Note note = StremioTitles.find(ctx, v.file);
        if (note != null && !note.id.isEmpty() && !note.id.equals(i.optString("id"))) return true;
        if (note != null && note.at > i.optLong("asked")) { // saved from Stremio again since
            return !complete || !VideoTitle.key(note.title).equals(
                    VideoTitle.key(i.optString("name")));
        }
        if (complete) return false;
        // Asked before shows with the same name were told apart by the episode.
        if (note != null && i.optString("id").isEmpty() && !i.optBoolean("same_named")) return true;
        long age = System.currentTimeMillis() - i.optLong("asked");
        return (age > RETRY_MS || age < 0);
    }

    private static boolean lookUp(Context ctx, Video v) throws IOException {
        String fileName = v.file.getName();
        StremioTitles.Note note = StremioTitles.find(ctx, v.file);
        SubtitleFinder.Title t;
        if (note != null && !note.id.isEmpty()) {
            t = note.picked();
        } else if (note != null) {
            t = SubtitleFinder.named(note, v.parsed, fileName);
        } else {
            List<SubtitleFinder.Title> found = SubtitleFinder.findTitles(v.parsed);
            t = SubtitleFinder.certain(v.parsed, found);
            if (t == null) t = SubtitleFinder.byEpisodeName(v.parsed, found, fileName);
            if (t == null) t = SubtitleFinder.missing(v.parsed, v.parsed.isEpisode(), found);
        }
        byte[] poster = null;
        JSONObject details = null;
        boolean failed = false; // the title is still worth having; the rest is asked for again
        if (t != null) {
            try {
                details = SubtitleFinder.details(t, v.parsed);
            } catch (IOException e) {
                failed = true;
            }
            if (t.poster.startsWith("https://")) {
                try {
                    poster = getPoster(t.poster);
                } catch (IOException e) {
                    failed = true;
                }
            }
        }
        if (t == null && note != null) { // not in the catalogue, but the name is right
            t = new SubtitleFinder.Title();
            t.id = "";
            t.name = note.title;
            t.year = v.parsed.isEpisode() ? 0 : v.parsed.year;
        }
        return keep(ctx, pathOf(v.file), v.parsed, t, details, poster,
                failed ? 0 : System.currentTimeMillis());
    }

    /** The catalogue links to small ones, which are blurry on the loading page. */
    private static byte[] getPoster(String url) throws IOException {
        String medium = url.replace("/poster/small/", "/poster/medium/");
        if (!medium.equals(url)) {
            try {
                return SubtitleFinder.get(medium, 2 * 1024 * 1024);
            } catch (IOException ignored) {
                // Not every poster has to exist in both sizes.
            }
        }
        return SubtitleFinder.get(url, 2 * 1024 * 1024);
    }

    /** Shows the title the user picked at once. Its poster and details are looked up after that. */
    static void picked(Context ctx, File file, SubtitleFinder.Title t) {
        if (t.id.equals(idOf(ctx, file))) return;
        try {
            keep(ctx, pathOf(file), parse(ctx, file), t, null, null, 0);
        } catch (IOException ignored) {
            // The look-up saves it too.
        }
    }

    /** Saves what was found, unless the video was deleted in the meantime. */
    private static synchronized boolean keep(Context ctx, String path, VideoTitle parsed,
                                             SubtitleFinder.Title t,
                                             JSONObject details, byte[] poster, long asked)
            throws IOException {
        if (!read(ctx).has(path) || !new File(path).isFile()) return false;
        JSONObject info = read(ctx, KEY_INFO);
        try {
            JSONObject i = info.optJSONObject(path);
            if (i == null) i = new JSONObject();
            i.put("asked", asked);
            if (asked != 0) i.put("medium", true).put("same_named", true);
            if (t != null) {
                String id = i.optString("id");
                if (!VideoTitle.key(t.name).equals(VideoTitle.key(i.optString("name")))
                        || !id.isEmpty() && !id.equals(t.id)) {
                    // It was taken for another one, so nothing kept for that one is right.
                    for (String old : new String[]{"details", "season", "episode"}) i.remove(old);
                    if (poster == null) posterFor(ctx, path).delete();
                }
                i.put("id", t.id).put("name", t.name).put("year", t.year)
                        .put("poster", !t.poster.isEmpty());
                if (details != null) i.put("details", details);
                if (parsed.isEpisode()) {
                    i.put("season", parsed.season).put("episode", parsed.episode);
                }
            }
            info.put(path, i);
        } catch (JSONException e) {
            return false;
        }
        if (poster != null) {
            posterDir(ctx).mkdirs();
            SubtitleDelay.write(posterFor(ctx, path), poster);
        }
        prefs(ctx).edit().putString(KEY_INFO, info.toString()).apply();
        return t != null;
    }

    /** /storage/1234-ABCD/… is on a USB drive; anything else is built in. */
    private static File usbRoot(String path) {
        String[] parts = path.split("/");
        if (parts.length < 4 || !"storage".equals(parts[1]) || "emulated".equals(parts[2])) {
            return null;
        }
        return new File("/storage/" + parts[2]);
    }

    private static boolean driveConnected(String path) {
        File root = usbRoot(path);
        return root == null || root.list() != null;
    }

    /**
     * Videos downloaded before there was a library: looks once in each folder Grabber has
     * saved to, and in the "Stremio" folder it suggests creating, on each connected drive.
     */
    private static boolean addEarlierDownloads(Context ctx, JSONObject videos) {
        Set<String> folders = new LinkedHashSet<String>();
        boolean changed = false;
        for (DownloadStore.Item it : DownloadStore.load(ctx)) {
            if (!it.destDir.isEmpty()) folders.add(pathOf(new File(it.destDir)));
            File done = it.finalFile();
            if (DownloadStore.STATUS_DONE.equals(it.status) && done.isFile()
                    && SubtitleMatcher.isVideo(done.getName()) && !videos.has(pathOf(done))) {
                put(ctx, videos, done);
                changed = true;
            }
        }
        folders.add(pathOf(new File(Environment.getExternalStorageDirectory(), "Stremio")));
        // Android doesn't let apps list /storage itself.
        StorageManager sm = (StorageManager) ctx.getSystemService(Context.STORAGE_SERVICE);
        for (StorageVolume v : sm.getStorageVolumes()) {
            if (v.getUuid() != null) {
                folders.add(pathOf(new File("/storage/" + v.getUuid(), "Stremio")));
            }
        }
        Set<String> checked = new HashSet<String>(
                prefs(ctx).getStringSet(KEY_CHECKED, Collections.<String>emptySet()));
        boolean checkedMore = false;
        for (String folder : folders) {
            if (checked.contains(folder)) continue;
            File[] files = new File(folder).listFiles();
            if (files == null) continue; // not there, or its drive isn't: look again next time
            for (File f : files) {
                if (f.isFile() && !f.getName().startsWith(".")
                        && SubtitleMatcher.isVideo(f.getName()) && !videos.has(pathOf(f))) {
                    put(ctx, videos, f);
                    changed = true;
                }
            }
            checked.add(folder);
            checkedMore = true;
        }
        if (checkedMore) prefs(ctx).edit().putStringSet(KEY_CHECKED, checked).apply();
        return changed;
    }
}
