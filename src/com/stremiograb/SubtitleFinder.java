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
import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * Finds English subtitles online, from the same places Stremio uses: its title catalogue
 * (Cinemeta) and the OpenSubtitles add-on. Neither needs an account.
 */
final class SubtitleFinder {
    private static final String CATALOGUE = "https://v3-cinemeta.strem.io/catalog/";
    /** What the search box on IMDb's own site uses. */
    private static final String IMDB = "https://v3.sg.media-imdb.com/suggestion/x/";
    private static final String DETAILS = "https://v3-cinemeta.strem.io/meta/";
    private static final String SUBTITLES = "https://opensubtitles-v3.strem.io/subtitles/";
    static final int HASH_CHUNK = 65536;

    private SubtitleFinder() {
    }

    /** A movie or show from the catalogue. */
    static final class Title {
        String id;
        String name;
        int year;
        String poster = "";

        String label() {
            return year > 0 ? name + " (" + year + ")" : name;
        }
    }

    static final class Subtitle {
        String url;
        String release;
        String fileName;
        boolean usual; // the one Stremio plays by itself
        int match; // how much its name is like the video's, see bestFirst

        String label() {
            // "Star Trek: Voyager (1995)" says nothing about which one it is.
            if (!fileName.isEmpty() && release.matches(".*\\(\\d{4}\\)")) {
                return SubtitleMatcher.stem(fileName);
            }
            return !release.isEmpty() ? release : !fileName.isEmpty() ? fileName : "Unnamed";
        }
    }

    // ------------------------------------------------------------------ Titles

    static List<Title> findTitles(VideoTitle v) throws IOException {
        return search(v.isEpisode() ? "series" : "movie", v.name);
    }

    /** By name, with the type "movie" or "series". */
    static List<Title> search(String type, String name) throws IOException {
        List<Title> out = new ArrayList<Title>();
        if (name.isEmpty()) return out;
        String json = getText(CATALOGUE + type + "/top/search=" + encode(name) + ".json");
        try {
            JSONArray metas = new JSONObject(json).optJSONArray("metas");
            for (int i = 0; metas != null && i < metas.length(); i++) {
                JSONObject m = metas.getJSONObject(i);
                Title t = new Title();
                t.id = m.optString("id");
                t.name = m.optString("name");
                String info = m.optString("releaseInfo"); // "1968", or "2016-2018" for a show
                t.year = info.matches("\\d{4}.*") ? Integer.parseInt(info.substring(0, 4)) : 0;
                t.poster = m.optString("poster");
                if (t.id.matches("tt\\d+")) out.add(t);
            }
        } catch (JSONException e) {
            throw new IOException("Unexpected answer from the title search");
        }
        return out;
    }

