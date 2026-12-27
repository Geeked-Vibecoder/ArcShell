package dev.arcshell

import android.os.Bundle
import android.content.Intent
import android.provider.OpenableColumns
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.*
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.*
import androidx.compose.ui.platform.LocalConfiguration
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.documentfile.provider.DocumentFile
import dev.arcshell.catalog.CatalogRepository
import dev.arcshell.data.*
import dev.arcshell.download.DownloadWorker
import dev.arcshell.runner.RunnerRegistry
import androidx.work.WorkManager
import androidx.work.WorkInfo
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import coil.compose.AsyncImage
import java.io.File
import java.security.MessageDigest

private val Ink = Color(0xFF090B10)
private val Panel = Color(0xFF141821)
private val Accent = Color(0xFF9B8CFF)
private val Muted = Color(0xFF99A1B3)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Ink, surface = Panel)) { ArcShellApp() } }
    }
}

@Composable
private fun ArcShellApp() {
    val context = LocalContext.current
    val db = remember { LocalStore.get(context) }
    val games by db.games().observeAll().collectAsStateWithLifecycle(emptyList())
    val feeds by db.feeds().observeAll().collectAsStateWithLifecycle(emptyList())
    val scope = rememberCoroutineScope()
    val settings = remember { AppSettings(context) }
    val romRoot by settings.romRoot().collectAsStateWithLifecycle("")
    val xboxFrameGenerationDefault by settings.xboxFrameGenerationDefault().collectAsStateWithLifecycle(false)
    val ps2FrameInterpolationDefault by settings.ps2FrameInterpolationDefault().collectAsStateWithLifecycle(false)
    val xboxFrameGenerationPreset by settings.xboxFrameGenerationPreset().collectAsStateWithLifecycle(2)
    val xboxFrameGenerationFlowScale by settings.xboxFrameGenerationFlowScale().collectAsStateWithLifecycle(1.0f)
    LaunchedEffect(Unit) {
        // Remove the old metadata-only placeholder from libraries created by earlier builds.
        db.games().remove("demo-homebrew")
    }

    var tab by remember { mutableStateOf("Library") }
    var grid by remember { mutableStateOf(true) }
    var feedUrl by remember { mutableStateOf("") }
    var status by remember { mutableStateOf("Ready · local library stays on this device") }
    var dialog by remember { mutableStateOf<String?>(null) }
    var gameToAssign by remember { mutableStateOf<GameEntity?>(null) }
    var pendingAssignments by remember { mutableStateOf<List<GameEntity>>(emptyList()) }
    val importer = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val (name, platform) = withContext(Dispatchers.IO) {
                val display = displayName(context, uri)
                val detected = dev.arcshell.runner.CoreRegistry.detectPlatform(display)
                    ?: if (hasXboxXisoHeader(context, uri)) "Original Xbox" else null
                display to detected
            }
            val game = GameEntity(localGameId(uri.toString()), name, platform ?: "Other", localPath = uri.toString(), runnerType = "AUTO")
            db.games().put(game)
            if (platform == null) gameToAssign = game else status = "Imported $name · $platform"
        }
    }
    val folderPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri ->
        if (treeUri != null) scope.launch {
            runCatching { context.contentResolver.takePersistableUriPermission(treeUri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            status = "Scanning ROM folder and subfolders…"
            runCatching {
                withContext(Dispatchers.IO) { scanRomFolder(context, treeUri) }
            }.onSuccess { result ->
                db.games().putAll(result.detected + result.ambiguous)
                if (result.ambiguous.isNotEmpty()) {
                    pendingAssignments = result.ambiguous.drop(1)
                    gameToAssign = result.ambiguous.first()
                }
                status = buildString {
                    append("Scanned ${result.filesSeen} files · imported ${result.detected.size} detected games")
                    if (result.ambiguous.isNotEmpty()) append(" · ${result.ambiguous.size} need a console choice")
                    if (result.ignoredFiles > 0) append(" · skipped ${result.ignoredFiles} non-game files")
                }
            }.onFailure { status = "Could not scan folder: ${it.message ?: "file access failed"}" }
        }
    }
    val landscape = LocalConfiguration.current.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE

    Row(Modifier.fillMaxSize().background(Ink)) {
        if (landscape) {
            NavigationRail(containerColor = Ink, modifier = Modifier.fillMaxHeight()) {
                Spacer(Modifier.height(12.dp)); listOf("Library", "Catalog", "Guide", "Settings").forEach { item ->
                    NavigationRailItem(selected = tab == item, onClick = { tab = item }, icon = { Icon(tabIcon(item), null) }, label = { Text(item) })
                }
            }
        }
        Column(Modifier.fillMaxSize().weight(1f)) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("ARCSHELL", color = Accent, style = MaterialTheme.typography.labelLarge, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                    Text(when(tab) { "Library" -> "Your console library"; "Catalog" -> "Homebrew catalog"; "Guide" -> "Get started with ArcShell"; else -> "System settings" }, color = Color.White, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                }
                Surface(color = Panel, shape = RoundedCornerShape(50)) { Text("●  READY", color = Color(0xFF7CE0B0), modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp), style = MaterialTheme.typography.labelSmall) }
            }
            Box(Modifier.weight(1f).fillMaxWidth()) {
            when (tab) {
                "Library" -> LibraryScreen(games, grid, { grid = !grid }, { importer.launch(arrayOf("*/*")) }, { folderPicker.launch(null) }, { game ->
                    when (val result = RunnerRegistry().launch(context, game)) {
                        is dev.arcshell.runner.RunnerResult.Launched -> { scope.launch { db.games().put(game.copy(lastPlayed = System.currentTimeMillis())) }; status = "Launching ${game.title}" }
                        is dev.arcshell.runner.RunnerResult.Failed -> dialog = result.message
                    }
                })
                "Catalog" -> CatalogScreen(games, romRoot, feeds.map { it.url }, feedUrl, { feedUrl = it }, { url ->
                    scope.launch { try { val count = CatalogRepository(db.games(), settings).refresh(url); db.feeds().syncedUrl(url, System.currentTimeMillis()); status = "Synced $count entries from feed" } catch (e: Exception) { status = "Feed error: ${e.message}" } }
                }, { game ->
                    if (game.downloadUrl.isBlank()) dialog = "This sample entry has no download URL. Add a legal homebrew feed in Settings."
                    else { DownloadWorker.enqueue(context, game.id, game.downloadUrl, game.platform, game.sha256, game.title, romRoot); status = "Download queued: ${game.title}" }
                }, { game ->
                    when (val result = RunnerRegistry().launch(context, game)) { is dev.arcshell.runner.RunnerResult.Launched -> { scope.launch { db.games().put(game.copy(lastPlayed = System.currentTimeMillis())) }; status = "Launching ${game.title}" }; is dev.arcshell.runner.RunnerResult.Failed -> dialog = result.message }
                })
                "Guide" -> GuideScreen(
                    onLibrary = { tab = "Library" },
                    onCatalog = { tab = "Catalog" },
                    onSettings = { tab = "Settings" }
                )
                else -> SettingsScreen(feeds, romRoot, feedUrl, xboxFrameGenerationDefault, xboxFrameGenerationPreset, xboxFrameGenerationFlowScale, ps2FrameInterpolationDefault, { enabled ->
                    scope.launch { settings.setXboxFrameGenerationDefault(enabled); status = if (enabled) "Xbox frame generation enabled as the default" else "Xbox frame generation disabled as the default" }
                }, { preset -> scope.launch { settings.setXboxFrameGenerationPreset(preset); status = "Xbox frame generation preset saved" } },
                    { scale -> scope.launch { settings.setXboxFrameGenerationFlowScale(scale); status = "Xbox flow scale saved" } },
                    { enabled -> scope.launch { settings.setPs2FrameInterpolationDefault(enabled); status = if (enabled) "PS2 frame interpolation enabled as the default" else "PS2 frame interpolation disabled as the default" } },
                    { feedUrl = it }, { name, url ->
                    scope.launch { runCatching { db.feeds().put(FeedEntity(name = name.ifBlank { "Custom feed" }, url = url)); status = "Feed added" }.onFailure { status = it.message ?: "Could not add feed" } }
                }, { id -> scope.launch { db.feeds().remove(id); status = "Feed removed" } }, { url ->
                    scope.launch { try { val count = CatalogRepository(db.games(), settings).refresh(url); db.feeds().syncedUrl(url, System.currentTimeMillis()); status = "Synced $count entries" } catch (e: Exception) { status = "Feed error: ${e.message}" } }
                }, { path -> scope.launch { settings.setRomRoot(path); status = "ROM folder preference saved" } })
            }
            }
            Text(status, color = Muted, style = MaterialTheme.typography.labelSmall, modifier = Modifier.padding(start = 22.dp, end = 22.dp, top = 8.dp, bottom = if (landscape) 14.dp else 2.dp))
            if (!landscape) NavigationBar(containerColor = Ink) {
                listOf("Library", "Catalog", "Guide", "Settings").forEach { item -> NavigationBarItem(selected = tab == item, onClick = { tab = item }, icon = { Icon(tabIcon(item), null) }, label = { Text(item) }) }
            }
        }
    }
    dialog?.let { message -> AlertDialog(onDismissRequest = { dialog = null }, title = { Text("ArcShell") }, text = { Text(message) }, confirmButton = { TextButton(onClick = { dialog = null }) { Text("OK") } }, containerColor = Panel) }
    gameToAssign?.let { pending ->
        fun advanceAssignment() {
            gameToAssign = pendingAssignments.firstOrNull()
            pendingAssignments = pendingAssignments.drop(1)
        }
        AlertDialog(onDismissRequest = { gameToAssign = null }, title = { Text("Choose console") },
            text = { Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                Text("ArcShell could not identify ${pending.title}. Choose the system this file belongs to.${if (pendingAssignments.isNotEmpty()) " ${pendingAssignments.size} more waiting." else ""}", color = Muted)
                dev.arcshell.runner.CoreRegistry.platformChoices.forEach { platform ->
                    TextButton(onClick = {
                        val translation = platform in listOf("PS3", "Nintendo Switch", "Windows PC")
                        val updated = pending.copy(platform = platform, runnerType = if (translation) "TRANSLATION_LAYER" else "AUTO")
                        scope.launch { db.games().put(updated) }
                        status = "Assigned ${pending.title} · $platform"
                        advanceAssignment()
                    }, modifier = Modifier.fillMaxWidth()) { Text(platform, modifier = Modifier.fillMaxWidth()) }
                }
            } }, confirmButton = { TextButton(onClick = { advanceAssignment() }) { Text("Later") } }, containerColor = Panel)
    }
}

