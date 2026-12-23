#!/usr/bin/env bash
set -euo pipefail
export LC_ALL=C

cd "$(dirname "${BASH_SOURCE[0]}")/.."
version=$(node -p 'require("./package.json").version')
product=$(node -p 'require("./src-tauri/tauri.conf.json").productName')
machine=$(uname -m)
case "$machine" in
  x86_64) arch=x64; deb_arch=amd64; elf='Advanced Micro Devices X86-64' ;;
  aarch64) arch=arm64; deb_arch=arm64; elf=AArch64 ;;
  *) echo "Unsupported Linux architecture: $machine" >&2; exit 1 ;;
esac

build=src-tauri/target/release
app=easy-naive-proxy
base="Easy-Naive-Proxy-$version-linux-$arch"
deb="$build/bundle/deb/${product}_${version}_$deb_arch.deb"
rpm="$build/bundle/rpm/$product-$version-1.$machine.rpm"
stage=$(mktemp -d)
trap 'rm -rf "$stage"' EXIT

[[ $(dpkg-deb -f "$deb" Architecture) == "$deb_arch" && $(dpkg-deb -f "$deb" Version) == "$version" ]] ||
  { echo "Unexpected Debian package: $deb" >&2; exit 1; }
[[ $(rpm -qp --qf '%{VERSION}.%{ARCH}' "$rpm") == "$version.$machine" ]] ||
  { echo "Unexpected RPM package: $rpm" >&2; exit 1; }

mkdir -p "$stage/$app" "$stage/portable" "$stage/rpm"
install -m 755 "$build/$app" "$build/naive" "$stage/$app/"
install -m 644 ../../LICENSE "$stage/$app/LICENSE"
tar --owner=0 --group=0 -czf "$stage/$base.tar.gz" -C "$stage" "$app"
tar -xzf "$stage/$base.tar.gz" -C "$stage/portable"
dpkg-deb -x "$deb" "$stage/deb"
rpm2cpio "$rpm" | (cd "$stage/rpm" && cpio --quiet -id --no-absolute-filenames)

# Tauri patches the main binary for each installer. The sidecar must be identical
# and live next to the executable because the client resolves it via current_exe.
for dir in "$stage/portable/$app" "$stage/deb/usr/bin" "$stage/rpm/usr/bin"; do
  for binary in "$dir/$app" "$dir/naive"; do
    [[ -f "$binary" && -x "$binary" ]] || { echo "Missing executable: $binary" >&2; exit 1; }
    readelf -h "$binary" | grep -E "Machine: +$elf$" >/dev/null ||
      { echo "Wrong architecture: $binary" >&2; exit 1; }
    libs=$(ldd "$binary")
    if [[ "$libs" == *"not found"* ]]; then
      echo "Missing shared libraries for $binary" >&2
      echo "$libs" >&2
      exit 1
    fi
  done
  cmp "$build/naive" "$dir/naive"
  "$dir/naive" --version
done

mkdir -p release
install -m 644 "$stage/$base.tar.gz" release/
install -m 644 "$deb" "release/$base.deb"
install -m 644 "$rpm" "release/$base.rpm"
