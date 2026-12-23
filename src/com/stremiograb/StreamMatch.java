package com.stremiograb;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Works out which of the videos open in Stremio's server is the one on screen, from the title
 * its player shows. Stremio's server keeps earlier streams open, so there can be several. When
 * it isn't clear, the answer is none: a delay saved for the wrong video is worse than no delay.
 */
final class StreamMatch {
    /** One video file Stremio's server has open. */
    static final class Video {
        final String name;
        final long size;
        final double progress; // how far into the file it is being read, 0..1

        Video(String name, long size, double progress) {
            this.name = name;
            this.size = size;
            this.progress = progress;
        }
    }

    /** Stremio's player titles an episode "Show - Episode title (1x02)". */
    private static final Pattern EPISODE = Pattern.compile("\\((\\d+)x(\\d+)\\)\\s*$");

    private StreamMatch() {
    }

    static Video pick(String title, double playhead, List<Video> videos) {
        if (title == null || title.trim().isEmpty()) return null;
        String tag = null;
        String name = title;
        Matcher m = EPISODE.matcher(title);
        if (m.find()) {
            tag = "s" + Integer.parseInt(m.group(1)) + "e" + Integer.parseInt(m.group(2));
            int dash = title.indexOf(" - ");
            name = title.substring(0, dash > 0 ? dash : m.start());
        }
        Set<String> want = words(name);
        if (want.isEmpty()) return null;

        List<Video> best = new ArrayList<Video>();
        for (Video v : videos) {
            if (!words(v.name).containsAll(want)) continue;
            if (tag != null && !tag.equals(SubtitleMatcher.episodeTag(v.name))) continue;
            boolean known = false; // the same file can be open from two torrents
            for (Video b : best) known |= b.size == v.size && b.name.equals(v.name);
            if (!known) best.add(v);
        }
        if (best.size() < 2) return best.isEmpty() ? null : best.get(0);

        // Two versions of the same title: the one being read near the playback position.
        if (playhead < 0) return null;
        Video near = null;
        double nearGap = 9;
        double nextGap = 9;
        for (Video v : best) {
            double gap = Math.abs(v.progress - playhead);
            if (gap < nearGap) {
                nextGap = nearGap;
                nearGap = gap;
                near = v;
            } else if (gap < nextGap) {
                nextGap = gap;
            }
        }
        return nearGap < 0.05 && nextGap > nearGap + 0.05 ? near : null;
    }

    private static Set<String> words(String s) {
        String plain = java.text.Normalizer.normalize(s, java.text.Normalizer.Form.NFD)
                .replaceAll("\\p{M}+", "").replaceAll("['’]", "").toLowerCase(Locale.US);
        Set<String> out = new HashSet<String>(Arrays.asList(plain.split("[^\\p{L}\\p{N}]+")));
        out.removeAll(Arrays.asList("", "the", "a", "an", "and", "of"));
        return out;
    }
}
