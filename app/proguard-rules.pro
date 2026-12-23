# sherpa-onnx: the native library finds the Kotlin config/result classes and their fields by name (FindClass,
# GetFieldID) and calls back into them, so nothing in the package may be renamed or removed.
-keep class com.k2fsa.sherpa.onnx.** { *; }

# Exception class names are written to session logs (Jev.kt Calls.why: e.javaClass.name); keep them readable.
-keepnames class * extends java.lang.Throwable

# The privileged capture helper: Shizuku starts PrivCaptureService by name and instantiates it with (Context) / (),
# and the AIDL stub, the user-service class and its Binder/parcel helpers must keep their names and members.
-keep class io.github.korenkrita.simulsub.priv.** { *; }
-keep class io.github.korenkrita.simulsub.priv.IPrivCapture$Stub { *; }
-keep class io.github.korenkrita.simulsub.priv.IPrivCapture$Stub$Proxy { *; }
# Shizuku / Sui user-service binder plumbing
-keep class rikka.shizuku.** { *; }
-keep class rikka.sui.** { *; }
-dontwarn rikka.shizuku.**
-dontwarn rikka.sui.**
