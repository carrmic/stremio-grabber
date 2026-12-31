package com.stremiograb;

import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.media.MediaMetadataRetriever;
import android.os.Bundle;
import android.os.SystemClock;
import android.util.Log;

import java.io.File;
import java.io.IOException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where each video was left. Players see a video opened from here as a new one every time, so
 * their own memory doesn't work. There is one time for a video, whichever player it is in. VLC,
 * MX Player, Just Player and mpv take a start position and report the last one when they are
 * closed with Back. PlayerWatch notes it for when they are left another way, and DelayHelper for
 * Stremio, which does neither.
 */
final class PlayPositions {
    private static final long TOO_EARLY_MS = 30_000;
    private static final long CREDITS_MS = 5 * 60_000; // at most
    private static final long PLAYED_OUT_MS = 10_000;
    private static final String LENGTH = "length ", QUALITY = "quality ";
    private static final String FINISHED = "finished ", CLEARED = "cleared ";
    private static final int JUST_NOW_MS = 3000;
    /** By key, when a player said itself where it was, and when it was last noted, by elapsedRealtime. */
    private static final Map<String, Long> told = new ConcurrentHashMap<String, Long>(),
            noted = new ConcurrentHashMap<String, Long>();

    private PlayPositions() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("play_positions", Context.MODE_PRIVATE);
    }

    /** By name and size, so it survives moving the video to another folder or drive. */
    private static String key(File video) {
        return key(video.getName(), Streams.sizeOf(video));
    }

    private static String key(String name, long size) {
        return SubtitleDelay.sha1(name + "|" + size);
    }

    /** In milliseconds; 0 to start from the beginning. */
    static long get(Context ctx, File video) {
        return prefs(ctx).getLong(key(video), 0);
    }

    /**
     * Where it was left, how long it is, and 1 if it was watched to the end. All at once, as the
     * file browser asks this for every video in a folder.
     */
    static long[] watched(Context ctx, File video) {
        SharedPreferences p = prefs(ctx);
        String key = key(video);
        long left = p.getLong(key, 0);
        return new long[]{left, left > 0 ? Math.max(0, p.getLong(LENGTH + key, 0)) : 0,
                p.getBoolean(FINISHED + key, false) ? 1 : 0};
    }

    static void put(Context ctx, File video, long positionMs, long durationMs) {
        SharedPreferences.Editor e = prefs(ctx).edit();
        String key = key(video);
        boolean finished = isNearEnd(positionMs, durationMs);
        if (positionMs < TOO_EARLY_MS
                || finished && positionMs >= durationMs - PLAYED_OUT_MS) {
            e.remove(key);
        } else {
            e.putLong(key, positionMs);
            if (durationMs > 0) e.putLong(LENGTH + key, durationMs);
        }
        // A finished video keeps its place too, in case that wasn't the credits yet. A short look
        // at one leaves it finished.
        if (finished) e.putBoolean(FINISHED + key, true);
        else if (positionMs >= TOO_EARLY_MS) e.remove(FINISHED + key); // being watched again
        if (positionMs >= TOO_EARLY_MS) e.remove(CLEARED + key);
        e.apply();
    }

    private static void finish(Context ctx, File video) {
        String key = key(video);
        told.put(key, SystemClock.elapsedRealtime()); // or a late note would bring its place back
        prefs(ctx).edit().remove(key).remove(CLEARED + key).putBoolean(FINISHED + key, true)
                .apply();
    }

    /** The menu option to forget where a video was left, with the time; null without one. */
    static String clearLabel(Context ctx, File video) {
        if (!SubtitleMatcher.isVideo(video.getName())) return null;
        long left = get(ctx, video);
        boolean finished = isFinished(ctx, video);
        if (left <= 0 && !finished) return null;
        return "Clear watched time (" + (finished ? "Watched" : clock(left)) + ")";
    }

    /** As if it was never played. */
    static void clear(Context ctx, File video) {
        String key = key(video);
        told.put(key, SystemClock.elapsedRealtime()); // or a late note would bring its place back
        prefs(ctx).edit().remove(key).remove(FINISHED + key).putBoolean(CLEARED + key, true)
                .apply();
    }

    /** Whether that was done and it wasn't watched since. Stremio has a memory of its own. */
    static boolean wasCleared(Context ctx, File video) {
        return prefs(ctx).getBoolean(CLEARED + key(video), false);
    }

    /** Whether it was watched to the end, or to the credits, and not started again since. */
    static boolean isFinished(Context ctx, File video) {
        return prefs(ctx).getBoolean(FINISHED + key(video), false);
    }

    /** How long the whole video is, in milliseconds; 0 if that isn't known. */
    static long length(Context ctx, File video) {
        return Math.max(0, prefs(ctx).getLong(LENGTH + key(video), 0));
    }

    /** For a stream, which can't be asked for its length once nobody shares it. */
    static void putLength(Context ctx, String name, long size, long lengthMs) {
        if (lengthMs > 0) prefs(ctx).edit().putLong(LENGTH + key(name, size), lengthMs).apply();
    }

    /** Lengths weren't always kept with the position. A saved file can still be asked for its own. */
    static void addLength(Context ctx, File video) {
        if (get(ctx, video) > 0) readLength(ctx, video);
    }

    /** Only once, as it means opening the video. */
    private static void readLength(Context ctx, File video) {
        String key = LENGTH + key(video);
        if (Streams.is(video) || prefs(ctx).contains(key)) return;
        long length = durationOf(video);
        prefs(ctx).edit().putLong(key, length > 0 ? length : -1).apply(); // -1: don't ask again
    }

    static void listen(Context ctx, SharedPreferences.OnSharedPreferenceChangeListener l,
                       boolean on) {
        if (on) prefs(ctx).registerOnSharedPreferenceChangeListener(l);
        else prefs(ctx).unregisterOnSharedPreferenceChangeListener(l);
    }

    /** Whether only the credits are left, or so. Not when it has barely started. */
    private static boolean isNearEnd(long positionMs, long durationMs) {
        return durationMs > 0 && positionMs >= TOO_EARLY_MS
                && positionMs >= durationMs - Math.min(durationMs / 20, CREDITS_MS);
    }

    /**
     * What was worked out while it played, at the time when. Stremio starts from the beginning,
     * so a short look there doesn't undo what was watched.
     */
    static void leftAt(Context ctx, File video, long positionMs, long durationMs, long when) {
        if (positionMs < TOO_EARLY_MS || !video.isFile()) return;
        Long exact = told.get(key(video));
        if (exact != null && when < exact + JUST_NOW_MS) return; // the player knows better
        noted.put(key(video), when);
        Log.i("GrabberPlayer", "At " + clock(positionMs) + " of " + video.getName());
        if (durationMs <= 0) {
            readLength(ctx, video);
            durationMs = length(ctx, video);
        }
        put(ctx, video, positionMs, durationMs);
    }

    /** "4K" or "1080p", from the file name or else the video itself; "" if neither says. */
    static String quality(Context ctx, File video) {
        String named = VideoTitle.qualityOf(video.getName());
        return !named.isEmpty() ? named : prefs(ctx).getString(QUALITY + key(video), "");
    }

    /**
     * Reads it from a video whose name doesn't say. Slow, but only once. A stream has to be open
     * in Stremio's engine for this, see Streams.readQuality.
     */
    static void addQuality(Context ctx, File video) {
        String key = QUALITY + key(video);
        if (!wantsQuality(ctx, video)) return;
        String found = "";
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            open(r, video);
            found = VideoTitle.qualityOf(
                    number(r, MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH),
                    number(r, MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT));
        } catch (Exception ignored) {
            // Android can't read every kind of file.
        } finally {
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
        // A stream may only have been too slow, so that is tried again when it is next opened.
        if (found.isEmpty() && Streams.is(video)) return;
        prefs(ctx).edit().putString(key, found).apply();
    }

    static boolean wantsQuality(Context ctx, File video) {
        return VideoTitle.qualityOf(video.getName()).isEmpty()
                && !prefs(ctx).contains(QUALITY + key(video));
    }

    private static void open(MediaMetadataRetriever r, File video) throws IOException {
        if (Streams.is(video)) {
            r.setDataSource(Streams.urlOf(Streams.read(video)), new HashMap<String, String>());
        } else {
            r.setDataSource(video.getPath());
        }
    }

    private static int number(MediaMetadataRetriever r, int what) {
        String s = r.extractMetadata(what);
        return s == null ? 0 : Integer.parseInt(s);
    }

    private static long durationOf(File video) {
        MediaMetadataRetriever r = new MediaMetadataRetriever();
        try {
            open(r, video);
            return Long.parseLong(r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION));
        } catch (Exception e) {
            return 0;
        } finally {
            try {
                r.release();
            } catch (Exception ignored) {
            }
        }
    }

    static void addTo(Intent i, long positionMs) {
        // MX Player takes 0 as no position at all, and then goes to where it was left there.
        i.putExtra("position", (int) Math.max(1, positionMs));
        i.putExtra("return_result", true);
        if (positionMs == 0) i.putExtra("from_start", true);
    }

    /** Saves what a player reported on closing, openFor after it was started at startMs. */
    static void noteResult(final Context ctx, final File video, Intent result, final long startMs,
                           final long openFor) {
        Bundle b = result == null ? null : result.getExtras();
        if (b == null) return;
        // Some players can go on to another video, and say which one they closed with.
        String last = result.getData() == null ? null : result.getData().getLastPathSegment();
        if (last != null && SubtitleMatcher.isVideo(last) && !last.equals(video.getName())) return;
        final long position = number(b, "extra_position", "position");
        final long openedAt = SystemClock.elapsedRealtime() - openFor;
        long duration = number(b, "extra_duration", "duration");
        if ("playback_completion".equals(b.get("end_by"))) {
            finish(ctx, video);
        } else if (duration <= 0 && (position > 0 || b.get("extra_duration") != null)) {
            new Thread(new Runnable() { // finding the length can take a moment
                @Override
                public void run() {
                    noteStopped(ctx, video, position, position > 0 ? position : startMs, openFor,
                            openedAt);
                }
            }, "video-length").start();
        } else if (position > 0) { // 0 also means it closed before it got going
            told.put(key(video), SystemClock.elapsedRealtime());
            put(ctx, video, position, duration);
        }
    }

    /**
     * VLC gives no length when it has reached the end, and then the position is only where it was
     * last paused or moved to, or 0. It is the same when a stream breaks off, so it only counts as
     * the end if there was time to get there from the last place that is known.
     */
    private static void noteStopped(Context ctx, File video, long position, long from,
                                    long openFor, long openedAt) {
        long length = length(ctx, video);
        if (length <= 0) length = durationOf(video);
        if (isNearEnd(Math.max(TOO_EARLY_MS, from + openFor), length)) {
            finish(ctx, video);
        } else if (position > 0 && !notedSince(video, openedAt)) {
            // 0 also means it closed before it got going
            put(ctx, video, position, length);
        }
    }

    private static boolean notedSince(File video, long time) {
        Long at = noted.get(key(video));
        return at != null && at >= time;
    }

    /** VLC's name for it, then everyone else's. Some send an int and some a long. */
    private static long number(Bundle b, String vlc, String others) {
        Object v = b.get(vlc);
        if (!(v instanceof Number)) v = b.get(others);
        return v instanceof Number ? ((Number) v).longValue() : 0;
    }

    static String clock(long ms) {
        long s = ms / 1000;
        return s >= 3600
                ? String.format(Locale.US, "%d:%02d:%02d", s / 3600, s / 60 % 60, s % 60)
                : String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }
}
