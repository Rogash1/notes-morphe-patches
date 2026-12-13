package samsungcompat;

import android.os.Build;
import android.util.Log;
import android.view.View;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * The pen and E-Ink calls that BOOX (Onyx) firmware adds to the Android framework, reached by reflection.
 *
 * <p>Onyx's own SDK (onyxsdk-device, class SDMDevice for Qualcomm devices such as the Note Air6 C) is a thin
 * reflection wrapper around these hidden methods of {@code android.view.View} / {@code android.onyx.ViewUpdateHelper}.
 * Calling them directly means the patched app needs neither the SDK jars nor its native libraries. Every method is
 * optional: what the firmware lacks is null and the caller falls back.
 */
final class BooxEpd {
    static final String TAG = "BooxNativeInk";

    /** Pen states of setScreenHandWritingPenState (EpdPenManager in the Onyx SDK). */
    static final int PEN_STOP = 0, PEN_START = 1, PEN_DRAWING = 2, PEN_PAUSE = 3;
    /** enablePost: 0 = hold the app's screen updates back (scribble mode), 1 = let them through. */
    static final int POST_HOLD = 0, POST_RESUME = 1;
    /** Stroke styles of the firmware renderer (TouchHelper.STROKE_STYLE_*). */
    static final int STYLE_PENCIL = 0, STYLE_FOUNTAIN = 1, STYLE_MARKER = 2;

    private static boolean resolved;
    static Method setStrokeColor, setStrokeStyle, setStrokeWidth, setBrushRawDrawing;
    static Method setPenState, setRegionLimit, setRegionExclude, enablePost;
    static Method moveTo, quadTo, penUp, handwritingRepaint;
    static Method maxTouchPressure, mapToView;
    /** ViewUpdateHelper.UI_DU_MODE (fast black/white waveform) for quadTo; -1 if unknown. */
    static int duMode = -1;

    private BooxEpd() {}

    /** True on a BOOX / Onyx device. */
    static boolean isBoox() {
        String id = (Build.MANUFACTURER + " " + Build.BRAND + " " + Build.MODEL).toLowerCase(Locale.ROOT);
        return id.contains("onyx") || id.contains("boox");
    }

    /** Looks the methods up once. Returns whether the firmware renderer is usable (pen state + region limit). */
    static synchronized boolean resolve() {
        if (resolved) return setPenState != null && setRegionLimit != null;
        resolved = true;
        // Android blocks the Onyx members for apps (api=blocked): exempt them first, then look them up.
        exemptHiddenApis();
        lookUp();
        Log.i(TAG, "BOOX framework on " + Build.MANUFACTURER + " " + Build.MODEL + " (Android " + Build.VERSION.RELEASE
            + ", " + Build.DISPLAY + "): " + summary());
        return setPenState != null && setRegionLimit != null;
    }

    private static void lookUp() {
        List<Class<?>> owners = owners();
        Class<?> i = int.class, f = float.class, v = View.class, ia = int[].class;
        setStrokeColor = find(owners, "setStrokeColor", i);
        setStrokeStyle = find(owners, "setStrokeStyle", i);
        setStrokeWidth = find(owners, "setStrokeWidth", f);
        setBrushRawDrawing = find(owners, "setBrushRawDrawingEnabled", boolean.class);
        setPenState = find(owners, "setScreenHandWritingPenState", i);
        setRegionLimit = find(owners, "setScreenHandWritingRegionLimit", v, ia);
        setRegionExclude = find(owners, "setScreenHandWritingRegionExclude", v, ia);
        enablePost = find(owners, "enablePost", i);
        moveTo = find(owners, "moveTo", v, f, f, f);
        quadTo = find(owners, "quadTo", v, f, f, i);
        penUp = find(owners, "penUp");
        handwritingRepaint = find(owners, "handwritingRepaint", v, i, i, i, i);
        maxTouchPressure = find(owners, "getMaxTouchPressure");
        mapToView = find(owners, "mapToView", v, float[].class, float[].class);
        duMode = intField(owners, "UI_DU_MODE");
    }