@Composable private fun tabIcon(item: String) = when(item) { "Library" -> Icons.Default.SportsEsports; "Catalog" -> Icons.Default.Explore; "Guide" -> Icons.Default.MenuBook; else -> Icons.Default.Settings }

@Composable
private fun LibraryScreen(games: List<GameEntity>, grid: Boolean, onToggle: () -> Unit, onImport: () -> Unit, onScanFolder: () -> Unit, onPlay: (GameEntity) -> Unit) {
    var query by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("All") }
    val visibleGames = remember(games, query, filter) {
        games.filter { game ->
            val matchesQuery = query.isBlank() || game.title.contains(query, true) || game.platform.contains(query, true)
            val matchesFilter = when (filter) { "Installed" -> game.localPath.isNotBlank(); "Recent" -> game.lastPlayed > 0L; else -> true }
            matchesQuery && matchesFilter
        }.let { list -> if (filter == "Recent") list.sortedByDescending { it.lastPlayed } else list }
    }
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp)) {
        Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("${games.size} ITEMS", color = Muted, style = MaterialTheme.typography.labelMedium, modifier = Modifier.weight(1f))
            OutlinedButton(onClick = onToggle) { Icon(if (grid) Icons.Default.ViewCarousel else Icons.Default.GridView, null); Spacer(Modifier.width(6.dp)); Text(if (grid) "Carousel" else "Grid") }
        }
        Row(Modifier.fillMaxWidth().padding(bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(onClick = onImport, modifier = Modifier.weight(1f)) { Icon(Icons.Default.Add, null); Text(" Import file") }
            OutlinedButton(onClick = onScanFolder, modifier = Modifier.weight(1f)) { Icon(Icons.Default.FolderOpen, null); Text(" Scan folder") }
        }
        OutlinedTextField(query, { query = it }, modifier = Modifier.fillMaxWidth(), singleLine = true, leadingIcon = { Icon(Icons.Default.Search, null) }, trailingIcon = { if (query.isNotEmpty()) IconButton(onClick = { query = "" }) { Icon(Icons.Default.Close, "Clear search") } }, placeholder = { Text("Search games or consoles") })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 10.dp)) {
            listOf("All", "Installed", "Recent").forEach { option -> FilterChip(selected = filter == option, onClick = { filter = option }, label = { Text(option) }) }
        }
        if (games.isEmpty()) EmptyPanel("Your library is waiting", "Import a local game file or find legal homebrew in Catalog.")
        else if (visibleGames.isEmpty()) EmptyPanel("No matching games", "Try another search or switch the library filter.")
        else if (grid) LazyVerticalGrid(columns = GridCells.Adaptive(minSize = 155.dp), horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 12.dp)) { items(visibleGames, key = { it.id }) { GameCard(it, onPlay, Modifier.height(245.dp)) } }
        else LazyRow(horizontalArrangement = Arrangement.spacedBy(14.dp), contentPadding = PaddingValues(bottom = 12.dp)) { items(visibleGames, key = { it.id }) { GameCard(it, onPlay, Modifier.width(280.dp).fillMaxHeight()) } }
    }
}

