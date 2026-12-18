# Shrinking and optimizing, but no renaming: the app is open source, and crash and error reports (AutoReports, a
# sender's "reports") then read as the code does, class, method and line, with no mapping file to keep per release.
-dontobfuscate
-keepattributes SourceFile,LineNumberTable

# Shizuku starts the shell's side of a call's voice by its class name, in a process of its own (ShizukuShell).
-keep class ru.toxblh.luch.CallShell { <init>(...); }