    private static List<Class<?>> owners() {
        List<Class<?>> owners = new ArrayList<>();
        owners.add(View.class);
        try {
            owners.add(Class.forName("android.onyx.ViewUpdateHelper"));
        } catch (Throwable t) {
            Log.w(TAG, "android.onyx.ViewUpdateHelper not loadable: " + t);
        }
        return owners;
    }

    private static Method find(List<Class<?>> owners, String name, Class<?>... params) {
        for (Class<?> owner : owners) {
            try {
                return owner.getMethod(name, params);
            } catch (Throwable ignored) {
                // Try the declared (non-public) one, then the next owner.
            }
            try {
                Method m = owner.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {
                // Next owner.
            }
        }
        return null;
    }

    private static int intField(List<Class<?>> owners, String name) {
        for (Class<?> owner : owners) {
            try {
                Field field = owner.getField(name);
                if (Modifier.isStatic(field.getModifiers())) return field.getInt(null);
            } catch (Throwable ignored) {
                // Next owner.
            }
        }
        return -1;
    }

    /**
     * Exempts the Onyx members from Android's hidden-API checks, the way the Onyx SDK's ReflectUtil does it
     * (VMRuntime.setHiddenApiExemptions reached through reflection on reflection). Scoped to View and android.onyx.
     */
    private static void exemptHiddenApis() {
        if (HiddenApi.exempt("Landroid/onyx/", "Landroid/view/View;")) {
            Log.i(TAG, "Hidden API exemption set for the BOOX framework members (ArtMethod)");
            return;
        }
        try {
            Method forName = Class.class.getDeclaredMethod("forName", String.class);
            Method getDeclaredMethod = Class.class.getDeclaredMethod("getDeclaredMethod", String.class, Class[].class);
            Class<?> vmRuntime = (Class<?>) forName.invoke(null, "dalvik.system.VMRuntime");
            Method getRuntime = (Method) getDeclaredMethod.invoke(vmRuntime, "getRuntime", (Object) new Class<?>[0]);
            Method setExemptions = (Method) getDeclaredMethod.invoke(
                vmRuntime, "setHiddenApiExemptions", (Object) new Class<?>[] {String[].class});
            Object runtime = getRuntime.invoke(null);
            setExemptions.invoke(runtime, new Object[] {new String[] {"Landroid/view/View;", "Landroid/onyx/"}});
            Log.i(TAG, "Hidden API exemption set for the BOOX framework members");
        } catch (Throwable t) {
            Throwable cause = t instanceof java.lang.reflect.InvocationTargetException && t.getCause() != null ? t.getCause() : t;
            Log.w(TAG, "Hidden API exemption failed: " + cause);
        }
    }

    /** Calls [method]: static ones with no receiver, instance ones on [view]. Null method: no-op, returns false. */
    static boolean call(Method method, View view, Object... args) throws ReflectiveOperationException {
        if (method == null) return false;
        method.invoke(Modifier.isStatic(method.getModifiers()) ? null : view, args);
        return true;
    }

    /** One line of what was found, for logcat. */
    static String summary() {
        StringBuilder sb = new StringBuilder();
        add(sb, "penState", setPenState);
        add(sb, "regionLimit", setRegionLimit);
        add(sb, "regionExclude", setRegionExclude);
        add(sb, "enablePost", enablePost);
        add(sb, "strokeColor", setStrokeColor);
        add(sb, "strokeStyle", setStrokeStyle);
        add(sb, "strokeWidth", setStrokeWidth);
        add(sb, "brushRaw", setBrushRawDrawing);
        add(sb, "moveTo", moveTo);
        add(sb, "quadTo", quadTo);
        add(sb, "penUp", penUp);
        add(sb, "repaint", handwritingRepaint);
        add(sb, "mapToView", mapToView);
        add(sb, "maxPressure", maxTouchPressure);
        sb.append(" duMode=").append(duMode);
        return sb.toString();
    }

    private static void add(StringBuilder sb, String name, Method method) {
        if (sb.length() > 0) sb.append(' ');
        sb.append(name).append('=');
        if (method == null) {
            sb.append('-');
        } else {
            sb.append(method.getDeclaringClass().getSimpleName())
                .append(Modifier.isStatic(method.getModifiers()) ? "(static)" : "");
        }
    }
}
