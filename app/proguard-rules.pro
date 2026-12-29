# Keep AndroidX Security Crypto & Google Tink for EncryptedSharedPreferences
-keep class androidx.security.crypto.** { *; }
-keep class com.google.crypto.tink.** { *; }
-dontwarn com.google.crypto.tink.**
-dontwarn org.joda.time.**
-keep class org.tensorflow.lite.** { *; }
-dontwarn org.tensorflow.lite.**
