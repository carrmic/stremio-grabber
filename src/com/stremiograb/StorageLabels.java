package com.stremiograb;

import android.content.Context;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;

import java.io.File;
import java.util.List;

/**
 * Turns raw storage paths like /storage/D2D28BB4D28B9AFD/Stremio into names a person
 * recognizes from a file manager, e.g. "16GB PNY › Stremio".
 */
public final class StorageLabels {
    private StorageLabels() {
    }

    public static String prettyPath(Context ctx, String absPath) {
        if (absPath == null || absPath.isEmpty()) return "";
        String path;
        try {
            path = new File(absPath).getCanonicalPath();
        } catch (Exception e) {
            path = absPath;
        }
        String bestLabel = null;
        String bestRoot = null;
        StorageManager sm = (StorageManager) ctx.getSystemService(Context.STORAGE_SERVICE);
        if (sm != null) {
            try {
                List<StorageVolume> vols = sm.getStorageVolumes();
                for (StorageVolume v : vols) {
                    File d = null;
                    try {
                        if (Build.VERSION.SDK_INT >= 30) d = v.getDirectory();
                    } catch (Exception ignored) {
                    }
                    if (d == null) {
                        if (v.isPrimary()) {
                            d = Environment.getExternalStorageDirectory();
                        } else {
                            String uuid = v.getUuid();
                            if (uuid != null) {
                                File u = new File("/storage/" + uuid);
                                if (u.isDirectory()) d = u;
                            }
                        }
                    }
                    if (d == null) continue;
                    String root;
                    try {
                        root = d.getCanonicalPath();
                    } catch (Exception e) {
                        root = d.getAbsolutePath();
                    }
                    if (path.equals(root) || path.startsWith(root + File.separator)) {
                        if (bestRoot == null || root.length() > bestRoot.length()) {
                            bestRoot = root;
                            String desc = null;
                            try {
                                desc = v.getDescription(ctx);
                            } catch (Exception ignored) {
                            }
                            if (v.isPrimary()) {
                                bestLabel = "Internal storage";
                            } else if (desc != null && desc.trim().length() > 0) {
                                bestLabel = desc.trim();
                            } else {
                                bestLabel = "USB drive";
                            }
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        }
        if (bestRoot == null) return absPath;
        String rel = path.substring(bestRoot.length());
        while (rel.startsWith("/") || rel.startsWith("\\")) rel = rel.substring(1);
        if (rel.isEmpty()) return bestLabel;
        StringBuilder sb = new StringBuilder(bestLabel);
        for (String part : rel.split("[/\\\\]")) {
            if (part.isEmpty()) continue;
            sb.append(" › ").append(part);
        }
        return sb.toString();
    }
}
