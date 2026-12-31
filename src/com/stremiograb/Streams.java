package com.stremiograb;

import android.content.Context;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * Videos in the library that are streamed instead of saved. Each one has a small stand-in file
 * in the app's private storage, named like the video and holding what a torrent engine needs to
 * find it. The rest of the app can treat that like any other video file: subtitles sit beside
 * it, and titles, posters and play positions work as usual.
 */
final class Streams {
    private static final String DIR = "streams";
    private static final int HEAD_BYTES = 2 * 1024 * 1024;

    private Streams() {
    }

    /** Whether a file is a stand-in for a stream. */
    static boolean is(File f) {
        return f != null && f.getPath().matches(
                ".*/com\\.stremiograb[^/]*/(files|cache)/" + DIR + "/[^/]+/[^/]+");
    }

    /** The size of the video itself. */
    static long sizeOf(File video) {
        if (!is(video)) return video.length();
        try {
            return read(video).length;
        } catch (IOException e) {
            return 0;
        }
    }

    /** The video's fingerprint for finding subtitles, or null if it isn't known. */
    static String hashOf(File video) {
        String h = json(video).optString("videoHash");
        return h.isEmpty() ? null : h;
    }

    private static JSONObject json(File f) {
        try {
            return new JSONObject(new String(SubtitleDelay.read(f), "UTF-8"));
        } catch (IOException | JSONException e) {
            return new JSONObject();
        }
    }

    static StremioServer.StreamInfo read(File f) throws IOException {
        JSONObject o = json(f);
        StremioServer.StreamInfo si = new StremioServer.StreamInfo();
        si.infoHash = o.optString("infoHash");
        if (si.infoHash.isEmpty()) throw new IOException("The saved stream can't be read");
        si.fileIdx = o.optInt("fileIdx");
        si.fileName = o.optString("name", f.getName());
        si.torrentName = si.fileName;
        si.length = o.optLong("size");
        addAll(si.sources, o.optJSONArray("sources"));
        addAll(si.subtitles, o.optJSONArray("subtitles"));
        si.url = urlOf(si);
        return si;
    }

    private static void addAll(List<String> to, JSONArray from) {
        for (int i = 0; from != null && i < from.length(); i++) to.add(from.optString(i));
    }

    static String urlOf(StremioServer.StreamInfo si) {
        return StremioServer.BASE + "/" + si.infoHash + "/" + si.fileIdx + "/"
                + StremioServer.urlEncodeSegment(si.fileName);
    }

    private static File fileFor(File base, StremioServer.StreamInfo si) {
        return new File(new File(new File(base, DIR), si.infoHash + "-" + si.fileIdx),
                DownloadService.sanitizeName(si.fileName));
    }

    private static File write(File base, StremioServer.StreamInfo si, String videoHash)
            throws IOException {
        File f = fileFor(base, si);
        File dir = f.getParentFile();
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("Couldn't save the stream");
        try {
            JSONObject o = new JSONObject().put("infoHash", si.infoHash)
                    .put("fileIdx", si.fileIdx).put("name", si.fileName).put("size", si.length)
                    .put("sources", new JSONArray(si.sources))
                    .put("subtitles", new JSONArray(si.subtitles));
            if (videoHash != null) o.put("videoHash", videoHash);
            SubtitleDelay.write(f, o.toString().getBytes("UTF-8"));
        } catch (JSONException e) {
            throw new IOException("Couldn't save the stream");
        }
        return f;
    }

    /** A stand-in to play or download right now, not kept in the library. */
    static File temporary(Context ctx, StremioServer.StreamInfo si) throws IOException {
        File base = new File(ctx.getCacheDir(), DIR);
        File[] old = base.listFiles();
        for (int i = 0; old != null && i < old.length; i++) {
            if (!old[i].getName().equals(si.infoHash + "-" + si.fileIdx)) deleteFolder(old[i]);
        }
        return write(ctx.getCacheDir(), si, null);
    }

    static boolean isInLibrary(Context ctx, StremioServer.StreamInfo si) {
        return fileFor(ctx.getFilesDir(), si).isFile();
    }

    /**
     * Adds a stream to the library, then gets its subtitles in the background, as a download
     * would. Must be called while Stremio still has the stream open, so that is quick.
     */
    static void addToLibrary(Context context, final StremioServer.StreamInfo si)
            throws IOException {
        final Context ctx = context.getApplicationContext();
        final File f = write(ctx.getFilesDir(), si, null);
        Library.add(ctx, f);
        readQuality(ctx, f);
        new Thread(new Runnable() {
            @Override
            public void run() {
                getSubtitles(ctx, si, f);
            }
        }, "stream-subtitles").start();
    }

