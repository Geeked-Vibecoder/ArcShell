package dev.arcshell.runner

import android.os.Build

data class EmbeddedCore(val displayName: String, val libraryName: String, val platforms: Set<String>)

object CoreRegistry {
    val platformChoices = listOf("NES", "SNES", "Game Boy", "Game Boy Color", "Game Boy Advance", "Genesis", "PS1", "Nintendo DS", "Nintendo 64", "Dreamcast", "PSP", "GameCube", "Wii", "Nintendo 3DS", "PS2", "PS Vita", "PS3", "Nintendo Switch", "Original Xbox", "Windows PC", "Other")
    private val gameExtensions = setOf(
        "nes", "unf", "unif", "sfc", "smc", "gb", "gbc", "gba", "md", "gen", "smd",
        "cue", "ccd", "toc", "cbn", "mdf", "chd", "pbp", "m3u", "bin", "img", "iso", "cso", "zso", "gdi", "cdi", "nds",
        "n64", "z64", "v64", "3ds", "cci", "3dsx", "cxi", "app", "axf", "xci", "nsp", "wbfs", "wud", "wad",
        "rvz", "gcz", "elf", "pkg", "vpk", "xiso", "exe", "msi"
    )
    private val pathHints = listOf(
        "PS2" to Regex("(?:^|[^a-z0-9])(?:ps2|playstation[ _-]*2)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE),
        "PS3" to Regex("(?:^|[^a-z0-9])(?:ps3|playstation[ _-]*3)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE),
        "PS Vita" to Regex("(?:^|[^a-z0-9])(?:ps vita|vita|playstation[ _-]*vita)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE),
        "PSP" to Regex("(?:^|[^a-z0-9])(?:psp|playstation[ _-]*portable)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE),
        // Keep the unnumbered PlayStation folder hint as PS1. The more specific
        // PS2/PS3/Vita/PSP patterns appear earlier and take precedence.
        "PS1" to Regex("(?:^|[^a-z0-9])(?:ps1|psx|playstation(?:[ _-]*(?:1|one))?)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE),
        "GameCube" to Regex("(?:^|[^a-z0-9])(?:game[ _-]*cube|gamecube|gc)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE),
        "Wii" to Regex("(?:^|[^a-z0-9])(?:wii)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE),
        "Nintendo 3DS" to Regex("(?:^|[^a-z0-9])(?:3ds|nintendo[ _-]*3ds)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE),
        "Nintendo Switch" to Regex("(?:^|[^a-z0-9])(?:switch|nintendo[ _-]*switch)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE),
        "Dreamcast" to Regex("(?:^|[^a-z0-9])(?:dreamcast|sega[ _-]*dc)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE),
        "Nintendo 64" to Regex("(?:^|[^a-z0-9])(?:n64|nintendo[ _-]*64)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE),
        "Nintendo DS" to Regex("(?:^|[^a-z0-9])(?:nds|nintendo[ _-]*ds)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE),
        "SNES" to Regex("(?:^|[^a-z0-9])(?:snes|super[ _-]*nintendo|super[ _-]*famicom)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE),
        "NES" to Regex("(?:^|[^a-z0-9])(?:nes|famicom)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE),
        "Genesis" to Regex("(?:^|[^a-z0-9])(?:genesis|mega[ _-]*drive)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE)
    )
    private val xboxPathHint = Regex("(?:^|[^a-z0-9])(?:original[ _-]*xbox|xbox(?:[ _-]*classic)?)(?:$|[^a-z0-9])", RegexOption.IGNORE_CASE)
    private val cores = listOf(
        EmbeddedCore("QuickNES", "libquicknes_libretro_android.so", setOf("nes", "nintendo entertainment system")),
        EmbeddedCore("Snes9x", "libsnes9x_libretro_android.so", setOf("snes", "super nintendo", "super nintendo entertainment system")),
        EmbeddedCore("Gambatte", "libgambatte_libretro_android.so", setOf("game boy", "game boy color", "gb", "gbc")),
        EmbeddedCore("mGBA", "libmgba_libretro_android.so", setOf("game boy advance", "gba")),
        EmbeddedCore("Genesis Plus GX", "libgenesis_plus_gx_libretro_android.so", setOf("sega genesis", "genesis", "mega drive")),
        EmbeddedCore("PCSX-ReARMed", "libpcsx_rearmed_libretro_android.so", setOf("ps1", "playstation 1", "playstation")),
        EmbeddedCore("melonDS", "libmelonds_libretro_android.so", setOf("nintendo ds", "nds")),
        EmbeddedCore("Mupen64Plus Next", "libmupen64plus_next_gles3_libretro_android.so", setOf("nintendo 64", "n64")),
        EmbeddedCore("Flycast", "libflycast_libretro_android.so", setOf("dreamcast", "sega dreamcast")),
        EmbeddedCore("PPSSPP Core", "libppsspp_libretro_android.so", setOf("psp", "playstation portable")),
        EmbeddedCore("Dolphin Core", "libdolphin_libretro_android.so", setOf("gamecube", "nintendo gamecube", "wii", "nintendo wii")),
        EmbeddedCore("Citra Core", "libcitra_libretro_android.so", setOf("nintendo 3ds", "3ds")),
        EmbeddedCore("PCSX2 Core", "libpcsx2_libretro_android.so", setOf("ps2", "playstation 2")),
        EmbeddedCore("ARMSX2 Core (ARM64)", "libarmsx2_libretro_android.so", setOf("ps2-armsx2")),
        EmbeddedCore("PCEE2 Core (experimental)", "libpcee2_libretro_android.so", setOf("ps2-pcee2")),
        EmbeddedCore("Play! Core (experimental)", "libplay_libretro_android.so", setOf("ps2-play")),
        EmbeddedCore("Vita3K Core", "libvita3k_libretro_android.so", setOf("ps vita", "playstation vita", "vita")),
        EmbeddedCore("xemu · Original Xbox (experimental)", "libxemu_libretro_android.so", setOf("original xbox", "xbox", "xbox classic"))
    )
    fun coreFor(platform: String, preferArm64Ps2: Boolean = false): EmbeddedCore? {
        val normalized = platform.trim().lowercase()
        if (normalized == "ps2" && preferArm64Ps2) {
            // ARMSX2 has native ARM64 recompilers and an OpenGL ES 3.2 renderer that
            // can use ArcShell's shared GLES context. The PCEE2 Vulkan path needs a
            // context-negotiation interface ArcShell does not expose yet.
            cores.firstOrNull { it.libraryName.contains("armsx2") }?.let { return it }
        }
        val selected = cores.firstOrNull { normalized in it.platforms } ?: return null
        // PCSX-ReARMed is bundled for ARM64 and x86_64. Returning it on 32-bit
        // devices made the launcher report PS1 as runnable before native loading failed.
        if (selected.libraryName == "libpcsx_rearmed_libretro_android.so" &&
            Build.SUPPORTED_ABIS.none { it == "arm64-v8a" || it == "x86_64" }) return null
        return selected
    }
    fun all(): List<EmbeddedCore> = cores

    fun detectPlatform(fileName: String, pathHint: String = ""): String? {
        val extension = fileName.substringAfterLast('.', "").lowercase()
        val hint = if (pathHint.isBlank()) fileName else "$pathHint/$fileName"
        val hintedPlatform = pathHints.firstOrNull { (_, pattern) -> pattern.containsMatchIn(hint) }?.first
        val byExtension = when (extension) {
            "nes", "unf", "unif" -> "NES"
            "sfc", "smc" -> "SNES"
            "gb" -> "Game Boy"
            "gbc" -> "Game Boy Color"
            "gba" -> "Game Boy Advance"
            "md", "gen", "smd" -> "Genesis"
            // CUE descriptors are common for PS1, but also appear with other
            // disc systems. Only auto-route when a filename/folder hint identifies
            // the console; otherwise the library asks the user to assign it.
            "cue" -> hintedPlatform
            // These formats are used by PS1 disc dumps, but can also describe
            // discs for other systems. Require a folder/name hint when ambiguous.
            "ccd", "toc", "cbn", "mdf" -> hintedPlatform
            // CHD and PBP can be used by more than one Sony console. Prefer an
            // explicit folder/name hint where available; an unhinted PBP remains
            // ambiguous so PSP EBOOT files are not silently routed to PS1.
            "chd" -> hintedPlatform
            "pbp", "m3u" -> hintedPlatform
            "nds" -> "Nintendo DS"
            "n64", "z64", "v64" -> "Nintendo 64"
            "gdi", "cdi" -> "Dreamcast"
            "3ds", "cci", "3dsx", "cxi", "app", "axf" -> "Nintendo 3DS"
            "xci", "nsp" -> "Nintendo Switch"
            "wbfs", "wud", "wad" -> "Wii"
            "exe" -> if (hintedPlatform == "PS1") "PS1" else "Windows PC"
            "msi" -> "Windows PC"
            else -> null
        }
        if (byExtension != null) return byExtension

        // Disc formats such as ISO and BIN are shared by several consoles. Use both the
        // filename and its parent-folder trail so a tree like ROMs/PS2/Game.iso is automatic.
        if ((extension == "iso" || extension == "xiso") && xboxPathHint.containsMatchIn(hint)) return "Original Xbox"
        return hintedPlatform
    }

    fun isPotentialGameFile(fileName: String): Boolean = fileName.substringAfterLast('.', "").lowercase() in gameExtensions
}
