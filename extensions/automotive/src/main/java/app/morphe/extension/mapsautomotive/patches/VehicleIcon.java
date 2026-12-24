package app.morphe.extension.mapsautomotive.patches;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;

import app.morphe.extension.shared.Utils;

/**
 * Google's 3D car, SUV or truck on the map instead of the arrow (patch "Vehicle icon", switch "vehicle_icon"), chosen in
 * the "Vehicle icon" row in Maps' Settings. The arrow is the default.
 * <p>
 * Maps for Android Automotive has the code that shows such an icon, but no screen to choose one, and Google's switch for
 * it is off. The class that shows it ({@link Controller}, which the patch adds) reads the icon's name from Maps' own
 * store, downloads the model from Google's public list and gives it to the map. When that fails, or the map's renderer
 * takes no such model, Maps keeps the arrow.
 * <p>
 * The owner's choice is kept here and copied into Maps' store before Maps reads it. While the arrow is chosen and no icon
 * was used since Maps started, Google's switch keeps its value and Maps runs as without the patch. After a change back to
 * the arrow the switch stays on until Maps restarts, so that Maps itself takes the icon off the map.
 */
@SuppressWarnings("unused")
public final class VehicleIcon {
    private static final String TAG = "MorpheVehicleIcon";
    private static final String PREFERENCES = "morphe_vehicle_icon", KEY_ICON = "icon";
    /** The names in Google's list of models; an empty name is Maps' arrow. */
    private static final String ARROW = "", CAR = "car", SUV = "SUV", TRUCK = "truck";
    private static final String[] CHOICES = {ARROW, CAR, SUV, TRUCK};

    /** Maps' class that shows the icon. The patch makes it implement this. */
    public interface Controller {
        /** The icon's name in Maps' store, empty for the arrow. */
        String morpheIcon();

        /** Puts a name in Maps' store. */
        void morpheSetIcon(String name);

        /** Maps reads its store and shows the icon or the arrow. Main thread. */
        void morpheShowIcon();

        /** What the map shows now, a constant of Maps' enum of position markers. */
        Object morpheMarker();
    }

    /** The controllers of the maps that run now. */
    private static final Set<Controller> running = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    /** The owner's choice, null before it is read. */
    private static volatile String chosen;
    /** Google's own switch at Maps' last read, null before it. */
    private static volatile Boolean mapsFlag;
    /** Whether Maps was let to show an icon in this process. */
    private static volatile boolean used;

    private VehicleIcon() {
    }

    /** Injection point: Google's switch for the vehicle icon, [maps] is its value. */
    public static boolean flag(boolean maps) {
        mapsFlag = maps;
        try {
            if (maps || !SafeMode.on(SafeMode.VEHICLE_ICON)) return maps;
            if (!chosen(Utils.getContext()).isEmpty()) used = true;
            return used;
        } catch (Throwable error) {
            ReportLog.w(TAG, "choice not read, Google's switch is kept", error);
            return maps;
        }
    }

    /** Injection point: Maps is about to read its store and show the icon, when a map starts or on {@link #refresh}. */
    public static void started(Controller controller) {
        try {
            running.add(controller);
            Context context = Utils.getContext();
            // Without a choice Maps' store stays as Maps has it. Switched off, the arrow comes back.
            if (!preferences(context).contains(KEY_ICON)) return;
            String wanted = SafeMode.on(SafeMode.VEHICLE_ICON) ? chosen(context) : ARROW;
            if (wanted.equals(controller.morpheIcon())) return;
            controller.morpheSetIcon(wanted);
            // One form of Maps' store takes an icon for driving only.
            String stored = controller.morpheIcon();
            ReportLog.i(TAG, "Maps' icon set to " + name(wanted) + (wanted.equals(stored) ? "" : ", but Maps keeps " + name(stored)));
        } catch (Throwable error) {
            ReportLog.w(TAG, "Maps' icon not set", error);
        }
    }

    /** Injection point: a map stops. */
    public static void stopped(Controller controller) {
        running.remove(controller);
    }

    private static String chosen(Context context) {
        String icon = chosen;
        if (icon == null) {
            String saved = preferences(context).getString(KEY_ICON, ARROW);
            icon = ARROW;
            for (String choice : CHOICES) if (choice.equals(saved)) icon = choice;
            chosen = icon;
        }
        return icon;
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }

    private static List<Controller> controllers() {
        synchronized (running) {
            return new ArrayList<>(running);
        }
    }

    // Main thread. Every map that runs; one that fails does not stop the others.
    private static void refresh() {
        List<Controller> maps = controllers();
        int done = 0;
        for (Controller controller : maps) {
            try {
                controller.morpheShowIcon();
                done++;
            } catch (Throwable error) {
                ReportLog.w(TAG, "a map was not refreshed", error);
            }
        }
        ReportLog.i(TAG, "maps refreshed, " + done + " of " + maps.size());
    }

