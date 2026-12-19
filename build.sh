#!/data/data/com.termux/files/usr/bin/bash
# Build OpenCode Charm APK entirely on the phone (aapt2 + javac + d8 + apksigner).
set -euo pipefail

ROOT="$(cd "$(dirname "$0")" && pwd)"
cd "$ROOT"
PREFIX="${PREFIX:-/data/data/com.termux/files/usr}"
HOME_DIR="${HOME:-/data/data/com.termux/files/home}"
SDK="$ROOT/tools/android.jar"
BUILD="$ROOT/build"
CONFIG_DIR="$HOME_DIR/.config/opencode-charm"
TOKEN_FILE="$CONFIG_DIR/token"
KEYSTORE="$CONFIG_DIR/charm.keystore"
OUT="$ROOT/opencode-charm.apk"

if [ ! -f "$SDK" ]; then
  echo "Missing $SDK (android-32 android.jar)" >&2
  exit 1
fi

# 1. Shared bridge token (generated once, read by charmd and embedded in the app).
mkdir -p "$CONFIG_DIR"
chmod 700 "$CONFIG_DIR" 2>/dev/null || true
if [ ! -s "$TOKEN_FILE" ]; then
  "$PREFIX/bin/node" -e 'process.stdout.write(require("crypto").randomBytes(24).toString("hex") + "\n")' > "$TOKEN_FILE"
  chmod 600 "$TOKEN_FILE"
fi
TOKEN="$(tr -d '\r\n' < "$TOKEN_FILE")"
if [ "${#TOKEN}" -lt 32 ]; then
  echo "Token at $TOKEN_FILE is too short; delete it and rebuild." >&2
  exit 1
fi
umask 077
chmod 600 "$TOKEN_FILE"

rm -rf "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$BUILD/compiled"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex" "$BUILD/compiled"

cat > "$BUILD/gen/BuildConfig.java" <<EOF
package ai.opencode.charm;

public final class BuildConfig {
    public static final String BRIDGE_TOKEN = "$TOKEN";
    public static final int BRIDGE_PORT = 8765;
}
EOF

# 2. Resources + manifest + assets -> base APK and R.java
echo "[1/6] aapt2 compile + link"
aapt2 compile --dir res -o "$BUILD/compiled/res.zip"
aapt2 link \
  -I "$SDK" \
  --manifest AndroidManifest.xml \
  --java "$BUILD/gen" \
  --min-sdk-version 26 \
  --target-sdk-version 32 \
  --version-code 1 \
  --version-name 1.0 \
  -A assets \
  -o "$BUILD/app-unaligned.apk" \
  "$BUILD/compiled/res.zip"

# 3. Java -> class files
echo "[2/6] javac"
mapfile -t JAVA_SOURCES < <(find "$ROOT/src" "$BUILD/gen" -name '*.java' | sort)
javac \
  -encoding UTF-8 \
  -source 8 -target 8 \
  -parameters \
  -Xlint:-options \
  -bootclasspath "$SDK" \
  -classpath "$SDK" \
  -d "$BUILD/classes" \
  "${JAVA_SOURCES[@]}"

# 4. class files -> classes.dex
echo "[3/6] d8"
mapfile -t CLASS_FILES < <(find "$BUILD/classes" -name '*.class' | sort)
d8 --lib "$SDK" --min-api 26 --output "$BUILD/dex" "${CLASS_FILES[@]}"
if [ ! -f "$BUILD/dex/classes.dex" ]; then
  echo "d8 did not produce classes.dex" >&2
  exit 1
fi
( cd "$BUILD/dex" && zip -q -j "$BUILD/app-unaligned.apk" classes.dex )

# 5. Align
echo "[4/6] zipalign"
zipalign -f -p 4 "$BUILD/app-unaligned.apk" "$BUILD/app-aligned.apk"

# 6. Sign
echo "[5/6] ensure keystore + apksigner sign"
if [ ! -f "$KEYSTORE" ]; then
  keytool -genkeypair \
    -keystore "$KEYSTORE" \
    -storepass android \
    -keypass android \
    -alias charm \
    -keyalg RSA \
    -keysize 2048 \
    -validity 10000 \
    -dname "CN=OpenCode Charm, OU=Termux, O=OpenCode, L=Local, ST=Local, C=US" >/dev/null 2>&1
  chmod 600 "$KEYSTORE"
fi
apksigner sign \
  --ks "$KEYSTORE" \
  --ks-pass pass:android \
  --key-pass pass:android \
  --ks-key-alias charm \
  --out "$OUT" \
  "$BUILD/app-aligned.apk"

echo "[6/6] verify"
apksigner verify --verbose --print-certs "$OUT" | sed -n '1,12p'
ls -lh "$OUT"
echo "Built $OUT"
