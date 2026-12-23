package com.stremiograb;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Decides which subtitle files belong to which video, both inside a torrent (a season pack
 * holds subtitles for every episode) and in a folder on disk.
 */
public final class SubtitleMatcher {
    private static final String[] VIDEO_EXTS = {
            ".mp4", ".mkv", ".avi", ".mov", ".m4v", ".webm",
            ".wmv", ".flv", ".ts", ".m2ts", ".mpg", ".mpeg", ".ogm", ".3gp"
    };
    private static final String[] SUBTITLE_EXTS = {
            ".srt", ".vtt", ".ass", ".ssa", ".sub", ".smi"
    };
    /** Formats Stremio's player can be handed directly. */
    private static final String[] PLAYABLE_SUBTITLE_EXTS = {".srt", ".vtt", ".ass", ".ssa"};

    private static final Pattern SXXEYY =
            Pattern.compile("(?i)(?<![a-z0-9])s(\\d{1,2})[ ._-]*e(\\d{1,3})(?!\\d)");
    private static final Pattern NXNN =
            Pattern.compile("(?i)(?<![a-z0-9])(\\d{1,2})x(\\d{2,3})(?![a-z0-9])");

    /** Words that follow a language in subtitle names but aren't languages themselves. */
    private static final Set<String> NOT_LANGUAGES = new HashSet<String>(Arrays.asList(
            "hi", "sdh", "cc", "forced", "full", "sub", "subs", "subtitle", "subtitles",
            "srt", "utf", "web", "dl", "nf"));

    private static Map<String, String> languages;

    private SubtitleMatcher() {
    }