    // ---- Settings row ----

    /** Injection point: the row title. */
    public static String getSettingsTitle(Context context) {
        return UiDensityPatch.isThai(context) ? "ไอคอนรถ" : "Vehicle icon";
    }

    /** Injection point: the row subtitle, the current choice. */
    public static String getSettingsSummary(Context context) {
        boolean thai = UiDensityPatch.isThai(context);
        if (!SafeMode.on(context, SafeMode.VEHICLE_ICON)) {
            return (thai ? "ลูกศรชั่วคราว (เปิดคืนใน " : "Arrow for now (back on in ") + ReportPatch.reportPlace(context, thai) + ")";
        }
        return label(chosen(context), thai);
    }

    private static String label(String icon, boolean thai) {
        switch (icon) {
            case CAR: return thai ? "รถเก๋ง" : "Car";
            case SUV: return "SUV";
            case TRUCK: return thai ? "รถกระบะ" : "Truck";
            default: return thai ? "ลูกศร" : "Arrow";
        }
    }

    /** Injection point: the row's click action. */
    public static Runnable getSettingsAction(Context context, View container) {
        // Built right after the subtitle: the text the row shows, by which the row is found to change it in place.
        String[] subtitle = {getSettingsSummary(context)};
        return () -> showChooser(context, container, subtitle);
    }

    private static void showChooser(Context context, View container, String[] subtitle) {
        Activity activity = UiDensityPatch.findActivity(context);
        if (activity == null && container != null) activity = UiDensityPatch.findActivity(container.getContext());
        if (activity == null || activity.isFinishing()) {
            ReportLog.w(TAG, "No activity for the vehicle icon chooser: " + context);
            return;
        }
        Activity host = activity;
        boolean thai = UiDensityPatch.isThai(host);
        String[] labels = new String[CHOICES.length];
        int current = 0;
        for (int i = 0; i < CHOICES.length; i++) {
            labels[i] = label(CHOICES[i], thai);
            if (CHOICES[i].equals(chosen(host))) current = i;
        }
        int selected = current;
        new M3.Builder(host)
                .setTitle(getSettingsTitle(host))
                .setMessage(thai ? "Maps โหลดไอคอนจาก Google ระหว่างโหลด หรือถ้าแสดงไม่ได้ จะเห็นลูกศรเดิม"
                        : "Maps downloads the icon from Google. Until it is there, or if it can't be shown, you see the arrow.")
                .setSingleChoiceItems(labels, selected, (dialog, which) -> {
                    dialog.dismiss();
                    if (which != selected) choose(host, CHOICES[which], container, subtitle);
                })
                .setNegativeButton(thai ? "ยกเลิก" : "Cancel", null)
                .show();
    }

    private static void choose(Activity activity, String icon, View container, String[] subtitle) {
        boolean saved = preferences(activity).edit().putString(KEY_ICON, icon).commit();
        chosen = icon;
        ReportLog.i(TAG, "vehicle icon set to " + name(icon) + " (saved " + saved + ")");
        if (SafeMode.on(SafeMode.VEHICLE_ICON)) refresh();
        // Maps keeps its Settings screen, so the row's subtitle is changed in place.
        String now = getSettingsSummary(activity);
        View title = PositionArrow.findText(container != null ? container : activity.getWindow().getDecorView(), getSettingsTitle(activity));
        TextView row = subtitleBeside(title, subtitle[0]);
        if (row != null) {
            row.setText(now);
            subtitle[0] = now;
        }
        ReportBuilder.saveSnapshot(activity.getApplicationContext(), true);
    }

    // The subtitle in the row of [title]: "Car" or "Arrow" alone could be another row's text.
    private static TextView subtitleBeside(View title, String text) {
        for (Object parent = title != null ? title.getParent() : null; parent instanceof View; parent = ((View) parent).getParent()) {
            TextView found = PositionArrow.findText((View) parent, text);
            if (found != null) return found;
        }
        return null;
    }

    private static String name(String icon) {
        return icon.isEmpty() ? "arrow" : icon;
    }

    /** For the problem report (main process): the choice, Google's switch, and per running map Maps' stored icon and marker. */
    static JSONObject report(Context context) throws JSONException {
        JSONObject json = new JSONObject()
                .put("chosen", name(chosen(context)))
                .put("maps_flag", mapsFlag != null ? mapsFlag : JSONObject.NULL)
                .put("used", used);
        JSONArray maps = new JSONArray();
        for (Controller controller : controllers()) {
            JSONObject map = new JSONObject();
            try {
                map.put("stored", name(controller.morpheIcon())).put("marker", String.valueOf(controller.morpheMarker()));
            } catch (Throwable error) {
                map.put("error", error.toString());
            }
            maps.put(map);
        }
        return json.put("maps", maps);
    }
}
