package com.stremiograb;

import android.app.Activity;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Looper;
import android.os.SystemClock;
import android.os.Handler;
import android.text.TextUtils;
import android.util.Base64;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.Deflater;

/**
 * Custom "Open with" chooser: always lists Stremio first (played in Stremio's own
 * internal ExoPlayer via its player deep link) followed by the apps registered for
 * the file's type, with the one used last first. With EXTRA_STRAIGHT a video opens in that one
 * right away, and this only shows when there is none or it can't be opened.
 */
public class OpenWithActivity extends Activity {
    public static final String EXTRA_FILE = "file";
    /** Set to open a video in the first player, normally the one used last, without asking. */
    static final String EXTRA_STRAIGHT = "straight";
    /** Set when opened from Stremio's own player, which is then where leaving a video goes. */
    static final String EXTRA_FROM_STREMIO = "from_stremio";
    /** Set by DelayHelper when the video opened in Stremio has been closed. */
    static final String EXTRA_LEFT_STREMIO = "left_stremio";
    /** Set by PlayerWatch to open the video in this player again, at EXTRA_REOPEN_AT. */
    static final String EXTRA_REOPEN = "reopen", EXTRA_REOPEN_AT = "reopen_at";
    static final String STREMIO_PKG = "com.stremio.one";
    private static final String KEY_HELPER_OFFERED = "helper_offered";
    private static final String KEY_RESUME_OFFERED = "stremio_resume_offered";
    private static final String VLC_PKG = "org.videolan.vlc";
    private static final String MX_PKG = "com.mxtech.videoplayer"; // ".ad" or ".pro" follows
    private static final int REQ_PLAY = 1;
    private static final int REQ_ENGINE = 2;
    private static final int ENGINE_START_MS = 45000;
    /** Where Stremio looks up what a video is. */
    private static final String CATALOGUE = "https://v3-cinemeta.strem.io/manifest.json";
    private static final String CONNECTING = "Connecting to the stream";
    private static final int LOST_AFTER = 8; // half seconds, roughly
    private static final int SLOW_AFTER_MS = 30000;
    private static final int SLOW_BYTES_PER_S = 150 * 1024;

    private File file;
    private String playingIn; // package of the player that was opened
    private long openedAt; // when, since the device started; not for Stremio
    private long openedFrom; // where in the video, in milliseconds
    private boolean covered; // the player has been on screen
    private boolean leftStremio, asking;
    private String reopen; // see EXTRA_REOPEN
    private long reopenAt;
    private long jump = -1; // where Stremio should start, if not where it wants to
    private LoadingPage page; // while a stream loads
    private boolean handedOver; // the player is about to cover the page
    private boolean straight; // the tiles are hidden, see EXTRA_STRAIGHT
    private GridView list;
    private final List<Item> items = new ArrayList<Item>();
    private ItemAdapter adapter;

    private static class Item {
        String label;
        Drawable icon;
        ResolveInfo resolveInfo; // null for Stremio
        boolean stremio;

        String pkg() {
            return stremio ? STREMIO_PKG : resolveInfo.activityInfo.packageName;
        }
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_open_with);

