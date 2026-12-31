package com.stremiograb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Typeface;
import android.graphics.Color;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextUtils;
import android.text.style.AbsoluteSizeSpan;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.text.style.TypefaceSpan;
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
import android.util.LruCache;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * In-app folder browser for Android TV: lets the user pick any folder on internal storage
 * or a connected USB drive as the download destination. Direct file access is used, so the
 * app needs the "All files access" permission on Android 11+.
 */
public class FolderPickerActivity extends Activity {
    public static final String EXTRA_RESULT_PATH = "path";
    public static final String EXTRA_MODE = "mode";
    public static final String MODE_BROWSE = "browse";
    /** Browse, but listing the downloaded videos from every folder instead of one folder. */
    public static final String MODE_LIBRARY = "library";
    /** Browse, but only for a picture, which is the result. */
    public static final String MODE_IMAGE = "image";
    private static final String PREFS = "stremiograb";
    private static final String PREF_DEST = "last_dest_dir";
    private static final String PREF_BROWSE_DIR = "last_browse_dir";
    private static final String PREF_IMAGE_DIR = "last_image_dir";

    private static class Row {
        static final int ROOT = 0, UP = 1, DIR = 2, INFO = 3, FILE = 4;
        final int type;
        final File dir; // directory, or the file itself for FILE rows
        String detail; // small text under the name
        boolean unavailable; // a library video whose drive is unplugged
        Library.Video video; // only in the library
        long left, length; // where it was left and how long it is, if both are known
        boolean finished; // watched to the end

        Row(int type, File dir) {
            this.type = type;
            this.dir = dir;
        }
    }

    private ListView list;
    private TextView pathView, freeView, titleView, hintView;
    private Button btnSelect, btnUp, btnNew, btnGrant;
    private boolean browseMode = false;
    private boolean libraryMode = false; // always with browseMode
    private boolean imageMode = false; // always with browseMode
    private volatile int previewing;
    private final ExecutorService previews = Executors.newSingleThreadExecutor();
    private final LruCache<String, Bitmap> posters = new LruCache<String, Bitmap>(24 * 1024 * 1024) {
        @Override
        protected int sizeOf(String key, Bitmap b) {
            return b.getByteCount();
        }
    };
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