@Composable private fun GuideScreen(onLibrary: () -> Unit, onCatalog: () -> Unit, onSettings: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        GuidePanel("1 · Add a game", "In Library, tap Import file for one game or Scan folder to search that folder and all nested folders. ArcShell detects consoles from file types and folder names; it asks you only when a disc image is ambiguous.", "Open Library", onLibrary)
        GuidePanel("2 · Start playing", "Tap Play on an imported game. The app uses its bundled core for supported systems. Touch controls include a D-pad, two analog sticks, face buttons, and shoulder buttons. Compatible Bluetooth or USB controllers can also send input.", "Go to Library", onLibrary)
        GuidePanel("3 · PlayStation", "The bundled PS1 core supports CUE, CHD, PBP, M3U, CCD, TOC, and MDF disc files. Use Scan folder for CUE/M3U/CCD/TOC/MDF sets so referenced tracks and optional MDS sidecars can be staged together. BIN/IMG/ISO need a PS1 folder hint or manual console assignment. You can import your SCPH-1001 BIOS in Settings → PS1 firmware; the core has an HLE fallback if no BIOS is set.", "PS1 firmware settings", onSettings)
        GuidePanel("Nintendo DS and Nintendo 64", "Import a .nds game for melonDS or a .z64, .n64, or .v64 game for Mupen64Plus Next. DS BIOS and firmware files are optional; N64 cartridge games need no BIOS. DS uses the D-pad, face buttons, L/R, and direct touch on the game screen for stylus input. Both systems use bundled cores on ARM64 phones and x86_64 Android emulators. Compatibility varies by game.", "Go to Library", onLibrary)
        GuidePanel("Nintendo 3DS", "Citra supports .3ds, .cci, .3dsx, .cxi, .app, and .elf files. Encrypted games need aes_keys.txt dumped from your own 3DS; import it in Settings → Nintendo 3DS keys. The 3DS overlay has the handheld's A/B/X/Y positions, D-pad, Circle Pad, C-Stick, L/R, Start/Select, and direct touchscreen input on the game screen. Citra is experimental and can be demanding, so start at native resolution and expect game-specific limits.", "3DS key settings", onSettings)
        GuidePanel("4 · Set up PS2", "Import a BIOS dumped from your own PS2 in Settings → PS2 firmware. Then import your PS2 game image and launch it from Library. ArcShell selects its PS2 core for your device, starts at native 1× resolution, and uses OpenGL ES on ARM64. Speed and compatibility still vary by game and device.", "PS2 settings", onSettings)
        GuidePanel("5 · Prepare Original Xbox", "Open Settings → Original Xbox firmware and import the 512 byte MCPX 1.0 boot ROM and Complex 4627 BIOS dumped from your own console. ArcShell creates its clean starter HDD on first launch. In Library, import an Xbox XISO (.xiso) or compatible Xbox-format (.iso) image; a raw Redump ISO needs conversion to XISO first.", "Xbox settings", onSettings)
        GuidePanel("6 · Play Original Xbox", "Tap Play on the Xbox game. It opens in landscape with Xbox touch controls: left stick moves, right stick looks, A/B/X/Y are the face buttons, and LB/RB/LT/RT are on the left control cluster. Tap Pause at the top to resume or exit to Library. Save from inside the game; xemu does not support ArcShell save states. Xbox is experimental. Halo's first-level 3D interior and tutorial controls have been verified in MuMu, but other games and physical Android devices still need testing.", "Go to Library", onLibrary)
        GuidePanel("7 · Xbox frame generation", "Open Settings → Xbox frame generation to set the default, or toggle it per game from the Xbox pause menu. It synthesizes an optical-flow midpoint. The renderer measures actual cadence and presents midpoint plus real frames when the display has refresh budget; at 60/60 it uses one midpoint to avoid throttling. The Performance preset reduces GPU work. Unsupported Vulkan formats fall back to normal frames.", "Frame generation settings", onSettings)
        GuidePanel("8 · PS2 frame interpolation", "Open Settings → PS2 frame interpolation to enable its experimental GLES midpoint blend. It biases fast-changing pixels toward the current frame to reduce trails. The renderer uses measured cadence to present midpoint plus real frames only when the display has refresh budget; at 60/60 it uses one midpoint. This is a lightweight blend, not Xbox optical flow.", "PS2 frame interpolation settings", onSettings)
        GuidePanel("9 · Pause and save", "For cores that support save states, tap Pause or press Android Back, choose one of five slots, then save or load an occupied slot. Existing single-slot saves remain available in slot 1. Xbox uses its in-game saves on the emulated HDD instead of save states.", null, {})
        GuidePanel("10 · Find homebrew", "Catalog is for legal homebrew and feeds you trust. Add a feed in Settings, then sync it from Catalog. ArcShell does not include commercial game files or console firmware.", "Open Catalog", onCatalog)
        GuidePanel("If a game will not start", "Check that the file is fully copied and assigned to the right console. For PS2, confirm a valid BIOS is imported. For Xbox, confirm both firmware files are ready in Settings and use an Xbox-format image. Xbox compatibility still varies by game and Android GPU; close and relaunch the title if a scene fails to draw, then report the game and device in the project issue tracker.", null, {})
    }
}

