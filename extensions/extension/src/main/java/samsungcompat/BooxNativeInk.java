package samsungcompat;

import android.graphics.Color;
import android.graphics.Rect;
import android.graphics.RectF;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;

/**
 * "BOOX native ink" patch: low-latency pen ink on BOOX E-Ink tablets.
 *
 * <p>Samsung Notes draws a stroke through the normal Android pipeline (app, compositor, E-Ink refresh), which trails
 * the pen tip by 5-10 mm on a BOOX. While the pen is over the note canvas, this class hands the live ink to the BOOX
 * firmware instead, which draws it straight from the digitizer like BOOX's own Notes app (firmware mode, the Onyx
 * SDK's SFTouchRender). While it draws, the firmware keeps the pen's touch events from the app, so
 * {@link BooxRawPen} reads them from the digitizer, and this class passes them to Samsung Notes as ordinary stylus
 * events: Samsung Notes records, renders and saves every stroke as usual. Once the pen rests
 * (idle delay) or leaves the canvas, the screen is handed back and Samsung's rendering replaces the firmware ink.
 *
 * <p>App mode (the SDK's AppTouchRender, the app feeding each point to the E-Ink driver) is kept for older firmware;
 * on current firmware it shows the stroke only when the pen rests.
 *
 * <p>Only for the pen tool and the area eraser (a white trail until Samsung's result shows; not the line eraser,
 * selection, text, highlighter or effect pens), a single stylus pointer with no button held. Any finger touch hands the screen back at
 * once, so scrolling and zooming work as before. Off on devices that aren't BOOX, and off for the rest of the session
 * after any error.
 *
 * <p>Runtime switches for testing (no re-patching): {@code adb shell setprop debug.booxink.mode off|firmware|app},
 * {@code debug.booxink.idle <ms>}, {@code debug.booxink.width <factor>}. Logcat tag: BooxNativeInk.
 */
public final class BooxNativeInk {
    static final int MODE_OFF = 0, MODE_FIRMWARE = 1, MODE_APP = 2;

    /** Samsung pen SDK: SpenSettingViewInterface.TOOL_SPEN and SpenEngineType.ACTION_STROKE. */
    private static final int TOOL_SPEN = 2, ACTION_STROKE = 2, ACTION_STROKE_REMOVER = 8;
    /** SpenSettingRemoverInfo.CUTTER_TYPE_REMOVE: the eraser removes whole strokes rather than cutting them. */
    private static final int REMOVER_TYPE_REMOVE = 1;
    /** Android sends HOVER_EXIT when the tip touches down; only a lasting exit means the pen left the canvas. */
    private static final long HOVER_EXIT_GRACE_MS = 150;
    /** Wait for Samsung to render the last stroke before asking the firmware to repaint the area. */
    private static final long REPAINT_DELAY_MS = 60;
    /** After a hand-back, a hovering pen re-arms the firmware ink once Samsung's rendering is on screen. */
    private static final long REARM_DELAY_MS = 500;
    /** How often a hovering pen re-reads Samsung's pen settings while the firmware ink is off. */
    private static final long HOVER_CHECK_MS = 250;
    private static final float DEFAULT_MAX_PRESSURE = 4095f;
    private static final int STYLUS_BUTTONS =
        MotionEvent.BUTTON_STYLUS_PRIMARY | MotionEvent.BUTTON_STYLUS_SECONDARY | MotionEvent.BUTTON_SECONDARY;

    /** Who delivers the current pen stroke to Samsung Notes in firmware mode. */
    private static final int OWNER_NONE = 0, OWNER_REAL = 1, OWNER_RAW = 2;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private static boolean failed, checkedDevice, isBoox;
    /** Composer the native ink is armed for, or null. */
    private static View host;
    private static int hostMode;
    /** Pen state START was sent for this view (firmware mode keeps the session open between arms). */
    private static View opened;
    /** App mode: a pen stroke is down. */
    private static boolean strokeDown;
    private static float strokeWidth;
    private static long lastDisarm, lastHoverCheck;
    private static final RectF dirty = new RectF();
    private static boolean hasDirty;
    private static View dirtyView;

