package app.morphe.extension.mapsautomotive.patches;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import org.json.JSONException;
import org.json.JSONObject;

import java.lang.ref.WeakReference;

import app.morphe.extension.shared.Utils;

/**
 * The song that plays, on the map (patch "Music card", switch "music_card"): its cover, name and artist with previous,
 * play or pause, and next, as one low card at the bottom corner away from Maps' cards, above the speed and battery pill.
 * Off until the owner turns it on in Settings.
 * <p>
 * Only on MapsActivity on the car's main display while Maps is full screen: beside Maps in split screen the music app
 * shows its own. A tap on the cover folds the card to the cover and back, a tap on the name opens the music app. While no
 * app has a song open the card offers the one that played last, with a play button that starts it ({@link MusicPlayer}).
 * Without Android's access, which an update of the car or of Maps may drop, the card asks for it.
 * <p>
 * Android's notification access is needed to see what plays. Head units have no screen to give it to one app, so
 * Settings offers to do it through the car's own ADB ({@link CarAdb}), as for MicroG-RE's battery whitelist, or shows the
 * command.
 * <p>
 * Nothing runs while the switch is off or Maps is not in front. While it is on, the songs come by callbacks, and a tick
 * each second keeps the card in its place beside Maps' own boxes and in Maps' colors.
 */
@SuppressWarnings("unused")
public final class MusicCard {
    static final String TAG = "MorpheMusicCard";
    static final String PREFERENCES = "morphe_music_card";
    private static final String KEY_ON = "on", KEY_FOLDED = "folded";
    private static final String MAPS_ACTIVITY = "com.google.android.maps.MapsActivity";
    private static final long TICK_MS = 1000, BACK_MS = 2000;
    /** The smallest share of the display Maps has while it is full screen (the system's bars take the rest). */
    private static final float FULL_WIDTH = .9f, FULL_HEIGHT = .6f;
    /** The card's largest share of the map's width: a long name is cut short. */
    private static final float MAX_WIDTH = .45f;
    private static final int PICTURE_DP = 64, BUTTON_DP = 56, PAD_DP = 4, TEXT_DP = 184, MIN_TEXT_DP = 88;
    /** The cover's corner radius as a share of its size. */
    static final float PICTURE_RADIUS = 12f / PICTURE_DP;
    private static final Runnable TICK = MusicCard::tick;

    // Main thread.
    private static boolean installed, ticking;
    private static Application application;
    private static Handler main;
    private static WeakReference<Activity> front = new WeakReference<>(null);
    private static int lastTask = -1;
    private static WeakReference<Card> card = new WeakReference<>(null);
    // For the report.
    private static volatile String hidden = "not started", layer, position, cameBack;
    private static volatile boolean shownNow;
    private static volatile int shows, opened;
    private static volatile CarAdb.Attempt asked;

    private MusicCard() {
    }

    /** Injection point: the start of MapsActivity's onCreate. Follows Maps' screens from then on. */
    public static void install(Activity activity) {
        try {
            if (installed || !SafeMode.on(activity, SafeMode.MUSIC_CARD)) return;
            installed = true;
            application = activity.getApplication();
            main = new Handler(Looper.getMainLooper());
            application.registerActivityLifecycleCallbacks(new Lifecycle());
            if (!chosen(activity)) hidden = "switched off";
            ReportLog.i(TAG, "music card " + (chosen(activity) ? "on" : "off in Settings"));
        } catch (Throwable error) {
            ReportLog.w(TAG, "music card not installed", error);
        }
    }

    /** The owner's choice; off until turned on. */
    private static boolean chosen(Context context) {
        try {
            return preferences(context).getBoolean(KEY_ON, false);
        } catch (RuntimeException error) {
            return false;
        }
    }

