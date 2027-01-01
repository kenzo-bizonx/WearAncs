# R8 Optimization rules for WearAncs
-keep class com.example.wearancs.** { *; }
-keepclassmembers class * extends androidx.wear.watchface.WatchFaceService { *; }
-keepclassmembers class * extends android.app.Service { *; }
-keepclassmembers class * extends android.content.BroadcastReceiver { *; }

-optimizationpasses 5
-allowaccessmodification
-dontwarn **
