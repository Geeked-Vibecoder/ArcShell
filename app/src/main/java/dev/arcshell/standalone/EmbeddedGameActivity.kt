package dev.arcshell.standalone

import android.net.Uri
import android.app.ActivityManager
import android.os.Bundle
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
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
        val platform = intent.getStringExtra(EXTRA_PLATFORM).orEmpty()
        val path = intent.getStringExtra(EXTRA_PATH).orEmpty()
        val core = CoreRegistry.coreFor(platform)
        if (core == null || path.isBlank()) { toastAndClose("No embedded core or game file for $platform"); return }
        if (platform.equals("PS2", ignoreCase = true)) {
            val graphics = getSystemService(ACTIVITY_SERVICE) as ActivityManager
            if (graphics.deviceConfigurationInfo.reqGlEsVersion < 0x00030001) {
                toastAndClose("PS2 needs OpenGL ES 3.1 or newer. This device reports an older graphics API.")
                return
            }
        }
        if (path.startsWith("content:") && platform.equals("PS2", ignoreCase = true)) {
            setContent { MaterialTheme { Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) { Text("Preparing PS2 game…", color = Color.White) } } }
            lifecycleScope.launch {
                val staged = runCatching { withContext(Dispatchers.IO) { stageGameFile(Uri.parse(path), title) } }.getOrNull()
                if (staged == null) { toastAndClose("Could not prepare the PS2 ISO. Check free storage and file access."); return@launch }
                startCore(title, platform, staged.absolutePath, core)
            }
        } else startCore(title, platform, path, core)
    }

    private fun stageGameFile(uri: Uri, title: String): File {
        val dir = File(getExternalFilesDir(null) ?: filesDir, "roms/PS2").apply { mkdirs() }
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

    private fun startCore(title: String, platform: String, path: String, core: EmbeddedCore) {
        val data = GLRetroViewData(this).apply {
            coreFilePath = core.libraryName
            if (platform.equals("PS2", ignoreCase = true)) openGLESVersion = 3
            systemDirectory = File(filesDir, "system").apply { mkdirs() }.absolutePath
            savesDirectory = File(filesDir, "saves").apply { mkdirs() }.absolutePath
            shader = if (platform.equals("PS2", ignoreCase = true)) ShaderConfig.Default else ShaderConfig.Sharp
            preferLowLatencyAudio = true
            rumbleEventsEnabled = true
            if (core.libraryName.contains("pcee2")) {
                variables = arrayOf(Variable("pcsx2_renderer", "Software", "PCSX2 software renderer"))
            } else if (core.libraryName.contains("pcsx2")) {
                // PCSX2 exposes two software renderers and rejects the generic "Software" value.
                // The SW backend also avoids requiring the desktop OpenGL extensions unavailable
                // in Android GLES frontends such as MuMu and the Android emulator.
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
        retroView = view
        val stateFile = stateFileFor(title, platform, path, core.libraryName)
        // Several libretro cores (including PCSX2) leave port 0 disconnected until the
        // frontend selects a controller device. Use the core's advertised joypad type.
        lifecycle.addObserver(view)
        setContent {
            var pauseMenuVisible by remember { mutableStateOf(false) }
            var hasSaveState by remember { mutableStateOf(stateFile.isFile && stateFile.length() > 0L) }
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
                    Text("$title · ${core.displayName}", color = Color.White.copy(alpha = 0.65f), modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp))
                    if (!pauseMenuVisible) {
                        Button(onClick = ::openPauseMenu, modifier = Modifier.align(Alignment.TopEnd).padding(12.dp)) {
                            Text("Ⅱ  Pause")
                        }
                    } else {
                        PauseMenu(
                            title = title,
                            hasSaveState = hasSaveState,
                            busy = stateBusy,
                            message = stateMessage,
                            onResume = ::resumeGame,
                            onSave = {
                                scope.launch {
                                    stateBusy = true
                                    stateMessage = "Saving state…"
                                    val result = runCatching {
                                        withContext(Dispatchers.IO) {
                                            val bytes = view.serializeState()
                                            check(bytes.isNotEmpty()) { "This core did not return a save state." }
                                            stateFile.parentFile?.mkdirs()
                                            val temporary = File(stateFile.parentFile, stateFile.name + ".tmp")
                                            FileOutputStream(temporary).use { output ->
                                                output.write(bytes)
                                                output.fd.sync()
                                            }
                                            try {
                                                Files.move(temporary.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE)
                                            } catch (_: Exception) {
                                                Files.move(temporary.toPath(), stateFile.toPath(), StandardCopyOption.REPLACE_EXISTING)
                                            }
                                        }
                                    }
                                    hasSaveState = result.isSuccess && stateFile.isFile && stateFile.length() > 0L
                                    stateMessage = if (hasSaveState) "State saved · ${stateFile.length() / 1024} KB" else result.exceptionOrNull()?.message ?: "Could not save state."
                                    stateBusy = false
                                }
                            },
                            onLoad = {
                                scope.launch {
                                    stateBusy = true
                                    stateMessage = "Loading state…"
                                    val result = runCatching {
                                        withContext(Dispatchers.IO) {
                                            check(stateFile.isFile && stateFile.length() > 0L) { "No save state for this game yet." }
                                            view.unserializeState(stateFile.readBytes())
                                        }
                                    }
                                    stateMessage = when {
                                        result.isFailure -> result.exceptionOrNull()?.message ?: "Could not load state."
                                        result.getOrNull() == true -> "State loaded · game remains paused"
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
        retroView?.let { lifecycle.removeObserver(it); it.onDestroy() }
        retroView = null
        descriptor?.close(); descriptor = null
        super.onDestroy()
    }
    private fun toastAndClose(message: String) { Toast.makeText(this, message, Toast.LENGTH_LONG).show(); finish() }

    private fun stateFileFor(title: String, platform: String, path: String, core: String): File {
        val safeTitle = title.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_").take(80).ifBlank { "game" }
        val identity = "$platform|$path|$core"
        val suffix = Integer.toUnsignedString(identity.hashCode(), 16)
        return File(File(filesDir, "save-states"), "$safeTitle-$suffix.state")
    }

    companion object {
        const val EXTRA_TITLE = "game_title"
        const val EXTRA_PLATFORM = "game_platform"
        const val EXTRA_PATH = "game_path"
    }
}

@Composable
private fun PauseMenu(
    title: String,
    hasSaveState: Boolean,
    busy: Boolean,
    message: String,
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
                OutlinedButton(onClick = onSave, enabled = !busy, modifier = Modifier.fillMaxWidth()) { Text("Save state") }
                OutlinedButton(onClick = onLoad, enabled = hasSaveState && !busy, modifier = Modifier.fillMaxWidth()) { Text("Load state") }
                if (message.isNotBlank()) Text(message, color = Color(0xFFB9C0D0), style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = onExit, enabled = !busy, modifier = Modifier.align(Alignment.End)) { Text("Exit to library") }
            }
        }
    }
}

@Composable private fun TouchControls(view: GLRetroView, modifier: Modifier) {
    Box(modifier) {
        Row(Modifier.align(Alignment.TopStart).padding(start = 18.dp, top = 28.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PadKey("L2", KeyEvent.KEYCODE_BUTTON_L2, view, 42); PadKey("L1", KeyEvent.KEYCODE_BUTTON_L1, view, 42)
        }
        Row(Modifier.align(Alignment.TopEnd).padding(end = 18.dp, top = 28.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            PadKey("R1", KeyEvent.KEYCODE_BUTTON_R1, view, 42); PadKey("R2", KeyEvent.KEYCODE_BUTTON_R2, view, 42)
        }
        Column(Modifier.align(Alignment.BottomStart).padding(start = 20.dp, bottom = 24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(5.dp)) {
            PadKey("▲", KeyEvent.KEYCODE_DPAD_UP, view)
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp), verticalAlignment = Alignment.CenterVertically) {
                PadKey("◀", KeyEvent.KEYCODE_DPAD_LEFT, view); Spacer(Modifier.size(48.dp)); PadKey("▶", KeyEvent.KEYCODE_DPAD_RIGHT, view)
            }
            PadKey("▼", KeyEvent.KEYCODE_DPAD_DOWN, view)
        }
        Box(Modifier.align(Alignment.BottomStart).padding(start = 175.dp, bottom = 12.dp)) { AnalogStick(view, GLRetroView.MOTION_SOURCE_ANALOG_LEFT, "L") }
        Box(Modifier.align(Alignment.BottomEnd).padding(end = 175.dp, bottom = 12.dp)) { AnalogStick(view, GLRetroView.MOTION_SOURCE_ANALOG_RIGHT, "R") }
        Column(Modifier.align(Alignment.BottomEnd).padding(end = 22.dp, bottom = 30.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
            // Match Android's hardware-gamepad translation used by the bundled PS2 core.
            PadKey("△", KeyEvent.KEYCODE_BUTTON_Y, view)
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                PadKey("□", KeyEvent.KEYCODE_BUTTON_X, view); PadKey("○", KeyEvent.KEYCODE_BUTTON_B, view)
            }
            PadKey("✕", KeyEvent.KEYCODE_BUTTON_A, view)
        }
        Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            PadKey("SELECT", KeyEvent.KEYCODE_BUTTON_SELECT, view, 46); PadKey("L3", KeyEvent.KEYCODE_BUTTON_THUMBL, view, 42)
            PadKey("START", KeyEvent.KEYCODE_BUTTON_START, view, 46); PadKey("R3", KeyEvent.KEYCODE_BUTTON_THUMBR, view, 42)
        }
    }
}

@Composable private fun AnalogStick(view: GLRetroView, motionSource: Int, label: String) {
    var knobX by remember(view) { mutableStateOf(0f) }
    var knobY by remember(view) { mutableStateOf(0f) }
    Box(Modifier.size(128.dp).pointerInput(view, motionSource) {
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

