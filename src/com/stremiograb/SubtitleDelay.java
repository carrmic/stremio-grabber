package com.stremiograb;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;

/**
 * Builds a delay into a subtitle file, so every player shows it in sync. The file as it was
 * before any delay is kept in the app's own storage, so a delay can be changed or removed at
 * any time without losing lines.
 */
final class SubtitleDelay {
    static final long MAX_MS = 60 * 60 * 1000L;
    private static final String PREFS = "subtitle_delay";
    private static final int MAX_BYTES = 10 * 1024 * 1024;

    private static final Pattern TIMING = Pattern.compile(
            "^(\\s*)((?:\\d+:)?\\d{1,2}:\\d{2}[,.]\\d{1,3})(\\s*-->\\s*)"
                    + "((?:\\d+:)?\\d{1,2}:\\d{2}[,.]\\d{1,3})(.*)$", Pattern.DOTALL);
    private static final Pattern TIME = Pattern.compile(
            "(?:(\\d+):)?(\\d{1,2}):(\\d{2})([,.])(\\d{1,3})");

    private SubtitleDelay() {
    }

    static boolean canAdjust(String name) {
        String n = name.toLowerCase(Locale.US);
        return n.endsWith(".srt") || n.endsWith(".vtt");
    }

    /** "+54.5 s", "-2 s" or "0 s". */
    static String label(long ms) {
        String n = String.format(Locale.US, "%.3f", Math.abs(ms) / 1000.0)
                .replaceAll("0+$", "").replaceAll("\\.$", "");
        return (ms > 0 ? "+" : ms < 0 ? "−" : "") + n + " s";
    }

    // ------------------------------------------------------------------ State

    /** What is known about one subtitle file. It only counts while the file is unchanged. */
    private static JSONObject state(Context ctx, File sub, byte[] now) {
        String raw = prefs(ctx).getString(key(sub), null);
        if (raw == null) return null;
        try {
            JSONObject o = new JSONObject(raw);
            return o.optLong("crc", -1) == crc(now) ? o : null;
        } catch (JSONException e) {
            return null;
        }
    }

    private static void putState(Context ctx, File sub, File video, byte[] content, long ms,
                                 boolean usual, boolean byHand) throws IOException {
        try {
            JSONObject o = new JSONObject();
            o.put("path", sub.getPath());
            o.put("video", video == null ? "" : video.getPath());
            o.put("crc", crc(content));
            o.put("ms", ms);
            o.put("usual", usual);
            o.put("byHand", byHand);
            prefs(ctx).edit().putString(key(sub), o.toString()).apply();
        } catch (JSONException e) {
            throw new IOException(e.toString());
        }
    }

    /** The delay already built into this file, as far as Grabber knows. */
    static synchronized long current(Context ctx, File sub) {
        try {
            JSONObject o = state(ctx, sub, read(sub));
            return o == null ? 0 : o.optLong("ms", 0);
        } catch (IOException e) {
            return 0;
        }
    }

    /**
     * Remembers a subtitle Grabber just fetched.
     *
     * @param usual it is the one Stremio plays by default, so Stremio's delay fits it
     */
    static synchronized void noteDownloaded(Context ctx, File video, boolean usual) {
        prune(ctx);
        File sub = SubtitleFinder.fileFor(video);
        try {
            putState(ctx, sub, video, read(sub), 0, usual, false);
        } catch (IOException ignored) {
        }
    }

    /** Forgets files that are gone. An unplugged drive doesn't count as gone. */
    private static void prune(Context ctx) {
        SharedPreferences p = prefs(ctx);
        for (String k : p.getAll().keySet()) {
            try {
                File f = new File(new JSONObject(p.getString(k, "{}")).optString("path"));
                File dir = f.getParentFile();
                if (f.exists() || dir == null || !dir.isDirectory()) continue;
            } catch (JSONException ignored) {
            }
            p.edit().remove(k).apply();
            new File(originals(ctx), k).delete();
        }
    }

    // ------------------------------------------------------------------ Applying

    /** Sets the total delay of a subtitle file. Zero puts the file back as it was. */
    static synchronized void apply(Context ctx, File sub, File video, long ms, boolean byHand)
            throws IOException {
        if (Math.abs(ms) > MAX_MS) throw new IOException("That delay is too long");
        byte[] now = read(sub);
        JSONObject st = state(ctx, sub, now);
        long had = st == null ? 0 : st.optLong("ms", 0);
        boolean usual = st != null && st.optBoolean("usual");
        File saved = new File(originals(ctx), key(sub));
        byte[] original = now;
        if (had != 0) {
            if (!saved.isFile()) throw new IOException("The original timing is missing");
            original = read(saved);
        }
        byte[] out = ms == 0 ? original : shift(original, ms);
        if (ms != had) {
            if (had == 0) write(saved, original);
            write(sub, out);
        }
        putState(ctx, sub, video, out, ms, usual, byHand);
        if (ms == 0) saved.delete();
    }

