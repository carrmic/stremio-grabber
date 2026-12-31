package com.stremiograb;

import android.accessibilityservice.AccessibilityService;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.Context;
import android.content.Intent;
import android.graphics.Rect;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import java.util.List;

/**
 * Notes where a video from this app is in a player other than Stremio's. They only report that
 * when they are closed with Back: after Home, sleep or the screensaver, VLC just goes away, and
 * MX Player starts over from the old place if Android drops it from memory. Most players tell
 * Android where they are whenever they start, pause or skip, so nothing has to be asked. MX
 * Player doesn't, but shows the time with its controls, at every skip and pause; what it played
 * since is known from its sound, and its speed from the box that changes it. That takes the
 * helper.
 */
final class PlayerWatch {
    private static final String TAG = "GrabberPlayer";
    private static final String MX = "com.mxtech.videoplayer.";
    private static final int SAVE_MS = 15_000;
    private static final int SPEED_MS = 45_000; // shorter doesn't tell the speed well enough

    /** Static, as Android may stop the helper for a moment and start it again. */
    private static final class Video {
        String path, pkg;
        long openedAt;
        long duration; // 0 until known
        PlaybackState last; // null until it plays, and for MX Player
        final PlayClock clock = new PlayClock(); // for MX Player
        boolean played;
        int window = -1; // where MX Player was seen
        // For its speed: the last time shown and when, what it did since, and what that gave before.
        long shown = -1, shownAt, stoppedAt;
        double measured;
    }

    private static volatile Video video;
    private static PlayerWatch local; // without the helper

    private final Context ctx;
    private final AccessibilityService helper; // or null
    private final Handler handler;
    private final MediaSessionManager sessions;
    private final AudioManager audio;
    private MediaController player;
    private boolean listening, hearing;

    PlayerWatch(Context ctx, AccessibilityService helper, Handler handler) {
        this.ctx = ctx;
        this.helper = helper;
        this.handler = handler;
        sessions = (MediaSessionManager) ctx.getSystemService(Context.MEDIA_SESSION_SERVICE);
        audio = (AudioManager) ctx.getSystemService(Context.AUDIO_SERVICE);
    }

    private static boolean isMx(String pkg) {
        return pkg.startsWith(MX);
    }

    /** From the main app, without the helper. That may end early, if Android closes the app. */
    static void startLocal(Context ctx, String path, String pkg, long start, long openedAt) {
        if (local == null) {
            local = new PlayerWatch(ctx.getApplicationContext(), null,
                    new Handler(Looper.getMainLooper()));
        }
        local.start(path, pkg, start, openedAt);
    }

    static void stopLocal() {
        if (local != null) local.stop();
    }

    /** For a video that is being opened, from start. OpenedAt is just before, by elapsedRealtime. */
    void start(String path, String pkg, long start, long openedAt) {
        stop();
        Video v = new Video();
        v.path = path;
        v.pkg = pkg;
        v.openedAt = openedAt;
        v.clock.reset(start);
        video = v;
        attach();
    }

    /** The player said itself where it was, or something else is being opened. */
    void stop() {
        video = null;
        detach();
    }

    /** Also after Android restarted the helper. */
    void attach() {
        Video v = video;
        if (v == null) return;
        if (isMx(v.pkg)) {
            if (helper == null || hearing) return;
            hearing = true;
            read(v.pkg);
            audio.registerAudioPlaybackCallback(sound, handler);
            return;
        }
        if (listening || !StremioSession.isAllowed(ctx)) return;
        try {
            sessions.addOnActiveSessionsChangedListener(changed, StremioSession.access(ctx), handler);
            listening = true;
            changed.onActiveSessionsChanged(
                    sessions.getActiveSessions(StremioSession.access(ctx)));
        } catch (SecurityException e) {
            Log.i(TAG, "Not allowed to follow other players");
        }
    }

    void detach() {
        handler.removeCallbacks(save);
        handler.removeCallbacks(look);
        if (listening) sessions.removeOnActiveSessionsChangedListener(changed);
        listening = false;
        forgetPlayer();
        if (!hearing) return;
        hearing = false;
        audio.unregisterAudioPlaybackCallback(sound);
        read(null);
    }

    private void forgetPlayer() {
        if (player != null) player.unregisterCallback(changes);
        player = null;
    }

    // ------------------------------------------------------------------ Players that tell

    private final MediaSessionManager.OnActiveSessionsChangedListener changed =
            new MediaSessionManager.OnActiveSessionsChangedListener() {
                @Override
                public void onActiveSessionsChanged(List<MediaController> all) {
                    Video v = video;
                    if (v == null || all == null || player != null) return;
                    for (MediaController c : all) {
                        if (!v.pkg.equals(c.getPackageName())) continue;
                        player = c;
                        c.registerCallback(changes, handler);
                        heard(c.getPlaybackState());
                        return;
                    }
                }
            };

