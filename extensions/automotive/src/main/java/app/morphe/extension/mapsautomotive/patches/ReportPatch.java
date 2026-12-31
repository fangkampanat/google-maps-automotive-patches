package app.morphe.extension.mapsautomotive.patches;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.StyleSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.UnsupportedEncodingException;
import java.lang.ref.WeakReference;
import java.net.URLEncoder;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import app.morphe.extension.BuildConfig;
import app.morphe.extension.shared.Utils;

/**
 * The problem report: the report screen ({@link ReportActivity}, "Report" and the app's name in the
 * launcher) and its row in Maps' Settings, after BYD battery. The user builds a report of the app's own state and logs
 * ({@link ReportBuilder}), sees all of it, and only Send queues it for the developer's server
 * ({@link ReportUploader}). The screen lists queued and sent reports with their IDs and deletes them,
 * and holds the feature switches and safe mode ({@link SafeMode}). The server URL and app key are set
 * when the bundle is built; a build without them has no send button.
 * <p>
 * After a crash, a notification leads to the screen and the next start shows a toast once; the row
 * says so until a report with the crash is queued. No dialog opens over the map, because the app may
 * restart while driving. The main process also watches its main thread ({@link MainWatchdog}), keeps
 * its own logcat lines from the start ({@link StartLogcat}) and looks for native crashes in the crash
 * log ({@link NativeCrashes}).
 */
@SuppressWarnings("unused")
public final class ReportPatch {
    static final String TAG = "MorpheReport";
    static final String URL = BuildConfig.MAPS_CAR_REPORT_URL, KEY = BuildConfig.MAPS_CAR_REPORT_KEY;
    /** The public repository (Gradle property projectUrl), shown at the top of the report screen. */
    private static final String PROJECT_URL = BuildConfig.MAPS_CAR_PROJECT_URL;
    /** The launcher alias the patch adds for {@link ReportActivity}. */
    private static final String LAUNCHER_ENTRY = "app.morphe.extension.mapsautomotive.patches.ReportLauncher";
    private static final long CRASH_TOAST_DELAY_MS = 8000;
    private static final String[] REDACTION_KEYS = {"coordinates", "map_links", "url_queries", "send_to_car_extras",
            "emails", "vins", "ip_addresses", "long_ids"};
    /** The report screen's label from the manifest, read once. */
    private static volatile String reportName;
    /** The open report screen's refresh, which a status dialog over it keeps running. */
    private static Runnable screenRefresh;
    /** The open report ID dialog's refresh, which the screen hands to the uploader again when it resumes. Main thread. */
    private static Runnable statusRefresh;
    /** The screen these belong to. */
    private static WeakReference<Activity> screenHost;
    /** Switches changed on the screen and not yet applied, so a refresh keeps them. */
    private static final Map<String, Boolean> pendingSwitches = new HashMap<>();

    private ReportPatch() {
    }

    static boolean configured() {
        return URL.startsWith("https://") && !KEY.isEmpty();
    }

    /**
     * From Application.onCreate (CrashLogPatch), in the main process: the uploader, the native crash
     * check, the main thread watchdog, the start log, the network and boot line and the start notices.
     */
    static void onAppStart(Context context) {
        try {
            if (!context.getPackageName().equals(Application.getProcessName())) return;
            if (configured()) ReportUploader.start(context);
            Utils.runOnBackgroundThread(() -> {
                try {
                    NativeCrashes.check(context, true);
                } finally {
                    HudCluster.onCrashesChecked(context);
                }
            });
            Utils.runOnBackgroundThread(() -> ReportDiagnostics.logStart(context));
            SendToCarStatus.refreshAfterStart(context);
            SendToCarPush.install(context);
            UpdateCheck.start(context);
            MainWatchdog.start();
            StartLogcat.start(context);
            Utils.runOnBackgroundThread(() -> setLauncherEntry(context));
            new Handler(Looper.getMainLooper()).postDelayed(() -> showStartNotice(context), CRASH_TOAST_DELAY_MS);
        } catch (RuntimeException error) {
            ReportLog.w(TAG, "problem report not started", error);
        }
    }

    /**
     * The report's launcher entry, off in the manifest and turned on here, except on DiLink 5: its
     * launcher shows one entry per app, showed this one instead of the app (issue #3) and keeps
     * what it read at install, so the entry must be off from the install. Maps' Settings row and the
     * crash notification still open the report there. Set at each start, so a later build can change it.
     * On a background thread, so any error is caught: the entry then keeps its state.
     */
    private static void setLauncherEntry(Context context) {
        try {
            boolean on = !BydBatteryPatch.tsAdapterCar();
            PackageManager manager = context.getPackageManager();
            ComponentName entry = new ComponentName(context, LAUNCHER_ENTRY);
            int state = on ? PackageManager.COMPONENT_ENABLED_STATE_ENABLED : PackageManager.COMPONENT_ENABLED_STATE_DEFAULT;
            if (manager.getComponentEnabledSetting(entry) == state) return;
            manager.setComponentEnabledSetting(entry, state, PackageManager.DONT_KILL_APP);
            ReportLog.i(TAG, "Report launcher entry " + (on ? "on" : "off (TS car adapter, one entry per app)"));
        } catch (Throwable error) {
            ReportLog.w(TAG, "launcher entry not set", error);
        }
    }

    /**
     * Where the report screen opens from, for texts that send the user there: its launcher entry ("Report"
     * and the app's name the patch was given), or Maps' Settings row where the entry is off or its label
     * cannot be read.
     */
    static String reportPlace(Context context, AppLanguage.Language language) {
        if (!BydBatteryPatch.tsAdapterCar()) {
            String name = reportName(context);
            if (name != null) return name;
        }
        return language.text(Text.REPORT_SETTINGS_REPORT_A_PROBLEM);
    }

    /** The report screen's label in the manifest, the same as its launcher entry's; null when unreadable. */
    static String reportName(Context context) {
        String name = reportName;
        if (name != null) return name;
        try {
            PackageManager manager = context.getPackageManager();
            CharSequence label = manager.getActivityInfo(new ComponentName(context, ReportActivity.class), 0).loadLabel(manager);
            if (label == null || label.length() == 0) return null;
            name = label.toString();
            reportName = name;
            return name;
        } catch (Throwable error) {
            ReportLog.w(TAG, "report label unreadable", error);
            return null;
        }
    }

    // One toast per start: safe mode ended by an update, safe mode, or the last crash (once).
    private static void showStartNotice(Context context) {
        try {
            AppLanguage.Language language = UiDensityPatch.language(context);
            String text = null;
            if (SafeMode.takeClearedByUpdate(context)) {
                text = language.text(Text.REPORT_UPDATED_SAFE_MODE_ENDED_AND_THE_EXTRA);
            } else if (SafeMode.automatic()) {
                ReportStore.takeCrashToast(context);
                ReportNotice.safeMode(context);
                text = language.format(Text.REPORT_SAFE_MODE_EXTRA_FEATURES_ARE_OFF_SEE, reportPlace(context, language));
            } else if (ReportStore.takeCrashToast(context)) {
                text = language.format(Text.REPORT_THE_APP_CLOSED_UNEXPECTEDLY_LAST_TIME_OPEN, reportPlace(context, language));
            }
            if (text != null) Toast.makeText(context, text, Toast.LENGTH_LONG).show();
        } catch (Throwable error) {
            ReportLog.w(TAG, "start notice not shown", error);
        }
    }

    // Settings row. The patch adds it to Maps' Settings list, before About & help.

    /** Injection point: the row title. */
    public static String getSettingsTitle(Context context) {
        return UiDensityPatch.language(context).text(Text.REPORT_REPORT_A_PROBLEM);
    }

    /** Injection point: the row subtitle. */
    public static String getSettingsSummary(Context context) {
        AppLanguage.Language language = UiDensityPatch.language(context);
        try {
            if (ReportStore.pendingCrash(context) != null && configured()) {
                return language.text(Text.REPORT_NEW_CRASH_TAP_TO_SEND_A_REPORT);
            }
            int off = SafeMode.switchedOff();
            if (off > 0) {
                return language.format(off == 1 ? Text.REPORT_FEATURES_OFF_ONE : Text.REPORT_FEATURES_OFF_MANY, off);
            }
            if (!configured()) return language.text(Text.REPORT_SENDING_NOT_SET_UP_FEATURES_ON_OFF);
            int queued = ReportStore.queuedCount(context);
            if (queued > 0) {
                return language.format(queued == 1 ? Text.REPORT_QUEUED_ONE : Text.REPORT_QUEUED_MANY, queued);
            }
        } catch (RuntimeException error) {
            ReportLog.w(TAG, "report state unreadable", error);
        }
        return language.text(Text.REPORT_SEND_LOGS_FEATURES_ON_OFF);
    }

    /** Injection point: the row's click action, which opens the report screen. */
    public static Runnable getSettingsAction(Context context, View container) {
        return () -> ReportActivity.open(context);
    }

