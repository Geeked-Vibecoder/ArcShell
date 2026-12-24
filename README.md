# ArcShell

ArcShell is a standalone Android frontend for game files supplied by the user. It embeds its available emulator cores in the app; games launch inside ArcShell rather than opening another emulator app.

> Compatibility is still in development. A listed core does not guarantee that every game boots or runs at full speed.

## Current platform targets

Bundled ARM64 core libraries are present for NES, SNES, Game Boy and Game Boy Color, Game Boy Advance, Sega Genesis, PlayStation 1, Nintendo DS, Nintendo 64, Dreamcast, PSP, GameCube and Wii, Nintendo 3DS, PlayStation 2, and PlayStation Vita. The x86_64 emulator build contains a smaller core set. Compatibility varies by core, game, firmware, and device.

**More consoles are planned.** PlayStation 3, Nintendo Switch, Original Xbox, and Windows PC appear in the platform picker as future targets, but do not have working Android runtimes in this version. Their game files do not run yet. Adding a platform entry does not mean its games are currently supported.

## Android requirements

- Android 11 or newer (API 30+).
- ARM64 phones use the `arm64-v8a` release APK. MuMu and other x86_64 emulators use the `x86_64` APK.
- PlayStation 2 requires a device reporting OpenGL ES 3.1 or newer and may need substantially more performance than older consoles.

## Getting started

1. Install the APK for your device architecture.
2. In **Library**, choose **Import** and select a game file you are legally allowed to use. ArcShell detects common formats; for an ambiguous file such as an ISO, choose its console when asked.
3. For PS2, open **Settings → PS2 firmware** and import a BIOS dumped from your own console. ArcShell copies it into its app-private PCSX2 BIOS directory. The BIOS is not included in this repository or APK.
4. Return to **Library** and press **Play**. Use the four-way D-pad, dual analog sticks, face and shoulder buttons, or a compatible connected controller.
5. Open **Guide** in the launcher for the in-app walkthrough. While playing, Pause or Android Back opens Resume, Save State, Load State, and Exit.

Save states can be large and may depend on the game and core version. Keep ordinary game saves as well.

## Build

Use Android Studio or a JDK supported by the included Gradle wrapper, with Android SDK 35 installed. From the project root:

```powershell
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease -x lintVitalRelease
```

Release builds are ABI-specific and signed when `signing/release.properties` and the matching private keystore are present. Keep those private signing files out of source control. Without them, configure another release signing setup before distributing an APK. Build artifacts are under `app/build/outputs/apk/`.

For non-destructive MuMu previews, the debug package id is `dev.arcshell.preview`; it can sit beside a separately signed `dev.arcshell` install.

## Catalog and game files

Catalog accepts JSON feeds configured under **Settings → Repository feeds**. Use trusted sources for legal homebrew or freeware you are authorized to download. ArcShell does not include commercial games, BIOS/firmware, or catalog download links.

## Licensing

LibretroDroid's license is included as `LICENSE-LIBRETRODROID.txt`. `CORE-BINARIES.csv` records bundled core binary archives and checksums. Core projects have their own license and redistribution terms; review those terms before redistributing builds or core binaries.

Open the in-app **Guide** for usage help. The detailed development walkthrough remains in the local development folder and is not published because it contains personal device and file paths.


## Downloads

Install the APK that matches your Android device:

- [Android phones and tablets (ARM64)](https://github.com/Geeked-Vibecoder/ArcShell/raw/refs/heads/main/releases/ArcShell-1.0-arm64-v8a.apk)
- [MuMu and other x86_64 emulators](https://github.com/Geeked-Vibecoder/ArcShell/raw/refs/heads/main/releases/ArcShell-1.0-x86_64.apk)

Both release APKs are signed. Android 11 or newer is required.
