package com.stremiograb;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.util.Locale;

/** Checks whether a download fits on the drive it is headed for. */
public final class DriveSpace {
    /** The largest file FAT32 can hold: one byte short of 4 GB. */
    static final long FAT32_MAX_FILE = 4294967295L;
    /** Left free for subtitles and the drive's own bookkeeping. */
    private static final long MARGIN = 10L * 1024 * 1024;

    private DriveSpace() {
    }

    /** The top folder of the drive a path is on, e.g. /storage/1234-ABCD. */
    static String rootOf(String path) {
        String p = path;
        try {
            p = new File(path).getCanonicalPath();
        } catch (Exception ignored) {
        }
        String[] s = p.split("/");
        if (s.length >= 4 && "storage".equals(s[1]) && "emulated".equals(s[2])) {
            return "/storage/emulated/" + s[3];
        }
        if (s.length >= 3 && "storage".equals(s[1])) return "/storage/" + s[2];
        return "/";
    }

    static boolean sameDrive(String a, String b) {
        return rootOf(a).equals(rootOf(b));
    }

    /** True if a line of /proc/mounts says the drive with this ID is FAT32. */
    static boolean isFatMount(String line, String volumeId) {
        String[] f = line.split(" ");
        return f.length >= 3 && f[1].endsWith("/" + volumeId)
                && ("vfat".equals(f[2]) || "msdos".equals(f[2]));
    }

    private static boolean isFat32(String root) {
        if (!root.startsWith("/storage/") || root.startsWith("/storage/emulated")) return false;
        String id = root.substring("/storage/".length());
        try (BufferedReader r = new BufferedReader(new FileReader("/proc/self/mounts"))) {
            String line;
            while ((line = r.readLine()) != null) {
                if (isFatMount(line, id)) return true;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    /** Free space for a folder, which may not have been created yet. */
    static long freeAt(String destDir) {
        File d = new File(destDir);
        while (d != null && !d.isDirectory()) d = d.getParentFile();
        return d == null ? 0 : d.getUsableSpace();
    }

    /**
     * Why a file can't be saved to this folder, or null if it fits.
     *
     * @param total    full size of the file, or 0 if unknown
     * @param have     how much of it is already on this drive
     * @param reserved space to treat as taken by other downloads (negative adds space)
     */
    static String problem(Context ctx, String destDir, long total, long have, long reserved) {
        if (total <= 0) return null;
        String root = rootOf(destDir);
        String drive = StorageLabels.prettyPath(ctx, root);
        if (total > FAT32_MAX_FILE && isFat32(root)) {
            return drive + " can't hold any single file over 4 GB, because it's formatted as FAT32. "
                    + "This one is " + DownloadService.fmtSize(total) + ".";
        }
        long need = Math.max(0, total - have);
        long free = Math.max(0, freeAt(destDir) - reserved);
        if (need > 0 && need + MARGIN > free) {
            return "Not enough space on " + drive + ". This needs "
                    + DownloadService.fmtSize(need) + (have > 0 ? " more" : "") + ", and "
                    + DownloadService.fmtSize(free) + " is free.";
        }
        return null;
    }

    /** True once a drive has practically no room left. */
    static boolean isFull(String destDir) {
        return freeAt(destDir) < MARGIN;
    }

    static String fullMessage(Context ctx, String destDir) {
        return StorageLabels.prettyPath(ctx, rootOf(destDir))
                + " is full. Free up some space, then resume.";
    }

    /** Plain wording for a failed write. */
    static String writeError(Context ctx, String destDir, Exception e) {
        String drive = StorageLabels.prettyPath(ctx, rootOf(destDir));
        String m = String.valueOf(e.getMessage());
        String u = m.toUpperCase(Locale.US);
        // Some drives only say "I/O error" when they run out of room.
        if (u.contains("ENOSPC") || isFull(destDir)) return fullMessage(ctx, destDir);
        if (u.contains("EFBIG")) {
            return drive + " can't hold any single file over 4 GB, because of how it's formatted.";
        }
        return "Couldn't write to " + drive + " (" + m + ")";
    }
}
