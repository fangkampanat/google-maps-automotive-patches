package app.morphe.extension.mapsautomotive.patches;

import android.accounts.Account;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;

/**
 * The Google account Maps uses, chosen from outside (for example another app that keeps a profile per driver).
 * <p>
 * The car build of Maps signs in with the first Google account it can see ("In eGMM we should always
 * have 0 or 1 accounts" in LoginControllerImpl.chooseAccount) and has no account switcher. Two hooks:
 * <ul>
 *   <li>The login controller registers itself when it is created ({@link #setController}), so a switch
 *   can call its own "sign in with this account" method (the phone build's switch path).</li>
 *   <li>The startup choice asks {@link #preferredFirst} to move the preferred account to the front of
 *   the list, so the choice survives a restart; without a choice the list is unchanged.</li>
 * </ul>
 * The broadcast {@link #ACTION} with the string extra {@link #EXTRA_ACCOUNT} (an e-mail; empty clears
 * the choice) saves the choice and switches at once when Maps is running. Two receivers take it:
 * {@link Receiver} for apps signed with Maps' key, {@link ShellReceiver} for the shell
 * (adb, or a process running as the shell user).
 */
public final class MapsAccount {
    public static final String TAG = "MapsAccount";
    public static final String ACTION = "app.morphe.mapsautomotive.SWITCH_ACCOUNT";
    public static final String EXTRA_ACCOUNT = "account";
    private static final String PREFS = "morphe_maps_account";
    private static final String KEY_PREFERRED = "preferred";

    private static volatile Object controller;
    private static volatile Context appContext;

    private MapsAccount() {
    }

    /** Called at the end of the login controller's constructor. */
    public static void setController(Object loginController) {
        controller = loginController;
        Log.i(TAG, "login controller " + (loginController == null ? "null" : loginController.getClass().getName()));
    }

    /**
     * Startup choice: the account list with the preferred account first, when it is in the list.
     * Never throws; returns the list unchanged on any doubt.
     */
    public static List<?> preferredFirst(List<?> accounts) {
        try {
            String preferred = preferred(null);
            if (preferred == null || preferred.isEmpty() || accounts == null || accounts.size() < 2) return accounts;
            for (int i = 0; i < accounts.size(); i++) {
                if (preferred.equalsIgnoreCase(accountName(accounts.get(i)))) {
                    if (i == 0) return accounts;
                    List<Object> out = new ArrayList<>(accounts);
                    out.add(0, out.remove(i));
                    Log.i(TAG, "startup account: preferred " + preferred);
                    return out;
                }
            }
            Log.w(TAG, "preferred account " + preferred + " is not on this device; first account kept");
        } catch (Throwable t) {
            Log.w(TAG, "preferredFirst failed: " + t);
        }
        return accounts;
    }

    /** Startup choice for a concrete list type: the preferred entry instead of element 0, when present. */
    public static Object preferredOf(List<?> accounts, Object first) {
        try {
            String preferred = preferred(null);
            if (preferred == null || preferred.isEmpty() || accounts == null) return first;
            for (Object entry : accounts) {
                if (preferred.equalsIgnoreCase(accountName(entry))) {
                    if (entry != first) Log.i(TAG, "startup account: preferred " + preferred);
                    return entry;
                }
            }
            Log.w(TAG, "preferred account " + preferred + " is not on this device; first account kept");
        } catch (Throwable t) {
            Log.w(TAG, "preferredOf failed: " + t);
        }
        return first;
    }

    /** Saves the choice and, when Maps' login controller exists, signs in with that account now. */
    public static String switchTo(Context context, String account) {
        String name = account == null ? "" : account.trim();
        SharedPreferences prefs = prefs(context);
        if (prefs == null) return "no preferences";
        prefs.edit().putString(KEY_PREFERRED, name).apply();
        if (name.isEmpty()) return "choice cleared; the first account applies at the next start";
        Object c = controller;
        if (c == null) return "saved; Maps applies it when it starts";
        try {
            Method signIn = signInMethod(c.getClass());
            if (signIn == null) return "saved; sign-in method not found, applies at the next start";
            Class<?> callbackType = signIn.getParameterTypes()[1];
            Object callback = Proxy.newProxyInstance(callbackType.getClassLoader(), new Class<?>[]{callbackType},
                    (proxy, method, args) -> {
                        Log.i(TAG, "sign-in " + name + ": " + method.getName()
                                + (args == null ? "" : java.util.Arrays.toString(args)));
                        return null;
                    });
            signIn.invoke(c, name, callback);
            return "switching to " + name;
        } catch (Throwable t) {
            Log.w(TAG, "switch to " + name + " failed: " + t);
            return "saved; switch failed (" + t.getClass().getSimpleName() + "), applies at the next start";
        }
    }

    /** The controller's public (String, callback)V method, the callback an interface of ()V and (Z)V. */
    static Method signInMethod(Class<?> type) {
        for (Method m : type.getMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getReturnType() != void.class || p.length != 2 || p[0] != String.class || !p[1].isInterface()) continue;
            Method[] cb = p[1].getDeclaredMethods();
            if (cb.length != 2) continue;
            boolean hasNone = false, hasBoolean = false;
            for (Method x : cb) {
                if (x.getParameterTypes().length == 0) hasNone = true;
                else if (x.getParameterTypes().length == 1 && x.getParameterTypes()[0] == boolean.class) hasBoolean = true;
            }
            if (hasNone && hasBoolean) return m;
        }
        return null;
    }

    /** An entry of Maps' account list: its first android.accounts.Account field, else a String with "@". */
    static String accountName(Object entry) {
        if (entry == null) return null;
        if (entry instanceof Account) return ((Account) entry).name;
        for (Class<?> c = entry.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    Object v = f.get(entry);
                    if (v instanceof Account) return ((Account) v).name;
                    if (v instanceof String && ((String) v).contains("@")) return (String) v;
                } catch (Throwable ignored) {
                }
            }
        }
        return null;
    }

    static String preferred(Context context) {
        SharedPreferences prefs = prefs(context);
        return prefs == null ? null : prefs.getString(KEY_PREFERRED, null);
    }

    private static SharedPreferences prefs(Context context) {
        Context c = context != null ? context.getApplicationContext() : appContext;
        if (c == null) c = currentApplication();
        if (c == null) return null;
        appContext = c;
        return c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static Context currentApplication() {
        try {
            return (Context) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static void handle(Context context, Intent intent, BroadcastReceiver receiver) {
        if (!ACTION.equals(intent.getAction())) return;
        String account = intent.getStringExtra(EXTRA_ACCOUNT);
        BroadcastReceiver.PendingResult pending = receiver.goAsync();
        new Handler(Looper.getMainLooper()).post(() -> {
            String result = switchTo(context, account);
            Log.i(TAG, "switch request " + account + " -> " + result);
            pending.setResultData(result);
            pending.finish();
        });
    }

    /** For apps signed with Maps' key. */
    public static final class Receiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            handle(context, intent, this);
        }
    }

    /** For the shell (adb, or a process running as the shell user), which holds android.permission.DUMP. */
    public static final class ShellReceiver extends BroadcastReceiver {
        @Override
        public void onReceive(Context context, Intent intent) {
            handle(context, intent, this);
        }
    }
}
