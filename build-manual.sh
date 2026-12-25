#!/bin/bash
# Gradleデーモンが使えない環境向けの手動ビルド (aapt2 + javac + d8 + apksigner)
# 天気ウィジェット (nexgia-weather-widget) の build-manual.sh を流用。
set -e
SDK=${ANDROID_HOME:-$HOME/workspace/tools/android/sdk}
export JAVA_HOME=${JAVA_HOME:-$HOME/workspace/tools/android/jdk17}
export PATH=$JAVA_HOME/bin:$PATH
BT=$SDK/build-tools/34.0.0
ANDROID_JAR=$SDK/platforms/android-34/android.jar
cd "$(dirname "$0")"
# 署名鍵は天気ウィジェットと同一のものを保持する (rm -rf で消さない)
if [ -f build-manual/debug.keystore ]; then cp build-manual/debug.keystore ./debug.keystore.preserve; fi
rm -rf build-manual && mkdir -p build-manual/compiled build-manual/gen build-manual/classes build-manual/dex
if [ -f ./debug.keystore.preserve ]; then cp ./debug.keystore.preserve build-manual/debug.keystore; fi
$BT/aapt2 compile --dir app/src/main/res -o build-manual/compiled/res.zip
# 手動リンク用に package 属性を付けたマニフェスト写しを使う (正本は Gradle の namespace 方式)
sed 's|<manifest xmlns:android="http://schemas.android.com/apk/res/android">|<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.wellvil.musicdeckwidget">|' \
  app/src/main/AndroidManifest.xml > build-manual/AndroidManifest.xml
$BT/aapt2 link -o build-manual/app-unsigned.apk -I "$ANDROID_JAR" \
  --manifest build-manual/AndroidManifest.xml \
  --java build-manual/gen --min-sdk-version 26 --target-sdk-version 34 \
  --version-code 18 --version-name 0.4.6 build-manual/compiled/res.zip
$JAVA_HOME/bin/javac -encoding UTF-8 -cp "$ANDROID_JAR" -d build-manual/classes \
  $(find app/src/main/java build-manual/gen -name '*.java')
$JAVA_HOME/bin/java -cp $BT/lib/d8.jar com.android.tools.r8.D8 \
  --lib "$ANDROID_JAR" --min-api 26 --output build-manual/dex \
  $(find build-manual/classes -name '*.class')
cd build-manual && cp app-unsigned.apk app-with-dex.apk && (cd dex && zip -q ../app-with-dex.apk classes.dex) && cd ..
$BT/zipalign -f 4 build-manual/app-with-dex.apk build-manual/app-aligned.apk
if [ ! -f build-manual/debug.keystore ]; then
  $JAVA_HOME/bin/keytool -genkeypair -keystore build-manual/debug.keystore -storepass android -keypass android \
    -alias androiddebugkey -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Android Debug,O=wellvil,C=JP" >/dev/null 2>&1
fi
$BT/apksigner sign --ks build-manual/debug.keystore --ks-pass pass:android --key-pass pass:android \
  --out MusicDeckWidget-v0.4.6.apk build-manual/app-aligned.apk
echo "Built: MusicDeckWidget-v0.4.6.apk"
