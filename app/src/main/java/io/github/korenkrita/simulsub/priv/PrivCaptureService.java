package io.github.korenkrita.simulsub.priv;

import android.content.Context;
import android.os.ParcelFileDescriptor;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * The Shizuku/Sui user service: runs inside the process Shizuku starts as shell (uid 2000) or root (uid 0), with
 * that identity's permissions. It records the chosen app ([PrivCapture]) and lists running apps for the picker.
 * Started by [PrivCaptureClient] through {@code Shizuku.bindUserService}.
 */
public class PrivCaptureService extends IPrivCapture.Stub {
    /** Shizuku tries this constructor on v13+ (the Context Shizuku creates for the package). */
    public PrivCaptureService(Context context) {
        if (context != null) PrivCapture.setContext(context);
    }

    public PrivCaptureService() {}

    private final AtomicInteger nextToken = new AtomicInteger(1);
    private final Map<Integer, String[]> lists = new ConcurrentHashMap<>();
    private final Map<Integer, Boolean> done = new ConcurrentHashMap<>();
    private final Map<Integer, String[]> displayLists = new ConcurrentHashMap<>();
    private final Map<Integer, Boolean> displayDone = new ConcurrentHashMap<>();
    private volatile PrivCapture.Handle handle;
    private ParcelFileDescriptor writeEnd;

    @Override
    public int requestApps() {
        final int token = nextToken.getAndIncrement();
        done.put(token, false);
        Thread t = new Thread(() -> {
            try {
                List<PrivCapture.App> apps = PrivCapture.findRunningApps();
                String[] rows = new String[apps.size()];
                for (int i = 0; i < rows.length; i++) rows[i] = String.join("\t", apps.get(i).fields());
                lists.put(token, rows);
            } catch (Throwable e) {
                lists.put(token, new String[]{"!" + describe(e)});
            } finally {
                done.put(token, true);
            }
        }, "priv-apps");
        t.setDaemon(true);
        t.start();
        return token;
    }

    @Override
    public boolean appsDone(int token) {
        return Boolean.TRUE.equals(done.get(token));
    }

    @Override
    public String[] apps(int token) {
        String[] r = lists.remove(token);
        done.remove(token);
        return r == null ? new String[0] : r;
    }

    @Override
    public int requestDisplays() {
        final int token = nextToken.getAndIncrement();
        displayDone.put(token, false);
        Thread t = new Thread(() -> {
            try {
                List<PrivCapture.DisplayApps> displays = PrivCapture.findDisplays();
                String[] rows = new String[displays.size()];
                for (int i = 0; i < rows.length; i++) rows[i] = displays.get(i).row();
                displayLists.put(token, rows);
            } catch (Throwable e) {
                displayLists.put(token, new String[]{"!" + describe(e)});
            } finally {
                displayDone.put(token, true);
            }
        }, "priv-displays");
        t.setDaemon(true);
        t.start();
        return token;
    }

    @Override
    public boolean displaysDone(int token) {
        return Boolean.TRUE.equals(displayDone.get(token));
    }

    @Override
    public String[] displays(int token) {
        String[] r = displayLists.remove(token);
        displayDone.remove(token);
        return r == null ? new String[0] : r;
    }

    @Override
    public ParcelFileDescriptor start(int uid) {
        // this binder thread still carries the app's calling identity; AudioPolicy's permission check reads
        // Binder.getCallingUid(), so it must see the service's own uid (shell 2000 / root 0), not the app's
        long token = android.os.Binder.clearCallingIdentity();
        try {
            stop();
            try {
                ParcelFileDescriptor[] pipe = ParcelFileDescriptor.createPipe();
                // the read end goes back to the app through the binder; the write end stays here
                ParcelFileDescriptor read = pipe[0];
                ParcelFileDescriptor write = pipe[1];
                writeEnd = write;
                handle = PrivCapture.start(uid, new ParcelFileDescriptor.AutoCloseOutputStream(write));
                return read;
            } catch (Throwable e) {
                stop();
                throw new IllegalStateException(describe(e));
            }
        } finally {
            android.os.Binder.restoreCallingIdentity(token);
        }
    }

    @Override
    public boolean running() {
        PrivCapture.Handle h = handle;
        return h != null && h.isAlive();
    }

    @Override
    public void stop() {
        PrivCapture.Handle h = handle;
        handle = null;
        if (h != null) {
            h.cancel();
            try { h.await(); } catch (InterruptedException ignored) {}
        }
        ParcelFileDescriptor w = writeEnd;
        writeEnd = null;
        if (w != null) try { w.close(); } catch (Throwable ignored) {}
    }

    @Override
    public void destroy() {
        stop();
        System.exit(0);
    }

    private static String describe(Throwable t) {
        while (t.getCause() != null && t.getCause() != t && (t.getMessage() == null || t instanceof java.lang.reflect.InvocationTargetException)) t = t.getCause();
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : ": " + m);
    }
}
