package io.github.jhl.powerkeymuse;

import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Binder;
import android.os.Bundle;
import android.os.SystemClock;
import android.os.UserHandle;
import android.database.Cursor;
import android.net.Uri;
import android.provider.Settings;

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
 * launch voice assistant (XiaoAi)" action with launching the app chosen
 * in the module (default Muse, com.facebook.aura); double-click power
 * key likewise launches its chosen app (none = not intercepted).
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
 *    taken is starting the chosen app's launcher activity.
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
        // 2.2 fix: hook EVERY triggerFunction overload. 2.1 hooked only
        // the longest (5-arg) overload, but MiuiSingleKeyRule.execute()
        // calls the 4-arg triggerFunction(function, action, null, false),
        // so double-click camera bypassed the hook entirely (no log).
        int hooked = 0;
        for (Method m : clazz.getDeclaredMethods()) {
            if (!"triggerFunction".equals(m.getName())) continue;
            if (Modifier.isStatic(m.getModifiers())) continue;
            m.setAccessible(true);
            final String sig = m.toString();
            XposedBridge.hookMethod(m, new XC_MethodHook() {
                @Override
                protected void beforeHookedMethod(MethodHookParam param) {
                    try {
                        String function = null, source = null;
                        Bundle extra = null;
                        StringBuilder sb = new StringBuilder("trigger");
                        for (int i = 0; i < param.args.length; i++) {
                            Object a = param.args[i];
                            sb.append(" [").append(i).append("]=")
                              .append(a instanceof Bundle ? "Bundle" : a);
                            if (a instanceof String) {
                                if (function == null) function = (String) a;
                                else if (source == null) source = (String) a;
                            } else if (a instanceof Bundle) {
                                extra = (Bundle) a;
                            }
                        }
                        log(sb.toString());
                        if (isDoubleClick(function, source, param.args)) {
                            Boolean r = decideDoubleClick(param.thisObject);
                            if (r != null) setResultCompat(param, r);
                            return;
                        }
                        if (!hasLaunchHook
                                && FUNCTION_VOICE_ASSISTANT.equals(function)) {
                            Boolean r = decide(param.thisObject, source, extra);
                            if (r != null) setResultCompat(param, r);
                        }
                    } catch (Throwable t) {
                        log("hook error, falling back to original", t);
                    }
                }
            });
            hooked++;
            log("hooked triggerFunction overload: " + sig);
        }
        if (hooked == 0) {
            log("triggerFunction not found - double-click unavailable");
            return;
        }
        log("hooked " + hooked + " triggerFunction overload(s) (double-click)");
        hookCameraGesture(cl);
        if (hasLaunchHook) {
            // Prevent ART inlining the private method into its caller.
            deoptimize(clazz, "triggerFunction");
        }
    }

    /**
     * Extra path: AOSP GestureLauncherService.handleCameraGesture is the
     * stock double-press-power camera gesture. If HyperOS routes camera
     * there instead of triggerFunction, intercept it too (same debounce,
     * so no double launch). Only when an app is selected.
     */
    private static void hookCameraGesture(ClassLoader cl) {
        try {
            Class<?> gls = XposedHelpers.findClassIfExists(
                    "com.android.server.GestureLauncherService", cl);
            if (gls == null) {
                log("GestureLauncherService not found (ignored)");
                return;
            }
            int n = 0;
            for (Method m : gls.getDeclaredMethods()) {
                if (!"handleCameraGesture".equals(m.getName())) continue;
                m.setAccessible(true);
                XposedBridge.hookMethod(m, new XC_MethodHook() {
                    @Override
                    protected void beforeHookedMethod(MethodHookParam param) {
                        try {
                            StringBuilder sb = new StringBuilder(
                                    "trigger handleCameraGesture");
                            for (Object a : param.args) sb.append(" ").append(a);
                            log(sb.toString());
                            Context ctx = contextOf(param.thisObject);
                            String pkg = doubleClickPackage(ctx);
                            if (pkg == null || pkg.isEmpty() || !enabled()) return;
                            if (ctx == null) {
                                try {
                                    Object c = XposedHelpers.getObjectField(
                                            param.thisObject, "mContext");
                                    if (c instanceof Context) ctx = (Context) c;
                                } catch (Throwable ignored) {
                                }
                            }
                            if (launchPackage(ctx, pkg)) {
                                param.setResult(null);
                            }
                        } catch (Throwable t) {
                            log("camera gesture hook error, falling back", t);
                        }
                    }
                });
                n++;
            }
            log("hooked handleCameraGesture x" + n);
        } catch (Throwable t) {
            log("hookCameraGesture failed (ignored)", t);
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
            boolean ok = launchLongPress(contextOf(thiz));
            sTakenOver.set(ok);
            return ok ? Boolean.TRUE : null;
        }

        if (SOURCE_IMPERCEPTIBLE_POWER.equals(source)) {
            return launchLongPress(contextOf(thiz)) ? Boolean.TRUE : null;
        }

        return null;
    }

    /**
     * Double-click power key: launch the app chosen in MainActivity.
     * @return null to run the original function (nothing chosen, kill
     *         switch off, or launch failed), TRUE if handled here.
     */
    /** Any string arg mentioning double-click/double-press counts. */
    private static boolean isDoubleClick(String function, String source,
                                         Object[] args) {
        for (Object a : args) {
            if (!(a instanceof String)) continue;
            String s = ((String) a).toLowerCase(java.util.Locale.ROOT);
            if (s.contains("double")) return true;
        }
        return false;
    }

    private static void setResultCompat(XC_MethodHook.MethodHookParam param,
                                        Boolean r) {
        // Overloads may return boolean or void; only set for boolean.
        try {
            Class<?> rt = ((Method) param.method).getReturnType();
            if (rt == boolean.class || rt == Boolean.class) {
                param.setResult(r);
            } else {
                param.setResult(null);
            }
        } catch (Throwable t) {
            param.setResult(r);
        }
    }

    /**
     * Long-press: launch chosen app; empty/Muse selection = Muse.
     * Failure returns false so caller falls back to XiaoAi.
     */
    private static boolean launchLongPress(Context ctx) {
        String pkg = longPressPackage(ctx);
        log("long-press selected pkg=" + pkg);
        if (pkg == null || pkg.isEmpty() || MUSE_PACKAGE.equals(pkg)) {
            return launchMuse(ctx);
        }
        boolean ok = launchPackage(ctx, pkg, "long-press");
        log("long-press: launch " + pkg + " -> " + ok);
        return ok;
    }

    private static Boolean decideDoubleClick(Object thiz) {
        if (!enabled()) {
            log("double-click: kill switch off, falling back");
            return null;
        }
        String pkg = doubleClickPackage(contextOf(thiz));
        log("double-click: selected pkg=" + pkg);
        if (pkg == null || pkg.isEmpty()) {
            log("double-click: no app selected (prefs unreadable?), falling back");
            return null;
        }
        boolean ok = launchPackage(contextOf(thiz), pkg);
        log("double-click: launch " + pkg + " -> " + ok);
        return ok ? Boolean.TRUE : null;
    }

    /**
     * Read selection from all channels, pick freshest by timestamp.
     * XSharedPreferences alone returned null on HyperOS 4 (2.2 log)
     * although the user had selected an app, so 2.3 adds
     * Settings.System, a read-only ContentProvider in the module app,
     * and an external-storage file. Empty pkg with newest ts = cleared.
     */
    private static String doubleClickPackage(Context ctx) {
        return selectedPackage(ctx, "double-click",
                MainActivity.SETTINGS_KEY, ConfigProvider.URI,
                MainActivity.EXTERNAL_FILE, MainActivity.KEY_DOUBLE_PACKAGE);
    }

    private static String longPressPackage(Context ctx) {
        return selectedPackage(ctx, "long-press",
                MainActivity.SETTINGS_KEY_LONG, ConfigProvider.URI_LONG,
                MainActivity.EXTERNAL_FILE_LONG, MainActivity.KEY_LONG_PACKAGE);
    }

    private static String selectedPackage(Context ctx, String kind,
            String settingsKey, Uri providerUri,
            String externalFile, String xprefsKey) {
        String bestPkg = null;
        long bestTs = -1;
        String bestChannel = "none";
        StringBuilder seen = new StringBuilder();

        // 1. Settings.System
        try {
            if (ctx != null) {
                String v = Settings.System.getString(
                        ctx.getContentResolver(), settingsKey);
                long[] ts = new long[1];
                String pkg = parseValue(v, ts);
                seen.append(" settings=").append(v);
                if (v != null && ts[0] > bestTs) {
                    bestTs = ts[0]; bestPkg = pkg; bestChannel = "settings";
                }
            }
        } catch (Throwable t) {
            seen.append(" settingsErr=").append(t);
        }
        // 2. ContentProvider in module app
        Cursor cursor = null;
        try {
            if (ctx != null) {
                cursor = ctx.getContentResolver().query(
                        providerUri, null, null, null, null);
                if (cursor != null && cursor.moveToFirst()) {
                    String pkg = cursor.getString(0);
                    long ts = cursor.getLong(1);
                    seen.append(" provider=").append(pkg).append("|").append(ts);
                    if (ts > bestTs) {
                        bestTs = ts; bestPkg = pkg; bestChannel = "provider";
                    }
                } else {
                    seen.append(" provider=empty");
                }
            }
        } catch (Throwable t) {
            seen.append(" providerErr=").append(t);
        } finally {
            if (cursor != null) try { cursor.close(); } catch (Throwable ignored) {}
        }
        // 3. External file
        try {
            String[] paths = {
                "/storage/emulated/0/Android/data/" + MODULE_PACKAGE
                        + "/files/" + externalFile,
                "/sdcard/Android/data/" + MODULE_PACKAGE
                        + "/files/" + externalFile,
            };
            for (String path : paths) {
                java.io.File f = new java.io.File(path);
                if (!f.exists()) continue;
                byte[] buf = new byte[(int) Math.min(f.length(), 4096)];
                java.io.FileInputStream in = new java.io.FileInputStream(f);
                int n = in.read(buf);
                in.close();
                String v = n > 0 ? new String(buf, 0, n, "UTF-8").trim() : "";
                long[] ts = new long[1];
                String pkg = parseValue(v, ts);
                seen.append(" file=").append(v);
                if (ts[0] > bestTs) {
                    bestTs = ts[0]; bestPkg = pkg; bestChannel = "file";
                }
                break;
            }
        } catch (Throwable t) {
            seen.append(" fileErr=").append(t);
        }
        // 4. Legacy XSharedPreferences (ts=0, only if nothing else)
        try {
            XSharedPreferences prefs =
                    new XSharedPreferences(MODULE_PACKAGE, MainActivity.PREFS_NAME);
            prefs.reload();
            String pkg = prefs.getString(xprefsKey, null);
            seen.append(" xprefs=").append(pkg);
            if (bestTs < 0 && pkg != null) {
                bestTs = 0; bestPkg = pkg; bestChannel = "xprefs";
            }
        } catch (Throwable t) {
            seen.append(" xprefsErr=").append(t);
        }
        log(kind + " channels:" + seen
                + " -> pkg=" + bestPkg + " via " + bestChannel);
        return bestPkg;
    }

    private static String parseValue(String v, long[] tsOut) {
        tsOut[0] = 0;
        if (v == null) return null;
        int i = v.lastIndexOf('|');
        if (i < 0) return v.trim();
        try {
            tsOut[0] = Long.parseLong(v.substring(i + 1).trim());
        } catch (Throwable ignored) {
        }
        return v.substring(0, i).trim();
    }

    private static boolean launchPackage(Context ctx, String pkg) {
        return launchPackage(ctx, pkg, "double-click");
    }

    private static boolean launchPackage(Context ctx, String pkg, String kind) {
        if (ctx == null) {
            log("no context, falling back");
            return false;
        }
        boolean longPress = "long-press".equals(kind);
        long now = SystemClock.uptimeMillis();
        if (now - (longPress ? sLastLaunch : sLastDoubleLaunch) < DEBOUNCE_MS) {
            return true;
        }
        long ident = Binder.clearCallingIdentity();
        try {
            Intent intent = ctx.getPackageManager().getLaunchIntentForPackage(pkg);
            if (intent == null) {
                log(kind + " app not installed/enabled: " + pkg
                        + ", falling back");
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
            startAsCurrentUser(ctx, intent);
            if (longPress) sLastLaunch = now; else sLastDoubleLaunch = now;
            log(kind + " launched " + pkg
                    + (locked ? " (keyguard locked)" : ""));
            if (locked) requestUnlockPrompt();
            return true;
        } catch (Throwable t) {
            log(kind + " launch failed, falling back", t);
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