    // Firmware mode: the framework pen reader and the stroke it reports.
    private static BooxRawPen rawPen;
    /** Set on the reader thread as soon as the tip touches, so a hover exit or idle hand-back waits for the stroke. */
    private static volatile boolean rawDown;
    private static int owner;
    /** A real stylus stroke arrived while the reader already delivers it: Samsung must not get it twice. */
    private static boolean consumeReal;
    private static boolean injecting;
    private static long injectDownTime;
    private static int injectTool;
    private static float lastX, lastY, lastPressure;
    private static int penDeviceId;
    private static float maxPressure;
    private static int rawPoints;
    private static final float[] mapIn = new float[2], mapOut = new float[2];

    private static final Runnable idleDisarm = () -> {
        if (rawDown || owner != OWNER_NONE) return; // writing again: the next pen-up schedules it
        disarm("idle");
    };
    private static final Runnable hoverExitDisarm = () -> {
        if (rawDown || owner != OWNER_NONE) return; // the tip touched down
        disarm("pen left canvas");
    };
    private static final Runnable repaint = BooxNativeInk::repaintDirty;
    private static final ViewTreeObserver.OnWindowFocusChangeListener focusListener = hasFocus -> {
        if (!hasFocus) close("window lost focus");
    };
    private static final View.OnAttachStateChangeListener attachListener = new View.OnAttachStateChangeListener() {
        @Override
        public void onViewAttachedToWindow(View v) {}

        @Override
        public void onViewDetachedFromWindow(View v) {
            if (v == host || v == opened) close("canvas detached");
        }
    };

    private BooxNativeInk() {}

    // ---------------------------------------------------------------- hooks (SpenComposer, main thread)

    /**
     * Hook: start of SpenComposer.dispatchTouchEvent. Returns true to consume the event (a real stylus event for a
     * stroke the pen reader already delivers); never changes it.
     */
    public static boolean onTouch(View composer, MotionEvent event) {
        if (injecting || !enabled()) return false;
        try {
            return handleTouch(composer, event);
        } catch (Throwable t) {
            fail(t);
            return false;
        }
    }

    /** Hook: start of SpenComposer.dispatchHoverEvent. Never consumes or changes the event. */
    public static void onHover(View composer, MotionEvent event) {
        if (!enabled()) return;
        try {
            handleHover(composer, event);
        } catch (Throwable t) {
            fail(t);
        }
    }

    // ---------------------------------------------------------------- event handling

