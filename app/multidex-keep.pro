# 必须留在主 dex：App.attachBaseContext 里、MultiDex.install 之前就要用到它们。
-keep class com.xiaohei.tv.App { *; }
-keep class com.xiaohei.tv.CrashGuard { *; }
-keep class com.xiaohei.tv.CrashReportActivity { *; }
-keep class androidx.multidex.** { *; }
