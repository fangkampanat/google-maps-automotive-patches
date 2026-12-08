package app.morphe.extension.mapsautomotive.patches;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.ServiceInfo;
import android.graphics.drawable.Icon;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.IBinder;
import android.view.View;

/**
 * Keeps Maps' location and sensors flowing while none of its screens is visible, e.g. when Maps runs in a
 * launcher frame (Kinex) or on the cluster and another app covers the main screen.
 * <p>
 * Android 10 gives an app whose location permission is "while in use" no fixes once it is in the
 * background, and stops sensor events about a minute after an app goes to the background. Maps' own
 * dead reckoning then runs on speed alone and drifts (2026-11-28: 26 min with DAB++ full screen, the
 * arrow about 30 km off). While no Maps activity is started, this runs a foreground service of type
 * location, which counts as "in use" for location and keeps the app from going idle. It stops as soon
 * as a Maps activity is visible again. Settings row "Location in the background", on by default.
 */
public final class LocationKeeper {
    static final String TAG = "MorpheLocationKeeper";
    private static final String PREFS = "morphe_location_keeper";
    private static final String KEY_ON = "on";
    private static final String CHANNEL = "morphe_location_keeper";
    private static final int NOTIFICATION_ID = 0x4d4c4b; // "MLK"

    /** No Maps screen for this long before the service starts: brief flickers (task switches) start nothing. */
    private static final long START_DELAY_MS = 2_000L;

    private static volatile Application app;
    private static final Handler main = new Handler(Looper.getMainLooper());
    // All on the main thread (activity callbacks, the delayed start and the service's onStartCommand).
    private static int started;
    /** startForegroundService was called and the service has not been stopped since. */
    private static boolean requested;
    /** The service has called startForeground. */
    private static boolean up;
    /** A stop was wanted before the service came up: it stops itself right after startForeground. */
    private static boolean stopWhenUp;
    private static final Runnable delayedStart = LocationKeeper::startNow;

    private LocationKeeper() {
    }

    /** Injection point: the start of Maps' Application.onCreate. Main process only. */
    public static void onApplicationCreate(Application application) {
        try {
            String process = Application.getProcessName();
            if (process == null || !process.equals(application.getPackageName())) return;
            app = application;
            application.registerActivityLifecycleCallbacks(new Callbacks());
            ReportLog.i(TAG, "watching Maps' activities (" + (enabled(application) ? "on" : "off") + ")");
        } catch (Throwable t) {
            ReportLog.w(TAG, "start failed", t);
        }
    }

    static boolean enabled(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean(KEY_ON, true);
    }

    private static void setEnabled(Context context, boolean on) {
        SharedPreferences.Editor e = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit();
        e.putBoolean(KEY_ON, on).apply();
        ReportLog.i(TAG, "switch -> " + (on ? "on" : "off"));
        update();
    }

    /**
     * Runs the service while the switch is on and no Maps activity is started (on the main thread).
     * Android 10 kills the app when a service started with startForegroundService is stopped before it
     * called startForeground (2026-11-29 16:42, twice), so a start waits {@link #START_DELAY_MS} and a
     * stop before the service is up is done by the service itself once it is up.
     */
    private static void update() {
        Application a = app;
        if (a == null) return;
        boolean want = enabled(a) && started == 0;
        main.removeCallbacks(delayedStart);
        if (want) {
            stopWhenUp = false;
            if (!requested) main.postDelayed(delayedStart, START_DELAY_MS);
            return;
        }
        if (!requested) return;
        if (!up) {
            stopWhenUp = true;
            return;
        }
        try {
            a.stopService(new Intent(a, Service.class));
            ReportLog.i(TAG, "Maps screen visible: background service stopped");
        } catch (Throwable t) {
            ReportLog.w(TAG, "stop failed", t);
        }
        requested = false;
        up = false;
    }

    private static void startNow() {
        Application a = app;
        if (a == null || requested || !(enabled(a) && started == 0)) return;
        try {
            a.startForegroundService(new Intent(a, Service.class));
            requested = true;
            ReportLog.i(TAG, "no Maps screen visible: keeping location in the background");
        } catch (Throwable t) {
            ReportLog.w(TAG, "start failed", t);
        }
    }

