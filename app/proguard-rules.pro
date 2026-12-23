# Add project specific ProGuard rules here.
#
# The release build enables R8 minification and resource shrinking. The app
# depends on JNI, annotation-processor codegen and name-based reflection in
# several places, so these keep rules are required: enabling minification
# without them can reintroduce a java.lang.UnsatisfiedLinkError from zstd-jni
# on the first .tar.zst import. R8 does not touch .so files, but it does
# rename and strip the *Java* classes that JNI binds to by exact name, which
# breaks the binding just as hard.

# ---------------------------------------------------------------------------
# zstd-jni (.tar.zst rootfs import)
# ---------------------------------------------------------------------------
# Native methods bind by fully-qualified class name + method name at runtime
# (Java_com_github_luben_zstd_ZstdInputStreamNoFinalizer_decompressStream and
# 143 other symbols exported from libzstd-jni-1.5.6-5.so). Renaming any of
# these classes detaches them from their native implementation.
# Native.load() also builds a library name from a String constant and calls
# System.loadLibrary with it, so the loader itself must survive intact.
-keep class com.github.luben.zstd.** { *; }
-keepclasseswithmembernames class com.github.luben.zstd.** {
    native <methods>;
}

# ---------------------------------------------------------------------------
# XZ codec (.tar.xz rootfs import)
# ---------------------------------------------------------------------------
# commons-compress reaches org.tukaani.xz through XZCompressorInputStream.
# Pure Java (no JNI), but keep it so shrinking cannot drop it as
# apparently-unreachable — the entry point is selected at runtime from an
# archive's magic bytes, which R8 cannot see.
-keep class org.tukaani.xz.** { *; }
-dontwarn org.tukaani.xz.**

# ---------------------------------------------------------------------------
# commons-compress
# ---------------------------------------------------------------------------
# RealArchiveValidator/StagedRootFsInstaller instantiate the concrete stream
# classes directly rather than via CompressorStreamFactory, so the
# ServiceLoader path is not currently used — but keep the service-discovered
# types anyway so that switching to the factory later does not fail at
# runtime with a confusing "no such compressor" error.
-keep class org.apache.commons.compress.** { *; }
-dontwarn org.apache.commons.compress.**

# ---------------------------------------------------------------------------
# snakeyaml (rootfs config.yaml / metadata parsing)
# ---------------------------------------------------------------------------
# R8's release pass reports missing `java.beans.*` classes
# referenced from snakeyaml's JavaBeans introspector path. android.jar has no
# java.beans package, and Linexa uses snakeyaml's explicit node API (not POJO
# bean mapping), so that path is unreachable. Silence the missing-class check
# rather than keeping dead bean-introspection code.
-dontwarn java.beans.**

# ---------------------------------------------------------------------------
# terminal-lib / nhterm (real-PTY backend, libneoterm.so)
# ---------------------------------------------------------------------------
# Same JNI name-binding argument as zstd-jni. ExtraKeysView is additionally
# inflated from res/layout/extra_keys_view.xml by fully-qualified name, so it
# must keep both its name and its (Context, AttributeSet) constructor.
-keep class com.offsec.nhterm.** { *; }
-keepclasseswithmembernames class com.offsec.nhterm.** {
    native <methods>;
}
-keep class com.offsec.nhterm.frontend.session.view.extrakey.ExtraKeysView {
    public <init>(android.content.Context, android.util.AttributeSet);
}

# ---------------------------------------------------------------------------
# terminal-emulator (vendored TAE backend, libtermux.so)
# ---------------------------------------------------------------------------
# `com.termux.terminal.JNI` is a package-private class whose four native
# methods bind to libtermux.so by *fully-qualified class + method name*
# (`Java_com_termux_terminal_JNI_createSubprocess`, `_setPtyWindowSize`,
# `_waitFor`, `_close`). The nhterm rules above cover the separate
# terminal-lib dependency; every real PTY in this app goes through the
# vendored `:terminal-emulator` (`TermuxPtySession` → `TerminalSession` →
# `JNI`), so renaming or stripping this class would fail the first terminal
# open with UnsatisfiedLinkError instead of a diagnostic. Kept explicit
# (rather than a package-wide keep) so the vendored classes can still shrink
# around the four JNI entry points.
-keep class com.termux.terminal.JNI { *; }
-keepclasseswithmembernames class com.termux.terminal.** {
    native <methods>;
}

# ---------------------------------------------------------------------------
# kotlinx.serialization
# ---------------------------------------------------------------------------
# The plugin generates $$serializer objects that are looked up by name.
# WorkspaceStatus is a sealed hierarchy persisted through a Room
# TypeConverter, so its subclasses must keep their serializers.
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keep,includedescriptorclasses class com.fem.linexa.**$$serializer { *; }
-keepclassmembers class com.fem.linexa.** {
    *** Companion;
}
-keepclasseswithmembers class com.fem.linexa.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ---------------------------------------------------------------------------
# Room
# ---------------------------------------------------------------------------
# Room ships consumer rules in its AAR that cover the generated *_Impl
# classes, which are instantiated via Class.forName. This is belt-and-braces
# for the entity/DAO types this project actually declares.
-keep class com.fem.linexa.data.room.** { *; }
-keep class com.fem.linexa.domain.workspace.WorkspaceMetadata { *; }

# Hilt/Dagger intentionally omitted: hilt-android ships its own consumer
# ProGuard rules, and Dagger's generated code is statically referenced (no
# reflection), so no manual keeps are required.