    private static void handleHover(View composer, MotionEvent event) throws ReflectiveOperationException {
        if (event.getPointerCount() == 1 && event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS) {
            penDeviceId = event.getDeviceId();
        }
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_HOVER_ENTER:
            case MotionEvent.ACTION_HOVER_MOVE:
                if (host == composer) {
                    MAIN.removeCallbacks(hoverExitDisarm);
                } else if (host == null && isPen(event) && !strokeDown && owner == OWNER_NONE && !rawDown
                    && mode() == MODE_FIRMWARE) {
                    // Arm while the pen approaches, so the firmware draws from the moment the tip touches. App mode
                    // arms on pen down: it holds Samsung's screen updates while armed, which hovering shouldn't do.
                    long now = SystemClock.uptimeMillis();
                    if (now - lastDisarm < REARM_DELAY_MS || now - lastHoverCheck < HOVER_CHECK_MS) break;
                    lastHoverCheck = now;
                    arm(composer, "hover");
                }
                break;
            case MotionEvent.ACTION_HOVER_EXIT:
                if (host == composer) MAIN.postDelayed(hoverExitDisarm, HOVER_EXIT_GRACE_MS);
                break;
            default:
                break;
        }
    }

    private static boolean handleTouch(View composer, MotionEvent event) throws ReflectiveOperationException {
        if (host != null && host != composer) disarm("other canvas");
        if (host == composer && hostMode == MODE_FIRMWARE) return firmwareTouch(event);
        return appTouch(composer, event);
    }

    /** Firmware mode, armed: real touch events next to the strokes the pen reader delivers. */
    private static boolean firmwareTouch(MotionEvent event) {
        boolean stylus = isStylusPointer(event);
        switch (event.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                if (!stylus) {
                    disarm("finger");
                    return false;
                }
                MAIN.removeCallbacks(idleDisarm);
                MAIN.removeCallbacks(hoverExitDisarm);
                if (owner == OWNER_RAW) {
                    consumeReal = true; // the firmware let this one through too: the reader already delivers it
                    Log.d(BooxEpd.TAG, "real pen events during a reader stroke: dropped");
                    return true;
                }
                consumeReal = false;
                owner = OWNER_REAL;
                Log.d(BooxEpd.TAG, "real pen events while armed: passed to Samsung");
                addDirty(host, event.getX(), event.getY());
                return false;
            case MotionEvent.ACTION_MOVE:
                if (consumeReal) return true;
                if (owner == OWNER_REAL) addDirty(host, event.getX(), event.getY());
                return false;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (consumeReal) {
                    consumeReal = false;
                    return true;
                }
                if (owner == OWNER_REAL) {
                    owner = OWNER_NONE;
                    MAIN.postDelayed(idleDisarm, idleMs());
                }
                return false;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (consumeReal) return true;
                disarm("second pointer");
                return false;
            default:
                return consumeReal;
        }
    }

    /** App mode, and firmware mode while not armed (Samsung Notes then draws the stroke itself). */
    private static boolean appTouch(View composer, MotionEvent event) throws ReflectiveOperationException {
        int action = event.getActionMasked();
        switch (action) {
            case MotionEvent.ACTION_DOWN:
                MAIN.removeCallbacks(idleDisarm);
                MAIN.removeCallbacks(hoverExitDisarm);
                if (!isPen(event)) {
                    disarm("finger or eraser");
                    return false;
                }
                if (host == null) {
                    if (mode() != MODE_APP || !arm(composer, "pen down")) return false;
                } else if (samsungPen(composer) == null) {
                    // The tool changed while armed (e.g. by a pen button): Samsung draws this stroke itself.
                    disarm("tool changed");
                    return false;
                }
                strokeDown = true;
                addDirty(composer, event.getX(), event.getY());
                BooxEpd.call(BooxEpd.moveTo, composer, composer, event.getX(), event.getY(), strokeWidth);
                break;
            case MotionEvent.ACTION_MOVE:
                if (host != composer || !strokeDown) return false;
                if (!isPen(event)) {
                    disarm("not a plain pen stroke");
                    return false;
                }
                for (int i = 0; i < event.getHistorySize(); i++) {
                    line(composer, event.getHistoricalX(i), event.getHistoricalY(i));
                }
                line(composer, event.getX(), event.getY());
                break;
            case MotionEvent.ACTION_UP:
                if (host != composer || !strokeDown) return false;
                line(composer, event.getX(), event.getY());
                BooxEpd.call(BooxEpd.penUp, composer);
                strokeDown = false;
                MAIN.postDelayed(idleDisarm, idleMs());
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                disarm("second pointer");
                break;
            case MotionEvent.ACTION_CANCEL:
                disarm("cancel");
                break;
            default:
                break;
        }
        return false;
    }

    private static void line(View composer, float x, float y) throws ReflectiveOperationException {
        addDirty(composer, x, y);
        BooxEpd.call(BooxEpd.quadTo, composer, composer, x, y, BooxEpd.duMode);
    }

    /** A single stylus pointer (tip, not the eraser end) with no button held. */
    private static boolean isPen(MotionEvent event) {
        return event.getPointerCount() == 1
            && event.getToolType(0) == MotionEvent.TOOL_TYPE_STYLUS
            && (event.getButtonState() & STYLUS_BUTTONS) == 0;
    }

    /** A single pointer from the pen, either end. */
    private static boolean isStylusPointer(MotionEvent event) {
        int tool = event.getToolType(0);
        return event.getPointerCount() == 1
            && (tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER);
    }

    // ---------------------------------------------------------------- pen reader strokes (firmware mode)

    private static final BooxRawPen.Listener rawListener = new BooxRawPen.Listener() {
        @Override
        public void onRawDown(boolean eraser, float x, float y, float pressure) {
            rawDown = true;
            MAIN.post(() -> rawStroke(MotionEvent.ACTION_DOWN, eraser, x, y, pressure));
        }

        @Override
        public void onRawMove(boolean eraser, float x, float y, float pressure) {
            MAIN.post(() -> rawStroke(MotionEvent.ACTION_MOVE, eraser, x, y, pressure));
        }

        @Override
        public void onRawUp(boolean eraser, float x, float y, float pressure) {
            MAIN.post(() -> {
                rawDown = false;
                rawStroke(MotionEvent.ACTION_UP, eraser, x, y, pressure);
            });
        }
    };

    /** Main thread: passes a stroke from the pen reader to Samsung Notes as stylus touch events. */
    private static void rawStroke(int action, boolean eraser, float rawX, float rawY, float pressure) {
        if (failed) return;
        View view = host;
        try {
            float x = rawX, y = rawY;
            if (view != null) {
                mapIn[0] = rawX;
                mapIn[1] = rawY;
                BooxEpd.call(BooxEpd.mapToView, view, view, mapIn, mapOut);
                x = mapOut[0];
                y = mapOut[1];
            }
            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    if (view == null || hostMode != MODE_FIRMWARE || owner != OWNER_NONE) return;
                    MAIN.removeCallbacks(idleDisarm);
                    MAIN.removeCallbacks(hoverExitDisarm);
                    owner = OWNER_RAW;
                    rawPoints = 0;
                    injectDownTime = SystemClock.uptimeMillis();
                    injectTool = eraser ? MotionEvent.TOOL_TYPE_ERASER : MotionEvent.TOOL_TYPE_STYLUS;
                    inject(view, MotionEvent.ACTION_DOWN, x, y, pressure);
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (owner != OWNER_RAW || view == null) return;
                    rawPoints++;
                    inject(view, MotionEvent.ACTION_MOVE, x, y, pressure);
                    break;
                default:
                    if (owner != OWNER_RAW) return;
                    owner = OWNER_NONE;
                    if (view == null) return; // already handed back; disarm finished the stroke
                    inject(view, MotionEvent.ACTION_UP, x, y, pressure);
                    Log.d(BooxEpd.TAG, "reader stroke passed to Samsung: " + (rawPoints + 2) + " points"
                        + (eraser ? " (eraser end)" : ""));
                    MAIN.postDelayed(idleDisarm, idleMs());
                    break;
            }
        } catch (Throwable t) {
            fail(t);
        }
    }

    /** Finishes a stroke from the pen reader at its last point, before the screen is handed back mid-stroke. */
    private static void endRawStroke(View view) {
        if (owner != OWNER_RAW) return;
        owner = OWNER_NONE;
        inject(view, MotionEvent.ACTION_UP, lastX, lastY, lastPressure);
    }

    private static void inject(View view, int action, float x, float y, float rawPressure) {
        if (maxPressure <= 0) maxPressure = readMaxPressure();
        float pressure = action == MotionEvent.ACTION_UP
            ? lastPressure : Math.max(0f, Math.min(rawPressure / maxPressure, 1f));
        lastX = x;
        lastY = y;
        lastPressure = pressure;
        addDirty(view, x, y);

        MotionEvent.PointerProperties props = new MotionEvent.PointerProperties();
        props.id = 0;
        props.toolType = injectTool;
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        coords.x = x;
        coords.y = y;
        coords.pressure = pressure;
        coords.size = 0f;
        MotionEvent event = MotionEvent.obtain(injectDownTime, SystemClock.uptimeMillis(), action, 1,
            new MotionEvent.PointerProperties[] {props}, new MotionEvent.PointerCoords[] {coords}, 0, 0, 1f, 1f,
            penDeviceId, 0, InputDevice.SOURCE_STYLUS | InputDevice.SOURCE_TOUCHSCREEN, 0);
        injecting = true;
        try {
            view.dispatchTouchEvent(event);
        } finally {
            injecting = false;
            event.recycle();
        }
    }

    private static float readMaxPressure() {
        try {
            if (BooxEpd.maxTouchPressure != null) {
                Object value = BooxEpd.maxTouchPressure.invoke(null);
                if (value instanceof Float && (Float) value > 1f) return (Float) value;
            }
        } catch (Throwable ignored) {
            // Use the digitizer's usual range.
        }
        return DEFAULT_MAX_PRESSURE;
    }

    /** The digitizer reader, opened on first use; null (and native ink off) if it can't be opened. */
    private static BooxRawPen reader() {
        if (rawPen != null) return rawPen;
        if (BooxEpd.mapToView == null) {
            failQuietly("BOOX mapToView not found, can't pass the pen strokes on to Notes");
            return null;
        }
        try {
            rawPen = BooxRawPen.get(rawListener);
            return rawPen;
        } catch (Throwable t) {
            failQuietly("Can't read the pen digitizer (" + t + ")");
            return null;
        }
    }

    // ---------------------------------------------------------------- arm / disarm

    /** Hands the live ink for [composer] to the BOOX firmware, if the pen tool is active. */
    private static boolean arm(View composer, String reason) throws ReflectiveOperationException {
        int mode = mode();
        if (mode == MODE_OFF) return false;
        if (!composer.isShown() || !composer.hasWindowFocus() || !composer.isAttachedToWindow()) return false;
        if (!BooxEpd.resolve()) {
            failQuietly("BOOX pen API not found: " + BooxEpd.summary());
            return false;
        }
        if (mode == MODE_APP && (BooxEpd.moveTo == null || BooxEpd.quadTo == null || BooxEpd.duMode < 0)) {
            Log.w(BooxEpd.TAG, "App mode unavailable on this firmware");
            return false;
        }
        Pen pen = samsungPen(composer);
        if (pen == null) {
            // Line eraser, selection, text...: end the firmware session, so nothing of it slows Samsung's drawing.
            if (opened != null) closeSession(opened);
            return false;
        }
        Rect region = new Rect();
        if (!composer.getLocalVisibleRect(region) || region.isEmpty()) return false;
        BooxRawPen reader = null;
        if (mode == MODE_FIRMWARE) {
            reader = reader();
            if (reader == null) return false;
        }

        // Show Samsung's rendering of the last strokes before the firmware takes the screen again: in pen state
        // DRAWING the firmware no longer shows the app's updates there, and the strokes would seem gone.
        if (MAIN.hasCallbacks(repaint)) {
            MAIN.removeCallbacks(repaint);
            repaintDirty();
        }

        // Set first, so an error in the calls below hands the screen back for this view (shutDown).
        host = composer;
        hostMode = mode;
        strokeWidth = pen.width;
        owner = OWNER_NONE;
        consumeReal = false;
        BooxEpd.call(BooxEpd.setStrokeStyle, composer, pen.style);
        BooxEpd.call(BooxEpd.setStrokeWidth, composer, pen.width);
        BooxEpd.call(BooxEpd.setStrokeColor, composer, pen.color);
        if (mode == MODE_FIRMWARE) {
            BooxEpd.call(BooxEpd.setBrushRawDrawing, composer, true);
            BooxEpd.call(BooxEpd.setRegionLimit, composer, composer,
                new int[] {region.left, region.top, region.right, region.bottom});
            reader.resume();
            if (opened != composer) {
                if (opened != null) closeSession(opened);
                BooxEpd.call(BooxEpd.setPenState, composer, BooxEpd.PEN_START);
                opened = composer;
            }
            BooxEpd.call(BooxEpd.setPenState, composer, BooxEpd.PEN_DRAWING);
        } else {
            if (opened != null) closeSession(opened);
            BooxEpd.call(BooxEpd.enablePost, composer, BooxEpd.POST_HOLD);
            BooxEpd.call(BooxEpd.setPenState, composer, BooxEpd.PEN_START);
        }
        watch(composer, true);
        Log.d(BooxEpd.TAG, "armed (" + reason + ", " + (mode == MODE_APP ? "app" : "firmware") + "): " + pen
            + " region=" + region.toShortString());
        return true;
    }

    /** Hands the screen back to Samsung Notes; its rendering of the strokes replaces the firmware ink. */
    private static void disarm(String reason) {
        MAIN.removeCallbacks(idleDisarm);
        MAIN.removeCallbacks(hoverExitDisarm);
        View view = host;
        if (view == null) return;
        try {
            if (hostMode == MODE_FIRMWARE) endRawStroke(view);
        } catch (Throwable t) {
            Log.w(BooxEpd.TAG, "finishing the stroke failed", t);
        }
        host = null;
        strokeDown = false;
        owner = OWNER_NONE;
        consumeReal = false;
        lastDisarm = SystemClock.uptimeMillis();
        try {
            if (hostMode == MODE_FIRMWARE && rawPen != null) rawPen.pause();
            BooxEpd.call(BooxEpd.enablePost, view, BooxEpd.POST_RESUME);
            BooxEpd.call(BooxEpd.setPenState, view, hostMode == MODE_APP ? BooxEpd.PEN_STOP : BooxEpd.PEN_PAUSE);
        } catch (Throwable t) {
            fail(t);
        } finally {
            if (view != opened) watch(view, false);
            Log.d(BooxEpd.TAG, "disarmed (" + reason + ")");
            invalidateTree(view);
            MAIN.removeCallbacks(repaint);
            MAIN.postDelayed(repaint, REPAINT_DELAY_MS);
        }
    }

    /** Disarms and ends the firmware pen session and the pen reader (leaving the note, losing focus). */
    private static void close(String reason) {
        disarm(reason);
        if (opened != null) closeSession(opened);
        stopReader();
    }

    /** The reader thread keeps running (a blocking read can't be stopped); it only stops reporting. */
    private static void stopReader() {
        rawDown = false;
        if (rawPen != null) rawPen.pause();
    }

    private static void closeSession(View view) {
        opened = null;
        watch(view, false);
        try {
            if (rawPen != null) rawPen.pause();
            BooxEpd.call(BooxEpd.setPenState, view, BooxEpd.PEN_STOP);
            BooxEpd.call(BooxEpd.setBrushRawDrawing, view, false);
            Log.d(BooxEpd.TAG, "pen session closed");
        } catch (Throwable t) {
            Log.w(BooxEpd.TAG, "closing the pen session failed", t);
        }
    }

    private static void watch(View view, boolean on) {
        ViewTreeObserver observer = view.getViewTreeObserver();
        if (on) {
            view.removeOnAttachStateChangeListener(attachListener);
            view.addOnAttachStateChangeListener(attachListener);
            if (observer.isAlive()) {
                observer.removeOnWindowFocusChangeListener(focusListener);
                observer.addOnWindowFocusChangeListener(focusListener);
            }
        } else {
            view.removeOnAttachStateChangeListener(attachListener);
            if (observer.isAlive()) observer.removeOnWindowFocusChangeListener(focusListener);
        }
    }

    // ---------------------------------------------------------------- repaint

    private static void addDirty(View composer, float x, float y) {
        if (!hasDirty || dirtyView != composer) {
            dirty.set(x, y, x, y);
            hasDirty = true;
            dirtyView = composer;
        } else {
            dirty.union(x, y);
        }
    }

    /** Asks the firmware to repaint where firmware ink was drawn, from what Samsung Notes rendered there. */
    private static void repaintDirty() {
        View view = dirtyView;
        if (!hasDirty || view == null || host != null) return; // re-armed meanwhile: the next disarm repaints
        hasDirty = false;
        if (!view.isAttachedToWindow()) return;
        int margin = (int) Math.ceil(strokeWidth * 2) + 8;
        Rect area = new Rect();
        dirty.roundOut(area);
        area.inset(-margin, -margin);
        if (!area.intersect(0, 0, view.getWidth(), view.getHeight())) return;
        invalidateTree(view);
        try {
            BooxEpd.call(BooxEpd.handwritingRepaint, view, view, area.left, area.top, area.right, area.bottom);
        } catch (Throwable t) {
            Log.w(BooxEpd.TAG, "repaint failed", t);
        }
    }

    private static void invalidateTree(View view) {
        view.invalidate();
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) invalidateTree(group.getChildAt(i));
        }
    }

    // ---------------------------------------------------------------- Samsung pen settings

    private static final class Pen {
        final String name;
        final int style, color;
        final float width;

        Pen(String name, int style, int color, float width) {
            this.name = name;
            this.style = style;
            this.color = color;
            this.width = width;
        }

        @Override
        public String toString() {
            return String.format(Locale.ROOT, "%s style=%d color=#%08x width=%.1f", name, style, color, width);
        }
    }

    private static boolean samsungApiChecked, samsungApiBroken;
    private static Method getWritingViewManager, getToolTypeAction, getPenSettingInfo;
    private static Method getZoomScroller, getZoomScale;
    private static Field penName, penColor, penSize, penIsDpSize;

    /** The pen tool Samsung Notes has selected for the S Pen, or null if it isn't one the firmware should preview. */
    private static Pen samsungPen(View composer) {
        if (samsungApiBroken || !lookUpSamsungApi(composer)) return null;
        try {
            Object manager = getWritingViewManager.invoke(composer);
            if (manager == null) return null;
            int action = (Integer) getToolTypeAction.invoke(manager, TOOL_SPEN);
            if (action == ACTION_STROKE_REMOVER) return eraser(composer);
            if (action != ACTION_STROKE) return null; // selection, text, highlighter...
            Object info = getPenSettingInfo.invoke(manager);
            if (info == null) return null;
            String name = String.valueOf(penName.get(info));
            int style = styleFor(name);
            int color = penColor.getInt(info);
            if (style < 0 || Color.alpha(color) < 0xF0) return null; // effect or translucent pen: Samsung only
            float size = penSize.getFloat(info);
            if (penIsDpSize != null && penIsDpSize.getBoolean(info)) {
                size *= composer.getResources().getDisplayMetrics().density;
            }
            float width = size * zoom(composer) * floatProperty("debug.booxink.width", 1f);
            width = Math.max(1f, Math.min(width, 64f));
            String shortName = name.substring(name.lastIndexOf('.') + 1);
            return new Pen(shortName + " size=" + size, style, color | 0xFF000000, width);
        } catch (Throwable t) {
            samsungApiBroken = true;
            Log.w(BooxEpd.TAG, "Reading Samsung's pen settings failed; firmware ink stays off", t);
            return null;
        }
    }

    /** Samsung's eraser settings as last applied (SpenSettingRemoverInfo size and type); type -1 until then. */
    private static volatile float removerSize;
    private static volatile int removerType = -1;

    /** Hook: start of SpenNoteWritingViewManager.setRemoverSettingInfo. Never changes the settings. */
    public static void onRemoverSettings(Object info) {
        if (info == null || failed) return;
        try {
            removerSize = info.getClass().getField("size").getFloat(info);
            removerType = info.getClass().getField("type").getInt(info);
            if (enabled()) {
                Log.d(BooxEpd.TAG, "eraser settings: " + (removerType == REMOVER_TYPE_REMOVE ? "whole lines" : "area")
                    + " size=" + removerSize);
            }
        } catch (Throwable t) {
            removerType = -1;
            Log.w(BooxEpd.TAG, "Reading Samsung's eraser settings failed", t);
        }
    }

    /**
     * Samsung's area eraser: the firmware draws a white trail at the eraser's width where the pen erases, so the
     * erasing shows at once; Samsung's own result replaces it when the pen rests. Null for the line eraser (it removes
     * whole lines, which only Samsung can show) and while the settings are unknown.
     */
    private static Pen eraser(View composer) {
        if (removerType < 0 || removerType == REMOVER_TYPE_REMOVE || removerSize <= 0) return null;
        // The size is a level (1-10); measured on a Note Air6 C at zoom 1, Samsung erases about 30 px per level.
        float width = (removerSize * 30f - 6f) * zoom(composer) * floatProperty("debug.booxink.width", 1f);
        width = Math.max(8f, Math.min(width, 400f));
        return new Pen("AreaEraser size=" + removerSize, BooxEpd.STYLE_PENCIL, 0xFFFFFFFF, width);
    }

    private static boolean lookUpSamsungApi(View composer) {
        if (samsungApiChecked) return !samsungApiBroken;
        samsungApiChecked = true;
        try {
            ClassLoader loader = composer.getClass().getClassLoader();
            getWritingViewManager = composer.getClass().getMethod("getNoteWritingViewManager");
            Class<?> manager = Class.forName(
                "com.samsung.android.sdk.composer.writing.ISpenNoteWritingViewManager", false, loader);
            getToolTypeAction = manager.getMethod("getToolTypeAction", int.class);
            getPenSettingInfo = manager.getMethod("getPenSettingInfo");
            Class<?> info = Class.forName("com.samsung.android.sdk.pen.SpenSettingPenInfo", false, loader);
            penName = info.getField("name");
            penColor = info.getField("color");
            penSize = info.getField("size");
            try {
                penIsDpSize = info.getField("isDpSize");
            } catch (NoSuchFieldException ignored) {
                penIsDpSize = null;
            }
            try {
                getZoomScroller = composer.getClass().getMethod("getNoteZoomScroller");
                Class<?> scroller = Class.forName(
                    "com.samsung.android.sdk.composer.view.zoomScroller.ISpenNoteZoomScroller", false, loader);
                getZoomScale = scroller.getMethod("getZoomScale");
            } catch (Throwable ignored) {
                getZoomScroller = null; // width then ignores zoom
            }
            return true;
        } catch (Throwable t) {
            samsungApiBroken = true;
            Log.w(BooxEpd.TAG, "Samsung pen API not found; firmware ink stays off", t);
            return false;
        }
    }

    private static float zoom(View composer) {
        if (getZoomScroller == null) return 1f;
        try {
            Object scroller = getZoomScroller.invoke(composer);
            if (scroller == null) return 1f;
            float zoom = (Float) getZoomScale.invoke(scroller);
            return zoom > 0.05f && zoom < 20f ? zoom : 1f;
        } catch (Throwable t) {
            return 1f;
        }
    }

    /** Firmware stroke style for a Samsung pen (class name), or -1 to leave the live ink to Samsung Notes. */
    static int styleFor(String penClass) {
        String name = penClass.substring(penClass.lastIndexOf('.') + 1);
        if (name.startsWith("Straight") || name.contains("Eraser") || name.contains("Laser")
            || name.contains("Highlighter") || name.contains("Mosaic") || name.contains("Blur")
            || name.contains("Smudge") || name.contains("Glow") || name.contains("Magic") || name.contains("Faded")
            || name.contains("AirBrush") || name.contains("Pattern") || name.contains("Beautify")) {
            return -1;
        }
        if (name.contains("Marker")) return BooxEpd.STYLE_MARKER;
        if (name.contains("Fountain") || name.contains("Calligraphy") || name.contains("Oblique")
            || name.contains("Brush") || name.contains("InkPen")) {
            return BooxEpd.STYLE_FOUNTAIN;
        }
        return BooxEpd.STYLE_PENCIL; // Pencil, ColoredPencil, Crayon, unknown pens: plain line
    }

    // ---------------------------------------------------------------- settings

    private static boolean enabled() {
        if (failed) return false;
        if (!checkedDevice) {
            checkedDevice = true;
            isBoox = BooxEpd.isBoox();
            Log.i(BooxEpd.TAG, isBoox ? "BOOX device: native ink available" : "Not a BOOX device: native ink off");
        }
        return isBoox;
    }

    /** Patch option, overridden by the debug.booxink.mode system property (off / firmware / app). */
    static int mode() {
        String value = property("debug.booxink.mode");
        if ("off".equals(value)) return MODE_OFF;
        if ("app".equals(value)) return MODE_APP;
        if ("firmware".equals(value)) return MODE_FIRMWARE;
        return Features.booxInkMode();
    }

    private static long idleMs() {
        String value = property("debug.booxink.idle");
        try {
            if (!value.isEmpty()) return Math.max(100, Math.min(Long.parseLong(value), 10_000));
        } catch (NumberFormatException ignored) {
            // Fall back to the patch option.
        }
        return Features.booxInkIdleMs();
    }

    private static float floatProperty(String key, float fallback) {
        try {
            String value = property(key);
            return value.isEmpty() ? fallback : Float.parseFloat(value);
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private static Method systemPropertiesGet;

    private static String property(String key) {
        try {
            if (systemPropertiesGet == null) {
                systemPropertiesGet = Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class, String.class);
            }
            return String.valueOf(systemPropertiesGet.invoke(null, key, "")).trim().toLowerCase(Locale.ROOT);
        } catch (Throwable t) {
            return "";
        }
    }

    // ---------------------------------------------------------------- errors

    private static void fail(Throwable error) {
        Log.e(BooxEpd.TAG, "Native ink turned off for this session; Samsung's own ink keeps working", error);
        shutDown();
    }

    private static void failQuietly(String message) {
        Log.w(BooxEpd.TAG, message + " - native ink off for this session");
        shutDown();
    }

    private static void shutDown() {
        failed = true;
        View view = host != null ? host : opened;
        host = null;
        strokeDown = false;
        owner = OWNER_NONE;
        consumeReal = false;
        stopReader();
        MAIN.removeCallbacks(idleDisarm);
        MAIN.removeCallbacks(hoverExitDisarm);
        if (view == null) return;
        try {
            BooxEpd.call(BooxEpd.enablePost, view, BooxEpd.POST_RESUME);
            BooxEpd.call(BooxEpd.setPenState, view, BooxEpd.PEN_STOP);
            BooxEpd.call(BooxEpd.setBrushRawDrawing, view, false);
        } catch (Throwable ignored) {
            // Best effort; leaving the note resets the firmware state.
        }
        opened = null;
        watch(view, false);
        invalidateTree(view);
    }
}
