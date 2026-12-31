package com.stremiograb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.drawable.Drawable;
import android.net.Uri;
import android.os.Bundle;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.ImageView;
import android.widget.ListView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The "Return to Grabber" options: for each installed player, whether leaving it comes back to
 * this app or asks, separately for video files and streams. Everything is on until changed.
 */
public class ReturnActivity extends Activity {
    static final int ON = 0, OFF = 1, ASK = 2;
    private static final String[] MODES = {"On", "Off", "Ask"};
    private static final String[] KINDS = {"Video files", "Streams"};

    static class Player {
        String pkg, label;
        Drawable icon;
    }

    private List<Player> players = new ArrayList<Player>();
    private final PlayerAdapter adapter = new PlayerAdapter();

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("return_to_grabber", Context.MODE_PRIVATE);
    }

    private static String key(String pkg, boolean stream) {
        return pkg + (stream ? "|stream" : "|file");
    }

    static int mode(Context ctx, String pkg, boolean stream) {
        return prefs(ctx).getInt(key(pkg, stream), ON);
    }

    private String describe(Player p, boolean stream) {
        return KINDS[stream ? 1 : 0] + ":  " + MODES[mode(this, p.pkg, stream)];
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_return);
        ListView list = (ListView) findViewById(R.id.ret_list);
        list.setAdapter(adapter);
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position >= 0 && position < players.size()) choose(players.get(position));
            }
        });
        list.requestFocus();
    }

    /** Looked up each time, so newly installed players are here. */
    @Override
    protected void onResume() {
        super.onResume();
        players = installed(this, false);
        adapter.notifyDataSetChanged();
    }

    /** Every app that Open With has for videos, Stremio first. */
    static List<Player> installed(Context ctx, boolean homeScreens) {
        List<Player> players = new ArrayList<Player>();
        PackageManager pm = ctx.getPackageManager();
        Set<String> seen = new HashSet<String>();
        seen.add(ctx.getPackageName());
        seen.add(OpenWithActivity.STREMIO_PKG);
        Player stremio = new Player();
        stremio.pkg = OpenWithActivity.STREMIO_PKG;
        stremio.label = "Stremio";
        try {
            stremio.icon = pm.getApplicationIcon(stremio.pkg);
        } catch (PackageManager.NameNotFoundException ignored) {
        }
        players.add(stremio);
        // The same two kinds of address that OpenWithActivity hands to players.
        String[] addresses = {"content://com.stremiograb.files/video", "http://127.0.0.1:11470/video"};
        for (String address : addresses) {
            Intent probe = new Intent(Intent.ACTION_VIEW);
            probe.setDataAndType(Uri.parse(address), "video/*");
            for (ResolveInfo ri : pm.queryIntentActivities(probe,
                    PackageManager.MATCH_DEFAULT_ONLY)) {
                if (ri.activityInfo == null || !seen.add(ri.activityInfo.packageName)) continue;
                if (OpenWithActivity.isStandIn(ri.activityInfo.packageName)
                        || !homeScreens && isHomeScreen(pm, ri.activityInfo.packageName)) continue;
                Player p = new Player();
                p.pkg = ri.activityInfo.packageName;
                p.label = String.valueOf(ri.loadLabel(pm));
                p.icon = ri.loadIcon(pm);
                players.add(p);
            }
        }
        return players;
    }

    /** Stremio doesn't say when it is done with a video, so the helper has to notice. */
    private boolean needsHelper(Player p) {
        return isStremio(p) && !DelayHelper.isAllowed(this);
    }

    private static boolean isStremio(Player p) {
        return OpenWithActivity.STREMIO_PKG.equals(p.pkg);
    }

    private void offerHelper() {
        SetupPopup.show(this, SetupPopup.HELPER, "Stremio needs the helper",
                "It brings you back to Grabber when you leave a video.", "Not now", null, null);
    }

    /** Home screen apps can open videos too, but only to use one as the wallpaper. */
    private static boolean isHomeScreen(PackageManager pm, String pkg) {
        Intent home = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_HOME)
                .setPackage(pkg);
        return !pm.queryIntentActivities(home, 0).isEmpty();
    }

    private void choose(final Player p) {
        if (needsHelper(p)) {
            offerHelper();
            return;
        }
        final ArrayAdapter<String> rows = new ArrayAdapter<String>(this,
                R.layout.item_popup,
                new String[]{describe(p, false), describe(p, true)}) {
            @Override
            public String getItem(int position) {
                return describe(p, position == 1);
            }
        };
        AlertDialog d = new Popup(this)
                .setTitle("Return to Grabber from " + p.label)
                .setAdapter(rows, null)
                .setPositiveButton("Done", null)
                .show();
        // Set here because the builder's own listener closes the dialog on every press.
        d.getListView().setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                boolean stream = position == 1;
                int next = (mode(ReturnActivity.this, p.pkg, stream) + 1) % MODES.length;
                prefs(ReturnActivity.this).edit().putInt(key(p.pkg, stream), next).apply();
                rows.notifyDataSetChanged();
                adapter.notifyDataSetChanged();
            }
        });
    }

    private class PlayerAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return players.size();
        }

        @Override
        public Object getItem(int position) {
            return players.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View v, ViewGroup parent) {
            if (v == null) {
                v = LayoutInflater.from(ReturnActivity.this)
                        .inflate(R.layout.item_open_with, parent, false);
            }
            Player p = players.get(position);
            ImageView icon = (ImageView) v.findViewById(R.id.ow_icon);
            if (p.icon != null) icon.setImageDrawable(p.icon);
            else icon.setImageResource(android.R.drawable.ic_media_play);
            ((TextView) v.findViewById(R.id.ow_name)).setText(p.label);
            ((TextView) v.findViewById(R.id.ow_sub)).setText(
                    needsHelper(p) ? "Off, because the Stremio helper is off. Press OK to turn it on."
                            : describe(p, false) + "   •   " + describe(p, true)
                            + (isStremio(p) ? "   •   Uses the Stremio helper" : ""));
            return v;
        }
    }
}
