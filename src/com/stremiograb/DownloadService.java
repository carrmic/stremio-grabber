package com.stremiograb;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;
import android.text.TextUtils;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.net.ConnectException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.Locale;

/**
 * Foreground service that downloads one item at a time by pulling the video over HTTP
 * from Stremio's local streaming server (http://127.0.0.1:11470/<infoHash>/<idx>/<name>).
 * Supports resume (HTTP Range), pause, cancel, moving a partial file to a new folder,
 * bundled subtitles, and a persisted queue of "queued" items.
 *
 * The service alone decides what runs next: screens change the list and then call
 * {@link #kickQueue}. A download only becomes "paused" when the user pauses it; anything
 * else that interrupts it (switching, Android closing the app) puts it back in the queue.
 */
public class DownloadService extends Service {
    private static final String CHANNEL_ID = "downloads";
    private static final int NOTIF_ONGOING = 1;
    private static final int NOTIF_DONE = 2;
    private static final int NOTIF_ERROR = 3;

    /** How often a running download checks that its data is really reaching the drive. */
    private static final long DRIVE_CHECK_MS = 5000;

    private static final int STOP_PAUSE = 1;
    private static final int STOP_REQUEUE = 2;
    private static final int STOP_CANCEL = 3;

    /** A request to stop one particular download, so it can never hit the next one instead. */
    private static final class StopRequest {
        final String itemId;
        final int kind;

        StopRequest(String itemId, int kind) {
            this.itemId = itemId;
            this.kind = kind;
        }
    }

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile StopRequest stopRequest;
    // Both are only touched on the main thread.
    private static Thread worker;
    private static DownloadService instance;

    private int lastStartId;
    private PowerManager.WakeLock wakeLock;
    private NotificationManager nm;

    private static class PauseException extends Exception {
        final boolean requeue;

        PauseException(boolean requeue) {
            super("paused");
            this.requeue = requeue;
        }
    }

    /** The drive, rather than the stream, failed: retrying won't help. */
    private static class DriveException extends Exception {
        DriveException(String message) {
            super(message);
        }
    }

    private static class CancelException extends Exception {
        CancelException() {
            super("cancelled");
        }
    }

    private static void checkStop(String itemId) throws PauseException, CancelException {
        StopRequest s = stopRequest;
        if (s == null || !s.itemId.equals(itemId)) return;
        if (s.kind == STOP_CANCEL) throw new CancelException();
        throw new PauseException(s.kind == STOP_REQUEUE);
    }

    /** Pauses a running download until the user resumes it. */
    public static void pause(String itemId) {
        stopRequest = new StopRequest(itemId, STOP_PAUSE);
    }

    /** Stops a running download, putting it back in the queue. */
    public static void backToQueue(String itemId) {
        stopRequest = new StopRequest(itemId, STOP_REQUEUE);
    }

    /** Stops a running download, deletes its partial file and removes it from the list. */
    public static void cancel(String itemId) {
        stopRequest = new StopRequest(itemId, STOP_CANCEL);
    }

    public static boolean isActive(String itemId) {
        return DownloadState.isRunning() && itemId.equals(DownloadState.activeItemId);
    }

    public static String sanitizeName(String name) {
        if (name == null) return "download.bin";
        String s = name.replace('\\', '/');
        int slash = s.lastIndexOf('/');
        if (slash >= 0) s = s.substring(slash + 1);
        s = s.replaceAll("[\\x00-\\x1f<>:\"|?*]", "_").trim();
        if (s.equals(".") || s.equals("..") || s.isEmpty()) s = "download.bin";
        return s;
    }

