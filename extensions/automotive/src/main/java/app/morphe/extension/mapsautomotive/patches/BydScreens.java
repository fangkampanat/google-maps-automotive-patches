package app.morphe.extension.mapsautomotive.patches;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentSkipListMap;
import java.util.concurrent.CopyOnWriteArrayList;

import dalvik.system.PathClassLoader;

/**
 * The head-up display and the instrument cluster of a BYD car, through the car's own BYD classes by reflection. Known from
 * a Sealion 7 (DiLink 5.0, Android 11); a car without these functions (DiLink 3) gets no call at all. The Sealion 7 does
 * not have the classes among an app's own, so the car's framework files are looked through too.
 * <p>
 * A class connects to the car by itself after it opened. Calls before that answer 0 and do nothing, so the classes open early
 * and no call goes out before they had the time ({@link #takesCalls}). The head-up display's class can miss its connection for
 * the whole run: {@link Link}.
 * <p>
 * The cluster shows navigation from one source at a time: {@link #CARD}, BYD's turn card fed with values, or
 * {@link #PICTURE}, what an app draws on the cluster's display. All calls are made on {@link HudCluster}'s thread: some
 * wait for the car between two steps. No road name in the log or the report.
 */
final class BydScreens {
    static final int PICTURE = 1, CARD = 3;
    /** The car's numbers for whose map the cluster has: 1 is its own too, 2 CarPlay's, and Android Auto's is the turn card's. */
    private static final int ANDROID_AUTO = CARD;
    /** "1" while a phone is connected with Android Auto, as public code for the Sealion 7 reads it. */
    private static final String ANDROID_AUTO_PHONE = "sys.androidauto.connect";
    static final int UNKNOWN = -999;
    /**
     * What the cluster shows where navigation goes: another card the driver chose, the turn card, a small or full picture. The
     * same numbers are the driver's own setting for the car's navigation there: off, simple, small, full.
     */
    static final int MODE_OTHER = 1, MODE_CARD = 2, MODE_SMALL = 3, MODE_FULL = 4;

    private static final String TAG = HudCluster.TAG;
    private static final String HUD_CLASS = "android.hardware.bydauto.whud.BYDAutoWhudDevice";
    private static final String CLUSTER_CLASS = "android.hardware.bydauto.instrument.BYDAutoInstrumentDevice";
    private static final String[] HUD_PERMISSIONS = {"android.permission.BYDAUTO_WHUD_COMMON",
            "android.permission.BYDAUTO_WHUD_GET", "android.permission.BYDAUTO_WHUD_SET"};
    private static final String[] CLUSTER_PERMISSIONS = {"android.permission.BYDAUTO_INSTRUMENT_COMMON",
            "android.permission.BYDAUTO_INSTRUMENT_GET", "android.permission.BYDAUTO_INSTRUMENT_SET"};
    /** Where a BYD car keeps the classes that an app does not get by itself. */
    private static final String[] FOLDERS = {"/system/framework", "/system_ext/framework", "/product/framework", "/vendor/framework"};
    private static final Class<?> INT = int.class, LONG = long.class, TEXT = String.class;
    private static final Class<?>[] CARD_VALUES = {INT, INT, TEXT, TEXT, TEXT, INT, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT, TEXT,
            TEXT, TEXT, TEXT};
    /** These carry the next road's name or the distance to it: an error's text could repeat them. */
    private static final Set<String> PRIVATE = new HashSet<>(Arrays.asList("setNameNextRoad", "sendTbtSimpleNaviInfo",
            "setNextRoadDistanceUnitDataLen", "setNextRoadDistanceUnitDataLenV2", "setEasyNavGuideInfo"));
    private static final long REFOCUS_MS = 10_000L, REOPEN_MS = 3_000L, RETRY_MS = 30_000L, CONNECT_MS = 3_000L;
    private static final int REFOCUS_TIMES = 3, FUNCTIONS = 60;
    /** The head-up display's calls asked for BYD's permission in an earlier run. */
    private static final String KEY_HUD_ASKS = "hud_asks";
    /** The answer to a call that ended in an error. */
    private static final Object FAILED = new Object();

    private final Context context;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final List<String> files = new CopyOnWriteArrayList<>();
    private volatile ClassLoader carClasses;
    private volatile Device hud, cluster;
    private final Link link = new Link();
    private volatile boolean hudReady, cardReady, pictureReady;
    private volatile int lastMode = UNKNOWN, lastFocus = UNKNOWN;
    /** What the cluster was asked for ({@link #CARD} or {@link #PICTURE}); 0 while its class takes no calls. */
    private int asked;
    private boolean cardFilled;
    /** The place had the turn card's size before ours: left by Maps that was closed by force, or the driver's own. */
    private boolean cardBefore;
    private int refocused;
    private long refocusedAt, reopenedAt;
    /**
     * The size of the place that the driver had before ours, 0 when nothing is to be put back; what was asked for last, 0
     * before; and the steps until the driver's is back ({@link #sizeBack}).
     */
    private volatile int ownSize, leftSize, stepsBack;
    /** What is left to try against Android Auto's map after our end: 2 nothing tried yet, 0 done; and how often it was there. */
    private volatile int freeSteps, freed;
    /** It came with the driver's size too, and that was answered once. */
    private boolean freedAgain;
    /** Our place was closed, and what it had shown. */
    private boolean ended;
    private int endedSource;

