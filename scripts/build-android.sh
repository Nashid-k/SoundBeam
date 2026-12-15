#!/bin/sh
set -eu

script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
project_dir=$(CDPATH= cd -- "$script_dir/.." && pwd)
sdk_dir=${ANDROID_SDK_ROOT:-${ANDROID_HOME:-"$HOME/Android/Sdk"}}

if [ ! -x "$sdk_dir/platform-tools/adb" ]; then
  echo "Android SDK not found. Set ANDROID_SDK_ROOT or install it under $HOME/Android/Sdk." >&2
  exit 1
fi

export ANDROID_HOME="$sdk_dir"
export ANDROID_SDK_ROOT="$sdk_dir"
"$project_dir/android/gradlew" -p "$project_dir/android" assembleDebug