    /** Starts the next queued download, unless one is already running. */
    public static void kickQueue(Context ctx) {
        if (DownloadState.isRunning()) return;
        boolean waiting = false;
        for (DownloadStore.Item it : DownloadStore.load(ctx)) {
            // "Downloading" with nothing running means Android closed the app partway through.
            waiting |= DownloadStore.STATUS_QUEUED.equals(it.status)
                    || DownloadStore.STATUS_DOWNLOADING.equals(it.status);
        }
        if (!waiting) return;
        Intent i = new Intent(ctx, DownloadService.class);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    private static DownloadStore.Item nextQueued(Context ctx) {
        List<DownloadStore.Item> items = DownloadStore.load(ctx);
        DownloadStore.Item next = null;
        for (DownloadStore.Item it : items) {
            if (DownloadStore.STATUS_QUEUED.equals(it.status)) {
                if (next == null || it.addedAt < next.addedAt) next = it;
            }
        }
        return next;
    }

    /** Size with two decimals so progress is visibly moving even on multi-GB files. */
    public static String fmtSize2(long b) {
        if (b <= 0) return "0 B";
        if (b < 1024) return b + " B";
        double v = b;
        String[] u = {"KB", "MB", "GB", "TB"};
        int i = -1;
        // Roll over to the next unit at 1000 (not 1024) so values in the gigabyte range
        // read as GB rather than something like "1000.32 MB".
        do {
            v /= 1024.0;
            i++;
        } while (v >= 1000 && i < u.length - 1);
        return String.format(Locale.US, "%.2f %s", v, u[i]);
    }

    /**
     * Estimated time remaining from remaining bytes and the current speed.
     * Returns null when the speed is unknown/zero (stalled).
     */
    public static String fmtEta(long remainingBytes, double speedBps) {
        if (remainingBytes <= 0) return "0s";
        if (speedBps <= 0) return null;
        long secs = (long) Math.ceil(remainingBytes / speedBps);
        // Round to 5-second steps so small speed wobbles don't make the ETA twitch.
        if (secs >= 15) secs = Math.max(15, ((secs + 2) / 5) * 5);
        if (secs < 60) return secs + "s";
        if (secs < 3600) return String.format(Locale.US, "%dm %02ds", secs / 60, secs % 60);
        if (secs <= 99L * 3600 + 3599) {
            return String.format(Locale.US, "%dh %02dm", secs / 3600, (secs % 3600) / 60);
        }
        return ">99h";
    }

    public static String fmtSize(long b) {
        if (b <= 0) return "0 B";
        if (b < 1024) return b + " B";
        double v = b;
        String[] u = {"KB", "MB", "GB", "TB"};
        int i = -1;
        do {
            v /= 1024.0;
            i++;
        } while (v >= 1000 && i < u.length - 1);
        return v >= 100 ? String.format(Locale.US, "%.0f %s", v, u[i])
                : String.format(Locale.US, "%.1f %s", v, u[i]);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        instance = this;
        nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (Build.VERSION.SDK_INT >= 26 && nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Downloads",
                    NotificationManager.IMPORTANCE_LOW);
            ch.setDescription("Video download progress");
            nm.createNotificationChannel(ch);
        }
    }

    private PendingIntent mainPendingIntent() {
        Intent open = new Intent(this, HomeActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int flags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) flags |= PendingIntent.FLAG_IMMUTABLE;
        return PendingIntent.getActivity(this, 0, open, flags);
    }

    private Notification.Builder builder() {
        if (Build.VERSION.SDK_INT >= 26) return new Notification.Builder(this, CHANNEL_ID);
        return new Notification.Builder(this);
    }

    private void notifyProgress(String name, long downloaded, long total, double speed) {
        if (nm == null) return;
        String pct = total > 0 ? String.format(Locale.US, "%.1f%%",
                Math.min(100.0, downloaded * 100.0 / total)) : "";
        String eta = total > 0 ? fmtEta(total - downloaded, speed) : null;
        String text = fmtSize2(downloaded) + (total > 0 ? " / " + fmtSize2(total) : "")
                + "  " + pct + "  " + fmtSize2((long) speed) + "/s"
                + (total > 0 ? "  ETA " + (eta != null ? eta : "--") : "");
        Notification.Builder b = builder()
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Downloading " + name)
                .setContentText(text)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(mainPendingIntent());
        if (total > 0) b.setProgress(1000, (int) Math.min(1000, downloaded * 1000 / total), false);
        else b.setProgress(0, 0, true);
        nm.notify(NOTIF_ONGOING, b.build());
    }

    private void notifyWaitingForStremio(String name) {
        if (nm == null) return;
        nm.notify(NOTIF_ONGOING, builder()
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Waiting for Stremio")
                .setContentText("Open Stremio to continue downloading " + name)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setContentIntent(mainPendingIntent())
                .build());
    }

