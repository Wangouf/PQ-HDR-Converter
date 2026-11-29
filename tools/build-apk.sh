#!/usr/bin/env bash
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
sdk="${ANDROID_HOME:?Set ANDROID_HOME to the Android SDK directory}"
ndk="${ANDROID_NDK_HOME:?Set ANDROID_NDK_HOME to the Android NDK directory}"
platform="$sdk/platforms/android-35/android.jar"
tools="${ANDROID_BUILD_TOOLS:-$sdk/build-tools/35.0.1}"
destination="${1:-$root/build/PQ-HDR-Converter-v1.6.6.apk}"
mkdir -p "$(dirname "$destination")" "$root/build"
destination="$(cd "$(dirname "$destination")" && pwd)/$(basename "$destination")"
stage="$(mktemp -d "$root/build/apk.XXXXXX")"
trap 'rm -rf "$stage"' EXIT

ndk_tools=("$ndk"/toolchains/llvm/prebuilt/*)
llvm="${ndk_tools[0]}/bin"
sysroot="${ndk_tools[0]}/sysroot"
for abi in ${ANDROID_ABIS:-arm64-v8a x86_64}; do
    "$root/tools/build-native.sh" "$abi"
    case "$abi" in
        arm64-v8a) triplet=aarch64-linux-android ;;
        x86_64) triplet=x86_64-linux-android ;;
        *) echo "Unsupported ABI: $abi" >&2; exit 1 ;;
    esac
    dest="$stage/payload/lib/$abi"
    mkdir -p "$dest"
    for library in heif de265; do
        "$llvm/llvm-strip" --strip-unneeded -o "$dest/lib$library.so" "$root/build/$abi/prefix/lib/lib$library.so"
    done
    "$llvm/llvm-strip" --strip-unneeded -o "$dest/libpqhdr.so" "$root/build/$abi/app/libpqhdr.so"
    "$llvm/llvm-strip" --strip-unneeded -o "$dest/libc++_shared.so" "$sysroot/usr/lib/$triplet/libc++_shared.so"
done

mkdir -p "$stage/generated" "$stage/classes"
app="$root/app/src/main"
"$tools/aapt2" compile --dir "$app/res" -o "$stage/resources.zip"
"$tools/aapt2" link -I "$platform" -o "$stage/unsigned.apk" --manifest "$app/AndroidManifest.xml" \
    --java "$stage/generated" "$stage/resources.zip"
mapfile -d '' sources < <(find "$app/java" "$stage/generated" -name '*.java' -print0)
javac -encoding UTF-8 -source 8 -target 8 -classpath "$platform" -d "$stage/classes" "${sources[@]}"
mapfile -d '' classes < <(find "$stage/classes" -name '*.class' -print0)
"$tools/d8" --min-api 28 --lib "$platform" --release --output "$stage/payload" "${classes[@]}"
(cd "$stage/payload" && zip -q -r -0 "$stage/unsigned.apk" .)
"$tools/zipalign" -P 16 -f 4 "$stage/unsigned.apk" "$stage/aligned.apk"

keystore="${APK_KEYSTORE:-$root/build/local-signing.jks}"
alias="${APK_KEY_ALIAS:-pqhdr}"
if [[ ! -f "$keystore" ]]; then
    if [[ -n "${APK_KEYSTORE:-}" ]]; then
        printf 'Keystore not found: %s\n' "$keystore" >&2
        exit 1
    fi
    keytool -genkeypair -keystore "$keystore" -storetype JKS -storepass android -keypass android \
        -alias "$alias" -dname 'CN=PQ HDR Converter' -keyalg RSA -keysize 3072 -validity 10000
fi
password="${APK_STORE_PASS:-android}"
keypass="${APK_KEY_PASS:-$password}"
"$tools/apksigner" sign --ks "$keystore" --ks-key-alias "$alias" \
    --ks-pass "pass:$password" --key-pass "pass:$keypass" --v4-signing-enabled false \
    --out "$destination" "$stage/aligned.apk"
"$tools/apksigner" verify --verbose "$destination"
"$tools/zipalign" -c -P 16 4 "$destination"
