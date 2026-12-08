#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")"

sdk="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Library/Android/sdk}}"
platform="$sdk/platforms/android-36/android.jar"
build_tools="$sdk/build-tools/36.0.0"
java_bin=${JAVA_HOME:+$JAVA_HOME/bin/}
signing_key="${TOUCH_ROBOT_KEYSTORE:-$HOME/.android/debug.keystore}"
if [[ ! -f "$platform" || ! -x "$build_tools/d8" ]]; then
  echo "Android SDK Platform 36과 Build-Tools 36.0.0이 필요합니다." >&2
  exit 1
fi
if [[ ! -f "$signing_key" ]]; then
  mkdir -p "$(dirname "$signing_key")"
  "${java_bin}keytool" -genkeypair -keystore "$signing_key" -storepass android \
    -keypass android -alias androiddebugkey -dname "CN=Android Debug,O=Android,C=US" \
    -keyalg RSA -keysize 2048 -validity 10000
fi

mkdir -p build
build_dir="$(mktemp -d "$PWD/build/package.XXXXXX")"
trap 'rm -rf "$build_dir"' EXIT
mkdir -p "$build_dir/classes" "$build_dir/generated"
"$build_tools/aapt2" compile --dir res -o "$build_dir/resources.zip"
"$build_tools/aapt2" link -I "$platform" --manifest AndroidManifest.xml \
  --java "$build_dir/generated" -o "$build_dir/base.apk" "$build_dir/resources.zip"
"${java_bin}javac" -encoding UTF-8 --release 17 -classpath "$platform" -d "$build_dir/classes" "$build_dir/generated/kr/touchrobot/lab/R.java" src/kr/touchrobot/lab/*.java
"${java_bin}jar" cf "$build_dir/classes.jar" -C "$build_dir/classes" .
"$build_tools/d8" --lib "$platform" --min-api 31 --output "$build_dir" "$build_dir/classes.jar"
(cd "$build_dir" && zip -q -X base.apk classes.dex)
"$build_tools/zipalign" -f 4 "$build_dir/base.apk" "$build_dir/aligned.apk"
"$build_tools/apksigner" sign --ks "$signing_key" --ks-key-alias androiddebugkey \
  --ks-pass pass:android --key-pass pass:android --out "$build_dir/signed.apk" "$build_dir/aligned.apk"
"$build_tools/apksigner" verify "$build_dir/signed.apk"
mv "$build_dir/signed.apk" build/touch-robot-lab.apk
printf '%s\n' "$PWD/build/touch-robot-lab.apk"
