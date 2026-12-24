package dev.arcshell.runner

data class EmbeddedCore(val displayName: String, val libraryName: String, val platforms: Set<String>)

object CoreRegistry {
    val platformChoices = listOf("NES", "SNES", "Game Boy", "Game Boy Color", "Game Boy Advance", "Genesis", "PS1", "Nintendo DS", "Nintendo 64", "Dreamcast", "PSP", "GameCube", "Wii", "Nintendo 3DS", "PS2", "PS Vita", "PS3", "Nintendo Switch", "Original Xbox", "Windows PC", "Other")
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
        EmbeddedCore("PCEE2 Core (experimental)", "libpcee2_libretro_android.so", setOf("ps2-pcee2")),
        EmbeddedCore("Play! Core (experimental)", "libplay_libretro_android.so", setOf("ps2-play")),
        EmbeddedCore("Vita3K Core", "libvita3k_libretro_android.so", setOf("ps vita", "playstation vita", "vita"))
    )
    fun coreFor(platform: String): EmbeddedCore? {
        val normalized = platform.trim().lowercase()
        return cores.firstOrNull { normalized in it.platforms }
    }
    fun all(): List<EmbeddedCore> = cores

    fun detectPlatform(fileName: String): String? = when (fileName.substringAfterLast('.', "").lowercase()) {
        "nes" -> "NES"
        "sfc", "smc" -> "SNES"
        "gb" -> "Game Boy"
        "gbc" -> "Game Boy Color"
        "gba" -> "Game Boy Advance"
        "md", "gen", "smd" -> "Genesis"
        "cue", "chd", "pbp" -> "PS1"
        "nds" -> "Nintendo DS"
        "n64", "z64", "v64" -> "Nintendo 64"
        "gdi", "cdi" -> "Dreamcast"
        "iso", "cso" -> null
        "3ds", "cci", "cia" -> "Nintendo 3DS"
        "xci", "nsp" -> "Nintendo Switch"
        "exe", "msi" -> "Windows PC"
        else -> null
    }
}