    private final MediaController.Callback changes = new MediaController.Callback() {
        @Override
        public void onPlaybackStateChanged(PlaybackState state) {
            heard(state);
        }

        @Override
        public void onMetadataChanged(MediaMetadata about) {
            checkLength(about);
        }

        @Override
        public void onSessionDestroyed() {
            Video v = video;
            forgetPlayer();
            if (v == null || v.last == null) return;
            report(v, at(v.last));
            v.last = null;
        }
    };

    private void heard(PlaybackState s) {
        Video v = video;
        if (v == null || s == null) return;
        int state = s.getState();
        // Until this video plays, it may still be telling about the one before.
        if (v.last == null && (state != PlaybackState.STATE_PLAYING
                || s.getLastPositionUpdateTime() < v.openedAt)) return;
        if (state == PlaybackState.STATE_STOPPED || state == PlaybackState.STATE_NONE
                || state == PlaybackState.STATE_ERROR) {
            report(v, at(v.last)); // it gives 0 now
            stop(); // whatever it plays next wasn't opened from here
            return;
        }
        if (player != null) checkLength(player.getMetadata());
        if (video == null) return;
        v.last = s;
        report(v, at(s));
        saveAgain();
    }

    /** Another length means another video. */
    private void checkLength(MediaMetadata about) {
        Video v = video;
        long length = about == null ? 0 : about.getLong(MediaMetadata.METADATA_KEY_DURATION);
        if (v == null || length <= 0 || v.last == null) return;
        if (v.duration <= 0) v.duration = length;
        else if (Math.abs(v.duration - length) > 2000) stop();
    }

    private static long at(PlaybackState s) {
        long at = s.getPosition();
        if (s.getState() == PlaybackState.STATE_PLAYING && s.getLastPositionUpdateTime() > 0) {
            at += (long) ((SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime())
                    * s.getPlaybackSpeed());
        }
        return at;
    }

    // ------------------------------------------------------------------ MX Player

    /** Has Android tell the helper about this player's screen too, or only Stremio's again. */
    private void read(String pkg) {
        AccessibilityServiceInfo info = helper.getServiceInfo();
        if (info == null) return;
        info.packageNames = pkg == null ? new String[]{OpenWithActivity.STREMIO_PKG}
                : new String[]{OpenWithActivity.STREMIO_PKG, pkg};
        helper.setServiceInfo(info);
    }

    /** Something changed on its screen. */
    void screenChanged(CharSequence pkg) {
        Video v = video;
        if (v == null || !hearing || !v.pkg.contentEquals(pkg)) return;
        handler.removeCallbacks(look);
        handler.post(look);
    }

