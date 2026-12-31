package com.stremiograb;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** The title, year and episode a video's file name describes. */
final class VideoTitle {
    private static final Pattern YEAR = Pattern.compile("(?<!\\d)(19[2-9]\\d|20\\d\\d)(?!\\d|p\\b)");
    private static final Pattern EPISODE = Pattern.compile(
            "(?i)(?<![a-z0-9])(?:s(\\d{1,2})[ ._-]*e(\\d{1,3})(?!\\d)|(\\d{1,2})x(\\d{2,3})(?![a-z0-9]))");
    /** Where the title ends when there is no year: the first word about the release itself. */
    private static final Pattern RELEASE_WORD = Pattern.compile("(?i)(?<![a-z0-9])(\\d{3,4}p|4k|uhd|"
            + "blu-?ray|b[dr]rip|web-?dl|web-?rip|hdtv|hdrip|dvdrip|dvd|remux|remastered|"
            + "extended|unrated|proper|repack|x26[45]|h\\.?26[45]|hevc|xvid|10bit)(?![a-z0-9])");

    String name = "";
    /** 0 when the file name has none. */
    int year;
    /** 0 for a movie. */
    int season;
    int episode;

    boolean isEpisode() {
        return episode > 0;
    }

    static VideoTitle parse(String fileName) {
        VideoTitle t = new VideoTitle();
        String s = SubtitleMatcher.stem(SubtitleMatcher.baseName(fileName));
        s = s.replaceFirst("^\\s*\\[[^\\]]*\\]\\s*", ""); // "[Group] Title"
        int end = s.length();
        Matcher ep = EPISODE.matcher(s);
        if (ep.find() && ep.start() > 0) {
            t.season = Integer.parseInt(ep.group(1) != null ? ep.group(1) : ep.group(3));
            t.episode = Integer.parseInt(ep.group(2) != null ? ep.group(2) : ep.group(4));
            end = ep.start();
        } else {
            Matcher r = RELEASE_WORD.matcher(s);
            while (r.find()) {
                if (r.start() == 0) continue;
                end = r.start();
                break;
            }
        }
        // The last year wins, so "Blade Runner 2049 2017" and "2012 2009" come out right.
        Matcher y = YEAR.matcher(s.substring(0, end));
        int yearAt = -1;
        while (y.find()) {
            if (y.start() == 0) continue; // a title that starts with a year, such as "1917"
            t.year = Integer.parseInt(y.group(1));
            yearAt = y.start();
        }
        if (yearAt > 0) end = yearAt;
        t.name = s.substring(0, end)
                .replaceAll("[\\(\\[\\{][^\\)\\]\\}]*[\\)\\]\\}]?", " ") // "(LD)", or a cut-off "("
                .replaceAll("[._]+", " ").replaceAll("[\\s-]+$", "")
                .replaceAll("\\s+", " ").trim();
        return t;
    }

    private static final Pattern QUALITY = Pattern.compile(
            "(?i)(?<![a-z0-9])(?:(4k|uhd|2160p)|(1440|1080|720|576|480)[pi])(?![a-z0-9])");

    /** "4K" or "1080p", or "" if the file name doesn't say. */
    static String qualityOf(String fileName) {
        Matcher m = QUALITY.matcher(fileName);
        return !m.find() ? "" : m.group(1) != null ? "4K" : m.group(2) + "p";
    }

    /** The same from the size of the picture. Wide movies have fewer lines than their name says. */
    static String qualityOf(int width, int height) {
        if (width <= 0 || height <= 0) return "";
        if (width >= 3200 || height >= 1800) return "4K";
        if (width >= 2300 || height >= 1300) return "1440p";
        if (width >= 1700 || height >= 1000) return "1080p";
        if (width >= 1100 || height >= 700) return "720p";
        return "SD";
    }

    /** Letters and digits only, for comparing titles that are punctuated differently. */
    static String key(String title) {
        return title.toLowerCase(Locale.US).replace("&", "and").replaceAll("[^\\p{L}\\p{N}]", "");
    }
}
