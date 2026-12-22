# R8 keep rules (release minify enabled in the v1.3.21 patch). The
# app code needs almost no keeps: no reflection, no name-based
# serialization (org.json with manual keys, DataStore string keys,
# string nav routes), no WebView JS interfaces. The keeps below are
# for the libraries with JNI or reflective surfaces:
#
# ONNX Runtime (offline OCR) — native code calls back into these
# Java classes by name through JNI.
-keep class ai.onnxruntime.** { *; }
# PdfBox-Android (PDF Tools) — loads font/CMap resources and some
# providers reflectively; keeping the whole shaded tree is the
# documented-safe option.
-keep class com.tom_roush.** { *; }
# PdfBox's JPEG 2000 (JPX) filter references an optional JP2 library
# that is not bundled — those classes are absent from the unminified
# APK too, so silencing R8's missing-class error changes nothing.
-dontwarn com.gemalto.jp2.**
# WorkManager stores the worker's class name in its database, so
# already-enqueued periodic sync work would break if R8 renamed it.
-keep class com.shawnrodis.toolbox.data.SyncWorker { *; }

-keepattributes Signature
-keepattributes *Annotation*
