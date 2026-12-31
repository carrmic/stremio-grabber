package com.stremiograb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * Opened by choosing External in Stremio's Player menu: Stremio asks Android to open the
 * address its engine serves the video at, and this app is one of those that can.
 */
public class ExternalActivity extends Activity {
    private static final int REQ_TITLE = 1;
    /** How long to wait for the catalogue before saving without asking which movie it is. */
    private static final long PATIENCE_MS = 6000;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean checked, unsure; // whether to ask which movie or show it is, once checked
    private Runnable next; // what was chosen, once that is answered
    private boolean working;
    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        final Uri uri = getIntent().getData();
        final List<String> path = uri == null ? null : uri.getPathSegments();
        if (path == null || path.isEmpty() || !path.get(0).matches("[0-9a-fA-F]{40}")) {
            problem("Grabber can only save or keep torrent streams, and this isn't one.");
            return;
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                StremioServer.StreamInfo found = null;
                StremioTitles.Note shown = StremioTitles.showing(ExternalActivity.this);
                try {
                    found = StremioServer.find(path.get(0).toLowerCase(java.util.Locale.US),
                            path.size() > 1 ? path.get(1) : "");
                    if (found != null && found.guessed) shown = null;
                } catch (Exception ignored) {
                }
                final StremioServer.StreamInfo si = found;
                final StremioTitles.Note title = shown;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        if (si == null) {
                            problem("Stremio hasn't found this video's details yet. Let it start "
                                    + "playing, then try again.");
                        } else {
                            choose(si, title);
                        }
                    }
                });
                if (si == null) return;
                // While the menu is being read, so there is rarely anything to wait for.
                final boolean ask = PickTitleActivity.isUnsure(ExternalActivity.this, si, title);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        checked = true;
                        unsure = ask;
                        if (next != null) askTitle(si, title);
                    }
                });
            }
        }, "external").start();
    }

    private void problem(String text) {
        show(new Popup(this).setTitle("Stremio Grabber").setMessage(text)
                .setPositiveButton("Close", null));
    }

    private void choose(final StremioServer.StreamInfo si, final StremioTitles.Note title) {
        show(new Popup(this)
                .setTitle(si.fileName)
                .setItems(new String[]{"Download Video File", "Add Stream to Library",
                        "Play in another app…"}, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        if (which < 2) StremioTitles.keep(ExternalActivity.this, si, title);
                        if (which == 0) {
                            whenTitled(si, title, new Runnable() {
                                @Override
                                public void run() {
                                    open(si, MainActivity.class, MainActivity.EXTRA_STREAM);
                                }
                            });
                        } else if (which == 1) {
                            addToLibrary(ExternalActivity.this, si);
                            whenTitled(si, title, new Runnable() {
                                @Override
                                public void run() {
                                }
                            });
                        } else {
                            open(si, OpenWithActivity.class, OpenWithActivity.EXTRA_FILE);
                        }
                    }
                })
                .setNegativeButton("Close", null));
    }

    /** Asks which movie or show it is, if that isn't clear, then goes on and closes this. */
    private void whenTitled(StremioServer.StreamInfo si, StremioTitles.Note title, Runnable then) {
        next = then;
        working = true;
        if (checked) {
            askTitle(si, title);
            return;
        }
        waiting = Popup.busy(this, "Checking the title…");
        waiting.setCancelable(false);
        handler.postDelayed(giveUp, PATIENCE_MS);
    }

    private AlertDialog waiting;
    private final Runnable giveUp = new Runnable() {
        @Override
        public void run() {
            goOn();
        }
    };

    private void askTitle(StremioServer.StreamInfo si, StremioTitles.Note title) {
        handler.removeCallbacks(giveUp);
        if (isFinishing() || isDestroyed()) return;
        if (waiting != null) waiting.dismiss();
        waiting = null;
        if (unsure) startActivityForResult(PickTitleActivity.forNew(this, si, title), REQ_TITLE);
        else goOn();
    }

    private void goOn() {
        if (waiting != null) waiting.dismiss();
        waiting = null;
        Runnable then = next;
        next = null;
        if (then != null) then.run();
        finish();
    }

    /** Picked or skipped, it is saved either way. */
    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQ_TITLE && next != null) goOn();
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(giveUp);
        if (waiting != null) waiting.dismiss();
        super.onDestroy();
    }

    /** Whatever is chosen, closing the menu goes back to Stremio. */
    private void show(AlertDialog.Builder b) {
        b.show().setOnDismissListener(new DialogInterface.OnDismissListener() {
            @Override
            public void onDismiss(DialogInterface d) {
                if (!working) finish();
            }
        });
    }

    private void open(StremioServer.StreamInfo si, Class<?> screen, String extra) {
        try {
            File f = Streams.temporary(this, si);
            // Stremio says how far it had got, so another player can carry on from there.
            Bundle b = getIntent().getExtras();
            Object at = b == null ? null : b.get("position");
            if (at instanceof Number) {
                PlayPositions.put(this, f, ((Number) at).longValue(), 0);
            }
            startActivity(new Intent(this, screen).putExtra(extra, f.getPath())
                    .putExtra(OpenWithActivity.EXTRA_FROM_STREMIO, true));
        } catch (IOException e) {
            Popup.toast(this, e.getMessage(), Toast.LENGTH_LONG).show();
        }
    }

    static void addToLibrary(Activity a, StremioServer.StreamInfo si) {
        String done;
        if (Streams.isInLibrary(a, si)) {
            done = "This stream is already in your Library";
        } else {
            try {
                Streams.addToLibrary(a, si);
                done = "Stream added to your Library";
            } catch (IOException e) {
                done = e.getMessage();
            }
        }
        Popup.toast(a, done, Toast.LENGTH_LONG).show();
    }

    /**
     * Makes Android ask again which app to use, after "Always" was chosen for any app. An app
     * can't clear another's default, but Android drops one by itself when a new app joins the
     * list. This app is listed under one of two names, so switching them looks like that.
     */
    static void askAgain(Context ctx) {
        PackageManager pm = ctx.getPackageManager();
        pm.clearPackagePreferredActivities(ctx.getPackageName());
        ComponentName a = new ComponentName(ctx, "com.stremiograb.ExternalA");
        ComponentName b = new ComponentName(ctx, "com.stremiograb.ExternalB");
        boolean usingB = pm.getComponentEnabledSetting(b)
                == PackageManager.COMPONENT_ENABLED_STATE_ENABLED;
        enable(pm, usingB ? a : b, true);
        enable(pm, usingB ? b : a, false);
    }

    private static void enable(PackageManager pm, ComponentName c, boolean on) {
        pm.setComponentEnabledSetting(c, on ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED
                : PackageManager.COMPONENT_ENABLED_STATE_DISABLED, PackageManager.DONT_KILL_APP);
    }
}
