# Native JNI bridge

`jni_bridge.c` implements the three functions declared in the Kotlin
`NativeBridge` object:

| Kotlin declaration | JNI symbol |
| --- | --- |
| `nativeVersion(): String` | `Java_net_anlr_app_NativeBridge_nativeVersion` |
| `isRootAvailable(): Boolean` | `Java_net_anlr_app_NativeBridge_isRootAvailable` |
| `buildProotArgv(rootfs, workdir, command): Array<String>` | `Java_net_anlr_app_NativeBridge_buildProotArgv` |

The heavy lifting (session management, rootfs handling) lives in the
Rust `anlr-runtime` crate; this C layer is intentionally thin — it is
the seam where the Android app talks to native code, and where the Rust
static library will be linked in a later milestone.

## Building (with the Android NDK)

The Gradle build does this automatically via `externalNativeBuild`
(see `app/build.gradle.kts`). By hand:

```bash
$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake # via cmake:
cmake -B build -DCMAKE_TOOLCHAIN_FILE=$ANDROID_NDK_HOME/build/cmake/android.toolchain.cmake \
      -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26
cmake --build build   # -> libanlrjni.so
```

Requires NDK r25+ and CMake 3.22+.
