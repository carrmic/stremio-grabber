package com.stremiograb;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.DialogInterface;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.util.ArrayList;
import java.util.List;

/** "Add subtitle delay": builds a delay into a subtitle file, or changes the one it has. */
final class SubtitleDelayDialog {
    private final Activity activity;
    private final Runnable onSaved;
    private long ms;
    private TextView value;

    private SubtitleDelayDialog(Activity activity, Runnable onSaved) {
        this.activity = activity;
        this.onSaved = onSaved;
    }

    /** @param file a video, or a subtitle file itself */
    static void open(final Activity activity, final File file, final Runnable onSaved) {
        if (!SubtitleMatcher.isVideo(file.getName())) {
            new SubtitleDelayDialog(activity, onSaved).show(file, videoFor(file));
            return;
        }
        final List<File> subs = new ArrayList<File>();
        for (File f : SubtitleMatcher.findSidecars(file)) {
            if (SubtitleDelay.canAdjust(f.getName())) subs.add(f);
        }
        if (subs.isEmpty()) {
            new AlertDialog.Builder(activity)
                    .setTitle("No subtitle file yet")
                    .setMessage("There's no .srt or .vtt file next to this video. Choose Get "
                            + "subtitles first, then add the delay.")
                    .setPositiveButton("OK", null)
                    .show();
        } else if (subs.size() == 1) {
            new SubtitleDelayDialog(activity, onSaved).show(subs.get(0), file);
        } else {
            String[] names = new String[subs.size()];
            for (int i = 0; i < names.length; i++) names[i] = subs.get(i).getName();
            new AlertDialog.Builder(activity)
                    .setTitle("Which subtitle file?")
                    .setItems(names, new DialogInterface.OnClickListener() {
                        @Override
                        public void onClick(DialogInterface d, int which) {
                            new SubtitleDelayDialog(activity, onSaved).show(subs.get(which), file);
                        }
                    })
                    .setNegativeButton("Cancel", null)
                    .show();
        }
    }

    /** The video a subtitle file is named after, or null. */
    private static File videoFor(File sub) {
        File dir = sub.getParentFile();
        File[] files = dir == null ? null : dir.listFiles();
        if (files == null) return null;
        for (File f : files) {
            if (f.isFile() && SubtitleMatcher.isVideo(f.getName())
                    && SubtitleMatcher.isNamedAfter(sub.getName(), f.getName())) return f;
        }
        return null;
    }

    private void show(final File sub, final File video) {
        final long had = SubtitleDelay.current(activity, sub);
        final Long stremio = video == null ? null
                : StremioDelays.get(activity, video.getName(), video.length());
        ms = had;

        View v = LayoutInflater.from(activity).inflate(R.layout.dialog_delay, null);
        value = (TextView) v.findViewById(R.id.delay_value);
        ((TextView) v.findViewById(R.id.delay_file)).setText(sub.getName());
        ViewGroup steps = (ViewGroup) v.findViewById(R.id.delay_steps);
        for (int i = 0; i < steps.getChildCount(); i++) {
            final long step = Math.round(
                    Double.parseDouble(String.valueOf(steps.getChildAt(i).getTag())) * 1000);
            steps.getChildAt(i).setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View b) {
                    set(ms + step);
                }
            });
        }
        Button zero = (Button) v.findViewById(R.id.delay_zero);
        zero.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View b) {
                set(0);
            }
        });
        Button same = (Button) v.findViewById(R.id.delay_stremio);
        if (stremio != null && stremio != had) {
            same.setText("Use Stremio's " + SubtitleDelay.label(stremio));
            same.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View b) {
                    set(stremio);
                }
            });
        } else {
            same.setVisibility(View.GONE);
        }
        set(had);

        new AlertDialog.Builder(activity)
                .setTitle("Subtitle delay")
                .setView(v)
                .setPositiveButton("Save", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        if (ms != had) save(sub, video);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
        steps.getChildAt(steps.getChildCount() / 2).requestFocus();
    }

    private void set(long to) {
        ms = Math.max(-SubtitleDelay.MAX_MS, Math.min(SubtitleDelay.MAX_MS, to));
        value.setText(SubtitleDelay.label(ms));
    }

    private void save(final File sub, final File video) {
        final long want = ms;
        new Thread(new Runnable() {
            @Override
            public void run() {
                String problem = null;
                try {
                    SubtitleDelay.apply(activity, sub, video, want, true);
                } catch (Exception e) {
                    problem = String.valueOf(e.getMessage());
                }
                final String failed = problem;
                activity.runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        Toast.makeText(activity, failed != null
                                ? "Couldn't change the delay: " + failed
                                : want == 0 ? "Subtitles are back to their original timing"
                                : "Subtitle delay is now " + SubtitleDelay.label(want),
                                Toast.LENGTH_LONG).show();
                        if (failed == null && !activity.isFinishing()
                                && !activity.isDestroyed()) onSaved.run();
                    }
                });
            }
        }, "subtitle-delay").start();
    }
}