    private void notifyMoving(String name, long copied, long srcLen, double speed) {
        if (nm == null) return;
        String pct = srcLen > 0 ? String.format(Locale.US, "%.1f%%",
                Math.min(100.0, copied * 100.0 / srcLen)) : "";
        String text = fmtSize2(copied) + " / " + fmtSize2(srcLen) + "  " + pct
                + "  " + fmtSize2((long) speed) + "/s";
        Notification.Builder b = builder()
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Moving partial download to new folder")
                .setContentText(name + "  " + text)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(mainPendingIntent());
        if (srcLen > 0) b.setProgress(1000, (int) Math.min(1000, copied * 1000 / srcLen), false);
        else b.setProgress(0, 0, true);
        nm.notify(NOTIF_ONGOING, b.build());
    }

    private void notifyFinished(String name, String path, int subsSaved) {
        if (nm == null) return;
        String pretty = StorageLabels.prettyPath(this, path);
        String subNote = subsSaved > 0
                ? "\nSubtitles saved: " + subsSaved + (subsSaved == 1 ? " file" : " files") : "";
        Notification.Builder b = builder()
                .setSmallIcon(android.R.drawable.stat_sys_download_done)
                .setContentTitle("Download complete")
                .setContentText(name + (subsSaved > 0 ? " + " + subsSaved + " subtitles" : "")
                        + " → " + pretty)
                .setStyle(new Notification.BigTextStyle().bigText(
                        name + "\nSaved to " + pretty + subNote))
                .setAutoCancel(true)
                .setContentIntent(mainPendingIntent());
        nm.notify(NOTIF_DONE, b.build());
    }

    private void notifyError(String name, String message) {
        if (nm == null) return;
        Notification.Builder b = builder()
                .setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("Download failed")
                .setContentText(name + ": " + message)
                .setStyle(new Notification.BigTextStyle().bigText(name + "\n" + message))
                .setAutoCancel(true)
                .setContentIntent(mainPendingIntent());
        nm.notify(NOTIF_ERROR, b.build());
    }