@Composable private fun GuidePanel(title: String, body: String, action: String?, onAction: () -> Unit) {
    Surface(color = Panel, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp)) {
            Text(title, color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Text(body, color = Muted, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 6.dp))
            if (action != null) TextButton(onClick = onAction, contentPadding = PaddingValues(start = 0.dp, top = 6.dp, end = 12.dp, bottom = 0.dp)) { Text(action) }
        }
    }
}

@Composable private fun GameCard(game: GameEntity, onPlay: (GameEntity) -> Unit, modifier: Modifier = Modifier) {
    Surface(modifier, color = Panel, shape = RoundedCornerShape(20.dp), border = BorderStroke(1.dp, Color(0xFF252B38))) {
        Column(Modifier.fillMaxSize().padding(16.dp)) {
            Box(Modifier.weight(1f).fillMaxWidth().background(Color(0xFF202738), RoundedCornerShape(14.dp)), contentAlignment = Alignment.Center) {
                if (game.coverUrl.isNotBlank()) AsyncImage(model = game.coverUrl, contentDescription = "${game.title} cover", modifier = Modifier.fillMaxSize()) else Column(horizontalAlignment = Alignment.CenterHorizontally) { Icon(Icons.Default.SportsEsports, null, tint = Accent, modifier = Modifier.size(48.dp)); Text(game.platform.ifBlank { "UNASSIGNED" }.uppercase(), color = Muted, style = MaterialTheme.typography.labelSmall) }
                Surface(Modifier.align(Alignment.TopStart).padding(10.dp), color = Color(0xFF30294C), shape = RoundedCornerShape(8.dp)) { Text(game.platform, color = Accent, modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp), style = MaterialTheme.typography.labelSmall) }
            }
            Spacer(Modifier.height(12.dp)); Text(game.title, color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(if (game.localPath.isBlank()) "Not installed · ${formatSize(game.fileSizeBytes)}" else "Ready · ${game.runnerType} · ${if (game.lastPlayed > 0) "played before" else "not played yet"}", color = Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 3.dp))
            Spacer(Modifier.height(10.dp)); Button(onClick = { onPlay(game) }, modifier = Modifier.fillMaxWidth()) { Icon(if (game.localPath.isBlank()) Icons.Default.Download else Icons.Default.PlayArrow, null); Text(if (game.localPath.isBlank()) "  Open / download" else "  Play") }
        }
    }
}

