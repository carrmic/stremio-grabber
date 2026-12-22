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
import android.os.IBinder;
import android.os.PowerManager;
import android.text.TextUtils;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.List;
import java.util.Locale;

/**
 * Foreground service that downloads one item at a time by pulling the video over HTTP
 * from Stremio's local streaming server (http://127.0.0.1:11470/<infoHash>/<idx>/<name>).
 * Supports resume (HTTP Range), pause, cancel, moving a partial file to a new folder,
 * bundled subtitles, and a persisted queue of "queued" items.
 */
public class DownloadService extends Service {
    public static final String ACTION_START = "com.stremiograb.action.START";
    public static final String EXTRA_HASH = "hash";
    public static final String EXTRA_IDX = "idx";
    public static final String EXTRA_NAME = "name";
    public static final String EXTRA_SIZE = "size";
    public static final String EXTRA_DEST_DIR = "destDir";
    public static final String EXTRA_OVERWRITE = "overwrite";
    public static final String EXTRA_MOVE_FROM = "moveFrom";
    public static final String EXTRA_SUBS = "subs";
    public static final String EXTRA_ITEM_ID = "itemId";

    private static final String CHANNEL_ID = "downloads";
    private static final int NOTIF_ONGOING = 1;
    private static final int NOTIF_DONE = 2;
    private static final int NOTIF_ERROR = 3;

    public static volatile boolean pauseRequested = false;
    public static volatile boolean cancelRequested = false;
    /** When true, a pause puts the current item back into the queue (used when switching downloads). */
    public static volatile boolean pauseToQueue = false;

    private Thread worker;
    private PowerManager.WakeLock wakeLock;
    private NotificationManager nm;

    private static class PauseException extends Exception {
        PauseException() {
            super("paused");
        }
    }

    private static class CancelException extends Exception {
        CancelException() {
            super("cancelled");
        }
    }