    /** Notes the picture size of a stream in the library that is being saved or opened. */
    static void readQuality(Context context, final File f) {
        final Context ctx = context.getApplicationContext();
        if (!PlayPositions.wantsQuality(ctx, f)) return;
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    StremioServer.StreamInfo si = read(f);
                    // Only once the engine has it open, as asking for it would start it.
                    for (int i = 0; i < 20 && progress(si) == null; i++) Thread.sleep(1500);
                    if (progress(si) != null) PlayPositions.addQuality(ctx, f);
                } catch (IOException | InterruptedException ignored) {
                    // The next time it is opened will do.
                }
            }
        }, "stream-quality").start();
    }

    private static void getSubtitles(Context ctx, StremioServer.StreamInfo si, File f) {
        File head = null;
        try {
            DownloadService.fetchSubtitles(si.infoHash, f.getParentFile(), f.getName(),
                    si.subtitles.toArray(new String[0]));
            byte[] start;
            try {
                start = range(si, 0, HEAD_BYTES);
            } catch (IOException e) {
                // Too slow right now to see what is in it: better one file too many than none.
                SubtitleFinder.addIfMissing(ctx, f);
                return;
            }
            String hash = videoHash(si, start);
            synchronized (Streams.class) {
                if (!f.isFile()) return; // removed meanwhile
                if (hash != null) write(ctx.getFilesDir(), si, hash);
            }
            // The video's own subtitles are listed at its start.
            int dot = f.getName().lastIndexOf('.');
            head = File.createTempFile("head", f.getName().substring(dot), ctx.getCacheDir());
            SubtitleDelay.write(head, start);
            if (!VideoTracks.hasEnglishSubtitles(head)) SubtitleFinder.addIfMissing(ctx, f);
        } catch (Exception ignored) {
            // The stream plays without them, and "Get subtitles" can still find some.
        } finally {
            if (head != null) head.delete();
            if (!f.isFile()) deleteFolder(f.getParentFile());
        }
    }

    private static String videoHash(StremioServer.StreamInfo si, byte[] start) {
        int chunk = SubtitleFinder.HASH_CHUNK;
        if (si.length < 2 * chunk || start.length < chunk) return null;
        try {
            byte[] end = range(si, si.length - chunk, chunk);
            return end.length < chunk ? null : SubtitleFinder.videoHash(si.length, start, end);
        } catch (IOException e) {
            return null;
        }
    }

    private static byte[] range(StremioServer.StreamInfo si, long from, int length)
            throws IOException {
        long to = Math.min(si.length, from + length) - 1;
        HttpURLConnection c = (HttpURLConnection) new URL(urlOf(si)).openConnection();
        try {
            c.setConnectTimeout(4000);
            c.setReadTimeout(60000);
            c.setRequestProperty("Range", "bytes=" + from + "-" + to);
            if (c.getResponseCode() != 206) throw new IOException("No partial content");
            byte[] out = new byte[(int) (to - from + 1)];
            try (InputStream in = c.getInputStream()) {
                int have = 0, n;
                while (have < out.length && (n = in.read(out, have, out.length - have)) > 0) {
                    have += n;
                }
                if (have < out.length) throw new IOException("The stream stopped");
            }
            return out;
        } finally {
            c.disconnect();
        }
    }

    /** Removes a stream and everything kept with it. */
    static synchronized void delete(File f) {
        if (is(f)) deleteFolder(f.getParentFile());
    }

    private static void deleteFolder(File dir) {
        File[] files = dir.listFiles();
        for (int i = 0; files != null && i < files.length; i++) files[i].delete();
        dir.delete();
    }

    // ------------------------------------------------------------------ Playing

    static boolean engineIsUp() {
        try {
            StremioServer.fetchAllStats();
            return true;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * Has Stremio's engine find people sharing a video, and waits until some of the video has
     * really arrived. Players show nothing at all while they wait for that.
     */
    static final class Opening implements Runnable {
        private static final int SOME_BYTES = 64 * 1024;
        private static final int END_WAIT_MS = 10_000;
        private static final int AS_IS_WAIT_MS = 8_000;
        private static final int SEARCH_WAIT_MS = 40_000;

        private final StremioServer.StreamInfo si;
        private volatile HttpURLConnection connection;
        private volatile boolean cancelled;
        volatile boolean done;
        volatile IOException problem; // set before done, if it can't be opened
        /** How many bytes the engine gets for the start and the end; 0 if that isn't known. */
        private volatile long startBytes, endBytes;
        private volatile long before = -1; // what it had received when the current part began
        private volatile boolean startDone;

        Opening(StremioServer.StreamInfo si) {
            this.si = si;
        }

        @Override
        public void run() {
            try {
                if (!readAsIs()) {
                    dropIfIdle(si.infoHash);
                    create();
                    measure();
                    before = received();
                    read(0, 0);
                }
                before = received();
                startDone = true;
                try {
                    // Most videos have an index at the end that players want first. Some don't,
                    // so this isn't worth a long wait.
                    read(Math.max(0, si.length - SOME_BYTES), END_WAIT_MS);
                } catch (IOException ignored) {
                }
            } catch (IOException e) {
                problem = e;
            } finally {
                noteUsed(si.infoHash);
                done = true;
            }
        }

        /**
         * Tries it with the connections the engine still has from a moment ago, as finding people
         * again can take long. Returns whether that worked.
         */
        private boolean readAsIs() throws IOException {
            long[] had = isRecent(si.infoHash) ? progress(si) : null;
            if (had == null) return false;
            try {
                // Without anything received it is still looking for people, so let it go on.
                read(0, had[2] > 0 ? AS_IS_WAIT_MS : SEARCH_WAIT_MS);
                long[] now = progress(si);
                // What was read may have been here already, and there has to be more to come.
                if (now != null && now[0] > 0) return true;
            } catch (IOException e) {
                if (cancelled) throw e;
            }
            waitForIdle();
            return false;
        }

        /** The engine takes a moment to notice that a request was given up. */
        private void waitForIdle() {
            try {
                for (int i = 0; i < 8 && !cancelled; i++) {
                    JSONObject eng = StremioServer.fetchAllStats().optJSONObject(si.infoHash);
                    JSONArray reading = eng == null ? null : eng.optJSONArray("selections");
                    if (reading == null || reading.length() == 0) return;
                    Thread.sleep(250);
                }
            } catch (Exception ignored) {
                // Then it is used as it is.
            }
        }

        /**
         * How much has arrived of what this waits for, from 0 to 1. received is the engine's
         * count, see progress.
         */
        float part(long received) {
            boolean end = startDone;
            long all = startBytes + endBytes, since = before;
            if (all == 0 || since < 0) return 0;
            long got = Math.max(0, received - since);
            return (end ? startBytes + Math.min(endBytes, got) : Math.min(startBytes, got))
                    / (float) all;
        }

        private long received() {
            long[] p = progress(si);
            return p == null ? -1 : p[2];
        }

        /**
         * The engine only fetches whole pieces, and doesn't say how large they are. Asking it
         * for the end of the video shows which piece that is in, and so their size.
         */
        private void measure() {
            HttpURLConnection c = null;
            try {
                final HttpURLConnection end = c = open(urlOf(si), 5000);
                final long from = Math.max(0, si.length - SOME_BYTES);
                c.setRequestProperty("Range", "bytes=" + from + "-" + (si.length - 1));
                new Thread(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            end.getResponseCode();
                        } catch (IOException ignored) {
                            // Closed below, once the engine has shown the piece.
                        }
                    }
                }, "stream-measure").start();
                for (int i = 0; i < 12 && !cancelled; i++) {
                    Thread.sleep(50);
                    JSONObject eng = StremioServer.fetchAllStats().optJSONObject(si.infoHash);
                    JSONArray reading = eng == null ? null : eng.optJSONArray("selections");
                    if (reading == null || reading.length() == 0) continue;
                    long piece = reading.getJSONObject(reading.length() - 1).getLong("from");
                    long start = eng.getJSONArray("files").getJSONObject(si.fileIdx)
                            .getLong("offset");
                    long size = pieceSize(start + from, piece);
                    startBytes = size == 0 ? 0 : wholePieces(start, size);
                    endBytes = size == 0 ? 0 : wholePieces(start + from, size);
                    return;
                }
            } catch (Exception ignored) {
                // The title then only fills once it's done.
            } finally {
                if (c != null) c.disconnect();
            }
        }

        /** Pieces are a power of two in size. 0 if none fits. */
        static long pieceSize(long at, long piece) {
            for (long size = 16 * 1024; piece > 0 && size <= 64 * 1024 * 1024; size *= 2) {
                if (at / size == piece) return size;
            }
            return 0;
        }

        private static long wholePieces(long from, long size) {
            return ((from + SOME_BYTES - 1) / size - from / size + 1) * size;
        }

        /** Not for the main thread. */
        void cancel() {
            cancelled = true;
            HttpURLConnection c = connection;
            if (c != null) c.disconnect();
        }

        /** Without a time limit, as it is up to the user how long to wait. */
        private HttpURLConnection open(String url, int timeoutMs) throws IOException {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(4000);
            c.setReadTimeout(timeoutMs);
            connection = c;
            if (cancelled) throw new IOException("Cancelled");
            return c;
        }

        /** Answers once the engine knows what is in the torrent. */
        private void create() throws IOException {
            List<String> sources = new ArrayList<String>(si.sources);
            String dht = "dht:" + si.infoHash;
            if (!sources.contains(dht)) sources.add(dht);
            HttpURLConnection c = open(StremioServer.BASE + "/" + si.infoHash + "/create", 0);
            try {
                byte[] body = new JSONObject()
                        .put("torrent", new JSONObject().put("infoHash", si.infoHash))
                        .put("peerSearch", new JSONObject().put("min", 40).put("max", 150)
                                .put("sources", new JSONArray(sources)))
                        .put("guessFileIdx", false).toString().getBytes("UTF-8");
                c.setRequestMethod("POST");
                c.setDoOutput(true);
                c.setRequestProperty("Content-Type", "application/json");
                try (OutputStream out = c.getOutputStream()) {
                    out.write(body);
                }
                if (c.getResponseCode() != 200) {
                    throw new IOException("HTTP " + c.getResponseCode());
                }
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[8192];
                    while (in.read(buf) > 0) {
                        // Nothing in the answer is needed.
                    }
                }
            } catch (JSONException e) {
                throw new IOException("Couldn't open the stream");
            } finally {
                c.disconnect();
            }
        }

        private void read(long from, int timeoutMs) throws IOException {
            HttpURLConnection c = open(urlOf(si), timeoutMs);
            try {
                c.setRequestProperty("Range", "bytes=" + from + "-"
                        + (Math.min(si.length, from + SOME_BYTES) - 1));
                if (c.getResponseCode() / 100 != 2) {
                    throw new IOException("HTTP " + c.getResponseCode());
                }
                try (InputStream in = c.getInputStream()) {
                    byte[] buf = new byte[8192];
                    int have = 0, n;
                    while (have < SOME_BYTES && (n = in.read(buf)) > 0) have += n;
                    if (have == 0) throw new IOException("The stream stopped");
                }
            } finally {
                c.disconnect();
            }
        }
    }

    /**
     * How many people the engine is connected to for a stream, bytes per second, and all it has
     * received for it; or null.
     */
    static long[] progress(StremioServer.StreamInfo si) {
        try {
            JSONObject eng = StremioServer.fetchAllStats().optJSONObject(si.infoHash);
            return eng == null ? null
                    : new long[]{eng.optLong("peers"), (long) eng.optDouble("downloadSpeed", 0),
                    eng.optLong("downloaded")};
        } catch (Exception e) {
            return null;
        }
    }

    private static final int RECENT_MS = 5 * 60_000;
    private static volatile String usedHash; // the last one
    private static volatile long usedAt;

    /** For when a player with it was closed. */
    static void noteUsed(File f) {
        try {
            if (is(f)) noteUsed(read(f).infoHash);
        } catch (IOException ignored) {
            // The stream was removed.
        }
    }

    private static void noteUsed(String hash) {
        usedAt = SystemClock.elapsedRealtime();
        usedHash = hash;
    }

    private static boolean isRecent(String hash) {
        return hash.equals(usedHash) && SystemClock.elapsedRealtime() - usedAt < RECENT_MS;
    }

    /**
     * Makes the engine start over with a torrent nothing is using. After sitting idle it can be
     * left with a handful of connections that no longer send anything, and it keeps those.
     */
    private static void dropIfIdle(String hash) {
        try {
            JSONObject eng = StremioServer.fetchAllStats().optJSONObject(hash);
            JSONArray inUse = eng == null ? null : eng.optJSONArray("selections");
            if (eng == null || (inUse != null && inUse.length() > 0)
                    || eng.optDouble("downloadSpeed", 0) > 0) return;
            HttpURLConnection c = (HttpURLConnection) new URL(StremioServer.BASE + "/" + hash
                    + "/remove").openConnection();
            c.setConnectTimeout(3000);
            c.setReadTimeout(5000);
            c.getResponseCode();
            c.disconnect();
        } catch (Exception ignored) {
            // It may still work as it is.
        }
    }

    /**
     * A copy of a subtitle file where VLC and MX Player can read it. They only take a plain path,
     * and the app's own storage is closed to them. The number is its place in the video's list.
     */
    static File shareSubtitle(Context ctx, File sub, int number) throws IOException {
        File[] shared = ctx.getExternalMediaDirs();
        if (shared.length == 0 || shared[0] == null) throw new IOException("No shared storage");
        String name = sub.getName();
        File out = new File(shared[0], "subtitle" + (number == 0 ? "" : number)
                + name.substring(name.lastIndexOf('.')));
        SubtitleDelay.write(out, SubtitleDelay.read(sub));
        return out;
    }
}