    private static long parseTotalFromContentRange(String header) {
        if (header == null) return -1;
        int slash = header.lastIndexOf('/');
        if (slash < 0 || slash == header.length() - 1) return -1;
        try {
            return Long.parseLong(header.substring(slash + 1).trim());
        } catch (Exception e) {
            return -1;
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        lastStartId = startId;
        // Android requires this after every start, even if a download is already running.
        goForeground();
        startNext();
        // Sticky: if Android closes the app to free memory, it starts this service again
        // (with a null intent) and the interrupted download carries on.
        return START_STICKY;
    }

    private void goForeground() {
        startForeground(NOTIF_ONGOING, builder()
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Starting download…")
                .setContentIntent(mainPendingIntent())
                .setOngoing(true)
                .build());
    }

    /** Main thread only. Starts the next queued download, or stops if there is none. */
    private void startNext() {
        if (worker != null) return;
        DownloadStore.requeueInterrupted(this);
        DownloadStore.Item next = nextQueued(this);
        if (next != null) {
            goForeground();
            runDownload(next);
        } else {
            removeForegroundNotification();
            stopSelf(lastStartId); // does nothing if another start is already on its way
        }
    }

    private static void onWorkerFinished() {
        worker = null;
        if (instance != null) instance.startNext();
    }

    private void checkSpace(String destDir, long total, long have, long reserved)
            throws DriveException {
        String problem = DriveSpace.problem(this, destDir, total, have, reserved);
        if (problem != null) throw new DriveException(problem);
    }

    private void removeForegroundNotification() {
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
        if (nm != null) nm.cancel(NOTIF_ONGOING);
    }

    private void runDownload(final DownloadStore.Item item) {
        final String itemId = item.id;
        final String hash = item.hash;
        final int idx = item.idx;
        final String name = item.name;
        final String destDir = item.destDir;
        final long size = item.size;
        final boolean overwrite = item.overwrite;
        final String moveFrom = item.moveFrom;
        final String[] subs = item.subsArray();

        stopRequest = null;
        DownloadState.moving = false;
        DownloadState.streaming = false;
        DownloadState.waitingForStremio = false;
        DownloadState.activeHash = hash;
        DownloadState.total = size;
        DownloadState.bytes = item.savedBytes();
        DownloadState.speed = 0;
        DownloadState.activeItemId = itemId;
        DownloadStore.updateStatus(this, itemId, DownloadStore.STATUS_DOWNLOADING, "");
        DownloadState.set(DownloadState.RUNNING, item.safeName(),
                item.finalFile().getAbsolutePath(), "");

        worker = new Thread(new Runnable() {
            @Override
            public void run() {
                PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
                if (pm != null) {
                    wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StremioGrab:download");
                    wakeLock.setReferenceCounted(false);
                    wakeLock.acquire(12 * 60 * 60 * 1000L);
                }
                File part = null;
                String safe = sanitizeName(name);
                try {
                    if (TextUtils.isEmpty(hash) || TextUtils.isEmpty(name) || TextUtils.isEmpty(destDir)) {
                        throw new IOException("Missing download information");
                    }
                    File dir = new File(destDir);
                    if (!dir.isDirectory() && !dir.mkdirs()) {
                        throw new IOException("Folder is not available: "
                                + StorageLabels.prettyPath(DownloadService.this, destDir));
                    }
                    File finalFile = new File(dir, safe);
                    part = new File(dir, safe + ".part");
                    // Check before touching anything, so a file that won't fit costs nothing.
                    File oldPart = item.savedPart();
                    boolean partHere = DriveSpace.sameDrive(oldPart.getPath(), destDir);
                    long reclaim = overwrite
                            ? finalFile.length() + (partHere ? oldPart.length() : 0) : 0;
                    checkSpace(destDir, size, !overwrite && partHere ? oldPart.length() : 0,
                            -reclaim);
                    if (overwrite) {
                        if (finalFile.exists() && !finalFile.delete()) {
                            throw new IOException("Could not overwrite the existing file");
                        }
                        if (part.exists()) part.delete();
                        DownloadStore.clearPrep(DownloadService.this, itemId);
                    }
                    // Move an existing partial file from the old folder to the new one.
                    if (!overwrite && !moveFrom.isEmpty()) {
                        File src = new File(moveFrom);
                        if (src.isFile() && !part.exists()) {
                            DownloadState.moving = true;
                            if (!src.renameTo(part)) copyPartial(itemId, safe, src, part);
                            DownloadState.moving = false;
                            DownloadState.speed = 0;
                        }
                        DownloadStore.clearPrep(DownloadService.this, itemId);
                    }

                    long downloaded = part.exists() ? part.length() : 0;
                    long total = size;
                    DownloadState.bytes = downloaded;
                    DownloadState.total = total;
                    DownloadState.speed = 0;

                    String url = StremioServer.BASE + "/" + hash + "/" + idx + "/"
                            + StremioServer.urlEncodeSegment(safe);

                    // Android reports a write as done before the data reaches the drive, even
                    // when the drive is full. Only bytes that have been synced count as saved.
                    long savedBytes = downloaded;
                    int stagnantAttempts = 0;
                    long lastProgressBytes = downloaded;
                    long lastNotify = 0;
                    // Smoothed transfer speed: exponential moving average of the 1-second
                    // samples (alpha 0.2 ≈ 5-second time constant), so the speed and ETA
                    // don't jump around when the torrent delivers data in bursts.
                    double emaSpeed = -1;

                    while (true) {
                        checkStop(itemId);
                        HttpURLConnection c = null;
                        String driveError = null;
                        try {
                            c = (HttpURLConnection) new URL(url).openConnection();
                            c.setConnectTimeout(5000);
                            c.setReadTimeout(120000);
                            c.setUseCaches(false);
                            c.setRequestProperty("Accept-Encoding", "identity");
                            if (downloaded > 0) {
                                c.setRequestProperty("Range", "bytes=" + downloaded + "-");
                            }
                            int code = c.getResponseCode();
                            DownloadState.waitingForStremio = false;
                            if (code == 416) {
                                c.disconnect();
                                c = null;
                                if (downloaded > 0 && (total <= 0 || downloaded >= total)) break;
                                throw new IOException("Stremio server refused resume (HTTP 416)");
                            }
                            if (code != 200 && code != 206) {
                                throw new IOException("Stremio server returned HTTP " + code);
                            }
                            DownloadState.streaming = true;
                            if (code == 200 && downloaded > 0) {
                                openPart(part, false, destDir).close();
                                downloaded = 0;
                                savedBytes = 0;
                                DownloadState.bytes = 0;
                            }
                            if (code == 206) {
                                long t = parseTotalFromContentRange(c.getHeaderField("Content-Range"));
                                if (t > 0) total = t;
                            } else if (total <= 0) {
                                long cl = c.getContentLengthLong();
                                if (cl > 0) total = downloaded + cl;
                            }
                            DownloadState.total = total;
                            checkSpace(destDir, total, downloaded, 0);

                            InputStream in = c.getInputStream();
                            FileOutputStream out = openPart(part, true, destDir);
                            try {
                                byte[] buf = new byte[262144];
                                long windowStart = System.currentTimeMillis();
                                long windowBytes = downloaded;
                                long lastDriveCheck = windowStart;
                                int n;
                                while ((n = in.read(buf)) > 0) {
                                    checkStop(itemId);
                                    try {
                                        out.write(buf, 0, n);
                                    } catch (IOException e) {
                                        driveError = DriveSpace.writeError(
                                                DownloadService.this, destDir, e);
                                        throw new DriveException(driveError);
                                    }
                                    downloaded += n;
                                    long now = System.currentTimeMillis();
                                    if (now - windowStart >= 1000) {
                                        double sp = (downloaded - windowBytes) * 1000.0
                                                / Math.max(1, now - windowStart);
                                        emaSpeed = emaSpeed < 0 ? sp : (emaSpeed * 0.8 + sp * 0.2);
                                        windowBytes = downloaded;
                                        windowStart = now;
                                        DownloadState.bytes = downloaded;
                                        DownloadState.total = total;
                                        DownloadState.speed = emaSpeed;
                                        if (now - lastNotify >= 1000) {
                                            lastNotify = now;
                                            notifyProgress(safe, downloaded, total, emaSpeed);
                                        }
                                    }
                                    if (now - lastDriveCheck >= DRIVE_CHECK_MS) {
                                        try {
                                            syncToDrive(out, destDir);
                                        } catch (DriveException e) {
                                            driveError = e.getMessage();
                                            throw e;
                                        }
                                        savedBytes = downloaded;
                                        if (downloaded < total && DriveSpace.isFull(destDir)) {
                                            throw new DriveException(DriveSpace.fullMessage(
                                                    DownloadService.this, destDir));
                                        }
                                        lastDriveCheck = System.currentTimeMillis();
                                    }
                                }
                            } finally {
                                // Android reports a lost write only once, so after an error
                                // another sync could wrongly look fine.
                                if (driveError == null) {
                                    try {
                                        syncToDrive(out, destDir);
                                        savedBytes = downloaded;
                                    } catch (DriveException e) {
                                        driveError = e.getMessage();
                                    }
                                }
                                try { out.close(); } catch (Exception ignored) {}
                                try { in.close(); } catch (Exception ignored) {}
                                if (driveError != null) {
                                    // Drop what never reached the drive, so a resume carries
                                    // on from good data.
                                    trimPart(part, savedBytes);
                                    downloaded = savedBytes;
                                    DownloadState.bytes = downloaded;
                                }
                            }
                            if (driveError != null) throw new DriveException(driveError);
                            c.disconnect();
                            c = null;
                            DownloadState.streaming = false;
                            DownloadState.bytes = downloaded;
                            if (total <= 0) {
                                total = downloaded;
                                DownloadState.total = total;
                            }
                            if (downloaded >= total) break;
                        } catch (DriveException e) {
                            if (c != null) c.disconnect();
                            throw e;
                        } catch (ConnectException e) {
                            // Stremio itself isn't running. Android often closes it along with
                            // this app, so wait for it rather than give up on the download.
                            if (!DownloadState.waitingForStremio) {
                                DownloadState.waitingForStremio = true;
                                notifyWaitingForStremio(safe);
                            }
                            DownloadState.speed = 0;
                            stagnantAttempts = 0;
                            sleepQuietly(2500);
                            continue;
                        } catch (IOException e) {
                            if (driveError != null) throw new DriveException(driveError);
                            DownloadState.streaming = false;
                            if (c != null) {
                                try { c.disconnect(); } catch (Exception ignored) {}
                            }
                            DownloadState.speed = 0;
                            if (downloaded > lastProgressBytes) {
                                lastProgressBytes = downloaded;
                                stagnantAttempts = 0;
                            }
                            stagnantAttempts++;
                            if (stagnantAttempts > 20) {
                                String m = e.getMessage() == null ? e.toString() : e.getMessage();
                                throw new IOException("Stream stalled at " + fmtSize(downloaded)
                                        + " (" + m + ")");
                            }
                            sleepQuietly(2500);
                            continue;
                        }

                        if (downloaded > lastProgressBytes) {
                            lastProgressBytes = downloaded;
                            stagnantAttempts = 0;
                        }
                        stagnantAttempts++;
                        if (stagnantAttempts > 20) {
                            throw new IOException("Stream ended early at " + fmtSize(downloaded)
                                    + " of " + fmtSize(total));
                        }
                        sleepQuietly(2500);
                    }

                    checkStop(itemId);
                    // Make sure all of it is really on the drive before calling it finished.
                    try (RandomAccessFile done = new RandomAccessFile(part, "rw")) {
                        done.getFD().sync();
                    } catch (IOException e) {
                        throw new DriveException(DriveSpace.writeError(
                                DownloadService.this, destDir, e));
                    }
                    if (part.length() < total) {
                        throw new IOException("Only " + fmtSize(part.length()) + " of "
                                + fmtSize(total) + " reached the drive. Resume to get the rest.");
                    }
                    if (finalFile.exists() && !finalFile.delete()) {
                        throw new IOException("Could not replace the existing file");
                    }
                    if (!part.renameTo(finalFile)) {
                        throw new IOException("Could not move the finished file into place");
                    }
                    DownloadState.bytes = total;
                    DownloadState.total = total;
                    DownloadState.speed = 0;
                    int subsSaved = fetchSubtitles(hash, dir, safe, subs);
                    String subsMsg = subsSaved > 0
                            ? "plus " + subsSaved + (subsSaved == 1 ? " subtitle file"
                                    : " subtitle files") : "";
                    notifyFinished(safe, finalFile.getAbsolutePath(), subsSaved);
                    DownloadStore.updateStatus(DownloadService.this, itemId,
                            DownloadStore.STATUS_DONE, "");
                    Library.add(DownloadService.this, finalFile);
                    DownloadState.set(DownloadState.DONE, safe, finalFile.getAbsolutePath(), subsMsg);
                    // The movie is finished either way; missing subtitles are a bonus.
                    DownloadState.subtitlesFor = itemId;
                    DownloadStore.noteIfDone(DownloadService.this, itemId,
                            SubtitleFinder.addIfMissing(DownloadService.this, finalFile));
                } catch (PauseException ce) {
                    // Switching to another download puts this one back in the queue, so it
                    // carries on by itself later. Only a Pause from the user leaves it paused.
                    DownloadStore.updateStatus(DownloadService.this, itemId, ce.requeue
                            ? DownloadStore.STATUS_QUEUED : DownloadStore.STATUS_PAUSED, "");
                    DownloadState.set(DownloadState.PAUSED, safe, "", "");
                } catch (CancelException ce) {
                    DownloadState.moving = false;
                    DownloadState.speed = 0;
                    if (part != null) part.delete();
                    if (!moveFrom.isEmpty()) new File(moveFrom).delete();
                    DownloadStore.remove(DownloadService.this, itemId);
                    DownloadState.set(DownloadState.CANCELLED, safe, "", "");
                } catch (Exception e) {
                    DownloadState.moving = false;
                    String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                    DownloadState.speed = 0;
                    DownloadStore.updateStatus(DownloadService.this, itemId,
                            DownloadStore.STATUS_ERROR, msg);
                    DownloadState.set(DownloadState.ERROR, safe, "", msg);
                    notifyError(safe, msg);
                } finally {
                    DownloadState.moving = false;
                    DownloadState.waitingForStremio = false;
                    DownloadState.activeItemId = null;
                    DownloadState.activeHash = null;
                    DownloadState.subtitlesFor = null;
                    DownloadState.streaming = false;
                    if (wakeLock != null && wakeLock.isHeld()) {
                        try { wakeLock.release(); } catch (Exception ignored) {}
                    }
                    MAIN.post(new Runnable() {
                        @Override
                        public void run() {
                            onWorkerFinished();
                        }
                    });
                }
            }
        }, "stremio-grab-download");
        worker.start();
    }

    /** Makes Android write everything to the drive now, which is when a full drive shows up. */
    private void syncToDrive(FileOutputStream out, String destDir) throws DriveException {
        try {
            out.getFD().sync();
        } catch (IOException e) {
            throw new DriveException(DriveSpace.writeError(this, destDir, e));
        }
    }

    private static void trimPart(File part, long length) {
        try (RandomAccessFile f = new RandomAccessFile(part, "rw")) {
            if (f.length() > length) f.setLength(length);
        } catch (IOException ignored) {
        }
    }

    private FileOutputStream openPart(File part, boolean append, String destDir)
            throws DriveException {
        try {
            return new FileOutputStream(part, append);
        } catch (IOException e) {
            throw new DriveException(DriveSpace.writeError(this, destDir, e));
        }
    }

    /**
     * Copies a partial file to another drive. The original is only deleted once the copy is
     * complete, so stopping partway loses nothing.
     */
    private void copyPartial(String itemId, String safe, File src, File part)
            throws IOException, PauseException, CancelException {
        File tmp = new File(part.getPath() + ".moving");
        long srcLen = src.length();
        boolean complete = false;
        try (InputStream in = new java.io.FileInputStream(src);
             FileOutputStream out = new FileOutputStream(tmp)) {
            byte[] buf = new byte[262144];
            long copied = 0;
            long winStart = System.currentTimeMillis();
            long winBytes = 0;
            double ema = -1;
            DownloadState.bytes = 0;
            int r;
            while ((r = in.read(buf)) > 0) {
                checkStop(itemId);
                out.write(buf, 0, r);
                copied += r;
                long now = System.currentTimeMillis();
                if (now - winStart >= 1000) {
                    double sp = (copied - winBytes) * 1000.0 / (now - winStart);
                    ema = ema < 0 ? sp : (ema * 0.7 + sp * 0.3);
                    winBytes = copied;
                    winStart = now;
                    DownloadState.bytes = copied;
                    DownloadState.speed = ema;
                    notifyMoving(safe, copied, srcLen, ema);
                }
            }
            out.getFD().sync();
            complete = copied >= srcLen;
        } catch (IOException e) {
            throw new IOException("Could not move the partial download to the new folder: "
                    + DriveSpace.writeError(this, part.getParent(), e));
        } finally {
            if (!complete) tmp.delete();
        }
        if (!complete || !tmp.renameTo(part)) {
            tmp.delete();
            throw new IOException("Could not move the partial download to the new folder");
        }
        src.delete();
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    /** Downloads small subtitle files bundled in the same torrent next to the video. */
    static int fetchSubtitles(String hash, File dir, String videoName, String[] subs) {
        if (subs == null || subs.length == 0) return 0;
        int saved = 0;
        int count = 0;
        for (String entry : subs) {
            if (entry == null) continue;
            int tab = entry.indexOf('\t');
            if (tab <= 0) continue;
            String idx = entry.substring(0, tab);
            String rawName = entry.substring(tab + 1);
            // Items queued by older versions list every subtitle in the torrent.
            if (SubtitleMatcher.isOtherEpisode(rawName, videoName) || ++count > 40) continue;
            String subName = SubtitleMatcher.savedName(sanitizeName(rawName), videoName);
            if (subName.equalsIgnoreCase(videoName)) continue;
            File target = new File(dir, subName);
            if (target.exists()) continue;
            File tmp = new File(dir, subName + ".tmp");
            HttpURLConnection c = null;
            InputStream in = null;
            FileOutputStream out = null;
            try {
                String url = StremioServer.BASE + "/" + hash + "/" + idx + "/"
                        + StremioServer.urlEncodeSegment(rawName);
                c = (HttpURLConnection) new URL(url).openConnection();
                c.setConnectTimeout(4000);
                c.setReadTimeout(20000);
                c.setUseCaches(false);
                if (c.getResponseCode() != 200) continue;
                in = c.getInputStream();
                out = new FileOutputStream(tmp);
                byte[] buf = new byte[16384];
                int n;
                long written = 0;
                while ((n = in.read(buf)) > 0) {
                    written += n;
                    if (written > 20L * 1024 * 1024) throw new IOException("Subtitle file too large");
                    out.write(buf, 0, n);
                }
                out.flush();
                out.close();
                out = null;
                in.close();
                in = null;
                c.disconnect();
                c = null;
                if (tmp.length() == 0) {
                    tmp.delete();
                    continue;
                }
                if (target.exists()) target.delete();
                if (tmp.renameTo(target)) saved++;
                else tmp.delete();
            } catch (Exception e) {
                try { if (out != null) out.close(); } catch (Exception ignored) {}
                try { if (in != null) in.close(); } catch (Exception ignored) {}
                if (c != null) {
                    try { c.disconnect(); } catch (Exception ignored) {}
                }
                tmp.delete();
            }
        }
        return saved;
    }

    @Override
    public void onDestroy() {
        // If a download is still going, put it back in the queue rather than pausing it.
        String active = DownloadState.activeItemId;
        if (worker != null && active != null) backToQueue(active);
        if (instance == this) instance = null;
        if (wakeLock != null && wakeLock.isHeld()) {
            try { wakeLock.release(); } catch (Exception ignored) {}
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
