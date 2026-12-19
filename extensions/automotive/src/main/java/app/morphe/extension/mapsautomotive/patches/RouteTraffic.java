package app.morphe.extension.mapsautomotive.patches;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListSet;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Google's live traffic message of the guided route (Maps 26.10.120003.E: nbm.p, an ajdf). Its slow stretches are what
 * Maps colors the route line with: each has a style (SLOWER_TRAFFIC, TRAFFIC_JAM), its start in meters from the route's
 * start and its length. The trip bar takes its colors from them. The message and the route's steps also carry the
 * notices Maps can draw on the route (cameras, crashes, traffic lights, stop signs). Which kinds came, and which of them
 * Maps' own filter (a list from Google's server) hides, is logged and reported to see what Google sends this app;
 * nothing is changed.
 */
final class RouteTraffic {
    private static final String TAG = "MorpheRouteTraffic";
    private static final int[][] NONE = new int[0][];
    private static final Map<String, Method> enumGetters = new ConcurrentHashMap<>();
    /** The last message read and its stretches: read again when Maps replaces the message. */
    private static Object lastMessage;
    private static int[][] lastStretches = NONE;
    private static String loggedNotices = "", loggedProblem = "";
    /** The kind the filter looks at on this thread, between its start and its answer. */
    private static final ThreadLocal<Integer> checkedKind = new ThreadLocal<>();
    /** Kinds the filter hid or let through at least once. Own locks: the filter never waits for a route being read. */
    private static final Set<Integer> hidden = new ConcurrentSkipListSet<>(), shown = new ConcurrentSkipListSet<>();
    private static final Map<Class<?>, List<Field>> listFields = new ConcurrentHashMap<>();
    private static volatile Field kindField;
    /** The most notices of each kind on one route since Maps started; guarded by the class. */
    private static final Map<String, Integer> most = new TreeMap<>();

    private RouteTraffic() {
    }

    /** The route's slow stretches as {from m, to m, 1 for a jam or 0}; empty when Google sent none. Never throws. */
    static synchronized int[][] stretches(Object route, Object steps) {
        try {
            String[] names = TrafficDelay.trafficNames().split(" ");
            Object message = TrafficDelay.field(route, names[0]);
            if (message == null) return NONE;
            if (message == lastMessage) return lastStretches;
            Object holder = TrafficDelay.field(message, names[1]);
            List<int[]> found = new ArrayList<>();
            if (holder != null) {
                for (Object stretch : (List<?>) TrafficDelay.field(holder, names[2])) {
                    String style = enumName(names[6], (Integer) TrafficDelay.field(stretch, names[3]));
                    boolean jam = "TRAFFIC_JAM".equals(style);
                    if (!jam && !"SLOWER_TRAFFIC".equals(style)) continue;
                    int from = (Integer) TrafficDelay.field(stretch, names[4]);
                    found.add(new int[]{from, from + (Integer) TrafficDelay.field(stretch, names[5]), jam ? 1 : 0});
                }
            }
            lastMessage = message;
            lastStretches = found.toArray(NONE);
            logNotices(message, steps, names);
            return lastStretches;
        } catch (Throwable t) {
            problem("traffic stretches not read: " + t);
            return NONE;
        }
    }

    /** The kinds of notices and how many, logged when they change. No positions. */
    private static void logNotices(Object message, Object steps, String[] names) {
        try {
            Map<String, Integer> live = new TreeMap<>(), inSteps = new TreeMap<>();
            count(message, names, live);
            if (steps instanceof Object[]) for (Object step : (Object[]) steps) if (step != null) count(step, names, inSteps);
            live.forEach((kind, n) -> most.merge(kind, n, Math::max));
            inSteps.forEach((kind, n) -> most.merge(kind, n, Math::max));
            String text = "live " + (live.isEmpty() ? "none" : live) + ", steps " + (inSteps.isEmpty() ? "none" : inSteps);
            if (text.equals(loggedNotices)) return;
            loggedNotices = text;
            ReportLog.i(TAG, "notices on the route: " + text);
        } catch (Throwable t) {
            problem("notices not read: " + t);
        }
    }