    private final AudioManager.AudioPlaybackCallback sound =
            new AudioManager.AudioPlaybackCallback() {
                @Override
                public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> all) {
                    checkSound(all);
                }
            };

    private void checkSound(List<AudioPlaybackConfiguration> all) {
        Video v = video;
        if (v == null) return;
        boolean on = false;
        for (AudioPlaybackConfiguration c : all) {
            on |= c.getAudioAttributes().getUsage() == AudioAttributes.USAGE_MEDIA;
        }
        AccessibilityNodeInfo root = on ? screen(v) : null; // null for another app's sound
        if (video != v) return;
        if (root != null) v.played = true;
        long now = SystemClock.elapsedRealtime();
        if (root != null && !v.clock.isPlaying()) v.shownAt = now;
        if (v.clock.setPlaying(root != null, now)) {
            v.stoppedAt = now;
            report(v, v.clock.at(now));
        }
        if (root == null) return;
        saveAgain();
        look.run();
    }

    private final Runnable look = new Runnable() {
        @Override
        public void run() {
            Video v = video;
            if (v == null) return;
            AccessibilityNodeInfo root = screen(v);
            // Before it plays, it shows where the video begins and not where it will start.
            if (root == null || video != v) return;
            if (!v.played) {
                checkSound(audio.getActivePlaybackConfigurations());
                return;
            }
            readSpeed(v, root);
            double at = seconds(root, v.pkg + ":id/posText");
            double total = seconds(root, v.pkg + ":id/durationText");
            if (at < 0 || total <= 0) return;
            long now = SystemClock.elapsedRealtime();
            long before = v.clock.at(now);
            measureSpeed(v, (long) at * 1000, now);
            v.clock.seen((long) at * 1000, (long) total * 1000, now);
            v.duration = v.clock.duration();
            if (Math.abs(before - at * 1000) > 2000) report(v, v.clock.at(now)); // a skip
        }
    };

    /** The box to change the speed has to be open for that, so nothing is missed by looking then. */
    private void readSpeed(Video v, AccessibilityNodeInfo root) {
        for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByViewId(v.pkg + ":id/text")) {
            if (!n.isVisibleToUser() || n.getText() == null || !isPercentage(root, n)) continue;
            try {
                setSpeed(v, Double.parseDouble(n.getText().toString().trim()) / 100);
            } catch (NumberFormatException e) {
                // being typed
            }
        }
    }

    /** Other boxes have numbers too, but only this one has a % right after it. */
    private static boolean isPercentage(AccessibilityNodeInfo root, AccessibilityNodeInfo number) {
        Rect at = new Rect(), sign = new Rect();
        number.getBoundsInScreen(at);
        for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByText("%")) {
            n.getBoundsInScreen(sign);
            if ("%".contentEquals(n.getText() == null ? "" : n.getText())
                    && Math.abs(sign.left - at.right) < at.width()
                    && at.contains(at.centerX(), sign.centerY())) return true;
        }
        return false;
    }

    /**
     * For a video that didn't start at normal speed: works it out from two times shown, if the
     * two before gave the same. Only one of them can't tell it from a skip.
     */
    private void measureSpeed(Video v, long shown, long now) {
        long played = (v.clock.isPlaying() ? now : v.stoppedAt) - v.shownAt;
        if (v.shown >= 0 && played >= SPEED_MS) {
            double speed = (double) (shown - v.shown) / played;
            if (Math.abs(speed - v.measured) < 0.03 && Math.abs(speed - v.clock.speed()) > 0.04) {
                setSpeed(v, Math.round(speed * 20) / 20.0);
            }
            v.measured = speed;
        }
        v.shown = shown;
        v.shownAt = now;
    }

    private void setSpeed(Video v, double speed) {
        if (speed < 0.2 || speed > 5 || speed == v.clock.speed()) return;
        Log.i(TAG, "Speed " + speed);
        v.clock.setSpeed(speed, SystemClock.elapsedRealtime());
        v.shown = -1; // measures from here
        v.measured = 0;
    }

    private static double seconds(AccessibilityNodeInfo root, String id) {
        for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByViewId(id)) {
            if (n.isVisibleToUser() && n.getText() != null) {
                return DelayHelper.seconds(n.getText().toString());
            }
        }
        return -1;
    }

    /** MX Player's playing screen, or null if it isn't showing. */
    private AccessibilityNodeInfo screen(Video v) {
        for (AccessibilityWindowInfo w : helper.getWindows()) {
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null || root.getPackageName() == null
                    || !v.pkg.contentEquals(root.getPackageName())
                    || root.findAccessibilityNodeInfosByViewId(v.pkg + ":id/top_layout").isEmpty()) {
                continue;
            }
            if (v.window == -1) v.window = w.getId();
            if (v.window != w.getId()) {
                reopen(v);
                return null;
            }
            return root;
        }
        return null;
    }

    /**
     * Android had dropped it from memory, and made it again now that it is back on screen. It
     * then starts where it was first told to, and ignores being told again while it is open.
     */
    private void reopen(Video v) {
        long at = v.clock.at(SystemClock.elapsedRealtime());
        v.window = -1;
        if (at < 0 || !v.played) return;
        stop();
        Log.i(TAG, "Opening it again at " + PlayPositions.clock(at));
        ctx.startActivity(new Intent(ctx, OpenWithActivity.class)
                .putExtra(OpenWithActivity.EXTRA_FILE, v.path)
                .putExtra(OpenWithActivity.EXTRA_REOPEN, v.pkg)
                .putExtra(OpenWithActivity.EXTRA_REOPEN_AT, at)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                        | Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_NO_ANIMATION));
    }

    // ------------------------------------------------------------------ Saving

    /** In case the power goes. This only works out the time, without asking the player. */
    private final Runnable save = new Runnable() {
        @Override
        public void run() {
            Video v = video;
            if (v == null) return;
            if (v.last != null) report(v, at(v.last));
            else if (v.played) report(v, v.clock.at(SystemClock.elapsedRealtime()));
            saveAgain();
        }
    };

    private void saveAgain() {
        Video v = video;
        handler.removeCallbacks(save);
        if (v == null) return;
        boolean playing = v.last == null ? v.clock.isPlaying()
                : v.last.getState() == PlaybackState.STATE_PLAYING;
        if (playing) handler.postDelayed(save, SAVE_MS);
    }

    private void report(Video v, long at) {
        if (at < 0) return;
        ctx.sendBroadcast(new Intent(ctx, DelayReceiver.class).setAction(DelayReceiver.ACTION_LEFT_AT)
                .putExtra("path", v.path).putExtra("position", at)
                .putExtra("duration", v.duration)
                .putExtra("when", SystemClock.elapsedRealtime()));
    }
}
