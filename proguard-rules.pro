# R8 shrinking & release optimization rules for Ambient Home 3.2.x (Pure Kotlin)
-keep public class com.will.ambienthome.MainActivity { public <init>(); }
-keep public class com.will.ambienthome.SettingsActivity { public <init>(); }
-keep public class com.will.ambienthome.LanWebRemoteService { public <init>(); }
-keep public class com.will.ambienthome.data.AmbientNotificationListener { public <init>(); }
-keep public class com.will.ambienthome.data.SleepTimerReceiver { public <init>(); }

-keepclassmembers class * extends java.lang.Enum {
    public static **[] values();
    public static ** valueOf(java.lang.String);
}

-repackageclasses ''
-allowaccessmodification
-assumenosideeffects class kotlin.jvm.internal.Intrinsics {
    public static void checkNotNullParameter(java.lang.Object, java.lang.String);
    public static void checkParameterIsNotNull(java.lang.Object, java.lang.String);
    public static void checkNotNullExpressionValue(java.lang.Object, java.lang.String);
    public static void checkExpressionValueIsNotNull(java.lang.Object, java.lang.String);
    public static void checkReturnedValueIsNotNull(java.lang.Object, java.lang.String);
    public static void checkFieldIsNotNull(java.lang.Object, java.lang.String);
    public static void checkNotNull(java.lang.Object);
    public static void checkNotNull(java.lang.Object, java.lang.String);
    public static void throwUninitializedPropertyAccessException(java.lang.String);
    public static void throwNpe();
    public static void throwJavaNpe();
}
-dontwarn kotlin.**
-dontwarn org.jetbrains.annotations.**
-dontwarn android.**
-dontwarn java.lang.invoke.**
