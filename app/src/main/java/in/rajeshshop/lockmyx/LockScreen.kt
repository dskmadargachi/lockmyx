package `in`.rajeshshop.lockmyx

import android.Manifest
import android.content.pm.PackageManager
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Backspace
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

@Composable
fun LockTile(size: Int = 84) {
    Box(Modifier.size(size.dp).clip(RoundedCornerShape((size * 0.28f).dp))
        .background(Brand.Orange), contentAlignment = Alignment.Center) {
        Icon(Icons.Filled.Lock, null, tint = Color.White,
            modifier = Modifier.size((size * 0.55f).dp))
    }
}

@Composable
fun PinCount(entered: Int) {
    // No dots (Rajesh's order) — just how many digits are entered.
    Text(if (entered == 0) " " else "$entered digit(s) entered",
        color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 14.sp)
}

@Composable
fun PinPad(onDigit: (Char) -> Unit, onBack: () -> Unit, onEnter: () -> Unit,
           enterEnabled: Boolean = true) {
    val rows = listOf(listOf('1', '2', '3'), listOf('4', '5', '6'), listOf('7', '8', '9'))
    BoxWithConstraints(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        val spacing = if (maxWidth < 340.dp) 14.dp else 24.dp
        // 3 keys + 2 gaps must fit the screen; keys stay big (>=56dp tap
        // target) on small phones and cap at 84dp on large ones.
        val key = ((maxWidth - spacing * 2) / 3).coerceIn(56.dp, 84.dp)
        Column(horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            rows.forEach { row ->
                Row(horizontalArrangement = Arrangement.spacedBy(spacing)) {
                    row.forEach { d -> PadKey(d.toString(), key) { onDigit(d) } }
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(spacing),
                verticalAlignment = Alignment.CenterVertically) {
                // orange enter (PIN can be any length, entry confirmed here;
                // no auto-unlock — the user must press ✓)
                Box(Modifier.size(key).clip(CircleShape)
                    .background(if (enterEnabled) Brand.Orange else Brand.Orange.copy(alpha = 0.35f))
                    .clickable(enabled = enterEnabled) { onEnter() },
                    contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Check, "Enter", tint = Color.White,
                        modifier = Modifier.size(key * 0.42f))
                }
                PadKey("0", key) { onDigit('0') }
                Box(Modifier.size(key).clip(CircleShape).clickable { onBack() },
                    contentAlignment = Alignment.Center) {
                    Icon(Icons.Filled.Backspace, "Delete",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(key * 0.4f))
                }
            }
        }
    }
}

@Composable
private fun PadKey(label: String, size: androidx.compose.ui.unit.Dp, onClick: () -> Unit) {
    Box(Modifier.size(size).clip(CircleShape)
        .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f))
        .clickable { onClick() }, contentAlignment = Alignment.Center) {
        Text(label, fontSize = (size.value * 0.42f).sp, fontWeight = FontWeight.SemiBold,
            color = MaterialTheme.colorScheme.onSurface)
    }
}

fun pinWeakness(pin: String): String? = when {
    pin.length < 6 -> "A ${pin.length}-digit PIN is weak. A longer PIN (8+ digits) is much safer."
    pin.all { it == pin[0] } -> "This PIN repeats one digit — very easy to guess."
    "0123456789".contains(pin) || "9876543210".contains(pin) ->
        "This PIN is a simple sequence — very easy to guess."
    pin in setOf("123456", "654321", "111111", "000000", "121212", "123123") ->
        "This is one of the most common PINs — very easy to guess."
    else -> null
}

/** First-run / fake-vault / change-PIN setup: enter, confirm. PIN = any number of digits (min 4). */
@Composable
fun PinSetupScreen(title: String, subtitle: String, onDone: (String) -> Unit,
                   onCancel: (() -> Unit)? = null, confirm: Boolean = true) {
    var stage by remember { mutableStateOf(0) }
    var first by remember { mutableStateOf("") }
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var weakWarn by remember { mutableStateOf<String?>(null) }

    fun submit() {
        if (pin.length < 4) { error = "PIN must be at least 4 digits"; return }
        if (!confirm) { onDone(pin); return }
        if (stage == 0) {
            val weak = pinWeakness(pin)
            if (weak != null && weakWarn == null) { weakWarn = weak; return }
            first = pin; pin = ""; stage = 1; error = null
        } else {
            if (pin == first) onDone(pin)
            else { error = "PINs do not match. Try again."; pin = ""; first = ""; stage = 0 }
        }
    }

    val compact = LocalConfiguration.current.screenHeightDp < 640
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(if (compact) 8.dp else 40.dp))
        LockTile(if (compact) 56 else 84)
        Spacer(Modifier.height(if (compact) 10.dp else 20.dp))
        Text("LockMyX", fontSize = 32.sp, fontWeight = FontWeight.Bold)
        Text("AES-256-GCM Vault", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(if (compact) 14.dp else 32.dp))
        Text(if (stage == 0) title else "Confirm PIN", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
        Text(subtitle, color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center, fontSize = 13.sp)
        Spacer(Modifier.height(18.dp))
        PinCount(pin.length)
        Spacer(Modifier.height(14.dp))
        Text(error ?: " ", color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
        Spacer(Modifier.height(10.dp))
        PinPad(onDigit = { if (pin.length < 32) pin += it },
            onBack = { pin = pin.dropLast(1) }, onEnter = { submit() },
            enterEnabled = pin.length >= 4)
        if (onCancel != null) {
            Spacer(Modifier.height(18.dp))
            TextButton(onClick = onCancel) { Text("Cancel", color = Brand.Orange) }
        }
    }

    if (weakWarn != null) { val msg = weakWarn!!
        AlertDialog(onDismissRequest = { weakWarn = null },
            title = { Text("Weak PIN") }, text = { Text(msg) },
            confirmButton = { TextButton(onClick = {
                first = pin; pin = ""; stage = 1; weakWarn = null; error = null
            }) { Text("Use anyway", color = Brand.Orange) } },
            dismissButton = { TextButton(onClick = { weakWarn = null; pin = "" }) {
                Text("Choose longer PIN") } })
    }
}

