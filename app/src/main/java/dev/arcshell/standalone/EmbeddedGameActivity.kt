package dev.arcshell.standalone

import android.net.Uri
import android.app.ActivityManager
import android.os.Bundle
import android.os.Build
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.provider.DocumentsContract
import android.util.Log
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
        val isPs1 = platform.equals("PS1", ignoreCase = true)
        val stagePs1File = isPs1 && path.startsWith("content:")
        val stageNintendoFile = path.startsWith("content:") && platform in setOf("Nintendo DS", "Nintendo 64", "Nintendo 3DS")
        val stageLargeDiscFile = path.startsWith("content:") &&
            (platform.equals("PS2", ignoreCase = true) || platform.equals("Original Xbox", ignoreCase = true))
        val needsPreparation = stagePs1File || stageNintendoFile || stageLargeDiscFile || core.libraryName.contains("armsx2") || core.libraryName.contains("xemu")
        if (needsPreparation) {
            val preparingLabel = when {
                platform.equals("Original Xbox", ignoreCase = true) -> "Preparing Xbox files…"
                isPs1 -> "Preparing PS1 disc files…"
                stageNintendoFile -> "Preparing Nintendo game file…"
                else -> "Preparing PS2 game…"
            }
            setContent { MaterialTheme { Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) { Text(preparingLabel, color = Color.White) } } }
            lifecycleScope.launch {
                val readyPath = when {
                    stagePs1File -> runCatching {
                        withContext(Dispatchers.IO) { stagePs1GameFile(Uri.parse(path), title) }
                    }.getOrElse {
                        toastAndClose(it.message ?: "Could not prepare PS1 disc files.")
                        return@launch
                    }.absolutePath
                    stageNintendoFile -> runCatching {
                        withContext(Dispatchers.IO) { stageNintendoGameFile(Uri.parse(path), title, platform) }
                    }.getOrNull()?.absolutePath
                    stageLargeDiscFile -> runCatching {
                        withContext(Dispatchers.IO) { stageGameFile(Uri.parse(path), title) }
                    }.getOrNull()?.absolutePath
                    else -> path
                }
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

    private data class Ps1SafDocument(
        val uri: Uri,
        val documentId: String,
        val displayName: String,
        val isDirectory: Boolean,
        val size: Long,
        val lastModified: Long,
        val parentDocumentId: String
    )

    private data class ResolvedPs1Document(val document: Ps1SafDocument, val relativeParts: List<String>)

    /**
     * Materialize PS1 SAF content before launch. Libretro's single-fd virtual-file
     * path cannot reliably resolve the sibling tracks referenced by CUE/M3U files.
     * Only the selected descriptor and its explicit references are copied.
     */
    private fun stagePs1GameFile(uri: Uri, title: String): File {
        val displayName = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) null else {
                val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (nameColumn >= 0) cursor.getString(nameColumn) else null
            }
        }?.takeIf { it.isNotBlank() }
            ?: uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
            ?: "$title.bin"
        val safeName = displayName.substringAfterLast('/').substringAfterLast('\\')
            .takeUnless { it.isBlank() || it == "." || it == ".." || '\u0000' in it }
            ?: "ps1-game.bin"
        val extension = safeName.substringAfterLast('.', "").lowercase()
        val stageRoot = File(getExternalFilesDir(null) ?: filesDir, "roms/PS1").apply { mkdirs() }
        val stableKey = Integer.toUnsignedString(uri.toString().hashCode(), 16)
        if (extension !in setOf("cue", "m3u", "ccd", "toc", "mdf")) {
            val target = File(stageRoot, "${stableKey}_$safeName")
            val info = queryPs1SafDocument(uri, safeName, "")
            copyPs1SafDocument(info, target)
            return target
        }

        val treeInfo = ps1TreeInfo(uri)
            ?: error("PS1 CUE/M3U/CCD/TOC/MDF sets need sibling-file access. In Library, use Scan folder on the folder containing the complete disc set, then launch the imported entry.")
        val (treeUri, treeDocumentId, documentId) = treeInfo
        val parentId = findPs1DocumentParent(treeUri, treeDocumentId, documentId)
            ?: error("This storage provider did not expose the parent folder for the PS1 disc file. Use Scan folder on the folder containing the complete disc set, then try again.")
        val selectedParentParts = findPs1DocumentPath(treeUri, treeDocumentId, parentId)
            ?: error("This storage provider could not represent the PS1 disc path inside the selected folder. Use Scan folder on the complete disc folder and try again.")
        val selectedParts = selectedParentParts + safeName
        val rootFolder = File(stageRoot, "${stableKey}_${safeName.substringBeforeLast('.', safeName)}").apply { mkdirs() }
        val selected = queryPs1SafDocument(uri, safeName, parentId, documentId)
        val pending = java.util.ArrayDeque<Pair<Ps1SafDocument, List<String>>>()
        pending.add(selected to selectedParts)
        val staged = HashSet<String>()

        while (pending.isNotEmpty()) {
            val (source, relativeParts) = pending.removeFirst()
            val relativeKey = relativeParts.joinToString("/")
            if (!staged.add(relativeKey)) continue
            val target = File(rootFolder, relativeKey)
            copyPs1SafDocument(source, target)

            when (source.displayName.substringAfterLast('.', "").lowercase()) {
                "cue" -> {
                    val references = readPs1Descriptor(source.uri).let(::discTrackReferences)
                    require(references.isNotEmpty()) { "The PS1 CUE file has no readable FILE track entries." }
                    references.forEach { reference ->
                        val resolved = resolvePs1SafReference(treeUri, source.parentDocumentId, reference)
                            ?: error("PS1 CUE references '$reference', but this storage provider could not expose that sibling. Use Scan folder on the complete disc folder and try again.")
                        check(!resolved.document.isDirectory) { "PS1 CUE track '$reference' is a folder, not a disc track file." }
                        pending.add(resolved.document to resolved.relativeParts)
                    }
                    val sidecarName = source.displayName.substringBeforeLast('.', source.displayName) + ".sbi"
                    resolvePs1SafReference(treeUri, source.parentDocumentId, sidecarName)?.let { sidecar ->
                        if (!sidecar.document.isDirectory) pending.add(sidecar.document to sidecar.relativeParts)
                    }
                }
                "toc" -> {
                    val references = readPs1Descriptor(source.uri).let(::discTrackReferences)
                    require(references.isNotEmpty()) { "The PS1 TOC file has no readable track file entries." }
                    references.forEach { reference ->
                        val resolved = resolvePs1SafReference(treeUri, source.parentDocumentId, reference)
                            ?: error("PS1 TOC references '$reference', but this storage provider could not expose that sibling. Use Scan folder on the complete disc folder and try again.")
                        check(!resolved.document.isDirectory) { "PS1 TOC track '$reference' is a folder, not a disc track file." }
                        pending.add(resolved.document to resolved.relativeParts)
                    }
                }
                "ccd" -> {
                    val baseName = source.displayName.substringBeforeLast('.', source.displayName)
                    val image = resolvePs1SafReference(treeUri, source.parentDocumentId, "$baseName.img")
                        ?: error("PS1 CCD is missing its same-basename IMG file. Keep the CCD, IMG, and any SUB file together, then scan that folder again.")
                    pending.add(image.document to image.relativeParts)
                    resolvePs1SafReference(treeUri, source.parentDocumentId, "$baseName.sub")?.let { sub ->
                        if (!sub.document.isDirectory) pending.add(sub.document to sub.relativeParts)
                    }
                }
                "mdf" -> {
                    val baseName = source.displayName.substringBeforeLast('.', source.displayName)
                    resolvePs1SafReference(treeUri, source.parentDocumentId, "$baseName.mds")?.let { mds ->
                        check(!mds.document.isDirectory) { "PS1 MDF companion '$baseName.mds' is a folder, not a descriptor file." }
                        pending.add(mds.document to mds.relativeParts)
                    }
                }
                "m3u" -> {
                    val references = readPs1Descriptor(source.uri).lineSequence()
                        .map { it.trim().removePrefix("\uFEFF") }
                        .filter { it.isNotEmpty() && !it.startsWith("#") }
                        .toList()
                    require(references.isNotEmpty()) { "The PS1 M3U playlist contains no disc entries." }
                    references.forEach { reference ->
                        val resolved = resolvePs1SafReference(treeUri, source.parentDocumentId, reference)
                            ?: error("PS1 M3U references '$reference', but this storage provider could not expose that sibling. Use Scan folder on the complete disc folder and try again.")
                        check(!resolved.document.isDirectory) { "PS1 M3U entry '$reference' is a folder, not a disc image." }
                        pending.add(resolved.document to resolved.relativeParts)
                    }
                }
            }
            check(staged.size + pending.size <= 512) { "This PS1 playlist or descriptor references too many files to stage safely." }
        }
        return File(rootFolder, selectedParts.joinToString(File.separator))
    }

    /** SAF-backed Android document descriptors are not safe for LibretroDroid's native VFS reader.
     * Materialize Nintendo content once into app-private external storage, then pass a normal path.
     */
    private fun stageNintendoGameFile(uri: Uri, title: String, platform: String): File {
        val row = contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { cursor ->
            if (!cursor.moveToFirst()) null else {
                val nameIndex = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIndex = cursor.getColumnIndex(OpenableColumns.SIZE)
                (if (nameIndex >= 0) cursor.getString(nameIndex) else null) to (if (sizeIndex >= 0) cursor.getLong(sizeIndex) else -1L)
            }
        }
        val displayName = row?.first?.takeIf { it.isNotBlank() } ?: title
        val expectedSize = row?.second ?: -1L
        val safeName = displayName.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^A-Za-z0-9._-]"), "_")
            .takeUnless { it.isBlank() || it == "." || it == ".." }
            ?: "nintendo-game.bin"
        val folderName = platform.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
        val directory = File(getExternalFilesDir(null) ?: filesDir, "roms/$folderName").apply { mkdirs() }
        val key = Integer.toUnsignedString(uri.toString().hashCode(), 16)
        val target = File(directory, "${key}_$safeName")
        if (target.isFile && target.length() > 0L && (expectedSize <= 0L || target.length() == expectedSize)) return target
        val partial = File(directory, "${target.name}.partial")
        try {
            contentResolver.openInputStream(uri)?.use { input -> FileOutputStream(partial).use { output -> input.copyTo(output, 1024 * 1024) } }
                ?: error("Could not read the selected Nintendo game file")
            if (expectedSize > 0L) check(partial.length() == expectedSize) { "The copied game file is incomplete" }
            if (!partial.renameTo(target)) {
                partial.copyTo(target, overwrite = true)
                partial.delete()
            }
            return target
        } finally {
            if (partial.exists()) partial.delete()
        }
    }

    private fun ps1TreeInfo(uri: Uri): Triple<Uri, String, String>? {
        val authority = uri.authority ?: return null
        return runCatching {
            val treeId = DocumentsContract.getTreeDocumentId(uri)
            val documentId = DocumentsContract.getDocumentId(uri)
            Triple(DocumentsContract.buildTreeDocumentUri(authority, treeId), treeId, documentId)
        }.getOrNull()
    }

    private fun findPs1DocumentParent(treeUri: Uri, treeId: String, documentId: String): String? {
        if (documentId == treeId) return null
        val relativePath = when {
            treeId.endsWith(":") && documentId.startsWith(treeId) -> documentId.removePrefix(treeId).trimStart('/')
            documentId.startsWith("${treeId.trimEnd('/')}/") -> documentId.removePrefix("${treeId.trimEnd('/')}/")
            else -> null
        }
        if (relativePath != null && relativePath.isNotBlank()) {
            val parent = relativePath.substringBeforeLast('/', "")
            return if (parent.isBlank()) treeId else if (treeId.endsWith(":")) "$treeId$parent" else "${treeId.trimEnd('/')}/$parent"
        }

        // Providers with opaque document IDs need a bounded tree walk to find the
        // selected file's parent. Avoid unbounded scans on large storage roots.
        val pending = java.util.ArrayDeque<Pair<String, Int>>()
        val visited = HashSet<String>()
        pending.add(treeId to 0)
        var visitedDocuments = 0
        while (pending.isNotEmpty() && visitedDocuments < 15_000) {
            val (parentId, depth) = pending.removeLast()
            if (!visited.add(parentId) || depth >= 64) continue
            val children = listPs1SafChildren(treeUri, parentId)
            for (child in children) {
                visitedDocuments++
                if (child.documentId == documentId) return parentId
                if (child.isDirectory && visitedDocuments < 15_000) pending.add(child.documentId to depth + 1)
            }
        }
        return null
    }

    /** Return a document path relative to the selected SAF tree, bounded for opaque providers. */
    private fun findPs1DocumentPath(treeUri: Uri, treeId: String, documentId: String): List<String>? {
        if (documentId == treeId) return emptyList()
        val relativePath = when {
            treeId.endsWith(":") && documentId.startsWith(treeId) -> documentId.removePrefix(treeId).trimStart('/')
            documentId.startsWith("${treeId.trimEnd('/')}/") -> documentId.removePrefix("${treeId.trimEnd('/')}/")
            else -> null
        }
        if (relativePath != null && relativePath.isNotBlank()) {
            val parts = relativePath.split('/').filter { it.isNotBlank() }
            if (parts.none { it == "." || it == ".." }) return parts
            return null
        }

        val pending = java.util.ArrayDeque<Triple<String, Int, List<String>>>()
        val visited = HashSet<String>()
        pending.add(Triple(treeId, 0, emptyList()))
        var visitedDocuments = 0
        while (pending.isNotEmpty() && visitedDocuments < 15_000) {
            val (parentId, depth, path) = pending.removeLast()
            if (!visited.add(parentId) || depth >= 64) continue
            for (child in listPs1SafChildren(treeUri, parentId)) {
                visitedDocuments++
                val childPath = path + child.displayName
                if (child.documentId == documentId) return childPath
                if (child.isDirectory && visitedDocuments < 15_000) {
                    pending.add(Triple(child.documentId, depth + 1, childPath))
                }
            }
        }
        return null
    }

    private fun queryPs1SafDocument(uri: Uri, fallbackName: String, parentId: String, documentId: String = ""): Ps1SafDocument {
        var displayName = fallbackName
        var size = -1L
        var lastModified = -1L
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED), null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameColumn = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameColumn >= 0) displayName = cursor.getString(nameColumn)?.takeIf { it.isNotBlank() } ?: displayName
                    val sizeColumn = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) size = cursor.getLong(sizeColumn)
                    val modifiedColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (modifiedColumn >= 0 && !cursor.isNull(modifiedColumn)) lastModified = cursor.getLong(modifiedColumn)
                }
            }
        }
        return Ps1SafDocument(uri, documentId, displayName, false, size, lastModified, parentId)
    }

    private fun listPs1SafChildren(treeUri: Uri, parentId: String): List<Ps1SafDocument> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentId)
        val columns = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val result = mutableListOf<Ps1SafDocument>()
        contentResolver.query(childrenUri, columns, null, null, null)?.use { cursor ->
            val idColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val typeColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val modifiedColumn = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            if (idColumn < 0 || nameColumn < 0) return@use
            while (cursor.moveToNext()) {
                val childId = cursor.getString(idColumn) ?: continue
                val name = cursor.getString(nameColumn)?.takeIf { it.isNotBlank() } ?: continue
                if ('/' in name || '\\' in name || name == "." || name == "..") continue
                val isDirectory = typeColumn >= 0 && cursor.getString(typeColumn) == DocumentsContract.Document.MIME_TYPE_DIR
                val size = if (sizeColumn >= 0 && !cursor.isNull(sizeColumn)) cursor.getLong(sizeColumn) else -1L
                val modified = if (modifiedColumn >= 0 && !cursor.isNull(modifiedColumn)) cursor.getLong(modifiedColumn) else -1L
                val childUri = DocumentsContract.buildDocumentUriUsingTree(treeUri, childId)
                result.add(Ps1SafDocument(childUri, childId, name, isDirectory, size, modified, parentId))
            }
        } ?: error("This storage provider could not list the PS1 disc folder. Use Scan folder on the complete disc folder and try again.")
        return result
    }

    private fun resolvePs1SafReference(treeUri: Uri, startParentId: String, reference: String): ResolvedPs1Document? {
        val raw = reference.trim().replace('\\', '/')
        if (raw.isBlank() || raw.startsWith('/') || Regex("^[A-Za-z]:").containsMatchIn(raw)) return null
        val parts = raw.split('/').filter { it.isNotBlank() }
        if (parts.isEmpty() || parts.any { it.indexOf('\u0000') >= 0 }) return null
        val treeId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
        var parentId = startParentId
        val relativeParts = findPs1DocumentPath(treeUri, treeId, startParentId)?.toMutableList() ?: return null
        var found: Ps1SafDocument? = null
        for ((index, part) in parts.withIndex()) {
            when (part) {
                "." -> Unit
                ".." -> {
                    if (relativeParts.isEmpty()) return null
                    parentId = findPs1DocumentParent(treeUri, treeId, parentId) ?: return null
                    relativeParts.removeAt(relativeParts.lastIndex)
                    found = null
                }
                else -> {
                    val match = listPs1SafChildren(treeUri, parentId).firstOrNull { it.displayName.equals(part, ignoreCase = true) } ?: return null
                    found = match
                    relativeParts.add(match.displayName)
                    if (index < parts.lastIndex) {
                        if (!match.isDirectory) return null
                        parentId = match.documentId
                    }
                }
            }
        }
        return found?.let { ResolvedPs1Document(it, relativeParts.toList()) }
    }

    private fun readPs1Descriptor(uri: Uri): String {
        val bytes = contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: error("Could not read the PS1 CUE/M3U descriptor.")
        require(bytes.size <= 2 * 1024 * 1024) { "The PS1 CUE/M3U descriptor is unexpectedly large." }
        return bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
    }

    private fun discTrackReferences(contents: String): List<String> {
        val fileLine = Regex("(?im)^\\s*(?:FILE|DATAFILE|AUDIOFILE)\\s+(?:\"([^\"]+)\"|'([^']+)'|(\\S+))\\s+.*$")
        return fileLine.findAll(contents).mapNotNull { match ->
            match.groupValues.drop(1).firstOrNull { it.isNotBlank() }
        }.toList()
    }

    private fun copyPs1SafDocument(source: Ps1SafDocument, target: File) {
        target.parentFile?.mkdirs()
        val stamp = File(target.parentFile, target.name + ".arcshell-source")
        val stampText = "${source.documentId}\n${source.size}\n${source.lastModified}"
        if (source.size >= 0L && target.isFile && target.length() == source.size && stamp.isFile && stamp.readText() == stampText) return
        val temporary = File(target.parentFile, target.name + ".partial")
        contentResolver.openInputStream(source.uri)?.use { input ->
            FileOutputStream(temporary).use { output -> input.copyTo(output, 1024 * 1024) }
        } ?: error("Could not read PS1 disc file ${source.displayName}.")
        if (source.size >= 0L && temporary.length() != source.size) {
            temporary.delete()
            error("PS1 disc file ${source.displayName} changed while it was being copied.")
        }
        if (!temporary.renameTo(target)) {
            temporary.copyTo(target, overwrite = true)
            temporary.delete()
        }
        if (source.size >= 0L) stamp.writeText(stampText)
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
            if (platform.equals("PS2", ignoreCase = true) || core.libraryName.contains("mupen64plus") || core.libraryName.contains("citra")) openGLESVersion = 3
            systemDirectory = File(filesDir, "system").apply { mkdirs() }.absolutePath
            savesDirectory = File(filesDir, "saves").apply { mkdirs() }.absolutePath
            shader = if (platform.equals("PS2", ignoreCase = true) || platform.equals("PS1", ignoreCase = true)) ShaderConfig.Default else ShaderConfig.Sharp
            preferLowLatencyAudio = true
            rumbleEventsEnabled = true
            if (core.libraryName.contains("armsx2")) {
                variables = arrayOf(
                    Variable("armsx2_renderer", "OpenGL", "ARMSX2 graphics renderer"),
                    Variable("armsx2_upscale", "1x (native)", "ARMSX2 internal resolution")
                )
            } else if (core.libraryName.contains("pcsx_rearmed")) {
                // Keep the PS1 core on its native-resolution ARM/x86 dynarec path.
                // Auto threading enables the GPU worker on multi-core phones such as
                // Snapdragon 680 without imposing it on smaller devices.
                variables = arrayOf(
                    Variable("pcsx_rearmed_drc", "enabled", "PS1 dynamic recompiler"),
                    Variable("pcsx_rearmed_drc_thread", "Auto", "PS1 dynarec threading"),
                    Variable("pcsx_rearmed_gpu_thread_rendering", "Auto", "PS1 threaded GPU rendering")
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
                    if (!pauseMenuVisible) TouchControls(view, platform, Modifier.fillMaxSize())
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
            // Select a joypad on every core after loadGame and retro_init. Several cores
            // leave port 0 disconnected until the frontend explicitly selects a device.
            view.getGLRetroEvents().first { it == GLRetroView.GLRetroEvents.SurfaceCreated }
            val controllerType = runCatching {
                val portZeroTypes = view.getControllers().firstOrNull().orEmpty()
                when {
                    core.libraryName.contains("citra", ignoreCase = true) ->
                        portZeroTypes.firstOrNull { it.description?.contains("Nintendo 3DS", ignoreCase = true) == true }?.id
                            ?: portZeroTypes.firstOrNull { it.description?.contains("3DS", ignoreCase = true) == true }?.id
                    else -> portZeroTypes.firstOrNull { it.description?.contains("DualShock 2", ignoreCase = true) == true }?.id
                }
            }.getOrNull() ?: 1 // RETRO_DEVICE_JOYPAD is the libretro fallback.
            view.setControllerType(0, controllerType)
            if (core.libraryName.contains("citra", ignoreCase = true)) {
                Log.i("ArcShellInput", "Citra port 0 controller type=$controllerType")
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

@Composable private fun TouchControls(view: GLRetroView, platform: String, modifier: Modifier) {
    BoxWithConstraints(modifier) {
        val compact = maxWidth < 600.dp
        val stickSize = if (compact) (maxWidth * 0.24f).coerceIn(80.dp, 108.dp) else 116.dp
        val buttonSize = if (compact) 40 else 48
        val isNintendoDs = platform.equals("Nintendo DS", ignoreCase = true)
        val isNintendo3Ds = platform.equals("Nintendo 3DS", ignoreCase = true)
        if (isNintendoDs) {
            // DS games use the D-pad, face buttons, shoulders, and the touch surface.
            // Keep analog sticks and center controls off the two-screen picture.
            Row(Modifier.align(Alignment.TopStart).padding(start = 18.dp, top = 28.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PadKey("L", KeyEvent.KEYCODE_BUTTON_L1, view, if (compact) 38 else 42)
            }
            Row(Modifier.align(Alignment.TopEnd).padding(end = if (compact) 106.dp else 130.dp, top = 28.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PadKey("R", KeyEvent.KEYCODE_BUTTON_R1, view, if (compact) 38 else 42)
            }
            DirectionPad(view, buttonSize, Modifier.align(Alignment.BottomStart).padding(start = 16.dp, bottom = 24.dp))
            FaceButtons(view, buttonSize, Modifier.align(Alignment.BottomEnd).padding(end = 16.dp, bottom = 24.dp))
            Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 14.dp), horizontalArrangement = Arrangement.spacedBy(10.dp), verticalAlignment = Alignment.CenterVertically) {
                PadKey("SELECT", KeyEvent.KEYCODE_BUTTON_SELECT, view, if (compact) 36 else 42)
                PadKey("START", KeyEvent.KEYCODE_BUTTON_START, view, if (compact) 36 else 42)
            }
        } else if (isNintendo3Ds) {
            // Match the handheld's control layout and keep the controls off the two screens.
            // The controller bridge converts Android A/B and X/Y to the corresponding
            // RetroPad buttons, so these Android key codes deliberately look reversed.
            val threeDsStickSize = if (compact) 82.dp else 94.dp
            val threeDsButtonSize = if (compact) 38 else 44
            val dpadBottom = threeDsStickSize + if (compact) 92.dp else 104.dp
            Row(Modifier.align(Alignment.TopStart).padding(start = 14.dp, top = 26.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                PadKey("L", KeyEvent.KEYCODE_BUTTON_L1, view, if (compact) 36 else 40)
                PadKey("SELECT", KeyEvent.KEYCODE_BUTTON_SELECT, view, if (compact) 36 else 40)
            }
            Row(Modifier.align(Alignment.TopEnd).padding(end = if (compact) 104.dp else 132.dp, top = 26.dp), horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                PadKey("R", KeyEvent.KEYCODE_BUTTON_R1, view, if (compact) 36 else 40)
                PadKey("START", KeyEvent.KEYCODE_BUTTON_START, view, if (compact) 36 else 40)
            }
            DirectionPad(
                view,
                if (compact) 36 else 42,
                Modifier.align(Alignment.BottomStart).padding(start = 14.dp, bottom = dpadBottom)
            )
            AnalogStick(
                view,
                GLRetroView.MOTION_SOURCE_ANALOG_LEFT,
                "Circle Pad",
                diameter = threeDsStickSize,
                modifier = Modifier.align(Alignment.BottomStart).padding(start = 16.dp, bottom = 14.dp),
                dpadFromAnalog = false
            )
            Nintendo3DSFaceButtons(
                view,
                threeDsButtonSize,
                Modifier.align(Alignment.BottomEnd).padding(end = 14.dp, bottom = dpadBottom)
            )
            // Optional C-stick input for New Nintendo 3DS titles that use it.
            AnalogStick(
                view,
                GLRetroView.MOTION_SOURCE_ANALOG_RIGHT,
                "C-Stick",
                diameter = if (compact) 68.dp else 78.dp,
                modifier = Modifier.align(Alignment.BottomEnd).padding(end = 22.dp, bottom = 20.dp),
                dpadFromAnalog = false
            )
        } else {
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
}

@Composable private fun Nintendo3DSFaceButtons(view: GLRetroView, size: Int, modifier: Modifier = Modifier) {
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(7.dp)) {
        PadKey("X", KeyEvent.KEYCODE_BUTTON_Y, view, size)
        Row(horizontalArrangement = Arrangement.spacedBy(7.dp), verticalAlignment = Alignment.CenterVertically) {
            PadKey("Y", KeyEvent.KEYCODE_BUTTON_X, view, size)
            Spacer(Modifier.size(size.dp))
            PadKey("A", KeyEvent.KEYCODE_BUTTON_B, view, size)
        }
        PadKey("B", KeyEvent.KEYCODE_BUTTON_A, view, size)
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

@Composable private fun AnalogStick(
    view: GLRetroView,
    motionSource: Int,
    label: String,
    diameter: Dp = 128.dp,
    modifier: Modifier = Modifier,
    dpadFromAnalog: Boolean = true
) {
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
                if (dpadFromAnalog && motionSource == GLRetroView.MOTION_SOURCE_ANALOG_LEFT) {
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
            try {
                tryAwaitRelease()
            } finally {
                view.sendKeyEvent(KeyEvent.ACTION_UP, keyCode)
            }
        })
    }) { Box(contentAlignment = Alignment.Center) { Text(label, style = MaterialTheme.typography.labelSmall) } }
}

