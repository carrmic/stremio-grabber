package com.stremiograb;

import android.content.Context;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.SystemClock;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;

/**
 * What Stremio calls the videos that are downloaded or added to the library, so that the library
 * doesn't have to go by their file names. Stremio's player tells Android the title while it is
 * open, also behind this app, so it is asked for at that moment and nothing has to watch for it.
 */
final class StremioTitles {
    private static final String TAG = "GrabberTitles";
    private static final String NOTES = "notes.json";
    private static final int MOST_NOTES = 20;

    private StremioTitles() {
    }

    static final class Note {
        String title;
        /** The episode's own name; empty for a movie, or if it isn't known which one a file is. */
        String episode = "";
        long at;
        /** The one in the catalogue, if the user said which it is; empty if not. */
        String id = "";
        private int year;
        private String poster = "";

        SubtitleFinder.Title picked() {
            SubtitleFinder.Title t = new SubtitleFinder.Title();
            t.id = id;
            t.name = title;
            t.year = year;
            t.poster = poster;
            return t;
        }
        /** In milliseconds; 0 if the player doesn't say. */
        private long length;
        /** How far into the video the player is, 0..1, or -1 if it doesn't say. */
        private double playhead = -1;
    }

    private static File dir(Context ctx) {
        return new File(ctx.getFilesDir(), "stremio-titles");
    }

    /** Name and exact size are the same in the stream and in the finished download. */
    private static String key(String name, long size) {
        return SubtitleDelay.sha1(DownloadService.sanitizeName(name) + "|" + size);
    }

    private static JSONArray notes(Context ctx) {
        try {
            return new JSONArray(new String(SubtitleDelay.read(new File(dir(ctx), NOTES)), "UTF-8"));
        } catch (IOException | JSONException e) {
            return new JSONArray();
        }
    }

    /** What Stremio called this video, or null if that isn't known. */
    static Note find(Context ctx, File video) {
        return find(ctx, video.getName(), Streams.sizeOf(video));
    }

