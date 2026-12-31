package com.stremiograb;

import android.app.Activity;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.DialogInterface;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.MotionEvent;
import android.view.View;
import android.widget.Button;
import android.widget.TextView;
import android.widget.Toast;

/** Options, opened with the gear on the home screen. */
public class OptionsActivity extends Activity {
    private Button auto, fileNames, order, poster, resume;
    /** In the order of Library's constants. */
    private static final String[] ORDERS = {"Last viewed", "Most recently added", "Alphabetical"};
    private TextView status, about;
    private final Handler handler = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_options);
        auto = (Button) findViewById(R.id.opt_auto_delay);
        status = (TextView) findViewById(R.id.opt_status);
        about = (TextView) findViewById(R.id.opt_about);
        explain(auto, getString(R.string.delay_helper_about));
        resume = (Button) findViewById(R.id.opt_resume);
        explain(resume, "Starts videos in Stremio where you left off, in any player.\n\nAndroid "
                + "calls this notification access, but Grabber never reads your notifications.");
        resume.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                changeResume();
            }
        });
        explain(findViewById(R.id.opt_themes),
                "How the main screen looks: posters beside the buttons, or movie art behind them. "
                        + "You can also choose which pictures it shows.");
        explain(findViewById(R.id.opt_order),
                "Last viewed: what you opened last from Grabber comes first, then the newest.\n\n"
                        + "Most recently added: your newest downloads and streams come first.\n\n"
                        + "Alphabetical: by title, with a show's episodes in order.");
        explain(findViewById(R.id.opt_file_names),
                "Lists each video by its whole file name instead of its title.");
        explain(findViewById(R.id.opt_loading_poster),
                "Shows the poster of a movie or show from your Library while its stream loads.\n\n"
                        + "Stremio shows its own artwork when it can.");
        explain(findViewById(R.id.opt_players),
                "Choose which players Open With offers for a video, and in what order: last used "
                        + "first, or an order of your own.");
        explain(findViewById(R.id.opt_return),
                "Choose which players come back to Grabber when you leave a video, for video files "
                        + "and for streams.");
        explain(findViewById(R.id.opt_ask_again),
                "Undoes choosing \"Always\" in the list of apps that External opens in Stremio, "
                        + "so you can choose again.");
        order = (Button) findViewById(R.id.opt_order);
        order.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Library.setOrder(OptionsActivity.this,
                        (Library.order(OptionsActivity.this) + 1) % ORDERS.length);
                refresh();
            }
        });
        fileNames = (Button) findViewById(R.id.opt_file_names);
        fileNames.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Library.setShowsFileNames(OptionsActivity.this,
                        !Library.showsFileNames(OptionsActivity.this));
                refresh();
            }
        });
        poster = (Button) findViewById(R.id.opt_loading_poster);
        poster.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                Library.setShowsLoadingPoster(OptionsActivity.this,
                        !Library.showsLoadingPoster(OptionsActivity.this));
                refresh();
            }
        });
        findViewById(R.id.opt_themes).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(OptionsActivity.this, ThemeActivity.class));
            }
        });
        findViewById(R.id.opt_players).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(OptionsActivity.this, PlayersActivity.class));
            }
        });
        findViewById(R.id.opt_return).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                startActivity(new Intent(OptionsActivity.this, ReturnActivity.class));
            }
        });
        findViewById(R.id.opt_ask_again).setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                ExternalActivity.askAgain(OptionsActivity.this);
                Popup.toast(OptionsActivity.this, "Done. Android will ask which app to use the "
                        + "next time you choose External in Stremio.", Toast.LENGTH_LONG).show();
            }
        });
        auto.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean on = DelayHelper.isWanted(OptionsActivity.this)
                        && DelayHelper.isAllowed(OptionsActivity.this);
                if (on) {
                    confirmTurnOff();
                } else if (DelayHelper.isAllowed(OptionsActivity.this)) {
                    DelayHelper.setWanted(OptionsActivity.this, true);
                    refresh();
                } else {
                    SetupPopup.show(OptionsActivity.this, SetupPopup.HELPER,
                            "Turn on the Stremio helper", "", "Cancel", refresh, refresh);
                }
            }
        });
        auto.requestFocus();
    }

    /** Shows what an option does while it is highlighted. */
    private void explain(View option, final String text) {
        option.setOnFocusChangeListener(new View.OnFocusChangeListener() {
            @Override
            public void onFocusChange(View v, boolean hasFocus) {
                if (!hasFocus) return;
                about.setText(text);
                refresh();
            }
        });
        followClicks(option, new Runnable() {
            @Override
            public void run() {
                about.setText(text);
            }
        });
    }

    /**
     * A mouse or a finger presses a button without highlighting it, so this does what
     * highlighting it would. A mouse can move the highlight as well.
     */
    static void followClicks(View button, final Runnable highlighted) {
        button.setOnTouchListener(new View.OnTouchListener() {
            @Override
            public boolean onTouch(View v, MotionEvent e) {
                if (e.getAction() == MotionEvent.ACTION_DOWN && !v.requestFocus()) {
                    highlighted.run();
                }
                return false;
            }
        });
    }

    /** Only the user can change this, in Android's settings, so this says where. */
    private void changeResume() {
        boolean on = StremioSession.isAllowed(this);
        SetupPopup.show(this, on ? SetupPopup.RESUME_OFF : SetupPopup.RESUME,
                on ? "Turn off Resume in Stremio" : "Turn on Resume in Stremio", "", "Cancel",
                refresh, null);
    }

    private void confirmTurnOff() {
        new Popup(this)
                .setTitle("Turn off the Stremio helper?")
                .setMessage("Grabber will stop remembering the subtitle delays you set in Stremio, "
                        + "and leaving a video in Stremio won't bring you back to Grabber.\n\n"
                        + "To turn it on again you'll have to go through Android's settings.")
                .setPositiveButton("Turn off", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int which) {
                        DelayHelper.setWanted(OptionsActivity.this, false);
                        turnOff(OptionsActivity.this);
                        refresh();
                        handler.postDelayed(new Runnable() {
                            @Override
                            public void run() {
                                refresh(); // Android takes a moment to switch it off
                            }
                        }, 800);
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            refresh();
        }
    };

    @Override
    protected void onResume() {
        super.onResume();
        refresh();
    }

    /** Red while off, as Grabber needs these to work fully in Stremio. */
    private void showRecommended(Button b, String name, boolean on) {
        b.setText(name + (on ? "On" : "Off"));
        if (on) b.setTextColor(getColorStateList(R.color.btn_text));
        else b.setTextColor(getColor(R.color.bad));
    }

    private void refresh() {
        order.setText("Library order:  " + ORDERS[Library.order(this)]);
        fileNames.setText("Full file names in Library:  "
                + (Library.showsFileNames(this) ? "On" : "Off"));
        poster.setText("Poster on loading screen:  "
                + (Library.showsLoadingPoster(this) ? "On" : "Off"));
        showRecommended(resume, "Resume in Stremio:  ", StremioSession.isAllowed(this));
        boolean wanted = DelayHelper.isWanted(this);
        boolean allowed = DelayHelper.isAllowed(this);
        showRecommended(auto, "Stremio helper:  ", wanted && allowed);
        boolean unfinished = auto.isFocused() && wanted && !allowed;
        status.setText(unfinished
                ? "Not set up yet. Press OK to turn it on." : "");
        status.setVisibility(unfinished ? View.VISIBLE : View.GONE);
    }

    static void turnOff(Activity a) {
        if (!DelayHelper.isAllowed(a)) return;
        a.startService(new Intent(a, DelayHelper.class).setAction(DelayHelper.ACTION_TURN_OFF));
    }

    /**
     * Android only lets the user allow this, so all the app can do is open its settings. Say where
     * to go first: Android doesn't let an app show anything over them.
     */
    static void openAndroidSettings(Activity a) {
        Intent i = new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS);
        ComponentName c = i.resolveActivity(a.getPackageManager());
        // Android TV has no shortcut to that screen, only an empty stand-in for it.
        if (c == null || c.getPackageName().contains("stub")) i = new Intent(Settings.ACTION_SETTINGS);
        try {
            a.startActivity(i);
        } catch (ActivityNotFoundException e) {
            Popup.toast(a, "Couldn't open Android's settings", Toast.LENGTH_LONG).show();
        }
    }
}