        libraryMode = MODE_LIBRARY.equals(getIntent().getStringExtra(EXTRA_MODE));
        imageMode = MODE_IMAGE.equals(getIntent().getStringExtra(EXTRA_MODE));
        browseMode = libraryMode || imageMode || MODE_BROWSE.equals(getIntent().getStringExtra(EXTRA_MODE));
        hintView.setText("Up/down to move · OK opens a folder · Right jumps to the buttons · Back closes · Go up with UP or the Up row");
        if (browseMode) {
            titleView.setText("Open a file");
            hintView.setText("OK opens a folder or file · Hold OK for other players, subtitles or delete · Right jumps to UP · Back closes the browser · Go up with UP or the Up row");
            btnNew.setVisibility(View.GONE);
            btnSelect.setVisibility(View.GONE);
        }
        if (imageMode) {
            titleView.setText(imageTitle());
            hintView.setText("OK opens a folder or picks an image · Right jumps to UP · Back returns · Go up with UP or the Up row");
            findViewById(R.id.image_preview).setVisibility(View.VISIBLE);
            freeView.setVisibility(View.INVISIBLE);
            list.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override
                public void onItemSelected(AdapterView<?> p, View v, int position, long id) {
                    previewImage(position);
                }

                @Override
                public void onNothingSelected(AdapterView<?> p) {
                    previewImage(-1);
                }
            });
        }
        if (libraryMode) {
            titleView.setText("Library");
            hintView.setText("Hold OK for options");
            btnUp.setVisibility(View.GONE);
            btnUp.setEnabled(false);
            freeView.setVisibility(View.GONE); // leaves room for another row
            // The panel beside the list is about whichever video is highlighted.
            list.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
                @Override
                public void onItemSelected(AdapterView<?> p, View v, int position, long id) {
                    showDetails(position);
                }

                @Override
                public void onNothingSelected(AdapterView<?> p) {
                }
            });
        }

        adapter = new ArrayAdapter<String>(this, R.layout.item_row, new ArrayList<String>()) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                if (convertView == null) {
                    convertView = getLayoutInflater().inflate(R.layout.item_row, parent, false);
                }
                TextView tv = (TextView) convertView.findViewById(R.id.row_text);
                String text = getItem(position);
                tv.setText(text);
                ImageView icon = (ImageView) convertView.findViewById(R.id.row_icon);
                int colorRes = R.color.text_primary;
                int iconRes = 0;
                String detail = null;
                if (position >= 0 && position < rows.size()) {
                    Row r = rows.get(position);
                    // Files can only be opened when browsing; the folder picker dims them.
                    if (r.type == Row.INFO || (r.type == Row.FILE && !browseMode)
                            || r.unavailable) {
                        colorRes = R.color.text_muted;
                    }
                    iconRes = iconFor(r);
                    detail = r.detail;
                }
                TextView small = (TextView) convertView.findViewById(R.id.row_detail);
                small.setText(markStream(detail));
                small.setVisibility(detail == null ? View.GONE : View.VISIBLE);
                tv.setTextColor(getContext().getResources().getColor(colorRes));
                Row w = position >= 0 && position < rows.size() ? rows.get(position) : null;
                boolean watched = w != null && (w.finished || w.length > 0);
                View bar = convertView.findViewById(R.id.row_watched);
                bar.setVisibility(watched ? View.VISIBLE : View.GONE);
                // Without the small text in between, it would touch the name.
                bar.setPadding(0, detail != null ? 0
                        : Math.round(5 * getResources().getDisplayMetrics().density), 0, 0);
                // Makes room for the bar, so that these rows are no taller than the others.
                tv.setIncludeFontPadding(!watched);
                small.setIncludeFontPadding(!watched);
                if (watched) {
                    ((ProgressBar) convertView.findViewById(R.id.row_bar))
                            .setProgress(w.finished ? 1000 : (int) (1000 * w.left / w.length));
                    ((TextView) convertView.findViewById(R.id.row_time)).setText(w.finished ? "Watched"
                            : PlayPositions.clock(w.left) + " / " + PlayPositions.clock(w.length));
                }
                Bitmap poster = libraryMode && position >= 0 && position < rows.size()
                        ? posterOf(rows.get(position)) : null;
                if (poster != null) icon.setImageBitmap(poster);
                else icon.setImageResource(iconRes);
                if (libraryMode) sizeForPoster(icon, poster != null);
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
                if (r.unavailable) {
                    Popup.toast(FolderPickerActivity.this,
                            "Plug in its drive to play this", Toast.LENGTH_LONG).show();
                    return;
                }
                if (r.type == Row.UP) {
                    if (r.dir == null) showRoots();
                    else enterDir(r.dir);
                } else if (r.type == Row.ROOT) {
                    currentRoot = r.dir;
                    enterDir(r.dir);
                } else if (r.type == Row.DIR && r.dir != null) {
                    enterDir(r.dir);
                } else if (r.type == Row.FILE && r.dir != null && browseMode) {
                    if (imageMode) {
                        setResult(RESULT_OK, new Intent().putExtra(EXTRA_RESULT_PATH,
                                r.dir.getAbsolutePath()));
                        finish();
                    } else {
                        openFile(r.dir, true);
                    }
                }
                // In the download-folder picker, FILE rows are informational only.
            }
        });

        if (browseMode && !imageMode) {
            // Holding OK on a file or folder opens its options.
            list.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
                @Override
                public boolean onItemLongClick(AdapterView<?> parent, View view, int position,
                                               long id) {
                    if (position < 0 || position >= rows.size()) return false;
                    Row r = rows.get(position);
                    if (r.dir == null) return false;
                    if (r.unavailable) openUnavailableMenu(r.dir);
                    else if (r.type == Row.FILE) openFileMenu(r.dir);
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

    private Bitmap posterOf(Row r) {
        File file = r.video == null ? null : r.video.poster;
        if (file == null) return null;
        // A video gets another poster in the same file when another title is picked for it.
        String key = file.getName() + " " + file.lastModified() + " " + file.length();
        Bitmap b = posters.get(key);
        if (b == null) {
            BitmapFactory.Options o = new BitmapFactory.Options();
            o.inPreferredConfig = Bitmap.Config.RGB_565;
            b = BitmapFactory.decodeFile(file.getPath(), o);
            if (b != null) {
                b.setHasMipMap(true); // smoother as the list's small pictures
                posters.put(key, b);
            }
        }
        return b;
    }

    /** Library rows leave room for a poster, so the ones without line up with the rest. */
    private void sizeForPoster(ImageView icon, boolean hasPoster) {
        float dp = getResources().getDisplayMetrics().density;
        ViewGroup.LayoutParams p = icon.getLayoutParams();
        p.width = Math.round(30 * dp);
        p.height = Math.round(45 * dp);
        icon.setLayoutParams(p);
        int pad = hasPoster ? 0 : Math.round(3 * dp);
        icon.setPadding(pad, pad, pad, pad);
        icon.setScaleType(hasPoster ? ImageView.ScaleType.CENTER_CROP
                : ImageView.ScaleType.FIT_CENTER);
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

    private final Runnable reload = new Runnable() {
        @Override
        public void run() {
            if (isFinishing() || isDestroyed()) return;
            if (libraryMode) reloadInPlace();
            else refreshWatched();
        }
    };

    /** Where a video was left in Stremio can arrive just after this screen is back. */
    private final SharedPreferences.OnSharedPreferenceChangeListener leftOff =
            new SharedPreferences.OnSharedPreferenceChangeListener() {
                @Override
                public void onSharedPreferenceChanged(SharedPreferences p, String key) {
                    list.removeCallbacks(reload); // several can come at once
                    list.post(reload);
                }
            };

    @Override
    protected void onPause() {
        if (showsWatched()) PlayPositions.listen(this, leftOff, false);
        super.onPause();
    }

    @Override
    protected void onResume() {
        super.onResume();
        if (showsWatched()) PlayPositions.listen(this, leftOff, true);
        if (hasFileAccess()) {
            grantView.setVisibility(View.GONE);
            pickerView.setVisibility(View.VISIBLE);
            if (libraryMode) {
                reloadInPlace();
                Library.lookUpMissing(this, new Runnable() {
                    @Override
                    public void run() {
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                if (!isFinishing() && !isDestroyed()) reloadInPlace();
                            }
                        });
                    }
                });
            } else if (!initialized) {
                initialized = true;
                buildRoots();
                String last;
                if (browseMode) {
                    // Browse files has its own memory of the last place it was used.
                    String lb = prefs.getString(imageMode ? PREF_IMAGE_DIR : PREF_BROWSE_DIR,
                            imageMode ? "" : null);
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
            } else if (showsWatched()) {
                refreshWatched(); // back from a player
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
        Popup.toast(this, "Open Settings → Apps → Special app access → All files access",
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
            prefs.edit().putString(imageMode ? PREF_IMAGE_DIR : PREF_BROWSE_DIR, "").apply();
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
            prefs.edit().putString(imageMode ? PREF_IMAGE_DIR : PREF_BROWSE_DIR,
                    dir.getAbsolutePath()).apply();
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

        if (browseMode && !imageMode) SubtitleFinder.adoptLegacyInFolder(dir);
        File[] fs = dir.listFiles();
        List<File> dirs = new ArrayList<File>();
        List<File> files = new ArrayList<File>();
        if (fs != null) {
            for (File f : fs) {
                if (f.getName().startsWith(".")) continue;
                if (f.isDirectory()) dirs.add(f);
                else if (f.isFile() && (!imageMode || HomeImages.isPicture(f.getName()))) {
                    files.add(f);
                }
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
            Row r = new Row(Row.FILE, f);
            if (showsWatched()) addWatched(r);
            rows.add(r);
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
            labels.add(imageMode ? "No images or folders here"
                    : "(Empty folder — you can download right here)");
        }

        setLabels(labels);
        pathView.setText(StorageLabels.prettyPath(this, dir.getAbsolutePath()));
        freeView.setText("Free space: " + DownloadService.fmtSize(dir.getUsableSpace()));
        btnSelect.setEnabled(true);
        btnUp.setEnabled(true);
        btnNew.setEnabled(true);
        list.requestFocus();
    }

    /** Not when picking a picture or a folder to download to. */
    private boolean showsWatched() {
        return browseMode && !imageMode;
    }

    private void addWatched(Row r) {
        if (!libraryMode && !SubtitleMatcher.isVideo(r.dir.getName())) return;
        long[] watched = PlayPositions.watched(this, r.dir);
        r.left = watched[0];
        r.length = watched[1];
        r.finished = watched[2] != 0;
    }

    /** Only the times: the folder isn't read again, and the list stays where it is. */
    private void refreshWatched() {
        for (Row r : rows) {
            if (r.type == Row.FILE) addWatched(r);
        }
        adapter.notifyDataSetChanged();
    }

    private void showLibrary() {
        rows.clear();
        List<String> labels = new ArrayList<String>();
        for (Library.Video v : Library.list(this)) {
            Row r = new Row(Row.FILE, v.file);
            r.unavailable = !v.available;
            r.video = v;
            addWatched(r);
            r.detail = v.where + "   •   " + (v.available
                    ? DownloadService.fmtSize2(Streams.sizeOf(v.file)) : "drive not connected");
            rows.add(r);
            labels.add(v.title);
        }
        pathView.setText(rows.isEmpty() ? "" : plural(rows.size(), "video"));
        if (rows.isEmpty()) {
            rows.add(new Row(Row.INFO, null));
            labels.add("Nothing here yet. Videos you download and streams you add show up here.");
        }
        setLabels(labels);
        list.requestFocus();
    }

    private void showDetails(int position) {
        Row r = position >= 0 && position < rows.size() ? rows.get(position) : null;
        View panel = findViewById(R.id.details);
        if (r == null || r.video == null) {
            panel.setVisibility(View.GONE);
            return;
        }
        panel.setVisibility(View.VISIBLE);
        Library.Video v = r.video;
        Bitmap poster = posterOf(r);
        ImageView picture = (ImageView) findViewById(R.id.details_poster);
        picture.setImageBitmap(poster);
        picture.setVisibility(poster == null ? View.GONE : View.VISIBLE);

        StringBuilder facts = new StringBuilder();
        String length = v.details.optString("runtime"), quality = PlayPositions.quality(this, v.file);
        String both = length.isEmpty() || quality.isEmpty() ? length + quality
                : length + "  •  " + quality;
        for (String f : new String[]{both,
                v.details.has("rating") ? "IMDb " + v.details.optString("rating") : "",
                v.details.optString("genres")}) {
            if (!f.isEmpty()) facts.append(facts.length() == 0 ? "" : "\n").append(f);
        }
        String about = v.details.optString("about");
        if (about.isEmpty()) about = v.file.getName() + "\n\n" + r.detail;
        setOrHide(R.id.details_title, Library.titleOf(v));
        setOrHide(R.id.details_episode, v.details.optString("episode"));
        setOrHide(R.id.details_facts, facts.toString());
        setOrHide(R.id.details_about, about);
    }

    /** With the supported types after it, smaller. */
    private CharSequence imageTitle() {
        String title = "Browse for an image";
        SpannableString s = new SpannableString(title + "    "
                + TextUtils.join(", ", HomeImages.types()));
        int from = title.length(), to = s.length(), how = Spanned.SPAN_EXCLUSIVE_EXCLUSIVE;
        s.setSpan(new AbsoluteSizeSpan(16, true), from, to, how);
        s.setSpan(new TypefaceSpan("sans-serif"), from, to, how);
        s.setSpan(new ForegroundColorSpan(getResources().getColor(R.color.text_secondary)),
                from, to, how);
        return s;
    }

    /** The highlighted picture, beside the list. */
    private void previewImage(int position) {
        final int id = ++previewing;
        final Row r = position >= 0 && position < rows.size() ? rows.get(position) : null;
        final ImageView preview = (ImageView) findViewById(R.id.image_preview);
        if (r == null || r.type != Row.FILE) {
            preview.setImageBitmap(null);
            return;
        }
        previews.execute(new Runnable() {
            @Override
            public void run() {
                if (id != previewing) return; // moved on already
                final Bitmap b = HomeImages.decode(FolderPickerActivity.this,
                        new HomeImages.Image("", r.dir, 0), 480, 480);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (id == previewing) preview.setImageBitmap(b);
                    }
                });
            }
        });
    }

    @Override
    protected void onDestroy() {
        previews.shutdownNow();
        super.onDestroy();
    }

    private void setOrHide(int id, CharSequence text) {
        TextView t = (TextView) findViewById(id);
        t.setText(text);
        t.setVisibility(text.length() == 0 ? View.GONE : View.VISIBLE);
    }

    /** Colors "Streams" in "Streams from the internet", to tell it from others' folders. */
    private CharSequence markStream(String detail) {
        if (detail == null || !detail.startsWith(Library.STREAMS)) return detail;
        SpannableString s = new SpannableString(detail);
        int end = Library.STREAMS.indexOf(' ');
        s.setSpan(new ForegroundColorSpan(getResources().getColor(R.color.stream_line)),
                0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        s.setSpan(new StyleSpan(Typeface.BOLD), 0, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return s;
    }

    /** All that can be done with a video while its drive is unplugged. */
    private void openUnavailableMenu(final File file) {
        new Popup(this).danger(DialogInterface.BUTTON_NEGATIVE)
                .setTitle(file.getName())
                .setMessage("Its drive isn't connected.")
                .setNegativeButton("Remove from library", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        Library.remove(FolderPickerActivity.this, file);
                        reloadInPlace();
                    }
                })
                .setPositiveButton("Close", null)
                .show()
                .getButton(DialogInterface.BUTTON_POSITIVE).requestFocus();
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

    /**
     * Opens a file, first warning if it's a download that hasn't finished. Straight is without
     * asking which player, for videos.
     */
    private void openFile(final File file, final boolean straight) {
        if (file == null || !file.isFile()) return;
        String name = file.getName().toLowerCase();
        if (!name.endsWith(".part") && !name.endsWith(".moving")) {
            openWith(file, straight);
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
        new Popup(this)
                .setTitle(active ? "This is still downloading" : "This download isn't finished")
                .setMessage(msg)
                .setNegativeButton("Play anyway", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        openWith(file, straight);
                    }
                })
                .setPositiveButton("Cancel", null)
                .show()
                .getButton(DialogInterface.BUTTON_POSITIVE).requestFocus();
    }

    /** Opens our own "Open with" chooser, or the first player if straight. */
    private void openWith(File file, boolean straight) {
        Intent i = new Intent(this, OpenWithActivity.class);
        i.putExtra(OpenWithActivity.EXTRA_FILE, file.getAbsolutePath());
        i.putExtra(OpenWithActivity.EXTRA_STRAIGHT, straight);
        startActivity(i);
    }

    /** With the option to forget where the video was left before the last one, if it has that. */
    private static String[] withClear(String[] actions, String clear) {
        if (clear == null) return actions;
        List<String> all = new ArrayList<String>(Arrays.asList(actions));
        all.add(actions.length - 1, clear);
        return all.toArray(new String[0]);
    }

    private void clearWatched(File file) {
        PlayPositions.clear(this, file);
        Popup.toast(this, "Watched time cleared", Toast.LENGTH_SHORT).show();
    }

    private void openStreamMenu(final File file) {
        final String clear = PlayPositions.clearLabel(this, file);
        final String[] actions = withClear(new String[]{"Open with…", "Get subtitles…",
                "Add subtitle delay…", "Download Video File", "Pick the right title…",
                "Remove stream…"}, clear);
        new Popup(this).mainFirst(R.drawable.ic_play)
                .setTitle(file.getName())
                .setItems(actions, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which == 0) openFile(file, false);
                        else if (which == 1) getSubtitles(file);
                        else if (which == 2) addDelay(file);
                        else if (which == 3) {
                            startActivity(new Intent(FolderPickerActivity.this, MainActivity.class)
                                    .putExtra(MainActivity.EXTRA_STREAM, file.getPath()));
                        } else if (which == 4) pickTitle(file);
                        else if (which < actions.length - 1) clearWatched(file);
                        else confirmRemoveStream(file);
                    }
                })
                .show();
    }

    private void confirmRemoveStream(final File file) {
        new Popup(this).danger(DialogInterface.BUTTON_NEGATIVE)
                .setTitle("Remove this stream?")
                .setMessage(file.getName() + "\n\nIt will be taken out of your Library, with any "
                        + "subtitles saved for it. Downloaded videos aren't touched.")
                .setNegativeButton("Remove", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        Library.remove(FolderPickerActivity.this, file);
                        Popup.toast(FolderPickerActivity.this, "Stream removed",
                                Toast.LENGTH_SHORT).show();
                        reloadInPlace();
                    }
                })
                .setPositiveButton("Cancel", null)
                .show()
                // Start on Cancel so an extra OK press can't remove anything.
                .getButton(DialogInterface.BUTTON_POSITIVE).requestFocus();
    }

    private void openFileMenu(final File file) {
        if (Streams.is(file)) {
            openStreamMenu(file);
            return;
        }
        final boolean video = SubtitleMatcher.isVideo(file.getName());
        final boolean subtitle = SubtitleDelay.canAdjust(file.getName());
        final String clear = video ? PlayPositions.clearLabel(this, file) : null;
        final String[] actions = withClear(video && libraryMode
                ? new String[]{"Open with…", "Get subtitles…", "Add subtitle delay…",
                        "Pick the right title…", "Delete file…"}
                : video ? new String[]{"Open with…", "Get subtitles…", "Add subtitle delay…", "Delete file…"}
                : subtitle ? new String[]{"Open with…", "Add subtitle delay…", "Delete file…"}
                : new String[]{"Open with…", "Delete file…"}, clear);
        new Popup(this).mainFirst(video ? R.drawable.ic_play : 0)
                .setTitle(file.getName())
                .setItems(actions, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        if (which == 0) openFile(file, false);
                        else if (clear != null && which == actions.length - 2) clearWatched(file);
                        else if (video && which == 1) getSubtitles(file);
                        else if (libraryMode && which == 3) pickTitle(file);
                        else if (which < actions.length - 1) addDelay(file);
                        else confirmDelete(file);
                    }
                })
                .show();
    }

    /** The library is updated once this screen is back, see onResume. */
    private void pickTitle(File file) {
        startActivity(PickTitleActivity.forLibrary(this, file));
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
                Popup.toast(this, "This file is still downloading. Cancel it in Stream Grabber.",
                        Toast.LENGTH_LONG).show();
                return;
            }
            partial = true;
        }
        // A library lists only videos, so subtitles left behind there would never be seen.
        final List<File> doomed = new ArrayList<File>();
        doomed.add(file);
        if (libraryMode) {
            for (File sub : SubtitleMatcher.findSidecars(file)) {
                if (SubtitleMatcher.isNamedAfter(sub.getName(), file.getName())) doomed.add(sub);
            }
        }
        int subs = doomed.size() - 1;
        AlertDialog dialog = new Popup(this).danger(DialogInterface.BUTTON_NEGATIVE)
                .setTitle("Delete this file?")
                .setMessage(file.getName() + "\n" + DownloadService.fmtSize2(file.length())
                        + "  •  " + StorageLabels.prettyPath(this, file.getParent())
                        + (subs == 0 ? "\n\nIt" : "\n\nIt and its "
                                + (subs == 1 ? "subtitle file" : subs + " subtitle files"))
                        + " will be deleted for good. This can't be undone."
                        + (partial ? "\n\nIt's an unfinished download, so resuming it would start"
                                + " over from the beginning." : ""))
                .setNegativeButton("Delete", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        deleteFile(file, doomed);
                    }
                })
                .setPositiveButton("Cancel", null)
                .show();
        // Start on Cancel so an extra OK press can't delete anything.
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).requestFocus();
    }

    /** Deletes the file first; the rest (its subtitles) only go if that worked. */
    private void deleteFile(File file, List<File> doomed) {
        boolean gone = file.delete() || !file.exists();
        if (gone) {
            for (File f : doomed) f.delete();
            Library.remove(this, file);
        }
        Popup.toast(this, gone ? "File deleted" : "Couldn't delete the file",
                Toast.LENGTH_SHORT).show();
        if (gone) reloadInPlace();
    }

    /** Re-reads the current folder, staying at the same place in the list. */
    private void reloadInPlace() {
        if (currentDir == null && !libraryMode) return;
        int position = list.getSelectedItemPosition();
        if (libraryMode) {
            // Titles arriving can change the order, so stay on the same video.
            File on = position >= 0 && position < rows.size() ? rows.get(position).dir : null;
            View selected = list.getSelectedView();
            int top = selected == null ? 0 : selected.getTop() - list.getListPaddingTop();
            showLibrary();
            for (int i = 0; on != null && i < rows.size(); i++) {
                if (on.equals(rows.get(i).dir)) {
                    list.setSelectionFromTop(i, top);
                    showDetails(i); // the same row, but it may have new details
                    return;
                }
            }
        } else {
            enterDir(currentDir);
        }
        position = Math.max(0, Math.min(position, rows.size() - 1));
        if (position > 0) list.setSelection(position);
        if (libraryMode) showDetails(position);
    }

    private void openFolderMenu(final File dir) {
        new Popup(this)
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
            Popup.toast(this, "Android and your apps keep their data here, so it can't be deleted",
                    Toast.LENGTH_LONG).show();
            return;
        }
        boolean partial = false;
        String inside = canonical(dir) + File.separator;
        for (DownloadStore.Item it : DownloadStore.load(this)) {
            if (DownloadStore.STATUS_DONE.equals(it.status)
                    || !canonical(it.savedPart()).startsWith(inside)) continue;
            if (DownloadService.isActive(it.id)) {
                Popup.toast(this, "A download is saving into this folder. Cancel it in Stream"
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
        AlertDialog dialog = new Popup(this).danger(DialogInterface.BUTTON_NEGATIVE)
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
                Library.removeDeletedIn(FolderPickerActivity.this, dir);
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isFinishing() || isDestroyed()) return;
                        busy.dismiss();
                        Popup.toast(FolderPickerActivity.this, gone ? "Folder deleted"
                                : "Some of the folder couldn't be deleted", Toast.LENGTH_LONG).show();
                        reloadInPlace();
                    }
                });
            }
        }, "folder-delete").start();
    }

    private AlertDialog showBusy(String message) {
        AlertDialog d = Popup.busy(this, message);
        d.setCancelable(false);
        return d;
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
            Popup.toast(this, "Open a folder first, then press Download here",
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
            Popup.toast(this,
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
        et.setBackgroundResource(R.drawable.field_bg);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        et.setPadding(pad * 2 / 3, pad / 2, pad * 2 / 3, pad / 2);
        FrameLayout container = new FrameLayout(this);
        container.setPadding(pad, pad / 2, pad, 0);
        container.addView(et);

        new Popup(this)
                .setTitle("New folder in " + currentDir.getName())
                .setView(container)
                .setPositiveButton("Create", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        String n = et.getText().toString().trim();
                        if (n.length() == 0) return;
                        if (n.contains("/")) {
                            Popup.toast(FolderPickerActivity.this,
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
                            Popup.toast(FolderPickerActivity.this,
                                    "Could not create folder", Toast.LENGTH_SHORT).show();
                        }
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }
}