        String path = getIntent().getStringExtra(EXTRA_FILE);
        if (path == null) {
            finish();
            return;
        }
        file = new File(path);
        if (!file.isFile()) {
            Popup.toast(this, "File not found", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        if (savedInstanceState != null) {
            playingIn = savedInstanceState.getString("playing_in");
            openedAt = savedInstanceState.getLong("opened_at");
            openedFrom = savedInstanceState.getLong("opened_from");
            covered = playingIn != null;
        } else if (getIntent().getBooleanExtra(EXTRA_LEFT_STREMIO, false)) {
            playingIn = STREMIO_PKG; // this app was closed in the meantime
            covered = leftStremio = true;
        }

        TextView nameView = (TextView) findViewById(R.id.ow_file);
        nameView.setText(file.getName());
        list = (GridView) findViewById(R.id.ow_list);
        adapter = new ItemAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> parent, View view,
                                    int position, long id) {
                if (position < 0 || position >= items.size()) return;
                open(items.get(position));
            }
        });

        if (PlayersActivity.isFixed(this)) {
            ((TextView) findViewById(R.id.ow_hint)).setText("Pressing OK on a video opens it in the "
                    + "first of these players. Hold OK on it to get back here.");
        }

        buildItems();
        if (savedInstanceState == null) noteReopen(getIntent());
        if (savedInstanceState == null && playingIn == null && reopen == null
                && getIntent().getBooleanExtra(EXTRA_STRAIGHT, false)
                && SubtitleMatcher.isVideo(file.getName())
                && (PlayersActivity.isFixed(this)
                || playersUsed().contains(items.get(0).pkg()))) {
            straight = true;
            findViewById(android.R.id.content).setVisibility(View.INVISIBLE);
            open(items.get(0));
        }
    }

    private void open(Item it) {
        if (it.stremio) checkHelper();
        else chooseStart(it.resolveInfo);
    }

    /** Opening straight away didn't work out, so another player can be chosen after all. */
    private void showTiles() {
        if (!straight) return;
        straight = false;
        findViewById(android.R.id.content).setVisibility(View.VISIBLE);
        list.requestFocus();
        list.setSelection(0);
    }

    /** Backing out goes to the tiles, or to where the video was if those were skipped. */
    private final DialogInterface.OnCancelListener backOut = new DialogInterface.OnCancelListener() {
        @Override
        public void onCancel(DialogInterface d) {
            if (straight) finish();
        }
    };
    private final Runnable cancelled = new Runnable() {
        @Override
        public void run() {
            if (straight) finish();
        }
    };

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && list != null && getCurrentFocus() == null && items.size() > 0) {
            list.requestFocus();
            list.setSelection(0);
        }
    }

    private void buildItems() {
        items.clear();
        PackageManager pm = getPackageManager();

        // 1) Stremio first, until players have been used (see 3).
        Item stremio = new Item();
        stremio.label = "Stremio";
        stremio.stremio = true;
        try {
            stremio.icon = pm.getApplicationIcon(STREMIO_PKG);
        } catch (Exception e) {
            stremio.icon = getResources().getDrawable(android.R.drawable.ic_media_play);
        }
        items.add(stremio);

        // 2) Other apps registered for this file type.
        Uri uri = uriOf(file);
        String mime = LocalFileProvider.mimeTypeFor(file);
        Intent probe = new Intent(Intent.ACTION_VIEW);
        probe.setDataAndType(uri, mime);
        List<ResolveInfo> handlers;
        try {
            handlers = pm.queryIntentActivities(probe, PackageManager.MATCH_DEFAULT_ONLY);
        } catch (Exception e) {
            handlers = new ArrayList<ResolveInfo>();
        }
        Set<String> seenPackages = new HashSet<String>();
        seenPackages.add(getPackageName());
        seenPackages.add(STREMIO_PKG);
        for (ResolveInfo ri : handlers) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (pkg == null || isStandIn(pkg) || !seenPackages.add(pkg)) continue;
            Item it = new Item();
            CharSequence lbl = null;
            try {
                lbl = ri.loadLabel(pm);
            } catch (Exception ignored) {
            }
            it.label = lbl != null ? lbl.toString() : pkg;
            try {
                it.icon = ri.loadIcon(pm);
            } catch (Exception ignored) {
            }
            it.resolveInfo = ri;
            items.add(it);
        }
        // 3) The players used before come first, the latest highlighted, or those arranged in the
        // options if that order is chosen there; the rest stay as they are.
        // Those switched off in the options are left out, unless there is no other for this video.
        if (SubtitleMatcher.isVideo(file.getName())) {
            Set<String> hidden = PlayersActivity.hidden(this);
            List<Item> shown = new ArrayList<Item>();
            for (Item it : items) if (!hidden.contains(it.pkg())) shown.add(it);
            if (!shown.isEmpty()) items.retainAll(shown);
            final List<String> used = PlayersActivity.isFixed(this)
                    ? PlayersActivity.order(this) : playersUsed();
            Collections.sort(items, new Comparator<Item>() {
                @Override
                public int compare(Item a, Item b) {
                    return Integer.compare(rank(a), rank(b));
                }

                private int rank(Item it) {
                    int i = used.indexOf(it.pkg());
                    return i < 0 ? used.size() : i;
                }
            });
        }
        adapter.notifyDataSetChanged();
        if (items.size() > 0) {
            list.requestFocus();
            list.setSelection(0);
        }
    }

    /** Remembered separately, as one player may suit streams and another saved videos. */
    private String playersKey() {
        return Streams.is(file) ? "last_player_stream" : "last_player_file";
    }

    /** Packages, the latest first. Never empty: before any was used, it has an empty name. */
    private List<String> playersUsed() {
        return new ArrayList<String>(Arrays.asList(getSharedPreferences("options", MODE_PRIVATE)
                .getString(playersKey(), "").split(",")));
    }

    /** Once a video has gone to a player, so not when the user backed out before that. */
    private void notePlayer(String pkg) {
        if (!SubtitleMatcher.isVideo(file.getName())) return;
        List<String> used = playersUsed();
        used.remove(pkg);
        used.remove("");
        used.add(0, pkg);
        getSharedPreferences("options", MODE_PRIVATE).edit()
                .putString(playersKey(), TextUtils.join(",", used)).apply();
    }

    /** Android TV has a "None" app that does nothing, for kinds of file no app can open. */
    static boolean isStandIn(String pkg) {
        return pkg.endsWith(".frameworkpackagestubs");
    }

    /** The address players open: a saved video's own, or the one Stremio streams it at. */
    private static Uri uriOf(File f) {
        try {
            if (Streams.is(f)) return Uri.parse(Streams.urlOf(Streams.read(f)));
        } catch (IOException ignored) {
        }
        return LocalFileProvider.uriFor(f);
    }

    /** Coming back from Stremio needs the helper: says so, once, when it isn't allowed yet. */
    private void checkHelper() {
        final SharedPreferences p = getSharedPreferences("options", MODE_PRIVATE);
        if (fromStremio() || returnMode(STREMIO_PKG) == ReturnActivity.OFF
                || DelayHelper.isAllowed(this) || !DelayHelper.isWanted(this)
                || p.getBoolean(KEY_HELPER_OFFERED, false)) {
            startInStremio();
            return;
        }
        Runnable play = new Runnable() {
            @Override
            public void run() {
                startInStremio();
            }
        };
        SetupPopup.show(this, SetupPopup.HELPER, "Come back to Grabber afterwards?",
                "That needs the Stremio helper, which is off.", "Play anyway", play,
                playAnyway(KEY_HELPER_OFFERED, play), cancelled);
    }

    private Runnable playAnyway(final String offered, final Runnable play) {
        return new Runnable() {
            @Override
            public void run() {
                getSharedPreferences("options", MODE_PRIVATE).edit().putBoolean(offered, true)
                        .apply();
                play.run();
            }
        };
    }

    /**
     * The part of the link that says which movie or episode a stream is, if that is known.
     * Stremio then shows its artwork while loading, and remembers where the video was left.
     * Saved files go without: they open at once, and Stremio would keep an address in Continue
     * Watching that only works while Grabber shares the file.
     * Stremio also finds the subtitles for it then, so it gets none from Grabber: with those it
     * can't be told the episode, and has no Play Now or saved time for it.
     */
    private String identity() throws IOException {
        String id = Streams.is(file) ? Library.idOf(this, file) : "";
        if (id.isEmpty()) return "";
        VideoTitle v = Library.parse(this, file);
        String video = v.isEpisode() ? id + ":" + v.season + ":" + v.episode : id;
        // The first address is the add-on the stream came from, which isn't known. An episode needs
        // one, as Stremio otherwise resumes it where another episode was left.
        String catalogue = URLEncoder.encode(CATALOGUE, "UTF-8");
        return "/" + (v.isEpisode() ? catalogue : "null") + "/" + catalogue + "/"
                + (v.isEpisode() ? "series/" : "movie/") + id + "/"
                + URLEncoder.encode(video, "UTF-8");
    }

    /**
     * Asks where to start, as for other players. That needs the user's permission in Android's
     * settings: explains it, unless they went on without before.
     */
    private void startInStremio() {
        jump = -1;
        long left = SubtitleMatcher.isVideo(file.getName()) && !fromStremio()
                ? PlayPositions.get(this, file) : 0;
        if (left <= 0) {
            // Stremio may still remember a place itself.
            if (PlayPositions.wasCleared(this, file) && StremioSession.isAllowed(this)) jump = 0;
            openInStremio();
            return;
        }
        if (StremioSession.isAllowed(this)) {
            askStart(left, new Start() {
                @Override
                public void at(long ms) {
                    jump = ms;
                    openInStremio();
                }
            });
            return;
        }
        final SharedPreferences p = getSharedPreferences("options", MODE_PRIVATE);
        if (p.getBoolean(KEY_RESUME_OFFERED, false)) {
            openInStremio();
            return;
        }
        SetupPopup.show(this, SetupPopup.RESUME, "Resume in Stremio?",
                "You left off at " + PlayPositions.clock(left) + ". To start there, allow it once.",
                "Play anyway", new Runnable() {
                    @Override
                    public void run() {
                        startInStremio();
                    }
                }, playAnyway(KEY_RESUME_OFFERED, new Runnable() {
                    @Override
                    public void run() {
                        openInStremio();
                    }
                }), cancelled);
    }

    private void openInStremio() {
        boolean black = false; // Stremio would show nothing while loading
        try {
            black = Streams.is(file) && identity().isEmpty();
        } catch (IOException ignored) {
        }
        if (!black) {
            startStremio();
            return;
        }
        connect("Stremio", true, new Runnable() {
            @Override
            public void run() {
                handedOver = startStremio();
            }
        });
    }

    private boolean startStremio() {
        try {

            // Stremio's internal player deep link: stremio:///player/<token> where token is
            // base64( zlib( stream JSON ) ) (same encoding stremio-core produces).
            JSONObject stream = new JSONObject();
            JSONArray subs = identity().isEmpty() ? subtitlesJson() : new JSONArray();
            if (Streams.is(file)) {
                // Stremio streams it itself, starting its engine if needed.
                StremioServer.StreamInfo si = Streams.read(file);
                Streams.readQuality(this, file);
                stream.put("infoHash", si.infoHash);
                stream.put("fileIdx", si.fileIdx);
                stream.put("sources", new JSONArray(si.sources));
                stream.put("behaviorHints", new JSONObject().put("filename", si.fileName)
                        .put("videoSize", si.length));
                if (subs.length() > 0) LocalStreamService.start(this, file);
            } else {
                stream.put("url", LocalStreamServer.publish(file));
                LocalStreamService.start(this, file);
            }
            if (subs.length() > 0) stream.put("subtitles", subs);
            String token = Base64.encodeToString(zlibCompress(stream.toString().getBytes("UTF-8")),
                    Base64.NO_WRAP);
            String encoded = URLEncoder.encode(token, "UTF-8").replace("+", "%20");
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("stremio:///player/" + encoded
                    + identity()));
            i.setPackage(STREMIO_PKG);
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            // A stream's link is always the same. If it is what started Stremio, Android would only
            // bring Stremio to the front as it was, so this makes it a different request.
            if (Build.VERSION.SDK_INT >= 29) i.setIdentifier(Long.toString(System.nanoTime()));
            else i.addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
            boolean back = !fromStremio() && returnMode(STREMIO_PKG) != ReturnActivity.OFF;
            // Told which video a stream is, Stremio starts it where it was last left there.
            boolean video = SubtitleMatcher.isVideo(file.getName()) && !fromStremio();
            DelayHelper.follow(this, null, null, 0, 0);
            boolean watched = DelayHelper.watch(this, video ? file.getPath() : null, back,
                    identity().isEmpty() ? 0 : -1, jump) && back;
            startActivity(i);
            if (jump >= 0 && !DelayHelper.isAllowed(this)) {
                // Without the helper, this app has to do it itself.
                new StremioSession(getApplicationContext(), StremioSession.access(this),
                        new Handler(Looper.getMainLooper()), new StremioSession.Listener() {
                            @Override
                            public void onTime(long position, long duration) {
                            }

                            @Override
                            public void onOther() {
                            }
                        }).follow(jump);
            }
            Library.noteViewed(this, file);
            notePlayer(STREMIO_PKG);
            if (watched) playingIn = STREMIO_PKG; // the helper opens this screen again
            else finish();
            return true;
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            Popup.toast(this, "Could not open in Stremio: " + msg, Toast.LENGTH_LONG).show();
            showTiles();
            return false;
        }
    }

    /** The video's subtitle files on disk, in Stremio's stream "subtitles" format. */
    private JSONArray subtitlesJson() throws Exception {
        JSONArray out = new JSONArray();
        List<File> sidecars = SubtitleMatcher.findSidecars(file);
        Set<String> ids = new HashSet<String>();
        for (int i = 0; i < sidecars.size() && i < 40; i++) {
            File sub = sidecars.get(i);
            String name = sub.getName();
            String ext = name.substring(name.lastIndexOf('.')).toLowerCase(Locale.US);
            String lang = SubtitleMatcher.languageOf(name, file.getName());
            if (lang == null) lang = Locale.getDefault().getISO3Language();
            // Stremio lists subtitles by id, and drops any that repeat one.
            String id = SubtitleMatcher.shortLabel(name, file.getName());
            if (!ids.add(id)) {
                id = id + " " + (i + 1);
                ids.add(id);
            }
            JSONObject o = new JSONObject();
            o.put("id", id);
            o.put("lang", lang);
            // Stremio guesses the format from text anywhere in the URL, so keep the real
            // file name (which could contain ".ass", as in "Some.Assembly") out of it.
            o.put("url", LocalStreamServer.publish(sub, "subtitle" + ext));
            out.put(o);
        }
        return out;
    }

    private static byte[] zlibCompress(byte[] data) throws IOException {
        Deflater def = new Deflater();
        def.setInput(data);
        def.finish();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[512];
        while (!def.finished()) {
            int n = def.deflate(buf);
            if (n <= 0) break;
            out.write(buf, 0, n);
        }
        def.end();
        return out.toByteArray();
    }

    /** Asks where to start if the video was left partway. */
    private void chooseStart(final ResolveInfo ri) {
        long left = SubtitleMatcher.isVideo(file.getName())
                ? PlayPositions.get(this, file) : 0;
        if (left <= 0) {
            openIn(ri, 0);
            return;
        }
        askStart(left, new Start() {
            @Override
            public void at(long ms) {
                openIn(ri, ms);
            }
        });
    }

    private interface Start {
        void at(long ms);
    }

    private void askStart(final long left, final Start start) {
        new Popup(this)
                .setTitle(file.getName())
                .setItems(new String[]{"Resume from " + PlayPositions.clock(left), "Start over"},
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int which) {
                                start.at(which == 0 ? left : 0);
                            }
                        })
                .setOnCancelListener(backOut)
                .show();
    }

    private void openIn(final ResolveInfo ri, final long startMs) {
        if (!Streams.is(file)) {
            openExternal(ri, startMs);
            return;
        }
        connect(ri.loadLabel(getPackageManager()), false, new Runnable() {
            @Override
            public void run() {
                handedOver = openExternal(ri, startMs);
            }
        });
    }

    /**
     * Other players can't use a torrent, so Stremio's engine turns it into a plain address for
     * them. It usually keeps running after Stremio is closed. If it isn't, only opening Stremio
     * starts it, so that is done just until the engine answers. The player is opened once some of
     * the video has arrived, so that there is something to see here until then.
     */
    private void connect(final CharSequence player, final boolean startsEngine,
                         final Runnable open) {
        final boolean[] cancelled = {false};
        final long[] waitingSince = {0};
        final LoadingPage busy = new LoadingPage(this, Library.loadingTitleOf(this, file),
                Library.showsLoadingPoster(this) ? Library.posterOf(this, file) : null);
        page = busy;
        busy.show(CONNECTING, "");
        busy.onKeepWaiting(new Runnable() {
            @Override
            public void run() {
                waitingSince[0] = System.currentTimeMillis();
                busy.show(CONNECTING, "");
            }
        });
        busy.setOnCancelListener(new DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(DialogInterface d) {
                cancelled[0] = true;
                backOut.onCancel(d);
            }
        });
        busy.show();
        new Thread(new Runnable() {
            @Override
            public void run() {
                String problem = null;
                boolean up = Streams.engineIsUp();
                if (!up && !startsEngine) {
                    showStremio(true);
                    long end = System.currentTimeMillis() + ENGINE_START_MS;
                    while (!up && !cancelled[0] && System.currentTimeMillis() < end) {
                        try {
                            Thread.sleep(500);
                        } catch (InterruptedException e) {
                            break;
                        }
                        up = Streams.engineIsUp();
                    }
                    showStremio(false);
                    if (!up) problem = "Stremio's engine didn't start. Open Stremio, then try again.";
                }
                if (up && !cancelled[0]) {
                    try {
                        StremioServer.StreamInfo si = Streams.read(file);
                        Streams.Opening opening = new Streams.Opening(si);
                        new Thread(opening, "stream-opening").start();
                        waitingSince[0] = System.currentTimeMillis();
                        int missing = 0;
                        while (!opening.done && !cancelled[0] && !isDestroyed()) {
                            long[] people = Streams.progress(si);
                            missing = people == null ? missing + 1 : 0;
                            if (missing == LOST_AFTER) {
                                // The engine drops streams it takes for idle, and never answers.
                                missing = 0;
                                opening.cancel();
                                opening = new Streams.Opening(si);
                                new Thread(opening, "stream-opening").start();
                            }
                            showProgress(busy, people, people == null ? 0 : opening.part(people[2]),
                                    System.currentTimeMillis() - waitingSince[0] > SLOW_AFTER_MS);
                            for (int i = 0; i < 5 && !opening.done && !cancelled[0]; i++) {
                                Thread.sleep(100);
                            }
                        }
                        if (!opening.done) opening.cancel();
                        else if (opening.problem != null) throw opening.problem;
                    } catch (IOException | InterruptedException e) {
                        problem = "Check that the Shield is online, then try again.";
                    }
                }
                final String failed = problem;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (cancelled[0] || isFinishing() || isDestroyed()) return;
                        if (failed != null) {
                            busy.fail("Couldn't open this stream", failed);
                            return;
                        }
                        // Stays up until the player covers it, see onStop.
                        busy.show("Starting " + player, "");
                        busy.fillUp();
                        getWindow().getDecorView().postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                if (cancelled[0] || isFinishing() || isDestroyed()) return;
                                open.run();
                                if (!handedOver) busy.dismiss();
                            }
                        }, FillingTitle.FINISH_MS + 50);
                    }
                });
            }
        }, "stream-connect").start();
    }

    /** Says how the stream is coming along: people is who shares it and the speed, or null. */
    private void showProgress(final LoadingPage busy, final long[] people, final float part,
                              final boolean tooLong) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (!busy.isShowing()) return;
                busy.fillTo(part);
                long n = people == null ? 0 : people[0];
                long speed = people == null ? 0 : people[1];
                String rate = DownloadService.fmtSize(speed) + "/s";
                // A fast stream is only collecting its first piece, which can be large.
                if (speed >= SLOW_BYTES_PER_S || (!busy.isAsking() && !tooLong)) {
                    busy.show(CONNECTING, n == 0 ? "Looking for people sharing it"
                            : (n == 1 ? "1 person" : n + " people") + " sharing  •  " + rate);
                } else if (n == 0) {
                    busy.warn("Nobody seems to be sharing this right now", "Still trying");
                } else {
                    busy.warn((n == 1 ? "Only 1 person is" : n < 10 ? "Only " + n + " people are"
                            : n + " people are") + " sharing this, " + (n < 10 ? "and" : "but")
                            + " it's very slow", rate + "  •  Still trying");
                }
            }
        });
    }

    private void closePage() {
        if (page != null) page.dismiss();
        page = null;
        handedOver = false;
    }

    @Override
    protected void onDestroy() {
        closePage();
        super.onDestroy();
    }

    /** Opens Stremio on top of this screen, or closes it again. */
    private void showStremio(final boolean show) {
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (isFinishing() || isDestroyed()) return;
                if (!show) {
                    finishActivity(REQ_ENGINE);
                    return;
                }
                Intent i = getPackageManager().getLeanbackLaunchIntentForPackage(STREMIO_PKG);
                if (i == null) return;
                // In this app's own task, so this app may come back to the front by itself.
                i.setFlags(0);
                startActivityForResult(i, REQ_ENGINE);
            }
        });
    }

    /** The player has closed: note where it was, and go back to where the video was opened. */
    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PLAY) return;
        closePage();
        if (file != null) {
            Streams.noteUsed(file);
            PlayPositions.noteResult(getApplicationContext(), file, data, openedFrom,
                    openedAt == 0 ? 0 : SystemClock.elapsedRealtime() - openedAt);
        }
        if (data != null) {
            DelayHelper.follow(this, null, null, 0, 0); // it said where it was
            leave();
            return;
        }
        // Closed by Android or by itself. It may be about to be opened again.
        list.post(new Runnable() {
            @Override
            public void run() {
                if (reopen == null && !isFinishing() && !isDestroyed()) leave();
            }
        });
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        if (intent.getBooleanExtra(EXTRA_LEFT_STREMIO, false)) {
            leftStremio = true;
        }
        noteReopen(intent);
    }

    private void noteReopen(Intent intent) {
        if (!intent.hasExtra(EXTRA_REOPEN)) return;
        reopen = intent.getStringExtra(EXTRA_REOPEN);
        reopenAt = intent.getLongExtra(EXTRA_REOPEN_AT, 0);
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (reopen != null) {
            list.post(new Runnable() { // after the result of the one that was closed
                @Override
                public void run() {
                    String pkg = reopen;
                    reopen = null;
                    for (Item it : items) {
                        if (it.stremio || !it.pkg().equals(pkg)) continue;
                        openIn(it.resolveInfo, reopenAt);
                        return;
                    }
                }
            });
            return;
        }
        if (!covered || !STREMIO_PKG.equals(playingIn)) return;
        if (leftStremio) {
            leftStremio = false;
            Streams.noteUsed(file);
            leave();
            overridePendingTransition(0, 0); // DelayHelper has the screen covered
        } else if (!asking) {
            // The user came back here without closing the video: from now on Stremio is theirs.
            DelayHelper.watch(this, null, false, -1);
            finish();
        }
    }

    /** The player has closed: go where the options say. */
    private void leave() {
        int mode = covered && playingIn != null && !fromStremio()
                ? returnMode(playingIn) : ReturnActivity.ON;
        if (mode == ReturnActivity.ASK) {
            askWhereTo(playingIn);
            return;
        }
        if (mode == ReturnActivity.OFF) startActivity(homeScreen());
        backToGrabber(mode);
    }

    private void backToGrabber(int mode) {
        if (mode != ReturnActivity.OFF && isTaskRoot()) {
            startActivity(new Intent(this, HomeActivity.class));
        }
        finish();
    }

    private void askWhereTo(String pkg) {
        asking = true;
        findViewById(android.R.id.content).setVisibility(View.INVISIBLE); // the list of apps
        PackageManager pm = getPackageManager();
        Intent i = pm.getLeanbackLaunchIntentForPackage(pkg);
        if (i == null) i = pm.getLaunchIntentForPackage(pkg);
        String name = "Home screen"; // for a player that can't be opened on its own
        if (i == null) {
            i = homeScreen();
        } else {
            try {
                name = String.valueOf(pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)));
            } catch (PackageManager.NameNotFoundException e) {
                name = pkg;
            }
        }
        final Intent player = i;
        final boolean[] toPlayer = {false};
        new Popup(this)
                .setTitle("Return to:")
                .setItems(new String[]{getString(R.string.app_name), name},
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface d, int which) {
                                toPlayer[0] = which == 1;
                            }
                        })
                .show()
                .setOnDismissListener(new DialogInterface.OnDismissListener() {
                    @Override
                    public void onDismiss(DialogInterface d) {
                        if (toPlayer[0]) {
                            startActivity(player.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                        }
                        backToGrabber(toPlayer[0] ? ReturnActivity.OFF : ReturnActivity.ON);
                    }
                });
    }

    private static Intent homeScreen() {
        return new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    /** Android may drop this screen from memory during a long video, and make it again after. */
    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putString("playing_in", playingIn);
        out.putLong("opened_at", openedAt);
        out.putLong("opened_from", openedFrom);
    }

    @Override
    protected void onStop() {
        super.onStop();
        if (playingIn != null) covered = true;
        if (handedOver) closePage();
    }

    private boolean fromStremio() {
        return getIntent().getBooleanExtra(EXTRA_FROM_STREMIO, false);
    }

    /** What leaving this player should do. Only videos have the option. */
    private int returnMode(String pkg) {
        return SubtitleMatcher.isVideo(file.getName())
                ? ReturnActivity.mode(this, pkg, Streams.is(file)) : ReturnActivity.ON;
    }

    /** Returns whether it could be opened. */
    private boolean openExternal(ResolveInfo ri, long startMs) {
        if (Streams.is(file)) Streams.readQuality(this, file);
        try {
            Uri uri = uriOf(file);
            String mime = LocalFileProvider.mimeTypeFor(file);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, mime);
            if (!Streams.is(file)) {
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                i.setClipData(ClipData.newRawUri("", uri));
                grantUriPermission(ri.activityInfo.packageName, uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
            i.setComponent(new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name));
            if (SubtitleMatcher.isVideo(file.getName())) {
                addSubtitles(i, ri.activityInfo.packageName);
                PlayPositions.addTo(i, startMs);
                // MX Player would go on to the next file in the folder without this.
                i.putExtra("video_list", new Uri[]{uri});
                // Up and Down then go to the video before or after it instead of changing the
                // volume. There is none, so they do nothing.
                i.putExtra("keys.dpad_up_down", 1);
            }
            // Whatever Stremio still has open no longer counts.
            DelayHelper.watch(this, null, false, -1);
            // For the result, so the player can say where it was. That needs it in our own task.
            openedAt = SystemClock.elapsedRealtime();
            startActivityForResult(i, REQ_PLAY);
            playingIn = ri.activityInfo.packageName;
            openedFrom = startMs;
            if (SubtitleMatcher.isVideo(file.getName())) {
                DelayHelper.follow(this, file.getPath(), playingIn, startMs, openedAt);
            }
            notePlayer(playingIn);
            Library.noteViewed(this, file);
            return true;
        } catch (Exception e) {
            Popup.toast(this, "Could not open with that app", Toast.LENGTH_SHORT).show();
            showTiles();
            return false;
        }
    }

    /**
     * Players get the video alone, so they can't look for subtitles beside it. Android has no
     * standard way to pass them: VLC has its own, and MX Player's is shared by Just Player, mpv
     * and others. Players that know neither ignore this.
     */
    private void addSubtitles(Intent i, String pkg) {
        List<File> files = SubtitleMatcher.findSidecars(file);
        if (files.isEmpty()) return;
        if (VLC_PKG.equals(pkg)) {
            File first = files.get(0);
            try {
                if (Streams.is(file)) first = Streams.shareSubtitle(this, first, 0);
                i.putExtra("subtitles_location", first.getPath());
            } catch (IOException ignored) {
                // Better to play without them than not at all.
            }
            return;
        }
        int n = Math.min(files.size(), 40);
        Uri[] uris = new Uri[n];
        String[] names = new String[n];
        for (int k = 0; k < n; k++) {
            uris[k] = LocalFileProvider.uriFor(files.get(k));
            if (pkg.startsWith(MX_PKG)) {
                // It leaves these out without a word, and only takes a plain path as well.
                try {
                    uris[k] = Uri.fromFile(Streams.is(file)
                            ? Streams.shareSubtitle(this, files.get(k), k) : files.get(k));
                } catch (IOException ignored) {
                    // Better to play without them than not at all.
                }
            }
            names[k] = SubtitleMatcher.shortLabel(files.get(k).getName(), file.getName());
            if ("content".equals(uris[k].getScheme())) {
                grantUriPermission(pkg, uris[k], Intent.FLAG_GRANT_READ_URI_PERMISSION);
            }
        }
        i.putExtra("subs", uris);
        i.putExtra("subs.name", names);
        i.putExtra("subs.enable", new Uri[]{uris[0]}); // the one to show from the start
    }

    private class ItemAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return items.size();
        }

        @Override
        public Object getItem(int position) {
            return items.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            if (convertView == null) {
                convertView = LayoutInflater.from(OpenWithActivity.this)
                        .inflate(R.layout.item_player, parent, false);
            }
            Item it = items.get(position);
            ImageView icon = (ImageView) convertView.findViewById(R.id.ow_icon);
            TextView name = (TextView) convertView.findViewById(R.id.ow_name);
            if (it.icon != null) icon.setImageDrawable(it.icon);
            else icon.setImageResource(android.R.drawable.ic_media_play);
            name.setText(it.label);
            return convertView;
        }
    }
}
