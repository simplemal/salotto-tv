package it.simplemal.firehome;

import android.Manifest;
import android.accessibilityservice.AccessibilityService;
import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.content.res.ColorStateList;
import android.content.res.Resources;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.Base64;
import android.util.DisplayMetrics;
import android.util.Log;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;
import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.IntConsumer;

/**
 * Behind the task manager: opens it when Menu is held, keeps a recent picture of the app in
 * front, and owns the adb connection. A short Menu still reaches the app: nothing is taken from
 * it but the release of a press that ended up opening the task manager. Back held opens the
 * control panel in the same way. It also holds the Veil's
 * window, the only one Salotto can keep above other apps without another permission.
 */
public final class TaskService extends AccessibilityService {
    private static final long HOLD_MS = 700;
    private static final long STOP_MASK_MS = 800;
    private static final long INSTALL_POLL_MS = 200;
    private static final int INSTALL_TRIES = 50;
    private static final long COVER_AFTER_MS = 250;
    private static final String MASK_DIM = "dim";
    private static final String MASK_WORKING = "working";
    static final int STOP_FAILED = 0;
    static final int STOP_DONE = 1;
    static final int STOP_UP = 2;
    static final int STOP_BACK = 3;
    private static final String MASK_TITLE = "title";
    private static final String MASK_WHEEL = "wheel";
    private static final long ANSWER_WAIT_MS = 30000;
    private static final long ANSWER_POLL_MS = 2000;
    private static final String DOUBLE_HOME = "double_home";
    private static final long RECENTS_ONCE_MS = 2000;
    private static final int PAGE_TRIES = 50;
    private static final long PAGE_TRY_MS = 20;
    private static final int PAGE_BACK_EVERY = 12;
    private static final int PAGE_NO_BACK = -1;
    private static final String ENABLED_SERVICES = Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES;
    private static final String KEY_LIFETIME = "adb_allowed_connection_time";
    private static final String ALARM_SETTINGS = "alarm_manager_constants";
    private static final String ALARM_AT_ONCE = "min_futurity=0";
    private static final String KEYS_FILE = "keys";
    /** Google TV's YouTube and Netflix keys: the app each opens, when the user has chosen another. */
    private static final String APP_KEY = "app_key_";
    static final int[] APP_KEYS = {KeyEvent.KEYCODE_BUTTON_3, KeyEvent.KEYCODE_BUTTON_4};
    /** What each key opens on its own, in the order of APP_KEYS. */
    static final String[] APP_KEY_APPS = {"com.google.android.youtube.tv", "com.netflix.ninja"};
    private static final String KEYS_OFF = "off_by_choice";
    /** Never a service: only there to change the list, see turnOn. */
    private static final String NUDGE = "it.simplemal.firehome/.NoService";
    private static final long NUDGE_MS = 800;
    private static final String QUICK_CHOSEN = "quick_animations";
    private static final long FIRST_PICTURE_MS = 3000;
    private static final long PICTURE_EVERY_MS = 20000;
    /** Protected video never gives a picture: the capture is asked for less and less while it plays. */
    private static final long PICTURE_RAREST_MS = 5 * Fire.MINUTE_MS;
    private static final long PICTURE_WAIT_MS = 600;
    private static final long RETRY_EVERY_MS = Fire.MINUTE_MS;
    private static final long MASK_LIMIT_MS = 30000;
    private static final String MASK_WINDOW = "android.widget.FrameLayout";
    private static final String ANDROID_CLASS = "android.";
    private static final String PACKAGE_NAME = "[A-Za-z0-9._]+";
    /** Protected video reaches a capture as a black frame: the card art is better than that. */
    /** About 16 by 9 pixels: enough to tell a black frame, and far quicker to decode than the whole of it. */
    private static final int SAMPLE_SIZE = 32;
    private static final String NOTHING = "none";
    private static final String TAG = "Salotto";
    /** Fire OS closes adb connections made from the TV itself while this is off, and turns it off at every reboot. */
    private static final String WIRELESS_DEBUGGING = "adb_wifi_enabled";
    private static final int WHEEL_DP = 40;
    /** The wheel in the X's circle: this much of the width on each side, as a fraction. */
    private static final int STOP_WHEEL_ROOM = 5;
    /**
     * One line for each press, and only once Android has taken Amazon's Home in: a Home started
     * after this comes out on top of it. The system's own log only, or the reading falls behind.
     */
    static final String[] LOG_OPTIONS = {"-b", "system", "-v", "brief", "-T", "1", (Fire.ANDROID_9 ? "ActivityManager" : "ActivityTaskManager") + ":I"};
    private static final String HOME_LOG = "logcat " + String.join(" ", LOG_OPTIONS) + " '*:S'";
    private static final String HOME_INTENT = "cat=[" + Intent.CATEGORY_HOME + "]";
    private static final String FROM_SYSTEM = Fire.ANDROID_9 ? "from uid 1000" : "from uid 0";
    private static final long HOME_LOG_START_MS = 1000;
    private static final long HOME_LOG_RETRY_MS = 30000;
    /** From distro/config, the same lists the installer offers. */

