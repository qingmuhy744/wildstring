-keepattributes Signature,RuntimeVisibleAnnotations,AnnotationDefault
-keep class com.wildstring.app.data.** { *; }

# Keep release builds on the legacy BasicTextField size/min-size path
# (see WildStringApplication). R8 would otherwise constant-fold the
# default `true` and ignore the runtime assignment.
-assumevalues class androidx.compose.foundation.ComposeFoundationFlags {
    public static boolean isBasicTextFieldMinSizeOptimizationEnabled return false;
    public static boolean isBasicTextFieldHeightInLinesOptimizationEnabled return false;
    public static boolean isBasicTextFieldSizeOptimizationEnabled return false;
}

# Firebase Components / ML Kit instantiate ComponentRegistrar subclasses via
# reflective no-arg Class.getDeclaredConstructor(). R8 full mode strips
# default constructors when only the class is kept by library consumer rules.
-keep class * implements com.google.firebase.components.ComponentRegistrar {
    public <init>();
}

# Local JSON persistence models serialized via Gson outside com.wildstring.app.data.**
-keep class com.wildstring.app.ui.StoredPageNote { *; }
-keep class com.wildstring.app.ui.PdfBrush { *; }

# Both reader libraries resolve Kotlin entry points by their exact JNI names and descriptors.
-keep,includedescriptorclasses class com.wildstring.app.data.OnDeviceReaderJni { *; }