    BydScreens(Context context) {
        this.context = context.getApplicationContext();
    }

    /** One of BYD's device classes and its single instance, made at the first call. */
    private final class Device {
        final Class<?> type;
        final String[] permissions;
        /** Opened as an app without BYD's permissions does it, and with them only if the car asks for them. */
        final boolean plain;
        final Map<String, Method> methods = new HashMap<>();
        // Read by the report from another thread.
        final Map<String, Integer> counts = new ConcurrentSkipListMap<>();
        final Map<String, String> results = new ConcurrentSkipListMap<>();
        final Set<String> logged = new HashSet<>();
        volatile Object instance;
        volatile boolean connected;
        volatile String problem, refused;
        /** When it opened, in ms after Maps' start; -1 before. */
        volatile long openedAfter = -1;
        long retryAt;

        Device(Class<?> type, String[] permissions, boolean plain) {
            this.type = type;
            this.permissions = permissions;
            this.plain = plain;
        }

        boolean has(String name, Class<?>... values) {
            try {
                methods.put(name, type.getMethod(name, values));
                return true;
            } catch (NoSuchMethodException | LinkageError error) {
                results.put(name, "missing");
                return false;
            }
        }

        Object call(String name, Object... values) {
            Method method = methods.get(name);
            if (method == null || !takesCalls()) return null;
            String result;
            Object answer = null;
            try {
                answer = method.invoke(instance, values);
                result = String.valueOf(answer);
            } catch (Throwable error) {
                answer = FAILED;
                result = PRIVATE.contains(name) ? place(error) : BydEnergyReader.describe(error);
                // Its class keeps the context it was opened with: with the permissions from the next start of Maps on.
                if (plain && refused == null && error.getCause() instanceof SecurityException) {
                    refused = name + " " + result;
                    HudCluster.preferences(context).edit().putBoolean(KEY_HUD_ASKS, true).apply();
                }
                if (logged.add(name + result)) ReportLog.w(TAG, name + ": " + result);
            }
            Integer count = counts.get(name);
            counts.put(name, count == null ? 1 : count + 1);
            results.put(name, result);
            return answer;
        }

        /** Opens the class at the first call, and says whether it had the time to connect to the car. */
        boolean takesCalls() {
            return opened() && connected;
        }

        boolean opened() {
            if (instance != null) return true;
            long now = SystemClock.elapsedRealtime();
            if (retryAt != 0 && now < retryAt) return false;
            retryAt = now + RETRY_MS;
            try {
                instance = open();
                problem = instance == null ? "no instance" : null;
                if (instance != null) openedAfter = SystemClock.elapsedRealtime() - HudCluster.startedAt();
                // It connects through the main thread. Counted from when that thread got to it, and in its order: while
                // Maps starts, it can be busy for longer than the wait.
                if (instance != null) main.post(() -> main.postDelayed(() -> connected = true, CONNECT_MS));
            } catch (Throwable error) {
                problem = BydEnergyReader.describe(error);
            }
            if (problem != null) ReportLog.w(TAG, type.getSimpleName() + " did not open: " + problem);
            return instance != null;
        }

        private Object open() throws ReflectiveOperationException {
            Method method;
            try {
                method = type.getMethod("getInstance", Context.class);
            } catch (NoSuchMethodException error) {
                return type.getMethod("getInstance").invoke(null);
            }
            if (plain) {
                try {
                    Object made = method.invoke(null, context);
                    if (made != null) return made;
                } catch (InvocationTargetException error) {
                    refused = BydEnergyReader.describe(error);
                }
            }
            return method.invoke(null, new BydGear.ReadContext(context, permissions));
        }

        int number(String name) {
            Object answer = call(name);
            return answer instanceof Number ? ((Number) answer).intValue() : UNKNOWN;
        }

        JSONObject report() throws JSONException {
            JSONObject calls = new JSONObject();
            for (Map.Entry<String, String> result : results.entrySet()) {
                Integer count = counts.get(result.getKey());
                calls.put(result.getKey(), count == null ? result.getValue() : result.getValue() + " (" + count + ")");
            }
            return new JSONObject()
                    .put("from", from(this) ? "framework files" : "app")
                    .put("open", instance != null)
                    .put("connected", connected)
                    .put("opened_after_ms", openedAfter)
                    .put("problem", problem == null ? JSONObject.NULL : problem)
                    .put("refused", refused == null ? JSONObject.NULL : refused)
                    .put("calls", calls);
        }
    }

