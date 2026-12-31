package com.stremiograb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.text.InputType;
import android.util.LruCache;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.GridView;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Picks the home screen's pictures: three posters, or one piece of wide artwork. They come from
 * the library, or are the ones in HomeImages, where more can be added by searching for a title or
 * browsing. The last one needed saves them and goes back.
 */
public class ChooseActivity extends Activity {
    static final String EXTRA_ART = "art";
    /** To choose from the pictures on this device rather than the library. */
    static final String EXTRA_IMAGES = "images";

    private static final String DELETE_HINT = " · Hold OK to delete one you added";

    private static final int REQ_BROWSE = 1;

    /** Always first among the pictures. */
    private static final Choice SEARCH = new Choice(null, null, null),
            BROWSE = new Choice(null, null, null);

    /** One of the library's videos, a picture, a title that was searched for, SEARCH or BROWSE. */
    private static final class Choice {
        final Library.Video video;
        final HomeImages.Image image;
        final SubtitleFinder.Title title;

        Choice(Library.Video video, HomeImages.Image image, SubtitleFinder.Title title) {
            this.video = video;
            this.image = image;
            this.title = title;
        }

        boolean isButton() {
            return this == SEARCH || this == BROWSE;
        }

        String name() {
            return this == SEARCH ? "Search by movie title…"
                    : this == BROWSE ? "Browse for an image…"
                    : title != null ? PosterSearch.nameOf(title)
                    : image != null ? image.name : Library.nameAndYearOf(video);
        }
    }

    private final List<Choice> choices = new ArrayList<Choice>();
    /** The pictures, while choices are the results of a search. Null otherwise. */
    private List<Choice> beforeSearch;
    private String lastSearch = "";
    /** Was browsed to before the pictures were listed. */
    private File early;
    private final List<Choice> picked = new ArrayList<Choice>();
    /** The ones whose picture has been looked for, found or not. */
    private final Set<Choice> asked = new HashSet<Choice>(), missing = new HashSet<Choice>();
    /** Some of them, as there may be hundreds. The rest are loaded again when they're in view. */
    private final LruCache<Choice, Bitmap> pictures = new LruCache<Choice, Bitmap>(60) {
        @Override
        protected void entryRemoved(boolean evicted, Choice c, Bitmap old, Bitmap now) {
            if (evicted) asked.remove(c);
        }
    };
    private final ExecutorService loader = Executors.newFixedThreadPool(3);
    private GridView grid;
    private TextView hint;
    private boolean art, images, saving;
    private int needed;

