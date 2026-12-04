#!/bin/bash
# 生成 Main.dex（d8 直出）。放在仓库 tools/ 下，避免被临时清理删掉。
#
# 四条硬约束（都是踩过的坑）：
#   ① 必须用 @filelist 列 class —— 直接传目录 d8 会报 Unsupported source file type
#   ② kotlin-stdlib 必须作为 d8 **输入**（只放 --classpath 会产出 803KB 残缺 dex）
#   ③ stdlib-jdk7/jdk8 是空壳 jar，一起传入必报错
#   ④ --classpath 不接受冒号分隔多值，多个 jar 要重复传参
set -e

export PATH=/usr/local/bin:/usr/bin:/bin:/usr/sbin:/sbin
export JAVA_HOME=/usr/lib/jvm/java-17-openjdk-arm64
cd "$(dirname "$0")/.."

BT=/opt/android-sdk/build-tools/36.0.0
D8="$BT/d8"
CLS=app/build/intermediates/built_in_kotlinc/release/compileReleaseKotlin/classes
OUT=build/dexout
STDLIB=$(find /root/.gradle /root/.m2 /opt -name 'kotlin-stdlib-2.2*.jar' 2>/dev/null | grep -v sources | head -1)
ANDROID_JAR=$(find /opt/android-sdk/platforms -name 'android.jar' | sort -V | tail -1)

echo "d8       = $D8"
echo "classes  = $CLS ($(find "$CLS" -name '*.class' 2>/dev/null | wc -l) files)"
echo "stdlib   = $STDLIB"
echo "android  = $ANDROID_JAR"

[ -x "$D8" ] || { echo "FAIL: d8 不可执行"; exit 1; }
[ -d "$CLS" ] || { echo "FAIL: classes 目录不存在（先跑 compileReleaseKotlin）"; exit 1; }
[ -f "$STDLIB" ] || { echo "FAIL: kotlin-stdlib 未找到"; exit 1; }
[ -f "$ANDROID_JAR" ] || { echo "FAIL: android.jar 未找到"; exit 1; }

LIST=/tmp/_dex_filelist.txt
trap 'rm -f "$LIST"' EXIT
find "$CLS" -name '*.class' | sort > "$LIST"
echo "filelist = $(wc -l < "$LIST") 条"

rm -rf "$OUT"; mkdir -p "$OUT"

# ② stdlib 作为位置参数输入；③ 不传 jdk7/jdk8；④ --classpath 单值
"$D8" \
  --release \
  --min-api 29 \
  --output "$OUT" \
  --lib "$ANDROID_JAR" \
  --classpath "$STDLIB" \
  @"$LIST" "$STDLIB"

DEX="$OUT/classes.dex"
[ -f "$DEX" ] || { echo "FAIL: 未产出 classes.dex"; exit 1; }
echo "dex size = $(stat -c%s "$DEX")"
echo "dex md5  = $(md5sum "$DEX" | cut -d' ' -f1)"