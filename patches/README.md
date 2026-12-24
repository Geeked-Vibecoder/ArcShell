# LibretroDroid native bridge patch

ArcShell keeps a prebuilt `liblibretrodroid.so` for each shipped ABI. The source changes for those libraries are in `libretrodroid-0.14.0-arcshell.patch`, against LibretroDroid commit `8835c3098514390a271e36983957f7bb5f40abf1`.

To rebuild the bridge:

1. Check out LibretroDroid at that commit, including its submodules.
2. Apply `libretrodroid-0.14.0-arcshell.patch` from the ArcShell repository root.
3. With Android SDK and JDK 21 configured, run `gradlew.bat :libretrodroid:assembleRelease` from the LibretroDroid checkout.
4. Copy the release `liblibretrodroid.so` for `arm64-v8a` and `x86_64` into the matching `app/src/main/jniLibs/<abi>/` folders.

The patch adds libretro core-options v1/v2 handling, chooses a PCEE2 renderer the frontend can host, and makes native teardown safe when no core is active. The native libraries and Java wrapper are covered by the included LibretroDroid GPL license.
