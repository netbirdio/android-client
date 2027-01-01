# R8 rules for the release build. They are appended to the defaults of
# proguard-android-optimize.txt and to the rules the libraries bring along.

# The Go core calls the gomobile bindings through JNI by class and method name.
# netbird.aar ships the keep rules for go.** and io.netbird.gomobile.** itself,
# so they are not repeated here.

# The app is open source, so renaming its own classes hides nothing. Keeping
# their names leaves the stack trace of a release build readable without the
# mapping file. Unused code is still removed.
-keepnames class io.netbird.client.** { *; }

# Keep file names and line numbers in stack traces.
-keepattributes SourceFile,LineNumberTable
