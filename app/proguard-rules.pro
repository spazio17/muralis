# Kept wholesale as Paho's own ProGuard guidance says: it hands instances between threads through
# interfaces it resolves at runtime, partly only on reconnect.
-keep class org.eclipse.paho.client.mqttv3.** { *; }
-keep interface org.eclipse.paho.client.mqttv3.** { *; }
-dontwarn org.eclipse.paho.client.mqttv3.**

# Paho references javax.net.ssl and a logging facade that are not all present on Android.
-dontwarn javax.naming.**
-dontwarn java.lang.management.**

# A stack trace from a panel has to be readable.
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
