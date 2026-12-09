#!/bin/bash
source ~/workspace/toolchain/env.sh
NDK=$NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER=$NDK/aarch64-linux-android24-clang
export CARGO_TARGET_AARCH64_LINUX_ANDROID_RUSTFLAGS="-Clink-arg=-landroid -Clink-arg=-llog -Clink-arg=-lOpenSLES"
export CC_aarch64_linux_android=$NDK/aarch64-linux-android24-clang
export CXX_aarch64_linux_android=$NDK/aarch64-linux-android24-clang++
export AR_aarch64_linux_android=$NDK/llvm-ar
export RANLIB_aarch64_linux_android=$NDK/llvm-ranlib
export CFLAGS_aarch64_linux_android="--target=aarch64-linux-android24"
export CXXFLAGS_aarch64_linux_android="--target=aarch64-linux-android24"
export WRY_ANDROID_PACKAGE=mod.ldjx.accountmanager
export WRY_ANDROID_LIBRARY=multi_agent_account_manager_lib
export WRY_ANDROID_KOTLIN_FILES_OUT_DIR=$HOME/workspace/hive-src/repo/src-tauri/gen/android/app/src/main/java/mod/ldjx/accountmanager/generated
export TAURI_ANDROID_PACKAGE_UNESCAPED=mod.ldjx.accountmanager
export TAURI_ANDROID_PROJECT_PATH=$HOME/workspace/hive-src/repo/src-tauri/gen/android
cd ~/workspace/hive-src/repo/src-tauri
cargo build --release --target aarch64-linux-android --lib --features tauri/custom-protocol
echo "CARGO_BUILD_RC=$?"
