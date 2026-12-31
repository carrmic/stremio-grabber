package com.stremiograb;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.TextView;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Asks which movie or show a video is, by poster and year: when one is saved that shares its name
 * with others ("King Kong") and nothing says which it is, or from the library to correct it. The
 * answer is kept with the title from Stremio, where the library looks for it.
 */
public class PickTitleActivity extends Activity {
    private static final String EXTRA_NAME = "name", EXTRA_SIZE = "size", EXTRA_SEARCH = "search",
            EXTRA_SHOW = "show", EXTRA_CURRENT = "current", EXTRA_PATH = "path";
    private static final int MOST = 24;

    private final List<SubtitleFinder.Title> titles = new ArrayList<SubtitleFinder.Title>();
    private final Map<String, Bitmap> posters = new HashMap<String, Bitmap>();
    private final Set<String> asked = new HashSet<String>(), missing = new HashSet<String>();
    private final ExecutorService loader = Executors.newFixedThreadPool(3);
    private String current;
    private GridView grid;
    private TextView hint;

    /** To ask about a video that is being saved. */
    static Intent forNew(Context ctx, StremioServer.StreamInfo si, StremioTitles.Note note) {
        VideoTitle v = VideoTitle.parse(si.fileName);
        return intent(ctx, si.fileName, si.length, note != null ? note.title : v.name,
                v.isEpisode(), null);
    }

    /** To correct one in the library. */
    static Intent forLibrary(Context ctx, File video) {
        return intent(ctx, video.getName(), Streams.sizeOf(video), Library.nameOf(ctx, video),
                Library.parse(ctx, video).isEpisode(), Library.idOf(ctx, video))
                .putExtra(EXTRA_PATH, video.getPath());
    }

    private static Intent intent(Context ctx, String fileName, long size, String search,
                                 boolean show, String current) {
        return new Intent(ctx, PickTitleActivity.class).putExtra(EXTRA_NAME, fileName)
                .putExtra(EXTRA_SIZE, size).putExtra(EXTRA_SEARCH, search)
                .putExtra(EXTRA_SHOW, show).putExtra(EXTRA_CURRENT, current);
    }

    /**
     * Whether to ask: several have this name, and neither the year nor the episode says which one
     * it is. Uses the network; false if that doesn't work.
     */
    static boolean isUnsure(Context ctx, StremioServer.StreamInfo si, StremioTitles.Note note) {
        StremioTitles.Note kept = StremioTitles.find(ctx, si.fileName, si.length);
        if (kept != null && !kept.id.isEmpty()) return false; // answered before
        VideoTitle v = VideoTitle.parse(si.fileName);
        // An episode without a number is found by its name, or not at all.
        if (note != null && !note.episode.isEmpty() && !v.isEpisode()) return false;
        try {
            String name = note != null ? note.title : v.name;
            List<SubtitleFinder.Title> found =
                    SubtitleFinder.search(v.isEpisode() ? "series" : "movie", name);
            if (sameName(found, name).size() < 2) return false;
            if (note != null) return SubtitleFinder.named(note, v, si.fileName) == null;
            return SubtitleFinder.certain(v, found) == null
                    && SubtitleFinder.byEpisodeName(v, found, si.fileName) == null;
        } catch (IOException e) {
            return false;
        }
    }

    private static List<SubtitleFinder.Title> sameName(List<SubtitleFinder.Title> found,
                                                       String name) {
        List<SubtitleFinder.Title> out = new ArrayList<SubtitleFinder.Title>();
        for (SubtitleFinder.Title t : found) {
            if (t.year > 0 && VideoTitle.key(t.name).equals(VideoTitle.key(name))) out.add(t);
        }
        return out;
    }

