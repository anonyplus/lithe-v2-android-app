# Preserve cryptographic providers and binary-plist reflection/runtime classes under R8
-keep class org.bouncycastle.** { *; }
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn java.lang.instrument.**

-keep class com.dd.plist.** { *; }
-dontwarn com.dd.plist.**

# Keep core protocol, casting engine, and hardware control classes intact under R8
-keep class com.homeinfra.airplay2caster.protocol.** { *; }
-keep class com.homeinfra.airplay2caster.engine.** { *; }
-keep class com.homeinfra.airplay2caster.control.** { *; }
-keep class com.homeinfra.airplay2caster.audio.** { *; }
-keep class com.homeinfra.airplay2caster.sync.** { *; }

# Keep DataStore preferences & coroutine internals intact
-keepclassmembers class * extends androidx.datastore.preferences.protobuf.GeneratedMessageLite {
    <fields>;
}
-keepnames class kotlinx.coroutines.internal.MainDispatcherFactory
-keepnames class kotlinx.coroutines.CoroutineExceptionHandler
-dontwarn kotlinx.coroutines.flow.**
