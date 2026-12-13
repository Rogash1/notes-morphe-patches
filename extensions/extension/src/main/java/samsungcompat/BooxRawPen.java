package samsungcompat;

import android.os.Process;
import android.util.Log;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;

/**
 * Reads the BOOX pen digitizer (a Linux input device) while the firmware draws the ink. In that state (pen state
 * DRAWING) the firmware keeps the pen's touch events from the app, so this is the only way for Samsung Notes to get
 * the stroke; the Onyx SDK's RawInputReader reads the same device. Reports raw digitizer coordinates on its own
 * thread; BooxNativeInk maps them to the canvas with the firmware's ViewUpdateHelper.mapToView.
 *
 * <p>One reader per process: a blocking read can't be interrupted, so the pen's thread keeps running and only
 * reports while active.
 */
final class BooxRawPen {
    /** Receives the pen strokes in raw digitizer coordinates; called on the reader thread. */
    interface Listener {
        void onRawDown(boolean eraser, float x, float y, float pressure);

        void onRawMove(boolean eraser, float x, float y, float pressure);

        void onRawUp(boolean eraser, float x, float y, float pressure);
    }

    // linux/input-event-codes.h
    private static final int EV_SYN = 0, EV_KEY = 1, EV_ABS = 3;
    private static final int SYN_REPORT = 0, SYN_DROPPED = 3;
    private static final int ABS_X = 0, ABS_Y = 1, ABS_PRESSURE = 0x18, ABS_TILT_X = 0x1a, ABS_TILT_Y = 0x1b;
    private static final int ABS_MT_FIRST = 0x2f, ABS_MT_LAST = 0x3d;
    private static final int BTN_TOOL_PEN = 0x140, BTN_TOOL_RUBBER = 0x141, BTN_TOUCH = 0x14a;
    private static final int MAX_NODES = 16;

    private static BooxRawPen instance;

    private final Listener listener;
    private volatile boolean active;
    /** The node that turned out to be the pen (it reported pen tool or tilt events), or null until then. */
    volatile String device;

    private BooxRawPen(Listener listener) {
        this.listener = listener;
    }

    /**
     * The process's pen reader, opened on first use. Apps can't list /sys/class/input, so it opens every input node
     * it may read and keeps the one that reports pen events. Throws if no node can be opened.
     */
    static synchronized BooxRawPen get(Listener listener) throws IOException {
        if (instance != null) return instance;
        BooxRawPen reader = new BooxRawPen(listener);
        StringBuilder opened = new StringBuilder();
        IOException firstError = null;
        for (int i = 0; i < MAX_NODES; i++) {
            String node = "/dev/input/event" + i;
            try {
                Node stream = reader.new Node(node, new FileInputStream(node));
                Thread thread = new Thread(stream::readLoop, "BooxPenReader-" + i);
                thread.setDaemon(true);
                thread.start();
                opened.append(opened.length() == 0 ? "" : " ").append("event").append(i);
            } catch (IOException e) {
                if (firstError == null && !(e instanceof java.io.FileNotFoundException && String.valueOf(e.getMessage()).contains("ENOENT"))) firstError = e;
            }
        }
        if (opened.length() == 0) {
            throw firstError != null ? firstError : new IOException("no input device can be opened");
        }
        Log.i(BooxEpd.TAG, "pen reader watching " + opened);
        instance = reader;
        return reader;
    }

    /** Starts reporting pen strokes; a stroke already down when this is called is skipped. */
    void resume() {
        active = true;
    }

    void pause() {
        active = false;
    }

    // ---------------------------------------------------------------- reader threads

    /** One input node and its reader thread. */
    private final class Node {
        final String path;
        final InputStream in;
        boolean pen, notPen;
        int x, y, pressure;
        boolean touch, rubber, down, downRubber, dropped;

        Node(String path, InputStream in) {
            this.path = path;
            this.in = in;
        }

        void readLoop() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
            // struct input_event: struct timeval (2 longs), __u16 type, __u16 code, __s32 value.
            int size = Process.is64Bit() ? 24 : 16;
            byte[] buffer = new byte[size * 64];
            int filled = 0;
            try {
                while (!notPen) {
                    int n = in.read(buffer, filled, buffer.length - filled);
                    if (n < 0) break;
                    filled += n;
                    int offset = 0;
                    for (; offset + size <= filled; offset += size) {
                        int at = offset + size - 8;
                        onEvent(u16(buffer, at), u16(buffer, at + 2), s32(buffer, at + 4));
                    }
                    System.arraycopy(buffer, offset, buffer, 0, filled - offset);
                    filled -= offset;
                }
            } catch (Throwable t) {
                if (pen) Log.w(BooxEpd.TAG, "pen reader stopped", t);
            }
            try {
                in.close();
            } catch (IOException ignored) {
                // Nothing left to do with it.
            }
        }

        private void onEvent(int type, int code, int value) {
            if (!pen) {
                if (type == EV_ABS && code >= ABS_MT_FIRST && code <= ABS_MT_LAST) {
                    notPen = true; // multi-touch: the touchscreen
                    return;
                }
                boolean marker = (type == EV_KEY && (code == BTN_TOOL_PEN || code == BTN_TOOL_RUBBER))
                    || (type == EV_ABS && (code == ABS_TILT_X || code == ABS_TILT_Y));
                if (!marker) return;
                synchronized (BooxRawPen.this) {
                    if (device != null && !device.equals(path)) {
                        notPen = true;
                        return;
                    }
                    device = path;
                }
                pen = true;
                Log.i(BooxEpd.TAG, "pen digitizer: " + path);
            }
            if (type == EV_ABS) {
                if (code == ABS_X) x = value;
                else if (code == ABS_Y) y = value;
                else if (code == ABS_PRESSURE) pressure = value;
            } else if (type == EV_KEY) {
                if (code == BTN_TOUCH) touch = value != 0;
                else if (code == BTN_TOOL_RUBBER) rubber = value != 0;
            } else if (type == EV_SYN) {
                if (code == SYN_DROPPED) {
                    dropped = true; // the kernel dropped events: skip until the next report
                } else if (code == SYN_REPORT) {
                    if (dropped) {
                        dropped = false;
                        return;
                    }
                    report();
                }
            }
        }

        private void report() {
            if (touch && !down) {
                if (!active) return; // touched down before arming: Samsung got this stroke's start itself
                down = true;
                downRubber = rubber;
                listener.onRawDown(downRubber, x, y, pressure);
            } else if (touch) {
                listener.onRawMove(downRubber, x, y, pressure);
            } else if (down) {
                down = false;
                listener.onRawUp(downRubber, x, y, pressure);
            }
        }
    }

    private static int u16(byte[] b, int i) {
        return (b[i] & 0xFF) | (b[i + 1] & 0xFF) << 8;
    }

    private static int s32(byte[] b, int i) {
        return (b[i] & 0xFF) | (b[i + 1] & 0xFF) << 8 | (b[i + 2] & 0xFF) << 16 | b[i + 3] << 24;
    }
}
