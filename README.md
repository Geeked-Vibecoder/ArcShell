# ArcShell

ArcShell is a standalone Android frontend for game files supplied by the user. It embeds its available emulator cores in the app; games launch inside ArcShell rather than opening another emulator app.

> Compatibility is still in development. A listed core does not guarantee that every game boots or runs at full speed.

## Current platform targets

Bundled ARM64 core libraries are present for NES, SNES, Game Boy and Game Boy Color, Game Boy Advance, Sega Genesis, PlayStation 1, Nintendo DS, Nintendo 64, Dreamcast, PSP, GameCube and Wii, Nintendo 3DS, PlayStation 2, and PlayStation Vita. The x86_64 build includes Nintendo DS, Nintendo 64, and Nintendo 3DS cores as well as PS1, PS2, Xbox, and selected older systems. PS1, DS, N64, and 3DS cores are bundled for both ARM64 phones and x86_64 Android emulators. ARM64 PS2 games route to the standalone ARMSX2 libretro core with an OpenGL ES renderer; x86_64 uses the bundled PCSX2 core. Compatibility varies by core, game, firmware, and device.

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

## Nintendo DS, Nintendo 64, and Nintendo 3DS

ArcShell bundles melonDS for Nintendo DS, Mupen64Plus Next for Nintendo 64, and the Citra libretro core for Nintendo 3DS on ARM64 and x86_64. Import `.nds` files for DS, `.z64`, `.n64`, or `.v64` files for N64, and `.3ds`, `.cci`, `.3dsx`, `.cxi`, `.app`, or `.elf` content for 3DS. ArcShell auto-detects these file types and scans nested ROM folders; `.elf` is shared with other systems, so a 3DS folder hint or manual assignment is needed for it.

3DS games use a dedicated handheld control layout: A/B/X/Y at their 3DS positions, D-pad, Circle Pad, optional C-Stick, L/R, Start/Select, and direct touch on the game display for stylus input. The Citra port selects its advertised Nintendo 3DS controller when available, and touch buttons release cleanly if a gesture is interrupted.

melonDS can run without external DS BIOS or firmware files. N64 cartridge games do not need a BIOS. For encrypted 3DS images, import `aes_keys.txt` dumped from your own console in **Settings → Nintendo 3DS keys**; the key file is not included. Citra is experimental and can be heavy on mobile hardware, so it starts at native resolution. MuMu x86_64 checks reached the DS game's opening sequence, the N64 title/menu, and the supplied 3DS game's title/menu after importing the user's AES key dump. These checks verify startup and rendering, not the full game catalog or sustained gameplay for every title.

## PlayStation 1

ArcShell bundles PCSX-ReARMed for ARM64 phones and x86_64 emulators. Supported content includes CUE, CHD, PBP, M3U, CCD, TOC, MDF, and other core-recognized PS1 formats. Use **Scan folder** for disc sets so referenced tracks and same-basename companion files are included. Unhinted CUE and CHD files are treated as ambiguous because other consoles use those formats too; assign the console when ArcShell asks.

In **Settings → PS1 firmware**, import an SCPH-1001 BIOS dumped from your own console. ArcShell checks its size and MD5, then stores it in app-private storage. The BIOS is not bundled. The core can use its HLE fallback without a BIOS, with lower compatibility on some games.

MuMu testing on the x86_64 core reached visible gameplay in the author's public PS1 homebrew TetraDemo. The board, falling pieces, score, and preview rendered; touch input advanced the score, and gameplay stayed visible for about 3 minutes 20 seconds from the first score-0 checkpoint to a Game Over screen at score 12. The retail BIOS was recognized but this specific homebrew compilation did not boot with it because the disc lacks a retail license sector. This verifies one homebrew path, not commercial games or all PS1 titles.

## Original Xbox (experimental)

1. In **Settings → Original Xbox firmware**, import the 512-byte MCPX 1.0 boot ROM and a Complex/debug BIOS dumped from your own console. ArcShell creates its clean starter HDD when Xbox first launches.
2. Import an Xbox `.xiso` or Xbox-format `.iso` in Library. Raw Redump ISOs need conversion to XISO first.
3. Tap **Play**. Xbox opens in landscape with touch sticks, D-pad, face buttons, and shoulder/trigger controls. Use the in-game save system; xemu does not support ArcShell save states.

