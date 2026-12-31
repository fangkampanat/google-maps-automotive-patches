package app.morphe.extension.mapsautomotive.patches;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.Context;
import android.content.Intent;
import android.graphics.drawable.Icon;

/**
 * The notification that leads to the problem report without Maps' Settings: after a crash (posted by
 * the crash handler before the process ends) and at each start in safe mode. One notification at a
 * time, silent and without heads-up, because the car may be moving; tapping it opens
 * {@link ReportActivity}. Removed once a report is queued.
 */
final class ReportNotice {
    private static final String CHANNEL = "morphe_problems";
    private static final int ID = 0x4D43;

    private ReportNotice() {
    }

    static void crash(Context context, boolean safeModeStarts) {
        AppLanguage.Language language = UiDensityPatch.language(context);
        post(context, language.text(Text.REPORT_NOTICE_THE_APP_CLOSED_UNEXPECTEDLY), safeModeStarts
                ? language.text(Text.REPORT_NOTICE_IT_CRASHED_TWICE_IN_MINUTES_SO_IT)
                : language.text(Text.REPORT_NOTICE_TAP_TO_SEND_A_PROBLEM_REPORT_YOU));
    }

    static void safeMode(Context context) {
        AppLanguage.Language language = UiDensityPatch.language(context);
        post(context, language.text(Text.REPORT_NOTICE_SAFE_MODE_IS_ON), language
                .text(Text.REPORT_NOTICE_EXTRA_FEATURES_ARE_OFF_AFTER_CRASHES_TAP));
    }

    static void cancel(Context context) {
        try {
            NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager != null) manager.cancel(ID);
        } catch (RuntimeException error) {
            ReportLog.w(ReportPatch.TAG, "notification not removed", error);
        }
    }

    private static void post(Context context, String title, String text) {
        try {
            NotificationManager manager = (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
            if (manager == null) return;
            AppLanguage.Language language = UiDensityPatch.language(context);
            NotificationChannel channel = new NotificationChannel(CHANNEL,
                    language.text(Text.REPORT_NOTICE_APP_PROBLEMS), NotificationManager.IMPORTANCE_DEFAULT);
            channel.setSound(null, null);
            channel.enableVibration(false);
            manager.createNotificationChannel(channel);
            Intent open = new Intent(context, ReportActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            PendingIntent tap = PendingIntent.getActivity(context, 0, open,
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            Notification notification = new Notification.Builder(context, CHANNEL)
                    .setSmallIcon(Icon.createWithResource("android", android.R.drawable.stat_notify_error))
                    .setContentTitle(title)
                    .setContentText(text)
                    .setStyle(new Notification.BigTextStyle().bigText(text))
                    .setCategory(Notification.CATEGORY_ERROR)
                    .setContentIntent(tap)
                    .setAutoCancel(true)
                    .build();
            manager.notify(ID, notification);
        } catch (RuntimeException error) {
            ReportLog.w(ReportPatch.TAG, "notification not posted", error);
        }
    }
}