@Composable private fun CatalogScreen(games: List<GameEntity>, romRoot: String, feedUrls: List<String>, url: String, onUrl: (String) -> Unit, onSync: (String) -> Unit, onDownload: (GameEntity) -> Unit, onPlay: (GameEntity) -> Unit) {
    val context = LocalContext.current
    Column(Modifier.fillMaxSize().padding(horizontal = 18.dp)) {
        Surface(color = Panel, shape = RoundedCornerShape(16.dp)) { Row(Modifier.fillMaxWidth().padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(url, onUrl, modifier = Modifier.weight(1f), label = { Text("Catalog manifest URL") }, singleLine = true, placeholder = { Text("http://192.168.1.20:8000/catalog.json") })
            Spacer(Modifier.width(8.dp)); Button(onClick = { if (url.isNotBlank()) onSync(url) }) { Icon(Icons.Default.Sync, null); Text(" Sync") }
        } }
        Spacer(Modifier.height(14.dp)); Text("LEGAL HOMEBREW & USER FEEDS", color = Muted, style = MaterialTheme.typography.labelMedium, modifier = Modifier.padding(bottom = 8.dp))
        if (games.isEmpty()) EmptyPanel("No catalog entries yet", "Add a feed URL in Settings or sync a manifest above.") else LazyColumn(verticalArrangement = Arrangement.spacedBy(10.dp), contentPadding = PaddingValues(bottom = 10.dp)) {
            items(games, key = { it.id }) { game ->
                val work by remember(game.id) { WorkManager.getInstance(context).getWorkInfosForUniqueWorkFlow("download-${game.id}").map { it.firstOrNull() } }.collectAsState(initial = null)
                val state = work?.state
                val pct = work?.progress?.getInt("progress", 0) ?: 0
                Surface(color = Panel, shape = RoundedCornerShape(16.dp)) { Row(Modifier.fillMaxWidth().padding(14.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(color = Color(0xFF202738), shape = RoundedCornerShape(12.dp)) { Icon(Icons.Default.SportsEsports, null, tint = Accent, modifier = Modifier.padding(14.dp).size(26.dp)) }
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(game.title, color = Color.White, fontWeight = FontWeight.SemiBold)
                        Text("${game.platform} · ${formatSize(game.fileSizeBytes)}", color = Muted, style = MaterialTheme.typography.bodySmall)
                        if (game.description.isNotBlank()) Text(game.description, color = Muted, maxLines = 2, style = MaterialTheme.typography.bodySmall)
                        if (state == WorkInfo.State.FAILED) Text(work?.outputData?.getString("error") ?: "Download failed", color = Color(0xFFFF8B8B), style = MaterialTheme.typography.labelSmall)
                        if (state == WorkInfo.State.RUNNING || state == WorkInfo.State.ENQUEUED) {
                            Spacer(Modifier.height(8.dp)); LinearProgressIndicator(progress = { pct / 100f }, modifier = Modifier.fillMaxWidth())
                            Text(if (state == WorkInfo.State.RUNNING) "Downloading · $pct%" else "Queued", color = Muted, style = MaterialTheme.typography.labelSmall)
                        }
                    }
                    if (game.localPath.isNotBlank()) Button(onClick = { onPlay(game) }) { Text("Play") }
                    else if (state == WorkInfo.State.RUNNING || state == WorkInfo.State.ENQUEUED) {
                        Column(horizontalAlignment = Alignment.End) {
                            TextButton(onClick = { WorkManager.getInstance(context).cancelUniqueWork("download-${game.id}") }) { Text("Pause") }
                            TextButton(onClick = {
                                WorkManager.getInstance(context).cancelUniqueWork("download-${game.id}")
                                val safe = game.title.replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "${game.id}.bin" }
                                File(if (romRoot.isBlank()) File(context.getExternalFilesDir(null), "roms") else File(romRoot), "${game.platform.replace(Regex("[^A-Za-z0-9_-]"), "_")}/$safe").delete()
                            }) { Text("Cancel") }
                        }
                    } else {
                        Button(onClick = { onDownload(game) }) { Text(if (state == WorkInfo.State.CANCELLED || state == WorkInfo.State.FAILED) "Resume" else "Download") }
                    }
                } }
            }
        }
        if (feedUrls.isNotEmpty()) Text("Connected: ${feedUrls.joinToString()}", color = Muted, style = MaterialTheme.typography.labelSmall, maxLines = 1)
    }
}
@Composable private fun SettingsScreen(feeds: List<FeedEntity>, romRoot: String, feedUrl: String, xboxFrameGenerationDefault: Boolean, xboxFrameGenerationPreset: Int, xboxFrameGenerationFlowScale: Float, ps2FrameInterpolationDefault: Boolean, onFrameGenerationDefault: (Boolean) -> Unit, onFrameGenerationPreset: (Int) -> Unit, onFrameGenerationFlowScale: (Float) -> Unit, onPs2FrameInterpolationDefault: (Boolean) -> Unit, onUrl: (String) -> Unit, onAdd: (String, String) -> Unit, onRemove: (Long) -> Unit, onRefresh: (String) -> Unit, onRomRoot: (String) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val appSettings = remember(context) { AppSettings(context) }
    val xboxForceDoublePresent by appSettings.xboxForceDoublePresentDefault().collectAsStateWithLifecycle(false)
    val ps2ForceDoublePresent by appSettings.ps2ForceDoublePresentDefault().collectAsStateWithLifecycle(false)
    var biosStatus by remember { mutableStateOf("") }
    var ps1BiosStatus by remember { mutableStateOf(readPs1BiosStatus(context)) }
    var citraKeysStatus by remember { mutableStateOf(readCitraKeysStatus(context)) }
    var xboxMcpXStatus by remember { mutableStateOf(xboxFirmwareStatus(context, "mcpx_1.0.bin", 512L)) }
    var xboxBiosStatus by remember { mutableStateOf(readXboxBiosStatus(context)) }
    val ps1BiosPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            runCatching {
                val bytes = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("Could not read the selected PS1 BIOS file")
                }
                require(bytes.size == 524_288) { "The SCPH-1001 BIOS must be exactly 512 KB" }
                val md5 = MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
                require(md5.equals("924e392ed05558ffdb115408c263dccf", ignoreCase = true)) {
                    "This file does not match the SCPH-1001 BIOS checksum"
                }
                withContext(Dispatchers.IO) {
                    val folder = File(context.filesDir, "system").apply { mkdirs() }
                    val destination = File(folder, "scph1001.bin")
                    val temporary = File(folder, "scph1001.bin.partial")
                    temporary.writeBytes(bytes)
                    if (!temporary.renameTo(destination)) {
                        temporary.copyTo(destination, overwrite = true)
                        temporary.delete()
                    }
                    destination
                }
                ps1BiosStatus = "SCPH-1001 ready · verified 512 KB"
            }.onFailure { ps1BiosStatus = "PS1 BIOS import failed: ${it.message}" }
        }
    }
    val citraKeysPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            runCatching {
                val bytes = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                        ?: error("Could not read the selected 3DS key file")
                }
                require(bytes.isNotEmpty() && bytes.size <= 1024 * 1024) { "Choose a non-empty aes_keys.txt file under 1 MB" }
                val text = bytes.toString(Charsets.UTF_8)
                require(text.lineSequence().any { line -> Regex("(?i)^\\s*[^#=]+\\s*=\\s*[0-9a-f]{32}(?:\\s*(?:#.*)?)?$").matches(line) }) {
                    "This does not look like a Citra aes_keys.txt file"
                }
                withContext(Dispatchers.IO) {
                    val folder = File(context.filesDir, "saves/Citra/sysdata").apply { mkdirs() }
                    val target = File(folder, "aes_keys.txt")
                    val temporary = File(folder, "aes_keys.txt.partial")
                    temporary.writeBytes(bytes)
                    if (!temporary.renameTo(target)) {
                        temporary.copyTo(target, overwrite = true)
                        temporary.delete()
                    }
                }
                citraKeysStatus = "3DS keys ready · ${bytes.size} bytes"
            }.onFailure { citraKeysStatus = "3DS key import failed: ${it.message}" }
        }
    }
    val ps2BiosPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            runCatching {
                val name = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                } ?: "ps2-bios.bin"
                val safeName = name.substringAfterLast('/').replace(Regex("[^A-Za-z0-9._-]"), "_").ifBlank { "ps2-bios.bin" }
                val folder = File(context.filesDir, "system/pcsx2/bios").apply { mkdirs() }
                val target = File(folder, safeName)
                context.contentResolver.openInputStream(uri)?.use { input -> target.outputStream().use { output -> input.copyTo(output) } }
                    ?: error("Could not read the selected BIOS file")
                biosStatus = "Imported ${target.name} · ${target.length()} bytes"
            }.onFailure { biosStatus = "BIOS import failed: ${it.message}" }
        }
    }
    val xboxMcpXPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            runCatching {
                val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("Could not read the selected MCPX file")
                require(bytes.size == 512) { "MCPX boot ROM must be exactly 512 bytes" }
                val md5 = MessageDigest.getInstance("MD5").digest(bytes).joinToString("") { "%02x".format(it) }
                require(md5.equals("d49c52a4102f6df7bcf8d0617ac475ed", ignoreCase = true)) { "This 512 byte file does not match the expected Xbox MCPX 1.0 dump" }
                val folder = File(context.filesDir, "system/xemu").apply { mkdirs() }
                File(folder, "mcpx_1.0.bin").writeBytes(bytes)
                xboxMcpXStatus = "MCPX 1.0 ready · verified 512 bytes"
            }.onFailure { xboxMcpXStatus = "MCPX import failed: ${it.message}" }
        }
    }
    val xboxBiosPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            runCatching { context.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            runCatching {
                val folder = File(context.filesDir, "system/xemu").apply { mkdirs() }
                val target = File(folder, "Complex_4627v1.03.bin")
                val displayName = context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                    if (cursor.moveToFirst()) cursor.getString(0) else null
                }.orEmpty()
                val byteCount = if (displayName.endsWith(".zip", ignoreCase = true)) {
                    var copied = -1L
                    context.contentResolver.openInputStream(uri)?.use { raw ->
                        java.util.zip.ZipInputStream(raw).use { zip ->
                            while (true) {
                                val entry = zip.nextEntry ?: break
                                if (entry.name.substringAfterLast('/').equals("Complex_4627v1.03.bin", ignoreCase = true)) {
                                    copied = target.outputStream().use { output -> zip.copyTo(output, 64 * 1024).toLong() }
                                    break
                                }
                            }
                        }
                    } ?: error("Could not read the selected BIOS archive")
                    copied
                } else {
                    context.contentResolver.openInputStream(uri)?.use { input -> target.outputStream().use { output -> input.copyTo(output, 128 * 1024) } }
                        ?: error("Could not read the selected Xbox BIOS")
                    target.length()
                }
                require(byteCount == 1_048_576L || byteCount == 262_144L) { "Expected a 1 MB or 256 KB Complex Xbox BIOS; choose the BIOS file or its ZIP archive" }
                xboxBiosStatus = "Complex 4627 ready · ${byteCount / 1024} KB"
            }.onFailure { xboxBiosStatus = "Xbox BIOS import failed: ${it.message}" }
        }
    }
    var name by remember { mutableStateOf("") }; var folder by remember(romRoot) { mutableStateOf(romRoot) }
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 18.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
        SettingsPanel("Repository feeds", "Use your own catalog or a trusted homebrew/freeware feed.") {
            OutlinedTextField(name, { name = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Feed name") }, singleLine = true)
            OutlinedTextField(feedUrl, onUrl, modifier = Modifier.fillMaxWidth().padding(top = 8.dp), label = { Text("Manifest URL") }, singleLine = true)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { Button(onClick = { if (feedUrl.isNotBlank()) { onAdd(name, feedUrl); name = "" } }) { Icon(Icons.Default.Add, null); Text(" Add feed") } }
            feeds.forEach { feed -> Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) { Text(feed.name, color = Color.White, fontWeight = FontWeight.Medium); Text(feed.url, color = Muted, style = MaterialTheme.typography.bodySmall, maxLines = 1) }
                IconButton(onClick = { onRefresh(feed.url) }) { Icon(Icons.Default.Refresh, "Refresh feed", tint = Accent) }; IconButton(onClick = { onRemove(feed.id) }) { Icon(Icons.Default.DeleteOutline, "Remove feed", tint = Muted) }
            } }
            if (feeds.isEmpty()) Text("Add a trusted homebrew feed in Settings to browse available entries.", color = Muted, style = MaterialTheme.typography.bodySmall)
        }
        SettingsPanel("Storage", "Downloads default to app-specific external storage under roms/<platform>.") {
            OutlinedTextField(folder, { folder = it }, modifier = Modifier.fillMaxWidth(), label = { Text("Optional ROM root preference") }, placeholder = { Text("App default if blank") }, singleLine = true)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) { OutlinedButton(onClick = { onRomRoot(folder) }) { Text("Save preference") } }
        }
        SettingsPanel("PS1 firmware", "PCSX-ReARMed looks for scph1001.bin directly in system/. The SCPH-1001 BIOS is optional, but improves compatibility over the HLE fallback.") {
            Button(onClick = { ps1BiosPicker.launch(arrayOf("*/*")) }) { Icon(Icons.Default.FolderOpen, null); Text(" Import PS1 BIOS") }
            Text(ps1BiosStatus, color = Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
        }
        SettingsPanel("Nintendo 3DS keys", "Decrypted .3ds/.cci images usually need no keys. Encrypted images require aes_keys.txt dumped from your own 3DS; ArcShell stores it in Citra's app-private system data folder.") {
            Button(onClick = { citraKeysPicker.launch(arrayOf("text/plain", "text/*", "application/octet-stream", "*/*")) }) { Icon(Icons.Default.FolderOpen, null); Text(" Import 3DS keys") }
            Text(citraKeysStatus, color = Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
        }
        SettingsPanel("PS2 firmware", "PCSX2 requires a BIOS dumped from your own PS2. ArcShell stores it in system/pcsx2/bios.") {
            Button(onClick = { ps2BiosPicker.launch(arrayOf("*/*")) }) { Icon(Icons.Default.FolderOpen, null); Text(" Import PS2 BIOS") }
            if (biosStatus.isNotBlank()) Text(biosStatus, color = Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
        }
        SettingsPanel("Original Xbox firmware", "Import the MCPX 1.0 boot ROM and Complex 4627 BIOS dumped from your own Xbox. A ZIP containing Complex_4627v1.03.bin is accepted.") {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { xboxMcpXPicker.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) { Icon(Icons.Default.FolderOpen, null); Text(" MCPX boot ROM") }
                Button(onClick = { xboxBiosPicker.launch(arrayOf("*/*")) }, modifier = Modifier.weight(1f)) { Icon(Icons.Default.FolderOpen, null); Text(" Complex BIOS") }
            }
            Text(xboxMcpXStatus, color = Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
            Text(xboxBiosStatus, color = Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 3.dp))
            Text("ArcShell uses its built-in Vulkan display path for xemu. Xbox support is experimental and game compatibility and speed vary by device.", color = Accent, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 8.dp))
        }
        SettingsPanel("Xbox frame generation", "Experimental optical-flow interpolation for the Original Xbox Vulkan renderer. ArcShell measures actual cadence and presents true 2× output when the display has refresh budget. At 60/60 it uses one midpoint to avoid throttling the game.") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Enable by default for Xbox games", color = Color.White, style = MaterialTheme.typography.bodyMedium)
                    Text("Performance preset · true 2× on high-refresh displays · off by default", color = Muted, style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = xboxFrameGenerationDefault, onCheckedChange = onFrameGenerationDefault)
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Force 2× presents on low-refresh displays", color = Color.White, style = MaterialTheme.typography.bodyMedium)
                    Text("Can cap a 60 Hz game near 30 fps. Off keeps adaptive pacing.", color = Muted, style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = xboxForceDoublePresent, onCheckedChange = { enabled -> scope.launch { appSettings.setXboxForceDoublePresentDefault(enabled) } })
            }
            Text("Optical-flow quality", color = Color.White, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 10.dp))
            Row(Modifier.fillMaxWidth().padding(top = 6.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf(2 to "Performance", 1 to "Balanced", 0 to "Quality").forEach { (value, label) ->
                    if (xboxFrameGenerationPreset == value) Button(onClick = { onFrameGenerationPreset(value) }, modifier = Modifier.weight(1f)) { Text(label, style = MaterialTheme.typography.labelSmall) }
                    else OutlinedButton(onClick = { onFrameGenerationPreset(value) }, modifier = Modifier.weight(1f)) { Text(label, style = MaterialTheme.typography.labelSmall) }
                }
            }
            var flowScale by remember(xboxFrameGenerationFlowScale) { mutableStateOf(xboxFrameGenerationFlowScale) }
            Text("Motion scale · ${"%.2f".format(flowScale)}×", color = Color.White, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 8.dp))
            Slider(value = flowScale, onValueChange = { flowScale = it }, onValueChangeFinished = { onFrameGenerationFlowScale(flowScale) }, valueRange = 0.5f..1.5f, steps = 9)
        }
        SettingsPanel("PS2 frame interpolation", "Experimental motion-aware GLES midpoint blend for PS2. It presents midpoint + real frames when measured cadence fits the display; at 60/60 it uses one midpoint. This is lighter than Xbox optical flow and may still show artifacts.") {
            Row(Modifier.fillMaxWidth(), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Enable by default for PS2 games", color = Color.White, style = MaterialTheme.typography.bodyMedium)
                    Text("Experimental GLES blend · off by default", color = Muted, style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = ps2FrameInterpolationDefault, onCheckedChange = onPs2FrameInterpolationDefault)
            }
            Row(Modifier.fillMaxWidth().padding(top = 8.dp), verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("Force 2× presents on low-refresh displays", color = Color.White, style = MaterialTheme.typography.bodyMedium)
                    Text("At 60 Hz this may reduce game cadence to about 30 fps.", color = Muted, style = MaterialTheme.typography.bodySmall)
                }
                Switch(checked = ps2ForceDoublePresent, onCheckedChange = { enabled -> scope.launch { appSettings.setPs2ForceDoublePresentDefault(enabled) } })
            }
        }
    }
}

