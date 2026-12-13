# Generated gomobile bindings (com.emmaneyboy.multdnstt.core.*)
-keep class com.emmaneyboy.multdnstt.core.** { *; }
-dontwarn com.emmaneyboy.multdnstt.core.**
-keep class go.** { *; }
-dontwarn go.**

# hev-socks5-tunnel JNI contract (class is looked up by name from JNI_OnLoad)
-keep class hev.htproxy.** { *; }

# gomobile SocketProtector implementation called from Go
-keepclassmembers class * implements com.emmaneyboy.multdnstt.core.SocketProtector {
    public boolean protect(int);
}

# Keep all native method bindings
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}

# Kotlin serialization
-keepattributes *Annotation*, InnerClasses
-dontnote kotlinx.serialization.**
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.emmaneyboy.multdnstt.**$$serializer { *; }
-keepclassmembers class com.emmaneyboy.multdnstt.** {
    *** Companion;
}
-keepclasseswithmembers class com.emmaneyboy.multdnstt.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# VpnService / service entry points are referenced from the manifest.
-keep class com.emmaneyboy.multdnstt.vpn.MultDnsttVpnService { *; }
