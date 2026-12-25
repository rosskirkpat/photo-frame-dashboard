package com.wesbos.homehq;

import android.app.Activity;
import android.app.admin.DevicePolicyManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.util.Log;
import android.view.WindowManager;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileReader;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Turns the screen really off for the dashboard. How is chosen per frame, and saved:
 *   adb shell am start -n com.wesbos.homehq/.MainActivity --es screenoff backlight
 * - lock: sleeps like the power button. Needs the ScreenAdmin right, and a touchscreen that stays on in sleep:
 *     adb shell dpm set-active-admin com.wesbos.homehq/.ScreenAdmin
 * - backlight: stays awake and writes 0 to the backlight as root, so touch keeps working.
 * - dim (the default): window brightness 0, which on many panels is still faintly lit.
 * The ideas and measurements are from sambartle's fork (MIT). Call it on the UI thread.
 */
final class ScreenPower {
  static final String EXTRA = "screenoff";
  private static final String PREF_OWES_AUTO = "owes_auto_brightness";
  private static final String PREF_BRIGHTNESS = "owes_brightness";
  private static final String PREF_LEVEL = "brightness";
  private static final int SAFE_LEVEL = 60;
  /** The slider stops here, so nobody can lose the menu on a black screen. */
  static final int MIN_BRIGHTNESS = 10;
  private static final long HOLD_MS = 500;

  private final Activity activity;
  private final SharedPreferences prefs;
  private final PowerManager power;
  private final Handler handler = new Handler(Looper.getMainLooper());
  /** One thread, so going dark and lighting up can't overlap. */
  private final ExecutorService root = Executors.newSingleThreadExecutor();
  private final PowerManager.WakeLock awake;
  private boolean wanted;
  private volatile boolean dark;
  private int level = -1;

