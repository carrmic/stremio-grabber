package com.stremiograb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;

import java.util.List;
import java.util.Locale;

/**
 * Home screen: Stream Grabber (downloader screen) and Browse files, plus a live status
 * line for the active/paused downloads. Downloads keep running in the background.
 */
public class HomeActivity extends Activity {
    private static final String KEY_ASKED = "auto_delay_asked";

    private Button btnStart, btnBrowse;
    private View btnOptions;
    private TextView statusText;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            updateStatus();
            if (hasWindowFocus() && !isHomeButtonFocused()) {
                btnStart.requestFocus();
            }
            handler.postDelayed(this, 1000);
        }
    };

    private boolean isHomeButtonFocused() {
        View cf = getCurrentFocus();
        return cf == btnStart || cf == btnBrowse || cf == btnOptions;
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_home);
        showVersion(this);
        btnStart = (Button) findViewById(R.id.btn_start_grabber);
        btnBrowse = (Button) findViewById(R.id.btn_browse_files);
        btnOptions = findViewById(R.id.btn_options);
        statusText = (TextView) findViewById(R.id.home_status);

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
        btnBrowse.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Intent i = new Intent(HomeActivity.this, FolderPickerActivity.class);
                i.putExtra(FolderPickerActivity.EXTRA_MODE, FolderPickerActivity.MODE_BROWSE);
                startActivity(i);
            }
        });
    }

    /** The delay helper is on by default, but Android needs the user to allow it. Asks once. */
    private void askAboutDelayHelper() {
        final SharedPreferences p = getSharedPreferences("options", MODE_PRIVATE);
        if (p.getBoolean(KEY_ASKED, false) || !DelayHelper.isWanted(this)
                || DelayHelper.isAllowed(this)) return;
        p.edit().putBoolean(KEY_ASKED, true).apply();
        new AlertDialog.Builder(this)
                .setTitle("Automatic subtitle delay")
                .setMessage(getString(R.string.delay_helper_about)
                        + "\n\nAndroid needs you to allow this once, in its settings:\n"
                        + getString(R.string.delay_helper_where)
                        + "\n\nYou can change it later with the gear.")
                .setPositiveButton("Open settings", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        OptionsActivity.openAndroidSettings(HomeActivity.this);
                    }
                })
                .setNegativeButton("Not now", null)
                .show();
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
        handler.removeCallbacks(ticker);
        handler.post(ticker);
        askAboutDelayHelper();
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(ticker);
        super.onPause();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && !isHomeButtonFocused()) {
            btnStart.requestFocus();
        }
    }

    private void updateStatus() {
        String st = DownloadState.state;
        int good = getResources().getColor(R.color.good);
        int bad = getResources().getColor(R.color.bad);
        int accent = getResources().getColor(R.color.accent);
        int muted = getResources().getColor(R.color.text_muted);

        if (DownloadState.RUNNING.equals(st)) {
            boolean waitingForStremio = DownloadState.waitingForStremio;
            StringBuilder sb = new StringBuilder(waitingForStremio
                    ? "Waiting for Stremio — open it to continue  " : "Downloading  ");
            sb.append(DownloadState.fileName).append("\n");
            sb.append(DownloadService.fmtSize2(DownloadState.bytes));
            if (DownloadState.total > 0) {
                sb.append(" / ").append(DownloadService.fmtSize2(DownloadState.total));
                sb.append(String.format(Locale.US, "  (%.1f%%)",
                        DownloadState.bytes * 100.0 / DownloadState.total));
            }
            if (!waitingForStremio) {
                sb.append("  •  ").append(DownloadService.fmtSize2((long) DownloadState.speed))
                        .append("/s");
                if (DownloadState.total > 0) {
                    String eta = DownloadService.fmtEta(DownloadState.total - DownloadState.bytes,
                            DownloadState.speed);
                    sb.append("  •  ETA ").append(eta != null ? eta : "--");
                }
                sb.append("  •  running in background");
            }
            int waiting = queuedCount();
            if (waiting > 0) sb.append("  •  ").append(waiting).append(" queued");
            statusText.setText(sb.toString());
            statusText.setTextColor(waitingForStremio ? accent : good);
            return;
        }

        // Not running: summarize the downloads list.
        List<DownloadStore.Item> items = DownloadStore.load(this);
        DownloadStore.Item paused = null;
        DownloadStore.Item queued = null;
        DownloadStore.Item error = null;
        DownloadStore.Item done = null;
        int otherWaiting = 0;
        for (DownloadStore.Item it : items) {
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
        String extra = "";
        if (otherWaiting > 1) extra = "  (+" + (otherWaiting - 1) + " more)";
        if (paused != null) {
            long bytes = paused.savedBytes();
            statusText.setText("Download paused — " + paused.name + extra + "\n"
                    + progressLine(bytes, paused.size)
                    + " — open Stream Grabber to resume.");
            statusText.setTextColor(accent);
            return;
        }
        if (error != null) {
            statusText.setText("Download failed — " + error.name + ": " + error.note
                    + "\nOpen Stream Grabber to retry or cancel it.");
            statusText.setTextColor(bad);
            return;
        }
        if (queued != null) {
            statusText.setText("Starting — " + queued.name + extra);
            statusText.setTextColor(accent);
            return;
        }
        if (done != null) {
            statusText.setText("Download complete — " + done.name + "\n"
                    + StorageLabels.prettyPath(this, done.destDir));
            statusText.setTextColor(good);
            return;
        }
        statusText.setText("No download running.");
        statusText.setTextColor(muted);
    }

    private int queuedCount() {
        int n = 0;
        for (DownloadStore.Item it : DownloadStore.load(this)) {
            if (DownloadStore.STATUS_QUEUED.equals(it.status)) n++;
        }
        return n;
    }

    private static String progressLine(long bytes, long total) {
        StringBuilder sb = new StringBuilder();
        sb.append(DownloadService.fmtSize2(bytes));
        if (total > 0) {
            sb.append(" / ").append(DownloadService.fmtSize2(total));
            sb.append(String.format(Locale.US, "  (%.1f%%)", bytes * 100.0 / total));
        }
        return sb.toString();
    }
}
