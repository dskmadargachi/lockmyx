package `in`.rajeshshop.lockmyx

import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.*
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

fun toast(ctx: android.content.Context, msg: String) =
    Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()

fun kindIcon(kind: Kind): ImageVector = when (kind) {
    Kind.PHOTO -> Icons.Filled.Image
    Kind.VIDEO -> Icons.Filled.PlayCircle
    Kind.AUDIO -> Icons.Filled.MusicNote
    Kind.DOC -> Icons.Filled.Description
    Kind.NOTE -> Icons.Filled.StickyNote2
}

fun fmtSize(bytes: Long): String = when {
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
    bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / 1048576.0)
    else -> "%.2f GB".format(bytes / 1073741824.0)
}

@Composable
fun BottomNav(tab: Int, onTab: (Int) -> Unit) {
    val items = listOf(
        Triple("Vault", Icons.Filled.GridView, 0),
        Triple("Albums", Icons.AutoMirrored.Filled.List, 1),
        Triple("Camera", Icons.Filled.PhotoCamera, 2),
        Triple("Settings", Icons.Filled.Settings, 3)
    )
    Surface(color = MaterialTheme.colorScheme.surface, shadowElevation = 8.dp,
        shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceAround) {
            items.forEach { (label, icon, idx) ->
                val selected = tab == idx
                Column(horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier.clip(RoundedCornerShape(14.dp))
                        .clickable { onTab(idx) }.padding(horizontal = 18.dp, vertical = 4.dp)) {
                    Icon(icon, label, tint = if (selected) Brand.Orange
                        else MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(label, fontSize = 12.sp,
                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                        color = if (selected) Brand.Orange
                                else MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** Shared import flow: pick -> encrypt -> optionally delete/shred originals. */
@Composable
fun rememberImporter(store: VaultStore, albumId: () -> String?, onDone: () -> Unit):
        () -> Unit {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pendingDelete by remember { mutableStateOf<List<Uri>>(emptyList()) }
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        PickerGuard.end()
        if (uris.isEmpty()) return@rememberLauncherForActivityResult
        toast(ctx, "Importing ${uris.size} file(s)…")
        // App-level scope: import must survive recomposition/navigation.
        // catch Throwable (not just Exception) so an OutOfMemoryError on a
        // huge file shows a message instead of crashing the app.
        kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
            var ok = 0; var failed = 0; var lastError: String? = null
            uris.forEach { uri -> try {
                if (store.importUri(uri, albumId()) != null) ok++ else failed++
            } catch (t: Throwable) {
                failed++; lastError = t.message
                AppLog.error("import", "file import failed", t)
            } }
            withContext(Dispatchers.Main) {
                toast(ctx, when {
                    failed == 0 -> "$ok file(s) encrypted into vault"
                    ok == 0 -> "Import failed: ${lastError ?: "unknown error"} (see Settings > Log)"
                    else -> "$ok imported, $failed failed (see Settings > Log)"
                })
                onDone()
                if (ok > 0 && store.prefs.shredOriginals) pendingDelete = uris
            }
        }
    }
    if (pendingDelete.isNotEmpty()) {
        AlertDialog(onDismissRequest = { pendingDelete = emptyList() },
            title = { Text("Delete originals?") },
            text = { Text("Remove the original files from your phone now that encrypted copies are in the vault?") },
            confirmButton = { TextButton(onClick = {
                val uris = pendingDelete; pendingDelete = emptyList()
                scope.launch(Dispatchers.IO) {
                    var deleted = 0
                    uris.forEach { uri ->
                        val done = try {
                            DocumentsContract.deleteDocument(ctx.contentResolver, uri)
                        } catch (_: Exception) { false } || try {
                            ctx.contentResolver.delete(uri, null, null) > 0
                        } catch (_: Exception) { false }
                        if (done) deleted++
                    }
                    withContext(Dispatchers.Main) {
                        toast(ctx, if (deleted == uris.size) "Originals deleted"
                            else "$deleted/${uris.size} originals deleted (rest need manual delete)")
                    }
                }
            }) { Text("Delete", color = Brand.Orange) } },
            dismissButton = { TextButton(onClick = { pendingDelete = emptyList() }) {
                Text("Keep") } })
    }
    return { PickerGuard.begin(); launcher.launch(arrayOf("*/*")) }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ItemTile(store: VaultStore, item: VaultItem, selected: Boolean, selectionMode: Boolean,
             onClick: () -> Unit, onLongClick: () -> Unit) {
    val thumb by produceState<android.graphics.Bitmap?>(null, item.id) {
        value = withContext(Dispatchers.IO) {
            store.thumbBytes(item)?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        }
    }
    Box(Modifier.aspectRatio(0.78f).clip(RoundedCornerShape(18.dp))
        .background(MaterialTheme.colorScheme.surfaceVariant)
        .combinedClickable(onClick = onClick, onLongClick = onLongClick)) {
        if (thumb != null) {
            Image(thumb!!.asImageBitmap(), item.name, Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop)
        } else {
            Column(Modifier.fillMaxSize().padding(10.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center) {
                Box(Modifier.size(52.dp).clip(RoundedCornerShape(16.dp))
                    .background(Brand.Orange.copy(alpha = 0.15f)),
                    contentAlignment = Alignment.Center) {
                    Icon(kindIcon(item.kind), null, tint = Brand.Orange,
                        modifier = Modifier.size(28.dp))
                }
                Spacer(Modifier.height(8.dp))
                Text(item.name, fontSize = 11.sp, maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurface)
            }
        }
        if (item.kind == Kind.VIDEO) {
            Box(Modifier.align(Alignment.Center).size(44.dp).clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.45f)),
                contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.PlayArrow, null, tint = Color.White)
            }
            if (item.durationMs > 0) Text(fmtTime(item.durationMs / 1000.0),
                color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.align(Alignment.BottomEnd).padding(8.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Color.Black.copy(alpha = 0.5f)).padding(horizontal = 5.dp))
        }
        if (selectionMode) {
            Box(Modifier.align(Alignment.TopEnd).padding(8.dp).size(26.dp)
                .clip(CircleShape)
                .background(if (selected) Brand.Orange else Color.Black.copy(alpha = 0.35f))
                .border(2.dp, Color.White, CircleShape),
                contentAlignment = Alignment.Center) {
                if (selected) Icon(Icons.Filled.Check, null, tint = Color.White,
                    modifier = Modifier.size(16.dp))
            }
        }
    }
}

@Composable
fun ItemGrid(store: VaultStore, list: List<VaultItem>, onOpen: (VaultItem) -> Unit,
             refresh: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var selected by remember { mutableStateOf<Set<String>>(emptySet()) }
    var moveDialog by remember { mutableStateOf(false) }
    var deleteDialog by remember { mutableStateOf(false) }
    val selectionMode = selected.isNotEmpty()
    BackHandler(enabled = selectionMode) { selected = emptySet() }

    Column {
        if (selectionMode) {
            Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = { selected = emptySet() }) {
                    Icon(Icons.Filled.Close, "Clear selection")
                }
                Text("${selected.size} selected", fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f))
                IconButton(onClick = {
                    val chosen = list.filter { it.id in selected }
                    scope.launch(Dispatchers.IO) { shareItems(ctx, store, chosen) }
                }) { Icon(Icons.Filled.Share, "Share") }
                IconButton(onClick = { moveDialog = true }) {
                    Icon(Icons.Filled.DriveFileMove, "Move to album")
                }
                IconButton(onClick = { deleteDialog = true }) {
                    Icon(Icons.Filled.Delete, "Delete", tint = MaterialTheme.colorScheme.error)
                }
            }
        }
        if (list.isEmpty()) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    LockTile(64)
                    Spacer(Modifier.height(14.dp))
                    Text("Nothing here yet", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                    Text("Tap + to add photos, videos or documents",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                }
            }
        } else {
            LazyVerticalGrid(GridCells.Fixed(3),
                contentPadding = PaddingValues(16.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                modifier = Modifier.fillMaxSize()) {
                items(list, key = { it.id }) { item ->
                    ItemTile(store, item, item.id in selected, selectionMode,
                        onClick = {
                            if (selectionMode) selected =
                                if (item.id in selected) selected - item.id else selected + item.id
                            else onOpen(item)
                        },
                        onLongClick = { selected = selected + item.id })
                }
            }
        }
    }

    if (deleteDialog) AlertDialog(onDismissRequest = { deleteDialog = false },
        title = { Text("Delete ${selected.size} file(s)?") },
        text = { Text("They will be permanently shredded from the vault.") },
        confirmButton = { TextButton(onClick = {
            val chosen = list.filter { it.id in selected }
            deleteDialog = false; selected = emptySet()
            scope.launch(Dispatchers.IO) {
                chosen.forEach { store.deleteItem(it) }
                withContext(Dispatchers.Main) { refresh() }
            }
        }) { Text("Delete", color = MaterialTheme.colorScheme.error) } },
        dismissButton = { TextButton(onClick = { deleteDialog = false }) { Text("Cancel") } })

    if (moveDialog) AlertDialog(onDismissRequest = { moveDialog = false },
        title = { Text("Move to album") },
        text = { LazyColumn {
            item { TextButton(onClick = {
                list.filter { it.id in selected }.forEach { it.albumId = null }
                store.saveMeta(); moveDialog = false; selected = emptySet(); refresh()
            }) { Text("Vault (no album)", color = Brand.Orange) } }
            items(store.albums) { album ->
                TextButton(onClick = {
                    list.filter { it.id in selected }.forEach { it.albumId = album.id }
                    store.saveMeta(); moveDialog = false; selected = emptySet(); refresh()
                }) { Text(album.name, color = MaterialTheme.colorScheme.onSurface) }
            }
        } },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { moveDialog = false }) { Text("Cancel") } })
}

