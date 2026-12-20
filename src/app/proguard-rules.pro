# Xposed 入口类由框架按名字反射加载，不能被混淆或裁剪
-keep class com.zgcwkj.xpmibackup.XposedEntry { *; }
