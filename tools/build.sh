#!/bin/bash
set -euo pipefail
umask 077
cd "$(dirname "$0")/.."
sdk=${ANDROID_HOME:-$HOME/Android/Sdk}
export PATH="$sdk/build-tools/35.0.0:$PATH"
jar="$sdk/platforms/android-35/android.jar"
case "${1:-settings}" in
  settings) app=settings; apk=build/AstraSettings.apk; min_api=23 ;;
  screen) app=screen; apk=build/AstraHome.apk; min_api=26 ;;
  media) app=media; apk=build/AstraMedia.apk; min_api=26 ;;
  *) echo "Usage: $0 [settings|screen|media]" >&2; exit 2 ;;
esac
mkdir -p build private
work=$(mktemp -d build/job.XXXXXXXX)
resources=()
if [[ -d "$app/res" ]]; then resources=(-S "$app/res"); fi
extra_java=()
if [[ $app == "media" ]]; then
  baked_pin=""
  if [[ -z ${ASTRA_NO_BAKED_PIN:-} ]]; then
    baked_pin=$(python3 -B -c "import sys; sys.path.insert(0, 'tools'); import tls_session; print(tls_session.ensure_tls_identity()['spki_sha256_hex'])")
  fi
  cat > "$work/BuildPin.java" <<PIN_EOF
package local.astra.media;
final class BuildPin {
    static final String PIN_HEX = "${baked_pin}";
    private BuildPin() {}
}
PIN_EOF
  extra_java=("$work/BuildPin.java")
fi
javac --release 8 -classpath "$jar" -d "$work" "$app"/*.java "${extra_java[@]}"
d8 --min-api "$min_api" --lib "$jar" --output "$work" "$work/local/astra/$app/"*.class
aapt package -M "$app/AndroidManifest.xml" "${resources[@]}" -I "$jar" -F "$work/base.apk"
zip -qj "$work/base.apk" "$work/classes.dex"
zipalign 4 "$work/base.apk" "$work/ready.apk"
if [[ ! -f private/settings.p12 ]]; then
  openssl rand -hex 24 > private/signing.pass
  keytool -genkeypair -keystore private/settings.p12 -alias local -keyalg RSA -keysize 2048 -validity 3650 -storepass:file private/signing.pass -dname 'CN=Astra Settings Local'
fi
apksigner sign --ks private/settings.p12 --ks-pass file:private/signing.pass --out "$apk" "$work/ready.apk"
apksigner verify "$apk"
permissions=$(aapt dump permissions "$apk")
if [[ $app == "media" ]]; then
  expected=$'package: local.astra.media
uses-permission: name='"'android.permission.INTERNET'"
  [[ $permissions == "$expected" ]] || { echo "Unexpected permissions for media: $permissions" >&2; exit 1; }
else
  [[ $permissions == "package: local.astra.$app" ]] || { echo "Unexpected permissions for $app: $permissions" >&2; exit 1; }
fi
sha256sum "$apk"
