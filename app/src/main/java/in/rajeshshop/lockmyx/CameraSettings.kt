package `in`.rajeshshop.lockmyx

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.*
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.video.*
import androidx.camera.view.PreviewView
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Private camera: photos/videos go straight into the encrypted vault, never the gallery. */
@Composable
fun PrivateCameraScreen(store: VaultStore, refresh: () -> Unit) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    var granted by remember { mutableStateOf(
        ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) ==
            PackageManager.PERMISSION_GRANTED) }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()) { res ->
        granted = res[Manifest.permission.CAMERA] == true
    }
    var front by remember { mutableStateOf(false) }
    var videoMode by remember { mutableStateOf(false) }
    var recording by remember { mutableStateOf<Recording?>(null) }
    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var videoCapture by remember { mutableStateOf<VideoCapture<Recorder>?>(null) }
    var previewView by remember { mutableStateOf<PreviewView?>(null) }

    fun bind() {
        val pv = previewView ?: return
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            try {
                val provider = future.get()
                val preview = Preview.Builder().build()
                    .also { it.setSurfaceProvider(pv.surfaceProvider) }
                val selector = if (front) CameraSelector.DEFAULT_FRONT_CAMERA
                               else CameraSelector.DEFAULT_BACK_CAMERA
                provider.unbindAll()
                if (videoMode) {
                    val recorder = Recorder.Builder()
                        .setQualitySelector(QualitySelector.from(Quality.HD)).build()
                    val vc = VideoCapture.withOutput(recorder)
                    videoCapture = vc
                    provider.bindToLifecycle(owner, selector, preview, vc)
                } else {
                    val ic = ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY).build()
                    imageCapture = ic
                    provider.bindToLifecycle(owner, selector, preview, ic)
                }
            } catch (e: Exception) { toast(ctx, "Camera error: ${e.message}") }
        }, ContextCompat.getMainExecutor(ctx))
    }
    LaunchedEffect(granted, front, videoMode, previewView) { if (granted) bind() }
    DisposableEffect(Unit) { onDispose {
        try { recording?.stop() } catch (_: Exception) { }
        try { ProcessCameraProvider.getInstance(ctx).get().unbindAll() } catch (_: Exception) { }
    } }

    if (!granted) {
        Column(Modifier.fillMaxSize().padding(28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center) {
            LockTile(72); Spacer(Modifier.height(18.dp))
            Text("Private Camera", fontSize = 22.sp, fontWeight = FontWeight.Bold)
            Text("Photos and videos are encrypted straight into your vault — " +
                 "they never appear in the gallery.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
            Spacer(Modifier.height(20.dp))
            Button(onClick = { PickerGuard.begin(); permLauncher.launch(arrayOf(
                Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)) },
                colors = ButtonDefaults.buttonColors(containerColor = Brand.Orange)) {
                Text("Allow camera")
            }
        }
        return
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(factory = { c -> PreviewView(c).also { previewView = it } },
            modifier = Modifier.fillMaxSize())
        Row(Modifier.align(Alignment.TopStart).padding(16.dp),
            verticalAlignment = Alignment.CenterVertically) {
            LockTile(40); Spacer(Modifier.width(10.dp))
            Column {
                Text("Private Camera", color = Color.White, fontWeight = FontWeight.Bold)
                Text("Saves encrypted · not in gallery", color = Color(0xFFCBD5E1), fontSize = 12.sp)
            }
        }
        Column(Modifier.align(Alignment.BottomCenter).padding(bottom = 26.dp),
            horizontalAlignment = Alignment.CenterHorizontally) {
            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                listOf(false to "Photo", true to "Video").forEach { (isVideo, label) ->
                    Box(Modifier.clip(RoundedCornerShape(50))
                        .background(if (videoMode == isVideo) Brand.Orange
                                    else Color.Black.copy(alpha = 0.45f))
                        .clickable { if (recording == null) videoMode = isVideo }
                        .padding(horizontal = 20.dp, vertical = 9.dp)) {
                        Text(label, color = Color.White, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            Spacer(Modifier.height(18.dp))
            Row(verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(36.dp)) {
                IconButton(onClick = { if (recording == null) front = !front },
                    modifier = Modifier.size(52.dp).clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.45f))) {
                    Icon(Icons.Filled.Cameraswitch, "Switch camera", tint = Color.White)
                }
                Box(Modifier.size(78.dp).clip(CircleShape)
                    .border(4.dp, Color.White, CircleShape)
                    .background(if (recording != null) Color(0xFFDC2626) else Brand.Orange)
                    .clickable {
                        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                        if (!videoMode) {
                            val tmp = File(ctx.cacheDir, "cam_$stamp.jpg")
                            imageCapture?.takePicture(
                                ImageCapture.OutputFileOptions.Builder(tmp).build(),
                                ContextCompat.getMainExecutor(ctx),
                                object : ImageCapture.OnImageSavedCallback {
                                    override fun onImageSaved(o: ImageCapture.OutputFileResults) {
                                        scope.launch(Dispatchers.IO) {
                                            val bytes = tmp.readBytes()
                                            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                                            val thumb = bmp?.let {
                                                val s = if (it.width > 480)
                                                    android.graphics.Bitmap.createScaledBitmap(it, 480,
                                                        (it.height * 480f / it.width).toInt()
                                                            .coerceAtLeast(1), true) else it
                                                java.io.ByteArrayOutputStream().also { out ->
                                                    s.compress(android.graphics.Bitmap.CompressFormat.JPEG, 80, out)
                                                }.toByteArray()
                                            }
                                            store.importStream(bytes.inputStream(),
                                                "IMG_$stamp.jpg", "image/jpeg",
                                                Kind.PHOTO, null, thumb)
                                            Crypto.shred(tmp)
                                            withContext(Dispatchers.Main) {
                                                toast(ctx, "Photo encrypted in vault"); refresh()
                                            }
                                        }
                                    }
                                    override fun onError(e: ImageCaptureException) {
                                        toast(ctx, "Capture failed: ${e.message}")
                                    }
                                })
                        } else if (recording == null) {
                            val tmp = File(ctx.cacheDir, "cam_$stamp.mp4")
                            val hasAudio = ContextCompat.checkSelfPermission(
                                ctx, Manifest.permission.RECORD_AUDIO) ==
                                PackageManager.PERMISSION_GRANTED
                            recording = videoCapture?.output
                                ?.prepareRecording(ctx, FileOutputOptions.Builder(tmp).build())
                                ?.apply { if (hasAudio) withAudioEnabled() }
                                ?.start(ContextCompat.getMainExecutor(ctx)) { event ->
                                    if (event is VideoRecordEvent.Finalize) {
                                        recording = null
                                        scope.launch(Dispatchers.IO) {
                                            if (tmp.exists() && tmp.length() > 0) {
                                                store.importStream(tmp.inputStream(),
                                                    "VID_$stamp.mp4", "video/mp4",
                                                    Kind.VIDEO, null, null)
                                                Crypto.shred(tmp)
                                                withContext(Dispatchers.Main) {
                                                    toast(ctx, "Video encrypted in vault")
                                                    refresh()
                                                }
                                            }
                                        }
                                    }
                                }
                        } else recording?.stop()
                    }, contentAlignment = Alignment.Center) {
                    Icon(if (recording != null) Icons.Filled.Stop
                         else if (videoMode) Icons.Filled.Videocam else Icons.Filled.PhotoCamera,
                        "Capture", tint = Color.White, modifier = Modifier.size(34.dp))
                }
                Spacer(Modifier.size(52.dp))
            }
            if (recording != null) {
                Spacer(Modifier.height(10.dp))
                Text("● Recording — tap to stop", color = Color(0xFFFCA5A5), fontSize = 13.sp)
            }
        }
    }
}

@Composable
fun SettingsRow(icon: ImageVector, title: String, subtitle: String,
                trailing: @Composable (() -> Unit)? = null, onClick: () -> Unit) {
    Surface(color = MaterialTheme.colorScheme.surface, shape = RoundedCornerShape(20.dp),
        shadowElevation = 1.dp,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 5.dp)
            .clickable { onClick() }) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(48.dp).clip(RoundedCornerShape(50)).background(Brand.Orange),
                contentAlignment = Alignment.Center) {
                Icon(icon, null, tint = Color.White, modifier = Modifier.size(24.dp))
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, fontWeight = FontWeight.SemiBold, fontSize = 16.sp)
                Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            }
            if (trailing != null) trailing()
            else Icon(Icons.Filled.ChevronRight, null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
fun SettingsScreen(store: VaultStore, fake: VaultStore, prefs: Prefs,
                   onChangePin: () -> Unit, onFakeSetup: () -> Unit,
                   onLockNow: () -> Unit, onThemeChanged: () -> Unit,
                   onRestored: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var autoLockDialog by remember { mutableStateOf(false) }
    var themeDialog by remember { mutableStateOf(false) }
    var intruderList by remember { mutableStateOf(false) }
    var logOpen by remember { mutableStateOf(false) }
    var fakeMenu by remember { mutableStateOf(false) }
    var tick by remember { mutableStateOf(0) }
    var folderBusy by remember { mutableStateOf<String?>(null) }
    val changeFolderLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()) { uri ->
        PickerGuard.end()
        if (uri != null) {
            folderBusy = "Copying vault to new folder and verifying…"
            scope.launch {
                val r = withContext(Dispatchers.IO) {
                    try { VaultFolder.takePermission(ctx, uri) } catch (_: Throwable) { }
                    VaultFolder.copyFolderTo(ctx, uri) { done, total ->
                        scope.launch(Dispatchers.Main) {
                            folderBusy = "Copying and verifying… $done/$total files"
                        }
                    }
                }
                folderBusy = null; tick++
                toast(ctx, if (r.ok)
                    "Vault folder changed. Old folder kept as backup."
                    else r.message)
            }
        }
    }

    val backupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        PickerGuard.end()
        if (uri != null) scope.launch(Dispatchers.IO) {
            try {
                ctx.contentResolver.openOutputStream(uri)?.use { store.backupTo(it) }
                withContext(Dispatchers.Main) {
                    toast(ctx, "Encrypted backup saved. Your PIN is still needed to restore it.")
                }
            } catch (e: Exception) {
                withContext(Dispatchers.Main) { toast(ctx, "Backup failed: ${e.message}") }
            }
        }
    }
    val restoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()) { uri ->
        PickerGuard.end()
        if (uri != null) scope.launch(Dispatchers.IO) {
            val ok = try {
                ctx.contentResolver.openInputStream(uri)?.use { store.restoreFrom(it) } ?: false
            } catch (_: Exception) { false }
            withContext(Dispatchers.Main) {
                if (ok) { toast(ctx, "Backup restored. Unlock with its PIN."); onRestored() }
                else toast(ctx, "That file is not a LockMyX backup")
            }
        }
    }

    LazyColumn(Modifier.fillMaxSize()) {
        item {
            Text("Settings", fontSize = 28.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(start = 20.dp, top = 18.dp, bottom = 12.dp))
        }
        if (!store.isFake) {
            item { SettingsRow(Icons.Filled.VisibilityOff, "Fake vault",
                if (fake.isSetup) "On — decoy PIN opens a separate vault" else "Set up") {
                if (fake.isSetup) fakeMenu = true else onFakeSetup()
            } }
        }
        item { SettingsRow(Icons.Filled.Folder, "Vault folder · ফোল্ডার",
            (VaultFolder.folderName(ctx) ?: "Not chosen") +
            " — data stays here even if app is deleted. Tap to change folder.") {
            PickerGuard.begin(); changeFolderLauncher.launch(null)
        } }
        item { SettingsRow(Icons.Filled.PhotoCamera, "Intruder selfie",
            if (prefs.intruderOn) "On — photo after 3 wrong PINs" else "Off") {
            intruderList = true
        } }
        item { SettingsRow(Icons.Filled.Timer, "Auto-lock",
            when (prefs.autoLockSec) {
                0 -> "Immediately"; 30 -> "After 30 seconds"; 60 -> "After 1 minute"
                300 -> "After 5 minutes"; else -> "After ${prefs.autoLockSec}s"
            }) { autoLockDialog = true } }
        item { SettingsRow(Icons.Filled.CloudUpload, "Cloud backup",
            "Google Drive (choose Drive in the picker)") {
            PickerGuard.begin(); backupLauncher.launch("lockmyx-backup.zip")
        } }
        item { SettingsRow(Icons.Filled.Backup, "Encrypted backup",
            "Save backup file anywhere") { PickerGuard.begin(); backupLauncher.launch("lockmyx-backup.zip") } }
        item { SettingsRow(Icons.Filled.Restore, "Restore backup",
            "From Drive or a backup file") {
            PickerGuard.begin(); restoreLauncher.launch(arrayOf("*/*"))
        } }
        item { SettingsRow(Icons.Filled.Pin, "Change PIN",
            "Any number of digits") { onChangePin() } }
        item { SettingsRow(Icons.Filled.DeleteForever, "Shredder",
            if (prefs.shredOriginals) "Ask to delete originals after import"
            else "Delete originals after import: off") {
            prefs.shredOriginals = !prefs.shredOriginals; tick++; Unit
        } }
        item { SettingsRow(Icons.Filled.ScreenRotation, "Flip / shake to lock",
            if (prefs.flipShakeLock) "On" else "Off") {
            prefs.flipShakeLock = !prefs.flipShakeLock; tick++; Unit
        } }
        item { SettingsRow(Icons.Filled.DarkMode, "Theme",
            when { prefs.followSystemTheme -> "System"
                   prefs.darkMode -> "Dark"; else -> "Light" }) { themeDialog = true } }
        item { SettingsRow(Icons.Filled.Article, "Log",
            "Crash, error and import log — copy or share") { logOpen = true } }
        item { SettingsRow(Icons.Filled.Lock, "Lock now", "Erase key and lock the vault") {
            onLockNow()
        } }
        item {
            Text("LockMyX v1.3 · by rajeshshop.in\nAES-256-GCM per file · PBKDF2 PIN key · mpv player\nVault folder survives uninstall",
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp,
                modifier = Modifier.padding(20.dp))
        }
    }

    if (folderBusy != null) AlertDialog(onDismissRequest = { },
        title = { Text("Vault folder") },
        text = { Row(verticalAlignment = Alignment.CenterVertically) {
            CircularProgressIndicator(color = Brand.Orange, modifier = Modifier.size(24.dp))
            Spacer(Modifier.width(14.dp)); Text(folderBusy!!)
        } },
        confirmButton = {})
    if (autoLockDialog) AlertDialog(onDismissRequest = { autoLockDialog = false },
        title = { Text("Auto-lock") },
        text = { Column {
            listOf(0 to "Immediately", 30 to "After 30 seconds",
                60 to "After 1 minute", 300 to "After 5 minutes").forEach { (sec, label) ->
                Row(Modifier.fillMaxWidth().clickable {
                    prefs.autoLockSec = sec; autoLockDialog = false; tick++; Unit
                }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(prefs.autoLockSec == sec, onClick = {
                        prefs.autoLockSec = sec; autoLockDialog = false; tick++; Unit
                    }, colors = RadioButtonDefaults.colors(selectedColor = Brand.Orange))
                    Text(label)
                }
            }
        } },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { autoLockDialog = false }) { Text("Cancel") } })

    if (themeDialog) AlertDialog(onDismissRequest = { themeDialog = false },
        title = { Text("Theme") },
        text = { Column {
            listOf("System", "Light", "Dark").forEach { label ->
                val sel = when (label) {
                    "System" -> prefs.followSystemTheme
                    "Dark" -> !prefs.followSystemTheme && prefs.darkMode
                    else -> !prefs.followSystemTheme && !prefs.darkMode
                }
                Row(Modifier.fillMaxWidth().clickable {
                    when (label) {
                        "System" -> prefs.followSystemTheme = true
                        "Dark" -> { prefs.followSystemTheme = false; prefs.darkMode = true }
                        else -> { prefs.followSystemTheme = false; prefs.darkMode = false }
                    }
                    themeDialog = false; onThemeChanged()
                }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(sel, onClick = null,
                        colors = RadioButtonDefaults.colors(selectedColor = Brand.Orange))
                    Text(label)
                }
            }
        } },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { themeDialog = false }) { Text("Cancel") } })

    if (fakeMenu) AlertDialog(onDismissRequest = { fakeMenu = false },
        title = { Text("Fake vault") },
        text = { Column {
            Text("The decoy PIN opens a separate empty-looking vault. " +
                 "Your real PIN still opens this vault.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
            Spacer(Modifier.height(10.dp))
            TextButton(onClick = { fakeMenu = false; onFakeSetup() }) {
                Text("Change fake PIN", color = Brand.Orange) }
            TextButton(onClick = {
                fake.destroy(); fakeMenu = false; tick++; Unit
                toast(ctx, "Fake vault removed")
            }) { Text("Remove fake vault", color = MaterialTheme.colorScheme.error) }
        } },
        confirmButton = {},
        dismissButton = { TextButton(onClick = { fakeMenu = false }) { Text("Cancel") } })

    BackHandler(enabled = intruderList || logOpen) {
        intruderList = false; logOpen = false; tick++; Unit
    }
    if (intruderList) IntruderScreen(store, prefs,
        onClose = { intruderList = false; tick++; Unit })
    if (logOpen) LogScreen { logOpen = false }
}

