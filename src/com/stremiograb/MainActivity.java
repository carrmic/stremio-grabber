package com.stremiograb;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Stream Grabber screen: shows what Stremio is playing (excluding our own download
 * engines), a button to download the currently playing stream, and the My Downloads
 * list with per-item actions (Pause/Resume/Start now/Cancel/Remove).
 */
public class MainActivity extends Activity {
    /** A stand-in from Streams to download, instead of what is playing. */
    static final String EXTRA_STREAM = "stream";
    private static final int REQ_PICK = 101;
    private static final int REQ_TITLE = 102;
    private Runnable afterTitle; // what waits for an answer about which movie or show it is
    private static final String PREFS = "stremiograb";
    private static final String PREF_DEST = "last_dest_dir";

    private static final int ACT_PAUSE = 1;
    private static final int ACT_START = 2;
    private static final int ACT_CANCEL = 3;
    private static final int ACT_REMOVE = 4;
    private static final int ACT_PLAY = 5;
    private static final int ACT_QUEUE = 6;
    private static final int ACT_SUBTITLES = 7;
    private static final int ACT_DELAY = 8;
    private static final int ACT_CLEAR = 9;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Map<String, Double> prevProgress = new HashMap<String, Double>();
    private volatile boolean pollInFlight = false;
    private volatile boolean destroyed = false;

    private TextView streamFile, streamDetails, streamSource, downloadsEmpty;
    private ProgressBar streamProgress;
    private Button btnDownload, btnAddStream, btnGrant;
    private ListView downloadList;
    private SharedPreferences prefs;
    private StremioServer.StreamInfo currentStream;
    /** The video "Download Video File" was pressed for; Now Playing may change meanwhile. */
    private StremioServer.StreamInfo pickedStream;
    private String lastDownloadState;
    private List<DownloadStore.Item> items = new ArrayList<DownloadStore.Item>();
    private DownloadAdapter adapter;
    private boolean downloadCanRun = false;

    private final View.OnFocusChangeListener focusAlphaListener =
            new View.OnFocusChangeListener() {
                @Override
                public void onFocusChange(View v, boolean hasFocus) {
                    refreshDownloadAlpha();
                }
            };

    private void refreshDownloadAlpha() {
        btnDownload.setAlpha(downloadCanRun || btnDownload.isFocused() ? 1f : 0.4f);
        btnAddStream.setAlpha(downloadCanRun || btnAddStream.isFocused() ? 1f : 0.4f);
    }

