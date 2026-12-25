# JNI bridge contract (C++ core/jni/rawjxl_jni.cpp + rawjxl_ext_jni.cpp):
# - FindClass on io.rawjxl.RawJxlException and io.rawjxl.RawJxl$* (nested data/option classes)
# - NewObject via GetMethodID("<init>", ...) on those classes
# - GetFieldID on option/result data fields
# - Native methods bound by exact exported JNI symbols Java_io_rawjxl_RawJxl_* / Java_io_rawjxl_RawJxlExt_*
# Keep classes, fields, constructors and native methods; let R8 strip uncalled data-class boilerplate (copy/componentN/...).
-keep class io.rawjxl.** {
    <fields>;
    <init>(...);
    native <methods>;
}
# Also keep any native methods declared on non-io.rawjxl classes without renaming them.
-keepclasseswithmembernames class * {
    native <methods>;
}

# Keep SourceFile / line numbers so release crash reports remain diagnosable (obfuscated to "SourceFile").
-keepattributes SourceFile,LineNumberTable
-renamesourcefileattribute SourceFile
