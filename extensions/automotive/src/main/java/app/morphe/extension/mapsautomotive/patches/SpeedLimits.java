package app.morphe.extension.mapsautomotive.patches;

import android.content.Context;
import android.os.SystemClock;
import android.util.Base64;

import org.json.JSONException;
import org.json.JSONObject;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import app.morphe.extension.shared.Utils;

/**
 * Speed limits (patch "Speed limits").
 * <p>
 * Maps shows the road's speed limit in a sign next to the speed. In guidance the limit comes from Google's route; in
 * free drive Maps' speed-limit source reads it from the road data of each location, but only while two of Google's
 * client parameters allow it: one turns the free-drive limit on, the other lifts a list of countries. On the Dolphin in
 * Thailand the sign was there without a limit (in Maps' data: speedLimit -1). While the feature is on,
 * {@link #freeDrive} and {@link #everyCountry} give the source true at its construction, so Maps computes the limit on
 * every road whose data has one. The sign, its colours and its place stay Maps' own.
 * <p>
 * In guidance (0.3.4) the route's limit comes first, but Google's routes have one for some stretches only (3 of 10 updates
 * in a report from Brazil, where free drive had one in 3240 of 3254), so the sign came and went. Maps still gets the road
 * data then and leaves it out. While the route has no limit, {@link #routeOnly} lets Maps compute the road's, as in free
 * drive, and {@link #sign} keeps the sign as it is until that one comes with the next location, so it does not blink.
 * <p>
 * The other injection points only count, for the report: locations with and without road data, the roads' limits and
 * countries, the source's switch between free drive and guidance, what the sign got in each, and the fixed speed cameras
 * Maps received. Whether Google has limits and cameras for a country shows only in these counts after a drive there.
 * Decided once per process, at the source's construction; a switch change applies after a restart. Off, Maps gets
 * Google's values and nothing is counted.
 */
@SuppressWarnings("unused")
public final class SpeedLimits {
    private static final String TAG = "MorpheSpeedLimits";
    /** Countries counted by name in free drive; others count as "other". */
    private static final int MAX_COUNTRIES = 6, MAX_LISTED_CHARS = 300, MAX_COUNTRY_CHARS = 8;
    /**
     * Maps' cache of the car maker's settings for Maps (the provider google_maps_settings): base64 of MapsSettings in
     * Maps' own preferences. Its field 1 is ApplicationUiSettings: field 1 the speed limit sign, 2 cameras on screen, 4
     * camera sounds (0 = Maps decides, 1 = suppress; 26.11.300005.E's message info).
     */
    private static final String MAPS_PREFERENCES = "settings_preference", OEM_SETTINGS_KEY = "car_oem_settings";
    private static final int UI_SETTINGS = 1, SIGN = 1, CAMERAS = 2, CAMERA_SOUNDS = 4;
    private static final int UNSET = Integer.MIN_VALUE;
    /** In guidance: how long the sign keeps a limit while the route has none and no location has road data. */
    private static final long KEEP_MS = 3000;
    /** Maps hands over all the limits passed so far on a step at once: one that ends this soon was never the car's. */
    private static final long BURST_MS = 100;

    private static final Object lock = new Object();
    /** Whether this process forces the flags and counts, null before the source's construction. */
    private static volatile Boolean on;

    // Guarded by lock.
    private static Boolean googleFreeDrive, googleEveryCountry;
    private static Set<?> googleCountrySet;
    private static String googleCountries;
    private static int googleCountryCount = -1, sources;
    private static long locations, withoutRoadData, roads, roadsWithoutLimits, roadsWithoutCountry;
    private static final Map<String, Long> countries = new LinkedHashMap<>();
    private static String lastCountry;
    private static boolean guided, roadLogged, limitLogged, guidedLimitLogged, roadLimitLogged, cameraLogged;
    private static long guidanceStarts, freeDriveUpdates, freeDriveLimits, guidanceUpdates, guidanceLimits, lastLimitAt;
    private static int lastLimit = UNSET;
    private static String lastUnits;
    private static String lastFrom;
    private static long cameraChanges, camerasAdded, camerasRemoved;
    // In guidance: whether the route's last word was a limit, whether the location Maps handles now is one of guidance,
    // whether the limit it computes now is the road's or only hides the sign, what the sign shows (-1: none), when the route
    // last gave a limit, and since when the sign keeps one that neither the route nor the road gives now (0: it does not).
    private static boolean routeLimit, guidedLocation, fromRoad, hiding, guidedRoadLogged;
    private static int shown = -1;
    private static long routeLimitAt, keptSince, hidden;
    private static long guidedLocations, guidedWithoutRoadData, guidedRoads, guidedRoadsWithoutLimits, roadUpdates, roadLimits, kept;

