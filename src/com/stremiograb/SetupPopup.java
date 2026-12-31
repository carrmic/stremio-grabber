package com.stremiograb;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.DialogInterface;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.Gravity;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;

/**
 * Says how to switch something in Android's settings that only the user can. It is on the left,
 * as Android TV shows its settings on the right and only dims the rest, and stays until it is
 * switched or the user presses one of its other buttons. Back doesn't close it: that is how to
 * get out of the settings.
 */
final class SetupPopup implements Application.ActivityLifecycleCallbacks {
    static final int HELPER = 0, RESUME = 1, RESUME_OFF = 2;
    private static final int WIDTH_DP = 566; // the settings start at 600
    private static final int LEFT_DP = 20;

    private final Activity activity;
    private final int what;
    private final Runnable done;
    private AlertDialog dialog;

    private SetupPopup(Activity activity, int what, Runnable done) {
        this.activity = activity;
        this.what = what;
        this.done = done;
    }

    /** Runs done once it is switched, or no for the other button. Either can be null. */
    static void show(Activity a, int what, String title, String why, String no, Runnable done,
                     Runnable onNo) {
        show(a, what, title, why, no, done, onNo, null);
    }

    /** With cancel, has a third button for that. */
    static void show(Activity a, int what, String title, String why, String no, Runnable done,
                     Runnable onNo, Runnable cancel) {
        new SetupPopup(a, what, done).show(title, why, no, onNo, cancel);
    }

    private void show(String title, String why, String no, Runnable onNo, Runnable cancel) {
        AlertDialog.Builder b = new Popup(activity)
                .setTitle(title)
                .setMessage(text(why))
                .setPositiveButton("Open settings", null)
                .setNegativeButton(no, closing(onNo))
                .setCancelable(false);
        if (cancel != null) b.setNeutralButton("Cancel", closing(cancel));
        dialog = b.show();
        // Set here, as a listener given above would also close it.
        dialog.getButton(DialogInterface.BUTTON_POSITIVE).setOnClickListener(
                new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        openSettings();
                    }
                });
        Window w = dialog.getWindow();
        float dp = activity.getResources().getDisplayMetrics().density;
        WindowManager.LayoutParams p = w.getAttributes();
        p.gravity = Gravity.LEFT | Gravity.CENTER_VERTICAL;
        p.x = Math.round(LEFT_DP * dp);
        p.width = Math.round(WIDTH_DP * dp);
        w.setAttributes(p);
        activity.getApplication().registerActivityLifecycleCallbacks(this);
    }

    private DialogInterface.OnClickListener closing(final Runnable then) {
        return new DialogInterface.OnClickListener() {
            @Override
            public void onClick(DialogInterface d, int which) {
                close();
                if (then != null) then.run();
            }
        };
    }

    /** The steps are large and white, to be readable while Android dims them. */
    private CharSequence text(String why) {
        SpannableStringBuilder s = new SpannableStringBuilder();
        if (!why.isEmpty()) s.append(why).append("\n\n");
        int from = s.length();
        s.append(activity.getString(what == HELPER ? R.string.helper_steps
                : what == RESUME ? R.string.resume_steps : R.string.resume_off_steps));
        int to = s.length();
        s.setSpan(new RelativeSizeSpan(1.35f), from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        s.setSpan(new StyleSpan(Typeface.BOLD), from, to, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        s.setSpan(new ForegroundColorSpan(0xFFFFFFFF), from, to,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        if (what != RESUME_OFF) {
            s.append("\n\n").append(activity.getString(what == HELPER ? R.string.helper_private
                    : R.string.resume_private));
        }
        return s;
    }

    private void openSettings() {
        if (what == HELPER) {
            DelayHelper.setWanted(activity, true);
            OptionsActivity.openAndroidSettings(activity);
        } else {
            StremioSession.openAndroidSettings(activity);
        }
    }

    private boolean isSwitched() {
        return what == HELPER ? DelayHelper.isAllowed(activity)
                : StremioSession.isAllowed(activity) == (what == RESUME);
    }

    private void close() {
        activity.getApplication().unregisterActivityLifecycleCallbacks(this);
        dialog.dismiss();
    }

    @Override
    public void onActivityResumed(Activity a) {
        if (a != activity || !isSwitched()) return;
        close();
        if (done != null) new Handler(Looper.getMainLooper()).post(done); // once it has resumed
    }

    @Override
    public void onActivityDestroyed(Activity a) {
        if (a == activity) close();
    }

    @Override
    public void onActivityCreated(Activity a, Bundle b) {
    }

    @Override
    public void onActivityStarted(Activity a) {
    }

    @Override
    public void onActivityPaused(Activity a) {
    }

    @Override
    public void onActivityStopped(Activity a) {
    }

    @Override
    public void onActivitySaveInstanceState(Activity a, Bundle b) {
    }
}
