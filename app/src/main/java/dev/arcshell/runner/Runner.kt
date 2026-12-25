package dev.arcshell.runner

import android.content.Context
import android.content.Intent
import dev.arcshell.data.GameEntity
import dev.arcshell.standalone.EmbeddedGameActivity
import dev.arcshell.standalone.OriginalXboxGameActivity
import java.io.File

const val EMBEDDED = "EMBEDDED_CORE"
const val TRANSLATION = "TRANSLATION_LAYER"
const val NATIVE_APK = "NATIVE_ANDROID_APK"

data class LaunchConfiguration(
    val environment: Map<String, String> = emptyMap(), val renderer: String = "AUTO",
    val resolutionScale: Float = 1f, val driver: String = "SYSTEM",
    val controllerProfile: String = "DEFAULT", val experimental: Boolean = false
)
interface GameRunner { fun canRun(game: GameEntity): Boolean; fun launch(context: Context, game: GameEntity): RunnerResult }
sealed class RunnerResult {
    data object Launched : RunnerResult()
    data class Failed(val message: String) : RunnerResult()
}

class EmbeddedCoreRunner : GameRunner {
    override fun canRun(game: GameEntity) =
        (game.runnerType != TRANSLATION || game.platform.equals("Original Xbox", true)) && CoreRegistry.coreFor(game.platform) != null
    override fun launch(context: Context, game: GameEntity): RunnerResult {
        val core = CoreRegistry.coreFor(game.platform) ?: return RunnerResult.Failed("ArcShell has no embedded core for ${game.platform} yet.")
        val path = game.localPath
        if (path.isBlank()) return RunnerResult.Failed("Import or download a game file first.")
        if (!path.startsWith("content:") && !path.startsWith("file:") && !File(path).isFile) return RunnerResult.Failed("Game file was not found. Re-import it from storage.")
        val coreFile = File(context.applicationInfo.nativeLibraryDir, core.libraryName)
        if (!coreFile.isFile) return RunnerResult.Failed("The bundled ${core.displayName} core is missing for this device architecture.")
        return try {
            val intent = if (core.libraryName.contains("xemu")) {
                Intent(context, OriginalXboxGameActivity::class.java)
                    .putExtra(OriginalXboxGameActivity.EXTRA_TITLE, game.title)
                    .putExtra(OriginalXboxGameActivity.EXTRA_PATH, path)
                    .putExtra(OriginalXboxGameActivity.EXTRA_GAME_ID, game.id)
            } else {
                Intent(context, EmbeddedGameActivity::class.java)
                    .putExtra(EmbeddedGameActivity.EXTRA_TITLE, game.title)
                    .putExtra(EmbeddedGameActivity.EXTRA_PLATFORM, game.platform)
                    .putExtra(EmbeddedGameActivity.EXTRA_PATH, path)
            }
            context.startActivity(intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            RunnerResult.Launched
        } catch (e: Exception) { RunnerResult.Failed(e.message ?: "Could not start the embedded game core") }
    }
}

class TranslationLayerRunner : GameRunner {
    fun configuration(game: GameEntity) = LaunchConfiguration(
        renderer = "Vulkan", driver = "Turnip when available",
        experimental = game.platform.equals("PS3", true) || game.platform.equals("Windows PC", true)
    )
    override fun canRun(game: GameEntity) = (game.runnerType == TRANSLATION && !game.platform.equals("Original Xbox", true)) ||
        game.platform.equals("PS3", true) || game.platform.equals("Windows PC", true) ||
        game.platform.equals("Nintendo Switch", true)
    override fun launch(context: Context, game: GameEntity) = RunnerResult.Failed(
        "${game.platform} is included in ArcShell's standalone translation-layer configuration, but its Android runtime is not integrated yet."
    )
}

class RunnerRegistry {
    private val translation = TranslationLayerRunner()
    private val embedded = EmbeddedCoreRunner()
    fun launch(context: Context, game: GameEntity): RunnerResult = when {
        translation.canRun(game) -> translation.launch(context, game)
        embedded.canRun(game) -> embedded.launch(context, game)
        else -> RunnerResult.Failed("No embedded runtime is bundled for ${game.platform}.")
    }
}
