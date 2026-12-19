#!/bin/bash
# Reinstall toolchain: JDK 21 + Android SDK + gradle-wrapper.jar
# Sandbox recycles between sessions — rerun each time.
set -e

mkdir -p /home/z
cd /home/z

# --- 1. JDK 21 (Adoptium Temurin LTS) -----------------------------------------
if [ ! -d /home/z/jdk-21.0.5+11 ]; then
  echo "[1/4] Downloading JDK 21..."
  curl -fsSL -o /tmp/jdk21.tar.gz \
    "https://api.adoptium.net/v3/binary/latest/21/ga/linux/x64/jdk/hotspot/normal/eclipse"
  tar -xzf /tmp/jdk21.tar.gz -C /home/z
  rm /tmp/jdk21.tar.gz
fi
export JAVA_HOME=$(ls -d /home/z/jdk-21.* 2>/dev/null | head -1)
export PATH="$JAVA_HOME/bin:$PATH"
echo "JAVA_HOME=$JAVA_HOME"
java -version

# --- 2. Android command-line tools -------------------------------------------
if [ ! -d /home/z/android-sdk ]; then
  echo "[2/4] Downloading Android cmdline-tools..."
  mkdir -p /home/z/android-sdk
  # Pin a known-good version that ships sdkmanager capable of installing SDK 36
  curl -fsSL -o /tmp/cmdtools.zip \
    "https://dl.google.com/android/repository/commandlinetools-linux-11076708_latest.zip"
  unzip -q /tmp/cmdtools.zip -d /home/z/android-sdk/
  mkdir -p /home/z/android-sdk/cmdline-tools/latest
  mv /home/z/android-sdk/cmdline-tools/bin /home/z/android-sdk/cmdline-tools/latest/bin 2>/dev/null || true
  mv /home/z/android-sdk/cmdline-tools/lib /home/z/android-sdk/cmdline-tools/latest/lib 2>/dev/null || true
  mv /home/z/android-sdk/cmdline-tools/NOTICE.txt /home/z/android-sdk/cmdline-tools/latest/ 2>/dev/null || true
  mv /home/z/android-sdk/cmdline-tools/source.properties /home/z/android-sdk/cmdline-tools/latest/ 2>/dev/null || true
  rm /tmp/cmdtools.zip
fi
export ANDROID_HOME=/home/z/android-sdk
export ANDROID_SDK_ROOT=/home/z/android-sdk
export PATH="$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"

# --- 3. SDK platform + build-tools + platform-tools --------------------------
echo "[3/4] Installing Android platform 36 + build-tools..."
yes | sdkmanager --licenses > /dev/null 2>&1 || true
sdkmanager "platforms;android-36" "build-tools;36.0.0" "platform-tools" 2>&1 | tail -5

# --- 4. gradle-wrapper.jar (the project's is often missing) -------------------
PROJ=/home/z/my-project/download/UsageTracker
if [ ! -s "$PROJ/gradle/wrapper/gradle-wrapper.jar" ]; then
  echo "[4/4] Downloading gradle-wrapper.jar..."
  mkdir -p "$PROJ/gradle/wrapper"
  # v8.10.2 jar — matches Gradle 8.x expected by AGP 8.10.1
  curl -fsSL -o "$PROJ/gradle/wrapper/gradle-wrapper.jar" \
    "https://raw.githubusercontent.com/gradle/gradle/v8.10.2/gradle/wrapper/gradle-wrapper.jar"
fi
ls -la "$PROJ/gradle/wrapper/"

echo "=== TOOLCHAIN READY ==="
