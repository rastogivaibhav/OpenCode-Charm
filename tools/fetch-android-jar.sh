#!/data/data/com.termux/files/usr/bin/bash
# Download the Android API 32 platform stubs used by build.sh, and verify it.
set -euo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
JAR="$HERE/android.jar"
URL="https://raw.githubusercontent.com/Sable/android-platforms/master/android-32/android.jar"
EXPECTED="173d24a7b972769008d3c789073c21b3be6a8ecdbf946bacb9ef261b70fdfa54"

if [ -s "$JAR" ] && echo "$EXPECTED  $JAR" | sha256sum -c - >/dev/null 2>&1; then
  echo "android.jar already present and checksum matches"
  exit 0
fi

echo "Downloading $URL"
curl -fL --retry 3 --connect-timeout 20 -o "$JAR.part" "$URL"
mv "$JAR.part" "$JAR"
echo "$EXPECTED  $JAR" | sha256sum -c -
chmod 600 "$JAR"
ls -lh "$JAR"
