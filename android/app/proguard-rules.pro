# 自己的代码只裁剪不改名：崩溃日志、JNI、JS 桥都认名字，量也很小
-keepnames class com.ysp.tv.** { *; }
-keepattributes SourceFile,LineNumberTable

# 网页脚本通过 window.AndroidTV 调用
-keepclassmembers class * {
    @android.webkit.JavascriptInterface <methods>;
}

# native-lib.cpp 按全限定名查找和回调
-keep class com.janeasystems.rn_nodejs_mobile.RNNodeJsMobileModule { *; }
