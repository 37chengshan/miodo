# ML Kit (m0c-lib's text recognition) finds its parts by reflection through MlKitInitProvider; R8 dropped their
# no-argument constructors, so in a release build "Could not instantiate ...Registrar" and OCR never initialised.
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }

# ------------------------------------------------------------------------------------------------
# Release keep rules (12-01). Three reflective boundaries R8 cannot see on its own:
#   1. Android instantiates every AndroidManifest component by class name when it launches.
#   2. The accessibility service is bound and driven by the framework.
#   3. kotlinx.serialization resolves generated serializers and sealed-class annotations at runtime.
# Production code's other reflection targets AOSP framework classes only (R8 never renames the platform);
# the one own-field lookup (FolderSandboxHost.files) was removed in 0daf4a80.

# Manifest entry points. AGP already feeds aapt's manifest keeps to R8, but these are the names whose loss
# would break the app outright, so keep the exact names and constructors explicitly.
-keep class dev.pocketagent.appui.MiodoApplication { <init>(); }
-keep class dev.pocketagent.appui.MainActivity { <init>(); }
-keep class dev.pocketagent.appui.inbox.InboxActivity { <init>(); }
-keep class dev.pocketagent.appui.CapsuleTileService { <init>(); }
-keep class dev.pocketagent.appui.voice.VoiceCallService { <init>(); }
-keep class dev.pocketagent.appui.NotificationActions { <init>(); }
-keep class dev.pocketagent.m0c.ShellProofReceiver { <init>(); }
-keep class dev.pocketagent.m0c.display.PairingForegroundService { <init>(); }
-keep class dev.pocketagent.m0c.ApprovalActivity { <init>(); }

# The accessibility service: the system binds it by the manifest name and drives its whole lifecycle.
# Keep the members too: a renamed/removed field or callback was the release-only crash class on the vivo
# (11-30, NoSuchFieldException in FolderSandboxHost), and this class is the app's only accessibility entry.
-keep class dev.pocketagent.m0c.M0cService { *; }

# 11-30 vivo release crash: MikaCapabilityAdapters read FolderSandboxHost's `files` field with
# getDeclaredField("files"); R8 renamed it and the WeChat run died after 8 s (No field files in class os1).
# The code reads the property directly now (0daf4a80), but the field name stays part of the release
# contract that verifyReleaseReflectionNames checks against R8's mapping. Proven by building without this
# rule: R8 emitted `FolderGrants grants -> a` / `FolderFiles files -> b`, and the build check failed.
-keepclassmembers class dev.pocketagent.agent.files.FolderSandboxHost {
    *** files;
}

# kotlinx.serialization (mika-loop-core's @Serializable messages, run records, routes, triggers and memory
# types). The plugin generates a `$serializer` per type and exposes it through the companion `serializer()`;
# R8 full mode otherwise removes the `@Serializable` annotation that sealed/polymorphic dispatch reads.
# Keep both surfaces for every serializable type in the module, not only the ones a static call reaches today.
-keepattributes RuntimeVisibleAnnotations,AnnotationDefault
-keep,includedescriptorclasses class com.wangzan101.mika.core.**$$serializer { *; }
-keepclassmembers class com.wangzan101.mika.core.** {
    *** Companion;
    kotlinx.serialization.KSerializer serializer(...);
}