    /**
     * How the head-up display's class reaches the car on DiLink 5: its library listens to the TS car adapter, one object that
     * this app's own readers use too ({@link TsEnergyReader}). The adapter tells of its connection only at the moment it
     * connects, and the library does not ask whether it is connected already. Opened after a reader had connected the adapter,
     * the class stayed without arrows for the whole run in every such start of six reports from Sealion 7 cars, and worked in
     * every other one. So the class opens before the readers ({@link HudCluster#opensFirst}). Where it missed the connection
     * all the same (the owner turns the display on in the middle of a run), the library's own listener is told of it here, as
     * the adapter would have done.
     * <p>
     * {@link HudCluster}'s thread only; the report reads the volatile fields. A car without this library is left alone.
     */
    private final class Link {
        private static final String LIBRARY = "android.hardware.bydauto.TsManagerImpl";
        /** The adapter's list of who listens, and what it calls on each. */
        private static final String LISTENERS = "mServiceListeners", CHANGED = "onBinderStateChanged";
        /** A connection just made is on its way to the library for a moment. */
        private static final long TELL_AFTER_MS = 1_000L, AGAIN_MS = 5_000L;
        /** After this the calls go out in any case, as if the library had not been asked. */
        private static final long WAIT_MS = 10_000L;
        /** The library fetches its own parts anew after a connection: a last word sent once waits for them. */
        private static final long FRESH_UP_MS = 2_500L;
        private static final int TELL_TIMES = 3;

        private volatile Object library;
        private Object adapter;
        private Method libraryUp, adapterUp, connect;
        private long downSince, upSince, boundSince, triedAt;
        private int tries;
        private volatile boolean off;
        private volatile int told;
        private volatile String state = "not asked";

        /** Whether the library has its connection now; also true where that cannot be asked. Tells it of one it missed. */
        boolean up() {
            if (off) return true;
            try {
                if (library == null) find();
                if (heard()) return true;
                long now = SystemClock.elapsedRealtime();
                if (downSince == 0) downSince = now;
                upSince = 0;
                boolean bound = yes(adapterUp, adapter);
                if (!bound) boundSince = 0;
                else if (boundSince == 0) boundSince = now;
                // Counted from the adapter's own connection: its message to the library may still be on the way.
                if (now - (bound ? boundSince : downSince) < TELL_AFTER_MS || now - triedAt < AGAIN_MS) return false;
                triedAt = now;
                if (!bound) {
                    connect();
                    return false;
                }
                tell();
                return heard();
            } catch (Throwable error) {
                off = true;
                note("not known: " + BydEnergyReader.describe(error));
                return true;
            }
        }

        /** Whether it is up, or had long enough to get there. */
        boolean ready() {
            return up() || downFor(WAIT_MS);
        }

        boolean downFor(long limit) {
            return downSince != 0 && SystemClock.elapsedRealtime() - downSince >= limit;
        }

        /** Up again only just now, after it was down. */
        boolean freshlyUp() {
            return upSince != 0 && SystemClock.elapsedRealtime() - upSince < FRESH_UP_MS;
        }

        /** For the report, any thread: whether the library has its connection now, null where that cannot be asked. */
        Object upNow() {
            Object asked = library;
            if (off || asked == null) return JSONObject.NULL;
            try {
                return yes(libraryUp, asked);
            } catch (Throwable error) {
                return JSONObject.NULL;
            }
        }

        private boolean heard() throws ReflectiveOperationException {
            if (!yes(libraryUp, library)) return false;
            if (downSince != 0) upSince = SystemClock.elapsedRealtime();
            downSince = boundSince = 0;
            note(told == 0 ? "up" : "up after it was told (" + told + ")");
            return true;
        }

        private void find() throws ReflectiveOperationException {
            ClassLoader loader = hud.type.getClassLoader();
            Class<?> type = Class.forName(LIBRARY, true, loader), adapterType = Class.forName(TsEnergyReader.ADAPTER_CLASS, true, loader);
            libraryUp = type.getMethod("isConnected");
            adapterUp = adapterType.getMethod("isCarServiceBound");
            connect = adapterType.getMethod("connect");
            synchronized (TsEnergyReader.ADAPTER_LOCK) {
                adapter = adapterType.getMethod("getInstance", Context.class).invoke(null, context);
            }
            Object made = type.getMethod("getInstance", Context.class).invoke(null, context);
            if (adapter == null || made == null) throw new IllegalStateException(adapter == null ? "no adapter" : "no library");
            library = made;
        }