    private static volatile TaskService running;
    private static volatile boolean fireSettingsWanted;
    private static long sleepAt;
    private static volatile long lastRetry;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final Runnable picture = this::takePicture;
    private final Runnable holdMenu = this::menuHeld;
    private final Runnable holdBack = this::backHeld;
    private final Runnable holdHome = this::homeHeld;
    /** Google TV's Home key has been held: its release opens nothing more. */
    private boolean homeHeld;
    /** Google's screensaver was on when Home went down: it has to end first. */
    private boolean homeOverDream;
    /** Back reaches the screensaver and ends it: what comes after waits this long, or Back would reach it. */
    private static final long DREAM_END_MS = 200;
    private final Runnable sleepNow = this::sleep;
    private static final String SYSTEM_UI = "com.android.systemui";
    private final BroadcastReceiver screenOn = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            if (cover != null) cover.woke();
        }
    };
    /** The timer belongs to one evening: going to standby in any other way ends it. */
    private final BroadcastReceiver screenOff = new BroadcastReceiver() {
        @Override public void onReceive(Context context, Intent intent) {
            setSleepTimer(0);
            if (panelWindow != null) panelWindow.close();
            if (Fire.GOOGLE_TV && cover != null) cover.asleep();
        }
    };
    private HandlerThread worker;
    private Handler adb;
    private volatile AdbClient client;
    private volatile Runnable homeLog;
    private boolean refused;
    private String wordsLanguage;
    private Resources words;
    private boolean waitsAnswer;
    private boolean keyFired;
    private boolean menuKept;
    private boolean menuForApp;
    private long homeHeldAt;
    private FireSteps fireSteps;
    private boolean okGoesThrough;
    private FrameLayout uninstallMask;
    private final Runnable uncover = this::uncoverUninstall;
    private FrameLayout installMask;
    private IntConsumer stopAnswer;
    private int stopLeaving;
    private long recentsAt;
    private PanelWindow panelWindow;
    /** The app under the panel: seeing it again says nothing has changed. */
    private String panelApp;
    private String front;
    private View veil;
    private HomeCover cover;
    private volatile long pictureEvery = PICTURE_EVERY_MS;

    /** Does `work` on the adb thread and answers on the main one; `off` when the service is not on. */
    private static <T> void onAdb(T off, Function<TaskService, T> work, Consumer<T> done) {
        TaskService service = running;
        if (service == null) {
            done.accept(off);
            return;
        }
        service.adb.post(() -> {
            T result = work.apply(service);
            service.main.post(() -> done.accept(result));
        });
    }

    static boolean running() { return running != null; }

    /** False when the service is off: only it can draw over the app that is starting. */
    static boolean portal(Bitmap home, Bitmap art, int colour, float x, float y, float radius, Runnable shown, Runnable opened) {
        TaskService service = running;
        if (service == null || home == null) return false;
        PortalWindow.open(service, home, art, colour, x, y, radius, shown, opened);
        return true;
    }

    /** Fire OS's Settings stay open until Salotto is in front again. */
    static void wantFireSettings() { fireSettingsWanted = true; }

    static boolean ready() {
        TaskService service = running;
        return service != null && service.client != null;
    }

    /** Runs a command as the shell user. Null without a connection, or if the helper refused. */
    static void shell(String command, Consumer<String> done) {
        onAdb(null, service -> service.run(command), done);
    }

    /** For a press on the remote: the TV may ask about debugging, and the command waits for the answer. */
    static void shellAsked(String command, Consumer<String> done) {
        onAdb(null, service -> {
            service.refused = false;
            service.waitsAnswer = true;
            String output = service.run(command);
            service.waitsAnswer = false;
            return output;
        }, done);
    }

    /**
     * Fire OS's Force stop, under a mask: adb would make the Stick ask about debugging. Answers
     * false if it did not happen.
     */
    static void stop(String pkg, Consumer<Boolean> done) {
        TaskService service = running;
        if (service == null) {
            done.accept(false);
            return;
        }
        if (Fire.GOOGLE_TV) {
            // Google TV's page says «Forza interruzione» and asks again in a window of its own: Fire OS's
            // steps never found it (2026-11-22). Salotto's shell stops the app directly, as Android's own button does.
            onAdb(null, open -> open.ask("stop " + pkg), reply -> service.main.post(() -> done.accept("ok".equals(reply))));
            return;
        }
        String name = HomeApps.label(service, pkg);
        Intent page = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg));
        service.onFirePage(page, new String[][]{Fire.forceStop(service)}, new String[]{service.getString(R.string.task_press_to_close, name)},
            service.getString(R.string.task_closing, name), done);
    }

    /**
     * The X of the task manager is selected: Fire OS's page for this app opens under a picture of
     * the task manager, with Force stop selected, so that the OK on the X is the real press. Those
     * pages take nothing but the real key.
     */
    static void prepareStop(Activity page, View button, String pkg, IntConsumer answer) {
        TaskService service = running;
        // On Google TV the OK on the X stops the app through the shell: nothing to prepare.
        if (service == null || Fire.GOOGLE_TV) {
            answer.accept(STOP_FAILED);
            return;
        }
        DisplayMetrics screen = page.getResources().getDisplayMetrics();
        Bitmap picture = Bitmap.createBitmap(screen.widthPixels / 2, screen.heightPixels / 2, Bitmap.Config.ARGB_8888);
        int[] corner = new int[2];
        button.getLocationOnScreen(corner);
        Rect place = new Rect(corner[0], corner[1], corner[0] + button.getWidth(), corner[1] + button.getHeight());
        Fire.copy(page.getWindow(), picture, () -> service.coverForStop(picture, place, pkg, answer), service.main);
    }

    /** Where the X was: a wheel until an OK there would reach Force stop, the X from then on. */
    private FrameLayout stopKey(FrameLayout cover, Rect place) {
        FrameLayout key = new FrameLayout(this);
        GradientDrawable fill = new GradientDrawable();
        fill.setShape(GradientDrawable.OVAL);
        fill.setColor(Color.WHITE);
        key.setBackground(fill);
        ProgressBar wheel = new ProgressBar(this);
        wheel.setIndeterminateTintList(ColorStateList.valueOf(Fire.INK));
        FrameLayout.LayoutParams inside = new FrameLayout.LayoutParams(-1, -1);
        int room = place.width() / STOP_WHEEL_ROOM;
        inside.setMargins(room, room, room, room);
        key.addView(wheel, inside);
        TextView mark = new TextView(this);
        mark.setText(TasksActivity.CLOSE);
        mark.setTextSize(TasksActivity.CLOSE_SP);
        mark.setTextColor(Fire.INK);
        mark.setGravity(Gravity.CENTER);
        mark.setVisibility(View.GONE);
        key.addView(mark, new FrameLayout.LayoutParams(-1, -1));
        FrameLayout.LayoutParams spot = new FrameLayout.LayoutParams(place.width(), place.height(), Gravity.TOP | Gravity.START);
        spot.leftMargin = place.left;
        spot.topMargin = place.top;
        cover.addView(key, spot);
        return key;
    }

    private static void showStopKey(FrameLayout key, boolean ready) {
        key.getChildAt(0).setVisibility(ready ? View.GONE : View.VISIBLE);
        key.getChildAt(1).setVisibility(ready ? View.VISIBLE : View.GONE);
    }

    private void coverForStop(Bitmap picture, Rect place, String pkg, IntConsumer answer) {
        FrameLayout cover = mask(getString(R.string.task_closing, HomeApps.label(this, pkg)), picture);
        View working = cover.findViewWithTag(MASK_WORKING);
        working.setVisibility(View.GONE);
        cover.findViewWithTag(MASK_DIM).setVisibility(View.GONE);
        FrameLayout key = stopKey(cover, place);
        stopAnswer = answer;
        stopLeaving = STOP_FAILED;
        FireSteps steps = new FireSteps(this, main);
        fireSteps = steps;
        steps.whenLost(() -> showStopKey(key, false));
        Intent page = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + pkg));
        steps.run(page, new String[][]{Fire.forceStop(this)}, step -> showStopKey(key, true), pressed -> {
            fireSteps = null;
            key.setVisibility(View.GONE);
            if (pressed) {
                cover.findViewWithTag(MASK_DIM).setVisibility(View.VISIBLE);
                working.setVisibility(View.VISIBLE);
            }
            int result = pressed ? STOP_DONE : stopLeaving;
            main.postDelayed(() -> steps.leave(() -> main.postDelayed(() -> {
                getSystemService(WindowManager.class).removeView(cover);
                stopAnswer = null;
                answer.accept(result);
            }, COVER_AFTER_MS)), pressed ? STOP_MASK_MS : 0);
        });
    }

    /** Only OK reaches the page, and only once Force stop is selected: up and Back leave the X. */
    private boolean keyOnPreparedStop(KeyEvent event, int key, boolean ok, boolean up) {
        if (ok) return !okReachesPage(event);
        boolean leaves = key == KeyEvent.KEYCODE_DPAD_UP || key == KeyEvent.KEYCODE_BACK;
        if (leaves && up && fireSteps != null) {
            stopLeaving = key == KeyEvent.KEYCODE_BACK ? STOP_BACK : STOP_UP;
            fireSteps.cancel();
        }
        return true;
    }

    /** Decided as OK goes down, and its release follows: half a press would stay held on the page. */
    private boolean okReachesPage(KeyEvent event) {
        boolean up = event.getAction() == KeyEvent.ACTION_UP;
        if (!up && event.getRepeatCount() == 0) okGoesThrough = fireSteps != null && fireSteps.ready();
        boolean through = okGoesThrough;
        if (up) {
            okGoesThrough = false;
            if (through && fireSteps != null) fireSteps.okPressed();
        }
        return through;
    }

    /** Fire OS's own Restart, whose pages stay under the mask until the screen goes off. */
    static void restart() {
        TaskService service = running;
        if (service == null) return;
        if (Fire.GOOGLE_TV) {
            service.askRestart();
            return;
        }
        service.onFirePage(new Intent(Fire.DEVICE_PAGE), new String[][]{Fire.restart(service), Fire.restart(service)},
            new String[]{service.getString(R.string.task_restart_confirm), service.getString(R.string.task_restart_again)},
            service.getString(R.string.task_restarting), null);
    }

    /** `done` null: what comes next is the end of the screen, so the mask stays. Back gives up. */
    private void onFirePage(Intent page, String[][] entries, String[] asks, String working, Consumer<Boolean> done) {
        FrameLayout mask = mask(asks[0], HomeCover.lastPicture());
        TextView title = mask.findViewWithTag(MASK_TITLE);
        View wheel = mask.findViewWithTag(MASK_WHEEL);
        wheel.setVisibility(View.INVISIBLE);
        FireSteps steps = new FireSteps(this, main);
        fireSteps = steps;
        steps.run(page, entries, step -> {
            title.setText(asks[step]);
            wheel.setVisibility(View.INVISIBLE);
        }, pressed -> {
            fireSteps = null;
            if (pressed && done == null) {
                title.setText(working);
                wheel.setVisibility(View.VISIBLE);
                // What looked like a press may not have been one: the screen must come back.
                main.postDelayed(() -> {
                    if (mask.isAttachedToWindow()) getSystemService(WindowManager.class).removeView(mask);
                }, MASK_LIMIT_MS);
                return;
            }
            if (pressed) {
                title.setText(working);
                wheel.setVisibility(View.VISIBLE);
            }
            main.postDelayed(() -> steps.leave(() -> {
                getSystemService(WindowManager.class).removeView(mask);
                if (done != null) done.accept(pressed);
            }), pressed ? STOP_MASK_MS : 0);
        });
    }

    private FrameLayout mask(String words, Bitmap picture) {
        FrameLayout mask = new FrameLayout(this);
        mask.setBackgroundColor(Color.BLACK);
        if (picture != null) {
            ImageView home = new ImageView(this);
            home.setScaleType(ImageView.ScaleType.FIT_XY);
            home.setImageBitmap(picture);
            mask.addView(home, new FrameLayout.LayoutParams(-1, -1));
            View dim = new View(this);
            dim.setTag(MASK_DIM);
            dim.setBackgroundColor(Color.argb(204, 0, 0, 0));
            mask.addView(dim, new FrameLayout.LayoutParams(-1, -1));
        }
        float density = getResources().getDisplayMetrics().density;
        LinearLayout middle = new LinearLayout(this);
        middle.setOrientation(LinearLayout.VERTICAL);
        middle.setTag(MASK_WORKING);
        middle.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView title = new TextView(this);
        title.setText(words);
        title.setTag(MASK_TITLE);
        title.setTextColor(Color.WHITE);
        title.setTextSize(24);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        middle.addView(title, new LinearLayout.LayoutParams(-2, -2));
        ProgressBar wheel = new ProgressBar(this);
        wheel.setIndeterminateTintList(ColorStateList.valueOf(Color.WHITE));
        wheel.setTag(MASK_WHEEL);
        int size = Math.round(WHEEL_DP * density);
        LinearLayout.LayoutParams place = new LinearLayout.LayoutParams(size, size);
        place.topMargin = Math.round(24 * density);
        middle.addView(wheel, place);
        mask.addView(middle, new FrameLayout.LayoutParams(-2, -2, Gravity.CENTER));
        addMask(mask);
        return mask;
    }

    /**
     * Google TV has no Amazon page to press: the mask asks for OK itself, then the shell restarts
     * the device. Any other key gives up. Found on the Chromecast on 2026-11-22: the restart opened
     * Amazon's device page, which is not there, and nothing happened.
     */
    private FrameLayout restartMask;
    private boolean restarting;
    private boolean restartPressed;
    private final Runnable unmaskRestart = this::closeRestart;

    private void askRestart() {
        if (restartMask != null) return;
        restartMask = mask(getString(R.string.task_restart_confirm), HomeCover.lastPicture());
        restartMask.findViewWithTag(MASK_WHEEL).setVisibility(View.INVISIBLE);
        main.postDelayed(unmaskRestart, MASK_LIMIT_MS);
    }

    private boolean keyOnRestart(int key, boolean ok, boolean up) {
        // The release of the OK that chose Riavvia comes here too: only a press begun on the mask counts.
        if (!up) {
            restartPressed = true;
            return true;
        }
        if (restarting || !restartPressed) return true;
        if (!ok) {
            closeRestart();
            return true;
        }
        restarting = true;
        ((TextView) restartMask.findViewWithTag(MASK_TITLE)).setText(R.string.task_restarting);
        restartMask.findViewWithTag(MASK_WHEEL).setVisibility(View.VISIBLE);
        main.removeCallbacks(unmaskRestart);
        // If the device is still here after a while, the restart did not happen: the screen comes back.
        main.postDelayed(unmaskRestart, MASK_LIMIT_MS);
        shell("svc power reboot", output -> {
            if (output == null) main.post(this::closeRestart);
        });
        return true;
    }

    private void closeRestart() {
        main.removeCallbacks(unmaskRestart);
        FrameLayout mask = restartMask;
        restartMask = null;
        restarting = false;
        restartPressed = false;
        if (mask != null && mask.isAttachedToWindow()) getSystemService(WindowManager.class).removeView(mask);
    }

    /**
     * Google's Cast receiver, held awake. With Google's Home in front it stays awake by itself; with
     * Salotto, Android counts it as an app in the background and freezes it, and a phone casting
     * waits for minutes (the Chromecast, 2026-11-22: frozen at 16:02, woken at 16:05 only by the
     * voice key). Bound as Netflix binds it, it lives as long as Salotto's service does.
     */
    private static final String CAST_PACKAGE = "com.google.android.apps.mediashell";
    private static final String CAST_BIND = "com.google.cast.action.BIND";
    private boolean castHeld;
    private final android.content.ServiceConnection castLink = new android.content.ServiceConnection() {
        @Override public void onServiceConnected(android.content.ComponentName name, android.os.IBinder service) { }
        @Override public void onServiceDisconnected(android.content.ComponentName name) { }
        @Override public void onNullBinding(android.content.ComponentName name) { }
    };

    private void holdCast() {
        try {
            castHeld = bindService(new Intent(CAST_BIND).setPackage(CAST_PACKAGE), castLink, Context.BIND_AUTO_CREATE);
        } catch (SecurityException e) {
            Log.w(TAG, "Cast not held", e);
        }
    }

    /** Android's page for an uninstall is white and lasts two seconds. It closes by itself. */
    private void coverUninstall() {
        if (uninstallMask != null) return;
        uninstallMask = mask(getString(R.string.task_uninstalling), HomeCover.lastPicture());
        main.postDelayed(uncover, MASK_LIMIT_MS);
    }

    private void uncoverUninstall() {
        main.removeCallbacks(uncover);
        FrameLayout mask = uninstallMask;
        uninstallMask = null;
        if (mask != null && mask.isAttachedToWindow()) getSystemService(WindowManager.class).removeView(mask);
    }

    /** Over Android's question, the update page as it was: nothing seems to change. */
    private FrameLayout pageMask(Bitmap page) {
        FrameLayout mask = new FrameLayout(this);
        ImageView picture = new ImageView(this);
        picture.setScaleType(ImageView.ScaleType.FIT_XY);
        picture.setImageBitmap(page);
        mask.addView(picture, new FrameLayout.LayoutParams(-1, -1));
        addMask(mask);
        return mask;
    }

    /** A mask lies above the veil, and a picture taken for it has none: it carries its own. */
    private void addMask(FrameLayout mask) {
        mask.setForeground(new ColorDrawable(Veil.color(this)));
        getSystemService(WindowManager.class).addView(mask, new WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.OPAQUE));
    }

    /** Rounded up, so a timer still running never reads zero. */
    static int sleepMinutesLeft() {
        long left = sleepAt - System.currentTimeMillis();
        return left <= 0 ? 0 : (int) ((left + Fire.MINUTE_MS - 1) / Fire.MINUTE_MS);
    }

    /** Zero turns the timer off. */
    static void setSleepTimer(int minutes) {
        TaskService service = running;
        if (service == null) return;
        service.main.removeCallbacks(service.sleepNow);
        sleepAt = minutes == 0 ? 0 : System.currentTimeMillis() + minutes * Fire.MINUTE_MS;
        if (minutes > 0) service.main.postDelayed(service.sleepNow, minutes * Fire.MINUTE_MS);
    }

    private void sleep() {
        sleepAt = 0;
        standby();
    }

    /** Without adb, so that it asks nothing on the TV. */
    static void standby() {
        TaskService service = running;
        if (service == null) return;
        if (service.client != null) shell(Fire.CMD_SLEEP, output -> { });
        else service.performGlobalAction(GLOBAL_ACTION_LOCK_SCREEN);
    }

    static void rememberDoubleHome(Context context, boolean on) {
        HomeCover.doubleHome = on;
        context.getSharedPreferences(KEYS_FILE, MODE_PRIVATE).edit().putBoolean(DOUBLE_HOME, on).apply();
    }

    /** The Home key's cover goes now: the Home under it already shows the same thing. */
    /** The Home key's cover goes now: the Home under it shows the same colour, and closes it. */
    static void dropHomeCover() {
        TaskService service = running;
        if (service != null && service.cover != null) service.cover.drop();
    }

    /** The Home key's closing is being drawn by the cover: the Home leaves it to it. */
    static boolean coverCloses() {
        TaskService service = running;
        return service != null && service.cover != null && service.cover.closingHere();
    }

    /** Back from an app opened from the wheel: its circle closes over everything. False if it cannot. */
    static boolean closeOverAll() {
        TaskService service = running;
        return service != null && service.cover != null && service.cover.closeOverAll();
    }

    /** Runs once the Home key's cover is gone; at once without the service. */
    static void afterHomeCover(Runnable then) {
        TaskService service = running;
        if (service != null && service.cover != null) service.cover.whenGone(then);
        else then.run();
    }

    static void homeBack() {
        TaskService service = running;
        if (service != null && service.cover != null) service.cover.homeBack();
    }

    /** Applies what Veil says now. */
    static void veilChanged() {
        TaskService service = running;
        if (service != null) service.showVeil();
    }

    /** One window that never takes the focus or a touch, and is drawn once. */
    private void showVeil() {
        int color = Veil.color(this);
        WindowManager windows = getSystemService(WindowManager.class);
        if (color == Color.TRANSPARENT) {
            if (veil != null) windows.removeView(veil);
            veil = null;
            return;
        }
        if (veil == null) {
            veil = new View(this);
            windows.addView(veil, new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
                PixelFormat.TRANSLUCENT));
        }
        veil.setBackgroundColor(color);
    }

    /** Hands the way back over to the shell. Salotto ends soon after this answers. */
    static void rollback(String apk, String verdict, Consumer<Boolean> done) {
        onAdb(false, service -> "ok".equals(service.ask("rollback " + apk + " " + verdict)), done);
    }

    /**
     * Android asks before an app updates itself. This answers only for the update just accepted on
     * UpdateActivity, under a mask: the mask goes with Salotto when the new version takes over.
     */
    static void pressInstall() {
        TaskService service = running;
        if (service == null) return;
        service.main.post(() -> {
            service.installMask = service.pageMask(Cover.page());
            service.pressInstall(INSTALL_TRIES);
        });
    }

    private void pressInstall(int tries) {
        if (installMask == null) return;
        AccessibilityNodeInfo root = getRootInActiveWindow();
        if (root != null && Fire.INSTALLER.contentEquals(String.valueOf(root.getPackageName()))) {
            List<AccessibilityNodeInfo> buttons = new ArrayList<>(root.findAccessibilityNodeInfosByViewId(Fire.INSTALL_BUTTON));
            buttons.addAll(root.findAccessibilityNodeInfosByViewId(Fire.INSTALL_BUTTON_9));
            for (String word : Fire.install(this)) buttons.addAll(root.findAccessibilityNodeInfosByText(word));
            for (AccessibilityNodeInfo button : buttons) {
                if (button.isClickable() && button.isEnabled() && button.performAction(AccessibilityNodeInfo.ACTION_CLICK)) return;
            }
        }
        if (tries > 0) main.postDelayed(() -> pressInstall(tries - 1), INSTALL_POLL_MS);
        else installEnded();
    }

    /** With the mask gone the person can still answer Android's window. */
    static void installEnded() {
        TaskService service = running;
        if (service == null) return;
        service.main.post(() -> {
            if (service.installMask != null) service.getSystemService(WindowManager.class).removeView(service.installMask);
            service.installMask = null;
        });
    }

    /** Lets a connection refused on the TV be tried again, now that someone asked: once a minute, a try is costly. */
    static void retry() {
        TaskService service = running;
        if (service == null || service.client != null) return;
        long now = SystemClock.elapsedRealtime();
        if (lastRetry != 0 && now - lastRetry < RETRY_EVERY_MS) return;
        lastRetry = now;
        service.adb.post(() -> {
            service.refused = false;
            service.waitsAnswer = true;
            service.connected();
            service.waitsAnswer = false;
        });
    }

    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(Language.apply(base));
    }

    /** A service outlives a change of language: its words are looked up each time. */
    @Override public Resources getResources() {
        String code = Language.code(getBaseContext());
        if (!code.equals(wordsLanguage)) {
            wordsLanguage = code;
            words = Language.apply(getBaseContext()).getResources();
        }
        return words;
    }

    @Override protected void onServiceConnected() {
        worker = new HandlerThread("adb");
        worker.start();
        adb = new Handler(worker.getLooper());
        running = this;
        registerReceiver(screenOff, new IntentFilter(Intent.ACTION_SCREEN_OFF));
        if (Fire.GOOGLE_TV) registerReceiver(screenOn, new IntentFilter(Intent.ACTION_SCREEN_ON));
        if (Fire.GOOGLE_TV) holdCast();
        if (Fire.GOOGLE_TV && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                getSystemService(android.net.ConnectivityManager.class).registerDefaultNetworkCallback(networkBack);
            } catch (RuntimeException e) {
                Log.w(TAG, "No network watch", e);
            }
        }
        cover = new HomeCover(this);
        showVeil();
        HomeCover.doubleHome = getSharedPreferences(KEYS_FILE, MODE_PRIVATE).getBoolean(DOUBLE_HOME, false);
        startHomeLog();
        endFixer();
        adb.post(() -> AdbClient.shareKey(this));
        // At power-on Amazon's Home comes after this and says so; after a restart it is already up.
        cover.amazonShown();
        if (Updater.installed(this)) {
            startActivity(new Intent(this, UpdateActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_NO_ANIMATION)
                .putExtra(UpdateActivity.EXTRA_AFTER, true));
        }
    }

    @Override public void onDestroy() {
        if (Fire.GOOGLE_TV && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            try {
                getSystemService(android.net.ConnectivityManager.class).unregisterNetworkCallback(networkBack);
            } catch (RuntimeException e) {
                // Was not watching.
            }
        }
        if (castHeld) {
            castHeld = false;
            try {
                unbindService(castLink);
            } catch (IllegalArgumentException e) {
                // Already gone with the service.
            }
        }
        running = null;
        sleepAt = 0;
        if (panelWindow != null) panelWindow.close();
        unregisterReceiver(screenOff);
        if (Fire.GOOGLE_TV) unregisterReceiver(screenOn);
        main.removeCallbacksAndMessages(null);
        if (cover != null) cover.close();
        if (homeLog != null) homeLog.run();
        if (worker != null) {
            adb.post(this::disconnect);
            worker.quitSafely();
        }
        super.onDestroy();
    }

    @Override public void onInterrupt() {}

    @Override public void onAccessibilityEvent(AccessibilityEvent event) {
        CharSequence pkg = event.getPackageName();
        if (event.getEventType() != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED || pkg == null) return;
        String name = pkg.toString();
        String page = String.valueOf(event.getClassName());
        // Masks, the veil and messages are windows of Android's own classes, not pages: the app under them stays.
        boolean realPage = !page.startsWith(ANDROID_CLASS);
        if (name.equals(getPackageName()) && !realPage) return;
        // Woken into YouTube or a Cast, not Google's Home: Salotto's picture must not stay over it.
        if (Fire.GOOGLE_TV && realPage && !name.equals(getPackageName()) && !Fire.SYSTEM_HOME.equals(name)
            && !name.equals(SYSTEM_UI)) cover.wakeOver();
        if (panelWindow != null && realPage && !name.equals(panelApp)
            && (HomeApps.isHome(this, name) || HomeApps.isUserApp(this, name))) panelWindow.close();
        if (name.equals(Fire.INSTALLER) && page.endsWith(Fire.UNINSTALL_PROGRESS)) coverUninstall();
        // The mask is a window too, and it would take itself for whatever comes next.
        else if (!MASK_WINDOW.equals(page)) uncoverUninstall();
        if (Fire.SYSTEM_HOME_PAGE.equals(page)) cover.amazonShown();
        if (name.equals(getPackageName())) fireSettingsWanted = false;
        // A remote's Settings key opens Fire OS's page, from any app: only the link in Salotto's stays.
        if (!fireSettingsWanted && Fire.SETTINGS_PAGE.contentEquals(String.valueOf(event.getClassName()))) openSettings();
        // The recent apps key of the newer remotes goes straight to Fire OS: no app ever hears it.
        if (Fire.RECENTS_PAGE.contentEquals(String.valueOf(event.getClassName()))) recentsPageShown();
        if (Fire.ANDROID_9 && Fire.HOME_HELD_PAGE.contentEquals(String.valueOf(event.getClassName()))) homeHeldPageShown();
        if (name.equals(getPackageName()) || HomeApps.isUserApp(this, name)) cover.appOpened();
        if (name.equals(front)) return;
        if (HomeApps.isUserApp(this, name)) front = name;
        else if (HomeApps.isHome(this, name)) front = null;
        else return;
        main.removeCallbacks(picture);
        pictureEvery = PICTURE_EVERY_MS;
        if (front != null) main.postDelayed(picture, FIRST_PICTURE_MS);
    }

    @Override protected boolean onKeyEvent(KeyEvent event) {
        int key = event.getKeyCode();
        if (Fire.GOOGLE_TV && cover != null) cover.wakeOver();
        boolean ok = key == KeyEvent.KEYCODE_DPAD_CENTER || key == KeyEvent.KEYCODE_ENTER;
        boolean up = event.getAction() == KeyEvent.ACTION_UP;
        if (panelWindow != null && panelWindow.key(event)) return true;
        if (stopAnswer != null) return keyOnPreparedStop(event, key, ok, up);
        if (restartMask != null && key != KeyEvent.KEYCODE_HOME) return keyOnRestart(key, ok, up);
        // Home gives up the restart and goes on as Home.
        if (restartMask != null && !restarting) closeRestart();
        if (Fire.GOOGLE_TV && key == KeyEvent.KEYCODE_HOME && cover != null) return googleHome(event);
        if (Fire.GOOGLE_TV && appKey(event)) return true;
        // Under a mask a press would move on a page nobody can see, a step from Reset or Uninstall.
        if (fireSteps != null && !ok && key != KeyEvent.KEYCODE_BACK && key != KeyEvent.KEYCODE_HOME) return true;
        if (ok && fireSteps != null) return !okReachesPage(event);
        if (key != KeyEvent.KEYCODE_MENU && key != KeyEvent.KEYCODE_BACK) return false;
        boolean menu = key == KeyEvent.KEYCODE_MENU;
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0 && menu) {
                boolean overApp = front != null || appOnScreen() != null;
                menuKept = overApp && !Fire.ANDROID_9;
                menuForApp = overApp && Fire.ANDROID_9;
            }
            if (event.getRepeatCount() == 0 && !TasksActivity.showing && panelWindow == null && !(menu && menuForApp)) {
                keyFired = false;
                main.postDelayed(menu ? holdMenu : holdBack, HOLD_MS);
            }
            return menu && menuKept;
        }
        main.removeCallbacks(holdMenu);
        main.removeCallbacks(holdBack);
        if (key == KeyEvent.KEYCODE_BACK && fireSteps != null) fireSteps.cancel();
        boolean fired = keyFired;
        keyFired = false;
        if (fired && key == KeyEvent.KEYCODE_BACK && TasksActivity.showing) endBack();
        if (menu && menuKept) {
            menuKept = false;
            if (!fired && panelWindow == null) menuToApp();
            return true;
        }
        // Back's release always goes on: Android TV reads Back with OK as a shortcut, and a Back
        // that never ends swallows every OK after it.
        return fired && menu;
    }

    /**
     * On Google TV the Home key comes here before Google's Home hears it: kept here, Google's never
     * starts and Salotto comes at once. Held, it opens Salotto's control panel, as on Fire OS 7.
     * With the screen off it is kept here too: Android wakes the TV before the key reaches this
     * filter, and let go on it showed Google's Home for a moment (2026-11-18).
     */
    private boolean googleHome(KeyEvent event) {
        if (event.getAction() == KeyEvent.ACTION_DOWN) {
            if (event.getRepeatCount() == 0) {
                homeHeld = false;
                homeOverDream = dreaming();
                main.postDelayed(holdHome, ViewConfiguration.getLongPressTimeout());
            }
            return true;
        }
        main.removeCallbacks(holdHome);
        if (!homeHeld) afterDream(cover::heard);
        homeHeld = false;
        return true;
    }

    /**
     * Google's screensaver never hears the Home key Salotto keeps, so it stayed under Salotto and took
     * the next arrow (2026-11-18). Back ends it, as the remote's own Back does.
     */
    private void afterDream(Runnable then) {
        if (!homeOverDream) {
            then.run();
            return;
        }
        homeOverDream = false;
        performGlobalAction(GLOBAL_ACTION_BACK);
        main.postDelayed(then, DREAM_END_MS);
    }

    private boolean dreaming() {
        AccessibilityNodeInfo active = getRootInActiveWindow();
        CharSequence pkg = active == null ? null : active.getPackageName();
        return pkg != null && Fire.GOOGLE_SAVER.startsWith(pkg + "/");
    }

    /**
     * Google TV's YouTube and Netflix keys, when the user has chosen another app for one: they too
     * come here first. Left alone, or with the screen off, they go on to Google TV, which also wakes the TV.
     */
    private boolean appKey(KeyEvent event) {
        String pkg = appKeyChoice(this, event.getKeyCode());
        if (pkg == null || !getSystemService(PowerManager.class).isInteractive()) return false;
        Intent open = getPackageManager().getLeanbackLaunchIntentForPackage(pkg);
        if (open == null) open = getPackageManager().getLaunchIntentForPackage(pkg);
        if (open == null) return false;
        if (event.getAction() == KeyEvent.ACTION_UP) startActivity(open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        return true;
    }

    /** The app chosen for a key of APP_KEYS, or null for the one Google TV opens. */
    static String appKeyChoice(Context context, int key) {
        return context.getSharedPreferences(KEYS_FILE, MODE_PRIVATE).getString(APP_KEY + key, null);
    }

    static void chooseAppKey(Context context, int key, String pkg) {
        context.getSharedPreferences(KEYS_FILE, MODE_PRIVATE).edit().putString(APP_KEY + key, pkg).apply();
    }

    private void homeHeld() {
        homeHeld = true;
        afterDream(this::openPanelHere);
    }

    /**
     * An app can answer Menu the moment it goes down, Netflix with its search, before a hold can be
     * told from a press. So over an app the key stays here, and only the shell can hand a short
     * press back: without it, on a cable, the app does not get it. What the shell sends never
     * comes through this filter.
     */
    private void menuToApp() {
        if (client != null) adb.post(() -> run("input keyevent " + KeyEvent.KEYCODE_MENU));
    }

    /** A Stick updated from when Fixer had the Home key: the two would answer every press. */
    private void endFixer() {
        String current = Settings.Secure.getString(getContentResolver(), ENABLED_SERVICES);
        if (current == null || !current.contains(Fire.OLD_FIXER)) return;
        List<String> services = new ArrayList<>();
        for (String service : current.split(":")) {
            if (!service.startsWith(Fire.OLD_FIXER)) services.add(service);
        }
        try {
            Settings.Secure.putString(getContentResolver(), ENABLED_SERVICES, TextUtils.join(":", services));
        } catch (SecurityException e) {
            Log.w(TAG, "No permission yet to end Fixer", e);
        }
    }

    /** Salotto may have restarted under an app, and then nothing has said which one it is. */
    private String appOnScreen() {
        AccessibilityNodeInfo active = getRootInActiveWindow();
        CharSequence pkg = active == null ? null : active.getPackageName();
        return pkg != null && HomeApps.isUserApp(this, pkg.toString()) ? pkg.toString() : null;
    }

    /** Left under the task manager, the page would come back when that closes. */
    private void recentsPageShown() {
        long now = SystemClock.elapsedRealtime();
        if (now - recentsAt < RECENTS_ONCE_MS) return;
        recentsAt = now;
        holdScreen();
        closePage(Fire.SYSTEM_HOME, this::openTasks, PAGE_TRIES, PAGE_NO_BACK);
    }

    /** From the system log when it can be: Fire OS's page starts black, well before anyone hears of it. */
    private void holdScreen() {
        cover.hold(front == null ? HomeCover.lastPicture() : BitmapFactory.decodeFile(RunningApps.picture(this, front).getPath()));
    }

    static void tasksShown() {
        TaskService service = running;
        if (service != null) service.cover.letGo();
    }

    /**
     * Back before the page has the focus would go to the app under it, and a page just opened can
     * ignore its first one. `sinceBack` counts the tries since the last Back.
     */
    private void closePage(String pkg, Runnable then, int tries, int sinceBack) {
        AccessibilityNodeInfo active = getRootInActiveWindow();
        boolean there = active != null && pkg.contentEquals(active.getPackageName());
        boolean asked = sinceBack != PAGE_NO_BACK;
        if (tries == 0 || asked && !there) {
            then.run();
            return;
        }
        boolean back = there && (!asked || sinceBack >= PAGE_BACK_EVERY);
        if (back) performGlobalAction(GLOBAL_ACTION_BACK);
        int next = back ? 0 : asked ? sinceBack + 1 : PAGE_NO_BACK;
        main.postDelayed(() -> closePage(pkg, then, tries - 1, next), PAGE_TRY_MS);
    }

    /** Fire OS's own page may already have paused the Home: `front` still says where this was. */
    private boolean overHome() { return MainActivity.showing || panelApp == null && front == null; }

    private void openPanel() {
        if (panelWindow != null) return;
        if (overHome()) {
            startActivity(new Intent(this, MainActivity.class).putExtra(MainActivity.OPEN_PANEL, true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            return;
        }
        panelWindow = new PanelWindow(Language.apply(getBaseContext()), getSystemService(WindowManager.class),
            () -> {
                panelWindow = null;
                panelApp = null;
            });
        panelWindow.open();
    }

    static boolean keysOn(Context context) {
        String services = Settings.Secure.getString(context.getContentResolver(), ENABLED_SERVICES);
        return services != null && Arrays.asList(services.split(":")).contains(serviceName(context));
    }

    /** Keeps every other service exactly as it is. */
    static void setKeys(Context context, boolean on) {
        putServices(context, on ? serviceName(context) : null);
    }

    /** The other services as they are, then this one, if any. */
    private static void putServices(Context context, String added) {
        String name = serviceName(context);
        String current = Settings.Secure.getString(context.getContentResolver(), ENABLED_SERVICES);
        List<String> services = new ArrayList<>();
        if (current != null) {
            for (String service : current.split(":")) {
                if (!service.isEmpty() && !service.equals(name) && !service.equals(NUDGE)) services.add(service);
            }
        }
        if (added != null) services.add(added);
        Settings.Secure.putString(context.getContentResolver(), ENABLED_SERVICES, TextUtils.join(":", services));
        Settings.Secure.putInt(context.getContentResolver(), Settings.Secure.ACCESSIBILITY_ENABLED, 1);
    }

    /**
     * On again after Android stopped it. A service whose app was stopped stays "crashed" for Android,
     * which then skips it even when it is listed again, until the list changes without it: so first a
     * list with a name that is no service, then the one with Salotto. Seen on the Android 11 emulator,
     * 2026-11-15: listed again at once, it stayed unbound.
     */
    private static void turnOn(Context context, Runnable done) {
        putServices(context, NUDGE);
        new Handler(Looper.getMainLooper()).postDelayed(() -> {
            try {
                setKeys(context, true);
            } catch (SecurityException e) {
                Log.w(TAG, "No permission yet for the keys", e);
            }
            if (done != null) done.run();
        }, NUDGE_MS);
    }

    /**
     * Android forgets an adb key after a week, by the clock. After a restart this Stick starts weeks
     * behind and then jumps ahead, which makes the key look expired. Zero means it never expires.
     * The user chose this on 2026-10-31, knowing that it also keeps other approved computers.
     */
    static void keepAdbKey(Context context) {
        try {
            Settings.Global.putLong(context.getContentResolver(), KEY_LIFETIME, 0);
        } catch (SecurityException e) {
            Log.w(TAG, "No permission yet for the adb key", e);
        }
    }

    /**
     * On, unless the person turned it off in the Settings. Fire OS takes it away when it stops all of
     * Salotto: by hand, or on Fire OS 7 as Salotto's screensaver ends (issue #4). The Home key then
     * went to Amazon until someone put it back with adb (issue #5): opening Salotto puts it back.
     */
    static void keysUnlessOff(Context context) {
        if (context.getSharedPreferences(KEYS_FILE, Context.MODE_PRIVATE).getBoolean(KEYS_OFF, false) || keysOn(context)) return;
        try {
            turnOn(context.getApplicationContext(), null);
        } catch (SecurityException e) {
            Log.w(TAG, "No permission yet for the keys", e);
        }
    }

    /** The choice in the Settings, kept: only the person turns it off for good. Done runs once it is on. */
    static void chooseKeys(Context context, boolean on, Runnable done) {
        if (on) turnOn(context.getApplicationContext(), done);
        else setKeys(context, false);
        context.getSharedPreferences(KEYS_FILE, Context.MODE_PRIVATE).edit().putBoolean(KEYS_OFF, !on).apply();
    }

    /** Android 9 keeps every alarm 5 s away, and the Home key needs one at once. Fire OS may reset this with an update. */
    static void alarmsAtOnce(Context context) {
        if (!Fire.ANDROID_9) return;
        try {
            String now = Settings.Global.getString(context.getContentResolver(), ALARM_SETTINGS);
            if (now != null && now.contains(ALARM_AT_ONCE)) return;
            Settings.Global.putString(context.getContentResolver(), ALARM_SETTINGS, now == null ? ALARM_AT_ONCE : now + "," + ALARM_AT_ONCE);
        } catch (SecurityException e) {
            Log.w(TAG, "No permission yet for the alarms", e);
        }
    }

    /** On from the first start, as with the keys. Whoever turns them off in the Settings keeps that. */
    static void quickAnimationsByDefault(Context context) {
        SharedPreferences first = context.getSharedPreferences(KEYS_FILE, Context.MODE_PRIVATE);
        if (first.getBoolean(QUICK_CHOSEN, false)) return;
        try {
            Settings.Global.putFloat(context.getContentResolver(), Settings.Global.WINDOW_ANIMATION_SCALE, SettingsActivity.QUICK_SCALE);
            Settings.Global.putFloat(context.getContentResolver(), Settings.Global.TRANSITION_ANIMATION_SCALE, SettingsActivity.QUICK_SCALE);
            first.edit().putBoolean(QUICK_CHOSEN, true).apply();
        } catch (SecurityException e) {
            Log.w(TAG, "No permission yet for the animations", e);
        }
    }

    private static String serviceName(Context context) {
        return context.getPackageName() + "/" + TaskService.class.getName();
    }

    /** Home held would be the natural key, but Fire OS answers that with a page of its own, which stops the video. */
    private void menuHeld() {
        keyFired = true;
        openPanelHere();
    }

    private void openPanelHere() {
        if (front == null) front = appOnScreen();
        panelApp = front;
        openPanel();
    }

    /** With no shell to hand Menu back, over an app it stays with the app, and Home held opens the panel. */
    private void homeHeldPageShown() {
        long now = SystemClock.elapsedRealtime();
        if (now - homeHeldAt < RECENTS_ONCE_MS) return;
        homeHeldAt = now;
        closePage(Fire.SETTINGS, this::openPanelHere, PAGE_TRIES, PAGE_NO_BACK);
    }

    private void openSettings() {
        startActivity(new Intent(this, SettingsActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP));
    }

    /**
     * Focus moves while Back is down, so the system never closes that press, and the OK keys on
     * the task manager would count as Back with OK. A whole Back of our own closes it there.
     */
    private void endBack() {
        TasksActivity.ownBack = true;
        performGlobalAction(GLOBAL_ACTION_BACK);
    }

    private void backHeld() {
        keyFired = true;
        String pkg = front;
        if (pkg == null || client == null) {
            openTasks();
            return;
        }
        // The picture must be taken before the task manager covers the app.
        AtomicBoolean opened = new AtomicBoolean();
        Runnable open = () -> {
            if (opened.compareAndSet(false, true)) openTasks();
        };
        main.postDelayed(open, PICTURE_WAIT_MS);
        adb.post(() -> {
            save(pkg);
            main.post(open);
        });
    }

    private void openTasks() {
        startActivity(new Intent(this, TasksActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    }

    private void takePicture() {
        String pkg = front;
        if (pkg == null) return;
        if (getSystemService(PowerManager.class).isInteractive()) {
            adb.post(() -> pictureEvery = save(pkg) ? PICTURE_EVERY_MS : Math.min(2 * pictureEvery, PICTURE_RAREST_MS));
        }
        main.postDelayed(picture, pictureEvery);
    }

    // Everything below runs on the adb thread.

    private boolean connected() {
        if (client != null) return true;
        if (refused || Fire.ANDROID_9) return false;
        AdbClient opened = null;
        try {
            boolean asks = waitsAnswer || Settings.Global.getInt(getContentResolver(), WIRELESS_DEBUGGING, 0) == 0;
            Settings.Global.putInt(getContentResolver(), WIRELESS_DEBUGGING, 1);
            opened = open(asks);
            opened.openShell("CLASSPATH=" + getPackageCodePath() + " app_process / " + ShellHelper.class.getName());
            if (!"ready".equals(opened.readLine())) throw new IOException("Helper did not start");
            client = opened;
            startHomeLog();
            return true;
        } catch (IOException | GeneralSecurityException | SecurityException e) {
            Log.w(TAG, "No adb connection", e);
            if (opened != null) opened.close();
            refused = true;
            return false;
        }
    }

    /** Android asks on the TV the first time after each restart: the answer takes a moment. */
    private AdbClient open(boolean asks) throws IOException, GeneralSecurityException {
        long limit = SystemClock.elapsedRealtime() + (asks ? ANSWER_WAIT_MS : 0);
        while (true) {
            try {
                return AdbClient.connect(this);
            } catch (IOException e) {
                if (SystemClock.elapsedRealtime() >= limit) throw e;
                SystemClock.sleep(ANSWER_POLL_MS);
            }
        }
    }

    /**
     * READ_LOGS, given at installation, needs no adb: nothing is asked on the TV at startup. Without
     * it the log takes an adb connection of its own, once there is one. From Android 13 an app that
     * reads the log with READ_LOGS makes Android ask on the screen, «Vuoi consentire all'app Salotto
     * di accedere a tutti i log», at every start (the Chromecast, Android 14, 2026-11-22): there
     * the log is read through adb, as the shell, which Android does not ask about.
     */
    private void startHomeLog() {
        boolean own = Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU
            && checkSelfPermission(Manifest.permission.READ_LOGS) == PackageManager.PERMISSION_GRANTED;
        if (homeLog != null) return;
        if (!own && client == null) {
            // There the connection is made now, not at the first command: the log is what covers Google's Home.
            // Not in the first moments after power-on: finding the port is heavy, and Salotto's own Home
            // was coming seconds late (2026-11-22).
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && adb != null) {
                adb.removeCallbacks(connectForLog);
                adb.postDelayed(connectForLog, Math.max(0, BOOT_QUIET_MS - SystemClock.elapsedRealtime()));
            }
            return;
        }
        Thread thread = new Thread(own ? this::watchOwnLog : this::watchHomeLog, "home-log");
        thread.setDaemon(true);
        thread.start();
    }

    /** After power-on the adb connection for the log waits until this much time has passed. */
    private static final long BOOT_QUIET_MS = 60000;
    /** Wireless debugging comes back a moment after the Wi-Fi. */
    private static final long AFTER_NETWORK_MS = 5000;
    private final Runnable connectForLog = this::connected;

    /**
     * Wireless debugging needs the Wi-Fi: with none at power-on the connection fails and was never
     * tried again (2026-11-22, the Wi-Fi turned off for a test). When a network comes, it is tried again.
     */
    private final android.net.ConnectivityManager.NetworkCallback networkBack = new android.net.ConnectivityManager.NetworkCallback() {
        @Override public void onAvailable(android.net.Network network) {
            if (client != null || adb == null) return;
            adb.postDelayed(() -> {
                if (client != null) return;
                refused = false;
                if (homeLog == null) connected();
            }, Math.max(AFTER_NETWORK_MS, BOOT_QUIET_MS - SystemClock.elapsedRealtime()));
        }
    };

    private void watchOwnLog() {
        try {
            List<String> command = new ArrayList<>(Arrays.asList("logcat"));
            command.addAll(Arrays.asList(LOG_OPTIONS));
            command.add("*:S");
            Process log = new ProcessBuilder(command).start();
            homeLog = log::destroy;
            BufferedReader lines = new BufferedReader(new InputStreamReader(log.getInputStream(), StandardCharsets.UTF_8));
            follow(lines::readLine);
        } catch (IOException e) {
            Log.w(TAG, "No Home log", e);
        }
        afterHomeLog();
    }

    private void watchHomeLog() {
        try (AdbClient log = AdbClient.connect(this)) {
            log.openShell(HOME_LOG);
            log.waitForever();
            homeLog = log::close;
            follow(log::readLine);
        } catch (IOException | GeneralSecurityException e) {
            Log.w(TAG, "No Home log", e);
        }
        afterHomeLog();
    }

    private void follow(LogLines lines) throws IOException {
        long started = SystemClock.elapsedRealtime();
        for (String line; (line = lines.next()) != null; ) {
            // logcat first repeats the last line it has: that press is long over.
            if (SystemClock.elapsedRealtime() - started <= HOME_LOG_START_MS) continue;
            if (line.contains(Fire.RECENTS_ACTION)) {
                main.post(this::holdScreen);
            } else if (cover != null && amazonHome(line)) {
                cover.heard();
            }
        }
    }

    /** The log line of a Home press that Android sent to Amazon's Home. */
    static boolean amazonHome(String line) {
        return line.contains(HOME_INTENT) && line.contains(Fire.SYSTEM_HOME) && line.contains(FROM_SYSTEM);
    }

    private void afterHomeLog() {
        homeLog = null;
        if (running == this) main.postDelayed(this::startHomeLog, HOME_LOG_RETRY_MS);
    }

    private interface LogLines {
        String next() throws IOException;
    }

    private String run(String command) {
        String reply = ask("run " + Base64.encodeToString(command.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
        return NOTHING.equals(reply) ? null
            : new String(Base64.decode(reply, Base64.DEFAULT), StandardCharsets.UTF_8);
    }

    /** Asked for by the person, who was told that the TV may ask about debugging first. */
    static void turnOffAgain(List<String> names, Consumer<Boolean> done) {
        TaskService service = running;
        if (service == null) {
            done.accept(false);
            return;
        }
        service.adb.post(() -> {
            service.refused = false;
            boolean connected = service.connected();
            if (connected) {
                List<String> staysOn = new ArrayList<>();
                for (String name : names) {
                    String output = name.matches(PACKAGE_NAME) ? service.run("pm disable-user --user 0 " + name) : null;
                    if (output == null || !output.contains("disabled-user")) staysOn.add(name);
                }
                // Refused for good: asking again at every start would change nothing.
                Reenabled.leaveOn(service, staysOn);
            }
            service.main.post(() -> done.accept(connected));
        });
    }

    private void disconnect() {
        if (client != null) client.close();
        client = null;
    }

    private String ask(String line) {
        if (!connected()) return NOTHING;
        AdbClient open = client;
        if (open == null) return NOTHING;
        try {
            open.writeLine(line);
            return open.readLine();
        } catch (IOException e) {
            disconnect();
            return NOTHING;
        }
    }

    /** True when the app gave a picture worth keeping. */
    private boolean save(String pkg) {
        if (client == null) return false;
        String reply = ask("shot");
        if (NOTHING.equals(reply)) return false;
        byte[] jpeg = Base64.decode(reply, Base64.DEFAULT);
        BitmapFactory.Options small = new BitmapFactory.Options();
        small.inSampleSize = SAMPLE_SIZE;
        Bitmap sample = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.length, small);
        if (sample == null) return false;
        boolean blank = RunningApps.blank(sample);
        sample.recycle();
        if (blank) return false;
        File file = RunningApps.picture(this, pkg);
        try {
            file.getParentFile().mkdirs();
            Bytes.write(file, jpeg);
        } catch (IOException e) {
            file.delete();
        }
        return true;
    }
}
