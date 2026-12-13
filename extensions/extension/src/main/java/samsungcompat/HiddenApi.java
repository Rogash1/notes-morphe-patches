package samsungcompat;

import android.util.Log;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.reflect.Field;
import java.lang.reflect.Member;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Lets this app call hidden framework methods (the BOOX pen API) on Android versions where reflection on
 * reflection no longer gets around the hidden-API checks (Android 16 on the BOOX Note Air6 C).
 *
 * <p>Same technique as LSPosed's HiddenApiBypass (Apache-2.0): ART keeps a class's methods in a native ArtMethod
 * array; pointing a scratch MethodHandle at an entry and asking it for its member yields a java.lang.reflect.Method
 * without the lookup check. With that, VMRuntime.setHiddenApiExemptions exempts the given signature prefixes, after
 * which plain reflection works. The mirror classes below copy the field layout of ART's own classes (taken from the
 * device's core-oj.jar, Android 16); a self-test on {@link NeverCall} checks the layout before anything is used.
 */
final class HiddenApi {
    private static final String TAG = BooxEpd.TAG;

    private HiddenApi() {}

    // ---- mirrors of ART classes: same field names and types, so ART lays them out at the same offsets.

    @SuppressWarnings("unused")
    private static class MethodHandleMirror {
        private Object type;
        private Object asTypeCache;
        private Object cachedSpreadInvoker;
        protected int handleKind;
        protected long artFieldOrMethod;
    }

    @SuppressWarnings("unused")
    private static final class MethodHandleImplMirror extends MethodHandleMirror {
        private Object field;
        private long target;
        private Object targetClassOrMethodHandleInfo;
    }

    @SuppressWarnings("unused")
    private static final class HandleInfoMirror {
        private Object member;
        private Object handle;
    }

    @SuppressWarnings("unused")
    private static final class ClassMirror {
        private transient Object classLoader;
        private transient Object componentType;
        private transient Object dexCache;
        private transient Object extData;
        private transient Object[] ifTable;
        private transient String name;
        private transient Object superClass;
        private transient Object vtable;
        private transient long fields;
        private transient long methods;
        private transient int accessFlags;
        private transient int classFlags;
        private transient int classSize;
        private transient int clinitThreadId;
        private transient int dexClassDefIndex;
        private transient volatile int dexTypeIndex;
        private transient int numReferenceInstanceFields;
        private transient int numReferenceStaticFields;
        private transient int objectSize;
        private transient int objectSizeAllocFastPath;
        private transient int primitiveType;
        private transient int referenceInstanceOffsets;
        private transient int status;
        private transient short copiedMethodsOffset;
        private transient short virtualMethodsOffset;
    }

    @SuppressWarnings("unused")
    private static final class NeverCall {
        private static void a() {}

        private static void b() {}
    }

    // ---- sun.misc.Unsafe, by reflection (not in the SDK stubs)

    private static Object unsafe;
    private static Method objectFieldOffset, getLongObj, getIntAddr, putLongObj, getObject, putObject;
    private static long artOffset, infoOffset, methodsOffset, memberOffset, artMethodSize, artMethodBias;
    private static boolean tried, ready;