    /**
     * The title the library has for a video, or else the one Stremio's player gave when it was
     * saved. Null if there is only the file name to go by. Sets the season and episode if the
     * file name has none and Stremio's title tells.
     */
    static Title known(Context ctx, File video, VideoTitle v) throws IOException {
        Title t = Library.known(ctx, video);
        if (t != null) return t;
        StremioTitles.Note note = StremioTitles.find(ctx, video);
        if (note == null) return null;
        return !note.id.isEmpty() ? note.picked() : named(note, v, video.getName());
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

    /**
     * Tells apart shows that share a name ("Voltron") by the episode's name, when the file
     * name includes it. Null unless exactly one show fits.
     */
    static Title byEpisodeName(VideoTitle v, List<Title> found, String fileName)
            throws IOException {
        String want = VideoTitle.key(v.name);
        if (!v.isEpisode() || want.length() < 3) return null;
        Title match = null;
        int asked = 0;
        for (Title t : found) {
            if (!VideoTitle.key(t.name).startsWith(want) || asked++ == 6) continue;
            if (!namesEpisode(getText(DETAILS + "series/" + t.id + ".json"), v, fileName)) continue;
            if (match != null) return null;
            match = t;
        }
        return match;
    }

    /**
     * The movie or show Stremio's player named, which the file name may not. Null if several fit.
     * Sets the season and episode, if the file name has none, from the episode's name.
     */
    static Title named(StremioTitles.Note note, VideoTitle v, String fileName)
            throws IOException {
        VideoTitle want = new VideoTitle();
        want.name = note.title;
        want.year = v.year;
        if (!v.isEpisode() && !note.episode.isEmpty()) {
            Title match = null;
            int[] at = null;
            int asked = 0;
            for (Title t : search("series", note.title)) {
                if (!VideoTitle.key(t.name).equals(VideoTitle.key(note.title))) continue;
                if (asked++ == 6) break;
                int[] found = episodeCalled(getText(DETAILS + "series/" + t.id + ".json"),
                        note.episode);
                if (found == null) continue;
                if (match != null) return null;
                match = t;
                at = found;
            }
            if (match != null) {
                v.season = at[0];
                v.episode = at[1];
                return match;
            }
        }
        List<Title> found = search(v.isEpisode() ? "series" : "movie", note.title);
        Title t = certain(want, found);
        if (t == null && want.year > 0) {
            want.year = 0; // the file name's may be wrong, or an episode's own
            t = certain(want, found);
        }
        if (t == null && v.isEpisode()) t = sameNamed(note, v, found, fileName);
        return t != null ? t : missing(want, v.isEpisode(), found);
    }

    /**
     * Tells apart shows with the very same name ("Scrubs", from 2001 and 2026): the one whose
     * episode of that number has the name Stremio's player gave, or else one in the file name, or
     * else the only one that has come that far. Null if that doesn't leave exactly one.
     */
    private static Title sameNamed(StremioTitles.Note note, VideoTitle v, List<Title> found,
                                   String fileName) throws IOException {
        List<Title> byPlayer = new ArrayList<Title>();
        List<Title> byFile = new ArrayList<Title>();
        List<Title> aired = new ArrayList<Title>();
        int asked = 0;
        for (Title t : found) {
            if (t.year == 0 || !VideoTitle.key(t.name).equals(VideoTitle.key(note.title))) continue;
            if (asked++ == 6) break;
            String show = getText(DETAILS + "series/" + t.id + ".json");
            String episode = episodeName(show, v);
            if (episode == null) continue;
            aired.add(t);
            if (!episode.isEmpty() && episode.equals(VideoTitle.key(note.episode))
                    || namesEpisode(show, v, note.episode)) byPlayer.add(t);
            if (namesEpisode(show, v, fileName)) byFile.add(t);
        }
        for (List<Title> fits : Arrays.asList(byPlayer, byFile, aired)) {
            if (fits.size() == 1) return fits.get(0);
            if (fits.size() > 1) return null;
        }
        return null;
    }

    /** What the show calls this season and episode, as a key; null if it hasn't been on yet. */
    private static String episodeName(String showJson, VideoTitle v) throws IOException {
        SimpleDateFormat day = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
        String today = day.format(new Date());
        try {
            JSONArray episodes = new JSONObject(showJson).getJSONObject("meta")
                    .optJSONArray("videos");
            for (int i = 0; episodes != null && i < episodes.length(); i++) {
                JSONObject e = episodes.getJSONObject(i);
                if (!isEpisode(e, v)) continue;
                String released = e.optString("released");
                if (released.length() >= 10 && released.substring(0, 10).compareTo(today) > 0) {
                    return null;
                }
                return VideoTitle.key(e.optString("name"));
            }
            return null;
        } catch (JSONException e) {
            throw new IOException("Unexpected answer from the title search");
        }
    }

    /**
     * The catalogue has titles its own search doesn't find, such as many short films. For one of
     * those, IMDb's search gives the id to ask for it by. Null if the catalogue did find that
     * name (so it is only unclear which one), or if it isn't certain here either.
     */
    static Title missing(VideoTitle v, boolean show, List<Title> found) {
        String want = VideoTitle.key(v.name);
        if (want.isEmpty()) return null;
        for (Title t : found) {
            if (t.year > 0 && VideoTitle.key(t.name).equals(want)) return null;
        }
        try {
            Title t = certain(v, imdbTitles(getText(IMDB + encode(v.name) + ".json"), show));
            if (t == null) return null;
            JSONObject m = new JSONObject(getText(DETAILS + (show ? "series/" : "movie/")
                    + t.id + ".json")).optJSONObject("meta");
            if (m == null || !t.id.equals(m.optString("id"))) return null;
            t.poster = m.optString("poster");
            return t;
        } catch (IOException | JSONException e) {
            return null; // it is only a second try
        }
    }

    static List<Title> imdbTitles(String json, boolean show) throws JSONException {
        List<Title> out = new ArrayList<Title>();
        JSONArray all = new JSONObject(json).optJSONArray("d");
        for (int i = 0; all != null && i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o == null || !o.optString("id").matches("tt\\d+")) continue;
            String kind = o.optString("qid");
            if (!kind.matches(show ? "tvSeries|tvMiniSeries"
                    : "movie|short|tvMovie|tvShort|tvSpecial|video")) continue;
            Title t = new Title();
            t.id = o.optString("id");
            t.name = o.optString("l");
            t.year = o.optInt("y");
            out.add(t);
        }
        return out;
    }

