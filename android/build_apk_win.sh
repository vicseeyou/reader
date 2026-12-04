#!/usr/bin/env bash
# Windows 版编译脚本：不依赖 Gradle，只用 JDK17 + SDK build-tools(34) + platform-34
# 在 Git Bash 里运行：cd android && ./build_apk_win.sh
set -euo pipefail
cd "$(dirname "$0")"

PROJECT=$(cd .. && pwd)
SDK=${ANDROID_HOME:-$HOME/android-sdk}

# 用项目自带的 JDK 17（yushang_src/.jdk）
if [ -x "$PROJECT/.jdk/bin/java" ]; then
    export JAVA_HOME="$PROJECT/.jdk"
    export PATH="$JAVA_HOME/bin:$PATH"
fi
command -v javac >/dev/null || { echo "找不到 javac，请确认 .jdk 已就位或 PATH 里有 JDK"; exit 1; }

BT=$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)
[ -n "$BT" ] || { echo "找不到 build-tools，先装：sdkmanager 'build-tools;34.0.0'"; exit 1; }
PLATFORM=$(ls -d "$SDK"/platforms/android-* 2>/dev/null | sort -V | tail -1)/android.jar
[ -f "$PLATFORM" ] || { echo "找不到 android.jar，先装：sdkmanager 'platforms;android-34'"; exit 1; }
echo "==> 使用 build-tools: $BT"
echo "==> 使用 platform : $PLATFORM"

OUT="$PROJECT/阅读器.apk"
BUILD="build"
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"

AAR=$(ls libs/*.aar 2>/dev/null | head -1 || true)
LIBS_JAR=""
ASSETS_SRC="assets"
if [ -n "$AAR" ]; then
    echo "==> 合并依赖 $AAR"
    mkdir -p "$BUILD/aar" "$BUILD/assets"
    ( cd "$BUILD/aar" && unzip -q -o "../../$AAR" )
    [ -f "$BUILD/aar/classes.jar" ] && LIBS_JAR="$BUILD/aar/classes.jar"
    cp -r assets/. "$BUILD/assets/"
    if [ -d "$BUILD/aar/assets" ]; then
        cp -r "$BUILD/aar/assets/." "$BUILD/assets/"
    fi
    ASSETS_SRC="$BUILD/assets"
fi

echo "==> 1/6 编译资源"
"$BT/aapt2.exe" compile --dir res -o "$BUILD/res.zip"

echo "==> 2/6 链接资源 + 清单"
"$BT/aapt2.exe" link \
    -o "$BUILD/app-unsigned.apk" \
    -I "$PLATFORM" \
    --manifest AndroidManifest.xml \
    -R "$BUILD/res.zip" \
    --java "$BUILD/gen" \
    --auto-add-overlay \
    -A "$ASSETS_SRC"

echo "==> 3/6 编译 Java"
find src "$BUILD/gen" -name '*.java' > "$BUILD/sources.txt"
javac --release 8 -encoding UTF-8 -classpath "$PLATFORM${LIBS_JAR:+;$LIBS_JAR}" \
      -d "$BUILD/classes" @"$BUILD/sources.txt" 2> "$BUILD/javac_errors.txt" \
  || { cat "$BUILD/javac_errors.txt"; exit 1; }
grep -c "错误\|error" "$BUILD/javac_errors.txt" >/dev/null 2>&1 \
  && { echo "javac 有警告/错误："; cat "$BUILD/javac_errors.txt"; }

echo "==> 4/6 转 dex"
( cd "$BUILD/classes" && "$JAVA_HOME/bin/jar" cf ../classes.jar . )
java -cp "$BT/lib/d8.jar" com.android.tools.r8.D8 \
    --min-api 23 --lib "$PLATFORM" --output "$BUILD/dex" \
    "$BUILD/classes.jar" ${LIBS_JAR:+"$LIBS_JAR"}

python3 - "$BUILD" <<'PY'
import os, sys, zipfile
build = sys.argv[1]
apk = os.path.join(build, "app-unsigned.apk")
with zipfile.ZipFile(apk, "a", zipfile.ZIP_DEFLATED) as z:
    z.write(os.path.join(build, "dex", "classes.dex"), "classes.dex")
    meta = os.path.join("..", "prebuilt", "arm64-v8a", "libmetasec_ml.so")
    if os.path.exists(meta):
        z.write(meta, "lib/arm64-v8a/libmetasec_ml.so")
print("已写入 classes.dex")
PY

echo "==> 5/6 对齐"
"$BT/zipalign.exe" -f 4 "$BUILD/app-unsigned.apk" "$BUILD/app-aligned.apk"

echo "==> 6/6 签名"
KS="debug.keystore"
if [ ! -f "$KS" ]; then
    "$JAVA_HOME/bin/keytool" -genkeypair -keystore "$KS" -alias androiddebugkey \
        -storepass android -keypass android -keyalg RSA -keysize 2048 \
        -validity 10000 -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
    echo "    已生成调试签名 $KS"
fi
java -cp "$BT/lib/apksigner.jar" com.android.apksigner.ApkSignerTool sign \
    --ks "$KS" --ks-key-alias androiddebugkey \
    --ks-key-pass pass:android --ks-pass pass:android \
    --out "$OUT" "$BUILD/app-aligned.apk"

echo ""
echo "完成：$OUT"