@Composable private fun SettingsPanel(title: String, subtitle: String, content: @Composable ColumnScope.() -> Unit) {
    Surface(color = Panel, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth()) { Column(Modifier.padding(16.dp)) { Text(title, color = Color.White, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold); Text(subtitle, color = Muted, style = MaterialTheme.typography.bodySmall, modifier = Modifier.padding(top = 3.dp, bottom = 12.dp)); content() } }
}
@Composable private fun EmptyPanel(title: String, body: String) { Surface(color = Panel, shape = RoundedCornerShape(18.dp), modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp)) { Column(Modifier.padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) { Icon(Icons.Default.SportsEsports, null, tint = Accent, modifier = Modifier.size(42.dp)); Text(title, color = Color.White, style = MaterialTheme.typography.titleMedium, modifier = Modifier.padding(top = 10.dp)); Text(body, color = Muted, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 5.dp)) } } }
private fun formatSize(bytes: Long): String = when { bytes <= 0 -> "size unknown"; bytes < 1_000_000 -> "${bytes / 1000} KB"; else -> "${bytes / 1_000_000} MB" }

private fun xboxFirmwareStatus(context: android.content.Context, filename: String, expectedSize: Long): String {
    val file = File(context.filesDir, "system/xemu/$filename")
    if (!file.isFile) return "$filename · not imported"
    if (file.length() != expectedSize) return "$filename · wrong size (${file.length()} bytes)"
    val md5 = MessageDigest.getInstance("MD5").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
    return if (md5.equals("d49c52a4102f6df7bcf8d0617ac475ed", ignoreCase = true)) "MCPX 1.0 ready · verified 512 bytes" else "MCPX file exists · checksum does not match"
}

