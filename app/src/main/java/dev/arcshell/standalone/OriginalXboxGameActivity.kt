package dev.arcshell.standalone

import android.content.Context
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import dev.arcshell.runner.CoreRegistry
import dev.arcshell.data.AppSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import java.io.File
import java.io.FileOutputStream
import java.security.MessageDigest

class OriginalXboxGameActivity : ComponentActivity() {
    private var xboxView: XboxVulkanSurfaceView? = null
    private var normalPreferredDisplayModeId: Int? = null

    private fun fastestSupportedRefreshRate(): Float {
        val display = windowManager.defaultDisplay
        val currentMode = display.mode
        return display.supportedModes
            .asSequence()
            .filter { it.physicalWidth == currentMode.physicalWidth && it.physicalHeight == currentMode.physicalHeight }
            .maxOfOrNull { it.refreshRate } ?: currentMode.refreshRate
    }

    /** Prefer the fastest mode at the display's current resolution while Xbox FG is active. */
    private fun setFrameGenerationDisplayMode(enabled: Boolean) {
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
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val sourcePath = intent.getStringExtra(EXTRA_PATH).orEmpty()
        val gameId = intent.getStringExtra(EXTRA_GAME_ID).orEmpty()
        if (sourcePath.isBlank()) { finishWithMessage("Choose an Xbox XISO image first."); return }
        setContent { LoadingScreen("Preparing Xbox game…") }
        lifecycleScope.launch {
            val setup = runCatching {
                withContext(Dispatchers.IO) {
                    ensureXboxSystemFiles()
                    stageGameFile(sourcePath, title)
                }
            }
            val gameFile = setup.getOrNull()
            if (gameFile == null) {
                finishWithMessage(setup.exceptionOrNull()?.message ?: "Could not prepare the Xbox game image.")
                return@launch
            }
            val settings = AppSettings(this@OriginalXboxGameActivity)
            val defaultFrameGeneration = settings.xboxFrameGenerationDefault().first()
            val frameGeneration = if (gameId.isBlank()) defaultFrameGeneration
                else settings.xboxFrameGenerationForGame(gameId).first() ?: defaultFrameGeneration
            val frameGenerationPreset = settings.xboxFrameGenerationPreset().first()
            val frameGenerationFlowScale = settings.xboxFrameGenerationFlowScale().first()
            val forceDoublePresent = settings.xboxForceDoublePresentDefault().first()
            showGame(title, gameFile, gameId, frameGeneration, forceDoublePresent, frameGenerationPreset, frameGenerationFlowScale)
        }
    }

