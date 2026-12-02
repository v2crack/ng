# Android build attribution

This directory vendors the complete source tree from [ByeDPI](https://github.com/hufrea/byedpi), tag `v0.17.3`, commit `7efde1b1296eaaa187b70e951894dde17527489c`. ByeDPI is MIT licensed; see `LICENSE`. `build-android-arm64.sh` and this document are project additions. Android `main.c` additionally requests PR_SET_PDEATHSIG(SIGKILL) and checks its parent again, to avoid leaving the local proxy running after its service dies.

Build on Linux x86-64 with Android NDK 27.2.12479018: `ANDROID_NDK_HOME=/path/to/ndk/27.2.12479018 bash vendor/byedpi/build-android-arm64.sh`. The output is an arm64-v8a API 24+ dynamically linked PIE executable, deliberately named `libbyedpi.so` so Android can extract it to the app's `nativeLibraryDir`. It is not a JNI library. It uses 16 KiB maximum page alignment.

The NDK was obtained from Google's Android repository (`android-ndk-r27c-linux.zip`), checked against the SHA-1 `090e8083a715fdb1a3e402d0763c388abb03fb4e` published in `https://dl.google.com/android/repository/repository2-1.xml`.