/** Decrypt to private cache and share via FileProvider. Cache is wiped on lock. */
fun shareItems(ctx: android.content.Context, store: VaultStore, chosen: List<VaultItem>) {
    try {
        val dir = File(ctx.cacheDir, "share").apply { mkdirs() }
        val uris = chosen.map { item ->
            val f = File(dir, item.name.replace('/', '_'))
            f.outputStream().use { store.decryptTo(item, it) }
            FileProvider.getUriForFile(ctx, "in.rajeshshop.lockmyx.files", f)
        }
        val intent = if (uris.size == 1)
            android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = chosen[0].mime; putExtra(android.content.Intent.EXTRA_STREAM, uris[0])
            }
        else android.content.Intent(android.content.Intent.ACTION_SEND_MULTIPLE).apply {
            type = "*/*"; putParcelableArrayListExtra(
                android.content.Intent.EXTRA_STREAM, ArrayList(uris))
        }
        intent.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        PickerGuard.begin(); ctx.startActivity(android.content.Intent.createChooser(intent, "Share from LockMyX")
            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: Exception) { toast(ctx, "Share failed: ${e.message}") }
}

fun sortedItems(store: VaultStore, list: List<VaultItem>): List<VaultItem> =
    when (store.prefs.sortMode) {
        1 -> list.sortedBy { it.name.lowercase() }
        2 -> list.sortedByDescending { it.size }
        3 -> list.sortedBy { it.created }
        else -> list.sortedByDescending { it.created }
    }

