package com.stremiograb;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Updates finished downloads' subtitles after DelayHelper saves a new delay. */
public class DelayReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(final Context context, Intent intent) {
        final PendingResult result = goAsync();
        new Thread(new Runnable() {
            @Override
            public void run() {
                try {
                    SubtitleDelay.applyAllFromStremio(context);
                } finally {
                    result.finish();
                }
            }
        }, "subtitle-delay").start();
    }
}
