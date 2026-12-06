#!/usr/bin/env bash
# Setup Android SDK + dua AVD di Ubuntu (VM GCP dengan nested virtualization).
set -euo pipefail

ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-$HOME/android-sdk}"
CMDLINE_VERSION="${CMDLINE_VERSION:-11076708}"
SYSTEM_IMAGE="${SYSTEM_IMAGE:-system-images;android-34;google_apis;x86_64}"
AVD1="${AVD1:-xenon1}"
AVD2="${AVD2:-xenon2}"
DEVICE="${DEVICE:-pixel_6}"

sudo apt-get update
sudo apt-get install -y openjdk-17-jdk-headless unzip wget curl \
  libpulse0 libnss3 libgl1 libxcomposite1 libxcursor1 libxi6 libxtst6 \
  libxrandr2 libasound2t64 || sudo apt-get install -y libasound2

if ! grep -qE 'vmx|svm' /proc/cpuinfo; then
  echo "PERINGATAN: CPU tidak mengekspos vmx/svm - nested virtualization belum aktif." >&2
fi
if [ ! -e /dev/kvm ]; then
  echo "PERINGATAN: /dev/kvm tidak ada - emulator akan lambat/ gagal." >&2
fi

mkdir -p "$ANDROID_SDK_ROOT/cmdline-tools"
if [ ! -x "$ANDROID_SDK_ROOT/cmdline-tools/latest/bin/sdkmanager" ]; then
  tmp="$(mktemp -d)"
  wget -q "https://dl.google.com/android/repository/commandlinetools-linux-${CMDLINE_VERSION}_latest.zip" -O "$tmp/tools.zip"
  unzip -q "$tmp/tools.zip" -d "$tmp"
  rm -rf "$ANDROID_SDK_ROOT/cmdline-tools/latest"
  mv "$tmp/cmdline-tools" "$ANDROID_SDK_ROOT/cmdline-tools/latest"
  rm -rf "$tmp"
fi

export ANDROID_SDK_ROOT
export ANDROID_HOME="$ANDROID_SDK_ROOT"
export PATH="$PATH:$ANDROID_SDK_ROOT/cmdline-tools/latest/bin:$ANDROID_SDK_ROOT/platform-tools:$ANDROID_SDK_ROOT/emulator"

yes | sdkmanager --licenses >/dev/null
sdkmanager "platform-tools" "emulator" "$SYSTEM_IMAGE"

for name in "$AVD1" "$AVD2"; do
  if avdmanager list avd | grep -q "Name: $name"; then
    echo "AVD $name sudah ada"
  else
    echo no | avdmanager create avd -n "$name" -k "$SYSTEM_IMAGE" -d "$DEVICE" --force
  fi
done

if ! grep -q 'ANDROID_SDK_ROOT' "$HOME/.bashrc"; then
  {
    echo ''
    echo '# Android (Xenon)'
    echo "export ANDROID_SDK_ROOT=\"$ANDROID_SDK_ROOT\""
    echo 'export ANDROID_HOME="$ANDROID_SDK_ROOT"'
    echo 'export PATH="$PATH:$ANDROID_SDK_ROOT/cmdline-tools/latest/bin:$ANDROID_SDK_ROOT/platform-tools:$ANDROID_SDK_ROOT/emulator"'
  } >> "$HOME/.bashrc"
fi

echo "Selesai. AVD siap: $AVD1, $AVD2"
echo "Jalankan: scripts/emulators.sh start"