@Composable
fun VaultScreen(store: VaultStore, refreshKey: Int, onOpen: (VaultItem) -> Unit,
                onSlideshow: (List<VaultItem>) -> Unit, refresh: () -> Unit) {
    var filter by remember { mutableStateOf(0) }
    var query by remember { mutableStateOf("") }
    var searching by remember { mutableStateOf(false) }
    var sortMenu by remember { mutableStateOf(false) }
    var addMenu by remember { mutableStateOf(false) }
    var noteDialog by remember { mutableStateOf(false) }
    val import = rememberImporter(store, { null }, refresh)
    BackHandler(enabled = searching) { searching = false; query = "" }

    val filters = listOf("All", "Photos", "Videos", "Docs", "Audio", "Notes")
    val kinds = listOf(null, Kind.PHOTO, Kind.VIDEO, Kind.DOC, Kind.AUDIO, Kind.NOTE)
    val all = remember(refreshKey, store.items.size) { store.items.toList() }
    val shown = sortedItems(store, all.filter {
        (kinds[filter] == null || it.kind == kinds[filter]) &&
        (query.isBlank() || it.name.contains(query, ignoreCase = true))
    })

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 18.dp),
            verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("My Vault", fontSize = 28.sp, fontWeight = FontWeight.Bold)
                Text("${all.size} files · Encrypted",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            }
            IconButton(onClick = { searching = !searching; if (!searching) query = "" }) {
                Icon(Icons.Filled.Search, "Search")
            }
            Box {
                IconButton(onClick = { sortMenu = true }) {
                    Icon(Icons.Filled.Sort, "Sort")
                }
                DropdownMenu(sortMenu, onDismissRequest = { sortMenu = false }) {
                    listOf("Newest first", "Name A–Z", "Largest first", "Oldest first")
                        .forEachIndexed { i, label ->
                            DropdownMenuItem(text = { Text(label) }, onClick = {
                                store.prefs.sortMode = i; sortMenu = false; refresh()
                            })
                        }
                }
            }
            if (shown.any { it.kind == Kind.PHOTO }) IconButton(onClick = {
                onSlideshow(shown.filter { it.kind == Kind.PHOTO })
            }) { Icon(Icons.Filled.Slideshow, "Slideshow") }
            Box {
                Box(Modifier.size(48.dp).clip(CircleShape).background(Brand.Orange)
                    .clickable { addMenu = true }, contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Add, "Add", tint = Color.White, modifier = Modifier.size(28.dp))
                }
                DropdownMenu(addMenu, onDismissRequest = { addMenu = false }) {
                    DropdownMenuItem(text = { Text("Import files") },
                        leadingIcon = { Icon(Icons.Filled.FileUpload, null) },
                        onClick = { addMenu = false; import() })
                    DropdownMenuItem(text = { Text("New note") },
                        leadingIcon = { Icon(Icons.Filled.StickyNote2, null) },
                        onClick = { addMenu = false; noteDialog = true })
                }
            }
        }
        if (searching) {
            OutlinedTextField(query, { query = it }, placeholder = { Text("Search vault…") },
                leadingIcon = { Icon(Icons.Filled.Search, null) }, singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
                shape = RoundedCornerShape(16.dp))
        }
        Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState())
            .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            filters.forEachIndexed { i, label ->
                val sel = filter == i
                Box(Modifier.clip(RoundedCornerShape(50))
                    .background(if (sel) Brand.Orange else MaterialTheme.colorScheme.surface)
                    .then(if (sel) Modifier else Modifier.border(1.dp,
                        MaterialTheme.colorScheme.outline, RoundedCornerShape(50)))
                    .clickable { filter = i }.padding(horizontal = 18.dp, vertical = 9.dp)) {
                    Text(label, fontWeight = FontWeight.SemiBold, fontSize = 14.sp,
                        color = if (sel) Color.White else MaterialTheme.colorScheme.onSurface)
                }
            }
        }
        ItemGrid(store, shown, onOpen, refresh)
    }

    if (noteDialog) NoteEditDialog("", "") { title, text ->
        noteDialog = false
        if (text.isNotBlank() || title.isNotBlank()) {
            kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch {
                try { store.addNote(title, text, null) }
                catch (t: Throwable) { AppLog.error("note", "add note failed", t) }
                withContext(Dispatchers.Main) { refresh() }
            }
        }
    }
}