        private boolean yes(Method asked, Object of) throws ReflectiveOperationException {
            return Boolean.TRUE.equals(asked.invoke(of));
        }

        private void tell() throws ReflectiveOperationException {
            if (tries >= TELL_TIMES) return;
            tries++;
            Field field = adapter.getClass().getDeclaredField(LISTENERS);
            field.setAccessible(true);
            Object all = field.get(adapter);
            int heard = 0;
            for (Object listener : all instanceof Collection ? ((Collection<?>) all).toArray() : new Object[0]) {
                if (listener == null || !listener.getClass().getName().contains("TsManagerImpl")) continue;
                Method changed = listener.getClass().getMethod(CHANGED, boolean.class);
                changed.setAccessible(true);
                changed.invoke(listener, true);
                heard++;
            }
            if (heard > 0) told++;
            note("missed the car's connection, told " + heard + " of its listeners");
        }

        // Without another reader nobody else connects the adapter.
        private void connect() throws ReflectiveOperationException {
            boolean others = BydBatteryPatch.usesTsAdapter() || WheelSpeed.readsTs() && WheelSpeed.running();
            note("the car's adapter is not connected" + (others ? "" : ", connecting"));
            if (others) return;
            synchronized (TsEnergyReader.ADAPTER_LOCK) {
                connect.invoke(adapter);
            }
        }

        private void note(String now) {
            if (now.equals(state)) return;
            state = now;
            ReportLog.i(TAG, "head-up display's link: " + now);
        }
    }

    // What failed and where, without the error's own text.
    private static String place(Throwable error) {
        Throwable cause = error instanceof InvocationTargetException && error.getCause() != null ? error.getCause() : error;
        StringBuilder text = new StringBuilder("failed: ").append(cause.getClass().getSimpleName());
        StackTraceElement[] steps = cause.getStackTrace();
        for (int i = 0; i < Math.min(3, steps.length); i++) {
            text.append(i == 0 ? " at " : " < ").append(steps[i].getClassName()).append('.').append(steps[i].getMethodName())
                    .append(':').append(steps[i].getLineNumber());
        }
        return text.toString();
    }

    /** Looks for the classes and their functions; opens nothing in the car. */
    void find() {
        hud = device(HUD_CLASS, HUD_PERMISSIONS, !HudCluster.preferences(context).getBoolean(KEY_HUD_ASKS, false));
        cluster = device(CLUSTER_CLASS, CLUSTER_PERMISSIONS, false);
        if (!(from(hud) || from(cluster))) carClasses = null;
        if (hud != null) {
            hudReady = hud.has("setNaviState", INT) & hud.has("setEasyNavGuideInfo", INT, LONG, INT);
            hud.has("setOverseasMapSupplier", INT);
            hud.has("setNextRoadDistanceUnitDataLen", TEXT);
            hud.has("setNextRoadDistanceUnitDataLenV2", TEXT, TEXT);
            hud.has("setNameNextRoad", TEXT);
        }
        if (cluster != null) {
            boolean shows = cluster.has("requestMapFocus", INT) & cluster.has("setInsNaviDisplayMode", INT)
                    & cluster.has("sendNaviState", INT, INT) & cluster.has("sendNaviPresentationState", INT, INT);
            cardReady = cluster.has("sendTbtSimpleNaviInfo", CARD_VALUES) & shows;
            pictureReady = shows;
            cluster.has("abandonMapFocus", INT);
            cluster.has("sendAutoNaviStatus", INT);
            cluster.has("sendDestinationSetStatus", INT);
            cluster.has("getFocusMapType");
            cluster.has("getInsNaviDisplayMode");
        }
        ReportLog.i(TAG, "car: head-up display " + (hud == null ? "no class" : hudReady ? "yes" : "functions missing")
                + ", cluster " + (cluster == null ? "no class" : "turn card " + cardReady + ", picture " + pictureReady));
    }

    // Whether the class came from the car's framework files.
    private boolean from(Device device) {
        return device != null && carClasses != null && device.type.getClassLoader() == carClasses;
    }

    /** Opens the head-up display's or the cluster's class, and says whether it takes calls now; false without one. */
    boolean takesCalls(boolean ofHud) {
        Device device = ofHud ? hud : cluster;
        return device != null && device.takesCalls() && (!ofHud || link.ready());
    }

    /** Whether the class opened and still connects to the car. */
    boolean connecting(boolean ofHud) {
        Device device = ofHud ? hud : cluster;
        return device != null && device.opened() && (!device.connected || ofHud && !link.ready());
    }

    /** Whether the head-up display's class is open and without its connection to the car, or got it back only just now. */
    boolean hudDeaf() {
        return hud != null && hud.instance != null && hud.connected && (!link.up() || link.freshlyUp());
    }