    /**
     * Builds in the delay set in Stremio for this video, if there is one, Grabber fetched the
     * subtitle Stremio uses, and the user hasn't chosen a delay here.
     *
     * @return the delay, or null if nothing was changed
     */
    static synchronized Long applyFromStremio(Context ctx, File video) {
        Long ms = StremioDelays.get(ctx, video.getName(), Streams.sizeOf(video));
        File sub = SubtitleFinder.fileFor(video);
        if (ms == null || !sub.isFile()) return null;
        try {
            JSONObject st = state(ctx, sub, read(sub));
            if (st == null || !st.optBoolean("usual") || st.optBoolean("byHand")
                    || st.optLong("ms", 0) == ms) return null;
            apply(ctx, sub, video, ms, false);
            return ms;
        } catch (IOException e) {
            return null;
        }
    }

    /** Brings every subtitle Grabber fetched up to date with the delays set in Stremio. */
    static void applyAllFromStremio(Context ctx) {
        List<File> videos = new ArrayList<File>();
        for (Object raw : prefs(ctx).getAll().values()) {
            try {
                String v = new JSONObject(String.valueOf(raw)).optString("video");
                if (!v.isEmpty()) videos.add(new File(v));
            } catch (JSONException ignored) {
            }
        }
        for (File v : videos) {
            if (v.isFile()) applyFromStremio(ctx, v);
        }
    }

    // ------------------------------------------------------------------ Shifting

    static byte[] shift(byte[] data, long ms) throws IOException {
        // Only digits change, so any one-byte or UTF-8 text survives being read as Latin-1.
        Charset cs = StandardCharsets.ISO_8859_1;
        if (data.length >= 2 && (data[0] & 0xff) == 0xff && (data[1] & 0xff) == 0xfe) {
            cs = StandardCharsets.UTF_16LE;
        } else if (data.length >= 2 && (data[0] & 0xff) == 0xfe && (data[1] & 0xff) == 0xff) {
            cs = StandardCharsets.UTF_16BE;
        }
        List<String> out = new ArrayList<String>();
        boolean skipping = false;
        int cues = 0;
        for (String line : new String(data, cs).split("(?<=\n)")) {
            Matcher m = TIMING.matcher(line);
            if (m.matches()) {
                cues++;
                skipping = false;
                long from = parse(m.group(2)) + ms;
                long to = parse(m.group(4)) + ms;
                if (to <= 0) {
                    // It would end before the movie starts: drop it, with the number above it.
                    int last = out.size() - 1;
                    if (last >= 0 && out.get(last).trim().matches("\\d+")) out.remove(last);
                    skipping = true;
                    continue;
                }
                out.add(m.group(1) + format(Math.max(0, from), m.group(2)) + m.group(3)
                        + format(to, m.group(4)) + m.group(5));
            } else if (skipping) {
                if (line.trim().isEmpty()) skipping = false;
            } else {
                out.add(line);
            }
        }
        if (cues == 0) throw new IOException("No subtitle times found in that file");
        StringBuilder sb = new StringBuilder();
        for (String s : out) sb.append(s);
        return sb.toString().getBytes(cs);
    }

    private static long parse(String t) {
        Matcher m = TIME.matcher(t);
        if (!m.matches()) return 0;
        long h = m.group(1) == null ? 0 : Long.parseLong(m.group(1));
        String frac = (m.group(5) + "00").substring(0, 3);
        return ((h * 60 + Long.parseLong(m.group(2))) * 60 + Long.parseLong(m.group(3))) * 1000
                + Long.parseLong(frac);
    }

    /** Writes a time the way the file already does: "," or ".", with or without hours. */
    private static String format(long ms, String like) {
        Matcher m = TIME.matcher(like);
        boolean hours = !m.matches() || m.group(1) != null || ms >= 3600000;
        String sep = like.indexOf(',') >= 0 ? "," : ".";
        String rest = String.format(Locale.US, "%02d:%02d%s%03d",
                ms / 60000 % 60, ms / 1000 % 60, sep, ms % 1000);
        return hours ? String.format(Locale.US, "%02d:", ms / 3600000) + rest : rest;
    }

    // ------------------------------------------------------------------ Files

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static File originals(Context ctx) {
        File dir = new File(ctx.getFilesDir(), "subtitle-originals");
        dir.mkdirs();
        return dir;
    }

    private static String key(File sub) {
        String path;
        try {
            path = sub.getCanonicalPath();
        } catch (IOException e) {
            path = sub.getAbsolutePath();
        }
        return sha1(path);
    }

    static String sha1(String s) {
        try {
            StringBuilder sb = new StringBuilder();
            for (byte b : MessageDigest.getInstance("SHA-1")
                    .digest(s.getBytes(StandardCharsets.UTF_8))) {
                sb.append(String.format("%02x", b));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static long crc(byte[] data) {
        CRC32 c = new CRC32();
        c.update(data);
        return c.getValue();
    }

    static byte[] read(File f) throws IOException {
        if (f.length() > MAX_BYTES) throw new IOException("That file is too large for subtitles");
        try (FileInputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        }
    }

    /** Replaces a file only once the new content is safely on the drive. */
    static void write(File target, byte[] data) throws IOException {
        File tmp = new File(target.getPath() + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
                out.getFD().sync();
            }
            if (!tmp.renameTo(target)
                    && (target.exists() && !target.delete() || !tmp.renameTo(target))) {
                throw new IOException("Couldn't save the subtitle file");
            }
        } finally {
            tmp.delete();
        }
    }
}
