package com.stremiograb;

/** Process-wide download status shared between DownloadService and MainActivity. */
public final class DownloadState {
    public static final String IDLE = "idle";
    public static final String RUNNING = "running";
    public static final String DONE = "done";
    public static final String ERROR = "error";
    public static final String CANCELLED = "cancelled";
    public static final String PAUSED = "paused";

    public static volatile String state = IDLE;
    public static volatile String fileName = "";
    public static volatile String destPath = "";
    public static volatile String message = "";
    public static volatile long bytes = 0;
    public static volatile long total = 0;
    public static volatile double speed = 0;
    public static volatile boolean moving = false;
    public static volatile String activeItemId = null;
    public static volatile String activeHash = null;
    /** True while Grabber's own HTTP stream to Stremio's server is connected. */
    public static volatile boolean streaming = false;
    /** True while the download can't continue because Stremio isn't open. */
    public static volatile boolean waitingForStremio = false;
    /** The finished item whose subtitles are being looked up, or null. */
    public static volatile String subtitlesFor = null;
    public static volatile long updatedAt = 0;

    private DownloadState() {
    }

    public static void set(String st, String name, String path, String msg) {
        fileName = name == null ? "" : name;
        destPath = path == null ? "" : path;
        message = msg == null ? "" : msg;
        updatedAt = System.currentTimeMillis();
        state = st;
    }

    public static boolean isRunning() {
        return RUNNING.equals(state);
    }
}