    private SpeedLimits() {
    }

    /** Injection point: the start of the speed-limit source's constructor, with Google's free-drive flag, countries and every-country flag. */
    public static void source(boolean freeDrive, Object countryList, boolean everyCountry) {
        try {
            Set<?> set = countryList instanceof Set ? (Set<?>) countryList : null;
            String listed = set != null ? listText(set) : null;
            synchronized (lock) {
                googleFreeDrive = freeDrive;
                googleEveryCountry = everyCountry;
                googleCountrySet = set;
                googleCountries = listed;
                googleCountryCount = set != null ? set.size() : -1;
                sources++;
                // A new source comes with a new sign, and starts in free drive.
                guided = false;
                shown = -1;
                routeLimit = false;
                keptSince = 0;
            }
            boolean feature = decide();
            ReportLog.i(TAG, "Google's speed limits: free drive " + freeDrive + ", every country " + everyCountry + ", countries "
                    + (set != null ? set.size() + " [" + listed + "]" : "unknown")
                    + (feature ? "; both on for free drive" : "; Google's values kept (switched off)"));
        } catch (Throwable error) {
            ReportLog.w(TAG, "speed limit source not recorded", error);
        }
    }

    /** Injection point: the source's free-drive flag at its construction. True while the feature is on, else Google's. */
    public static boolean freeDrive(boolean google) {
        try {
            return decide() || google;
        } catch (Throwable error) {
            return google;
        }
    }

    /** Injection point: the source's every-country flag at its construction. True while the feature is on, else Google's. */
    public static boolean everyCountry(boolean google) {
        try {
            return decide() || google;
        } catch (Throwable error) {
            return google;
        }
    }

    /**
     * Injection point: Maps' location path, before it leaves the road's limit out in [guidance]. False while the route has
     * no limit: Maps then computes the road's, as in free drive.
     */
    public static boolean routeOnly(boolean guidance) {
        if (!counting()) return guidance;
        synchronized (lock) {
            guidedLocation = guidance;
            return guidance && routeLimit;
        }
    }

    /**
     * Injection point: Maps' location path checked a location for road data; true makes Maps compute the road's limit. Also
     * true when the sign has kept a limit too long in guidance without road data: Maps then finds none and hides the sign.
     */
    public static boolean roadData(boolean has) {
        if (!counting()) return has;
        synchronized (lock) {
            if (!guidedLocation) {
                locations++;
                if (!has) withoutRoadData++;
                return has;
            }
            guidedLocations++;
            fromRoad = has;
            hiding = false;
            if (has) return true;
            guidedWithoutRoadData++;
            if (shown < 0) return false;
            long now = SystemClock.elapsedRealtime();
            if (keptSince == 0) keptSince = now;
            if (now - keptSince < KEEP_MS) return false;
            hidden++;
            fromRoad = hiding = true;
            return true;
        }
    }

    /** Injection point: Maps' location path is past the road's limit. */
    public static void roadDone() {
        synchronized (lock) {
            fromRoad = hiding = false;
        }
    }

    /** Injection point: Maps' computation from the road data read a road's limits (null: none) and country (null: none). */
    public static void road(Object limits, String country) {
        if (!counting()) return;
        try {
            String name = country == null ? null : country.length() <= MAX_COUNTRY_CHARS ? country : country.substring(0, MAX_COUNTRY_CHARS);
            boolean first;
            Boolean listed;
            synchronized (lock) {
                if (hiding) return;
                if (fromRoad) {
                    guidedRoads++;
                    if (limits == null) guidedRoadsWithoutLimits++;
                    if (guidedRoadLogged) return;
                    guidedRoadLogged = true;
                    ReportLog.i(TAG, "first road data in guidance: " + (limits != null ? "with" : "without") + " limits, country " + name);
                    return;
                }
                roads++;
                if (limits == null) roadsWithoutLimits++;
                if (name == null) {
                    roadsWithoutCountry++;
                } else {
                    lastCountry = name;
                    String key = countries.containsKey(name) || countries.size() < MAX_COUNTRIES ? name : "other";
                    Long count = countries.get(key);
                    countries.put(key, count == null ? 1 : count + 1);
                }
                first = !roadLogged;
                roadLogged = true;
                listed = listedLocked(name);
            }
            if (first) {
                ReportLog.i(TAG, "first road data in free drive: " + (limits != null ? "with" : "without") + " limits, country " + name
                        + (listed != null ? " (in Google's list: " + listed + ")" : ""));
            }
        } catch (Throwable error) {
            ReportLog.w(TAG, "road not counted", error);
        }
    }