private fun readCitraKeysStatus(context: android.content.Context): String {
    val file = File(context.filesDir, "saves/Citra/sysdata/aes_keys.txt")
    if (!file.isFile) return "aes_keys.txt · not imported (only needed for encrypted 3DS games)"
    return if (file.length() in 1..(1024 * 1024).toLong()) "3DS keys ready · ${file.length()} bytes" else "3DS key file exists · unexpected size (${file.length()} bytes)"
}

private fun readXboxBiosStatus(context: android.content.Context): String {
    val file = File(context.filesDir, "system/xemu/Complex_4627v1.03.bin")
    if (!file.isFile) return "Complex_4627v1.03.bin · not imported"
    return when (file.length()) {
        1_048_576L -> "Complex 4627 ready · 1024 KB"
        262_144L -> "Complex 4627 ready · 256 KB"
        else -> "Complex BIOS file exists · unexpected size (${file.length()} bytes)"
    }
}

private fun readPs1BiosStatus(context: android.content.Context): String {
    val file = File(context.filesDir, "system/scph1001.bin")
    if (!file.isFile) return "SCPH-1001 · not imported (HLE fallback available)"
    if (file.length() != 524_288L) return "SCPH-1001 file has an unexpected size (${file.length()} bytes)"
    val md5 = MessageDigest.getInstance("MD5").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
    return if (md5.equals("924e392ed05558ffdb115408c263dccf", ignoreCase = true)) {
        "SCPH-1001 ready · verified 512 KB"
    } else {
        "SCPH-1001 file exists · checksum does not match"
    }
}

private data class RomFolderScan(
    val detected: List<GameEntity>,
    val ambiguous: List<GameEntity>,
    val filesSeen: Int,
    val ignoredFiles: Int
)

