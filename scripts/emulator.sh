#!/bin/sh
# Creates (once) and boots the headless emulator that scripts/e2e.py runs on,
# then waits until it has booted. No window is opened.
#
#   scripts/emulator.sh                                  boot and wait
#   ANDROID_SERIAL=emulator-5580 python3 scripts/e2e.py  run the test
#   adb -s emulator-5580 emu kill                        stop it again
#
# Needs the Android SDK (ANDROID_HOME, ANDROID_SDK_ROOT or ~/Library/Android/sdk)
# with command-line tools. The system image is downloaded the first time.
set -eu

PORT="${PORT:-5580}"
NAME=samadhi_test
API="${API:-36}"
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Library/Android/sdk}}"
TOOLS="$SDK/cmdline-tools/latest/bin"
EMU="$SDK/emulator/emulator"
ADB="$SDK/platform-tools/adb"
SERIAL="emulator-$PORT"

case "$(uname -m)" in
  arm64 | aarch64) ABI=arm64-v8a ;;
  *) ABI=x86_64 ;;
esac
IMAGE="system-images;android-$API;google_apis;$ABI"

for tool in "$EMU" "$ADB"; do
  [ -x "$tool" ] || { echo "Missing $tool: install the emulator and platform-tools with sdkmanager." >&2; exit 1; }
done

# Already up (from an earlier run): use it as it is.
if [ "$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; then
  echo "Reusing $SERIAL, already booted."
  exit 0
fi

if ! "$EMU" -list-avds | grep -qx "$NAME"; then
  [ -x "$TOOLS/sdkmanager" ] || { echo "Missing $TOOLS/sdkmanager: install \"cmdline-tools;latest\" with Android Studio." >&2; exit 1; }
  yes | "$TOOLS/sdkmanager" --licenses > /dev/null 2>&1 || true
  "$TOOLS/sdkmanager" --install "$IMAGE" "platform-tools" > /dev/null
  echo no | "$TOOLS/avdmanager" create avd --name "$NAME" --package "$IMAGE" --device pixel_6
fi

# The log goes to /tmp so that a failed boot can still be read afterwards.
nohup "$EMU" -avd "$NAME" -port "$PORT" -no-window -no-audio -no-boot-anim \
  -no-snapshot -gpu swiftshader_indirect > "/tmp/$NAME-emulator.log" 2>&1 &

echo "Booting $SERIAL (AVD $NAME, $IMAGE), log in /tmp/$NAME-emulator.log"
"$ADB" -s "$SERIAL" wait-for-device

# Bounded: give up after five minutes instead of waiting forever.
tries=0
until [ "$("$ADB" -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = "1" ]; do
  tries=$((tries + 1))
  if [ "$tries" -ge 150 ]; then
    echo "The emulator did not boot within five minutes." >&2
    exit 1
  fi
  sleep 2
done
echo "Ready: $SERIAL"
