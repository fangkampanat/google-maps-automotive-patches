package app.morphe.extension.mapsautomotive.patches;

import android.os.SystemClock;

/**
 * Keeps the car arrow normal in tunnels while the car's speed reaches Maps.
 * <p>
 * Maps greys the arrow, shows "Searching for GPS..." after 10 s and says "GPS signal lost" after 1 min
 * without a good fix (its location-state event: a good fix within 1 min, none for 10 s). Its own dead
 * reckoning output never counts as good once its accuracy passes 50 m. While WheelSpeed (patch "BYD motion
 * sensors") posted a car speed to Maps within {@link #FRESH_MS}, the state is reported as "good fix" instead;
 * once the speed stops, Maps' own state applies again at its next update.
 */
public final class TunnelArrow {
    private static final String TAG = "MorpheTunnelArrow";
    private static final long FRESH_MS = 2_000L;
    private static volatile boolean overriding;

    private TunnelArrow() {
    }

    private static boolean fresh() {
        long at = WheelSpeed.postedAtMs;
        return at > 0 && SystemClock.elapsedRealtime() - at <= FRESH_MS;
    }

    private static void note(boolean now, boolean recentFix, boolean noFix10s) {
        if (now == overriding) return;
        overriding = now;
        ReportLog.i(TAG, now ? "no good GPS fix (recent=" + recentFix + ", noFix10s=" + noFix10s + "): kept normal on car speed"
                : "Maps' own location state applies again");
    }

    /** Injection point: the "good fix within 1 min" flag of Maps' location-state event. */
    public static boolean recentFix(boolean recentFix, boolean noFix10s) {
        boolean override = fresh() && (!recentFix || noFix10s);
        note(override, recentFix, noFix10s);
        return override || recentFix;
    }

    /** Injection point: the "no good fix for 10 s" flag of Maps' location-state event. */
    public static boolean noFix10s(boolean noFix10s) {
        return noFix10s && !fresh();
    }
}
