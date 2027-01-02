# QuickJS native runtime

Builds the JNI runtime used by quickjs-kt `1.0.0-alpha13`, preserving its Kotlin/JNI interface and QuickJS engine.

- [quickjs-kt](https://github.com/dokar3/quickjs-kt/tree/d2fefdc451678d09bbef5526c3b00f12e41cd5cf), commit `d2fefdc451678d09bbef5526c3b00f12e41cd5cf` — Apache-2.0.
- [QuickJS](https://github.com/bellard/quickjs/tree/36911f0d3ab1a4c190a4d5cbe7c2db225a455389), commit `36911f0d3ab1a4c190a4d5cbe7c2db225a455389` (`2024-02-14`) — MIT.
- [c-vector](https://github.com/eteran/c-vector/tree/774773d4cb1e66dd736e90e7f482d4f22af464c6), commit `774773d4cb1e66dd736e90e7f482d4f22af464c6` — MIT.

Kaisoku backports the shared JNI cache lifecycle and atomic publication fix from [quickjs-kt PR274](https://github.com/dokar3/quickjs-kt/pull/274), released in `1.1.1`, onto the alpha13 native interface. Shared JNI resources remain valid while other runtime instances are active.

CMake target `kaisoku_quickjs` supports Android with NDK `28.2.13676358` and Linux with a JDK/JNI installation. It produces `libquickjs.so` with the same SONAME. Android packaging retains the original Kotlin binding and replaces its prebuilt JNI entries with this source build. Android load segments use 16 KiB alignment. License texts are in [LICENSES](LICENSES).
