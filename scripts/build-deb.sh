#!/bin/sh
set -eu

script_dir=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
project_dir=$(CDPATH= cd -- "$script_dir/.." && pwd)
output_dir=${1:-"$project_dir/dist"}

command -v node >/dev/null 2>&1 || {
  echo "Node.js is required to build the package." >&2
  exit 1
}
command -v dpkg-deb >/dev/null 2>&1 || {
  echo "dpkg-deb is required to build the package." >&2
  exit 1
}

version=$(node -e 'console.log(require(process.argv[1]).version)' "$project_dir/package.json")
arch=$(dpkg --print-architecture)
apk_path="$project_dir/android/app/build/outputs/apk/debug/app-debug.apk"
if [ ! -f "$apk_path" ]; then
  echo "Android APK not found. Run npm run build:android first." >&2
  exit 1
fi
electron_path=$(node -e 'console.log(require(process.argv[1]))' "$project_dir/node_modules/electron")
if [ ! -x "$electron_path" ]; then
  echo "Electron runtime is missing: $electron_path" >&2
  exit 1
fi

mkdir -p "$output_dir"
output_dir=$(CDPATH= cd -- "$output_dir" && pwd)
stage_dir=$(mktemp -d "${TMPDIR:-/tmp}/soundbeam-deb.XXXXXX")
trap 'rm -rf -- "$stage_dir"' EXIT HUP INT TERM

package_root="$stage_dir/package"
install -d "$package_root/DEBIAN" \
  "$package_root/opt/soundbeam" \
  "$package_root/opt/soundbeam/desktop" \
  "$package_root/opt/soundbeam/android" \
  "$package_root/usr/bin" \
  "$package_root/usr/share/applications" \
  "$package_root/usr/share/pixmaps" \
  "$package_root/usr/share/icons/hicolor/64x64/apps" \
  "$package_root/usr/share/icons/hicolor/128x128/apps" \
  "$package_root/usr/share/icons/hicolor/256x256/apps" \
  "$package_root/usr/share/icons/hicolor/512x512/apps"

sed "s/@VERSION@/$version/; s/@ARCH@/$arch/" "$project_dir/packaging/debian/control.in" \
  > "$package_root/DEBIAN/control"
install -m 0644 "$project_dir/server.js" "$package_root/opt/soundbeam/server.js"
install -m 0644 "$project_dir/package.json" "$package_root/opt/soundbeam/package.json"
cp -a "$project_dir/public" "$package_root/opt/soundbeam/public"
cp -a "$project_dir/assets" "$package_root/opt/soundbeam/assets"
cp -a "$project_dir/node_modules" "$package_root/opt/soundbeam/node_modules"
install -m 0644 "$project_dir/desktop/main.js" "$package_root/opt/soundbeam/desktop/main.js"
install -m 0644 "$project_dir/android/version.properties" "$package_root/opt/soundbeam/android/version.properties"
install -m 0644 "$apk_path" "$package_root/opt/soundbeam/android/soundbeam.apk"

install -m 0755 "$project_dir/packaging/debian/audio-relay-launch" \
  "$package_root/usr/bin/soundbeam-launch"
ln -s soundbeam-launch "$package_root/usr/bin/audio-relay-launch"

install -m 0644 "$project_dir/packaging/debian/audio-relay.desktop" \
  "$package_root/usr/share/applications/soundbeam.desktop"

install -m 0644 "$project_dir/assets/icon-64.png" \
  "$package_root/usr/share/icons/hicolor/64x64/apps/soundbeam.png"
install -m 0644 "$project_dir/assets/icon-128.png" \
  "$package_root/usr/share/icons/hicolor/128x128/apps/soundbeam.png"
install -m 0644 "$project_dir/assets/icon-256.png" \
  "$package_root/usr/share/icons/hicolor/256x256/apps/soundbeam.png"
install -m 0644 "$project_dir/assets/icon-512.png" \
  "$package_root/usr/share/icons/hicolor/512x512/apps/soundbeam.png"
install -m 0644 "$project_dir/assets/icon-256.png" \
  "$package_root/usr/share/pixmaps/soundbeam.png"

dpkg-deb --build --root-owner-group "$package_root" \
  "$output_dir/soundbeam_${version}_all.deb"
echo "Built $output_dir/soundbeam_${version}_all.deb"