@Composable
fun NoteEditDialog(initTitle: String, initText: String,
                   onDone: (String, String) -> Unit) {
    var title by remember { mutableStateOf(initTitle) }
    var text by remember { mutableStateOf(initText) }
    AlertDialog(onDismissRequest = { onDone("", "") },
        title = { Text("Secure note") },
        text = { Column {
            OutlinedTextField(title, { title = it }, label = { Text("Title") },
                singleLine = true, modifier = Modifier.fillMaxWidth())
            Spacer(Modifier.height(10.dp))
            OutlinedTextField(text, { text = it }, label = { Text("Note") },
                modifier = Modifier.fillMaxWidth().height(160.dp))
        } },
        confirmButton = { TextButton(onClick = { onDone(title, text) }) {
            Text("Save encrypted", color = Brand.Orange) } },
        dismissButton = { TextButton(onClick = { onDone("", "") }) { Text("Cancel") } })
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun AlbumsScreen(store: VaultStore, refreshKey: Int, onOpen: (VaultItem) -> Unit,
                 refresh: () -> Unit) {
    var openAlbum by remember { mutableStateOf<Album?>(null) }
    var createDialog by remember { mutableStateOf(false) }
    var menuAlbum by remember { mutableStateOf<Album?>(null) }
    var renameAlbum by remember { mutableStateOf<Album?>(null) }
    val import = rememberImporter(store, { openAlbum?.id }, refresh)
    val all = remember(refreshKey, store.items.size, store.albums.size) {
        store.items.toList() to store.albums.toList()
    }
    val (itemsAll, albumsAll) = all
    val current = openAlbum?.let { a -> albumsAll.firstOrNull { it.id == a.id } }
    val shownAlbums = albumsAll.filter { it.parentId == current?.id }
    val shownItems = if (current == null) emptyList()
        else sortedItems(store, itemsAll.filter { it.albumId == current.id })
    // Back inside an album goes to its parent album / album list, not exit.
    BackHandler(enabled = current != null) {
        openAlbum = albumsAll.firstOrNull { it.id == current?.parentId }
    }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 12.dp, end = 16.dp, top = 18.dp),
            verticalAlignment = Alignment.CenterVertically) {
            if (current != null) IconButton(onClick = {
                openAlbum = albumsAll.firstOrNull { it.id == current.parentId }
            }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Column(Modifier.weight(1f).padding(start = if (current == null) 8.dp else 0.dp)) {
                Text(current?.name ?: "Albums", fontSize = 28.sp, fontWeight = FontWeight.Bold)
                Text(if (current == null) "${albumsAll.size} albums · Encrypted"
                     else "${shownItems.size} files · ${shownAlbums.size} sub-albums",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            }
            if (current != null) IconButton(onClick = { import() }) {
                Icon(Icons.Filled.FileUpload, "Import here", tint = Brand.Orange)
            }
            Box(Modifier.size(48.dp).clip(CircleShape).background(Brand.Orange)
                .clickable { createDialog = true }, contentAlignment = Alignment.Center) {
                Icon(Icons.Filled.Add, "New album", tint = Color.White,
                    modifier = Modifier.size(28.dp))
            }
        }
        if (shownAlbums.isEmpty() && current == null) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    LockTile(64); Spacer(Modifier.height(14.dp))
                    Text("No albums yet", fontWeight = FontWeight.SemiBold, fontSize = 17.sp)
                    Text("Tap + to create an album or sub-album",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                }
            }
        } else {
            LazyColumn(Modifier.weight(1f, fill = false)) {
                items(shownAlbums, key = { it.id }) { album ->
                    val count = itemsAll.count { it.albumId == album.id }
                    val subs = albumsAll.count { it.parentId == album.id }
                    Surface(color = MaterialTheme.colorScheme.surface,
                        shape = RoundedCornerShape(20.dp), shadowElevation = 1.dp,
                        modifier = Modifier.fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp)
                            .combinedClickable(onClick = { openAlbum = album },
                                onLongClick = { menuAlbum = album })) {
                        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                            Box(Modifier.size(52.dp).clip(RoundedCornerShape(16.dp))
                                .background(Brand.Orange), contentAlignment = Alignment.Center) {
                                Icon(Icons.Filled.Folder, null, tint = Color.White,
                                    modifier = Modifier.size(28.dp))
                            }
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                Text(album.name, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                                Text("$count files" + if (subs > 0) " · $subs sub-albums" else "",
                                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                            }
                            Icon(Icons.Filled.ChevronRight, null,
                                tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
            }
            if (current != null) Box(Modifier.weight(1f)) {
                ItemGrid(store, shownItems, onOpen, refresh)
            }
        }
    }

    if (createDialog) {
        var name by remember { mutableStateOf("") }
        AlertDialog(onDismissRequest = { createDialog = false },
            title = { Text(if (current == null) "New album" else "New sub-album") },
            text = { OutlinedTextField(name, { name = it }, label = { Text("Album name") },
                singleLine = true, modifier = Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(onClick = {
                if (name.isNotBlank()) { store.addAlbum(name.trim(), current?.id); refresh() }
                createDialog = false
            }) { Text("Create", color = Brand.Orange) } },
            dismissButton = { TextButton(onClick = { createDialog = false }) { Text("Cancel") } })
    }
    if (menuAlbum != null) { val album = menuAlbum!!
        AlertDialog(onDismissRequest = { menuAlbum = null }, title = { Text(album.name) },
            text = { Column {
                TextButton(onClick = { renameAlbum = album; menuAlbum = null }) {
                    Text("Rename", color = MaterialTheme.colorScheme.onSurface) }
                TextButton(onClick = {
                    store.deleteAlbum(album); menuAlbum = null
                    if (openAlbum?.id == album.id) openAlbum = null
                    refresh()
                }) { Text("Delete album (files move to Vault)",
                    color = MaterialTheme.colorScheme.error) }
            } },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { menuAlbum = null }) { Text("Cancel") } })
    }
    if (renameAlbum != null) { val album = renameAlbum!!
        var name by remember(album.id) { mutableStateOf(album.name) }
        AlertDialog(onDismissRequest = { renameAlbum = null }, title = { Text("Rename album") },
            text = { OutlinedTextField(name, { name = it }, singleLine = true,
                modifier = Modifier.fillMaxWidth()) },
            confirmButton = { TextButton(onClick = {
                if (name.isNotBlank()) { album.name = name.trim(); store.saveMeta(); refresh() }
                renameAlbum = null
            }) { Text("Save", color = Brand.Orange) } },
            dismissButton = { TextButton(onClick = { renameAlbum = null }) { Text("Cancel") } })
    }
}

