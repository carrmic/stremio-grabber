package com.stremiograb;

import android.app.Activity;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.KeyEvent;
import android.view.View;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Home screen: Stream Grabber (downloader screen), Library, Stremio itself and Browse files, plus
 * a live status line for the active/paused downloads. Downloads keep running in the background. Pictures of
 * what is in the library are beside or behind the buttons, see HomePictures.
 */
public class HomeActivity extends Activity {
    private static final String KEY_ASKED = "auto_delay_asked";
    private static final String KEY_RESUME_ASKED = "stremio_resume_asked";
    private boolean settingUp; // a setup question is showing
    private int setupSteps;

    private static final int FOLDER_COLOR = 0xFFFFC857;

    private View btnStart, btnLibrary, btnThird, btnBrowse, btnOptions;
    /** Has the focus until a button is pressed, so that nothing is highlighted. */
    private View nothing;
    private Intent stremio; // null when it isn't installed
    private TextView statusText, statusMore;
    private final ImageView[] posters = new ImageView[HomePictures.POSTERS];
    /** What each picture shows now, so it is only set again when that changes. */
    private final Map<ImageView, String> shown = new HashMap<ImageView, String>();
    private final Map<String, String> titles = new HashMap<String, String>();
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            updateStatus();
            if (hasWindowFocus()) keepFocus();
            handler.postDelayed(this, 1000);
        }
    };

    private boolean isHomeButtonFocused() {
        View cf = getCurrentFocus();
        return cf == btnStart || cf == btnLibrary || cf == btnThird || cf == btnBrowse
                || cf == btnOptions;
    }

    private void keepFocus() {
        if (!isHomeButtonFocused() && getCurrentFocus() != nothing) nothing.requestFocus();
    }

    /**
     * The first press only highlights a button, whichever arrow it is, or OK. After that the
     * highlight stays where it is at the edges, rather than going back to nothing.
     */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int k = e.getKeyCode();
        if (e.getAction() == KeyEvent.ACTION_DOWN && !isHomeButtonFocused()
                && (k == KeyEvent.KEYCODE_DPAD_CENTER || k == KeyEvent.KEYCODE_ENTER
                || k == KeyEvent.KEYCODE_BUTTON_A || k == KeyEvent.KEYCODE_DPAD_UP
                || k == KeyEvent.KEYCODE_DPAD_DOWN || k == KeyEvent.KEYCODE_DPAD_LEFT
                || k == KeyEvent.KEYCODE_DPAD_RIGHT)) {
            btnStart.requestFocus();
            return true;
        }
        int direction = k == KeyEvent.KEYCODE_DPAD_UP ? View.FOCUS_UP
                : k == KeyEvent.KEYCODE_DPAD_DOWN ? View.FOCUS_DOWN
                : k == KeyEvent.KEYCODE_DPAD_LEFT ? View.FOCUS_LEFT
                : k == KeyEvent.KEYCODE_DPAD_RIGHT ? View.FOCUS_RIGHT : 0;
        if (e.getAction() == KeyEvent.ACTION_DOWN && direction != 0
                && getCurrentFocus().focusSearch(direction) == nothing) {
            return true;
        }
        return super.dispatchKeyEvent(e);
    }

    /** Opened again from the Shield's home screen while it was still here: starts afresh. */
    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        nothing.requestFocus();
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_home);
        showVersion(this);
        btnStart = findViewById(R.id.btn_start_grabber);
        btnLibrary = findViewById(R.id.btn_library);
        btnThird = findViewById(R.id.btn_third);
        btnBrowse = findViewById(R.id.btn_browse_files);
        nothing = findViewById(R.id.home_nothing);
        btnOptions = findViewById(R.id.btn_options);
        statusText = (TextView) findViewById(R.id.home_status);
        statusMore = (TextView) findViewById(R.id.home_status_more);
        int[] ids = {R.id.home_poster_1, R.id.home_poster_2, R.id.home_poster_3};
        for (int i = 0; i < posters.length; i++) {
            posters[i] = (ImageView) findViewById(ids[i]);
            posters[i].setClipToOutline(true);
        }

        btnStart.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(HomeActivity.this, MainActivity.class));
            }
        });
        btnOptions.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(HomeActivity.this, OptionsActivity.class));
            }
        });
        showNameOf(btnBrowse, R.id.home_browse_name);
        showNameOf(btnOptions, R.id.home_options_name);
        findViewById(R.id.home_third_icon).setClipToOutline(true);
        btnThird.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (stremio == null) {
                    openFiles(FolderPickerActivity.MODE_BROWSE);
                    return;
                }
                DelayHelper.watch(HomeActivity.this, null, false, -1); // stay there from now on
                try {
                    startActivity(stremio);
                } catch (Exception e) {
                    Popup.toast(HomeActivity.this, "Couldn't open Stremio", Toast.LENGTH_LONG)
                            .show();
                }
            }
        });
        btnBrowse.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openFiles(FolderPickerActivity.MODE_BROWSE);
            }
        });
        btnLibrary.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openFiles(FolderPickerActivity.MODE_LIBRARY);
            }
        });
        nothing.requestFocus();
    }

    private void showNameOf(View button, int nameId) {
        final View name = findViewById(nameId);
        button.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                name.setVisibility(hasFocus ? View.VISIBLE : View.INVISIBLE);
            }
        });
    }

    /** The third button opens Stremio. Without Stremio it is Browse Files, not a small button. */
    private void showThird() {
        PackageManager pm = getPackageManager();
        String pkg = OpenWithActivity.STREMIO_PKG;
        stremio = pm.getLeanbackLaunchIntentForPackage(pkg);
        if (stremio == null) stremio = pm.getLaunchIntentForPackage(pkg);
        boolean has = stremio != null;
        ImageView icon = (ImageView) findViewById(R.id.home_third_icon);
        icon.setBackgroundTintList(has ? null : ColorStateList.valueOf(FOLDER_COLOR));
        icon.setScaleType(has ? ImageView.ScaleType.FIT_CENTER : ImageView.ScaleType.CENTER);
        icon.setImageResource(R.drawable.ic_home_folder);
        if (has) {
            try {
                icon.setImageDrawable(pm.getApplicationIcon(pkg));
            } catch (PackageManager.NameNotFoundException ignored) {
            }
        }
        ((TextView) findViewById(R.id.home_third_name)).setText(
                has ? "Open Stremio" : "Browse Files");
        ((TextView) findViewById(R.id.home_third_status)).setText(
                has ? "Browse and play" : "Internal storage and USB drives");
        btnBrowse.setVisibility(has ? View.VISIBLE : View.GONE);
        int up = has ? R.id.btn_browse_files : R.id.btn_options;
        btnStart.setNextFocusUpId(up);
        for (View row : new View[]{btnStart, btnLibrary, btnThird}) row.setNextFocusRightId(up);
    }

    private void openFiles(String mode) {
        Intent i = new Intent(this, FolderPickerActivity.class);
        i.putExtra(FolderPickerActivity.EXTRA_MODE, mode);
        startActivity(i);
    }

    /**
     * The two things only the user can allow, in Android's settings: says why they are worth it,
     * one after the other, until each is switched on or turned down.
     */
    private void setUp() {
        if (settingUp) return;
        final SharedPreferences p = getSharedPreferences("options", MODE_PRIVATE);
        boolean helper = !p.getBoolean(KEY_ASKED, false) && DelayHelper.isWanted(this)
                && !DelayHelper.isAllowed(this);
        boolean resume = !p.getBoolean(KEY_RESUME_ASKED, false)
                && !StremioSession.isAllowed(this);
        if (helper) {
            setupSteps = resume ? 2 : 1;
            askFor(KEY_ASKED, SetupPopup.HELPER, 1, "Turn on the Stremio helper, so Grabber can "
                    + "bring you back here after a video and remember where you left off.");
        } else if (resume) {
            askFor(KEY_RESUME_ASKED, SetupPopup.RESUME, 2,
                    "Turn on Resume in Stremio, so videos start where you left off.");
        }
    }

    private void askFor(final String asked, int what, int step, String why) {
        settingUp = true;
        Runnable next = new Runnable() {
            @Override
            public void run() {
                answered(asked);
                setUp();
            }
        };
        SetupPopup.show(this, what, setupSteps == 2 ? "Recommended setup, step " + step + " of 2"
                : "Recommended setup", why, "Not now", next, next);
    }

    private void answered(String asked) {
        settingUp = false;
        getSharedPreferences("options", MODE_PRIVATE).edit().putBoolean(asked, true).apply();
    }

    /** Fills in the small version number next to the app's name. */
    static void showVersion(Activity a) {
        try {
            String v = a.getPackageManager().getPackageInfo(a.getPackageName(), 0).versionName;
            ((TextView) a.findViewById(R.id.app_version)).setText("v" + v);
        } catch (Exception ignored) {
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        DownloadService.kickQueue(this); // carry on with anything that was interrupted
        titles.clear();
        showThird();
        handler.removeCallbacks(ticker);
        handler.post(ticker);
        showPictures();
        Library.lookUpMissing(this, new Runnable() {
            @Override
            public void run() {
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!isDestroyed()) showPictures();
                    }
                });
            }
        });
        setUp();
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(ticker);
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) keepFocus();
    }

    private void showPictures() {
        final boolean art = Library.showsHomeArt(this);
        findViewById(R.id.home_art).setVisibility(art ? View.VISIBLE : View.GONE);
        findViewById(R.id.home_posters).setVisibility(art ? View.GONE : View.VISIBLE);
        new Thread(new Runnable() {
            @Override
            public void run() {
                final int count = Library.list(HomeActivity.this).size();
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        ((TextView) findViewById(R.id.home_library_status)).setText(count == 0
                                ? "Nothing saved yet" : count == 1 ? "1 video" : count + " videos");
                    }
                });
                int mode = HomePictures.mode(HomeActivity.this, art);
                ImageView[] views = !art ? posters
                        : new ImageView[]{(ImageView) findViewById(R.id.home_backdrop)};
                if (art && mode == HomePictures.NEWEST && count > 0) {
                    File last = Library.lastBackdrop(HomeActivity.this);
                    if (last != null) show(views[0], last, 0); // while a newer one downloads
                }
                List<File> files = HomePictures.get(HomeActivity.this, art, mode);
                for (int i = 0; i < views.length; i++) {
                    show(views[i], files.get(i), HomePictures.classic(art, i));
                }
            }
        }, "home-pictures").start();
    }

    /** Shows a picture, or the stand-in if there isn't one or it can't be read. */
    private void show(final ImageView view, File file, int standIn) {
        final String key = file == null ? "" + standIn : file.getPath() + file.lastModified();
        synchronized (shown) {
            if (key.equals(shown.get(view))) return;
        }
        Bitmap b = file == null ? null : BitmapFactory.decodeFile(file.getPath());
        if (b == null && standIn == 0) return;
        final Bitmap picture = b != null ? b
                : BitmapFactory.decodeResource(getResources(), standIn);
        runOnUiThread(new Runnable() {
            @Override
            public void run() {
                synchronized (shown) {
                    shown.put(view, key);
                }
                view.setImageBitmap(picture);
                view.setAlpha(0f);
                view.animate().alpha(1).setDuration(300);
            }
        });
    }

    /** A download's title as in the library, kept because this is asked for every second. */
    private String titleOf(File file) {
        String title = titles.get(file.getPath());
        if (title == null) {
            title = Library.loadingTitleOf(this, file);
            titles.put(file.getPath(), title);
        }
        return title;
    }

    private void setStatus(String text, String more, int color) {
        statusText.setText(text);
        statusText.setTextColor(getColor(color));
        statusMore.setText(more);
        statusMore.setTextColor(getColor(color));
        statusMore.setVisibility(more.isEmpty() ? View.GONE : View.VISIBLE);
    }

    private void updateStatus() {
        if (DownloadState.RUNNING.equals(DownloadState.state)) {
            String title = titleOf(new File(DownloadState.fileName));
            StringBuilder sb = new StringBuilder(progress(DownloadState.bytes,
                    DownloadState.total));
            if (!DownloadState.waitingForStremio) {
                sb.append("  •  ").append(DownloadService.fmtSize2((long) DownloadState.speed))
                        .append("/s");
                String eta = DownloadState.total <= 0 ? null : DownloadService.fmtEta(
                        DownloadState.total - DownloadState.bytes, DownloadState.speed);
                if (eta != null) sb.append("  •  ETA ").append(eta);
            }
            int waiting = queuedCount();
            if (waiting > 0) sb.append("  •  ").append(waiting).append(" queued");
            if (DownloadState.waitingForStremio) {
                setStatus("Waiting for Stremio. Open it to continue.",
                        sb + "  •  " + title, R.color.stream_mark);
            } else {
                setStatus("Downloading " + title, sb.toString(), R.color.good);
            }
            return;
        }

        // Not running: summarize the downloads list.
        DownloadStore.Item paused = null;
        DownloadStore.Item queued = null;
        DownloadStore.Item error = null;
        DownloadStore.Item done = null;
        int otherWaiting = 0;
        for (DownloadStore.Item it : DownloadStore.load(this)) {
            if (DownloadStore.STATUS_PAUSED.equals(it.status) && paused == null) paused = it;
            else if (DownloadStore.STATUS_QUEUED.equals(it.status)) {
                if (queued == null) queued = it;
            } else if (DownloadStore.STATUS_ERROR.equals(it.status) && error == null) error = it;
            else if (DownloadStore.STATUS_DONE.equals(it.status)) done = it;
            if (DownloadStore.STATUS_PAUSED.equals(it.status)
                    || DownloadStore.STATUS_QUEUED.equals(it.status)) {
                otherWaiting++;
            }
        }
        String extra = otherWaiting > 1 ? "  •  " + (otherWaiting - 1) + " more waiting" : "";
        if (paused != null) {
            setStatus("Paused: " + titleOf(paused.finalFile()),
                    progress(paused.savedBytes(), paused.size) + extra, R.color.stream_mark);
        } else if (error != null) {
            setStatus("Failed: " + titleOf(error.finalFile()), error.note, R.color.bad);
        } else if (queued != null) {
            setStatus("Starting " + titleOf(queued.finalFile()), "", R.color.good);
        } else if (done != null) {
            setStatus("Downloaded: " + titleOf(done.finalFile()), "", R.color.good);
        } else {
            setStatus("Saves what Stremio is playing", "", R.color.text_secondary);
        }
    }

    private int queuedCount() {
        int n = 0;
        for (DownloadStore.Item it : DownloadStore.load(this)) {
            if (DownloadStore.STATUS_QUEUED.equals(it.status)) n++;
        }
        return n;
    }

    /** "45% of 9.05 GB", or only what has arrived if the size isn't known. */
    private static String progress(long bytes, long total) {
        if (total <= 0) return DownloadService.fmtSize2(bytes);
        return String.format(Locale.US, "%d%% of %s", bytes * 100 / total,
                DownloadService.fmtSize2(total));
    }
}
