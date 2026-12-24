package io.github.korenkrita.simulsub.priv;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTimestamp;
import android.hardware.display.DisplayManager;
import android.view.Display;

import java.io.FileDescriptor;
import java.io.FileOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Captures the playback of one app (one uid) as 16 kHz mono float PCM, from a privileged process (root uid 0, or
 * shell uid 2000 through Shizuku/Sui).
 *
 * <p>It registers a loopback audio policy mix of its own: an AudioMix with ROUTE_FLAG_RENDER|ROUTE_FLAG_LOOP_BACK,
 * matching USAGE_MEDIA / USAGE_GAME / USAGE_UNKNOWN and the chosen uid, and allowPrivilegedPlaybackCapture (so an app
 * that opted out of capture by other apps is still heard). The public AudioPlaybackCaptureConfiguration cannot match
 * a uid; the root/shell identity has CAPTURE_MEDIA_OUTPUT + MODIFY_AUDIO_ROUTING which registering needs. The hidden
 * classes are used only through reflection (this file compiles against the public SDK deliberately).
 *
 * <p>{@link #main} is the standalone entry run by app_process from a dex shipped in the APK's assets. It writes
 * 16 kHz mono float32 little-endian PCM to stdout, events to stderr, and reads commands from stdin:
 * "apps" (the list of apps currently playing media), "stop".
 *
 * <p>The {@code start*} methods run the same capture inside the caller's own process (the Shizuku/Sui user service
 * or a root helper): the caller feeds the same PCM back to the app over its own channel.
 */
public final class PrivCapture {
    private PrivCapture() {}

    static final String TAG = "PrivCapture";

    // ---- wire protocol (also documented in PrivCaptureServer.kt) ----------------------------------------------

    /** stdout: 16 kHz mono float32 LE. stderr lines: "ready", "level <rms>", "apps <uid>:<pid>:<name>;...", "end <why>". */
    private static final String CMD_APPS = "apps";
    private static final String CMD_STOP = "stop";

    // ---- standalone process entry ---------------------------------------------------------------------------

    public static void main(String[] args) {
        String a0 = args.length > 0 ? args[0] : "";
        if (a0.equals("--apps")) { printApps(); return; }
        if (a0.equals("--displays")) { printDisplays(); return; }
        int uid = -1;
        try { if (args.length > 0) uid = Integer.parseInt(args[0]); } catch (Exception ignored) {}
        Capture c = null;
        try {
            c = new Capture(uid);
            c.open();
        } catch (Throwable t) {
            err("end " + describe(t));
            if (c != null) c.release();
            System.exit(2);
            return;
        }
        err("ready");
        final Capture cap = c;
        // stdin: "stop" ends the capture; a closed stdin (the app is gone) does too
        Thread in = new Thread(() -> {
            try {
                java.io.BufferedReader r = new java.io.BufferedReader(new java.io.InputStreamReader(System.in));
                String line;
                while ((line = r.readLine()) != null) {
                    if (line.trim().equals(CMD_STOP)) break;
                }
            } catch (Throwable ignored) {}
            cap.cancel();
        }, "priv-capture-stdin");
        in.setDaemon(true);
        in.start();
        loop(cap, new FileOutputStream(FileDescriptor.out));
    }

    // ---- the stream format between the capture and the app --------------------------------------------------

