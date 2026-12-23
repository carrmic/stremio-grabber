package com.stremiograb;

import android.media.MediaExtractor;
import android.media.MediaFormat;

import java.io.EOFException;
import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;

/** Checks whether a video already has English subtitles inside it. */
final class VideoTracks {
    private static final long EBML = 0x1A45DFA3L;
    private static final long SEGMENT = 0x18538067L;
    private static final long CLUSTER = 0x1F43B675L;
    private static final long TRACKS = 0x1654AE6BL;
    private static final long TRACK_ENTRY = 0xAE;
    private static final long TRACK_TYPE = 0x83;
    private static final long LANGUAGE = 0x22B59CL;
    private static final long LANGUAGE_BCP47 = 0x22B59DL;
    private static final long FORCED = 0x55AA;
    private static final int TYPE_SUBTITLE = 0x11;

    private VideoTracks() {
    }

    static boolean hasEnglishSubtitles(File video) {
        try {
            String n = video.getName().toLowerCase(java.util.Locale.US);
            return n.endsWith(".mkv") || n.endsWith(".webm") ? matroska(video) : other(video);
        } catch (Exception e) {
            return false;
        }
    }

    /** Unlabelled tracks count as English: better than adding a second, unneeded file. */
    private static boolean isEnglish(String lang) {
        return lang == null || lang.isEmpty() || lang.startsWith("en") || lang.equals("und");
    }

    // Android's own reader skips the picture-based subtitles that are common in MKV files.
    static boolean matroska(File video) throws IOException {
        try (RandomAccessFile f = new RandomAccessFile(video, "r")) {
            if (readId(f) != EBML) return false;
            f.seek(readSize(f) + f.getFilePointer());
            if (readId(f) != SEGMENT) return false;
            readSize(f);
            for (int i = 0; i < 200; i++) {
                long id = readId(f);
                long size = readSize(f);
                if (id == CLUSTER || size < 0) return false; // the tracks come before the video
                long end = f.getFilePointer() + size;
                if (id == TRACKS) return tracksHaveEnglish(f, end);
                f.seek(end);
            }
        } catch (EOFException ignored) {
        }
        return false;
    }

    private static boolean tracksHaveEnglish(RandomAccessFile f, long end) throws IOException {
        while (f.getFilePointer() < end) {
            long id = readId(f);
            long entryEnd = readSize(f) + f.getFilePointer();
            if (id == TRACK_ENTRY) {
                long type = 0;
                long forced = 0;
                String lang = "eng"; // the format's default
                String lang47 = null;
                while (f.getFilePointer() < entryEnd) {
                    long field = readId(f);
                    long size = readSize(f);
                    long fieldEnd = f.getFilePointer() + size;
                    if (field == TRACK_TYPE) type = readNumber(f, size);
                    else if (field == FORCED) forced = readNumber(f, size);
                    else if (field == LANGUAGE) lang = readText(f, size);
                    else if (field == LANGUAGE_BCP47) lang47 = readText(f, size);
                    f.seek(fieldEnd);
                }
                // Forced tracks only translate the odd foreign line.
                if (type == TYPE_SUBTITLE && forced == 0
                        && isEnglish(lang47 != null ? lang47 : lang)) return true;
            }
            f.seek(entryEnd);
        }
        return false;
    }

    private static long readId(RandomAccessFile f) throws IOException {
        int first = f.readUnsignedByte();
        int len = Integer.numberOfLeadingZeros(first) - 23;
        if (len > 4) throw new IOException("Not a Matroska element");
        long v = first;
        for (int i = 1; i < len; i++) v = (v << 8) | f.readUnsignedByte();
        return v;
    }

    /** Returns -1 for "unknown size". */
    private static long readSize(RandomAccessFile f) throws IOException {
        int first = f.readUnsignedByte();
        int len = Integer.numberOfLeadingZeros(first) - 23;
        if (len > 8) throw new IOException("Not a Matroska size");
        long v = first & (0xFF >> len);
        boolean unknown = v == (0xFF >> len);
        for (int i = 1; i < len; i++) {
            int b = f.readUnsignedByte();
            unknown &= b == 0xFF;
            v = (v << 8) | b;
        }
        return unknown ? -1 : v;
    }

    private static long readNumber(RandomAccessFile f, long size) throws IOException {
        long v = 0;
        for (long i = 0; i < Math.min(size, 8); i++) v = (v << 8) | f.readUnsignedByte();
        return v;
    }

    private static String readText(RandomAccessFile f, long size) throws IOException {
        byte[] b = new byte[(int) Math.max(0, Math.min(size, 64))];
        f.readFully(b);
        return new String(b, "US-ASCII").trim().toLowerCase(java.util.Locale.US);
    }

    private static boolean other(File video) throws IOException {
        MediaExtractor x = new MediaExtractor();
        try {
            x.setDataSource(video.getPath());
            for (int i = 0; i < x.getTrackCount(); i++) {
                MediaFormat f = x.getTrackFormat(i);
                String mime = String.valueOf(f.getString(MediaFormat.KEY_MIME));
                if ((mime.startsWith("text/") || mime.startsWith("application/"))
                        && isEnglish(f.getString(MediaFormat.KEY_LANGUAGE))) return true;
            }
            return false;
        } finally {
            x.release();
        }
    }
}