    /**
     * Injection point: the source switches to the route's limits (true, once as guidance starts) or the road data (false, free
     * drive).
     */
    public static void guidance(boolean guidance) {
        if (!counting()) return;
        boolean changed;
        synchronized (lock) {
            changed = guided != guidance;
            guided = guidance;
            routeLimit = false;
            keptSince = 0;
            if (changed && guidance) guidanceStarts++;
        }
        if (changed) ReportLog.i(TAG, guidance ? "speed limits from the route, and from the road data where it has none (guidance)" : "speed limits from the road data (free drive)");
    }

    /**
     * Injection point: the sign is about to get a limit (-1: none) in [units]. False: it stays as it is, because the route's
     * limit ended and the road's comes with the next location. A limit that ends within {@link #BURST_MS} is no such one: it
     * replaced what the sign showed a moment ago, so the sign goes blank until then instead of keeping it.
     */
    public static boolean sign(int limit, Object units) {
        if (!counting()) return true;
        try {
            boolean first = false, firstGuided = false, changed, inGuidance, road;
            synchronized (lock) {
                inGuidance = guided;
                road = inGuidance && fromRoad;
                if (road) {
                    if (!hiding) roadUpdates++;
                    if (limit > 0) roadLimits++;
                } else if (inGuidance) {
                    guidanceUpdates++;
                    if (limit > 0) guidanceLimits++;
                    long now = SystemClock.elapsedRealtime();
                    boolean ended = routeLimit && limit < 0;
                    routeLimit = limit >= 0;
                    if (routeLimit) {
                        routeLimitAt = now;
                    } else if (shown >= 0 && !(ended && now - routeLimitAt < BURST_MS)) {
                        if (ended) kept++;
                        if (keptSince == 0) keptSince = now;
                        return false;
                    }
                } else {
                    freeDriveUpdates++;
                    if (limit > 0) freeDriveLimits++;
                }
                shown = limit;
                keptSince = 0;
                if (limit > 0) {
                    first = !limitLogged;
                    limitLogged = true;
                    if (road) {
                        firstGuided = !roadLimitLogged;
                        roadLimitLogged = true;
                    } else if (inGuidance) {
                        firstGuided = !guidedLimitLogged;
                        guidedLimitLogged = true;
                    }
                    lastLimitAt = System.currentTimeMillis();
                }
                changed = limit != lastLimit;
                if (changed || lastUnits == null) lastUnits = units == null ? null : String.valueOf(units);
                lastLimit = limit;
                lastFrom = road ? "road" : inGuidance ? "route" : "free_drive";
            }
            if (first || firstGuided) {
                ReportLog.i(TAG, "speed limit " + limit + " " + units
                        + (road ? " in guidance from the road data" : inGuidance ? " in guidance from the route" : " in free drive")
                        + (first ? ", the first in this process" : ", the first from there in guidance"));
            }
            if (changed && Utils.isContextSet()) ReportBuilder.saveSnapshot(Utils.getContext(), false);
        } catch (Throwable error) {
            ReportLog.w(TAG, "sign update not counted", error);
        }
        return true;
    }

    /** Injection point: a change of Maps' fixed speed cameras (added, removed). */
    public static void fixedCameras(List<?> added, List<?> removed) {
        if (!counting()) return;
        try {
            int in = added == null ? 0 : added.size(), out = removed == null ? 0 : removed.size();
            if (in == 0 && out == 0) return;
            boolean first;
            synchronized (lock) {
                cameraChanges++;
                camerasAdded += in;
                camerasRemoved += out;
                first = in > 0 && !cameraLogged;
                if (first) cameraLogged = true;
            }
            if (first) ReportLog.i(TAG, "fixed speed cameras from Google: " + in + " added");
            if (Utils.isContextSet()) ReportBuilder.saveSnapshot(Utils.getContext(), false);
        } catch (Throwable error) {
            ReportLog.w(TAG, "camera change not counted", error);
        }
    }

