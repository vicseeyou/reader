#!/usr/bin/env bash
# 编译安卓 APK（不依赖 Gradle，直接用 SDK 的 aapt2 / javac / d8 / apksigner）
set -euo pipefail
cd "$(dirname "$0")"

PROJECT=$(cd .. && pwd)
SDK=${ANDROID_HOME:-$HOME/android-sdk}

# Windows（Git Bash / MSYS）下 SDK 路径是反斜杠，NDK 也换成 windows 版预编译工具链
HOST=linux-x86_64
EXE=
BAT=
case "$(uname -s)" in
    MINGW*|MSYS*|CYGWIN*)
        HOST=windows-x86_64
        EXE=.exe
        BAT=.bat
        [ -n "${ANDROID_HOME:-}" ] && SDK=$(cygpath -u "$ANDROID_HOME")
        ;;
esac

# 用项目自带的 JDK 17
if [ -x "$PROJECT/.jdk/bin/java" ]; then
    export JAVA_HOME="$PROJECT/.jdk"
    export PATH="$JAVA_HOME/bin:$PATH"
fi

BT=$(ls -d "$SDK"/build-tools/* 2>/dev/null | sort -V | tail -1)
[ -n "$BT" ] || { echo "找不到 build-tools，先装：sdkmanager 'build-tools;34.0.0'"; exit 1; }
PLATFORM=$(ls -d "$SDK"/platforms/android-* 2>/dev/null | sort -V | tail -1)/android.jar
[ -f "$PLATFORM" ] || { echo "找不到 android.jar，先装：sdkmanager 'platforms;android-34'"; exit 1; }

OUT="$PROJECT/阅读器.apk"
BUILD="build"
rm -rf "$BUILD"
mkdir -p "$BUILD/gen" "$BUILD/classes" "$BUILD/dex"

# 原生工具（javac / d8 / aapt2 / apksigner）只认 Windows 路径，MSYS 的 /e/... 会被丢掉
if [ -n "$EXE$BAT" ]; then
    W_PLATFORM=$(cygpath -w "$PLATFORM")
    W_OUT=$(cygpath -w "$OUT")
else
    W_PLATFORM="$PLATFORM"
    W_OUT="$OUT"
fi

# 可选：把 libs/*.aar 里的 classes.jar 和 assets 一起打进 APK（PDFBox 等）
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
"$BT/aapt2$EXE" compile --dir res -o "$BUILD/res.zip"

echo "==> 2/6 链接资源 + 清单"
"$BT/aapt2$EXE" link \
    -o "$BUILD/app-unsigned.apk" \
    -I "$W_PLATFORM" \
    --manifest AndroidManifest.xml \
    -R "$BUILD/res.zip" \
    --java "$BUILD/gen" \
    --auto-add-overlay \
    -A "$ASSETS_SRC"

echo "==> 3/6 编译 Java"
find src "$BUILD/gen" -name '*.java' > "$BUILD/sources.txt"
if [ -n "$EXE$BAT" ]; then
    CP="$W_PLATFORM"
    [ -n "$LIBS_JAR" ] && CP="$CP;$(cygpath -w "$PWD/$LIBS_JAR")"
else
    CP="$PLATFORM${LIBS_JAR:+:$LIBS_JAR}"
fi
javac --release 8 -encoding UTF-8 -classpath "$CP" \
      -d "$BUILD/classes" @"$BUILD/sources.txt"

echo "==> 4/6 转 dex + 编译 native"
( cd "$BUILD/classes" && jar cf ../classes.jar . )
"$BT/d8$BAT" --min-api 23 --lib "$W_PLATFORM" --output "$BUILD/dex" \
    "$BUILD/classes.jar" ${LIBS_JAR:+"$LIBS_JAR"}

NDK=$(ls -d "$SDK"/ndk/* 2>/dev/null | sort -V | tail -1)
mkdir -p "$BUILD/native"
if [ -n "$NDK" ]; then
    CC="$NDK/toolchains/llvm/prebuilt/$HOST/bin/aarch64-linux-android23-clang"
    "$CC" -shared -fPIC -O2 -o "$BUILD/native/libsignbridge.so" jni/signbridge.c -llog
else
    echo "找不到 NDK，跳过本地签名库编译"
fi

python3 - "$BUILD" <<'PY'
import os, sys, zipfile
build = sys.argv[1]
apk = os.path.join(build, "app-unsigned.apk")
with zipfile.ZipFile(apk, "a", zipfile.ZIP_DEFLATED) as z:
    z.write(os.path.join(build, "dex", "classes.dex"), "classes.dex")
    bridge = os.path.join(build, "native", "libsignbridge.so")
    if os.path.exists(bridge):
        z.write(bridge, "lib/arm64-v8a/libsignbridge.so")
    meta = os.path.join("prebuilt", "arm64-v8a", "libmetasec_ml.so")
    if os.path.exists(meta):
        z.write(meta, "lib/arm64-v8a/libmetasec_ml.so")
PY

echo "==> 5/6 对齐"
"$BT/zipalign$EXE" -f 4 "$BUILD/app-unsigned.apk" "$BUILD/app-aligned.apk"

echo "==> 6/6 签名"
KS="debug.keystore"
if [ ! -f "$KS" ]; then
    keytool -genkeypair -keystore "$KS" -alias androiddebugkey \
        -storepass android -keypass android -keyalg RSA -keysize 2048 \
        -validity 10000 -dname "CN=Android Debug,O=Android,C=US" >/dev/null 2>&1
    echo "    已生成调试签名 $KS"
fi
"$BT/apksigner$BAT" sign --ks "$KS" --ks-key-alias androiddebugkey \
    --ks-pass pass:android --key-pass pass:android \
    --out "$W_OUT" "$BUILD/app-aligned.apk"

"$BT/apksigner$BAT" verify --print-certs "$OUT" | head -3
echo
echo "APK 已生成：$OUT  ($(du -h "$OUT" | cut -f1))"
