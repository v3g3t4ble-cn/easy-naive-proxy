#!/usr/bin/env bash
set -euo pipefail

version=$(node -p 'require("./package.json").version')
base="release/Easy-Naive-Proxy-$version-mac-universal"
app="Easy Naive Proxy.app"
bundle="src-tauri/target/universal-apple-darwin/release/bundle/macos/$app"
stage=$(mktemp -d)
trap 'rm -r "$stage"' EXIT
mkdir -p release
ditto "$bundle" "$stage/$app"
for binary in naive easy-naive-proxy; do
  lipo "$stage/$app/Contents/MacOS/$binary" -verify_arch arm64 x86_64
done

# Sign the nested executable before signing the application containing it.
codesign --force --sign - "$stage/$app/Contents/MacOS/naive"
codesign --force --sign - "$stage/$app"
codesign --verify --deep --strict --all-architectures "$stage/$app"
"$stage/$app/Contents/MacOS/naive" --version
ditto -c -k --keepParent "$stage/$app" "$base.zip"
unzip -tq "$base.zip"
ln -s /Applications "$stage/Applications"
hdiutil create -volname "Easy Naive Proxy" -srcfolder "$stage" -format UDZO -ov "$base.dmg"
hdiutil verify "$base.dmg"
