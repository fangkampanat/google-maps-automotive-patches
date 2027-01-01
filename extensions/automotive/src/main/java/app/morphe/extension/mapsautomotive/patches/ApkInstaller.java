package app.morphe.extension.mapsautomotive.patches;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageInstaller;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.Signature;
import android.net.Uri;
import android.os.Build;
import android.os.Process;
import android.os.SystemClock;
import android.provider.Settings;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.UUID;

import app.morphe.extension.BuildConfig;
import app.morphe.extension.shared.Utils;

/**
 * In-app update (0.1.8): downloads the APK that the report server offers (UpdateCheck.Offer), checks that it is
 * this app signed with the key in BuildConfig.MAPS_CAR_APK_SIGNER and not an older build, and hands it to Android's
 * installer, which asks the user to confirm. Android installs it over this app, so the data stays, and closes the
 * app. Android also refuses an update signed with another key, whatever the server says.
 * <ul>
 * <li>Without the permission to install apps it opens Android's screen for it. A car without that screen (a Sealion 7,
 * Android 11) gets "Do it now" ({@link CarAdb}) while its ADB answers, else the ADB command. Android 11 and newer close
 * the app that gets this permission, so the dialog says what to do after that.</li>
 * <li>Before downloading it asks the server again, so an APK the owner withdrew is not installed.</li>
 * <li>One install at a time per process; each download has its own file, so the main process and the report
 * screen's process do not share one. Closing the dialog stops a download. A later dialog shows the running job.</li>
 * <li>Android's answer comes as a broadcast that carries a random token of the job, so another app cannot fake it
 * (the receiver is exported below Android 13). An install that waits for the user over 10 minutes, or whose
 * session is gone, is given up.</li>
 * </ul>
 */
final class ApkInstaller {
    private static final String TAG = UpdateCheck.TAG;
    private static final String DIR = "morphe_update_apk";
    private static final String ACTION_STATUS = "app.morphe.extension.mapsautomotive.INSTALL_STATUS";
    private static final String EXTRA_TOKEN = "app.morphe.extension.mapsautomotive.INSTALL_TOKEN";
    /** A Maps Car APK is about 80 MB; the server refuses files above this too. */
    static final long MAX_BYTES = 400L * 1024 * 1024;
    private static final int CONNECT_TIMEOUT_MS = 15_000, READ_TIMEOUT_MS = 30_000;
    private static final long PROGRESS_MS = 500;
    /** An install waiting longer for the user's answer is given up. */
    private static final long CONFIRM_WAIT_MS = 10 * 60_000L;
    /** A download file older than this belongs to no running job (a process that died). */
    private static final long LEFT_OVER_MS = 60 * 60_000L;

    /** Called on the main thread with the text for the dialog's status line; [busy] while it cannot be tapped. */
    interface Listener {
        void show(String text, boolean busy);
    }

    private static final class Job {
        final String token = UUID.randomUUID().toString();
        final WeakReference<Activity> host;
        final AppLanguage.Language language;
        volatile Listener listener;
        volatile boolean cancelled;
        /** Handed to Android: closing the dialog no longer stops it. */
        volatile boolean committed;
        volatile long committedAt;
        volatile int sessionId = -1;
        /** Android's confirm screen, opened again on a tap while it waits. */
        volatile Intent confirm;
        volatile BroadcastReceiver receiver;
        volatile File file;
        /** The last status, for a dialog that opens while the job runs. */
        volatile String text;
        volatile boolean busy = true;

        Job(Activity host, Listener listener, AppLanguage.Language language) {
            this.host = new WeakReference<>(host);
            this.listener = listener;
            this.language = language;
        }
    }

    private static volatile Job current;
    /** Whether the car's ADB is being asked for the permission's dialog. Main thread only. */
    private static boolean asking;

    private ApkInstaller() {
    }

    /** "82.4 MB". */
    static String megabytes(long bytes) {
        return String.format(Locale.ROOT, "%.1f MB", bytes / (1024.0 * 1024.0));
    }

    /** The command that lets this app install apps, for a car without Android's screen for it. */
    private static String permissionCommand(String packageName) {
        return "appops set " + packageName + " REQUEST_INSTALL_PACKAGES allow";
    }

