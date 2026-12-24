package app.morphe.extension.mapsautomotive.patches;

import android.content.Context;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

import app.morphe.extension.shared.Utils;

/**
 * Google's 3D models for {@link VehicleIcon}, kept on the head unit: the car, the SUV and the truck, and Google's list
 * that says how they are shown. The list's size, direction and light do not fit this Maps, so Maps gets it with ours
 * ({@link #forMaps}).
 * <p>
 * Maps' own download takes the list its server names at that moment and the model anew for every map, and says nothing
 * when that fails. Here the files come once from the same public address, after the owner chose an icon. Maps gets them
 * from the head unit whenever it wants to download them ({@link #give}), so it needs no internet for the icon later and
 * never sees a list with models that this head unit's map cannot draw.
 */
final class VehicleModels {
    private static final String TAG = "MorpheVehicleIcon";
    private static final String ADDRESS = "https://ssl.gstatic.com/maps/chevrons/", LIST_ADDRESS = "manifests/models0.json";
    private static final String DIRECTORY = "morphe_vehicle_icon", LIST = "models.json";
    /** Maps' folder for the model in use and its name of list 1, the version the patch writes in Maps' store. */
    private static final String MAPS_DIRECTORY = "customchevron", MAPS_LIST = "manifest_1.json";
    /** Maps' names of the files it downloads: the list, and the model with or without "temp_". */
    private static final String MAPS_NEW_LIST = "temp_manifest_", MAPS_MODEL = "model.fbx";
    /** A model in the older format, the only one that Maps' older renderer reads. */
    private static final Pattern MODEL = Pattern.compile("(?:[A-Za-z0-9_-]+/)*[A-Za-z0-9_-]+\\.fbx");
    /**
     * The model's longest side in dp, before Maps' own factor of 0.4 to 1 for the zoom and the tilt; 60 is the size of
     * Maps' own marker. Google's list says 1, which this Maps draws about one pixel long.
     */
    static final int SIZE_DP = 60;
    /**
     * Stands the models on their wheels with the front in the driving direction. Maps takes the points as the files hold
     * them, front +X and top +Z (seen on the Dolphin with 0.3.0-dev.8); "Z_UP" makes the top Maps' own Y first.
     */
    static final String BASIS = "Z_UP", DIRECTION = "rotX 90 rotY -90 rotZ 0";
    private static final byte[] MODEL_START = "Kaydara FBX Binary".getBytes(StandardCharsets.US_ASCII);
    private static final int CONNECT_TIMEOUT_MS = 15_000, READ_TIMEOUT_MS = 20_000, MAX_BYTES = 4 * 1024 * 1024;
    /** After a failure without an answer from Google, as before the car's internet is up. The last one repeats. */
    private static final long[] RETRY_SECONDS = {15, 60, 300, 900};

    /** The files as Google names them in the list ("fbx/car.fbx") and where they are kept; null until all are there. */
    private static volatile Map<String, File> models;
    /** The list as Maps gets it, there before {@link #models}. */
    private static volatile byte[] mapsList;
    // Guarded by the class.
    private static ScheduledExecutorService worker;
    private static Future<?> next;
    // For the report.
    private static volatile int tries, listsGiven, modelsGiven;
    private static volatile String error, lastGiven;
    private static volatile boolean unusable;

    private VehicleModels() {
    }

    /** Google answered, but not with a file that can be used: asking again does not help. */
    private static final class Unusable extends Exception {
        Unusable(String message) {
            super(message);
        }
    }

    /** Whether all files are on the head unit. It stays so while Maps runs. */
    static boolean ready() {
        return models != null;
    }

    /** Whether Google answered with files that can't be used. The next map start or choice asks again. */
    static boolean unusable() {
        return unusable;
    }

    static int modelsGiven() {
        return modelsGiven;
    }

    /** Checks the kept files and downloads what is missing, in the background; {@link VehicleIcon#modelsReady} follows. */
    static void prepare(Context context) {
        // Before the lock, which a copy for Maps may hold: this runs on the main thread.
        if (ready()) return;
        synchronized (VehicleModels.class) {
            if (worker == null) {
                worker = Executors.newSingleThreadScheduledExecutor(runnable -> {
                    Thread thread = new Thread(runnable, TAG);
                    thread.setDaemon(true);
                    return thread;
                });
            }
            later(context, 0);
        }
    }

    private static synchronized void later(Context context, long seconds) {
        if (next != null) next.cancel(false);
        next = worker.schedule(() -> attempt(context), seconds, TimeUnit.SECONDS);
    }

