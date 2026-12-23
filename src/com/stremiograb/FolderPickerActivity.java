package com.stremiograb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.Settings;
import android.system.Os;
import android.system.OsConstants;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * In-app folder browser for Android TV: lets the user pick any folder on internal storage
 * or a connected USB drive as the download destination. Direct file access is used, so the
 * app needs the "All files access" permission on Android 11+.
 */
public class FolderPickerActivity extends Activity {
    public static final String EXTRA_RESULT_PATH = "path";
    public static final String EXTRA_MODE = "mode";
    public static final String MODE_BROWSE = "browse";
    private static final String PREFS = "stremiograb";
    private static final String PREF_DEST = "last_dest_dir";
    private static final String PREF_BROWSE_DIR = "last_browse_dir";

    private static class Row {
        static final int ROOT = 0, UP = 1, DIR = 2, INFO = 3, FILE = 4;
        final int type;
        final File dir; // directory, or the file itself for FILE rows

        Row(int type, File dir) {
            this.type = type;
            this.dir = dir;
        }
    }

    private ListView list;
    private TextView pathView, freeView, titleView, hintView;
    private Button btnSelect, btnUp, btnNew, btnGrant;
    private boolean browseMode = false;
    private View pickerView, grantView;
    private final List<Row> rows = new ArrayList<Row>();
    private ArrayAdapter<String> adapter;
    private final List<Row> roots = new ArrayList<Row>();
    private final Set<String> seenRoots = new HashSet<String>();
    private File currentDir;
    private File currentRoot;
    private boolean showingRoots = true;
    private boolean initialized = false;
    private SharedPreferences prefs;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_picker);

        list = (ListView) findViewById(R.id.picker_list);
        pathView = (TextView) findViewById(R.id.picker_path);
        freeView = (TextView) findViewById(R.id.picker_free);
        titleView = (TextView) findViewById(R.id.picker_title);
        hintView = (TextView) findViewById(R.id.picker_hint);
        btnSelect = (Button) findViewById(R.id.btn_select);
        btnUp = (Button) findViewById(R.id.btn_up);
        btnNew = (Button) findViewById(R.id.btn_new_folder);
        btnGrant = (Button) findViewById(R.id.btn_grant_access);
        pickerView = findViewById(R.id.picker_main);
        grantView = findViewById(R.id.grant_view);
        prefs = getSharedPreferences(PREFS, MODE_PRIVATE);

        browseMode = MODE_BROWSE.equals(getIntent().getStringExtra(EXTRA_MODE));
        hintView.setText("Up/down to move · OK opens a folder · Right jumps to the buttons · Back closes · Go up with UP or the Up row");
        if (browseMode) {
            titleView.setText("Open a file");
            hintView.setText("OK opens a folder or file · Hold OK for subtitles or delete · Right jumps to UP · Back closes the browser · Go up with UP or the Up row");
            btnNew.setVisibility(View.GONE);
            btnSelect.setVisibility(View.GONE);
        }

        adapter = new ArrayAdapter<String>(this, R.layout.item_row, new ArrayList<String>()) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                if (convertView == null) {
                    convertView = getLayoutInflater().inflate(R.layout.item_row, parent, false);
                }
                TextView tv = (TextView) convertView.findViewById(R.id.row_text);
                tv.setText(getItem(position));
                ImageView icon = (ImageView) convertView.findViewById(R.id.row_icon);
                int colorRes = R.color.text_primary;
                int iconRes = 0;
                if (position >= 0 && position < rows.size()) {
                    Row r = rows.get(position);
                    // Files can only be opened when browsing; the folder picker dims them.
                    if (r.type == Row.INFO || (r.type == Row.FILE && !browseMode)) {
                        colorRes = R.color.text_muted;
                    }
                    iconRes = iconFor(r);
                }
                tv.setTextColor(getContext().getResources().getColor(colorRes));
                icon.setImageResource(iconRes);
                icon.setVisibility(iconRes == 0 ? View.GONE : View.VISIBLE);
                icon.setAlpha(colorRes == R.color.text_muted ? 0.6f : 1f);
                return convertView;
            }
        };
        list.setAdapter(adapter);

        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position < 0 || position >= rows.size()) return;
                Row r = rows.get(position);
                if (r.type == Row.INFO) return;
                if (r.type == Row.UP) {
                    if (r.dir == null) showRoots();
                    else enterDir(r.dir);
                } else if (r.type == Row.ROOT) {
                    currentRoot = r.dir;
                    enterDir(r.dir);
                } else if (r.type == Row.DIR && r.dir != null) {
                    enterDir(r.dir);
                } else if (r.type == Row.FILE && r.dir != null && browseMode) {
                    openFile(r.dir);
                }
                // In the download-folder picker, FILE rows are informational only.
            }
        });

        if (browseMode) {
            // Holding OK on a file or folder opens its options.
            list.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
                @Override
                public boolean onItemLongClick(AdapterView<?> parent, View view, int position,
                                               long id) {
                    if (position < 0 || position >= rows.size()) return false;
                    Row r = rows.get(position);
                    if (r.dir == null) return false;
                    if (r.type == Row.FILE) openFileMenu(r.dir);
                    else if (r.type == Row.DIR) openFolderMenu(r.dir);
                    else return false;
                    return true;
                }
            });
        }

        // D-pad shortcut: pressing RIGHT anywhere in the folder list jumps straight to the
        // action buttons at the bottom instead of walking down the whole list.
        list.setOnKeyListener(new View.OnKeyListener() {
            @Override
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                if (event.getAction() == KeyEvent.ACTION_DOWN
                        && keyCode == KeyEvent.KEYCODE_DPAD_RIGHT) {
                    if (!browseMode && btnSelect.isEnabled()) {
                        btnSelect.requestFocus();
                        return true;
                    }
                    if (browseMode && btnUp.isEnabled()) {
                        btnUp.requestFocus();
                        return true;
                    }
                }
                return false;
            }
        });
        // ...and pressing LEFT on the first button returns to the folder list.
        btnNew.setOnKeyListener(new View.OnKeyListener() {
            @Override
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                if (event.getAction() == KeyEvent.ACTION_DOWN
                        && keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                    list.requestFocus();
                    return true;
                }
                return false;
            }
        });
        btnUp.setOnKeyListener(new View.OnKeyListener() {
            @Override
            public boolean onKey(View v, int keyCode, KeyEvent event) {
                if (browseMode && event.getAction() == KeyEvent.ACTION_DOWN
                        && keyCode == KeyEvent.KEYCODE_DPAD_LEFT) {
                    list.requestFocus();
                    return true;
                }
                return false;
            }
        });

        btnSelect.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                selectCurrent();
            }
        });
        btnUp.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                navigateUp();
            }
        });
        btnNew.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                promptNewFolder();
            }
        });
        btnGrant.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                launchGrantSettings();
            }
        });
    }

    private int iconFor(Row r) {
        switch (r.type) {
            case Row.ROOT:
                return canonical(r.dir).equals(canonical(Environment.getExternalStorageDirectory()))
                        ? R.drawable.ic_type_storage : R.drawable.ic_type_usb;
            case Row.UP:
                return R.drawable.ic_type_up;
            case Row.DIR:
                return R.drawable.ic_type_folder;
            case Row.FILE:
                return FileIcons.iconFor(r.dir);
            default:
                return 0;
        }
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus && getCurrentFocus() == null) {
            if (grantView.getVisibility() == View.VISIBLE) {
                btnGrant.requestFocus();
            } else if (list.getVisibility() == View.VISIBLE) {
                list.requestFocus();
            }
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (hasFileAccess()) {
            grantView.setVisibility(View.GONE);
            pickerView.setVisibility(View.VISIBLE);
            if (!initialized) {
                initialized = true;
                buildRoots();
                String last;
                if (browseMode) {
                    // Browse files has its own memory of the last place it was used.
                    String lb = prefs.getString(PREF_BROWSE_DIR, null);
                    if (lb == null) {
                        // First time browsing: start at the latest download destination.
                        last = latestDownloadDir();
                        if (last == null) last = prefs.getString(PREF_DEST, null);
                    } else if (lb.isEmpty()) {
                        last = null; // last left at the Storage locations list
                    } else {
                        last = lb;
                    }
                } else {
                    // Destination picker: the folder last used/selected for a download.
                    last = prefs.getString(PREF_DEST, null);
                    String latest = latestDownloadDir();
                    if (latest != null) last = latest;
                }
                File lf = last != null ? new File(last) : null;
                File root = lf != null && lf.isDirectory() ? rootFor(lf) : null;
                if (lf != null && root != null) {
                    currentRoot = root;
                    enterDir(lf);
                    // Usually the next download goes to the same folder, so opening the picker
                    // there starts on "Download here". Moving between folders keeps focus in
                    // the list.
                    if (!browseMode) btnSelect.requestFocus();
                } else {
                    showRoots();
                }
            }
        } else {
            initialized = false;
            pickerView.setVisibility(View.INVISIBLE);
            grantView.setVisibility(View.VISIBLE);
            btnGrant.requestFocus();
        }
    }

    /** Destination folder of the most recent download item, if it still exists. */
    private String latestDownloadDir() {
        DownloadStore.Item newest = null;
        for (DownloadStore.Item it : DownloadStore.load(this)) {
            if (newest == null || it.addedAt >= newest.addedAt) newest = it;
        }
        if (newest != null && newest.destDir != null
                && new File(newest.destDir).isDirectory()) {
            return newest.destDir;
        }
        return null;
    }

    private boolean hasFileAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            return Environment.isExternalStorageManager();
        }
        return checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE)
                == android.content.pm.PackageManager.PERMISSION_GRANTED;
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
        Toast.makeText(this, "Open Settings → Apps → Special app access → All files access",
                Toast.LENGTH_LONG).show();
    }

    private static String canonical(File f) {
        try {
            return f.getCanonicalPath();
        } catch (Exception e) {
            return f.getAbsolutePath();
        }
    }

    private void addRoot(File dir, String label) {
        if (dir == null) return;
        String c = canonical(dir);
        if (!dir.isDirectory() || seenRoots.contains(c)) return;
        seenRoots.add(c);
        roots.add(new Row(Row.ROOT, dir));
        rootLabels.add(label);
    }

    private final List<String> rootLabels = new ArrayList<String>();

    private void buildRoots() {
        roots.clear();
        rootLabels.clear();
        seenRoots.clear();

        StorageManager sm = (StorageManager) getSystemService(Context.STORAGE_SERVICE);
        if (sm != null) {
            try {
                List<StorageVolume> vols = sm.getStorageVolumes();
                for (StorageVolume v : vols) {
                    File d = null;
                    try {
                        if (Build.VERSION.SDK_INT >= 30) d = v.getDirectory();
                    } catch (Exception ignored) {
                    }
                    if (d == null) {
                        if (v.isPrimary()) {
                            d = Environment.getExternalStorageDirectory();
                        } else {
                            String uuid = v.getUuid();
                            if (uuid != null) {
                                File f = new File("/storage/" + uuid);
                                if (f.isDirectory()) d = f;
                            }
                        }
                    }
                    if (d == null || !d.isDirectory()) continue;
                    String desc = null;
                    try {
                        desc = v.getDescription(this);
                    } catch (Exception ignored) {
                    }
                    String label;
                    if (v.isPrimary()) {
                        label = "Internal storage";
                    } else {
                        label = (desc != null && desc.trim().length() > 0)
                                ? desc.trim() : "External storage";
                    }
                    addRoot(d, label);
                }
            } catch (Exception ignored) {
            }
        }

        // Fallback / supplement: scan /storage for volumes StorageManager did not report.
        File storage = new File("/storage");
        File[] kids = storage.listFiles();
        if (kids != null) {
            List<File> extras = new ArrayList<File>();
            for (File k : kids) {
                String n = k.getName();
                if (n.equals("self") || n.equals("emulated") || !k.isDirectory()) continue;
                if (!seenRoots.contains(canonical(k))) extras.add(k);
            }
            Collections.sort(extras, new Comparator<File>() {
                @Override
                public int compare(File a, File b) {
                    return a.getName().compareToIgnoreCase(b.getName());
                }
            });
            for (File e : extras) addRoot(e, "USB / external storage");
        }

        File emu = Environment.getExternalStorageDirectory();
        if (emu != null && emu.isDirectory() && !seenRoots.contains(canonical(emu))) {
            addRoot(emu, "Internal storage");
        }
    }

    private File rootFor(File f) {
        String p = canonical(f);
        for (Row r : roots) {
            String rp = canonical(r.dir);
            if (p.equals(rp) || p.startsWith(rp + File.separator)) return r.dir;
        }
        return null;
    }

    private void setLabels(List<String> labels) {
        adapter.clear();
        for (String s : labels) adapter.add(s);
        adapter.notifyDataSetChanged();
        if (!rows.isEmpty()) list.setSelection(0);
    }

    private void showRoots() {
        showingRoots = true;
        currentDir = null;
        currentRoot = null;
        if (browseMode) {
            // Remember that Browse files was left at the drive list.
            prefs.edit().putString(PREF_BROWSE_DIR, "").apply();
        }
        rows.clear();
        List<String> labels = new ArrayList<String>();
        for (int i = 0; i < roots.size(); i++) {
            Row r = roots.get(i);
            String label = i < rootLabels.size() ? rootLabels.get(i) : "Storage";
            rows.add(r);
            labels.add(label + "   (" + DownloadService.fmtSize(r.dir.getUsableSpace()) + " free)");
        }
        if (rows.isEmpty()) {
            rows.add(new Row(Row.INFO, null));
            labels.add("No storage locations found.");
        }
        setLabels(labels);
        pathView.setText("Storage locations");
        freeView.setText("");
        btnSelect.setEnabled(false);
        btnUp.setEnabled(false);
        btnNew.setEnabled(false);
        list.requestFocus();
    }

    private void enterDir(File dir) {
        showingRoots = false;
        currentDir = dir;
        if (currentRoot == null) currentRoot = dir;
        if (browseMode) {
            prefs.edit().putString(PREF_BROWSE_DIR, dir.getAbsolutePath()).apply();
        }
        rows.clear();
        List<String> labels = new ArrayList<String>();

        if (!canonical(dir).equals(canonical(currentRoot))) {
            rows.add(new Row(Row.UP, dir.getParentFile()));
            labels.add("Up a folder");
        } else {
            rows.add(new Row(Row.UP, null));
            labels.add("Storage locations");
        }

        if (browseMode) SubtitleFinder.adoptLegacyInFolder(dir);
        File[] fs = dir.listFiles();
        List<File> dirs = new ArrayList<File>();
        List<File> files = new ArrayList<File>();
        if (fs != null) {
            for (File f : fs) {
                if (f.getName().startsWith(".")) continue;
                if (f.isDirectory()) dirs.add(f);
                else if (f.isFile()) files.add(f);
            }
        }
        Collections.sort(dirs, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
        Collections.sort(files, new Comparator<File>() {
            @Override
            public int compare(File a, File b) {
                return a.getName().compareToIgnoreCase(b.getName());
            }
        });
        // Folders first...
        for (File d : dirs) {
            rows.add(new Row(Row.DIR, d));
            labels.add(d.getName());
        }
        // ...then files, dimmed and informational only (with size; .part flagged).
        for (File f : files) {
            rows.add(new Row(Row.FILE, f));
            String extra = f.getName().toLowerCase().endsWith(".part")
                    ? "   •   partial download" : "";
            labels.add(f.getName() + "   —   "
                    + DownloadService.fmtSize2(f.length()) + extra);
        }
        if (fs == null) {
            rows.add(new Row(Row.INFO, null));
            labels.add("Can't read this folder — file access may be missing.");
        } else if (dirs.isEmpty() && files.isEmpty()) {
            rows.add(new Row(Row.INFO, null));
            labels.add("(Empty folder — you can download right here)");
        }

        setLabels(labels);
        pathView.setText(StorageLabels.prettyPath(this, dir.getAbsolutePath()));
        freeView.setText("Free space: " + DownloadService.fmtSize(dir.getUsableSpace()));
        btnSelect.setEnabled(true);
        btnUp.setEnabled(true);
        btnNew.setEnabled(true);
        list.requestFocus();
    }

    private void navigateUp() {
        if (showingRoots) return;
        if (currentDir != null && currentRoot != null
                && !canonical(currentDir).equals(canonical(currentRoot))) {
            File p = currentDir.getParentFile();
            if (p != null) {
                String cp = canonical(p);
                String cr = canonical(currentRoot);
                if (cp.equals(cr) || cp.startsWith(cr + File.separator)) {
                    enterDir(p);
                    return;
                }
            }
            enterDir(currentRoot);
        } else {
            showRoots();
        }
    }

    @Override
    public void onBackPressed() {
        // Back always closes the browser back to the previous screen. Use the UP button
        // or the "Up a folder" / "Storage locations" row to navigate up inside it.
        super.onBackPressed();
    }

    /** Opens a file, first warning if it's a download that hasn't finished. */
    private void openFile(final File file) {
        if (file == null || !file.isFile()) return;
        String name = file.getName().toLowerCase();
        if (!name.endsWith(".part") && !name.endsWith(".moving")) {
            openWith(file);
            return;
        }
        long size = 0;
        boolean active = false;
        for (DownloadStore.Item it : DownloadStore.load(this)) {
            if (!canonical(it.savedPart()).equals(canonical(file))) continue;
            size = it.size;
            active = DownloadService.isActive(it.id);
        }
        String have = DownloadService.fmtSize2(file.length());
        String msg = file.getName() + "\n\n" + (size > 0
                ? "Only " + have + " of " + DownloadService.fmtSize2(size)
                        + String.format(java.util.Locale.US, " (%.0f%%)",
                                Math.floor(file.length() * 100.0 / size)) + " is here"
                        + (active ? " so far" : "")
                : "Only the first " + have + " is here")
                + ", so it will freeze or stop partway through."
                + (active ? "" : "\n\nTo get the rest, resume it in Stream Grabber.");
        new AlertDialog.Builder(this)
                .setTitle(active ? "This is still downloading" : "This download isn't finished")
                .setMessage(msg)
                .setNegativeButton("Play anyway", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        openWith(file);
                    }
                })
                .setPositiveButton("Cancel", null)
                .show()
                .getButton(DialogInterface.BUTTON_POSITIVE).requestFocus();
    }

    /** Opens our own "Open with" chooser (Stremio first, then registered player apps). */
    private void openWith(File file) {
        Intent i = new Intent(this, OpenWithActivity.class);
        i.putExtra(OpenWithActivity.EXTRA_FILE, file.getAbsolutePath());
        startActivity(i);
    }

    private void openFileMenu(final File file) {
        final boolean video = SubtitleMatcher.isVideo(file.getName());
        final boolean subtitle = SubtitleDelay.canAdjust(file.getName());
        final String[] actions = video
                ? new String[]{"Open with…", "Get subtitles…", "Add subtitle delay…", "Delete file…"}
                : subtitle ? new String[]{"Open with…", "Add subtitle delay…", "Delete file…"}
                : new String[]{"Open with…", "Delete file…"};
        new AlertDialog.Builder(this)
                .setTitle(file.getName())
                .setItems(actions, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which == 0) openFile(file);
                        else if (video && which == 1) getSubtitles(file);
                        else if (which < actions.length - 1) addDelay(file);
                        else confirmDelete(file);
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private void getSubtitles(final File file) {
        SubtitlePicker.open(this, file, new Runnable() {
            @Override
            public void run() {
                // Keep the downloads list right if this video is still on it.
                for (DownloadStore.Item it : DownloadStore.load(FolderPickerActivity.this)) {
                    if (canonical(it.finalFile()).equals(canonical(file))) {
                        DownloadStore.noteIfDone(FolderPickerActivity.this, it.id,
                                "English subtitles added");
                    }
                }
                reloadInPlace(); // show the new subtitle file
            }
        });
    }

    private void addDelay(File file) {
        SubtitleDelayDialog.open(this, file, new Runnable() {
            @Override
            public void run() {
                reloadInPlace();
            }
        });
    }

    private void confirmDelete(final File file) {
        boolean partial = false;
        for (DownloadStore.Item it : DownloadStore.load(this)) {
            if (DownloadStore.STATUS_DONE.equals(it.status)
                    || !canonical(it.savedPart()).equals(canonical(file))) continue;
            if (DownloadService.isActive(it.id)) {
                Toast.makeText(this, "This file is still downloading. Cancel it in Stream Grabber.",
                        Toast.LENGTH_LONG).show();
                return;
            }
            partial = true;
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Delete this file?")
                .setMessage(file.getName() + "\n" + DownloadService.fmtSize2(file.length())
                        + "  •  " + StorageLabels.prettyPath(this, file.getParent())
                        + "\n\nIt will be deleted for good. This can't be undone."
                        + (partial ? "\n\nIt's an unfinished download, so resuming it would start"
                                + " over from the beginning." : ""))
                .setNegativeButton("Delete", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        deleteFile(file);
                    }
                })
                .setPositiveButton("Cancel", null)
                .show();
        // Start on Cancel so an extra OK press can't delete anything.
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).requestFocus();
    }

    private void deleteFile(File file) {
        boolean gone = file.delete() || !file.exists();
        Toast.makeText(this, gone ? "File deleted" : "Couldn't delete the file",
                Toast.LENGTH_SHORT).show();
        if (gone) reloadInPlace();
    }

    /** Re-reads the current folder, staying at the same place in the list. */
    private void reloadInPlace() {
        if (currentDir == null) return;
        int position = list.getSelectedItemPosition();
        enterDir(currentDir);
        if (position > 0) list.setSelection(Math.min(position, rows.size() - 1));
    }

    private void openFolderMenu(final File dir) {
        new AlertDialog.Builder(this)
                .setTitle(dir.getName())
                .setItems(new String[]{"Open", "Delete folder…"},
                        new DialogInterface.OnClickListener() {
                            @Override
                            public void onClick(DialogInterface dialog, int which) {
                                if (which == 0) enterDir(dir);
                                else prepareFolderDelete(dir);
                            }
                        })
                .setNegativeButton("Close", null)
                .show();
    }

    /** Checks the folder can go, then counts its contents for the confirmation. */
    private void prepareFolderDelete(final File dir) {
        if (canonical(dir).equals(canonical(new File(
                Environment.getExternalStorageDirectory(), "Android")))) {
            Toast.makeText(this, "Android and your apps keep their data here, so it can't be deleted",
                    Toast.LENGTH_LONG).show();
            return;
        }
        boolean partial = false;
        String inside = canonical(dir) + File.separator;
        for (DownloadStore.Item it : DownloadStore.load(this)) {
            if (DownloadStore.STATUS_DONE.equals(it.status)
                    || !canonical(it.savedPart()).startsWith(inside)) continue;
            if (DownloadService.isActive(it.id)) {
                Toast.makeText(this, "A download is saving into this folder. Cancel it in Stream"
                        + " Grabber first.", Toast.LENGTH_LONG).show();
                return;
            }
            partial |= it.savedPart().exists();
        }
        final boolean hasPartial = partial;
        final AlertDialog busy = showBusy("Checking what's in the folder…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                final long[] totals = new long[3]; // files, folders, bytes
                countContents(dir, totals);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        busy.dismiss();
                        confirmFolderDelete(dir, totals, hasPartial);
                    }
                });
            }
        }, "folder-count").start();
    }

    private void confirmFolderDelete(final File dir, long[] totals, boolean hasPartial) {
        String contents;
        if (totals[0] == 0 && totals[1] == 0) {
            contents = "The folder is empty.";
        } else {
            contents = "Everything inside goes with it: " + plural(totals[0], "file")
                    + (totals[1] > 0 ? " and " + plural(totals[1], "folder") : "")
                    + ", " + DownloadService.fmtSize2(totals[2]) + " in all.";
        }
        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Delete this folder?")
                .setMessage(StorageLabels.prettyPath(this, dir.getAbsolutePath())
                        + "\n\n" + contents
                        + "\n\nIt will be deleted for good. This can't be undone."
                        + (hasPartial ? "\n\nIt holds an unfinished download, so resuming that"
                                + " would start over from the beginning." : ""))
                .setNegativeButton("Delete", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        deleteFolder(dir);
                    }
                })
                .setPositiveButton("Cancel", null)
                .show();
        // Start on Cancel so an extra OK press can't delete anything.
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).requestFocus();
    }

    private void deleteFolder(final File dir) {
        final AlertDialog busy = showBusy("Deleting " + dir.getName() + "…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                final boolean gone = deleteTree(dir);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        busy.dismiss();
                        Toast.makeText(FolderPickerActivity.this, gone ? "Folder deleted"
                                : "Some of the folder couldn't be deleted", Toast.LENGTH_LONG).show();
                        reloadInPlace();
                    }
                });
            }
        }, "folder-delete").start();
    }

    private AlertDialog showBusy(String message) {
        return new AlertDialog.Builder(this).setMessage(message).setCancelable(false).show();
    }

    private static String plural(long n, String noun) {
        return n + " " + noun + (n == 1 ? "" : "s");
    }

    /** True for a link to somewhere else: remove the link, never what it points to. */
    private static boolean isLink(File f) {
        try {
            return OsConstants.S_ISLNK(Os.lstat(f.getPath()).st_mode);
        } catch (Exception e) {
            return false;
        }
    }

    private static void countContents(File dir, long[] totals) {
        File[] kids = dir.listFiles();
        if (kids == null) return;
        for (File f : kids) {
            if (f.isDirectory() && !isLink(f)) {
                totals[1]++;
                countContents(f, totals);
            } else {
                totals[0]++;
                totals[2] += f.length();
            }
        }
    }

    private static boolean deleteTree(File f) {
        if (f.isDirectory() && !isLink(f)) {
            File[] kids = f.listFiles();
            if (kids != null) {
                for (File k : kids) deleteTree(k);
            }
        }
        return f.delete() || !f.exists();
    }

    private void selectCurrent() {
        if (showingRoots || currentDir == null) {
            Toast.makeText(this, "Open a folder first, then press Download here",
                    Toast.LENGTH_SHORT).show();
            return;
        }
        File test = new File(currentDir, ".stremiograb_write_test");
        if (test.exists()) {
            try {
                test.delete();
            } catch (Exception ignored) {
            }
        }
        boolean ok;
        try {
            ok = test.createNewFile();
        } catch (Exception e) {
            ok = false;
        }
        if (ok) {
            try {
                test.delete();
            } catch (Exception ignored) {
            }
        }
        if (!ok) {
            Toast.makeText(this,
                    "Can't write to this folder — grant All-Files Access and try again",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (!browseMode) {
            // Only an actual selection updates the remembered download folder.
            prefs.edit().putString(PREF_DEST, currentDir.getAbsolutePath()).apply();
        }
        Intent res = new Intent();
        res.putExtra(EXTRA_RESULT_PATH, currentDir.getAbsolutePath());
        setResult(RESULT_OK, res);
        finish();
    }

    private void promptNewFolder() {
        if (showingRoots || currentDir == null) return;
        final EditText et = new EditText(this);
        et.setHint("Folder name");
        et.setSingleLine(true);
        et.setText("Stremio");
        et.setSelectAllOnFocus(true);
        int pad = (int) (20 * getResources().getDisplayMetrics().density);
        FrameLayout container = new FrameLayout(this);
        container.setPadding(pad, pad / 2, pad, 0);
        container.addView(et);

        new AlertDialog.Builder(this)
                .setTitle("New folder in " + currentDir.getName())
                .setView(container)
                .setPositiveButton("Create", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String n = et.getText().toString().trim();
                        if (n.length() == 0) return;
                        if (n.contains("/")) {
                            Toast.makeText(FolderPickerActivity.this,
                                    "Folder name can't contain /", Toast.LENGTH_SHORT).show();
                            return;
                        }
                        final File nf = new File(currentDir, n);
                        boolean made;
                        try {
                            made = nf.mkdirs() || nf.isDirectory();
                        } catch (Exception e) {
                            made = false;
                        }
                        if (made) {
                            enterDir(currentDir);
                            for (int i = 0; i < rows.size(); i++) {
                                Row r = rows.get(i);
                                if (r.type == Row.DIR && r.dir != null
                                        && r.dir.getName().equals(nf.getName())) {
                                    list.setSelection(i);
                                    break;
                                }
                            }
                        } else {
                            Toast.makeText(FolderPickerActivity.this,
                                    "Could not create folder", Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
}