    /** For how long {@link #hudDeaf} at least. */
    boolean hudDownFor(long limit) {
        return link.downFor(limit);
    }

    boolean hud() {
        return hudReady;
    }

    boolean card() {
        return cardReady;
    }

    boolean picture() {
        return pictureReady;
    }

    private Device device(String name, String[] permissions, boolean plain) {
        Class<?> type = load(name);
        return type == null ? null : new Device(type, permissions, plain);
    }

    private Class<?> load(String name) {
        ClassLoader own = BydScreens.class.getClassLoader();
        try {
            return Class.forName(name, false, own);
        } catch (ClassNotFoundException | LinkageError ignored) {
        }
        try {
            if (carClasses == null) {
                if (files.isEmpty()) addFiles();
                if (files.isEmpty()) return null;
                carClasses = new PathClassLoader(String.join(File.pathSeparator, files), own);
            }
            return Class.forName(name, false, carClasses);
        } catch (ClassNotFoundException | LinkageError | RuntimeException error) {
            return null;
        }
    }

    // The car's framework files: BYD's, then those of the platform under it ("ts", as in ts-framework.jar).
    private void addFiles() {
        List<String> platform = new ArrayList<>();
        for (String folder : FOLDERS) {
            File[] found = new File(folder).listFiles();
            if (found == null) continue;
            Arrays.sort(found);
            for (File file : found) {
                String name = file.getName().toLowerCase(Locale.ROOT);
                if (!name.endsWith(".jar") || !file.canRead()) continue;
                if (name.contains("byd") || name.contains("auto") || name.contains("car")) files.add(file.getPath());
                else if (name.startsWith("ts")) platform.add(file.getPath());
            }
        }
        files.addAll(platform);
    }

    // Head-up display: its navigation state is 2 while it shows a turn and 4 when it ends; 10 stands for a foreign map app.

    void startHud() {
        hud.call("setNaviState", 2);
        hud.call("setOverseasMapSupplier", 10);
        SystemClock.sleep(220);
    }

    void hud(int icon, int meters, String[] distance, String road) {
        // The adapter comes and goes in a drive (the camera in R ends its service).
        link.up();
        hud.call("setNaviState", 2);
        hud.call("setOverseasMapSupplier", 10);
        Object shown = hud.call("setNextRoadDistanceUnitDataLen", String.join(" ", distance));
        if (shown == null || shown == FAILED) hud.call("setNextRoadDistanceUnitDataLenV2", distance[0], distance[1]);
        hud.call("setNameNextRoad", road);
        Object answer = hud.call("setEasyNavGuideInfo", icon, (long) Math.max(0, meters), 1);
        if (answer instanceof Number && ((Number) answer).intValue() < 0) hud.call("setEasyNavGuideInfo", icon, 0L, 0);
    }

    void stopHud() {
        if (hud == null) return;
        hud.call("setNaviState", 4);
        hud.call("setOverseasMapSupplier", 0);
    }

    // The cluster: ask for its navigation place, choose what it shows, say that navigation runs, then which view is up.

    void startCard() {
        asked = cluster.takesCalls() ? CARD : 0;
        cardFilled = false;
        if (asked == 0) return;
        cardBefore = cluster.number("getInsNaviDisplayMode") == MODE_CARD;
        keepSize(MODE_CARD);
        boolean had = cluster.number("getFocusMapType") == CARD;
        cluster.call("requestMapFocus", CARD);
        cluster.call("setInsNaviDisplayMode", MODE_CARD);
        cluster.call("sendNaviState", CARD, 1);
        cluster.call("sendNaviPresentationState", CARD, 7);
        if (!had) SystemClock.sleep(300);
    }

    void card(int icon, String road, String[] distance, String[] trip, String timeLeft, String arrival) {
        if (asked != CARD) {
            // Its class took no calls when the card was started.
            startCard();
            if (asked != CARD) return;
        }
        Object[] values = {CARD, icon, road, distance[0], distance[1], 0, "", "", trip[0], trip[1], timeLeft, "", arrival, "", "", ""};
        cluster.call("sendTbtSimpleNaviInfo", values);
        if (cardFilled) return;
        // The card shows its first values only once its place was closed and opened again. One that was open before ours is
        // closed for longer: that is the cluster's first change here, and it drops a second one that comes too soon.
        cardFilled = true;
        cluster.call("setInsNaviDisplayMode", MODE_OTHER);
        SystemClock.sleep(cardBefore ? 1_000 : 150);
        cluster.call("setInsNaviDisplayMode", MODE_CARD);
        cluster.call("sendNaviPresentationState", CARD, 7);
        cluster.call("sendTbtSimpleNaviInfo", values);
    }

