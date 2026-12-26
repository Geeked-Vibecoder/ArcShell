package dev.arcshell.standalone

import android.net.Uri
import android.app.ActivityManager
import android.os.Bundle
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.Button
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.text.font.FontWeight
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.flowWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.swordfish.libretrodroid.GLRetroView
import com.swordfish.libretrodroid.GLRetroViewData
import com.swordfish.libretrodroid.ShaderConfig
import com.swordfish.libretrodroid.Variable
import com.swordfish.libretrodroid.VirtualFile
import dev.arcshell.data.AppSettings
import dev.arcshell.runner.CoreRegistry
import dev.arcshell.runner.EmbeddedCore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FileOutputStream
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.hypot

class EmbeddedGameActivity : ComponentActivity() {
    private var descriptor: ParcelFileDescriptor? = null
    private var retroView: GLRetroView? = null
    private var normalPreferredDisplayModeId: Int? = null

    /** Prefer the fastest mode at the current resolution while PS2 interpolation is active. */
    private fun setInterpolationDisplayMode(enabled: Boolean): Float {
        val display = windowManager.defaultDisplay
        if (normalPreferredDisplayModeId == null) {
            normalPreferredDisplayModeId = window.attributes.preferredDisplayModeId
        }
        val normalModeId = normalPreferredDisplayModeId ?: 0
        val currentMode = display.mode
        val fastestCompatibleMode = display.supportedModes
            .asSequence()
            .filter { it.physicalWidth == currentMode.physicalWidth && it.physicalHeight == currentMode.physicalHeight }
            .maxByOrNull { it.refreshRate }
        val interpolationRefreshRate = if (enabled) fastestCompatibleMode?.refreshRate ?: currentMode.refreshRate else currentMode.refreshRate
        val requestedModeId = if (enabled && fastestCompatibleMode != null &&
            fastestCompatibleMode.refreshRate > currentMode.refreshRate + 0.5f) {
            fastestCompatibleMode.modeId
        } else {
            normalModeId
        }
        val attributes = window.attributes
        if (attributes.preferredDisplayModeId != requestedModeId) {
            attributes.preferredDisplayModeId = requestedModeId
            window.attributes = attributes
        }
        return interpolationRefreshRate
    }
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val platform = intent.getStringExtra(EXTRA_PLATFORM).orEmpty()
        val path = intent.getStringExtra(EXTRA_PATH).orEmpty()
        val arm64Device = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"
        val core = CoreRegistry.coreFor(platform, preferArm64Ps2 = arm64Device)
        if (core == null || path.isBlank()) { toastAndClose("No embedded core or game file for $platform"); return }
        if (platform.equals("PS2", ignoreCase = true)) {
            val graphics = getSystemService(ACTIVITY_SERVICE) as ActivityManager
            val requiredGles = if (core.libraryName.contains("armsx2")) 0x00030002 else 0x00030001
            if (graphics.deviceConfigurationInfo.reqGlEsVersion < requiredGles) {
                val requiredVersion = if (requiredGles >= 0x00030002) "3.2" else "3.1"
                toastAndClose("This PS2 core needs OpenGL ES $requiredVersion or newer.")
                return
            }
        }
        val stageLargeDiscFile = path.startsWith("content:") &&
            (platform.equals("PS2", ignoreCase = true) || platform.equals("Original Xbox", ignoreCase = true))
        val needsPreparation = stageLargeDiscFile || core.libraryName.contains("armsx2") || core.libraryName.contains("xemu")
        if (needsPreparation) {
            val preparingLabel = if (platform.equals("Original Xbox", ignoreCase = true)) "Preparing Xbox files…" else "Preparing PS2 game…"
            setContent { MaterialTheme { Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) { Text(preparingLabel, color = Color.White) } } }
            lifecycleScope.launch {
                val readyPath = if (stageLargeDiscFile) {
                    runCatching { withContext(Dispatchers.IO) { stageGameFile(Uri.parse(path), title) } }.getOrNull()?.absolutePath
                } else path
                if (readyPath.isNullOrBlank()) { toastAndClose("Could not prepare the disc image. Check free storage and file access."); return@launch }
                if (core.libraryName.contains("armsx2")) {
                    val resourcesReady = runCatching { withContext(Dispatchers.IO) { installArmsx2Resources() } }.isSuccess
                    if (!resourcesReady) { toastAndClose("Could not prepare the built-in ARMSX2 resources."); return@launch }
                }
                if (core.libraryName.contains("xemu")) {
                    val resourcesReady = runCatching { withContext(Dispatchers.IO) { installXboxResources() } }.isSuccess
                    if (!resourcesReady) { toastAndClose("Could not prepare the Xbox hard disk image."); return@launch }
                    toastAndClose("Original Xbox needs ArcShell's Vulkan display bridge, which is not wired into this build yet.")
                    return@launch
                }
                val settings = AppSettings(this@EmbeddedGameActivity)
                val ps2Interpolation = settings.ps2FrameInterpolationDefault().first()
                val forceDoublePresent = settings.ps2ForceDoublePresentDefault().first()
                startCore(title, platform, readyPath, core, ps2Interpolation, forceDoublePresent)
            }
        } else lifecycleScope.launch {
            val settings = AppSettings(this@EmbeddedGameActivity)
            val ps2Interpolation = settings.ps2FrameInterpolationDefault().first()
            val forceDoublePresent = settings.ps2ForceDoublePresentDefault().first()
            startCore(title, platform, path, core, ps2Interpolation, forceDoublePresent)
        }
    }

    private fun installArmsx2Resources() {
        val root = File(filesDir, "system/pcsx2/resources").apply { mkdirs() }
        val marker = File(root, ".arcshell-armsx2-resource-version")
        val resourceVersion = "20261223-28dba6071d"
        if (marker.isFile && marker.readText() == resourceVersion) return

        fun copyAsset(assetName: String, target: File) {
            target.parentFile?.mkdirs()
            val temporary = File(target.parentFile, target.name + ".partial")
            assets.open("armsx2-resources/$assetName").use { input ->
                FileOutputStream(temporary).use { output -> input.copyTo(output, 128 * 1024) }
            }
            if (!temporary.renameTo(target)) {
                temporary.copyTo(target, overwrite = true)
                temporary.delete()
            }
        }

        copyAsset("GameIndex.yaml", File(root, "GameIndex.yaml"))
        assets.list("armsx2-resources/fonts").orEmpty().forEach { font ->
            copyAsset("fonts/$font", File(root, "fonts/$font"))
        }
        marker.writeText(resourceVersion)
    }

    private fun installXboxResources() {
        val root = File(filesDir, "system/xemu").apply { mkdirs() }
        val target = File(root, "xbox_hdd.qcow2")
        if (target.isFile && target.length() == 1_638_400L) return

        val temporary = File(root, "xbox_hdd.qcow2.partial")
        assets.open("xbox-resources/xbox_hdd.qcow2").use { input ->
            FileOutputStream(temporary).use { output -> input.copyTo(output, 128 * 1024) }
        }
        check(temporary.length() == 1_638_400L) { "Xbox HDD image has an unexpected size" }
        if (!temporary.renameTo(target)) {
            temporary.copyTo(target, overwrite = true)
            temporary.delete()
        }
    }

    private fun stageGameFile(uri: Uri, title: String): File {
        val platformFolder = if (intent.getStringExtra(EXTRA_PLATFORM).equals("Original Xbox", ignoreCase = true)) "Original Xbox" else "PS2"
        val dir = File(getExternalFilesDir(null) ?: filesDir, "roms/$platformFolder").apply { mkdirs() }
        // A previous launch may already have staged the image even if its original SAF grant was
        // later revoked (or the source file was moved). Reuse that complete copy before querying
        // the source URI again.
        val titleName = title.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
        val existingByTitle = File(dir, titleName)
        if (existingByTitle.isFile && existingByTitle.length() > 0L) return existingByTitle
        val name = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        } ?: "$title.iso"
        val safeName = name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[^A-Za-z0-9._-]"), "_")
        val target = File(dir, safeName)
        if (target.exists() && target.length() > 0L) return target
        val partial = File(dir, "$safeName.partial")
        contentResolver.openInputStream(uri)?.use { input -> FileOutputStream(partial).use { output -> input.copyTo(output, 1024 * 1024) } }
            ?: error("Could not read selected ISO")
        if (!partial.renameTo(target)) { partial.copyTo(target, overwrite = true); partial.delete() }
        return target
    }

    private fun startCore(title: String, platform: String, path: String, core: EmbeddedCore, ps2Interpolation: Boolean, forceDoublePresent: Boolean) {
        val isPs2 = platform.equals("PS2", ignoreCase = true)
        // Request high refresh before creating GLRetroView so it samples the selected
        // mode for pacing. Displays without a faster compatible mode remain unchanged.
        val interpolationRefreshRate = setInterpolationDisplayMode(isPs2 && ps2Interpolation)
        val data = GLRetroViewData(this).apply {
            coreFilePath = core.libraryName
            if (platform.equals("PS2", ignoreCase = true)) openGLESVersion = 3
            systemDirectory = File(filesDir, "system").apply { mkdirs() }.absolutePath
            savesDirectory = File(filesDir, "saves").apply { mkdirs() }.absolutePath
            shader = if (platform.equals("PS2", ignoreCase = true)) ShaderConfig.Default else ShaderConfig.Sharp
            preferLowLatencyAudio = true
            rumbleEventsEnabled = true
            if (core.libraryName.contains("armsx2")) {
                variables = arrayOf(
                    Variable("armsx2_renderer", "OpenGL", "ARMSX2 graphics renderer"),
                    Variable("armsx2_upscale", "1x (native)", "ARMSX2 internal resolution")
                )
            } else if (core.libraryName.contains("pcee2")) {
                // ArcShell currently exposes a shared GLES context, but not libretro's
                // Vulkan context negotiation. The native bridge chooses OpenGL if this
                // core build exposes it, otherwise PCEE2's Software renderer.
                // Native resolution and MTVU keep the default aimed at playable speed.
                val multithreadedVu = if (Runtime.getRuntime().availableProcessors() >= 6) "ON" else "OFF"
                variables = arrayOf(
                    Variable("pcsx2_renderer", "__arcshell_auto_gles__", "PCSX2 graphics renderer"),
                    Variable("pcsx2_upscale_multiplier", "1x Native (640x480)", "PCSX2 internal resolution"),
                    Variable("pcsx2_mtvu", multithreadedVu, "Multi-threaded VU1")
                )
            } else if (core.libraryName.contains("pcsx2")) {
                // PCSX2 exposes two software renderers and rejects the generic "Software" value.
                // Keep the stable PCSX2 software renderer for x86 emulators.
                variables = arrayOf(Variable("pcsx2_renderer", "Software (SW)", "PCSX2 software renderer"))
            }
            if (path.startsWith("content:")) {
                val uri = Uri.parse(path)
                descriptor = contentResolver.openFileDescriptor(uri, "r")
                val opened = descriptor ?: error("Could not open game file")
                val filename = uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':') ?: "$title.bin"
                gameVirtualFiles = listOf(VirtualFile(filename, opened))
            } else {
                gameFilePath = if (path.startsWith("file:")) Uri.parse(path).path else path
            }
        }
        val view = GLRetroView(this, data)
        view.setFrameInterpolation(isPs2 && ps2Interpolation, interpolationRefreshRate, forceDoublePresent)
        retroView = view
        val stateFile = stateFileFor(title, platform, path, core.libraryName)
        // Several libretro cores (including PCSX2) leave port 0 disconnected until the
        // frontend selects a controller device. Use the core's advertised joypad type.
        lifecycle.addObserver(view)
        setContent {
            var pauseMenuVisible by remember { mutableStateOf(false) }
            var selectedSaveSlot by remember { mutableStateOf(1) }
            var savedSlots by remember { mutableStateOf(readSaveSlots(stateFile)) }
            var stateBusy by remember { mutableStateOf(false) }
            var stateMessage by remember { mutableStateOf("") }
            val scope = rememberCoroutineScope()

            fun openPauseMenu() {
                if (!pauseMenuVisible) {
                    pauseMenuVisible = true
                    view.pauseEmulation()
                }
            }
            fun resumeGame() {
                pauseMenuVisible = false
                view.resumeEmulation()
            }

            BackHandler {
                if (pauseMenuVisible) resumeGame() else openPauseMenu()
            }

            MaterialTheme {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
                    if (!pauseMenuVisible) TouchControls(view, Modifier.fillMaxSize())
                    Column(Modifier.align(Alignment.TopCenter).padding(top = 12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("$title · ${core.displayName}", color = Color.White.copy(alpha = 0.65f))
                        if (isPs2 && ps2Interpolation) {
                            val refresh = windowManager.defaultDisplay.refreshRate
                            Text(
                                if (forceDoublePresent) "PS2 GLES forced 2× · ${refresh.toInt()} Hz" else "PS2 GLES adaptive blend · ${refresh.toInt()} Hz",
                                color = Color.White.copy(alpha = 0.5f),
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                    if (!pauseMenuVisible) {
                        Button(onClick = ::openPauseMenu, modifier = Modifier.align(Alignment.TopEnd).padding(12.dp)) {
                            Text("Ⅱ  Pause")
                        }
                    } else {
                        PauseMenu(
                            title = title,
                            selectedSlot = selectedSaveSlot,
                            savedSlots = savedSlots,
                            busy = stateBusy,
                            message = stateMessage,
                            onSelectSlot = { selectedSaveSlot = it },
                            onResume = ::resumeGame,
                            onSave = {
                                scope.launch {
                                    stateBusy = true
                                    stateMessage = "Saving slot $selectedSaveSlot…"
                                    val result = runCatching {
                                        withContext(Dispatchers.IO) {
                                            val bytes = view.serializeState()
                                            check(bytes.isNotEmpty()) { "This core did not return a save state." }
                                            val slotFile = saveSlotFileFor(stateFile, selectedSaveSlot)
                                            slotFile.parentFile?.mkdirs()
                                            val temporary = File(slotFile.parentFile, slotFile.name + ".tmp")
                                            FileOutputStream(temporary).use { output ->
                                                output.write(bytes)
                                                output.fd.sync()
                                            }
                                            try {
                                                Files.move(temporary.toPath(), slotFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                                            } catch (_: Exception) {
                                                Files.move(temporary.toPath(), slotFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                                            }
                                            slotFile
                                        }
                                    }
                                    savedSlots = readSaveSlots(stateFile)
                                    val savedFile = result.getOrNull()
                                    stateMessage = if (savedFile != null) "Slot $selectedSaveSlot saved · ${savedFile.length() / 1024} KB" else result.exceptionOrNull()?.message ?: "Could not save state."
                                    stateBusy = false
                                }
                            },
                            onLoad = {
                                scope.launch {
                                    stateBusy = true
                                    stateMessage = "Loading slot $selectedSaveSlot…"
                                    val result = runCatching {
                                        withContext(Dispatchers.IO) {
                                            val slotFile = loadSlotFileFor(stateFile, selectedSaveSlot)
                                            check(slotFile.isFile && slotFile.length() > 0L) { "Slot $selectedSaveSlot is empty." }
                                            view.unserializeState(slotFile.readBytes())
                                        }
                                    }
                                    stateMessage = when {
                                        result.isFailure -> result.exceptionOrNull()?.message ?: "Could not load state."
                                        result.getOrNull() == true -> "Slot $selectedSaveSlot loaded · game remains paused"
                                        else -> "The core rejected this save state."
                                    }
                                    stateBusy = false
                                }
                            },
                            onExit = { finish() }
                        )
                    }
                }
            }
        }
        lifecycleScope.launch {
            if (platform.equals("PS2", ignoreCase = true) || core.libraryName.contains("pcee2")) {
                // Connect the pad only after loadGame and retro_init have completed.
                view.getGLRetroEvents().first { it == GLRetroView.GLRetroEvents.SurfaceCreated }
                val controllerType = runCatching {
                    view.getControllers().firstOrNull()?.firstOrNull {
                        it.description?.contains("DualShock 2", ignoreCase = true) == true
                    }?.id
                }.getOrNull() ?: 1 // RETRO_DEVICE_JOYPAD is the libretro fallback.
                view.setControllerType(0, controllerType)
            }
            view.getGLRetroErrors().flowWithLifecycle(lifecycle, Lifecycle.State.STARTED).collect { code ->
                val message = when (code) {
                    GLRetroView.ERROR_LOAD_LIBRARY -> "The embedded core could not load on this device."
                    GLRetroView.ERROR_LOAD_GAME -> "This core could not open the selected file. Check the platform, format, and required BIOS."
                    GLRetroView.ERROR_GL_NOT_COMPATIBLE -> "This core needs a graphics feature this device does not support."
                    else -> "The embedded game core reported error $code."
                }
                Toast.makeText(this@EmbeddedGameActivity, message, Toast.LENGTH_LONG).show()
            }
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        retroView?.sendKeyEvent(event.action, keyCode)
        return if (keyCode == KeyEvent.KEYCODE_BACK) super.onKeyDown(keyCode, event) else true
    }
    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        retroView?.sendKeyEvent(event.action, keyCode)
        return if (keyCode == KeyEvent.KEYCODE_BACK) super.onKeyUp(keyCode, event) else true
    }
    override fun onGenericMotionEvent(event: MotionEvent): Boolean {
        retroView?.sendMotionEvent(GLRetroView.MOTION_SOURCE_DPAD, event.getAxisValue(MotionEvent.AXIS_HAT_X), event.getAxisValue(MotionEvent.AXIS_HAT_Y), 0)
        retroView?.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_LEFT, event.getAxisValue(MotionEvent.AXIS_X), event.getAxisValue(MotionEvent.AXIS_Y), 0)
        retroView?.sendMotionEvent(GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, event.getAxisValue(MotionEvent.AXIS_Z), event.getAxisValue(MotionEvent.AXIS_RZ), 0)
        return super.onGenericMotionEvent(event)
    }
    override fun onDestroy() {
        // GLRetroView owns native teardown through the Activity lifecycle. Calling its
        // destroy method here as well could unload a core twice during exit.
        setInterpolationDisplayMode(false)
        super.onDestroy()
        retroView = null
        descriptor?.close(); descriptor = null
    }
    private fun toastAndClose(message: String) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); finish() }

    private fun stateFileFor(title: String, platform: String, path: String, core: String): File {
        val safeTitle = title.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifBlank { "game" }
        val identity = "$platform|$path|$core"
        val suffix = Integer.toUnsignedString(identity.hashCode(), 16)
        return File(File(filesDir, "save-states"), "$safeTitle-$suffix.state")
    }

    private fun saveSlotFileFor(base: File, slot: Int): File = File(base.parentFile, "${base.nameWithoutExtension}-slot-$slot.state")

    private fun loadSlotFileFor(base: File, slot: Int): File {
        val file = saveSlotFileFor(base, slot)
        // Keep older single-state saves available as slot 1 after upgrading.
        return if (slot == 1 && !file.isFile && base.isFile) base else file
    }

    private fun readSaveSlots(base: File): Map<Int, Long> = (1..5).mapNotNull { slot ->
        loadSlotFileFor(base, slot).takeIf { it.isFile && it.length() > 0L }?.let { slot to it.length() }
    }.toMap()

    companion object {
        const val EXTRA_TITLE = "game_title"
        const val EXTRA_PLATFORM = "game_platform"
        const val EXTRA_PATH = "game_path"
    }
}