    /** Adds the notices in [owner]'s lists to [counts], by kind. */
    private static void count(Object owner, String[] names, Map<String, Integer> counts) throws Exception {
        List<Field> lists = listFields.get(owner.getClass());
        if (lists == null) {
            lists = new ArrayList<>();
            for (Field f : owner.getClass().getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers()) || !List.class.isAssignableFrom(f.getType())) continue;
                f.setAccessible(true);
                lists.add(f);
            }
            listFields.put(owner.getClass(), lists);
        }
        for (Field f : lists) {
            List<?> items = (List<?>) f.get(owner);
            if (items == null) continue;
            for (Object item : items) {
                if (item == null || !item.getClass().getName().equals(names[7])) break;
                counts.merge(kindName((Integer) TrafficDelay.field(item, names[8])), 1, Integer::sum);
            }
        }
    }

    /** From TrafficDelay.noticeCheck: Maps' filter starts with [notice]. Never throws. */
    static void noticeCheck(Object notice) {
        try {
            checkedKind.remove();
            if (notice == null || !TrafficDelay.enabled()) return;
            Field f = kindField;
            if (f == null || f.getDeclaringClass() != notice.getClass()) {
                f = notice.getClass().getDeclaredField(TrafficDelay.trafficNames().split(" ")[8]);
                f.setAccessible(true);
                kindField = f;
            }
            checkedKind.set(f.getInt(notice));
        } catch (Throwable t) {
            problem("notice filter not read: " + t);
        }
    }

    /** From TrafficDelay.noticeChecked: the filter's answer, true to hide. Logged once per kind and answer. Never throws. */
    static void noticeChecked(boolean hide) {
        try {
            Integer kind = checkedKind.get();
            if (kind == null) return;
            checkedKind.remove();
            if (!(hide ? hidden : shown).add(kind)) return;
            ReportLog.i(TAG, "Maps' notice filter " + (hide ? "hides " : "lets through ") + kindName(kind));
        } catch (Throwable t) {
            problem("notice filter not read: " + t);
        }
    }

    private static String kindName(int kind) throws Exception {
        String name = enumName(TrafficDelay.trafficNames().split(" ")[9], kind);
        return name == null ? "kind " + kind : name;
    }

    /** For the problem report: the notice kinds on the last route and the filter's answers. No position. */
    static synchronized JSONObject report() throws JSONException {
        return new JSONObject()
                .put("on_route", loggedNotices.isEmpty() ? JSONObject.NULL : loggedNotices)
                .put("most_on_a_route", new JSONObject(most))
                .put("filter_hides", names(hidden))
                .put("filter_lets_through", names(shown));
    }

    private static JSONArray names(Set<Integer> kinds) {
        JSONArray out = new JSONArray();
        for (int kind : kinds) {
            try {
                out.put(kindName(kind));
            } catch (Throwable t) {
                out.put("kind " + kind);
            }
        }
        return out;
    }

    /** The constant's name for its number, through Maps' own static getter ("class#method"); null for an unknown one. */
    private static String enumName(String getter, int number) throws Exception {
        Method m = enumGetters.get(getter);
        if (m == null) {
            String[] parts = getter.split("#");
            m = Class.forName(parts[0], false, RouteTraffic.class.getClassLoader()).getDeclaredMethod(parts[1], int.class);
            m.setAccessible(true);
            enumGetters.put(getter, m);
        }
        Object constant = m.invoke(null, number);
        return constant == null ? null : ((Enum<?>) constant).name();
    }

    private static void problem(String text) {
        if (text.equals(loggedProblem)) return;
        loggedProblem = text;
        ReportLog.w(TAG, text);
    }
}