    /** For the log: after "Do it now" on Android 11 and newer, the next dialog's line is all that says whether it worked. */
    static String permissionText(Context context) {
        try {
            return context.getPackageManager().canRequestPackageInstalls() ? "may install apps" : "may not install apps";
        } catch (RuntimeException error) {
            return "no install permission in the manifest";
        }
    }

    /** Whether an install runs in this process; one that waited too long or whose session is gone is given up here. */
    static boolean busy(Context context) {
        Job job = current;
        if (job == null) return false;
        if (job.committed && gone(context, job)) {
            done(context, job, job.language.text(Text.APK_INSTALLER_THE_INSTALL_DID_NOT_FINISH_TAP_DOWNLOAD), "given up (no answer from Android)", true);
            return false;
        }
        return true;
    }

    private static boolean gone(Context context, Job job) {
        if (SystemClock.elapsedRealtime() - job.committedAt > CONFIRM_WAIT_MS) return true;
        try {
            return context.getPackageManager().getPackageInstaller().getSessionInfo(job.sessionId) == null;
        } catch (RuntimeException error) {
            return false;
        }
    }

    /** A dialog that opens while a job runs: it gets the job's status and later updates. */
    static void attach(Context context, Listener listener) {
        Job job = current;
        if (job == null || !busy(context)) return;
        job.listener = listener;
        if (job.text != null) listener.show(job.text, job.busy);
    }

    /** The dialog closed: a download stops; an install Android already has goes on. */
    static void cancel() {
        Job job = current;
        if (job != null && !job.committed) job.cancelled = true;
    }

    /** From the app's start: download files of a process that died (a finished install deleted its own). */
    static void cleanUp(Context context) {
        try {
            Utils.runOnBackgroundThread(() -> {
                File[] files = new File(context.getCacheDir(), DIR).listFiles();
                if (files == null) return;
                long now = System.currentTimeMillis();
                for (File file : files) {
                    if (now - file.lastModified() > LEFT_OVER_MS && file.delete()) {
                        ReportLog.i(TAG, "Update install: removed a left-over " + file.getName());
                    }
                }
            });
        } catch (RuntimeException error) {
            ReportLog.w(TAG, "update file not cleaned up", error);
        }
    }

    /** The dialog's "Download and install"; while Android waits for the user, a tap opens its screen again. */
    static void start(Activity host, UpdateCheck.Offer offer, AppLanguage.Language language, Listener listener) {
        Context app = host.getApplicationContext();
        Job running = current;
        if (running != null && busy(app)) {
            running.listener = listener;
            Intent confirm = running.confirm;
            if (confirm != null) open(app, running, confirm);
            else if (running.text != null) listener.show(running.text, running.busy);
            return;
        }
        if (!app.getPackageManager().canRequestPackageInstalls()) {
            askPermission(host, app, language, listener);
            return;
        }
        Job job = new Job(host, listener, language);
        current = job;
        status(job, language.text(Text.APK_INSTALLER_ASKING_THE_SERVER), true);
        ReportLog.i(TAG, "Update install: " + offer.version + " (" + megabytes(offer.size) + ") requested");
        try {
            Utils.runOnBackgroundThread(() -> run(app, job, offer));
        } catch (RuntimeException error) {
            done(app, job, language.text(Text.APK_INSTALLER_COULD_NOT_START_TRY_AGAIN), "not started: " + error, false);
        }
    }

