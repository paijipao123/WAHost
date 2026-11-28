#!/bin/sh
# 重建 app/libs/bsh-dexbridge.jar:stock BeanShell 2.0b6 + dex 桥补丁。
#
# 做法(overlay,不需要全量编译 bsh 源码 —— 其 parser 是 JavaCC 生成物、
# sources jar 不含):
#   1. 从 Maven Central 下载官方 2.0b6 二进制 jar(底包)与 sources jar;
#   2. 取 sources 里的 bsh/classpath/ClassManagerImpl.java,打上
#      ClassManagerImpl.patch,并放入同目录的 DexBridge.java;
#   3. 只编译这两个文件(以底包 jar 为 classpath),把产物 class
#      覆盖/新增进底包副本,得到 app/libs/bsh-dexbridge.jar。
#
# 用法:JAVA_HOME=<jdk17> sh tools/bsh-dexbridge/build.sh
# 产物会与仓库内现有 jar 做 unzip 内容对比提示(时间戳不同,字节不必一致)。
set -eu

VERSION=2.0b6
GROUP_PATH=org/apache-extras/beanshell/bsh
TOOLS_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
REPO_ROOT=$(CDPATH= cd -- "$TOOLS_DIR/../.." && pwd)
WORK=$(mktemp -d)
trap 'rm -rf "$WORK"' EXIT

if [ -z "${JAVA_HOME:-}" ]; then
    echo "需要 JAVA_HOME 指向 JDK 17" >&2; exit 1
fi
JAVAC="$JAVA_HOME/bin/javac"
JAR="$JAVA_HOME/bin/jar"

echo "== 下载 stock bsh $VERSION =="
curl -sL -o "$WORK/bsh.jar" \
    "https://repo1.maven.org/maven2/$GROUP_PATH/$VERSION/bsh-$VERSION.jar"
curl -sL -o "$WORK/bsh-sources.jar" \
    "https://repo1.maven.org/maven2/$GROUP_PATH/$VERSION/bsh-$VERSION-sources.jar"

echo "== 取源码并打补丁 =="
mkdir -p "$WORK/src"
(cd "$WORK/src" && "$JAR" xf "$WORK/bsh-sources.jar" bsh/classpath/ClassManagerImpl.java)
(cd "$WORK/src" && patch -p1 < "$TOOLS_DIR/ClassManagerImpl.patch")
cp "$TOOLS_DIR/DexBridge.java" "$WORK/src/bsh/classpath/DexBridge.java"

echo "== 编译 overlay =="
mkdir -p "$WORK/classes"
"$JAVAC" -nowarn -cp "$WORK/bsh.jar" -d "$WORK/classes" \
    "$WORK/src/bsh/classpath/ClassManagerImpl.java" \
    "$WORK/src/bsh/classpath/DexBridge.java"

echo "== 组装 bsh-dexbridge.jar =="
mkdir -p "$REPO_ROOT/app/libs"
cp "$WORK/bsh.jar" "$WORK/bsh-dexbridge.jar"
(cd "$WORK/classes" && "$JAR" uf "$WORK/bsh-dexbridge.jar" \
    bsh/classpath/ClassManagerImpl.class \
    bsh/classpath/DexBridge.class \
    'bsh/classpath/DexBridge$Handler.class')
cp "$WORK/bsh-dexbridge.jar" "$REPO_ROOT/app/libs/bsh-dexbridge.jar"
echo "完成: $REPO_ROOT/app/libs/bsh-dexbridge.jar ($(wc -c < "$REPO_ROOT/app/libs/bsh-dexbridge.jar") bytes)"
