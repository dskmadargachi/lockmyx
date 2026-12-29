package `in`.rajeshshop.lockmyx

import android.net.Uri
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * First-launch / reinstall / permission-lost gate (v1.3): the vault lives in
 * ONE folder the user chooses, like LockMyPix. Bengali + English, simple.
 *  - old internal vault + empty folder  -> migrate (copy + verify, keep backup)
 *  - folder already has a vault         -> adopt it, PIN unlock next
 *  - empty folder, no old vault         -> mark it, create PIN next
 *  - damaged LockMyX file in folder     -> refuse, never overwrite
 */
@Composable
fun FolderGateScreen(onReady: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var progress by remember { mutableStateOf<Pair<Int, Int>?>(null) }
    var error by remember { mutableStateOf<String?>(null) }
    var info by remember { mutableStateOf<String?>(null) }
    val legacy = remember { VaultFolder.legacyExists(ctx) }
    val state = remember { VaultFolder.currentState(ctx) }
    val canResume = legacy && VaultFolder.treeUri(ctx) != null &&
        (state == VaultFolder.FolderState.EMPTY ||
         state == VaultFolder.FolderState.SKELETON)

    fun handlePicked(uri: Uri) {
        busy = true; error = null; info = null; progress = null
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                try {
                    VaultFolder.takePermission(ctx, uri)
                } catch (t: Throwable) {
                    AppLog.error("folder", "take permission failed", t)
                    return@withContext "permission"
                }
                when (VaultFolder.inspect(ctx, uri)) {
                    VaultFolder.FolderState.EXISTING_VAULT -> {
                        VaultFolder.adopt(ctx, uri, VaultFolder.rootFor(ctx, uri)?.name)
                        VaultFolder.manifest(ctx, forceReload = true)
                        VaultFolder.applySettings(ctx)
                        AppLog.log("folder", "existing vault folder adopted")
                        "existing"
                    }
                    VaultFolder.FolderState.CORRUPT -> "corrupt"
                    VaultFolder.FolderState.PERMISSION_LOST -> "permission"
                    VaultFolder.FolderState.EMPTY,
                    VaultFolder.FolderState.SKELETON,
                    VaultFolder.FolderState.NO_FOLDER -> {
                        if (legacy) {
                            val r = VaultFolder.migrateInternalTo(ctx, uri) { done, total ->
                                scope.launch(Dispatchers.Main) { progress = done to total }
                            }
                            if (r.ok) "migrated:${r.files}" else "error:${r.message}"
                        } else {
                            VaultFolder.adopt(ctx, uri, VaultFolder.rootFor(ctx, uri)?.name)
                            // mark the folder as ours right away
                            VaultFolder.updateManifest(ctx) {
                                it.put("settings", VaultFolder.settingsJson(Prefs(ctx)))
                            }
                            "fresh"
                        }
                    }
                }
            }
            busy = false; progress = null
            when {
                result == "existing" -> {
                    toast(ctx, "Vault folder found. Enter your PIN.")
                    onReady()
                }
                result.startsWith("migrated:") -> {
                    toast(ctx, "Vault moved to folder. Enter your PIN.")
                    onReady()
                }
                result == "fresh" -> onReady()
                result == "corrupt" -> error =
                    "এই ফোল্ডারে LockMyX-এর ফাইল নষ্ট আছে। অন্য ফোল্ডার বেছে নিন।\n" +
                    "This folder has a damaged LockMyX file. Choose another folder. " +
                    "Nothing was overwritten."
                result == "permission" -> error =
                    "ফোল্ডারের অনুমতি পাওয়া যায়নি। আবার ফোল্ডার বেছে \"Use this folder / Allow\" চাপুন।\n" +
                    "Folder permission was not given. Choose the folder again and tap " +
                    "\"Use this folder / Allow\"."
                result.startsWith("error:") -> error = result.removePrefix("error:")
                else -> error = result
            }
        }
    }

    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocumentTree()) { uri ->
        PickerGuard.end()
        if (uri != null) handlePicked(uri)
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
        Text(
            when {
                state == VaultFolder.FolderState.PERMISSION_LOST ->
                    "আবার আপনার LockMyX ফোল্ডারটি বেছে নিন\nChoose your LockMyX folder again"
                legacy -> "আপনার ভল্ট ফোল্ডারে নিন\nMove your vault to a folder"
                else -> "ভল্টের ফোল্ডার বেছে নিন\nChoose your vault folder"
            },
            fontWeight = FontWeight.Bold, fontSize = 19.sp,
            color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(12.dp))
        Surface(color = MaterialTheme.colorScheme.surface,
            shape = RoundedCornerShape(20.dp), shadowElevation = 1.dp,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(18.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "সব এনক্রিপ্টেড ফাইল + চাবির ফাইল একটাই ফোল্ডারে থাকবে। " +
                    "অ্যাপ ডিলিট করে আবার ইনস্টল করলেও ডেটা ওই ফোল্ডারেই থাকবে — " +
                    "শুধু একই ফোল্ডার বেছে PIN দিলেই খুলবে।",
                    fontSize = 15.sp, lineHeight = 22.sp)
                Text(
                    "All encrypted files + the key file stay in ONE folder. " +
                    "Even if you delete and reinstall the app, your data stays " +
                    "in that folder — choose the same folder and enter your PIN.",
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    fontSize = 14.sp, lineHeight = 20.sp)
                Text(
                    "১) নিচের বাটন চাপুন  ২) \"LockMyX\" নামে নতুন ফোল্ডার বানান " +
                    "বা আগের LockMyX ফোল্ডার বেছে নিন  ৩) \"Use this folder / Allow\" চাপুন",
                    fontSize = 14.sp, lineHeight = 20.sp, fontWeight = FontWeight.SemiBold)
                Text(
                    "1) Tap the button  2) Create a new folder named \"LockMyX\" " +
                    "or choose your old LockMyX folder  3) Tap \"Use this folder / Allow\"",
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp)
                if (legacy) Text(
                    "আপনার পুরনো ভল্ট কপি করে যাচাই (verify) করে ফোল্ডারে নেওয়া হবে। " +
                    "পুরনো কপি অ্যাপের ভিতরেও ব্যাকআপ হিসেবে থাকবে, কিছু মুছবে না।",
                    color = Brand.Orange, fontSize = 14.sp, lineHeight = 20.sp,
                    fontWeight = FontWeight.SemiBold)
                Text(
                    "সাবধান: ওই ফোল্ডার ডিলিট করবেন না, আর PIN ভুলে গেলে ডেটা ফেরত পাওয়া যাবে না।",
                    color = MaterialTheme.colorScheme.error, fontSize = 13.sp)
            }
        }
        Spacer(Modifier.height(22.dp))
        if (busy) {
            CircularProgressIndicator(color = Brand.Orange)
            Spacer(Modifier.height(12.dp))
            val p = progress
            Text(
                if (p != null) "কপি ও যাচাই হচ্ছে… ${p.first}/${p.second} ফাইল\nCopying and verifying…"
                else "অপেক্ষা করুন… Please wait…",
                fontSize = 14.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(16.dp))
        }
        if (canResume && !busy) {
            OutlinedButton(onClick = {
                VaultFolder.treeUri(ctx)?.let { handlePicked(it) }
            }, modifier = Modifier.fillMaxWidth().height(54.dp),
                shape = RoundedCornerShape(16.dp)) {
                Text("আগের ফোল্ডারেই আবার চেষ্টা করুন · Resume migration",
                    color = Brand.Orange, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(12.dp))
        }
        Button(onClick = { PickerGuard.begin(); picker.launch(null) },
            enabled = !busy,
            colors = ButtonDefaults.buttonColors(containerColor = Brand.Orange),
            shape = RoundedCornerShape(16.dp),
            modifier = Modifier.fillMaxWidth().height(58.dp)) {
            Icon(Icons.Filled.Folder, null, tint = Color.White)
            Spacer(Modifier.width(10.dp))
            Text("ফোল্ডার বেছে নিন · Choose folder",
                color = Color.White, fontWeight = FontWeight.Bold, fontSize = 16.sp)
        }
        if (error != null) {
            Spacer(Modifier.height(16.dp))
            Text(error!!, color = MaterialTheme.colorScheme.error,
                fontSize = 14.sp, lineHeight = 20.sp,
                modifier = Modifier.clip(RoundedCornerShape(14.dp))
                    .background(MaterialTheme.colorScheme.errorContainer)
                    .padding(14.dp))
        }
        if (info != null) {
            Spacer(Modifier.height(16.dp))
            Text(info!!, fontSize = 14.sp)
        }
        Spacer(Modifier.height(20.dp))
        Text("LockMyX v1.3 · by rajeshshop.in",
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
    }
}