    void startPicture(boolean small) {
        asked = cluster.takesCalls() ? PICTURE : 0;
        if (asked == 0) return;
        keepSize(small ? MODE_SMALL : MODE_FULL);
        cluster.call("requestMapFocus", PICTURE);
        cluster.call("setInsNaviDisplayMode", small ? MODE_SMALL : MODE_FULL);
        cluster.call("sendNaviState", PICTURE, 1);
        SystemClock.sleep(120);
        cluster.call("sendNaviPresentationState", PICTURE, small ? 5 : 6);
        lastMode = small ? MODE_SMALL : MODE_FULL;
        lastFocus = PICTURE;
        refocused = 0;
        refocusedAt = 0;
    }

    /**
     * The picture is announced before its window is there, and some trips of a Sealion 7 began with an empty cluster. Once it is
     * drawn the car is told again, unless the driver looks at another card. Whether it was.
     */
    boolean pictureDrawn(boolean small) {
        if (asked != PICTURE) return false;
        int mode = cluster.number("getInsNaviDisplayMode");
        if (mode != MODE_SMALL && mode != MODE_FULL) return false;
        cluster.call("sendNaviState", PICTURE, 1);
        cluster.call("sendNaviPresentationState", PICTURE, small ? 5 : 6);
        return true;
    }

    /** What the cluster's place reads now, for the log. */
    String place() {
        return cluster == null ? "no class" : "size " + cluster.number("getInsNaviDisplayMode") + ", source " + cluster.number("getFocusMapType");
    }

    /**
     * About once a second while a picture is up. A card that the driver chose instead stays; a place that closed by itself
     * is opened again, and another app's claim is answered three times at most. Whether the car was told of the picture again.
     */
    boolean keepPicture(boolean small) {
        if (asked != PICTURE) {
            startPicture(small);
            return asked == PICTURE;
        }
        int before = lastMode, mode = cluster.number("getInsNaviDisplayMode"), focus = cluster.number("getFocusMapType");
        if (mode != lastMode || focus != lastFocus) {
            ReportLog.i(TAG, "cluster place " + lastMode + " -> " + mode + ", source " + lastFocus + " -> " + focus);
        }
        lastMode = mode;
        lastFocus = focus;
        if (mode == UNKNOWN || mode == MODE_OTHER) return false;
        long now = SystemClock.elapsedRealtime();
        if (mode == MODE_SMALL || mode == MODE_FULL) {
            boolean back = before == MODE_OTHER;
            if (!back) {
                if (focus == PICTURE || focus == UNKNOWN || refocused >= REFOCUS_TIMES || now - refocusedAt < REFOCUS_MS) return false;
                refocused++;
                refocusedAt = now;
            }
            if (focus != PICTURE) cluster.call("requestMapFocus", PICTURE);
            cluster.call("sendNaviState", PICTURE, 1);
            cluster.call("sendNaviPresentationState", PICTURE, small ? 5 : 6);
            return true;
        }
        if (mode != 0 && mode != MODE_CARD || now - reopenedAt < REOPEN_MS) return false;
        reopenedAt = now;
        if (focus != PICTURE) cluster.call("requestMapFocus", PICTURE);
        cluster.call("setInsNaviDisplayMode", small ? MODE_SMALL : MODE_FULL);
        cluster.call("sendNaviState", PICTURE, 1);
        cluster.call("sendNaviPresentationState", PICTURE, small ? 5 : 6);
        lastMode = small ? MODE_SMALL : MODE_FULL;
        return true;
    }

    // The place's size is the driver's own setting for the cluster's navigation: off, simple, small or full. Ours takes its
    // place for a trip, so the driver's is kept before that, also for the next start of Maps, and put back at the end. One that
    // is picked during the trip stays. The cluster draws its own navigation again only for a size that changes, and needs about
    // a second between two changes (public code for the Sealion 7; an owner's tries fit it): see sizeBack.

    private void keepSize(int ours) {
        int size = cluster.number("getInsNaviDisplayMode");
        // What an earlier end still had to put back counts, unless the driver picked a size since.
        if (ownSize == 0 || isSize(size) && size != leftSize) ownSize = isSize(size) ? size : MODE_OTHER;
        leftSize = ours;
        stepsBack = freeSteps = 0;
        ended = freedAgain = false;
        saveSize();
        ReportLog.i(TAG, "cluster size before ours: " + size + ", source " + cluster.number("getFocusMapType") + ", to be put back: " + ownSize);
    }

    private static boolean isSize(int size) {
        return size >= MODE_OTHER && size <= MODE_FULL;
    }

    private void saveSize() {
        SharedPreferences preferences = HudCluster.preferences(context);
        String kept = ownSize == 0 ? null : ownSize + ":" + leftSize;
        if (Objects.equals(kept, preferences.getString(HudCluster.KEY_SIZE, null))) return;
        if (kept == null) preferences.edit().remove(HudCluster.KEY_SIZE).commit();
        else preferences.edit().putString(HudCluster.KEY_SIZE, kept).commit();
    }