    private static void checkAbort() throws PauseException, CancelException {
        if (cancelRequested) throw new CancelException();
        if (pauseRequested) throw new PauseException();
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

    /** Starts (or resumes) a specific item from the My Downloads list. */
    public static void startItem(Context ctx, DownloadStore.Item item, String moveFromPath,
                                 boolean overwrite) {
        if (item == null) return;
        Intent i = new Intent(ctx, DownloadService.class);
        i.setAction(ACTION_START);
        i.putExtra(EXTRA_ITEM_ID, item.id);
        i.putExtra(EXTRA_HASH, item.hash);
        i.putExtra(EXTRA_IDX, item.idx);
        i.putExtra(EXTRA_NAME, item.name);
        i.putExtra(EXTRA_SIZE, item.size);
        i.putExtra(EXTRA_DEST_DIR, item.destDir);
        i.putExtra(EXTRA_OVERWRITE, overwrite);
        if (moveFromPath != null) i.putExtra(EXTRA_MOVE_FROM, moveFromPath);
        String[] subs = item.subsArray();
        if (subs != null && subs.length > 0) i.putExtra(EXTRA_SUBS, subs);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    /** Starts the next queued item if nothing is currently downloading. */
    public static void kickQueueIfIdle(Context ctx) {
        if (DownloadState.isRunning()) return;
        DownloadStore.Item next = nextQueued(ctx);
        if (next != null) startItem(ctx, next, null, false);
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
        if (intent == null || !ACTION_START.equals(intent.getAction())) {
            return START_NOT_STICKY;
        }
        if (worker != null && worker.isAlive()) {
            return START_NOT_STICKY;
        }
        pauseRequested = false;
        cancelRequested = false;
        pauseToQueue = false;

        Notification startNotif = builder()
                .setSmallIcon(android.R.drawable.stat_sys_download)
                .setContentTitle("Starting download…")
                .setContentIntent(mainPendingIntent())
                .setOngoing(true)
                .build();
        startForeground(NOTIF_ONGOING, startNotif);

        runDownload(intent);
        return START_NOT_STICKY;
    }

    private void removeForegroundNotification() {
        if (Build.VERSION.SDK_INT >= 24) stopForeground(STOP_FOREGROUND_REMOVE);
        else stopForeground(true);
        if (nm != null) nm.cancel(NOTIF_ONGOING);
    }

    private void runDownload(final Intent intent) {
        final String itemId = intent.getStringExtra(EXTRA_ITEM_ID);
        final String hash = intent.getStringExtra(EXTRA_HASH);
        final int idx = intent.getIntExtra(EXTRA_IDX, 0);
        final String name = intent.getStringExtra(EXTRA_NAME);
        final String destDir = intent.getStringExtra(EXTRA_DEST_DIR);
        long size = intent.getLongExtra(EXTRA_SIZE, 0);
        final boolean overwrite = intent.getBooleanExtra(EXTRA_OVERWRITE, false);
        final String moveFrom = intent.getStringExtra(EXTRA_MOVE_FROM);
        final String[] subs = intent.getStringArrayExtra(EXTRA_SUBS);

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
                    if (overwrite) {
                        if (finalFile.exists() && !finalFile.delete()) {
                            throw new IOException("Could not overwrite the existing file");
                        }
                        if (part.exists()) part.delete();
                    }
                    DownloadState.moving = false;
                    DownloadState.streaming = false;
                    DownloadState.activeHash = hash;
                    DownloadState.total = size;
                    DownloadState.bytes = part.exists() ? part.length() : 0;
                    DownloadState.speed = 0;
                    DownloadState.activeItemId = itemId;
                    DownloadStore.updateStatus(DownloadService.this, itemId,
                            DownloadStore.STATUS_DOWNLOADING, "");
                    DownloadState.set(DownloadState.RUNNING, safe, finalFile.getAbsolutePath(), "");

                    // Move an existing partial file from the old folder to the new one.
                    if (!overwrite && !part.exists() && moveFrom != null && !moveFrom.isEmpty()) {
                        File src = new File(moveFrom);
                        if (src.isFile() && !src.getAbsolutePath().equals(part.getAbsolutePath())) {
                            if (!dir.isDirectory() && !dir.mkdirs()) {
                                throw new IOException("Folder is not available: "
                                        + StorageLabels.prettyPath(DownloadService.this, destDir));
                            }
                            DownloadState.moving = true;
                            DownloadState.bytes = 0;
                            DownloadState.speed = 0;
                            boolean moved;
                            try {
                                moved = src.renameTo(part);
                            } catch (Exception e) {
                                moved = false;
                            }
                            if (!moved) {
                                long srcLen = src.length();
                                byte[] mbuf = new byte[262144];
                                long copied = 0;
                                long winStart = System.currentTimeMillis();
                                long winBytes = 0;
                                long lastUi = 0;
                                double emaCopy = -1;
                                FileOutputStream mout = null;
                                InputStream min = null;
                                try {
                                    min = new java.io.FileInputStream(src);
                                    mout = new FileOutputStream(part);
                                    int r;
                                    while ((r = min.read(mbuf)) > 0) {
                                        if (cancelRequested) throw new CancelException();
                                        if (pauseRequested) throw new PauseException();
                                        mout.write(mbuf, 0, r);
                                        copied += r;
                                        long now = System.currentTimeMillis();
                                        if (now - winStart >= 500) {
                                            double sp = (copied - winBytes) * 1000.0
                                                    / Math.max(1, now - winStart);
                                            emaCopy = emaCopy < 0 ? sp : (emaCopy * 0.7 + sp * 0.3);
                                            winBytes = copied;
                                            winStart = now;
                                            DownloadState.bytes = copied;
                                            DownloadState.speed = emaCopy;
                                            if (now - lastUi >= 1000) {
                                                lastUi = now;
                                                notifyMoving(safe, copied, srcLen, emaCopy);
                                            }
                                        }
                                    }
                                    mout.flush();
                                } catch (PauseException pe) {
                                    try { if (mout != null) mout.flush(); } catch (Exception ignored) {}
                                    try { if (mout != null) mout.close(); } catch (Exception ignored) {}
                                    mout = null;
                                    try { if (min != null) min.close(); } catch (Exception ignored) {}
                                    min = null;
                                    try { src.delete(); } catch (Exception ignored) {}
                                    throw pe;
                                } catch (CancelException ce) {
                                    try { if (mout != null) mout.close(); } catch (Exception ignored) {}
                                    mout = null;
                                    try { if (min != null) min.close(); } catch (Exception ignored) {}
                                    min = null;
                                    if (part.exists()) part.delete();
                                    try { src.delete(); } catch (Exception ignored) {}
                                    throw ce;
                                } catch (Exception ce) {
                                    try { if (mout != null) mout.close(); } catch (Exception ignored) {}
                                    try { if (min != null) min.close(); } catch (Exception ignored) {}
                                    if (part.exists()) part.delete();
                                    String m = ce.getMessage() == null ? ce.toString() : ce.getMessage();
                                    throw new IOException("Could not move the partial download to the "
                                            + "new folder: " + m);
                                } finally {
                                    try { if (mout != null) mout.close(); } catch (Exception ignored) {}
                                    try { if (min != null) min.close(); } catch (Exception ignored) {}
                                }
                                try { src.delete(); } catch (Exception ignored) {}
                            }
                            DownloadState.moving = false;
                            DownloadState.speed = 0;
                            DownloadState.bytes = part.exists() ? part.length() : 0;
                        }
                    }

                    long downloaded = part.exists() ? part.length() : 0;
                    long total = size;
                    DownloadState.bytes = downloaded;
                    DownloadState.total = total;
                    DownloadState.speed = 0;

                    String url = StremioServer.BASE + "/" + hash + "/" + idx + "/"
                            + StremioServer.urlEncodeSegment(safe);

                    int stagnantAttempts = 0;
                    long lastProgressBytes = downloaded;
                    long lastNotify = 0;
                    // Smoothed transfer speed: exponential moving average of the 1-second
                    // samples (alpha 0.2 ≈ 5-second time constant), so the speed and ETA
                    // don't jump around when the torrent delivers data in bursts.
                    double emaSpeed = -1;

                    while (true) {
                        checkAbort();
                        HttpURLConnection c = null;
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
                                new FileOutputStream(part, false).close();
                                downloaded = 0;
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

                            InputStream in = c.getInputStream();
                            FileOutputStream out = new FileOutputStream(part, true);
                            try {
                                byte[] buf = new byte[262144];
                                long windowStart = System.currentTimeMillis();
                                long windowBytes = downloaded;
                                int n;
                                while ((n = in.read(buf)) > 0) {
                                    if (cancelRequested) throw new CancelException();
                                    if (pauseRequested) throw new PauseException();
                                    out.write(buf, 0, n);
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
                                }
                            } finally {
                                try { out.flush(); } catch (Exception ignored) {}
                                try { out.close(); } catch (Exception ignored) {}
                                try { in.close(); } catch (Exception ignored) {}
                            }
                            c.disconnect();
                            c = null;
                            DownloadState.streaming = false;
                            DownloadState.bytes = downloaded;
                            if (total <= 0) {
                                total = downloaded;
                                DownloadState.total = total;
                            }
                            if (downloaded >= total) break;
                        } catch (PauseException ce) {
                            throw ce;
                        } catch (CancelException ce) {
                            throw ce;
                        } catch (IOException e) {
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

                    checkAbort();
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
                    DownloadState.set(DownloadState.DONE, safe, finalFile.getAbsolutePath(), subsMsg);
                    removeForegroundNotification();
                } catch (PauseException ce) {
                    DownloadState.moving = false;
                    DownloadState.speed = 0;
                    if (part != null && part.exists()) DownloadState.bytes = part.length();
                    // Switching to another download puts this one back in the queue (keeping
                    // its original place in line) so it resumes after the chosen one ends.
                    // A normal Pause leaves it as Paused until the user resumes it.
                    boolean requeue = pauseToQueue;
                    pauseToQueue = false;
                    DownloadStore.updateStatus(DownloadService.this, itemId,
                            requeue ? DownloadStore.STATUS_QUEUED : DownloadStore.STATUS_PAUSED, "");
                    DownloadState.set(DownloadState.PAUSED, safe, "", "");
                    removeForegroundNotification();
                } catch (CancelException ce) {
                    DownloadState.moving = false;
                    DownloadState.speed = 0;
                    if (part != null) part.delete();
                    DownloadStore.remove(DownloadService.this, itemId);
                    DownloadState.set(DownloadState.CANCELLED, safe, "", "");
                    removeForegroundNotification();
                } catch (Exception e) {
                    DownloadState.moving = false;
                    String msg = e.getMessage() == null ? e.toString() : e.getMessage();
                    DownloadState.speed = 0;
                    DownloadStore.updateStatus(DownloadService.this, itemId,
                            DownloadStore.STATUS_ERROR, msg);
                    DownloadState.set(DownloadState.ERROR, safe, "", msg);
                    notifyError(safe, msg);
                    removeForegroundNotification();
                } finally {
                    pauseToQueue = false;
                    DownloadState.moving = false;
                    if (wakeLock != null && wakeLock.isHeld()) {
                        try { wakeLock.release(); } catch (Exception ignored) {}
                    }
                    worker = null;
                    DownloadState.activeItemId = null;
                    DownloadState.activeHash = null;
                    DownloadState.streaming = false;
                    DownloadStore.Item next = nextQueued(DownloadService.this);
                    if (next != null) {
                        startItem(DownloadService.this, next, null, false);
                    } else {
                        stopSelf();
                    }
                }
            }
        }, "stremio-grab-download");
        worker.start();
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException ignored) {
        }
    }

    /** Downloads small subtitle files bundled in the same torrent next to the video. */
    private int fetchSubtitles(String hash, File dir, String videoName, String[] subs) {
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
        pauseRequested = true;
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