    private static boolean counting() {
        try {
            return decide();
        } catch (Throwable error) {
            return false;
        }
    }

    private static boolean decide() {
        Boolean feature = on;
        if (feature != null) return feature;
        synchronized (SpeedLimits.class) {
            feature = on;
            if (feature == null) {
                feature = SafeMode.on(SafeMode.SPEED_LIMITS);
                on = feature;
                ReportLog.i(TAG, "Speed limits " + (feature ? "on" : "off (switched off)"));
            }
        }
        return feature;
    }

    // Whether [country] is in Google's list, null when either is unknown. Under lock.
    private static Boolean listedLocked(String country) {
        Set<?> set = googleCountrySet;
        if (set == null || country == null) return null;
        try {
            return set.contains(country);
        } catch (RuntimeException error) {
            return null;
        }
    }

    private static String listText(Set<?> set) {
        StringBuilder text = new StringBuilder();
        Iterator<?> each = set.iterator();
        while (each.hasNext()) {
            if (text.length() > 0) text.append(',');
            text.append(each.next());
            if (text.length() > MAX_LISTED_CHARS) return text.substring(0, MAX_LISTED_CHARS) + "…";
        }
        return text.toString();
    }

    /** For the problem report (main process): Google's values, the free-drive roads, the sign and the fixed cameras. */
    static JSONObject report() throws JSONException {
        synchronized (lock) {
            JSONObject countryCounts = new JSONObject();
            for (Map.Entry<String, Long> entry : countries.entrySet()) countryCounts.put(entry.getKey(), (long) entry.getValue());
            Boolean listed = listedLocked(lastCountry);
            boolean limitSeen = lastLimit != UNSET;
            return new JSONObject()
                    .put("on", on != null ? on : JSONObject.NULL)
                    .put("google", new JSONObject()
                            .put("free_drive", googleFreeDrive != null ? googleFreeDrive : JSONObject.NULL)
                            .put("every_country", googleEveryCountry != null ? googleEveryCountry : JSONObject.NULL)
                            .put("countries", googleCountryCount >= 0 ? googleCountryCount : JSONObject.NULL)
                            .put("listed", googleCountries != null ? googleCountries : JSONObject.NULL)
                            .put("sources", sources))
                    .put("free_drive", new JSONObject()
                            .put("locations", locations)
                            .put("without_road_data", withoutRoadData)
                            .put("roads", roads)
                            .put("roads_without_limits", roadsWithoutLimits)
                            .put("roads_without_country", roadsWithoutCountry)
                            .put("countries", countryCounts)
                            .put("last_country", lastCountry != null ? lastCountry : JSONObject.NULL)
                            .put("last_country_listed", listed != null ? listed : JSONObject.NULL))
                    // Its roads: only while the route has no limit.
                    .put("guidance", new JSONObject()
                            .put("now", guided)
                            .put("starts", guidanceStarts)
                            .put("route_has_limit", guided ? routeLimit : JSONObject.NULL)
                            .put("locations", guidedLocations)
                            .put("without_road_data", guidedWithoutRoadData)
                            .put("hidden_without_road_data", hidden)
                            .put("roads", guidedRoads)
                            .put("roads_without_limits", guidedRoadsWithoutLimits))
                    .put("sign", new JSONObject()
                            .put("free_drive_updates", freeDriveUpdates)
                            .put("free_drive_limits", freeDriveLimits)
                            .put("guidance_updates", guidanceUpdates)
                            .put("guidance_limits", guidanceLimits)
                            .put("guidance_kept", kept)
                            .put("guidance_road_updates", roadUpdates)
                            .put("guidance_road_limits", roadLimits)
                            .put("last", limitSeen ? lastLimit : JSONObject.NULL)
                            .put("units", limitSeen && lastUnits != null ? lastUnits : JSONObject.NULL)
                            .put("last_in_guidance", limitSeen ? !"free_drive".equals(lastFrom) : JSONObject.NULL)
                            .put("last_from", limitSeen ? lastFrom : JSONObject.NULL)
                            .put("last_limit_age_s", lastLimitAt != 0
                                    ? Math.max(0, (System.currentTimeMillis() - lastLimitAt) / 1000) : JSONObject.NULL))
                    .put("fixed_cameras", new JSONObject()
                            .put("changes", cameraChanges)
                            .put("added", camerasAdded)
                            .put("removed", camerasRemoved));
        }
    }

