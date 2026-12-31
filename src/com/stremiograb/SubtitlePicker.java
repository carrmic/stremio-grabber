package com.stremiograb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.widget.Toast;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** "Get subtitles": lets the user pick an English subtitle file for a finished download. */
final class SubtitlePicker {
    private static final int MAX_CHOICES = 40;

    private final Activity activity;
    private final File video;
    private final VideoTitle parsed;
    private final Runnable onSaved;
    private volatile boolean known; // from the library or Stremio, so there is nothing to choose
    private List<SubtitleFinder.Title> titles = new ArrayList<SubtitleFinder.Title>();

    private interface Step<T> {
        T work() throws IOException;

        void done(T result);
    }

    private SubtitlePicker(Activity activity, File video, Runnable onSaved) {
        this.activity = activity;
        this.video = video;
        this.parsed = Library.parse(activity, video);
        this.onSaved = onSaved;
    }

    static void open(Activity activity, File video, Runnable onSaved) {
        new SubtitlePicker(activity, video, onSaved).findTitle();
    }

    private void findTitle() {
        run("Looking for subtitles…", new Step<List<SubtitleFinder.Title>>() {
            @Override
            public List<SubtitleFinder.Title> work() throws IOException {
                SubtitleFinder.Title t = SubtitleFinder.known(activity, video, parsed);
                known = t != null;
                return known ? Collections.singletonList(t) : SubtitleFinder.findTitles(parsed);
            }

            @Override
            public void done(List<SubtitleFinder.Title> found) {
                titles = found;
                SubtitleFinder.Title sure = known ? found.get(0)
                        : SubtitleFinder.certain(parsed, found);
                if (found.isEmpty()) {
                    message("Couldn't find this title", "Grabber read the title as “" + parsed.name
                            + "” from the file name, and the online catalog doesn't have it.");
                } else if (sure != null) {
                    listSubtitles(sure);
                } else {
                    chooseTitle();
                }
            }
        });
    }

    private void chooseTitle() {
        String[] names = new String[titles.size()];
        for (int i = 0; i < names.length; i++) names[i] = titles.get(i).label();
        new Popup(activity)
                .setTitle("Which title is this?")
                .setItems(names, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        listSubtitles(titles.get(which));
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void listSubtitles(final SubtitleFinder.Title title) {
        run("Looking for subtitles…", new Step<List<SubtitleFinder.Subtitle>>() {
            @Override
            public List<SubtitleFinder.Subtitle> work() throws IOException {
                return SubtitleFinder.bestFirst(
                        SubtitleFinder.find(title, parsed, video), video.getName(), parsed);
            }

            @Override
            public void done(List<SubtitleFinder.Subtitle> subs) {
                chooseSubtitle(title, subs);
            }
        });
    }

    private void chooseSubtitle(SubtitleFinder.Title title,
                                final List<SubtitleFinder.Subtitle> subs) {
        String what = title.label() + (parsed.isEpisode()
                ? ", season " + parsed.season + " episode " + parsed.episode : "");
        AlertDialog.Builder b = new Popup(activity).alignLeft()
                .setNegativeButton("Cancel", null);
        if (titles.size() > 1) {
            b.setNeutralButton("Wrong title?", new DialogInterface.OnClickListener() {
                @Override
                public void onClick(DialogInterface d, int which) {
                    chooseTitle();
                }
            });
        }
        if (subs.isEmpty()) {
            b.setTitle("No English subtitles found")
                    .setMessage("OpenSubtitles has none for " + what + ".").show();
            return;
        }
        String[] names = new String[Math.min(subs.size(), MAX_CHOICES)];
        for (int i = 0; i < names.length; i++) {
            SubtitleFinder.Subtitle s = subs.get(i);
            names[i] = (s.usual ? "Stremio's usual pick:  "
                    : i == 0 ? "Best match:  " : "") + s.label();
        }
        b.setTitle("English subtitles for " + what)
                .setItems(names, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        save(subs.get(which), subs.get(which).usual);
                    }
                })
                .show();
    }

    private void save(final SubtitleFinder.Subtitle s, final boolean usual) {
        run("Saving subtitles…", new Step<Long>() {
            @Override
            public Long work() throws IOException {
                SubtitleFinder.save(s, video);
                SubtitleDelay.noteDownloaded(activity, video, usual);
                return SubtitleDelay.applyFromStremio(activity, video);
            }

            @Override
            public void done(Long delay) {
                onSaved.run();
                Popup.toast(activity, Streams.is(video) && !Library.idOf(activity, video).isEmpty()
                        ? "Subtitles saved for MX Player, VLC and others. In Stremio, choose them "
                                + "in its own Subtitles menu."
                        : delay != null && delay != 0
                        ? "Subtitles saved with the delay you set in Stremio, "
                                + SubtitleDelay.label(delay)
                        : "Subtitles saved. If the timing is off, choose Add subtitle delay, or "
                                + "Get subtitles again to try another one.",
                        Toast.LENGTH_LONG).show();
            }
        });
    }

    private void message(String title, String text) {
        new Popup(activity).setTitle(title).setMessage(text)
                .setPositiveButton("OK", null).show();
    }

    /** Runs a step in the background behind a small progress dialog that Back can cancel. */
    private <T> void run(String busyText, final Step<T> step) {
        final boolean[] cancelled = {false};
        final AlertDialog busy = Popup.busy(activity, busyText);
        busy.setCanceledOnTouchOutside(false);
        busy.setOnCancelListener(new DialogInterface.OnCancelListener() {
            @Override
            public void onCancel(DialogInterface d) {
                cancelled[0] = true;
            }
        });
        new Thread(new Runnable() {
            @Override
            public void run() {
                T result = null;
                Exception error = null;
                try {
                    result = step.work();
                } catch (Exception e) {
                    error = e;
                }
                final T r = result;
                final Exception err = error;
                activity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        if (cancelled[0] || activity.isFinishing() || activity.isDestroyed()) return;
                        busy.dismiss();
                        if (err == null) {
                            step.done(r);
                        } else {
                            message("Couldn't get subtitles", err instanceof java.net.UnknownHostException
                                    ? "The Shield doesn't seem to be online."
                                    : String.valueOf(err.getMessage()));
                        }
                    }
                });
            }
        }, "subtitle-search").start();
    }
}
