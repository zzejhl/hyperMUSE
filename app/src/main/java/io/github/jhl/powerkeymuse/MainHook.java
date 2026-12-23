package io.github.jhl.powerkeymuse;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.UserHandle;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicBoolean;

import de.robv.android.xposed.IXposedHookLoadPackage;
import de.robv.android.xposed.XC_MethodHook;
import de.robv.android.xposed.XposedBridge;
import de.robv.android.xposed.XSharedPreferences;
import de.robv.android.xposed.XposedHelpers;
import de.robv.android.xposed.callbacks.XC_LoadPackage;

/**
 * PowerKey Muse: on Xiaomi HyperOS, replace the "long-press power key ->
 * launch voice assistant (XiaoAi)" action with launching the Muse app
 * (com.facebook.aura).
 *
 * Hook point: com.miui.server.input.util.ShortCutActionsUtils, the single
 * dispatch point for shortcut actions in system_server. We prefer its
 * private launchVoiceAssistant(String, Bundle) method and fall back to
 * triggerFunction(...) if that method disappears in a future ROM.
 *
 * Safety properties:
 *  - Only the long-press-power-key source is intercepted; every other
 *    shortcut (AI key, keyboard, gestures) is left untouched.
 *  - Any failure returns control to the original method (XiaoAi).
 *  - No network, no shell commands, no data collection. The only action
 *    taken is starting the Muse app's launcher activity.
 *  - Kill switch without reboot:
 *      su -c 'setprop persist.sys.powerkeymuse.enable 0'
 *    Set it back to 1 to re-enable.
 */
public class MainHook implements IXposedHookLoadPackage {

    private static final String TAG = "PowerKeyMuse: ";
    private static final String SHORTCUT_CLASS =
            "com.miui.server.input.util.ShortCutActionsUtils";
    private static final String FUNCTION_VOICE_ASSISTANT = "launch_voice_assistant";
    private static final String SOURCE_LONG_PRESS_POWER = "long_press_power_key";
    private static final String SOURCE_IMPERCEPTIBLE_POWER = "imperceptible_press_power_key";
    private static final String SOURCE_DOUBLE_CLICK_POWER = "double_click_power_key";
    private static final String MODULE_PACKAGE = "io.github.jhl.powerkeymuse";
    private static final String EXTRA_LONG_PRESS_FUNCTION = "extra_long_press_power_function";
    private static final String EXTRA_POWER_GUIDE = "powerGuide";
    private static final String ACTION_POWER_UP = "power_up";
    private static final String MUSE_PACKAGE = "com.facebook.aura";
    private static final long DEBOUNCE_MS = 700L;

    /** Whether the current long press was taken over (to swallow key-up). */
    private static final AtomicBoolean sTakenOver = new AtomicBoolean(false);
    private static volatile long sLastLaunch;
    private static volatile long sLastDoubleLaunch;

    @Override
    public void handleLoadPackage(XC_LoadPackage.LoadPackageParam lpparam) {
        // system_server runs under the "android" package.
        if (!"android".equals(lpparam.packageName)) return;
        try {
            install(lpparam.classLoader);
        } catch (Throwable t) {
            log("install failed, module idle", t);
        }
    }