    static Note find(Context ctx, String fileName, long size) {
        String key = key(fileName, size);
        JSONArray all = notes(ctx);
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o == null || !key.equals(o.optString("file"))) continue;
            Note n = new Note();
            n.title = o.optString("title");
            n.episode = o.optString("episode");
            n.at = o.optLong("at");
            n.id = o.optString("id");
            n.year = o.optInt("year");
            n.poster = o.optString("poster");
            return n;
        }
        return null;
    }

    /** What Stremio's player is showing now. Null if it is closed, or without the access. */
    static Note showing(Context ctx) {
        if (!StremioSession.isAllowed(ctx)) return null;
        try {
            MediaSessionManager sessions =
                    (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
            for (MediaController c : sessions.getActiveSessions(StremioSession.access(ctx))) {
                MediaMetadata about = c.getMetadata();
                if (about == null || !OpenWithActivity.STREMIO_PKG.equals(c.getPackageName())) {
                    continue;
                }
                Note n = new Note();
                n.title = text(about, MediaMetadata.METADATA_KEY_TITLE);
                n.episode = text(about, MediaMetadata.METADATA_KEY_ARTIST);
                n.length = about.getLong(MediaMetadata.METADATA_KEY_DURATION);
                n.playhead = playhead(c.getPlaybackState(), n.length);
                if (!n.title.isEmpty()) return n;
            }
        } catch (SecurityException e) {
            Log.i(TAG, "Not allowed to ask Stremio's player");
        }
        return null;
    }

    private static String text(MediaMetadata about, String key) {
        String s = about.getString(key);
        return s == null ? "" : s.trim();
    }

    private static double playhead(PlaybackState s, long total) {
        if (s == null || total <= 0 || s.getPosition() < 0) return -1;
        double at = s.getPosition();
        if (s.getState() == PlaybackState.STATE_PLAYING) {
            at += (SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime())
                    * s.getPlaybackSpeed();
        }
        return at / total;
    }

    /** Remembers the title and length for a video that Stremio itself said it is showing. */
    static void keep(Context ctx, StremioServer.StreamInfo si, Note n) {
        if (n == null) return;
        PlayPositions.putLength(ctx, DownloadService.sanitizeName(si.fileName), si.length, n.length);
        Note old = find(ctx, si.fileName, si.length);
        if (old != null && !old.id.isEmpty()) return; // the user knows better
        write(ctx, key(si.fileName, si.length), n);
    }

    /** Remembers which movie or show the user says a video is. */
    static void pick(Context ctx, String fileName, long size, SubtitleFinder.Title t) {
        Note old = find(ctx, fileName, size);
        Note n = new Note();
        n.title = t.name;
        n.episode = old == null ? "" : old.episode;
        n.id = t.id;
        n.year = t.year;
        n.poster = t.poster;
        write(ctx, key(fileName, size), n);
    }

    private static synchronized void write(Context ctx, String key, Note n) {
        JSONArray before = notes(ctx);
        JSONArray all = new JSONArray();
        try {
            all.put(new JSONObject().put("title", n.title).put("episode", n.episode)
                    .put("id", n.id).put("year", n.year).put("poster", n.poster)
                    .put("at", System.currentTimeMillis()).put("file", key));
            for (int i = 0; i < before.length() && all.length() < MOST_NOTES; i++) {
                JSONObject o = before.getJSONObject(i);
                if (o.has("file") && !key.equals(o.optString("file"))) all.put(o);
            }
            dir(ctx).mkdirs();
            SubtitleDelay.write(new File(dir(ctx), NOTES), all.toString().getBytes("UTF-8"));
            Log.i(TAG, "Kept the title of a video");
        } catch (IOException | JSONException e) {
            Log.w(TAG, "Couldn't keep the title: " + e);
        }
    }

    /**
     * The same for a video that this app found in Stremio's engine, which keeps earlier ones open
     * for a while: only if the title is certain to be this one's. Uses the network.
     */
    static void keepIfSure(Context ctx, StremioServer.StreamInfo si) {
        Note n = showing(ctx);
        if (n == null) return;
        try {
            if (isShowing(n, si)) keep(ctx, si, n);
            else Log.i(TAG, "Not sure this is the video in the player, so its title wasn't kept");
        } catch (Exception e) {
            Log.i(TAG, "Couldn't ask Stremio's engine: " + e);
        }
    }

    /**
     * Whether it is from the torrent with this title or else, if none has it, from the only one
     * being read near the time the player is at.
     */
    private static boolean isShowing(Note n, StremioServer.StreamInfo si) throws Exception {
        JSONObject root = StremioServer.fetchAllStats();
        List<String> named = new ArrayList<String>();
        List<String> near = new ArrayList<String>();
        for (Iterator<String> it = root.keys(); it.hasNext(); ) {
            String hash = it.next();
            JSONObject engine = root.optJSONObject(hash);
            double at = engine == null ? -1 : readTo(engine);
            if (at < 0) continue;
            if (isNamed(engine, n)) named.add(hash);
            if (n.playhead >= 0 && at > n.playhead - 0.03 && at < n.playhead + 0.15) near.add(hash);
        }
        if (named.size() > 1) named.retainAll(near);
        List<String> fits = named.isEmpty() ? near : named;
        if (fits.size() != 1 || !fits.get(0).equalsIgnoreCase(si.infoHash)) return false;
        if (videosOf(root.getJSONObject(fits.get(0))).size() > 1) {
            // Which file it is was a guess. The title of one movie in a collection says nothing
            // about the others, but every episode in a season has the show's.
            if (!VideoTitle.parse(si.fileName).isEpisode()) return false;
            n.episode = "";
        }
        return true;
    }

    /** How far into the video the engine is being read, 0..1, or -1 if it isn't. */
    private static double readTo(JSONObject engine) {
        JSONArray all = engine.optJSONArray("selections");
        double most = -1;
        for (int i = 0; all != null && i < all.length(); i++) {
            JSONObject s = all.optJSONObject(i);
            if (s == null) continue;
            double from = s.optDouble("from", 0), length = s.optDouble("to", 0) - from;
            if (length > 0) most = Math.max(most, (s.optDouble("readFrom", from) - from) / length);
        }
        return most;
    }

    private static boolean isNamed(JSONObject engine, Note n) {
        String want = VideoTitle.key(n.title);
        if (want.isEmpty()) return false;
        for (JSONObject f : videosOf(engine)) {
            VideoTitle v = VideoTitle.parse(f.optString("name"));
            if (v.isEpisode() == !n.episode.isEmpty() && VideoTitle.key(v.name).equals(want)) {
                return true;
            }
        }
        return false;
    }

    private static List<JSONObject> videosOf(JSONObject engine) {
        List<JSONObject> out = new ArrayList<JSONObject>();
        JSONArray files = engine.optJSONArray("files");
        for (int i = 0; files != null && i < files.length(); i++) {
            JSONObject f = files.optJSONObject(i);
            if (f != null && SubtitleMatcher.isVideo(f.optString("name"))) out.add(f);
        }
        return out;
    }
}
