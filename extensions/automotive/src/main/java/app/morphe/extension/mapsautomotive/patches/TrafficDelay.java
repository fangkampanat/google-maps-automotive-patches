package app.morphe.extension.mapsautomotive.patches;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.CharacterStyle;
import android.text.style.ForegroundColorSpan;
import android.view.View;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import app.morphe.extension.shared.Utils;

/**
 * "(+N min)" after the travel time when traffic makes the rest of the route slower (N >= 1): the delay in the
 * time, not an addition to it. N is rounded up. When Google shows the time in a traffic color (not green), at
 * least (+1 min) shows, so a colored time never stands without an explanation; with the time green, only a
 * delay of a full minute or more shows. N counts from Google's lowest time for the rest of the route (see
 * {@link #onRouteSummary}). The time keeps Google's color (live against the normal time for the time of day)
 * and the (+N) takes that color: the color tells whether the delay is unusual, N tells the extra time over the
 * best case.
 * <p>
 * Google's own numbers (Maps 26.10.120003.E names in brackets): the route holds two remaining-time tables
 * over the distance along the route, the live one with traffic (nbm.ag, from Google's live updates) and the
 * one built from the steps' normal durations (nbm.af; the steps' durations add up exactly to the route's
 * normal time). For the navigation state the box shows (the guidance's current state,
 * wvn.d(), so the alternative route's state never leaks in), at its metersFromStart:
 * delay = live remaining - normal remaining. Without a live table (no traffic data) nothing is shown.
 * Computed at every guidance update, so it grows and shrinks with the traffic ahead.
 * <p>
 * Shown in the navigation box on the main screen ({@link #withNavDelaySpanned}, same color as the time)
 * and on the route card ({@link #withLiveDelay}) while a fresh value exists. The instrument cluster's map
 * keeps its own copy of the box unchanged.
 * <p>
 * One switch for the (+N) and the trip progress bar ({@link TripProgressBar}): settings row "Traffic delay and
 * trip bar", off by default. Off leaves Google's travel time as it is and stops feeding the bar, which hides
 * itself once no update has come for its stale time. The switch applies at once.
 */
public final class TrafficDelay {
    private static final String TAG = "MorpheTrafficDelay";
    private static final String PREFS = "morphe_traffic_delay";
    private static final String KEY_ON = "on";
    private static volatile Boolean on;
    private static final long FRESH_MS = 60_000, LOG_MS = 60_000;
    private static final Pattern ISO = Pattern.compile("PT(?:(-?\\d+)H)?(?:(-?\\d+)M)?(?:(-?[\\d.]+)S)?");

    private static volatile long liveDelaySeconds = -1;
    private static volatile long liveAt, logAt;
    private static volatile long loggedDelayMinutes = -2;
    private static volatile String loggedNav = "", loggedCluster = "", loggedCard = "", lastProblem = "";
    /** Delay label colors for the trip progress bar: Google's orange (seen 2026-11-25), and a red close to Google's until its own is logged. */
    static final int ORANGE = 0xFFF3B713, RED = 0xFFEA4335;
    static final long RED_FROM_MINUTES = 10;
    /** The trip progress bar gets the tables at most this often (a route can have thousands of points). */
    private static final long BAR_MS = 2_000;
    private static volatile long barAt;
    /** The N the main screen's nav box shows now (0 for none); the trip bar's labels add up to it. */
    static volatile long shownMinutes;
    /** The nav box time's last logged color (ARGB), so each color change is logged once. */
    private static volatile int loggedColor;
    private static volatile boolean colorLogged;
    private static volatile Object navOwner;
    private static final Map<Class<?>, Field> contextFields = new ConcurrentHashMap<>();
    // Reflection on Maps' classes, resolved once.
    private static volatile Method currentState, tableRemaining, tableFromSteps;
    private static volatile Field stateRoute, stateMeters, routeLive, routeNormal, routeSteps;
    private static final Map<Object, Object> builtNormal = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