    /** From ReportActivity: builds the screen on it and returns its refresh. */
    static Runnable attachScreen(Activity host) {
        AppLanguage.Language language = UiDensityPatch.language(host);
        Views views = new Views(host);
        LinearLayout content = views.vertical();
        content.setPadding(0, views.px(8), 0, views.px(24));
        ScrollView root = new ScrollView(host);
        root.addView(content);
        host.setContentView(root);
        pendingSwitches.clear();
        Runnable[] refresh = new Runnable[1];
        refresh[0] = () -> {
            if (!host.isFinishing() && !host.isDestroyed()) fillScreen(host, views, content, language, refresh[0]);
        };
        screenRefresh = refresh[0];
        screenHost = new WeakReference<>(host);
        // A native crash since the last check shows as a new crash.
        Context app = host.getApplicationContext();
        Utils.runOnBackgroundThread(() -> {
            NativeCrashes.check(app, false);
            host.runOnUiThread(refresh[0]);
        });
        return refresh[0];
    }

    /** The uploader's listener while the screen shows: the report ID dialog over it, if open, then the screen. */
    static Runnable onUploadChange(Runnable screen) {
        return () -> {
            Runnable status = statusRefresh;
            if (status != null) status.run();
            if (screen != null) screen.run();
        };
    }

    /** Fills the open report screen again, if there is one in this process (its update row after a check). Main thread. */
    static void refreshScreen() {
        Runnable refresh = screenRefresh;
        if (refresh != null) refresh.run();
    }

    /** Whether a switch on the open screen differs from its stored state and waits for its restart. Main thread. */
    static boolean switchesChanged() {
        for (Map.Entry<String, Boolean> pending : pendingSwitches.entrySet()) {
            if (pending.getValue() != (!SafeMode.automatic() && SafeMode.switchOn(pending.getKey()))) return true;
        }
        return false;
    }

    /** Only for the screen that attached last: a screen opened again can attach before the old one is destroyed. */
    static void detachScreen(Activity host) {
        if (screenHost == null || screenHost.get() != host) return;
        screenHost = null;
        screenRefresh = null;
        statusRefresh = null;
        pendingSwitches.clear();
    }

