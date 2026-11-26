# Keep Shizuku user service entry points (loaded by class name from a different process)
-keep class com.marcus.kmmapper.input.ShellInputService { *; }
-keep interface com.marcus.kmmapper.input.IShellInput* { *; }
-keep class rikka.shizuku.** { *; }
-dontwarn rikka.shizuku.**
