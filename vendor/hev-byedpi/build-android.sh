#!/bin/sh
set -eu
ROOT=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
NDK=${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-/home/payhave/android-sdk/ndk/27.2.12479018}}
exec "$NDK/ndk-build" NDK_PROJECT_PATH="$ROOT" APP_BUILD_SCRIPT="$ROOT/Android.mk" NDK_APPLICATION_MK="$ROOT/Application.mk" NDK_LIBS_OUT="$ROOT/build/libs" NDK_OUT="$ROOT/build/obj" REV_ID=byedpi "$@"