    // The screen: safe mode, a new report, the queued, sent, failed and expired ones, the update and GitHub rows, then
    // the switches (the long list last).
    private static void fillScreen(Activity host, Views views, LinearLayout content, AppLanguage.Language language, Runnable refresh) {
        content.removeAllViews();
        Context app = host.getApplicationContext();
        SafeMode.refresh(app);
        if (SafeMode.automatic()) {
            TextView safeMode = views.text(17, views.accent, true);
            safeMode.setText(language.text(Text.REPORT_SAFE_MODE_EXTRA_FEATURES_ARE_OFF));
            safeMode.setPadding(views.px(24), views.px(8), views.px(24), 0);
            content.addView(safeMode);
            SimpleDateFormat local = localFormat(language);
            content.addView(views.paragraph(language.format(Text.REPORT_THE_APP_CRASHED_TWICE_WITHIN_MINUTES_SEND, local.format(new Date(SafeMode.automaticSince())))));
            content.addView(views.divider());
        }
        List<ReportStore.Entry> entries = ReportStore.entries(app);
        if (!configured()) {
            content.addView(views.paragraph(language.text(Text.REPORT_THIS_BUILD_HAS_NO_REPORT_SERVER_SO)));
        } else {
            int queued = 0;
            for (ReportStore.Entry entry : entries) if (ReportStore.QUEUED.equals(entry.state)) queued++;
            boolean full = queued >= ReportStore.MAX_QUEUED;
            boolean crash = ReportStore.pendingCrash(app) != null;
            TextView create = views.action(language.text(crash ? Text.REPORT_NEW_REPORT_WITH_CRASH : Text.REPORT_NEW_REPORT));
            create.setEnabled(!full);
            create.setAlpha(full ? 0.5f : 1f);
            create.setOnClickListener(view -> startReport(host));
            content.addView(create);
            content.addView(views.paragraph(language.text(Text.REPORT_SENDS_THE_APP_S_LOGS_TO_THE)));
            if (full) {
                content.addView(views.paragraph(language.format(Text.REPORT_REPORTS_ARE_WAITING_ALREADY_DELETE_A_WAITING, ReportStore.MAX_QUEUED)));
            }
        }
        for (ReportStore.Entry entry : entries) {
            LinearLayout row = views.horizontal();
            row.setMinimumHeight(views.px(56));
            row.setPadding(views.px(24), views.px(4), views.px(8), views.px(4));
            LinearLayout texts = views.vertical();
            TextView title = views.text(16, views.primary, ReportStore.SENT.equals(entry.state));
            title.setText(stateText(entry, language));
            TextView sub = views.text(13, views.secondary, false);
            sub.setText(entryDetails(entry, language));
            texts.addView(title);
            texts.addView(sub);
            row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            if (ReportStore.SENT.equals(entry.state) && entry.id != null) {
                // The QR code of this report's conversation page (a GitHub issue for an entry without a token), also
                // after its status dialog was closed.
                Button qr = new Button(views.themed, null, android.R.attr.buttonBarButtonStyle);
                qr.setText(language.text(Text.REPORT_QR_CODE));
                qr.setOnClickListener(view -> showReportQr(host, entry, language));
                row.addView(qr, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            }
            Button delete = new Button(views.themed, null, android.R.attr.buttonBarButtonStyle);
            delete.setText(language.text(Text.REPORT_DELETE));
            delete.setOnClickListener(view -> confirmDelete(host, entry, language, refresh));
            row.addView(delete, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            content.addView(row);
        }
        content.addView(views.divider());
        addUpdateRow(host, views, content, language);
        addGitHubRow(host, views, content, language);
        addFeatures(host, views, content, language);
    }

    // The project's link, with a button for the QR code of a new issue.
    private static void addGitHubRow(Activity host, Views views, LinearLayout content, AppLanguage.Language language) {
        LinearLayout row = views.horizontal();
        row.setMinimumHeight(views.px(56));
        row.setPadding(views.px(24), views.px(4), views.px(8), views.px(4));
        LinearLayout texts = views.vertical();
        TextView title = views.text(16, views.primary, false);
        title.setText(language.text(Text.REPORT_SOURCE_CODE_AND_ISSUES));
        TextView link = views.text(13, views.secondary, false);
        link.setText(PROJECT_URL.replaceFirst("^https://", ""));
        texts.addView(title);
        texts.addView(link);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        Button qr = new Button(views.themed, null, android.R.attr.buttonBarButtonStyle);
        qr.setText(language.text(Text.REPORT_QR_CODE));
        qr.setOnClickListener(view -> showGitHub(host, null, Utils.getPatchesReleaseVersion(), appVersion(host), language));
        row.addView(qr, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        row.setOnClickListener(view -> showGitHub(host, null, Utils.getPatchesReleaseVersion(), appVersion(host), language));
        content.addView(row);
    }

    /** Whether a newer version is released (UpdateCheck): its status, and its dialog on a tap. */
    private static void addUpdateRow(Activity host, Views views, LinearLayout content, AppLanguage.Language language) {
        LinearLayout row = views.horizontal();
        row.setMinimumHeight(views.px(56));
        row.setPadding(views.px(24), views.px(4), views.px(24), views.px(4));
        LinearLayout texts = views.vertical();
        TextView title = views.text(16, views.primary, false);
        title.setText(UpdateCheck.getSettingsTitle(host));
        TextView status = views.text(13, views.secondary, false);
        status.setText(UpdateCheck.getSettingsSummary(host));
        texts.addView(title);
        texts.addView(status);
        row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        TypedValue ripple = new TypedValue();
        if (views.themed.getTheme().resolveAttribute(android.R.attr.selectableItemBackground, ripple, true)) {
            row.setBackgroundResource(ripple.resourceId);
        }
        row.setOnClickListener(view -> UpdateCheck.show(host, null));
        content.addView(row);
    }

    /** "Patches 0.1.5 · Google Maps 26.11.300005.E", this build's: the report screen's subtitle. */
    static String versions(Context context, AppLanguage.Language language) {
        return versionLine(Utils.getPatchesReleaseVersion(), appVersion(context), language);
    }

    private static String versionLine(String patches, String maps, AppLanguage.Language language) {
        return language.format(Text.REPORT_PATCHES, patches) + " · Google Maps " + maps;
    }

    private static String appVersion(Context context) {
        try {
            String name = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).versionName;
            if (name != null && !name.isEmpty()) return name;
        } catch (Throwable error) {
            ReportLog.w(TAG, "app version unreadable", error);
        }
        return "unknown";
    }

    /**
     * Fills a field of the problem form for a new issue (its id in .github/ISSUE_TEMPLATE/problem.yml) when the
     * value is known; true if it did.
     */
    private static boolean field(StringBuilder url, String id, String value) {
        if (value == null || value.isEmpty() || "unknown".equals(value)) return false;
        try {
            url.append('&').append(id).append('=').append(URLEncoder.encode(value, "UTF-8"));
            return true;
        } catch (UnsupportedEncodingException impossible) {
            return false; // every Android has UTF-8
        }
    }

    /** The report server refuses this version's reports (ReportUploader.updateBeforeReport): update to [target] first. */
    private static void showUpdateFirst(Activity host, String target, AppLanguage.Language language) {
        new M3.Builder(host)
                .setTitle(language.text(Text.REPORT_UPDATE_FIRST))
                .setMessage(language.format(Text.REPORT_THIS_VERSION_CAN_NO_LONGER_SEND_REPORTS, target))
                .setPositiveButton(language.text(Text.REPORT_UPDATE), (dialog, which) -> UpdateCheck.show(host, null))
                .setNegativeButton(language.text(Text.COMMON_CANCEL), null)
                .show();
    }

    /** A sent report's QR code: its conversation page, or a GitHub issue for an entry without a token. */
    private static void showReportQr(Activity host, ReportStore.Entry entry, AppLanguage.Language language) {
        if (entry.deleteToken != null && configured()) showConversation(host, entry, language);
        else showGitHub(host, entry.id, entry.patchesVersion, entry.appVersion, language);
    }

    /** The report's conversation page on the report server: the report ID and its token (the delete token). */
    static String conversationUrl(String server, String id, String token, AppLanguage.Language language) {
        try {
            return server + "/c/" + URLEncoder.encode(id, "UTF-8") + "?k=" + URLEncoder.encode(token, "UTF-8")
                    + "&l=" + language.code();
        } catch (UnsupportedEncodingException impossible) {
            return null; // every Android has UTF-8
        }
    }

    /**
     * The QR code of the report's conversation page, for a phone to scan: there the reporter writes to the developer
     * and reads the replies. No notification comes, so the text says to open the page again. A browser on this device
     * gets a button too.
     */
    private static void showConversation(Activity host, ReportStore.Entry entry, AppLanguage.Language language) {
        String url = conversationUrl(URL, entry.id, entry.deleteToken, language);
        QrCode code = url == null ? null : QrCode.encode(url);
        if (code == null) {
            showGitHub(host, entry.id, entry.patchesVersion, entry.appVersion, language);
            return;
        }
        M3.Builder builder = new M3.Builder(host).setTitle(language.text(Text.REPORT_TALK_TO_THE_DEVELOPER));
        Views views = new Views(builder.getContext());
        int screen = Math.min(host.getResources().getDisplayMetrics().widthPixels, host.getResources().getDisplayMetrics().heightPixels);
        QrLayout layout = QrLayout.of(host, views, Math.min(views.px(280), screen / 2));
        LinearLayout content = layout.sideBySide ? views.horizontal() : views.vertical();
        content.setPadding(views.px(24), views.px(8), views.px(24), views.px(8));
        ImageView image = new ImageView(views.themed);
        image.setImageBitmap(qrBitmap(code, layout.qrSide));
        image.setContentDescription(language.text(Text.REPORT_QR_CODE_OF_THIS_REPORT_S_CONVERSATION));
        LinearLayout.LayoutParams imageLayout = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        imageLayout.gravity = Gravity.CENTER_HORIZONTAL;
        content.addView(image, imageLayout);
        String text = language.text(Text.REPORT_SCAN_IT_WITH_YOUR_PHONE_TO_OPEN)
                + "\n\n" + language.format(Text.REPORT_REPORT_ID, entry.id)
                + "\n" + URL.replaceFirst("^https://", "");
        TextView message = views.text(15, views.secondary, false);
        message.setLineSpacing(0, 1.2f);
        message.setText(text);
        if (layout.sideBySide) {
            message.setPadding(views.px(24), 0, 0, 0);
            content.addView(message, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        } else {
            message.setPadding(0, views.px(12), 0, 0);
            content.addView(message);
        }
        ScrollView root = new ScrollView(views.themed);
        root.addView(content);
        builder.setView(root).setPositiveButton(language.text(Text.COMMON_CLOSE_WINDOW), null);
        Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        boolean browser = hasBrowser(host, view);
        if (browser) builder.setNeutralButton(language.text(Text.COMMON_OPEN_IN_BROWSER),
                (dialog, which) -> openLink(host, view, language));
        ReportLog.i(TAG, "conversation dialog: QR version " + code.version + ", mask " + code.mask
                + (browser ? ", browser" : ", no browser") + ", " + layout.describe(views));
        layout.apply(builder.show());
    }

    /**
     * The QR code of a new GitHub issue (the report ID and versions filled in where known), for a phone to
     * scan: the head unit may have no browser, and a phone has the user's GitHub sign-in. A browser on this
     * device gets a button too. Beside the text in landscape, so the dialog stays low on a wide screen.
     * For a report, patches and maps are the versions it was made with (null in entries from older builds).
     */
    private static void showGitHub(Activity host, String reportId, String patches, String maps, AppLanguage.Language language) {
        String form = PROJECT_URL + "/issues/new?template=problem.yml";
        StringBuilder filledForm = new StringBuilder(form);
        boolean idFilled = field(filledForm, "report-id", reportId);
        boolean bundleFilled = field(filledForm, "bundle", patches);
        boolean mapsFilled = field(filledForm, "maps", maps);
        String url = filledForm.toString();
        QrCode code = QrCode.encode(url);
        if (code == null) {
            url = form; // too long for a version 10 code
            code = QrCode.encode(url);
            idFilled = bundleFilled = mapsFilled = false;
        }
        // Both, or the text does not say "versions".
        boolean versionsFilled = bundleFilled && mapsFilled;
        M3.Builder builder = new M3.Builder(host).setTitle(language.text(Text.REPORT_REPORT_ON_GITHUB));
        Views views = new Views(builder.getContext());
        int screen = Math.min(host.getResources().getDisplayMetrics().widthPixels, host.getResources().getDisplayMetrics().heightPixels);
        QrLayout layout = QrLayout.of(host, views, Math.min(views.px(280), screen / 2));
        boolean landscape = layout.sideBySide;
        LinearLayout content = landscape ? views.horizontal() : views.vertical();
        content.setPadding(views.px(24), views.px(8), views.px(24), views.px(8));
        if (code != null) {
            ImageView image = new ImageView(views.themed);
            image.setImageBitmap(qrBitmap(code, layout.qrSide));
            image.setContentDescription(language.text(Text.REPORT_QR_CODE_OF_A_NEW_ISSUE));
            LinearLayout.LayoutParams imageLayout = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            imageLayout.gravity = Gravity.CENTER_HORIZONTAL;
            content.addView(image, imageLayout);
        }
        boolean both = idFilled && versionsFilled;
        Text scan = both ? Text.REPORT_SCAN_BOTH
                : idFilled ? Text.REPORT_SCAN_ID
                : versionsFilled ? Text.REPORT_SCAN_VERSIONS
                : Text.REPORT_SCAN_NONE;
        StringBuilder text = new StringBuilder(language.text(scan));
        if (reportId == null && configured()) {
            text.append(' ').append(language.text(Text.REPORT_SEND_A_REPORT_FIRST_IF_YOU_CAN));
        }
        text.append("\n\n");
        if (reportId != null) text.append(language.format(Text.REPORT_REPORT_ID, reportId)).append('\n');
        if (reportId != null && patches == null && maps == null) {
            // An entry from a build before 0.1.5 stored no versions.
            text.append(language.text(Text.REPORT_THIS_REPORT_IS_FROM_AN_EARLIER_BUILD));
        } else {
            text.append(versionLine(patches != null ? patches : "unknown", maps != null ? maps : "unknown", language));
        }
        text.append("\n\n").append(PROJECT_URL.replaceFirst("^https://", ""));
        TextView message = views.text(15, views.secondary, false);
        message.setLineSpacing(0, 1.2f);
        message.setText(text);
        if (landscape) {
            message.setPadding(views.px(24), 0, 0, 0);
            content.addView(message, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        } else {
            message.setPadding(0, views.px(12), 0, 0);
            content.addView(message);
        }
        ScrollView root = new ScrollView(views.themed);
        root.addView(content);
        builder.setView(root).setPositiveButton(language.text(Text.COMMON_CLOSE_WINDOW), null);
        Intent view = new Intent(Intent.ACTION_VIEW, Uri.parse(url)).addCategory(Intent.CATEGORY_BROWSABLE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        boolean browser = hasBrowser(host, view);
        if (browser) builder.setNeutralButton(language.text(Text.COMMON_OPEN_IN_BROWSER),
                (dialog, which) -> openLink(host, view, language));
        ReportLog.i(TAG, "GitHub dialog: " + (code == null ? "no QR code" : "QR version " + code.version + ", mask " + code.mask)
                + ", filled:" + (idFilled ? " report-id" : "") + (bundleFilled ? " bundle" : "") + (mapsFilled ? " maps" : "")
                + (idFilled || bundleFilled || mapsFilled ? "" : " none") + (browser ? ", browser" : ", no browser")
                + ", " + layout.describe(views));
        layout.apply(builder.show());
    }

    static boolean hasBrowser(Context context, Intent view) {
        try {
            return view.resolveActivity(context.getPackageManager()) != null;
        } catch (RuntimeException error) {
            return false;
        }
    }

    /** From a dialog with a QR code of the same link. */
    static void openLink(Activity host, Intent view, AppLanguage.Language language) {
        openLink(host, view, language.text(Text.REPORT_NO_BROWSER_OPENED_IT_SCAN_THE_QR));
    }

    /** [failed]: what to say when nothing opens the link. */
    static void openLink(Activity host, Intent view, String failed) {
        try {
            host.startActivity(view);
        } catch (RuntimeException error) {
            ReportLog.w(TAG, "link not opened", error);
            Toast.makeText(host, failed, Toast.LENGTH_LONG).show();
        }
    }

    // Black on white with the four-module quiet zone, whole pixels per module and no density scaling, so it stays sharp.
    static Bitmap qrBitmap(QrCode code, int maxSide) {
        int modules = code.size + 8, scale = Math.max(1, maxSide / modules), side = modules * scale;
        int[] pixels = new int[side * side];
        Arrays.fill(pixels, Color.WHITE);
        for (int y = 0; y < code.size; y++) {
            for (int x = 0; x < code.size; x++) {
                if (!code.isDark(x, y)) continue;
                int left = (x + 4) * scale;
                for (int row = (y + 4) * scale; row < (y + 5) * scale; row++) {
                    Arrays.fill(pixels, row * side + left, row * side + left + scale, Color.BLACK);
                }
            }
        }
        Bitmap bitmap = Bitmap.createBitmap(pixels, side, side, Bitmap.Config.ARGB_8888);
        bitmap.setDensity(Bitmap.DENSITY_NONE);
        return bitmap;
    }

    /**
     * A QR dialog's width and layout, from the window's width rather than the screen's orientation: a half screen is
     * still "landscape", but Maps gives a dialog there only about 320 dp, which left the text beside the code a few
     * letters wide (before 0.1.8). The width is the window's less 16 dp a side, at most 672 dp (840 px at Maps Car's
     * 200 dpi, the dialog's width on the full screen), so a half screen gets the full-screen layout. The code sits beside
     * the text only when 280 dp of text fit next to it; else it goes above the text, no wider than the dialog's inside.
     */
    static final class QrLayout {
        final int width, qrSide;
        final boolean sideBySide;

        private QrLayout(int width, int qrSide, boolean sideBySide) {
            this.width = width;
            this.qrSide = qrSide;
            this.sideBySide = sideBySide;
        }

        /** For a code of at most [wantedQr] px. */
        static QrLayout of(Activity host, Views views, int wantedQr) {
            int window = 0;
            try {
                window = host.getWindow().getDecorView().getWidth();
            } catch (RuntimeException error) {
                ReportLog.w(TAG, "window width unreadable", error);
            }
            if (window <= 0) window = host.getResources().getDisplayMetrics().widthPixels;
            int width = Math.max(Math.min(window - views.px(32), views.px(672)), Math.min(window, views.px(280)));
            // 24 dp of padding a side, 24 dp between the code and the text, 280 dp of text.
            boolean side = width >= wantedQr + views.px(24 + 24 + 24 + 280);
            int qr = side ? wantedQr : Math.max(views.px(120), Math.min(wantedQr, width - views.px(48)));
            return new QrLayout(width, qr, side);
        }

        /** After show(): the dialog's window takes the width. */
        void apply(M3.Dialog dialog) {
            try {
                Window window = dialog.getWindow();
                if (window != null) window.setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT);
            } catch (RuntimeException error) {
                ReportLog.w(TAG, "dialog width not set", error);
            }
        }

        /** For the log: "672 dp, side by side" and the like. */
        String describe(Views views) {
            return Math.round(width / (views.px(100) / 100f)) + " dp, " + (sideBySide ? "side by side" : "code above the text");
        }
    }

    // The feature switches. They apply when the app starts again, so the screen restarts it.
    private static void addFeatures(Activity host, Views views, LinearLayout content, AppLanguage.Language language) {
        content.addView(views.divider());
        TextView heading = views.text(17, views.primary, true);
        heading.setText(language.text(Text.REPORT_EXTRA_FEATURES));
        heading.setPadding(views.px(24), views.px(8), views.px(24), 0);
        content.addView(heading);
        content.addView(views.paragraph(SafeMode.automatic()
                ? language.text(Text.REPORT_SAFE_MODE_HAS_TURNED_EVERY_FEATURE_OFF)
                : language.text(Text.REPORT_TURN_OFF_A_FEATURE_YOU_SUSPECT_THEN)));
        List<M3.Switch> switches = new ArrayList<>();
        for (String feature : SafeMode.FEATURES) {
            if (!SafeMode.included(feature)) continue;
            LinearLayout row = views.horizontal();
            row.setMinimumHeight(views.px(56));
            row.setPadding(views.px(24), views.px(4), views.px(16), views.px(4));
            LinearLayout texts = views.vertical();
            TextView title = views.text(16, views.primary, false);
            title.setText(featureName(feature, language));
            TextView sub = views.text(13, views.secondary, false);
            sub.setText(language.format(Text.REPORT_WHILE_OFF, featureOff(feature, language)));
            texts.addView(title);
            texts.addView(sub);
            row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            M3.Switch toggle = views.toggle();
            toggle.setTag(feature);
            // In safe mode every feature is off, and the switches show that; the user turns on the ones to try.
            Boolean pending = pendingSwitches.get(feature);
            toggle.setChecked(pending != null ? pending : !SafeMode.automatic() && SafeMode.switchOn(feature));
            toggle.setOnCheckedChangeListener((button, checked) -> pendingSwitches.put(feature, checked));
            row.setOnClickListener(view -> toggle.toggle());
            row.addView(toggle, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            content.addView(row);
            switches.add(toggle);
        }
        TextView allOn = views.action(language.text(Text.REPORT_SELECT_ALL_FEATURES));
        allOn.setOnClickListener(view -> {
            for (M3.Switch toggle : switches) toggle.setChecked(true);
        });
        content.addView(allOn);
        TextView restart = views.action(language.text(Text.REPORT_RESTART_THE_APP_WITH_THESE_FEATURES));
        restart.setOnClickListener(view -> {
            Map<String, Boolean> chosen = new HashMap<>();
            for (M3.Switch toggle : switches) chosen.put((String) toggle.getTag(), toggle.isChecked());
            new M3.Builder(host)
                    .setTitle(language.text(Text.REPORT_RESTART_THE_APP))
                    .setMessage(language.text(Text.REPORT_THE_APP_CLOSES_AND_OPENS_AGAIN_WITH))
                    .setPositiveButton(language.text(Text.COMMON_RESTART), (dialog, which) -> {
                        if (SafeMode.apply(host.getApplicationContext(), chosen)) {
                            pendingSwitches.clear();
                            SafeMode.restartMaps(host);
                        } else {
                            message(host, language.text(Text.REPORT_THE_SWITCHES_COULD_NOT_BE_SAVED_TRY));
                        }
                    })
                    .setNegativeButton(language.text(Text.COMMON_CANCEL), null)
                    .show();
        });
        content.addView(restart);
    }

    private static String featureName(String feature, AppLanguage.Language language) {
        switch (feature) {
            case SafeMode.UI_DENSITY: return language.text(Text.UI_DENSITY_DISPLAY_SIZE);
            case SafeMode.LANGUAGE: return language.text(Text.APP_LANGUAGE_LANGUAGE);
            case SafeMode.DRIVER_SIDE: return language.text(Text.DRIVER_SIDE_DRIVER_SIDE);
            case SafeMode.COLOR_SCHEME: return language.text(Text.COLOR_SCHEME_DAY_NIGHT_COLORS);
            case SafeMode.CLUSTER_SATELLITE: return language.text(Text.REPORT_SATELLITE_ON_THE_CLUSTER_MAP);
            case SafeMode.BUILDINGS_3D: return language.text(Text.REPORT_3D_BUILDINGS);
            case SafeMode.SPEED_LIMITS: return language.text(Text.REPORT_SPEED_LIMITS);
            case SafeMode.HOME_WORK: return language.text(Text.REPORT_HOME_AND_WORK_SHORTCUTS);
            case SafeMode.SEARCH_CARD_COLLAPSED: return language.text(Text.REPORT_SEARCH_CARD_STARTS_COLLAPSED);
            case SafeMode.ZOOM_BUTTONS: return language.text(Text.REPORT_HIDE_ZOOM_BUTTONS);
            case SafeMode.VEHICLE_ICON: return language.text(Text.VEHICLE_ICON_VEHICLE_ICON);
            case SafeMode.TRAFFIC_DELAY: return language.text(Text.TRAFFIC_DELAY_TRAFFIC_DELAY_AND_TRIP_BAR);
            case SafeMode.FLOATING_MAPS: return language.text(Text.FLOATING_MAPS_FLOATING_WINDOW);
            case SafeMode.MUSIC_CARD: return language.text(Text.MUSIC_CARD_MUSIC_CARD);
            case SafeMode.HUD_CLUSTER: return language.text(Text.HUD_CLUSTER_HUD_AND_INSTRUMENT_CLUSTER);
            case SafeMode.BYD_BATTERY: return language.text(Text.BYD_BATTERY_BYD_BATTERY);
            case SafeMode.DC_CHARGING: return language.text(Text.REPORT_DC_CHARGING_TIMES_FOR_THIS_CAR);
            case SafeMode.ARRIVAL_BAND: return language.text(Text.REPORT_STEADY_BATTERY_ON_ARRIVAL);
            case SafeMode.BATTERY_ICON: return language.text(Text.BATTERY_ICON_BATTERY_ICON);
            case SafeMode.CHARGING_DETAILS: return language.text(Text.REPORT_CHARGING_NETWORKS_AND_STATION_DETAILS);
            case SafeMode.SEND_TO_CAR: return language.text(Text.CAR_NAME_SEND_TO_CAR);
            case SafeMode.MAPS_ACCOUNT: return language.text(Text.REPORT_GOOGLE_ACCOUNT_SWITCH);
            case SafeMode.LOCATION_LOCKOUT_DELAY: return language.text(Text.REPORT_BYD_LOCATION_FLICKER_FIX);
            case SafeMode.GPS_INTERVAL: return language.text(Text.REPORT_BYD_GPS_INTERVAL);
            case SafeMode.MOTION_SENSORS: return language.text(Text.REPORT_BYD_MOTION_SENSORS);
            case SafeMode.WHEEL_SPEED: return language.text(Text.REPORT_BYD_SPEED_FOR_MAPS);
            case SafeMode.SMOOTH_ARROW: return language.text(Text.POSITION_ARROW_SMOOTH_ARROW);
            case SafeMode.EVEN_MOTION: return language.text(Text.REPORT_EVEN_MAP_MOTION);
            case SafeMode.STUCK_POSITION: return language.text(Text.REPORT_STUCK_POSITION_FIX);
            case SafeMode.TUNNEL_ARROW: return language.text(Text.REPORT_TUNNEL_ARROW);
            case SafeMode.TUNNEL_RHYTHM: return language.text(Text.REPORT_TUNNEL_RHYTHM);
            case SafeMode.PIPELINE_PRIORITY: return language.text(Text.REPORT_POSITION_PRIORITY);
            case SafeMode.LOCATION_KEEPER: return language.text(Text.REPORT_LOCATION_IN_THE_BACKGROUND);
            case SafeMode.BYD_NAVIGATION_VOLUME: return language.text(Text.REPORT_BYD_NAVIGATION_VOLUME_AND_VOICE_VOLUME);
            case SafeMode.NAVIGATION_SPEECH: return language.text(Text.REPORT_NAVIGATION_SPEECH_HEAD_UNIT_VOICE);
            case SafeMode.TTS_WARMUP: return language.text(Text.REPORT_VOICE_GUIDANCE_WARM_UP_TTS);
            case SafeMode.WINDOW_REFRESH: return language.text(Text.REPORT_SPLIT_SCREEN_LAYOUT_REFRESH);
            default: return language.text(Text.REPORT_EXTRA_ROWS_IN_SETTINGS);
        }
    }

    private static String featureOff(String feature, AppLanguage.Language language) {
        switch (feature) {
            case SafeMode.UI_DENSITY: return language.text(Text.REPORT_THE_SYSTEM_DENSITY);
            case SafeMode.LANGUAGE: return language.text(Text.REPORT_THE_SYSTEM_LANGUAGE);
            case SafeMode.DRIVER_SIDE: return language.text(Text.REPORT_MAPS_PICKS_THE_CARDS_SIDE);
            case SafeMode.COLOR_SCHEME: return language.text(Text.REPORT_MAPS_COLORS);
            case SafeMode.CLUSTER_SATELLITE: return language.text(Text.REPORT_NO_SATELLITE_ON_THE_CLUSTER_MAP);
            case SafeMode.BUILDINGS_3D: return language.text(Text.REPORT_NO_3D_BUILDINGS_IN_THE_MAP_LAYERS);
            case SafeMode.SPEED_LIMITS: return language.text(Text.REPORT_THE_SPEED_LIMIT_SHOWS_ONLY_IN_GUIDANCE);
            case SafeMode.HOME_WORK: return language.text(Text.REPORT_THE_ICONS_UNDER_THE_SEARCH_BOX_ARE);
            case SafeMode.SEARCH_CARD_COLLAPSED: return language.text(Text.REPORT_THE_SEARCH_CARD_OPENS_EXPANDED);
            case SafeMode.ZOOM_BUTTONS: return language.text(Text.REPORT_THE_AND_ZOOM_BUTTONS_SHOW_BESIDE_THE);
            case SafeMode.VEHICLE_ICON: return language.text(Text.REPORT_THE_MAP_ALWAYS_SHOWS_THE_ARROW);
            case SafeMode.TRAFFIC_DELAY: return language.text(Text.REPORT_NO_N_MIN_AFTER_THE_TRAVEL_TIME);
            case SafeMode.FLOATING_MAPS: return language.text(Text.REPORT_NO_MAPS_WINDOW_WHEN_ANOTHER_APP_COVERS);
            case SafeMode.MUSIC_CARD: return language.text(Text.REPORT_NO_MUSIC_CARD_ON_THE_MAP);
            case SafeMode.HUD_CLUSTER: return language.text(Text.REPORT_NO_MAPS_GUIDANCE_ON_THE_HUD_AND);
            case SafeMode.BYD_BATTERY: return language.text(Text.REPORT_NO_BATTERY_FOR_MAPS_NO_EV_SCREENS);
            case SafeMode.DC_CHARGING: return language.text(Text.REPORT_MAPS_TIMES_CHARGING_STOPS_AS_BEFORE_NO);
            case SafeMode.ARRIVAL_BAND: return language.text(Text.REPORT_THE_BATTERY_ON_ARRIVAL_MOVES_WITH_EVERY);
            case SafeMode.BATTERY_ICON: return language.text(Text.REPORT_THE_BATTERY_ON_ARRIVAL_SHOWS_MAPS_ICON);
            case SafeMode.CHARGING_DETAILS: return language.text(Text.REPORT_CHARGING_STATIONS_SHOW_ONLY_WHAT_GOOGLE_TURNS);
            case SafeMode.SEND_TO_CAR: return language.text(Text.REPORT_TRIPS_FROM_THE_PHONE_DO_NOT_ARRIVE);
            case SafeMode.MAPS_ACCOUNT: return language.text(Text.REPORT_MAPS_USES_THE_FIRST_ACCOUNT_IN_MORPHE);
            case SafeMode.LOCATION_LOCKOUT_DELAY: return language.text(Text.REPORT_THE_LOCATION_LOCKOUT_FLASHES_WHEN_GPS_DROPS);
            case SafeMode.GPS_INTERVAL: return language.text(Text.REPORT_MAPS_ASKS_FOR_GPS_EVERY_MS);
            case SafeMode.MOTION_SENSORS: return language.text(Text.REPORT_MAPS_USES_NONE_OF_THE_CAR_S);
            case SafeMode.WHEEL_SPEED: return language.text(Text.REPORT_MAPS_GETS_NO_SPEED_FROM_THE_CAR);
            case SafeMode.SMOOTH_ARROW: return language.text(Text.REPORT_THE_ARROW_MAY_JUMP_BACK_WHEN_POSITIONS);
            case SafeMode.EVEN_MOTION: return language.text(Text.REPORT_THE_MAP_MAY_MOVE_LESS_EVENLY);
            case SafeMode.STUCK_POSITION: return language.text(Text.REPORT_PARKED_THE_POSITION_MAY_STAY_AT_AN);
            case SafeMode.TUNNEL_ARROW: return language.text(Text.REPORT_IN_TUNNELS_THE_ARROW_TURNS_GREY_AND);
            case SafeMode.TUNNEL_RHYTHM: return language.text(Text.REPORT_IN_TUNNELS_THE_ARROW_MOVES_EVERY_S);
            case SafeMode.PIPELINE_PRIORITY: return language.text(Text.REPORT_THE_ARROW_MAY_FALL_BEHIND_THE_CAR);
            case SafeMode.LOCATION_KEEPER: return language.text(Text.REPORT_GPS_MAY_STOP_WHILE_ANOTHER_APP_COVERS);
            case SafeMode.BYD_NAVIGATION_VOLUME: return language.text(Text.REPORT_VOICE_GUIDANCE_FOLLOWS_THE_MEDIA_VOLUME_AT);
            case SafeMode.NAVIGATION_SPEECH: return language.text(Text.REPORT_WITHOUT_GOOGLE_S_ONLINE_VOICE_STREET_NAMES);
            case SafeMode.TTS_WARMUP: return language.text(Text.REPORT_THE_FIRST_PROMPT_MAY_USE_THE_CANNED);
            case SafeMode.WINDOW_REFRESH: return language.text(Text.REPORT_CARDS_MAY_STAY_TOO_LARGE_AFTER_A);
            default: return language.text(Text.REPORT_MAPS_SETTINGS_WITHOUT_THE_EXTRA_ROWS);
        }
    }

    private static String stateText(ReportStore.Entry entry, AppLanguage.Language language) {
        switch (entry.state) {
            case ReportStore.SENT:
                return language.text(Text.REPORT_SENT) + " · " + entry.id;
            case ReportStore.QUEUED:
                if (entry.error == null) return language.text(Text.REPORT_WAITING_TO_SEND);
                if ("network".equals(entry.error)) return language.text(Text.REPORT_WAITING_TO_SEND_NO_INTERNET);
                return language.format(Text.REPORT_WAITING_TO_SEND_RETRIED_AUTOMATICALLY, entry.error);
            case ReportStore.EXPIRED:
                return language.text(Text.REPORT_EXPIRED_NOT_SENT);
            default:
                if ("bad_key".equals(entry.error) || "schema_unsupported".equals(entry.error)) {
                    return language.text(Text.REPORT_NOT_SENT_UPDATE_THE_APP_TO_SEND);
                }
                if ("too_large".equals(entry.error)) return language.text(Text.REPORT_NOT_SENT_TOO_LARGE_MAKE_A_NEW);
                return language.format(Text.REPORT_NOT_SENT, entry.error);
        }
    }

    // A time on this screen: "6 Nov 13:40", Thai month names in Thai. From the language in use, not the process's
    // default locale, which a configuration change in this process sets back to the system's.
    private static SimpleDateFormat localFormat(AppLanguage.Language language) {
        Locale locale = language.locale();
        return new SimpleDateFormat("d MMM HH:mm", locale);
    }

    private static String entryDetails(ReportStore.Entry entry, AppLanguage.Language language) {
        SimpleDateFormat local = localFormat(language);
        String text = language.format(Text.REPORT_MADE, local.format(new Date(entry.created)));
        long expires = ReportBuilder.parseUtc(entry.expiresAt);
        if (ReportStore.SENT.equals(entry.state) && expires != Long.MAX_VALUE) {
            text += " · " + language.format(Text.REPORT_DELETED_AUTOMATICALLY, local.format(new Date(expires)));
        }
        return text;
    }

    private static void confirmDelete(Activity host, ReportStore.Entry entry, AppLanguage.Language language, Runnable refresh) {
        boolean sent = ReportStore.SENT.equals(entry.state);
        new M3.Builder(host)
                .setDestructive()
                .setTitle(language.text(Text.REPORT_DELETE_THE_REPORT))
                .setMessage(sent
                        ? language.format(Text.REPORT_DELETES_REPORT_FROM_THE_SERVER_AND_THIS, entry.id)
                        : language.text(Text.REPORT_DELETES_IT_FROM_THIS_DEVICE_IT_IS))
                .setPositiveButton(language.text(Text.REPORT_DELETE), (dialog, which) ->
                        ReportUploader.delete(host.getApplicationContext(), entry, (deleted, error) -> {
                            if (!deleted && !host.isFinishing()) {
                                Toast.makeText(host, language.format(Text.REPORT_NOT_DELETED_TRY_AGAIN_LATER, error), Toast.LENGTH_LONG).show();
                            }
                            refresh.run();
                        }))
                .setNegativeButton(language.text(Text.COMMON_CANCEL), null)
                .show();
    }

    // Building, off the main thread, then the preview.
    private static void startReport(Activity host) {
        AppLanguage.Language language = UiDensityPatch.language(host);
        // The report screen is not Maps' window: the window state comes from the main process (ReportBuilder).
        ReportBuilder.Screen screen = new ReportBuilder.Screen();
        M3.Dialog progress = new M3.Builder(host)
                .setTitle(getSettingsTitle(host))
                .setMessage(language.text(Text.REPORT_COLLECTING_THE_REPORT))
                .setNegativeButton(language.text(Text.COMMON_CANCEL), null)
                .show();
        Context app = host.getApplicationContext();
        Utils.runOnBackgroundThread(() -> {
            // The server first: a version it refuses gets "Update first" before the user writes anything.
            String update = ReportUploader.updateBeforeReport();
            ReportBuilder.Draft built = null;
            Throwable failure = null;
            if (update == null) {
                try {
                    built = ReportBuilder.build(app, screen);
                } catch (Throwable error) {
                    failure = error;
                }
            }
            ReportBuilder.Draft draft = built;
            Throwable error = failure;
            host.runOnUiThread(() -> {
                if (!progress.isShowing() || host.isFinishing() || host.isDestroyed()) return;
                progress.dismiss();
                if (update != null) {
                    showUpdateFirst(host, update, language);
                    return;
                }
                if (draft == null) {
                    ReportLog.w(TAG, "report not built", error);
                    message(host, language.text(Text.REPORT_THE_REPORT_COULD_NOT_BE_MADE_TRY));
                    return;
                }
                showPreview(host, draft, language);
            });
        });
    }

    private static void showPreview(Activity host, ReportBuilder.Draft draft, AppLanguage.Language language) {
        M3.Builder builder = new M3.Builder(host).setTitle(language.text(Text.REPORT_REVIEW_THE_REPORT));
        Views views = new Views(builder.getContext());
        LinearLayout content = views.vertical();
        content.setPadding(0, views.px(4), 0, views.px(8));
        ScrollView root = new ScrollView(views.themed);
        root.addView(content);
        // The comment first: it is the one thing only the user can add. The container takes the first focus, so the
        // keyboard stays down until the box is tapped.
        content.setFocusableInTouchMode(true);
        EditText comment = new EditText(views.themed);
        // An outlined M3 field; the text 16 sp, as the screen's paragraphs.
        M3.field(comment, views.colors);
        comment.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        comment.setGravity(Gravity.TOP | Gravity.START);
        comment.setHint(language.text(Text.REPORT_WHAT_HAPPENED_AND_WHEN_OPTIONAL));
        comment.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        comment.setMinLines(2);
        comment.setMaxLines(6);
        comment.setFilters(new InputFilter[]{new InputFilter.LengthFilter(ReportBuilder.MAX_COMMENT_CHARS)});
        LinearLayout.LayoutParams commentLayout = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        commentLayout.setMargins(views.px(24), views.px(8), views.px(24), views.px(4));
        content.addView(comment, commentLayout);

        TextView summary = views.paragraph("");
        summary.setText(summary(draft.report, language));
        summary.setTextColor(views.primary);
        content.addView(summary);

        JSONObject logs = draft.logs();
        JSONArray lines = logs == null ? new JSONArray() : logs.optJSONArray("lines");
        int count = lines == null ? 0 : lines.length(), dropped = logs == null ? 0 : logs.optInt("dropped");
        String open = " · " + language.text(Text.REPORT_VIEW);
        String droppedText = dropped > 0
                ? " (" + language.format(dropped == 1 ? Text.REPORT_LOG_DROPPED_ONE : Text.REPORT_LOG_DROPPED_MANY, dropped) + ")" : "";
        TextView logRow = views.action(language.format(count == 1 ? Text.REPORT_LOG_LINES_ONE : Text.REPORT_LOG_LINES_MANY, count)
                + droppedText + open);
        logRow.setOnClickListener(view -> showLines(host, language.text(Text.REPORT_LOGS_TO_SEND),
                strings(lines), language));
        content.addView(logRow);

        JSONObject mainLogcat = logs == null ? null : logs.optJSONObject("main_logcat");
        if (mainLogcat != null) {
            JSONArray systemLines = mainLogcat.optJSONArray("lines");
            int systemCount = systemLines == null ? 0 : systemLines.length();
            boolean now = "running".equals(mainLogcat.optString("source"));
            String nowText = language.text(now ? Text.REPORT_SYSTEM_LOG_NOW : Text.REPORT_SYSTEM_LOG_LAST_START);
            TextView systemRow = views.action(language.format(
                    systemCount == 1 ? Text.REPORT_SYSTEM_LOG_LINES_ONE : Text.REPORT_SYSTEM_LOG_LINES_MANY,
                    systemCount) + " (" + nowText + ")" + open);
            systemRow.setOnClickListener(view -> showLines(host, language.text(Text.REPORT_APP_SYSTEM_LOG_WARNINGS_AND_ERRORS),
                    strings(systemLines), language));
            content.addView(systemRow);
        }

        JSONArray exits = draft.report.optJSONArray("exits");
        if (exits != null && exits.length() > 0) {
            int exitCount = exits.length();
            TextView exitRow = views.action(language.format(
                    exitCount == 1 ? Text.REPORT_EXITS_ONE : Text.REPORT_EXITS_MANY, exitCount) + open);
            exitRow.setOnClickListener(view -> showLines(host, language.text(Text.REPORT_WHY_THE_APP_CLOSED), exitLines(exits), language));
            content.addView(exitRow);
        }

        JSONArray crashes = draft.crashes();
        if (crashes == null || crashes.length() == 0) {
            content.addView(views.paragraph(language.text(Text.REPORT_NO_CRASH_FILES)));
        } else {
            for (int i = 0; i < crashes.length(); i++) {
                JSONObject crash = crashes.optJSONObject(i);
                if (crash == null) continue;
                String name = crash.optString("file_name");
                JSONArray logcat = crash.optJSONArray("logcat");
                int logcatLines = logcat == null ? 0 : logcat.length();
                String logcatText = logcatLines == 0 ? ""
                        : " + " + language.format(logcatLines == 1 ? Text.REPORT_CRASH_LOGCAT_ONE : Text.REPORT_CRASH_LOGCAT_MANY, logcatLines);
                TextView crashRow = views.action(language.format(Text.REPORT_CRASH_FILE, name) + logcatText + open);
                crashRow.setOnClickListener(view -> {
                    List<String> shown = new ArrayList<>(Arrays.asList(crash.optString("text").split("\n")));
                    if (logcatLines > 0) {
                        shown.add("");
                        shown.add(language.text(Text.REPORT_THIS_PROCESS_S_SYSTEM_LOG_WARNINGS_AND));
                        shown.addAll(strings(logcat));
                    }
                    showLines(host, name, shown, language);
                });
                content.addView(crashRow);
            }
        }

        content.addView(views.paragraph(redactionText(draft.redactor.counts(), language)));

        content.addView(views.divider());
        content.addView(views.paragraph(consentText(host, language)));

        builder.setView(root)
                .setPositiveButton(language.text(Text.REPORT_SEND), null)
                .setNegativeButton(language.text(Text.COMMON_CANCEL), null)
                .setNeutralButton(language.text(Text.REPORT_VIEW_ALL_DATA), null);
        M3.Dialog dialog = builder.create();
        dialog.setOnShowListener(shown -> {
            // These buttons keep the preview open.
            dialog.getButton(M3.Dialog.BUTTON_NEUTRAL).setOnClickListener(view -> showLines(host, language.text(Text.REPORT_DATA_TO_SEND_COMMENT_AND_CONSENT_ADDED),
                    jsonLines(draft.report), language));
            Button send = dialog.getButton(M3.Dialog.BUTTON_POSITIVE);
            send.setOnClickListener(view -> send(host, dialog, send, draft, comment.getText().toString(), language));
        });
        dialog.show();
    }

    private static CharSequence summary(JSONObject report, AppLanguage.Language language) {
        SpannableStringBuilder text = new SpannableStringBuilder();
        JSONObject app = object(report, "app"), device = object(report, "device"), byd = report.optJSONObject("byd"),
                battery = object(report, "battery"), ui = object(report, "ui"), window = object(ui, "window");
        line(text, language.text(Text.REPORT_APP),
                app.optString("version_name") + " · " + language.format(Text.REPORT_PATCHES_VERSION, app.optString("patches_version")));
        line(text, language.text(Text.REPORT_DEVICE), device.optString("manufacturer") + " " + device.optString("model")
                + " · Android " + device.optString("android_release"));
        line(text, language.text(Text.REPORT_BYD_CAR), byd == null
                ? language.text(Text.REPORT_NOT_A_BYD)
                : byd.isNull("model_id") ? language.text(Text.BYD_BATTERY_MODEL_ID_UNREADABLE)
                : language.format(Text.BYD_BATTERY_MODEL_ID, byd.optInt("model_id")) + " · " + ("tested".equals(byd.optString("model_support"))
                ? language.text(Text.REPORT_TESTED) : "reported".equals(byd.optString("model_support"))
                ? language.text(Text.BYD_BATTERY_REPORTED_WORKING)
                : language.text(Text.BYD_BATTERY_UNTESTED)));
        String batteryText = report.isNull("battery") ? "–"
                : !battery.optBoolean("enabled") ? language.text(Text.REPORT_OFF)
                : object(battery, "hybrid").optBoolean("on") ? language.text(Text.REPORT_ON_HYBRID_LEVELS_ONLY)
                : !battery.optBoolean("active") ? language.text(Text.REPORT_ON_NO_BYD_VEHICLE_SYSTEM)
                : battery.isNull("soc") ? language.text(Text.REPORT_ON_WAITING_FOR_DATA)
                : language.format(Text.REPORT_ON_BATTERY, language.number(battery.optDouble("soc"), 0));
        line(text, language.text(Text.BYD_BATTERY_BYD_BATTERY), batteryText);
        String screen = window.isNull("decor_width_px") ? "–" : window.optInt("decor_width_px") + "×" + window.optInt("decor_height_px");
        if (window.optBoolean("multi_window")) screen += " · " + language.text(Text.REPORT_SPLIT_SCREEN);
        if (!ui.isNull("density_applied_dpi")) screen += " · " + ui.optInt("density_applied_dpi") + " dpi";
        line(text, language.text(Text.REPORT_WINDOW), screen);
        JSONObject safeMode = object(report, "safe_mode"), features = object(safeMode, "features");
        StringBuilder off = new StringBuilder();
        for (Iterator<String> keys = features.keys(); keys.hasNext(); ) {
            String feature = keys.next();
            if (features.optBoolean(feature, true)) continue;
            if (off.length() > 0) off.append(", ");
            off.append(featureName(feature, language));
        }
        line(text, language.text(Text.REPORT_FEATURES_OFF),
                (safeMode.optBoolean("automatic") ? "safe mode · " : "")
                + (off.length() == 0 ? language.text(Text.REPORT_NONE) : off));
        return text;
    }

    private static String redactionText(Map<String, Integer> counts, AppLanguage.Language language) {
        StringBuilder text = new StringBuilder();
        for (String key : REDACTION_KEYS) {
            Integer count = counts.get(key);
            if (count == null || count == 0) continue;
            if (text.length() > 0) text.append(" · ");
            text.append(redactionName(key, language)).append(' ').append(count);
        }
        if (text.length() == 0) return language.text(Text.REPORT_NO_LOCATIONS_MAP_LINKS_E_MAIL_ADDRESSES);
        return language.format(Text.REPORT_REMOVED_ON_THIS_DEVICE, text);
    }

    private static String redactionName(String key, AppLanguage.Language language) {
        switch (key) {
            case "coordinates": return language.text(Text.REPORT_COORDINATES);
            case "map_links": return language.text(Text.REPORT_MAP_LINKS);
            case "url_queries": return language.text(Text.REPORT_URL_QUERIES);
            case "send_to_car_extras": return language.text(Text.REPORT_SEND_TO_CAR_DATA);
            case "emails": return language.text(Text.REPORT_E_MAIL_ADDRESSES);
            case "vins": return "VIN";
            case "long_ids": return language.text(Text.REPORT_LONG_ID_NUMBERS);
            default: return "IP";
        }
    }

    /**
     * The consent text. A new version gets a new key (consent_text_v14) and a new {@link ReportBuilder#CONSENT_TEXT_VERSION}, so
     * a language that has no translation of it shows the English one.
     * Version 13: version 12 plus the music apps that are open or played last and whether they play, and the
     * car's navigation and media volume. Version 12: version
     * 11 plus the fuel level and range and what the car runs on. Version 11: version
     * 10 plus the older MicroG-RE among the other apps. Version 10: version 9 plus the features Google turns on or off in Maps. Version 9: version 8 plus the setup state for Send to car (battery optimization of the app
     * and MicroG-RE, the push token count and the newest one's age, the network type and whether it reaches the
     * internet, the boot and sleep time). Version 8: version 7
     * (headlight state) plus the BYD battery's drive summaries and Maps'
     * battery-on-arrival forecasts. Version 6 dropped the app's name, which a patch option now sets: "the app", the
     * patch developer, Google Maps as the other app, and the report screen's actual name.
     */
    private static CharSequence consentText(Context context, AppLanguage.Language language) {
        SpannableStringBuilder text = new SpannableStringBuilder();
        String heading = language.text(Text.REPORT_SEND_A_PROBLEM_REPORT_TO_THE_PATCH);
        text.append(heading);
        text.setSpan(new StyleSpan(Typeface.BOLD), 0, heading.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.append('\n').append(language.format(Text.REPORT_CONSENT_TEXT_V13, reportPlace(context, language)));
        return text;
    }

    // Send: the final body off the main thread, then the queue and the status.
    private static void send(Activity host, M3.Dialog preview, Button button, ReportBuilder.Draft draft, String comment, AppLanguage.Language language) {
        button.setEnabled(false);
        Context app = host.getApplicationContext();
        Utils.runOnBackgroundThread(() -> {
            ReportStore.Entry queued = null;
            String problem;
            try {
                byte[] body = ReportBuilder.finish(draft, comment, language);
                if (body == null) {
                    problem = language.text(Text.REPORT_THE_REPORT_IS_TOO_LARGE_EVEN_WITHOUT);
                } else {
                    JSONObject appInfo = object(draft.report, "app");
                    queued = ReportStore.enqueue(app, body, draft.crash, text(appInfo, "patches_version"), text(appInfo, "version_name"));
                    problem = queued != null ? null : language.format(Text.REPORT_THE_REPORT_COULD_NOT_BE_SAVED_OR, ReportStore.MAX_QUEUED);
                }
            } catch (JSONException | RuntimeException error) {
                ReportLog.w(TAG, "report not finished", error);
                problem = language.text(Text.REPORT_THE_REPORT_COULD_NOT_BE_MADE_TRY);
            }
            ReportStore.Entry entry = queued;
            String failure = problem;
            host.runOnUiThread(() -> {
                if (entry == null) {
                    button.setEnabled(true);
                    if (!host.isFinishing()) message(host, failure);
                    return;
                }
                ReportStore.markCrashSeen(app, draft.crash);
                ReportNotice.cancel(app);
                ReportLog.i(TAG, "report queued (" + entry.bytes + " bytes" + (draft.crash != null ? ", after a crash" : "") + ")");
                preview.dismiss();
                ReportUploader.kick();
                if (!host.isFinishing()) showStatus(host, entry.key, language);
            });
        });
    }

    // Sending, then the report ID in large text and a button for the QR code of its conversation page.
    private static void showStatus(Activity host, String key, AppLanguage.Language language) {
        M3.Builder builder = new M3.Builder(host).setTitle(getSettingsTitle(host));
        Views views = new Views(builder.getContext());
        LinearLayout content = views.vertical();
        content.setPadding(views.px(24), views.px(8), views.px(24), views.px(8));
        TextView status = views.text(17, views.primary, false);
        TextView id = views.text(34, views.accent, true);
        id.setTextIsSelectable(true);
        id.setPadding(0, views.px(8), 0, views.px(8));
        TextView note = views.text(14, views.secondary, false);
        note.setLineSpacing(0, 1.2f);
        content.addView(status);
        content.addView(id);
        content.addView(note);
        builder.setView(content).setPositiveButton(language.text(Text.COMMON_CLOSE_WINDOW), null)
                .setNeutralButton(language.text(Text.REPORT_QR_CODE_TO_TALK), null);
        M3.Dialog dialog = builder.create();
        // Creates the buttons now, so the QR button is hidden or shown before the first frame.
        dialog.create();
        Context app = host.getApplicationContext();
        // The sent entry with its ID, for the QR button.
        ReportStore.Entry[] sentEntry = new ReportStore.Entry[1];
        Button qr = dialog.getButton(M3.Dialog.BUTTON_NEUTRAL);
        // Its own listener keeps the status open under the QR code.
        if (qr != null) qr.setOnClickListener(view -> {
            ReportStore.Entry shown = sentEntry[0];
            if (shown != null) showReportQr(host, shown, language);
        });
        Runnable refresh = () -> {
            ReportStore.Entry entry = null;
            for (ReportStore.Entry candidate : ReportStore.entries(app)) if (candidate.key.equals(key)) entry = candidate;
            boolean sent = entry != null && ReportStore.SENT.equals(entry.state);
            sentEntry[0] = sent && entry.id != null ? entry : null;
            id.setVisibility(sent ? View.VISIBLE : View.GONE);
            if (qr != null) qr.setVisibility(sentEntry[0] != null ? View.VISIBLE : View.GONE);
            if (entry == null) {
                status.setText(language.text(Text.REPORT_THE_REPORT_WAS_DELETED));
                note.setText("");
            } else if (sent) {
                status.setText(language.text(Text.REPORT_SENT_REPORT_ID));
                id.setText(entry.id);
                note.setText(entry.deleteToken != null
                        ? language.text(Text.REPORT_TO_ADD_DETAILS_OR_READ_THE_DEVELOPER)
                        : language.text(Text.REPORT_TAP_QR_CODE_TO_TALK_AND_SCAN));
            } else if (ReportStore.QUEUED.equals(entry.state)) {
                status.setText(entry.attempts == 0 ? language.text(Text.REPORT_SENDING) : stateText(entry, language));
                note.setText(language.text(Text.REPORT_THE_APP_SENDS_IT_WHEN_IT_HAS));
            } else {
                status.setText(stateText(entry, language));
                note.setText("");
            }
        };
        // The screen below keeps refreshing too, and alone again once this closes. statusRefresh keeps this one
        // refreshing after the screen pauses and resumes (ReportActivity.onResume).
        Runnable screen = screenRefresh;
        dialog.setOnShowListener(shown -> {
            statusRefresh = refresh;
            // The listener first, so a send that ends in between still refreshes this.
            ReportUploader.setListener(onUploadChange(screen));
            refresh.run();
        });
        dialog.setOnDismissListener(dismissed -> {
            if (statusRefresh == refresh) statusRefresh = null;
            ReportUploader.setListener(screen);
        });
        refresh.run();
        dialog.show();
    }

    // A long text, one list row per line, so thousands of lines scroll smoothly.
    private static void showLines(Activity host, String title, List<String> lines, AppLanguage.Language language) {
        M3.Builder builder = new M3.Builder(host).setTitle(title);
        Views views = new Views(builder.getContext());
        ListView list = new ListView(views.themed);
        list.setAdapter(new BaseAdapter() {
            @Override
            public int getCount() {
                return lines.size();
            }

            @Override
            public Object getItem(int position) {
                return lines.get(position);
            }

            @Override
            public long getItemId(int position) {
                return position;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                TextView row = convertView instanceof TextView ? (TextView) convertView : views.text(12, views.primary, false);
                if (convertView == null) {
                    row.setTypeface(Typeface.MONOSPACE);
                    row.setPadding(views.px(16), views.px(2), views.px(16), views.px(2));
                }
                row.setText(lines.get(position));
                return row;
            }
        });
        builder.setView(list).setPositiveButton(language.text(Text.COMMON_CLOSE_WINDOW), null).show();
    }

    private static void message(Activity host, String text) {
        new M3.Builder(host).setTitle(getSettingsTitle(host)).setMessage(text)
                .setPositiveButton(UiDensityPatch.language(host).text(Text.COMMON_OK), null).show();
    }

    private static List<String> jsonLines(JSONObject report) {
        try {
            return Arrays.asList(report.toString(2).split("\n"));
        } catch (JSONException error) {
            return Arrays.asList(report.toString());
        }
    }

    private static List<String> strings(JSONArray array) {
        List<String> list = new ArrayList<>();
        if (array != null) for (int i = 0; i < array.length(); i++) list.add(array.optString(i));
        return list;
    }

    // One line per exit, then its description and an ANR's main thread, indented.
    private static List<String> exitLines(JSONArray exits) {
        List<String> list = new ArrayList<>();
        for (int i = 0; i < exits.length(); i++) {
            JSONObject exit = exits.optJSONObject(i);
            if (exit == null) continue;
            list.add(exit.optString("at") + " " + exit.optString("process") + " " + exit.optString("reason")
                    + " · status " + exit.optInt("status") + " · importance " + exit.optInt("importance"));
            if (!exit.isNull("description")) list.add("  " + exit.optString("description"));
            for (String line : strings(exit.optJSONArray("trace"))) list.add("  " + line);
        }
        return list;
    }

    private static String text(JSONObject json, String name) {
        return json.isNull(name) ? null : json.optString(name, null);
    }

    private static JSONObject object(JSONObject parent, String name) {
        JSONObject value = parent == null ? null : parent.optJSONObject(name);
        return value != null ? value : new JSONObject();
    }

    private static void line(SpannableStringBuilder text, String label, String value) {
        int start = text.length();
        text.append(label).append(": ");
        text.setSpan(new StyleSpan(Typeface.BOLD), start, text.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        text.append(value).append('\n');
    }

    /**
     * Views in Material 3 (M3) and Maps' night or day colors, sized for a head unit at arm's length. [primary]
     * and [secondary] are the text colors, [accent] the scheme's primary.
     */
    static final class Views {
        final Context themed;
        final M3.Colors colors;
        final int primary, secondary, accent;

        Views(Context themed) {
            this.themed = themed;
            colors = M3.colors(themed);
            primary = colors.onSurface;
            secondary = colors.onSurfaceVariant;
            accent = colors.primary;
        }

        // [medium] is M3's medium weight (the old bold).
        TextView text(int sp, int color, boolean medium) {
            return M3.text(themed, sp, color, medium);
        }

        TextView paragraph(CharSequence value) {
            TextView view = text(15, secondary, false);
            view.setText(value);
            view.setLineSpacing(0, 1.2f);
            view.setPadding(px(24), px(8), px(24), px(4));
            return view;
        }

        /** A tappable line in the accent color, 48 dp high. */
        TextView action(String value) {
            TextView view = text(16, accent, true);
            view.setText(value);
            view.setMinHeight(px(48));
            view.setGravity(Gravity.CENTER_VERTICAL);
            view.setPadding(px(24), 0, px(24), 0);
            M3.selectable(view, colors);
            return view;
        }

        View divider() {
            View divider = M3.divider(themed, colors);
            LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, Math.max(1, px(1)));
            params.setMargins(0, px(8), 0, px(8));
            divider.setLayoutParams(params);
            return divider;
        }

        /** The M3 switch in these colors. */
        M3.Switch toggle() {
            return new M3.Switch(themed, colors);
        }

        LinearLayout vertical() {
            LinearLayout layout = new LinearLayout(themed);
            layout.setOrientation(LinearLayout.VERTICAL);
            return layout;
        }

        LinearLayout horizontal() {
            LinearLayout layout = new LinearLayout(themed);
            layout.setOrientation(LinearLayout.HORIZONTAL);
            layout.setGravity(Gravity.CENTER_VERTICAL);
            return layout;
        }

        int px(int dp) {
            return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, dp, themed.getResources().getDisplayMetrics());
        }
    }
}
