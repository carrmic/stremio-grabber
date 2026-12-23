package com.stremiograb;

import android.app.Activity;
import android.content.ClipData;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.util.Base64;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.net.URLEncoder;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.Deflater;

/**
 * Custom "Open with" chooser: always lists Stremio first (played in Stremio's own
 * internal ExoPlayer via its player deep link) followed by the apps registered for
 * the file's type. Nothing is ever saved as a default; this list is shown every time.
 */
public class OpenWithActivity extends Activity {
    public static final String EXTRA_FILE = "file";
    private static final String STREMIO_PKG = "com.stremio.one";
    private static final String VLC_PKG = "org.videolan.vlc";

    private File file;
    private ListView list;
    private final List<Item> items = new ArrayList<Item>();
    private ItemAdapter adapter;

    private static class Item {
        String label;
        String sub;
        Drawable icon;
        ResolveInfo resolveInfo; // null for Stremio row
        boolean stremio;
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
            Toast.makeText(this, "File not found", Toast.LENGTH_SHORT).show();
            finish();
            return;
        }

        TextView nameView = (TextView) findViewById(R.id.ow_file);
        nameView.setText(file.getName());
        list = (ListView) findViewById(R.id.ow_list);
        adapter = new ItemAdapter();
        list.setAdapter(adapter);
        list.setOnItemClickListener(new android.widget.AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(android.widget.AdapterView<?> parent, View view,
                                    int position, long id) {
                if (position < 0 || position >= items.size()) return;
                Item it = items.get(position);
                if (it.stremio) openInStremio();
                else openExternal(it.resolveInfo);
            }
        });

        buildItems();
    }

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

        // 1) Stremio first, always highlighted by default.
        Item stremio = new Item();
        stremio.label = "Stremio";
        stremio.sub = "Play in Stremio's built-in player";
        stremio.stremio = true;
        try {
            stremio.icon = pm.getApplicationIcon(STREMIO_PKG);
        } catch (Exception e) {
            stremio.icon = getResources().getDrawable(android.R.drawable.ic_media_play);
        }
        items.add(stremio);

        // 2) Other apps registered for this file type.
        Uri uri = LocalFileProvider.uriFor(file);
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
            if (pkg == null || !seenPackages.add(pkg)) continue;
            Item it = new Item();
            CharSequence lbl = null;
            try {
                lbl = ri.loadLabel(pm);
            } catch (Exception ignored) {
            }
            it.label = lbl != null ? lbl.toString() : pkg;
            it.sub = pkg;
            try {
                it.icon = ri.loadIcon(pm);
            } catch (Exception ignored) {
            }
            it.resolveInfo = ri;
            items.add(it);
        }
        adapter.notifyDataSetChanged();
        if (items.size() > 0) {
            list.requestFocus();
            list.setSelection(0);
        }
    }

    private void openInStremio() {
        try {
            String url = LocalStreamServer.publish(file);
            LocalStreamService.start(this, file);

            // Stremio's internal player deep link: stremio:///player/<token> where token is
            // base64( zlib( stream JSON ) ) (same encoding stremio-core produces).
            JSONObject stream = new JSONObject();
            stream.put("url", url);
            JSONArray subs = subtitlesJson();
            if (subs.length() > 0) stream.put("subtitles", subs);
            String token = Base64.encodeToString(zlibCompress(stream.toString().getBytes("UTF-8")),
                    Base64.NO_WRAP);
            String encoded = URLEncoder.encode(token, "UTF-8").replace("+", "%20");
            Intent i = new Intent(Intent.ACTION_VIEW, Uri.parse("stremio:///player/" + encoded));
            i.setPackage(STREMIO_PKG);
            // Launch Stremio in its own task so Back behaves normally and Grabber's task
            // isn't left with Stremio buried in it.
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
            finish();
        } catch (Exception e) {
            String msg = e.getMessage() == null ? e.toString() : e.getMessage();
            Toast.makeText(this, "Could not open in Stremio: " + msg, Toast.LENGTH_LONG).show();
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

    private void openExternal(ResolveInfo ri) {
        try {
            Uri uri = LocalFileProvider.uriFor(file);
            String mime = LocalFileProvider.mimeTypeFor(file);
            Intent i = new Intent(Intent.ACTION_VIEW);
            i.setDataAndType(uri, mime);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
            i.setClipData(ClipData.newRawUri("", uri));
            i.setComponent(new ComponentName(ri.activityInfo.packageName, ri.activityInfo.name));
            if (SubtitleMatcher.isVideo(file.getName())) {
                addSubtitles(i, ri.activityInfo.packageName);
            }
            grantUriPermission(ri.activityInfo.packageName, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(i);
            finish();
        } catch (Exception e) {
            Toast.makeText(this, "Could not open with that app", Toast.LENGTH_SHORT).show();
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
            i.putExtra("subtitles_location", files.get(0).getPath());
            return;
        }
        int n = Math.min(files.size(), 40);
        Uri[] uris = new Uri[n];
        String[] names = new String[n];
        for (int k = 0; k < n; k++) {
            uris[k] = LocalFileProvider.uriFor(files.get(k));
            names[k] = SubtitleMatcher.shortLabel(files.get(k).getName(), file.getName());
            grantUriPermission(pkg, uris[k], Intent.FLAG_GRANT_READ_URI_PERMISSION);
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
                        .inflate(R.layout.item_open_with, parent, false);
            }
            Item it = items.get(position);
            ImageView icon = (ImageView) convertView.findViewById(R.id.ow_icon);
            TextView name = (TextView) convertView.findViewById(R.id.ow_name);
            TextView sub = (TextView) convertView.findViewById(R.id.ow_sub);
            if (it.icon != null) icon.setImageDrawable(it.icon);
            else icon.setImageResource(android.R.drawable.ic_media_play);
            name.setText(it.label);
            sub.setText(it.sub);
            return convertView;
        }
    }
}
