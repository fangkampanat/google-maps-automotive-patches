package app.morphe.extension.mapsautomotive.patches;

import android.content.Context;
import android.os.SystemClock;
import android.os.UserManager;

/**
 * Maps takes up the last trip as it starts, or not (part of the core patch). It decides that by itself and keeps the reason in
 * memory only: here it goes to the problem report. Changed is only whom it turns away as a guest ({@link #isGuest}).
 */
@SuppressWarnings("unused")
public final class RouteRestore {
    private static final String TAG = "MorpheRouteRestore";
    /** Maps' own step numbers. */
    private static final int WAITS = 1, LOOKS = 2, READS = 3, ASKS_GOOGLE = 7;

    private static long since;
    private static String steps = "";

    private RouteRestore() {
    }

    /**
     * Injection point: whether the driver is a guest, who gets no trip back. Maps takes everyone for one who may not change
     * the accounts. BYD's Android 11 (seen on a Sealion 7) bans that for user 0 too, the car's own user, who is never a guest.
     */
    public static boolean isGuest(Context context) {
        UserManager users = (UserManager) context.getSystemService(Context.USER_SERVICE);
        if (!users.hasUserRestriction(UserManager.DISALLOW_MODIFY_ACCOUNTS)) return false;
        boolean guest = !users.isSystemUser();
        ReportLog.i(TAG, "changing accounts is banned here; " + (guest ? "a guest" : "the car's own user, not a guest"));
        return guest;
    }

    /** Injection point: Maps is at [step] of taking up the last trip. Some ends come without {@link #outcome}. */
    public static synchronized void step(int step) {
        if (step == WAITS) {
            steps = "";
            ReportLog.i(TAG, "Maps will look for the last trip");
        } else if (step == LOOKS) {
            since = SystemClock.elapsedRealtime();
            // A new attempt, unless this one waited first.
            if (!steps.equals(String.valueOf(WAITS))) steps = "";
            ReportLog.i(TAG, "Maps looks for the last trip");
        } else if (step == READS) {
            ReportLog.i(TAG, "Maps reads the last trip");
        } else if (step == ASKS_GOOGLE) {
            ReportLog.i(TAG, "Maps asks Google for the last trip's route again");
        }
        steps += (steps.isEmpty() ? "" : ",") + step;
    }

    /** Injection point: Maps' own name for how it ended. */
    public static synchronized void outcome(Object outcome) {
        String name = outcome instanceof Enum ? ((Enum<?>) outcome).name() : String.valueOf(outcome);
        ReportLog.i(TAG, "last trip: " + name + ", steps " + (steps.isEmpty() ? "none" : steps)
                + (since == 0 ? "" : ", " + (SystemClock.elapsedRealtime() - since) + " ms"));
    }
}
