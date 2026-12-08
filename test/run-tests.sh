#!/bin/bash
# Uji unit JVM untuk logika murni stb-flasher (tanpa perangkat Android):
# HuaweiCalc vs referensi Python, CRC16 HDLC, frame HDLC round-trip,
# parser firmware Balong + parser image Amlogic pada file sintetis.
set -e
export JAVA_HOME=/home/hatch/tools/jdk-21.0.13.1+2
export PATH=$JAVA_HOME/bin:$PATH
ROOT=/home/hatch/workspace/stb-flasher
KOTLINC=/home/hatch/tools/kotlinc/bin/kotlinc
ANDROID_JAR=/home/hatch/tools/android-sdk/platforms/android-35/android.jar
SRC=$ROOT/app/src/main/java/com/hozinking/stbflasher
OUT=/tmp/jvmtest-stbflasher
rm -rf $OUT && mkdir -p $OUT

python3 $ROOT/test/build_fixtures.py

$KOTLINC -cp "$ANDROID_JAR" -d $OUT \
  $SRC/HuaweiCalc.kt $SRC/Hdlc.kt $SRC/SerialPort.kt $SRC/RootShell.kt \
  $SRC/BalongFirmware.kt $SRC/RomInfo.kt $SRC/AmlImage.kt $SRC/Platform.kt $SRC/SocId.kt \
  $ROOT/test/TestMain.kt

java -cp "$OUT:/home/hatch/tools/kotlinc/lib/kotlin-stdlib.jar" com.hozinking.stbflasher.TestMainKt
echo TESTS_OK