    private static void attempt(Context context) {
        if (ready() || !VehicleIcon.wanted(context)) return;
        int now = ++tries;
        unusable = false;
        try {
            Map<String, File> kept = keep(new File(context.getFilesDir(), DIRECTORY));
            // An older list of Maps' own must not be read before ours is there.
            File maps = mapsListFile(context);
            byte[] ours = mapsList;
            if (!maps.isFile() || !Arrays.equals(read(maps), ours)) write(maps, ours, true);
            error = null;
            models = kept;
            ReportLog.i(TAG, "models on the head unit: " + kept.keySet() + " (try " + now + ")");
            Utils.runOnMainThread(VehicleIcon::modelsReady);
        } catch (Unusable problem) {
            error = problem.getMessage();
            unusable = true;
            ReportLog.w(TAG, "models can't be used: " + error);
        } catch (IOException | RuntimeException problem) {
            error = problem.toString();
            long wait = RETRY_SECONDS[Math.min(now, RETRY_SECONDS.length) - 1];
            ReportLog.w(TAG, "models not there (try " + now + ", again in " + wait + " s): " + error);
            later(context, wait);
        }
    }

    private static File mapsListFile(Context context) {
        return new File(context.getDir(MAPS_DIRECTORY, Context.MODE_PRIVATE), MAPS_LIST);
    }

    /** The files in [directory], those that are missing or damaged downloaded first. */
    private static Map<String, File> keep(File directory) throws IOException, Unusable {
        if (!directory.isDirectory() && !directory.mkdirs()) throw new IOException("no folder " + directory.getName());
        File kept = new File(directory, LIST);
        String[] names = null;
        if (kept.isFile()) {
            try {
                names = modelsIn(read(kept));
            } catch (Unusable damaged) {
                ReportLog.w(TAG, "the kept list is damaged: " + damaged.getMessage());
            }
        }
        if (names == null) {
            byte[] body = download(LIST_ADDRESS);
            names = modelsIn(body);
            write(kept, body, true);
        }
        Map<String, File> files = new LinkedHashMap<>();
        for (int i = 0; i < names.length; i++) {
            String name = names[i];
            File file = new File(directory, VehicleIcon.MODELS[i] + ".fbx");
            if (!file.isFile() || !isModel(read(file))) {
                byte[] body = download(name);
                if (!isModel(body)) throw new Unusable(name + " is no FBX model (" + body.length + " bytes)");
                write(file, body, true);
            }
            files.put(name, file);
        }
        mapsList = forMaps(read(kept));
        return Collections.unmodifiableMap(files);
    }

