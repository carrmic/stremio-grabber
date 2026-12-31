package com.stremiograb;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

import java.io.File;

/**
 * Hears from DelayHelper, which runs in a process of its own: updates finished downloads'
 * subtitles after it saves a new delay, and keeps where a video was left.
 */
public class DelayReceiver extends BroadcastReceiver {
    static final String ACTION_LEFT_AT = "com.stremiograb.LEFT_AT";

    @Override
    public void onReceive(final Context context, final Intent intent) {
        final PendingResult result = goAsync();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    if (ACTION_LEFT_AT.equals(intent.getAction())) {
                        PlayPositions.leftAt(context, new File(intent.getStringExtra("path")),
                                intent.getLongExtra("position", 0),
                                intent.getLongExtra("duration", 0),
                                intent.getLongExtra("when", 0));
                    } else {
                        SubtitleDelay.applyAllFromStremio(context);
                    }
                } finally {
                    result.finish();
                }
            }
        }, "subtitle-delay").start();
    }
}
