# source this: paths of the Java compiler and the Android SDK used to build the app
# JAVA_HOME must point at a JDK, 17 or newer
export JAVA_HOME="${JAVA_HOME:?set JAVA_HOME to a JDK 17 or newer}"
export ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}"
export ANDROID_HOME="$ANDROID_SDK_ROOT"
BUILD_TOOLS="$ANDROID_SDK_ROOT/build-tools/36.1.0"
PLATFORM_JAR="$ANDROID_SDK_ROOT/platforms/android-36/android.jar"
export PATH="$JAVA_HOME/bin:$ANDROID_SDK_ROOT/platform-tools:$ANDROID_SDK_ROOT/emulator:$ANDROID_SDK_ROOT/cmdline-tools/latest/bin:$BUILD_TOOLS:$PATH"