/** Photo viewer: Glide + PhotoView pinch-zoom, prev/next, share/export/delete. */
@Composable
fun PhotoViewerScreen(store: VaultStore, photos: List<VaultItem>, startId: String,
                      onBack: () -> Unit, refresh: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var index by remember { mutableStateOf(
        photos.indexOfFirst { it.id == startId }.coerceAtLeast(0)) }
    val item = photos.getOrNull(index)
    if (item == null) {
        LaunchedEffect(Unit) { onBack() }
        Box(Modifier.fillMaxSize().background(Color.Black))
        return
    }
    var bytes by remember { mutableStateOf<ByteArray?>(null) }
    LaunchedEffect(item.id) {
        bytes = null
        bytes = withContext(Dispatchers.IO) {
            try { store.decryptBytes(item) } catch (_: Exception) { null }
        }
    }
    val export = rememberExporter(store, item)

    Column(Modifier.fillMaxSize().background(Color.Black)) {
        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
            }
            Column(Modifier.weight(1f)) {
                Text(item.name, color = Color.White, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("${index + 1} / ${photos.size} · ${fmtSize(item.size)}",
                    color = Color(0xFF94A3B8), fontSize = 12.sp)
            }
            IconButton(onClick = { scope.launch(Dispatchers.IO) {
                shareItems(ctx, store, listOf(item)) } }) {
                Icon(Icons.Filled.Share, "Share", tint = Color.White)
            }
            IconButton(onClick = { export() }) {
                Icon(Icons.Filled.FileDownload, "Export", tint = Color.White)
            }
            IconButton(onClick = {
                scope.launch(Dispatchers.IO) { store.deleteItem(item) }
                refresh(); onBack()
            }) { Icon(Icons.Filled.Delete, "Delete", tint = Color(0xFFFCA5A5)) }
        }
        Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
            val b = bytes
            if (b == null) CircularProgressIndicator(color = Brand.Orange)
            else androidx.compose.ui.viewinterop.AndroidView<android.widget.ImageView>(factory = { c ->
                android.widget.ImageView(c).apply {
                    scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
                    com.bumptech.glide.Glide.with(c).load(b).into(this)
                }
            }, update = { pv -> com.bumptech.glide.Glide.with(pv.context).load(b).into(pv) },
                modifier = Modifier.fillMaxSize())
            if (index > 0) IconButton(onClick = { index--; Unit },
                modifier = Modifier.align(Alignment.CenterStart).padding(6.dp)
                    .clip(CircleShape).background(Color.Black.copy(alpha = 0.4f))) {
                Icon(Icons.Filled.ChevronLeft, "Previous", tint = Color.White)
            }
            if (index < photos.size - 1) IconButton(onClick = { index++; Unit },
                modifier = Modifier.align(Alignment.CenterEnd).padding(6.dp)
                    .clip(CircleShape).background(Color.Black.copy(alpha = 0.4f))) {
                Icon(Icons.Filled.ChevronRight, "Next", tint = Color.White)
            }
        }
        Text("Pinch to zoom", color = Color(0xFF64748B), fontSize = 12.sp,
            modifier = Modifier.align(Alignment.CenterHorizontally).padding(10.dp))
    }
}

