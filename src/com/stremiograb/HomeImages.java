package com.stremiograb;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Matrix;
import android.media.ExifInterface;
import android.os.Build;
import android.os.Environment;

import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/**
 * The pictures to choose from for the home screen: the app's movie classics, and the ones that
 * were added, which are copies in a folder of the app's own.
 */
final class HomeImages {
    /** Four bytes each, so 48 MB. */
    private static final long MOST_PIXELS = 12L * 1000 * 1000;

    static final class Image {
        final String name;
        /** Null for one of the app's own. */
        final File file;
        final int resource;
        private final long modified;

        Image(String name, File file, int resource) {
            this.name = name;
            this.file = file;
            this.resource = resource;
            this.modified = file == null ? 0 : file.lastModified();
        }
    }

    private HomeImages() {
    }

    /** Where the added ones are. */
    static File folder(boolean art) {
        return new File(Environment.getExternalStoragePublicDirectory(
                Environment.DIRECTORY_PICTURES), art ? "Grabber artwork" : "Grabber posters");
    }

    static boolean isAdded(boolean art, File f) {
        return folder(art).equals(f.getParentFile());
    }

    /** The app's movie classics, then the added ones, newest first. */
    static List<Image> all(boolean art) {
        List<Image> out = new ArrayList<Image>();
        String[] names = art ? new String[]{"Metropolis"}
                : new String[]{"Metropolis", "Godzilla", "The Wolf Man"};
        for (int i = 0; i < names.length; i++) {
            out.add(new Image(names[i], null, HomePictures.classic(art, i)));
        }
        out.addAll(added(art));
        return out;
    }

    private static List<Image> added(boolean art) {
        List<Image> out = new ArrayList<Image>();
        File[] files = folder(art).listFiles();
        for (int i = 0; files != null && i < files.length; i++) {
            File f = files[i];
            if (!f.getName().startsWith(".") && isPicture(f.getName()) && f.isFile()) {
                out.add(new Image(nameOf(f), f, 0));
            }
        }
        Collections.sort(out, new Comparator<Image>() {
            @Override
            public int compare(Image a, Image b) {
                return Long.compare(b.modified, a.modified);
            }
        });
        return out;
    }

    /**
     * Puts a copy in the folder, under this name. Never replaces another picture, and if this one
     * is there already, that is the one returned.
     */
    static File add(boolean art, File picture, String name) throws IOException {
        File dir = folder(art);
        if (!dir.isDirectory() && !dir.mkdirs()) throw new IOException("No folder for pictures");
        int dot = name.lastIndexOf('.');
        for (int i = 1; ; i++) {
            File f = new File(dir, name.substring(0, dot) + (i > 1 ? " " + i : "")
                    + name.substring(dot));
            if (f.exists()) {
                if (isSame(picture, f)) return f;
                continue;
            }
            File part = new File(dir, "." + f.getName() + ".tmp");
            try {
                try (InputStream in = new FileInputStream(picture);
                        FileOutputStream out = new FileOutputStream(part)) {
                    byte[] buf = new byte[65536];
                    int n;
                    while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
                    out.getFD().sync();
                }
                if (!part.renameTo(f)) throw new IOException("Couldn't save the picture");
                return f;
            } finally {
                part.delete();
            }
        }
    }

    private static boolean isSame(File a, File b) throws IOException {
        if (a.length() != b.length()) return false;
        try (InputStream x = new BufferedInputStream(new FileInputStream(a), 65536);
                InputStream y = new BufferedInputStream(new FileInputStream(b), 65536)) {
            int c;
            while ((c = x.read()) == y.read()) {
                if (c < 0) return true;
            }
            return false;
        }
    }

    static String nameOf(File picture) {
        String name = picture.getName();
        return name.substring(0, name.lastIndexOf('.'));
    }

    /** The kinds this version of Android can show, by what they are called and end with. */
    static String[] types() {
        return Build.VERSION.SDK_INT >= 31 ? new String[]{"JPG", "PNG", "WebP", "HEIC", "AVIF"}
                : Build.VERSION.SDK_INT >= 28 ? new String[]{"JPG", "PNG", "WebP", "HEIC"}
                : new String[]{"JPG", "PNG", "WebP"};
    }

    static boolean isPicture(String name) {
        String n = name.toLowerCase(Locale.ROOT);
        for (String type : types()) {
            if (n.endsWith("." + type.toLowerCase(Locale.ROOT))) return true;
        }
        return n.endsWith(".jpeg");
    }

    /** At least this large if the picture is, upright, or null if it can't be read. */
    static Bitmap decode(Context ctx, Image image, int width, int height) {
        BitmapFactory.Options o = new BitmapFactory.Options();
        o.inScaled = false;
        o.inJustDecodeBounds = true;
        decode(ctx, image, o);
        if (o.outWidth <= 0 || o.outHeight <= 0) return null;
        int turn = image.file == null ? 0 : turnOf(image.file);
        boolean sideways = turn % 180 != 0;
        int w = sideways ? o.outHeight : o.outWidth, h = sideways ? o.outWidth : o.outHeight;
        int s = 1;
        while (w / (s * 2) >= width && h / (s * 2) >= height
                || (long) w * h / ((long) s * s) > MOST_PIXELS) {
            s *= 2;
        }
        o.inJustDecodeBounds = false;
        o.inSampleSize = s;
        Bitmap b = decode(ctx, image, o);
        if (b == null || turn == 0) return b;
        Matrix m = new Matrix();
        m.postRotate(turn);
        return Bitmap.createBitmap(b, 0, 0, b.getWidth(), b.getHeight(), m, true);
    }

    private static Bitmap decode(Context ctx, Image image, BitmapFactory.Options o) {
        return image.file == null
                ? BitmapFactory.decodeResource(ctx.getResources(), image.resource, o)
                : BitmapFactory.decodeFile(image.file.getPath(), o);
    }

    /** Phones save photos sideways and note which way is up. */
    private static int turnOf(File f) {
        try {
            int o = new ExifInterface(f.getPath()).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL);
            return o == ExifInterface.ORIENTATION_ROTATE_90 ? 90
                    : o == ExifInterface.ORIENTATION_ROTATE_180 ? 180
                    : o == ExifInterface.ORIENTATION_ROTATE_270 ? 270 : 0;
        } catch (IOException | RuntimeException e) {
            return 0; // it has no such note
        }
    }

    /** A copy to keep, no larger than the home screen needs. */
    static byte[] copyOf(Context ctx, Image image, boolean art) throws IOException {
        Bitmap b = decode(ctx, image, art ? 1920 : 440, art ? 1080 : 660);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        if (b == null || !b.compress(Bitmap.CompressFormat.JPEG, 92, out)) {
            throw new IOException("Couldn't read " + image.name);
        }
        return out.toByteArray();
    }
}