private fun scanRomFolder(context: android.content.Context, treeUri: android.net.Uri): RomFolderScan {
    val root = DocumentFile.fromTreeUri(context, treeUri) ?: error("The selected folder is not available")
    val folders = java.util.ArrayDeque<Pair<DocumentFile, String>>()
    folders.add(root to (root.name ?: ""))
    val visited = HashSet<String>()
    val scannedFiles = mutableListOf<Pair<DocumentFile, String>>()
    val detected = mutableListOf<GameEntity>()
    val ambiguous = mutableListOf<GameEntity>()

    while (folders.isNotEmpty()) {
        val (folder, relativePath) = folders.removeLast()
        if (!visited.add(folder.uri.toString())) continue
        val children = runCatching { folder.listFiles().toList() }.getOrElse { emptyList() }
        for (child in children) {
            val name = child.name ?: continue
            val childPath = if (relativePath.isBlank()) name else "$relativePath/$name"
            if (child.isDirectory) {
                folders.add(child to childPath)
            } else if (child.isFile) {
                scannedFiles.add(child to childPath)
            }
        }
    }

    // Hide only files explicitly referenced by a supported disc descriptor or a
    // conventional same-basename CCD sidecar. Unrelated images remain visible.
    val filesByRelativePath = scannedFiles.associateBy { it.second.lowercase() }
    val referencedTracks = HashSet<String>()
    scannedFiles.forEach descriptorLoop@{ (document, descriptorPath) ->
        when (descriptorPath.substringAfterLast('.', "").lowercase()) {
            "cue", "toc" -> discDescriptorReferences(context, document.uri).forEach referenceLoop@{ reference ->
                val target = cueRelativePath(descriptorPath, reference) ?: return@referenceLoop
                if (target in filesByRelativePath) referencedTracks.add(target)
            }
            "m3u" -> playlistDiscReferences(context, document.uri).forEach referenceLoop@{ reference ->
                val target = cueRelativePath(descriptorPath, reference) ?: return@referenceLoop
                if (target in filesByRelativePath) referencedTracks.add(target)
            }
            "ccd" -> {
                val parent = descriptorPath.substringBeforeLast('/', "")
                val base = descriptorPath.substringAfterLast('/').substringBeforeLast('.')
                listOf("$base.img", "$base.sub").forEach { sidecarName ->
                    val target = listOf(parent, sidecarName).filter { it.isNotBlank() }.joinToString("/").lowercase()
                    if (target in filesByRelativePath) referencedTracks.add(target)
                }
            }
        }
    }

    var ignored = 0
    scannedFiles.forEach { (child, childPath) ->
        val name = child.name ?: return@forEach
        if (childPath.lowercase() in referencedTracks) {
            ignored++
            return@forEach
        }
        val platform = dev.arcshell.runner.CoreRegistry.detectPlatform(name, childPath)
            ?: if (hasXboxXisoHeader(context, child.uri)) "Original Xbox" else null
        if (platform != null || dev.arcshell.runner.CoreRegistry.isPotentialGameFile(name)) {
            val path = child.uri.toString()
            val game = GameEntity(
                id = localGameId(path),
                title = name,
                platform = platform ?: "Other",
                localPath = path,
                fileSizeBytes = child.length(),
                runnerType = "AUTO"
            )
            if (platform == null) ambiguous.add(game) else detected.add(game)
        } else {
            ignored++
        }
    }
    return RomFolderScan(detected, ambiguous, scannedFiles.size, ignored)
}

private fun discDescriptorReferences(context: android.content.Context, uri: android.net.Uri): List<String> = runCatching {
    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@runCatching emptyList()
    if (bytes.size > 2 * 1024 * 1024) return@runCatching emptyList()
    val contents = bytes.toString(Charsets.UTF_8).removePrefix("\uFEFF")
    val fileLine = Regex("(?im)^\\s*(?:FILE|DATAFILE|AUDIOFILE)\\s+(?:\"([^\"]+)\"|'([^']+)'|(\\S+))\\s+.*$")
    fileLine.findAll(contents).mapNotNull { match -> match.groupValues.drop(1).firstOrNull { it.isNotBlank() } }.toList()
}.getOrDefault(emptyList())

private fun playlistDiscReferences(context: android.content.Context, uri: android.net.Uri): List<String> = runCatching {
    val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() } ?: return@runCatching emptyList()
    if (bytes.size > 2 * 1024 * 1024) return@runCatching emptyList()
    bytes.toString(Charsets.UTF_8).lineSequence()
        .map { it.trim().removePrefix("\uFEFF") }
        .filter { it.isNotEmpty() && !it.startsWith("#") }
        .toList()
}.getOrDefault(emptyList())

private fun cueRelativePath(cuePath: String, reference: String): String? {
    val raw = reference.trim().replace('\\', '/')
    if (raw.isBlank() || raw.startsWith('/') || Regex("^[A-Za-z]:").containsMatchIn(raw)) return null
    val parentParts = cuePath.substringBeforeLast('/', "").split('/').filter { it.isNotBlank() }
    val parts = (parentParts + raw.split('/')).filter { it.isNotBlank() }
    val resolved = mutableListOf<String>()
    for (part in parts) {
        when (part) {
            "." -> Unit
            ".." -> if (resolved.isEmpty()) return null else resolved.removeAt(resolved.lastIndex)
            else -> resolved.add(part.lowercase())
        }
    }
    return resolved.takeIf { it.isNotEmpty() }?.joinToString("/")
}

private fun displayName(context: android.content.Context, uri: android.net.Uri): String = runCatching {
    context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
        if (cursor.moveToFirst()) cursor.getString(0) else null
    }
}.getOrNull()?.takeIf { it.isNotBlank() }
    ?: uri.lastPathSegment?.substringAfterLast('/')?.substringAfterLast(':')
    ?: "Imported game"

private fun hasXboxXisoHeader(context: android.content.Context, uri: android.net.Uri): Boolean = runCatching {
    context.contentResolver.openInputStream(uri)?.use { input ->
        var remaining = 65_536L
        while (remaining > 0L) {
            val skipped = input.skip(remaining)
            if (skipped <= 0L) {
                if (input.read() < 0) return@use false
                remaining--
            } else remaining -= skipped
        }
        val header = ByteArray(20)
        var filled = 0
        while (filled < header.size) {
            val count = input.read(header, filled, header.size - filled)
            if (count < 0) break
            filled += count
        }
        filled == header.size && String(header, Charsets.US_ASCII).startsWith("MICROSOFT*XBOX*MEDIA")
    } ?: false
}.getOrDefault(false)

private fun localGameId(uri: String): String {
    val digest = MessageDigest.getInstance("SHA-256").digest(uri.toByteArray())
    return "local-" + digest.take(12).joinToString("") { "%02x".format(it) }
}
