    /** {season, episode}, or null unless exactly one has that name. */
    static int[] episodeCalled(String showJson, String name) throws IOException {
        try {
            JSONArray episodes = new JSONObject(showJson).getJSONObject("meta")
                    .optJSONArray("videos");
            int[] out = null;
            for (int i = 0; episodes != null && i < episodes.length(); i++) {
                JSONObject e = episodes.getJSONObject(i);
                if (!VideoTitle.key(name).equals(VideoTitle.key(e.optString("name")))) continue;
                int number = e.optInt("episode", e.optInt("number", 0));
                if (number <= 0) continue;
                if (out != null) return null;
                out = new int[]{e.optInt("season"), number};
            }
            return out;
        } catch (JSONException e) {
            throw new IOException("Unexpected answer from the title search");
        }
    }

    /**
     * What the catalogue says about a title: "about", "runtime", "rating", "genres", and
     * "episode" (its name), leaving out what it doesn't have. For an episode, "about" is the
     * episode's own description if there is one.
     */
    static JSONObject details(Title t, VideoTitle v) throws IOException {
        String json = getText(DETAILS + (v.isEpisode() ? "series/" : "movie/") + t.id + ".json");
        try {
            JSONObject m = new JSONObject(json).getJSONObject("meta");
            JSONObject out = new JSONObject();
            putText(out, "about", clean(m, "description"));
            putText(out, "runtime", clean(m, "runtime"));
            putText(out, "rating", clean(m, "imdbRating"));
            JSONArray genres = m.optJSONArray("genres");
            StringBuilder sb = new StringBuilder();
            for (int i = 0; genres != null && i < genres.length() && i < 3; i++) {
                sb.append(i == 0 ? "" : ", ").append(genres.optString(i));
            }
            putText(out, "genres", sb.toString());
            JSONArray episodes = v.isEpisode() ? m.optJSONArray("videos") : null;
            for (int i = 0; episodes != null && i < episodes.length(); i++) {
                JSONObject e = episodes.getJSONObject(i);
                if (!isEpisode(e, v)) continue;
                putText(out, "episode", clean(e, "name"));
                putText(out, "about", clean(e, "overview"));
                break;
            }
            return out;
        } catch (JSONException e) {
            throw new IOException("Unexpected answer from the title search");
        }
    }

    private static void putText(JSONObject o, String field, String text) throws JSONException {
        if (!text.isEmpty()) o.put(field, text);
    }

    private static boolean isEpisode(JSONObject e, VideoTitle v) {
        return e.optInt("season", -1) == v.season
                && e.optInt("episode", e.optInt("number", -1)) == v.episode;
    }

