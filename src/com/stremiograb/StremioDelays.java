package com.stremiograb;

import android.content.Context;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

/**
 * The subtitle delays seen in Stremio, one small file per video. DelayHelper writes them from
 * its own process, so they can't live in SharedPreferences.
 */
final class StremioDelays {
    private StremioDelays() {
    }

    /** Name and exact size are the same in the stream and in the finished download. */
    private static File fileFor(Context ctx, String name, long size) {
        File dir = new File(ctx.getFilesDir(), "stremio-delays");
        dir.mkdirs();
        return new File(dir, SubtitleDelay.sha1(DownloadService.sanitizeName(name) + "|" + size));
    }

    /** The delay last set in Stremio for this video, or null if none was seen. */
    static Long get(Context ctx, String name, long size) {
        File f = fileFor(ctx, name, size);
        if (!f.isFile()) return null;
        try {
            return Long.valueOf(new String(SubtitleDelay.read(f), StandardCharsets.UTF_8).trim());
        } catch (IOException | NumberFormatException e) {
            return null;
        }
    }

    static void put(Context ctx, String name, long size, long ms) throws IOException {
        SubtitleDelay.write(fileFor(ctx, name, size),
                Long.toString(ms).getBytes(StandardCharsets.UTF_8));
    }
}
