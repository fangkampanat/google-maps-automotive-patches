package app.morphe.extension.mapsautomotive.patches;

import android.app.Activity;
import android.content.Context;
import android.content.SharedPreferences;
import android.view.View;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import app.morphe.extension.shared.Utils;

/**
 * Google's 3D car, SUV or truck on the map instead of the arrow (patch "Vehicle icon", switch "vehicle_icon"), chosen in
 * the "Vehicle icon" row in Maps' Settings. The arrow is the default.
 * <p>
 * Maps for Android Automotive has the code that shows such an icon, but no screen to choose one, and Google's switch for
 * it is off. The class that shows it ({@link Controller}, which the patch adds) reads the icon's name from Maps' own
 * store, looks it up in Google's list of models, loads the model and gives it to the map. The list and the models come from
 * the head unit ({@link VehicleModels}, which downloads them once). When a step fails, Maps keeps the arrow without a word,
 * so the steps are noted here for the problem report.
 * <p>
 * The owner's choice is kept here and copied into Maps' store before Maps reads it. While the arrow is chosen and no icon
 * was used since Maps started, Google's switch keeps its value and Maps runs as without the patch. With an icon chosen the
 * switch is off until the files are there, then on. After a change back to the arrow it stays on until Maps restarts, so
 * that Maps itself takes the icon off the map.
 */
@SuppressWarnings("unused")
public final class VehicleIcon {
    private static final String TAG = "MorpheVehicleIcon";
    private static final String PREFERENCES = "morphe_vehicle_icon", KEY_ICON = "icon";
    /** The names in Google's list of models; an empty name is Maps' arrow. */
    private static final String ARROW = "", CAR = "car", SUV = "SUV", TRUCK = "truck";
    /** In Maps' name of the marker while it shows a model. */
    private static final String MODEL_MARKER = "CUSTOM_3D_CHEVRON";
    private static final String[] CHOICES = {ARROW, CAR, SUV, TRUCK};
    static final String[] MODELS = {CAR, SUV, TRUCK};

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
    /** Why Maps gave up since the last start of a map: loading the list or the model, and making the model from the file. */
    private static volatile String loadError, readError;
    /** Whether Maps made the last model, null before the first one since the last choice. */
    private static volatile Boolean lastRead;
    private static final AtomicInteger modelsRead = new AtomicInteger(), noModels = new AtomicInteger();
    /** Maps may have no model because its map is not ready yet, so the maps start again after these times, then no more. */
    private static final long[] RETRY_MS = {5_000, 15_000, 60_000};

    private VehicleIcon() {
    }

    /** Injection point: Google's switch for the vehicle icon, [maps] is its value. */
    public static boolean flag(boolean maps) {
        mapsFlag = maps;
        try {
            if (!SafeMode.on(SafeMode.VEHICLE_ICON)) return maps;
            if (!chosen(Utils.getContext()).isEmpty()) {
                // Maps would load a list of its own and keep it until it restarts.
                if (!VehicleModels.ready()) return false;
                used = true;
            }
            return maps || used;
        } catch (Throwable error) {
            ReportLog.w(TAG, "choice not read, Google's switch is kept", error);
            return maps;
        }
    }

