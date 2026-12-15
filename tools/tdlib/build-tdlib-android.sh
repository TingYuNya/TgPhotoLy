#!/usr/bin/env bash
# TDLib 安卓 arm64 编译（官方脚本），Java 接口，最低 API 26；OpenSSL 3.5（Apache-2.0，可与 GPL-3.0 共用）。
set -e
export JAVA_HOME=/opt/homebrew/opt/openjdk@17
export PATH=/opt/homebrew/bin:$JAVA_HOME/bin:$PATH
SDK=$HOME/Library/Android/sdk
# 用法：先 git clone --branch v1.8.71 https://github.com/tdlib/td.git 到本脚本同目录的 td 文件夹，再运行本脚本。
cd "$(dirname "$0")/td/example/android"
# 清理上次的产物（只删目录，保留官方脚本）。
rm -rf third-party/openssl tdlib build-native-Java build-26-arm64-v8a-Java
./build-openssl.sh "$SDK" 23.2.8568313 third-party/openssl openssl-3.5.10
# 把编译机上 td 源码目录的绝对路径改写成相对的「td」，避免安装包里留下本机用户名和目录结构。
# NDK 旧版工具链会忽略环境变量里的编译参数，所以生成官方脚本的临时副本，在 cmake 命令里显式传入（官方脚本本身不改）。
TD_ROOT="$(cd ../.. && pwd)"
export PREFIX_MAP="-ffile-prefix-map=$TD_ROOT=td"
sed 's|-DTD_ENABLE_PCH:BOOL=ON|-DTD_ENABLE_PCH:BOOL=ON "-DCMAKE_C_FLAGS=$PREFIX_MAP" "-DCMAKE_CXX_FLAGS=$PREFIX_MAP"|' build-tdlib.sh > build-tdlib-prefixmap.sh
grep -q 'CMAKE_CXX_FLAGS=\$PREFIX_MAP' build-tdlib-prefixmap.sh || { echo "官方脚本格式已变，无法加入路径改写参数" >&2; exit 1; }
bash ./build-tdlib-prefixmap.sh "$SDK" 23.2.8568313 third-party/openssl c++_static Java 26 arm64-v8a
rm -f build-tdlib-prefixmap.sh