    /** The files of the car, the SUV and the truck in Google's list. */
    static String[] modelsIn(byte[] body) throws Unusable {
        String[] names = new String[VehicleIcon.MODELS.length];
        try {
            JSONArray entries = new JSONObject(new String(body, StandardCharsets.UTF_8)).getJSONArray("models");
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                int model = Arrays.asList(VehicleIcon.MODELS).indexOf(entry.optString("name"));
                if (model < 0) continue;
                String file = entry.optString("filename");
                // Maps' older renderer takes neither the newer format nor an archive.
                if (!MODEL.matcher(file).matches() || !entry.optString("archiveFilename").isEmpty()) {
                    throw new Unusable("the list has " + VehicleIcon.MODELS[model] + " as \"" + file + "\"");
                }
                names[model] = file;
            }
        } catch (JSONException problem) {
            throw new Unusable("the list can't be read: " + problem.getMessage());
        }
        for (int i = 0; i < names.length; i++) if (names[i] == null) throw new Unusable("the list has no " + VehicleIcon.MODELS[i]);
        return names;
    }

    /**
     * Google's list with our size and direction for the three models. Without lights in the list Maps uses its own: as
     * strong, and both shine from above, so that the roof is the brightest part.
     */
    static byte[] forMaps(byte[] body) throws Unusable {
        try {
            JSONObject whole = new JSONObject(new String(body, StandardCharsets.UTF_8));
            JSONArray entries = whole.getJSONArray("models");
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                if (!Arrays.asList(VehicleIcon.MODELS).contains(entry.optString("name"))) continue;
                entry.put("scale", String.valueOf(SIZE_DP)).put("modelBasis", BASIS).put("transform", DIRECTION);
                entry.remove("lights");
            }
            return whole.toString().getBytes(StandardCharsets.UTF_8);
        } catch (JSONException problem) {
            throw new Unusable("the list can't be changed: " + problem.getMessage());
        }
    }

    static boolean isModel(byte[] body) {
        return body.length > 1024 && Arrays.equals(Arrays.copyOf(body, MODEL_START.length), MODEL_START);
    }

    private static byte[] download(String name) throws IOException, Unusable {
        HttpURLConnection connection = (HttpURLConnection) new URL(ADDRESS + name).openConnection();
        try {
            // A Wi-Fi sign-in page or another host must not answer for Google.
            connection.setInstanceFollowRedirects(false);
            connection.setUseCaches(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            // Without compression the length tells whether the file is whole.
            connection.setRequestProperty("Accept-Encoding", "identity");
            int status = connection.getResponseCode();
            if (status >= 400 && status < 500 && status != 408 && status != 429) throw new Unusable("HTTP " + status + " for " + name);
            if (status != 200) throw new IOException("HTTP " + status + " for " + name);
            byte[] body;
            try (InputStream in = connection.getInputStream()) {
                body = UpdateCheck.readAll(in, MAX_BYTES);
            }
            if (body == null) throw new Unusable(name + " is over " + MAX_BYTES + " bytes");
            long length = connection.getContentLengthLong();
            if (length >= 0 && body.length != length) throw new IOException("got " + body.length + " of " + length + " bytes of " + name);
            return body;
        } finally {
            connection.disconnect();
        }
    }

    private static byte[] read(File file) throws IOException {
        try (InputStream in = new FileInputStream(file)) {
            ByteArrayOutputStream out = new ByteArrayOutputStream((int) file.length());
            byte[] buffer = new byte[16 * 1024];
            for (int count; (count = in.read(buffer)) > 0; ) out.write(buffer, 0, count);
            return out.toByteArray();
        }
    }

    /** Whole or not at all; with [sync] also when the head unit loses power. */
    private static void write(File file, byte[] body, boolean sync) throws IOException {
        File part = new File(file.getPath() + ".part");
        try (FileOutputStream out = new FileOutputStream(part)) {
            out.write(body);
            if (sync) out.getFD().sync();
        }
        Files.move(part.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE);
    }

    /**
     * Maps wants to download [url] to [name] in [directory]. True when the file is there now, from the head unit; false when
     * it is none of ours. A failed copy is thrown: Maps then keeps the arrow, as after a failed download.
     */
    static synchronized boolean give(String url, String name, File directory) {
        Map<String, File> kept = models;
        if (kept == null) return false;
        File file = null;
        boolean model = name.endsWith(MAPS_MODEL), newList = name.startsWith(MAPS_NEW_LIST);
        if (model) for (Map.Entry<String, File> entry : kept.entrySet()) if (url.endsWith(entry.getKey())) file = entry.getValue();
        if (file == null && !newList) return false;
        String given = newList ? "the list" : file.getName();
        try {
            // Maps asks for these again at every start of a map.
            write(new File(directory, name), newList ? mapsList : read(file), false);
        } catch (IOException problem) {
            error = given + " not given to Maps: " + problem;
            ReportLog.w(TAG, error);
            throw new UncheckedIOException(problem);
        }
        error = null;
        if (model) modelsGiven++;
        else listsGiven++;
        lastGiven = given;
        ReportLog.i(TAG, "Maps got " + given);
        return true;
    }

    /** The size and direction of [icon] in the list that Maps has now, or why there is none. */
    private static Object inMapsList(Context context, String icon) {
        try {
            JSONArray entries = new JSONObject(new String(read(mapsListFile(context)), StandardCharsets.UTF_8)).getJSONArray("models");
            for (int i = 0; i < entries.length(); i++) {
                JSONObject entry = entries.getJSONObject(i);
                if (!icon.equals(entry.optString("name"))) continue;
                return new JSONObject().put("scale", entry.opt("scale")).put("transform", entry.opt("transform"))
                        .put("lights", entry.has("lights")).put("basis", entry.opt("modelBasis"));
            }
            return "not in the list";
        } catch (IOException | JSONException problem) {
            return "no list: " + problem.getClass().getSimpleName();
        }
    }

    /** [icon] is the chosen model's name in the list, empty for the arrow. */
    static JSONObject report(Context context, String icon) throws JSONException {
        JSONObject files = new JSONObject();
        File[] kept = new File(context.getFilesDir(), DIRECTORY).listFiles();
        if (kept != null) for (File file : kept) files.put(file.getName(), file.length());
        return new JSONObject()
                .put("ready", ready())
                .put("tries", tries)
                .put("error", error != null ? error : JSONObject.NULL)
                .put("file_bytes", files)
                .put("in_maps_list", icon.isEmpty() ? JSONObject.NULL : inMapsList(context, icon))
                .put("lists_given", listsGiven)
                .put("models_given", modelsGiven)
                .put("last_given", lastGiven != null ? lastGiven : JSONObject.NULL);
    }
}