    private final BaseAdapter tiles = new BaseAdapter() {
        @Override
        public int getCount() {
            return titles.size();
        }

        @Override
        public Object getItem(int position) {
            return titles.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View old, ViewGroup parent) {
            View tile = old;
            if (tile == null) {
                tile = getLayoutInflater().inflate(R.layout.item_choose, parent, false);
                tile.findViewById(R.id.ch_picture).setClipToOutline(true);
            }
            SubtitleFinder.Title t = titles.get(position);
            ((ImageView) tile.findViewById(R.id.ch_picture)).setImageBitmap(posters.get(t.id));
            TextView none = (TextView) tile.findViewById(R.id.ch_none);
            none.setText("No poster found");
            none.setVisibility(missing.contains(t.id) ? View.VISIBLE : View.GONE);
            ((TextView) tile.findViewById(R.id.ch_name)).setText(t.label());
            TextView mark = (TextView) tile.findViewById(R.id.ch_number);
            mark.setText("✓");
            mark.setVisibility(t.id.equals(current) ? View.VISIBLE : View.GONE);
            load(t);
            return tile;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_choose);
        final String name = getIntent().getStringExtra(EXTRA_SEARCH);
        final boolean show = getIntent().getBooleanExtra(EXTRA_SHOW, false);
        current = getIntent().getStringExtra(EXTRA_CURRENT);
        ((TextView) findViewById(R.id.ch_title)).setText("Which " + name + " is this?");
        hint = (TextView) findViewById(R.id.ch_hint);
        hint.setText("Looking…");
        grid = (GridView) findViewById(R.id.ch_grid);
        grid.setNumColumns(6);
        grid.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View v, int position, long id) {
                StremioTitles.pick(PickTitleActivity.this, getIntent().getStringExtra(EXTRA_NAME),
                        getIntent().getLongExtra(EXTRA_SIZE, 0), titles.get(position));
                String path = getIntent().getStringExtra(EXTRA_PATH);
                if (path != null) {
                    Library.picked(PickTitleActivity.this, new File(path), titles.get(position));
                }
                setResult(RESULT_OK);
                finish();
            }
        });
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<SubtitleFinder.Title> all = new ArrayList<SubtitleFinder.Title>();
                String problem = null;
                try {
                    List<SubtitleFinder.Title> found =
                            SubtitleFinder.search(show ? "series" : "movie", name);
                    all.addAll(sameName(found, name));
                    // To correct a title, it may be one with a slightly different name.
                    for (SubtitleFinder.Title t : found) {
                        if (current != null && t.year > 0 && !all.contains(t)
                                && all.size() < MOST) all.add(t);
                    }
                    if (all.isEmpty()) problem = "Nothing found for “" + name + "”";
                } catch (IOException e) {
                    problem = "Couldn't look it up. Check the internet connection and try again.";
                }
                final String failed = problem;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!isDestroyed()) show(all, failed);
                    }
                });
            }
        }, "pick-title").start();
    }

    private void show(List<SubtitleFinder.Title> all, String failed) {
        hint.setText(failed != null ? failed : getIntent().getStringExtra(EXTRA_NAME) + "   ·   "
                + (current == null ? "Back skips this" : "Back changes nothing"));
        titles.addAll(all);
        grid.setAdapter(tiles);
        grid.requestFocus();
        int at = 0;
        for (int i = 0; i < titles.size(); i++) if (titles.get(i).id.equals(current)) at = i;
        grid.setSelection(at);
    }

    @Override
    protected void onDestroy() {
        loader.shutdownNow();
        super.onDestroy();
    }

    private void load(final SubtitleFinder.Title t) {
        if (!asked.add(t.id)) return;
        loader.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap b = null;
                if (t.poster.startsWith("https://")) {
                    try {
                        byte[] small = SubtitleFinder.get(t.poster, 1024 * 1024);
                        b = BitmapFactory.decodeByteArray(small, 0, small.length);
                    } catch (IOException ignored) {
                        // Shown without one.
                    }
                }
                final Bitmap found = b;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (found == null) missing.add(t.id);
                        else posters.put(t.id, found);
                        tiles.notifyDataSetChanged();
                    }
                });
            }
        });
    }
}
