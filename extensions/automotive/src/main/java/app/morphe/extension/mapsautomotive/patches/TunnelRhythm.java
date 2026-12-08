package app.morphe.extension.mapsautomotive.patches;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.view.View;

import java.util.Arrays;

import app.morphe.extension.shared.Utils;

/**
 * Tunnel rhythm: Maps publishes a dead-reckoned position about every second without GPS, as with GPS.
 * <p>
 * Maps' location pipeline (oec in 26.10.120003.E) restarts a timer, "LocationPipeline lackOfGps", after every
 * location input ({@code location_pipeline_gps_timeout_ms}, 1300 ms). With GPS a fix comes first, so positions
 * come every second. Without GPS (tunnels) the timer fires, Maps computes and publishes a position, and only then
 * restarts the timer for another 1300 ms: positions every 1300 ms plus the computing time (2026-12-02: 1.5-1.9 s
 * median in nine tunnels), so the arrow gets a new target less often than outside.
 * <p>
 * The timer's start time ({@link #taskStart}) and the delay of the restart ({@link #delay}) pass through here.
 * A restart from within the timer task (on the same thread, within {@link #TASK_WINDOW_MS} of its start) gets
 * {@link #TARGET_MS} minus the time the task has already taken (at least {@link #MIN_MS}, at most Maps' own
 * value): the next timer position comes one second after this one. A restart after a location input keeps
 * Maps' value, so nothing changes while GPS is there. Settings row "Tunnel rhythm", on by default.
 */
public final class TunnelRhythm {
    static final String TAG = "MorpheTunnelRhythm";
    private static final String PREFS = "morphe_tunnel_rhythm";
    private static final String KEY_ON = "on";
    static final long TARGET_MS = 1_000L;
    static final long MIN_MS = 300L;
    /** A restart this soon after the timer task started is the task's own restart. */
    static final long TASK_WINDOW_MS = 1_000L;
    private static final int MAX_SAMPLES = 256;

    private static volatile Boolean on;
    // Only touched on Maps' location thread (the timer task and the pipeline's restarts run there).
    private static long taskStartMs;
    private static Thread taskThread;
    private static int gapPositions;
    private static long gapStartMs;
    private static final long[] taskMs = new long[MAX_SAMPLES];
    private static int taskCount;

    private TunnelRhythm() {
    }

    /** Injection point: the start of Maps' "LocationPipeline lackOfGps" timer task. */
    public static void taskStart() {
        taskStartMs = SystemClock.elapsedRealtime();
        taskThread = Thread.currentThread();
    }

    /** Injection point: the delay (ms) with which Maps' pipeline restarts the lackOfGps timer. */
    public static long delay(long maps) {
        try {
            long now = SystemClock.elapsedRealtime();
            boolean fromTask = taskThread == Thread.currentThread() && taskStartMs > 0 && now - taskStartMs <= TASK_WINDOW_MS;
            taskThread = null;
            if (!fromTask) {
                if (gapPositions > 0) gapEnded(now);
                return maps;
            }
            long spent = now - taskStartMs;
            if (taskCount < MAX_SAMPLES) taskMs[taskCount++] = spent;
            if (gapPositions++ == 0) gapStartMs = taskStartMs;
            if (!enabled()) return maps;
            long result = Math.max(MIN_MS, Math.min(maps, TARGET_MS - spent));
            if (gapPositions == 1) {
                ReportLog.i(TAG, "no GPS: a position every " + TARGET_MS + " ms (Maps: every " + maps + " ms + computing, "
                        + spent + " ms this time)");
            }
            return result;
        } catch (Throwable error) {
            return maps;
        }
    }

    private static void gapEnded(long now) {
        long[] sorted = Arrays.copyOf(taskMs, taskCount);
        Arrays.sort(sorted);
        long median = sorted.length == 0 ? 0 : sorted[sorted.length / 2];
        long max = sorted.length == 0 ? 0 : sorted[sorted.length - 1];
        ReportLog.i(TAG, "location input again after " + (now - gapStartMs) / 1000 + " s: " + gapPositions
                + " timer positions, computing median " + median + " ms max " + max + " ms ("
                + (enabled() ? "1 s rhythm" : "switch off, Maps' rhythm") + ")");
        gapPositions = 0;
        taskCount = 0;
    }

    static boolean enabled() {
        Boolean value = on;
        if (value != null) return value;
        Context context = Utils.isContextSet() ? Utils.getContext() : null;
        if (context == null) return true;
        value = prefs(context).getBoolean(KEY_ON, true);
        on = value;
        ReportLog.i(TAG, "Tunnel rhythm " + (value ? "on" : "off"));
        return value;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static void setEnabled(Context context, boolean value) {
        prefs(context).edit().putBoolean(KEY_ON, value).apply();
        on = value;
        ReportLog.i(TAG, "switch -> " + (value ? "on" : "off"));
    }

    // ---- Settings row ----

    /** Injection point: the row title. */
    public static String getSettingsTitle(Context context) {
        return UiDensityPatch.isThai(context) ? "จังหวะในอุโมงค์" : "Tunnel rhythm";
    }

    /** Injection point: the row subtitle. */
    public static String getSettingsSummary(Context context) {
        boolean thai = UiDensityPatch.isThai(context);
        if (prefs(context).getBoolean(KEY_ON, true)) {
            return thai ? "เปิด: ตำแหน่งทุกวินาทีเมื่อไม่มี GPS" : "On: a position every second without GPS (tunnels)";
        }
        return thai ? "ปิด" : "Off";
    }

    /** Injection point: the row's click action: one switch, applied at once. */
    public static Runnable getSettingsAction(Context context, View container) {
        return () -> {
            Activity activity = UiDensityPatch.findActivity(context);
            if (activity == null && container != null) activity = UiDensityPatch.findActivity(container.getContext());
            if (activity == null || activity.isFinishing()) {
                ReportLog.w(TAG, "No activity for the tunnel rhythm dialog: " + context);
                return;
            }
            Activity host = activity;
            boolean thai = UiDensityPatch.isThai(host);
            new AlertDialog.Builder(host)
                    .setTitle(getSettingsTitle(host))
                    .setMultiChoiceItems(new String[]{thai ? "ตำแหน่งทุกวินาทีเมื่อไม่มี GPS" : "A position every second without GPS"},
                            new boolean[]{prefs(host).getBoolean(KEY_ON, true)}, (dialog, which, isChecked) -> setEnabled(host, isChecked))
                    .setPositiveButton("OK", null)
                    .show();
        };
    }
}
