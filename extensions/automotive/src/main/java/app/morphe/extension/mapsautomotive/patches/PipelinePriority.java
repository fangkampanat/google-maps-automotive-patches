package app.morphe.extension.mapsautomotive.patches;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.Process;
import android.view.View;

import app.morphe.extension.shared.Utils;

/**
 * Position pipeline priority: Maps' location threads get CPU before other work on a loaded head unit.
 * <p>
 * Maps starts each of its named threads with a fixed priority (nice value) from one table: "Location"
 * (the location pipeline: fixes, dead reckoning, road snapping, publishing positions) 4, "Sensors" (gyro,
 * accelerometer, car speed) 2, "NavInternal" and "NavState" (route guidance) 10. A busy app at nice 0,
 * such as a camera recorder, then wins the CPU, and Maps publishes positions seconds late
 * (2026-11-30 on a BYD Seal: median 0.35-0.76 s, up to 7.5 s with camera recording on; 0.06-0.26 s with
 * it off). The location threads do little work per fix, so running them first costs little.
 * <p>
 * The patch passes each thread's priority through {@link #priority} where Maps sets it: as a pooled thread
 * starts (on that thread, which already has its name), and when Maps creates a looper thread ("Sensors"). On: "Location" and "Sensors" -4 (Android's display priority, as Maps' own
 * RenderThread), "NavInternal" and "NavState" 0. Off: Maps' own values. Settings row "Position priority",
 * on by default; a change applies the next time Maps starts.
 */
public final class PipelinePriority {
    static final String TAG = "MorphePipelinePriority";
    private static final String PREFS = "morphe_pipeline_priority";
    private static final String KEY_ON = "on";

    private PipelinePriority() {
    }

    /** The priority for one of Maps' threads by name, or null to keep Maps' own. */
    static Integer boosted(String thread) {
        switch (thread) {
            case "Location":
            case "Sensors":
                return Process.THREAD_PRIORITY_DISPLAY; // -4
            case "NavInternal":
            case "NavState":
                return Process.THREAD_PRIORITY_DEFAULT; // 0
            default:
                return null;
        }
    }

    /** Injection point: the priority Maps is about to set on the current (just started) thread. */
    public static int priority(int maps) {
        return priority(Thread.currentThread().getName(), maps);
    }

    /** Injection point: the priority Maps gives a looper thread of this name when it creates it. */
    public static int priority(String name, int maps) {
        try {
            if (name == null) return maps;
            Integer boosted = boosted(name);
            if (boosted == null || boosted >= maps) return maps;
            if (!enabled()) {
                ReportLog.i(TAG, name + " thread: Maps' priority " + maps + " (switch off)");
                return maps;
            }
            ReportLog.i(TAG, name + " thread: priority " + maps + " -> " + boosted);
            return boosted;
        } catch (Throwable error) {
            return maps;
        }
    }

    static boolean enabled() {
        Context context = Utils.isContextSet() ? Utils.getContext() : null;
        if (context == null) return true;
        return prefs(context).getBoolean(KEY_ON, true);
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static boolean enabled(Context context) {
        return prefs(context).getBoolean(KEY_ON, true);
    }

    private static void setEnabled(Context context, boolean on) {
        prefs(context).edit().putBoolean(KEY_ON, on).apply();
        ReportLog.i(TAG, "switch -> " + (on ? "on" : "off") + " (applies when Maps starts next)");
    }

    // ---- Settings row ----

    /** Injection point: the row title. */
    public static String getSettingsTitle(Context context) {
        return UiDensityPatch.isThai(context) ? "ลำดับความสำคัญของตำแหน่ง" : "Position priority";
    }

    /** Injection point: the row subtitle. */
    public static String getSettingsSummary(Context context) {
        boolean thai = UiDensityPatch.isThai(context);
        if (enabled(context)) {
            return thai ? "เปิด: เธรดตำแหน่งและการนำทางได้ CPU ก่อน" : "On: Maps' position and guidance threads get the CPU first";
        }
        return thai ? "ปิด" : "Off";
    }

    /** Injection point: the row's click action. */
    public static Runnable getSettingsAction(Context context, View container) {
        return () -> {
            Activity activity = UiDensityPatch.findActivity(context);
            if (activity == null && container != null) activity = UiDensityPatch.findActivity(container.getContext());
            if (activity == null || activity.isFinishing()) {
                ReportLog.w(TAG, "No activity for the priority dialog: " + context);
                return;
            }
            Activity host = activity;
            boolean thai = UiDensityPatch.isThai(host);
            new AlertDialog.Builder(host)
                    .setTitle(getSettingsTitle(host))
                    .setMultiChoiceItems(new String[]{thai ? "ให้ตำแหน่งได้ CPU ก่อน (มีผลเมื่อเริ่ม Maps ใหม่)"
                                    : "Position threads first (applies when Maps starts next)"},
                            new boolean[]{enabled(host)}, (dialog, which, isChecked) -> setEnabled(host, isChecked))
                    .setPositiveButton("OK", null)
                    .show();
        };
    }
}