@Composable
fun IntruderScreen(store: VaultStore, prefs: Prefs, onClose: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var files by remember { mutableStateOf<List<Intruders.Entry>>(emptyList()) }
    LaunchedEffect(Unit) {
        files = withContext(Dispatchers.IO) { Intruders.list(ctx) }
    }
    var tick by remember { mutableStateOf(0) }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()) { }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column {
            Row(Modifier.fillMaxWidth().padding(10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                }
                Text("Intruder selfie", fontSize = 20.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f))
                Switch(prefs.intruderOn, onCheckedChange = { on ->
                    prefs.intruderOn = on; tick++; Unit
                    if (on && ContextCompat.checkSelfPermission(ctx,
                            Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED)
                        PickerGuard.begin(); permLauncher.launch(Manifest.permission.CAMERA)
                }, colors = SwitchDefaults.colors(checkedThumbColor = Color.White,
                    checkedTrackColor = Brand.Orange))
            }
            Text("After 3 wrong PINs, the front camera silently takes a photo. " +
                 "Photos are encrypted on this phone.",
                color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp,
                modifier = Modifier.padding(horizontal = 20.dp))
            if (files.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("No intruder photos yet",
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            } else {
                LazyVerticalGrid(GridCells.Fixed(3),
                    contentPadding = PaddingValues(16.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                    modifier = Modifier.weight(1f)) {
                    items(files, key = { it.name + it.inFolder }) { f ->
                        val bmp by produceState<android.graphics.Bitmap?>(null, f.name, f.inFolder) {
                            value = withContext(Dispatchers.IO) {
                                Intruders.read(ctx, f, store.masterKey)?.let {
                                    BitmapFactory.decodeByteArray(it, 0, it.size)
                                }
                            }
                        }
                        Column {
                            Box(Modifier.aspectRatio(0.78f).clip(RoundedCornerShape(16.dp))
                                .background(MaterialTheme.colorScheme.surfaceVariant)) {
                                bmp?.let { Image(it.asImageBitmap(), "Intruder",
                                    Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                            }
                            Text(SimpleDateFormat("dd MMM, hh:mm a", Locale.US)
                                .format(Date(f.ts)),
                                fontSize = 11.sp,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                    }
                }
                Button(onClick = { scope.launch(Dispatchers.IO) { Intruders.clear(ctx) }
                    files = emptyList() },
                    colors = ButtonDefaults.buttonColors(containerColor = Brand.Orange),
                    modifier = Modifier.align(Alignment.CenterHorizontally)
                        .padding(bottom = 20.dp)) { Text("Delete all intruder photos") }
            }
        }
    }
}


@Composable
fun LogScreen(onClose: () -> Unit) {
    val ctx = LocalContext.current
    var text by remember { mutableStateOf(AppLog.read()) }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column {
            Row(Modifier.fillMaxWidth().padding(10.dp),
                verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onClose) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back")
                }
                Text("Log", fontSize = 20.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f))
                IconButton(onClick = { text = AppLog.read() }) {
                    Icon(Icons.Filled.Refresh, "Refresh")
                }
            }
            Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = {
                    val cm = ctx.getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("LockMyX log", text))
                    toast(ctx, "Log copied")
                }, colors = ButtonDefaults.buttonColors(containerColor = Brand.Orange),
                    modifier = Modifier.weight(1f)) { Text("Copy log") }
                Button(onClick = {
                    val send = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(android.content.Intent.EXTRA_SUBJECT, "LockMyX log")
                        putExtra(android.content.Intent.EXTRA_TEXT, text)
                    }
                    PickerGuard.begin(); ctx.startActivity(android.content.Intent.createChooser(send, "Share log"))
                }, colors = ButtonDefaults.buttonColors(containerColor = Brand.Orange),
                    modifier = Modifier.weight(1f)) { Text("Share log") }
                OutlinedButton(onClick = { AppLog.clear(); text = AppLog.read() },
                    modifier = Modifier.weight(1f)) { Text("Clear") }
            }
            Spacer(Modifier.height(10.dp))
            Box(Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 6.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                .verticalScroll(rememberScrollState()).padding(12.dp)) {
                Text(text, fontSize = 11.sp,
                    fontFamily = androidx.compose.ui.text.font.FontFamily.Monospace,
                    color = MaterialTheme.colorScheme.onSurface)
            }
        }
    }
}
