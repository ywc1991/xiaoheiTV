# Add project specific ProGuard rules here.
-dontwarn org.codehaus.mojo.animal_sniffer.**

# --- Android 4.4 / R8 兼容规则 ---
# 保留注解， androidx 与 media3 依赖运行时注解
-keepattributes *Annotation*, Signature, InnerClasses, EnclosingMethod

# Activity / Application / Receiver / Provider / View 由 manifest 与布局构造，R8 默认已保底，
# 这里再显式兜一层，避免老工具链上被裁掉导致「装上打不开」。
-keep class com.xiaohei.tv.App { *; }
-keep class com.xiaohei.tv.CrashGuard { *; }
-keep class com.xiaohei.tv.CrashReportActivity { *; }
-keep class com.xiaohei.tv.MainActivity { *; }
-keep class com.xiaohei.tv.ProbeActivity { *; }
-keep class com.xiaohei.tv.ui.** extends android.app.Activity { *; }
-keep class com.xiaohei.tv.bench.BenchReceiver { *; }
-keep class com.xiaohei.tv.ui.SpinRingView { *; }
-keep class com.xiaohei.tv.ui.RadioBackdropView { *; }

# HarmonyCompat 用 Class.forName 反射系统类（非本应用类），无需 keep 应用类。

# media3 / Glide / ZXing 的完整 keep 只给 mainstream flavor（proguard-mainstream.pro）。
# legacy18 依赖库自带的 consumer rules 已保住反射实例化入口，让 R8 正常优化，
# 避免老电视 Dalvik dexopt 时被过大的 dex 卡死。
-dontwarn androidx.media3.**
-dontwarn com.bumptech.glide.**

# Multidex 与 desugar
-keep class androidx.multidex.** { *; }
-dontwarn androidx.multidex.**

# ZXing 枚举被反射按名字查表，枚举必须保留
-keep class com.google.zxing.BarcodeFormat { *; }
-dontwarn com.google.zxing.**
