package com.stremiograb;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.SystemClock;
import android.provider.Settings;
import android.service.notification.NotificationListenerService;
import android.util.Log;

import java.util.List;

/**
 * Follows Stremio's player through its media session, the way a remote control app would: starts
 * a video at a given time, which Stremio's link can't, and hears where it is. Android lets an app
 * do this once the user has given it notification access.
 */
final class StremioSession {
    /**
     * What that access is given to. Grabber has no use for the notifications, so this turns them
     * away: the access counts without it running.
     */
    public static final class Access extends NotificationListenerService {
        @Override
        public void onListenerConnected() {
            requestUnbind();
        }
    }

    interface Listener {
        /** Milliseconds, every few seconds while playing. Not called until it is at its start. */
        void onTime(long position, long duration);

        /** Stremio went straight on to another episode. */
        void onOther();
    }

    private static final String TAG = "GrabberSession";
    private static final int FIND_MS = 250;
    private static final int GIVE_UP_MS = 10 * 60 * 1000; // a slow stream
    private static final int CHECK_MS = 1500;
    private static final int ASK_MS = 3000;
    private static final int CLOSE_ENOUGH_MS = 12000;
    /** Stremio jumps to the nearest key frame, so aim early rather than miss some of the video. */
    private static final int EARLY_MS = 5000;

    private final MediaSessionManager sessions;
    private final ComponentName access;
    private final Handler handler;
    private final Listener listener;
    private MediaController player;
    private String episode; // its name, once Stremio gives one
    private long target = -1; // still to jump to
    private int jumps;
    private boolean jumping;
    private long until;

    StremioSession(Context ctx, ComponentName access, Handler handler, Listener listener) {
        sessions = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
        this.access = access;
        this.handler = handler;
        this.listener = listener;
    }

    static ComponentName access(Context ctx) {
        return new ComponentName(ctx, Access.class);
    }

    static boolean isAllowed(Context ctx) {
        String on = Settings.Secure.getString(ctx.getContentResolver(),
                "enabled_notification_listeners");
        if (on == null) return false;
        for (String s : on.split(":")) {
            if (access(ctx).equals(ComponentName.unflattenFromString(s))) return true;
        }
        return false;
    }

    /** As close to the setting as Android lets an app go: Android TV has no way straight to it. */
    static void openAndroidSettings(Activity a) {
        Intent i = new Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS);
        ComponentName c = i.resolveActivity(a.getPackageManager());
        if (c == null || c.getPackageName().contains("stub")) {
            i = new Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS);
        }
        try {
            a.startActivity(i);
        } catch (ActivityNotFoundException e) {
            a.startActivity(new Intent(Settings.ACTION_SETTINGS));
        }
    }

    /** For a video that is being opened. Start is where it should start, or -1 to leave that. */
    void follow(long start) {
        stop();
        target = start > 0 ? Math.max(0, start - EARLY_MS) : start;
        jumps = 0;
        episode = null;
        until = SystemClock.elapsedRealtime() + GIVE_UP_MS;
        handler.post(look);
    }

    void stop() {
        handler.removeCallbacks(look);
        handler.removeCallbacks(check);
        handler.removeCallbacks(ask);
        if (player != null) player.unregisterCallback(changes);
        player = null;
        target = -1;
        jumping = false;
    }

    private final MediaController.Callback changes = new MediaController.Callback() {
        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            heard(state);
        }

        @Override
        public void onSessionDestroyed() {
            if (player != null) player.unregisterCallback(this);
            player = null;
            handler.removeCallbacks(ask);
            until = SystemClock.elapsedRealtime() + GIVE_UP_MS;
            handler.post(look); // Stremio makes another for the next video
        }
    };

    private final Runnable look = new Runnable() {
        @Override
        public void run() {
            handler.removeCallbacks(this);
            if (player != null) return;
            try {
                List<MediaController> all = sessions.getActiveSessions(access);
                for (MediaController c : all) {
                    if (!OpenWithActivity.STREMIO_PKG.equals(c.getPackageName())) continue;
                    player = c;
                    c.registerCallback(changes, handler);
                    heard(c.getPlaybackState());
                    handler.postDelayed(ask, ASK_MS);
                    return;
                }
            } catch (SecurityException e) {
                Log.i(TAG, "Not allowed to follow Stremio's player");
                return;
            }
            if (SystemClock.elapsedRealtime() < until) handler.postDelayed(this, FIND_MS);
        }
    };

    /**
     * Only while it plays: Stremio doesn't tell its session about a skip while paused, which the
     * helper does see on the screen.
     */
    private final Runnable ask = new Runnable() {
        @Override
        public void run() {
            if (player == null) return;
            PlaybackState s = player.getPlaybackState();
            if (s != null && s.getState() == PlaybackState.STATE_PLAYING) heard(s);
            handler.postDelayed(this, ASK_MS);
        }
    };

    /** Whether it did jump: Stremio may still have been going to its own start. */
    private final Runnable check = new Runnable() {
        @Override
        public void run() {
            jumping = false;
            if (player != null) heard(player.getPlaybackState());
        }
    };

    private void heard(PlaybackState s) {
        if (s == null || player == null) return;
        boolean playing = s.getState() == PlaybackState.STATE_PLAYING;
        long at = s.getPosition();
        if (playing && s.getLastPositionUpdateTime() > 0) {
            at += (long) ((SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime())
                    * s.getPlaybackSpeed());
        }
        if (target >= 0) {
            if (!playing || jumping) return; // still loading, or jumping
            if (Math.abs(at - target) > CLOSE_ENOUGH_MS && jumps < 3) {
                jumps++;
                jumping = true;
                player.getTransportControls().seekTo(target);
                handler.postDelayed(check, CHECK_MS);
                return;
            }
            target = -1;
        }
        MediaMetadata about = player.getMetadata();
        String name = about == null ? null : about.getString(MediaMetadata.METADATA_KEY_ARTIST);
        if (name != null && episode != null && !name.equals(episode)) {
            listener.onOther();
            return;
        }
        if (name != null) episode = name;
        long duration = about == null ? 0 : about.getLong(MediaMetadata.METADATA_KEY_DURATION);
        if (duration > 0) listener.onTime(at, duration);
    }
}
