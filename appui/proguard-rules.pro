# ML Kit (m0c-lib's text recognition) finds its parts by reflection through MlKitInitProvider; R8 dropped their
# no-argument constructors, so in a release build "Could not instantiate ...Registrar" and OCR never initialised.
-keep class * implements com.google.firebase.components.ComponentRegistrar { <init>(); }