    private fun showGame(title: String, gameFile: File, gameId: String, initialFrameGeneration: Boolean, initialForceDoublePresent: Boolean, frameGenerationPreset: Int, frameGenerationFlowScale: Float) {
        // Request the faster mode before the SurfaceView is created, so nativeCreate
        // sees the selected refresh rate when adaptive 2x pacing is initialized.
        setFrameGenerationDisplayMode(initialFrameGeneration)
        // Keep the engine's pacing ceiling aware of the fastest mode even when FG
        // starts off; a later pause-menu toggle can then request that mode in-place.
        val frameGenerationRefreshRate = fastestSupportedRefreshRate()
        val coreFile = File(applicationInfo.nativeLibraryDir, "libxemu_libretro_android.so")
        val systemDirectory = File(filesDir, "system").absolutePath
        setContent {
            var pauseMenu by remember { mutableStateOf(false) }
            var nativeStatus by remember { mutableStateOf("Starting xemu…") }
            var frameGeneration by remember { mutableStateOf(initialFrameGeneration) }
            var forceDoublePresent by remember { mutableStateOf(initialForceDoublePresent) }
            val context = LocalContext.current
            val settings = remember { AppSettings(context) }
            val view = remember { XboxVulkanSurfaceView(context, coreFile.absolutePath, systemDirectory, gameFile.absolutePath,
                frameGeneration, forceDoublePresent, frameGenerationPreset, frameGenerationFlowScale, frameGenerationRefreshRate) }
            SideEffect { xboxView = view }
            LaunchedEffect(view) {
                while (true) {
                    nativeStatus = view.status()
                    delay(700)
                }
            }
            fun pause() { pauseMenu = true; view.setPaused(true) }
            fun resume() { pauseMenu = false; view.setPaused(false) }
            fun toggleFrameGeneration() {
                frameGeneration = !frameGeneration
                setFrameGenerationDisplayMode(frameGeneration)
                view.setFrameGeneration(frameGeneration, forceDoublePresent)
                if (gameId.isNotBlank()) lifecycleScope.launch { settings.setXboxFrameGenerationForGame(gameId, frameGeneration) }
            }
            fun toggleForceDoublePresent() {
                forceDoublePresent = !forceDoublePresent
                view.setFrameGeneration(frameGeneration, forceDoublePresent)
                lifecycleScope.launch { settings.setXboxForceDoublePresentDefault(forceDoublePresent) }
            }
            BackHandler { if (pauseMenu) resume() else pause() }

            MaterialTheme {
                Box(Modifier.fillMaxSize().background(Color.Black)) {
                    AndroidView(factory = { view }, modifier = Modifier.fillMaxSize())
                    Text("$title · xemu", color = Color.White.copy(alpha = 0.72f), modifier = Modifier.align(Alignment.TopCenter).padding(top = 8.dp))
                    if (!pauseMenu && nativeStatus.startsWith("Xbox system is running")) {
                        val frameGenerationStatus = nativeStatus.substringAfter(" · ", "")
                        if (frameGenerationStatus.isNotBlank() && frameGenerationStatus != "Frame generation off") {
                            Text(frameGenerationStatus, color = Color.White.copy(alpha = 0.78f), style = MaterialTheme.typography.labelSmall,
                                modifier = Modifier.align(Alignment.TopStart).padding(start = 10.dp, top = 10.dp))
                        }
                    }
                    if (!pauseMenu) {
                        XboxTouchControls(view, Modifier.fillMaxSize())
                        OutlinedButton(onClick = ::pause, modifier = Modifier.align(Alignment.TopEnd).padding(10.dp)) { Text("Ⅱ  Pause") }
                        if (!nativeStatus.startsWith("Xbox system is running")) {
                            Surface(color = Color.Black.copy(alpha = 0.72f), shape = RoundedCornerShape(12.dp), modifier = Modifier.align(Alignment.Center).padding(12.dp)) {
                                Text(nativeStatus, color = Color.White, modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp))
                            }
                        }
                    } else {
                        Surface(color = Color(0xF0141821), shape = RoundedCornerShape(22.dp), modifier = Modifier.align(Alignment.Center).padding(20.dp)) {
                            Column(Modifier.padding(22.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("Xbox pause menu", color = Color.White, style = MaterialTheme.typography.headlineSmall)
                                Text("Xbox game saves are stored on the emulated HDD. xemu does not support save states.", color = Color(0xFFB8BFCE))
                                OutlinedButton(onClick = ::toggleFrameGeneration, modifier = Modifier.fillMaxWidth()) {
                                    Text("Frame generation: ${if (!frameGeneration) "Off" else if (forceDoublePresent) "On · forced 2×" else "On · adaptive"}")
                                }
                                OutlinedButton(onClick = ::toggleForceDoublePresent, modifier = Modifier.fillMaxWidth()) {
                                    Text("Force 2× on 60 Hz: ${if (forceDoublePresent) "On · may cap near 30 fps" else "Off · adaptive"}")
                                }
                                Text("This setting is saved for this Xbox game. It falls back when the display or Vulkan GPU cannot support it.", color = Color(0xFFB8BFCE), style = MaterialTheme.typography.bodySmall)
                                Button(onClick = ::resume, modifier = Modifier.fillMaxWidth()) { Text("Resume") }
                                OutlinedButton(onClick = { view.dispose(); finish() }, modifier = Modifier.fillMaxWidth()) { Text("Exit game") }
                                Text(nativeStatus, color = Color(0xFFB8BFCE), style = MaterialTheme.typography.bodySmall)
                            }
                        }
                    }
                }
            }
        }
    }

    private fun ensureXboxSystemFiles() {
        val root = File(filesDir, "system/xemu")
        val mcpx = File(root, "mcpx_1.0.bin")
        val bios = File(root, "Complex_4627v1.03.bin")
        require(mcpx.isFile && mcpx.length() == 512L) { "Import your 512 byte MCPX 1.0 boot ROM in Settings first." }
        val md5 = MessageDigest.getInstance("MD5").digest(mcpx.readBytes()).joinToString("") { "%02x".format(it) }
        require(md5.equals("d49c52a4102f6df7bcf8d0617ac475ed", ignoreCase = true)) { "The imported MCPX file failed its checksum check." }
        require(bios.isFile && (bios.length() == 262_144L || bios.length() == 1_048_576L)) { "Import the Complex 4627 Xbox BIOS in Settings first." }

        root.mkdirs()
        val hdd = File(root, "xbox_hdd.qcow2")
        if (hdd.isFile && hdd.length() == 1_638_400L) return
        val temporary = File(root, "xbox_hdd.qcow2.partial")
        assets.open("xbox-resources/xbox_hdd.qcow2").use { input -> FileOutputStream(temporary).use { output -> input.copyTo(output, 128 * 1024) } }
        check(temporary.length() == 1_638_400L) { "ArcShell's included starter HDD image failed its size check." }
        if (!temporary.renameTo(hdd)) { temporary.copyTo(hdd, overwrite = true); temporary.delete() }
    }