    /**
     * For the problem report (main process): the car maker's settings for Maps as Maps cached them. Maps' own preferences
     * object, already loaded by Maps in this process; read-only. Absent fields are 0 (Maps decides).
     */
    static JSONObject oemSettings(Context context) throws JSONException {
        String value;
        try {
            value = context.getSharedPreferences(MAPS_PREFERENCES, Context.MODE_PRIVATE).getString(OEM_SETTINGS_KEY, null);
        } catch (RuntimeException error) {
            return new JSONObject().put("cached", JSONObject.NULL).put("error", error.getClass().getSimpleName());
        }
        JSONObject json = new JSONObject().put("cached", value != null);
        if (value == null) return json;
        int[] fields;
        try {
            fields = uiSettings(Base64.decode(value, Base64.DEFAULT));
        } catch (IllegalArgumentException error) {
            fields = null;
        }
        if (fields == null) return json.put("error", "unreadable");
        return json.put("speed_limit_sign", fields[0]).put("cameras_on_screen", fields[1]).put("camera_sounds", fields[2]);
    }

    /**
     * ApplicationUiSettings' speed limit sign, cameras on screen and camera sounds in MapsSettings' bytes (0 when absent),
     * or null when the bytes are not a message. Plain Java, so it can be checked off the device.
     */
    static int[] uiSettings(byte[] mapsSettings) {
        if (mapsSettings == null) return null;
        int[] ui = {0, 0, 0};
        Reader settings = new Reader(mapsSettings, 0, mapsSettings.length);
        while (settings.more()) {
            long key = settings.varint();
            int field = (int) (key >>> 3), wire = (int) (key & 7);
            if (field == UI_SETTINGS && wire == 2) {
                // A message field met twice merges; the last value of each scalar wins.
                Reader fields = settings.message();
                if (fields == null) return null;
                while (fields.more()) {
                    long uiKey = fields.varint();
                    int uiField = (int) (uiKey >>> 3), uiWire = (int) (uiKey & 7);
                    int slot = uiField == SIGN ? 0 : uiField == CAMERAS ? 1 : uiField == CAMERA_SOUNDS ? 2 : -1;
                    if (slot >= 0 && uiWire == 0) {
                        long value = fields.varint();
                        ui[slot] = value >= Integer.MIN_VALUE && value <= Integer.MAX_VALUE ? (int) value : -1;
                    } else {
                        fields.skip(uiWire);
                    }
                }
                if (fields.failed) return null;
            } else {
                settings.skip(wire);
            }
        }
        return settings.failed ? null : ui;
    }

    /** A protobuf reader over bytes[start, end): once [failed] (cut short, a group, a bad length) it reads nothing more. */
    private static final class Reader {
        private final byte[] bytes;
        private final int end;
        private int position;
        boolean failed;

        Reader(byte[] bytes, int start, int end) {
            this.bytes = bytes;
            this.position = start;
            this.end = end;
        }

        boolean more() {
            return !failed && position < end;
        }

        long varint() {
            long value = 0;
            for (int shift = 0; shift < 70 && !failed; shift += 7) {
                if (position >= end) break;
                int b = bytes[position++] & 0xff;
                value |= (long) (b & 0x7f) << shift;
                if ((b & 0x80) == 0) return value;
            }
            failed = true;
            return 0;
        }

        /** The length-delimited value at the position as its own reader (this one moves past it), null when it does not fit. */
        Reader message() {
            long length = varint();
            if (failed || length < 0 || length > end - position) {
                failed = true;
                return null;
            }
            Reader inner = new Reader(bytes, position, position + (int) length);
            position += (int) length;
            return inner;
        }

        void skip(int wire) {
            switch (wire) {
                case 0:
                    varint();
                    return;
                case 1:
                    advance(8);
                    return;
                case 2:
                    message();
                    return;
                case 5:
                    advance(4);
                    return;
                default:
                    failed = true;
            }
        }

        private void advance(int count) {
            if (end - position < count) failed = true;
            else position += count;
        }
    }
}
