package com.stremiograb;

import java.io.File;
import java.util.Locale;

/** Picks the icon shown for a file in the browser. */
public final class FileIcons {
    private FileIcons() {
    }

    public static int iconFor(File file) {
        String name = file.getName().toLowerCase(Locale.US);
        if (name.endsWith(".part")) return R.drawable.ic_type_partial;
        if (SubtitleMatcher.isSubtitle(name)) return R.drawable.ic_type_subtitle;
        if (SubtitleMatcher.isVideo(name)) return R.drawable.ic_type_video;
        switch (name.substring(name.lastIndexOf('.') + 1)) {
            case "zip":
            case "rar":
            case "7z":
            case "tar":
            case "gz":
            case "iso":
                return R.drawable.ic_type_archive;
            case "apk":
                return R.drawable.ic_type_app;
            case "txt":
            case "nfo":
            case "log":
            case "pdf":
            case "doc":
            case "docx":
                return R.drawable.ic_type_text;
            default:
                break;
        }
        String mime = LocalFileProvider.mimeTypeFor(file);
        if (mime.startsWith("video/")) return R.drawable.ic_type_video;
        if (mime.startsWith("audio/")) return R.drawable.ic_type_audio;
        if (mime.startsWith("image/")) return R.drawable.ic_type_image;
        if (mime.startsWith("text/")) return R.drawable.ic_type_text;
        return R.drawable.ic_type_file;
    }
}