    /**
     * One block: int32 count, int64 capturedAtMs ([monoMs]: the time the block's last sample was captured), one byte
     * (1 = the HAL timestamp was used, 0 = read time), then count little-endian float samples. Both the root helper's
     * stdout and the pipe the Shizuku user service returns carry these blocks; the app reads them with
     * [readFrame] (PrivCaptureClient).
     */
    static void writeFrame(java.io.OutputStream out, float[] samples, int count, long atMs, boolean estimated) throws java.io.IOException {
        java.nio.ByteBuffer bb = java.nio.ByteBuffer.allocate(13 + count * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        bb.putInt(count).putLong(atMs).put((byte) (estimated ? 0 : 1));
        for (int i = 0; i < count; i++) bb.putFloat(samples[i]);
        out.write(bb.array());
        out.flush();
    }

    /** Reads the 16-bit PCM record into mono float samples; returns the count, or < 0 at the end. */
    private static int readBlock(Capture c, short[] s16, float[] f, int len) {
        int n = c.record.read(s16, 0, len, AudioRecord.READ_BLOCKING);
        if (n < 0) return n;
        for (int i = 0; i < n; i++) f[i] = s16[i] / 32768f;
        return n;
    }

    /** Writes the PCM to [out] and the events to [err] until stop or the audio ends. */
    private static void loop(Capture c, java.io.OutputStream out) {
        short[] s16 = new short[512];
        float[] buf = new float[512];
        long lastLevel = 0;
        try {
            while (!c.cancelled) {
                int n = readBlock(c, s16, buf, buf.length);
                if (n < 0) { err("end read " + n + " (" + describe(c.recordError(n)) + ")"); break; }
                c.framesRead += n;
                long now = System.currentTimeMillis();
                if (now - lastLevel >= 5000) {
                    lastLevel = now;
                    err("level " + rms(buf, n));
                }
                boolean hal = c.record.getTimestamp(c.ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS;
                long at = hal ? (c.ts.nanoTime + (c.framesRead - c.ts.framePosition) * 1_000_000_000L / 16_000L) / 1_000_000L
                        : System.nanoTime() / 1_000_000L;
                writeFrame(out, buf, n, at, !hal);
            }
            out.flush();
            err("end ok");
        } catch (Throwable t) {
            err("end " + describe(t));
        } finally {
            c.release();
            try { out.close(); } catch (Throwable ignored) {}
        }
    }

    private static double rms(float[] buf, int n) {
        double sq = 0;
        for (int i = 0; i < n; i++) sq += (double) buf[i] * buf[i];
        return Math.sqrt(sq / Math.max(1, n));
    }

    // ---- in-process start (the Shizuku / Sui user service) ---------------------------------------------------

    /** A running capture: cancel ends the loop; await blocks until its resources are freed. */
    public static final class Handle {
        final Capture c;
        final Thread thread;
        Handle(Capture c, Thread thread) { this.c = c; this.thread = thread; }
        /** Ends the capture (any thread). The loop notices within one 32 ms read. */
        public void cancel() { c.cancel(); }
        /** Blocks until the loop ended and its resources are freed. */
        public void await() throws InterruptedException { thread.join(); }
        public boolean isAlive() { return thread.isAlive(); }
    }

    /**
     * Starts capturing [uid] in the calling process and writes framed PCM ([writeFrame]) to [out] on its own thread
     * until cancelled, the audio ends or a write fails. Throws [IllegalStateException] (a message for the user) when
     * the policy cannot be registered or the record cannot start. Does not close [out].
     */
    public static Handle start(int uid, final java.io.OutputStream out) throws Throwable {
        final Capture c = new Capture(uid);
        try {
            c.open();
        } catch (Throwable t) {
            c.release();
            throw new IllegalStateException(describe(t), t);
        }
        Thread t = new Thread(() -> {
            short[] s16 = new short[512];
            float[] buf = new float[512];
            long lastLevel = 0;
            try {
                while (!c.cancelled) {
                    int n = readBlock(c, s16, buf, buf.length);
                    if (n < 0) { System.err.println(TAG + ": end read " + n + " (" + describe(c.recordError(n)) + ")"); break; }
                    c.framesRead += n;
                    long now = System.currentTimeMillis();
                    if (now - lastLevel >= 5000) { lastLevel = now; System.err.println(TAG + ": level " + rms(buf, n)); }
                    boolean hal = c.record.getTimestamp(c.ts, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS;
                    long at = hal ? (c.ts.nanoTime + (c.framesRead - c.ts.framePosition) * 1_000_000_000L / 16_000L) / 1_000_000L
                            : System.nanoTime() / 1_000_000L;
                    writeFrame(out, buf, n, at, !hal);
                }
            } catch (Throwable t2) {
                System.err.println(TAG + ": capture failed: " + describe(t2));
            } finally {
                c.release();
                try { out.close(); } catch (Throwable ignored) {}
            }
        }, "priv-capture");
        t.setDaemon(true);
        t.start();
        return new Handle(c, t);
    }

    // ---- the engine -----------------------------------------------------------------------------------------

    private static final class Capture {
        final int uid;
        Object policy;
        AudioRecord record;
        volatile boolean cancelled;
        final AudioTimestamp ts = new AudioTimestamp();
        long framesRead = 0;

        Capture(int uid) { this.uid = uid; }

        void open() throws Throwable {
            fixAttribution();
            Object am = newAudioManager();
            Object mix = buildMix(uid);
            Object pb = Class.forName("android.media.audiopolicy.AudioPolicy$Builder").getConstructor(Class.forName("android.content.Context")).newInstance((Object) null);
            Class<?> mixCls = Class.forName("android.media.audiopolicy.AudioMix");
            Class<?> ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule");
            // a Looper is only needed to receive focus/volume callbacks, which this policy does not use: skip it
            // (app_process has none, and setLooper(null) is refused)
            if (android.os.Looper.getMainLooper() != null)
                pb.getClass().getMethod("setLooper", android.os.Looper.class).invoke(pb, android.os.Looper.getMainLooper());
            pb.getClass().getMethod("addMix", mixCls).invoke(pb, mix);
            policy = pb.getClass().getMethod("build").invoke(pb);
            Object code = registerPolicy(am, policy);
            if (((Number) code).intValue() != 0) throw new IllegalStateException("registerAudioPolicy failed: " + code);
            record = (AudioRecord) policy.getClass().getMethod("createAudioRecordSink", mixCls).invoke(policy, mix);
            if (record == null) throw new IllegalStateException("createAudioRecordSink returned null");
            record.startRecording();
            if (record.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING)
                throw new IllegalStateException("AudioRecord did not start recording");
        }

        Throwable recordError(int code) {
            try {
                Method m = Class.forName("android.media.AudioRecord").getMethod("errorCallbackFromCode", int.class);
                return (Throwable) m.invoke(null, code);
            } catch (Throwable t) { return new IllegalStateException("code " + code); }
        }

        void cancel() {
            cancelled = true;
            // the read in progress: stop() makes it return (possibly with an error), then the loop exits
            try { if (record != null) record.stop(); } catch (Throwable ignored) {}
        }

        void release() {
            try { if (record != null) record.stop(); } catch (Throwable ignored) {}
            try { if (policy != null) unregisterPolicy(policy); } catch (Throwable ignored) {}
            try { if (record != null) record.release(); } catch (Throwable ignored) {}
            record = null;
            policy = null;
        }
    }

    /**
     * Shizuku's user service runs in app_process with the app's package attached as its attribution source, but
     * the process uid is shell (2000) or root (0): audioflinger rejects an attribution pair whose package belongs
     * to another uid. Re-point the Application's AttributionSource at the package of the uid this process runs as
     * (com.android.shell for 2000, "android" for root) so AudioRecord passes the check, as a plain app_process run
     * does on its own.
     */
    private static void fixAttribution() {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object thread = at.getMethod("currentActivityThread").invoke(null);
            if (thread == null) return;
            Object app = at.getMethod("getApplication").invoke(thread);
            if (!(app instanceof android.content.Context)) return;
            Object base = app;
            java.lang.reflect.Field mBase = android.content.ContextWrapper.class.getDeclaredField("mBase");
            mBase.setAccessible(true);
            while (base instanceof android.content.ContextWrapper) base = mBase.get(base);
            if (base == null || !base.getClass().getName().endsWith(".ContextImpl")) return;
            java.lang.reflect.Field f = base.getClass().getDeclaredField("mAttributionSource");
            f.setAccessible(true);
            Object old = f.get(base);
            int uid = android.os.Process.myUid();
            // the package must be one PermissionProvider maps to this uid (shell -> com.android.shell, root -> android);
            // querying via the app's own PackageManager returns the app's package instead, so fix it by uid
            String pkg;
            if (uid == 0) pkg = "android";
            else if (uid == android.os.Process.SHELL_UID) pkg = "com.android.shell";
            else if (uid == android.os.Process.SYSTEM_UID) pkg = "android";
            else {
                pkg = "android";
                try {
                    String[] pkgs = ((android.content.Context) app).getPackageManager().getPackagesForUid(uid);
                    if (pkgs != null && pkgs.length > 0) pkg = pkgs[0];
                } catch (Throwable ignored) {}
            }
            int deviceId = 0;
            try { deviceId = (Integer) old.getClass().getMethod("getDeviceId").invoke(old); } catch (Throwable ignored) {}
            Class<?> bc = Class.forName("android.content.AttributionSource$Builder");
            Object b = bc.getConstructor(int.class).newInstance(uid);
            bc.getMethod("setPid", int.class).invoke(b, android.os.Process.myPid());
            bc.getMethod("setPackageName", String.class).invoke(b, pkg);
            bc.getMethod("setDeviceId", int.class).invoke(b, deviceId);
            Object fixed = bc.getMethod("build").invoke(b);
            f.set(base, fixed);
        } catch (Throwable ignored) {
            // best effort: a plain app_process run (the root path) has a correct attribution already
        }
    }

    private static Object newAudioManager() throws Throwable {
        Constructor<?> ctor = Class.forName("android.media.AudioManager").getDeclaredConstructor();
        ctor.setAccessible(true);
        return ctor.newInstance();
    }

    private static Object buildMix(int uid) throws Throwable {
        Class<?> rbc = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
        Object rb = rbc.getConstructor().newInstance();
        Method addRule = rbc.getMethod("addRule", AudioAttributes.class, int.class);
        // RULE_MATCH_ATTRIBUTE_USAGE = 0x1; the usages an app's media player can use
        for (int usage : new int[]{AudioAttributes.USAGE_MEDIA, AudioAttributes.USAGE_GAME, AudioAttributes.USAGE_UNKNOWN}) {
            addRule.invoke(rb, new AudioAttributes.Builder().setUsage(usage).build(), 0x1);
        }
        if (uid >= 0) {
            // RULE_MATCH_UID = 0x1 << 2: only this app's players are looped back
            rbc.getMethod("addMixRule", int.class, Object.class).invoke(rb, 0x1 << 2, Integer.valueOf(uid));
        }
        // ignore the app's own opt-out (capture denied to normal apps); needs CAPTURE_MEDIA_OUTPUT
        rbc.getMethod("allowPrivilegedPlaybackCapture", boolean.class).invoke(rb, true);
        Object rule = rbc.getMethod("build").invoke(rb);

        Class<?> mbc = Class.forName("android.media.audiopolicy.AudioMix$Builder");
        Object mb = mbc.getConstructor(Class.forName("android.media.audiopolicy.AudioMixingRule")).newInstance(rule);
        // 16 kHz mono 16-bit PCM: the format limit of privileged capture, and what the recognizer wants
        AudioFormat fmt = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(16_000).setChannelMask(AudioFormat.CHANNEL_IN_MONO).build();
        mbc.getMethod("setFormat", AudioFormat.class).invoke(mb, fmt);
        // ROUTE_FLAG_RENDER (0x1) | ROUTE_FLAG_LOOP_BACK (0x2): still plays out the phone, a copy comes to us
        mbc.getMethod("setRouteFlags", int.class).invoke(mb, 0x1 | 0x2);
        return mbc.getMethod("build").invoke(mb);
    }

    private static Object registerPolicy(Object audioManager, Object policy) throws Throwable {
        Method m = audioManager.getClass().getDeclaredMethod("registerAudioPolicy", Class.forName("android.media.audiopolicy.AudioPolicy"));
        m.setAccessible(true);
        return m.invoke(audioManager, policy);
    }

    private static void unregisterPolicy(Object policy) throws Throwable {
        Object am = newAudioManager();
        Method m = am.getClass().getDeclaredMethod("unregisterAudioPolicy", Class.forName("android.media.audiopolicy.AudioPolicy"));
        m.setAccessible(true);
        m.invoke(am, policy);
    }

    // ---- the app list ---------------------------------------------------------------------------------------

    /** Prints the running apps: "app\tuid\tpid\tpkg\tname\tlabel\tplaying" lines, or "apps_error <why>". */
    private static void printApps() {
        try {
            for (App a : findRunningApps()) {
                err("app\t" + a.uid + "\t" + a.pid + "\t" + clean(a.pkg) + "\t" + clean(a.name) + "\t" + clean(a.label) + "\t" + (a.playing ? "1" : "0"));
            }
        } catch (Throwable t) {
            err("apps_error " + describe(t));
        }
    }

    /** Prints the displays and their visible apps: "display\t..." lines, or "displays_error <why>". */
    private static void printDisplays() {
        try {
            for (DisplayApps d : findDisplays()) err(d.row());
            err("displays_done");
        } catch (Throwable t) {
            err("displays_error " + describe(t));
        }
    }

    private static String clean(String s) {
        return s == null ? "" : s.replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
    }

    /** One running app: [uid], the process [pid], its package, process name, display label and whether it plays now. */
    public static final class App {
        public final int uid, pid;
        public final String pkg, name, label;
        public final boolean playing;
        App(int uid, int pid, String pkg, String name, String label, boolean playing) {
            this.uid = uid; this.pid = pid; this.pkg = pkg; this.name = name; this.label = label; this.playing = playing;
        }
        public String[] fields() {
            return new String[]{ String.valueOf(uid), String.valueOf(pid), pkg, name, label, playing ? "1" : "0" };
        }
    }

    /**
     * The apps running in a way the user could be hearing: in the foreground or visible, or playing media now
     * (a media player playing in the background). System processes are left out. Playing apps first.
     */
    public static List<App> findRunningApps() throws Throwable {
        Object am = newAudioManager();
        @SuppressWarnings("unchecked")
        List<Object> configs = (List<Object>) am.getClass().getMethod("getActivePlaybackConfigurations").invoke(am);
        Set<Integer> playing = new HashSet<>();
        for (Object cfg : configs) {
            try {
                int state = ((Number) cfg.getClass().getMethod("getPlayerState").invoke(cfg)).intValue();
                int uid = ((Number) cfg.getClass().getMethod("getClientUid").invoke(cfg)).intValue();
                // PLAYER_STATE_STARTED = 2; uid below 10000 = system (system_server, calls, sounds)
                if (state == 2 && uid >= 10000) playing.add(uid);
            } catch (NoSuchMethodException ignored) {
                // the public stub without state/uid (no MODIFY_AUDIO_ROUTING): nothing to mark as playing
            }
        }
        Map<Integer, String[]> byUid = new HashMap<>(); // uid -> [pkg, processName, pid, importance]
        Map<Integer, Boolean> visible = new HashMap<>();
        Object ams = Class.forName("android.app.ActivityManagerNative").getMethod("getDefault").invoke(null);
        @SuppressWarnings("unchecked")
        List<Object> procs = (List<Object>) ams.getClass().getMethod("getRunningAppProcesses").invoke(ams);
        for (Object p : procs) {
            Class<?> c = p.getClass();
            int uid = c.getField("uid").getInt(p);
            // uid below 10000 = system; our own uid is the captions app itself
            if (uid < 10000 || uid == android.os.Process.myUid()) continue;
            String name = (String) c.getField("processName").get(p);
            int imp = c.getField("importance").getInt(p);
            int pid = c.getField("pid").getInt(p);
            // IMPORTANCE_FOREGROUND (100) / VISIBLE (200) / PERCEPTIBLE (230): on screen; a playing app counts at
            // any importance (a background media player)
            boolean foreground = imp > 0 && imp <= 230;
            boolean v = foreground || playing.contains(uid);
            // the main process is named after its package; others are "package:service"
            int colon = name.indexOf(':');
            String pkg = colon > 0 ? name.substring(0, colon) : name;
            String[] cur = byUid.get(uid);
            // prefer the main process (named after the package)
            if (cur == null || (!cur[1].equals(cur[0]) && name.equals(pkg)))
                byUid.put(uid, new String[]{pkg, name, String.valueOf(pid), String.valueOf(foreground ? imp : 999)});
            visible.merge(uid, v, Boolean::logicalOr);
        }
        List<App> out = new ArrayList<>();
        for (Map.Entry<Integer, String[]> e : byUid.entrySet()) {
            int uid = e.getKey();
            String[] pn = e.getValue();
            if (Boolean.FALSE.equals(visible.get(uid))) continue;
            boolean isPlaying = playing.contains(uid);
            // an app the user opens (launcher icon) or one playing now: the rest is a ROM service
            Set<String> openable = launchable();
            if (!isPlaying && !openable.isEmpty() && !openable.contains(pn[0])) continue;
            out.add(new App(uid, Integer.parseInt(pn[2]), pn[0], pn[1], label(pn[1], pn[0]), isPlaying));
        }
        // playing first, then the most visible, then by name
        out.sort((a, b) -> {
            if (a.playing != b.playing) return a.playing ? -1 : 1;
            int ia = Integer.parseInt(byUid.get(a.uid)[3]), ib = Integer.parseInt(byUid.get(b.uid)[3]);
            if (ia != ib) return Integer.compare(ia, ib);
            return a.label.compareToIgnoreCase(b.label);
        });
        return out;
    }

    // ---- displays and the running apps on each ------------------------------------------------------------

    /** One display and the apps (package/activity) running on it. */
    public static final class DisplayApps {
        public final int id, flags, width, height;
        /** true when the display reports EDID product info (the internal screen and real HDMI / USB-C screens). */
        public final boolean product;
        public final String name;
        public final List<String> apps;
        DisplayApps(int id, int flags, int width, int height, boolean product, String name, List<String> apps) {
            this.id = id; this.flags = flags; this.width = width; this.height = height; this.product = product;
            this.name = name; this.apps = apps;
        }
        /** Wire form: display\tid\tflags\tw\th\tproduct(0/1)\tname[\tpkg/activity|label]... */
        public String row() {
            StringBuilder sb = new StringBuilder("display\t").append(id).append('\t').append(flags).append('\t')
                    .append(width).append('\t').append(height).append('\t').append(product ? "1" : "0")
                    .append('\t').append(clean(name));
            for (String a : apps) {
                int bar = a.indexOf('|');
                if (bar >= 0) {
                    String comp = a.substring(0, bar);
                    String label = clean(a.substring(bar + 1));
                    sb.append('\t').append(comp).append("\t").append(label);
                } else sb.append('\t').append(a);
            }
            return sb.toString();
        }
    }

    /**
     * All displays (internal, physical external, and virtual like OneStep / cast / extended desktop) with the top
     * activity of every visible task on each. The task query uses the hidden IActivityTaskManager.getTasks, available
     * from the shell/root identity this helper runs as. Sorted: default display first, then by id.
     */
    public static List<DisplayApps> findDisplays() throws Throwable {
        android.content.Context ctx = systemContext();
        if (ctx == null) throw new IllegalStateException("no system context");
        DisplayManager dm = (DisplayManager) ctx.getSystemService(android.content.Context.DISPLAY_SERVICE);
        if (dm == null) throw new IllegalStateException("no DisplayManager");
        // displayId -> "pkg/activity" list (visible tasks only, in task order)
        Map<Integer, List<String>> appsByDisplay = new HashMap<>();
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Object binder = sm.getMethod("getService", String.class).invoke(null, "activity_task");
            Class<?> stub = Class.forName("android.app.IActivityTaskManager$Stub");
            Object svc = stub.getMethod("asInterface", Class.forName("android.os.IBinder")).invoke(null, binder);
            if (svc != null) {
                Method getTasks = svc.getClass().getMethod("getTasks", int.class, boolean.class, boolean.class, int.class);
                @SuppressWarnings("unchecked")
                List<Object> tasks = (List<Object>) getTasks.invoke(svc, 100, false, true, -1);
                for (Object t : tasks) {
                    try {
                        // only tasks actually visible on their display: a stopped task left in history is not an app
                        // shown there
                        try {
                            Object vis = t.getClass().getMethod("isVisible").invoke(t);
                            if (Boolean.FALSE.equals(vis)) continue;
                        } catch (Throwable ignored) {}
                        int displayId = t.getClass().getField("displayId").getInt(t);
                        Object top = t.getClass().getField("topActivity").get(t);
                        if (top == null) top = t.getClass().getField("baseActivity").get(t);
                        if (top == null) continue;
                        // ComponentName -> "pkg/activity" (flattenToShortString gives pkg/short.Activity)
                        String value = String.valueOf(top);
                        int brace = value.indexOf('{'); int close = value.lastIndexOf('}');
                        if (brace >= 0 && close > brace) value = value.substring(brace + 1, close).replace(' ', '/');
                        else if (top instanceof android.content.ComponentName)
                            value = ((android.content.ComponentName) top).getPackageName() + "/" + ((android.content.ComponentName) top).getClassName();
                        List<String> list = appsByDisplay.get(displayId);
                        if (list == null) { list = new ArrayList<>(); appsByDisplay.put(displayId, list); }
                        String label = "";
                        try {
                            if (top instanceof android.content.ComponentName)
                                label = label(null, ((android.content.ComponentName) top).getPackageName());
                        } catch (Throwable ignored) {}
                        String entry = value + "|" + label;
                        if (!list.contains(entry)) list.add(entry);
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable ignored) {
            // no activity service (unlikely from root/shell): displays still list without apps
        }
        List<DisplayApps> out = new ArrayList<>();
        for (Display d : dm.getDisplays()) {
            if (!d.isValid()) continue;
            List<String> apps = appsByDisplay.get(d.getDisplayId());
            boolean product = false;
            try { product = d.getDeviceProductInfo() != null; } catch (Throwable ignored) {}
            out.add(new DisplayApps(d.getDisplayId(), d.getFlags(), d.getWidth(), d.getHeight(), product,
                    d.getName() == null ? "" : d.getName(), apps == null ? new ArrayList<String>() : apps));
        }
        out.sort((a, b) -> {
            if (a.id == Display.DEFAULT_DISPLAY) return b.id == Display.DEFAULT_DISPLAY ? 0 : -1;
            if (b.id == Display.DEFAULT_DISPLAY) return 1;
            return Integer.compare(a.id, b.id);
        });
        return out;
    }

    /** The app's display name (the launcher label), or its [processName] when the package manager cannot say.
     */
    private static String label(String processName, String pkg) {
        try {
            android.content.Context ctx = systemContext();
            if (ctx != null) {
                android.content.pm.PackageManager pm = ctx.getPackageManager();
                android.content.pm.ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
                CharSequence l = pm.getApplicationLabel(ai);
                if (l != null && l.length() > 0) return l.toString();
            }
        } catch (Throwable ignored) {}
        return processName;
    }

    private static volatile Set<String> sLaunchable;

    /** Packages with a launcher icon (what a user picks from): drawn once per process. Empty when unavailable. */
    private static Set<String> launchable() {
        Set<String> set = sLaunchable;
        if (set != null) return set;
        synchronized (PrivCapture.class) {
            if (sLaunchable != null) return sLaunchable;
            Set<String> s = new HashSet<>();
            try {
                android.content.Context ctx = systemContext();
                if (ctx != null) {
                    android.content.Intent i = new android.content.Intent(android.content.Intent.ACTION_MAIN)
                            .addCategory(android.content.Intent.CATEGORY_LAUNCHER);
                    @SuppressWarnings("unchecked")
                    List<android.content.pm.ResolveInfo> ris = ctx.getPackageManager().queryIntentActivities(i, 0);
                    for (android.content.pm.ResolveInfo ri : ris) s.add(ri.activityInfo.packageName);
                }
            } catch (Throwable ignored) {}
            sLaunchable = s;
            return s;
        }
    }

    private static volatile android.content.Context sContext;

    /** The user service's Context (or another host's): preferred for app labels when set. */
    public static void setContext(android.content.Context ctx) { sContext = ctx; }

    /**
     * A Context for package labels: the host's when set, else the system context, built once per process through
     * ActivityThread.systemMain (the pattern Shizuku's own user services use). Null when neither is possible.
     */
    private static android.content.Context systemContext() {
        if (sContext != null) return sContext;
        synchronized (PrivCapture.class) {
            if (sContext != null) return sContext;
            try {
                if (android.os.Looper.getMainLooper() == null) android.os.Looper.prepareMainLooper();
                Object at = Class.forName("android.app.ActivityThread").getMethod("systemMain").invoke(null);
                sContext = (android.content.Context) at.getClass().getMethod("getSystemContext").invoke(at);
            } catch (Throwable ignored) {
                return null;
            }
            return sContext;
        }
    }

    // ---- text helpers ---------------------------------------------------------------------------------------

    private static void err(String s) { System.err.println(s); System.err.flush(); }

    private static String describe(Throwable t) {
        while ((t instanceof InvocationTargetException) && t.getCause() != null && t.getCause() != t) t = t.getCause();
        String m = t.getMessage();
        return t.getClass().getSimpleName() + (m == null ? "" : ": " + m);
    }
}