    private static boolean hasExt(String name, String[] exts) {
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.US);
        for (String ext : exts) {
            if (lower.endsWith(ext)) return true;
        }
        return false;
    }

    public static boolean isVideo(String name) {
        return hasExt(name, VIDEO_EXTS);
    }

    public static boolean isSubtitle(String name) {
        return hasExt(name, SUBTITLE_EXTS);
    }

    static String baseName(String path) {
        String p = path.replace('\\', '/');
        return p.substring(p.lastIndexOf('/') + 1);
    }

    private static String parentOf(String path) {
        String p = path.replace('\\', '/');
        int slash = p.lastIndexOf('/');
        return slash >= 0 ? p.substring(0, slash) : "";
    }

    static String stem(String name) {
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    /** Season/episode as "s1e2", or null when the name doesn't contain one. */
    static String episodeTag(String name) {
        Matcher m = SXXEYY.matcher(name);
        if (!m.find()) {
            m = NXNN.matcher(name);
            if (!m.find()) return null;
        }
        return "s" + Integer.parseInt(m.group(1)) + "e" + Integer.parseInt(m.group(2));
    }

    /** Letters and digits before the episode tag, e.g. "voltronld". */
    private static String showName(String name) {
        Matcher m = SXXEYY.matcher(name);
        if (!m.find()) {
            m = NXNN.matcher(name);
            if (!m.find()) return "";
        }
        return name.substring(0, m.start()).toLowerCase(Locale.US).replaceAll("[^\\p{L}\\p{N}]", "");
    }

    /** True if the subtitle is named after the video: "Movie.srt", "Movie.en.srt". */
    static boolean isNamedAfter(String subName, String videoName) {
        String v = stem(videoName).toLowerCase(Locale.US);
        String s = stem(subName).toLowerCase(Locale.US);
        if (!s.startsWith(v)) return false;
        return s.length() == v.length() || !Character.isLetterOrDigit(s.charAt(v.length()));
    }

    private static boolean isSample(String path) {
        return baseName(path).toLowerCase(Locale.US).contains("sample");
    }

    /** True if both names carry an episode number and the numbers differ. */
    static boolean isOtherEpisode(String subName, String videoName) {
        String v = episodeTag(videoName);
        String s = episodeTag(subName);
        return v != null && s != null && !v.equals(s);
    }

    /**
     * Whether a subtitle in a torrent belongs to the given video.
     *
     * @param subPath   path of the subtitle inside the torrent
     * @param videoPath path of the video inside the torrent
     * @param allPaths  paths of every file in the torrent
     */
    public static boolean belongsTo(String subPath, String videoPath, List<String> allPaths) {
        String subName = baseName(subPath);
        String videoName = baseName(videoPath);
        if (isOtherEpisode(subName, videoName)) return false;
        if (isNamedAfter(subName, videoName)) return true;

        String videoTag = episodeTag(videoName);
        if (videoTag != null && videoTag.equals(episodeTag(subName))) return true;

        // "Subs/<video name>/2_English.srt"
        for (String dir : parentOf(subPath).split("/")) {
            if (dir.equalsIgnoreCase(stem(videoName))) return true;
        }

        // The only video in its folder (or in the whole torrent) owns what's beside or below it.
        String videoDir = parentOf(videoPath);
        int videosTotal = 0;
        int videosInDir = 0;
        for (String p : allPaths) {
            if (!isVideo(p) || (isSample(p) && !p.equals(videoPath))) continue;
            videosTotal++;
            if (isUnder(p, videoDir)) videosInDir++;
        }
        if (videosTotal <= 1) return true;
        return videosInDir <= 1 && isUnder(subPath, videoDir);
    }

    private static boolean isUnder(String path, String dir) {
        return dir.isEmpty() || path.replace('\\', '/').startsWith(dir + "/");
    }

    /**
     * Name to save a subtitle under so it stays paired with its video: names that don't
     * already start with the video's name ("English.srt") get it as a prefix.
     */
    public static String savedName(String subName, String videoName) {
        if (isNamedAfter(subName, videoName)) return subName;
        String joined = stem(videoName) + "." + subName;
        return joined.length() <= 200 ? joined : subName;
    }

    /** Subtitle files next to a video on disk that Stremio's player can show. */
    public static List<File> findSidecars(File video) {
        SubtitleFinder.adoptLegacyName(video);
        List<File> out = new ArrayList<File>();
        File dir = video.getParentFile();
        File[] files = dir == null ? null : dir.listFiles();
        if (files == null) return out;
        int videos = 0;
        for (File f : files) {
            if (isVideo(f.getName())) videos++;
        }
        String videoName = video.getName();
        String tag = episodeTag(videoName);
        for (File f : files) {
            String n = f.getName();
            if (n.startsWith(".") || !hasExt(n, PLAYABLE_SUBTITLE_EXTS) || !f.isFile()) continue;
            boolean sameEpisode = tag != null && tag.equals(episodeTag(n))
                    && showName(videoName).equals(showName(n));
            boolean onlyVideo = videos == 1 && !isOtherEpisode(n, videoName);
            if (isNamedAfter(n, videoName) || sameEpisode || onlyVideo) out.add(f);
        }
        final String exact = stem(videoName);
        Collections.sort(out, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                boolean ea = stem(a.getName()).equalsIgnoreCase(exact);
                boolean eb = stem(b.getName()).equalsIgnoreCase(exact);
                if (ea != eb) return ea ? -1 : 1;
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
        return out;
    }

    /** Short name for a subtitle menu: whatever its file name adds to the video's. */
    public static String shortLabel(String subName, String videoName) {
        String rest = stem(subName);
        if (isNamedAfter(subName, videoName)) {
            rest = rest.substring(stem(videoName).length())
                    .replaceAll("^[^\\p{L}\\p{N}]+", "");
        }
        if (rest.isEmpty()) return "Subtitle file";
        return rest.length() <= 40 ? rest : rest.substring(0, 39) + "…";
    }

    /** Language (three-letter code) named in a subtitle's file name, or null if none is. */
    public static String languageOf(String subName, String videoName) {
        String rest = stem(subName);
        if (isNamedAfter(subName, videoName)) {
            rest = rest.substring(stem(videoName).length());
        } else if (episodeTag(subName) != null) {
            // Skip the show and episode title, whose words could look like language codes.
            int dot = rest.lastIndexOf('.');
            rest = dot >= 0 ? rest.substring(dot) : "";
        }
        String[] words = rest.toLowerCase(Locale.US).split("[^\\p{L}]+");
        for (int i = words.length - 1; i >= 0; i--) {
            if (words[i].length() < 2 || NOT_LANGUAGES.contains(words[i])) continue;
            String code = languageMap().get(words[i]);
            if (code != null) return code;
        }
        return null;
    }

    private static synchronized Map<String, String> languageMap() {
        if (languages != null) return languages;
        Map<String, String> map = new HashMap<String, String>();
        for (String iso2 : Locale.getISOLanguages()) {
            Locale l = new Locale(iso2);
            String iso3;
            try {
                iso3 = l.getISO3Language();
            } catch (Exception e) {
                continue;
            }
            if (iso3 == null || iso3.isEmpty()) continue;
            map.put(iso2, iso3);
            map.put(iso3, iso3);
            map.put(l.getDisplayLanguage(Locale.ENGLISH).toLowerCase(Locale.US), iso3);
        }
        // Older three-letter codes still common in subtitle names.
        String[][] aliases = {{"ger", "deu"}, {"fre", "fra"}, {"dut", "nld"}, {"chi", "zho"},
                {"cze", "ces"}, {"gre", "ell"}, {"rum", "ron"}, {"per", "fas"}, {"slo", "slk"},
                {"alb", "sqi"}, {"arm", "hye"}, {"baq", "eus"}, {"ice", "isl"}, {"mac", "mkd"},
                {"may", "msa"}, {"wel", "cym"}, {"pob", "por"}};
        for (String[] a : aliases) map.put(a[0], a[1]);
        languages = map;
        return map;
    }
}