  ScreenPower(Activity activity) {
    this.activity = activity;
    prefs = activity.getSharedPreferences(MainActivity.PREFS, Context.MODE_PRIVATE);
    power = (PowerManager) activity.getSystemService(Context.POWER_SERVICE);
    awake = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "homehq:screenoff");
    awake.setReferenceCounted(false);
    // A kiosk that died while dark left the panel black
    if (mode().equals("backlight") && (readLevel() == 0 || prefs.getBoolean(PREF_OWES_AUTO, false))) light();
    else setWindowDim(false);
  }

  void applyFlag(Intent intent) {
    String mode = intent == null ? null : intent.getStringExtra(EXTRA);
    if (mode == null) return;
    if (!mode.equals("lock") && !mode.equals("backlight") && !mode.equals("dim")) {
      Log.w(MainActivity.TAG, "Unknown screenoff mode. Use lock, backlight or dim");
      return;
    }
    set(false);
    prefs.edit().putString(EXTRA, mode).apply();
    Log.i(MainActivity.TAG, "Screen off mode " + mode);
  }

  String mode() {
    return prefs.getString(EXTRA, "dim");
  }

  /** The brightness set in the menu, in percent, or 0 to leave it to Android. */
  int brightness() {
    return prefs.getInt(PREF_LEVEL, 0);
  }

  /** Only while Home HQ is in front: Android's own setting, and other apps, stay as they are. */
  void setBrightness(int percent) {
    if (percent == 0) prefs.edit().remove(PREF_LEVEL).apply();
    else prefs.edit().putInt(PREF_LEVEL, Math.max(MIN_BRIGHTNESS, Math.min(100, percent))).apply();
    if (!wanted) setWindowDim(false);
  }

  /** What Android would use, in percent. A guess while auto-brightness is on. */
  int systemBrightness() {
    return Settings.System.getInt(activity.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, SAFE_LEVEL) * 100 / 255;
  }

  boolean isOn() {
    return power.isInteractive() && !dark;
  }

  /** Asleep because the dashboard asked. Its timers must keep running, to wake it again. */
  boolean isSleeping() {
    return wanted && awake.isHeld();
  }

  void set(boolean off) {
    if (off == wanted) return;
    wanted = off;
    if (!off) {
      light();
      if (awake.isHeld()) awake.release();
      if (!power.isInteractive()) wake();
      return;
    }
    String mode = mode();
    if (mode.equals("backlight")) {
      darken();
    } else if (!mode.equals("lock") || !sleep()) {
      setWindowDim(true);
    }
  }

  /** The dashboard is covered or closed: never leave a dark panel behind. */
  void pause() {
    if (!isSleeping()) light();
  }

  void resume() {
    if (wanted && !awake.isHeld() && mode().equals("backlight")) darken();
    else if (wanted && !awake.isHeld()) setWindowDim(true);
  }

  /** The power button or a touch woke the screen. */
  void woke() {
    if (isSleeping()) set(false);
  }

  void close() {
    set(false);
    light();
    handler.removeCallbacksAndMessages(null);
    root.shutdown();
  }

  // ------------------------------------------------------------ sleep

  private boolean sleep() {
    DevicePolicyManager admin = (DevicePolicyManager) activity.getSystemService(Context.DEVICE_POLICY_SERVICE);
    if (!admin.isAdminActive(new ComponentName(activity, ScreenAdmin.class))) {
      Log.w(MainActivity.TAG, "The ScreenAdmin right is off, so dimming instead");
      return false;
    }
    awake.acquire(); // the CPU and Wi-Fi keep running
    try {
      admin.lockNow();
      return true;
    } catch (SecurityException e) {
      Log.w(MainActivity.TAG, "Sleep was refused, so dimming instead", e);
      awake.release();
      return false;
    }
  }

  @SuppressWarnings("deprecation")
  private void wake() {
    power.newWakeLock(PowerManager.SCREEN_BRIGHT_WAKE_LOCK | PowerManager.ACQUIRE_CAUSES_WAKEUP, "homehq:wake").acquire(3000);
  }

  private void setWindowDim(boolean dim) {
    WindowManager.LayoutParams window = activity.getWindow().getAttributes();
    window.screenBrightness = dim ? 0f
        : brightness() > 0 ? brightness() / 100f : WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE;
    activity.getWindow().setAttributes(window);
  }

  // ------------------------------------------------------------ backlight

  /** The driver's backlight file: Allwinner's, or the standard Linux ones. */
  private static File backlight() {
    File allwinner = new File("/sys/class/disp/disp/attr/lcdbl");
    if (allwinner.exists()) return allwinner;
    File[] panels = new File("/sys/class/backlight").listFiles();
    if (panels != null && panels.length > 0) return new File(panels[0], "brightness");
    File led = new File("/sys/class/leds/lcd-backlight/brightness");
    return led.exists() ? led : null;
  }

  private static int readLevel() {
    File file = backlight();
    if (file == null) return -1;
    try (BufferedReader in = new BufferedReader(new FileReader(file))) {
      return Integer.parseInt(in.readLine().trim());
    } catch (IOException | RuntimeException e) {
      return -1;
    }
  }

  private static void writeLevel(int value) {
    File file = backlight();
    if (file != null) Root.run("echo " + value + " > " + file.getPath());
  }

  private void darken() {
    if (dark) return;
    dark = true;
    int now = readLevel();
    if (now > 0) level = now;
    boolean auto = Settings.System.getInt(activity.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS_MODE, 0) == 1;
    int manual = Settings.System.getInt(activity.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, SAFE_LEVEL);
    if (auto) prefs.edit().putBoolean(PREF_OWES_AUTO, true).putInt(PREF_BRIGHTNESS, manual).commit();
    root.execute(() -> {
      if (auto) {
        // Auto-brightness would light the panel again. Turning it off jumps to the manual setting,
        // so lower that first, or the panel flashes.
        Root.run("settings put system screen_brightness 1; settings put system screen_brightness_mode 0; sleep 1");
      }
      writeLevel(0);
      if (readLevel() == 0) return;
      Log.w(MainActivity.TAG, "The backlight didn't go to 0, so dimming instead");
      handler.post(() -> {
        if (!dark) return;
        light();
        setWindowDim(true);
      });
    });
    handler.postDelayed(hold, 4 * HOLD_MS);
  }

  /** Android can still raise the backlight. Put it back to 0 when it does. */
  private final Runnable hold = new Runnable() {
    @Override
    public void run() {
      if (!dark) return;
      root.execute(() -> {
        if (dark && readLevel() > 0) writeLevel(0);
      });
      handler.postDelayed(this, HOLD_MS);
    }
  };

  /** Undoes every kind of darkness except sleep. */
  private void light() {
    setWindowDim(false);
    boolean auto = prefs.getBoolean(PREF_OWES_AUTO, false);
    int manual = prefs.getInt(PREF_BRIGHTNESS, SAFE_LEVEL);
    if (!dark && !auto && !(mode().equals("backlight") && readLevel() == 0)) return;
    dark = false;
    handler.removeCallbacks(hold);
    int back = level > 0 ? level : brightness() > 0 ? brightness() * 255 / 100 : SAFE_LEVEL;
    root.execute(() -> {
      writeLevel(back);
      if (!auto) return;
      if (Root.run("settings put system screen_brightness_mode 1; settings put system screen_brightness " + manual) != null) {
        prefs.edit().remove(PREF_OWES_AUTO).remove(PREF_BRIGHTNESS).apply();
      }
    });
  }
}
