# 本工程 Debug/Release 默认均未开启混淆（isMinifyEnabled = false）。
# 若日后开启混淆，kotlinx-serialization / OkHttp 自带 consumer 规则，
# 另需补充（示例，按需启用）：
# -keep class com.f50.remote.data.** { *; }
# -keepclassmembers class com.f50.remote.** { *** Companion; }
# -keepclasseswithmembers class com.f50.remote.** { kotlinx.serialization.KSerializer serializer(...); }