    /** Whether the show's own name for this season and episode is in the file name. */
    static boolean namesEpisode(String showJson, VideoTitle v, String fileName)
            throws IOException {
        try {
            JSONArray episodes = new JSONObject(showJson).getJSONObject("meta")
                    .optJSONArray("videos");
            for (int i = 0; episodes != null && i < episodes.length(); i++) {
                JSONObject e = episodes.getJSONObject(i);
                if (!isEpisode(e, v)) continue;
                String name = VideoTitle.key(e.optString("name"));
                // "Pilot" or "Episode 1" would fit any show.
                if (name.length() >= 6 && !name.matches("episode\\d+")
                        && VideoTitle.key(fileName).contains(name)) return true;
            }
            return false;
        } catch (JSONException e) {
            throw new IOException("Unexpected answer from the title search");
        }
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
            extra = "videoHash=" + hash + "&videoSize=" + Streams.sizeOf(video) + "&" + extra;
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

    /**
     * Puts the ones made for a release like this one first, as another release can start at
     * another time. The service doesn't look at the file name, and even lists other episodes.
     * Equal ones stay in its own order, so without anything to go by its first one stays first.
     */
    static List<Subtitle> bestFirst(List<Subtitle> subs, String videoName, final VideoTitle v) {
        if (!subs.isEmpty()) subs.get(0).usual = true;
        final Set<String> want = words(SubtitleMatcher.stem(videoName));
        // Every one of them is for this title, and "S01E04" is compared as a number.
        want.removeAll(words(v.name));
        want.removeAll(Arrays.asList("and", "the", "of", "a", "in", "to", "en", "eng", "english"));
        for (String w : new ArrayList<String>(want)) {
            if (w.matches("(19|20)\\d\\d|s\\d+|e\\d+|s\\d+e\\d+|\\d+x\\d+")) want.remove(w);
        }
        for (Subtitle s : subs) {
            Set<String> has = words(s.release + " " + s.fileName);
            s.match = 0;
            for (String w : want) {
                if (has.contains(w)) s.match += COMMON.matcher(w).matches() ? 1 : 3;
            }
            int episode = v.isEpisode() ? sameEpisode(s, v) : 0;
            s.match += episode < 0 ? OTHER_EPISODE : episode;
            if (has.contains("forced")) s.match += FORCED;
        }
        List<Subtitle> out = new ArrayList<Subtitle>(subs);
        Collections.sort(out, new Comparator<Subtitle>() {
            @Override
            public int compare(Subtitle a, Subtitle b) {
                return Integer.compare(b.match, a.match);
            }
        });
        return out;
    }

    private static final int OTHER_EPISODE = -1000;
    /** Those only have the few lines that are in another language. */
    private static final int FORCED = -500;
    /** Says little about which release it is: picture size, codecs and bare numbers. */
    private static final Pattern COMMON = Pattern.compile(
            "\\d+[pi]?|4k|uhd|[xh]26[45]|hevc|avc|xvid|divx|10bit|aac|ac3|e?ac3|ddp?|dts|hdr|.");

    /** 1 if its name has the same season and episode, -1 if another one, 0 if none. */
    private static int sameEpisode(Subtitle s, VideoTitle v) {
        int out = 0;
        for (String name : new String[]{s.release, s.fileName}) {
            VideoTitle t = VideoTitle.parse(name + ".srt");
            if (!t.isEpisode()) continue;
            if (t.season != v.season || t.episode != v.episode) return -1;
            out = 1;
        }
        return out;
    }

    /** In small letters, with the different ways to write where a release came from made equal. */
    private static Set<String> words(String s) {
        s = s.toLowerCase(Locale.US)
                .replaceAll("(?<![a-z0-9])(blu[ ._-]?ray|b[dr][ ._-]?rip)(?![a-z0-9])", "bluray")
                .replaceAll("(?<![a-z0-9])web[ ._-]?(dl|rip)(?![a-z0-9])", "web")
                .replaceAll("(?<![a-z0-9])dvd[ ._-]?(rip|scr)?(?![a-z0-9])", "dvd ")
                .replaceAll("(?<![a-z0-9])([xh])[ ._]?(26[45])(?![a-z0-9])", "$1$2");
        Set<String> out = new HashSet<String>(Arrays.asList(s.split("[^\\p{L}\\p{N}]+")));
        out.remove("");
        return out;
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
        if (Streams.is(video)) return Streams.hashOf(video);
        long size = video.length();
        if (size < 2 * HASH_CHUNK) return null;
        byte[] start = new byte[HASH_CHUNK], end = new byte[HASH_CHUNK];
        try (RandomAccessFile f = new RandomAccessFile(video, "r")) {
            f.readFully(start);
            f.seek(size - HASH_CHUNK);
            f.readFully(end);
        }
        return videoHash(size, start, end);
    }

    /** From the video's size and at least its first and last 64 KB. */
    static String videoHash(long size, byte[] start, byte[] end) {
        long sum = size;
        for (byte[] part : new byte[][]{start, end}) {
            ByteBuffer b = ByteBuffer.wrap(part, 0, HASH_CHUNK).order(ByteOrder.LITTLE_ENDIAN);
            while (b.hasRemaining()) sum += b.getLong();
        }
        return String.format("%016x", sum);
    }

    // ------------------------------------------------------------------ Automatic

    /**
     * Adds English subtitles to a finished video that has none: the ones that suit its file
     * name best, or else those Stremio would use. Returns a short note for the downloads list, or "" if there was nothing to do.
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
            VideoTitle v = Library.parse(ctx, video);
            Title title = known(ctx, video, v);
            if (title == null) title = certain(v, findTitles(v));
            if (title == null) return "No subtitles (not sure which title this is)";
            List<Subtitle> subs = find(title, v, video);
            if (subs.isEmpty()) return "No English subtitles found";
            // A delay set in Stremio is for the one that it plays.
            Long set = StremioDelays.get(ctx, video.getName(), Streams.sizeOf(video));
            Subtitle best = bestFirst(subs, video.getName(), v).get(0);
            if (set != null && set != 0) best = subs.get(0);
            save(best, video);
            SubtitleDelay.noteDownloaded(ctx, video, best.usual);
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

    static byte[] get(String url, int limit) throws IOException {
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
