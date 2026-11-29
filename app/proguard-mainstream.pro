# mainstream flavor 专用：保持改动前的完整 keep 规则，已适配电视零影响。
# legacy18 不加载这个文件，依赖库自带的 consumer rules 足够保住反射入口，
# R8 得以正常瘦身，降低老电视 Dalvik dexopt 压力。

# media3 / exoplayer 的反射实例化（DataSource、Extractors、Renderers）
-keep class androidx.media3.** { *; }
-dontwarn androidx.media3.**

# Glide 的 ModelLoader / Module 反射
-keep class com.bumptech.glide.** { *; }
-dontwarn com.bumptech.glide.**

# ZXing 二维码：Writer/Reader 由 BarcodeFormat 反射查表，保留整个 core。
-keep class com.google.zxing.** { *; }
-dontwarn com.google.zxing.**
