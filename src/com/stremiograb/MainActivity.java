package com.stremiograb;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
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
    private static final int REQ_PICK = 101;
    private static final String PREFS = "stremiograb";
    private static final String PREF_DEST = "last_dest_dir";

    private static final int ACT_PAUSE = 1;
    private static final int ACT_START = 2;
    private static final int ACT_CANCEL = 3;
    private static final int ACT_REMOVE = 4;
    private static final int ACT_PLAY = 5;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final Map<String, Double> prevProgress = new HashMap<String, Double>();
    private volatile boolean pollInFlight = false;
    private volatile boolean destroyed = false;

    private TextView streamFile, streamDetails, streamSource, downloadsEmpty;
    private ProgressBar streamProgress;
    private Button btnDownload, btnGrant;
    private ListView downloadList;
    private SharedPreferences prefs;
    private StremioServer.StreamInfo currentStream;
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

        streamFile = (TextView) findViewById(R.id.stream_file);
        streamDetails = (TextView) findViewById(R.id.stream_details);
        streamSource = (TextView) findViewById(R.id.stream_source);
        streamProgress = (ProgressBar) findViewById(R.id.stream_progress);
        downloadsEmpty = (TextView) findViewById(R.id.downloads_empty);
        btnDownload = (Button) findViewById(R.id.btn_download);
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
                    Toast.makeText(MainActivity.this, "Nothing is playing in Stremio right now",
                            Toast.LENGTH_SHORT).show();
                    return;
                }
                DownloadStore.Item existing = DownloadStore.findByHashIdx(MainActivity.this,
                        currentStream.infoHash, currentStream.fileIdx);
                if (existing != null) {
                    if (DownloadStore.STATUS_DOWNLOADING.equals(existing.status)
                            || DownloadStore.STATUS_QUEUED.equals(existing.status)) {
                        Toast.makeText(MainActivity.this,
                                "Already in My Downloads — pause or cancel it first",
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    if (DownloadStore.STATUS_DONE.equals(existing.status)) {
                        Toast.makeText(MainActivity.this,
                                "Already downloaded — remove it from My Downloads first",
                                Toast.LENGTH_SHORT).show();
                        return;
                    }
                    // paused / error: continue to the folder picker (resume, possibly in a new folder)
                }
                Intent i = new Intent(MainActivity.this, FolderPickerActivity.class);
                startActivityForResult(i, REQ_PICK);
            }
        });

        btnGrant.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                launchGrantSettings();
            }
        });

        btnDownload.setOnFocusChangeListener(focusAlphaListener);
        refreshDownloadAlpha();
        refreshDownloadsUi();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && !isAppControlFocused()) {
            btnDownload.requestFocus();
        }
    }

    private boolean isAppControlFocused() {
        View cf = getCurrentFocus();
        return cf == btnDownload || cf == btnGrant || cf == downloadList;
    }

    @Override
    protected void onResume() {
        super.onResume();
        updateAccessUi();
        if (Build.VERSION.SDK_INT < 30 && !hasFileAccess()) {
            requestPermissions(new String[]{Manifest.permission.WRITE_EXTERNAL_STORAGE}, 7);
        }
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
        Toast.makeText(this,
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
        List<DownloadStore.Item> loaded = DownloadStore.load(this);
        boolean running = DownloadState.isRunning() && DownloadState.activeItemId != null;
        boolean changed = false;
        for (DownloadStore.Item it : loaded) {
            if (DownloadStore.STATUS_DOWNLOADING.equals(it.status)
                    && !(running && it.id.equals(DownloadState.activeItemId))) {
                it.status = DownloadStore.STATUS_PAUSED;
                changed = true;
            }
        }
        if (changed) DownloadStore.save(this, loaded);
        items = loaded;

        String st = DownloadState.state;
        if (!st.equals(lastDownloadState)) {
            lastDownloadState = st;
            if (DownloadState.DONE.equals(st)) {
                Toast.makeText(this, "Download complete: " + DownloadState.fileName
                                + (DownloadState.message.isEmpty() ? ""
                                        : " (" + DownloadState.message + ")"),
                        Toast.LENGTH_LONG).show();
            } else if (DownloadState.ERROR.equals(st)) {
                Toast.makeText(this, "Download failed: " + DownloadState.message,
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
            boolean isActive = DownloadState.isRunning()
                    && it.id.equals(DownloadState.activeItemId);
            String status = isActive ? DownloadStore.STATUS_DOWNLOADING : it.status;

            if (DownloadStore.STATUS_DOWNLOADING.equals(status)) {
                long total = DownloadState.total > 0 ? DownloadState.total : it.size;
                long bytes = DownloadState.bytes;
                StringBuilder sb = new StringBuilder();
                double speed = DownloadState.speed;
                if (DownloadState.moving) {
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
                detailV.setText("Downloading  •  "
                        + StorageLabels.prettyPath(MainActivity.this, it.destDir));
            } else if (DownloadStore.STATUS_QUEUED.equals(status)) {
                File partQ = it.partFile();
                long bytesQ = partQ.exists() ? partQ.length() : 0;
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
                detailV.setText("Saved to "
                        + StorageLabels.prettyPath(MainActivity.this, it.destDir));
            } else if (DownloadStore.STATUS_ERROR.equals(status)) {
                progV.setText("Failed — " + it.note);
                progV.setTextColor(bad);
                File partErr = it.partFile();
                long bytesErr = partErr.exists() ? partErr.length() : 0;
                bar.setProgress(it.size > 0 ? (int) Math.min(1000, bytesErr * 1000 / it.size) : 0);
                detailV.setText("Destination: "
                        + StorageLabels.prettyPath(MainActivity.this, it.destDir));
            } else {
                File part = it.partFile();
                long bytes = part.exists() ? part.length() : 0;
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

    private void openItemMenu(int position) {
        if (position < 0 || position >= items.size()) return;
        final DownloadStore.Item item = items.get(position);
        boolean active = DownloadState.isRunning() && item.id.equals(DownloadState.activeItemId);
        String status = active ? DownloadStore.STATUS_DOWNLOADING : item.status;
        final List<String> actions = new ArrayList<String>();
        final List<Integer> codes = new ArrayList<Integer>();
        if (DownloadStore.STATUS_DOWNLOADING.equals(status)) {
            actions.add("Pause download");
            codes.add(ACT_PAUSE);
            actions.add("Cancel download…");
            codes.add(ACT_CANCEL);
        } else if (DownloadStore.STATUS_QUEUED.equals(status)) {
            actions.add("Start now");
            codes.add(ACT_START);
            actions.add("Cancel download…");
            codes.add(ACT_CANCEL);
        } else if (DownloadStore.STATUS_PAUSED.equals(status)
                || DownloadStore.STATUS_ERROR.equals(status)) {
            actions.add("Resume download");
            codes.add(ACT_START);
            actions.add("Cancel download…");
            codes.add(ACT_CANCEL);
        } else {
            actions.add("Play (Open with…)");
            codes.add(ACT_PLAY);
            actions.add("Remove from list");
            codes.add(ACT_REMOVE);
        }
        new AlertDialog.Builder(this)
                .setTitle(item.name)
                .setItems(actions.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        int code = codes.get(which);
                        if (code == ACT_PAUSE) {
                            DownloadService.pauseToQueue = false;
                            DownloadService.pauseRequested = true;
                        } else if (code == ACT_START) {
                            startOrResumeItem(item);
                        } else if (code == ACT_CANCEL) {
                            confirmCancel(item);
                        } else if (code == ACT_PLAY) {
                            File f = item.finalFile();
                            if (!f.isFile()) {
                                Toast.makeText(MainActivity.this,
                                        "File not found — it may have been moved or deleted",
                                        Toast.LENGTH_LONG).show();
                            } else {
                                Intent i = new Intent(MainActivity.this, OpenWithActivity.class);
                                i.putExtra(OpenWithActivity.EXTRA_FILE, f.getAbsolutePath());
                                startActivity(i);
                            }
                        } else if (code == ACT_REMOVE) {
                            confirmRemove(item);
                        }
                    }
                })
                .setNegativeButton("Close", null)
                .show();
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
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Also delete the file from the drive?")
                .setMessage(msg)
                .setNeutralButton("Yes", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        if (!file.delete() && file.exists()) {
                            Toast.makeText(MainActivity.this,
                                    "Couldn't delete the file, so it's still in the list",
                                    Toast.LENGTH_LONG).show();
                            return;
                        }
                        for (File f : doomed) f.delete();
                        removeFromList(item);
                        Toast.makeText(MainActivity.this, "File deleted", Toast.LENGTH_SHORT).show();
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
        DownloadService.kickQueueIfIdle(this);
        refreshDownloadsUi();
    }

    private void startOrResumeItem(DownloadStore.Item item) {
        boolean running = DownloadState.isRunning();
        DownloadStore.queueForStart(this, item.id, true); // priority: next in queue
        DownloadStore.Item fresh = DownloadStore.find(this, item.id);
        if (fresh == null) return;
        if (running) {
            // Pause whatever is running and put it back in the queue; the service then
            // starts the next queued item (this one, because it now has top priority).
            DownloadService.pauseToQueue = true;
            DownloadService.pauseRequested = true;
            Toast.makeText(this, "Switching to " + fresh.name, Toast.LENGTH_SHORT).show();
        } else {
            DownloadService.startItem(this, fresh, null, false);
        }
        refreshDownloadsUi();
    }

    private void confirmCancel(final DownloadStore.Item item) {
        File part = item.partFile();
        long partLen = part.exists() ? part.length() : 0;
        String dest = StorageLabels.prettyPath(this, item.destDir);
        String msg = item.name + "\n\nThis will delete the partial file"
                + (partLen > 0 ? " (" + DownloadService.fmtSize2(partLen) + ")" : "")
                + " from " + dest + " and remove it from My Downloads.\n\n"
                + "You will not be able to resume it.";
        new AlertDialog.Builder(this)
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
        boolean active = DownloadState.isRunning() && item.id.equals(DownloadState.activeItemId);
        if (active) {
            // The service deletes the .part, removes the item and starts any queued item.
            DownloadService.cancelRequested = true;
        } else {
            try {
                item.partFile().delete();
            } catch (Exception ignored) {
            }
            DownloadStore.remove(this, item.id);
            DownloadService.kickQueueIfIdle(this);
        }
        refreshDownloadsUi();
    }

    // ------------------------------------------------------------------ Download This Stream

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == REQ_PICK && resultCode == RESULT_OK && data != null) {
            String path = data.getStringExtra(FolderPickerActivity.EXTRA_RESULT_PATH);
            if (path != null && currentStream != null) {
                prefs.edit().putString(PREF_DEST, path).apply();
                File target = new File(path,
                        DownloadService.sanitizeName(currentStream.fileName));
                if (target.exists()) {
                    new AlertDialog.Builder(this)
                            .setTitle("File already exists")
                            .setMessage(target.getName() + " is already in this folder.\n\nOverwrite it?")
                            .setPositiveButton("Overwrite", new DialogInterface.OnClickListener() {
                                @Override
                                public void onClick(DialogInterface dialog, int which) {
                                    proceedStart(path, true);
                                }
                            })
                            .setNegativeButton("Cancel", null)
                            .show();
                } else {
                    proceedStart(path, false);
                }
            } else if (currentStream == null) {
                Toast.makeText(this, "Nothing is playing in Stremio anymore",
                        Toast.LENGTH_SHORT).show();
            }
        }
    }

    private void proceedStart(String destDir, boolean overwrite) {
        if (currentStream == null) return;
        String safe = DownloadService.sanitizeName(currentStream.fileName);
        String subsJoined = "";
        if (currentStream.subtitles != null && !currentStream.subtitles.isEmpty()) {
            StringBuilder sj = new StringBuilder();
            for (int i = 0; i < currentStream.subtitles.size(); i++) {
                if (i > 0) sj.append('\n');
                sj.append(currentStream.subtitles.get(i));
            }
            subsJoined = sj.toString();
        }
        boolean running = DownloadState.isRunning();
        DownloadStore.Item existing = DownloadStore.findByHashIdx(this,
                currentStream.infoHash, currentStream.fileIdx);
        if (existing == null) {
            DownloadStore.Item it = new DownloadStore.Item();
            it.id = UUID.randomUUID().toString();
            it.hash = currentStream.infoHash;
            it.idx = currentStream.fileIdx;
            it.name = currentStream.fileName;
            it.size = currentStream.length;
            it.destDir = destDir;
            it.subs = subsJoined;
            it.addedAt = System.currentTimeMillis();
            it.status = DownloadStore.STATUS_QUEUED;
            it.note = "";
            DownloadStore.add(this, it);
            if (running) {
                Toast.makeText(this, "Added to My Downloads — queued. Select it there and choose "
                        + "Start now to switch to it immediately.", Toast.LENGTH_LONG).show();
            } else {
                DownloadService.startItem(this, it, null, overwrite);
            }
        } else {
            String oldDest = existing.destDir;
            File oldPart = new File(oldDest, safe + ".part");
            File newPart = new File(destDir, safe + ".part");
            String moveFrom = null;
            if (!overwrite && !destDir.equals(oldDest) && oldPart.isFile() && !newPart.exists()) {
                moveFrom = oldPart.getAbsolutePath();
            }
            DownloadStore.updateFields(this, existing.id, destDir, currentStream.fileName,
                    currentStream.length, subsJoined, true, running);
            DownloadStore.Item fresh = DownloadStore.find(this, existing.id);
            if (fresh != null && !running) {
                DownloadService.startItem(this, fresh, moveFrom, overwrite);
            } else if (running) {
                Toast.makeText(this, "Added to My Downloads — queued behind the current download",
                        Toast.LENGTH_LONG).show();
            }
        }
        refreshDownloadsUi();
    }
}