    private static synchronized boolean init() {
        if (tried) return ready;
        tried = true;
        try {
            Class<?> unsafeClass = Class.forName("sun.misc.Unsafe");
            Field theUnsafe = unsafeClass.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            unsafe = theUnsafe.get(null);
            objectFieldOffset = unsafeClass.getMethod("objectFieldOffset", Field.class);
            getLongObj = unsafeClass.getMethod("getLong", Object.class, long.class);
            getIntAddr = unsafeClass.getMethod("getInt", long.class);
            putLongObj = unsafeClass.getMethod("putLong", Object.class, long.class, long.class);
            getObject = unsafeClass.getMethod("getObject", Object.class, long.class);
            putObject = unsafeClass.getMethod("putObject", Object.class, long.class, Object.class);

            artOffset = offset(MethodHandleMirror.class, "artFieldOrMethod");
            infoOffset = offset(MethodHandleImplMirror.class, "targetClassOrMethodHandleInfo");
            methodsOffset = offset(ClassMirror.class, "methods");
            memberOffset = offset(HandleInfoMirror.class, "member");

            Method a = NeverCall.class.getDeclaredMethod("a");
            Method b = NeverCall.class.getDeclaredMethod("b");
            a.setAccessible(true);
            b.setAccessible(true);
            MethodHandles.Lookup lookup = MethodHandles.lookup();
            long aAddr = (Long) getLongObj.invoke(unsafe, lookup.unreflect(a), artOffset);
            long bAddr = (Long) getLongObj.invoke(unsafe, lookup.unreflect(b), artOffset);
            long aMethods = (Long) getLongObj.invoke(unsafe, NeverCall.class, methodsOffset);
            artMethodSize = bAddr - aAddr;
            artMethodBias = aAddr - aMethods - artMethodSize;
            if (artMethodSize <= 0 || artMethodSize > 256) throw new IllegalStateException("ArtMethod size " + artMethodSize);

            // Self-test: walking NeverCall's own methods must find a() and b().
            boolean foundA = false, foundB = false;
            for (Member m : declaredMethods(NeverCall.class)) {
                foundA |= "a".equals(m.getName());
                foundB |= "b".equals(m.getName());
            }
            if (!foundA || !foundB) throw new IllegalStateException("layout self-test failed");
            ready = true;
        } catch (Throwable t) {
            Log.w(TAG, "Hidden API bypass unavailable on this Android version: " + t);
        }
        return ready;
    }

    private static long offset(Class<?> mirror, String field) throws ReflectiveOperationException {
        return (Long) objectFieldOffset.invoke(unsafe, mirror.getDeclaredField(field));
    }

    /** All methods and constructors of [type], hidden ones included. */
    private static List<Member> declaredMethods(Class<?> type) throws ReflectiveOperationException {
        List<Member> list = new ArrayList<>();
        Method scratch = NeverCall.class.getDeclaredMethod("a");
        scratch.setAccessible(true);
        MethodHandles.Lookup lookup = MethodHandles.lookup();
        MethodHandle handle = lookup.unreflect(scratch);
        long methods = (Long) getLongObj.invoke(unsafe, type, methodsOffset);
        if (methods == 0) return list;
        int count = (Integer) getIntAddr.invoke(unsafe, methods);
        if (count < 0 || count > 65535) throw new IllegalStateException("method count " + count);
        for (int i = 0; i < count; i++) {
            long method = methods + i * artMethodSize + artMethodBias;
            putLongObj.invoke(unsafe, handle, artOffset, method);
            putObject.invoke(unsafe, handle, infoOffset, null);
            try {
                lookup.revealDirect(handle);
            } catch (Throwable ignored) {
                // reveal() stored the member before the access check threw.
            }
            Object info = getObject.invoke(unsafe, handle, infoOffset);
            if (info == null) continue;
            Object member = getObject.invoke(unsafe, info, memberOffset);
            if (member instanceof Member) list.add((Member) member);
        }
        return list;
    }

    private static Method declared(Class<?> type, String name, Class<?>... params) throws ReflectiveOperationException {
        for (Member m : declaredMethods(type)) {
            if (m instanceof Method && m.getName().equals(name)
                && java.util.Arrays.equals(((Method) m).getParameterTypes(), params)) {
                Method method = (Method) m;
                method.setAccessible(true);
                return method;
            }
        }
        throw new NoSuchMethodException(type.getName() + "." + name);
    }

    /** Exempts members whose signatures start with one of [prefixes] (e.g. "Landroid/onyx/") from the checks. */
    static boolean exempt(String... prefixes) {
        if (!init()) return false;
        try {
            Class<?> vmRuntime = Class.forName("dalvik.system.VMRuntime");
            Object runtime = declared(vmRuntime, "getRuntime").invoke(null);
            declared(vmRuntime, "setHiddenApiExemptions", String[].class).invoke(runtime, (Object) prefixes);
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "Hidden API exemption through ArtMethod failed: " + t);
            return false;
        }
    }
}
