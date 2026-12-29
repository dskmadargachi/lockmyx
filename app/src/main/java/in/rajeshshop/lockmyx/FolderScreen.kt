package `in`.rajeshshop.lockmyx

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Gate — NO folder picker. The vault automatically lives in the hidden
 * ".LockMyX" folder in phone storage. This screen only asks for all-files
 * access (English only), auto-migrates old vaults, and auto-detects an
 * existing .LockMyX on reinstall so the old PIN opens it.
 */
@Composable
fun FolderGateScreen(onReady: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableStateOf(0) }
    var attemptedTick by remember { mutableStateOf(-1) }
    val hasAccess = remember(tick) { VaultFolder.hasAllFilesAccess(ctx) }
    val rootInaccessible = remember(tick) { VaultFolder.rootVaultInaccessible(ctx) }

    fun prepare(allowFallback: Boolean) {
        if (busy) return
        busy = true; error = null; progress = null
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                VaultFolder.prepareAutomatic(ctx, allowFallback) { done, total ->
                    scope.launch(Dispatchers.Main) { progress = done to total }
                }
            }
            busy = false; progress = null
            when {
                r.ok && r.message == "existing" -> {
                    toast(ctx, "Vault found. Enter your PIN.")
                    onReady()
                }
                r.ok && r.message == "migrated" -> {
                    toast(ctx, "Vault moved to .LockMyX. Enter your PIN.")
                    onReady()
                }
                r.ok -> onReady()
                r.message == "permission" -> error =
                    "All-files access is needed to create and read the .LockMyX folder."
                else -> error = r.message
            }
        }
    }

    // Returning from the system permission screen re-checks automatically.
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) tick++
        }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    LaunchedEffect(tick) {
        if (VaultFolder.hasAllFilesAccess(ctx) && attemptedTick != tick) {
            attemptedTick = tick
            prepare(allowFallback = false)
        }
    }

    val legacyPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()) { granted ->
        PickerGuard.end(); tick++
        if (!granted) error =
            "Storage permission is needed for the .LockMyX folder."
    }

    Column(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 24.dp, vertical = 20.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(Modifier.height(16.dp))
        LockTile(72)
        Spacer(Modifier.height(16.dp))
        Text("LockMyX", fontSize = 30.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(20.dp))
        Text("Hidden vault folder: .LockMyX",
            fontWeight = FontWeight.Bold, fontSize = 19.sp,
            color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(12.dp))
        Surface(color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(20.dp), shadowElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "No folder picking. LockMyX automatically creates the " +
                    "hidden \".LockMyX\" folder in phone storage. All encrypted " +
                    "files and the password key file stay inside it, organized " +
                    "in subfolders (.encrypt, db, .prev and more).",
                    fontSize = 15.sp, lineHeight = 22.sp)
                Text(
                    "Even if the app is deleted and reinstalled, your data " +
                    "stays in .LockMyX. The app finds the folder itself; " +
                    "your old PIN opens the vault.",
                    fontSize = 15.sp, lineHeight = 22.sp)
                Text(
                    "This needs all-files access. On the next screen, turn " +
                    "the switch ON for LockMyX and come back.",
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp, lineHeight = 20.sp)
                Text(
                    "Your files stay encrypted with AES-256-GCM. Only your " +
                    "PIN can open them.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 13.sp, lineHeight = 19.sp)
                if (rootInaccessible) Text(
                    "An existing .LockMyX folder was found, but it cannot " +
                    "be read without permission. Allow access and your old " +
                    "PIN will open it.",
                    color = Brand.Orange, fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp, lineHeight = 20.sp)
                Text(
                    "Warning: do not delete the .LockMyX folder. If you " +
                    "forget your PIN, the data cannot be recovered.",
                    color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
            }
        }
        Spacer(Modifier.height(22.dp))
        if (busy) {
            CircularProgressIndicator(color = Brand.Orange)
            Spacer(Modifier.height(12.dp))
            val p = progress
            Text(
                if (p != null) "Copying and verifying… ${p.first}/${p.second} files"
                else "Preparing .LockMyX… Please wait…",
                fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
        }
        Button(onClick = {
            if (hasAccess) prepare(allowFallback = false)
            else if (Build.VERSION.SDK_INT >= 30) {
                PickerGuard.begin()
                try { ctx.startActivity(VaultFolder.permissionIntent(ctx)) }
                catch (t: Throwable) {
                    PickerGuard.end()
                    error = "Could not open the permission screen: ${t.message}"
                }
            } else {
                PickerGuard.begin()
                legacyPerm.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
            }
        }, enabled = !busy,
            colors = ButtonDefaults.buttonColors(containerColor = Brand.Orange),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().height(58.dp)) {
            Icon(Icons.Filled.Folder, null, tint = Color.White)
            Spacer(Modifier.width(10.dp))
            Text(if (hasAccess) "Continue"
                 else "Allow all files access",
                color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
        }
        if (!hasAccess && !rootInaccessible) {
            Spacer(Modifier.height(12.dp))
            OutlinedButton(onClick = { prepare(allowFallback = true) },
                enabled = !busy,
                modifier = Modifier.fillMaxWidth().height(54.dp),
                shape = RoundedCornerShape(16.dp)) {
                Text("Continue without permission",
                    color = Brand.Orange, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(8.dp))
            Text(
                "Warning: without permission the vault stays in the " +
                "app folder and will be deleted if the app is deleted.",
                color = MaterialTheme.colorScheme.error, fontSize = 13.sp,
                lineHeight = 19.sp)
        }
        if (error != null) {
            Spacer(Modifier.height(16.dp))
            Text(error!!, color = MaterialTheme.colorScheme.error,
                fontSize = 14.sp, lineHeight = 20.sp,
                modifier = Modifier.clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(14.dp))
        }
        Spacer(Modifier.height(20.dp))
        Text("LockMyX v1.5 · by rajeshshop.in",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
    }
}
