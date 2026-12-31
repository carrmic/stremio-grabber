package com.stremiograb;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.PixelFormat;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.view.accessibility.AccessibilityWindowInfo;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Notes the subtitle delay the user sets in Stremio, and when and where a video this app opened
 * there is closed; PlayerWatch does the latter for other players. Android starts it with the device and
 * wakes it only when something changes on Stremio's screen (see xml/delay_helper.xml). It has
 * its own small process, so it doesn't keep the rest of the app in memory.
 */
public class DelayHelper extends AccessibilityService {
    static final String ACTION_TURN_OFF = "com.stremiograb.HELPER_OFF";
    private static final String ACTION_WATCH = "com.stremiograb.WATCH_STREMIO";
    private static final String ACTION_FOLLOW = "com.stremiograb.FOLLOW_PLAYER";
    // Android doesn't report the player's own views while it plays. Its other screens, which
    // closing the player goes back to, have the menu down the side.
    private static final String SCREEN_ID = "com.stremio.one:id/nav_host_fragment";
    private static final String MENU_ID = "com.stremio.one:id/side_menu_fragment";
    /** A movie's or episode's own page. */
    private static final String DETAILS_ID = "com.stremio.one:id/meta_details_frame";
    private static final int LEFT_MS = 400;
    private static final int CLOSING_MS = 700;
    private static final int COVERED_MS = 450; // about how long Android takes to switch screens
    private static final String TAG = "GrabberDelay";
    private static final String STREMIO = "com.stremio.one";
    private static final String PREFS = "options";
    private static final String KEY_WANTED = "auto_delay";
    private static final int MAX_NODES = 400;

    private static final Pattern DELAY = Pattern.compile("([-+−–]?)(\\d+(?:[.,]\\d+)?)\\s?s");
    private static final Pattern CLOCK = Pattern.compile("(?:(\\d+):)?(\\d{1,2}):(\\d{2})");

    private HandlerThread thread;
    private Handler worker;
    private String title;           // shown by the player's controls; null for a local file
    private double playhead = -1;   // 0..1
    private boolean fromSubtitles;  // the last menu with a delay in it was Subtitles
    private Long pending;
    private String savedFor;
    // Static, as Android may stop this service for a moment and start it again.
    private static volatile String watching; // the video opened from this app, until it is closed
    private static volatile int playerWindow = -1; // where its player was seen
    private static volatile boolean comeBack; // to this app, once it is closed
    private final PlayClock clock = new PlayClock();
    private AudioManager audio;
    private boolean listening;
    private StremioSession session; // null without the access it needs
    private PlayerWatch others;
    private static final int SAVE_MS = 12_000; // heard every 3 s, so 15 at most
    private long reported;
    private long closingUntil;
    private View cover;