    private final Runnable pollRunnable = new Runnable() {
        @Override
        public void run() {
            pollOnce();
            refreshDownloadsUi();
            if (hasWindowFocus() && !isAppControlFocused()) {
                btnDownload.requestFocus();
            }
            if (!destroyed) handler.postDelayed(this, DownloadState.isRunning() ? 500 : 1500);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        HomeActivity.showVersion(this);

        streamFile = (TextView) findViewById(R.id.stream_file);
        streamDetails = (TextView) findViewById(R.id.stream_details);
        streamSource = (TextView) findViewById(R.id.stream_source);
        streamProgress = (ProgressBar) findViewById(R.id.stream_progress);
        downloadsEmpty = (TextView) findViewById(R.id.downloads_empty);
        btnDownload = (Button) findViewById(R.id.btn_download);
        btnAddStream = (Button) findViewById(R.id.btn_add_stream);
        btnGrant = (Button) findViewById(R.id.btn_grant);
        downloadList = (ListView) findViewById(R.id.download_list);

        adapter = new DownloadAdapter();
        downloadList.setAdapter(adapter);
        downloadList.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> parent, View view,
                                    int position, long id) {
                openItemMenu(position);
            }
        });

        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);
        lastDownloadState = DownloadState.state;

        btnDownload.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (currentStream == null) {
                    Popup.toast(MainActivity.this, "Nothing is playing in Stremio right now",
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                final StremioServer.StreamInfo si = currentStream;
                if (isListed(si)) return;
                whenTitled(si, new Runnable() {
                    @Override
                    public void run() {
                        download(si);
                    }
                });
            }
        });

        btnAddStream.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (currentStream == null) {
                    Popup.toast(MainActivity.this, "Nothing is playing in Stremio right now",
                            Toast.LENGTH_SHORT).show();
                } else {
                    ExternalActivity.addToLibrary(MainActivity.this, currentStream);
                    whenTitled(currentStream, null);
                }
            }
        });

        btnGrant.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                launchGrantSettings();
            }
        });

        btnDownload.setOnFocusChangeListener(focusAlphaListener);
        btnAddStream.setOnFocusChangeListener(focusAlphaListener);
        refreshDownloadAlpha();
        refreshDownloadsUi();

        String stream = getIntent().getStringExtra(EXTRA_STREAM);
        if (stream != null && savedInstanceState == null) {
            try {
                download(Streams.read(new File(stream)));
            } catch (IOException e) {
                Popup.toast(this, e.getMessage(), Toast.LENGTH_LONG).show();
            }
        }
    }

    /**
     * Notes what Stremio calls it, and asks which movie or show it is if that isn't clear. Then
     * goes on with what is to be done after that, if anything, or without waiting for an answer
     * from the catalogue if it takes too long.
     */
    private void whenTitled(final StremioServer.StreamInfo si, final Runnable then) {
        final Context ctx = getApplicationContext();
        final AlertDialog busy = then == null ? null : Popup.busy(this, "Checking the title…");
        if (busy != null) busy.setCancelable(false);
        final Runnable giveUp = new Runnable() {
            @Override
            public void run() {
                if (busy == null || !busy.isShowing()) return;
                busy.dismiss();
                then.run();
            }
        };
        handler.postDelayed(giveUp, 6000);
        new Thread(new Runnable() {
            @Override
            public void run() {
                StremioTitles.keepIfSure(ctx, si);
                final StremioTitles.Note note = StremioTitles.find(ctx, si.fileName, si.length);
                final boolean unsure = PickTitleActivity.isUnsure(ctx, si, note);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        handler.removeCallbacks(giveUp);
                        if (destroyed || busy != null && !busy.isShowing()) return;
                        if (busy != null) busy.dismiss();
                        // Unless something else has been opened in the meantime.
                        if (unsure && (then != null || hasWindowFocus())) {
                            afterTitle = then;
                            startActivityForResult(PickTitleActivity.forNew(MainActivity.this, si,
                                    note), REQ_TITLE);
                        } else if (then != null) {
                            then.run();
                        }
                    }
                });
            }
        }, "title").start();
    }

    private void goOn() {
        Runnable then = afterTitle;
        afterTitle = null;
        if (then != null) then.run();
    }

    /** Whether it is being downloaded or has been; says so. */
    private boolean isListed(StremioServer.StreamInfo stream) {
        DownloadStore.Item existing = DownloadStore.findByHashIdx(this,
                stream.infoHash, stream.fileIdx);
        if (existing == null) return false;
        if (DownloadStore.STATUS_DOWNLOADING.equals(existing.status)
                || DownloadStore.STATUS_QUEUED.equals(existing.status)) {
            Popup.toast(this, "Already in My Downloads", Toast.LENGTH_SHORT).show();
            return true;
        }
        if (DownloadStore.STATUS_DONE.equals(existing.status)) {
            Popup.toast(this, "Already downloaded — remove it from My Downloads first",
                    Toast.LENGTH_SHORT).show();
            return true;
        }
        return false; // paused / error: resume, possibly in a new folder
    }

    /** Asks where to save a stream, unless it is already in the list. */
    private void download(StremioServer.StreamInfo stream) {
        if (isListed(stream)) return;
        pickedStream = stream;
        pickFolder();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && !isAppControlFocused()) {
            btnDownload.requestFocus();
        }
    }

    private void pickFolder() {
        startActivityForResult(new Intent(this, FolderPickerActivity.class), REQ_PICK);
    }

    private boolean isAppControlFocused() {
        View cf = getCurrentFocus();
        return cf == btnDownload || cf == btnAddStream || cf == btnGrant || cf == downloadList;
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateAccessUi();
        if (Build.VERSION.SDK_INT < 30 && !hasFileAccess()) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 7);
        }
        DownloadService.kickQueue(this); // carry on with anything that was interrupted
        handler.removeCallbacks(pollRunnable);
        handler.post(pollRunnable);
    }

    @Override
    protected void onPause() {
        handler.removeCallbacks(pollRunnable);
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        destroyed = true;
        handler.removeCallbacksAndMessages(null);
        executor.shutdownNow();
        super.onDestroy();
    }

    private boolean hasFileAccess() {
        if (Build.VERSION.SDK_INT >= 30) return Environment.isExternalStorageManager();
        return checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void updateAccessUi() {
        btnGrant.setVisibility(hasFileAccess() ? View.GONE : View.VISIBLE);
    }

    private void launchGrantSettings() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                Intent i = new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION);
                i.setData(Uri.parse("package:" + getPackageName()));
                startActivity(i);
                return;
            } catch (Exception ignored) {
            }
            try {
                startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                return;
            } catch (Exception ignored) {
            }
        }
        Popup.toast(this,
                "Open Settings → Apps → Special app access → All files access → Stremio Grabber",
                Toast.LENGTH_LONG).show();
    }

    // ------------------------------------------------------------------ Now Playing

    private void pollOnce() {
        if (pollInFlight || destroyed) return;
        pollInFlight = true;
        try {
            executor.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        // Don't let Grabber's own unfinished downloads hijack "Now Playing".
                        Set<String> excluded = new HashSet<String>();
                        for (DownloadStore.Item it : DownloadStore.load(MainActivity.this)) {
                            if (!DownloadStore.STATUS_DONE.equals(it.status) && it.hash != null) {
                                excluded.add(it.hash.toLowerCase());
                            }
                        }
                        String activeHash = (DownloadState.isRunning()
                                && DownloadState.streaming) ? DownloadState.activeHash : null;
                        final StremioServer.StreamInfo si =
                                StremioServer.findCurrentStream(prevProgress, excluded, activeHash);
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (!destroyed) applyStream(si, null);
                            }
                        });
                    } catch (final Exception e) {
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (!destroyed) applyStream(null, e);
                            }
                        });
                    } finally {
                        pollInFlight = false;
                    }
                }
            });
        } catch (RejectedExecutionException e) {
            pollInFlight = false;
        }
    }

    private void applyStream(StremioServer.StreamInfo si, Exception err) {
        currentStream = si;
        if (si != null) {
            streamFile.setText(si.fileName);
            StringBuilder d = new StringBuilder();
            d.append(DownloadService.fmtSize(si.length));
            int pct = (int) Math.round(si.streamProgress * 100.0);
            d.append("  •  Stremio has ").append(pct).append("% of it cached");
            if (si.speed > 0) {
                d.append("  •  ").append(DownloadService.fmtSize((long) si.speed)).append("/s");
            }
            d.append("  •  ").append(si.peers).append(si.peers == 1 ? " peer" : " peers");
            streamDetails.setText(d.toString());
            streamSource.setText("Torrent: " + si.torrentName);
            streamProgress.setVisibility(View.VISIBLE);
            streamProgress.setProgress(
                    Math.max(0, Math.min(1000, (int) Math.round(si.streamProgress * 1000.0))));
        } else {
            if (err != null) {
                streamFile.setText("Stremio is not responding");
                streamDetails.setText("Couldn't reach Stremio's local server at 127.0.0.1:11470. "
                        + "Open Stremio, start a video, then come back.");
            } else {
                streamFile.setText("Nothing playing in Stremio");
                streamDetails.setText("Start a video in Stremio, then return here — detection keeps "
                        + "working while Stremio runs in the background.");
            }
            streamSource.setText("");
            streamProgress.setVisibility(View.GONE);
        }
        downloadCanRun = currentStream != null;
        refreshDownloadAlpha();
    }

    // ------------------------------------------------------------------ My Downloads

    private void refreshDownloadsUi() {
        items = DownloadStore.load(this);

        String st = DownloadState.state;
        if (!st.equals(lastDownloadState)) {
            lastDownloadState = st;
            if (DownloadState.DONE.equals(st)) {
                Popup.toast(this, "Download complete: " + DownloadState.fileName
                                + (DownloadState.message.isEmpty() ? ""
                                        : " (" + DownloadState.message + ")"),
                        Toast.LENGTH_LONG).show();
            } else if (DownloadState.ERROR.equals(st)) {
                Popup.toast(this, "Download failed: " + DownloadState.message,
                        Toast.LENGTH_LONG).show();
            }
        }

        boolean empty = items.isEmpty();
        downloadsEmpty.setVisibility(empty ? View.VISIBLE : View.GONE);
        downloadList.setVisibility(empty ? View.GONE : View.VISIBLE);
        adapter.notifyDataSetChanged();
        refreshDownloadAlpha();
    }

    private class DownloadAdapter extends BaseAdapter {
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
                convertView = LayoutInflater.from(MainActivity.this)
                        .inflate(R.layout.item_download, parent, false);
            }
            DownloadStore.Item it = items.get(position);
            TextView nameV = (TextView) convertView.findViewById(R.id.dl_name);
            TextView progV = (TextView) convertView.findViewById(R.id.dl_progress);
            ProgressBar bar = (ProgressBar) convertView.findViewById(R.id.dl_bar);
            TextView detailV = (TextView) convertView.findViewById(R.id.dl_detail);

            int good = getResources().getColor(R.color.good);
            int bad = getResources().getColor(R.color.bad);
            int accent = getResources().getColor(R.color.accent);
            int secondary = getResources().getColor(R.color.text_secondary);

            nameV.setText(it.name);
            String status = statusOf(it);

            if (DownloadStore.STATUS_DOWNLOADING.equals(status)) {
                long total = DownloadState.total > 0 ? DownloadState.total : it.size;
                long bytes = DownloadState.bytes;
                StringBuilder sb = new StringBuilder();
                double speed = DownloadState.speed;
                if (DownloadState.waitingForStremio) {
                    sb.append(DownloadService.fmtSize2(bytes));
                    if (total > 0) {
                        sb.append("  /  ").append(DownloadService.fmtSize2(total));
                        sb.append(String.format(Locale.US, "  (%.1f%%)", bytes * 100.0 / total));
                    }
                    sb.append("   •   Waiting for Stremio");
                } else if (DownloadState.moving) {
                    sb.append("Moving partial file…  ").append(DownloadService.fmtSize2(bytes));
                    if (total > 0) sb.append(" / ").append(DownloadService.fmtSize2(total));
                    sb.append("   •   ").append(DownloadService.fmtSize2((long) speed)).append("/s");
                    if (total > 0 && speed > 0) {
                        String eta = DownloadService.fmtEta(total - bytes, speed);
                        if (eta != null) sb.append("   •   ETA ").append(eta);
                    }
                } else {
                    sb.append(DownloadService.fmtSize2(bytes));
                    if (total > 0) {
                        sb.append("  /  ").append(DownloadService.fmtSize2(total));
                        sb.append(String.format(Locale.US, "  (%.1f%%)", bytes * 100.0 / total));
                    }
                    sb.append("   •   ").append(DownloadService.fmtSize2((long) speed))
                            .append("/s");
                    if (total > 0) {
                        String eta = DownloadService.fmtEta(total - bytes, speed);
                        sb.append("   •   ETA ").append(eta != null ? eta : "--");
                    }
                }
                progV.setText(sb.toString());
                progV.setTextColor(good);
                bar.setProgress(total > 0 ? (int) Math.min(1000, bytes * 1000 / total) : 0);
                detailV.setText((DownloadState.waitingForStremio
                        ? "Open Stremio to continue  •  " : "Downloading  •  ")
                        + StorageLabels.prettyPath(MainActivity.this, it.destDir));
            } else if (DownloadStore.STATUS_QUEUED.equals(status)) {
                long bytesQ = it.savedBytes();
                if (bytesQ > 0 && it.size > 0) {
                    progV.setText("Queued — " + DownloadService.fmtSize2(bytesQ) + " / "
                            + DownloadService.fmtSize2(it.size)
                            + String.format(Locale.US, "  (%.1f%%)", bytesQ * 100.0 / it.size));
                    bar.setProgress((int) Math.min(1000, bytesQ * 1000 / it.size));
                } else {
                    progV.setText("Queued — waiting in line");
                    bar.setProgress(0);
                }
                progV.setTextColor(accent);
                detailV.setText("Waiting in queue  •  "
                        + StorageLabels.prettyPath(MainActivity.this, it.destDir));
            } else if (DownloadStore.STATUS_DONE.equals(status)) {
                progV.setText("Complete  •  " + DownloadService.fmtSize2(it.size));
                progV.setTextColor(good);
                bar.setProgress(1000);
                String note = it.id.equals(DownloadState.subtitlesFor)
                        ? "Looking for subtitles…" : it.note;
                detailV.setText("Saved to "
                        + StorageLabels.prettyPath(MainActivity.this, it.destDir)
                        + (note.isEmpty() ? "" : "  •  " + note));
            } else if (DownloadStore.STATUS_ERROR.equals(status)) {
                progV.setText("Failed — " + it.note);
                progV.setTextColor(bad);
                long bytesErr = it.savedBytes();
                bar.setProgress(it.size > 0 ? (int) Math.min(1000, bytesErr * 1000 / it.size) : 0);
                detailV.setText("Destination: "
                        + StorageLabels.prettyPath(MainActivity.this, it.destDir));
            } else {
                long bytes = it.savedBytes();
                long total = it.size;
                StringBuilder sb = new StringBuilder();
                sb.append(DownloadService.fmtSize2(bytes));
                if (total > 0) {
                    sb.append("  /  ").append(DownloadService.fmtSize2(total));
                    sb.append(String.format(Locale.US, "  (%.1f%%)", bytes * 100.0 / total));
                }
                progV.setText(sb.toString());
                progV.setTextColor(accent);
                bar.setProgress(total > 0 ? (int) Math.min(1000, bytes * 1000 / total) : 0);
                detailV.setText("Paused  •  "
                        + StorageLabels.prettyPath(MainActivity.this, it.destDir));
            }
            return convertView;
        }
    }

    /** An item's status; one that was cut off by Android closing the app counts as queued. */
    private static String statusOf(DownloadStore.Item it) {
        if (DownloadService.isActive(it.id)) return DownloadStore.STATUS_DOWNLOADING;
        return DownloadStore.STATUS_DOWNLOADING.equals(it.status)
                ? DownloadStore.STATUS_QUEUED : it.status;
    }

    /** True if another download is running or waiting its turn. */
    private boolean othersInLine(String itemId) {
        for (DownloadStore.Item it : DownloadStore.load(this)) {
            if (it.id.equals(itemId)) continue;
            String st = statusOf(it);
            if (DownloadStore.STATUS_DOWNLOADING.equals(st)
                    || DownloadStore.STATUS_QUEUED.equals(st)) return true;
        }
        return false;
    }

    private void openItemMenu(int position) {
        if (position < 0 || position >= items.size()) return;
        final DownloadStore.Item item = items.get(position);
        String status = statusOf(item);
        final List<String> actions = new ArrayList<String>();
        final List<Integer> codes = new ArrayList<Integer>();
        if (DownloadStore.STATUS_DOWNLOADING.equals(status)) {
            actions.add("Pause");
            codes.add(ACT_PAUSE);
            if (othersInLine(item.id)) {
                actions.add("Move to back of queue");
                codes.add(ACT_QUEUE);
            }
            actions.add("Cancel download…");
            codes.add(ACT_CANCEL);
        } else if (DownloadStore.STATUS_QUEUED.equals(status)) {
            actions.add("Start now");
            codes.add(ACT_START);
            actions.add("Pause");
            codes.add(ACT_PAUSE);
            actions.add("Cancel download…");
            codes.add(ACT_CANCEL);
        } else if (DownloadStore.STATUS_PAUSED.equals(status)
                || DownloadStore.STATUS_ERROR.equals(status)) {
            actions.add("Resume now");
            codes.add(ACT_START);
            actions.add("Add to queue");
            codes.add(ACT_QUEUE);
            actions.add("Cancel download…");
            codes.add(ACT_CANCEL);
        } else {
            actions.add("Open with…");
            codes.add(ACT_PLAY);
            if (SubtitleMatcher.isVideo(item.safeName())) {
                actions.add("Get subtitles…");
                codes.add(ACT_SUBTITLES);
                actions.add("Add subtitle delay…");
                codes.add(ACT_DELAY);
            }
            String clear = item.finalFile().isFile()
                    ? PlayPositions.clearLabel(this, item.finalFile()) : null;
            if (clear != null) {
                actions.add(clear);
                codes.add(ACT_CLEAR);
            }
            actions.add("Remove from list");
            codes.add(ACT_REMOVE);
        }
        Popup menu = new Popup(this);
        if (codes.get(0) == ACT_PLAY) {
            menu.mainFirst(SubtitleMatcher.isVideo(item.safeName()) ? R.drawable.ic_play : 0);
        }
        menu
                .setTitle(item.name)
                .setItems(actions.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        int code = codes.get(which);
                        if (code == ACT_PAUSE) {
                            pauseItem(item);
                        } else if (code == ACT_QUEUE) {
                            queueItem(item);
                        } else if (code == ACT_START) {
                            startOrResumeItem(item);
                        } else if (code == ACT_CANCEL) {
                            confirmCancel(item);
                        } else if (code == ACT_PLAY) {
                            File f = item.finalFile();
                            if (!f.isFile()) {
                                Popup.toast(MainActivity.this,
                                        "File not found — it may have been moved or deleted",
                                        Toast.LENGTH_LONG).show();
                            } else {
                                Intent i = new Intent(MainActivity.this, OpenWithActivity.class);
                                i.putExtra(OpenWithActivity.EXTRA_FILE, f.getAbsolutePath());
                                startActivity(i);
                            }
                        } else if (code == ACT_SUBTITLES) {
                            getSubtitles(item);
                        } else if (code == ACT_DELAY) {
                            addDelay(item);
                        } else if (code == ACT_CLEAR) {
                            PlayPositions.clear(MainActivity.this, item.finalFile());
                            Popup.toast(MainActivity.this, "Watched time cleared",
                                    Toast.LENGTH_SHORT).show();
                        } else if (code == ACT_REMOVE) {
                            confirmRemove(item);
                        }
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void getSubtitles(final DownloadStore.Item item) {
        File f = item.finalFile();
        if (!f.isFile()) {
            Popup.toast(this, "File not found — it may have been moved or deleted",
                    Toast.LENGTH_LONG).show();
            return;
        }
        SubtitlePicker.open(this, f, new Runnable() {
            @Override
            public void run() {
                DownloadStore.noteIfDone(MainActivity.this, item.id, "English subtitles added");
                refreshDownloadsUi();
            }
        });
    }

    private void addDelay(final DownloadStore.Item item) {
        final File f = item.finalFile();
        if (!f.isFile()) {
            Popup.toast(this, "File not found — it may have been moved or deleted",
                    Toast.LENGTH_LONG).show();
            return;
        }
        SubtitleDelayDialog.open(this, f, new Runnable() {
            @Override
            public void run() {
                refreshDownloadsUi();
            }
        });
    }

    /** Removes a completed download from the list, asking whether to delete its file too. */
    private void confirmRemove(final DownloadStore.Item item) {
        final File file = item.finalFile();
        if (!file.isFile()) {
            removeFromList(item); // already moved or deleted, or the drive is unplugged
            return;
        }
        // Only subtitles named after this video go with it.
        final List<File> doomed = new ArrayList<File>();
        doomed.add(file);
        for (File sub : SubtitleMatcher.findSidecars(file)) {
            if (SubtitleMatcher.isNamedAfter(sub.getName(), file.getName())) doomed.add(sub);
        }
        int subs = doomed.size() - 1;
        String msg = file.getName() + "\n"
                + DownloadService.fmtSize2(file.length()) + "  •  "
                + StorageLabels.prettyPath(this, item.destDir)
                + "\n\nYes — delete the file" + (subs == 0 ? ""
                        : subs == 1 ? " and its subtitle file" : " and its " + subs + " subtitle files")
                + " for good, and remove it from the list."
                + "\nNo — keep the file, just remove it from the list.";
        // Android lays the buttons out as neutral, negative, positive: Yes, No, Cancel.
        AlertDialog dialog = new Popup(this).danger(DialogInterface.BUTTON_NEUTRAL)
                .setTitle("Also delete the file from the drive?")
                .setMessage(msg)
                .setNeutralButton("Yes", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        if (!file.delete() && file.exists()) {
                            Popup.toast(MainActivity.this,
                                    "Couldn't delete the file, so it's still in the list",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                        for (File f : doomed) f.delete();
                        Library.remove(MainActivity.this, file);
                        removeFromList(item);
                        Popup.toast(MainActivity.this, "File deleted", Toast.LENGTH_SHORT).show();
                    }
                })
                .setNegativeButton("No", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        removeFromList(item);
                    }
                })
                .setPositiveButton("Cancel", null)
                .show();
        // Start on Cancel so an extra OK press can't delete anything.
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).requestFocus();
    }

    private void removeFromList(DownloadStore.Item item) {
        DownloadStore.remove(this, item.id);
        DownloadService.kickQueue(this);
        refreshDownloadsUi();
    }

    private void pauseItem(DownloadStore.Item item) {
        if (DownloadService.isActive(item.id)) {
            DownloadService.pause(item.id);
        } else {
            DownloadStore.Item now = DownloadStore.find(this, item.id);
            // It may have finished or failed while the menu was open.
            if (now != null && DownloadStore.STATUS_QUEUED.equals(statusOf(now))) {
                DownloadStore.updateStatus(this, item.id, DownloadStore.STATUS_PAUSED, "");
            }
        }
        refreshDownloadsUi();
    }

    /** Puts a download at the back of the queue. It starts by itself when its turn comes. */
    private void queueItem(DownloadStore.Item item) {
        DownloadStore.Item now = DownloadStore.find(this, item.id);
        if (now == null || DownloadStore.STATUS_DONE.equals(now.status)) return;
        boolean wait = othersInLine(item.id);
        DownloadStore.queueForStart(this, item.id, false);
        if (DownloadService.isActive(item.id)) DownloadService.backToQueue(item.id);
        else DownloadService.kickQueue(this);
        Popup.toast(this, wait ? "Added to the queue"
                : "Nothing else is downloading, so it's starting now", Toast.LENGTH_SHORT).show();
        refreshDownloadsUi();
    }

    /** Starts a download right away. Whatever was downloading goes back in the queue. */
    private void startOrResumeItem(DownloadStore.Item item) {
        if (DownloadService.isActive(item.id)) return;
        DownloadStore.Item now = DownloadStore.find(this, item.id);
        if (now == null || DownloadStore.STATUS_DONE.equals(now.status)) return;
        DownloadStore.queueForStart(this, item.id, true); // front of the queue
        String active = DownloadState.activeItemId;
        if (DownloadState.isRunning() && active != null) {
            DownloadService.backToQueue(active);
            Popup.toast(this, "Switching to " + item.name
                    + "\nThe other download is back in the queue", Toast.LENGTH_LONG).show();
        } else {
            DownloadService.kickQueue(this);
        }
        refreshDownloadsUi();
    }

    private void confirmCancel(final DownloadStore.Item item) {
        long partLen = item.savedBytes();
        String dest = StorageLabels.prettyPath(this, item.destDir);
        String msg = item.name + "\n\nThis will delete the partial file"
                + (partLen > 0 ? " (" + DownloadService.fmtSize2(partLen) + ")" : "")
                + " from " + dest + " and remove it from My Downloads.\n\n"
                + "You will not be able to resume it.";
        new Popup(this).danger(DialogInterface.BUTTON_POSITIVE)
                .setTitle("Cancel download?")
                .setMessage(msg)
                .setPositiveButton("Cancel download", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        doCancel(item);
                    }
                })
                .setNegativeButton("Keep", null)
                .show();
    }

    private void doCancel(DownloadStore.Item item) {
        if (DownloadService.isActive(item.id)) {
            // The service deletes the .part, removes the item and starts any queued item.
            DownloadService.cancel(item.id);
        } else {
            try {
                item.savedPart().delete();
            } catch (Exception ignored) {
            }
            DownloadStore.remove(this, item.id);
            DownloadService.kickQueue(this);
        }
        refreshDownloadsUi();
    }

    // ------------------------------------------------------------------ Download Video File

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_TITLE) goOn(); // picked or skipped, it is saved either way
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null) return;
        final String path = data.getStringExtra(FolderPickerActivity.EXTRA_RESULT_PATH);
        if (path == null) return;
        final StremioServer.StreamInfo stream = pickedStream != null ? pickedStream : currentStream;
        if (stream == null) {
            Popup.toast(this, "Nothing is playing in Stremio anymore", Toast.LENGTH_SHORT).show();
            return;
        }
        prefs.edit().putString(PREF_DEST, path).apply();
        File target = new File(path, DownloadService.sanitizeName(stream.fileName));
        if (!target.exists()) {
            checkFits(stream, path, false);
            return;
        }
        new Popup(this).danger(DialogInterface.BUTTON_POSITIVE)
                .setTitle("File already exists")
                .setMessage(target.getName() + " is already in this folder.\n\nOverwrite it?")
                .setPositiveButton("Overwrite", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        checkFits(stream, path, true);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Adds the download if the drive has room for it; otherwise says why not. */
    private void checkFits(final StremioServer.StreamInfo stream, final String destDir,
                           final boolean overwrite) {
        DownloadStore.Item existing = DownloadStore.findByHashIdx(this,
                stream.infoHash, stream.fileIdx);
        long have = 0;
        if (existing != null && DriveSpace.sameDrive(existing.savedPart().getPath(), destDir)) {
            have = existing.savedBytes();
        }
        long reclaim = overwrite
                ? new File(destDir, DownloadService.sanitizeName(stream.fileName)).length() : 0;
        String problem = DriveSpace.problem(this, destDir, stream.length, have, -reclaim);
        boolean canAddAnyway = false;
        if (problem == null) {
            // It fits by itself. Does it still fit once the downloads ahead of it are done?
            long planned = 0;
            for (DownloadStore.Item it : DownloadStore.load(this)) {
                String st = statusOf(it);
                if ((existing != null && it.id.equals(existing.id))
                        || !(DownloadStore.STATUS_DOWNLOADING.equals(st)
                                || DownloadStore.STATUS_QUEUED.equals(st))
                        || !DriveSpace.sameDrive(it.destDir, destDir)) continue;
                boolean partHere = DriveSpace.sameDrive(it.savedPart().getPath(), destDir);
                planned += Math.max(0, it.size - (partHere ? it.savedBytes() : 0));
            }
            if (planned > 0 && DriveSpace.problem(this, destDir, stream.length, have,
                    planned - reclaim) != null) {
                problem = "It fits right now, but the downloads ahead of it still need "
                        + DownloadService.fmtSize(planned) + " on the same drive. There won't be "
                        + "enough room left for this one unless you free some up.";
                canAddAnyway = true;
            }
        }
        if (problem == null) {
            proceedStart(stream, destDir, overwrite);
            return;
        }
        AlertDialog.Builder b = new Popup(this)
                .setTitle("This won't fit")
                .setMessage(stream.fileName + "\n\n" + problem)
                .setPositiveButton("Choose another folder", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        pickedStream = stream;
                        pickFolder();
                    }
                })
                .setNegativeButton("Cancel", null);
        if (canAddAnyway) {
            b.setNeutralButton("Add anyway", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface dialog, int which) {
                    proceedStart(stream, destDir, overwrite);
                }
            });
        }
        b.show().getButton(DialogInterface.BUTTON_POSITIVE).requestFocus();
    }

    /** Adds the video to the back of the queue. It starts now only if nothing else is waiting. */
    private void proceedStart(StremioServer.StreamInfo stream, String destDir, boolean overwrite) {
        String subs = stream.subtitles == null ? ""
                : android.text.TextUtils.join("\n", stream.subtitles);
        DownloadStore.Item existing = DownloadStore.findByHashIdx(this,
                stream.infoHash, stream.fileIdx);
        if (existing != null && DownloadService.isActive(existing.id)) return;
        boolean wait = othersInLine(existing == null ? null : existing.id);
        if (existing == null) {
            DownloadStore.Item it = new DownloadStore.Item();
            it.id = UUID.randomUUID().toString();
            it.hash = stream.infoHash;
            it.idx = stream.fileIdx;
            it.name = stream.fileName;
            it.size = stream.length;
            it.destDir = destDir;
            it.subs = subs;
            it.addedAt = System.currentTimeMillis();
            it.overwrite = overwrite;
            DownloadStore.add(this, it);
        } else {
            File oldPart = existing.savedPart();
            File newPart = new File(destDir,
                    DownloadService.sanitizeName(stream.fileName) + ".part");
            String moveFrom = "";
            if (!overwrite && oldPart.isFile() && !newPart.exists()) {
                moveFrom = oldPart.getAbsolutePath();
            }
            DownloadStore.requeueWith(this, existing.id, destDir, stream.fileName,
                    stream.length, subs, moveFrom, overwrite);
        }
        DownloadService.kickQueue(this);
        if (wait) {
            Popup.toast(this, "Added to the queue. It will start when the downloads ahead of it "
                    + "are done.", Toast.LENGTH_LONG).show();
        }
        refreshDownloadsUi();
    }
}