    private final BaseAdapter tiles = new BaseAdapter() {
        @Override
        public int getCount() {
            return choices.size();
        }

        @Override
        public Object getItem(int position) {
            return choices.get(position);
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
                View picture = tile.findViewById(R.id.ch_picture);
                picture.setClipToOutline(true);
                picture.getLayoutParams().height = Math.round((art ? 142 : 178)
                        * getResources().getDisplayMetrics().density);
            }
            Choice c = choices.get(position);
            Bitmap b = pictures.get(c);
            ImageView picture = (ImageView) tile.findViewById(R.id.ch_picture);
            picture.setScaleType(c.isButton() ? ImageView.ScaleType.CENTER
                    : ImageView.ScaleType.CENTER_CROP);
            if (c.isButton()) picture.setImageResource(c == SEARCH ? R.drawable.ic_search
                    : R.drawable.ic_browse);
            else picture.setImageBitmap(b);
            TextView none = (TextView) tile.findViewById(R.id.ch_none);
            none.setVisibility(missing.contains(c) ? View.VISIBLE : View.GONE);
            none.setText(images && c.title == null ? "Can't be shown"
                    : art ? "No artwork found" : "No poster found");
            ((TextView) tile.findViewById(R.id.ch_name)).setText(c.name());
            TextView number = (TextView) tile.findViewById(R.id.ch_number);
            int at = picked.indexOf(c);
            number.setVisibility(at < 0 ? View.GONE : View.VISIBLE);
            number.setText(String.valueOf(at + 1));
            if (b == null && !c.isButton()) load(c);
            return tile;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_choose);
        art = getIntent().getBooleanExtra(EXTRA_ART, false);
        images = getIntent().getBooleanExtra(EXTRA_IMAGES, false);
        hint = (TextView) findViewById(R.id.ch_hint);
        grid = (GridView) findViewById(R.id.ch_grid);
        grid.setNumColumns(art ? 3 : 6);
        grid.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View v, int position, long id) {
                pick(choices.get(position));
            }
        });
        if (images) {
            grid.setOnItemLongClickListener(new AdapterView.OnItemLongClickListener() {
                @Override
                public boolean onItemLongClick(AdapterView<?> parent, View v, int position,
                                               long id) {
                    Choice c = choices.get(position);
                    if (c.isButton()) return false;
                    if (!saving && c.image != null) confirmDelete(c);
                    return true;
                }
            });
        }
        if (images) hint.setText("Looking for pictures…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<Choice> all = new ArrayList<Choice>();
                if (images) {
                    all.add(SEARCH);
                    all.add(BROWSE);
                    for (HomeImages.Image i : HomeImages.all(art)) {
                        all.add(new Choice(null, i, null));
                    }
                } else {
                    for (Library.Video v : Library.withPictures(ChooseActivity.this, art)) {
                        all.add(new Choice(v, null, null));
                    }
                }
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (!isDestroyed()) show(all);
                    }
                });
            }
        }, "choose-list").start();
    }

    @Override
    protected void onDestroy() {
        loader.shutdownNow();
        super.onDestroy();
    }

    private void show(List<Choice> all) {
        choices.addAll(all);
        needed = Math.min(HomePictures.countOf(art), choices.size());
        updateTitle();
        updateHint();
        grid.setAdapter(tiles);
        grid.requestFocus();
        grid.setSelection(0);
        if (early != null) add(null, early);
        early = null;
    }

    private void updateTitle() {
        ((TextView) findViewById(R.id.ch_title)).setText(beforeSearch != null
                ? "“" + lastSearch + "”" : images
                ? (art ? "Choose an image" : "Choose three images")
                : art ? "Choose the artwork"
                : needed == HomePictures.POSTERS || needed == 0 ? "Choose three posters"
                : needed == 1 ? "Choose a poster" : "Choose two posters");
    }

    private void updateHint() {
        hint.setText(beforeSearch != null ? "OK picks one and saves it with your pictures"
                + " · Back returns to them" : choices.isEmpty()
                ? "Nothing in your Library has " + (art ? "artwork" : "a poster") + " yet."
                : art ? "OK puts it behind the main screen" + (images ? DELETE_HINT : "")
                : "The first goes in front, the others behind it.   " + picked.size() + " of "
                        + needed + " chosen" + (!picked.isEmpty() ? " · OK again unpicks one"
                                : images ? DELETE_HINT : ""));
    }

    private void load(final Choice c) {
        if (!asked.add(c)) return;
        loader.execute(new Runnable() {
            @Override
            public void run() {
                Bitmap b = null;
                if (c.title != null) {
                    byte[] small = PosterSearch.small(c.title, art);
                    if (small != null) b = BitmapFactory.decodeByteArray(small, 0, small.length);
                } else if (images) {
                    b = HomeImages.decode(ChooseActivity.this, c.image, art ? 480 : 220,
                            art ? 270 : 330);
                } else if (art) {
                    byte[] small = Library.smallArtworkOf(ChooseActivity.this, c.video);
                    if (small != null) b = BitmapFactory.decodeByteArray(small, 0, small.length);
                } else {
                    BitmapFactory.Options half = new BitmapFactory.Options();
                    half.inSampleSize = 2;
                    b = BitmapFactory.decodeFile(c.video.poster.getPath(), half);
                }
                final Bitmap found = b;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (found == null) missing.add(c);
                        else pictures.put(c, found);
                        tiles.notifyDataSetChanged();
                    }
                });
            }
        });
    }

    private void pick(Choice c) {
        if (saving || images && missing.contains(c)) return;
        if (c == SEARCH) {
            askForTitle();
            return;
        }
        if (c == BROWSE) {
            startActivityForResult(new Intent(this, FolderPickerActivity.class).putExtra(
                    FolderPickerActivity.EXTRA_MODE, FolderPickerActivity.MODE_IMAGE), REQ_BROWSE);
            return;
        }
        if (c.title != null) {
            add(c.title, null);
            return;
        }
        if (!picked.remove(c)) picked.add(c);
        updateHint();
        tiles.notifyDataSetChanged();
        if (picked.size() == needed) save();
    }

    @Override
    protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != REQ_BROWSE || result != RESULT_OK || data == null) return;
        File f = new File(data.getStringExtra(FolderPickerActivity.EXTRA_RESULT_PATH));
        if (choices.isEmpty()) early = f;
        else add(null, f);
    }

    private void askForTitle() {
        final EditText et = new EditText(this);
        et.setHint("Movie or show");
        et.setSingleLine(true);
        et.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        et.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_WORDS);
        et.setText(lastSearch);
        et.setSelectAllOnFocus(true);
        et.setBackgroundResource(R.drawable.field_bg);
        int pad = (int) (24 * getResources().getDisplayMetrics().density);
        et.setPadding(pad * 2 / 3, pad / 2, pad * 2 / 3, pad / 2);
        FrameLayout container = new FrameLayout(this);
        container.setPadding(pad, pad / 2, pad, 0);
        container.addView(et);
        final AlertDialog dialog = new Popup(this)
                .setTitle("Search by movie title")
                .setView(container)
                .setPositiveButton("Search", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        search(et.getText().toString().trim());
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
        et.setOnEditorActionListener(new TextView.OnEditorActionListener() {
            @Override
            public boolean onEditorAction(TextView v, int action, KeyEvent e) {
                boolean enter = e != null && e.getAction() == KeyEvent.ACTION_DOWN; // a keyboard's
                if (action != EditorInfo.IME_ACTION_SEARCH && !enter) return false;
                dialog.dismiss();
                search(et.getText().toString().trim());
                return true;
            }
        });
    }

    private void search(final String text) {
        if (text.isEmpty()) return;
        lastSearch = text;
        final AlertDialog busy = Popup.busy(this, "Searching…");
        new Thread(new Runnable() {
            @Override
            public void run() {
                final List<Choice> found = new ArrayList<Choice>();
                String problem = null;
                try {
                    for (SubtitleFinder.Title t : PosterSearch.find(text)) {
                        found.add(new Choice(null, null, t));
                    }
                    if (found.isEmpty()) problem = "Nothing found for “" + text + "”";
                } catch (IOException e) {
                    problem = "Couldn't search. Check the internet connection and try again.";
                }
                final String failed = problem;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isDestroyed() || !busy.isShowing()) return; // Back cancels it
                        busy.dismiss();
                        if (failed != null) {
                            Popup.toast(ChooseActivity.this, failed, Toast.LENGTH_LONG).show();
                            return;
                        }
                        beforeSearch = new ArrayList<Choice>(choices);
                        swap(found, 0);
                    }
                });
            }
        }, "choose-search").start();
    }

    private void swap(List<Choice> now, int select) {
        choices.clear();
        choices.addAll(now);
        updateTitle();
        updateHint();
        grid.setAdapter(tiles); // starts at the top
        grid.requestFocus();
        grid.setSelection(select);
    }

    @Override
    public void onBackPressed() {
        if (beforeSearch == null) {
            super.onBackPressed();
        } else if (!saving) {
            closeSearch(null);
        }
    }

    /** Back to the pictures, with the new one, if any, after the app's own. */
    private void closeSearch(Choice added) {
        List<Choice> all = beforeSearch;
        beforeSearch = null;
        int at = 0;
        if (added != null) {
            at = 1;
            while (at < all.size() && (all.get(at).isButton()
                    || all.get(at).image.file == null)) at++;
            all.add(at, added);
        }
        swap(all, at);
    }

    /** Adds the picture of a title that was found, or a copy of a file, and picks it. */
    private void add(final SubtitleFinder.Title t, final File from) {
        saving = true;
        final AlertDialog busy = Popup.busy(this, t == null ? "Copying the image…"
                : art ? "Getting the artwork…"
                : "Getting the poster…");
        busy.setCancelable(false);
        new Thread(new Runnable() {
            @Override
            public void run() {
                File saved = null;
                String problem = t == null ? "That file can't be shown as a picture"
                        : "Couldn't get that one. Check the internet connection and try again.";
                try {
                    byte[] found = t == null ? null : PosterSearch.full(t, art);
                    if (t != null || HomeImages.decode(ChooseActivity.this,
                            new HomeImages.Image("", from, 0), 100, 100) != null) {
                        problem = "Couldn't save it in the Pictures folder";
                        saved = t != null ? PosterSearch.save(ChooseActivity.this, t, art, found)
                                : HomeImages.isAdded(art, from) ? from
                                : HomeImages.add(art, from, from.getName());
                    }
                } catch (IOException e) {
                    // said below
                }
                final File file = saved;
                final String failed = problem;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isDestroyed()) return;
                        busy.dismiss();
                        saving = false;
                        if (file == null) {
                            Popup.toast(ChooseActivity.this, failed, Toast.LENGTH_LONG).show();
                            return;
                        }
                        if (beforeSearch == null) beforeSearch = new ArrayList<Choice>(choices);
                        Choice c = null;
                        for (Choice old : beforeSearch) {
                            if (old.image != null && file.equals(old.image.file)) c = old;
                        }
                        if (c != null) beforeSearch.remove(c); // it was there already
                        else c = new Choice(null, new HomeImages.Image(
                                HomeImages.nameOf(file), file, 0), null);
                        closeSearch(c);
                        if (!picked.contains(c)) pick(c);
                    }
                });
            }
        }, "choose-add").start();
    }

    /** Only for copies that were added here: the app's own are always there to choose. */
    private void confirmDelete(final Choice c) {
        final File file = c.image.file;
        if (file == null) {
            Popup.toast(this, "This one comes with the app, so it can't be deleted",
                    Toast.LENGTH_LONG).show();
            return;
        }
        AlertDialog dialog = new Popup(this).danger(DialogInterface.BUTTON_NEGATIVE)
                .setTitle("Delete this picture?")
                .setMessage(file.getName() + "\n"
                        + StorageLabels.prettyPath(this, file.getParent())
                        + "\n\nThis copy will be deleted for good. If you added it from"
                        + " another folder, the original stays there.")
                .setNegativeButton("Delete", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        delete(c);
                    }
                })
                .setPositiveButton("Cancel", null)
                .show();
        // Start on Cancel so an extra OK press can't delete anything.
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).requestFocus();
    }

    private void delete(Choice c) {
        boolean gone = c.image.file.delete() || !c.image.file.exists();
        if (gone) {
            choices.remove(c);
            picked.remove(c);
            updateHint();
            tiles.notifyDataSetChanged();
        }
        Popup.toast(this, gone ? "Picture deleted" : "Couldn't delete the picture",
                Toast.LENGTH_SHORT).show();
    }

    private void save() {
        saving = true;
        final List<Library.Video> videos = new ArrayList<Library.Video>();
        final List<HomeImages.Image> files = new ArrayList<HomeImages.Image>();
        for (Choice c : picked) {
            videos.add(c.video);
            files.add(c.image);
        }
        new Thread(new Runnable() {
            @Override
            public void run() {
                String problem = null;
                try {
                    if (images) HomePictures.chooseImages(ChooseActivity.this, art, files);
                    else HomePictures.choose(ChooseActivity.this, art, videos);
                    Library.setShowsHomeArt(ChooseActivity.this, art);
                } catch (IOException e) {
                    problem = images ? e.getMessage() : art ? "Couldn't get that artwork. Try again, or choose another."
                            : "Couldn't save those posters";
                }
                final String failed = problem;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (isDestroyed()) return;
                        if (failed == null) {
                            finish();
                            return;
                        }
                        saving = false;
                        picked.clear();
                        updateHint();
                        tiles.notifyDataSetChanged();
                        Popup.toast(ChooseActivity.this, failed, Toast.LENGTH_LONG).show();
                    }
                });
            }
        }, "choose-save").start();
    }
}