MuMu verification on Halo reached the first-level tutorial, rendered the 3D scene, and responded to touch input during a 3 minute 30 second play check. Xbox remains experimental; this verifies only Halo's opening segment on MuMu, not the full campaign, all Xbox games, or native ARM64 phone performance.

### Experimental Xbox frame generation

ArcShell includes a built-in Win-FG optical-flow midpoint path for the Original Xbox Vulkan renderer. Enable the global default in **Settings → Xbox frame generation**, or toggle it for one title in the Xbox pause menu. The renderer measures actual core cadence and presents midpoint plus real frames when the display has enough refresh budget. At 60/60 it presents one midpoint per core frame so it does not force the game down to 30 fps. The optional **Force 2× presents on low-refresh displays** switch deliberately bypasses that pacing rule; on a 60 Hz panel it may cap the game near 30 fps. Performance, Balanced, and Quality flow presets plus a motion scale are configurable in Settings; Performance skips extra global-motion and flow-cleanup passes to reduce GPU work.

The renderer checks Vulkan formats and swapchain image count before enabling interpolation. Unsupported configurations keep normal rendering and show the reason on screen. While interpolation is enabled, ArcShell requests the fastest supported display mode at the current resolution and restores the previous preference when disabled; Android or the device can decline the request. MuMu exposes only 60 Hz, so its preview cannot verify the 120 Hz path.

PS2 has a separate opt-in **Settings → PS2 frame interpolation** feature on its OpenGL ES path. It captures consecutive rendered frames and uses a motion-aware midpoint blend: stable pixels blend, while strongly changing pixels favor the newest frame to reduce trails. Measured source cadence controls whether it presents midpoint plus real frames; at 60/60 it presents one midpoint per core frame. Its optional force-2× switch can make the same 60 Hz tradeoff as Xbox. This remains a lightweight approximation and does not use Xbox's optical-flow engine. Both interpolation features are off by default. Unsupported GL/Vulkan configurations continue with normal rendering.

ArcShell 1.5.1 adds an opt-in forced-2× mode for low-refresh displays and a cheaper single-texture pass for the PS2 real frame after its midpoint. Forced 2× can still add input latency or cap a 60 Hz game's cadence near 30 fps. On MuMu, the updated PS2 preview rendered God of War II's opening combat scene for 3 minutes 27 seconds with forced 2× enabled; movement and attacks responded, and no crash appeared in the sampled checks. This verifies only that opening segment on MuMu, not full-game compatibility or a measured speed improvement. Signed ARM64 and x86_64 APKs are available below.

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

LibretroDroid's license is included as `LICENSE-LIBRETRODROID.txt`. ARMSX2's GPL and third-party resource notices are included under `app/src/main/assets/armsx2-resources/`. PCSX-ReARMed's GPL-2.0 license is included at `LICENSE-PCSX-REARMED.txt` and in the app assets; the corresponding source snapshot is `third_party/pcsx-rearmed/pcsx-rearmed-e18c574.tar.gz`, matching upstream commit [e18c574](https://github.com/libretro/pcsx_rearmed/tree/e18c574). `CORE-BINARIES.csv` records bundled core binary archives and checksums. Core projects have their own license and redistribution terms; review those terms before redistributing builds or core binaries.

Open the in-app **Guide** for usage help. The detailed development walkthrough remains in the local development folder and is not published because it contains personal device and file paths.


## Downloads

### ArcShell 1.5.4

This release updates Nintendo 3DS controls with a handheld-style A/B/X/Y layout, a separate Circle Pad and C-Stick, D-pad, L/R, and Start/Select. Citra selects its advertised 3DS controller type when available, and touch buttons release on interrupted presses. The release builds and signatures were verified. MuMu remained minimized during this release check, so the new mapping has not yet been verified in 3DS gameplay.

Install the APK that matches your Android device:

- [Android phones and tablets (ARM64)](https://github.com/Geeked-Vibecoder/ArcShell/releases/download/v1.5.4/ArcShell-1.5.4-arm64-v8a.apk)
- [MuMu and other x86_64 emulators](https://github.com/Geeked-Vibecoder/ArcShell/releases/download/v1.5.4/ArcShell-1.5.4-x86_64.apk)

[View the ArcShell 1.5.4 release notes](https://github.com/Geeked-Vibecoder/ArcShell/releases/tag/v1.5.4).

Both release APKs are signed with the established ArcShell update key. Android 11 or newer is required. Install the matching ABI APK to update an existing ArcShell release install in place.