    private fun stageGameFile(source: String, title: String): File {
        val uri = Uri.parse(source)
        if (!source.startsWith("content:") && !source.startsWith("file:")) {
            val existing = File(source)
            require(existing.isFile && existing.length() > 0L) { "Xbox game image was not found. Import it again from storage." }
            return existing
        }
        val name = if (source.startsWith("content:")) {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) cursor.getString(0) else null
            } ?: "$title.iso"
        } else uri.path?.let { File(it).name } ?: "$title.iso"
        val safeName = name.substringAfterLast('/').substringAfterLast('\\').replace(Regex("[^A-Za-z0-9._-]"), "_")
        require(safeName.endsWith(".iso", true) || safeName.endsWith(".xiso", true)) { "Choose an Xbox .iso or .xiso image." }
        val dir = File(getExternalFilesDir(null) ?: filesDir, "roms/Original Xbox").apply { mkdirs() }
        val target = File(dir, safeName)
        if (target.isFile && target.length() > 0L) return target
        val temporary = File(dir, "$safeName.partial")
        val input = if (source.startsWith("content:")) contentResolver.openInputStream(uri) else File(uri.path.orEmpty()).inputStream()
        input?.use { stream -> FileOutputStream(temporary).use { output -> stream.copyTo(output, 1024 * 1024) } }
            ?: error("Could not open the Xbox game image")
        require(temporary.length() > 1_048_576L) { "The selected Xbox image is unexpectedly small." }
        if (!temporary.renameTo(target)) { temporary.copyTo(target, overwrite = true); temporary.delete() }
        return target
    }

    override fun onPause() { xboxView?.setPaused(true); super.onPause() }
    override fun onResume() { super.onResume(); xboxView?.setPaused(false) }
    override fun onDestroy() {
        setFrameGenerationDisplayMode(false)
        xboxView?.dispose()
        xboxView = null
        super.onDestroy()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val button = when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_UP -> 4
            KeyEvent.KEYCODE_DPAD_DOWN -> 5
            KeyEvent.KEYCODE_DPAD_LEFT -> 6
            KeyEvent.KEYCODE_DPAD_RIGHT -> 7
            KeyEvent.KEYCODE_BUTTON_A -> 8
            KeyEvent.KEYCODE_BUTTON_B -> 0
            KeyEvent.KEYCODE_BUTTON_X -> 9
            KeyEvent.KEYCODE_BUTTON_Y -> 1
            KeyEvent.KEYCODE_BUTTON_SELECT -> 2
            KeyEvent.KEYCODE_BUTTON_START -> 3
            KeyEvent.KEYCODE_BUTTON_L1 -> 10
            KeyEvent.KEYCODE_BUTTON_R1 -> 11
            KeyEvent.KEYCODE_BUTTON_L2 -> 12
            KeyEvent.KEYCODE_BUTTON_R2 -> 13
            KeyEvent.KEYCODE_BUTTON_THUMBL -> 14
            KeyEvent.KEYCODE_BUTTON_THUMBR -> 15
            else -> null
        } ?: return super.dispatchKeyEvent(event)
        xboxView?.setButton(button, event.action == KeyEvent.ACTION_DOWN)
        return true
    }

    override fun dispatchGenericMotionEvent(event: MotionEvent): Boolean {
        if (event.isFromSource(android.view.InputDevice.SOURCE_JOYSTICK) || event.isFromSource(android.view.InputDevice.SOURCE_GAMEPAD)) {
            xboxView?.setAxis(0, event.getAxisValue(MotionEvent.AXIS_X), event.getAxisValue(MotionEvent.AXIS_Y))
            xboxView?.setAxis(1, event.getAxisValue(MotionEvent.AXIS_Z), event.getAxisValue(MotionEvent.AXIS_RZ))
            return true
        }
        return super.dispatchGenericMotionEvent(event)
    }

    private fun finishWithMessage(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        finish()
    }

    companion object { const val EXTRA_TITLE = "xboxTitle"; const val EXTRA_PATH = "xboxPath"; const val EXTRA_GAME_ID = "xboxGameId" }
}