    /** From the service, after startForeground (main thread): stop now if that was wanted meanwhile. */
    private static boolean serviceUp() {
        up = true;
        if (!stopWhenUp) return false;
        stopWhenUp = false;
        requested = false;
        up = false;
        ReportLog.i(TAG, "Maps screen visible again before the service was up: stopped right after start");
        return true;
    }

    private static final class Callbacks implements Application.ActivityLifecycleCallbacks {
        @Override
        public void onActivityStarted(Activity activity) {
            started++;
            update();
        }

        @Override
        public void onActivityStopped(Activity activity) {
            if (started > 0) started--;
            update();
        }

        @Override
        public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
        }

        @Override
        public void onActivityResumed(Activity activity) {
        }

        @Override
        public void onActivityPaused(Activity activity) {
        }

        @Override
        public void onActivitySaveInstanceState(Activity activity, Bundle outState) {
        }

        @Override
        public void onActivityDestroyed(Activity activity) {
        }
    }

    /** The foreground service itself: only a notification; Maps' own location requests do the rest. */
    public static final class Service extends android.app.Service {
        @Override
        public int onStartCommand(Intent intent, int flags, int startId) {
            try {
                startForeground(NOTIFICATION_ID, notification(this), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION);
                if (serviceUp()) {
                    stopForeground(true);
                    stopSelf();
                }
            } catch (Throwable t) {
                ReportLog.w(TAG, "startForeground failed", t);
                stopSelf();
            }
            return START_NOT_STICKY;
        }

        @Override
        public IBinder onBind(Intent intent) {
            return null;
        }

        private static Notification notification(Context context) {
            boolean thai = UiDensityPatch.isThai(context);
            NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) {
                NotificationChannel channel = new NotificationChannel(CHANNEL,
                        thai ? "ตำแหน่งในเบื้องหลัง" : "Location in the background", NotificationManager.IMPORTANCE_MIN);
                channel.setSound(null, null);
                channel.enableVibration(false);
                manager.createNotificationChannel(channel);
            }
            Intent open = context.getPackageManager().getLaunchIntentForPackage(context.getPackageName());
            Notification.Builder b = new Notification.Builder(context, CHANNEL)
                    .setSmallIcon(Icon.createWithResource("android", android.R.drawable.ic_menu_mylocation))
                    .setContentTitle(thai ? "Maps ใช้ตำแหน่งอยู่" : "Maps keeps your location")
                    .setContentText(thai ? "เพื่อการนำทางขณะที่แอปอื่นอยู่บนหน้าจอ" : "For navigation while another app is on the screen")
                    .setOngoing(true)
                    .setCategory(Notification.CATEGORY_SERVICE);
            if (open != null) {
                b.setContentIntent(PendingIntent.getActivity(context, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT));
            }
            return b.build();
        }
    }

    // ---- Settings row ----

    /** Injection point: the row title. */
    public static String getSettingsTitle(Context context) {
        return UiDensityPatch.isThai(context) ? "ตำแหน่งในเบื้องหลัง" : "Location in the background";
    }

    /** Injection point: the row subtitle. */
    public static String getSettingsSummary(Context context) {
        boolean thai = UiDensityPatch.isThai(context);
        if (enabled(context)) return thai ? "เปิด: GPS และเซนเซอร์ยังทำงานเมื่อแอปอื่นอยู่บนหน้าจอ" : "On: GPS and sensors keep working while another app is on the screen";
        return thai ? "ปิด" : "Off";
    }

    /** Injection point: the row's click action: one switch, applied at once. */
    public static Runnable getSettingsAction(Context context, View container) {
        return () -> {
            Activity activity = UiDensityPatch.findActivity(context);
            if (activity == null && container != null) activity = UiDensityPatch.findActivity(container.getContext());
            if (activity == null || activity.isFinishing()) {
                ReportLog.w(TAG, "No activity for the location dialog: " + context);
                return;
            }
            Activity host = activity;
            boolean thai = UiDensityPatch.isThai(host);
            new AlertDialog.Builder(host)
                    .setTitle(getSettingsTitle(host))
                    .setMultiChoiceItems(new String[]{thai ? "ให้ GPS และเซนเซอร์ทำงานในเบื้องหลัง" : "Keep GPS and sensors working in the background"},
                            new boolean[]{enabled(host)}, (dialog, which, isChecked) -> setEnabled(host, isChecked))
                    .setPositiveButton("OK", null)
                    .show();
        };
    }
}