@Composable
private fun PauseMenu(
    title: String,
    selectedSlot: Int,
    savedSlots: Map<Int, Long>,
    busy: Boolean,
    message: String,
    onSelectSlot: (Int) -> Unit,
    onResume: () -> Unit,
    onSave: () -> Unit,
    onLoad: () -> Unit,
    onExit: () -> Unit
) {
    Box(Modifier.fillMaxSize().background(Color(0xB8000000)), contentAlignment = Alignment.Center) {
        Surface(
            color = Color(0xFF141821),
            shape = RoundedCornerShape(24.dp),
            border = BorderStroke(1.dp, Color(0xFF303849)),
            modifier = Modifier.fillMaxWidth(0.86f).widthIn(max = 460.dp)
        ) {
            Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("ARCSHELL  ·  PAUSED", color = Color(0xFF9B8CFF), style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold)
                Text(title, color = Color.White, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(2.dp))
                Button(onClick = onResume, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Resume game") }
                Text("SAVE SLOTS", color = Color(0xFF9B8CFF), style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    (1..5).forEach { slot ->
                        val size = savedSlots[slot]
                        OutlinedButton(
                            onClick = { onSelectSlot(slot) },
                            enabled = !busy,
                            modifier = Modifier.weight(1f),
                            contentPadding = PaddingValues(horizontal = 2.dp, vertical = 8.dp),
                            border = BorderStroke(1.dp, if (selectedSlot == slot) Color(0xFF9B8CFF) else Color(0xFF303849))
                        ) {
                            Text(if (size == null) "$slot\nEmpty" else "$slot\n${size / (1024 * 1024)} MB", style = MaterialTheme.typography.labelSmall)
                        }
                    }
                }
                OutlinedButton(onClick = onSave, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Save to slot $selectedSlot") }
                OutlinedButton(onClick = onLoad, enabled = savedSlots.containsKey(selectedSlot) && !busy, modifier = Modifier.fillMaxWidth()) { Text("Load slot $selectedSlot") }
                if (message.isNotBlank()) Text(message, color = Color(0xFFB9C0D0), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = onExit, enabled = !busy, modifier = Modifier.align(Alignment.End)) { Text("Exit to library") }
            }
        }
    }
}

@Composable private fun TouchControls(view: GLRetroView, modifier: Modifier) {
    BoxWithConstraints(modifier) {
        val compact = maxWidth < 600.dp
        val stickSize = if (compact) (maxWidth * 0.24f).coerceIn(80.dp, 108.dp) else 116.dp
        val buttonSize = if (compact) 40 else 48
        Row(Modifier.align(Alignment.TopStart).padding(start = 18.dp, top = 28.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PadKey("L2", KeyEvent.KEYCODE_BUTTON_L2, view, if (compact) 38 else 42); PadKey("L1", KeyEvent.KEYCODE_BUTTON_L1, view, if (compact) 38 else 42)
        }
        Row(Modifier.align(Alignment.TopEnd).padding(end = if (compact) 106.dp else 130.dp, top = 28.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PadKey("R1", KeyEvent.KEYCODE_BUTTON_R1, view, if (compact) 38 else 42); PadKey("R2", KeyEvent.KEYCODE_BUTTON_R2, view, if (compact) 38 else 42)
        }
        if (compact) {
            DirectionPad(view, buttonSize, Modifier.align(Alignment.BottomStart).padding(start = 16.dp, bottom = stickSize + 42.dp))
            FaceButtons(view, buttonSize, Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = stickSize + 42.dp))
            AnalogStick(view, GLRetroView.MOTION_SOURCE_ANALOG_LEFT, "L", stickSize, Modifier.align(Alignment.BottomStart).padding(start = 18.dp, bottom = 10.dp))
            AnalogStick(view, GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, "R", stickSize, Modifier.align(Alignment.BottomEnd).padding(end = 18.dp, bottom = 10.dp))
            Row(Modifier.align(Alignment.BottomCenter).padding(bottom = stickSize + 20.dp), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                PadKey("SELECT", KeyEvent.KEYCODE_BUTTON_SELECT, view, 38)
                PadKey("L3", KeyEvent.KEYCODE_BUTTON_THUMBL, view, 30)
                PadKey("START", KeyEvent.KEYCODE_BUTTON_START, view, 38)
                PadKey("R3", KeyEvent.KEYCODE_BUTTON_THUMBR, view, 30)
            }
        } else {
            DirectionPad(view, buttonSize, Modifier.align(Alignment.BottomStart).padding(start = 20.dp, bottom = 24.dp))
            FaceButtons(view, buttonSize, Modifier.align(Alignment.BottomEnd).padding(end = 22.dp, bottom = 30.dp))
            AnalogStick(view, GLRetroView.MOTION_SOURCE_ANALOG_LEFT, "L", stickSize, Modifier.align(Alignment.BottomStart).padding(start = maxWidth * 0.25f, bottom = 12.dp))
            AnalogStick(view, GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, "R", stickSize, Modifier.align(Alignment.BottomEnd).padding(end = maxWidth * 0.25f, bottom = 12.dp))
            Row(Modifier.align(Alignment.BottomCenter).padding(bottom = stickSize + 18.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                PadKey("SELECT", KeyEvent.KEYCODE_BUTTON_SELECT, view, 46); PadKey("L3", KeyEvent.KEYCODE_BUTTON_THUMBL, view, 42)
                PadKey("START", KeyEvent.KEYCODE_BUTTON_START, view, 46); PadKey("R3", KeyEvent.KEYCODE_BUTTON_THUMBR, view, 42)
            }
        }
    }
}

@Composable private fun DirectionPad(view: GLRetroView, size: Int, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        PadKey("▲", KeyEvent.KEYCODE_DPAD_UP, view, size)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            PadKey("◀", KeyEvent.KEYCODE_DPAD_LEFT, view, size); Spacer(Modifier.size(size.dp)); PadKey("▶", KeyEvent.KEYCODE_DPAD_RIGHT, view, size)
        }
        PadKey("▼", KeyEvent.KEYCODE_DPAD_DOWN, view, size)
    }
}

@Composable private fun FaceButtons(view: GLRetroView, size: Int, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
        // Match Android's hardware-gamepad translation used by the bundled PS2 core.
        PadKey("△", KeyEvent.KEYCODE_BUTTON_Y, view, size)
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
            PadKey("□", KeyEvent.KEYCODE_BUTTON_X, view, size); Spacer(Modifier.size(size.dp)); PadKey("○", KeyEvent.KEYCODE_BUTTON_B, view, size)
        }
        PadKey("✕", KeyEvent.KEYCODE_BUTTON_A, view, size)
    }
}