/** Unlock screen. Correct real PIN -> real vault; fake PIN -> decoy vault. */
@Composable
fun UnlockScreen(real: VaultStore, fake: VaultStore, prefs: Prefs,
                 onUnlocked: (VaultStore) -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pin by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var busy by remember { mutableStateOf(false) }
    var lockoutLeft by remember { mutableStateOf(0L) }
    var takeSelfie by remember { mutableStateOf(0) }

    LaunchedEffect(Unit) {
        while (true) {
            lockoutLeft = (prefs.lockoutUntil - System.currentTimeMillis()).coerceAtLeast(0)
            delay(500)
        }
    }

    fun attempt(entered: String, countFailure: Boolean) {
        if (busy || entered.length < 4) return
        if (System.currentTimeMillis() < prefs.lockoutUntil) {
            error = "Too many wrong PINs. Wait ${lockoutLeft / 1000 + 1}s"; return
        }
        busy = true
        scope.launch {
            val result = withContext(Dispatchers.Default) {
                when {
                    real.unlock(entered) -> real
                    fake.isSetup && fake.unlock(entered) -> fake
                    else -> null
                }
            }
            busy = false
            if (result != null) {
                prefs.failCount = 0; prefs.lockoutUntil = 0
                pin = ""; onUnlocked(result)
            } else if (countFailure) {
                val fails = prefs.failCount + 1
                prefs.failCount = fails
                pin = ""
                if (fails >= 3 && prefs.intruderOn &&
                    ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) ==
                    PackageManager.PERMISSION_GRANTED) takeSelfie++
                if (fails >= 5) {
                    val waitSec = minOf(30L shl minOf(fails - 5, 5), 900L)
                    prefs.lockoutUntil = System.currentTimeMillis() + waitSec * 1000
                    error = "Too many wrong PINs. Locked for ${waitSec}s"
                } else error = "Wrong PIN ($fails)"
            }
        }
    }

    val compact = LocalConfiguration.current.screenHeightDp < 640
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 24.dp, vertical = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Spacer(Modifier.height(if (compact) 8.dp else 40.dp))
        LockTile(if (compact) 56 else 84)
        Spacer(Modifier.height(if (compact) 10.dp else 20.dp))
        Text("LockMyX", fontSize = 32.sp, fontWeight = FontWeight.Bold)
        Text("AES-256-GCM Vault", color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(if (compact) 14.dp else 32.dp))
        Text("Enter PIN", fontWeight = FontWeight.SemiBold, fontSize = 18.sp)
        Spacer(Modifier.height(18.dp))
        PinCount(pin.length)
        Spacer(Modifier.height(14.dp))
        when {
            busy -> CircularProgressIndicator(color = Brand.Orange, modifier = Modifier.size(22.dp))
            lockoutLeft > 0 -> Text("Locked. Try again in ${lockoutLeft / 1000 + 1}s",
                color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
            else -> Text(error ?: " ", color = MaterialTheme.colorScheme.error, fontSize = 14.sp)
        }
        Spacer(Modifier.height(10.dp))
        PinPad(
            onDigit = { d ->
                // No auto-unlock: digits only fill the PIN; ✓ must be pressed.
                if (pin.length < 32 && lockoutLeft == 0L) { pin += d; error = null }
            },
            onBack = { pin = pin.dropLast(1) },
            onEnter = { attempt(pin, countFailure = true) },
            enterEnabled = pin.length >= 4 && !busy && lockoutLeft == 0L)
    }

    if (takeSelfie > 0) IntruderCapture(takeSelfie) { /* saved silently */ }
}

/** Hidden front-camera capture after repeated wrong PINs. */
@Composable
fun IntruderCapture(trigger: Int, onDone: () -> Unit) {
    val ctx = LocalContext.current
    val owner = LocalLifecycleOwner.current
    var started by remember(trigger) { mutableStateOf(false) }
    AndroidView(factory = { PreviewView(it) }, modifier = Modifier.size(1.dp)) { previewView ->
        if (!started) {
        started = true
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener({
            try {
                val provider = future.get()
                val capture = ImageCapture.Builder().build()
                val preview = Preview.Builder().build()
                    .also { it.setSurfaceProvider(previewView.surfaceProvider) }
                provider.unbindAll()
                provider.bindToLifecycle(owner, CameraSelector.DEFAULT_FRONT_CAMERA, preview, capture)
                val tmp = File(ctx.cacheDir, "intruder_tmp.jpg")
                capture.takePicture(ImageCapture.OutputFileOptions.Builder(tmp).build(),
                    ContextCompat.getMainExecutor(ctx),
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(o: ImageCapture.OutputFileResults) {
                            try { Intruders.save(ctx, tmp.readBytes()) } catch (_: Exception) { }
                            Crypto.shred(tmp)
                            try { provider.unbindAll() } catch (_: Exception) { }
                            onDone()
                        }
                        override fun onError(e: ImageCaptureException) {
                            try { provider.unbindAll() } catch (_: Exception) { }
                            onDone()
                        }
                    })
            } catch (_: Exception) { onDone() }
        }, ContextCompat.getMainExecutor(ctx))
        }
    }
}
