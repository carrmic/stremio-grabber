package com.stremiograb;

import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.ListView;
import android.widget.TextView;
import android.widget.Toast;

/**
 * Every pop-up in the app: Android's own, in this app's colors. Most of the look is in the style
 * "Popup"; what a style can't reach is set here once it is on screen.
 */
final class Popup extends AlertDialog.Builder {
    private int danger; // 0 for none
    private boolean mainFirst, alignLeft;
    private int mainIcon;

    Popup(Context ctx) {
        super(ctx, R.style.Popup);
    }

    /** Makes one button red, for what can't be undone: one of the DialogInterface.BUTTON_ ids. */
    Popup danger(int button) {
        danger = button;
        return this;
    }

    /** For lists of long, similar names; others are centered. Call it before setItems. */
    Popup alignLeft() {
        alignLeft = true;
        return this;
    }

    /** Makes the first of the items larger, with an icon (0 for none). Call it before setItems. */
    Popup mainFirst(int icon) {
        mainFirst = true;
        mainIcon = icon;
        return this;
    }

    /** Android's own rows leave no room above and below long names that take two lines. */
    @Override
    public AlertDialog.Builder setItems(CharSequence[] items,
                                        DialogInterface.OnClickListener listener) {
        if (!mainFirst) {
            return setAdapter(new ArrayAdapter<CharSequence>(getContext(), alignLeft
                    ? R.layout.item_popup_left : R.layout.item_popup, items), listener);
        }
        return setAdapter(new ArrayAdapter<CharSequence>(getContext(), R.layout.item_popup, items) {
            @Override
            public int getViewTypeCount() {
                return 2;
            }

            @Override
            public int getItemViewType(int position) {
                return position == 0 ? 1 : 0;
            }

            @Override
            public View getView(int position, View old, ViewGroup parent) {
                if (position > 0) return super.getView(position, old, parent);
                View row = old != null ? old : LayoutInflater.from(getContext())
                        .inflate(R.layout.item_popup_main, parent, false);
                TextView text = (TextView) row.findViewById(android.R.id.text1);
                text.setText(getItem(0));
                text.setCompoundDrawablesRelativeWithIntrinsicBounds(mainIcon, 0, 0, 0);
                return row;
            }
        }, listener);
    }

    @Override
    public AlertDialog show() {
        AlertDialog d = super.show();
        float dp = getContext().getResources().getDisplayMetrics().density;

        ListView list = d.getListView();
        if (list != null) {
            list.setSelector(R.drawable.list_selector);
            list.setDivider(null);
            list.setDividerHeight(Math.round(3 * dp));
            // With the rows' own 14dp, the text lines up with the title.
            list.setPadding(Math.round(10 * dp), Math.round(4 * dp), Math.round(10 * dp),
                    Math.round(6 * dp));
            list.setClipToPadding(false);
            highlightFirst(list);
            TextView title = alignLeft ? null : (TextView) d.findViewById(getContext()
                    .getResources().getIdentifier("alertTitle", "id", "android"));
            if (title != null) title.setTextAlignment(View.TEXT_ALIGNMENT_CENTER);
        }
        TextView message = (TextView) d.findViewById(android.R.id.message);
        if (message != null) {
            message.setTextColor(getContext().getColor(R.color.text_secondary));
            message.setLineSpacing(0, 1.15f);
        }
        Button any = d.getButton(DialogInterface.BUTTON_POSITIVE);
        if (any != null && any.getParent() instanceof View) {
            ((View) any.getParent()).setPadding(Math.round(24 * dp), Math.round(14 * dp),
                    Math.round(14 * dp), Math.round(20 * dp)); // buttons have a 10dp margin
        }
        Button red = danger == 0 ? null : d.getButton(danger);
        if (red != null) {
            red.setBackgroundResource(R.drawable.btn_danger);
            red.setTextColor(getContext().getColorStateList(R.color.btn_danger_text));
        }
        return d;
    }

    /**
     * Android leaves out the highlight if the screen was last touched rather than used with a
     * remote. That is only settled once the pop-up is in front.
     */
    private static void highlightFirst(final ListView list) {
        list.getViewTreeObserver().addOnWindowFocusChangeListener(
                new ViewTreeObserver.OnWindowFocusChangeListener() {
                    private boolean done;

                    @Override
                    public void onWindowFocusChanged(boolean hasFocus) {
                        if (!hasFocus || done) return;
                        done = true;
                        list.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!list.isInTouchMode()) return;
                                list.requestFocusFromTouch();
                                list.setSelection(0);
                            }
                        });
                    }
                });
    }

    /** Says that something is going on. Back closes it, unless it can't be cancelled. */
    static AlertDialog busy(Context ctx, String text) {
        View v = LayoutInflater.from(ctx).inflate(R.layout.dialog_busy, null);
        ((TextView) v.findViewById(R.id.busy_text)).setText(text);
        return new Popup(ctx).setView(v).show();
    }

    /**
     * A short message at the bottom of the screen. Android only allows apps their own look while
     * they are on screen, and silently drops it otherwise, so then it is a plain one.
     */
    static Toast toast(Context ctx, CharSequence text, int length) {
        Toast t = Toast.makeText(ctx, text, length);
        ActivityManager.RunningAppProcessInfo me = new ActivityManager.RunningAppProcessInfo();
        ActivityManager.getMyMemoryState(me);
        if (me.importance <= ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND) {
            TextView v = (TextView) LayoutInflater.from(ctx).inflate(R.layout.toast, null);
            v.setText(text);
            t.setView(v);
        }
        return t;
    }
}
