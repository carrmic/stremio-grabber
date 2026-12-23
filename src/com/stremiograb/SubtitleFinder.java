package com.stremiograb;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Finds English subtitles online, from the same places Stremio uses: its title catalogue
 * (Cinemeta) and the OpenSubtitles add-on. Neither needs an account.
 */
final class SubtitleFinder {
    private static final String CATALOGUE = "https://v3-cinemeta.strem.io/catalog/";
    private static final String SUBTITLES = "https://opensubtitles-v3.strem.io/subtitles/";
    private static final int HASH_CHUNK = 65536;

    private SubtitleFinder() {
    }

    /** A movie or show from the catalogue. */
    static final class Title {
        String id;
        String name;
        int year;

        String label() {
            return year > 0 ? name + " (" + year + ")" : name;
        }
    }

    static final class Subtitle {
        String url;
        String release;
        String fileName;

        String label() {
            return !release.isEmpty() ? release : !fileName.isEmpty() ? fileName : "Unnamed";
        }
    }

    // ------------------------------------------------------------------ Titles

    static List<Title> findTitles(VideoTitle v) throws IOException {
        List<Title> out = new ArrayList<Title>();
        if (v.name.isEmpty()) return out;
        String type = v.isEpisode() ? "series" : "movie";
        String json = getText(CATALOGUE + type + "/top/search=" + encode(v.name) + ".json");
        try {
            JSONArray metas = new JSONObject(json).optJSONArray("metas");
            for (int i = 0; metas != null && i < metas.length(); i++) {
                JSONObject m = metas.getJSONObject(i);
                Title t = new Title();
                t.id = m.optString("id");
                t.name = m.optString("name");
                String info = m.optString("releaseInfo"); // "1968", or "2016-2018" for a show
                t.year = info.matches("\\d{4}.*") ? Integer.parseInt(info.substring(0, 4)) : 0;
                if (t.id.matches("tt\\d+")) out.add(t);
            }
        } catch (JSONException e) {
            throw new IOException("Unexpected answer from the title search");
        }
        return out;
    }

    /** The one title the file name clearly means, or null if that isn't certain. */
    static Title certain(VideoTitle v, List<Title> found) {
        String want = VideoTitle.key(v.name);
        Title best = null;
        int bestGap = Integer.MAX_VALUE;
        boolean tie = false;
        for (Title t : found) {
            // Entries without a year are unreleased or placeholder listings.
            if (t.year == 0 || !VideoTitle.key(t.name).equals(want)) continue;
            // Release years are often a year out between countries.
            int gap = v.year > 0 ? Math.abs(v.year - t.year) : 0;
            if (gap > 1) continue;
            if (gap < bestGap) {
                best = t;
                bestGap = gap;
                tie = false;
            } else if (gap == bestGap) {
                tie = true;
            }
        }
        return tie ? null : best;
    }

    // ------------------------------------------------------------------ Subtitles

    /**
     * English subtitles for a title, in the service's own order. Stremio plays the first one
     * in your language unless you pick another, so the first here is the one it would use.
     */
    static List<Subtitle> find(Title title, VideoTitle v, File video) throws IOException {
        String id = title.id + (v.isEpisode() ? ":" + v.season + ":" + v.episode : "");
        String extra = "filename=" + encode(video.getName());
        String hash = videoHash(video);
        if (hash != null) {
            extra = "videoHash=" + hash + "&videoSize=" + video.length() + "&" + extra;
        }
        String json = getText(SUBTITLES + (v.isEpisode() ? "series/" : "movie/")
                + encode(id) + "/" + extra + ".json");
        List<Subtitle> out = new ArrayList<Subtitle>();
        try {
            JSONArray subs = new JSONObject(json).optJSONArray("subtitles");
            for (int i = 0; subs != null && i < subs.length(); i++) {
                JSONObject o = subs.getJSONObject(i);
                Subtitle s = new Subtitle();
                s.url = o.optString("url");
                s.release = clean(o, "movieReleaseName");
                s.fileName = clean(o, "subtitleFileName");
                if ("eng".equals(o.optString("lang")) && s.url.startsWith("https://")) out.add(s);
            }
        } catch (JSONException e) {
            throw new IOException("Unexpected answer from OpenSubtitles");
        }
        return out;
    }

    private static String clean(JSONObject o, String field) {
        return o.isNull(field) ? "" : o.optString(field).trim();
    }

    /** Keeps the first (Stremio's pick) in place and puts the closest releases right after it. */
    static List<Subtitle> forChoosing(List<Subtitle> subs, String videoName) {
        if (subs.size() < 3) return subs;
        final Set<String> want = words(SubtitleMatcher.stem(videoName));
        List<Subtitle> rest = new ArrayList<Subtitle>(subs.subList(1, subs.size()));
        Collections.sort(rest, new Comparator<Subtitle>() {
            @Override
            public int compare(Subtitle a, Subtitle b) {
                return shared(b) - shared(a);
            }

            private int shared(Subtitle s) {
                Set<String> w = words(s.release + " " + s.fileName);
                w.retainAll(want);
                return w.size();
            }
        });
        rest.add(0, subs.get(0));
        return rest;
    }

