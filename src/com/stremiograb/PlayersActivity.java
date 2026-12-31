package com.stremiograb;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.ListPopupWindow;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The "Open With players" options: which players are offered for a video, and in what order. Only
 * the hidden ones are saved, so newly installed players are offered by themselves.
 */
public class PlayersActivity extends Activity {
    private static final String HIDDEN = "hidden_players";
    private static final String FIXED = "players_fixed", ORDER = "players_order";
    private static final String[] SORTS = {"Last used", "Fixed (as shown)"};

    private List<ReturnActivity.Player> players = new ArrayList<ReturnActivity.Player>();
    private final PlayerAdapter adapter = new PlayerAdapter();
    private ListView list;
    private Button sort;
    private TextView about, hint;
    private String moving; // the package being moved, or null
    private int movedFrom;
    private boolean dropped; // OK is still down after putting a player down

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getSharedPreferences("options", Context.MODE_PRIVATE);
    }

    /** Packages. A copy, as Android's own set must not be changed. */
    static Set<String> hidden(Context ctx) {
        return new HashSet<String>(prefs(ctx).getStringSet(HIDDEN, new HashSet<String>()));
    }

    /** Whether players keep the order chosen here, rather than the one they were last used in. */
    static boolean isFixed(Context ctx) {
        return prefs(ctx).getBoolean(FIXED, false);
    }

    /** Packages in the chosen order. Players installed since then are missing. */
    static List<String> order(Context ctx) {
        return split(prefs(ctx).getString(ORDER, ""));
    }

    private static List<String> split(String packages) {
        return new ArrayList<String>(Arrays.asList(packages.split(",")));
    }

    /** Puts those in the list first, in its order, and leaves the others as they are. */
    private static void sortBy(List<ReturnActivity.Player> players, final List<String> order) {
        Collections.sort(players, new Comparator<ReturnActivity.Player>() {
            @Override
            public int compare(ReturnActivity.Player a, ReturnActivity.Player b) {
                return Integer.compare(rank(a), rank(b));
            }

            private int rank(ReturnActivity.Player p) {
                int i = order.indexOf(p.pkg);
                return i < 0 ? order.size() : i;
            }
        });
    }

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_players);
        about = (TextView) findViewById(R.id.pl_about);
        hint = (TextView) findViewById(R.id.pl_hint);
        sort = (Button) findViewById(R.id.pl_sort);
        sort.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                if (moving != null) drop();
                chooseSort();
            }
        });
        list = (ListView) findViewById(R.id.pl_list);
        list.setAdapter(adapter);
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                if (position < 0 || position >= players.size()) return;
                if (moving == null) {
                    change(players.get(position).pkg);
                } else { // only a mouse or a finger gets here, see dispatchKeyEvent
                    moveTo(position);
                    drop();
                }
            }
        });
        list.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
            @Override
            public boolean onItemLongClick(AdapterView<?> parent, View view, int position,
                                           long id) {
                if (moving == null && position >= 0 && position < players.size()) {
                    moving = players.get(position).pkg;
                    movedFrom = position;
                    refresh();
                }
                return true;
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        boolean opening = players.isEmpty(); // Android can't highlight an empty list
        players = ReturnActivity.installed(this, true);
        List<String> order = order(this);
        if (order.contains("")) { // never arranged, so start with the ones used most recently
            order = split(prefs(this).getString("last_player_file", "") + ","
                    + prefs(this).getString("last_player_stream", ""));
        }
        sortBy(players, order);
        refresh();
        if (opening) list.requestFocus();
    }

    @Override
    protected void onPause() {
        super.onPause();
        if (moving != null) drop();
    }

    private void refresh() {
        boolean fixed = isFixed(this);
        sort.setText("Sort:  " + (fixed ? "Fixed" : SORTS[0]));
        about.setText(fixed ? "Your videos open in the first player that is on"
                : "Your videos open in the player you used last");
        hint.setText(moving != null ? "Up and Down move it.  OK puts it down.  Back cancels."
                : "OK turns a player on or off in Grabber. Hold OK to move it. New players are "
                        + "added here by themselves.");
        adapter.notifyDataSetChanged();
    }

    private void chooseSort() {
        float dp = getResources().getDisplayMetrics().density;
        final ListPopupWindow menu = new ListPopupWindow(this);
        menu.setAnchorView(sort);
        menu.setModal(true);
        menu.setWidth(sort.getWidth());
        menu.setVerticalOffset(Math.round(4 * dp));
        menu.setBackgroundDrawable(getDrawable(R.drawable.dropdown_bg));
        menu.setListSelector(getDrawable(R.drawable.list_selector));
        final int now = isFixed(this) ? 1 : 0;
        menu.setAdapter(new ArrayAdapter<String>(this, R.layout.item_popup_left, SORTS) {
            @Override
            public View getView(int position, View old, ViewGroup parent) {
                TextView row = (TextView) super.getView(position, old, parent);
                row.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0,
                        position == now ? R.drawable.ic_check : 0, 0);
                return row;
            }
        });
        menu.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                menu.dismiss();
                if (position == 1) saveOrder();
                else prefs(PlayersActivity.this).edit().putBoolean(FIXED, false).apply();
                refresh();
            }
        });
        menu.show();
        menu.setSelection(now);
    }

    /** Keeps the players in the order shown. */
    private void saveOrder() {
        List<String> order = new ArrayList<String>();
        for (ReturnActivity.Player p : players) order.add(p.pkg);
        prefs(this).edit().putBoolean(FIXED, true).putString(ORDER, TextUtils.join(",", order))
                .apply();
    }

    /** While a player is being moved, the remote does nothing else. */
    @Override
    public boolean dispatchKeyEvent(KeyEvent e) {
        int key = e.getKeyCode();
        boolean ok = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER
                || key == KeyEvent.KEYCODE_NUMPAD_ENTER || key == KeyEvent.KEYCODE_BUTTON_A;
        boolean down = e.getAction() == KeyEvent.ACTION_DOWN;
        if (dropped && ok) {
            if (!down) dropped = false;
            return true;
        }
        if (moving == null) return super.dispatchKeyEvent(e);
        if (ok) {
            // The first press is still held down from picking it up.
            if (down && e.getRepeatCount() == 0) {
                dropped = true;
                drop();
            }
            return true;
        }
        switch (key) {
            case KeyEvent.KEYCODE_DPAD_UP:
            case KeyEvent.KEYCODE_DPAD_DOWN:
                if (down) moveTo(place() + (key == KeyEvent.KEYCODE_DPAD_UP ? -1 : 1));
                return true;
            case KeyEvent.KEYCODE_DPAD_LEFT:
            case KeyEvent.KEYCODE_DPAD_RIGHT:
                return true;
            case KeyEvent.KEYCODE_BACK:
            case KeyEvent.KEYCODE_ESCAPE:
                if (!down) {
                    moveTo(movedFrom);
                    moving = null;
                    refresh();
                }
                return true;
            default:
                return super.dispatchKeyEvent(e);
        }
    }

    /** Where the player being moved is now. */
    private int place() {
        for (int i = 0; i < players.size(); i++) if (players.get(i).pkg.equals(moving)) return i;
        return 0;
    }

    private void moveTo(int to) {
        int from = place();
        if (to == from || to < 0 || to >= players.size()) return;
        // Scrolls only as far as it takes to show the whole row.
        View row = list.getChildAt(from - list.getFirstVisiblePosition());
        View target = list.getChildAt(to - list.getFirstVisiblePosition());
        int height = row != null ? row.getHeight() : 0;
        int lowest = list.getHeight() - list.getPaddingTop() - list.getPaddingBottom() - height;
        int top = target != null ? target.getTop() - list.getPaddingTop() : to < from ? 0 : lowest;
        players.add(to, players.remove(from));
        adapter.notifyDataSetChanged();
        list.setSelectionFromTop(to, Math.max(0, Math.min(top, lowest)));
    }

    private void drop() {
        boolean moved = place() != movedFrom;
        moving = null;
        if (moved) {
            if (!isFixed(this)) {
                Popup.toast(this, "Sort is now Fixed", Toast.LENGTH_SHORT).show();
            }
            saveOrder();
        }
        refresh();
    }

    private void change(String pkg) {
        Set<String> hidden = hidden(this);
        if (!hidden.remove(pkg)) {
            int left = 0;
            for (ReturnActivity.Player p : players) if (!hidden.contains(p.pkg)) left++;
            if (left <= 1) {
                Popup.toast(this, "At least one player has to stay on", Toast.LENGTH_SHORT).show();
                return;
            }
            hidden.add(pkg);
        }
        prefs(this).edit().putStringSet(HIDDEN, hidden).apply();
        adapter.notifyDataSetChanged();
    }

    /** Some apps call their player something that doesn't say which app it is. */
    private String nameOf(ReturnActivity.Player p) {
        String app;
        try {
            app = String.valueOf(getPackageManager().getApplicationLabel(
                    getPackageManager().getApplicationInfo(p.pkg, 0)));
        } catch (Exception e) {
            return p.label;
        }
        return p.label.toLowerCase().contains(app.toLowerCase()) ? p.label
                : p.label + " (" + app + ")";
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
                v = LayoutInflater.from(PlayersActivity.this)
                        .inflate(R.layout.item_open_with, parent, false);
            }
            ReturnActivity.Player p = players.get(position);
            boolean on = !hidden(PlayersActivity.this).contains(p.pkg);
            ImageView icon = (ImageView) v.findViewById(R.id.ow_icon);
            if (p.icon != null) icon.setImageDrawable(p.icon);
            else icon.setImageResource(android.R.drawable.ic_media_play);
            icon.setAlpha(on ? 1f : 0.35f);
            TextView name = (TextView) v.findViewById(R.id.ow_name);
            name.setText(nameOf(p) + ":  " + (on ? "On" : "Off"));
            name.setAlpha(on ? 1f : 0.5f);
            boolean lifted = p.pkg.equals(moving);
            name.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0,
                    lifted ? R.drawable.ic_move : 0, 0);
            v.setBackgroundResource(lifted ? R.drawable.moving_row : 0);
            v.findViewById(R.id.ow_sub).setVisibility(View.GONE);
            return v;
        }
    }
}
