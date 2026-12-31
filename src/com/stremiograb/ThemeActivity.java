package com.stremiograb;

import android.app.Activity;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.List;

/**
 * How the home screen looks. Opens as a choice between its two themes, and again for the one
 * that is chosen, for its pictures. See HomePictures.
 */
public class ThemeActivity extends Activity {
    /** Which theme's pictures to choose, or not there for the choice between the themes. */
    private static final String EXTRA_ART = "art";

    /** What each row of a theme chooses. */
    private static final int[] MODES = {HomePictures.NEWEST, HomePictures.LOCKED,
            HomePictures.CHOSEN, HomePictures.IMAGES};

    private final Button[] rows = new Button[MODES.length];
    private final ImageView[] posters = new ImageView[HomePictures.POSTERS];
    private ImageView artwork;
    private TextView about;
    private boolean themes, art;
    private boolean saving;
    private int explained;
    private volatile int previewing;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_theme);
        themes = !getIntent().hasExtra(EXTRA_ART);
        art = getIntent().getBooleanExtra(EXTRA_ART, false);
        about = (TextView) findViewById(R.id.th_about);
        artwork = (ImageView) findViewById(R.id.th_art);
        artwork.setClipToOutline(true);
        int[] pictures = {R.id.th_poster_1, R.id.th_poster_2, R.id.th_poster_3};
        for (int i = 0; i < posters.length; i++) {
            posters[i] = (ImageView) findViewById(pictures[i]);
            posters[i].setClipToOutline(true);
        }
        int[] ids = {R.id.th_1, R.id.th_2, R.id.th_3, R.id.th_4};
        for (int i = 0; i < rows.length; i++) {
            final int row = i;
            rows[i] = (Button) findViewById(ids[i]);
            rows[i].setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    if (themes) {
                        startActivity(new Intent(ThemeActivity.this, ThemeActivity.class)
                                .putExtra(EXTRA_ART, row == 1));
                    } else {
                        choose(MODES[row]);
                    }
                }
            });
            rows[i].setOnFocusChangeListener(new View.OnFocusChangeListener() {
                @Override
                public void onFocusChange(View v, boolean hasFocus) {
                    if (hasFocus) explain(row);
                }
            });
            OptionsActivity.followClicks(rows[i], new Runnable() {
                @Override
                public void run() {
                    explain(row);
                }
            });
        }
        for (int i = 2; themes && i < rows.length; i++) rows[i].setVisibility(View.GONE);
        ((TextView) findViewById(R.id.th_title)).setText(themes ? "Themes" : nameOf(art));
        ((TextView) findViewById(R.id.th_hint)).setText(themes ? "How the main screen looks"
                : "Which pictures to show. Choosing one also turns this theme on.");
        if (themes) {
            explained = Library.showsHomeArt(this) ? 1 : 0;
        } else {
            while (MODES[explained] != HomePictures.mode(this, art)) explained++;
        }
        rows[explained].requestFocus();
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        explain(explained); // it may have changed on the next screen
        rows[explained].requestFocus(); // a tap doesn't, but a remote may be in use by now
    }

    private static String nameOf(boolean art) {
        return art ? "Movie art behind" : "Your posters";
    }

    private void refresh() {
        boolean artInUse = Library.showsHomeArt(this);
        if (themes) {
            mark(rows[0], nameOf(false), !artInUse);
            mark(rows[1], nameOf(true), artInUse);
            return;
        }
        int mode = artInUse == art ? HomePictures.mode(this, art) : -1;
        String[] names = {"Newest from your Library",
                art ? "Lock in the current artwork" : "Lock in the current posters",
                "Choose from your Library…", art ? "Choose an image…" : "Choose images…"};
        for (int i = 0; i < rows.length; i++) mark(rows[i], names[i], mode == MODES[i]);
    }

    private static void mark(Button row, String text, boolean inUse) {
        row.setText(inUse ? "✓  " + text : text);
    }

    private void explain(int row) {
        explained = row;
        if (Build.VERSION.SDK_INT >= 26) { // where a remote starts after a tap
            for (int i = 0; i < rows.length; i++) rows[i].setFocusedByDefault(i == row);
        }
        if (themes) {
            boolean a = row == 1;
            about.setText(a ? "Wide artwork from a movie or show fills the background."
                    : "Three posters beside the buttons.");
            preview(a, HomePictures.mode(this, a));
            return;
        }
        int mode = MODES[row];
        if (mode == HomePictures.NEWEST) {
            about.setText("Changes by itself as you add videos.");
        } else if (mode == HomePictures.CHOSEN) {
            about.setText((art ? "Pick any movie or show. Its artwork stays"
                    : "Pick any three movies or shows. Their posters stay")
                    + " until you choose something else here.");
        } else if (mode == HomePictures.IMAGES) {
            about.setText(art ? "Pick any picture." : "Pick any three.");
        } else {
            about.setText((art ? "Keeps this artwork" : "Keeps these three")
                    + " until you choose something else here, even when you add or delete videos.");
        }
        preview(art, mode);
    }

    private void preview(final boolean art, final int mode) {
        final int id = ++previewing;
        final ImageView[] views = art ? new ImageView[]{artwork} : posters;
        new Thread(new Runnable() {
            @Override
            public void run() {
                List<File> files = HomePictures.get(ThemeActivity.this, art, mode);
                BitmapFactory.Options half = new BitmapFactory.Options();
                half.inSampleSize = 2;
                final Bitmap[] pictures = new Bitmap[views.length];
                for (int i = 0; i < pictures.length && id == previewing; i++) {
                    File f = files.get(i);
                    if (f != null) pictures[i] = BitmapFactory.decodeFile(f.getPath(), half);
                    if (pictures[i] == null) {
                        pictures[i] = BitmapFactory.decodeResource(getResources(),
                                HomePictures.classic(art, i));
                    }
                }
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (id != previewing) return; // another one is highlighted by now
                        for (int i = 0; i < views.length; i++) views[i].setImageBitmap(pictures[i]);
                        artwork.setVisibility(art ? View.VISIBLE : View.GONE);
                        findViewById(R.id.th_posters).setVisibility(art ? View.GONE : View.VISIBLE);
                    }
                });
            }
        }, "theme-preview").start();
    }

    private void choose(final int mode) {
        if (saving) return;
        if (mode == HomePictures.CHOSEN || mode == HomePictures.IMAGES) {
            startActivity(new Intent(this, ChooseActivity.class)
                    .putExtra(ChooseActivity.EXTRA_IMAGES, mode == HomePictures.IMAGES)
                    .putExtra(ChooseActivity.EXTRA_ART, art));
            return;
        }
        saving = true;
        new Thread(new Runnable() {
            @Override
            public void run() {
                String problem = null;
                try {
                    HomePictures.setMode(ThemeActivity.this, art, mode);
                    Library.setShowsHomeArt(ThemeActivity.this, art);
                } catch (IOException e) {
                    problem = e.getMessage();
                }
                final String failed = problem;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        saving = false;
                        if (isDestroyed()) return;
                        refresh();
                        explain(explained);
                        if (failed != null) {
                            Popup.toast(ThemeActivity.this, failed, Toast.LENGTH_LONG).show();
                        }
                    }
                });
            }
        }, "theme-choose").start();
    }
}