    /**
     * What an earlier run of Maps had to put back. [open]: it also left the place open, and {@link #stopCluster} comes first.
     * Whether the size alone is left to do.
     */
    boolean readSize(boolean open) {
        String kept = HudCluster.preferences(context).getString(HudCluster.KEY_SIZE, null);
        if (kept == null) return false;
        if (kept.matches("[1-4]:[0-4]") && (cardReady || pictureReady)) {
            ownSize = kept.charAt(0) - '0';
            leftSize = kept.charAt(2) - '0';
            if (open) return false;
            ended = true;
            // The same size twice: it was back, and was to come once more for Android Auto's map.
            stepsBack = ownSize == MODE_OTHER && leftSize <= MODE_OTHER || ownSize == leftSize ? 2 : 1;
            freeSteps = 2;
        }
        if (stepsBack == 0) ownSize = 0;
        saveSize();
        return stepsBack > 0;
    }

    /** The next start of Maps does not find the size noted: while the class opens for it, should that end Maps. */
    void hideSize() {
        SharedPreferences preferences = HudCluster.preferences(context);
        if (preferences.contains(HudCluster.KEY_SIZE)) preferences.edit().remove(HudCluster.KEY_SIZE).commit();
    }

    /** The class did not open: the next start of Maps puts the size back. */
    void leaveSize() {
        stepsBack = freeSteps = 0;
        saveSize();
    }

    /**
     * Gives the cluster's place back and closes it; [source] is {@link #CARD} or {@link #PICTURE}. The driver's size comes
     * after it ({@link #sizeWaits}). Said twice for one end, the second changes nothing of that.
     */
    void stopCluster(int source) {
        asked = 0;
        if (cluster == null) return;
        freeSteps = 2;
        if (!ended) {
            int size = cluster.number("getInsNaviDisplayMode");
            boolean ours = leftSize == 0 || size == leftSize || !isSize(size);
            if (!ours) ownSize = size;
            else if (ownSize == 0) ownSize = MODE_OTHER;
            // Off is also what it reads while the driver looks at another page: that page stays, and has drawn since.
            stepsBack = ownSize != MODE_OTHER ? 1 : ours && source == PICTURE ? 2 : 0;
            ended = true;
            freedAgain = false;
            endedSource = source;
            ReportLog.i(TAG, "cluster size at the end: " + size + ", to be put back: " + ownSize);
        }
        // Maps may end at any of these calls: until the next note, whatever the place reads is ours.
        leftSize = 0;
        saveSize();
        close(source);
        cluster.call("setInsNaviDisplayMode", MODE_OTHER);
        leftSize = MODE_OTHER;
        if (stepsBack == 0) ownSize = 0;
        saveSize();
        SystemClock.sleep(150);
        lastMode = cluster.number("getInsNaviDisplayMode");
        if (lastMode <= MODE_OTHER) return;
        close(source);
        cluster.call("setInsNaviDisplayMode", MODE_OTHER);
        lastMode = cluster.number("getInsNaviDisplayMode");
    }

    private void close(int source) {
        cluster.call("sendNaviPresentationState", source, 1);
        cluster.call("sendAutoNaviStatus", 4);
        cluster.call("sendDestinationSetStatus", 1);
        cluster.call("sendNaviState", source, 2);
        cluster.call("abandonMapFocus", source);
    }

    /** {@link #stopCluster} once more, for a window that went only after it. */
    void stopClusterAgain() {
        if (cluster != null && !pickedSince()) stopCluster(endedSource);
    }

    /** The source was not looked at yet after our end, or the driver's size is not back. */
    boolean sizeWaits() {
        return freeSteps > 0 || stepsBack > 0;
    }

    /**
     * About a second after our place was closed, before the driver's size. On a Sealion 7 the car's own Android Auto app could
     * have the cluster then, with no phone and no picture, and the car's own map stayed away until BYD's navigation guided
     * once. Its map is closed as ours is, with the turn card's number; if it is still there a second later, the cluster is
     * asked for with the number of the car's own map. One of a connected phone stays. Whether the car was told something: the
     * next change waits a second.
     */
    boolean freeSource() {
        if (cluster == null || freeSteps == 0) return false;
        int source = cluster.number("getFocusMapType");
        boolean first = freeSteps == 2;
        if (!androidAutoHas(source)) {
            freeSteps = 0;
            ReportLog.i(TAG, "cluster source " + (first ? "after our end: " : "now: ") + source + ", Android Auto's phone: " + phone());
            return false;
        }
        freeSteps--;
        // For an earlier run of Maps the note was taken away while the class opened.
        if (stepsBack > 0) saveSize();
        if (first) {
            freed++;
            close(ANDROID_AUTO);
        } else {
            cluster.call("requestMapFocus", PICTURE);
        }
        SystemClock.sleep(150);
        ReportLog.i(TAG, "cluster source " + source + ", Android Auto's: " + (first ? "closed" : "asked for the car's own map") + ", its phone: " + phone()
                + "; reads " + cluster.number("getFocusMapType"));
        return true;
    }