private class XboxVulkanSurfaceView(context: Context, private val corePath: String, private val systemPath: String, private val gamePath: String, private val initialFrameGeneration: Boolean, private val initialForceDoublePresent: Boolean, private val frameGenerationPreset: Int, private val frameGenerationFlowScale: Float, private val frameGenerationRefreshRate: Float) : SurfaceView(context), SurfaceHolder.Callback {
    @Volatile private var handle = 0L
    @Volatile private var disposed = false
    init { holder.addCallback(this); keepScreenOn = true }
    override fun surfaceCreated(holder: SurfaceHolder) {
        if (!disposed) handle = XboxVulkanBridge.nativeCreate(holder.surface, corePath, systemPath, gamePath,
            initialFrameGeneration, initialForceDoublePresent, frameGenerationRefreshRate, frameGenerationPreset, frameGenerationFlowScale)
    }
    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
        if (handle != 0L) XboxVulkanBridge.nativeResize(handle, width, height)
    }
    override fun surfaceDestroyed(holder: SurfaceHolder) { dispose() }
    fun status(): String = if (handle == 0L) "Waiting for Android Vulkan surface…" else XboxVulkanBridge.nativeStatus(handle)
    fun setPaused(paused: Boolean) { if (handle != 0L) XboxVulkanBridge.nativePause(handle, paused) }
    fun setFrameGeneration(enabled: Boolean, forceDoublePresent: Boolean) { if (handle != 0L) XboxVulkanBridge.nativeSetFrameGeneration(handle, enabled, forceDoublePresent) }
    fun setButton(id: Int, pressed: Boolean) { if (handle != 0L) XboxVulkanBridge.nativeButton(handle, id, pressed) }
    fun setAxis(index: Int, x: Float, y: Float) { if (handle != 0L) XboxVulkanBridge.nativeAxis(handle, index, x, y) }
    fun dispose() {
        disposed = true
        val current = handle
        handle = 0L
        if (current != 0L) XboxVulkanBridge.nativeDestroy(current)
    }
}

@Composable
private fun XboxTouchControls(view: XboxVulkanSurfaceView, modifier: Modifier) {
    Box(modifier) {
        Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.Bottom) {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp), verticalAlignment = Alignment.Bottom) {
                XboxStick(view, 0)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    XboxTap(view, 4, "↑")
                    Row { XboxTap(view, 6, "←"); XboxTap(view, 5, "↓"); XboxTap(view, 7, "→") }
                }
                Column(verticalArrangement = Arrangement.spacedBy(5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) { XboxTap(view, 10, "LB"); XboxTap(view, 11, "RB") }
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) { XboxTap(view, 12, "LT"); XboxTap(view, 13, "RT") }
                    Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) { XboxTap(view, 2, "Back"); XboxTap(view, 3, "Start") }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalAlignment = Alignment.Bottom) {
                XboxStick(view, 1)
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    XboxTap(view, 9, "X")
                    Row { XboxTap(view, 1, "Y"); XboxTap(view, 8, "A"); XboxTap(view, 0, "B") }
                }
            }
        }
    }
}

@Composable
private fun XboxTap(view: XboxVulkanSurfaceView, button: Int, label: String) {
    Surface(color = Color(0xCC151B27), contentColor = Color.White, shape = CircleShape,
        modifier = Modifier.padding(3.dp).size(if (label.length > 1) 42.dp else 46.dp)
            .pointerInput(button) { detectTapGestures(onPress = { view.setButton(button, true); try { awaitRelease() } finally { view.setButton(button, false) } }) }) {
        Box(contentAlignment = Alignment.Center) { Text(label, style = MaterialTheme.typography.labelMedium) }
    }
}

@Composable
private fun XboxStick(view: XboxVulkanSurfaceView, index: Int) {
    var dx by remember(index) { mutableFloatStateOf(0f) }
    var dy by remember(index) { mutableFloatStateOf(0f) }
    Box(Modifier.size(86.dp).padding(4.dp).background(Color(0xA8151B27), CircleShape)
        .pointerInput(index) {
            detectDragGestures(onDragStart = { dx = 0f; dy = 0f }, onDragEnd = { dx = 0f; dy = 0f; view.setAxis(index, 0f, 0f) }, onDragCancel = { dx = 0f; dy = 0f; view.setAxis(index, 0f, 0f) }) { change, drag ->
                change.consume()
                dx = (dx + drag.x / size.width * 2f).coerceIn(-1f, 1f)
                dy = (dy + drag.y / size.height * 2f).coerceIn(-1f, 1f)
                view.setAxis(index, dx, dy)
            }
        }, contentAlignment = Alignment.Center) {
        Canvas(Modifier.fillMaxSize().padding(8.dp)) {
            drawCircle(Color.White.copy(alpha = 0.35f), style = Stroke(width = 2.dp.toPx()))
            drawCircle(Color.White.copy(alpha = 0.75f), radius = size.minDimension * 0.20f,
                center = androidx.compose.ui.geometry.Offset(size.width * (0.5f + dx * 0.28f), size.height * (0.5f + dy * 0.28f)))
        }
    }
}

@Composable
private fun LoadingScreen(message: String) {
    Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) { Text(message, color = Color.White) }
}
