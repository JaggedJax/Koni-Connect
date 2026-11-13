#!/usr/bin/env bash
# Claude cloud environment setup for Nikon-Remote: JDK 17 + Android SDK + warm Gradle cache.
# Needs network access to dl.google.com and maven.google.com.
# Paste into the environment's setup script field (runs as root, from the repo parent directory).
set -euo pipefail

export ANDROID_HOME=/opt/android-sdk
CMDLINE_TOOLS_REV="${CMDLINE_TOOLS_REV:-11076708}" # upgraded to "latest" below
PLATFORM="android-36"
BUILD_TOOLS="36.0.0"

if ! java -version 2>&1 | grep -q '"17\.'; then
  apt-get update -qq
  apt-get install -y -qq openjdk-17-jdk-headless unzip curl
fi
JAVA_HOME_17="$(dirname "$(dirname "$(readlink -f "$(ls /usr/lib/jvm/*17*/bin/java | head -1)")")")"

if [ ! -x "$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager" ]; then
  mkdir -p "$ANDROID_HOME/cmdline-tools"
  tmp="$(mktemp -d)"
  curl -fsSL -o "$tmp/cmdline-tools.zip" \
    "https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_TOOLS_REV}_latest.zip"
  unzip -q "$tmp/cmdline-tools.zip" -d "$tmp"
  mv "$tmp/cmdline-tools" "$ANDROID_HOME/cmdline-tools/latest"
  rm -rf "$tmp"
fi

export JAVA_HOME="$JAVA_HOME_17"
SDKM="$ANDROID_HOME/cmdline-tools/latest/bin/sdkmanager"
yes | "$SDKM" --licenses >/dev/null || true
"$SDKM" "cmdline-tools;latest" "platform-tools" "platforms;$PLATFORM" "build-tools;$BUILD_TOOLS" >/dev/null

cat > /etc/profile.d/android.sh <<PROFILE
export JAVA_HOME=$JAVA_HOME_17
export ANDROID_HOME=$ANDROID_HOME
export ANDROID_SDK_ROOT=$ANDROID_HOME
export PATH=\$PATH:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools
PROFILE
grep -q android.sh /root/.bashrc 2>/dev/null || echo '. /etc/profile.d/android.sh' >> /root/.bashrc

# Pre-fetch Gradle distribution and dependencies, and verify the toolchain works.
if [ -d Nikon-Remote ]; then
  (
    cd Nikon-Remote
    echo "sdk.dir=$ANDROID_HOME" > local.properties
    ./gradlew --no-daemon -q :ptp:test :app:assembleDebug :app:testDebugUnitTest
  ) || echo "WARNING: warm-up build failed; check network access to dl.google.com / maven.google.com"
fi
