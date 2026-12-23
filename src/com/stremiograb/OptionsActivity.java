package com.stremiograb;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

/** Options, opened with the gear on the home screen. */
public class OptionsActivity extends Activity {
    private Button auto;
    private TextView status;
    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_options);
        auto = (Button) findViewById(R.id.opt_auto_delay);
        status = (TextView) findViewById(R.id.opt_auto_delay_status);
        auto.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean on = DelayHelper.isWanted(OptionsActivity.this)
                        && DelayHelper.isAllowed(OptionsActivity.this);
                DelayHelper.setWanted(OptionsActivity.this, !on);
                if (on) {
                    turnOff(OptionsActivity.this);
                } else if (!DelayHelper.isAllowed(OptionsActivity.this)) {
                    openAndroidSettings(OptionsActivity.this);
                }
                refresh();
                handler.postDelayed(new Runnable() {
                    @Override
                    public void run() {
                        refresh(); // Android takes a moment to switch it off
                    }
                }, 800);
            }
        });
    }

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
        auto.requestFocus();
    }

    private void refresh() {
        boolean wanted = DelayHelper.isWanted(this);
        boolean allowed = DelayHelper.isAllowed(this);
        auto.setText("Automatic subtitle delay:  " + (wanted && allowed ? "On" : "Off"));
        status.setText(wanted && !allowed
                ? "Not set up yet. Press OK to open Android's settings, then choose:\n"
                        + getString(R.string.delay_helper_where)
                        + "\nYou only need to do this once."
                : "");
        status.setVisibility(wanted && !allowed ? View.VISIBLE : View.GONE);
    }

    static void turnOff(Activity a) {
        if (!DelayHelper.isAllowed(a)) return;
        a.startService(new Intent(a, DelayHelper.class).setAction(DelayHelper.ACTION_TURN_OFF));
    }

    /** Android only lets the user allow this, so all the app can do is open its settings. */
    static void openAndroidSettings(Activity a) {
        Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        ComponentName c = i.resolveActivity(a.getPackageManager());
        // Android TV has no shortcut to that screen, only an empty stand-in for it.
        if (c == null || c.getPackageName().contains("stub")) i = new Intent(Settings.ACTION_SETTINGS);
        try {
            a.startActivity(i);
            Toast.makeText(a, a.getString(R.string.delay_helper_where), Toast.LENGTH_LONG).show();
        } catch (ActivityNotFoundException e) {
            Toast.makeText(a, "Couldn't open Android's settings", Toast.LENGTH_LONG).show();
        }
    }
}
