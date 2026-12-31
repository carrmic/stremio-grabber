package com.stremiograb;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * Posters and wide artwork of any movie or show in Stremio's catalogue, by title. The ones that
 * are chosen are added to HomeImages.
 */
final class PosterSearch {
    private static final int MOST_BYTES = 4 * 1024 * 1024;

    private PosterSearch() {
    }

    /** Movies, then shows, but with those that are called exactly that first. */
    static List<SubtitleFinder.Title> find(String text) throws IOException {
        List<SubtitleFinder.Title> out = SubtitleFinder.search("movie", text);
        out.addAll(SubtitleFinder.search("series", text));
        final String wanted = plain(text);
        Collections.sort(out, new Comparator<SubtitleFinder.Title>() { // keeps the order otherwise
            @Override
            public int compare(SubtitleFinder.Title a, SubtitleFinder.Title b) {
                return rank(a) - rank(b);
            }

            private int rank(SubtitleFinder.Title t) {
                String name = plain(t.name);
                return name.equals(wanted) ? 0 : name.startsWith(wanted) ? 1 : 2;
            }
        });
        return out;
    }

    private static String plain(String title) {
        return title.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").trim()
                .replaceFirst("^the ", "");
    }

    static String nameOf(SubtitleFinder.Title t) {
        return t.year > 0 ? t.name + " (" + t.year + ")" : t.name;
    }

    /** For browsing, or null if there is none. */
    static byte[] small(SubtitleFinder.Title t, boolean art) {
        try {
            return SubtitleFinder.get(art ? Library.artworkUrl(t.id, "small") : t.poster, MOST_BYTES);
        } catch (IOException e) {
            return null;
        }
    }

    static byte[] full(SubtitleFinder.Title t, boolean art) throws IOException {
        return SubtitleFinder.get(art ? Library.artworkUrl(t.id, "medium")
                : t.poster.replace("/poster/small/", "/poster/medium/"), MOST_BYTES);
    }

    static File save(Context ctx, SubtitleFinder.Title t, boolean art, byte[] picture)
            throws IOException {
        String name = nameOf(t).replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]+", " ").trim();
        if (name.length() > 80) name = name.substring(0, 80).trim();
        if (name.isEmpty() || name.startsWith(".")) name = t.id;
        File tmp = new File(ctx.getCacheDir(), "found picture");
        try {
            SubtitleDelay.write(tmp, picture);
            return HomeImages.add(art, tmp, name + endingOf(picture));
        } finally {
            tmp.delete();
        }
    }

    private static String endingOf(byte[] b) {
        return b.length > 12 && b[0] == 'R' && b[1] == 'I' && b[8] == 'W' && b[9] == 'E' ? ".webp"
                : b.length > 4 && b[1] == 'P' && b[2] == 'N' && b[3] == 'G' ? ".png" : ".jpg";
    }
}
