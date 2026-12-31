package com.stremiograb;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The pictures on the home screen. There are two themes: posters beside the buttons, or artwork
 * behind them. Each shows what is newest in the library, a copy of what that was at some point,
 * what was chosen from the library, or what was chosen from the pictures on this device and the
 * app's own movie classics. Those also stand in for any that are missing.
 */
final class HomePictures {
    static final int NEWEST = 0, LOCKED = 1, CHOSEN = 3, IMAGES = 4;
    /** Until 3.47, the app's own pictures. IMAGES shows those when nothing is kept. */
    private static final int CLASSICS = 2;
    static final int POSTERS = 3;

    private HomePictures() {
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("options", Context.MODE_PRIVATE);
    }

    private static String key(boolean art) {
        return art ? "home_art_pictures" : "home_poster_pictures";
    }

    /** NEWEST, LOCKED, CHOSEN or IMAGES. */
    static int mode(Context ctx, boolean art) {
        int mode = prefs(ctx).getInt(key(art), NEWEST);
        return mode == CLASSICS ? IMAGES : mode;
    }

    /** Whether there are copies of the pictures, which stay until something else is chosen. */
    private static boolean kept(Context ctx, boolean art) {
        int mode = mode(ctx, art);
        return mode == LOCKED || mode == CHOSEN || mode == IMAGES;
    }

    /**
     * For CHOSEN and IMAGES see choose and chooseImages. LOCKED keeps the pictures that are
     * locked or chosen already. Not for the main thread, as locking may download.
     */
    static void setMode(Context ctx, boolean art, int mode) throws IOException {
        if (mode == mode(ctx, art)) return;
        if (mode == LOCKED && !kept(ctx, art)) lock(ctx, art);
        prefs(ctx).edit().putInt(key(art), mode).apply();
        if (mode != LOCKED) {
            for (int i = 0; i < POSTERS; i++) copyOf(ctx, art, i).delete();
        }
    }

    private static void lock(Context ctx, boolean art) throws IOException {
        List<File> now = newest(ctx, art);
        if (art && now.get(0) == null && !Library.list(ctx).isEmpty()) {
            throw new IOException("There's no artwork to lock yet");
        }
        List<byte[]> pictures = new ArrayList<byte[]>();
        for (File f : now) pictures.add(f == null ? null : SubtitleDelay.read(f));
        keep(ctx, art, pictures);
    }

    /** With null for the app's own. */
    private static void keep(Context ctx, boolean art, List<byte[]> pictures) throws IOException {
        for (int i = 0; i < countOf(art); i++) {
            File copy = copyOf(ctx, art, i);
            copy.getParentFile().mkdirs();
            copy.delete();
            byte[] picture = i < pictures.size() ? pictures.get(i) : null;
            if (picture != null) SubtitleDelay.write(copy, picture);
        }
    }

    /** Shows these from now on. Not for the main thread, as artwork is downloaded. */
    static void choose(Context ctx, boolean art, List<Library.Video> videos) throws IOException {
        List<byte[]> pictures = new ArrayList<byte[]>();
        for (Library.Video v : videos) {
            pictures.add(art ? Library.artworkOf(ctx, v) : SubtitleDelay.read(v.poster));
        }
        keep(ctx, art, pictures);
        prefs(ctx).edit().putInt(key(art), CHOSEN).apply();
    }

    /** Shows copies of these from now on. Not for the main thread. */
    static void chooseImages(Context ctx, boolean art, List<HomeImages.Image> images)
            throws IOException {
        List<byte[]> pictures = new ArrayList<byte[]>();
        for (HomeImages.Image image : images) pictures.add(HomeImages.copyOf(ctx, image, art));
        keep(ctx, art, pictures);
        prefs(ctx).edit().putInt(key(art), IMAGES).apply();
    }

    private static File copyOf(Context ctx, boolean art, int i) {
        return new File(new File(ctx.getFilesDir(), "home"), (art ? "art" : "poster") + i);
    }

    static int countOf(boolean art) {
        return art ? 1 : POSTERS;
    }

    /** The app's own picture for a spot. */
    static int classic(boolean art, int i) {
        return art ? R.drawable.ph_backdrop : i == 0 ? R.drawable.ph_poster_1
                : i == 1 ? R.drawable.ph_poster_2 : R.drawable.ph_poster_3;
    }

    /**
     * The files for a mode, best first, with null for the app's own. For LOCKED and CHOSEN
     * that is the newest if nothing is kept yet, and for IMAGES the app's own. May download.
     */
    static List<File> get(Context ctx, boolean art, int mode) {
        boolean images = mode(ctx, art) == IMAGES;
        if (mode == IMAGES && !images) return Collections.nCopies(countOf(art), (File) null);
        if (mode == NEWEST || mode == CHOSEN && images || !kept(ctx, art)) {
            return newest(ctx, art);
        }
        List<File> out = new ArrayList<File>();
        for (int i = 0; i < countOf(art); i++) {
            File f = copyOf(ctx, art, i);
            out.add(f.isFile() ? f : null);
        }
        return out;
    }

    private static List<File> newest(Context ctx, boolean art) {
        List<Library.Video> videos = Library.newest(ctx);
        List<File> out = new ArrayList<File>();
        if (art) {
            out.add(Library.backdropFor(ctx, videos));
            return out;
        }
        for (Library.Video v : videos) {
            if (v.poster != null && out.size() < POSTERS) out.add(v.poster);
        }
        while (out.size() < POSTERS) out.add(null);
        return out;
    }
}
