package app.morphe.extension.mapsautomotive.patches;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;

/**
 * The MicroG this app uses (Morphe MicroG 8.0 and later), and the move to it from MicroG-RE 7 (0.3.0).
 * <p>
 * Morphe MicroG 8.0 has another package name than MicroG-RE 7 and older, so it installs next to the old one instead of
 * updating it, and copies the old one's Google accounts and settings at its first start. Two things are left to Maps:
 * <ul>
 * <li>Without Morphe MicroG the report screen opens in place of Maps and says what to install: Maps itself closes or
 * crashes without a MicroG, so a dialog on its own screen would not stay. An owner who has only the old one is told to
 * keep it until the account is copied.</li>
 * <li>What Maps keeps from another MicroG than the one installed is dropped at the next start: its push tokens, "Don't
 * show again" on the battery whitelist reminder, and the last whitelist result for the problem report. A push token
 * works only through the MicroG that issued it, but Firebase keeps one for up to 7 days or until Maps' own version
 * changes, and nothing would arrive meanwhile. Without a token Firebase asks the installed MicroG for a new one, and
 * Maps registers it with Google.</li>
 * </ul>
 */
public final class MicroG {
    /** Morphe MicroG 8.0 and later. The patch writes the same names into Maps (GMS_CORE_PACKAGE_NAME). */
    public static final String PACKAGE = "app.morphe.android.gms";
    /** MicroG-RE 7 and older. */
    static final String OLD_PACKAGE = "app.revanced.android.gms";
    /** The version this build is made for, and its page. */
    public static final String VERSION = "8.0.1";
    static final String PAGE = "https://github.com/MorpheApp/MicroG-RE/releases/tag/" + VERSION;
    /** The file on that page for a head unit: ARM64, with a launcher icon (the README names it too). */
    private static final String FILE = "microg-" + VERSION + "-icon-arm64-v8a.apk";
    /** Opens {@link ReportActivity} with the "install Morphe MicroG" dialog. */
    static final String ACTION_MISSING = "app.morphe.extension.mapsautomotive.MICROG_MISSING";
    private static final String TAG = "MorpheGmsCore";
    private static final String PREFERENCES = "morphe_microg", INSTALL = "install";

    private MicroG() {
    }

    // Morphe MicroG is not installed.

    /** As Maps' start asks it (GmsCoreSupportPatch.checkGmsCore). */
    static boolean installed(Context context) {
        try {
            context.getPackageManager().getPackageInfo(PACKAGE, 0);
            return true;
        } catch (PackageManager.NameNotFoundException | RuntimeException error) {
            return false;
        }
    }

    /** From Maps' start (GmsCoreSupportPatch.checkGmsCore): the report screen with the dialog, in place of Maps. */
    public static void openMissing(Activity maps) {
        ReportLog.w(TAG, "Morphe MicroG is not installed; the older MicroG-RE: " + MicroGNotice.installedVersion(maps, OLD_PACKAGE));
        maps.getApplicationContext().startActivity(new Intent(maps, ReportActivity.class).setAction(ACTION_MISSING)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
        // Finished first, or Android opens this screen again once its process is gone.
        maps.finish();
        ReportLog.flush();
        System.exit(0);
    }

    /** On the report screen, which decides in [closed] (either button) whether it closes too. Null when it did not show. */
    static M3.Dialog showMissing(Activity host, Runnable closed) {
        try {
            AppLanguage.Language language = UiDensityPatch.language(host);
            String old = MicroGNotice.installedVersion(host, OLD_PACKAGE);
            M3.Builder builder = new M3.Builder(host)
                    .setTitle(missingTitle(old, language))
                    .setMessage(missingText(old, BydBatteryPatch.isByd(), language))
                    .setCancelable(false)
                    .setPositiveButton(language.text(Text.MICRO_G_CLOSE), (dialog, which) -> closed.run());
            Intent page = new Intent(Intent.ACTION_VIEW, Uri.parse(PAGE)).addCategory(Intent.CATEGORY_BROWSABLE)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            if (ReportPatch.hasBrowser(host, page)) {
                builder.setNeutralButton(language.text(Text.MICRO_G_OPEN_IN_BROWSER), (dialog, which) -> {
                    ReportPatch.openLink(host, page, language.text(Text.MICRO_G_NO_BROWSER_OPENED_IT_DOWNLOAD) + address());
                    closed.run();
                });
            }
            return builder.show();
        } catch (RuntimeException error) {
            ReportLog.w(TAG, "the missing MicroG dialog did not show", error);
            return null;
        }
    }

    private static String address() {
        return PAGE.replaceFirst("^https://", "");
    }

    /**
     * [old]: the installed MicroG-RE 7's version, null without one. Another build under its name counts as none, because
     * Morphe MicroG copies accounts only from an app with its own signing key. Plain Java, as {@link #missingText}.
     */
    static String missingTitle(String old, AppLanguage.Language language) {
        if (old == null) return language.text(Text.MICRO_G_MORPHE_MICROG_IS_NOT_INSTALLED);
        return language.text(Text.MICRO_G_MAPS_NEEDS_THE_NEW_MICROG);
    }

    /** The README's steps for Morphe MicroG, in the same order. */
    static String missingText(String old, boolean byd, AppLanguage.Language language) {
        String[] steps = {
                language.format(old == null ? Text.MICRO_G_INSTALL : Text.MICRO_G_INSTALL_KEEP_OLD, FILE),
                byd ? language.text(Text.MICRO_G_TURN_OFF_IN_BYD_AUTOSTART) : null,
                language.text(old == null ? Text.MICRO_G_OPEN_AND_SIGN_IN : Text.MICRO_G_OPEN_ONCE_TO_COPY_ACCOUNT),
                language.text(Text.MICRO_G_OPEN_MAPS_AGAIN),
        };
        StringBuilder text = new StringBuilder(old == null
                ? language.text(Text.MICRO_G_MAPS_GETS_YOUR_GOOGLE_ACCOUNT_AND_LOCATION)
                : language.format(Text.MICRO_G_THIS_VERSION_OF_MAPS_USES_MORPHE_MICROG, old));
        text.append('\n');
        int number = 0;
        for (String step : steps) {
            if (step != null) text.append('\n').append(++number).append(". ").append(step);
        }
        return text.append("\n\n").append(language.text(Text.MICRO_G_DOWNLOAD)).append(address()).toString();
    }

    // Another MicroG than before.

    /**
     * From the start of the main process (SafeMode.attachBaseContext), before Maps reads its push tokens. The install
     * time tells one MicroG from another: an update keeps it, a new install does not. The first start of a build with
     * this check counts as a change, because the tokens may be MicroG-RE 7's.
     */
    static void dropOldState(Context base) {
        try {
            long installed;
            try {
                installed = base.getPackageManager().getPackageInfo(PACKAGE, 0).firstInstallTime;
            } catch (PackageManager.NameNotFoundException missing) {
                return;
            }
            SharedPreferences own = base.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
            if (own.getLong(INSTALL, 0) == installed) return;
            int tokens = ReportDiagnostics.dropPushTokens(base);
            MicroGReminders.reset(base);
            CarAdb.reset(base);
            // Written after the token store: a process that ends in between does all of this again at its next start.
            own.edit().putLong(INSTALL, installed).apply();
            ReportLog.i(TAG, "a MicroG that Maps has not used before: dropped " + tokens + " push tokens, Maps asks it for new ones");
        } catch (Throwable error) {
            ReportLog.w(TAG, "MicroG change not checked", error);
        }
    }
}