    /** The player may open without Android reporting any change on screen, so look for it. */
    private static final int FIND_TRIES = 40;
    private int tries;
    private final Runnable find = new Runnable() {
        @Override
        public void run() {
            if (watching == null) return;
            int open = playerIsOpen();
            if (open == -1 && ++tries < FIND_TRIES) worker.postDelayed(this, 1000);
        }
    };
    private final Runnable left = new Runnable() {
        @Override
        public void run() {
            if (watching == null || playerIsOpen() != 0 || wentOn()) return;
            String path = watching;
            stopWatching();
            if (!comeBack) return;
            // Android lets an app with an accessibility service open a screen from the background.
            startActivity(new Intent(DelayHelper.this, OpenWithActivity.class)
                    .putExtra(OpenWithActivity.EXTRA_FILE, path)
                    .putExtra(OpenWithActivity.EXTRA_LEFT_STREMIO, true)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP
                            | Intent.FLAG_ACTIVITY_NO_ANIMATION));
            worker.removeCallbacks(uncover);
            worker.postDelayed(uncover, COVERED_MS);
        }
    };
    private final Runnable uncover = new Runnable() {
        @Override
        public void run() {
            worker.removeCallbacks(uncover);
            if (cover == null) return;
            getSystemService(WindowManager.class).removeViewImmediate(cover);
            cover = null;
        }
    };
    private final AudioManager.AudioPlaybackCallback sound =
            new AudioManager.AudioPlaybackCallback() {
                @Override
                public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> playing) {
                    checkSound(playing);
                }
            };
    private final Runnable save = new Runnable() {
        @Override
        public void run() {
            saveDelay();
        }
    };
    private final Runnable look = new Runnable() {
        @Override
        public void run() {
            try {
                lookAtScreen();
            } catch (Exception e) {
                Log.w(TAG, "Couldn't read the screen: " + e);
            }
        }
    };

    // ------------------------------------------------------------------ On/off

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    /** Whether the user wants it. On unless they switch it off in Options. */
    static boolean isWanted(Context ctx) {
        return prefs(ctx).getBoolean(KEY_WANTED, true);
    }

    static void setWanted(Context ctx, boolean wanted) {
        prefs(ctx).edit().putBoolean(KEY_WANTED, wanted).apply();
    }

    /** Whether it is allowed to run, which only the user can decide, in Android's settings. */
    static boolean isAllowed(Context ctx) {
        String on = Settings.Secure.getString(ctx.getContentResolver(),
                Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES);
        if (on == null) return false;
        ComponentName me = new ComponentName(ctx, DelayHelper.class);
        for (String s : on.split(":")) {
            if (me.equals(ComponentName.unflattenFromString(s))) return true;
        }
        return false;
    }

    /**
     * Has it note where the video is left in Stremio's player, and open OpenWithActivity again
     * once that closes if comeBack; null to stop watching. The start is where Stremio starts
     * playing, or -1 if only Stremio knows.
     * Stremio can't be opened in this app's own task for that, as other players are: its player
     * then has nothing to go back to and ignores the Back button.
     */
    static boolean watch(Context ctx, String path, boolean comeBack, long start) {
        return watch(ctx, path, comeBack, start, -1);
    }

    /** With jump, also has Stremio go to that time once it plays, if StremioSession may. */
    static boolean watch(Context ctx, String path, boolean comeBack, long start, long jump) {
        if (!isAllowed(ctx)) return false;
        ctx.startService(new Intent(ctx, DelayHelper.class).setAction(ACTION_WATCH)
                .putExtra("path", path).putExtra("come_back", comeBack).putExtra("start", start)
                .putExtra("jump", jump));
        return true;
    }

    /** Notes where a video is in another player, see PlayerWatch; without a path, stops that. */
    static void follow(Context ctx, String path, String pkg, long start, long openedAt) {
        if (!isAllowed(ctx)) {
            if (path == null) PlayerWatch.stopLocal();
            else PlayerWatch.startLocal(ctx, path, pkg, start, openedAt);
            return;
        }
        ctx.startService(new Intent(ctx, DelayHelper.class).setAction(ACTION_FOLLOW)
                .putExtra("path", path).putExtra("player", pkg).putExtra("start", start)
                .putExtra("opened_at", openedAt));
    }

    @Override
    public int onStartCommand(final Intent intent, int flags, int startId) {
        if (intent != null && ACTION_FOLLOW.equals(intent.getAction())) {
            worker.post(new Runnable() {
                @Override
                public void run() {
                    String path = intent.getStringExtra("path");
                    if (path == null) others.stop();
                    else others.start(path, intent.getStringExtra("player"),
                            intent.getLongExtra("start", 0), intent.getLongExtra("opened_at", 0));
                }
            });
        }
        if (intent != null && ACTION_WATCH.equals(intent.getAction())) {
            final String path = intent.getStringExtra("path");
            final boolean back = intent.getBooleanExtra("come_back", false);
            final long start = intent.getLongExtra("start", -1);
            final long jump = intent.getLongExtra("jump", -1);
            worker.post(new Runnable() {
                @Override
                public void run() {
                    worker.removeCallbacks(left);
                    stopWatching();
                    watching = path;
                    comeBack = back;
                    clock.reset(start);
                    listen(path != null);
                    if (path != null) follow(jump);
                    playerWindow = -1;
                    tries = 0;
                    worker.removeCallbacks(find);
                    if (path != null) worker.postDelayed(find, 1000);
                }
            });
        }
        if (intent != null && ACTION_TURN_OFF.equals(intent.getAction())) disableSelf();
        stopSelf(startId);
        return START_NOT_STICKY;
    }

    @Override
    public void onCreate() {
        super.onCreate();
        thread = new HandlerThread("delay-helper");
        thread.start();
        worker = new Handler(thread.getLooper());
        audio = getSystemService(AudioManager.class);
        others = new PlayerWatch(this, this, worker);
        worker.post(new Runnable() {
            @Override
            public void run() {
                if (watching == null) return; // else Android restarted it
                listen(true);
                follow(-1);
            }
        });
    }

    @Override
    public void onDestroy() {
        worker.post(uncover);
        worker.post(new Runnable() {
            @Override
            public void run() {
                listen(false);
                others.detach();
            }
        });
        thread.quitSafely();
        super.onDestroy();
    }

    /** Only now can it say which screens it wants to hear about. */
    @Override
    protected void onServiceConnected() {
        worker.post(new Runnable() {
            @Override
            public void run() {
                others.detach();
                others.attach();
            }
        });
    }

    @Override
    public void onInterrupt() {
    }

    // ------------------------------------------------------------------ Reading

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event.getPackageName() == null) return;
        if (!STREMIO.contentEquals(event.getPackageName())) {
            others.screenChanged(event.getPackageName());
            return;
        }
        worker.removeCallbacks(look);
        worker.post(look); // at once: Back may close the delay bar right after a change
    }

    private void checkPlayer() {
        if (watching == null) return;
        int open = playerIsOpen();
        if (open == 1) {
            if (worker.hasCallbacks(left)) uncover.run();
            worker.removeCallbacks(left);
            checkSound(audio.getActivePlaybackConfigurations());
        } else if (open == 0 && !wentOn() && !worker.hasCallbacks(left)) {
            // Looks again shortly, in case it is only going on to the next episode.
            if (comeBack) cover(true);
            worker.postDelayed(left, LEFT_MS);
        }
    }

    /**
     * At the end of an episode, or with Play Now, Stremio goes on to the page of the next one.
     * From then on it is left alone. Closing the player always leads to its home page, as it was
     * opened with a link.
     */
    private boolean wentOn() {
        if (!onDetails) return false;
        Log.i(TAG, "Stremio went on to the next episode");
        worker.removeCallbacks(left);
        stopWatching();
        closingUntil = 0;
        uncover.run();
        return true;
    }

    /** Whether the sound stopped a moment ago, as it does when the player is closed. */
    private boolean mayBeClosing() {
        return watching != null && SystemClock.elapsedRealtime() < closingUntil;
    }

    private final Runnable watchClosing = new Runnable() {
        @Override
        public void run() {
            checkPlayer();
            if (mayBeClosing()) worker.postDelayed(this, 15);
            else if (watching != null) worker.post(look); // it was only paused
        }
    };

    /**
     * Hides Stremio's menu, which would show for a moment before this app does. Making a window
     * takes that long too, so it is made, unseen, when the player may be closing.
     */
    private void cover(boolean show) {
        worker.removeCallbacks(uncover);
        worker.postDelayed(uncover, show ? 3000 : 2 * CLOSING_MS); // whatever happens
        WindowManager wm = getSystemService(WindowManager.class);
        if (cover != null) {
            WindowManager.LayoutParams p = (WindowManager.LayoutParams) cover.getLayoutParams();
            if (!show || p.alpha == 1) return;
            p.alpha = 1;
            wm.updateViewLayout(cover, p);
            return;
        }
        View v = new View(this);
        v.setBackgroundColor(getResources().getColor(R.color.bg));
        WindowManager.LayoutParams p = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS, PixelFormat.TRANSLUCENT);
        p.alpha = show ? 1 : 0;
        try {
            wm.addView(v, p);
            cover = v;
        } catch (RuntimeException e) {
            Log.w(TAG, "Couldn't cover Stremio's menu: " + e);
        }
    }

    // ------------------------------------------------------------------ Where it was left

    private void stopWatching() {
        if (watching == null) return;
        clock.setPlaying(false, SystemClock.elapsedRealtime());
        report();
        watching = null;
        listen(false);
        if (session != null) session.stop();
    }

    /** Android tells any app when sound starts and stops, which is when the video does. */
    private void listen(boolean on) {
        if (on == listening) return;
        listening = on;
        if (on) audio.registerAudioPlaybackCallback(sound, worker);
        else audio.unregisterAudioPlaybackCallback(sound);
    }

    /** Asks Stremio's player where it is. The clock is only needed without that. */
    private void follow(long jump) {
        if (!StremioSession.isAllowed(this)) return;
        if (session == null) {
            session = new StremioSession(this, StremioSession.access(this), worker,
                    new StremioSession.Listener() {
                        @Override
                        public void onTime(long position, long duration) {
                            if (watching == null) return;
                            long now = SystemClock.elapsedRealtime();
                            clock.seen(position, duration, now);
                            if (now - reported > SAVE_MS) report(); // in case the power goes
                        }

                        @Override
                        public void onOther() {
                            clock.lose();
                        }
                    });
        }
        session.follow(jump);
    }

    private void checkSound(List<AudioPlaybackConfiguration> all) {
        if (watching == null) return;
        boolean playing = false;
        for (AudioPlaybackConfiguration c : all) {
            playing |= c.getAudioAttributes().getUsage() == AudioAttributes.USAGE_MEDIA;
        }
        playing = playing && playerIsOpen() == 1; // not another app's music
        boolean paused = clock.setPlaying(playing, SystemClock.elapsedRealtime());
        if (!paused) return;
        report(); // the app may never be opened again after this
        if (!comeBack) return;
        closingUntil = SystemClock.elapsedRealtime() + CLOSING_MS;
        cover(false);
        worker.removeCallbacks(watchClosing);
        worker.post(watchClosing);
    }

    private void report() {
        long at = clock.at(SystemClock.elapsedRealtime());
        if (watching == null || at < 0) return;
        reported = SystemClock.elapsedRealtime();
        sendBroadcast(new Intent(this, DelayReceiver.class).setAction(DelayReceiver.ACTION_LEFT_AT)
                .putExtra("path", watching).putExtra("position", at)
                .putExtra("duration", clock.duration())
                .putExtra("when", SystemClock.elapsedRealtime()));
    }

    private boolean onDetails; // when playerIsOpen last gave 0

    /** 1 if the player is on screen, 0 if it was and Stremio now shows something else, or -1. */
    private int playerIsOpen() {
        int result = -1;
        onDetails = false;
        for (AccessibilityWindowInfo w : getWindows()) {
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null || root.getPackageName() == null
                    || !STREMIO.contentEquals(root.getPackageName())) continue;
            if (!shows(root, SCREEN_ID)) continue;
            if (!shows(root, MENU_ID)) {
                playerWindow = w.getId();
                return 1;
            }
            // A different window means Stremio was closed and opened again since.
            if (w.getId() == playerWindow) {
                result = 0;
                onDetails = shows(root, DETAILS_ID);
            }
        }
        return result;
    }

    /** The menu is still found behind the player, but isn't visible there. */
    private static boolean shows(AccessibilityNodeInfo root, String id) {
        for (AccessibilityNodeInfo n : root.findAccessibilityNodeInfosByViewId(id)) {
            if (n.isVisibleToUser()) return true;
        }
        return false;
    }

    private void lookAtScreen() {
        checkPlayer();
        if (mayBeClosing()) return; // reading it all takes too long now
        Long delay = null;
        for (AccessibilityWindowInfo w : getWindows()) {
            AccessibilityNodeInfo root = w.getRoot();
            if (root == null || root.getPackageName() == null
                    || !STREMIO.contentEquals(root.getPackageName())) continue;
            List<String> texts = new ArrayList<String>();
            collect(root, texts, new int[1]);
            readControls(texts);
            if (texts.contains("Delay")) fromSubtitles = "Subtitles".equals(texts.get(0));
            Long d = readDelay(texts);
            if (d == null && fromSubtitles) d = readBar(texts);
            if (d != null) delay = d;
        }
        if (delay == null || title == null) return;
        if ((title + "|" + delay).equals(savedFor)) return;
        pending = delay;
        worker.removeCallbacks(save);
        worker.postDelayed(save, 700); // wait until they stop changing it
    }

    private static void collect(AccessibilityNodeInfo n, List<String> out, int[] seen) {
        if (n == null || ++seen[0] > MAX_NODES) return;
        CharSequence t = n.getText();
        if (t != null && t.length() > 0) out.add(t.toString().trim());
        for (int i = 0; i < n.getChildCount(); i++) collect(n.getChild(i), out, seen);
    }

    /** The player's controls end in "13:22", "/", "02:21:39", after the title if it has one. */
    private void readControls(List<String> texts) {
        int slash = texts.indexOf("/");
        if (slash < 1 || slash + 1 >= texts.size()) return;
        double at = seconds(texts.get(slash - 1));
        double total = seconds(texts.get(slash + 1));
        if (at < 0 || total <= 0) return;
        String now = slash >= 2 ? texts.get(0) : null;
        if (now == null || !now.equals(title)) savedFor = null;
        title = now;
        playhead = at / total;
        if (watching == null) return;
        long clockNow = SystemClock.elapsedRealtime();
        clock.seen((long) at * 1000, (long) total * 1000, clockNow);
        if (clockNow - reported > 10_000) report();
    }

    /** From "1:02:03" or "02:03", or -1. */
    static double seconds(String s) {
        Matcher m = CLOCK.matcher(s);
        if (!m.matches()) return -1;
        int h = m.group(1) == null ? 0 : Integer.parseInt(m.group(1));
        return h * 3600 + Integer.parseInt(m.group(2)) * 60 + Integer.parseInt(m.group(3));
    }

    /** The number beside "Delay" in the Subtitles menu; the audio menu may have one too. */
    static Long readDelay(List<String> texts) {
        int at = texts.indexOf("Delay");
        if (at < 0 || at + 1 >= texts.size() || !"Subtitles".equals(texts.get(0))) return null;
        return parse(texts.get(at + 1));
    }

    /**
     * Choosing Delay replaces the menu with a small bar, "- 54.5s +", where it is changed. The
     * number is its only text, so only the menu before it tells subtitles from audio.
     */
    static Long readBar(List<String> texts) {
        return texts.size() == 1 ? parse(texts.get(0)) : null;
    }

    private static Long parse(String s) {
        Matcher m = DELAY.matcher(s);
        if (!m.matches()) return null;
        long ms = Math.round(Double.parseDouble(m.group(2).replace(',', '.')) * 1000);
        return m.group(1).isEmpty() || m.group(1).equals("+") ? ms : -ms;
    }

    // ------------------------------------------------------------------ Saving

    private void saveDelay() {
        if (pending == null || title == null) return;
        long ms = pending;
        String shown = title;
        try {
            StreamMatch.Video v = StreamMatch.pick(shown, playhead, openVideos());
            savedFor = shown + "|" + ms;
            if (v == null) {
                Log.i(TAG, "Not sure which video is playing, so the delay wasn't saved");
                return;
            }
            Long before = StremioDelays.get(this, v.name, v.size);
            if (before == null ? ms == 0 : before == ms) return;
            StremioDelays.put(this, v.name, v.size, ms);
            Log.i(TAG, "Saved delay " + ms + " ms for " + v.name);
            // The download may be finished already: let the main app update its subtitles.
            sendBroadcast(new Intent(this, DelayReceiver.class));
        } catch (Exception e) {
            Log.w(TAG, "Couldn't save the delay: " + e);
        }
    }

    private static List<StreamMatch.Video> openVideos() throws Exception {
        List<StreamMatch.Video> out = new ArrayList<StreamMatch.Video>();
        JSONObject root = StremioServer.fetchAllStats();
        for (Iterator<String> it = root.keys(); it.hasNext(); ) {
            JSONObject eng = root.optJSONObject(it.next());
            JSONArray files = eng == null ? null : eng.optJSONArray("files");
            JSONArray sel = eng == null ? null : eng.optJSONArray("selections");
            if (files == null || sel == null || sel.length() == 0) continue;
            double progress = 0;
            for (int i = 0; i < sel.length(); i++) {
                JSONObject s = sel.optJSONObject(i);
                if (s == null || s.optDouble("to", 0) <= 0) continue;
                progress = Math.max(progress, s.optDouble("readFrom", 0) / s.optDouble("to"));
            }
            for (int i = 0; i < files.length(); i++) {
                JSONObject f = files.optJSONObject(i);
                if (f == null || !SubtitleMatcher.isVideo(f.optString("name"))) continue;
                out.add(new StreamMatch.Video(f.optString("name"), f.optLong("length"), progress));
            }
        }
        return out;
    }
}