    private static void askPermission(Activity host, Context app, AppLanguage.Language language, Listener listener) {
        Intent settings = new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + app.getPackageName()));
        boolean screen = settings.resolveActivity(app.getPackageManager()) != null;
        ReportLog.i(TAG, "Update install: no permission to install apps; " + (screen ? "opening Android's screen" : "no screen for it"));
        if (screen) {
            try {
                host.startActivity(settings);
                listener.show(language.text(Text.APK_INSTALLER_ALLOW_MAPS_TO_INSTALL_APPS_ON_THE), false);
                return;
            } catch (RuntimeException error) {
                ReportLog.w(TAG, "install permission screen not opened", error);
            }
        }
        if (asking) return;
        asking = true;
        try {
            Utils.runOnBackgroundThread(() -> {
                boolean carAdb = CarAdb.portOpen();
                Utils.runOnMainThread(() -> {
                    asking = false;
                    ReportLog.i(TAG, "Update install: the car's ADB " + (carAdb ? "answers" : "is closed"));
                    if (host.isFinishing() || host.isDestroyed()) return;
                    if (!carAdb || !offerCarAdb(host, app, language, listener)) showCommand(app, language, listener);
                });
            });
        } catch (RuntimeException error) {
            asking = false;
            ReportLog.w(TAG, "car's ADB not asked", error);
            showCommand(app, language, listener);
        }
    }

    private static void showCommand(Context app, AppLanguage.Language language, Listener listener) {
        listener.show(language.text(Text.APK_INSTALLER_MAPS_HAS_NO_PERMISSION_TO_INSTALL_APPS)
                + "\nadb shell " + permissionCommand(app.getPackageName()), false);
    }

    // "Do it now" over the car's own ADB; false when the dialog did not open.
    private static boolean offerCarAdb(Activity host, Context app, AppLanguage.Language language, Listener listener) {
        String command = permissionCommand(app.getPackageName()), title = UpdateCheck.getSettingsTitle(host);
        // Android 11 and newer kill the app whose permission to install apps changes (StorageManagerService), so there no
        // result shows: this process ends with the command.
        boolean closes = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R;
        try {
            new M3.Builder(host)
                    .setTitle(title)
                    .setMessage(language.text(Text.APK_INSTALLER_MAPS_NEEDS_PERMISSION_TO_INSTALL_APPS) + "\n\n"
                            + (closes ? language.text(Text.APK_INSTALLER_ANDROID_CLOSES_MAPS_WHEN_IT_GIVES) + "\n\n" : "")
                            + language.text(Text.COMMON_TAP_DO_IT_NOW))
                    .setPositiveButton(language.text(Text.COMMON_DO_IT_NOW), (dialog, which) -> CarAdb.run(host,
                            new CarAdb.Job("install permission", command, "adb shell " + command,
                                    () -> app.getPackageManager().canRequestPackageInstalls(), title,
                                    language.text(Text.APK_INSTALLER_DONE_MAPS_CAN_INSTALL_UPDATES_NOW),
                                    language.text(Text.APK_INSTALLER_MAPS_DOES_NOT_HAVE_THE_PERMISSION_YET),
                                    language.text(Text.APK_INSTALLER_TO_RETRY_TAP_DOWNLOAD_AND_INSTALL)),
                            null, attempt -> {
                                // An earlier try may have left the command on the status line.
                                if (attempt.done) listener.show("", false);
                            }))
                    .setNegativeButton(language.text(Text.COMMON_LATER), null)
                    .show();
            return true;
        } catch (RuntimeException error) {
            ReportLog.w(TAG, "install permission dialog not shown", error);
            return false;
        }
    }

    /** A reason for the log, and the dialog's text. */
    private static final class Failure extends Exception {
        final String text;

        Failure(String log, String text) {
            super(log);
            this.text = text;
        }
    }

    // After the reason, with the space between the two sentences.
    private static String tryAgain(AppLanguage.Language language) {
        return " " + language.text(Text.APK_INSTALLER_TAP_DOWNLOAD_AND_INSTALL_TO_TRY_AGAIN);
    }

    private static void run(Context app, Job job, UpdateCheck.Offer offer) {
        AppLanguage.Language language = job.language;
        int priority = Process.getThreadPriority(Process.myTid());
        try {
            // Below Maps' own threads: the download, the signature check and the copy are long.
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
            confirmOffer(app, offer, language);
            File dir = new File(app.getCacheDir(), DIR);
            if (!dir.isDirectory() && !dir.mkdirs()) throw new Failure("no folder " + dir,
                    language.text(Text.APK_INSTALLER_COULD_NOT_STORE_THE_FILE));
            File file = File.createTempFile("update-", ".apk", dir);
            job.file = file;
            long started = SystemClock.elapsedRealtime();
            long size = download(offer, file, job);
            if (job.cancelled) {
                done(app, job, null, "stopped (the dialog closed)", false);
                return;
            }
            ReportLog.i(TAG, "Update install: downloaded " + megabytes(size) + " in " + (SystemClock.elapsedRealtime() - started) / 1000 + " s");
            status(job, language.text(Text.APK_INSTALLER_CHECKING_THE_FILE), true);
            verify(app, file, language);
            if (job.cancelled) {
                done(app, job, null, "stopped (the dialog closed)", false);
                return;
            }
            commit(app, job, file);
        } catch (Failure failure) {
            done(app, job, failure.text, failure.getMessage(), true);
        } catch (Throwable error) {
            done(app, job, language.format(Text.APK_INSTALLER_THE_UPDATE_FAILED, error.getClass().getSimpleName())
                    + tryAgain(language), "failed: " + error, true);
        } finally {
            try {
                Process.setThreadPriority(priority);
            } catch (RuntimeException ignored) {
                // The pool thread keeps the lower priority.
            }
        }
    }

    /** The server must still offer this APK; when it cannot be asked, the stored offer is used. */
    private static void confirmOffer(Context app, UpdateCheck.Offer offer, AppLanguage.Language language) throws Failure {
        UpdateCheck.OfferResponse response = UpdateCheck.fetchOffer(ReportPatch.URL, ReportPatch.KEY, "MapsCar/" + UpdateCheck.installedVersion());
        if (response.status == 204) {
            UpdateCheck.update(app, state -> UpdateCheck.applyOffer(state, response));
            throw new Failure("withdrawn", language.text(Text.APK_INSTALLER_NO_UPDATE_IS_OFFERED_NOW));
        }
        if (response.status != 200) {
            ReportLog.i(TAG, "Update install: the server was not asked again (" + (response.status > 0 ? "HTTP " + response.status : response.failure)
                    + "); the stored offer is used");
            return;
        }
        UpdateCheck.State now = new UpdateCheck.State();
        UpdateCheck.applyOffer(now, response);
        if (now.apkVersion != null && (!offer.version.equals(now.apkVersion) || !offer.url.equals(now.apkUrl))) {
            UpdateCheck.update(app, state -> UpdateCheck.applyOffer(state, response));
            throw new Failure("changed to " + now.apkVersion, language.format(Text.APK_INSTALLER_THE_UPDATE_ON_OFFER_CHANGED_TO_TAP, now.apkVersion));
        }
    }

    /** Writes the APK to [file]; its size. HttpURLConnection follows redirects, but not from https to http. */
    private static long download(UpdateCheck.Offer offer, File file, Job job) throws IOException, Failure {
        AppLanguage.Language language = job.language;
        status(job, downloading(0, offer.size, language), true);
        HttpURLConnection connection = null;
        try {
            connection = (HttpURLConnection) new URL(offer.url).openConnection();
            connection.setInstanceFollowRedirects(true);
            connection.setUseCaches(false);
            connection.setConnectTimeout(CONNECT_TIMEOUT_MS);
            connection.setReadTimeout(READ_TIMEOUT_MS);
            connection.setRequestProperty("User-Agent", "MapsCar/" + UpdateCheck.installedVersion());
            int status;
            try {
                status = connection.getResponseCode();
            } catch (IOException error) {
                throw new Failure("no connection: " + error.getClass().getSimpleName(),
                        language.text(Text.APK_INSTALLER_DOWNLOAD_FAILED_COULD_NOT_REACH_THE_FILE) + tryAgain(language));
            }
            if (status != 200) {
                throw new Failure("HTTP " + status, language.format(Text.APK_INSTALLER_DOWNLOAD_FAILED_THE_SERVER_ANSWERED, status));
            }
            if (!"https".equals(connection.getURL().getProtocol())) {
                throw new Failure("redirected off https", language.text(Text.APK_INSTALLER_DOWNLOAD_FAILED_THE_LINK_LEFT_HTTPS));
            }
            long length = connection.getContentLengthLong();
            long total = length > 0 ? length : offer.size;
            if (total > MAX_BYTES) throw new Failure("too large: " + total, language.text(Text.APK_INSTALLER_THE_FILE_IS_TOO_LARGE));
            // The file, then Android's copy of it while installing.
            long needed = 2 * total + 50L * 1024 * 1024;
            if (file.getParentFile().getUsableSpace() < needed) {
                throw new Failure("no space: " + file.getParentFile().getUsableSpace(), language.format(Text.APK_INSTALLER_NOT_ENOUGH_SPACE_NEEDS_FREE, megabytes(needed)));
            }
            long done = 0, shownAt = 0;
            int shownPercent = -1;
            try (InputStream in = connection.getInputStream(); OutputStream out = new FileOutputStream(file)) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    if (job.cancelled) return done;
                    done += read;
                    if (done > MAX_BYTES) throw new Failure("over " + MAX_BYTES + " bytes", language.text(Text.APK_INSTALLER_THE_FILE_IS_TOO_LARGE));
                    out.write(buffer, 0, read);
                    long now = SystemClock.elapsedRealtime();
                    int percent = total > 0 ? (int) Math.min(99, done * 100 / total) : 0;
                    if (percent != shownPercent && now - shownAt >= PROGRESS_MS) {
                        shownPercent = percent;
                        shownAt = now;
                        status(job, downloading(done, total, language), true);
                    }
                }
            } catch (IOException error) {
                throw new Failure("cut off after " + done + " bytes: " + error.getClass().getSimpleName(),
                        language.text(Text.APK_INSTALLER_THE_DOWNLOAD_STOPPED_NETWORK_LOST) + tryAgain(language));
            }
            if (length > 0 && done != length) {
                throw new Failure("got " + done + " of " + length + " bytes",
                        language.text(Text.APK_INSTALLER_THE_DOWNLOAD_IS_INCOMPLETE) + tryAgain(language));
            }
            return done;
        } finally {
            if (connection != null) connection.disconnect();
        }
    }

    static String downloading(long done, long total, AppLanguage.Language language) {
        if (total <= 0) return language.format(Text.APK_INSTALLER_DOWNLOADING, megabytes(done));
        int percent = (int) Math.min(99, done * 100 / total);
        return language.format(Text.APK_INSTALLER_DOWNLOADING_OF, percent, megabytes(total));
    }

    /**
     * The file must be this app (its package) signed with the expected key, and not an older build (a lower version
     * code). On Android 10 an archive's signature is read and verified only with GET_SIGNATURES, so both flags
     * are asked for.
     */
    @SuppressWarnings("deprecation")
    private static void verify(Context app, File file, AppLanguage.Language language) throws Failure {
        PackageManager manager = app.getPackageManager();
        PackageInfo info = manager.getPackageArchiveInfo(file.getPath(), PackageManager.GET_SIGNATURES | PackageManager.GET_SIGNING_CERTIFICATES);
        if (info == null) throw new Failure("not a readable APK", language.text(Text.APK_INSTALLER_THE_FILE_IS_DAMAGED_OR_NOT_AN) + tryAgain(language));
        if (!app.getPackageName().equals(info.packageName)) {
            throw new Failure("another package: " + info.packageName, language.text(Text.APK_INSTALLER_THE_FILE_IS_ANOTHER_APP_NOT_MAPS));
        }
        Signature[] signers = info.signingInfo != null ? info.signingInfo.getApkContentsSigners() : info.signatures;
        if (signers == null || signers.length != 1) {
            throw new Failure("signers unreadable", language.text(Text.APK_INSTALLER_THE_FILE_S_SIGNATURE_IS_UNREADABLE));
        }
        String signer;
        try {
            signer = UpdateCheck.hex(MessageDigest.getInstance("SHA-256").digest(signers[0].toByteArray()));
        } catch (Exception error) {
            throw new Failure("signer unreadable: " + error, language.text(Text.APK_INSTALLER_THE_FILE_S_SIGNATURE_IS_UNREADABLE));
        }
        if (!signer.equalsIgnoreCase(BuildConfig.MAPS_CAR_APK_SIGNER)) {
            throw new Failure("another signer " + signer.substring(0, 12), language.text(Text.APK_INSTALLER_THE_APK_IS_SIGNED_WITH_ANOTHER_KEY));
        }
        try {
            long installed = manager.getPackageInfo(app.getPackageName(), 0).getLongVersionCode();
            if (info.getLongVersionCode() < installed) {
                throw new Failure("older version code " + info.getLongVersionCode() + " < " + installed, language.text(Text.APK_INSTALLER_THIS_APK_HAS_AN_OLDER_MAPS_THAN));
            }
        } catch (PackageManager.NameNotFoundException error) {
            // Not reached for this app's own package.
        }
        ReportLog.i(TAG, "Update install: the file is " + info.packageName + " " + info.versionName + " with the expected signer");
    }

    /** Copies the file into an install session (then deletes it) and commits; Android answers through the receiver. */
    private static void commit(Context app, Job job, File file) throws IOException {
        PackageInstaller installer = app.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams params = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        params.setAppPackageName(app.getPackageName());
        params.setSize(file.length());
        int id = installer.createSession(params);
        job.sessionId = id;
        try (PackageInstaller.Session session = installer.openSession(id)) {
            try (InputStream in = new FileInputStream(file); OutputStream out = session.openWrite("base.apk", 0, file.length())) {
                byte[] buffer = new byte[64 * 1024];
                int read;
                while ((read = in.read(buffer)) > 0) out.write(buffer, 0, read);
                session.fsync(out);
            }
            delete(file);
            if (job.cancelled) {
                done(app, job, null, "stopped (the dialog closed)", true);
                return;
            }
            register(app, job, id);
            Intent status = new Intent(ACTION_STATUS).setPackage(app.getPackageName()).putExtra(EXTRA_TOKEN, job.token);
            // Android fills in the result, so the intent must be mutable (the default before Android 12).
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            job.committedAt = SystemClock.elapsedRealtime();
            job.committed = true;
            session.commit(PendingIntent.getBroadcast(app, id, status, flags).getIntentSender());
            status(job, job.language.text(Text.APK_INSTALLER_HANDING_IT_TO_ANDROID), true);
            ReportLog.i(TAG, "Update install: handed to Android (session " + id + ")");
        } catch (IOException | RuntimeException error) {
            job.committed = false;
            throw error;
        }
    }

    private static void register(Context app, Job job, int sessionId) {
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                // Only Android's answer through this job's own PendingIntent carries its token.
                if (!job.token.equals(intent.getStringExtra(EXTRA_TOKEN))) return;
                if (intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != sessionId) return;
                int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
                Context app = context.getApplicationContext();
                if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                    confirm(app, job, intent);
                    return;
                }
                String message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE);
                if (status == PackageInstaller.STATUS_SUCCESS) {
                    // Rarely seen: Android usually closes the app first.
                    done(app, job, job.language.text(Text.APK_INSTALLER_INSTALLED_OPEN_MAPS_AGAIN), "installed", false);
                } else {
                    done(app, job, statusText(status, message, job.language), "Android answered " + status + (message == null ? "" : " (" + message + ")"), false);
                }
            }
        };
        job.receiver = receiver;
        IntentFilter filter = new IntentFilter(ACTION_STATUS);
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED);
        else app.registerReceiver(receiver, filter);
    }

    /** Android's confirm screen: only a system app's activity, without URI grants or a selector. */
    @SuppressWarnings("deprecation")
    private static void confirm(Context app, Job job, Intent intent) {
        Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
        if (confirm != null) {
            confirm.setSelector(null);
            confirm.setFlags(confirm.getFlags() & ~(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                    | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION | Intent.FLAG_GRANT_PREFIX_URI_PERMISSION));
            ResolveInfo target = app.getPackageManager().resolveActivity(confirm, 0);
            if (target == null || target.activityInfo == null || (target.activityInfo.applicationInfo.flags & ApplicationInfo.FLAG_SYSTEM) == 0) {
                confirm = null;
            }
        }
        if (confirm == null) {
            done(app, job, statusText(PackageInstaller.STATUS_FAILURE, null, job.language), "no system confirm screen", true);
            return;
        }
        job.confirm = confirm;
        open(app, job, confirm);
    }

    private static void open(Context app, Job job, Intent confirm) {
        Activity host = job.host.get();
        try {
            if (host != null && !host.isFinishing() && !host.isDestroyed()) host.startActivity(confirm);
            else app.startActivity(new Intent(confirm).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
            // Tappable again: a tap opens the screen again if it was closed some other way.
            status(job, job.language.text(Text.APK_INSTALLER_CONFIRM_THE_INSTALL_ON_THE_SCREEN_THAT), false);
            ReportLog.i(TAG, "Update install: Android asks to confirm");
        } catch (RuntimeException error) {
            done(app, job, statusText(PackageInstaller.STATUS_FAILURE, null, job.language), "confirm screen not opened: " + error, true);
        }
    }

    /** Android's answer as the dialog says it; [message] is Android's (INSTALL_FAILED_…), shown when it explains more. */
    static String statusText(int status, String message, AppLanguage.Language language) {
        String detail = message == null || message.trim().isEmpty() ? "" : message.length() > 120 ? message.substring(0, 120) + "…" : message.trim();
        switch (status) {
            case PackageInstaller.STATUS_FAILURE_ABORTED:
                return language.text(Text.APK_INSTALLER_THE_INSTALL_WAS_CANCELLED);
            case PackageInstaller.STATUS_FAILURE_CONFLICT:
            case PackageInstaller.STATUS_FAILURE_INCOMPATIBLE:
                if (message != null && (message.contains("UPDATE_INCOMPATIBLE") || message.toLowerCase(Locale.ROOT).contains("signature"))) {
                    return language.text(Text.APK_INSTALLER_ANDROID_REFUSED_TO_INSTALL_OVER_THIS_APP);
                }
                return withDetail(Text.APK_INSTALLER_ANDROID_REFUSED_THE_INSTALL, Text.APK_INSTALLER_ANDROID_REFUSED_THE_INSTALL_DETAIL, detail, language);
            case PackageInstaller.STATUS_FAILURE_STORAGE:
                return language.text(Text.APK_INSTALLER_NOT_ENOUGH_SPACE_TO_INSTALL);
            case PackageInstaller.STATUS_FAILURE_BLOCKED:
                return language.text(Text.APK_INSTALLER_ANDROID_BLOCKED_THE_INSTALL);
            case PackageInstaller.STATUS_FAILURE_INVALID:
                return withDetail(Text.APK_INSTALLER_ANDROID_SAYS_THE_FILE_IS_INVALID, Text.APK_INSTALLER_ANDROID_SAYS_THE_FILE_IS_INVALID_DETAIL, detail, language);
            default:
                return withDetail(Text.APK_INSTALLER_THE_INSTALL_FAILED, Text.APK_INSTALLER_THE_INSTALL_FAILED_DETAIL, detail, language) + tryAgain(language);
        }
    }

    private static String withDetail(Text plain, Text detailed, String detail, AppLanguage.Language language) {
        return detail.isEmpty() ? language.text(plain) : language.format(detailed, detail);
    }

    /** Every end of a job: the receiver goes, the file goes, the session is abandoned when asked, the job clears. */
    private static void done(Context app, Job job, String text, String log, boolean abandon) {
        BroadcastReceiver receiver = job.receiver;
        job.receiver = null;
        if (receiver != null) {
            try {
                app.getApplicationContext().unregisterReceiver(receiver);
            } catch (RuntimeException ignored) {
                // Already gone.
            }
        }
        if (abandon && job.sessionId >= 0) {
            try {
                app.getPackageManager().getPackageInstaller().abandonSession(job.sessionId);
            } catch (RuntimeException ignored) {
                // Finished or gone already.
            }
        }
        File file = job.file;
        if (file != null) delete(file);
        job.confirm = null;
        if (current == job) current = null;
        ReportLog.i(TAG, "Update install: " + log);
        if (text != null) status(job, text, false);
    }

    private static void status(Job job, String text, boolean busy) {
        job.text = text;
        job.busy = busy;
        try {
            Utils.runOnMainThread(() -> {
                Listener listener = job.listener;
                if (listener != null) listener.show(text, busy);
            });
        } catch (RuntimeException error) {
            ReportLog.w(TAG, "update status not shown", error);
        }
    }

    private static void delete(File file) {
        if (file.exists() && !file.delete()) ReportLog.w(TAG, "update file not deleted: " + file);
    }
}
