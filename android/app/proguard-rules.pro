# Preserve line numbers without leaking build-machine source file paths into DEX
-renamesourcefileattribute SourceFile
-keepattributes SourceFile,LineNumberTable