@Composable
fun SlideshowScreen(store: VaultStore, photos: List<VaultItem>, onBack: () -> Unit) {
    var index by remember { mutableStateOf(0) }
    var playing by remember { mutableStateOf(true) }
    LaunchedEffect(playing, index) {
        if (playing && photos.isNotEmpty()) {
            kotlinx.coroutines.delay(3000)
            index = (index + 1) % photos.size
        }
    }
    val item = photos.getOrNull(index)
    var bytes by remember { mutableStateOf<ByteArray?>(null) }
    LaunchedEffect(item?.id) {
        bytes = item?.let { withContext(Dispatchers.IO) {
            try { store.decryptBytes(it) } catch (_: Exception) { null } } }
    }
    Box(Modifier.fillMaxSize().background(Color.Black).clickable { playing = !playing }) {
        if (bytes != null) { val b = bytes!!
            val bmp = remember(b) { BitmapFactory.decodeByteArray(b, 0, b.size) }
            if (bmp != null) Image(bmp.asImageBitmap(), item?.name,
                Modifier.fillMaxSize(), contentScale = ContentScale.Fit)
        }
        Row(Modifier.align(Alignment.TopStart).padding(10.dp),
            verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White)
            }
            Text("Slideshow ${index + 1}/${photos.size}", color = Color.White,
                fontWeight = FontWeight.SemiBold)
        }
        Icon(if (playing) Icons.Filled.PauseCircle else Icons.Filled.PlayCircle, null,
            tint = Brand.Orange, modifier = Modifier.align(Alignment.BottomCenter)
                .padding(24.dp).size(52.dp))
    }
}

