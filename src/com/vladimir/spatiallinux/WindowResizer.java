package com.vladimir.spatiallinux;

import android.os.IBinder;
import android.util.Log;
import android.view.View;

import java.lang.reflect.Method;

/**
 * Resizes this app's window on headsets that place every plain 2D window in portrait
 * and offer no manifest switch for it, but expose a system "spatial_container" service:
 * look the window's container up by window token, then resizeSpatialContainer(id,
 * {w, h, depth}). Sizes are container units (a default 2D window is 1080 x 1920 x 1280).
 * Where the service doesn't exist this does nothing; failures are only logged.
 */
final class WindowResizer {
    private WindowResizer() { }

    /** Call once the view is attached (it needs a window token). */
    static void resize(View attached, int w, int h) {
        attached.post(() -> {
            try {
                IBinder token = attached.getWindowToken();
                if (token == null) { Log.w(LinuxEnv.TAG, "WindowResizer: no window token yet"); return; }
                Object mgr = manager();
                Object info = mgr.getClass().getMethod("getSpatialContainerInfoByWindowToken", IBinder.class).invoke(mgr, token);
                if (info == null) { Log.w(LinuxEnv.TAG, "WindowResizer: no container for window"); return; }
                int id = info.getClass().getField("containerId").getInt(info);
                Method resize = mgr.getClass().getMethod("resizeSpatialContainer", int.class, int[].class);
                resize.invoke(mgr, id, new int[]{w, h, 1280});
                Log.i(LinuxEnv.TAG, "WindowResizer: resized container " + id + " to " + w + "x" + h);
            } catch (Throwable t) {
                Log.w(LinuxEnv.TAG, "WindowResizer: resize unavailable: " + t);
            }
        });
    }

    private static Object manager() throws Exception {
        IBinder b = (IBinder) Class.forName("android.os.ServiceManager")
                .getMethod("getService", String.class).invoke(null, "spatial_container");
        if (b == null) throw new IllegalStateException("spatial_container service not found");
        return Class.forName("com.spatial.app.ISpatialContainerManager$Stub")
                .getMethod("asInterface", IBinder.class).invoke(null, b);
    }
}