    private TrafficDelay() {
    }

    /** Replaced by the patch: the route's live (with traffic) remaining-time table field. */
    public static String liveTableField() {
        return "";
    }

    /** Replaced by the patch: the route's normal (step) remaining-time table field. */
    public static String normalTableField() {
        return "";
    }

    /** Replaced by the patch: the navigation state's metersFromStart field. */
    public static String metersFromStartField() {
        return "";
    }

    /** Replaced by the patch: the route summary's normal Duration field. */
    public static String summaryNormalField() {
        return "";
    }

    /** Replaced by the patch: the route summary's traffic block field. */
    public static String summaryTrafficField() {
        return "";
    }

    /** Replaced by the patch: the traffic block's lowest Duration field. */
    public static String lowestField() {
        return "";
    }

    /** Replaced by the patch: "class#method" of Maps' static (Duration proto) -> Duration (j$.time) helper. */
    public static String durationConverter() {
        return "";
    }

    /** Replaced by the patch: the route step's distance from the previous step, meters (int). */
    public static String stepDistanceField() {
        return "";
    }

    /** Replaced by the patch: the route step's speed limit changes (a List). */
    public static String stepSpeedLimitsField() {
        return "";
    }

    /** Per route (Maps' route/legs object): {lowest seconds, normal seconds} from its summary. */
    private static final Map<Object, long[]> baselines = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private static volatile Method converter;
    /** The field of Maps' navigation route that holds the route/legs object the summary came with. */
    private static volatile Field routeLegs;

    /** Called when Maps builds a route, with its summary and the route (legs) object. Never throws. */
    public static void onRouteSummary(Object summary, Object route) {
        try {
            if (summary == null || route == null || !enabled()) return;
            long normal = protoSeconds(field(summary, summaryNormalField()));
            Object block = field(summary, summaryTrafficField());
            long lowest = block == null ? -1 : protoSeconds(field(block, lowestField()));
            if (normal <= 0 || lowest <= 0) {
                problem("route summary without times (normal " + normal + " s, lowest " + lowest + " s): +N against normal");
                return;
            }
            // Maps fetches the route and its alternatives about once a minute; the figures used show in the
            // "delay" lines, so no line per fetch.
            baselines.put(route, new long[]{lowest, normal});
        } catch (Throwable t) {
            problem("onRouteSummary failed: " + t);
        }
    }

