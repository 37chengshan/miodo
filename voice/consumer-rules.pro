# sherpa-onnx is reached from Kotlin through JNI; its classes and native entry points must survive R8.
-keep class com.k2fsa.sherpa.onnx.** { *; }
-keepclassmembers class com.k2fsa.sherpa.onnx.** { native <methods>; }
-dontwarn com.k2fsa.sherpa.onnx.**