@Composable private fun AnalogStick(view: GLRetroView, motionSource: Int, label: String, diameter: Dp = 128.dp, modifier: Modifier = Modifier) {
    var knobX by remember(view) { mutableStateOf(0f) }
    var knobY by remember(view) { mutableStateOf(0f) }
    Box(modifier.size(diameter).pointerInput(view, motionSource) {
        awaitEachGesture {
            val down = awaitFirstDown(requireUnconsumed = false)
            val center = Offset(size.width / 2f, size.height / 2f)
            val travel = minOf(size.width, size.height) * 0.30f
            val heldDirections = mutableSetOf<Int>()

            fun update(position: Offset) {
                val dx = position.x - center.x
                val dy = position.y - center.y
                val distance = hypot(dx, dy).coerceAtLeast(1f)
                val scale = minOf(1f, travel / distance)
                val x = (dx * scale / travel).coerceIn(-1f, 1f)
                val y = (dy * scale / travel).coerceIn(-1f, 1f)
                knobX = x
                knobY = y
                view.sendMotionEvent(motionSource, x, y)
                if (motionSource == GLRetroView.MOTION_SOURCE_ANALOG_LEFT) {
                    val nextDirections = buildSet {
                        if (x < -0.48f) add(KeyEvent.KEYCODE_DPAD_LEFT)
                        if (x > 0.48f) add(KeyEvent.KEYCODE_DPAD_RIGHT)
                        if (y < -0.48f) add(KeyEvent.KEYCODE_DPAD_UP)
                        if (y > 0.48f) add(KeyEvent.KEYCODE_DPAD_DOWN)
                    }
                    (heldDirections - nextDirections).forEach { view.sendKeyEvent(KeyEvent.ACTION_UP, it) }
                    (nextDirections - heldDirections).forEach { view.sendKeyEvent(KeyEvent.ACTION_DOWN, it) }
                    heldDirections.clear()
                    heldDirections.addAll(nextDirections)
                }
            }

            fun release() {
                view.sendMotionEvent(motionSource, 0f, 0f)
                heldDirections.forEach { view.sendKeyEvent(KeyEvent.ACTION_UP, it) }
                heldDirections.clear()
                knobX = 0f
                knobY = 0f
            }

            update(down.position)
            try {
                drag(down.id) { change ->
                    update(change.position)
                    change.consume()
                }
            } finally {
                release()
            }
        }
    }) {
        Canvas(Modifier.fillMaxSize()) {
            val center = Offset(size.width / 2f, size.height / 2f)
            val outerRadius = size.minDimension * 0.46f
            val travel = size.minDimension * 0.30f
            drawCircle(Color(0x66263044), outerRadius, center)
            drawCircle(Color(0xAA9B8CFF), outerRadius, center, style = Stroke(size.minDimension * 0.035f))
            drawCircle(Color(0xCC9B8CFF), size.minDimension * 0.20f, Offset(center.x + knobX * travel, center.y + knobY * travel))
            drawCircle(Color(0x99FFFFFF), size.minDimension * 0.20f, Offset(center.x + knobX * travel, center.y + knobY * travel), style = Stroke(size.minDimension * 0.018f))
        }
        Text(label, color = Color.White.copy(alpha = 0.7f), style = MaterialTheme.typography.labelSmall, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 7.dp))
    }
}

@Composable private fun PadKey(label: String, keyCode: Int, view: GLRetroView, size: Int = 48) {
    Surface(color = Color(0xBB263044), contentColor = Color.White, shape = CircleShape, modifier = Modifier.size(size.dp).pointerInput(view, keyCode) {
        detectTapGestures(onPress = {
            view.sendKeyEvent(KeyEvent.ACTION_DOWN, keyCode)
            tryAwaitRelease()
            view.sendKeyEvent(KeyEvent.ACTION_UP, keyCode)
        })
    }) { Box(contentAlignment = Alignment.Center) { Text(label, style = MaterialTheme.typography.labelSmall) } }
}

