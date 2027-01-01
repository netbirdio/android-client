# Extra R8 rules for the "minified" build type only. The release build does not
# use them.

# An instrumented test runs inside the app process and takes the libraries it
# shares with the app from the app's APK. R8 removes whatever the app itself
# does not use, so the parts the test libraries call are kept here.
-keep class kotlin.** { *; }
-keep class kotlinx.coroutines.** { *; }
-keep class androidx.concurrent.futures.** { *; }
-keep class androidx.tracing.** { *; }

# The tests read string ids of the app through its R class.
-keep class io.netbird.client.R$* { *; }