    /** Injection point: Maps is about to read its store and show the icon, when a map starts or on {@link #refresh}. */
    public static void started(Controller controller) {
        try {
            running.add(controller);
            loadError = readError = null;
            Context context = Utils.getContext();
            if (wanted(context)) VehicleModels.prepare(context);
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

    /** Injection point: Maps wants to download [url] to [name] in [directory]. True: the file is there, no download. */
    public static boolean file(String url, String name, File directory) {
        return wanted(Utils.getContext()) && VehicleModels.give(url, name, directory);
    }

    /** Injection point: Maps could not load the list or the model. */
    public static void loadFailed(Throwable error) {
        if (error instanceof CancellationException) return;
        loadError = String.valueOf(error);
        ReportLog.w(TAG, "Maps did not load the icon: " + loadError);
    }

    /** Injection point: Maps could not make the model from its file, or not put it on the map. */
    public static void readFailed(Throwable error) {
        if (error instanceof CancellationException || error instanceof NoModel) return;
        readError = String.valueOf(error);
        ReportLog.w(TAG, "Maps could not show the model", error);
    }

    /**
     * Injection point: Maps made [model] from the file, or [none] when it could not. Maps takes [none] for a model: it
     * changes the marker and loads the file again at once, without end. Thrown here, it is a failed load: the arrow stays.
     */
    public static void read(Object model, Object none) {
        boolean made = model != none;
        lastRead = made;
        if (made) {
            readError = null;
            modelsRead.incrementAndGet();
            ReportLog.i(TAG, "Maps read the model");
            return;
        }
        if (!wanted(Utils.getContext())) return;
        int times = noModels.incrementAndGet();
        ReportLog.w(TAG, "Maps has no model to show (" + times + ")");
        if (times <= RETRY_MS.length) Utils.runOnMainThreadDelayed(VehicleIcon::modelsReady, RETRY_MS[times - 1]);
        throw new NoModel();
    }

    private static final class NoModel extends IllegalStateException {
        NoModel() {
            super("no model to show");
        }
    }

    /** Whether an icon is chosen and the patch is on. */
    static boolean wanted(Context context) {
        return SafeMode.on(SafeMode.VEHICLE_ICON) && !chosen(context).isEmpty();
    }

    /** The files are there, or it is time to try again: the running maps start again. Main thread. */
    static void modelsReady() {
        if (wanted(Utils.getContext())) refresh();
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
                .setMessage(thai ? "ไอคอนโหลดจาก Google ครั้งเดียว (ราว 0.4 MB) ระหว่างโหลด หรือถ้าแสดงไม่ได้ จะเห็นลูกศรเดิม"
                        : "The icons are downloaded from Google once (about 0.4 MB). Until then, or if one can't be shown, you see the arrow.")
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
        lastRead = null;
        noModels.set(0);
        ReportLog.i(TAG, "vehicle icon set to " + name(icon) + " (saved " + saved + ")");
        // Without the files the maps start again when they are there.
        if (wanted(activity) && !VehicleModels.ready()) VehicleModels.prepare(activity.getApplicationContext());
        else if (SafeMode.on(SafeMode.VEHICLE_ICON)) refresh();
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

    /**
     * For the problem report (main process): the choice, Google's switch, how far the icon got, the files, and per running
     * map Maps' stored icon and marker.
     */
    static JSONObject report(Context context) throws JSONException {
        JSONArray maps = new JSONArray();
        boolean shown = false;
        for (Controller controller : controllers()) {
            JSONObject map = new JSONObject();
            try {
                String marker = String.valueOf(controller.morpheMarker());
                shown |= marker.contains(MODEL_MARKER);
                map.put("stored", name(controller.morpheIcon())).put("marker", marker);
            } catch (Throwable error) {
                map.put("error", error.toString());
            }
            maps.put(map);
        }
        return new JSONObject()
                .put("chosen", name(chosen(context)))
                .put("maps_flag", mapsFlag != null ? mapsFlag : JSONObject.NULL)
                .put("used", used)
                .put("step", step(context, maps.length() > 0, shown))
                .put("load_error", loadError != null ? loadError : JSONObject.NULL)
                .put("read_error", readError != null ? readError : JSONObject.NULL)
                .put("models_read", modelsRead.get())
                .put("no_models", noModels.get())
                .put("models", VehicleModels.report(context, chosen(context)))
                .put("maps", maps);
    }

    /** The first step that is not done, or that the model is on the map. */
    private static String step(Context context, boolean map, boolean shown) {
        if (!wanted(context)) return "arrow";
        if (!VehicleModels.ready()) return VehicleModels.unusable() ? "the files can't be used" : "waiting for the files";
        if (!map) return "no map runs";
        // The marker changes only after Maps has the model.
        if (shown) return "model on the map";
        if (loadError != null) return "Maps did not load the files";
        if (VehicleModels.modelsGiven() == 0) return "Maps did not ask for the model";
        if (readError != null || Boolean.FALSE.equals(lastRead)) return "Maps could not read the model";
        return lastRead == null ? "Maps did not read the model" : "Maps has the model, arrow on the map";
    }
}
