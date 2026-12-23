package com.stremiograb;

import android.accessibilityservice.AccessibilityService;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.HandlerThread;
import android.provider.Settings;
import android.util.Log;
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
 * Notes the subtitle delay the user sets in Stremio. Android starts it with the device and
 * wakes it only when something changes on Stremio's screen (see xml/delay_helper.xml). It has
 * its own small process, so it doesn't keep the rest of the app in memory.
 */
public class DelayHelper extends AccessibilityService {
    static final String ACTION_TURN_OFF = "com.stremiograb.HELPER_OFF";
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

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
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
    }

    @Override
    public void onDestroy() {
        thread.quitSafely();
        super.onDestroy();
    }

    @Override
    public void onInterrupt() {
    }

    // ------------------------------------------------------------------ Reading

    @Override
    public void onAccessibilityEvent(AccessibilityEvent event) {
        if (event.getPackageName() == null || !STREMIO.contentEquals(event.getPackageName())) return;
        worker.removeCallbacks(look);
        worker.post(look); // at once: Back may close the delay bar right after a change
    }

    private void lookAtScreen() {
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
    }

    private static double seconds(String s) {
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