    private static boolean folded(Context context) {
        return preferences(context).getBoolean(KEY_FOLDED, false);
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE);
    }

    private static final class Lifecycle implements Application.ActivityLifecycleCallbacks {
        @Override
        public void onActivityResumed(Activity activity) {
            if (!isMaps(activity)) return;
            try {
                front = new WeakReference<>(activity);
                lastTask = activity.getTaskId();
                if (chosen(activity)) start();
            } catch (Throwable error) {
                ReportLog.w(TAG, "music card not started", error);
            }
        }

        @Override
        public void onActivityPaused(Activity activity) {
            if (front.get() != activity) return;
            front = new WeakReference<>(null);
            if (ticking) stop("Maps paused");
        }

        @Override
        public void onActivityDestroyed(Activity activity) {
            Card view = card.get();
            if (view != null && view.getContext() == activity) card = new WeakReference<>(null);
        }

        @Override public void onActivityCreated(Activity activity, Bundle state) { }
        @Override public void onActivityStarted(Activity activity) { }
        @Override public void onActivityStopped(Activity activity) { }
        @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) { }
    }

    private static boolean isMaps(Activity activity) {
        return MAPS_ACTIVITY.equals(activity.getClass().getName());
    }

    private static void start() {
        Activity activity = front.get();
        if (ticking || activity == null) return;
        ticking = true;
        MusicPlayer.begin(application, M3.px(activity, PICTURE_DP));
        main.post(TICK);
    }

    private static void stop(String reason) {
        if (ticking) MusicPlayer.end();
        ticking = false;
        main.removeCallbacks(TICK);
        hide(reason);
    }

    // Main thread, each second while the switch is on and MapsActivity is resumed.
    private static void tick() {
        if (!ticking) return;
        main.postDelayed(TICK, TICK_MS);
        show();
    }

    /** From MusicPlayer, main thread: another song, state or app. */
    static void changed() {
        if (ticking) show();
    }

    /** From MapChip after the pill moved, came or went, main thread: the card keeps clear of it. */
    static void pillMoved() {
        if (ticking && shownNow) show();
    }

    /** Why the card is hidden now, or null to show it. */
    private static String hideReason(Activity activity, MusicPlayer.Shown music) {
        if (!SafeMode.on(activity, SafeMode.MUSIC_CARD)) return "safe mode";
        if (music == null) return "no music app yet";
        Display display = activity.getWindowManager().getDefaultDisplay();
        if (display == null || display.getDisplayId() != Display.DEFAULT_DISPLAY) return "other display";
        if (activity.isInPictureInPictureMode()) return "picture in picture";
        View content = activity.findViewById(android.R.id.content);
        if (!(content instanceof FrameLayout) || content.getWidth() == 0) return "no content view";
        // Each time: BYD's screen turns without a new activity.
        DisplayMetrics real = new DisplayMetrics();
        display.getRealMetrics(real);
        if (content.getWidth() < real.widthPixels * FULL_WIDTH || content.getHeight() < real.heightPixels * FULL_HEIGHT) return "not full screen";
        return null;
    }

    private static void show() {
        Activity activity = front.get();
        if (activity == null || activity.isFinishing()) return;
        try {
            MusicPlayer.Shown music = MusicPlayer.shown();
            String reason = hideReason(activity, music);
            if (reason != null) {
                hide(reason);
                return;
            }
            Card view = card.get();
            if (view == null || view.getContext() != activity) {
                view = new Card(activity);
                card = new WeakReference<>(view);
            }
            String now = MapLayer.place(activity, view, activity.findViewById(android.R.id.content),
                    new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT), M3.px(activity, 3));
            if (now == null) {
                hide("no map layer");
                return;
            }
            layer = now;
            view.set(music, folded(activity), MapChip.night(activity), UiDensityPatch.isThai(activity));
            boolean moved = place(activity, view);
            boolean came = view.getVisibility() != View.VISIBLE;
            if (came) {
                view.setVisibility(View.VISIBLE);
                // Again after its layout: the system bars are known only then.
                view.post(MusicCard::pillMoved);
            }
            if (moved || came) view.post(TripProgressBar::pillMoved);
            hidden = null;
            if (!shownNow) {
                shownNow = true;
                shows++;
                ReportLog.i(TAG, "card shown, " + position);
            }
        } catch (Throwable error) {
            hide("failed");
            ReportLog.w(TAG, "card not shown", error);
        }
    }

    private static void hide(String reason) {
        Card view = card.get();
        if (view != null && view.getVisibility() != View.GONE) {
            view.setVisibility(View.GONE);
            view.post(TripProgressBar::pillMoved);
        }
        if (shownNow || !reason.equals(hidden)) ReportLog.i(TAG, "card hidden: " + reason);
        shownNow = false;
        hidden = reason;
    }

    // The bottom corner of the speed and battery pill: above it while it is there, else by its rules. Whether it moved.
    private static boolean place(Activity activity, Card view) {
        boolean right = MapChip.onRight();
        View parent = (View) view.getParent();
        view.limit(Math.round(parent.getWidth() * MAX_WIDTH));
        MapChip.Corner corner = MapChip.corner(activity, view, right, view.width());
        int edge = corner.edge;
        String rule = corner.rule;
        int[] pill = MapChip.inWindow(parent);
        if (pill != null) {
            int[] where = new int[2];
            parent.getLocationInWindow(where);
            int top = pill[0] - where[1], bottom = pill[1] - where[1], above = parent.getHeight() - top + M3.px(activity, 8);
            if (top + bottom > parent.getHeight() && above > edge) {
                edge = above;
                rule = "above_pill";
            }
        }
        String now = (right ? "right " : "left ") + rule;
        if (!now.equals(position)) {
            position = now;
            if (shownNow) ReportLog.i(TAG, "card at the " + now);
        }
        FrameLayout.LayoutParams params = (FrameLayout.LayoutParams) view.getLayoutParams();
        int gravity = Gravity.BOTTOM | (right ? Gravity.RIGHT : Gravity.LEFT), margin = M3.px(activity, 16);
        if (params.gravity == gravity && params.bottomMargin == edge && params.leftMargin == margin && params.rightMargin == margin) return false;
        params.gravity = gravity;
        params.setMargins(margin, margin, margin, edge);
        view.setLayoutParams(params);
        return true;
    }

    /**
     * The card's top and bottom edge in window coordinates while it shows in the same window as [other], else null (the
     * trip bar ends above it). Main thread.
     */
    static int[] inWindow(View other) {
        return MapChip.inWindow(card.get(), other);
    }

    /**
     * From MusicPlayer, main thread: the music app's screen was opened to start it, and it plays. Maps comes back to the
     * front. Android 10 lets an app behind another do that only with "Display over other apps"; else the app's screen
     * stays, and the owner goes back.
     */
    static void comeBack() {
        try {
            if (front.get() != null) {
                cameBack = "in front";
                return;
            }
            ActivityManager activities = application.getSystemService(ActivityManager.class);
            for (ActivityManager.AppTask task : activities.getAppTasks()) {
                if (task.getTaskInfo().taskId != lastTask) continue;
                task.moveToFront();
                main.postDelayed(() -> {
                    cameBack = front.get() != null ? "yes" : "no";
                    ReportLog.i(TAG, "Maps back in front after the music app's screen: " + cameBack);
                }, BACK_MS);
                return;
            }
            cameBack = "no task";
        } catch (Throwable error) {
            cameBack = "failed";
            ReportLog.w(TAG, "Maps not brought back to the front", error);
        }
    }

    // ---- The card ----

    /**
     * One row, 72 dp high in the pill's colors: the cover, the song's name over its artist, and three buttons of 56 dp.
     * Folded, the cover alone. Without an open song: the app's icon and name, and a play button.
     */
    private static final class Card extends LinearLayout {
        private final Activity activity;
        private final GradientDrawable box = new GradientDrawable();
        private final ImageView picture;
        private final LinearLayout texts;
        private final TextView title, artist;
        private final Button previous, play, next;
        private MusicPlayer.Shown shown;
        private boolean folded, night, thai, drawn;
        private int textWidth;

        Card(Activity activity) {
            super(activity);
            this.activity = activity;
            setOrientation(HORIZONTAL);
            setGravity(Gravity.CENTER_VERTICAL);
            int pad = px(PAD_DP);
            setPadding(pad, pad, pad, pad);
            box.setCornerRadius(px(16));
            setBackground(box);
            // A touch beside a button does not reach the map.
            setClickable(true);
            setVisibility(GONE);

            picture = new ImageView(activity);
            picture.setScaleType(ImageView.ScaleType.CENTER_INSIDE);
            picture.setOnClickListener(view -> fold());
            addView(picture, new LayoutParams(px(PICTURE_DP), px(PICTURE_DP)));

            texts = new LinearLayout(activity);
            texts.setOrientation(VERTICAL);
            texts.setGravity(Gravity.CENTER_VERTICAL);
            texts.setPadding(px(12), 0, px(4), 0);
            texts.setOnClickListener(view -> open());
            title = line(17, true);
            artist = line(14, false);
            textWidth = px(TEXT_DP);
            addView(texts, new LayoutParams(textWidth, px(PICTURE_DP)));

            previous = button(Icon.PREVIOUS, MusicPlayer.PREVIOUS);
            play = button(Icon.PLAY, null);
            next = button(Icon.NEXT, MusicPlayer.NEXT);
        }

        private int px(float dp) {
            return M3.px(activity, dp);
        }

        private TextView line(float sp, boolean medium) {
            TextView line = M3.text(activity, sp, 0, medium);
            line.setSingleLine(true);
            line.setEllipsize(TextUtils.TruncateAt.END);
            texts.addView(line, new LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT));
            return line;
        }

        private Button button(int icon, String command) {
            Button button = new Button(activity, icon);
            button.setOnClickListener(view -> {
                if (shown == null) return;
                MusicPlayer.command(command != null ? command : shown.playing ? MusicPlayer.PAUSE : MusicPlayer.PLAY);
            });
            addView(button, new LayoutParams(px(BUTTON_DP), px(PICTURE_DP)));
            return button;
        }

        private void fold() {
            preferences(activity).edit().putBoolean(KEY_FOLDED, !folded).apply();
            ReportLog.i(TAG, folded ? "card unfolded" : "card folded");
            show();
        }

        private void open() {
            if (shown == MusicPlayer.Shown.NO_ACCESS) {
                allow(activity, () -> { });
                return;
            }
            opened++;
            MusicPlayer.openApp(activity);
        }

        /** What to show; views change only where something is new. */
        void set(MusicPlayer.Shown now, boolean fold, boolean isNight, boolean isThai) {
            if (drawn && now == shown && fold == folded && isNight == night && isThai == thai) return;
            boolean colors = !drawn || isNight != night;
            drawn = true;
            shown = now;
            folded = fold;
            night = isNight;
            thai = isThai;
            if (colors) {
                M3.Colors scheme = night ? M3.NIGHT : M3.DAY;
                box.setColor(night ? MapChip.Chip.NIGHT_FILL : MapChip.Chip.DAY_FILL);
                box.setStroke(Math.max(1, px(1)), night ? MapChip.Chip.NIGHT_LINE : MapChip.Chip.DAY_LINE);
                title.setTextColor(night ? MapChip.Chip.NIGHT_TEXT : MapChip.Chip.DAY_TEXT);
                artist.setTextColor(night ? MapChip.Chip.NIGHT_UNIT : MapChip.Chip.DAY_UNIT);
                texts.setBackground(M3.ripple(scheme, null, px(12)));
                for (Button button : new Button[]{previous, play, next}) {
                    button.color(night ? MapChip.Chip.NIGHT_TEXT : MapChip.Chip.DAY_TEXT);
                    button.setBackground(M3.ripple(scheme, null, px(BUTTON_DP / 2f)));
                }
            }
            boolean asks = now == MusicPlayer.Shown.NO_ACCESS;
            String name = asks ? getSettingsTitle(activity) : now.title;
            if (now.picture != null) picture.setImageBitmap(now.picture);
            else picture.setImageDrawable(new Icon(Icon.NOTE, px(32), night ? MapChip.Chip.NIGHT_UNIT : MapChip.Chip.DAY_UNIT));
            title.setText(name);
            String second = asks ? (thai ? "แตะเพื่อให้สิทธิ์อีกครั้ง" : "Tap to allow it again")
                    : now.song ? now.artist : now.starting ? (thai ? "กำลังเปิดเพลง…" : "Starting…")
                    : (thai ? "แตะปุ่มเล่นเพื่อฟังต่อ" : "Tap play to go on");
            artist.setText(second);
            artist.setVisibility(second.isEmpty() ? GONE : VISIBLE);
            play.icon(now.playing ? Icon.PAUSE : Icon.PLAY);
            play.setEnabled(!now.starting);
            previous.setEnabled(now.previous);
            next.setEnabled(now.next);
            texts.setVisibility(folded ? GONE : VISIBLE);
            play.setVisibility(folded || asks ? GONE : VISIBLE);
            previous.setVisibility(folded || !now.song ? GONE : VISIBLE);
            next.setVisibility(folded || !now.song ? GONE : VISIBLE);
            picture.setContentDescription(folded ? (thai ? "ขยายการ์ดเพลง" : "Unfold the music card") : (thai ? "ย่อการ์ดเพลง" : "Fold the music card"));
            texts.setContentDescription(asks ? name + ", " + second : name + (now.artist.isEmpty() ? "" : ", " + now.artist)
                    + (thai ? " แตะเพื่อเปิดแอปเพลง" : ". Opens the music app"));
            play.setContentDescription(now.playing ? (thai ? "หยุดชั่วคราว" : "Pause") : (thai ? "เล่น" : "Play"));
            previous.setContentDescription(thai ? "เพลงก่อนหน้า" : "Previous song");
            next.setContentDescription(thai ? "เพลงถัดไป" : "Next song");
        }

        /** At most [most] px wide: the text gives way. */
        void limit(int most) {
            int rest = px(PICTURE_DP + 2 * PAD_DP + 3 * BUTTON_DP);
            int width = Math.max(px(MIN_TEXT_DP), Math.min(px(TEXT_DP), most - rest));
            if (width == textWidth) return;
            textWidth = width;
            texts.setLayoutParams(new LayoutParams(width, px(PICTURE_DP)));
        }

        /** The width it takes with what it shows now, before its layout too. */
        int width() {
            int width = px(PICTURE_DP) + 2 * px(PAD_DP);
            if (!folded) width += textWidth + px(BUTTON_DP) * (shown == MusicPlayer.Shown.NO_ACCESS ? 0 : shown != null && shown.song ? 3 : 1);
            return width;
        }
    }

    /** A round touch target with one of the card's icons. */
    private static final class Button extends ImageView {
        private int icon, color;

        Button(Context context, int icon) {
            super(context);
            this.icon = icon;
            setScaleType(ScaleType.CENTER);
        }

        void icon(int now) {
            if (icon == now) return;
            icon = now;
            draw();
        }

        void color(int now) {
            color = now;
            draw();
        }

        @Override
        public void setEnabled(boolean enabled) {
            super.setEnabled(enabled);
            setImageAlpha(enabled ? 0xFF : 0x61);
        }

        private void draw() {
            setImageDrawable(new Icon(icon, M3.px(getContext(), 32), color));
        }
    }

    /** The player's icons, drawn in a box of 24. */
    private static final class Icon extends Drawable {
        static final int PLAY = 0, PAUSE = 1, NEXT = 2, PREVIOUS = 3, NOTE = 4;
        private static final float BOX = 24;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();
        private final int size;

        Icon(int kind, int size, int color) {
            this.size = size;
            paint.setColor(color);
            switch (kind) {
                case PLAY:
                    triangle(8, 19, 5, 19);
                    break;
                case PAUSE:
                    path.addRect(6.5f, 5, 10, 19, Path.Direction.CW);
                    path.addRect(14, 5, 17.5f, 19, Path.Direction.CW);
                    break;
                case NEXT:
                    triangle(6, 15, 6, 18);
                    path.addRect(16, 6, 18, 18, Path.Direction.CW);
                    break;
                case PREVIOUS:
                    triangle(18, 9, 6, 18);
                    path.addRect(6, 6, 8, 18, Path.Direction.CW);
                    break;
                default:
                    path.addCircle(9.5f, 17, 3, Path.Direction.CW);
                    path.addRect(11, 4, 12.5f, 17, Path.Direction.CW);
                    path.addRect(11, 4, 17, 7, Path.Direction.CW);
            }
        }

        // From its flat side at [from] to its point at [to], between [top] and [bottom].
        private void triangle(float from, float to, float top, float bottom) {
            path.moveTo(from, top);
            path.lineTo(to, (top + bottom) / 2);
            path.lineTo(from, bottom);
            path.close();
        }

        @Override
        public void draw(Canvas canvas) {
            canvas.save();
            canvas.translate(getBounds().left, getBounds().top);
            canvas.scale(getBounds().width() / BOX, getBounds().height() / BOX);
            canvas.drawPath(path, paint);
            canvas.restore();
        }

        @Override
        public int getIntrinsicWidth() {
            return size;
        }

        @Override
        public int getIntrinsicHeight() {
            return size;
        }

        @Override
        public void setAlpha(int alpha) {
            paint.setAlpha(alpha);
            invalidateSelf();
        }

        @Override
        public void setColorFilter(ColorFilter filter) {
            paint.setColorFilter(filter);
        }

        @Override
        public int getOpacity() {
            return PixelFormat.TRANSLUCENT;
        }
    }

    // ---- Settings row ----

    /** Injection point: the row title. */
    public static String getSettingsTitle(Context context) {
        return UiDensityPatch.isThai(context) ? "การ์ดเพลง" : "Music card";
    }

    /** Injection point: the row subtitle. */
    public static String getSettingsSummary(Context context) {
        boolean thai = UiDensityPatch.isThai(context);
        if (!SafeMode.on(context, SafeMode.MUSIC_CARD)) return offForNow(context, thai);
        if (!chosen(context)) return thai ? "ปิดอยู่" : "Off";
        if (Boolean.FALSE.equals(MusicPlayer.access())) return thai ? "ต้องให้สิทธิ์อีกครั้ง" : "Needs permission again";
        return thai ? "เพลงที่กำลังเล่นบนแผนที่" : "The song that plays, on the map";
    }

    private static String offForNow(Context context, boolean thai) {
        return (thai ? "ปิดชั่วคราว (เปิดคืนใน " : "Off for now (back on in ") + ReportPatch.reportPlace(context, UiDensityPatch.language(context)) + ")";
    }

    /** Injection point: the row's click action. */
    public static Runnable getSettingsAction(Context context, View container) {
        String[] subtitle = {getSettingsSummary(context)};
        return () -> {
            Activity activity = UiDensityPatch.findActivity(context);
            if (activity == null && container != null) activity = UiDensityPatch.findActivity(container.getContext());
            if (activity == null || activity.isFinishing()) {
                ReportLog.w(TAG, "no activity for the music card's settings: " + context);
                return;
            }
            new Settings(activity, container, subtitle).dialog.show();
        };
    }

    /** The row's dialog: the switch, and what the card does. */
    private static final class Settings {
        final M3.Dialog dialog;
        private final Activity host;
        private final boolean thai;
        private final M3.Switch toggle;
        private final TextView status;

        Settings(Activity host, View container, String[] subtitle) {
            this.host = host;
            thai = UiDensityPatch.isThai(host);
            M3.Builder builder = new M3.Builder(host).setTitle(getSettingsTitle(host));
            Context themed = builder.getContext();
            M3.Colors colors = builder.colors();

            LinearLayout row = new LinearLayout(themed);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setMinimumHeight(M3.px(themed, 64));
            row.setPadding(M3.px(themed, 24), M3.px(themed, 8), M3.px(themed, 24), M3.px(themed, 8));
            M3.selectable(row, colors);
            LinearLayout texts = new LinearLayout(themed);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView title = M3.text(themed, 18, colors.onSurface, false);
            title.setText(thai ? "แสดงเพลงบนแผนที่" : "Show the song on the map");
            texts.addView(title);
            status = M3.text(themed, 14, colors.onSurfaceVariant, false);
            status.setLineSpacing(0, 1.2f);
            texts.addView(status);
            row.addView(texts, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
            toggle = new M3.Switch(themed, colors);
            toggle.setClickable(false);
            toggle.setFocusable(false);
            row.addView(toggle, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            row.setOnClickListener(view -> {
                if (toggle.isChecked()) turn(host, false, this::update);
                else allow(host, this::update);
            });

            TextView help = M3.text(themed, 14, colors.onSurfaceVariant, false);
            help.setLineSpacing(0, 1.2f);
            help.setPadding(M3.px(themed, 24), M3.px(themed, 8), M3.px(themed, 24), M3.px(themed, 8));
            help.setText(thai ? "แตะรูปเพื่อย่อหรือขยายการ์ด แตะชื่อเพลงเพื่อเปิดแอปเพลง ตอนยังไม่มีเพลงเล่น เช่นหลังสตาร์ทรถ ปุ่มเล่นจะเปิดเพลงในแอปที่เล่นล่าสุด"
                    : "Tap the picture to fold or unfold the card, and the song's name to open the music app. While nothing"
                    + " plays, such as after starting the car, the play button starts the app that played last.");

            LinearLayout content = new LinearLayout(themed);
            content.setOrientation(LinearLayout.VERTICAL);
            content.addView(row);
            content.addView(help);
            ScrollView scroll = new ScrollView(themed);
            scroll.addView(content);
            update();
            dialog = builder.setView(scroll)
                    .setPositiveButton(thai ? "ปิดหน้าต่าง" : "Close", null)
                    .setOnDismissListener(closed -> {
                        // Maps keeps its Settings screen, so the row's subtitle is changed in place.
                        String now = getSettingsSummary(host);
                        View name = PositionArrow.findText(container != null ? container : host.getWindow().getDecorView(), getSettingsTitle(host));
                        TextView below = ZoomButtons.subtitleBeside(name, subtitle[0]);
                        if (below == null) return;
                        below.setText(now);
                        subtitle[0] = now;
                    })
                    .create();
        }

        private void update() {
            boolean can = SafeMode.on(host, SafeMode.MUSIC_CARD) && installed;
            boolean on = chosen(host) && !Boolean.FALSE.equals(MusicPlayer.access());
            toggle.setChecked(on);
            toggle.setEnabled(can);
            ((View) toggle.getParent()).setEnabled(can);
            boolean right = MapChip.onRight();
            if (!can) status.setText(offForNow(host, thai));
            else if (on) status.setText(thai ? "มุมล่าง" + (right ? "ขวา" : "ซ้าย") + " เมื่อ Maps เต็มจอ" : "Bottom " + (right ? "right" : "left") + ", while Maps is full screen");
            else if (chosen(host)) status.setText(thai ? "ต้องให้สิทธิ์อีกครั้ง" : "Needs permission again");
            else status.setText(thai ? "ปิดอยู่" : "Off");
        }
    }

    // Main thread.
    private static void turn(Activity host, boolean on, Runnable done) {
        preferences(host).edit().putBoolean(KEY_ON, on).apply();
        ReportLog.i(TAG, "music card turned " + (on ? "on" : "off"));
        stop("switched off");
        if (on) start();
        ReportBuilder.saveSnapshot(host.getApplicationContext(), true);
        done.run();
    }

    // Main thread: on at once when Android gives the sessions, else the owner gives the access first.
    private static void allow(Activity host, Runnable done) {
        Context app = host.getApplicationContext();
        Utils.runOnBackgroundThread(() -> {
            boolean allowed = MusicPlayer.allowed(app), carAdb = !allowed && CarAdb.portOpen();
            main.post(() -> {
                if (host.isFinishing() || host.isDestroyed()) return;
                if (allowed) turn(host, true, done);
                else ask(host, carAdb, done);
            });
        });
    }

    /** The command that gives the access; no Android screen offers it for a service that is switched off. */
    private static String command(Context context) {
        return "cmd notification allow_listener " + MusicPlayer.component(context).flattenToString();
    }

    private static void ask(Activity host, boolean carAdb, Runnable done) {
        boolean thai = UiDensityPatch.isThai(host), on = chosen(host);
        Context app = host.getApplicationContext();
        String command = command(host), adbCommand = "adb shell " + command;
        String why = thai ? "Maps ต้องได้สิทธิ์ดูเพลงที่กำลังเล่นก่อน Android เรียกสิทธิ์นี้ว่า การเข้าถึงการแจ้งเตือน Maps ใช้กับการ์ดเพลงเท่านั้น และไม่อ่านการแจ้งเตือนของคุณ"
                : "Maps first needs permission to see what plays. Android calls it notification access. Maps uses it for this card"
                + " only and does not read your notifications.";
        ReportLog.i(TAG, "asking for the access, the car's ADB " + (carAdb ? "answers" : "is closed"));
        try {
            M3.Builder builder = new M3.Builder(host).setTitle(getSettingsTitle(host));
            if (carAdb) {
                builder.setMessage(why + (thai ? "\n\nกด ทำให้เลย เมื่อ Android ถามเรื่องการแก้ไขข้อบกพร่องผ่าน USB ให้ติ๊ก อนุญาตเสมอ แล้วกด อนุญาต"
                                : "\n\nTap Do it now. When Android asks \"Allow USB debugging?\", tick \"Always allow\" and tap Allow."))
                        .setPositiveButton(thai ? "ทำให้เลย" : "Do it now", (dialog, which) -> CarAdb.run(host, new CarAdb.Job("music access",
                                command, adbCommand, () -> MusicPlayer.allowed(app), getSettingsTitle(host),
                                thai ? "เรียบร้อย การ์ดเพลงเปิดแล้ว ถ้ายังไม่เห็นการ์ด ให้เปิดเพลงหนึ่งครั้ง"
                                        : "Done. The music card is on. If you do not see it yet, play a song once.",
                                thai ? "Maps ยังไม่ได้สิทธิ์ดูเพลง" : "Maps does not have the permission yet.",
                                thai ? "เปิดการ์ดเพลงใน Settings เพื่อลองใหม่" : "To retry, turn the music card on in Settings"), null, attempt -> {
                            asked = attempt;
                            if (attempt.done) turn(host, true, done);
                            else ReportBuilder.saveSnapshot(app, true);
                        }));
                if (!on) builder.setNegativeButton(thai ? "ไว้ทีหลัง" : "Later", null);
            } else {
                builder.setMessage(why + (thai ? "\n\nสั่งครั้งเดียวผ่าน ADB แล้วเปิดสวิตช์นี้อีกครั้ง:\n" : "\n\nRun this once over ADB, then turn the switch on again:\n") + adbCommand)
                        .setPositiveButton(thai ? "ตกลง" : "OK", null);
            }
            // The card was on and lost its access.
            if (on) builder.setNegativeButton(thai ? "ปิดการ์ดเพลง" : "Turn the card off", (dialog, which) -> turn(host, false, done));
            builder.show();
        } catch (RuntimeException error) {
            ReportLog.w(TAG, "the access was not asked for", error);
        }
    }

    /** For the problem report (main process). No song names. */
    static JSONObject report(Context context) throws JSONException {
        String reason = hidden, where = position, how = layer, back = cameBack;
        CarAdb.Attempt attempt = asked;
        JSONObject json = new JSONObject()
                .put("on", chosen(context))
                .put("installed", installed)
                .put("shown", shownNow)
                .put("hidden", reason != null ? reason : JSONObject.NULL)
                .put("shows", shows)
                .put("folded", folded(context))
                .put("layer", how != null ? how : JSONObject.NULL)
                .put("position", where != null ? where : JSONObject.NULL)
                .put("app_opened", opened)
                .put("back_in_front", back != null ? back : JSONObject.NULL)
                .put("asked", attempt == null ? JSONObject.NULL : new JSONObject()
                        .put("result", attempt.result)
                        .put("auth", attempt.auth)
                        .put("reconnects", attempt.reconnects)
                        .put("output", attempt.output.length() <= 200 ? attempt.output : attempt.output.substring(0, 200)));
        MusicPlayer.report(json, context);
        return json;
    }
}