    private static Object field(Object owner, String name) throws Exception {
        if (owner == null || name.isEmpty()) return null;
        Field f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    private static long protoSeconds(Object proto) throws Exception {
        if (proto == null) return -1;
        Method m = converter;
        if (m == null) {
            String[] parts = durationConverter().split("#");
            if (parts.length != 2) return -1;
            for (Method x : Class.forName(parts[0], false, proto.getClass().getClassLoader()).getDeclaredMethods()) {
                if (x.getName().equals(parts[1]) && x.getParameterTypes().length == 1
                        && x.getParameterTypes()[0].isInstance(proto) && x.getReturnType().getName().endsWith(".time.Duration")) {
                    m = x;
                    break;
                }
            }
            if (m == null) return -1;
            m.setAccessible(true);
            converter = m;
        }
        Object d = m.invoke(null, proto);
        return d == null ? -1 : seconds(d);
    }

    /** {lowest, normal} for the navigation route, null when unknown. */
    private static long[] baseline(Object route) {
        try {
            Field f = routeLegs;
            if (f == null || f.getDeclaringClass() != route.getClass()) {
                f = null;
                for (Field x : route.getClass().getDeclaredFields()) {
                    if (x.getType().isPrimitive()) continue;
                    x.setAccessible(true);
                    Object v = x.get(route);
                    if (v != null && baselines.containsKey(v)) {
                        f = x;
                        break;
                    }
                }
                if (f == null) return null;
                routeLegs = f;
            }
            Object legs = f.get(route);
            return legs == null ? null : baselines.get(legs);
        } catch (Throwable t) {
            return null;
        }
    }

    /** Called at the end of every guidance constructor (the state the box shows, plus alternatives). Never throws. */
    public static void onGuidance(Object guidance) {
        try {
            if (!enabled()) return;
            Object state = state(guidance);
            if (state == null) return;
            resolveState(state);
            Object route = stateRoute.get(state);
            if (route == null) return;
            double meters = stateMeters.getDouble(state);
            resolveRoute(route);
            Object live = routeLive.get(route);
            Object normal = normalTable(route);
            if (live == null || normal == null) {
                liveDelaySeconds = 0;
                liveAt = System.currentTimeMillis();
                problem(live == null ? "no live traffic table on the route (no +N)" : "no normal-time table on the route (no +N)");
                return;
            }
            long withTraffic = seconds(tableRemaining.invoke(live, meters));
            long usual = seconds(tableRemaining.invoke(normal, meters));
            // Baseline: Google's lowest time for the route, scaled by the share of the normal time still
            // remaining. Only when the summary covers the whole route (its normal time = the step table's
            // total within 2 %); otherwise (several legs, unknown route) the normal time.
            long base = usual;
            double bestFactor = 1;
            String baseText = "normal";
            long[] b = baseline(route);
            if (b != null) {
                long total = seconds(tableRemaining.invoke(normal, 0d));
                if (total > 0 && Math.abs(total - b[1]) * 50 <= b[1]) {
                    base = Math.round(b[0] * (double) usual / total);
                    bestFactor = b[0] / (double) total;
                    baseText = "lowest " + b[0] + " s x " + usual + "/" + total;
                } else {
                    baseText = "normal (summary " + b[1] + " s vs route " + total + " s)";
                }
            }
            long delay = Math.max(0, withTraffic - base);
            long nowBar = android.os.SystemClock.elapsedRealtime();
            if (nowBar - barAt >= BAR_MS) {
                barAt = nowBar;
                TripProgressBar.update(live, normal, routeSteps == null ? null : routeSteps.get(route), meters, bestFactor);
            }
            liveDelaySeconds = delay;
            liveAt = System.currentTimeMillis();
            long minutes = (delay + 59) / 60;
            long now = System.currentTimeMillis();
            if (minutes != loggedDelayMinutes || now - logAt >= LOG_MS) {
                loggedDelayMinutes = minutes;
                logAt = now;
                ReportLog.i(TAG, "delay " + delay + " s (" + minutes + " min): remaining with traffic " + withTraffic
                        + " s, normal " + usual + " s, baseline " + base + " s (" + baseText + "), at " + Math.round(meters) + " m from start");
            }
        } catch (Throwable t) {
            problem("onGuidance failed: " + t);
        }
    }

    private static void problem(String text) {
        if (!text.equals(lastProblem)) {
            lastProblem = text;
            ReportLog.w(TAG, text);
        }
    }

    /** The guidance's current navigation state: its no-argument method returning a single state. */
    private static Object state(Object guidance) throws Exception {
        Method m = currentState;
        if (m == null || m.getDeclaringClass() != guidance.getClass()) {
            m = null;
            for (Method x : guidance.getClass().getDeclaredMethods()) {
                if (x.getParameterTypes().length == 0 && !x.getReturnType().isArray() && !x.getReturnType().isPrimitive()
                        && hasField(x.getReturnType(), metersFromStartField())) {
                    m = x;
                    break;
                }
            }
            if (m == null) throw new IllegalStateException("no current-state method on " + guidance.getClass());
            m.setAccessible(true);
            currentState = m;
        }
        return m.invoke(guidance);
    }

    private static boolean hasField(Class<?> c, String name) {
        try {
            c.getDeclaredField(name);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static void resolveState(Object state) throws Exception {
        if (stateMeters != null && stateMeters.getDeclaringClass() == state.getClass()) return;
        Field meters = state.getClass().getDeclaredField(metersFromStartField());
        meters.setAccessible(true);
        Field route = null;
        String liveName = liveTableField();
        for (Field f : state.getClass().getDeclaredFields()) {
            if (hasField(f.getType(), liveName)) {
                route = f;
                break;
            }
        }
        if (route == null) throw new IllegalStateException("no route field on " + state.getClass());
        route.setAccessible(true);
        stateRoute = route;
        stateMeters = meters;
    }

    private static void resolveRoute(Object route) throws Exception {
        if (routeLive != null && routeLive.getDeclaringClass() == route.getClass()) return;
        Field live = route.getClass().getDeclaredField(liveTableField());
        Field normal = route.getClass().getDeclaredField(normalTableField());
        live.setAccessible(true);
        normal.setAccessible(true);
        Class<?> table = live.getType();
        Method remaining = null, fromSteps = null;
        for (Method m : table.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 1 && p[0] == double.class && m.getReturnType().getName().endsWith("Duration")) remaining = m;
            if (java.lang.reflect.Modifier.isStatic(m.getModifiers()) && p.length == 1 && p[0].isArray() && m.getReturnType() == table) fromSteps = m;
        }
        if (remaining == null) throw new IllegalStateException("no remaining-time method on " + table);
        remaining.setAccessible(true);
        Field steps = null;
        if (fromSteps != null) {
            fromSteps.setAccessible(true);
            for (Field f : route.getClass().getDeclaredFields()) {
                if (f.getType() == fromSteps.getParameterTypes()[0]) {
                    steps = f;
                    break;
                }
            }
            if (steps != null) steps.setAccessible(true);
        }
        tableRemaining = remaining;
        tableFromSteps = fromSteps;
        routeSteps = steps;
        routeLive = live;
        routeNormal = normal;
    }

    /** The route's step table; Maps builds it lazily, so build the same table from the steps if missing. */
    private static Object normalTable(Object route) throws Exception {
        Object normal = routeNormal.get(route);
        if (normal != null) return normal;
        normal = builtNormal.get(route);
        if (normal != null) return normal;
        if (tableFromSteps == null || routeSteps == null) return null;
        Object steps = routeSteps.get(route);
        if (steps == null) return null;
        normal = tableFromSteps.invoke(null, steps);
        if (normal != null) builtNormal.put(route, normal);
        return normal;
    }

    private static long seconds(Object duration) {
        if (duration == null) return 0;
        try {
            return (Long) duration.getClass().getMethod("getSeconds").invoke(duration);
        } catch (Throwable t) {
            return isoSeconds(duration.toString());
        }
    }

    static long isoSeconds(String iso) {
        Matcher m = ISO.matcher(iso.trim());
        if (!m.matches()) return 0;
        long h = m.group(1) == null ? 0 : Long.parseLong(m.group(1));
        long min = m.group(2) == null ? 0 : Long.parseLong(m.group(2));
        double sec = m.group(3) == null ? 0 : Double.parseDouble(m.group(3));
        return Math.round(h * 3600 + min * 60 + sec);
    }

    /**
     * "  (+N min)" for a fresh live delay, N rounded up; else "". [trafficColor]: Google shows the time in a traffic
     * color, which shows at least (+1 min); otherwise only a delay of a full minute or more shows.
     */
    static String suffix(boolean trafficColor) {
        long minutes = minutes(trafficColor);
        return minutes >= 1 ? "  (+" + minutes + " min)" : "";
    }

    /** N for {@link #suffix}, 0 for none. */
    static long minutes(boolean trafficColor) {
        long live = liveDelaySeconds;
        if (live < 0 || System.currentTimeMillis() - liveAt > FRESH_MS) return 0;
        long up = (live + 59) / 60;
        if (trafficColor) return Math.max(1, up);
        return live >= 60 ? up : 0;
    }

    /** Why the suffix is what it is, for the log. */
    private static String why(boolean trafficColor) {
        long live = liveDelaySeconds;
        if (live < 0) return "no navigation state yet";
        long age = System.currentTimeMillis() - liveAt;
        if (age > FRESH_MS) return "delay is stale";
        return "delay " + live + " s, " + (trafficColor ? "traffic color" : "green or no color");
    }

    /**
     * Whether a color is one of Google's traffic colors (orange, red) rather than green or neutral: red clearly
     * above green. Green has green on top; white, grey and black have all three about equal.
     */
    static boolean isTrafficColor(int argb) {
        int r = (argb >> 16) & 0xff, g = (argb >> 8) & 0xff;
        return r - g > 40;
    }

    /** The route card's travel time (before Start). */
    public static String withLiveDelay(String travelTime) {
        if (travelTime == null || !enabled()) return travelTime;
        // The card's time is plain text here: no color, so the green rule.
        String extra = suffix(false);
        String decision = "card '" + travelTime + "' -> '" + extra + "' (" + why(false) + ")";
        if (!decision.equals(loggedCard)) {
            loggedCard = decision;
            ReportLog.i(TAG, decision);
        }
        return travelTime + extra;
    }

    /** Called right before {@link #withNavDelaySpanned} with the text holder (Maps' status panel model). */
    public static void navOwner(Object owner) {
        navOwner = owner;
    }

    /** The navigation box's travel time on the main screen; the added text takes the time's color. */
    public static CharSequence withNavDelaySpanned(CharSequence travelTime) {
        Object owner = navOwner;
        navOwner = null;
        if (travelTime == null) return null;
        if (!enabled()) {
            shownMinutes = 0;
            return travelTime;
        }
        boolean cluster = owner != null && onCluster(owner);
        Integer color = timeColor(travelTime);
        boolean trafficColor = color != null && isTrafficColor(color);
        if (!cluster) logColor(color, trafficColor);
        String extra = cluster ? "" : suffix(trafficColor);
        String decision = (cluster ? "cluster box" : "nav box") + " -> '" + extra + "' (" + why(trafficColor) + ", owner=" + (owner == null ? "none" : owner.getClass().getName()) + ")";
        // One "last logged" per box: the main screen's and the cluster's boxes redraw in turn, so a
        // single shared value logged both on every redraw (~2 lines/s, 2026-11-21).
        if (cluster ? !decision.equals(loggedCluster) : !decision.equals(loggedNav)) {
            if (cluster) loggedCluster = decision;
            else loggedNav = decision;
            ReportLog.i(TAG, decision);
        }
        if (!cluster) shownMinutes = extra.isEmpty() ? 0 : minutes(trafficColor);
        if (cluster) return travelTime;
        if (extra.isEmpty()) return travelTime;
        try {
            // The time keeps Google's color; the (+N) takes it (a green time can still show +N, since N counts
            // from Google's lowest time, not the normal time the color is measured against).
            SpannableStringBuilder out = new SpannableStringBuilder(travelTime);
            int start = out.length();
            out.append(extra);
            if (color != null) {
                out.setSpan(new ForegroundColorSpan(color), start, out.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
            }
            return out;
        } catch (Throwable t) {
            return travelTime.toString() + extra;
        }
    }

    /**
     * The color Google gives the time, null without one. Maps wraps the ForegroundColorSpan in another character
     * style (CharacterStyle.wrap; xhu compares getUnderlying(), 26.10.120003.E), which getSpans for
     * ForegroundColorSpan does not find, so every character style is unwrapped (seen 2026-11-24: "color none").
     */
    static Integer timeColor(CharSequence time) {
        try {
            if (!(time instanceof Spanned)) return null;
            Spanned spanned = (Spanned) time;
            for (CharacterStyle style : spanned.getSpans(0, spanned.length(), CharacterStyle.class)) {
                CharacterStyle underlying = style.getUnderlying();
                if (underlying instanceof ForegroundColorSpan) return ((ForegroundColorSpan) underlying).getForegroundColor();
            }
            return null;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Each change of the nav box time's color, with the delay at that moment. */
    private static void logColor(Integer color, boolean trafficColor) {
        int value = color == null ? 0 : color;
        if (colorLogged && value == loggedColor) return;
        colorLogged = true;
        loggedColor = value;
        ReportLog.i(TAG, "nav box time color " + (color == null ? "none" : String.format("#%08X", value))
                + (trafficColor ? " (traffic)" : "") + ", delay " + liveDelaySeconds + " s");
    }

    /** The holder belongs to the instrument cluster's map: its Context chain has "Cluster" in a class name. */
    static boolean onCluster(Object owner) {
        try {
            Field f = contextFields.get(owner.getClass());
            if (f == null) {
                for (Class<?> c = owner.getClass(); c != null && f == null; c = c.getSuperclass()) {
                    for (Field x : c.getDeclaredFields()) {
                        if (Context.class.isAssignableFrom(x.getType())) {
                            x.setAccessible(true);
                            f = x;
                            break;
                        }
                    }
                }
                if (f == null) return false;
                contextFields.put(owner.getClass(), f);
            }
            Object ctx = f.get(owner);
            for (int i = 0; ctx != null && i < 8; i++) {
                if (ctx.getClass().getName().contains("Cluster")) return true;
                if (!(ctx instanceof ContextWrapper)) break;
                ctx = ((ContextWrapper) ctx).getBaseContext();
            }
        } catch (Throwable t) {
            ReportLog.w(TAG, "onCluster: " + t);
        }
        return false;
    }

    // ---- Switch and settings row ----

    /** The switch, off by default; read once from the preferences, then kept here. */
    static boolean enabled() {
        Boolean value = on;
        if (value != null) return value;
        Context context = Utils.isContextSet() ? Utils.getContext() : null;
        if (context == null) return false;
        value = prefs(context).getBoolean(KEY_ON, false);
        on = value;
        ReportLog.i(TAG, "Traffic delay and trip bar " + (value ? "on" : "off"));
        return value;
    }

    private static SharedPreferences prefs(Context context) {
        return context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static void setEnabled(Context context, boolean value) {
        prefs(context).edit().putBoolean(KEY_ON, value).apply();
        on = value;
        if (!value) shownMinutes = 0;
        ReportLog.i(TAG, "switch -> " + (value ? "on" : "off"));
    }

    /** Injection point: the row title. */
    public static String getSettingsTitle(Context context) {
        return UiDensityPatch.isThai(context) ? "ความล่าช้าจากการจราจรและแถบการเดินทาง" : "Traffic delay and trip bar";
    }

    /** Injection point: the row subtitle. */
    public static String getSettingsSummary(Context context) {
        boolean thai = UiDensityPatch.isThai(context);
        if (prefs(context).getBoolean(KEY_ON, false)) {
            return thai ? "เปิด: (+N นาที) หลังเวลาเดินทาง และแถบความคืบหน้าของการเดินทาง" : "On: (+N min) after the travel time, and the trip progress bar";
        }
        return thai ? "ปิด" : "Off";
    }

    /** Injection point: the row's click action: one switch, applied at once. */
    public static Runnable getSettingsAction(Context context, View container) {
        return () -> {
            Activity activity = UiDensityPatch.findActivity(context);
            if (activity == null && container != null) activity = UiDensityPatch.findActivity(container.getContext());
            if (activity == null || activity.isFinishing()) {
                ReportLog.w(TAG, "No activity for the traffic delay dialog: " + context);
                return;
            }
            Activity host = activity;
            boolean thai = UiDensityPatch.isThai(host);
            new AlertDialog.Builder(host)
                    .setTitle(getSettingsTitle(host))
                    .setMultiChoiceItems(new String[]{thai ? "แสดง (+N นาที) และแถบการเดินทาง" : "Show (+N min) and the trip bar"},
                            new boolean[]{prefs(host).getBoolean(KEY_ON, false)}, (dialog, which, isChecked) -> setEnabled(host, isChecked))
                    .setPositiveButton("OK", null)
                    .show();
        };
    }
}
