# ArcShell

ArcShell is a standalone Android frontend for game files supplied by the user. It embeds its available emulator cores in the app; games launch inside ArcShell rather than opening another emulator app.

> Compatibility is still in development. A listed core does not guarantee that every game boots or runs at full speed.

## Current platform targets

Bundled ARM64 core libraries are present for NES, SNES, Game Boy and Game Boy Color, Game Boy Advance, Sega Genesis, PlayStation 1, Nintendo DS, Nintendo 64, Dreamcast, PSP, GameCube and Wii, Nintendo 3DS, PlayStation 2, and PlayStation Vita. ARM64 PS2 games route to the standalone ARMSX2 libretro core with an OpenGL ES renderer; x86_64 uses the bundled PCSX2 core. The x86_64 emulator build contains a smaller core set. Compatibility varies by core, game, firmware, and device.

**More consoles are planned.** Original Xbox has an experimental xemu runtime on ARM64 and x86_64. Halo's opening level was verified rendering and responding to touch controls in MuMu for a 3 minute 30 second play check. This does not verify the full campaign, all Xbox games, or native ARM64 performance. PlayStation 3, Nintendo Switch, and Windows PC remain future targets without working runtimes in this version.

## Android requirements

- Android 11 or newer (API 30+).
- ARM64 phones use the `arm64-v8a` release APK. MuMu and other x86_64 emulators use the `x86_64` APK.
- PlayStation 2 requires OpenGL ES 3.1 or newer on x86_64 and OpenGL ES 3.2 or newer on ARM64. ArcShell selects the core for the device architecture.
- ARM64 PS2 starts at native 1× resolution. Performance still depends on the game, cooling, and device; no physical Snapdragon 8 Gen 3 benchmark has been recorded for this build.
- Xbox frame generation requires a Vulkan GPU with the needed storage-image formats. A display near twice the game's frame rate is needed for true 2× presentation. On a 60 Hz display, ArcShell presents one generated midpoint per core frame to avoid FIFO throttling; this does not double the displayed refresh rate. It is off by default.

## Getting started

1. Install the APK for your device architecture.
2. In **Library**, choose **Import file** for one game or **Scan folder** to scan that folder and all nested folders. ArcShell detects consoles from file extensions and directory names. If a disc image such as an ISO has no console hint, choose its console when asked.
3. For PS2, open **Settings → PS2 firmware** and import a BIOS dumped from your own console. ArcShell copies it into its app-private PS2 BIOS directory. The BIOS is not included in this repository or APK. On ARM64, ArcShell installs the matching ARMSX2 resource files automatically and starts at native 1× resolution.
4. Return to **Library** and press **Play**. Use the four-way D-pad, dual analog sticks, face and shoulder buttons, or a compatible connected controller.
5. Open **Guide** in the launcher for the in-app walkthrough. While playing, Pause or Android Back opens Resume, Save State, Load State, and Exit.

## Original Xbox (experimental)

1. In **Settings → Original Xbox firmware**, import the 512-byte MCPX 1.0 boot ROM and a Complex/debug BIOS dumped from your own console. ArcShell creates its clean starter HDD when Xbox first launches.
2. Import an Xbox `.xiso` or Xbox-format `.iso` in Library. Raw Redump ISOs need conversion to XISO first.
3. Tap **Play**. Xbox opens in landscape with touch sticks, D-pad, face buttons, and shoulder/trigger controls. Use the in-game save system; xemu does not support ArcShell save states.

MuMu verification on Halo reached the first-level tutorial, rendered the 3D scene, and responded to touch input during a 3 minute 30 second play check. Xbox remains experimental; this verifies only Halo's opening segment on MuMu, not the full campaign, all Xbox games, or native ARM64 phone performance.

### Experimental Xbox frame generation

ArcShell includes a built-in Win-FG optical-flow midpoint path for the Original Xbox Vulkan renderer. Enable the global default in **Settings → Xbox frame generation**, or toggle it for one title in the Xbox pause menu. A display near twice the core cadence gets the generated midpoint and real frame. On a 60 Hz display, the path presents one midpoint per core frame so it does not make a 60 fps core wait for two FIFO refreshes. Performance, Balanced, and Quality flow presets plus a motion scale are configurable in Settings; Performance is the default preset when enabled and skips the extra global-motion and flow-cleanup passes to reduce GPU work.

The renderer checks Vulkan formats and swapchain image count before enabling interpolation. Unsupported configurations keep normal rendering and show the reason on screen. MuMu's 60 Hz guest uses the single-midpoint path; it cannot show 120 distinct refreshes.

PS2 has a separate opt-in **Settings → PS2 frame interpolation** feature on its OpenGL ES path. It captures consecutive rendered frames and blends a midpoint. High-refresh displays can present the blend and the real frame; 60 Hz displays present one midpoint per core frame. This is a lightweight blend and can show ghosting; it does not use Xbox's optical-flow engine. Both features are off by default. Unsupported GL/Vulkan configurations continue with normal rendering.

Save states can be large and may depend on the game and core version. Keep ordinary game saves as well.

## Build

Use Android Studio or a JDK supported by the included Gradle wrapper, with Android SDK 35 installed. From the project root:

```powershell
.\gradlew.bat :app:assembleDebug
.\gradlew.bat :app:assembleRelease -x lintVitalRelease
```

Release builds are ABI-specific and signed when `signing/release.properties` and the matching private keystore are present. Keep those private signing files out of source control. Without them, configure another release signing setup before distributing an APK. Build artifacts are under `app/build/outputs/apk/`.

The checked-in LibretroDroid native libraries include ArcShell's environment-option and idempotent teardown changes. Their source patch against the pinned LibretroDroid checkout is in `patches/libretrodroid-0.14.0-arcshell.patch`.

For non-destructive MuMu previews, the debug package id is `dev.arcshell.preview`; it can sit beside a separately signed `dev.arcshell` install. MuMu's x86_64 build can validate the PCSX2 route and launcher UI. It cannot load or benchmark the ARM64 ARMSX2 core.

## Catalog and game files

Catalog accepts JSON feeds configured under **Settings → Repository feeds**. Use trusted sources for legal homebrew or freeware you are authorized to download. ArcShell does not include commercial games, BIOS/firmware, or catalog download links.

## Licensing

LibretroDroid's license is included as `LICENSE-LIBRETRODROID.txt`. ARMSX2's GPL and third-party resource notices are included under `app/src/main/assets/armsx2-resources/`. `CORE-BINARIES.csv` records bundled core binary archives and checksums. Core projects have their own license and redistribution terms; review those terms before redistributing builds or core binaries.

Open the in-app **Guide** for usage help. The detailed development walkthrough remains in the local development folder and is not published because it contains personal device and file paths.


## Downloads

Install the APK that matches your Android device:

- [Android phones and tablets (ARM64)](https://github.com/Geeked-Vibecoder/ArcShell/raw/refs/heads/main/releases/ArcShell-1.5-arm64-v8a.apk)
- [MuMu and other x86_64 emulators](https://github.com/Geeked-Vibecoder/ArcShell/raw/refs/heads/main/releases/ArcShell-1.5-x86_64.apk)

Both release APKs are signed. Android 11 or newer is required. ArcShell 1.5 adds a lower-latency 60 Hz Xbox midpoint path and experimental PS2 GLES frame interpolation. It can update an existing ArcShell install in place when the matching ABI APK is installed.