    private static void install(ClassLoader cl) {
        Class<?> clazz = XposedHelpers.findClassIfExists(SHORTCUT_CLASS, cl);
        if (clazz == null) {
            log(SHORTCUT_CLASS + " not found (not HyperOS?) - module idle");
            return;
        }

        Method launch = findBooleanMethod(clazz, "launchVoiceAssistant",
                String.class, Bundle.class);
        final boolean hasLaunchHook = launch != null;
        if (hasLaunchHook) {
            XposedBridge.hookMethod(launch, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        Boolean r = decide(param.thisObject,
                                (String) param.args[0], (Bundle) param.args[1]);
                        if (r != null) param.setResult(r);
                    } catch (Throwable t) {
                        log("hook error, falling back to original", t);
                    }
                }
            });
            log("hooked launchVoiceAssistant");
        }

        // triggerFunction: handles double-click (always) and, only when
        // launchVoiceAssistant is missing, the long-press fallback. When
        // the launch hook exists we ignore voice-assistant calls here so
        // one long press is never processed twice.
        Method trigger = findBooleanMethod(clazz, "triggerFunction",
                String.class, String.class, Bundle.class, boolean.class, String.class);
        if (trigger == null) {
            trigger = findBooleanMethod(clazz, "triggerFunction",
                    String.class, String.class, Bundle.class, boolean.class);
        }
        if (trigger == null) {
            if (!hasLaunchHook) {
                log("no known hook point in " + SHORTCUT_CLASS + " - module idle");
            } else {
                log("triggerFunction not found - double-click unavailable");
            }
            return;
        }
        XposedBridge.hookMethod(trigger, new XC_MethodHook() {
            @Override
            protected void beforeHookedMethod(MethodHookParam param) {
                try {
                    String function = (String) param.args[0];
                    String source = (String) param.args[1];
                    Bundle extra = (Bundle) param.args[2];
                    if (SOURCE_DOUBLE_CLICK_POWER.equals(source)) {
                        Boolean r = decideDoubleClick(param.thisObject);
                        if (r != null) param.setResult(r);
                        return;
                    }
                    if (!hasLaunchHook
                            && FUNCTION_VOICE_ASSISTANT.equals(function)) {
                        Boolean r = decide(param.thisObject, source, extra);
                        if (r != null) param.setResult(r);
                    }
                } catch (Throwable t) {
                    log("hook error, falling back to original", t);
                }
            }
        });
        log(hasLaunchHook
                ? "hooked triggerFunction (double-click)"
                : "launchVoiceAssistant missing, hooked triggerFunction fallback");
        if (hasLaunchHook) {
            // Prevent ART inlining the private method into its caller.
            deoptimize(clazz, "triggerFunction");
        }
    }

    /**
     * @return null to run the original method (XiaoAi), TRUE if handled here.
     */
    private static Boolean decide(Object thiz, String source, Bundle extra) {
        if (!enabled()) return null;

        if (SOURCE_LONG_PRESS_POWER.equals(source)) {
            String fn = extra != null ? extra.getString(EXTRA_LONG_PRESS_FUNCTION) : null;
            // Key-up notification ("hold to talk" release): swallow it only
            // if we took over this press, otherwise XiaoAi would pop up.
            if (ACTION_POWER_UP.equals(fn)) {
                return sTakenOver.getAndSet(false) ? Boolean.TRUE : null;
            }
            // System guide popup when the user has not configured the key.
            if (extra != null && extra.getBoolean(EXTRA_POWER_GUIDE, false)) {
                return null;
            }
            boolean ok = launchMuse(contextOf(thiz));
            sTakenOver.set(ok);
            return ok ? Boolean.TRUE : null;
        }

        if (SOURCE_IMPERCEPTIBLE_POWER.equals(source)) {
            return launchMuse(contextOf(thiz)) ? Boolean.TRUE : null;
        }

        return null;
    }

    /**
     * Double-click power key: launch the app chosen in MainActivity.
     * @return null to run the original function (nothing chosen, kill
     *         switch off, or launch failed), TRUE if handled here.
     */
    private static Boolean decideDoubleClick(Object thiz) {
        if (!enabled()) return null;
        String pkg = doubleClickPackage();
        if (pkg == null || pkg.isEmpty()) return null;
        return launchPackage(contextOf(thiz), pkg) ? Boolean.TRUE : null;
    }

    private static String doubleClickPackage() {
        try {
            XSharedPreferences prefs =
                    new XSharedPreferences(MODULE_PACKAGE, MainActivity.PREFS_NAME);
            prefs.reload();
            return prefs.getString(MainActivity.KEY_DOUBLE_PACKAGE, null);
        } catch (Throwable t) {
            log("reading double-click prefs failed", t);
            return null;
        }
    }

    private static boolean launchPackage(Context ctx, String pkg) {
        if (ctx == null) {
            log("no context, falling back");
            return false;
        }
        long now = SystemClock.uptimeMillis();
        if (now - sLastDoubleLaunch < DEBOUNCE_MS) return true;
        long ident = Binder.clearCallingIdentity();
        try {
            Intent intent = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            if (intent == null) {
                log("double-click app not installed/enabled: " + pkg
                        + ", falling back");
                return false;
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            startAsCurrentUser(ctx, intent);
            sLastDoubleLaunch = now;
            log("double-click launched " + pkg);
            return true;
        } catch (Throwable t) {
            log("double-click launch failed, falling back", t);
            return false;
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    private static boolean launchMuse(Context ctx) {
        if (ctx == null) {
            log("no context, falling back");
            return false;
        }
        long now = SystemClock.uptimeMillis();
        if (now - sLastLaunch < DEBOUNCE_MS) return true;

        long ident = Binder.clearCallingIdentity();
        try {
            // Overlay invocation was tried in 1.6-1.9 (ACTION_ASSIST,
            // showSessionLocked, SearchManager.launchAssist): on
            // HyperOS 4 the assistant session only renders over the
            // Muse app itself, other apps get vibration only. Reverted
            // to opening the Muse app, which works everywhere.
            PackageManager pm = ctx.getPackageManager();
            Intent intent = pm.getLaunchIntentForPackage(MUSE_PACKAGE);
            if (intent == null) {
                log("Muse app not installed/enabled, falling back");
                return false;
            }
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);

            boolean locked = false;
            try {
                KeyguardManager km = ctx.getSystemService(KeyguardManager.class);
                locked = km != null && km.isKeyguardLocked();
            } catch (Throwable ignored) {
            }

            boolean assist = Intent.ACTION_ASSIST.equals(intent.getAction());
            try {
                startAsCurrentUser(ctx, intent);
            } catch (Throwable t) {
                if (!assist) throw t;
                log("ACTION_ASSIST start failed, retrying with launcher", t);
                Intent launcher = pm.getLaunchIntentForPackage(MUSE_PACKAGE);
                if (launcher == null) throw t;
                launcher.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                        | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
                startAsCurrentUser(ctx, launcher);
                assist = false;
            }
            sLastLaunch = now;
            log("launched Muse " + (assist ? "(assist overlay)" : "(app)")
                    + (locked ? " (keyguard locked)" : ""));
            if (locked) requestUnlockPrompt();
            return true;
        } catch (Throwable t) {
            log("launch Muse failed, falling back", t);
            return false;
        } finally {
            Binder.restoreCallingIdentity(ident);
        }
    }

    /**
     * IVoiceInteractionManagerService.showSession via reflection (hidden
     * API, but we run inside system_server). Flags: SHOW_WITH_ASSIST (1)
     * | SHOW_WITH_SCREENSHOT (2) | SHOW_SOURCE_ASSIST_GESTURE (4).
     * @return true if the system accepted the session request.
     */
    /**
     * Canonical system route: SearchManager.launchAssist -> SystemUI
     * AssistManager -> default assistant session with preview panel.
     * invocation_type 1 = long-press home / assist gesture.
     */
    private static boolean launchAssist(Context ctx) {
        try {
            Object sm = ctx.getSystemService(Context.SEARCH_SERVICE);
            if (sm == null) return false;
            Bundle args = new Bundle();
            args.putInt("invocation_type", 1);
            args.putLong("invocation_time_ms", SystemClock.elapsedRealtime());
            Method m = sm.getClass().getMethod("launchAssist", Bundle.class);
            m.invoke(sm, args);
            log("launchAssist invoked");
            return true;
        } catch (Throwable t) {
            Throwable cause = t instanceof java.lang.reflect.InvocationTargetException
                    && ((java.lang.reflect.InvocationTargetException) t).getCause() != null
                    ? ((java.lang.reflect.InvocationTargetException) t).getCause() : t;
            log("launchAssist failed", cause);
            return false;
        }
    }

    private static boolean showAssistantSession() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Object binder = sm.getMethod("getService", String.class)
                    .invoke(null, "voiceinteraction");
            if (binder == null) {
                log("voiceinteraction service not found");
                return false;
            }
            Bundle args = new Bundle();
            args.putInt("invocation_type", 1);
            args.putLong("invocation_time_ms", SystemClock.elapsedRealtime());
            int flags = 1 | 2 | 4;

            // The binder showSession() is guarded by
            // enforceIsCurrentVoiceInteractionService(), so only the
            // assistant app itself may call it. But we run inside
            // system_server, in the same process as the service: reach
            // the impl object directly and call showSessionLocked(),
            // exactly what the binder stub does after its check.
            Object impl = null;
            try {
                impl = XposedHelpers.getObjectField(binder, "mImpl");
            } catch (Throwable t) {
                log("mImpl field not reachable: " + t);
            }
            if (impl != null) {
                Method locked = null;
                for (Method m : impl.getClass().getDeclaredMethods()) {
                    if (!"showSessionLocked".equals(m.getName())) continue;
                    Class<?>[] p = m.getParameterTypes();
                    if (p.length >= 2 && p[0] == Bundle.class && p[1] == int.class) {
                        locked = m;
                        break;
                    }
                }
                if (locked != null) {
                    locked.setAccessible(true);
                    Class<?>[] p = locked.getParameterTypes();
                    Object[] call = new Object[p.length];
                    call[0] = args;
                    call[1] = flags;
                    for (int i = 2; i < p.length; i++) call[i] = null;
                    Object r;
                    synchronized (binder) {
                        r = locked.invoke(impl, call);
                    }
                    boolean ok = !(r instanceof Boolean) || (Boolean) r;
                    log("showSessionLocked -> " + r);
                    return ok;
                }
                log("showSessionLocked method not found");
            }
            return false;
        } catch (Throwable t) {
            Throwable cause = t instanceof java.lang.reflect.InvocationTargetException
                    && ((java.lang.reflect.InvocationTargetException) t).getCause() != null
                    ? ((java.lang.reflect.InvocationTargetException) t).getCause() : t;
            log("showSession failed, falling back to activity", cause);
            return false;
        }
    }

    private static void startAsCurrentUser(Context ctx, Intent intent) throws Throwable {
        int userId = 0;
        try {
            Object r = Class.forName("android.app.ActivityManager")
                    .getMethod("getCurrentUser").invoke(null);
            if (r instanceof Integer) userId = (Integer) r;
        } catch (Throwable ignored) {
        }
        try {
            UserHandle handle;
            try {
                handle = (UserHandle) UserHandle.class
                        .getMethod("of", int.class).invoke(null, userId);
            } catch (NoSuchMethodException e) {
                handle = (UserHandle) UserHandle.class.getField("CURRENT").get(null);
            }
            Method m = Context.class.getMethod(
                    "startActivityAsUser", Intent.class, UserHandle.class);
            m.invoke(ctx, intent, handle);
        } catch (java.lang.reflect.InvocationTargetException e) {
            throw e.getCause() != null ? e.getCause() : e;
        }
    }

    /** Ask the system to show the unlock prompt; never bypasses it. */
    private static void requestUnlockPrompt() {
        try {
            Object wms = Class.forName("android.view.WindowManagerGlobal")
                    .getMethod("getWindowManagerService").invoke(null);
            if (wms == null) return;
            for (Method m : wms.getClass().getMethods()) {
                if ("dismissKeyguard".equals(m.getName())
                        && m.getParameterTypes().length == 2) {
                    m.invoke(wms, null, null);
                    return;
                }
            }
        } catch (Throwable t) {
            log("unlock prompt request failed (ignored)", t);
        }
    }

    private static Context contextOf(Object thiz) {
        try {
            Object c = XposedHelpers.getObjectField(thiz, "mContext");
            if (c instanceof Context) return (Context) c;
        } catch (Throwable ignored) {
        }
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            Object c = at.getMethod("getSystemContext").invoke(thread);
            if (c instanceof Context) return (Context) c;
        } catch (Throwable ignored) {
        }
        return null;
    }

    private static boolean enabled() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            String v = (String) sp.getMethod("get", String.class, String.class)
                    .invoke(null, "persist.sys.powerkeymuse.enable", "1");
            return !"0".equals(v);
        } catch (Throwable t) {
            return true;
        }
    }

    private static void deoptimize(Class<?> clazz, String name) {
        Method deopt;
        try {
            deopt = XposedBridge.class.getMethod(
                    "deoptimizeMethod", java.lang.reflect.Member.class);
        } catch (Throwable t) {
            return;
        }
        for (Method m : clazz.getDeclaredMethods()) {
            if (!name.equals(m.getName())) continue;
            try {
                deopt.invoke(null, m);
            } catch (Throwable t) {
                log("deoptimize failed (ignored)", t);
            }
        }
    }

    private static Method findBooleanMethod(Class<?> clazz, String name,
                                            Class<?>... params) {
        try {
            Method m = clazz.getDeclaredMethod(name, params);
            if (m.getReturnType() != boolean.class
                    || Modifier.isStatic(m.getModifiers())) {
                return null;
            }
            m.setAccessible(true);
            return m;
        } catch (Throwable t) {
            return null;
        }
    }

    private static void log(String msg) {
        XposedBridge.log(TAG + msg);
    }

    private static void log(String msg, Throwable t) {
        XposedBridge.log(TAG + msg + ": " + t);
    }
}