    private static boolean androidAutoHas(int source) {
        return source == ANDROID_AUTO && !phone().equals("1");
    }

    private static String phone() {
        String value = BydBatteryPatch.quietProperty(ANDROID_AUTO_PHONE);
        return value == null ? "not known" : value.equals("0") || value.equals("1") ? value : "other";
    }

    /** What was asked for last shows a map, the car's own. */
    boolean sizeShowsMap() {
        return leftSize == MODE_SMALL || leftSize == MODE_FULL;
    }

    /**
     * The next step to the driver's size; the caller leaves a second between them. Where that is off, which the place reads
     * already, it goes through small: the cluster's area stayed empty without a change. If Android Auto's map came with it
     * all the same, the cluster is asked for with the number of the car's own map, which took it from there during a trip, and
     * a size that shows something comes once more, through off. Whether another step follows.
     */
    boolean sizeBack() {
        if (cluster == null || stepsBack == 0 || pickedSince()) return false;
        int own = ownSize, next = stepsBack == 1 ? own : own == MODE_OTHER ? MODE_SMALL : MODE_OTHER, before = leftSize;
        stepsBack--;
        leftSize = next;
        if (stepsBack == 0) ownSize = 0;
        // Before the call: a size that Maps did not live to note would pass for the driver's.
        if (stepsBack > 0) saveSize();
        cluster.call("setInsNaviDisplayMode", next);
        if (stepsBack == 0) saveSize();
        SystemClock.sleep(150);
        lastMode = cluster.number("getInsNaviDisplayMode");
        int source = cluster.number("getFocusMapType");
        ReportLog.i(TAG, "cluster size " + before + " -> " + next + (stepsBack > 0 ? ", for a moment" : ", the driver's") + "; reads " + lastMode
                + ", source " + source);
        if (stepsBack == 0 && !freedAgain && androidAutoHas(source)) {
            freedAgain = true;
            freed++;
            freeSteps = 1;
            if (own != MODE_OTHER) {
                ownSize = own;
                stepsBack = 2;
                saveSize();
            }
        }
        return sizeWaits();
    }

    // The driver or another app picked another size since our last step: it stays. The source alone says nothing: the car's own
    // map may have one while it shows for a moment.
    private boolean pickedSince() {
        int size = cluster.number("getInsNaviDisplayMode");
        if (!isSize(size) || size == leftSize) return false;
        ReportLog.i(TAG, "cluster size " + size + " picked since, source " + cluster.number("getFocusMapType") + ": stays; ours was " + leftSize);
        lastMode = size;
        stepsBack = 0;
        ownSize = 0;
        saveSize();
        return true;
    }

    /** The last answer to each call, for the log. */
    String answers(boolean fromHud) {
        Device device = fromHud ? hud : cluster;
        return device == null ? "none" : device.results.toString();
    }

    // Every setter of the display's class with its values' types: a car's own list can differ.
    private static JSONArray functions(Class<?> type) {
        Set<String> names = new TreeSet<>();
        try {
            for (Method method : type.getMethods()) {
                if (!method.getName().startsWith("set")) continue;
                List<String> values = new ArrayList<>();
                for (Class<?> value : method.getParameterTypes()) values.add(value.getSimpleName());
                names.add(method.getName() + "(" + String.join(",", values) + ")");
            }
        } catch (LinkageError error) {
            names.add("not read");
        }
        JSONArray listed = new JSONArray();
        for (String name : names) if (listed.length() < FUNCTIONS) listed.put(name);
        return listed;
    }

    JSONObject report() throws JSONException {
        JSONArray names = new JSONArray();
        for (String file : files) names.put(file);
        return new JSONObject()
                .put("hud", hud == null ? "no class" : hud.report().put("link", link.state).put("link_up_now", link.upNow()).put("functions", functions(hud.type)))
                .put("cluster", cluster == null ? "no class" : cluster.report())
                .put("framework_files", names)
                .put("place", lastMode == UNKNOWN ? JSONObject.NULL : lastMode)
                .put("source", lastFocus == UNKNOWN ? JSONObject.NULL : lastFocus)
                .put("size_to_put_back", ownSize == 0 ? JSONObject.NULL : ownSize)
                .put("android_auto_closed", freed)
                .put("android_auto_phone", phone());
    }
}
