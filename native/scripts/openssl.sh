#!/bin/bash
set -e
abi=$1; case $abi in x86_64) t=android-x86_64;; arm64-v8a) t=android-arm64;; esac
export ANDROID_NDK_ROOT=/w/android-ndk-r27d
export PATH=$ANDROID_NDK_ROOT/toolchains/llvm/prebuilt/linux-x86_64/bin:$PATH
mkdir -p /w/build/$abi/openssl && cd /w/build/$abi/openssl
[ -f /w/dl/openssl-3.0.15.tar.gz ] || curl -sSLo /w/dl/openssl-3.0.15.tar.gz https://github.com/openssl/openssl/releases/download/openssl-3.0.15/openssl-3.0.15.tar.gz
rm -rf src && mkdir src && tar xzf /w/dl/openssl-3.0.15.tar.gz -C src --strip-components=1 && cd src
./Configure $t -D__ANDROID_API__=28 no-shared no-tests --prefix=/w/out/$abi/deps/usr/local --libdir=lib
make -j6 build_libs && make install_dev
echo OPENSSL_OK
