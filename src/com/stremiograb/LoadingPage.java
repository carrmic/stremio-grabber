package com.stremiograb;

import android.app.Activity;
import android.app.Dialog;
import android.graphics.Bitmap;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.TextView;

/** Fills the screen while a stream loads. Back and Cancel both cancel it. */
final class LoadingPage extends Dialog {
    private final LoadingRing ring;
    private final FillingTitle title;
    private final TextView status, detail;
    private final Button keepWaiting, cancel;

    /** poster may be null. */
    LoadingPage(Activity a, String name, Bitmap poster) {
        super(a, R.style.LoadingPage);
        setContentView(R.layout.dialog_loading);
        title = (FillingTitle) findViewById(R.id.ld_title);
        title.setText(name);
        ring = (LoadingRing) findViewById(R.id.ld_ring);
        status = (TextView) findViewById(R.id.ld_status);
        detail = (TextView) findViewById(R.id.ld_detail);
        keepWaiting = (Button) findViewById(R.id.ld_keep);
        cancel = (Button) findViewById(R.id.ld_cancel);
        cancel.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cancel();
            }
        });
        cancel.requestFocus();
        View all = findViewById(R.id.ld_page);
        if (poster != null) {
            ImageView picture = (ImageView) findViewById(R.id.ld_poster);
            picture.setImageBitmap(poster);
            picture.setClipToOutline(true);
            picture.setVisibility(View.VISIBLE);
            View content = findViewById(R.id.ld_content);
            ViewGroup.MarginLayoutParams p =
                    (ViewGroup.MarginLayoutParams) content.getLayoutParams();
            p.leftMargin = a.getResources().getDisplayMetrics().widthPixels / 3;
            content.setLayoutParams(p);
            all.setBackgroundResource(R.drawable.loading_bg_poster);
        }
        // A title on two lines makes everything taller, so it all starts a bit higher.
        title.post(new Runnable() {
            @Override
            public void run() {
                if (title.getLineCount() > 1) {
                    findViewById(R.id.ld_content).setTranslationY(-title.getLineHeight() / 2f);
                }
            }
        });
        all.setAlpha(0);
        all.animate().alpha(1).setDuration(350);
    }

    void onKeepWaiting(final Runnable r) {
        keepWaiting.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                cancel.requestFocus();
                keepWaiting.setVisibility(View.GONE);
                r.run();
            }
        });
    }

    void show(String text, String more) {
        set(R.color.accent, text, more);
    }

    /** Offers to keep waiting. It goes on trying either way. */
    void warn(String text, String more) {
        set(R.color.stream_mark, text, more);
        if (isAsking()) return;
        keepWaiting.setVisibility(View.VISIBLE);
        keepWaiting.requestFocus();
    }

    /** Fills the title up to there; from 0 to 1. */
    void fillTo(float part) {
        title.fillTo(part);
    }

    /** Fills the rest of the title, which takes FillingTitle.FINISH_MS. */
    void fillUp() {
        title.finish();
    }

    boolean isAsking() {
        return keepWaiting.getVisibility() == View.VISIBLE;
    }

    void fail(String text, String more) {
        set(R.color.bad, text, more);
        ring.stop();
        cancel.setText("Close");
        cancel.requestFocus();
        keepWaiting.setVisibility(View.GONE);
    }

    private void set(int color, String text, String more) {
        ring.setColor(getContext().getColor(color));
        detail.setText(more);
        if (text.contentEquals(status.getText())) return;
        status.setText(text);
        status.setAlpha(0);
        status.animate().alpha(1).setDuration(350);
    }
}
