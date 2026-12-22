package com.stremiograb;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import java.io.File;

/**
 * Foreground service that keeps Grabber's process alive while Stremio's player is
 * streaming a local file from our loopback HTTP server. Stops itself after a period
 * with no requests.
 */
public class LocalStreamService extends Service {
    public static final String EXTRA_PATH = "path";
    private static final String CHANNEL_ID = "streaming";
    private static final int NOTIF_ID = 10;
    private static final long IDLE_STOP_MS = 20 * 60 * 1000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable idleCheck = new Runnable() {
        @Override
        public void run() {
            long last = LocalStreamServer.getLastRequestAt();
            if (last > 0 && System.currentTimeMillis() - last > IDLE_STOP_MS) {
                stopSelf();
                return;
            }
            handler.postDelayed(this, 60 * 1000L);
        }
    };

    public static void start(Context ctx, File file) {
        Intent i = new Intent(ctx, LocalStreamService.class);
        i.putExtra(EXTRA_PATH, file.getAbsolutePath());
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    @Override
    public void onCreate() {
        super.onCreate();
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null) {
                NotificationChannel ch = new NotificationChannel(CHANNEL_ID,
                        "Playing in Stremio", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Keeps the file available to Stremio's player");
                nm.createNotificationChannel(ch);
            }
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String path = intent != null ? intent.getStringExtra(EXTRA_PATH) : null;
        String name = path != null ? new File(path).getName() : "local file";
        Intent open = new Intent(this, HomeActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int pflags = PendingIntent.FLAG_UPDATE_CURRENT;
        if (Build.VERSION.SDK_INT >= 23) pflags |= PendingIntent.FLAG_IMMUTABLE;
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, pflags);

        Notification.Builder b;
        if (Build.VERSION.SDK_INT >= 26) b = new Notification.Builder(this, CHANNEL_ID);
        else b = new Notification.Builder(this);
        b.setSmallIcon(android.R.drawable.ic_media_play)
                .setContentTitle("Serving to Stremio")
                .setContentText(name)
                .setOngoing(true)
                .setShowWhen(false)
                .setContentIntent(pi);
        startForeground(NOTIF_ID, b.build());

        handler.removeCallbacks(idleCheck);
        handler.postDelayed(idleCheck, 60 * 1000L);
        return START_NOT_STICKY;
    }

    @Override
    public void onDestroy() {
        handler.removeCallbacks(idleCheck);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