/** Export/decrypt one file to a user-chosen location (SAF). */
@Composable
fun rememberExporter(store: VaultStore, item: VaultItem): () -> Unit {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val launcher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument(item.mime)) { uri ->
        PickerGuard.end()
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            try {
                ctx.contentResolver.openOutputStream(uri)?.use { store.decryptTo(item, it) }
                withContext(Dispatchers.Main) { toast(ctx, "Exported (decrypted)") }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { toast(ctx, "Export failed: ${e.message}") }
            }
        }
    }
    return { PickerGuard.begin(); launcher.launch(item.name) }
}

/** Document / note viewer. Text shown directly, PDF pages rendered, others export. */
@Composable
fun DocViewerScreen(store: VaultStore, item: VaultItem, onBack: () -> Unit,
                    refresh: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf<String?>(null) }
    var pages by remember { mutableStateOf<List<android.graphics.Bitmap>>(emptyList()) }
    var editing by remember { mutableStateOf(false) }
    val export = rememberExporter(store, item)
    val isText = item.kind == Kind.NOTE || item.mime.startsWith("text/") ||
        item.name.endsWith(".md", true) || item.name.endsWith(".txt", true)
    val isPdf = item.mime == "application/pdf" || item.name.endsWith(".pdf", true)

    LaunchedEffect(item.id) {
        withContext(Dispatchers.IO) {
            try {
                when {
                    isText -> text = String(store.decryptBytes(item), Charsets.UTF_8)
                    isPdf -> {
                        val tmp = store.decryptToTemp(item)
                        val fd = android.os.ParcelFileDescriptor.open(
                            tmp, android.os.ParcelFileDescriptor.MODE_READ_ONLY)
                        val renderer = android.graphics.pdf.PdfRenderer(fd)
                        val list = mutableListOf<android.graphics.Bitmap>()
                        for (i in 0 until minOf(renderer.pageCount, 30)) {
                            val page = renderer.openPage(i)
                            val bmp = android.graphics.Bitmap.createBitmap(
                                page.width * 2, page.height * 2,
                                android.graphics.Bitmap.Config.ARGB_8888)
                            bmp.eraseColor(android.graphics.Color.WHITE)
                            page.render(bmp, null, null,
                                android.graphics.pdf.PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            page.close(); list += bmp
                        }
                        renderer.close(); fd.close(); Crypto.shred(tmp)
                        pages = list
                    }
                }
            } catch (e: Exception) { text = "Could not open: ${e.message}" }
        }
    }

    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        Row(Modifier.fillMaxWidth().padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
            }
            Column(Modifier.weight(1f)) {
                Text(item.name, fontWeight = FontWeight.SemiBold, maxLines = 1,
                    overflow = TextOverflow.Ellipsis)
                Text(fmtSize(item.size) + " · Encrypted",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
            }
            if (item.kind == Kind.NOTE) IconButton(onClick = { editing = true }) {
                Icon(Icons.Filled.Edit, "Edit note", tint = Brand.Orange)
            }
            IconButton(onClick = { scope.launch(Dispatchers.IO) {
                shareItems(ctx, store, listOf(item)) } }) {
                Icon(Icons.Filled.Share, "Share")
            }
            IconButton(onClick = { export() }) {
                Icon(Icons.Filled.FileDownload, "Export")
            }
            IconButton(onClick = {
                scope.launch(Dispatchers.IO) { store.deleteItem(item) }
                refresh(); onBack()
            }) { Icon(Icons.Filled.Delete, "Delete", tint = MaterialTheme.colorScheme.error) }
        }
        when {
            pages.isNotEmpty() -> LazyColumn(Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp)) {
                items(pages) { bmp ->
                    Image(bmp.asImageBitmap(), null,
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)),
                        contentScale = ContentScale.FillWidth)
                }
            }
            text != null -> Box(Modifier.fillMaxSize().verticalScroll(rememberScrollState())
                .padding(20.dp)) {
                Text(text!!, fontSize = 16.sp, lineHeight = 24.sp)
            }
            isText || isPdf -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Brand.Orange)
            }
            else -> Box(Modifier.fillMaxSize().padding(28.dp),
                contentAlignment = Alignment.Center) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(kindIcon(item.kind), null, tint = Brand.Orange,
                        modifier = Modifier.size(64.dp))
                    Spacer(Modifier.height(14.dp))
                    Text(item.name, fontWeight = FontWeight.SemiBold)
                    Text("Preview is not available for this file type.\nExport it to open in another app.",
                        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                    Spacer(Modifier.height(18.dp))
                    Button(onClick = { export() },
                        colors = ButtonDefaults.buttonColors(containerColor = Brand.Orange)) {
                        Text("Export (decrypt)")
                    }
                }
            }
        }
    }
    if (editing) NoteEditDialog(item.name, text ?: "") { title, newText ->
        editing = false
        if (newText.isNotBlank()) {
            if (title.isNotBlank()) item.name = title
            scope.launch(Dispatchers.IO) { store.updateNote(item, newText) }
            text = newText; refresh()
        }
    }
}
