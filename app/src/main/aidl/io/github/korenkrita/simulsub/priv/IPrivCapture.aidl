package io.github.korenkrita.simulsub.priv;

import android.os.ParcelFileDescriptor;

/**
 * The privileged capture service running in the Shizuku/Sui user service (uid 2000, or 0 when Sui runs as root):
 * it records the chosen app's playback with an audio policy mix of its own and streams 16 kHz mono float PCM to the
 * app through a pipe.
 */
interface IPrivCapture {
    // ---- the app list ----
    /** A new list token; listing runs on its own thread. */
    int requestApps() = 1;
    boolean appsDone(int token) = 2;
    /** One "uid\tpid\tpkg\tname\tlabel\tplaying" per app, or "!" + error. */
    String[] apps(int token) = 3;

    // ---- the capture ----
    /**
     * Starts capturing app [uid]: returns the read end of a pipe of framed PCM (see PrivCapture.writeFrame), or
     * throws with a message for the user.
     */
    ParcelFileDescriptor start(int uid) = 4;
    boolean running() = 5;
    void stop() = 6;

    // ---- displays and the running apps on each ----
    /** A new display-list token; listing runs on its own thread. */
    int requestDisplays() = 7;
    boolean displaysDone(int token) = 8;
    /** One row per display: "display\tid\tflags\tw\th\tname[\tpkg/activity...]". */
    String[] displays(int token) = 9;

    /** Reserved by Shizuku: called to destroy the user service. */
    void destroy() = 16777114;
}