    private static Set<String> words(String s) {
        return new HashSet<String>(Arrays.asList(
                s.toLowerCase(Locale.US).split("[^\\p{L}\\p{N}]+")));
    }

    /** Where the chosen subtitle is saved; a different choice later replaces it. */
    static File fileFor(File video) {
        return new File(video.getParentFile(),
                SubtitleMatcher.stem(video.getName()) + ".srt");
    }

    /** Older downloads used ".OpenSubtitles.eng.srt", which other players ignore. */
    static File legacyFileFor(File video) {
        return new File(video.getParentFile(),
                SubtitleMatcher.stem(video.getName()) + ".OpenSubtitles.eng.srt");
    }

    /**
     * Renames a leftover OpenSubtitles file to "<movie>.srt" so other players find it.
     * If that plain name is already taken, both files are left alone.
     */
    static void adoptLegacyName(File video) {
        if (video == null || video.getParentFile() == null) return;
        File dest = fileFor(video);
        File legacy = legacyFileFor(video);
        if (legacy.isFile() && !dest.exists()) legacy.renameTo(dest);
    }

    /** Renames leftover OpenSubtitles files for every video in a folder. */
    static void adoptLegacyInFolder(File dir) {
        File[] files = dir == null ? null : dir.listFiles();
        if (files == null) return;
        for (File f : files) {
            if (f.isFile() && SubtitleMatcher.isVideo(f.getName())) adoptLegacyName(f);
        }
    }

    static void save(Subtitle s, File video) throws IOException {
        byte[] data = get(s.url, 5 * 1024 * 1024);
        if (!new String(data, "ISO-8859-1").contains("-->")) {
            throw new IOException("That subtitle file is empty or damaged");
        }
        File target = fileFor(video);
        File tmp = new File(target.getPath() + ".tmp");
        try {
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(data);
                out.getFD().sync();
            }
            if (target.exists() && !target.delete() || !tmp.renameTo(target)) {
                throw new IOException("Couldn't save the subtitle file");
            }
            File legacy = legacyFileFor(video);
            if (legacy.isFile()) legacy.delete();
        } finally {
            tmp.delete();
        }
    }

    /** OpenSubtitles' fingerprint of a video: its size plus the sum of its first and last 64 KB. */
    static String videoHash(File video) throws IOException {
        long size = video.length();
        if (size < 2 * HASH_CHUNK) return null;
        long sum = size;
        byte[] buf = new byte[HASH_CHUNK];
        try (RandomAccessFile f = new RandomAccessFile(video, "r")) {
            for (long at : new long[]{0, size - HASH_CHUNK}) {
                f.seek(at);
                f.readFully(buf);
                ByteBuffer b = ByteBuffer.wrap(buf).order(ByteOrder.LITTLE_ENDIAN);
                while (b.hasRemaining()) sum += b.getLong();
            }
        }
        return String.format("%016x", sum);
    }

    // ------------------------------------------------------------------ Automatic

    /**
     * Adds English subtitles to a finished video that has none, using the same file Stremio
     * would. Returns a short note for the downloads list, or "" if there was nothing to do.
     */
    static String addIfMissing(Context ctx, File video) {
        if (!SubtitleMatcher.isVideo(video.getName())) return "";
        adoptLegacyName(video);
        for (File f : SubtitleMatcher.findSidecars(video)) {
            if (!SubtitleMatcher.isNamedAfter(f.getName(), video.getName())) continue;
            String lang = SubtitleMatcher.languageOf(f.getName(), video.getName());
            if (lang == null || lang.equals("eng")) return "";
        }
        if (VideoTracks.hasEnglishSubtitles(video)) return "";
        try {
            VideoTitle v = VideoTitle.parse(video.getName());
            Title title = certain(v, findTitles(v));
            if (title == null) return "No subtitles (not sure which title this is)";
            List<Subtitle> subs = find(title, v, video);
            if (subs.isEmpty()) return "No English subtitles found";
            save(subs.get(0), video);
            SubtitleDelay.noteDownloaded(ctx, video, true);
            Long delay = SubtitleDelay.applyFromStremio(ctx, video);
            return "English subtitles added" + (delay == null || delay == 0 ? ""
                    : ", delay " + SubtitleDelay.label(delay));
        } catch (Exception e) {
            return "Couldn't get subtitles";
        }
    }

    // ------------------------------------------------------------------ Network

    private static String encode(String s) throws IOException {
        return URLEncoder.encode(s, "UTF-8").replace("+", "%20");
    }

    private static String getText(String url) throws IOException {
        return new String(get(url, 8 * 1024 * 1024), "UTF-8");
    }

    private static byte[] get(String url, int limit) throws IOException {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        try {
            c.setConnectTimeout(8000);
            c.setReadTimeout(15000);
            int code = c.getResponseCode();
            if (code != 200) throw new IOException("The subtitle service answered with error " + code);
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                    if (out.size() > limit) throw new IOException("The answer was too large");
                }
                return out.toByteArray();
            }
        } finally {
            c.disconnect();
        }
    }
}
